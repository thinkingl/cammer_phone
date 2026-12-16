package top.lizhixing.cammerphone.protocol.gb28181

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** 一次 Android 定位结果（WGS-84）；用于 GB28181 MobilePosition 上报。 */
data class GpsFix(
    val latitude: Double,
    val longitude: Double,
    val timeMs: Long,
    val speedKmh: Double = 0.0,
    val directionDeg: Double = 0.0,
    val altitudeMeters: Double = 0.0,
    val accuracyMeters: Float = Float.MAX_VALUE,
    val provider: String? = null,
) {
    val valid: Boolean
        get() = latitude.isFinite() &&
            longitude.isFinite() &&
            latitude in -90.0..90.0 &&
            longitude in -180.0..180.0 &&
            !(abs(latitude) < 1e-9 && abs(longitude) < 1e-9)
}

data class MobilePositionSubscribe(
    val sn: Int?,
    val deviceId: String?,
    val intervalSec: Int,
    val expiresSec: Int,
)

/**
 * GB/T 28181 移动设备位置订阅/通知（A.2.4.9 / A.2.5.6）。
 *
 * 请求（SUBSCRIBE，Event: MobilePosition 或正文 CmdType=MobilePosition）：
 * ```xml
 * <Query><CmdType>MobilePosition</CmdType><SN>1</SN>
 * <DeviceID>...</DeviceID><Interval>5</Interval></Query>
 * ```
 *
 * 通知（NOTIFY，正文按 2022 A.2.5.6 的批量格式）：
 * ```xml
 * <Notify><CmdType>MobilePosition</CmdType><SN>1</SN><DeviceID>...</DeviceID>
 * <Time>...</Time><SumNum>1</SumNum>
 * <DeviceList Num="1"><Item><DeviceID>...</DeviceID><CaptureTime>...</CaptureTime>
 * <Longitude>...</Longitude><Latitude>...</Latitude><Speed>...</Speed>
 * <Direction>...</Direction><Altitude>...</Altitude></Item></DeviceList></Notify>
 * ```
 */
object MobilePositionProtocol {
    const val EVENT_NAME = "MobilePosition"
    const val DEFAULT_INTERVAL_SEC = 5
    const val DEFAULT_EXPIRES_SEC = 3600
    const val MAX_INTERVAL_SEC = 3600

    private val cmdTypeRegex = Regex("(?is)<CmdType>\\s*([^<\\s]+)\\s*</CmdType>")
    private val xmlTimeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
    }

    fun eventName(eventHeader: String?): String =
        eventHeader?.substringBefore(';')?.trim().orEmpty()

    /**
     * 兼容不同平台的订阅主题声明：正文 CmdType 优先（实测 KDM 平台 GPS 订阅的
     * Event 头错误地写成 Catalog，但正文 CmdType=MobilePosition），正文缺失时再看 Event 头。
     */
    fun isMobilePositionSubscribe(eventHeader: String?, body: String): Boolean {
        val bodyCmd = cmdTypeRegex.find(body)?.groupValues?.getOrNull(1)?.trim()
        if (!bodyCmd.isNullOrEmpty()) return bodyCmd.equals(EVENT_NAME, ignoreCase = true)
        val event = eventName(eventHeader)
        return event.equals(EVENT_NAME, ignoreCase = true)
    }

    fun parseSubscribe(body: String, expiresHeader: String?): MobilePositionSubscribe {
        val sn = tag(body, "SN")?.toIntOrNull()
        val deviceId = tag(body, "DeviceID")?.takeIf { it.isNotBlank() }
        val rawInterval = tag(body, "Interval")?.toIntOrNull()
        val interval = if (rawInterval == null || rawInterval <= 0) {
            DEFAULT_INTERVAL_SEC
        } else {
            rawInterval.coerceIn(1, MAX_INTERVAL_SEC)
        }
        val rawExpires = expiresHeader?.trim()?.toIntOrNull()
        val expires = when {
            rawExpires == null -> DEFAULT_EXPIRES_SEC
            rawExpires <= 0 -> 0
            else -> rawExpires
        }
        return MobilePositionSubscribe(
            sn = sn,
            deviceId = deviceId,
            intervalSec = interval,
            expiresSec = expires,
        )
    }

    /** 订阅 200 OK 正文（KDM 等平台按 GB28181 设备约定解析该 MANSCDP Response）。 */
    fun buildSubscribeResponse(sn: Int, deviceId: String, intervalSec: Int): String {
        val id = escapeXml(deviceId)
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<Response><CmdType>MobilePosition</CmdType><SN>$sn</SN>" +
            "<DeviceID>$id</DeviceID><Interval>$intervalSec</Interval>" +
            "<Result>OK</Result></Response>"
    }

    fun buildNotify(sn: Int, deviceId: String, reportTimeMs: Long, fix: GpsFix): String {
        val time = formatTime(reportTimeMs)
        val captureTime = formatTime(if (fix.timeMs > 0) fix.timeMs else reportTimeMs)
        val longitude = formatCoordinate(fix.longitude)
        val latitude = formatCoordinate(fix.latitude)
        val speed = formatDecimal(
            if (fix.speedKmh.isFinite()) fix.speedKmh.coerceAtLeast(0.0) else 0.0,
            2,
        )
        val direction = formatDecimal(normalizeDirection(fix.directionDeg), 2)
        val altitude = formatDecimal(
            if (fix.altitudeMeters.isFinite()) fix.altitudeMeters else 0.0,
            2,
        )
        val id = escapeXml(deviceId)
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n")
            append("<Notify><CmdType>MobilePosition</CmdType><SN>").append(sn).append("</SN>")
            append("<DeviceID>").append(id).append("</DeviceID>")
            append("<Time>").append(time).append("</Time>")
            append("<SumNum>1</SumNum><DeviceList Num=\"1\"><Item>")
            append("<DeviceID>").append(id).append("</DeviceID>")
            append("<CaptureTime>").append(captureTime).append("</CaptureTime>")
            append("<Longitude>").append(longitude).append("</Longitude>")
            append("<Latitude>").append(latitude).append("</Latitude>")
            append("<Speed>").append(speed).append("</Speed>")
            append("<Direction>").append(direction).append("</Direction>")
            append("<Altitude>").append(altitude).append("</Altitude>")
            append("</Item></DeviceList></Notify>")
        }
    }

    fun formatTime(epochMs: Long): String = xmlTimeFormat.get().format(Date(epochMs))

    fun formatCoordinate(value: Double): String = formatDecimal(value, 6)

    private fun formatDecimal(value: Double, digits: Int): String =
        String.format(Locale.US, "%.${digits}f", value)

    private fun normalizeDirection(bearing: Double): Double {
        if (!bearing.isFinite()) return 0.0
        val normalized = ((bearing % 360.0) + 360.0) % 360.0
        return if (normalized.isNaN() || normalized >= 360.0) 0.0 else normalized
    }

    private fun tag(body: String, name: String): String? =
        Regex("(?is)<$name>\\s*(.*?)\\s*</$name>")
            .find(body)?.groupValues?.getOrNull(1)?.trim()

    private fun escapeXml(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }
}
