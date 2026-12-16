package top.lizhixing.cammerphone.protocol.gb28181

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSdpTest {

    private val platform2022 = """
        v=0
        o=32000000002000000000 0 0 IN IP4 172.16.240.76
        s=Playback
        u=32000000001320000203:0
        c=IN IP4 172.16.240.76
        t=1797350400 1797386245
        m=video 31674 RTP/AVP 96 98 97
        c=IN IP4 172.16.240.76
        a=recvonly
        a=rtpmap:96 PS/90000
        a=rtpmap:98 H264/90000
        a=rtpmap:97 MPEG4/90000
    """.trimIndent().replace("\n", "\r\n")

    @Test
    fun `parses GB28181-2022 playback sdp with u type and t unix range`() {
        val req = PlaybackSdp.parse(platform2022)
        assertNotNull(req)
        req!!
        assertTrue(req.modern2022)
        assertFalse(req.allTimes)
        assertEquals("32000000001320000203", req.channel)
        assertEquals("0", req.playbackType)
        assertEquals(1_797_350_400L, req.startSec)
        assertEquals(1_797_386_245L, req.endSec)
        assertEquals(1_797_350_400_000L, req.startWallMs)
        assertEquals(1_797_386_245_000L, req.endWallMs)
    }

    @Test
    fun `parses 2022 playback type 3 time and builds matching answer fields`() {
        val sdp = platform2022.replace("u=32000000001320000203:0", "u=32000000001320000203:3")
        val req = PlaybackSdp.parse(sdp)!!
        assertEquals("3", req.playbackType)
        val answer = PlaybackSdp.buildAnswer(
            answerIp = "192.168.88.240",
            deviceId = "32000000001120000046",
            mediaPort = 41000,
            ssrc = 1234567890,
            request = req,
        )
        assertTrue(answer.contains("s=Playback\r\n"))
        assertTrue(answer.contains("u=32000000001320000203:3\r\n"))
        assertTrue(answer.contains("t=1797350400 1797386245\r\n"))
        assertTrue(answer.contains("m=video 41000 RTP/AVP 96\r\n"))
        assertTrue(answer.contains("a=sendonly\r\n"))
        assertTrue(answer.contains("y=1234567890\r\n"))
        assertTrue(answer.contains("c=IN IP4 192.168.88.240\r\n"))
    }

    @Test
    fun `parses legacy u start end iso format and builds legacy answer`() {
        val sdp = """
            v=0
            s=Playback
            c=IN IP4 172.16.240.76
            t=0 0
            m=video 30000 RTP/AVP 96
            y=888
            u=32000000001320000203@3200000000:2026-12-15T12:00:00:2026-12-15T12:05:00
        """.trimIndent()
        val req = PlaybackSdp.parse(sdp)!!
        assertFalse(req.modern2022)
        assertEquals("32000000001320000203", req.channel)
        assertEquals("2026-12-15T12:00:00", RecordInfoProtocol.formatTime(req.startWallMs))
        assertEquals("2026-12-15T12:05:00", RecordInfoProtocol.formatTime(req.endWallMs))
        val answer = PlaybackSdp.buildAnswer("192.168.88.240", "dev", 41000, 888, req)
        assertTrue(answer.contains("t=0 0\r\n"))
        assertTrue(answer.contains("u=32000000001320000203:2026-12-15T12:00:00:2026-12-15T12:05:00\r\n"))
    }

    @Test
    fun `t zero zero means all recordings`() {
        val sdp = platform2022.replace("t=1797350400 1797386245", "t=0 0")
        val req = PlaybackSdp.parse(sdp)!!
        assertTrue(req.allTimes)
        assertEquals(0L, req.startWallMs)
        assertEquals(Long.MAX_VALUE, req.endWallMs)
        val answer = PlaybackSdp.buildAnswer("192.168.88.240", "dev", 41000, 888, req)
        assertTrue(answer.contains("t=0 0\r\n"))
    }

    @Test
    fun `rejects missing u invalid t and reversed range`() {
        assertNull(PlaybackSdp.parse("s=Playback\r\nt=0 0\r\nm=video 1 RTP/AVP 96"))
        assertNull(PlaybackSdp.parse("s=Playback\r\nu=32000000001320000203:0\r\nm=video 1 RTP/AVP 96"))
        assertNull(PlaybackSdp.parse(platform2022.replace("1797350400 1797386245", "1797386245 1797350400")))
        assertNull(PlaybackSdp.parse(platform2022.replace("1797350400 1797386245", "abc def")))
        assertNull(PlaybackSdp.parse(platform2022.replace("u=32000000001320000203:0", "u=32000000001320000203:abc")))
    }
}
