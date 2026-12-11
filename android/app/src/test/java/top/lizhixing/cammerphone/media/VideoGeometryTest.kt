package top.lizhixing.cammerphone.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import top.lizhixing.cammerphone.config.FillMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 用标准测试图模拟摄像头帧，走和线上完全相同的 [VideoGeometry]，
 * 验证 裁切 / 适应 / 拉伸 / 预览蓝框 的几何结果。
 *
 * 测试图：
 * - 深灰底 + 网格，便于观察缩放；
 * - 中央白色圆，用来量宽高比（圆必须一直是圆，除非拉伸模式）；
 * - 四角红/绿/蓝/黄方块，用来判断裁切掉了哪些区域。
 *
 * 生成的样例图在 app/build/geometry-samples/（PNG），可直接打开对照。
 */
class VideoGeometryTest {

    private val outDir = File("build/geometry-samples").apply { mkdirs() }

    // ---------------------------------------------------------------- 纯几何

    @Test
    fun `viewport numbers match design`() {
        // 竖屏内容 3:4 -> 1280x720
        assertEquals(Viewport(0, -493, 1280, 1707), vp(0.75f, 1280, 720, FillMode.CROP))
        assertEquals(Viewport(370, 0, 540, 720), vp(0.75f, 1280, 720, FillMode.FIT))
        assertEquals(Viewport(0, 0, 1280, 720), vp(0.75f, 1280, 720, FillMode.STRETCH))

        // 竖屏内容 -> 720x1280
        assertEquals(Viewport(-120, 0, 960, 1280), vp(0.75f, 720, 1280, FillMode.CROP))
        assertEquals(Viewport(0, 160, 720, 960), vp(0.75f, 720, 1280, FillMode.FIT))

        // 横屏 4:3 内容 -> 16:9
        assertEquals(Viewport(0, -120, 1280, 960), vp(4f / 3f, 1280, 720, FillMode.CROP))
        assertEquals(Viewport(160, 0, 960, 720), vp(4f / 3f, 1280, 720, FillMode.FIT))

        // 未知比例时退回全屏，避免除零
        assertEquals(Viewport(0, 0, 1280, 720), vp(0f, 1280, 720, FillMode.CROP))
    }

    @Test
    fun `crop and fit preserve content aspect and stay centered`() {
        val aspects = listOf(0.5625f, 0.75f, 1f, 4f / 3f, 16f / 9f, 2f)
        val targets = listOf(720 to 1280, 1280 to 720, 1080 to 1920, 1920 to 1080)
        for (ac in aspects) {
            for ((w, h) in targets) {
                for (mode in listOf(FillMode.CROP, FillMode.FIT)) {
                    val v = vp(ac, w, h, mode)
                    val label = "ac=$ac ${w}x$h $mode $v"
                    assertTrue("viewport must be positive: $label", v.width > 0 && v.height > 0)
                    assertEquals(
                        "aspect $label",
                        ac.toDouble(),
                        v.width.toDouble() / v.height,
                        0.02,
                    )
                    assertTrue("x centered: $label", abs(2 * v.x + v.width - w) <= 1)
                    assertTrue("y centered: $label", abs(2 * v.y + v.height - h) <= 1)
                    if (mode == FillMode.CROP) {
                        assertTrue("crop covers width: $label", v.width >= w)
                        assertTrue("crop covers height: $label", v.height >= h)
                    } else {
                        assertTrue("fit inside width: $label", v.width <= w)
                        assertTrue("fit inside height: $label", v.height <= h)
                    }
                }
            }
        }
    }

