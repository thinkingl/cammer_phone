package top.lizhixing.cammerphone.protocol.gb28181

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 回放 INVITE 的时间参数。
 * - GB/T 28181-2022：u=<channelId>:<0 all/1 manual/2 alarm/3 time>，t=<开始秒> <结束秒>
 * - 兼容旧版：u=<channelId>:<开始ISO时间>:<结束ISO时间>，t=0 0
 */
data class PlaybackRequest(
    val channel: String,
    val startWallMs: Long,
    val endWallMs: Long,
    val playbackType: String,
    val modern2022: Boolean,
    val startSec: Long?,
    val endSec: Long?,
    val allTimes: Boolean,
)

object PlaybackSdp {
    private val isoFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { isLenient = false }
    }

    private fun parseIsoTime(value: String): Long? =
        runCatching { isoFormat.get()!!.parse(value.trim())?.time }.getOrNull()

    private fun formatIsoTime(ms: Long): String = isoFormat.get()!!.format(Date(ms))

    fun parse(sdp: String): PlaybackRequest? {
        val lines = sdp.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val uValue = lines.firstOrNull { it.startsWith("u=") }?.removePrefix("u=")?.trim()
            ?: return null

        // 旧版 u=<channel>:<yyyy-MM-ddTHH:mm:ss>:<yyyy-MM-ddTHH:mm:ss>
        val legacy = Regex(
            "^([^:\\s]+):(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}):" +
                "(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2})$"
        ).matchEntire(uValue)
        if (legacy != null) {
            val channel = legacy.groupValues[1].substringBefore("@").trim()
            val start = parseIsoTime(legacy.groupValues[2]) ?: return null
            val end = parseIsoTime(legacy.groupValues[3]) ?: return null
            if (channel.isBlank() || end <= start) return null
            return PlaybackRequest(
                channel = channel,
                startWallMs = start,
                endWallMs = end,
                playbackType = "0",
                modern2022 = false,
                startSec = start / 1000,
                endSec = end / 1000,
                allTimes = false,
            )
        }

        // 2022 简捷方式：u=<channel>:<playbackType>，t=<startSec> <endSec>
        val sep = uValue.indexOf(':')
        val channelRaw = if (sep >= 0) uValue.substring(0, sep) else uValue
        val typeRaw = if (sep >= 0) uValue.substring(sep + 1).trim() else "0"
        val channel = channelRaw.substringBefore("@").trim()
        if (channel.isBlank()) return null
        if (typeRaw.isNotEmpty() && !typeRaw.all { it.isDigit() }) return null
        val playbackType = typeRaw.ifBlank { "0" }

        val tValue = lines.firstOrNull { it.startsWith("t=") }?.removePrefix("t=")?.trim()
            ?: return null
        val fields = tValue.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (fields.size < 2) return null
        val startSec = fields[0].toLongOrNull() ?: return null
        val endSec = fields[1].toLongOrNull() ?: return null
        if (startSec < 0 || endSec < 0) return null
        val allTimes = startSec == 0L && endSec == 0L
        if (!allTimes && endSec <= startSec) return null
        return PlaybackRequest(
            channel = channel,
            startWallMs = if (allTimes) 0L else startSec * 1000L,
            endWallMs = if (allTimes) Long.MAX_VALUE else endSec * 1000L,
            playbackType = playbackType,
            modern2022 = true,
            startSec = startSec,
            endSec = endSec,
            allTimes = allTimes,
        )
    }

    fun buildAnswer(
        answerIp: String,
        deviceId: String,
        mediaPort: Int,
        ssrc: Int,
        request: PlaybackRequest,
    ): String = buildString {
        append("v=0\r\n")
        append("o=$deviceId 0 0 IN IP4 $answerIp\r\n")
        append("s=Playback\r\n")
        if (request.modern2022) {
            append("u=${request.channel}:${request.playbackType}\r\n")
        }
        append("c=IN IP4 $answerIp\r\n")
        if (request.modern2022) {
            val start = request.startSec ?: request.startWallMs / 1000
            val end = request.endSec ?: request.endWallMs / 1000
            append("t=$start $end\r\n")
        } else {
            append("t=0 0\r\n")
        }
        append("m=video $mediaPort RTP/AVP 96\r\n")
        append("a=sendonly\r\n")
        append("a=rtpmap:96 PS/90000\r\n")
        append("y=$ssrc\r\n")
        if (!request.modern2022) {
            append("u=${request.channel}:${formatIsoTime(request.startWallMs)}:${formatIsoTime(request.endWallMs)}\r\n")
        }
    }
}
