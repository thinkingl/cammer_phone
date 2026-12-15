package top.lizhixing.cammerphone.protocol.gb28181

/** AAC-LC raw frame -> ADTS header，供 GB28181 PS 音频 PES 使用。 */
object AdtsUtil {
    fun wrap(aac: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val freqIndex = when (sampleRate) {
            96000 -> 0; 88200 -> 1; 64000 -> 2; 48000 -> 3
            44100 -> 4; 32000 -> 5; 24000 -> 6; 22050 -> 7
            16000 -> 8; 12000 -> 9; 11025 -> 10; 8000 -> 11
            else -> 8
        }
        val len = aac.size + 7
        val ch = channels.coerceIn(1, 7)
        return byteArrayOf(
            0xFF.toByte(), 0xF1.toByte(),
            ((1 shl 6) or (freqIndex shl 2) or (ch shr 2)).toByte(),
            (((ch and 3) shl 6) or (len shr 11)).toByte(),
            ((len shr 3) and 0xFF).toByte(),
            (((len and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte(),
        ) + aac
    }
}