    @Test
    fun `guide box equals stream visible fraction`() {
        // 竖屏 3:4 预览框 720x960，推流 16:9
        val portrait = VideoGeometry.guideBox(0.75f, 16f / 9f, 720f, 960f)
        assertEquals(0f, portrait.x, 0.01f)
        assertEquals(277.5f, portrait.y, 0.01f)
        assertEquals(720f, portrait.width, 0.01f)
        assertEquals(405f, portrait.height, 0.01f)
        assertEquals((16f / 9f).toDouble(), portrait.aspect.toDouble(), 0.001)
        val (fw, fh) = VideoGeometry.visibleFraction(0.75f, 16f / 9f)
        assertEquals(fw.toDouble(), (portrait.width / 720f).toDouble(), 1e-4)
        assertEquals(fh.toDouble(), (portrait.height / 960f).toDouble(), 1e-4)
        assertEquals(0.421875f, fh, 1e-4f)

        // 横屏 4:3 预览框 960x720，推流 16:9：裁上下
        val landscape = VideoGeometry.guideBox(4f / 3f, 16f / 9f, 960f, 720f)
        assertEquals(0f, landscape.x, 0.01f)
        assertEquals(90f, landscape.y, 0.01f)
        assertEquals(960f, landscape.width, 0.01f)
        assertEquals(540f, landscape.height, 0.01f)

        // 比目标更宽的内容：裁左右
        val wide = VideoGeometry.guideBox(2f, 16f / 9f, 1000f, 500f)
        assertEquals(55.56f, wide.x, 0.01f)
        assertEquals(0f, wide.y, 0.01f)
        assertEquals(888.9f, wide.width, 0.1f)
        assertEquals(500f, wide.height, 0.01f)
    }

    // ---------------------------------------------------------------- 位图结果

    @Test
    fun `portrait crop stream keeps aspect and shows central band`() {
        val src = makeSource(960, 1280)
        save(src, "01_source_portrait_960x1280.png")

        val out = renderStream(src, 1280, 720, FillMode.CROP)
        save(out, "02_stream_crop_1280x720.png")

        val circle = out.whiteBounds()
        assertEquals("circle must stay round in crop mode", 1.0, circle.aspect.toDouble(), 0.05)
        assertTrue("circle centered x: ${circle.cx}", abs(circle.cx - 640f) <= 2f)
        assertTrue("circle centered y: ${circle.cy}", abs(circle.cy - 360f) <= 2f)
        assertEquals("crop covers every pixel", 0L, out.blackPixels().toLong())

        // 上下角标都不在中间 42.2% 的可见带里
        assertFalse("red corner must be cropped", out.hasColor(RED))
        assertFalse("green corner must be cropped", out.hasColor(GREEN))
        assertFalse("blue corner must be cropped", out.hasColor(BLUE))
        assertFalse("yellow corner must be cropped", out.hasColor(YELLOW))

        // 可见比例 = 720 / 1707
        val v = vp(0.75f, 1280, 720, FillMode.CROP)
        assertEquals((720f / v.height).toDouble(), 0.421875, 0.001)
    }

    @Test
    fun `landscape crop stream keeps aspect and crops top bottom`() {
        val src = makeSource(1280, 960)
        save(src, "03_source_landscape_1280x960.png")

        val out = renderStream(src, 1280, 720, FillMode.CROP)
        save(out, "04_stream_crop_landscape_1280x720.png")

        val circle = out.whiteBounds()
        assertEquals(1.0, circle.aspect.toDouble(), 0.05)
        assertEquals("crop covers every pixel", 0L, out.blackPixels().toLong())
        assertFalse("top-left must be cropped", out.hasColor(RED))
        assertFalse("top-right must be cropped", out.hasColor(GREEN))
        assertFalse("bottom-left must be cropped", out.hasColor(BLUE))
        assertFalse("bottom-right must be cropped", out.hasColor(YELLOW))
    }

    @Test
    fun `portrait fit stream keeps aspect and adds black bars`() {
        val src = makeSource(960, 1280)
        val out = renderStream(src, 1280, 720, FillMode.FIT)
        save(out, "05_stream_fit_1280x720.png")

        // viewport x=370,w=540 -> 左右各约 370px 黑边
        assertTrue("left bar black", out.columnsBlack(0, 369))
        assertTrue("right bar black", out.columnsBlack(910, 1279))
        assertFalse("content column is not black", out.columnsBlack(500, 780))

        val circle = out.whiteBounds()
        assertEquals("circle must stay round in fit mode", 1.0, circle.aspect.toDouble(), 0.05)
        assertTrue("full content visible: red", out.hasColor(RED))
        assertTrue("full content visible: green", out.hasColor(GREEN))
        assertTrue("full content visible: blue", out.hasColor(BLUE))
        assertTrue("full content visible: yellow", out.hasColor(YELLOW))
    }

