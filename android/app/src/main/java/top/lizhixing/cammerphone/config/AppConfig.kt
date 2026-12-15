package top.lizhixing.cammerphone.config

import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class CameraFacing(val label: String) {
    BACK("后置"),
    FRONT("前置"),
}

/**
 * 已知设备的相机校准档案。未知设备一律使用自动方向，用户可在 App 内校准并持久化。
 */
object CameraProfiles {
    private val isMix = Build.MODEL.equals("MIX", true) || Build.DEVICE.equals("lithium", true)
    private val isPad = Build.MODEL.equals("23046RP50C", true) || Build.DEVICE.equals("liuqin", true)
    val defaultFrontRotation: Int = if (isMix) 270 else -1
    val defaultFrontMirror: Boolean = false
    val defaultBackRotation: Int = -1
    val defaultBackMirror: Boolean = isMix || isPad

    /**
     * 平板后摄的 sensor/display 旋转方向与手机相反：
     * - 手机：sensor - device，竖屏 90°，横屏 0°；
     * - 平板：sensor + display，横屏 180°，竖屏 90°。
     * 平板的 pivot 不会改变物理方向，必须用 display rotation。
     */
    val rearUsesDisplayRotation: Boolean = isPad
    val rearRotationSign: Int = if (isPad) 1 else -1
}

enum class FillMode(val label: String) {
    /** 等比放大铺满输出，超出部分裁掉（cover） */
    CROP("裁切"),
    /** 等比缩放到完整可见，留黑边（contain） */
    FIT("适应"),
    /** 非等比铺满，允许变形 */
    STRETCH("拉伸");

    val next: FillMode
        get() = when (this) {
            CROP -> FIT
            FIT -> STRETCH
            STRETCH -> CROP
        }
}

data class VideoConfig(
    val width: Int = 1280,
    val height: Int = 720,
    /** 0 = Auto，使用摄像头最高采集帧率 */
    val fps: Int = FPS_AUTO,
    val bitrateKbps: Int = 1500,
    val keyFrameIntervalSec: Int = 3,
    val facing: CameraFacing = CameraFacing.BACK,
    /** -1 = 自动（重力/设备方向）；0/90/180/270 = 手动覆盖 */
    val rotation: Int = -1,
    val mirror: Boolean = true,
    /** 填充方式：裁切 / 适应（留黑边）/ 拉伸 */
    val fillMode: FillMode = FillMode.CROP,
    /** 各摄像头独立校准；-1=自动，0/90/180/270=固定旋转 */
    val frontRotation: Int = CameraProfiles.defaultFrontRotation,
    val frontMirror: Boolean = CameraProfiles.defaultFrontMirror,
    val backRotation: Int = CameraProfiles.defaultBackRotation,
    val backMirror: Boolean = CameraProfiles.defaultBackMirror,
    /** 自动方向之上的校准偏移；0/90/180/270 */
    val frontOffset: Int = 0,
    val backOffset: Int = 0,
) {
    fun rotationFor(front: Boolean): Int = if (front) frontRotation else backRotation
    fun mirrorFor(front: Boolean): Boolean = if (front) frontMirror else backMirror
    fun withRotationFor(front: Boolean, value: Int): VideoConfig =
        if (front) copy(frontRotation = value) else copy(backRotation = value)
    fun withMirrorFor(front: Boolean, value: Boolean): VideoConfig =
        if (front) copy(frontMirror = value) else copy(backMirror = value)

    fun offsetFor(front: Boolean): Int = if (front) frontOffset else backOffset
    fun withOffsetFor(front: Boolean, value: Int): VideoConfig =
        if (front) copy(frontOffset = value) else copy(backOffset = value)

    val fpsLabel: String get() = if (fps == FPS_AUTO) "Auto" else "${fps}fps"
    val label: String get() = "${width}x${height}@${fpsLabel} ${bitrateKbps}kbps"

    /**
     * 只有编码参数变化才需要重建编码器/推流管线。
     * 旋转、镜像、填充方式、校准 offset 都是纯画面几何，不能触发重连。
     */
    fun requiresEncoderRestart(next: VideoConfig): Boolean =
        width != next.width ||
            height != next.height ||
            fps != next.fps ||
            bitrateKbps != next.bitrateKbps ||
            keyFrameIntervalSec != next.keyFrameIntervalSec

    /** 只有码率变化时可直接用 MediaCodec 运行时参数，不必重建编码器。 */
    fun onlyBitrateChanged(next: VideoConfig): Boolean =
        width == next.width &&
            height == next.height &&
            fps == next.fps &&
            keyFrameIntervalSec == next.keyFrameIntervalSec &&
            bitrateKbps != next.bitrateKbps

    companion object {
        /** Auto 帧率：由 Camera2 可用范围解析为摄像头最高采集帧率。 */
        const val FPS_AUTO = 0
    }
}

