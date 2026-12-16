package top.lizhixing.cammerphone.protocol.gb28181

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SipMessageTest {

    @Test
    fun `response To tag is placed outside angle brackets`() {
        val req = SipMessage.parse(
            ("SUBSCRIBE sip:32000000001120000046@3200000000 SIP/2.0\r\n" +
                "From: <sip:32000000002000000000@3200000000>;tag=platformtag\r\n" +
                "To: <sip:32000000001120000046@3200000000>\r\n" +
                "Call-ID: test-call\r\n" +
                "CSeq: 1 SUBSCRIBE\r\n\r\n").toByteArray(),
        )!!
        val resp = req.response(200)
        val to = resp.header("To").orEmpty()
        assertTrue(to.startsWith("<sip:32000000001120000046@3200000000>;tag="))
        assertFalse(to.startsWith("<sip:32000000001120000046@3200000000;tag="))
        assertTrue(resp.header("From")!!.contains("platformtag"))
    }

    @Test
    fun `response To tag already present is preserved`() {
        val req = SipMessage.parse(
            ("INFO sip:32000000001120000046@192.168.88.240:5060 SIP/2.0\r\n" +
                "From: <sip:32000000002000000000@3200000000>;tag=p\r\n" +
                "To: <sip:32000000001120000046@3200000000>;tag=existing\r\n" +
                "Call-ID: test-call\r\n" +
                "CSeq: 2 INFO\r\n\r\n").toByteArray(),
        )!!
        val resp = req.response(200)
        assertEquals(
            "<sip:32000000001120000046@3200000000>;tag=existing",
            resp.header("To"),
        )
    }

    @Test
    fun `serializes Event and Subscription-State headers`() {
        val msg = SipMessage()
        msg.method = "NOTIFY"
        msg.requestUri = "sip:32000000002000000000@3200000000"
        msg.setHeader("From", "<sip:32000000001120000046@3200000000>;tag=local")
        msg.setHeader("To", "<sip:32000000002000000000@3200000000>;tag=remote")
        msg.setHeader("Call-ID", "dialog")
        msg.setHeader("CSeq", "2 NOTIFY")
        msg.setHeader("Event", "MobilePosition")
        msg.setHeader("Subscription-State", "active;expires=3599")
        val text = String(msg.serialize(), Charsets.UTF_8)
        assertTrue(text.contains("Event: MobilePosition\r\n"))
        assertTrue(text.contains("Subscription-State: active;expires=3599\r\n"))
    }
}
