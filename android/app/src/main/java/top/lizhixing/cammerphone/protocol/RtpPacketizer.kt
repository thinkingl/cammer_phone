package top.lizhixing.cammerphone.protocol

import kotlin.random.Random

class RtpPacketizer(
    private val payloadType: Int,
    private val clockRate: Int,
) {
    var ssrc: Int = Random.nextInt()
        private set
    private var sequence: Int = Random.nextInt(0x10000)
    var packetCount: Long = 0
        private set
    var octetCount: Long = 0
        private set
    var lastTimestamp: Long = 0
        private set

    fun timestampFromPts(ptsUs: Long): Long = (ptsUs * clockRate / 1_000_000L) and 0xFFFFFFFFL

    fun setTimestamp(ts: Long) {
        lastTimestamp = ts and 0xFFFFFFFFL
    }

    fun packetizeH264(nal: ByteArray, timestamp: Long, marker: Boolean): List<ByteArray> {
        if (nal.isEmpty()) return emptyList()
        val ts = timestamp and 0xFFFFFFFFL
        lastTimestamp = ts
        val maxPayload = 1200
        if (nal.size <= maxPayload) {
            val pkt = header(marker, ts) + nal
            packetCount++
            octetCount += nal.size
            return listOf(pkt)
        }
        val out = ArrayList<ByteArray>()
        val indicator = ((nal[0].toInt() and 0xE0) or 28).toByte()
        val type = (nal[0].toInt() and 0x1F)
        var off = 1
        var first = true
        while (off < nal.size) {
            val end = minOf(off + maxPayload, nal.size)
            val last = end >= nal.size
            var b1 = type
            if (first) b1 = b1 or 0x80
            if (last) b1 = b1 or 0x40
            val payload = ByteArray(2 + (end - off))
            payload[0] = indicator
            payload[1] = b1.toByte()
            System.arraycopy(nal, off, payload, 2, end - off)
            out.add(header(if (last) marker else false, ts) + payload)
            packetCount++
            octetCount += payload.size
            off = end
            first = false
        }
        return out
    }

    fun packetizeAac(aac: ByteArray, timestamp: Long): ByteArray {
        val ts = timestamp and 0xFFFFFFFFL
        lastTimestamp = ts
        // RFC 3640 AAC-hbr：16bit AU-headers-length + 16bit AU-header(size/index)
        val auHeader = ((aac.size and 0x1FFF) shl 3) or 0
        val payload = ByteArray(4 + aac.size)
        payload[0] = 0x00
        payload[1] = 0x10 // AU-headers-length = 16 bits
        payload[2] = ((auHeader ushr 8) and 0xFF).toByte()
        payload[3] = (auHeader and 0xFF).toByte()
        System.arraycopy(aac, 0, payload, 4, aac.size)
        packetCount++
        octetCount += aac.size
        return header(true, ts) + payload
    }

    private fun header(marker: Boolean, timestamp: Long): ByteArray {
        val seq = sequence
        sequence = (sequence + 1) and 0xFFFF
        val h = ByteArray(12)
        h[0] = 0x80.toByte()
        h[1] = (((if (marker) 0x80 else 0x00) or (payloadType and 0x7F))).toByte()
        h[2] = ((seq ushr 8) and 0xFF).toByte()
        h[3] = (seq and 0xFF).toByte()
        h[4] = ((timestamp ushr 24) and 0xFF).toByte()
        h[5] = ((timestamp ushr 16) and 0xFF).toByte()
        h[6] = ((timestamp ushr 8) and 0xFF).toByte()
        h[7] = (timestamp and 0xFF).toByte()
        h[8] = ((ssrc ushr 24) and 0xFF).toByte()
        h[9] = ((ssrc ushr 16) and 0xFF).toByte()
        h[10] = ((ssrc ushr 8) and 0xFF).toByte()
        h[11] = (ssrc and 0xFF).toByte()
        return h
    }
}
