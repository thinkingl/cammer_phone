package top.lizhixing.cammerphone.config

import org.json.JSONObject
import java.net.URI
import java.util.Locale
import java.util.UUID

sealed class TargetQrResult {
    data class Success(val target: PushTarget) : TargetQrResult()
    data class Error(val message: String) : TargetQrResult()
}

/**
 * 目标二维码内容规范（cammerphone.target v1）。
 * 规则与扩展示例见 docs/target-qr-code.md；平台侧工具必须按该文档生成 UTF-8 JSON。
 */
object TargetQrCodec {
    const val SCHEMA = "cammerphone.target"
    const val VERSION = 1
    const val MAX_PAYLOAD_CHARS = 8192

    private class QrFormatException(message: String) : Exception(message)

    fun encode(target: PushTarget): String {
        val root = JSONObject()
        root.put("schema", SCHEMA)
        root.put("version", VERSION)
        val t = JSONObject()
        if (target.name.isNotBlank()) t.put("name", target.name)
        t.put("enabled", target.enabled)
        t.put("protocol", target.protocol.wire)
        val config = JSONObject()
        when (target.protocol) {
            TargetProtocol.RTSP_PUSH -> {
                config.put("url", target.url)
            }
            TargetProtocol.GB28181 -> {
                target.gb.let { gb ->
                    config.put("platformIp", gb.platformIp)
                    config.put("platformPort", gb.platformPort)
                    config.put("platformId", gb.platformId)
                    config.put("sipDomain", gb.sipDomain)
                    config.put("deviceId", gb.deviceId)
                    config.put("channelId", gb.channelId)
                    config.put("alarmChannelId", gb.alarmChannelId)
                    config.put("username", gb.username)
                    config.put("password", gb.password)
                    config.put("transport", gb.transport.name)
                    config.put("deviceName", gb.deviceName)
                    config.put("manufacturer", gb.manufacturer)
                    config.put("model", gb.model)
                    config.put("firmware", gb.firmware)
                    config.put("heartbeatSec", gb.heartbeatSec)
                    config.put("rtpMtu", gb.rtpMtu)
                }
            }
        }
        t.put("config", config)
        root.put("target", t)
        return root.toString()
    }