data class OsdConfig(
    val enabled: Boolean = true,
    /** 第一行 OSD；留空时使用 GB28181 设备名 */
    val line1: String = "",
    /** 右上角详细性能面板 */
    val perfEnabled: Boolean = false,
)

data class AudioConfig(
    val enabled: Boolean = true,
    val sampleRate: Int = 16000,
    val channels: Int = 1,
    val bitrateKbps: Int = 48,
)

enum class TargetProtocol(val label: String, val wire: String) {
    RTSP_PUSH("RTSP 推流", "rtsp_push"),
    GB28181("GB28181", "gb28181");

    companion object {
        fun fromWire(value: String?): TargetProtocol =
            entries.firstOrNull { it.wire == value || it.name == value } ?: RTSP_PUSH
    }
}

data class PushTarget(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "x-media",
    val protocol: TargetProtocol = TargetProtocol.RTSP_PUSH,
    val url: String = DEFAULT_URL,
    val gb: GbConfig = GbConfig(),
    val enabled: Boolean = true,
) {
    /** 预览页/状态栏里显示的目标地址。 */
    val summary: String
        get() = if (protocol == TargetProtocol.GB28181) {
            "${gb.platformIp}:${gb.platformPort}"
        } else {
            url
        }

    companion object {
        const val TYPE_RTSP_PUSH = "rtsp_push"
        const val TYPE_GB28181 = "gb28181"
        const val DEFAULT_URL = "rtsp://192.168.88.102:5544/cammer_phone"
    }
}

enum class GbTransport(val label: String) {
    UDP("UDP"),
    TCP("TCP"),
}

data class GbConfig(
    val platformIp: String = "172.16.240.76",
    val platformPort: Int = 33002,
    val platformId: String = "32000000002000000000",
    val sipDomain: String = "3200000000",
    val deviceId: String = "32000000001120000046",
    val channelId: String = "32000000001320000203",
    val alarmChannelId: String = "32000000001340001381",
    val password: String = "Camapp2026",
    /** SIP 认证用户名；留空时使用设备 SIP ID */
    val username: String = "",
    /** SIP 信令传输协议 */
    val transport: GbTransport = GbTransport.UDP,
    val deviceName: String = "camapp-test2",
    val manufacturer: String = "CammerPhone",
    val model: String = "CammerPhone",
    val firmware: String = "0.1.0",
    val heartbeatSec: Int = 60,
    /** RTP 单包负载，NAT/VPN 路径建议 1200，避免 IP 分片被丢 */
    val rtpMtu: Int = 1200,
)

data class RecordingConfig(
    /** 空 = 默认 App 外部目录/recordings */
    val directory: String = "",
    /** 最大占用空间（MB） */
    val maxSizeMb: Int = 8192,
    /** 单片段时长（秒） */
    val segmentSeconds: Int = 60,
    /** 至少保留的设备可用空间（MB） */
    val minFreeMb: Int = 256,
    /** 开始推流时自动开始录像 */
    val autoStart: Boolean = false,
)

data class AppConfig(
    val video: VideoConfig = VideoConfig(),
    val audio: AudioConfig = AudioConfig(),
    val osd: OsdConfig = OsdConfig(),
    val recording: RecordingConfig = RecordingConfig(),
    val targets: List<PushTarget> = listOf(
        PushTarget(),
        PushTarget(id = "gb28181", name = "GB28181", protocol = TargetProtocol.GB28181),
    ),
)

