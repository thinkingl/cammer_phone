package top.lizhixing.cammerphone.media

import android.util.Base64

object NalUtil {
    /** 将 Annex-B 码流拆成不带 start code 的 NAL 单元。 */
    fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 3 <= data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) {
                    starts.add(i)
                    i += 3
                    continue
                }
                if (i + 3 < data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    starts.add(i)
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) {
            return if (data.isNotEmpty()) listOf(data) else emptyList()
        }
        val out = ArrayList<ByteArray>(starts.size)
        for (idx in starts.indices) {
            val start = starts[idx]
            val sc = if (start + 3 < data.size && data[start + 2] == 1.toByte()) 3 else 4
            val from = start + sc
            val to = if (idx + 1 < starts.size) starts[idx + 1] else data.size
            if (to > from) out.add(data.copyOfRange(from, to))
        }
        return out
    }

    /** 从 MediaCodec 的 csd-0 / csd-1 中提取 SPS/PPS。 */
    fun extractSpsPps(csd0: ByteArray?, csd1: ByteArray?): Pair<ByteArray, ByteArray>? {
        val nals = ArrayList<ByteArray>()
        fun addAll(b: ByteArray?) {
            if (b == null || b.isEmpty()) return
            val split = splitAnnexB(b)
            if (split.size > 1 || split.firstOrNull()?.let { isAnnexB(b) } == true) {
                nals.addAll(split)
            } else {
                // 可能是 AVCC（4 字节长度前缀）
                var off = 0
                while (off + 4 <= b.size) {
                    val len = ((b[off].toInt() and 0xFF) shl 24) or
                        ((b[off + 1].toInt() and 0xFF) shl 16) or
                        ((b[off + 2].toInt() and 0xFF) shl 8) or
                        (b[off + 3].toInt() and 0xFF)
                    off += 4
                    if (len <= 0 || off + len > b.size) break
                    nals.add(b.copyOfRange(off, off + len))
                    off += len
                }
                if (nals.isEmpty()) nals.add(b)
            }
        }
        addAll(csd0)
        addAll(csd1)
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (n in nals) {
            if (n.isEmpty()) continue
            when (n[0].toInt() and 0x1F) {
                7 -> if (sps == null) sps = n
                8 -> if (pps == null) pps = n
            }
        }
        return if (sps != null && pps != null) sps to pps else null
    }

    fun isAnnexB(data: ByteArray): Boolean =
        (data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 0.toByte() && data[3] == 1.toByte()) ||
            (data.size >= 3 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 1.toByte())

    fun base64(nal: ByteArray): String = Base64.encodeToString(nal, Base64.NO_WRAP)

    fun hex(data: ByteArray): String = buildString(data.size * 2) {
        data.forEach { append(String.format("%02X", it.toInt() and 0xFF)) }
    }
}
