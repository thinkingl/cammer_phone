package top.lizhixing.cammerphone.media

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** OSD 文本格式。第二行时间使用本地时区，毫秒精度。 */
object OsdText {
    const val TIME_PATTERN = "yyyy-MM-dd HH:mm:ss.SSS"

    /** 第一行留空时优先用设备名。 */
    fun resolveLine1(osdLine1: String, deviceName: String?): String =
        osdLine1.ifBlank {
            deviceName?.takeIf { it.isNotBlank() } ?: "CammerPhone"
        }

    fun formatTime(
        millis: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
        locale: Locale = Locale.getDefault(),
    ): String {
        val format = SimpleDateFormat(TIME_PATTERN, locale)
        format.timeZone = timeZone
        return format.format(Date(millis))
    }
}
