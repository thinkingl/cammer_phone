package top.lizhixing.cammerphone.media

/** GB28181 语音对讲常用的 G.711 编码。 */
enum class G711Law(val payloadType: Int, val sdpName: String) {
    ALAW(8, "PCMA"),
    ULAW(0, "PCMU");

    companion object {
        fun fromPayloadType(pt: Int): G711Law? = when (pt) {
            8 -> ALAW
            0 -> ULAW
            else -> null
        }

        fun fromRtpMap(value: String): G711Law? = when {
            value.contains("PCMA", true) -> ALAW
            value.contains("PCMU", true) -> ULAW
            else -> null
        }
    }
}

object G711 {

    fun encode(pcm: ShortArray, law: G711Law): ByteArray {
        val out = ByteArray(pcm.size)
        for (i in pcm.indices) {
            out[i] = when (law) {
                G711Law.ALAW -> encodeALaw(pcm[i].toInt())
                G711Law.ULAW -> encodeMuLaw(pcm[i].toInt())
            }
        }
        return out
    }

    fun decode(data: ByteArray, law: G711Law): ShortArray {
        val out = ShortArray(data.size)
        for (i in data.indices) {
            out[i] = when (law) {
                G711Law.ALAW -> decodeALaw(data[i].toInt() and 0xFF)
                G711Law.ULAW -> decodeMuLaw(data[i].toInt() and 0xFF)
            }
        }
        return out
    }

    private fun decodeALaw(value: Int): Short {
        var a = value xor 0x55
        var t = (a and 0x0F) shl 4
        val seg = (a and 0x70) shr 4
        when (seg) {
            0 -> t += 8
            1 -> t += 0x108
            else -> {
                t += 0x108
                t = t shl (seg - 1)
            }
        }
        return (if (a and 0x80 != 0) t else -t).toShort()
    }

    private fun encodeALaw(sample: Int): Byte {
        var pcm = sample shr 3
        val mask: Int
        if (pcm >= 0) {
            mask = 0xD5
        } else {
            mask = 0x55
            pcm = -pcm - 1
        }
        val seg = when {
            pcm <= 0x1F -> 0
            pcm <= 0x3F -> 1
            pcm <= 0x7F -> 2
            pcm <= 0xFF -> 3
            pcm <= 0x1FF -> 4
            pcm <= 0x3FF -> 5
            pcm <= 0x7FF -> 6
            pcm <= 0xFFF -> 7
            else -> return (0x7F xor mask).toByte()
        }
        var aval = seg shl 4
        aval = if (seg < 2) {
            aval or ((pcm shr 1) and 0x0F)
        } else {
            aval or ((pcm shr seg) and 0x0F)
        }
        return (aval xor mask).toByte()
    }

    private fun decodeMuLaw(value: Int): Short {
        val u = value.inv() and 0xFF
        var t = ((u and 0x0F) shl 3) + 0x84
        t = t shl ((u and 0x70) shr 4)
        return (if (u and 0x80 != 0) 0x84 - t else t - 0x84).toShort()
    }

    private fun encodeMuLaw(sample: Int): Byte {
        var pcm = sample
        val mask: Int
        if (pcm < 0) {
            pcm = -pcm
            mask = 0x7F
        } else {
            mask = 0xFF
        }
        if (pcm > 32635) pcm = 32635
        pcm += 0x84
        val seg = when {
            pcm <= 0xFF -> 0
            pcm <= 0x1FF -> 1
            pcm <= 0x3FF -> 2
            pcm <= 0x7FF -> 3
            pcm <= 0xFFF -> 4
            pcm <= 0x1FFF -> 5
            pcm <= 0x3FFF -> 6
            pcm <= 0x7FFF -> 7
            else -> return (0x7F xor mask).toByte()
        }
        val uval = (seg shl 4) or ((pcm shr (seg + 3)) and 0x0F)
        return (uval xor mask).toByte()
    }
}

/**
 * 把 16-bit PCM 转成 8 kHz 单声道 16-bit PCM，供 G.711 对讲使用。
 * 一般输入是 16 kHz；其他采样率使用线性插值，语声场景足够。
 */
object PcmResampler {
    fun to8kMono(data: ByteArray, length: Int, sampleRate: Int, channels: Int): ByteArray {
        if (sampleRate <= 0 || channels <= 0) return ByteArray(0)
        val frames = length / (2 * channels)
        if (frames <= 0) return ByteArray(0)
        val outFrames = (frames.toLong() * 8000L / sampleRate).toInt()
        val out = ByteArray(outFrames * 2)
        for (i in 0 until outFrames) {
            val pos = i.toDouble() * sampleRate / 8000.0
            val i0 = pos.toInt().coerceIn(0, frames - 1)
            val i1 = (i0 + 1).coerceAtMost(frames - 1)
            val frac = pos - i0
            var s0 = 0.0
            var s1 = 0.0
            for (c in 0 until channels) {
                s0 += sampleAt(data, i0 * channels + c)
                s1 += sampleAt(data, i1 * channels + c)
            }
            s0 /= channels
            s1 /= channels
            val v = (s0 * (1.0 - frac) + s1 * frac).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun sampleAt(data: ByteArray, frame: Int): Double {
        val i = frame * 2
        if (i + 1 >= data.size) return 0.0
        val lo = data[i].toInt() and 0xFF
        val hi = data[i + 1].toInt()
        return ((hi shl 8) or lo).toShort().toDouble()
    }
}
