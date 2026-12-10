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
    private val latch = CountDownLatch(1)
    private val started = AtomicBoolean(false)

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
            buildRotationMatrix()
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

    private fun buildRotationMatrix() {
        Matrix.setIdentityM(rotationMatrix, 0)
        Matrix.translateM(rotationMatrix, 0, 0.5f, 0.5f, 0f)
        // 顺时针 rotationDeg：OpenGL 正角度为逆时针，所以取负
        Matrix.rotateM(rotationMatrix, 0, -rotationDeg.toFloat(), 0f, 0f, 1f)
        if (mirror) Matrix.scaleM(rotationMatrix, 0, -1f, 1f, 1f)
        Matrix.translateM(rotationMatrix, 0, -0.5f, -0.5f, 0f)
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
            Matrix.multiplyMM(finalMatrix, 0, rotationMatrix, 0, texMatrix, 0)

            core.makeCurrent(enc)
            r.draw(textureId, finalMatrix, dstWidth, dstHeight)
            core.setPresentationTime(enc, st.timestamp)
            core.swap(enc)

            val prev = previewEglSurface
            if (prev != null) {
                core.makeCurrent(prev)
                val (pw, ph) = core.querySurfaceSize(prev)
                if (pw > 0 && ph > 0) {
                    GLES20.glViewport(0, 0, pw, ph)
                    GLES20.glClearColor(0f, 0f, 0f, 1f)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                    val (vx, vy, vw, vh) = fitCenter(pw, ph, dstWidth, dstHeight)
                    GLES20.glViewport(vx, vy, vw, vh)
                    r.draw(textureId, finalMatrix, vw, vh)
                }
                core.swap(prev)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "renderFrame failed", t)
        }
    }

    private fun fitCenter(viewW: Int, viewH: Int, imageW: Int, imageH: Int): IntArray {
        if (viewW <= 0 || viewH <= 0 || imageW <= 0 || imageH <= 0) return intArrayOf(0, 0, viewW, viewH)
        val viewAspect = viewW.toFloat() / viewH
        val imageAspect = imageW.toFloat() / imageH
        return if (viewAspect > imageAspect) {
            val w = (viewH * imageAspect).toInt()
            intArrayOf((viewW - w) / 2, 0, w, viewH)
        } else {
            val h = (viewW / imageAspect).toInt()
            intArrayOf(0, (viewH - h) / 2, viewW, h)
        }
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
