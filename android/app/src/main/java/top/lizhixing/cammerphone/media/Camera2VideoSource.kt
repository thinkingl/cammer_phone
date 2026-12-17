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
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.view.OrientationEventListener
import android.view.WindowManager
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.core.content.ContextCompat
import top.lizhixing.cammerphone.config.CameraFacing
import top.lizhixing.cammerphone.config.CameraProfiles
import top.lizhixing.cammerphone.config.VideoConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class Camera2VideoSource(
    private val context: Context,
    config: VideoConfig,
    osdEnabled: Boolean = false,
    osdLine1: String = "",
    osdPerfEnabled: Boolean = false,
    private val hub: StreamHub,
    private val onLog: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onPreviewGeometryChanged: () -> Unit,
) {
    private companion object {
        const val TAG = "Camera2Source"
    }

    @Volatile
    private var config: VideoConfig = config
    @Volatile
    private var osdEnabled: Boolean = osdEnabled
    @Volatile
    private var osdLine1: String = osdLine1
    @Volatile
    private var osdPerfEnabled: Boolean = osdPerfEnabled
    @Volatile
    private var lastPerf: PerfMetrics? = null

    private val thread = HandlerThread("cammer-camera")
    private var handler: Handler? = null
    private val manager by lazy { context.getSystemService(Context.CAMERA_SERVICE) as CameraManager }
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var encoder: H264Encoder? = null
    private var renderer: GlVideoRenderer? = null
    /** 整个推流生命周期共享；切换分辨率重建编码器时视频 PTS 连续。 */
    private val ptsClock = PtsClock()
    /** 启动过程中收到编码参数修改时，等首条管线建好后再应用。 */
    @Volatile
    private var pendingVideo: VideoConfig? = null
    private var cameraId: String? = null
    private var sensorOrientation = 0
    private var cameraSize: Size? = null
    private var encoderFps = if (config.fps > 0) config.fps else 30
    private var activeFpsRange: Range<Int>? = null
    private var rotation = 0
    private var outputPortrait = false
    private var frontCamera = false
    private var orientationListener: OrientationEventListener? = null
    private var displayManager: DisplayManager? = null
    private val orientationLatch = CountDownLatch(1)
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (!opened) return
            handler?.removeCallbacks(orientationApply)
            handler?.postDelayed(orientationApply, 200)
        }
    }

    @Volatile
    private var deviceRotation = 0
    @Volatile
    private var opened = false
    private var orientationApply = Runnable { }
    private var dstWidth = 0
    private var dstHeight = 0
    private val running = AtomicBoolean(false)

    @Volatile
    private var previewSurface: Surface? = null

    /**
     * 常驻低分辨率 YUV 分析流：用于在推流/录像期间直接读取相机采集帧（例如扫码），
     * 不需要重建 capture session，也不会打断编码/推流。
     */
    private var analysisReader: ImageReader? = null
    private var retiringAnalysisReader: ImageReader? = null
    private var sessionGeneration = 0
    @Volatile
    private var analysisFrameListener: ((Image) -> Unit)? = null

    /** GL 渲染器交给 Camera2 的输出 Surface；切换摄像头时复用。 */
    private var inputSurface: Surface? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onError("没有相机权限")
            running.set(false)
            return
        }
        orientationApply = Runnable {
            if (running.get()) applyOrientation()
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
                        if (opened && config.rotation < 0) {
                            // 只更新 GL 旋转/裁切，不重启编码器和推流
                            handler?.removeCallbacks(orientationApply)
                            handler?.postDelayed(orientationApply, 300)
                        }
                    }
                }
            }.also { runCatching { it.enable() } }
        thread.start()
        handler = Handler(thread.looper)
        displayManager = runCatching {
            context.getSystemService(DisplayManager::class.java)
        }.getOrNull()
        displayManager?.registerDisplayListener(displayListener, handler)
        handler?.post { openCamera() }
    }

    fun setPreviewSurface(surface: Surface?) {
        previewSurface = surface
        renderer?.setPreviewSurface(surface)
    }

    /**
     * 设置/清除原始相机采集帧监听（按需附加 YUV ImageReader 分析流，不经过 OSD/GL）。
     * 只在扫码期间重建一次 capture session，平时不增加相机输出负担。
     */
    fun setAnalysisFrameListener(listener: ((Image) -> Unit)?) {
        analysisFrameListener = listener
        handler?.post { updateAnalysisStream() }
    }

    fun requestKeyFrame() {
        encoder?.requestKeyFrame()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(reusePipeline: Boolean = false) {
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
            runCatching { orientationLatch.await(800, TimeUnit.MILLISECONDS) }
            activeFpsRange = chooseFpsRange()
            encoderFps = resolveEncoderFps(activeFpsRange)
            val resolvable = H264Encoder.resolveSize(config.width, config.height)
            val targetW = resolvable.first
            val targetH = resolvable.second
            if (targetW != config.width || targetH != config.height) {
                onLog("编码器不支持 ${config.width}x${config.height}，使用 ${targetW}x${targetH}")
            }
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            runCatching {
                val sizes = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)
                    ?.sortedByDescending { it.width.toLong() * it.height }
                    ?.take(20)
                    ?.joinToString { "${it.width}x${it.height}" }
                Log.i(TAG, "camera sizes=$sizes")
            }
            val size = chooseSize(map, targetW, targetH)
                ?: run {
                    onError("摄像头不支持 ${config.width}x${config.height}")
                    return
                }
            cameraSize = size
            // 输出方向由最终旋转角决定：θ%180==90 时内容是竖版。
            rotation = desiredRotation(wantFront)
            outputPortrait = desiredPortrait(rotation)
            logOrientation(rotation, targetW, targetH)
            // 输出分辨率严格使用配置值，不跟随设备方向自动交换宽高。
            dstWidth = targetW
            dstHeight = targetH
            publishGeometry(size)
            onLog(
                "相机 $id ${size.width}x${size.height} 旋转 $rotation° " +
                    "帧率${if (config.fps == VideoConfig.FPS_AUTO) "Auto" else config.fps.toString()}" +
                    "(${encoderFps}fps) -> ${dstWidth}x${dstHeight}"
            )

            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!running.get()) {
                        camera.close()
                        return
                    }
                    device = camera
                    opened = true
                    // display rotation 可能在 openCamera() 之后才稳定，
                    // 首帧前用当前值再算一次，避免启动瞬间方向错误。
                    rotation = desiredRotation(frontCamera)
                    outputPortrait = desiredPortrait(rotation)
                    publishGeometry(size)
                    logOrientation(rotation, dstWidth, dstHeight)
                    val surface = inputSurface
                    if (reusePipeline && surface != null && renderer != null) {
                        renderer?.updateSourceSize(size.width, size.height)
                        renderer?.updateTransform(
                            rotationDeg = rotation,
                            mirror = config.mirrorFor(wantFront),
                            fillMode = config.fillMode,
                            imageAspect = contentAspect(size, outputPortrait),
                        )
                        encoder?.requestKeyFrame()
                        createSession(surface)
                    } else {
                        // 没有可复用的管线时，确保旧编码器不泄漏
                        if (encoder != null) {
                            runCatching { encoder?.stop() }
                            encoder = null
                        }
                        setupPipeline()
                    }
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

    /**
     * 运行中切换前后摄像头：只重开相机和 capture session，
     * 编码器、GL 渲染器、RTSP/GB28181 会话全部保持不动。
     */
    fun switchCamera(video: VideoConfig) {
        if (!running.get()) return
        handler?.post {
            if (!running.get()) return@post
            if (video.facing == config.facing && renderer != null) {
                config = video
                applyOrientation()
                return@post
            }
            config = video
            onLog("切换摄像头：${video.facing.label}（推流不中断）")
            runCatching { session?.stopRepeating() }
            runCatching { session?.close() }
            session = null
            runCatching { device?.close() }
            device = null
            opened = false
            openCamera(reusePipeline = true)
        }
    }

    /** 运行中修改 OSD，不重建编码器、不重连推流。 */
    fun updateOsd(enabled: Boolean, line1: String, perfEnabled: Boolean) {
        osdEnabled = enabled
        osdLine1 = line1
        osdPerfEnabled = perfEnabled
        renderer?.updateOsd(enabled, line1, perfEnabled)
    }

    /** 每秒推送一次性能指标；只更新右上角小纹理。 */
    fun updatePerf(metrics: PerfMetrics) {
        lastPerf = metrics
        renderer?.updatePerf(metrics)
    }

    /** 只改画面几何（旋转/镜像/填充），不重建编码器、不重连推流。 */
    fun applyVideoConfig(video: VideoConfig) {
        handler?.post {
            config = video
            applyOrientation()
        }
    }

    /**
     * 运行中修改编码参数（分辨率/帧率/码率/GOP）：只重建编码器和 GL 输出，
     * 相机设备、预览和 RTSP/GB28181 会话保持不动，不重新推流/注册。
     */
    fun reconfigureEncoder(video: VideoConfig) {
        if (!running.get()) return
        handler?.post {
            if (!running.get()) return@post
            val old = config
            config = video
            // 首次打开的相机/管线还没就绪：先记下来，onReady 后再应用。
            if (encoder == null || renderer == null) {
                pendingVideo = video
                return@post
            }
            pendingVideo = null
            if (!old.requiresEncoderRestart(video)) {
                applyOrientation()
                return@post
            }
            val onlyBitrate = old.onlyBitrateChanged(video)
            if (onlyBitrate) {
                encoder?.setBitrate(video.bitrateKbps)
                onLog("编码码率 ${video.bitrateKbps}kbps（推流不中断）")
                return@post
            }
            val facingChanged = old.facing != video.facing
            onLog(
                "切换编码 ${video.width}x${video.height}@${video.fps} " +
                    "${video.bitrateKbps}kbps（推流不中断）",
            )
            teardownPipeline()
            if (facingChanged) {
                runCatching { device?.close() }
                device = null
                opened = false
                openCamera(reusePipeline = false)
                return@post
            }
            val id = cameraId ?: return@post
            val chars = manager.getCameraCharacteristics(id)
            val resolvable = H264Encoder.resolveSize(video.width, video.height)
            if (resolvable.first != video.width || resolvable.second != video.height) {
                onLog("编码器不支持 ${video.width}x${video.height}，使用 ${resolvable.first}x${resolvable.second}")
            }
            dstWidth = resolvable.first
            dstHeight = resolvable.second
            rotation = desiredRotation(frontCamera)
            outputPortrait = desiredPortrait(rotation)
            activeFpsRange = chooseFpsRange()
            encoderFps = resolveEncoderFps(activeFpsRange)
            logOrientation(rotation, dstWidth, dstHeight)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val size = chooseSize(map, dstWidth, dstHeight) ?: cameraSize ?: return@post
            cameraSize = size
            publishGeometry(size)
            onLog("采集 ${size.width}x${size.height} -> 编码 ${dstWidth}x${dstHeight}")
            setupPipeline()
        }
    }

    /** 关闭采集会话和旧编码/GL 管线，但保持相机设备和推流连接。 */
    private fun teardownPipeline() {
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null
        renderer?.releaseBlocking()
        renderer = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        encoder?.stop()
        encoder = null
    }

    /**
     * 旋转手机 / 改校准角度 / 改填充方式后调用。
     * 编码器、编码参数、RTSP/GB28181 连接全部保持不动，只更新 GL 变换和 viewport。
     */
    private fun applyOrientation() {
        if (!running.get() || !opened) return
        val size = cameraSize ?: return
        val nextRotation = desiredRotation(frontCamera)
        val portrait = desiredPortrait(nextRotation)
        val changed = portrait != outputPortrait || nextRotation != rotation
        outputPortrait = portrait
        rotation = nextRotation
        publishGeometry(size)
        renderer?.updateTransform(
            rotationDeg = nextRotation,
            mirror = config.mirrorFor(frontCamera),
            fillMode = config.fillMode,
            imageAspect = contentAspect(size, portrait),
        )
        if (changed) {
            onLog("画面方向 $nextRotation°，输出 ${dstWidth}x${dstHeight} 不变，推流不中断")
        }
    }

    /**
     * 内容是否竖版由最终旋转角决定。这样 90°/270° 校准偏移也能正确翻转宽高比，
     * 而不是继续沿用设备本身的横竖方向。
     */
    private fun desiredPortrait(rotationDeg: Int): Boolean =
        VideoRotation.isPortrait(rotationDeg)

    private fun desiredRotation(wantFront: Boolean): Int {
        if (wantFront) {
            return VideoRotation.front(
                sensorOrientation = sensorOrientation,
                rotation = deviceRotation,
                mirror = config.mirrorFor(true),
                offset = config.offsetFor(true),
            )
        }
        // 手机跟随物理方向；平板 pivot 不改变物理角度，后摄跟随 display。
        val rearSource = if (CameraProfiles.rearUsesDisplayRotation) {
            displayRotationDegrees()
        } else {
            deviceRotation
        }
        return VideoRotation.rear(
            sensorOrientation = sensorOrientation,
            rotation = rearSource,
            sign = CameraProfiles.rearRotationSign,
            offset = config.offsetFor(false),
        )
    }

    private fun contentAspect(size: Size, portrait: Boolean): Float =
        if (portrait) size.height.toFloat() / size.width else size.width.toFloat() / size.height

    private fun publishGeometry(size: Size) {
        val previewW = if (outputPortrait) size.height else size.width
        val previewH = if (outputPortrait) size.width else size.height
        hub.previewWidth = previewW
        hub.previewHeight = previewH
        hub.previewAspect = previewW.toFloat() / previewH
        hub.rotationDeg = rotation
        onPreviewGeometryChanged()
    }

    private fun setupPipeline() {
        try {
            val enc = H264Encoder(
                width = dstWidth,
                height = dstHeight,
                fps = encoderFps,
                bitrateKbps = config.bitrateKbps,
                keyFrameIntervalSec = config.keyFrameIntervalSec,
                ptsClock = ptsClock,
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
                fillMode = config.fillMode,
                imageAspect = contentAspect(cameraSize!!, outputPortrait),
                onReady = { _: SurfaceTexture, surface: Surface ->
                    inputSurface = surface
                    handler?.post {
                        createSession(surface)
                        pendingVideo?.let { pending ->
                            pendingVideo = null
                            reconfigureEncoder(pending)
                        }
                    }
                },
                onError = onError,
                osdEnabled = osdEnabled,
                osdLine1 = osdLine1,
                perfEnabled = osdPerfEnabled,
            )
            renderer = gl
            gl.setPreviewSurface(previewSurface)
            gl.start()
            lastPerf?.let { gl.updatePerf(it) }
        } catch (t: Throwable) {
            Log.e(TAG, "setupPipeline failed", t)
            onError("编码管线初始化失败: ${t.message}")
        }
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

    private fun createAnalysisReader(): ImageReader? {
        val id = cameraId
        val chars = runCatching { manager.getCameraCharacteristics(id ?: return null) }.getOrNull()
        val size = chars?.let { chooseAnalysisSize(it) } ?: Size(1280, 720)
        return runCatching {
            ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also { reader ->
                reader.setOnImageAvailableListener({ r -> handleAnalysisImage(r) }, handler)
            }
        }.onFailure {
            Log.w(TAG, "create analysis reader ${size.width}x${size.height} failed", it)
        }.getOrNull()
    }

    private fun updateAnalysisStream() {
        if (!running.get() || !opened) return
        val input = inputSurface ?: return
        val wanted = analysisFrameListener != null
        if (wanted) {
            if (analysisReader != null) return
            analysisReader = createAnalysisReader() ?: return
            Log.i(TAG, "attach analysis stream ${analysisReader?.width}x${analysisReader?.height}")
            createSession(input)
        } else {
            val reader = analysisReader ?: return
            analysisReader = null
            retiringAnalysisReader = reader
            Log.i(TAG, "detach analysis stream")
            createSession(input)
        }
    }

    private fun handleAnalysisImage(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            analysisFrameListener?.invoke(image)
        } catch (t: Throwable) {
            Log.w(TAG, "analysis frame listener failed", t)
        } finally {
            runCatching { image.close() }
        }
    }

    private fun captureTargets(inputSurface: Surface): List<Surface> = buildList {
        add(inputSurface)
        analysisReader?.let { reader ->
            runCatching { reader.surface }.getOrNull()?.let { add(it) }
        }
    }

    private fun closeRetiringAnalysisReader() {
        val reader = retiringAnalysisReader ?: return
        retiringAnalysisReader = null
        runCatching { reader.setOnImageAvailableListener(null, null) }
        runCatching { reader.close() }
    }

    private fun createSession(inputSurface: Surface) {
        val d = device ?: return
        if (analysisFrameListener != null && analysisReader == null) {
            analysisReader = createAnalysisReader() ?: return
        }
        val old = session
        session = null
        runCatching { old?.stopRepeating() }
        runCatching { old?.close() }
        val generation = ++sessionGeneration
        try {
            @Suppress("DEPRECATION")
            d.createCaptureSession(captureTargets(inputSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!running.get() || generation != sessionGeneration) {
                        runCatching { s.close() }
                        return
                    }
                    session = s
                    closeRetiringAnalysisReader()
                    startPreview(s, inputSurface)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (generation != sessionGeneration || !running.get()) return
                    closeRetiringAnalysisReader()
                    // 多输出流失败时退回仅编码器 target，优先保证推流/录像不中断
                    val failedReader = analysisReader
                    if (failedReader != null) {
                        analysisReader = null
                        runCatching { failedReader.setOnImageAvailableListener(null, null) }
                        runCatching { failedReader.close() }
                        Log.w(TAG, "capture session with analysis stream failed, retry encoder only")
                        createSession(inputSurface)
                    } else {
                        onError("创建相机会话失败")
                    }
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
                captureTargets(inputSurface).forEach { addTarget(it) }
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                activeFpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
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

        if (config.fps == VideoConfig.FPS_AUTO) {
            val maxUpper = ranges.maxOfOrNull { it.upper } ?: return null
            val fixed = ranges.firstOrNull { it.lower == maxUpper && it.upper == maxUpper }
            val chosen = fixed ?: ranges.filter { it.upper == maxUpper }
                .minByOrNull { it.upper - it.lower }
            Log.i(TAG, "fps target=Auto -> ${chosen?.lower}-${chosen?.upper} (max $maxUpper)")
            return chosen
        }

        // 1. 优先精确的固定帧率，例如 30,30
        ranges.firstOrNull { it.lower == config.fps && it.upper == config.fps }?.let {
            Log.i(TAG, "fps target=${config.fps} -> ${it.lower}-${it.upper} (fixed)")
            return it
        }
        // 2. 没有精确值时，优先选择 ±2fps 内的固定帧率。
        //    这台机器没有 25,25，只有 24,24；25fps 会稳定落到 24fps，
        //    比落到 8-30 可变范围后实际只有 22fps 更接近目标。
        val nearestFixed = ranges
            .filter { it.lower == it.upper }
            .minByOrNull { abs(it.upper - config.fps) }
        if (nearestFixed != null && abs(nearestFixed.upper - config.fps) <= 2) {
            Log.i(
                TAG,
                "fps target=${config.fps} unsupported, use fixed " +
                    "${nearestFixed.lower}-${nearestFixed.upper}",
            )
            return nearestFixed
        }
        // 3. 最后才退回包含目标值的可变范围。
        val chosen = ranges.filter { it.upper >= config.fps && it.lower <= config.fps }
            .minByOrNull { (it.upper - it.lower) + abs(config.fps - it.upper) }
        Log.i(
            TAG,
            "fps target=${config.fps} -> " +
                (chosen?.let { "${it.lower}-${it.upper} (variable)" } ?: "none"),
        )
        return chosen
    }

    private fun resolveEncoderFps(range: Range<Int>?): Int =
        if (config.fps == VideoConfig.FPS_AUTO) (range?.upper ?: 30) else config.fps

    private fun displayRotationDegrees(): Int {
        val display = runCatching {
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
        }.getOrNull() ?: return 0
        return when (display.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun naturalLandscape(): Boolean {
        val display = runCatching {
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
        }.getOrNull() ?: return false
        val mode = runCatching { display.mode }.getOrNull() ?: return false
        return mode.physicalWidth > mode.physicalHeight
    }

    private fun logOrientation(rotationDeg: Int, dstW: Int, dstH: Int) {
        val front = config.facing == CameraFacing.FRONT
        Log.i(
            TAG,
            "orientation sensor=$sensorOrientation device=$deviceRotation " +
                "display=${displayRotationDegrees()} " +
                "rearSource=${if (CameraProfiles.rearUsesDisplayRotation) "display" else "device"} " +
                "sign=${CameraProfiles.rearRotationSign} " +
                "manual=${config.rotationFor(front)} offset=${config.offsetFor(front)} " +
                "mirror=${config.mirrorFor(front)} -> $rotationDeg (out ${dstW}x$dstH)",
        )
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
        pendingVideo = null
        sessionGeneration++
        analysisFrameListener = null
        closeRetiringAnalysisReader()
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null
        runCatching { device?.close() }
        device = null
        runCatching { analysisReader?.setOnImageAvailableListener(null, null) }
        runCatching { analysisReader?.close() }
        analysisReader = null
        renderer?.release()
        renderer = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { Thread.sleep(120) }
        encoder?.stop()
        encoder = null
        opened = false
        orientationListener?.disable()
        orientationListener = null
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        displayManager = null
        handler?.removeCallbacks(orientationApply)
        handler?.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }
}
