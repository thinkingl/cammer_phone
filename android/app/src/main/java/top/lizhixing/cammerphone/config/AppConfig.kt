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
    val defaultFrontRotation: Int = if (isMix) 270 else -1
    val defaultFrontMirror: Boolean = false
    val defaultBackRotation: Int = -1
    val defaultBackMirror: Boolean = isMix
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
    val fps: Int = 25,
    val bitrateKbps: Int = 1500,
    val keyFrameIntervalSec: Int = 1,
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

    val label: String get() = "${width}x${height}@${fps} ${bitrateKbps}kbps"

    /**
     * 只有编码参数变化才需要重建编码器/推流管线。
     * 旋转、镜像、填充方式、校准 offset 都是纯画面几何，不能触发重连。
     */
    fun requiresEncoderRestart(next: VideoConfig): Boolean =
        facing != next.facing ||
            width != next.width ||
            height != next.height ||
            fps != next.fps ||
            bitrateKbps != next.bitrateKbps ||
            keyFrameIntervalSec != next.keyFrameIntervalSec
}

data class AudioConfig(
    val enabled: Boolean = true,
    val sampleRate: Int = 16000,
    val channels: Int = 1,
    val bitrateKbps: Int = 48,
)

data class PushTarget(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "x-media",
    val type: String = TYPE_RTSP_PUSH,
    val url: String = DEFAULT_URL,
    val enabled: Boolean = true,
) {
    companion object {
        const val TYPE_RTSP_PUSH = "rtsp_push"
        const val DEFAULT_URL = "rtsp://192.168.88.102:5544/cammer_phone"
    }
}

data class GbConfig(
    val enabled: Boolean = true,
    val platformIp: String = "172.16.240.76",
    val platformPort: Int = 33002,
    val platformId: String = "32000000002000000000",
    val sipDomain: String = "3200000000",
    val deviceId: String = "32000000001120000046",
    val channelId: String = "32000000001320000203",
    val alarmChannelId: String = "32000000001340001381",
    val password: String = "Camapp2026",
    val deviceName: String = "camapp-test2",
    val manufacturer: String = "CammerPhone",
    val model: String = "CammerPhone",
    val firmware: String = "0.1.0",
    val heartbeatSec: Int = 60,
    /** RTP 单包负载，NAT/VPN 路径建议 1200，避免 IP 分片被丢 */
    val rtpMtu: Int = 1200,
)

data class AppConfig(
    val video: VideoConfig = VideoConfig(),
    val audio: AudioConfig = AudioConfig(),
    val targets: List<PushTarget> = listOf(PushTarget()),
    val gb: GbConfig = GbConfig(),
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
        root.put("gb", JSONObject().apply {
            put("enabled", config.gb.enabled)
            put("platformIp", config.gb.platformIp)
            put("platformPort", config.gb.platformPort)
            put("platformId", config.gb.platformId)
            put("sipDomain", config.gb.sipDomain)
            put("deviceId", config.gb.deviceId)
            put("channelId", config.gb.channelId)
            put("alarmChannelId", config.gb.alarmChannelId)
            put("password", config.gb.password)
            put("deviceName", config.gb.deviceName)
            put("manufacturer", config.gb.manufacturer)
            put("model", config.gb.model)
            put("firmware", config.gb.firmware)
            put("heartbeatSec", config.gb.heartbeatSec)
            put("rtpMtu", config.gb.rtpMtu)
        })
        root.put("targets", JSONArray().apply {
            config.targets.forEach { t ->
                put(JSONObject().apply {
                    put("id", t.id)
                    put("name", t.name)
                    put("type", t.type)
                    put("url", t.url)
                    put("enabled", t.enabled)
                })
            }
        })
        return root.toString()
    }

    fun decode(raw: String?): AppConfig {
        if (raw.isNullOrBlank()) return AppConfig()
        return runCatching {
            val root = JSONObject(raw)
            val v = root.optJSONObject("video")
            val a = root.optJSONObject("audio")
            val arr = root.optJSONArray("targets")
            val targets = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(
                            PushTarget(
                                id = o.optString("id", UUID.randomUUID().toString()),
                                name = o.optString("name", "target"),
                                type = o.optString("type", PushTarget.TYPE_RTSP_PUSH),
                                url = o.optString("url", PushTarget.DEFAULT_URL),
                                enabled = o.optBoolean("enabled", true),
                            )
                        )
                    }
                }
            }.ifEmpty { listOf(PushTarget()) }
            val g = root.optJSONObject("gb")
            AppConfig(
                video = VideoConfig(
                    width = v?.optInt("width", 1280) ?: 1280,
                    height = v?.optInt("height", 720) ?: 720,
                    fps = v?.optInt("fps", 25) ?: 25,
                    bitrateKbps = v?.optInt("bitrateKbps", 1500) ?: 1500,
                    keyFrameIntervalSec = v?.optInt("keyFrameIntervalSec", 1) ?: 1,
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
                targets = targets,
                gb = GbConfig(
                    enabled = g?.optBoolean("enabled", true) ?: true,
                    platformIp = g?.optString("platformIp", "172.16.240.76") ?: "172.16.240.76",
                    platformPort = g?.optInt("platformPort", 33002) ?: 33002,
                    platformId = g?.optString("platformId", "32000000002000000000") ?: "32000000002000000000",
                    sipDomain = g?.optString("sipDomain", "3200000000") ?: "3200000000",
                    deviceId = g?.optString("deviceId", "32000000001120000046") ?: "32000000001120000046",
                    channelId = g?.optString("channelId", "32000000001320000203") ?: "32000000001320000203",
                    alarmChannelId = g?.optString("alarmChannelId", "32000000001340001381") ?: "32000000001340001381",
                    password = g?.optString("password", "Camapp2026") ?: "Camapp2026",
                    deviceName = g?.optString("deviceName", "camapp-test2") ?: "camapp-test2",
                    manufacturer = g?.optString("manufacturer", "CammerPhone") ?: "CammerPhone",
                    model = g?.optString("model", "CammerPhone") ?: "CammerPhone",
                    firmware = g?.optString("firmware", "0.1.0") ?: "0.1.0",
                    heartbeatSec = g?.optInt("heartbeatSec", 60) ?: 60,
                    rtpMtu = g?.optInt("rtpMtu", 1200) ?: 1200,
                ),
            )
        }.getOrDefault(AppConfig())
    }
}
