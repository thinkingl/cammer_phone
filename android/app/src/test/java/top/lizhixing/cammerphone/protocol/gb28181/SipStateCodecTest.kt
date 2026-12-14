package top.lizhixing.cammerphone.protocol.gb28181

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SipStateCodecTest {

    private val now = 1_797_000_000_000L

    private fun state(
        callId: String? = "949408392@192.168.88.240",
        publicIp: String? = "172.16.194.145",
        mediaIp: String? = "192.168.88.102",
        mediaPort: Int = 20000,
        mediaSsrc: Int = 12345678,
        registered: Boolean = true,
        cseq: Int = 5135,
        sn: Int = 7,
        localIp: String = "192.168.88.240",
        localPort: Int = 5060,
        expiresAt: Long = now + 3_600_000L,
    ) = SipState(
        fingerprint = "172.16.240.76|33002|32000000002000000000|3200000000|32000000001120000046|camapp-test2|UDP",
        localIp = localIp,
        localPort = localPort,
        registered = registered,
        callId = callId,
        cseq = cseq,
        sn = sn,
        publicIp = publicIp,
        lastRegisterAt = now,
        lastKeepaliveAt = now + 60_000L,
        expiresAt = expiresAt,
        mediaDestIp = mediaIp,
        mediaDestPort = mediaPort,
        mediaSsrc = mediaSsrc,
    )

    @Test
    fun `full state round trips unchanged`() {
        val original = state()
        val decoded = SipStateCodec.decode(SipStateCodec.encode(original))
        assertEquals(original, decoded)
    }

    @Test
    fun `blank optional fields round trip as null`() {
        val original = state(callId = null, publicIp = null, mediaIp = null, mediaPort = 0, mediaSsrc = 0)
        val decoded = SipStateCodec.decode(SipStateCodec.encode(original))!!
        assertNull(decoded.callId)
        assertNull(decoded.publicIp)
        assertNull(decoded.mediaDestIp)
        assertEquals(0, decoded.mediaDestPort)
        assertEquals(0, decoded.mediaSsrc)
    }

    @Test
    fun `negative and boundary numbers are preserved`() {
        val original = state(
            cseq = Int.MIN_VALUE,
            sn = -1,
            mediaSsrc = -75741190,
            expiresAt = Long.MAX_VALUE,
        )
        val decoded = SipStateCodec.decode(SipStateCodec.encode(original))!!
        assertEquals(Int.MIN_VALUE, decoded.cseq)
        assertEquals(-1, decoded.sn)
        assertEquals(-75741190, decoded.mediaSsrc)
        assertEquals(Long.MAX_VALUE, decoded.expiresAt)
    }

    @Test
    fun `registered false is preserved`() {
        val decoded = SipStateCodec.decode(SipStateCodec.encode(state(registered = false)))!!
        assertEquals(false, decoded.registered)
    }

    @Test
    fun `unknown fields are ignored`() {
        val raw = SipStateCodec.encode(state()) + "futureField=abc\n"
        val decoded = SipStateCodec.decode(raw)!!
        assertEquals(state(), decoded)
    }

    @Test
    fun `missing fingerprint is rejected`() {
        val raw = "v=1\nlocalIp=1.2.3.4\nlocalPort=5060\n"
        assertNull(SipStateCodec.decode(raw))
    }

    @Test
    fun `wrong version is rejected`() {
        val raw = SipStateCodec.encode(state()).replaceFirst("v=1", "v=2")
        assertNull(SipStateCodec.decode(raw))
    }

    @Test
    fun `legacy json and garbage are rejected`() {
        assertNull(SipStateCodec.decode("{\"fingerprint\":\"old\"}"))
        assertNull(SipStateCodec.decode("garbage"))
        assertNull(SipStateCodec.decode(""))
        assertNull(SipStateCodec.decode(null))
    }

    @Test
    fun `crlf persisted text is accepted`() {
        val original = state()
        val raw = SipStateCodec.encode(original).replace("\n", "\r\n")
        assertEquals(original, SipStateCodec.decode(raw))
    }

    @Test
    fun `value containing equals sign is preserved`() {
        val original = state(callId = "a=b@192.168.88.240")
        assertEquals(original, SipStateCodec.decode(SipStateCodec.encode(original)))
    }

    @Test
    fun `missing optional fields decode with defaults`() {
        val raw = "v=1\nfingerprint=fp\nlocalIp=1.2.3.4\nlocalPort=5060\nregistered=1\n"
        val decoded = SipStateCodec.decode(raw)!!
        assertEquals("fp", decoded.fingerprint)
        assertEquals("1.2.3.4", decoded.localIp)
        assertEquals(5060, decoded.localPort)
        assertEquals(true, decoded.registered)
        assertNull(decoded.callId)
        assertEquals(0, decoded.cseq)
        assertEquals(0, decoded.expiresAt)
        assertNull(decoded.mediaDestIp)
    }
}
