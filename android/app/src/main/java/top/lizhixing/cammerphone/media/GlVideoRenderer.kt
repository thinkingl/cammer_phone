package top.lizhixing.cammerphone.media

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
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
    private val srcWidth: Int,
    private val srcHeight: Int,
    private val dstWidth: Int,
    private val dstHeight: Int,
    private val rotationDeg: Int,
    private val mirror: Boolean,
    private val crop: Boolean,
    private val imageAspect: Float,
    private val onReady: (SurfaceTexture, Surface) -> Unit,
    private val onError: (String) -> Unit,
) {
    private companion object {
        const val TAG = "GlVideoRenderer"
    }

    private val thread = HandlerThread("cammer-gl")
    private val frameScheduled = AtomicBoolean(false)
    private var handler: Handler? = null
    private var egl: EglCore? = null
    private var renderer: OesRenderer? = null
    private var textureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var encoderEglSurface: android.opengl.EGLSurface? = null
    private var previewEglSurface: android.opengl.EGLSurface? = null
    private var previewSurface: Surface? = null
    private val texMatrix = FloatArray(16)
    private val finalMatrix = FloatArray(16)
    private val rotationMatrix = FloatArray(16)
    private val cropMatrix = FloatArray(16)
    private val encoderMatrix = FloatArray(16)
    private val previewMatrix = FloatArray(16)
    private val latch = CountDownLatch(1)
    private val started = AtomicBoolean(false)
    private var loggedPreview = false
    private var loggedMatrix = false
    private var texRotationAdjusted = false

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

    private fun initGl() {
        try {
            val core = EglCore()
            core.init()
            egl = core
            encoderEglSurface = core.createWindowSurface(encoderSurface)
            core.makeCurrent(encoderEglSurface)
            textureId = createExternalTexture()
            val st = SurfaceTexture(textureId)
            st.setDefaultBufferSize(srcWidth, srcHeight)
            surfaceTexture = st
            renderer = OesRenderer()
            buildRotationMatrix(rotationDeg)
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
        if (mirror) {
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
            st.getTransformMatrix(texMatrix)
            if (!loggedMatrix) {
                loggedMatrix = true
                Log.i(TAG, "texMatrix=" + texMatrix.joinToString(",") + " rotation=$rotationDeg imageAspect=$imageAspect")
            }
            if (!texRotationAdjusted) {
                texRotationAdjusted = true
                val texRotation = computeTextureRotation(texMatrix)
                val effective = ((rotationDeg - texRotation) % 360 + 360) % 360
                buildRotationMatrix(effective)
                Log.i(TAG, "SurfaceTexture rotation=$texRotation effectiveRotation=$effective")
            }
            Matrix.multiplyMM(finalMatrix, 0, rotationMatrix, 0, texMatrix, 0)
            applyCrop(finalMatrix, dstWidth.toFloat() / dstHeight, encoderMatrix)

            core.makeCurrent(enc)
            r.draw(textureId, encoderMatrix, dstWidth, dstHeight)
            core.setPresentationTime(enc, st.timestamp)
            core.swap(enc)

            val prev = previewEglSurface
            if (prev != null) {
                core.makeCurrent(prev)
                val (pw, ph) = core.querySurfaceSize(prev)
                if (pw > 0 && ph > 0) {
                    if (!loggedPreview) {
                        loggedPreview = true
                        Log.i(TAG, "preview=${pw}x$ph src=${srcWidth}x$srcHeight dst=${dstWidth}x$dstHeight imageAspect=$imageAspect crop=$crop")
                    }
                    applyCrop(finalMatrix, pw.toFloat() / ph, previewMatrix)
                    r.draw(textureId, previewMatrix, pw, ph)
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

    /** 按目标宽高比居中裁切（crop=true）或拉伸（crop=false）。 */
    private fun applyCrop(src: FloatArray, targetAspect: Float, out: FloatArray) {
        if (!crop || targetAspect <= 0f || imageAspect <= 0f) {
            System.arraycopy(src, 0, out, 0, 16)
            return
        }
        var sx = 1f
        var sy = 1f
        if (imageAspect > targetAspect) {
            sx = targetAspect / imageAspect
        } else {
            sy = imageAspect / targetAspect
        }
        Matrix.setIdentityM(cropMatrix, 0)
        Matrix.translateM(cropMatrix, 0, 0.5f, 0.5f, 0f)
        Matrix.scaleM(cropMatrix, 0, sx, sy, 1f)
        Matrix.translateM(cropMatrix, 0, -0.5f, -0.5f, 0f)
        Matrix.multiplyMM(out, 0, cropMatrix, 0, src, 0)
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
