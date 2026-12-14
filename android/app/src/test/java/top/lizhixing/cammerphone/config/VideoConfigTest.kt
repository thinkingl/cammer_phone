package top.lizhixing.cammerphone.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 旋转手机 / 改裁切方式 / 改校准角度不应该重建编码器和推流连接。
 * 这里把「是否需要重启」的判定固定成契约，避免以后又退化成整条链路重启。
 */
class VideoConfigTest {

    // 显式传全参数，避免测试环境访问 android.os.Build
    private val base = VideoConfig(
        width = 1280,
        height = 720,
        fps = 25,
        bitrateKbps = 1500,
        keyFrameIntervalSec = 1,
        facing = CameraFacing.BACK,
        rotation = -1,
        mirror = true,
        fillMode = FillMode.CROP,
        frontRotation = -1,
        frontMirror = false,
        backRotation = -1,
        backMirror = true,
        frontOffset = 0,
        backOffset = 0,
    )

    @Test
    fun `render-only changes do not require encoder restart`() {
        val renderOnly = listOf(
            base.copy(fillMode = FillMode.FIT),
            base.copy(fillMode = FillMode.STRETCH),
            base.copy(rotation = 0),
            base.copy(rotation = 90),
            base.copy(backOffset = 90),
            base.copy(backOffset = 180),
            base.copy(frontOffset = 270),
            base.copy(backMirror = false),
            base.copy(frontMirror = true),
            base.copy(mirror = false),
            base.copy(facing = CameraFacing.FRONT),
        )
        for (next in renderOnly) {
            assertFalse("must not restart: $next", base.requiresEncoderRestart(next))
        }
    }

    @Test
    fun `encoder changes require restart`() {
        val encoderChanges = listOf(
            base.copy(width = 1920, height = 1080),
            base.copy(height = 1080),
            base.copy(fps = 30),
            base.copy(bitrateKbps = 2500),
            base.copy(keyFrameIntervalSec = 2),
        )
        for (next in encoderChanges) {
            assertTrue("must restart: $next", base.requiresEncoderRestart(next))
        }
    }

    @Test
    fun `auto fps uses max camera rate label and requires encoder rebuild`() {
        val auto = base.copy(fps = VideoConfig.FPS_AUTO)
        assertEquals("Auto", auto.fpsLabel)
        assertEquals("1280x720@Auto 1500kbps", auto.label)
        assertTrue(base.requiresEncoderRestart(auto))
    }

    @Test
    fun `bitrate-only change can be applied without rebuilding encoder`() {
        val next = base.copy(bitrateKbps = 12_000)
        assertTrue(base.onlyBitrateChanged(next))
        assertFalse(base.onlyBitrateChanged(base.copy(width = 1920, height = 1080)))
        assertFalse(base.onlyBitrateChanged(base.copy(fps = 30)))
        assertFalse(base.onlyBitrateChanged(base))
    }
}
