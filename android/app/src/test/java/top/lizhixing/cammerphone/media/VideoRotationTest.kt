package top.lizhixing.cammerphone.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoRotationTest {

    @Test
    fun `phone rear portrait stays unchanged`() {
        // 手机竖屏：sensor 90, display 0, 无校准偏移
        assertEquals(90, VideoRotation.rear(90, 0))
        assertTrue(VideoRotation.isPortrait(90))
    }

    @Test
    fun `tablet landscape with the user's manual baseline`() {
        // 平板当前：sensor 90, display 90, 手工基线 +180 -> 180（用户确认正确）
        assertEquals(180, VideoRotation.rear(90, 90, offset = 180))
        assertFalse(VideoRotation.isPortrait(180))
    }

    @Test
    fun `tablet portrait rotates relative to the same baseline`() {
        // 平板竖起来：sensor 90, display 0, 同一手工基线 +180 -> 270
        assertEquals(270, VideoRotation.rear(90, 0, offset = 180))
        assertTrue(VideoRotation.isPortrait(270))
    }

    @Test
    fun `phone rear landscape is upright without offset`() {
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
