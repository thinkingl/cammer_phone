package top.lizhixing.cammerphone.qr

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrImageDecoderTest {

    @Test
    fun `decodes generated qr pixels`() {
        val payload = "{\"schema\":\"cammerphone.target\",\"version\":1,\"target\":{\"protocol\":\"rtsp_push\",\"config\":{\"url\":\"rtsp://192.168.88.102:5544/cammer_phone\"}}}"
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 360, 360)
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        for (y in 0 until height) {
            for (x in 0 until width) {
                pixels[y * width + x] = if (matrix[x, y]) black else white
            }
        }
        assertEquals(payload, QrImageDecoder.decodeArgb(pixels, width, height))
    }

    @Test
    fun `auto rotate decodes rotated qr pixels`() {
        val payload = "{\"schema\":\"cammerphone.target\",\"version\":1}"
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 240, 240)
        val w = matrix.width
        val h = matrix.height
        val base = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        // 顺时针转 90°：原图像素移到旋转画布
        val rotated = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                rotated[x * h + (h - 1 - y)] = base[y * w + x]
            }
        }
        assertEquals(payload, QrImageDecoder.decodeArgbAutoRotate(rotated, h, w))
    }

    @Test
    fun `decodes full gb target payload at modest pixel size`() {
        val payload = "{\"schema\":\"cammerphone.target\",\"version\":1,\"target\":{\"name\":\"camapp-test2\",\"enabled\":true,\"protocol\":\"gb28181\",\"config\":{\"platformIp\":\"172.16.240.76\",\"platformPort\":33002,\"platformId\":\"32000000002000000000\",\"sipDomain\":\"3200000000\",\"deviceId\":\"32000000001120000046\",\"channelId\":\"32000000001320000203\",\"alarmChannelId\":\"32000000001340001381\",\"username\":\"camapp-test2\",\"password\":\"Camapp2026\",\"transport\":\"UDP\",\"deviceName\":\"camapp-test2\",\"manufacturer\":\"CammerPhone\",\"model\":\"CammerPhone\",\"firmware\":\"0.1.0\",\"heartbeatSec\":60,\"rtpMtu\":1200}}}"
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 520, 520)
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                pixels[y * width + x] = if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        assertEquals(payload, QrImageDecoder.decodeArgb(pixels, width, height))
    }

    @Test
    fun `decodes yuv luma and auto rotates`() {
        val payload = "{\"schema\":\"cammerphone.target\",\"version\":1}"
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 300, 300)
        val w = matrix.width
        val h = matrix.height
        val luma = ByteArray(w * h) { i ->
            val x = i % w
            val y = i / w
            if (matrix[x, y]) 0 else 255.toByte()
        }
        assertEquals(payload, QrImageDecoder.decodeLuma(luma, w, h))
        // 顺时针转 90° 后的 Y 平面
        val rotated = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                rotated[x * h + (h - 1 - y)] = luma[y * w + x]
            }
        }
        assertEquals(payload, QrImageDecoder.decodeLumaAutoRotate(rotated, h, w))
    }

    @Test
    fun `returns null for blank or invalid input`() {
        assertNull(QrImageDecoder.decodeArgb(IntArray(100) { 0xFFFFFFFF.toInt() }, 10, 10))
        assertNull(QrImageDecoder.decodeArgb(IntArray(0), 0, 0))
    }
}
