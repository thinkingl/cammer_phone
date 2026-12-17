package top.lizhixing.cammerphone.qr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 二维码扫码控制器：只消费相机采集帧，不依赖 TextureView 预览位图。
 *
 * - 推流/录像中：订阅既有相机的常驻 YUV 分析流，直接解码原始采集帧；
 *   不重开相机、不改 capture session、不经过 OSD/性能面板，不中断推流/录像。
 * - 未推流/录像：独立打开后置相机 + ImageReader YUV 帧。
 * 预览画面由 Y 平面按显示方向旋转并降采样为灰度 Bitmap 提供给界面。
 */
class QrScannerController(
    private val context: Context,
    private val existingPipelineFront: Boolean?,
    private val attachExistingListener: (((Image) -> Unit)?) -> Boolean,
    private val onPreview: (Bitmap) -> Unit,
    private val onDecoded: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private companion object {
        const val TAG = "QrScanner"
        const val PREVIEW_INTERVAL_MS = 100L
        const val DECODE_INTERVAL_MS = 120L
        const val PREVIEW_MAX_DIM = 480
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val decodeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "qr-decode").apply { isDaemon = true }
    }
    private val decodeBusy = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val delivered = AtomicBoolean(false)

    private var auxMode = false
    private var sensorOrientation = 90
    private var facingFront = false
    private var displayDegrees = 0
    private var lastPreviewAt = 0L
    private var lastDecodeAt = 0L

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private val existingListener: (Image) -> Unit = { image -> handleImage(image) }

    fun start() {
        if (stopped.get()) return
        if (!hasCameraPermission()) {
            onError("未授予相机权限，无法扫码")
            return
        }
        val manager = runCatching {
            context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        }.getOrNull() ?: run {
            onError("相机服务不可用")
            return
        }
        displayDegrees = currentDisplayDegrees()
        if (existingPipelineFront != null) {
            val attached = runCatching { attachExistingListener(existingListener) }.getOrDefault(false)
            if (attached) {
                auxMode = true
                val facing = if (existingPipelineFront) {
                    CameraCharacteristics.LENS_FACING_FRONT
                } else {
                    CameraCharacteristics.LENS_FACING_BACK
                }
                findCamera(manager, facing)?.let { applyCameraOrientation(it.second) }
                Log.i(TAG, "using existing camera capture frames (front=$existingPipelineFront)")
                return
            }
        }
        openStandaloneCamera(manager)
    }

    private fun currentDisplayDegrees(): Int {
        val display = runCatching {
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
        }.getOrNull()
        return when (display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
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

    private fun applyCameraOrientation(chars: CameraCharacteristics) {
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        facingFront = chars.get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_FRONT
    }

    private fun chooseAnalysisSize(chars: CameraCharacteristics): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
        if (sizes.isEmpty()) return Size(1280, 720)
        val maxArea = 1280L * 720L
        val fitting = sizes.filter {
            it.width >= 640 && it.height >= 480 && it.width.toLong() * it.height <= maxArea
        }
        return fitting.maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.minByOrNull { abs(it.width.toLong() * it.height - maxArea) }
            ?: Size(1280, 720)
    }

    @SuppressLint("MissingPermission")
    private fun openStandaloneCamera(manager: CameraManager) {
        val selected = findCamera(manager, CameraCharacteristics.LENS_FACING_BACK) ?: run {
            onError("没有可用摄像头")
            return
        }
        applyCameraOrientation(selected.second)
        val size = chooseAnalysisSize(selected.second)
        val reader = try {
            ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
        } catch (t: Throwable) {
            Log.w(TAG, "create ImageReader failed", t)
            onError("初始化扫码图像流失败：${t.message ?: t.javaClass.simpleName}")
            return
        }
        imageReader = reader
        val thread = HandlerThread("qr-camera").apply { start() }
        cameraThread = thread
        val handler = Handler(thread.looper)
        cameraHandler = handler
        reader.setOnImageAvailableListener({ r ->
            if (stopped.get() || delivered.get()) return@setOnImageAvailableListener
            val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                handleImage(image)
            } catch (t: Throwable) {
                Log.w(TAG, "handle image failed", t)
            } finally {
                runCatching { image.close() }
            }
        }, handler)
        handler.post {
            if (stopped.get()) return@post
            try {
                manager.openCamera(selected.first, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (stopped.get()) {
                            runCatching { camera.close() }
                            return
                        }
                        cameraDevice = camera
                        createSession(camera, reader)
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

    private fun createSession(camera: CameraDevice, reader: ImageReader) {
        try {
            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (stopped.get()) {
                            runCatching { session.close() }
                            return
                        }
                        captureSession = session
                        try {
                            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                            builder.addTarget(reader.surface)
                            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            builder.set(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                            )
                            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            session.setRepeatingRequest(builder.build(), null, cameraHandler)
                        } catch (t: Throwable) {
                            Log.w(TAG, "start standalone capture failed", t)
                            onError("启动扫码相机失败：${t.message ?: t.javaClass.simpleName}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (!stopped.get()) onError("扫码相机配置失败")
                    }
                },
                cameraHandler,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "createSession failed", t)
            onError("创建扫码相机会话失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** 由相机线程回调（既有管线分析流或独立 ImageReader 均调用）。 */
    private fun handleImage(image: Image) {
        if (stopped.get() || delivered.get()) return
        val now = SystemClock.elapsedRealtime()
        val wantPreview = now - lastPreviewAt >= PREVIEW_INTERVAL_MS
        val wantDecode = now - lastDecodeAt >= DECODE_INTERVAL_MS && !decodeBusy.get()
        if (!wantPreview && !wantDecode) return
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return
        val plane = image.planes[0]
        val rowStride = plane.rowStride
        val buffer = plane.buffer
        val luma = ByteArray(width * height)
        val row = ByteArray(width)
        for (y in 0 until height) {
            val offset = y * rowStride
            if (offset + width > buffer.limit()) break
            buffer.position(offset)
            buffer.get(row, 0, width)
            System.arraycopy(row, 0, luma, y * width, width)
        }
        if (wantPreview) {
            lastPreviewAt = now
            val rotation = previewRotation()
            val bitmap = createPreviewBitmap(luma, width, height, rotation)
            mainHandler.post {
                if (!stopped.get()) onPreview(bitmap)
            }
        }
        if (wantDecode && decodeBusy.compareAndSet(false, true)) {
            lastDecodeAt = now
            decodeExecutor.execute {
                try {
                    deliver(QrImageDecoder.decodeLumaAutoRotate(luma, width, height))
                } catch (t: Throwable) {
                    Log.w(TAG, "decode camera frame failed", t)
                } finally {
                    decodeBusy.set(false)
                }
            }
        }
    }

    private fun deliver(text: String?) {
        if (text == null || stopped.get()) return
        if (delivered.compareAndSet(false, true)) {
            mainHandler.post {
                if (!stopped.get()) onDecoded(text)
            }
        }
    }

    /** 原始 Y 平面转正需顺时针旋转的角度。 */
    private fun previewRotation(): Int =
        if (facingFront) {
            (sensorOrientation + displayDegrees) % 360
        } else {
            (sensorOrientation - displayDegrees + 360) % 360
        }

    /**
     * Y 平面按顺时针 rotation 旋转并降采样为灰度预览 Bitmap。
     * rotation 取 0/90/180/270；由控制器处理后旋转，不依赖 View 变换。
     */
    private fun createPreviewBitmap(
        luma: ByteArray,
        width: Int,
        height: Int,
        rotation: Int,
    ): Bitmap {
        val rotW = if (rotation == 90 || rotation == 270) height else width
        val rotH = if (rotation == 90 || rotation == 270) width else height
        val scale = min(1f, PREVIEW_MAX_DIM.toFloat() / max(rotW, rotH))
        val outW = (rotW * scale).toInt().coerceAtLeast(1)
        val outH = (rotH * scale).toInt().coerceAtLeast(1)
        val pixels = IntArray(outW * outH)
        for (py in 0 until outH) {
            val ry = (py.toLong() * rotH / outH).toInt().coerceIn(0, rotH - 1)
            for (px in 0 until outW) {
                val rx = (px.toLong() * rotW / outW).toInt().coerceIn(0, rotW - 1)
                val sx: Int
                val sy: Int
                when (rotation) {
                    90 -> {
                        sx = ry
                        sy = height - 1 - rx
                    }
                    180 -> {
                        sx = width - 1 - rx
                        sy = height - 1 - ry
                    }
                    270 -> {
                        sx = width - 1 - ry
                        sy = rx
                    }
                    else -> {
                        sx = rx
                        sy = ry
                    }
                }
                val v = luma[sy * width + sx].toInt() and 0xFF
                pixels[py * outW + px] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        return Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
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
        if (auxMode) {
            runCatching { attachExistingListener(null) }
            return
        }
        val handler = cameraHandler
        val cleanup = Runnable {
            runCatching { imageReader?.setOnImageAvailableListener(null, null) }
            runCatching { captureSession?.stopRepeating() }
            runCatching { captureSession?.close() }
            captureSession = null
            runCatching { imageReader?.close() }
            imageReader = null
            runCatching { cameraDevice?.close() }
            cameraDevice = null
            cameraThread?.quitSafely()
        }
        if (handler != null) {
            handler.post(cleanup)
        } else {
            cleanup.run()
        }
    }
}
