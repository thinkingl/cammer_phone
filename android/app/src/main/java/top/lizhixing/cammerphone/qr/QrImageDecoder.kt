package top.lizhixing.cammerphone.qr

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer

/** 从 ARGB 像素解码二维码；仅支持 QR，供相机预览帧扫描和单元测试复用。 */
object QrImageDecoder {
    private val hints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.ALSO_INVERTED to true,
        DecodeHintType.CHARACTER_SET to "UTF-8",
    )

    fun decodeArgb(pixels: IntArray, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        return try {
            val source = RGBLuminanceSource(width, height, pixels)
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val reader = MultiFormatReader().apply { setHints(hints) }
            reader.decodeWithState(bitmap).text
        } catch (_: Throwable) {
            null
        }
    }

    /** 从相机 Y 平面（YUV_420_888 的 luminance）解码二维码。 */
    fun decodeLuma(luma: ByteArray, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || luma.size < width * height) return null
        return try {
            val source = PlanarYUVLuminanceSource(luma, width, height, 0, 0, width, height, false)
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val reader = MultiFormatReader().apply { setHints(hints) }
            reader.decodeWithState(bitmap).text
        } catch (_: Throwable) {
            null
        }
    }

    /** Y 平面依次尝试 0/90/180/270 度方向，兼容相机 sensor 方向。 */
    fun decodeLumaAutoRotate(luma: ByteArray, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || luma.size < width * height) return null
        decodeLuma(luma, width, height)?.let { return it }
        var current = luma
        var w = width
        var h = height
        repeat(3) {
            val rotated = ByteArray(w * h)
            // 顺时针旋转 90°：新画布 h x w
            for (y in 0 until h) {
                val srcRow = y * w
                for (x in 0 until w) {
                    rotated[x * h + (h - 1 - y)] = current[srcRow + x]
                }
            }
            current = rotated
            val oldW = w
            w = h
            h = oldW
            decodeLuma(current, w, h)?.let { return it }
        }
        return null
    }

    /**
     * 依次尝试 0/90/180/270 度方向，兼容 TextureView 预览旋转或相机 sensor 方向。
     * 仅在原方向解码失败时才旋转重试，正常扫描开销不变。
     */
    fun decodeArgbAutoRotate(pixels: IntArray, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        decodeArgb(pixels, width, height)?.let { return it }
        var current = pixels.copyOf(width * height)
        var w = width
        var h = height
        repeat(3) {
            val rotated = IntArray(w * h)
            // 顺时针旋转 90°：新画布 h x w
            for (y in 0 until h) {
                val srcRow = y * w
                for (x in 0 until w) {
                    val dstX = h - 1 - y
                    val dstY = x
                    rotated[dstY * h + dstX] = current[srcRow + x]
                }
            }
            current = rotated
            val oldW = w
            w = h
            h = oldW
            decodeArgb(current, w, h)?.let { return it }
        }
        return null
    }
}
