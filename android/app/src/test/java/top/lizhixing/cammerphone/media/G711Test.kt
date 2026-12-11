package top.lizhixing.cammerphone.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class G711Test {

    @Test
    fun `alaw and ulaw round trip within telephone quality`() {
        for (law in G711Law.entries) {
            val samples = shortArrayOf(0, 1, -1, 100, -100, 1000, -1000, 8000, -8000, 30000, -30000)
            val decoded = G711.decode(G711.encode(samples, law), law)
            for (i in samples.indices) {
                val tolerance = maxOf(400.0, abs(samples[i].toInt()) * 0.25)
                assertTrue(
                    "${law.name} sample ${samples[i]} -> ${decoded[i]}",
                    abs(decoded[i].toInt() - samples[i].toInt()) <= tolerance,
                )
            }
        }
    }

    @Test
    fun `decode produces expected sample count`() {
        val payload = ByteArray(160) { 0x55 }
        assertEquals(160, G711.decode(payload, G711Law.ALAW).size)
        assertEquals(160, G711.decode(payload, G711Law.ULAW).size)
    }

    @Test
    fun `16k mono resamples to 8k mono`() {
        val frames = 1600 // 100 ms @ 16 kHz
        val pcm = ByteArray(frames * 2)
        for (i in 0 until frames) {
            val v = 1000
            pcm[i * 2] = (v and 0xFF).toByte()
            pcm[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val out = PcmResampler.to8kMono(pcm, pcm.size, 16000, 1)
        assertEquals(800 * 2, out.size)
        // 常数信号重采样后仍应接近 1000
        val lo = out[0].toInt() and 0xFF
        val hi = out[1].toInt()
        val v = ((hi shl 8) or lo).toShort()
        assertEquals(1000.0, v.toDouble(), 1.0)
    }

    @Test
    fun `stereo input is mixed to mono`() {
        val frames = 800
        val pcm = ByteArray(frames * 4)
        for (i in 0 until frames) {
            val l = 1000
            val r = 3000
            pcm[i * 4] = (l and 0xFF).toByte()
            pcm[i * 4 + 1] = ((l shr 8) and 0xFF).toByte()
            pcm[i * 4 + 2] = (r and 0xFF).toByte()
            pcm[i * 4 + 3] = ((r shr 8) and 0xFF).toByte()
        }
        val out = PcmResampler.to8kMono(pcm, pcm.size, 16000, 2)
        assertEquals(400 * 2, out.size)
        val v = (((out[1].toInt()) shl 8) or (out[0].toInt() and 0xFF)).toShort()
        assertEquals(2000.0, v.toDouble(), 2.0)
    }
}
