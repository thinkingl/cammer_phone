package top.lizhixing.cammerphone.protocol.gb28181

/**
 * 进程重启后是否复用上次 SIP 注册/媒体状态的纯决策逻辑。
 * 抽出来便于对“正常恢复 / 注册过期 / IP 变化 / 端口变化 / 服务端资源被拆”
 * 等场景做单元测试。
 */
data class SipRestorePlan(
    /** 注册仍在有效期内且端点未变，可以跳过 REGISTER，直接心跳探活 */
    val resumeRegistration: Boolean,
    /** 第一次 REGISTER 是否沿用上次 Call-ID（同端点时更容易刷新旧绑定） */
    val reuseCallId: Boolean,
    /** 恢复后是否需要立刻发一次心跳 */
    val probeImmediately: Boolean,
    val reason: String,
)

data class KeepaliveOutcome(
    val healthy: Boolean,
    val markUnregistered: Boolean,
    val clearMedia: Boolean,
    val reuseCallId: Boolean,
)

object SipRecovery {
    /** 距过期不足该值就不敢直接恢复，改为重新 REGISTER */
    const val RESUME_SAFETY_MS = 30_000L

    /** 注册到期前提前多久刷新绑定 / 判定临期 */
    const val EXPIRY_GRACE_MS = 60_000L

    /** 从持久化状态决定启动策略。 */
    fun plan(
        state: SipState?,
        fingerprint: String,
        localIp: String,
        localPort: Int,
        now: Long,
    ): SipRestorePlan {
        if (state == null) {
            return SipRestorePlan(false, false, false, "no_state")
        }
        if (state.fingerprint != fingerprint) {
            return SipRestorePlan(false, false, false, "fingerprint_changed")
        }
        val sameEndpoint = localPort > 0 &&
            state.localIp == localIp &&
            state.localPort == localPort
        val reuse = sameEndpoint && !state.callId.isNullOrBlank()
        if (sameEndpoint && state.registered && state.expiresAt > now + RESUME_SAFETY_MS) {
            return SipRestorePlan(true, reuse, true, "resume")
        }
        val reason = when {
            !sameEndpoint -> "endpoint_changed"
            state.expiresAt <= now + RESUME_SAFETY_MS -> "expired"
            else -> "not_registered"
        }
        return SipRestorePlan(false, reuse, false, reason)
    }

    /** 注册是否已经进入刷新窗口。 */
    fun isExpiring(expiresAt: Long, now: Long): Boolean =
        expiresAt > 0 && now >= expiresAt - EXPIRY_GRACE_MS

    /** 心跳成功/失败后的动作。 */
    fun afterKeepalive(success: Boolean, callId: String?): KeepaliveOutcome =
        if (success) {
            KeepaliveOutcome(
                healthy = true,
                markUnregistered = false,
                clearMedia = false,
                reuseCallId = false,
            )
        } else {
            KeepaliveOutcome(
                healthy = false,
                markUnregistered = true,
                clearMedia = true,
                reuseCallId = !callId.isNullOrBlank(),
            )
        }

    /** 网络重连后，本地端口没变才继续沿用旧 Call-ID。 */
    fun canReuseCallIdOnReconnect(oldPort: Int, newPort: Int, callId: String?): Boolean =
        oldPort == newPort && oldPort > 0 && !callId.isNullOrBlank()

    /** 恢复 CSeq/SN 时只允许前进，避免回退到旧事务号。 */
    fun restoreCounters(currentCseq: Int, currentSn: Int, state: SipState?): Pair<Int, Int> =
        maxOf(currentCseq, state?.cseq ?: 0) to maxOf(currentSn, state?.sn ?: 0)

    /** 持久化状态里是否有可恢复的视频媒体会话。 */
    fun hasMedia(state: SipState?): Boolean =
        state != null && !state.mediaDestIp.isNullOrBlank() && state.mediaDestPort > 0
}
