package top.lizhixing.cammerphone.media

import org.junit.Assert.assertEquals
import org.junit.Test

class PtsClockTest {

    @Test
    fun `first sample becomes zero and later samples are relative`() {
        val clock = PtsClock()
        assertEquals(0L, clock.toMediaUs(1_000_000L))
        assertEquals(40_000L, clock.toMediaUs(1_040_000L))
    }

    @Test
    fun `same clock keeps timeline continuous across encoder rebuild`() {
        val clock = PtsClock()
        assertEquals(0L, clock.toMediaUs(5_000_000L))
        assertEquals(500_000L, clock.toMediaUs(5_500_000L))
        // 模拟重建编码器后继续使用同一个 clock
        assertEquals(540_000L, clock.toMediaUs(5_540_000L))
    }

    @Test
    fun `new clock restarts at zero for a fresh stream`() {
        val a = PtsClock()
        assertEquals(0L, a.toMediaUs(9_000_000L))
        val b = PtsClock()
        assertEquals(0L, b.toMediaUs(12_000_000L))
    }
}
