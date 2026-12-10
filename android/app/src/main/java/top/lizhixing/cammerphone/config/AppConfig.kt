package top.lizhixing.cammerphone.config

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class CameraFacing(val label: String) {
    BACK("后置"),
    FRONT("前置"),
}

data class VideoConfig(
    val width: Int = 1280,
    val height: Int = 720,
    val fps: Int = 25,
    val bitrateKbps: Int = 1500,
    val keyFrameIntervalSec: Int = 1,
    val facing: CameraFacing = CameraFacing.BACK,
    /** -1 = 自动（根据传感器/设备方向）；0/90/180/270 = 手动覆盖。默认横向 0° */
    val rotation: Int = 0,
    val mirror: Boolean = true,
    /** true=按目标比例居中裁切；false=拉伸填满 */
    val crop: Boolean = true,
) {
    val label: String get() = "${width}x${height}@${fps} ${bitrateKbps}kbps"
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

data class AppConfig(
    val video: VideoConfig = VideoConfig(),
    val audio: AudioConfig = AudioConfig(),
    val targets: List<PushTarget> = listOf(PushTarget()),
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
            put("crop", config.video.crop)
        })
        root.put("audio", JSONObject().apply {
            put("enabled", config.audio.enabled)
            put("sampleRate", config.audio.sampleRate)
            put("channels", config.audio.channels)
            put("bitrateKbps", config.audio.bitrateKbps)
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
            AppConfig(
                video = VideoConfig(
                    width = v?.optInt("width", 1280) ?: 1280,
                    height = v?.optInt("height", 720) ?: 720,
                    fps = v?.optInt("fps", 25) ?: 25,
                    bitrateKbps = v?.optInt("bitrateKbps", 1500) ?: 1500,
                    keyFrameIntervalSec = v?.optInt("keyFrameIntervalSec", 1) ?: 1,
                    facing = runCatching { CameraFacing.valueOf(v?.optString("facing", "BACK") ?: "BACK") }
                        .getOrDefault(CameraFacing.BACK),
                    rotation = v?.optInt("rotation", 0) ?: 0,
                    mirror = v?.optBoolean("mirror", true) ?: true,
                    crop = v?.optBoolean("crop", true) ?: true,
                ),
                audio = AudioConfig(
                    enabled = a?.optBoolean("enabled", true) ?: true,
                    sampleRate = a?.optInt("sampleRate", 16000) ?: 16000,
                    channels = a?.optInt("channels", 1) ?: 1,
                    bitrateKbps = a?.optInt("bitrateKbps", 48) ?: 48,
                ),
                targets = targets,
            )
        }.getOrDefault(AppConfig())
    }
}
