package top.lizhixing.cammerphone.protocol.gb28181

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackControlTest {

    @Test
    fun `parses PLAY with Scale`() {
        val cmd = PlaybackControlProtocol.parseManSrtsp("PLAY RTSP/1.0\r\nCSeq: 2\r\nScale: 2.00")!!
        assertEquals("PLAY", cmd.method)
        assertEquals("2", cmd.cseq)
        assertEquals(2.0, cmd.scale!!, 0.0001)
        assertNull(cmd.rangeRaw)
        assertFalse(cmd.rangeIsNow)
    }

    @Test
    fun `parses PLAY slow scale`() {
        val cmd = PlaybackControlProtocol.parseManSrtsp("PLAY RTSP/1.0\r\nCSeq: 2\r\nScale: 0.50")!!
        assertEquals(0.5, cmd.scale!!, 0.0001)
    }

    @Test
    fun `parses PAUSE PauseTime`() {
        val cmd = PlaybackControlProtocol.parseManSrtsp("PAUSE RTSP/1.0\r\nCSeq: 1\r\nPauseTime: now")!!
        assertEquals("PAUSE", cmd.method)
        assertEquals("now", cmd.pauseTime)
    }

    @Test
    fun `parses PLAY Range now and seek seconds`() {
        val now = PlaybackControlProtocol.parseManSrtsp("PLAY RTSP/1.0\r\nCSeq: 2\r\nRange: npt=now-")!!
        assertTrue(now.rangeIsNow)
        assertNull(now.rangeStartSec)
        val seek = PlaybackControlProtocol.parseManSrtsp("PLAY RTSP/1.0\r\nCSeq: 4\r\nRange: npt=100-")!!
        assertFalse(seek.rangeIsNow)
        assertEquals(100.0, seek.rangeStartSec!!, 0.0001)
    }

    @Test
    fun `parses TEARDOWN and rejects unsupported or malformed commands`() {
        val teardown = PlaybackControlProtocol.parseManSrtsp("TEARDOWN RTSP/1.0\r\nCSeq: 3")!!
        assertEquals("TEARDOWN", teardown.method)
        assertNull(PlaybackControlProtocol.parseManSrtsp("SETUP RTSP/1.0\r\nCSeq: 1"))
        assertNull(PlaybackControlProtocol.parseManSrtsp("PLAY RTSP/1.0\r\nScale: abc"))
        assertNull(PlaybackControlProtocol.parseManSrtsp("PLAY RTSP/1.0\r\nRange: npt=abc-"))
        assertNull(PlaybackControlProtocol.parseManSrtsp("not a mansrtsp body"))
    }
}