    @Test
    fun `stretch distorts by expected factor`() {
        val src = makeSource(960, 1280)
        val out = renderStream(src, 1280, 720, FillMode.STRETCH)
        save(out, "06_stream_stretch_1280x720.png")

        val expected = (1280f / 720f) / (960f / 1280f) // 2.370
        val circle = out.whiteBounds()
        assertEquals("stretch factor", expected.toDouble(), circle.aspect.toDouble(), 0.08)
        assertEquals("stretch covers every pixel", 0L, out.blackPixels().toLong())
        assertTrue(out.hasColor(RED))
        assertTrue(out.hasColor(GREEN))
        assertTrue(out.hasColor(BLUE))
        assertTrue(out.hasColor(YELLOW))
    }

    @Test
    fun `crop preview guide marks exactly the streamed band`() {
        val src = makeSource(960, 1280)
        val boxW = 720
        val boxH = 960 // 比例 = 0.75，即完整内容
        val (preview, guide) = renderCropPreview(src, boxW, boxH)
        save(preview, "07_preview_crop_guide_720x960.png")

        assertEquals(0f, guide.x, 0.5f)
        assertEquals(277.5f, guide.y, 0.5f)
        assertEquals(720f, guide.width, 0.5f)
        assertEquals(405f, guide.height, 0.5f)
        assertEquals((16f / 9f).toDouble(), guide.aspect.toDouble(), 0.002)

        // 蓝线画在 guide 的上下边界
        val (topBlue, bottomBlue) = preview.blueStrokeRows(boxW / 2)
        assertTrue("top blue line at ${guide.y}, got $topBlue", abs(topBlue - guide.y) <= 2f)
        assertTrue(
            "bottom blue line at ${guide.y + guide.height}, got $bottomBlue",
            abs(bottomBlue - (guide.y + guide.height)) <= 2f,
        )

        // 蓝框高度比例 == 推流可见高度比例
        val streamVp = vp(0.75f, 1280, 720, FillMode.CROP)
        assertEquals((720f / streamVp.height).toDouble(), (guide.height / boxH).toDouble(), 0.002)

        // 蓝框外被压暗，框内保持原样
        val plain = renderPlain(src, boxW, boxH)
        assertTrue(
            "outside guide must be dimmed",
            preview.brightness(20, 100) < plain.brightness(20, 100),
        )
        assertEquals(
            "inside guide must be unchanged",
            plain.brightness(20, 480),
            preview.brightness(20, 480),
        )
    }

    @Test
    fun `fit preview is wysiwyg`() {
        val src = makeSource(960, 1280)
        val preview = renderStream(src, 960, 540, FillMode.FIT) // 预览框 = 输出比例
        save(preview, "08_preview_fit_960x540.png")

        val pv = vp(0.75f, 960, 540, FillMode.FIT)
        val stream = vp(0.75f, 1280, 720, FillMode.FIT)
        assertEquals(
            "fit preview content box has same aspect",
            stream.width.toDouble() / stream.height,
            pv.width.toDouble() / pv.height,
            0.01,
        )
        assertEquals(
            "fit preview content box same normalized x",
            stream.x.toDouble() / stream.width,
            pv.x.toDouble() / pv.width,
            0.01,
        )
        assertEquals(
            "fit preview content box same normalized y",
            stream.y.toDouble() / stream.height,
            pv.y.toDouble() / pv.height,
            0.01,
        )
        assertTrue("preview has left black bar", preview.columnsBlack(0, pv.x - 1))
        assertTrue("preview has right black bar", preview.columnsBlack(pv.right, 959))
    }

    // ---------------------------------------------------------------- 工具

    private fun vp(aspect: Float, w: Int, h: Int, mode: FillMode): Viewport =
        VideoGeometry.viewport(aspect, w, h, mode)

    private fun makeSource(w: Int, h: Int): TestImage {
        val img = TestImage(w, h)
        img.fillRect(0, 0, w, h, rgb(16, 16, 16))
        for (x in 0 until w step 80) img.fillRect(x, 0, 1, h, rgb(48, 48, 48))
        for (y in 0 until h step 80) img.fillRect(0, y, w, 1, rgb(48, 48, 48))

        val m = 64
        img.fillRect(0, 0, m, m, RED)
        img.fillRect(w - m, 0, m, m, GREEN)
        img.fillRect(0, h - m, m, m, BLUE)
        img.fillRect(w - m, h - m, m, m, YELLOW)

        val r = (min(w, h) * 0.15f).toInt()
        img.fillCircle(w / 2, h / 2, r, WHITE)
        return img
    }

