package top.lizhixing.cammerphone.media

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import top.lizhixing.cammerphone.config.FillMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 摄像头 OES 纹理 -> 编码器 Surface（可旋转/镜像），同时渲染到预览 Surface。
 *
 * 摄像头只输出到 SurfaceTexture，GL 线程负责同时喂给 MediaCodec 和预览，
 * 这样编码流和预览画面方向严格一致。
 */
class GlVideoRenderer(
    private val encoderSurface: Surface,
    srcWidth: Int,
    srcHeight: Int,
    private val dstWidth: Int,
    private val dstHeight: Int,
    rotationDeg: Int,
    mirror: Boolean,
    fillMode: FillMode,
    imageAspect: Float,
    private val onReady: (SurfaceTexture, Surface) -> Unit,
    private val onError: (String) -> Unit,
    private val osdEnabled: Boolean = false,
    private val osdLine1: String = "",
    private val perfEnabled: Boolean = false,
) {
    private companion object {
        const val TAG = "GlVideoRenderer"
        /** 性能面板开启时第一行字幕最多占用的宽度比例 */
        const val OSD_LINE1_WIDTH_WITH_PERF = 0.54f
    }

    private val thread = HandlerThread("cammer-gl")
    private val frameScheduled = AtomicBoolean(false)
    private var handler: Handler? = null
    private var egl: EglCore? = null
    private var renderer: OesRenderer? = null
    private var osdRenderer: OsdRenderer? = null
    private var osdOn = osdEnabled
    private var osdLine = osdLine1
    private var perfOn = perfEnabled
    private var perfRenderer: PerfOsdRenderer? = null
    private var lastPerf: PerfMetrics? = null
    private var textureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var encoderEglSurface: android.opengl.EGLSurface? = null
    private var previewEglSurface: android.opengl.EGLSurface? = null
    private var previewSurface: Surface? = null
    private val texMatrix = FloatArray(16)
    private val finalMatrix = FloatArray(16)
    private val rotationMatrix = FloatArray(16)
    private val latch = CountDownLatch(1)
    private val started = AtomicBoolean(false)
    private var sourceWidth = srcWidth
    private var sourceHeight = srcHeight
    private var loggedPreview = false
    private var loggedEncoder = false
    private var loggedMatrix = false

    // 只在 GL 线程读写。旋转手机时通过 updateTransform 原地更新，不重建编码器/推流。
    private var desiredRotation = rotationDeg
    private var mirrorEnabled = mirror
    private var currentFillMode = fillMode
    private var contentAspect = imageAspect
    private var lastEffectiveRotation = -1

    fun start() {
        if (!started.compareAndSet(false, true)) return
        thread.start()
        handler = Handler(thread.looper)
        handler?.post { initGl() }
    }

    fun setPreviewSurface(surface: Surface?) {
        synchronized(this) { previewSurface = surface }
        handler?.post { applyPreviewSurface() }
    }

    /**
     * 只更新画面几何（旋转/镜像/填充方式/内容比例），编码器和推流连接保持不变。
     * 旋转手机、改填充模式、改校准角度都走这里。
     */
    fun updateTransform(rotationDeg: Int, mirror: Boolean, fillMode: FillMode, imageAspect: Float) {
        handler?.post {
            desiredRotation = rotationDeg
            mirrorEnabled = mirror
            currentFillMode = fillMode
            contentAspect = imageAspect
            lastEffectiveRotation = -1 // 强制下一帧重建矩阵
            Log.i(
                TAG,
                "transform update rotation=$rotationDeg mirror=$mirror fill=$fillMode aspect=$imageAspect",
            )
        }
    }

    private fun initGl() {
        try {
            val core = EglCore()
            core.init()
            egl = core
            encoderEglSurface = core.createWindowSurface(encoderSurface)
            core.makeCurrent(encoderEglSurface)
            textureId = createExternalTexture()
            val st = SurfaceTexture(textureId)
            st.setDefaultBufferSize(sourceWidth, sourceHeight)
            surfaceTexture = st
            renderer = OesRenderer()
            if (osdOn) {
                osdRenderer = OsdRenderer(osdLine).also { applyLine1Limit(it) }
            }
            if (perfOn) {
                perfRenderer = PerfOsdRenderer().also { it.update(lastPerf ?: PerfMetrics()) }
            }
            st.setOnFrameAvailableListener({
                if (frameScheduled.compareAndSet(false, true)) {
                    handler?.post {
                        frameScheduled.set(false)
                        renderFrame()
                    }
                }
            }, handler)
            applyPreviewSurface()
            onReady(st, Surface(st))
        } catch (t: Throwable) {
            Log.e(TAG, "initGl failed", t)
            onError("GL 初始化失败: ${t.message}")
        } finally {
            latch.countDown()
        }
    }

    private fun createExternalTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun buildRotationMatrix(deg: Int) {
        Matrix.setIdentityM(rotationMatrix, 0)
        Matrix.translateM(rotationMatrix, 0, 0.5f, 0.5f, 0f)
        // 顺时针 deg：OpenGL 正角度为逆时针，所以取负
        Matrix.rotateM(rotationMatrix, 0, -deg.toFloat(), 0f, 0f, 1f)
        Matrix.translateM(rotationMatrix, 0, -0.5f, -0.5f, 0f)
        if (mirrorEnabled) {
            // 镜像必须作用在旋转后的屏幕坐标系，否则旋转 180° 时会变成上下翻转
            val flip = FloatArray(16)
            Matrix.setIdentityM(flip, 0)
            Matrix.translateM(flip, 0, 0.5f, 0.5f, 0f)
            Matrix.scaleM(flip, 0, -1f, 1f, 1f)
            Matrix.translateM(flip, 0, -0.5f, -0.5f, 0f)
            val out = FloatArray(16)
            Matrix.multiplyMM(out, 0, flip, 0, rotationMatrix, 0)
            System.arraycopy(out, 0, rotationMatrix, 0, 16)
        }
    }

    /** 切换前后摄像头后更新采集尺寸；SurfaceTexture 和编码器保持不变。 */
    fun updateSourceSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (sourceWidth == width && sourceHeight == height) return
        val h = handler ?: return
        val done = CountDownLatch(1)
        h.post {
            sourceWidth = width
            sourceHeight = height
            runCatching { surfaceTexture?.setDefaultBufferSize(width, height) }
            Log.i(TAG, "source size -> ${width}x$height")
            done.countDown()
        }
        done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** 运行中修改 OSD：只更新字幕/性能纹理，不重建编码器/推流。 */
    fun updateOsd(enabled: Boolean, line1: String, perfEnabled: Boolean) {
        handler?.post {
            osdOn = enabled
            osdLine = line1
            perfOn = perfEnabled
            if (!osdOn) {
                osdRenderer?.release()
                osdRenderer = null
            } else {
                val current = osdRenderer
                if (current == null) {
                    osdRenderer = OsdRenderer(line1).also { applyLine1Limit(it) }
                } else {
                    current.line1 = line1
                }
            }
            if (!perfOn) {
                perfRenderer?.release()
                perfRenderer = null
            } else if (perfRenderer == null) {
                perfRenderer = PerfOsdRenderer().also {
                    it.update(lastPerf ?: PerfMetrics())
                }
            }
            osdRenderer?.let { applyLine1Limit(it) }
            Log.i(TAG, "osd update enabled=$enabled perf=$perfEnabled line1=$line1")
        }
    }

    /** 每秒推送一次性能数据；只重绘右上角小纹理。 */
    fun updatePerf(metrics: PerfMetrics) {
        lastPerf = metrics
        handler?.post {
            perfRenderer?.update(metrics)
        }
    }

    private fun applyLine1Limit(renderer: OsdRenderer) {
        renderer.line1MaxWidth = if (perfOn) {
            OsdRenderer.BITMAP_WIDTH * OSD_LINE1_WIDTH_WITH_PERF
        } else {
            OsdRenderer.BITMAP_WIDTH - 60f
        }
    }

    private fun applyPreviewSurface() {
        val core = egl ?: return
        val surface = synchronized(this) { previewSurface }
        if (previewEglSurface != null) {
            core.releaseSurface(previewEglSurface)
            previewEglSurface = null
        }
        if (surface != null) {
            runCatching { previewEglSurface = core.createWindowSurface(surface) }
                .onFailure { Log.w(TAG, "create preview surface failed", it) }
        }
    }

    private fun renderFrame() {
        val core = egl ?: return
        val st = surfaceTexture ?: return
        val r = renderer ?: return
        val enc = encoderEglSurface ?: return
        try {
            st.updateTexImage()
            osdRenderer?.update()
            st.getTransformMatrix(texMatrix)
            if (!loggedMatrix) {
                loggedMatrix = true
                Log.i(TAG, "texMatrix=" + texMatrix.joinToString(",") + " rotation=$desiredRotation aspect=$contentAspect")
            }
            // 每帧重新解析 HAL transform：旋转手机后 display rotation 可能变化，
            // 不能只在首帧算一次。
            val texRotation = computeTextureRotation(texMatrix)
            val effective = ((desiredRotation - texRotation) % 360 + 360) % 360
            if (effective != lastEffectiveRotation) {
                lastEffectiveRotation = effective
                buildRotationMatrix(effective)
                Log.i(
                    TAG,
                    "rotation desired=$desiredRotation tex=$texRotation effective=$effective mirror=$mirrorEnabled",
                )
            }
            Matrix.multiplyMM(finalMatrix, 0, rotationMatrix, 0, texMatrix, 0)

            core.makeCurrent(enc)
            val ev = VideoGeometry.viewport(contentAspect, dstWidth, dstHeight, currentFillMode)
            if (!loggedEncoder) {
                loggedEncoder = true
                Log.i(TAG, "encoder viewport=${ev.x},${ev.y} ${ev.width}x${ev.height} imageAspect=$contentAspect fill=$currentFillMode")
            }
            r.drawViewport(textureId, finalMatrix, ev.x, ev.y, ev.width, ev.height)
            osdRenderer?.let { osd ->
                val rect = OsdGeometry.osdRect(
                    OsdRect(0f, 0f, dstWidth.toFloat(), dstHeight.toFloat())
                )
                osd.draw(dstWidth, dstHeight, rect.x, rect.y, rect.width, rect.height)
            }
            if (perfOn) {
                perfRenderer?.let { perf ->
                    val rect = OsdGeometry.perfPanelRect(
                        OsdRect(0f, 0f, dstWidth.toFloat(), dstHeight.toFloat())
                    )
                    perf.draw(dstWidth, dstHeight, rect.x, rect.y, rect.width, rect.height)
                }
            }
            core.setPresentationTime(enc, st.timestamp)
            core.swap(enc)

            val prev = previewEglSurface
            if (prev != null) {
                core.makeCurrent(prev)
                val (pw, ph) = core.querySurfaceSize(prev)
                if (pw > 0 && ph > 0) {
                    if (!loggedPreview) {
                        loggedPreview = true
                        Log.i(TAG, "preview=${pw}x$ph src=${sourceWidth}x$sourceHeight dst=${dstWidth}x$dstHeight imageAspect=$contentAspect fill=$currentFillMode")
                    }
                    val pv = VideoGeometry.viewport(contentAspect, pw, ph, currentFillMode)
                    r.drawViewport(textureId, finalMatrix, pv.x, pv.y, pv.width, pv.height)
                    val output = OsdGeometry.previewOutputRect(
                        contentAspect = contentAspect,
                        targetAspect = dstWidth.toFloat() / dstHeight,
                        previewW = pw.toFloat(),
                        previewH = ph.toFloat(),
                        mode = currentFillMode,
                    )
                    osdRenderer?.let { osd ->
                        val rect = OsdGeometry.osdRect(output)
                        osd.draw(pw, ph, rect.x, rect.y, rect.width, rect.height)
                    }
                    if (perfOn) {
                        perfRenderer?.let { perf ->
                            val rect = OsdGeometry.perfPanelRect(output)
                            perf.draw(pw, ph, rect.x, rect.y, rect.width, rect.height)
                        }
                    }
                }
                core.swap(prev)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "renderFrame failed", t)
        }
    }


    /**
     * 从 SurfaceTexture transform 中解析出 HAL 已经应用的旋转角。
     * 不同 ROM/HAL 的 transform 可能包含 0/90/180/270 旋转（甚至带翻转），
     * 这里解析旋转部分，避免应用层重复旋转。
     */
    private fun computeTextureRotation(m: FloatArray): Int {
        val a = m[0]
        val b = m[1]
        if (kotlin.math.abs(a) < 1e-4f && kotlin.math.abs(b) < 1e-4f) return 0
        val angle = Math.toDegrees(kotlin.math.atan2(b.toDouble(), a.toDouble()))
        var deg = (-angle).toInt() % 360
        if (deg < 0) deg += 360
        return ((deg + 45) / 90 * 90) % 360
    }

    /**
     * 用 viewport 做 aspect-fill：把完整画面绘制到比目标更大的区域并裁掉溢出部分，
     * 避免通过纹理坐标缩放时不同 ROM 的 texture transform 造成拉伸。
     */

    /** 同步释放：分辨率重配时必须等旧 GL 线程退出，避免旧编码器 Surface 被提前释放。 */
    fun releaseBlocking(timeoutMs: Long = 3000) {
        release()
        runCatching { thread.join(timeoutMs) }
    }

    fun release() {
        if (!started.get()) return
        handler?.post {
            try {
                surfaceTexture?.setOnFrameAvailableListener(null)
                surfaceTexture?.release()
                surfaceTexture = null
                egl?.let {
                    it.releaseSurface(previewEglSurface)
                    it.releaseSurface(encoderEglSurface)
                }
                previewEglSurface = null
                encoderEglSurface = null
                if (textureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                    textureId = 0
                }
                renderer?.release()
                renderer = null
                osdRenderer?.release()
                osdRenderer = null
                perfRenderer?.release()
                perfRenderer = null
                egl?.release()
                egl = null
            } catch (t: Throwable) {
                Log.w(TAG, "release failed", t)
            } finally {
                latch.countDown()
                thread.quitSafely()
            }
        }
    }
}
