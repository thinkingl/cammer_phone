package top.lizhixing.cammerphone.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoRotationTest {

    @Test
    fun `phone rear uses device rotation and minus sign`() {
        // 手机竖屏：sensor 90, device 0
        assertEquals(90, VideoRotation.rear(90, 0, sign = -1))
        // 手机横屏：sensor 90, device 90 -> 0
        assertEquals(0, VideoRotation.rear(90, 90, sign = -1))
        assertTrue(VideoRotation.isPortrait(90))
        assertFalse(VideoRotation.isPortrait(0))
    }

    @Test
    fun `tablet landscape uses display rotation and plus sign`() {
        // 平板横屏：sensor 90, display 90, sign +1 -> 180（用户确认正确）
        assertEquals(180, VideoRotation.rear(90, 90, sign = 1))
        assertFalse(VideoRotation.isPortrait(180))
    }

    @Test
    fun `tablet portrait stays upright after pivot`() {
        // 平板竖起来：sensor 90, display 0, sign +1 -> 90
        assertEquals(90, VideoRotation.rear(90, 0, sign = 1))
        assertTrue(VideoRotation.isPortrait(90))
    }

    @Test
    fun `manual offset is applied on top of the device baseline`() {
        assertEquals(90, VideoRotation.rear(90, 0, sign = 1, offset = 0))
        assertEquals(180, VideoRotation.rear(90, 0, sign = 1, offset = 90))
    }

    @Test
    fun `front camera mirrors before applying offset`() {
        assertEquals(270, VideoRotation.front(270, 0, mirror = false))
        assertEquals(270, VideoRotation.front(270, 0, mirror = true))
        assertEquals(0, VideoRotation.front(270, 90, mirror = true))
    }
}
