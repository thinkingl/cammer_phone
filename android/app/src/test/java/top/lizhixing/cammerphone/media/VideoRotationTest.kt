package top.lizhixing.cammerphone.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoRotationTest {

    @Test
    fun `phone rear portrait uses sensor minus display`() {
        // 手机竖屏：sensor 90, display 0
        assertEquals(90, VideoRotation.rear(90, 0))
        assertTrue(VideoRotation.isPortrait(90))
    }

    @Test
    fun `tablet landscape rear uses display rotation not physical angle`() {
        // 平板横屏：sensor 90, display 90, 手工校准 +90
        assertEquals(90, VideoRotation.rear(90, 90, offset = 90))
        assertTrue(VideoRotation.isPortrait(90))
    }

    @Test
    fun `tablet rotated 180 keeps the calibrated extra 90`() {
        assertEquals(270, VideoRotation.rear(90, 270, offset = 90))
        assertTrue(VideoRotation.isPortrait(270))
    }

    @Test
    fun `phone rear landscape is upright without extra offset`() {
        assertEquals(0, VideoRotation.rear(90, 90))
        assertFalse(VideoRotation.isPortrait(0))
    }

    @Test
    fun `front camera mirrors before applying offset`() {
        assertEquals(270, VideoRotation.front(270, 0, mirror = false))
        assertEquals(270, VideoRotation.front(270, 0, mirror = true))
        assertEquals(0, VideoRotation.front(270, 90, mirror = true))
    }
}
