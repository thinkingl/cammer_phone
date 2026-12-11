package top.lizhixing.cammerphone.protocol.gb28181

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.lizhixing.cammerphone.media.G711Law

class TalkbackSdpTest {

    @Test
    fun `parse audio-only PCMA offer without rtpmap`() {
        val sdp = """
            v=0
            o=- 0 0 IN IP4 172.16.240.76
            s=Play
            c=IN IP4 172.16.240.76
            t=0 0
            m=audio 30000 RTP/AVP 8
            a=sendonly
            y=03845
        """.trimIndent()
        val offer = parseTalkbackOffer(sdp)!!
        assertEquals(G711Law.ALAW, offer.codec)
        assertEquals(30000, offer.mediaPort)
        assertEquals("172.16.240.76", offer.connIp)
        assertEquals(3845, offer.ssrc)
        assertTrue(offer.sendOnly)
        assertFalse(offer.recvOnly)
        assertFalse(offer.tcp)
    }

    @Test
    fun `parse recvonly PCMU offer`() {
        val sdp = """
            v=0
            c=IN IP4 10.0.0.5
            m=audio 40000 RTP/AVP 0
            a=rtpmap:0 PCMU/8000
            a=recvonly
            y=42
        """.trimIndent()
        val offer = parseTalkbackOffer(sdp)!!
        assertEquals(G711Law.ULAW, offer.codec)
        assertTrue(offer.recvOnly)
        assertFalse(offer.sendOnly)
        assertEquals(42, offer.ssrc)
    }

    @Test
    fun `video offer is not talkback`() {
        val sdp = """
            v=0
            m=video 30000 RTP/AVP 96
            a=rtpmap:96 PS/90000
            y=123
        """.trimIndent()
        assertNull(parseTalkbackOffer(sdp))
    }

    @Test
    fun `mixed video and audio offer is handled as video`() {
        val sdp = """
            v=0
            m=video 30000 RTP/AVP 96
            m=audio 30002 RTP/AVP 8
        """.trimIndent()
        assertNull(parseTalkbackOffer(sdp))
    }

    @Test
    fun `answer mirrors PCMA and direction`() {
        val answer = buildTalkbackAnswer(
            answerIp = "192.168.88.240",
            deviceId = "32000000001120000046",
            mediaPort = 41000,
            ssrc = 1234,
            codec = G711Law.ALAW,
            direction = "a=sendonly\r\n",
        )
        assertTrue(answer.contains("m=audio 41000 RTP/AVP 8"))
        assertTrue(answer.contains("a=rtpmap:8 PCMA/8000"))
        assertTrue(answer.contains("a=sendonly"))
        assertTrue(answer.contains("y=1234"))
        assertTrue(answer.contains("c=IN IP4 192.168.88.240"))
    }
}
