package top.lizhixing.cammerphone.protocol.gb28181

import java.io.ByteArrayOutputStream

/**
 * 最小 MPEG-PS 封装，输出 H.264 + AAC（ADTS 已在音频帧内）到 GB28181 PS/RTP。
 * 参考 x-media 的 psmux 实现，保留 IDR 携带 system header + PSM 的行为。
 */
class PsMuxer {
    private companion object {
        const val VIDEO_TYPE_H264 = 0x1B
        const val AUDIO_TYPE_AAC = 0x0F
        const val VIDEO_STREAM_ID = 0xE0
        const val AUDIO_STREAM_ID = 0xC0
        const val MAX_PES_PAYLOAD = 60000
    }

    fun writeVideo(annexB: ByteArray, pts90: Long, isIdr: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(packHeader(pts90))
        if (isIdr) {
            out.write(systemHeader())
            out.write(psm())
        }
        var off = 0
        var first = true
        if (annexB.isEmpty()) {
            out.write(videoPes(ByteArray(0), pts90, first))
            return out.toByteArray()
        }
        while (off < annexB.size) {
            val end = minOf(off + MAX_PES_PAYLOAD, annexB.size)
            out.write(videoPes(annexB.copyOfRange(off, end), pts90, first))
            first = false
            off = end
        }
        return out.toByteArray()
    }

    /** 把音频 PES 追加到当前视频 AU 的 PS 里，保持一个 RTP burst 一个 marker。 */
    fun appendAudioPes(videoPs: ByteArray, aacAdts: ByteArray, pts90: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(videoPs)
        out.write(audioPes(aacAdts, pts90))
        return out.toByteArray()
    }

    fun writeAudio(aacAdts: ByteArray, pts90: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(packHeader(pts90))
        out.write(audioPes(aacAdts, pts90))
        return out.toByteArray()
    }

    private fun packHeader(ticks90k: Long): ByteArray {
        val t = if (ticks90k < 0) 0 else ticks90k
        val scr = (t * 300) and 0x1FFFFFFFFL
        return byteArrayOf(
            0x00, 0x00, 0x01, 0xBA.toByte(),
            (0x44 or (((scr shr 30) and 0x07).toInt() shl 3) or ((scr shr 28) and 0x03).toInt()).toByte(),
            ((scr shr 20) and 0xFF).toByte(),
            ((((scr shr 15) and 0x1F).toInt() shl 3) or 0x04 or ((scr shr 13) and 0x03).toInt()).toByte(),
            ((scr shr 5) and 0xFF).toByte(),
            (((scr and 0x1F).toInt() shl 3) or 0x04).toByte(),
            0x01,
            // program_mux_rate 70000 (3.5 Mbps)
            0x04, 0x45, 0xC3.toByte(),
            0xF8.toByte(),
        )
    }

    private fun systemHeader(): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(0x00)
        body.write(0x00)
        body.write(0x01)
        body.write(0xB9.toInt())
        body.write(0xE0.toInt())
        body.write(0xE0.toInt())
        body.write(0x80.toInt())
        body.write(0xC0.toInt())
        body.write(0x01)
        body.write(VIDEO_TYPE_H264)
        body.write(VIDEO_STREAM_ID)
        body.write(0xE1.toInt())
        body.write(0x00)
        body.write(AUDIO_TYPE_AAC)
        body.write(AUDIO_STREAM_ID)
        body.write(0xC0.toInt())
        body.write(0x03)
        val bytes = body.toByteArray()
        val len = bytes.size - 2
        bytes[0] = ((len shr 8) and 0xFF).toByte()
        bytes[1] = (len and 0xFF).toByte()
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x00, 0x01, 0xBB.toByte(), ((bytes.size shr 8) and 0xFF).toByte(), (bytes.size and 0xFF).toByte()))
        out.write(bytes)
        return out.toByteArray()
    }

    private fun psm(): ByteArray {
        val esm = byteArrayOf(
            VIDEO_TYPE_H264.toByte(), VIDEO_STREAM_ID.toByte(), 0x00, 0x00,
            AUDIO_TYPE_AAC.toByte(), AUDIO_STREAM_ID.toByte(), 0x00, 0x00,
        )
        val body = ByteArrayOutputStream()
        body.write(0xE0.toInt())
        body.write(0xFF.toInt())
        body.write(0x00)
        body.write(0x00)
        body.write((esm.size shr 8) and 0xFF)
        body.write(esm.size and 0xFF)
        body.write(esm)
        val withCrc = body.toByteArray()
        val crc = crc32Mpeg(withCrc)
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x00, 0x01, 0xBC.toByte(), ((withCrc.size + 4 shr 8) and 0xFF).toByte(), ((withCrc.size + 4) and 0xFF).toByte()))
        out.write(withCrc)
        out.write(byteArrayOf((crc shr 24).toByte(), (crc shr 16).toByte(), (crc shr 8).toByte(), crc.toByte()))
        return out.toByteArray()
    }

    private fun videoPes(payload: ByteArray, pts90: Long, withPts: Boolean): ByteArray {
        val hdrLen = if (withPts) 8 else 3
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x00, 0x01, VIDEO_STREAM_ID.toByte()))
        val pesLen = hdrLen + payload.size
        out.write((pesLen shr 8) and 0xFF)
        out.write(pesLen and 0xFF)
        if (withPts) {
            out.write(byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x05))
            out.write(encodePts(pts90))
        } else {
            out.write(byteArrayOf(0x80.toByte(), 0x00, 0x00))
        }
        out.write(payload)
        return out.toByteArray()
    }

    private fun audioPes(payload: ByteArray, pts90: Long): ByteArray {
        val hdrLen = 8
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x00, 0x01, AUDIO_STREAM_ID.toByte()))
        val pesLen = hdrLen + payload.size
        out.write((pesLen shr 8) and 0xFF)
        out.write(pesLen and 0xFF)
        out.write(byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x05))
        out.write(encodePts(pts90))
        out.write(payload)
        return out.toByteArray()
    }

    private fun encodePts(pts: Long): ByteArray {
        val p = pts and 0x1FFFFFFFFL
        return byteArrayOf(
            (0x21 or (((p shr 30) and 0x07).toInt() shl 1) or 1).toByte(),
            ((p shr 22) and 0xFF).toByte(),
            ((((p shr 14) and 0xFF).toInt() and 0xFE) or 1).toByte(),
            ((p shr 7) and 0xFF).toByte(),
            ((((p shl 1) and 0xFE).toInt()) or 1).toByte(),
        )
    }

    private fun crc32Mpeg(data: ByteArray): Int {
        var crc = 0xFFFFFFFF.toInt()
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if (crc and 0x80000000.toInt() != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1
            }
        }
        return crc
    }
}