    /** 与 GL 完全一致：把整幅内容画到 viewport，超出 framebuffer 的部分被裁掉。 */
    private fun renderStream(src: TestImage, dstW: Int, dstH: Int, mode: FillMode): TestImage {
        val v = vp(src.width.toFloat() / src.height, dstW, dstH, mode)
        return renderWithViewport(src, dstW, dstH, v)
    }

    private fun renderWithViewport(src: TestImage, dstW: Int, dstH: Int, v: Viewport): TestImage {
        val out = TestImage(dstW, dstH)
        out.fillRect(0, 0, dstW, dstH, BLACK)
        // GL viewport 是左下角原点，测试图是左上角原点
        val top = dstH - v.y - v.height
        out.scaledDraw(src, v.x, top, v.width, v.height)
        return out
    }

    private fun renderPlain(src: TestImage, boxW: Int, boxH: Int): TestImage {
        val out = TestImage(boxW, boxH)
        out.scaledDraw(src, 0, 0, boxW, boxH)
        return out
    }

    /** 预览：完整内容 + 框外压暗 + 蓝色裁切框。 */
    private fun renderCropPreview(src: TestImage, boxW: Int, boxH: Int): Pair<TestImage, BoxF> {
        val out = renderPlain(src, boxW, boxH)
        val guide = VideoGeometry.guideBox(
            src.width.toFloat() / src.height,
            16f / 9f,
            boxW.toFloat(),
            boxH.toFloat(),
        )
        val gx = guide.x.roundToInt()
        val gy = guide.y.roundToInt()
        val gw = guide.width.roundToInt()
        val gh = guide.height.roundToInt()
        out.dimOutside(gx, gy, gw, gh, 0x66)
        out.strokeRect(gx, gy, gw, gh, 3, rgb(0, 122, 255))
        return out to guide
    }

    private fun save(img: TestImage, name: String) {
        File(outDir, name).writeBytes(img.toPng())
    }
}

// -------------------------------------------------------------------- 测试图

private const val BLACK = 0xFF000000.toInt()
private const val WHITE = 0xFFFFFFFF.toInt()
private const val RED = 0xFFFF0000.toInt()
private const val GREEN = 0xFF00FF00.toInt()
private const val BLUE = 0xFF0000FF.toInt()
private const val YELLOW = 0xFFFFFF00.toInt()

private fun rgb(r: Int, g: Int, b: Int): Int =
    0xFF000000.toInt() or (r shl 16) or (g shl 8) or b

private class TestImage(val width: Int, val height: Int) {
    val pixels = IntArray(width * height) { BLACK }

    fun fillRect(x0: Int, y0: Int, w: Int, h: Int, color: Int) {
        for (y in maxOf(0, y0) until minOf(height, y0 + h)) {
            for (x in maxOf(0, x0) until minOf(width, x0 + w)) {
                pixels[y * width + x] = color
            }
        }
    }

