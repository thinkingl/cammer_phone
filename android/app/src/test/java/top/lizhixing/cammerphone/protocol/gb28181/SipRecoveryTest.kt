package top.lizhixing.cammerphone.protocol.gb28181

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SipRecoveryTest {

    private val now = 1_000_000L
    private val fingerprint = "fp"

    private fun state(
        registered: Boolean = true,
        callId: String? = "call-1",
        expiresAt: Long = now + 3_600_000L,
        localIp: String = "192.168.88.240",
        localPort: Int = 5060,
        fingerprintValue: String = fingerprint,
        mediaIp: String? = "192.168.88.102",
        mediaPort: Int = 20000,
        cseq: Int = 100,
        sn: Int = 5,
    ) = SipState(
        fingerprint = fingerprintValue,
        localIp = localIp,
        localPort = localPort,
        registered = registered,
        callId = callId,
        cseq = cseq,
        sn = sn,
        publicIp = "172.16.194.145",
        lastRegisterAt = now,
        lastKeepaliveAt = now,
        expiresAt = expiresAt,
        mediaDestIp = mediaIp,
        mediaDestPort = mediaPort,
        mediaSsrc = 12345678,
    )

    private fun plan(
        state: SipState?,
        ip: String = "192.168.88.240",
        port: Int = 5060,
    ) = SipRecovery.plan(state, fingerprint, ip, port, now)

    @Test
    fun `no state means fresh register`() {
        val p = plan(null)
        assertFalse(p.resumeRegistration)
        assertFalse(p.reuseCallId)
        assertFalse(p.probeImmediately)
        assertEquals("no_state", p.reason)
    }

    @Test
    fun `valid state resumes without register and probes immediately`() {
        val p = plan(state())
        assertTrue(p.resumeRegistration)
        assertTrue(p.reuseCallId)
        assertTrue(p.probeImmediately)
        assertEquals("resume", p.reason)
    }

    @Test
    fun `changed fingerprint forces fresh register`() {
        val p = plan(state(fingerprintValue = "other"))
        assertFalse(p.resumeRegistration)
        assertFalse(p.reuseCallId)
        assertEquals("fingerprint_changed", p.reason)
    }

    @Test
    fun `changed local ip or port cannot reuse binding`() {
        val ipChanged = plan(state(), ip = "192.168.88.241")
        assertFalse(ipChanged.resumeRegistration)
        assertFalse(ipChanged.reuseCallId)
        assertEquals("endpoint_changed", ipChanged.reason)

        val portChanged = plan(state(), port = 5061)
        assertFalse(portChanged.resumeRegistration)
        assertFalse(portChanged.reuseCallId)
        assertEquals("endpoint_changed", portChanged.reason)
    }

    @Test
    fun `zero local port is never trusted`() {
        val p = plan(state(localPort = 0), port = 0)
        assertFalse(p.resumeRegistration)
        assertFalse(p.reuseCallId)
    }

    @Test
    fun `expired state re-registers but may reuse call id on same endpoint`() {
        val p = plan(state(expiresAt = now + SipRecovery.RESUME_SAFETY_MS))
        assertFalse(p.resumeRegistration)
        assertTrue(p.reuseCallId)
        assertFalse(p.probeImmediately)
        assertEquals("expired", p.reason)
    }

    @Test
    fun `state just beyond safety window resumes`() {
        val p = plan(state(expiresAt = now + SipRecovery.RESUME_SAFETY_MS + 1))
        assertTrue(p.resumeRegistration)
    }

    @Test
    fun `state inside safety window does not resume`() {
        val p = plan(state(expiresAt = now + SipRecovery.RESUME_SAFETY_MS - 1))
        assertFalse(p.resumeRegistration)
        assertEquals("expired", p.reason)
    }

    @Test
    fun `unregistered state keeps call id only for same endpoint`() {
        val same = plan(state(registered = false))
        assertFalse(same.resumeRegistration)
        assertTrue(same.reuseCallId)
        assertEquals("not_registered", same.reason)

        val moved = plan(state(registered = false), port = 5061)
        assertFalse(moved.reuseCallId)
    }

    @Test
    fun `missing call id never reuses`() {
        val p = plan(state(callId = null))
        assertTrue(p.resumeRegistration) // registration can still be probed
        assertFalse(p.reuseCallId)
    }

    @Test
    fun `isExpiring handles zero boundary and grace window`() {
        assertFalse(SipRecovery.isExpiring(0L, now))
        assertFalse(SipRecovery.isExpiring(now + 60_001L, now))
        assertTrue(SipRecovery.isExpiring(now + 60_000L, now))
        assertTrue(SipRecovery.isExpiring(now - 1L, now))
    }

    @Test
    fun `successful keepalive stays online and keeps media`() {
        val o = SipRecovery.afterKeepalive(true, "call-1")
        assertTrue(o.healthy)
        assertFalse(o.markUnregistered)
        assertFalse(o.clearMedia)
        assertFalse(o.reuseCallId)
    }

    @Test
    fun `failed keepalive clears media and re-registers`() {
        val o = SipRecovery.afterKeepalive(false, "call-1")
        assertFalse(o.healthy)
        assertTrue(o.markUnregistered)
        assertTrue(o.clearMedia)
        assertTrue(o.reuseCallId)

        val noId = SipRecovery.afterKeepalive(false, null)
        assertFalse(noId.reuseCallId)
    }

    @Test
    fun `server resource torn down path`() {
        // 服务端注册已被拆：持久化状态本身仍“有效”，先恢复并心跳；
        val p = plan(state())
        assertTrue(p.resumeRegistration)

        // 心跳失败 -> 清媒体，标记未注册，保留 Call-ID 作为第一次重注册的候选
        val o = SipRecovery.afterKeepalive(false, "call-1")
        assertTrue(o.markUnregistered)
        assertTrue(o.clearMedia)
        assertTrue(o.reuseCallId)
    }

    @Test
    fun `reconnect reuses call id only when port is unchanged`() {
        assertTrue(SipRecovery.canReuseCallIdOnReconnect(5060, 5060, "c"))
        assertFalse(SipRecovery.canReuseCallIdOnReconnect(5060, 5061, "c"))
        assertFalse(SipRecovery.canReuseCallIdOnReconnect(0, 0, "c"))
        assertFalse(SipRecovery.canReuseCallIdOnReconnect(5060, 5060, null))
    }

    @Test
    fun `media restore requires destination and port`() {
        assertTrue(SipRecovery.hasMedia(state()))
        assertFalse(SipRecovery.hasMedia(state(mediaIp = null)))
        assertFalse(SipRecovery.hasMedia(state(mediaIp = "")))
        assertFalse(SipRecovery.hasMedia(state(mediaPort = 0)))
        assertFalse(SipRecovery.hasMedia(null))
    }

    @Test
    fun `media is restorable even when registration is expired`() {
        val expired = state(expiresAt = now - 1L)
        assertFalse(plan(expired).resumeRegistration)
        assertTrue(SipRecovery.hasMedia(expired))
    }
    @Test
    fun `expiry zero never resumes`() {
        val p = plan(state(expiresAt = 0L))
        assertFalse(p.resumeRegistration)
        assertEquals("expired", p.reason)
    }

    @Test
    fun `blank call id never reuses`() {
        val p = plan(state(callId = ""))
        assertFalse(p.reuseCallId)
    }

    @Test
    fun `negative media port is not restorable`() {
        assertFalse(SipRecovery.hasMedia(state(mediaPort = -1)))
    }

    @Test
    fun `counters only move forward`() {
        assertEquals(100 to 5, SipRecovery.restoreCounters(10, 1, state()))
        assertEquals(1000 to 20, SipRecovery.restoreCounters(1000, 20, state()))
        assertEquals(7 to 3, SipRecovery.restoreCounters(7, 3, null))
        assertEquals(7 to 3, SipRecovery.restoreCounters(7, 3, state(cseq = -5, sn = -5)))
    }

}