    fun decode(raw: String): TargetQrResult {
        val text = raw.removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return TargetQrResult.Error("二维码内容为空")
        if (text.length > MAX_PAYLOAD_CHARS) return TargetQrResult.Error("二维码内容过长（最多 $MAX_PAYLOAD_CHARS 字符）")
        val root = try {
            JSONObject(text)
        } catch (_: Throwable) {
            return TargetQrResult.Error("二维码内容不是有效的 JSON")
        }
        return try {
            parseRoot(root)
        } catch (e: QrFormatException) {
            TargetQrResult.Error(e.message ?: "二维码内容不符合规范")
        } catch (e: Throwable) {
            TargetQrResult.Error("解析二维码失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 是否与已有目标重复：RTSP 按 URL，GB28181 按平台地址 + 设备/通道 ID。 */
    fun isDuplicate(existing: PushTarget, candidate: PushTarget): Boolean {
        if (existing.protocol != candidate.protocol) return false
        return when (candidate.protocol) {
            TargetProtocol.RTSP_PUSH -> existing.url.trim() == candidate.url.trim()
            TargetProtocol.GB28181 ->
                existing.gb.platformIp.trim() == candidate.gb.platformIp.trim() &&
                    existing.gb.platformPort == candidate.gb.platformPort &&
                    existing.gb.deviceId.trim() == candidate.gb.deviceId.trim() &&
                    existing.gb.channelId.trim() == candidate.gb.channelId.trim()
        }
    }

    fun findDuplicate(existing: List<PushTarget>, candidate: PushTarget): PushTarget? =
        existing.firstOrNull { isDuplicate(it, candidate) }

    private fun parseRoot(root: JSONObject): TargetQrResult.Success {
        val schema = root.reqString("schema", "schema")
        if (schema != SCHEMA) {
            fail("不支持的二维码类型：$schema（需要 $SCHEMA）")
        }
        val version = root.reqInt("version", "version")
        if (version != VERSION) {
            fail("不支持的二维码版本：$version（当前支持 version=$VERSION）")
        }
        val target = root.reqObject("target", "target")
        val protocolRaw = target.reqString("protocol", "target.protocol")
        val protocol = when (protocolRaw.trim().lowercase(Locale.US)) {
            TargetProtocol.RTSP_PUSH.wire -> TargetProtocol.RTSP_PUSH
            TargetProtocol.GB28181.wire -> TargetProtocol.GB28181
            else -> fail("当前版本不支持协议：$protocolRaw（支持 rtsp_push、gb28181）")
        }
        val config = target.reqObject("config", "target.config")
        val enabled = target.optBoolean("enabled", "target.enabled", default = true)
        val explicitName = target.optString("name", "target.name", default = "").trim()
        val targetValue = when (protocol) {
            TargetProtocol.RTSP_PUSH -> {
                val url = parseRtspUrl(config)
                PushTarget(
                    id = UUID.randomUUID().toString(),
                    name = explicitName.ifEmpty { "RTSP 推流" },
                    protocol = TargetProtocol.RTSP_PUSH,
                    url = url,
                    enabled = enabled,
                )
            }
            TargetProtocol.GB28181 -> {
                val gb = parseGbConfig(config)
                PushTarget(
                    id = UUID.randomUUID().toString(),
                    name = explicitName.ifEmpty { gb.deviceName.trim().ifEmpty { "GB28181" } },
                    protocol = TargetProtocol.GB28181,
                    gb = gb,
                    enabled = enabled,
                )
            }
        }
        return TargetQrResult.Success(targetValue)
    }

    private fun parseRtspUrl(config: JSONObject): String {
        val url = config.reqString("url", "target.config.url")
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri == null || !uri.scheme.equals("rtsp", ignoreCase = true) || uri.host.isNullOrBlank()) {
            fail("字段 target.config.url 必须是 rtsp:// 地址")
        }
        return url
    }

    private fun parseGbConfig(config: JSONObject): GbConfig {
        val defaults = GbConfig()
        val platformIp = config.reqToken("platformIp", "target.config.platformIp")
        val platformPort = config.reqInt("platformPort", "target.config.platformPort", 1..65535)
        val platformId = config.reqToken("platformId", "target.config.platformId")
        val sipDomain = config.reqToken("sipDomain", "target.config.sipDomain")
        val deviceId = config.reqToken("deviceId", "target.config.deviceId")
        val channelId = config.reqToken("channelId", "target.config.channelId")
        val password = config.reqRawString("password", "target.config.password", nonBlank = true)
        val alarmChannelId = config.optToken("alarmChannelId", "target.config.alarmChannelId", "")
        val username = config.optString("username", "target.config.username", "").trim()
        val transportRaw = config.optString("transport", "target.config.transport", "UDP").trim()
        val transport = when (transportRaw.uppercase(Locale.US)) {
            "UDP" -> GbTransport.UDP
            "TCP" -> GbTransport.TCP
            else -> fail("字段 target.config.transport 必须是 UDP 或 TCP")
        }
        val deviceName = config.optString("deviceName", "target.config.deviceName", "").trim()
        val manufacturer = config.optString(
            "manufacturer", "target.config.manufacturer", defaults.manufacturer,
        ).trim()
        val model = config.optString("model", "target.config.model", defaults.model).trim()
        val firmware = config.optString(
            "firmware", "target.config.firmware", defaults.firmware,
        ).trim()
        val heartbeatSec = config.optInt(
            "heartbeatSec", "target.config.heartbeatSec", defaults.heartbeatSec, 1..3600,
        )
        val rtpMtu = config.optInt("rtpMtu", "target.config.rtpMtu", defaults.rtpMtu, 400..1500)
        return GbConfig(
            platformIp = platformIp,
            platformPort = platformPort,
            platformId = platformId,
            sipDomain = sipDomain,
            deviceId = deviceId,
            channelId = channelId,
            alarmChannelId = alarmChannelId,
            password = password,
            username = username,
            transport = transport,
            deviceName = deviceName,
            manufacturer = manufacturer,
            model = model,
            firmware = firmware,
            heartbeatSec = heartbeatSec,
            rtpMtu = rtpMtu,
        )
    }

    private fun fail(message: String): Nothing = throw QrFormatException(message)

    private fun JSONObject.reqObject(key: String, path: String): JSONObject {
        if (!has(key) || isNull(key)) fail("缺少字段 $path")
        return opt(key) as? JSONObject ?: fail("字段 $path 必须是对象")
    }

    private fun JSONObject.reqString(key: String, path: String): String =
        reqRawString(key, path, nonBlank = true).trim()

    private fun JSONObject.reqRawString(key: String, path: String, nonBlank: Boolean): String {
        if (!has(key) || isNull(key)) fail("缺少字段 $path")
        val value = opt(key) as? String ?: fail("字段 $path 必须是字符串")
        if (nonBlank && value.isBlank()) fail("字段 $path 不能为空")
        return value
    }

    private fun JSONObject.optString(key: String, path: String, default: String): String {
        if (!has(key) || isNull(key)) return default
        return opt(key) as? String ?: fail("字段 $path 必须是字符串")
    }

    private fun JSONObject.reqToken(key: String, path: String): String {
        val value = reqString(key, path)
        if (value.any { it.isWhitespace() }) fail("字段 $path 不能包含空白字符")
        return value
    }

    private fun JSONObject.optToken(key: String, path: String, default: String): String {
        val value = optString(key, path, default).trim()
        if (value.isNotEmpty() && value.any { it.isWhitespace() }) {
            fail("字段 $path 不能包含空白字符")
        }
        return value
    }

    private fun JSONObject.reqInt(key: String, path: String, range: IntRange? = null): Int {
        if (!has(key) || isNull(key)) fail("缺少字段 $path")
        return parseIntValue(opt(key), path, range)
    }

    private fun JSONObject.optInt(
        key: String,
        path: String,
        default: Int,
        range: IntRange? = null,
    ): Int {
        if (!has(key) || isNull(key)) return default
        return parseIntValue(opt(key), path, range)
    }

    private fun parseIntValue(raw: Any?, path: String, range: IntRange?): Int {
        val value = when (raw) {
            is Number -> {
                val d = raw.toDouble()
                if (!d.isFinite() || d % 1.0 != 0.0 || d < Int.MIN_VALUE || d > Int.MAX_VALUE) {
                    fail("字段 $path 必须是整数")
                }
                d.toInt()
            }
            is String -> raw.trim().toIntOrNull() ?: fail("字段 $path 必须是整数")
            else -> fail("字段 $path 必须是整数")
        }
        if (range != null && value !in range) {
            fail("字段 $path 超出范围（${range.first}..${range.last}）")
        }
        return value
    }

    private fun JSONObject.optBoolean(key: String, path: String, default: Boolean): Boolean {
        if (!has(key) || isNull(key)) return default
        return when (val value = opt(key)) {
            is Boolean -> value
            is String -> when (value.trim().lowercase(Locale.US)) {
                "true" -> true
                "false" -> false
                else -> fail("字段 $path 必须是布尔值")
            }
            else -> fail("字段 $path 必须是布尔值")
        }
    }
}
