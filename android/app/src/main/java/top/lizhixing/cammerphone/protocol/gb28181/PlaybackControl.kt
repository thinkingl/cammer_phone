package top.lizhixing.cammerphone.protocol.gb28181

import java.util.Locale

/**
 * GB/T 28181 MANSRTSP 回放控制（SIP INFO，Content-Type: Application/MANSRTSP）。
 *
 * PLAY RTSP/1.0\r\nCSeq: 3\r\nScale: 2.00
 * PAUSE RTSP/1.0\r\nCSeq: 1\r\nPauseTime: now
 * PLAY RTSP/1.0\r\nCSeq: 4\r\nRange: npt=100-
 */
data class ManSrtspCommand(
    val method: String,
    val cseq: String?,
    val scale: Double?,
    val rangeRaw: String?,
    val rangeIsNow: Boolean,
    val rangeStartSec: Double?,
    val pauseTime: String?,
)

object PlaybackControlProtocol {
    private val supportedMethods = setOf("PLAY", "PAUSE", "TEARDOWN")

    fun parseManSrtsp(body: String): ManSrtspCommand? {
        val lines = body.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (lines.isEmpty()) return null
        val first = lines[0].split(Regex("\\s+"))
        if (first.size < 2 || !first[1].startsWith("RTSP/", ignoreCase = true)) return null
        val method = first[0].uppercase(Locale.US)
        if (method !in supportedMethods) return null

        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase(Locale.US)] =
                    line.substring(idx + 1).trim()
            }
        }
        val scaleRaw = headers["scale"]
        val scale = if (scaleRaw != null) scaleRaw.toDoubleOrNull() ?: return null else null

        val rangeRaw = headers["range"]?.takeIf { it.isNotBlank() }
        var rangeIsNow = false
        var rangeStartSec: Double? = null
        if (rangeRaw != null) {
            val npt = Regex("(?i)^npt\\s*=\\s*(.+)$")
                .matchEntire(rangeRaw)?.groupValues?.getOrNull(1)?.trim() ?: return null
            val startPart = npt.substringBefore('-').trim()
            if (startPart.equals("now", ignoreCase = true)) {
                rangeIsNow = true
            } else {
                val value = startPart.toDoubleOrNull() ?: return null
                if (value.isNaN() || value.isInfinite() || value < 0.0) return null
                rangeStartSec = value
            }
        }
        return ManSrtspCommand(
            method = method,
            cseq = headers["cseq"],
            scale = scale,
            rangeRaw = rangeRaw,
            rangeIsNow = rangeIsNow,
            rangeStartSec = rangeStartSec,
            pauseTime = headers["pausetime"],
        )
    }
}
