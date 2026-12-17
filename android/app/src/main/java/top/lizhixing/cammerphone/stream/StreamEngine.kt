package top.lizhixing.cammerphone.stream

import android.content.Context
import android.media.Image
import android.os.Handler
import android.os.Looper
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import top.lizhixing.cammerphone.config.AppConfig
import top.lizhixing.cammerphone.config.ConfigStore
import top.lizhixing.cammerphone.config.OsdConfig
import top.lizhixing.cammerphone.config.PushTarget
import top.lizhixing.cammerphone.config.RecordingConfig
import top.lizhixing.cammerphone.config.TargetProtocol
import top.lizhixing.cammerphone.config.VideoConfig
import top.lizhixing.cammerphone.media.AacEncoder
import top.lizhixing.cammerphone.media.Camera2VideoSource
import top.lizhixing.cammerphone.media.OsdText
import top.lizhixing.cammerphone.media.PerfMetrics
import top.lizhixing.cammerphone.media.PerfSampler
import top.lizhixing.cammerphone.media.StreamHub
import top.lizhixing.cammerphone.recording.RecordingManager
import top.lizhixing.cammerphone.protocol.RtspPushClient
import top.lizhixing.cammerphone.protocol.gb28181.Gb28181Client
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class StreamEngine(
    private val context: Context,
    private val configStore: ConfigStore,
) {
    private val _state = MutableStateFlow(StreamState())
    val state: StateFlow<StreamState> = _state.asStateFlow()

    private val running = AtomicBoolean(false)
    private var hub: StreamHub? = null
    private var camera: Camera2VideoSource? = null
    private var audio: AacEncoder? = null
    private val rtspClients = ConcurrentHashMap<String, RtspPushClient>()
    private val gbClients = ConcurrentHashMap<String, Gb28181Client>()
    private val targetLock = Any()
    private val statuses = ConcurrentHashMap<String, TargetStatus>()
    private val perfSampler = PerfSampler(context)
    private val recordingManager = RecordingManager(context) { message -> log(message) }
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

    /**
     * 扫码直接消费当前相机采集的原始 YUV 帧（不经过 OSD/GL，不重开相机、不改
     * capture session，因此不会中断推流/录像）。没有运行中的相机时返回 false，
     * 由扫码界面独立打开后置相机。
     */
    fun setQrScanFrameListener(listener: ((Image) -> Unit)?): Boolean {
        val cam = camera
        if (listener != null) {
            if (!running.get() || cam == null) return false
            cam.setAnalysisFrameListener(listener)
            return true
        }
        cam?.setAnalysisFrameListener(null)
        return cam != null
    }

    fun start(config: AppConfig) {
        if (running.get()) {
            currentConfig = config
            // 管线可能已在独立录像；只附加推流目标，不重启相机/编码器
            startPushTargetsIfNeeded(config)
            return
        }
        startInternal(config, startTargets = true)
    }

    /** 录制启动：可以在没有任何协议目标时启动完整媒体管线。 */
    fun startRecording(config: AppConfig): Boolean {
        if (running.get()) return setRecording(true)
        startInternal(config, startTargets = false, forceRecording = true)
        return _state.value.recording
    }

    private fun startPushTargetsIfNeeded(config: AppConfig) {
        if (_state.value.pushActive) return
        val h = hub ?: return
        synchronized(targetLock) {
            statuses.clear()
            val enabled = config.targets.filter { it.enabled }
            for (t in enabled) startTarget(t, h)
            _state.update {
                it.copy(pushActive = enabled.isNotEmpty(), targets = sortedStatuses())
            }
            log(if (enabled.isEmpty()) "没有启用的推流目标" else "开始推流")
        }
    }

    private fun startInternal(
        config: AppConfig,
        startTargets: Boolean = true,
        forceRecording: Boolean = false,
    ) {
        if (running.get()) return
        currentConfig = config
        synchronized(logs) { logs.clear() }
        statuses.clear()
        startedAt = System.currentTimeMillis()
        running.set(true)
        _state.value = StreamState(
            running = false,
            pushActive = false,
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

        val osdLine1 = resolveOsdLine1(config)
        val cam = Camera2VideoSource(
            context = context,
            config = config.video,
            osdEnabled = config.osd.enabled,
            osdLine1 = osdLine1,
            osdPerfEnabled = config.osd.perfEnabled,
            hub = h,
            onLog = ::log,
            onError = ::onError,
            onPreviewGeometryChanged = {
                hub?.let { h ->
                    _state.update {
                        it.copy(
                            previewAspect = h.previewAspect,
                            previewWidth = h.previewWidth,
                            previewHeight = h.previewHeight,
                            rotationDeg = h.rotationDeg,
                        )
                    }
                }
            },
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
                onPcm = { data, len -> h.publishPcm(data, len) },
            )
            if (a.start()) {
                audio = a
            } else {
                log("音频不可用，继续纯视频推流")
            }
        }

        // 未开启自动录像时也要加载已有录像目录，GB 才能查询/回放到之前的录像
        recordingManager.configure(config.recording)
        recordingManager.initialize()
        val wantRecording = forceRecording || config.recording.autoStart
        val recordingStarted = if (wantRecording) {
            recordingManager.start(
                h,
                config.recording,
                if (forceRecording) "manual" else "time",
            )
        } else {
            false
        }
        if (recordingStarted) configStore.saveRecordingWanted(true)
        if (forceRecording && !recordingStarted) {
            log("录像启动失败（目录不可写或空间不足）")
            stop()
            return
        }

        val enabled = config.targets.filter { it.enabled }
        if (startTargets) {
            if (enabled.isEmpty()) log("没有启用的推流目标")
            for (t in enabled) startTarget(t, h)
        } else {
            log("仅录像模式，不连接推流目标")
        }

        _state.update {
            it.copy(
                running = true,
                pushActive = startTargets && enabled.isNotEmpty(),
                starting = false,
                targets = if (startTargets) sortedStatuses() else emptyList(),
            )
        }
        publishRecordingState()
        startStats()
    }

    /**
     * 停止媒体管线。默认清除“录像意图”；Service 被系统销毁时传 true 保留意图，
     * 以便下次启动/回到前台自动恢复录像。用户主动停止/通知栏停止走默认清除。
     */
    fun stop(preserveRecordingDesired: Boolean = false) {
        if (!preserveRecordingDesired) configStore.saveRecordingWanted(false)
        mainHandler.removeCallbacksAndMessages(null)
        recordingManager.stop()
        if (!running.getAndSet(false)) return
        synchronized(targetLock) {
            rtspClients.values.forEach { runCatching { it.stop() } }
            rtspClients.clear()
            gbClients.values.forEach { runCatching { it.stop() } }
            gbClients.clear()
        }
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
                pushActive = false,
                starting = false,
                uptimeSec = 0,
                actualFps = 0,
                sentKbps = 0,
                recording = false,
                recordingSeconds = 0,
                recordingBytes = 0,
                recordingSegments = 0,
                recordingError = null,
                targets = it.targets.map { t -> t.copy(state = TargetState.STOPPED, detail = "已停止") },
            )
        }
        log("已停止")
    }

    fun requestKeyFrame() {
        camera?.requestKeyFrame()
    }

    /** OSD 是纯渲染参数：运行中修改只更新字幕/性能纹理，不重启推流。 */
    fun updateOsd(osd: OsdConfig) {
        currentConfig = currentConfig.copy(osd = osd)
        if (!running.get()) return
        camera?.updateOsd(osd.enabled, resolveOsdLine1(currentConfig), osd.perfEnabled)
    }

    /** 停止所有协议目标，但录像开启时保留摄像头/编码器/录像。 */
    fun stopPush() {
        if (!running.get()) return
        val keepRecording = _state.value.recording
        synchronized(targetLock) {
            rtspClients.values.forEach { runCatching { it.stop() } }
            rtspClients.clear()
            gbClients.values.forEach { runCatching { it.stop() } }
            gbClients.clear()
            statuses.clear()
        }
        _state.update {
            it.copy(
                pushActive = false,
                targets = it.targets.map { t ->
                    t.copy(state = TargetState.STOPPED, detail = "已停止")
                },
            )
        }
        log(if (keepRecording) "已停止推流，录像继续" else "已停止推流")
        if (!keepRecording) stop()
    }

    /** 手动开始/停止录像；录像独立于协议目标。 */
    fun setRecording(enabled: Boolean): Boolean {
        if (!enabled) {
            configStore.saveRecordingWanted(false)
            recordingManager.stop()
            publishRecordingState()
            if (!_state.value.pushActive) stop()
            return true
        }
        val h = hub
        if (!running.get() || h == null) {
            log("录像管线未启动")
            publishRecordingState()
            return false
        }
        val ok = recordingManager.start(h, currentConfig.recording, "manual")
        if (ok) {
            configStore.saveRecordingWanted(true)
        } else {
            configStore.saveRecordingWanted(false)
        }
        publishRecordingState()
        return ok
    }

    /** 路径变化时重启录像；容量/片段时长变化下一次清理/切换生效。 */
    fun updateRecordingConfig(newConfig: RecordingConfig) {
        currentConfig = currentConfig.copy(recording = newConfig)
        val dirChanged = recordingManager.configure(newConfig)
        if (recordingManager.isRunning && dirChanged) {
            val h = hub
            recordingManager.stop()
            if (h != null && running.get()) {
                val ok = recordingManager.start(h, newConfig, "manual")
                configStore.saveRecordingWanted(ok)
            } else {
                configStore.saveRecordingWanted(false)
            }
        } else if (dirChanged && !recordingManager.isRunning) {
            recordingManager.initialize()
        }
        publishRecordingState()
    }

    private fun publishRecordingState() {
        val status = recordingManager.status()
        if (status.error != null && !status.running) {
            configStore.saveRecordingWanted(false)
        }
        val seconds = if (status.startedAtMs > 0) {
            ((System.currentTimeMillis() - status.startedAtMs) / 1000).coerceAtLeast(0)
        } else {
            0L
        }
        _state.update {
            it.copy(
                recording = status.running,
                recordingSeconds = seconds,
                recordingBytes = status.bytes,
                recordingSegments = status.segments,
                recordingError = status.error,
            )
        }
    }

    private fun resolveOsdLine1(config: AppConfig): String =
        OsdText.resolveLine1(
            config.osd.line1,
            config.targets.firstOrNull { it.protocol == TargetProtocol.GB28181 }?.gb?.deviceName
                ?: config.targets.firstOrNull()?.name,
        )

    /**
     * 只应用目标列表变化：新增/删除/修改某个目标时，只重连受影响的目标，
     * 摄像头、编码器和其它目标保持不动。
     */
    fun applyTargets(newTargets: List<PushTarget>) {
        val oldTargets = currentConfig.targets
        currentConfig = currentConfig.copy(targets = newTargets)
        if (!running.get()) return
        if (!_state.value.pushActive) return
        val h = hub ?: return
        Thread({
            synchronized(targetLock) {
                if (!running.get()) return@Thread
                val oldById = oldTargets.associateBy { it.id }
                val newById = newTargets.associateBy { it.id }

                for (id in oldById.keys - newById.keys) {
                    if (!running.get()) return@Thread
                    stopTarget(id)
                }

                for (t in newTargets) {
                    if (!running.get()) return@Thread
                    val before = oldById[t.id]
                    when {
                        before == null -> {
                            if (t.enabled) startTarget(t, h) else reportStopped(t)
                        }
                        before == t -> Unit
                        !t.enabled -> {
                            stopTarget(t.id)
                            reportStopped(t)
                        }
                        onlyNameChanged(before, t) -> {
                            statuses[t.id] = statuses[t.id]?.copy(name = t.name)
                                ?: TargetStatus(t.id, t.name, t.summary, TargetState.IDLE, "等待启动")
                        }
                        else -> {
                            stopTarget(t.id)
                            startTarget(t, h)
                        }
                    }
                }
                publishState()
                log("目标配置已更新")
            }
        }, "cammer-targets").start()
    }

    private fun startTarget(t: PushTarget, h: StreamHub) {
        when (t.protocol) {
            TargetProtocol.RTSP_PUSH -> {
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
                rtspClients[t.id] = client
                client.start()
            }

            TargetProtocol.GB28181 -> {
                statuses[t.id] = TargetStatus(
                    id = t.id,
                    name = t.name,
                    url = "${t.gb.platformIp}:${t.gb.platformPort}",
                    state = TargetState.CONNECTING,
                    detail = "注册中",
                )
                val client = Gb28181Client(
                    context = context,
                    config = t.gb,
                    hub = h,
                    onStatus = { st ->
                        statuses[st.id] = st
                        publishState()
                    },
                    onLog = ::log,
                    targetId = t.id,
                    targetName = t.name,
                    recording = recordingManager,
                )
                gbClients[t.id] = client
                client.start()
            }
        }
    }

    private fun stopTarget(id: String) {
        rtspClients.remove(id)?.let { runCatching { it.stop() } }
        gbClients.remove(id)?.let { runCatching { it.stop() } }
        statuses.remove(id)
    }

    private fun reportStopped(t: PushTarget) {
        statuses[t.id] = TargetStatus(t.id, t.name, t.summary, TargetState.STOPPED, "已停用")
        publishState()
    }

    private fun onlyNameChanged(a: PushTarget, b: PushTarget): Boolean =
        a.copy(name = b.name) == b

    /**
     * 画面几何变化（旋转/镜像/填充/校准）：直接改运行中的 GL 变换，不重连推流。
     * 分辨率/帧率/码率变化：只重建编码器和 GL 输出，相机和推流会话保持。
     */
    fun updateVideoTransform(video: VideoConfig) {
        val old = currentConfig.video
        currentConfig = currentConfig.copy(video = video)
        if (!running.get()) return
        when {
            old.requiresEncoderRestart(video) -> camera?.reconfigureEncoder(video)
            // 前后摄切换：只重开相机，编码器和推流会话保持
            old.facing != video.facing -> camera?.switchCamera(video)
            else -> camera?.applyVideoConfig(video)
        }
    }

    private fun startStats() {
        statsThread?.interrupt()
        statsThread = Thread({
            var lastFrames = hub?.videoFrames ?: 0L
            var lastBytes = hub?.videoBytes ?: 0L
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
                val bytes = h.videoBytes
                val df = frames - lastFrames
                val elapsed = ((now - lastAt).coerceAtLeast(1)) / 1000.0
                val actualFps = (df / elapsed).toInt()
                val encodedKbps = (((bytes - lastBytes).coerceAtLeast(0L)) * 8 / 1000.0 / elapsed).toInt()
                lastFrames = frames
                lastBytes = bytes
                lastAt = now
                val kbps = sortedStatuses().sumOf { it.bitrateKbps }
                val vc = h.videoConfig
                val uptime = if (startedAt > 0) (now - startedAt) / 1000 else 0
                val perf = perfSampler.sample()
                val online = statuses.values.count { it.state == TargetState.STREAMING }
                val total = currentConfig.targets.count { it.enabled }
                val recStatus = recordingManager.status()
                if (recStatus.error != null && !recStatus.running) {
                    configStore.saveRecordingWanted(false)
                }
                val recSeconds = if (recStatus.startedAtMs > 0) {
                    ((now - recStatus.startedAtMs) / 1000).coerceAtLeast(0)
                } else {
                    0L
                }
                _state.update {
                    it.copy(
                        width = vc?.width ?: it.width,
                        height = vc?.height ?: it.height,
                        fps = vc?.fps ?: it.fps,
                        previewAspect = if (h.previewAspect > 0f) h.previewAspect else it.previewAspect,
                        previewWidth = if (h.previewWidth > 0) h.previewWidth else it.previewWidth,
                        previewHeight = if (h.previewHeight > 0) h.previewHeight else it.previewHeight,
                        rotationDeg = h.rotationDeg,
                        uptimeSec = uptime,
                        actualFps = actualFps,
                        sentKbps = kbps,
                        recording = recStatus.running,
                        recordingSeconds = recSeconds,
                        recordingBytes = recStatus.bytes,
                        recordingSegments = recStatus.segments,
                        recordingError = recStatus.error,
                        targets = sortedStatuses(),
                    )
                }
                camera?.updatePerf(
                    PerfMetrics(
                        width = vc?.width ?: 0,
                        height = vc?.height ?: 0,
                        actualFps = actualFps,
                        targetFps = vc?.fps ?: currentConfig.video.fps,
                        encodedKbps = encodedKbps,
                        configuredKbps = currentConfig.video.bitrateKbps,
                        cpuPercent = perf.cpuPercent,
                        cpuCurMhz = perf.cpuCurMhz,
                        cpuMaxMhz = perf.cpuMaxMhz,
                        cpuHwMaxMhz = perf.cpuHwMaxMhz,
                        tempC = perf.tempC,
                        batteryPercent = perf.batteryPercent,
                        uptimeSec = uptime,
                        targetsOnline = online,
                        targetsTotal = total,
                    ),
                )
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
