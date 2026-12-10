package top.lizhixing.cammerphone.media

data class VideoCodecConfig(
    val sps: ByteArray,
    val pps: ByteArray,
    val width: Int,
    val height: Int,
    val fps: Int,
) {
    val profileLevelId: String
        get() {
            val s = sps
            // 跳过 Annex-B start code，定位 NAL header
            val off = when {
                s.size >= 4 && s[0] == 0.toByte() && s[1] == 0.toByte() && s[2] == 0.toByte() && s[3] == 1.toByte() -> 4
                s.size >= 3 && s[0] == 0.toByte() && s[1] == 0.toByte() && s[2] == 1.toByte() -> 3
                else -> 0
            }
            if (s.size < off + 4) return "42C01F"
            return String.format(
                "%02X%02X%02X",
                s[off + 1].toInt() and 0xFF,
                s[off + 2].toInt() and 0xFF,
                s[off + 3].toInt() and 0xFF,
            )
        }
}

data class AudioCodecConfig(
    val audioSpecificConfig: ByteArray,
    val sampleRate: Int,
    val channels: Int,
)