    fun fillCircle(cx: Int, cy: Int, r: Int, color: Int) {
        val r2 = r * r
        for (y in maxOf(0, cy - r) until minOf(height, cy + r + 1)) {
            for (x in maxOf(0, cx - r) until minOf(width, cx + r + 1)) {
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy <= r2) pixels[y * width + x] = color
            }
        }
    }

    /** 最近邻缩放整幅图到目标矩形，超出本图的部分直接裁掉。 */
    fun scaledDraw(src: TestImage, x0: Int, y0: Int, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        for (dy in 0 until h) {
            val y = y0 + dy
            if (y !in 0 until height) continue
            val sy = (dy.toLong() * src.height / h).toInt().coerceIn(0, src.height - 1)
            for (dx in 0 until w) {
                val x = x0 + dx
                if (x !in 0 until width) continue
                val sx = (dx.toLong() * src.width / w).toInt().coerceIn(0, src.width - 1)
                pixels[y * width + x] = src.pixels[sy * src.width + sx]
            }
        }
    }

    fun dimOutside(x0: Int, y0: Int, w: Int, h: Int, alpha: Int) {
        val keep = 255 - alpha
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (x in x0 until x0 + w && y in y0 until y0 + h) continue
                val p = pixels[y * width + x]
                val r = (((p shr 16) and 0xFF) * keep) / 255
                val g = (((p shr 8) and 0xFF) * keep) / 255
                val b = ((p and 0xFF) * keep) / 255
                pixels[y * width + x] = rgb(r, g, b)
            }
        }
    }

    fun strokeRect(x0: Int, y0: Int, w: Int, h: Int, thickness: Int, color: Int) {
        fillRect(x0, y0, w, thickness, color)
        fillRect(x0, y0 + h - thickness, w, thickness, color)
        fillRect(x0, y0, thickness, h, color)
        fillRect(x0 + w - thickness, y0, thickness, h, color)
    }

    fun whiteBounds(): Bounds {
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) {
            for (x in 0 until width) {
                val p = pixels[y * width + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (r >= 200 && g >= 200 && b >= 200) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        assertTrue("white circle not found", maxX >= 0)
        return Bounds(minX, minY, maxX - minX + 1, maxY - minY + 1)
    }

    fun hasColor(color: Int, tol: Int = 12): Boolean {
        val tr = (color shr 16) and 0xFF
        val tg = (color shr 8) and 0xFF
        val tb = color and 0xFF
        for (p in pixels) {
            if (abs(((p shr 16) and 0xFF) - tr) <= tol &&
                abs(((p shr 8) and 0xFF) - tg) <= tol &&
                abs((p and 0xFF) - tb) <= tol
            ) {
                return true
            }
        }
        return false
    }

    fun blackPixels(): Int = pixels.count { (it and 0xFFFFFF) == 0 }

    fun columnsBlack(x0: Int, x1: Int): Boolean {
        if (x0 > x1) return true
        for (y in 0 until height) {
            for (x in x0..x1) {
                if ((pixels[y * width + x] and 0xFFFFFF) != 0) return false
            }
        }
        return true
    }

    /** 在指定列上找蓝色描边的上下边界。 */
    fun blueStrokeRows(x: Int): Pair<Int, Int> {
        var minY = -1
        var maxY = -1
        for (y in 0 until height) {
            val p = pixels[y * width + x]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            if (b >= 180 && r <= 90 && g in 70..180) {
                if (minY < 0) minY = y
                maxY = y
            }
        }
        assertTrue("blue guide stroke not found at column $x", minY >= 0)
        return minY to maxY
    }

    fun brightness(x: Int, y: Int): Int {
        val p = pixels[y * width + x]
        return (((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)) / 3
    }

    /** 最小 PNG 编码器（RGB8，无依赖），方便直接打开检查。 */
    fun toPng(): ByteArray {
        val raw = ByteArray((width * 3 + 1) * height)
        var i = 0
        for (y in 0 until height) {
            raw[i++] = 0 // filter: none
            for (x in 0 until width) {
                val p = pixels[y * width + x]
                raw[i++] = ((p shr 16) and 0xFF).toByte()
                raw[i++] = ((p shr 8) and 0xFF).toByte()
                raw[i++] = (p and 0xFF).toByte()
            }
        }
        val compressed = ByteArrayOutputStream().use { bos ->
            val deflater = Deflater(Deflater.BEST_SPEED)
            deflater.setInput(raw)
            deflater.finish()
            val buf = ByteArray(64 * 1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                bos.write(buf, 0, n)
            }
            deflater.end()
            bos.toByteArray()
        }
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        writeChunk(out, "IHDR", ByteArray(13).also {
            putInt(it, 0, width)
            putInt(it, 4, height)
            it[8] = 8  // bit depth
            it[9] = 2  // color type: RGB
            it[10] = 0 // compression
            it[11] = 0 // filter
            it[12] = 0 // interlace
        })
        writeChunk(out, "IDAT", compressed)
        writeChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val len = ByteArray(4)
        putInt(len, 0, data.size)
        out.write(len)
        val t = type.toByteArray(Charsets.US_ASCII)
        out.write(t)
        out.write(data)
        val crc = CRC32()
        crc.update(t)
        crc.update(data)
        val c = ByteArray(4)
        putInt(c, 0, crc.value.toInt())
        out.write(c)
    }

    private fun putInt(b: ByteArray, offset: Int, v: Int) {
        b[offset] = (v ushr 24).toByte()
        b[offset + 1] = (v ushr 16).toByte()
        b[offset + 2] = (v ushr 8).toByte()
        b[offset + 3] = v.toByte()
    }
}

private data class Bounds(val x: Int, val y: Int, val w: Int, val h: Int) {
    val aspect: Float get() = w.toFloat() / h
    val cx: Float get() = x + w / 2f
    val cy: Float get() = y + h / 2f
}