object ConfigCodec {
    fun encode(config: AppConfig): String {
        val root = JSONObject()
        root.put("video", JSONObject().apply {
            put("width", config.video.width)
            put("height", config.video.height)
            put("fps", config.video.fps)
            put("bitrateKbps", config.video.bitrateKbps)
            put("keyFrameIntervalSec", config.video.keyFrameIntervalSec)
            put("facing", config.video.facing.name)
            put("rotation", config.video.rotation)
            put("mirror", config.video.mirror)
            put("fillMode", config.video.fillMode.name)
            // 兼容旧版本：旧逻辑只有裁切/拉伸两种
            put("crop", config.video.fillMode == FillMode.CROP)
            put("frontRotation", config.video.frontRotation)
            put("frontMirror", config.video.frontMirror)
            put("backRotation", config.video.backRotation)
            put("backMirror", config.video.backMirror)
            put("frontOffset", config.video.frontOffset)
            put("backOffset", config.video.backOffset)
        })
        root.put("audio", JSONObject().apply {
            put("enabled", config.audio.enabled)
            put("sampleRate", config.audio.sampleRate)
            put("channels", config.audio.channels)
            put("bitrateKbps", config.audio.bitrateKbps)
        })
        root.put("osd", JSONObject().apply {
            put("enabled", config.osd.enabled)
            put("line1", config.osd.line1)
            put("perfEnabled", config.osd.perfEnabled)
        })
        root.put("recording", JSONObject().apply {
            put("directory", config.recording.directory)
            put("maxSizeMb", config.recording.maxSizeMb)
            put("segmentSeconds", config.recording.segmentSeconds)
            put("minFreeMb", config.recording.minFreeMb)
            put("autoStart", config.recording.autoStart)
        })
        root.put("targets", JSONArray().apply {
            config.targets.forEach { t ->
                put(JSONObject().apply {
                    put("id", t.id)
                    put("name", t.name)
                    put("protocol", t.protocol.name)
                    put("type", t.protocol.wire)
                    put("enabled", t.enabled)
                    put("url", t.url)
                    if (t.protocol == TargetProtocol.GB28181) {
                        put("gb", encodeGb(t.gb))
                    }
                })
            }
        })
        // 兼容旧版本：旧版只读顶层 gb；写第一个 GB 目标即可
        config.targets.firstOrNull { it.protocol == TargetProtocol.GB28181 }?.let { t ->
            root.put("gb", encodeGb(t.gb).put("enabled", t.enabled))
        }
        return root.toString()
    }

    fun decode(raw: String?): AppConfig {
        if (raw.isNullOrBlank()) return AppConfig()
        return runCatching {
            val root = JSONObject(raw)
            val v = root.optJSONObject("video")
            val a = root.optJSONObject("audio")
            val osdJson = root.optJSONObject("osd")
            val recJson = root.optJSONObject("recording")
            val hasTargets = root.has("targets")
            val arr = root.optJSONArray("targets")
            val targets = mutableListOf<PushTarget>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val protocol = runCatching {
                        TargetProtocol.valueOf(o.optString("protocol", ""))
                    }.getOrElse {
                        TargetProtocol.fromWire(o.optString("type", ""))
                    }
                    targets.add(
                        PushTarget(
                            id = o.optString("id", UUID.randomUUID().toString()),
                            name = o.optString(
                                "name",
                                if (protocol == TargetProtocol.GB28181) "GB28181" else "target",
                            ),
                            protocol = protocol,
                            url = o.optString("url", PushTarget.DEFAULT_URL),
                            gb = if (protocol == TargetProtocol.GB28181) {
                                decodeGb(o.optJSONObject("gb"))
                            } else {
                                GbConfig()
                            },
                            enabled = o.optBoolean("enabled", true),
                        )
                    )
                }
            }

            // 旧配置：GB28181 是顶层 gb 对象，迁移成一个目标
            val legacyGb = root.optJSONObject("gb")
            if (legacyGb != null && targets.none { it.protocol == TargetProtocol.GB28181 }) {
                targets.add(
                    PushTarget(
                        id = "gb28181",
                        name = "GB28181",
                        protocol = TargetProtocol.GB28181,
                        gb = decodeGb(legacyGb),
                        enabled = legacyGb.optBoolean("enabled", true),
                    )
                )
            }

            // 没有任何 targets 字段的旧配置：使用默认目标
            if (targets.isEmpty() && !hasTargets) {
                targets.addAll(AppConfig().targets)
            }

