package top.lizhixing.cammerphone.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerfTextTest {

    private val metrics = PerfMetrics(
        width = 1920,
        height = 1080,
        actualFps = 23,
        targetFps = 25,
        encodedKbps = 3400,
        configuredKbps = 4000,
        cpuPercent = 34,
        cpuCurMhz = 1520,
        cpuMaxMhz = 2150,
        cpuHwMaxMhz = 2340,
        tempC = 54,
        batteryPercent = 87,
        uptimeSec = 3725,
        targetsOnline = 2,
        targetsTotal = 2,
    )

    @Test
    fun `five lines contain all requested metrics`() {
        val text = PerfText.lines(metrics).joinToString("\n")
        assertTrue(text.contains("1920x1080"))
        assertTrue(text.contains("23/25fps"))
        assertTrue(text.contains("3.4/4.0Mbps"))
        assertTrue(text.contains("APP 34%"))
        assertTrue(text.contains("1.52/2.15GHz"))
        assertTrue(text.contains("54°C"))
        assertTrue(text.contains("87%"))
        assertTrue(text.contains("01:02:05"))
        assertTrue(text.contains("2/2"))
    }

    @Test
    fun `empty metrics use placeholders`() {
        val lines = PerfText.lines(PerfMetrics())
        assertEquals("--  --/--fps", lines[0])
        assertTrue(lines[1].contains("0/0 kbps"))
        assertTrue(lines[2].contains("--/--"))
        assertTrue(lines[3].contains("--°C"))
        assertTrue(lines[3].contains("--%"))
        assertTrue(lines[4].contains("00:00:00"))
        assertTrue(lines[4].contains("--"))
    }

    @Test
    fun `uptime formats hours and days`() {
        assertEquals("00:00:00", PerfText.uptime(0))
        assertEquals("01:02:05", PerfText.uptime(3725))
        assertEquals("1d 01:01", PerfText.uptime(90_061))
    }

    @Test
    fun `warning thresholds highlight fps cpu temp and offline targets`() {
        assertTrue(PerfText.isWarning(metrics.copy(actualFps = 10), 0))
        assertFalse(PerfText.isWarning(metrics, 0))
        assertFalse(PerfText.isWarning(metrics.copy(cpuCurMhz = 1000, cpuMaxMhz = 2150), 2))
        assertFalse(PerfText.isWarning(metrics, 2))
        assertTrue(PerfText.isWarning(metrics.copy(cpuCurMhz = 1500, cpuMaxMhz = 1500), 2))
        assertTrue(PerfText.freqPair(1500, 1500, 2340).endsWith("↓"))
        assertTrue(PerfText.isWarning(metrics.copy(tempC = 60), 3))
        assertFalse(PerfText.isWarning(metrics.copy(tempC = 59), 3))
        assertTrue(PerfText.isWarning(metrics.copy(targetsOnline = 1), 4))
        assertFalse(PerfText.isWarning(metrics, 4))
    }
}
