package top.lizhixing.cammerphone.qr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/**
 * 二维码扫码相机控制器。
 *
 * 两种路径：
 * 1. App 推流/录像正在占用相机：把扫码预览 Surface 临时附加到既有 Camera2 会话
 *    （由 [attachExisting] 完成），不重开相机、不中断编码器和推流；
 * 2. App 未运行：独立打开后置相机会话，仅用于扫码。
 *
 * 预览通过 TextureView 显示，解码循环每 ~180ms 取一张小尺寸预览 Bitmap 交给 ZXing。
 */
class QrScannerController(
    private val context: Context,
    private val textureView: TextureView,
    private val existingPipelineFront: Boolean?,
    private val attachExisting: (Surface?) -> Boolean,
    private val onDecoded: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private companion object {
        const val TAG = "QrScanner"
        const val DECODE_INTERVAL_MS = 180L
        const val MAX_CAPTURE_DIM = 960
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val decodeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "qr-decode").apply { isDaemon = true }
    }
    private val decodeBusy = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val delivered = AtomicBoolean(false)
    private val loopStarted = AtomicBoolean(false)

    private var surface: Surface? = null
    private var auxMode = false
    private var previewSize: Size? = null
    private var sensorOrientation = 90
    private var facingFront = false

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null

    private val layoutListener = android.view.View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        applyTransform()
    }

    private val previewListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            onSurfaceAvailable()
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            applyTransform()
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            release()
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    }

    private val decodeRunnable = object : Runnable {
        override fun run() {
            if (stopped.get() || delivered.get()) return
            if (decodeBusy.compareAndSet(false, true)) {
                val width = textureView.width
                val height = textureView.height
                if (width > 0 && height > 0 && textureView.isAvailable) {
                    val (tw, th) = if (width >= height) {
                        val w = MAX_CAPTURE_DIM
                        w to (w * height / width).coerceAtLeast(1)
                    } else {
                        val h = MAX_CAPTURE_DIM
                        (h * width / height).coerceAtLeast(1) to h
                    }
                    val bitmap = runCatching { textureView.getBitmap(tw, th) }.getOrNull()
                    if (bitmap != null) {
                        decodeExecutor.execute {
                            try {
                                val targetW = bitmap.width
                                val targetH = bitmap.height
                                val pixels = IntArray(targetW * targetH)
                                bitmap.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
                                bitmap.recycle()
                                val text = QrImageDecoder.decodeArgbAutoRotate(pixels, targetW, targetH)
                                if (text != null && !stopped.get() && delivered.compareAndSet(false, true)) {
                                    mainHandler.post {
                                        if (!stopped.get()) onDecoded(text)
                                    }
                                }
                            } catch (t: Throwable) {
                                Log.w(TAG, "decode frame failed", t)
                            } finally {
                                decodeBusy.set(false)
                            }
                        }
                    } else {
                        decodeBusy.set(false)
                    }
                } else {
                    decodeBusy.set(false)
                }
            }
            if (!stopped.get() && !delivered.get()) {
                mainHandler.postDelayed(this, DECODE_INTERVAL_MS)
            }
        }
    }

    fun start() {
        if (stopped.get()) return
        textureView.addOnLayoutChangeListener(layoutListener)
        textureView.surfaceTextureListener = previewListener
        if (textureView.isAvailable) onSurfaceAvailable()
    }

    private fun onSurfaceAvailable() {
        if (stopped.get()) return
        if (!hasCameraPermission()) {
            onError("未授予相机权限，无法扫码")
            return
        }
        val manager = runCatching {
            context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        }.getOrNull()
        if (manager == null) {
            onError("相机服务不可用")
            return
        }
        val st = textureView.surfaceTexture ?: return
        val pipelineFront = existingPipelineFront
        val desiredFacing = if (pipelineFront == true) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val selected = findCamera(manager, desiredFacing) ?: run {
            onError("没有可用摄像头")
            return
        }
        applyCameraCharacteristics(selected.second)
        val size = previewSize ?: Size(1280, 720)
        runCatching { st.setDefaultBufferSize(size.width, size.height) }
        val s = Surface(st)
        surface = s
        if (pipelineFront != null) {
            val attached = runCatching { attachExisting(s) }.getOrDefault(false)
            if (attached) {
                auxMode = true
                Log.i(TAG, "using existing camera session: ${size.width}x${size.height}")
                applyTransform()
                startDecodeLoop()
                return
            }
        }
        // 未推流或既有相机管线不可用时：使用后置相机独立扫码
        auxMode = false
        val back = findCamera(manager, CameraCharacteristics.LENS_FACING_BACK)
        if (back == null) {
            onError("没有可用后置摄像头")
            return
        }
        if (back.first != selected.first) {
            applyCameraCharacteristics(back.second)
            val backSize = previewSize ?: Size(1280, 720)
            runCatching { st.setDefaultBufferSize(backSize.width, backSize.height) }
            applyTransform()
        }
        openStandaloneCamera(manager, back.first, s)
    }

    private fun findCamera(
        manager: CameraManager,
        facing: Int,
    ): Pair<String, CameraCharacteristics>? = runCatching {
        val ids = manager.cameraIdList
        val id = ids.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == facing
        } ?: ids.firstOrNull() ?: return null
        id to manager.getCameraCharacteristics(id)
    }.getOrNull()

    private fun applyCameraCharacteristics(chars: CameraCharacteristics) {
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        facingFront = chars.get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_FRONT
        previewSize = choosePreviewSize(chars)
    }

    private fun startDecodeLoop() {
        if (!loopStarted.compareAndSet(false, true)) return
        mainHandler.post(decodeRunnable)
    }

    @SuppressLint("MissingPermission")
    private fun openStandaloneCamera(manager: CameraManager, cameraId: String, target: Surface) {
        val thread = HandlerThread("qr-camera").apply { start() }
        cameraThread = thread
        val handler = Handler(thread.looper)
        cameraHandler = handler
        handler.post {
            if (stopped.get()) return@post
            try {
                manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (stopped.get()) {
                            runCatching { camera.close() }
                            return
                        }
                        cameraDevice = camera
                        createStandaloneSession(camera, target)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        runCatching { camera.close() }
                        cameraDevice = null
                        if (!stopped.get()) onError("扫码相机已断开")
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        runCatching { camera.close() }
                        cameraDevice = null
                        if (!stopped.get()) onError("扫码相机异常：$error")
                    }
                }, handler)
            } catch (t: Throwable) {
                Log.w(TAG, "openCamera failed", t)
                onError("打开扫码相机失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun createStandaloneSession(camera: CameraDevice, target: Surface) {
        try {
            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(target),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (stopped.get()) {
                            runCatching { session.close() }
                            return
                        }
                        captureSession = session
                        try {
                            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                            builder.addTarget(target)
                            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            builder.set(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                            )
                            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            session.setRepeatingRequest(builder.build(), null, cameraHandler)
                            mainHandler.post {
                                applyTransform()
                                startDecodeLoop()
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "start standalone preview failed", t)
                            onError("启动扫码预览失败：${t.message ?: t.javaClass.simpleName}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (!stopped.get()) onError("扫码相机配置失败")
                    }
                },
                cameraHandler,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "createStandaloneSession failed", t)
            onError("创建扫码相机会话失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun choosePreviewSize(chars: CameraCharacteristics): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
        if (sizes.isEmpty()) return Size(1280, 720)
        val maxArea = 1280L * 720L
        val fitting = sizes.filter {
            it.width >= 640 && it.height >= 480 && it.width.toLong() * it.height <= maxArea
        }
        return fitting.maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.minByOrNull { abs(it.width.toLong() * it.height - maxArea) }
            ?: Size(1280, 720)
    }

    private fun applyTransform() {
        val size = previewSize ?: return
        val viewW = textureView.width
        val viewH = textureView.height
        if (viewW <= 0 || viewH <= 0) return
        val display = runCatching {
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
        }.getOrNull()
        val rotationDegrees = when (display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val rotation = if (facingFront) {
            (sensorOrientation + rotationDegrees) % 360
        } else {
            (sensorOrientation - rotationDegrees + 360) % 360
        }
        val bw = size.width.toFloat()
        val bh = size.height.toFloat()
        val rotatedW = if (rotation == 90 || rotation == 270) bh else bw
        val rotatedH = if (rotation == 90 || rotation == 270) bw else bh
        // 铺满取景框（轻微裁切）以提高二维码有效像素密度
        val scale = max(viewW.toFloat() / rotatedW, viewH.toFloat() / rotatedH)
        val matrix = Matrix()
        matrix.postTranslate(-bw / 2f, -bh / 2f)
        matrix.postScale(scale, scale)
        matrix.postRotate(rotation.toFloat())
        matrix.postTranslate(viewW / 2f, viewH / 2f)
        textureView.setTransform(matrix)
    }

    private fun hasCameraPermission(): Boolean = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.CAMERA,
    ) == PackageManager.PERMISSION_GRANTED

    fun release() {
        if (!stopped.compareAndSet(false, true)) return
        delivered.set(true)
        mainHandler.removeCallbacksAndMessages(null)
        decodeExecutor.shutdownNow()
        runCatching { textureView.removeOnLayoutChangeListener(layoutListener) }
        runCatching { textureView.surfaceTextureListener = null }
        val s = surface
        surface = null
        if (s == null) return
        if (auxMode) {
            runCatching { attachExisting(null) }
            // 等既有相机会话在后台线程完成移除目标后再释放 Surface
            mainHandler.postDelayed({ runCatching { s.release() } }, 1000)
        } else {
            val handler = cameraHandler
            if (handler != null) {
                handler.post {
                    runCatching { captureSession?.stopRepeating() }
                    runCatching { captureSession?.close() }
                    captureSession = null
                    runCatching { cameraDevice?.close() }
                    cameraDevice = null
                    runCatching { s.release() }
                    cameraThread?.quitSafely()
                }
            } else {
                runCatching { s.release() }
                cameraThread?.quitSafely()
            }
        }
    }
}
