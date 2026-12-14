package top.lizhixing.cammerphone.media

import org.junit.Assert.assertEquals
import org.junit.Test
import top.lizhixing.cammerphone.config.FillMode
import java.util.Locale
import java.util.TimeZone

class OsdGeometryTest {

    @Test
    fun `time uses local timezone and millisecond precision`() {
        val millis = java.time.Instant.parse("2026-12-14T05:31:25.007Z").toEpochMilli()
        val shanghai = OsdText.formatTime(
            millis,
            TimeZone.getTimeZone("Asia/Shanghai"),
            Locale.US,
        )
        assertEquals("2026-12-14 13:31:25.007", shanghai)
    }

    @Test
    fun `crop preview osd sits inside the blue guide box`() {
        val output = OsdGeometry.previewOutputRect(
            contentAspect = 0.75f,
            targetAspect = 16f / 9f,
            previewW = 720f,
            previewH = 960f,
            mode = FillMode.CROP,
        )
        assertEquals(0f, output.x, 0.01f)
        assertEquals(277.5f, output.y, 0.01f)
        assertEquals(720f, output.width, 0.01f)
        assertEquals(405f, output.height, 0.01f)

        val osd = OsdGeometry.osdRect(output)
        assertEquals(0f, osd.x, 0.01f)
        assertEquals(277.5f, osd.y, 0.01f)
        assertEquals(720f, osd.width, 0.01f)
        assertEquals(90f, osd.height, 0.01f)
        assertEquals((160f / 1280f).toDouble(), (osd.height / osd.width).toDouble(), 1e-4)
    }

    @Test
    fun `landscape crop preview guide and osd`() {
        val output = OsdGeometry.previewOutputRect(
            contentAspect = 4f / 3f,
            targetAspect = 16f / 9f,
            previewW = 960f,
            previewH = 720f,
            mode = FillMode.CROP,
        )
        assertEquals(0f, output.x, 0.01f)
        assertEquals(90f, output.y, 0.01f)
        assertEquals(960f, output.width, 0.01f)
        assertEquals(540f, output.height, 0.01f)

        val osd = OsdGeometry.osdRect(output)
        assertEquals(120f, osd.height, 0.01f)
    }

    @Test
    fun `fit and stretch preview use the full output card`() {
        for (mode in listOf(FillMode.FIT, FillMode.STRETCH)) {
            val output = OsdGeometry.previewOutputRect(
                contentAspect = 0.75f,
                targetAspect = 16f / 9f,
                previewW = 960f,
                previewH = 540f,
                mode = mode,
            )
            assertEquals(mode.name, 0f, output.x, 0.01f)
            assertEquals(mode.name, 0f, output.y, 0.01f)
            assertEquals(mode.name, 960f, output.width, 0.01f)
            assertEquals(mode.name, 540f, output.height, 0.01f)

            val osd = OsdGeometry.osdRect(output)
            assertEquals(mode.name, 120f, osd.height, 0.01f)
        }
    }

    @Test
    fun `invalid preview size falls back to full rect`() {
        val output = OsdGeometry.previewOutputRect(0.75f, 16f / 9f, 0f, 0f, FillMode.CROP)
        assertEquals(0f, output.width, 0.01f)
        assertEquals(0f, output.height, 0.01f)
    }
    @Test
    fun `line1 resolves to device name when blank`() {
        assertEquals("camapp-test2", OsdText.resolveLine1("", "camapp-test2"))
        assertEquals("camapp-test2", OsdText.resolveLine1("   ", "camapp-test2"))
        assertEquals("自定义", OsdText.resolveLine1("自定义", "camapp-test2"))
        assertEquals("CammerPhone", OsdText.resolveLine1("", null))
        assertEquals("CammerPhone", OsdText.resolveLine1("", ""))
    }

}