            AppConfig(
                video = VideoConfig(
                    width = v?.optInt("width", 1280) ?: 1280,
                    height = v?.optInt("height", 720) ?: 720,
                    fps = v?.optInt("fps", VideoConfig.FPS_AUTO) ?: VideoConfig.FPS_AUTO,
                    bitrateKbps = v?.optInt("bitrateKbps", 1500) ?: 1500,
                    keyFrameIntervalSec = v?.optInt("keyFrameIntervalSec", 3) ?: 3,
                    facing = runCatching { CameraFacing.valueOf(v?.optString("facing", "BACK") ?: "BACK") }
                        .getOrDefault(CameraFacing.BACK),
                    rotation = v?.optInt("rotation", -1) ?: -1,
                    mirror = v?.optBoolean("mirror", true) ?: true,
                    fillMode = runCatching {
                        FillMode.valueOf(v?.optString("fillMode", "") ?: "")
                    }.getOrNull() ?: if (v?.optBoolean("crop", true) ?: true) {
                        FillMode.CROP
                    } else {
                        FillMode.STRETCH
                    },
                    frontRotation = v?.optInt("frontRotation", CameraProfiles.defaultFrontRotation)
                        ?: CameraProfiles.defaultFrontRotation,
                    frontMirror = v?.optBoolean("frontMirror", CameraProfiles.defaultFrontMirror)
                        ?: CameraProfiles.defaultFrontMirror,
                    backRotation = v?.optInt("backRotation", CameraProfiles.defaultBackRotation)
                        ?: CameraProfiles.defaultBackRotation,
                    backMirror = v?.optBoolean("backMirror", CameraProfiles.defaultBackMirror)
                        ?: CameraProfiles.defaultBackMirror,
                    frontOffset = v?.optInt("frontOffset", 0) ?: 0,
                    backOffset = v?.optInt("backOffset", 0) ?: 0,
                ),
                audio = AudioConfig(
                    enabled = a?.optBoolean("enabled", true) ?: true,
                    sampleRate = a?.optInt("sampleRate", 16000) ?: 16000,
                    channels = a?.optInt("channels", 1) ?: 1,
                    bitrateKbps = a?.optInt("bitrateKbps", 48) ?: 48,
                ),
                osd = OsdConfig(
                    enabled = osdJson?.optBoolean("enabled", true) ?: true,
                    line1 = osdJson?.optString("line1", "") ?: "",
                    perfEnabled = osdJson?.optBoolean("perfEnabled", false) ?: false,
                ),
                recording = RecordingConfig(
                    directory = recJson?.optString("directory", "") ?: "",
                    maxSizeMb = recJson?.optInt("maxSizeMb", 8192) ?: 8192,
                    segmentSeconds = recJson?.optInt("segmentSeconds", 60) ?: 60,
                    minFreeMb = recJson?.optInt("minFreeMb", 256) ?: 256,
                    autoStart = recJson?.optBoolean("autoStart", false) ?: false,
                ),
                targets = targets,
            )
        }.getOrDefault(AppConfig())
    }

    private fun encodeGb(gb: GbConfig): JSONObject = JSONObject().apply {
        put("platformIp", gb.platformIp)
        put("platformPort", gb.platformPort)
        put("platformId", gb.platformId)
        put("sipDomain", gb.sipDomain)
        put("deviceId", gb.deviceId)
        put("channelId", gb.channelId)
        put("alarmChannelId", gb.alarmChannelId)
        put("password", gb.password)
        put("username", gb.username)
        put("transport", gb.transport.name)
        put("deviceName", gb.deviceName)
        put("manufacturer", gb.manufacturer)
        put("model", gb.model)
        put("firmware", gb.firmware)
        put("heartbeatSec", gb.heartbeatSec)
        put("rtpMtu", gb.rtpMtu)
    }

    private fun decodeGb(o: JSONObject?): GbConfig {
        val d = GbConfig()
        if (o == null) return d
        return d.copy(
            platformIp = o.optString("platformIp", d.platformIp),
            platformPort = o.optInt("platformPort", d.platformPort),
            platformId = o.optString("platformId", d.platformId),
            sipDomain = o.optString("sipDomain", d.sipDomain),
            deviceId = o.optString("deviceId", d.deviceId),
            channelId = o.optString("channelId", d.channelId),
            alarmChannelId = o.optString("alarmChannelId", d.alarmChannelId),
            password = o.optString("password", d.password),
            username = o.optString("username", d.username),
            transport = runCatching { GbTransport.valueOf(o.optString("transport", d.transport.name)) }
                .getOrDefault(d.transport),
            deviceName = o.optString("deviceName", d.deviceName),
            manufacturer = o.optString("manufacturer", d.manufacturer),
            model = o.optString("model", d.model),
            firmware = o.optString("firmware", d.firmware),
            heartbeatSec = o.optInt("heartbeatSec", d.heartbeatSec),
            rtpMtu = o.optInt("rtpMtu", d.rtpMtu),
        )
    }
}
