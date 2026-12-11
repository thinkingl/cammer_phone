package top.lizhixing.cammerphone.media

import android.annotation.SuppressLint
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Handler
import android.view.OrientationEventListener
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.core.content.ContextCompat
import top.lizhixing.cammerphone.config.CameraFacing
import top.lizhixing.cammerphone.config.VideoConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class Camera2VideoSource(
    private val context: Context,
    private val config: VideoConfig,
    private val hub: StreamHub,
    private val onLog: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onOrientationChanged: () -> Unit,
) {
    private companion object {
        const val TAG = "Camera2Source"
    }

    private val thread = HandlerThread("cammer-camera")
    private var handler: Handler? = null
    private val manager by lazy { context.getSystemService(Context.CAMERA_SERVICE) as CameraManager }
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var encoder: H264Encoder? = null
    private var renderer: GlVideoRenderer? = null
    private var cameraId: String? = null
    private var sensorOrientation = 0
    private var cameraSize: Size? = null
    private var rotation = 0
    private var outputPortrait = false
    private var frontCamera = false
    private var orientationListener: OrientationEventListener? = null
    private val orientationLatch = CountDownLatch(1)

    @Volatile
    private var deviceRotation = 0
    @Volatile
    private var opened = false
    private var orientationRestart = Runnable { }
    private var dstWidth = 0
    private var dstHeight = 0
    private val running = AtomicBoolean(false)

    @Volatile
    private var previewSurface: Surface? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onError("没有相机权限")
            running.set(false)
            return
        }
        val calibRotation = config.rotationFor(config.facing == CameraFacing.FRONT)
        if (calibRotation < 0) {
            orientationRestart = Runnable {
                if (running.get() && config.rotationFor(config.facing == CameraFacing.FRONT) < 0) onOrientationChanged()
            }
            orientationListener = object : OrientationEventListener(context) {
                override fun onOrientationChanged(orientation: Int) {
                    if (orientation == ORIENTATION_UNKNOWN) return
                    val next = when {
                        orientation >= 315 || orientation < 45 -> 0
                        orientation < 135 -> 90
                        orientation < 225 -> 180
                        else -> 270
                    }
                    if (next != deviceRotation) {
                        deviceRotation = next
                        orientationLatch.countDown()
                        if (opened) {
                            // 旋转过程中会连续变化，稳定 600ms 后再重启管线
                            handler?.removeCallbacks(orientationRestart)
                            handler?.postDelayed(orientationRestart, 600)
                        }
                    }
                }
            }.also { runCatching { it.enable() } }
        }
        thread.start()
        handler = Handler(thread.looper)
        handler?.post { openCamera() }
    }

    fun setPreviewSurface(surface: Surface?) {
        previewSurface = surface
        renderer?.setPreviewSurface(surface)
    }

    fun requestKeyFrame() {
        encoder?.requestKeyFrame()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        try {
            val wantFront = config.facing == CameraFacing.FRONT
            frontCamera = wantFront
            val id = manager.cameraIdList.firstOrNull { id ->
                val facing = manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING)
                facing == if (wantFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()
            if (id == null) {
                onError("没有可用摄像头")
                return
            }
            cameraId = id
            val chars = manager.getCameraCharacteristics(id)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val calibRotation = config.rotationFor(wantFront)
            if (calibRotation < 0) {
                runCatching { orientationLatch.await(800, TimeUnit.MILLISECONDS) }
            }
            val resolvable = H264Encoder.resolveSize(config.width, config.height)
            val targetW = resolvable.first
            val targetH = resolvable.second
            if (targetW != config.width || targetH != config.height) {
                onLog("编码器不支持 ${config.width}x${config.height}，使用 ${targetW}x${targetH}")
            }
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val size = chooseSize(map, targetW, targetH)
                ?: run {
                    onError("摄像头不支持 ${config.width}x${config.height}")
                    return
                }
            cameraSize = size
            // 输出方向跟随设备重力方向；旋转角用于把内容转正。
            // 注意：Camera2 的 SurfaceTexture transform 在部分 ROM 上已经包含 90° 旋转，
            // 因此自动模式在这里额外抵消 -90°，避免预览被再转 90°。
            outputPortrait = if (config.rotation >= 0) {
                config.rotation % 180 != 0
            } else {
                deviceRotation == 0 || deviceRotation == 180
            }
            val rawRotation = if (wantFront) {
                (sensorOrientation + deviceRotation) % 360
            } else {
                (sensorOrientation - deviceRotation + 360) % 360
            }
            rotation = if (calibRotation >= 0) calibRotation else rawRotation
            // 输出分辨率严格使用配置值，不跟随设备方向自动交换宽高。
            dstWidth = targetW
            dstHeight = targetH
            val previewW = if (outputPortrait) size.height else size.width
            val previewH = if (outputPortrait) size.width else size.height
            hub.previewWidth = previewW
            hub.previewHeight = previewH
            hub.previewAspect = previewW.toFloat() / previewH
            hub.rotationDeg = rotation
            onLog("相机 $id ${size.width}x${size.height} 旋转 $rotation° -> ${dstWidth}x${dstHeight}")

            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!running.get()) {
                        camera.close()
                        return
                    }
                    device = camera
                    opened = true
                    setupPipeline()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    onLog("相机断开")
                    camera.close()
                    device = null
                    onError("相机断开连接")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    device = null
                    onError("相机错误码 $error")
                }
            }, handler)
        } catch (t: Throwable) {
            Log.e(TAG, "openCamera failed", t)
            onError("打开相机失败: ${t.message}")
        }
    }

    private fun setupPipeline() {
        try {
            val enc = H264Encoder(
                width = dstWidth,
                height = dstHeight,
                fps = config.fps,
                bitrateKbps = config.bitrateKbps,
                keyFrameIntervalSec = config.keyFrameIntervalSec,
                onConfig = { hub.videoConfig = it },
                onFrame = { hub.publish(it) },
                onError = onError,
            )
            encoder = enc
            enc.start()
            hub.keyFrameRequester = { enc.requestKeyFrame() }

            val gl = GlVideoRenderer(
                encoderSurface = enc.inputSurface,
                srcWidth = cameraSize!!.width,
                srcHeight = cameraSize!!.height,
                dstWidth = dstWidth,
                dstHeight = dstHeight,
                rotationDeg = rotation,
                mirror = config.mirrorFor(frontCamera),
                crop = config.crop,
                imageAspect = if (outputPortrait) {
                    cameraSize!!.height.toFloat() / cameraSize!!.width
                } else {
                    cameraSize!!.width.toFloat() / cameraSize!!.height
                },
                onReady = { _: SurfaceTexture, surface: Surface ->
                    handler?.post { createSession(surface) }
                },
                onError = onError,
            )
            renderer = gl
            gl.setPreviewSurface(previewSurface)
            gl.start()
        } catch (t: Throwable) {
            Log.e(TAG, "setupPipeline failed", t)
            onError("编码管线初始化失败: ${t.message}")
        }
    }

    private fun createSession(inputSurface: Surface) {
        val d = device ?: return
        try {
            @Suppress("DEPRECATION")
            d.createCaptureSession(listOf(inputSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!running.get()) {
                        s.close()
                        return
                    }
                    session = s
                    startPreview(s, inputSurface)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    onError("创建相机会话失败")
                }
            }, handler)
        } catch (t: Throwable) {
            Log.e(TAG, "createSession failed", t)
            onError("创建相机会话失败: ${t.message}")
        }
    }

    private fun startPreview(s: CameraCaptureSession, inputSurface: Surface) {
        val d = device ?: return
        try {
            val builder = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(inputSurface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                chooseFpsRange()?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            }
            s.setRepeatingRequest(builder.build(), null, handler)
            onLog("推流管线已启动")
        } catch (t: Throwable) {
            Log.e(TAG, "startPreview failed", t)
            onError("启动预览失败: ${t.message}")
        }
    }

    private fun chooseFpsRange(): Range<Int>? {
        val chars = try {
            manager.getCameraCharacteristics(cameraId ?: return null)
        } catch (_: Throwable) {
            return null
        }
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        ranges.firstOrNull { it.lower == config.fps && it.upper == config.fps }?.let { return it }
        return ranges.filter { it.upper >= config.fps && it.lower <= config.fps }
            .minByOrNull { (it.upper - it.lower) + abs(config.fps - it.upper) }
    }

    private fun chooseSize(map: StreamConfigurationMap?, w: Int, h: Int): Size? {
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: return null
        if (sizes.isEmpty()) return null
        val targetArea = w.toLong() * h
        // 优先使用传感器原生 4:3 输出，再由 GL 按目标比例裁切/拉伸；
        // 直接用 16:9 输出在部分机型上会被 HAL 拉伸，造成画面变形。
        val nativeAspect = 4f / 3f
        val candidates = sizes.filter {
            val area = it.width.toLong() * it.height
            area >= targetArea * 7 / 10 && area <= targetArea * 25 / 10
        }
        val native = candidates.filter {
            abs(it.width.toFloat() / it.height - nativeAspect) < 0.05f
        }
        if (native.isNotEmpty()) {
            return native.minByOrNull { abs(it.width.toLong() * it.height - targetArea) }
        }
        // 没有 4:3 时退回最接近目标比例的尺寸
        val targetAspect = w.toFloat() / h
        return sizes.minByOrNull {
            abs(it.width.toFloat() / it.height - targetAspect) * 1000f +
                abs(it.width.toLong() * it.height - targetArea).toFloat() / targetArea
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null
        runCatching { device?.close() }
        device = null
        renderer?.release()
        renderer = null
        runCatching { Thread.sleep(120) }
        encoder?.stop()
        encoder = null
        opened = false
        orientationListener?.disable()
        orientationListener = null
        handler?.removeCallbacks(orientationRestart)
        handler?.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }
}
