package top.lizhixing.cammerphone.stream

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import top.lizhixing.cammerphone.config.AppConfig
import top.lizhixing.cammerphone.media.AacEncoder
import top.lizhixing.cammerphone.media.Camera2VideoSource
import top.lizhixing.cammerphone.media.StreamHub
import top.lizhixing.cammerphone.protocol.RtspPushClient
import top.lizhixing.cammerphone.protocol.gb28181.Gb28181Client
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class StreamEngine(private val context: Context) {
    private val _state = MutableStateFlow(StreamState())
    val state: StateFlow<StreamState> = _state.asStateFlow()

    private val running = AtomicBoolean(false)
    private var hub: StreamHub? = null
    private var camera: Camera2VideoSource? = null
    private var audio: AacEncoder? = null
    private val clients = Collections.synchronizedList(ArrayList<RtspPushClient>())
    private var gbClient: Gb28181Client? = null
    private val statuses = ConcurrentHashMap<String, TargetStatus>()
    private var statsThread: Thread? = null
    private var startedAt = 0L
    @Volatile
    private var currentConfig = top.lizhixing.cammerphone.config.AppConfig()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var previewSurface: Surface? = null

    private val logs = ArrayList<String>()

    fun setPreviewSurface(surface: Surface?) {
        previewSurface = surface
        camera?.setPreviewSurface(surface)
    }

    fun start(config: AppConfig) {
        if (running.get()) {
            // 先完整停止，给 Camera2 释放相机的窗口，再延迟重启，避免校准/切摄像头时打开失败
            stop()
            mainHandler.removeCallbacksAndMessages(null)
            mainHandler.postDelayed({ startInternal(config) }, 800)
            return
        }
        startInternal(config)
    }

    private fun startInternal(config: AppConfig) {
        if (running.get()) return
        currentConfig = config
        synchronized(logs) { logs.clear() }
        statuses.clear()
        startedAt = System.currentTimeMillis()
        running.set(true)
        _state.value = StreamState(
            running = false,
            starting = true,
            cameraLabel = config.video.facing.label,
            width = config.video.width,
            height = config.video.height,
            fps = config.video.fps,
            videoBitrateKbps = config.video.bitrateKbps,
            audioEnabled = config.audio.enabled,
            audioLabel = if (config.audio.enabled) "${config.audio.sampleRate}Hz/${config.audio.channels}ch" else "关闭",
            logs = snapshotLogs(),
        )
        log("启动 ${config.video.label}，相机=${config.video.facing.label}")

        val h = StreamHub()
        hub = h

        val cam = Camera2VideoSource(
            context = context,
            config = config.video,
            hub = h,
            onLog = ::log,
            onError = ::onError,
            onOrientationChanged = { restartForOrientation() },
        )
        camera = cam
        cam.setPreviewSurface(previewSurface)
        cam.start()

        if (config.audio.enabled) {
            val a = AacEncoder(
                sampleRate = config.audio.sampleRate,
                channels = config.audio.channels,
                bitrateKbps = config.audio.bitrateKbps,
                onConfig = { h.audioConfig = it },
                onFrame = { h.publish(it) },
                onError = ::onError,
            )
            if (a.start()) {
                audio = a
            } else {
                log("音频不可用，继续纯视频推流")
            }
        }

        if (config.gb.enabled) {
            statuses["gb28181"] = TargetStatus(
                id = "gb28181",
                name = "GB28181",
                url = "${config.gb.platformIp}:${config.gb.platformPort}",
                state = TargetState.CONNECTING,
                detail = "注册中",
            )
            gbClient = Gb28181Client(
                config = config.gb,
                hub = h,
                onStatus = { st -> statuses[st.id] = st; publishState() },
                onLog = ::log,
            ).also { it.start() }
        }

        val enabled = config.targets.filter { it.enabled && it.url.isNotBlank() }
        if (enabled.isEmpty()) log("没有启用的推流目标")
        for (t in enabled) {
            statuses[t.id] = TargetStatus(t.id, t.name, t.url, TargetState.IDLE, "等待编码器")
            val client = RtspPushClient(
                target = t,
                hub = h,
                onStatus = { st ->
                    statuses[st.id] = st
                    publishState()
                },
                onLog = ::log,
            )
            clients.add(client)
            client.start()
        }

        _state.update { it.copy(running = true, starting = false, targets = sortedStatuses()) }
        startStats()
    }

    fun stop() {
        mainHandler.removeCallbacksAndMessages(null)
        if (!running.getAndSet(false)) return
        clients.forEach { runCatching { it.stop() } }
        clients.clear()
        runCatching { gbClient?.stop() }
        gbClient = null
        statuses.remove("gb28181")
        runCatching { camera?.stop() }
        camera = null
        runCatching { audio?.stop() }
        audio = null
        hub = null
        startedAt = 0
        statsThread?.interrupt()
        statsThread = null
        _state.update {
            it.copy(
                running = false,
                starting = false,
                uptimeSec = 0,
                actualFps = 0,
                sentKbps = 0,
                targets = it.targets.map { t -> t.copy(state = TargetState.STOPPED, detail = "已停止") },
            )
        }
        log("已停止")
    }

    fun requestKeyFrame() {
        camera?.requestKeyFrame()
    }

    private fun restartForOrientation() {
        if (currentConfig.video.rotation >= 0) return
        start(currentConfig)
    }

    private fun startStats() {
        statsThread?.interrupt()
        statsThread = Thread({
            var lastFrames = 0L
            var lastAt = System.currentTimeMillis()
            while (running.get()) {
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
                val h = hub ?: break
                val now = System.currentTimeMillis()
                val frames = h.videoFrames
                val df = frames - lastFrames
                val elapsed = ((now - lastAt).coerceAtLeast(1)) / 1000.0
                lastFrames = frames
                lastAt = now
                val kbps = sortedStatuses().sumOf { it.bitrateKbps }
                val vc = h.videoConfig
                _state.update {
                    it.copy(
                        width = vc?.width ?: it.width,
                        height = vc?.height ?: it.height,
                        fps = vc?.fps ?: it.fps,
                        previewAspect = if (h.previewAspect > 0f) h.previewAspect else it.previewAspect,
                        previewWidth = if (h.previewWidth > 0) h.previewWidth else it.previewWidth,
                        previewHeight = if (h.previewHeight > 0) h.previewHeight else it.previewHeight,
                        rotationDeg = h.rotationDeg,
                        uptimeSec = if (startedAt > 0) (now - startedAt) / 1000 else 0,
                        actualFps = (df / elapsed).toInt(),
                        sentKbps = kbps,
                        targets = sortedStatuses(),
                    )
                }
            }
        }, "cammer-stats").apply {
            isDaemon = true
            start()
        }
    }

    private fun sortedStatuses(): List<TargetStatus> =
        statuses.values.sortedBy { it.name }

    private fun publishState() {
        _state.update { it.copy(targets = sortedStatuses()) }
    }

    private fun onError(message: String) {
        log("错误: $message")
        _state.update { it.copy(lastError = message) }
    }

    private fun log(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        synchronized(logs) {
            logs.add("$time  $message")
            if (logs.size > 200) logs.removeAt(0)
        }
        _state.update { it.copy(logs = snapshotLogs()) }
    }

    private fun snapshotLogs(): List<String> = synchronized(logs) { logs.toList() }
}
