package top.lizhixing.cammerphone.protocol.gb28181

import android.content.Context
import android.util.Log
import top.lizhixing.cammerphone.config.GbConfig
import top.lizhixing.cammerphone.config.GbTransport
import top.lizhixing.cammerphone.media.AudioCodecConfig
import top.lizhixing.cammerphone.media.EncodedFrame
import top.lizhixing.cammerphone.media.G711Law
import top.lizhixing.cammerphone.media.GbTalkbackSession
import top.lizhixing.cammerphone.media.FrameSink
import top.lizhixing.cammerphone.media.NalUtil
import top.lizhixing.cammerphone.media.StreamHub
import top.lizhixing.cammerphone.media.TrackType
import top.lizhixing.cammerphone.media.VideoCodecConfig
import top.lizhixing.cammerphone.recording.RecordingManager
import top.lizhixing.cammerphone.recording.RecordingSegment
import top.lizhixing.cammerphone.stream.TargetState
import top.lizhixing.cammerphone.stream.TargetStatus
import java.net.InetAddress
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * 最小 GB28181 UAC：REGISTER + 心跳 + 目录/设备信息 + INVITE/BYE + PS/RTP 推流。
 * 信令 UDP，媒体 UDP；参考 x-media 的 gb28181/device 与 psmux 实现。
 */
class Gb28181Client(
    private val context: Context,
    private val config: GbConfig,
    private val hub: StreamHub,
    private val onStatus: (TargetStatus) -> Unit,
    private val onLog: (String) -> Unit,
    private val targetId: String = "gb28181",
    private val targetName: String = "GB28181",
    private val recording: RecordingManager? = null,
) {
    private companion object {
        const val TAG = "Gb28181"
        const val RECORD_INFO_ACK_TIMEOUT_MS = 3000L
        const val MOBILE_POSITION_ACK_TIMEOUT_MS = 2000L
    }

    private data class MobilePositionSub(
        val callId: String,
        val localFrom: String,
        val remoteTo: String,
        val requestUri: String,
        val deviceId: String,
        val notifyEvent: String,
        val intervalSec: Int,
        val expiresAtMs: Long,
        val nextCSeq: AtomicInteger,
    )

    private val sipUser: String get() = config.username.ifBlank { config.deviceId }

    private val stateStore = SipStateStore(context)
    private val stateKey = targetId
    private val fingerprint: String = listOf(
        config.platformIp,
        config.platformPort.toString(),
        config.platformId,
        config.sipDomain,
        config.deviceId,
        config.username,
        config.transport.name,
    ).joinToString("|")
    private var restored: SipState? = null
    private var expiresAt = 0L
    private var restoredCallIdPending = false

    private var activeMediaIp: String? = null
    private var activeMediaPort = 0
    private var activeMediaSsrc = 0

    private val running = AtomicBoolean(false)
    @Volatile
    private var transport: SipTransport? = null
    private var localIp: String = "0.0.0.0"
    private var localPort: Int = 0
    private var lifecycle: Thread? = null
    private var media: GbMediaSession? = null
    private var talkback: GbTalkbackSession? = null
    @Volatile
    private var playback: GbPlaybackSession? = null
    @Volatile
    private var pendingBroadcastAckCallId: String? = null
    @Volatile
    private var pendingBroadcastInviteCallId: String? = null
    private val responses = LinkedBlockingQueue<SipMessage>()
    private val responseLock = Any()
    private val savedResponses = LinkedHashMap<String, SipMessage>()
    private val outboundCallIds = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > 64
    }
    private val cseqLock = Any()
    private val snLock = Any()
    private val recordInfoLock = Any()
    private val mobilePositionLock = Any()
    private var mobilePositionSub: MobilePositionSub? = null
    private var mobilePositionThread: Thread? = null
    private val gpsSource: AndroidGpsSource by lazy {
        AndroidGpsSource(context) { message -> onLog("GB28181 $message") }
    }
    private var cseq = Random.nextInt(1, 10000)
    private var registered = false
    private var registeredCallId: String? = null
    private var lastRegisterAt = 0L
    private var lastKeepaliveAt = 0L
    private var sn = 1
    private var publicIp: String? = null
    private var lastStatus = TargetStatus(
        id = targetId,
        name = targetName,
        url = "${config.platformIp}:${config.platformPort}",
        state = TargetState.IDLE,
    )

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val thread = Thread({
            try {
                localIp = findLocalIp()
                restored = stateStore.load(stateKey)?.takeIf { it.fingerprint == fingerprint }
                val t = createTransport(restored?.localPort ?: 0)
                transport = t
                localPort = t.localPort
                if (!running.get()) {
                    t.close()
                    return@Thread
                }
                restoreState()
                onLog("GB28181 启动：$localIp:$localPort/${t.scheme} → ${config.platformIp}:${config.platformPort}")
                t.start(::onIncoming)
                restoreMedia()
                report(TargetState.CONNECTING, if (registered) "恢复中" else "注册中")
                lifecycleLoop(t)
            } catch (t: Throwable) {
                Log.e(TAG, "start failed", t)
                report(TargetState.ERROR, t.message ?: "启动失败")
                running.set(false)
            }
        }, "gb28181-life").apply { isDaemon = true; start() }
        lifecycle = thread
    }

    private fun createTransport(preferredPort: Int = 0): SipTransport = when (config.transport) {
        GbTransport.UDP -> UdpSipTransport(config.platformIp, config.platformPort, preferredPort)
        GbTransport.TCP -> TcpSipTransport(config.platformIp, config.platformPort, preferredPort)
    }

    private fun restoreState() {
        val s = restored ?: return
        val now = System.currentTimeMillis()
        val counters = SipRecovery.restoreCounters(cseq, sn, s)
        cseq = counters.first
        sn = counters.second
        publicIp = s.publicIp
        expiresAt = s.expiresAt
        lastRegisterAt = s.lastRegisterAt
        activeMediaIp = s.mediaDestIp
        activeMediaPort = s.mediaDestPort
        activeMediaSsrc = s.mediaSsrc
        val plan = SipRecovery.plan(s, fingerprint, localIp, localPort, now)
        // 心跳 MESSAGE 的 200 只能证明 SIP 可达，不能证明平台登记在线；
        // 重启后始终刷新一次 REGISTER，复用端口/Call-ID/媒体，避免平台显示离线。
        registered = false
        registeredCallId = s.callId?.takeIf { plan.reuseCallId }
        restoredCallIdPending = plan.reuseCallId
        onLog(
            "GB28181 恢复状态：$localIp:$localPort 剩余 ${(s.expiresAt - now) / 1000}s " +
                "(${plan.reason})，刷新注册"
        )
    }

    private fun sipPreview(text: String, limit: Int = 4000): String =
        text.replace("\r", " ").replace("\n", " ")
            .replace(Regex("\\s+"), " ").trim().take(limit)

    private fun sipHeaders(msg: SipMessage): String =
        msg.headers.entries.joinToString("; ") { "${it.key}: ${it.value}" }

    private fun rememberOutbound(callId: String, description: String) {
        synchronized(responseLock) {
            outboundCallIds[callId] = description
        }
    }

    private fun describeOutbound(callId: String?): String? {
        if (callId == null) return null
        return synchronized(responseLock) { outboundCallIds[callId] }
    }

    /** 记录所有收到的 SIP 信令：logcat 保存完整头域和正文摘要，App 日志页保存可读摘要。 */
    private fun logInbound(msg: SipMessage, addr: InetAddress, port: Int) {
        val source = "${addr.hostAddress}:$port"
        if (msg.status > 0) {
            val reason = SipMessage.reason(msg.status)
            val callId = msg.header("Call-ID")
            val ackOf = describeOutbound(callId)
            val context = if (ackOf != null) "应答我方 $ackOf" else "未匹配我方请求"
            val bodyBytes = msg.body.toByteArray(Charsets.UTF_8).size
            Log.i(
                TAG,
                "SIP RECV RESPONSE ${msg.status} $reason from=$source [$context] " +
                    "call=$callId cseq=${msg.header("CSeq")} " +
                    "from=${msg.header("From")} to=${msg.header("To")} " +
                    "ct=${msg.header("Content-Type")} bodyBytes=$bodyBytes " +
                    "body=${sipPreview(msg.body, 2000)} headers=${sipHeaders(msg)}",
            )
            // 对我方已匹配请求的 2xx 传输应答不再刷 App 日志页（RecordInfo 分页/心跳会很多），
            // 完整记录仍保留在 logcat；非 2xx 和未匹配响应继续显示。
            if (msg.status !in 200..299 || ackOf == null) {
                val bodyInfo = if (msg.body.isBlank()) "" else " body=${sipPreview(msg.body, 400)}"
                onLog(
                    "GB28181 收到 SIP 响应 ${msg.status} $reason from=$source [$context] " +
                        "CSeq=${msg.header("CSeq")} Call-ID=$callId " +
                        "CT=${msg.header("Content-Type") ?: "-"}$bodyInfo"
                )
            }
        } else {
            val method = msg.method ?: "?"
            val bytes = msg.body.toByteArray(Charsets.UTF_8).size
            Log.i(
                TAG,
                "SIP RECV $method ${msg.requestUri} from=$source " +
                    "call=${msg.header("Call-ID")} cseq=${msg.header("CSeq")} " +
                    "from=${msg.header("From")} to=${msg.header("To")} " +
                    "contact=${msg.header("Contact")} ct=${msg.header("Content-Type")} bodyBytes=$bytes " +
                    "body=${sipPreview(msg.body, 4000)} headers=${sipHeaders(msg)}",
            )
            val bodyInfo = if (msg.body.isBlank()) "" else " body=${sipPreview(msg.body, 800)}"
            onLog(
                "GB28181 收到 SIP $method from=$source URI=${msg.requestUri} " +
                    "CSeq=${msg.header("CSeq")} Call-ID=${msg.header("Call-ID")} " +
                    "CT=${msg.header("Content-Type") ?: "-"} bodyBytes=${bytes}B$bodyInfo"
            )
        }
    }

    private fun onIncoming(msg: SipMessage, addr: InetAddress, port: Int) {
        logInbound(msg, addr, port)
        if (msg.status > 0) {
            val callId = msg.header("Call-ID")
            if (callId != null && callId == pendingBroadcastAckCallId) {
                onLog("GB28181 广播应答响应 ${msg.status} ${SipMessage.reason(msg.status)}")
            }
            if (callId != null && callId == pendingBroadcastInviteCallId) {
                onLog("GB28181 广播 INVITE 响应 ${msg.status} ${SipMessage.reason(msg.status)}")
            }
            responses.offer(msg)
        } else {
            val t = transport ?: return
            handleRequest(t, msg, addr, port)
        }
    }

    fun stop() {
        if (!running.get()) return
        cancelMobilePositionSubscription("设备停止")
        // 先注销，避免平台仍保留旧绑定，新的目标实例注册时被 403
        val t = transport
        if (t != null && registered) {
            runCatching { unregister(t) }
        }
        if (!running.getAndSet(false)) return
        registered = false
        runCatching { stateStore.clear(stateKey) }
        talkback?.stop()
        talkback = null
        media?.stop()
        media = null
        runCatching { t?.close() }
        transport = null
        lifecycle = null
        report(TargetState.STOPPED, "已停止")
    }

    private fun lifecycleLoop(initial: SipTransport) {
        var t = initial
        while (running.get()) {
            try {
                if (!t.isAlive()) {
                    runCatching { t.close() }
                    val next = runCatching { createTransport(localPort) }.getOrNull()
                    if (next == null) {
                        report(TargetState.RETRYING, "连接失败，5s 后重试")
                        Thread.sleep(5000)
                        continue
                    }
                    val oldPort = localPort
                    t = next
                    transport = next
                    localPort = next.localPort
                    registered = false
                    registeredCallId = registeredCallId?.takeIf {
                        SipRecovery.canReuseCallIdOnReconnect(oldPort, localPort, it)
                    }
                    restoredCallIdPending = registeredCallId != null
                    saveState()
                    onLog("GB28181 重连：$localIp:$localPort/${next.scheme}")
                    next.start(::onIncoming)
                }
                if (!registered) {
                    val preferred = if (restoredCallIdPending) registeredCallId else null
                    restoredCallIdPending = false
                    onLog("GB28181 开始注册${if (preferred != null) "（复用 Call-ID）" else ""}")
                    if (register(t, preferred)) {
                        report(TargetState.STREAMING, "在线 ${config.deviceId}")
                    } else {
                        report(TargetState.RETRYING, "注册失败，5s 后重试")
                        Thread.sleep(5000)
                    }
                } else {
                    val now = System.currentTimeMillis()
                    if (SipRecovery.isExpiring(expiresAt, now)) {
                        // 注册临期：刷新绑定
                        registered = false
                        restoredCallIdPending = registeredCallId != null
                        clearMedia()
                        saveState()
                        continue
                    }
                    if (now - lastKeepaliveAt >= config.heartbeatSec * 1000L) {
                        lastKeepaliveAt = now
                        if (sendKeepalive(t)) {
                            saveState()
                            report(TargetState.STREAMING, "在线 ${config.deviceId}")
                        } else {
                            val outcome = SipRecovery.afterKeepalive(false, registeredCallId)
                            registered = !outcome.markUnregistered
                            restoredCallIdPending = outcome.reuseCallId
                            lastKeepaliveAt = 0L
                            if (outcome.clearMedia) clearMedia()
                            saveState()
                            onLog("GB28181 心跳失败，重新注册")
                            report(TargetState.RETRYING, "心跳失败，重新注册")
                        }
                    }
                    Thread.sleep(1000)
                }
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                Log.w(TAG, "lifecycle", t)
                registered = false
                runCatching { Thread.sleep(3000) }
            }
        }
    }

    private fun register(t: SipTransport, preferredCallId: String? = null): Boolean {
        val callId = preferredCallId?.takeIf { it.isNotBlank() } ?: newCallId()
        rememberOutbound(callId, "REGISTER 注册")
        fun attempt(auth: String?): SipMessage? {
            val reqCseq = nextCseq()
            val req = buildRequest(
                method = "REGISTER",
                requestUri = "sip:${config.platformId}@${config.sipDomain}",
                toUser = config.deviceId,
                callId = callId,
                cseq = reqCseq,
                body = "",
                contentType = null,
                auth = auth,
            )
            req.setHeader("Expires", "3600")
            send(t, req)
            return awaitResponse(callId, 5000)
        }
        onLog("GB28181 REGISTER 发送 Call-ID=$callId")
        val first = attempt(null)
        if (first == null) {
            onLog("GB28181 REGISTER 无响应（5s）")
            return false
        }
        onLog("GB28181 REGISTER 响应 ${first.status} ${SipMessage.reason(first.status)}")
        if (first.status == 401 || first.status == 407) {
            val challengeHeader = first.header("WWW-Authenticate") ?: first.header("Proxy-Authenticate") ?: return false
            val challenge = DigestAuth.parseChallenge(challengeHeader)
            val nc = "00000001"
            val cnonce = SipMessage.randomHex(16)
            val auth = DigestAuth.buildAuthorization(
                username = config.username.ifBlank { config.deviceId },
                password = config.password,
                method = "REGISTER",
                uri = "sip:${config.platformId}@${config.sipDomain}",
                challenge = challenge,
                nc = nc,
                cnonce = cnonce,
            )
            val second = attempt(auth)
            if (second == null) {
                onLog("GB28181 REGISTER 认证后无响应（5s）")
                return false
            }
            onLog("GB28181 REGISTER 响应 ${second.status} ${SipMessage.reason(second.status)}")
            if (second.status in 200..299) {
                onRegistered(callId)
            }
            return second.status in 200..299
        }
        if (first.status in 200..299) {
            onRegistered(callId)
        }
        return first.status in 200..299
    }

    private fun unregister(t: SipTransport) {
        val callId = registeredCallId ?: newCallId()
        rememberOutbound(callId, "REGISTER 注销")
        fun attempt(auth: String?): SipMessage? {
            val reqCseq = nextCseq()
            val req = buildRequest(
                method = "REGISTER",
                requestUri = "sip:${config.platformId}@${config.sipDomain}",
                toUser = config.deviceId,
                callId = callId,
                cseq = reqCseq,
                body = "",
                contentType = null,
                auth = auth,
            )
            req.setHeader("Expires", "0")
            send(t, req)
            return awaitResponse(callId, 2000)
        }
        val first = attempt(null) ?: return
        var status = first.status
        if (status == 401 || status == 407) {
            val challengeHeader = first.header("WWW-Authenticate")
                ?: first.header("Proxy-Authenticate") ?: return
            val challenge = DigestAuth.parseChallenge(challengeHeader)
            val auth = DigestAuth.buildAuthorization(
                username = config.username.ifBlank { config.deviceId },
                password = config.password,
                method = "REGISTER",
                uri = "sip:${config.platformId}@${config.sipDomain}",
                challenge = challenge,
                nc = "00000001",
                cnonce = SipMessage.randomHex(16),
            )
            status = attempt(auth)?.status ?: status
        }
        onLog("GB28181 注销 $status")
    }

    private fun nextCseq(): Int = synchronized(cseqLock) { ++cseq }

    private fun nextSn(): Int = synchronized(snLock) { ++sn }

    private fun updatePublicIp(msg: SipMessage) {
        msg.header("Via")?.let { via ->
            Regex("received=([^;\\s]+)").find(via)?.groupValues?.getOrNull(1)?.let { publicIp = it }
        }
    }

    private fun takeSavedResponse(callId: String): SipMessage? = synchronized(responseLock) {
        savedResponses.remove(callId)
    }

    private fun saveUnmatchedResponse(msg: SipMessage) {
        val otherCallId = msg.header("Call-ID") ?: return
        synchronized(responseLock) {
            if (savedResponses.size >= 32) {
                savedResponses.keys.firstOrNull()?.let { savedResponses.remove(it) }
            }
            savedResponses[otherCallId] = msg
        }
    }

    private fun awaitResponse(callId: String, timeoutMs: Long): SipMessage? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            takeSavedResponse(callId)?.let {
                updatePublicIp(it)
                return it
            }
            val msg = responses.poll(200, TimeUnit.MILLISECONDS) ?: continue
            updatePublicIp(msg)
            // 跳过 100 Trying 等临时响应，等最终 2xx/4xx/5xx
            if (msg.status in 100..199) continue
            if (msg.header("Call-ID") == callId) return msg
            // 其他线程在等待的响应先暂存，避免并发心跳/RecordInfo 互相吞掉响应
            saveUnmatchedResponse(msg)
        }
        return takeSavedResponse(callId)?.also { updatePublicIp(it) }
    }

    private fun sendKeepalive(t: SipTransport): Boolean {
        val reqCseq = nextCseq()
        val keepaliveSn = nextSn()
        val callId = newCallId()
        rememberOutbound(callId, "Keepalive 心跳")
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<Notify><CmdType>Keepalive</CmdType><SN>$keepaliveSn</SN>" +
            "<DeviceID>${config.deviceId}</DeviceID><Status>OK</Status></Notify>"
        val req = buildRequest(
            "MESSAGE",
            "sip:${config.platformId}@${config.sipDomain}",
            config.platformId,
            callId,
            reqCseq,
            body,
            "Application/MANSCDP+xml",
            null,
        )
        onLog("GB28181 心跳发送 Call-ID=$callId")
        send(t, req)
        val resp = awaitResponse(callId, 5000)
        val ok = resp != null && resp.status in 200..299
        onLog("GB28181 心跳响应 ${resp?.status ?: "超时"} Call-ID=$callId")
        if (!ok) onLog("GB28181 心跳失败 ${resp?.status ?: "超时"}")
        return ok
    }

    private fun restoreMedia() {
        if (!SipRecovery.hasMedia(restored)) return
        val ip = activeMediaIp ?: return
        val port = activeMediaPort
        if (ip.isBlank() || port <= 0) return
        media?.stop()
        val session = GbMediaSession(
            config = config,
            destIp = ip,
            destPort = port,
            ssrc = activeMediaSsrc,
            hub = hub,
            onLog = onLog,
        )
        media = session
        activeMediaSsrc = session.ssrcOut
        session.start()
        saveState()
        onLog("GB28181 恢复视频会话：$ip:$port ssrc=$activeMediaSsrc")
    }

    private fun clearMedia() {
        media?.stop()
        media = null
        activeMediaIp = null
        activeMediaPort = 0
        activeMediaSsrc = 0
    }

    private fun onRegistered(callId: String) {
        registered = true
        registeredCallId = callId
        val now = System.currentTimeMillis()
        lastRegisterAt = now
        lastKeepaliveAt = now
        expiresAt = now + 3600_000L - SipRecovery.EXPIRY_GRACE_MS
        saveState()
        onLog("GB28181 REGISTER 200，设备在线")
    }

    private fun saveState() {
        stateStore.save(
            stateKey,
            SipState(
                fingerprint = fingerprint,
                localIp = localIp,
                localPort = localPort,
                registered = registered,
                callId = registeredCallId,
                cseq = cseq,
                sn = sn,
                publicIp = publicIp,
                lastRegisterAt = lastRegisterAt,
                lastKeepaliveAt = lastKeepaliveAt,
                expiresAt = expiresAt,
                mediaDestIp = activeMediaIp,
                mediaDestPort = activeMediaPort,
                mediaSsrc = activeMediaSsrc,
            ),
        )
    }

    private fun newCallId(): String =
        "${Random.nextLong() and 0xFFFFFFFFL}@$localIp"

    private fun buildRequest(
        method: String,
        requestUri: String,
        toUser: String,
        callId: String,
        cseq: Int,
        body: String,
        contentType: String?,
        auth: String?,
    ): SipMessage {
        val req = SipMessage()
        req.method = method
        req.requestUri = requestUri
        val contactSuffix = if (config.transport == GbTransport.TCP) ";transport=tcp" else ""
        req.setHeader("Via", "SIP/2.0/${config.transport.name} $localIp:$localPort;rport;branch=z9hG4bK${SipMessage.randomHex(12)}")
        req.setHeader("From", "<sip:${config.deviceId}@${config.sipDomain}>;tag=${SipMessage.randomHex(8)}")
        req.setHeader("To", "<sip:$toUser@${config.sipDomain}>")
        req.setHeader("Call-ID", callId)
        req.setHeader("CSeq", "$cseq $method")
        req.setHeader("Contact", "<sip:${config.deviceId}@$localIp:$localPort$contactSuffix>")
        req.setHeader("Max-Forwards", "70")
        req.setHeader("User-Agent", "CammerPhone/0.1")
        if (contentType != null) req.setHeader("Content-Type", contentType)
        if (auth != null) req.setHeader("Authorization", auth)
        req.body = body
        return req
    }


    private fun handleRequest(t: SipTransport, msg: SipMessage, addr: InetAddress, port: Int) {
        if ((msg.method == "INVITE" || msg.method == "BYE") && !registered) {
            // 平台旧绑定/旧会话：本端还没注册成功时不要应答，避免替旧会话保持在线
            onLog("GB28181 未注册，忽略平台 ${msg.method} ${addr.hostAddress}")
            return
        }
        if ((msg.method == "INVITE" || msg.method == "BYE") && !isPlatformSource(addr)) {
            // 可能来自平台旧绑定/其它目标，直接忽略，不能把 403 发到当前平台
            onLog("GB28181 忽略非平台 ${msg.method} ${addr.hostAddress}")
            return
        }
        when (msg.method) {
            "MESSAGE" -> {
                sendResponse(t, msg, 200, "", null)
                val cmd = Regex("<CmdType>(.*?)</CmdType>", RegexOption.DOT_MATCHES_ALL)
                    .find(msg.body)?.groupValues?.getOrNull(1)?.trim()
                if (cmd.isNullOrBlank()) {
                    Log.i(
                        TAG,
                        "MESSAGE RECV missing CmdType from=${addr.hostAddress}:$port " +
                            "raw=${sipPreview(msg.body, 800)}",
                    )
                    onLog("GB28181 收到 MESSAGE 但缺少 CmdType，忽略 from=${addr.hostAddress} body=${sipPreview(msg.body, 800)}")
                    return
                }
                val querySn = Regex("<SN>(.*?)</SN>", RegexOption.DOT_MATCHES_ALL)
                    .find(msg.body)?.groupValues?.getOrNull(1)?.trim() ?: "$sn"
                Log.i(
                    TAG,
                    "MESSAGE RECV cmd=$cmd sn=$querySn from=${addr.hostAddress}:$port " +
                        "ct=${msg.header("Content-Type")}",
                )
                onLog("GB28181 收到 $cmd SN=$querySn")
                when (cmd) {
                    "Catalog" -> sendCatalog(t, querySn)
                    "DeviceInfo" -> sendDeviceInfo(t, querySn)
                    "DeviceStatus" -> sendDeviceStatus(t, querySn)
                    "ConfigDownload" -> sendBasicParam(t, querySn)
                    "DeviceControl" -> sendControlAck(t, querySn, msg.body)
                    "RecordInfo" -> Thread({
                        try {
                            synchronized(recordInfoLock) {
                                sendRecordInfo(t, querySn, msg.body)
                            }
                        } catch (e: Throwable) {
                            Log.e(TAG, "RecordInfo handle failed SN=$querySn", e)
                            onLog("GB28181 RecordInfo 处理失败 SN=$querySn：${e.message ?: e.javaClass.simpleName}")
                        }
                    }, "gb-recordinfo").apply { isDaemon = true; start() }
                    "Broadcast" -> Thread({
                        handleBroadcast(t, msg)
                    }, "gb-broadcast").apply { isDaemon = true; start() }
                    else -> {
                        Log.w(
                            TAG,
                            "MESSAGE UNSUPPORTED CmdType=$cmd sn=$querySn from=${addr.hostAddress}:$port " +
                                "body=${sipPreview(msg.body, 2000)}",
                        )
                        onLog(
                            "GB28181 忽略未支持的 MESSAGE: $cmd SN=$querySn " +
                                "body=${sipPreview(msg.body, 800)}"
                        )
                    }
                }
            }
            "INVITE" -> handleInvite(t, msg, addr, port)
            "ACK" -> Unit
            "BYE" -> {
                sendResponse(t, msg, 200, "", null)
                talkback?.stop()
                talkback = null
                playback?.stop()
                playback = null
                clearMedia()
                saveState()
                report(TargetState.STREAMING, "在线，平台停止点播/对讲/回放")
            }
            "OPTIONS" -> sendResponse(t, msg, 200, "", null)
            "SUBSCRIBE" -> handleSubscribe(t, msg)
            "INFO" -> handlePlaybackInfo(t, msg)
            "CANCEL" -> sendResponse(t, msg, 200, "", null)
            else -> {
                val method = msg.method ?: "?"
                Log.w(
                    TAG,
                    "SIP UNSUPPORTED method=$method from=${addr.hostAddress}:$port " +
                        "uri=${msg.requestUri} call=${msg.header("Call-ID")} " +
                        "cseq=${msg.header("CSeq")} body=${sipPreview(msg.body, 2000)}",
                )
                onLog(
                    "GB28181 未支持的信令 $method from=${addr.hostAddress}:$port " +
                        "CSeq=${msg.header("CSeq")} Call-ID=${msg.header("Call-ID")} " +
                        "body=${sipPreview(msg.body, 800)}，已回 SIP 200"
                )
                sendResponse(t, msg, 200, "", null)
            }
        }
    }

    private fun handleInvite(t: SipTransport, msg: SipMessage, addr: InetAddress, port: Int) {
        val sdp = msg.body
        if (Regex("(?im)^s=Playback\\s*$").containsMatchIn(sdp)) {
            handlePlaybackInvite(t, msg, addr, sdp)
            return
        }
        val talkbackOffer = parseTalkbackOffer(sdp)
        if (talkbackOffer != null) {
            handleTalkbackInvite(t, msg, addr, port, talkbackOffer)
            return
        }
        val mediaIp = Regex("c=IN IP4\\s+([^\\r\\n]+)").find(sdp)?.groupValues?.getOrNull(1)?.trim()
            ?: addr.hostAddress
        val mLine = Regex("m=video\\s+(\\d+)\\s+([^\\s]+)").find(sdp) ?: run {
            onLog("GB28181 未支持的 INVITE（SDP 缺少 m=video），回 488 body=${sipPreview(sdp, 800)}")
            sendResponse(t, msg, 488, "", null)
            return
        }
        val mediaPort = mLine.groupValues[1].toIntOrNull() ?: 0
        val proto = mLine.groupValues[2]
        if (proto.contains("TCP", true)) {
            onLog("GB28181 平台要求 TCP 媒体，暂不支持")
            sendResponse(t, msg, 488, "", null)
            return
        }
        val ssrc = Regex("y=(\\d+)").find(sdp)?.groupValues?.getOrNull(1)?.toLongOrNull()?.toInt()
            ?: Random.nextInt()
        media?.stop()
        val session = GbMediaSession(
            config = config,
            destIp = mediaIp ?: addr.hostAddress,
            destPort = mediaPort,
            ssrc = ssrc,
            hub = hub,
            onLog = onLog,
        )
        media = session
        activeMediaIp = mediaIp
        activeMediaPort = mediaPort
        activeMediaSsrc = session.ssrcOut
        val answerSdp = buildSdp(session.localPort, ssrc)
        sendResponse(t, msg, 200, answerSdp, "application/sdp")
        session.start()
        saveState()
        report(TargetState.STREAMING, "平台点播 ${mediaIp}:$mediaPort")
        onLog("GB28181 点播：$mediaIp:$mediaPort ssrc=$ssrc")
    }

    private fun isPlatformSource(addr: InetAddress): Boolean {
        val host = addr.hostAddress ?: return false
        if (host == config.platformIp) return true
        return runCatching { InetAddress.getByName(config.platformIp).hostAddress == host }
            .getOrDefault(false)
    }

    private fun handleTalkbackInvite(
        t: SipTransport,
        msg: SipMessage,
        addr: InetAddress,
        port: Int,
        offer: TalkbackOffer,
    ) {
        if (offer.tcp) {
            onLog("GB28181 对讲：TCP 媒体暂不支持")
            sendResponse(t, msg, 488, "", null)
            return
        }
        val codec = offer.codec
        if (codec == null) {
            onLog("GB28181 对讲：非 G.711 编码，忽略")
            sendResponse(t, msg, 488, "", null)
            return
        }
        val destIp = offer.connIp ?: addr.hostAddress ?: ""
        val sendAudio = offer.recvOnly || (!offer.sendOnly)
        val receiveAudio = !offer.recvOnly
        if (sendAudio && hub.audioConfig == null) {
            onLog("GB28181 对讲上行需要开启采集音频")
        }
        val audio = hub.audioConfig
        val session = GbTalkbackSession(
            context = context,
            law = codec,
            destIp = destIp,
            destPort = offer.mediaPort,
            ssrc = offer.ssrc,
            sendAudio = sendAudio,
            receiveAudio = receiveAudio,
            hub = hub,
            sourceSampleRate = audio?.sampleRate ?: 16000,
            sourceChannels = audio?.channels ?: 1,
            onLog = onLog,
        )
        talkback?.stop()
        talkback = session
        val direction = when {
            offer.recvOnly -> "a=sendonly\r\n"
            offer.sendOnly -> "a=recvonly\r\n"
            else -> ""
        }
        val answer = buildTalkbackAnswer(
            answerIp = publicIp ?: localIp,
            deviceId = config.deviceId,
            mediaPort = session.localPort,
            ssrc = session.ssrc,
            codec = codec,
            direction = direction,
        )
        sendResponse(t, msg, 200, answer, "application/sdp")
        session.start()
        report(TargetState.STREAMING, "在线 · 对讲${if (receiveAudio) "播放" else ""}${if (sendAudio) "上行" else ""}")
        onLog("GB28181 对讲：${codec.sdpName} $destIp:${offer.mediaPort} 收=$receiveAudio 发=$sendAudio")
    }

    private fun handleBroadcast(t: SipTransport, msg: SipMessage) {
        val sourceId = Regex("<SourceID>(.*?)</SourceID>").find(msg.body)?.groupValues?.getOrNull(1)?.trim()
        val targetId = Regex("<TargetID>(.*?)</TargetID>").find(msg.body)?.groupValues?.getOrNull(1)?.trim()
        val sn = Regex("<SN>(.*?)</SN>").find(msg.body)?.groupValues?.getOrNull(1)?.trim() ?: "$sn"
        Log.i(TAG, "Broadcast raw=${msg.body}")
        Log.i(
            TAG,
            "Broadcast headers From=${msg.header("From")} To=${msg.header("To")} " +
                "Contact=${msg.header("Contact")}",
        )
        if (sourceId.isNullOrBlank()) {
            onLog("GB28181 语音广播缺少 SourceID")
            return
        }
        onLog("GB28181 语音广播通知：SN=$sn SourceID=$sourceId TargetID=$targetId")
        if (!targetId.isNullOrBlank() &&
            targetId != config.deviceId &&
            targetId != config.channelId &&
            targetId != config.alarmChannelId
        ) {
            onLog("GB28181 语音广播 TargetID 不匹配: $targetId")
            return
        }

        // 该平台按 MANSCDP 元素形式解析 Broadcast 应答；
        // 用属性形式 CmdType/SN 会被平台回 404 Not Found。
        val response = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<Response><CmdType>Broadcast</CmdType><SN>$sn</SN>" +
            "<DeviceID>${config.deviceId}</DeviceID><Result>OK</Result></Response>"
        sendBroadcastResponse(t, response, msg.header("From"), msg.header("Contact"))

        val codec = G711Law.ALAW
        val session = GbTalkbackSession(
            context = context,
            law = codec,
            destIp = "",
            destPort = 0,
            ssrc = 0,
            sendAudio = false,
            receiveAudio = true,
            hub = hub,
            sourceSampleRate = hub.audioConfig?.sampleRate ?: 16000,
            sourceChannels = hub.audioConfig?.channels ?: 1,
            onLog = onLog,
        )
        val sdp = buildTalkbackAnswer(
            answerIp = publicIp ?: localIp,
            deviceId = config.deviceId,
            mediaPort = session.localPort,
            ssrc = session.ssrc,
            codec = codec,
            direction = "",
        )
        val callId = "bcast${Random.nextLong() and 0xFFFFFFFFL}@$localIp"
        rememberOutbound(callId, "Broadcast INVITE（SourceID=$sourceId）")
        val inviteCseq = nextCseq()
        val invite = buildRequest(
            method = "INVITE",
            requestUri = "sip:$sourceId@${config.platformIp}:${config.platformPort}",
            toUser = sourceId,
            callId = callId,
            cseq = inviteCseq,
            body = sdp,
            contentType = "application/sdp",
            auth = null,
        )
        invite.setHeader("Subject", "$sourceId:${session.ssrc.toUInt()},${config.deviceId}:0")
        Log.i(
            TAG,
            "Broadcast INVITE -> uri=${invite.requestUri} to=${invite.header("To")} " +
                "from=${invite.header("From")} subject=${invite.header("Subject")} sdp=$sdp",
        )
        pendingBroadcastInviteCallId = callId
        onLog(
            "GB28181 广播 INVITE -> $sourceId " +
                "媒体 ${publicIp ?: localIp}:${session.localPort} " +
                "pt=${codec.payloadType} ssrc=${session.ssrc}"
        )
        send(t, invite)
        val resp = awaitResponse(callId, 10000)
        if (resp == null) {
            onLog("GB28181 语音广播 INVITE 超时（10s 无最终响应）")
            session.stop()
            return
        }
        if (resp.status !in 200..299) {
            onLog("GB28181 语音广播 INVITE 失败 ${resp.status} ${SipMessage.reason(resp.status)}")
            session.stop()
            return
        }
        onLog("GB28181 语音广播 INVITE 200，开始接收平台音频")
        // 平台 200 可能带媒体地址；先打洞，避免 NAT 丢弃平台下发的音频
        val srcPort = Regex("m=audio\\s+(\\d+)").find(resp.body)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val srcIp = Regex("c=IN IP4\\s+([^\\r\\n]+)").find(resp.body)?.groupValues?.getOrNull(1)?.trim()
        session.punch(srcIp ?: config.platformIp, srcPort ?: 0)

        val ack = SipMessage()
        ack.method = "ACK"
        ack.requestUri = invite.requestUri
        ack.setHeader(
            "Via",
            "SIP/2.0/${config.transport.name} $localIp:$localPort;branch=z9hG4bK${SipMessage.randomHex(12)}",
        )
        ack.setHeader("From", invite.header("From") ?: "<sip:${config.deviceId}@${config.sipDomain}>")
        ack.setHeader("To", resp.header("To") ?: invite.header("To") ?: "")
        ack.setHeader("Call-ID", callId)
        ack.setHeader("CSeq", "$inviteCseq ACK")
        ack.setHeader("Max-Forwards", "70")
        send(t, ack)

        talkback?.stop()
        talkback = session
        session.start()
        report(TargetState.STREAMING, "在线 · 语音广播")
        onLog("GB28181 语音广播：SourceID=$sourceId 已建立接收")
    }

    private fun buildSdp(mediaPort: Int, ssrc: Int): String = buildString {
        append("v=0\r\n")
        val answerIp = publicIp ?: localIp
        append("o=${config.deviceId} 0 0 IN IP4 $answerIp\r\n")
        append("s=Play\r\n")
        append("c=IN IP4 ${publicIp ?: localIp}\r\n")
        append("t=0 0\r\n")
        append("m=video $mediaPort RTP/AVP 96\r\n")
        append("a=sendonly\r\n")
        append("a=rtpmap:96 PS/90000\r\n")
        append("y=$ssrc\r\n")
    }

    private fun sendResponse(
        t: SipTransport,
        req: SipMessage,
        code: Int,
        body: String,
        contentType: String?,
    ): SipMessage {
        val r = req.response(code, bodyText = body, contentType = contentType)
        val contactSuffix = if (config.transport == GbTransport.TCP) ";transport=tcp" else ""
        r.setHeader("Contact", "<sip:${config.deviceId}@$localIp:$localPort$contactSuffix>")
        send(t, r)
        return r
    }

    /** SUBSCRIBE 200 OK：按 RFC 6665/GB28181 回显 Expires 并确保带 Contact。 */
    private fun sendSubscribeOk(
        t: SipTransport,
        req: SipMessage,
        expiresSec: Int,
        body: String = "",
        contentType: String? = null,
    ): SipMessage {
        val r = req.response(200, bodyText = body, contentType = contentType)
        r.setHeader("Expires", expiresSec.toString())
        val contactSuffix = if (config.transport == GbTransport.TCP) ";transport=tcp" else ""
        r.setHeader("Contact", "<sip:${config.deviceId}@$localIp:$localPort$contactSuffix>")
        send(t, r)
        return r
    }

    private fun send(t: SipTransport, msg: SipMessage) {
        t.send(msg)
    }

    private fun sendXml(body: String, description: String = "MANSCDP 响应") {
        sendXmlWithCallId(body, transport, description)
    }

    private fun sendXmlWithCallId(
        body: String,
        target: SipTransport?,
        description: String = "MANSCDP 响应",
    ): String? {
        val t = target ?: return null
        val reqCseq = nextCseq()
        val callId = newCallId()
        rememberOutbound(callId, description)
        val req = buildRequest(
            "MESSAGE",
            "sip:${config.platformId}@${config.sipDomain}",
            config.platformId,
            callId,
            reqCseq,
            body,
            "Application/MANSCDP+xml",
            null,
        )
        send(t, req)
        return callId
    }

    /**
     * 语音广播应答：按 GB/T 28181-2022 A.2.6.11，To/Request-URI 用 SIP 域，
     * 不是平台 ID；否则平台会返回 404，后续 talk INVITE 不会完成。
     */
    private fun sendBroadcastResponse(
        t: SipTransport,
        body: String,
        fromHeader: String?,
        contactHeader: String?,
    ) {
        val fromUri = parseSipUri(fromHeader)
        val contactUri = parseSipUri(contactHeader)
        // 应答发给广播消息的来源；优先 Contact，其次 From，最后回退到平台 ID
        val target = contactUri ?: fromUri ?: "sip:${config.platformId}@${config.sipDomain}"
        val toUser = uriUser(fromUri) ?: config.platformId
        val callId = newCallId()
        rememberOutbound(callId, "Broadcast 应答")
        val req = buildRequest(
            method = "MESSAGE",
            requestUri = target,
            toUser = toUser,
            callId = callId,
            cseq = nextCseq(),
            body = body,
            contentType = "Application/MANSCDP+xml",
            auth = null,
        )
        pendingBroadcastAckCallId = callId
        onLog("GB28181 广播应答 -> $target (To <sip:$toUser@${config.sipDomain}>)")
        Log.i(TAG, "Broadcast response -> uri=$target to=$toUser body=$body")
        send(t, req)
    }

    private fun parseSipUri(value: String?): String? {
        val text = value ?: return null
        val match = Regex("<(sip:[^>]+)>").find(text)
            ?: Regex("(sip:[^;\\s>]+)").find(text)
        return match?.groupValues?.getOrNull(1)
    }

    private fun uriUser(uri: String?): String? =
        uri?.removePrefix("sip:")?.substringBefore("@")?.takeIf { it.isNotBlank() }

    private fun sendCatalog(t: SipTransport, querySn: String) {
        val now = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())
        val items = StringBuilder()
        items.append(
            "<Item><DeviceID>${config.channelId}</DeviceID><Name>${config.deviceName}</Name>" +
                "<Manufacturer>${config.manufacturer}</Manufacturer><Model>${config.model}</Model>" +
                "<Owner>${config.manufacturer}</Owner><CivilCode>${config.sipDomain}</CivilCode>" +
                "<Address></Address><Parental>0</Parental><ParentID>${config.deviceId}</ParentID>" +
                "<SafetyWay>0</SafetyWay><RegisterWay>1</RegisterWay><Secrecy>0</Secrecy>" +
                "<Status>ON</Status></Item>"
        )
        val sum = if (config.alarmChannelId.isBlank()) 1 else 2
        if (config.alarmChannelId.isNotBlank()) {
            items.append(
                "<Item><DeviceID>${config.alarmChannelId}</DeviceID><Name>${config.deviceName}-报警输入1</Name>" +
                    "<Manufacturer>${config.manufacturer}</Manufacturer><Model>AlarmInput</Model>" +
                    "<Owner>${config.manufacturer}</Owner><CivilCode>${config.sipDomain}</CivilCode>" +
                    "<Address></Address><Parental>0</Parental><ParentID>${config.deviceId}</ParentID>" +
                    "<SafetyWay>0</SafetyWay><RegisterWay>1</RegisterWay><Secrecy>0</Secrecy>" +
                    "<Status>ON</Status></Item>"
            )
        }
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<Response><CmdType>Catalog</CmdType><SN>$querySn</SN><DeviceID>${config.deviceId}</DeviceID>" +
            "<SumNum>$sum</SumNum><DeviceList Num=\"$sum\">$items</DeviceList></Response>"
        onLog("GB28181 Catalog 应答 ($now)")
        sendXml(body, "Catalog 响应 SN=$querySn")
    }

    private fun sendDeviceInfo(t: SipTransport, querySn: String) {
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<Response><CmdType>DeviceInfo</CmdType><SN>$querySn</SN><DeviceID>${config.deviceId}</DeviceID>" +
            "<DeviceName>${config.deviceName}</DeviceName><Result>OK</Result>" +
            "<Manufacturer>${config.manufacturer}</Manufacturer><Model>${config.model}</Model>" +
            "<Firmware>${config.firmware}</Firmware><Channel>1</Channel></Response>"
        sendXml(body, "DeviceInfo 响应 SN=$querySn")
    }

    private fun sendDeviceStatus(t: SipTransport, querySn: String) {
        val now = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<Response><CmdType>DeviceStatus</CmdType><SN>$querySn</SN><DeviceID>${config.deviceId}</DeviceID>" +
            "<Result>OK</Result><Online>ONLINE</Online><Status>OK</Status><Encode>ON</Encode>" +
            "<Record>OFF</Record><DeviceTime>$now</DeviceTime></Response>"
        sendXml(body, "DeviceStatus 响应 SN=$querySn")
    }

    private fun sendBasicParam(t: SipTransport, querySn: String) {
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<Response><CmdType>ConfigDownload</CmdType><SN>$querySn</SN><DeviceID>${config.deviceId}</DeviceID>" +
            "<Result>OK</Result><BasicParam><Name>${config.deviceName}</Name><Expiration>3600</Expiration>" +
            "<HeartBeatInterval>${config.heartbeatSec}</HeartBeatInterval><HeartBeatCount>3</HeartBeatCount>" +
            "</BasicParam></Response>"
        sendXml(body, "ConfigDownload 响应 SN=$querySn")
    }

    private fun sendControlAck(t: SipTransport, querySn: String, body: String) {
        val vcr = Regex("<VCR>(.*?)</VCR>", RegexOption.DOT_MATCHES_ALL).find(body)
        if (vcr != null) {
            val v = vcr.groupValues[1]
            val cmd = tagValue(v, "Cmd") ?: ""
            val seekTime = parseGbTime(tagValue(v, "SeekTime"))
            val scale = tagValue(v, "Scale")?.toDoubleOrNull()
            val session = playback
            val ok = session?.vcr(cmd, seekTime, scale) == true
            val result = if (ok) "OK" else "Error"
            val response = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
                "<Response><CmdType>DeviceControl</CmdType><SN>$querySn</SN>" +
                "<DeviceID>${config.deviceId}</DeviceID><Result>$result</Result></Response>"
            sendXml(response, "DeviceControl VCR $cmd 响应 SN=$querySn")
            onLog("GB28181 VCR $cmd -> $result")
            return
        }
        val generic = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<Response><CmdType>DeviceControl</CmdType><SN>$querySn</SN><DeviceID>${config.deviceId}</DeviceID>" +
            "<Result>OK</Result></Response>"
        sendXml(generic, "DeviceControl 响应 SN=$querySn")
    }

    private fun sendRecordInfo(t: SipTransport, querySn: String, body: String) {
        val startedAt = System.currentTimeMillis()
        val q = RecordInfoProtocol.parseQuery(body)
        val snText = q.sn.ifBlank { querySn }
        val queryDevice = q.deviceId.trim()
        val responseDeviceId = queryDevice.ifBlank { config.channelId }
        val querySummary = buildString {
            append("SN=$snText device=${queryDevice.ifBlank { "-" }}")
            append(" start=${q.startTimeText ?: "-"} end=${q.endTimeText ?: "-"}")
            append(" type=${q.type?.ifBlank { "-" } ?: "-"}")
            if (!q.filePath.isNullOrBlank()) append(" filePath=${q.filePath}")
            if (!q.address.isNullOrBlank()) append(" address=${q.address}")
            if (!q.secrecy.isNullOrBlank()) append(" secrecy=${q.secrecy}")
            if (!q.recorderId.isNullOrBlank()) append(" recorderId=${q.recorderId}")
            if (!q.indistinctQuery.isNullOrBlank()) append(" indistinctQuery=${q.indistinctQuery}")
            if (!q.streamNumber.isNullOrBlank()) append(" streamNumber=${q.streamNumber}")
            if (!q.alarmMethod.isNullOrBlank()) append(" alarmMethod=${q.alarmMethod}")
            if (!q.alarmType.isNullOrBlank()) append(" alarmType=${q.alarmType}")
        }
        Log.i(TAG, "RecordInfo QUERY $querySummary")
        Log.i(TAG, "RecordInfo QUERY raw=${body.replace("\r", " ").replace("\n", " ").take(1500)}")
        if (queryDevice.isBlank()) {
            onLog("GB28181 RecordInfo 未带 DeviceID，按本机通道 ${config.channelId} 处理 SN=$snText")
        } else if (queryDevice != config.channelId && queryDevice != config.deviceId) {
            onLog("GB28181 RecordInfo 非本机通道 device=$queryDevice（channel=${config.channelId} device=${config.deviceId}）SN=$snText")
            sendRecordInfoPages(t, snText, responseDeviceId, emptyList(), startedAt)
            return
        }
        val rm = recording
        if (rm == null) {
            onLog("GB28181 RecordInfo 未启用录像模块 SN=$snText")
            sendRecordInfoPages(t, snText, responseDeviceId, emptyList(), startedAt)
            return
        }
        val startText = q.startTimeText?.trim()
        val endText = q.endTimeText?.trim()
        val start = if (startText.isNullOrBlank()) {
            onLog("GB28181 RecordInfo 未带 StartTime，按 0 处理 SN=$snText")
            0L
        } else {
            RecordInfoProtocol.parseTime(startText) ?: run {
                onLog("GB28181 RecordInfo StartTime 非法 '$startText' SN=$snText")
                sendRecordInfoPages(t, snText, responseDeviceId, emptyList(), startedAt)
                return
            }
        }
        val end = if (endText.isNullOrBlank()) {
            onLog("GB28181 RecordInfo 未带 EndTime，按当前时间处理 SN=$snText")
            System.currentTimeMillis()
        } else {
            RecordInfoProtocol.parseTime(endText) ?: run {
                onLog("GB28181 RecordInfo EndTime 非法 '$endText' SN=$snText")
                sendRecordInfoPages(t, snText, responseDeviceId, emptyList(), startedAt)
                return
            }
        }
        if (end < start) {
            onLog("GB28181 RecordInfo 时间范围非法 start=${q.startTimeText} end=${q.endTimeText} SN=$snText")
            sendRecordInfoPages(t, snText, responseDeviceId, emptyList(), startedAt)
            return
        }
        val type = (q.type ?: "all").trim().lowercase(Locale.US).ifBlank { "all" }
        val matchedRaw = rm.query(start, end)
        val logical = rm.queryLogical(start, end)
        val records = RecordInfoProtocol.filterRecords(
            segments = logical,
            query = q,
            type = type,
            localIp = localIp,
            recorderId = config.deviceId,
        )
        val filterSummary = buildString {
            if (!q.filePath.isNullOrBlank()) append(" filePath=${q.filePath}")
            if (!q.address.isNullOrBlank()) append(" address=${q.address}")
            if (!q.secrecy.isNullOrBlank()) append(" secrecy=${q.secrecy}")
            if (!q.recorderId.isNullOrBlank()) append(" recorderId=${q.recorderId}")
            if (!q.streamNumber.isNullOrBlank()) append(" streamNumber=${q.streamNumber}")
        }
        onLog(
            "GB28181 RecordInfo 查询 SN=$snText 通道=${queryDevice.ifBlank { config.channelId }} " +
                "时间=${RecordInfoProtocol.formatTime(start)}~${RecordInfoProtocol.formatTime(end)} " +
                "类型=$type 内部片段=${matchedRaw.size} 合并后=${logical.size} 过滤后=${records.size}" +
                if (filterSummary.isBlank()) "" else " 条件:$filterSummary"
        )
        Log.i(
            TAG,
            "RecordInfo MATCH SN=$snText range=$start..$end type=$type " +
                "raw=${matchedRaw.size} logical=${logical.size} filtered=${records.size}$filterSummary",
        )
        sendRecordInfoPages(t, snText, responseDeviceId, records, startedAt)
    }

    private fun sendRecordInfoPages(
        t: SipTransport,
        sn: String,
        responseDeviceId: String,
        records: List<RecordingSegment>,
        startedAt: Long,
    ) {
        val pages = RecordInfoProtocol.buildPages(
            records = records,
            sn = sn,
            responseDeviceId = responseDeviceId,
            itemDeviceId = config.channelId,
            deviceName = config.deviceName,
            recorderId = config.deviceId,
            localIp = localIp,
        )
        val sendStart = System.currentTimeMillis()
        var ackOk = 0
        var ackFail = 0
        for (page in pages) {
            val bytes = page.xml.toByteArray(Charsets.UTF_8).size
            var delivered = false
            var failure: String? = null
            val pageDesc = "RecordInfo 响应 SN=$sn page=${page.pageIndex}/${page.pageCount}"
            val callId = try {
                sendXmlWithCallId(page.xml, t, pageDesc)
            } catch (e: Throwable) {
                failure = "发送异常 ${e.message ?: e.javaClass.simpleName}"
                Log.w(
                    TAG,
                    "RecordInfo SEND error SN=$sn page=${page.pageIndex}/${page.pageCount}",
                    e,
                )
                null
            }
            if (callId == null) {
                if (failure == null) failure = "传输通道不可用"
            } else {
                Log.i(
                    TAG,
                    "RecordInfo SEND SN=$sn page=${page.pageIndex}/${page.pageCount} " +
                        "items=${page.itemCount} sum=${page.total} bytes=$bytes call=$callId",
                )
                val ack = awaitResponse(callId, RECORD_INFO_ACK_TIMEOUT_MS)
                if (ack == null) {
                    failure = "SIP 响应超时"
                    Log.w(
                        TAG,
                        "RecordInfo ACK timeout SN=$sn page=${page.pageIndex}/${page.pageCount} call=$callId",
                    )
                } else if (ack.status in 200..299) {
                    delivered = true
                    Log.i(
                        TAG,
                        "RecordInfo ACK SN=$sn page=${page.pageIndex}/${page.pageCount} " +
                            "status=${ack.status} call=$callId",
                    )
                } else {
                    failure = "SIP ${ack.status}"
                    Log.w(
                        TAG,
                        "RecordInfo ACK failed SN=$sn page=${page.pageIndex}/${page.pageCount} " +
                            "status=${ack.status} call=$callId",
                    )
                }
            }
            if (delivered) {
                ackOk++
            } else {
                ackFail++
                onLog(
                    "GB28181 RecordInfo SN=$sn 第 ${page.pageIndex}/${page.pageCount} 页发送失败：" +
                        (failure ?: "未知错误")
                )
            }
        }
        val elapsed = System.currentTimeMillis() - startedAt
        val sendElapsed = System.currentTimeMillis() - sendStart
        Log.i(
            TAG,
            "RecordInfo DONE SN=$sn items=${records.size} pages=${pages.size} " +
                "ackOk=$ackOk ackFail=$ackFail elapsed=${elapsed}ms send=${sendElapsed}ms",
        )
        val ackNote = if (ackFail == 0) {
            "，SIP 应答 $ackOk/$ackOk"
        } else {
            "，SIP 应答 $ackOk/${pages.size}，失败 $ackFail"
        }
        onLog("GB28181 RecordInfo 应答：SN=$sn 共 ${records.size} 条，分 ${pages.size} 页$ackNote，耗时 ${elapsed}ms")
    }

    private fun handleSubscribe(t: SipTransport, msg: SipMessage) {
        val eventHeader = msg.header("Event")
        val event = MobilePositionProtocol.eventName(eventHeader)
        val expiresRaw = msg.header("Expires")?.trim()
        if (!MobilePositionProtocol.isMobilePositionSubscribe(eventHeader, msg.body)) {
            val requested = expiresRaw?.toIntOrNull()
            val expires = if (requested != null && requested > 0) requested else 3600
            sendSubscribeOk(t, msg, expires)
            val eventLabel = event.ifEmpty { "-" }
            Log.i(
                TAG,
                "SUBSCRIBE UNSUPPORTED event=$eventLabel call=${msg.header("Call-ID")} " +
                    "cseq=${msg.header("CSeq")} expires=$expiresRaw body=${sipPreview(msg.body, 1000)}",
            )
            onLog("GB28181 收到未处理的事件订阅 Event=$eventLabel，已回 SIP 200 (Expires=$expires)")
            return
        }
        val parsed = MobilePositionProtocol.parseSubscribe(msg.body, expiresRaw)
        if (parsed.expiresSec == 0) {
            cancelMobilePositionSubscription("平台取消订阅")
            sendSubscribeOk(t, msg, 0)
            Log.i(
                TAG,
                "MobilePosition UNSUBSCRIBE call=${msg.header("Call-ID")} cseq=${msg.header("CSeq")}",
            )
            onLog("GB28181 GPS 订阅已取消（Expires=0）")
            return
        }
        val callId = msg.header("Call-ID")
        val from = msg.header("From")
        if (callId.isNullOrBlank() || from.isNullOrBlank()) {
            sendSubscribeOk(t, msg, parsed.expiresSec)
            Log.w(TAG, "MobilePosition SUBSCRIBE missing Call-ID/From headers=${sipHeaders(msg)}")
            onLog("GB28181 GPS 订阅缺少 Call-ID/From，无法建立 NOTIFY 订阅")
            return
        }
        val responseBody = MobilePositionProtocol.buildSubscribeResponse(
            sn = parsed.sn ?: 1,
            deviceId = parsed.deviceId?.takeIf { it.isNotBlank() } ?: config.deviceId,
            intervalSec = parsed.intervalSec,
        )
        val response = sendSubscribeOk(
            t,
            msg,
            parsed.expiresSec,
            body = responseBody,
            contentType = "Application/MANSCDP+xml",
        )
        val localFrom = response.header("To")?.takeIf { it.isNotBlank() }
            ?: "<sip:${config.deviceId}@${config.sipDomain}>;tag=${SipMessage.randomHex(8)}"
        val requestUri = parseSipUri(msg.header("Contact"))
            ?: "sip:${config.platformId}@${config.sipDomain}"
        val cseqBase = Regex("^\\s*(\\d+)")
            .find(msg.header("CSeq") ?: "")
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?: 0
        val now = System.currentTimeMillis()
        // 实测 KDM 的 MobilePosition 订阅 Event 头写成 Catalog；NOTIFY 的 Event 头必须
        // 与订阅头一致（否则平台 KDSIP 按 Event 匹配不到订阅返回 481），正文 CmdType 仍为 MobilePosition。
        val notifyEvent = event.ifEmpty { MobilePositionProtocol.EVENT_NAME }
        val state = MobilePositionSub(
            callId = callId,
            localFrom = localFrom,
            remoteTo = from,
            requestUri = requestUri,
            deviceId = config.deviceId,
            notifyEvent = notifyEvent,
            intervalSec = parsed.intervalSec,
            expiresAtMs = now + parsed.expiresSec * 1000L,
            nextCSeq = AtomicInteger(cseqBase + 1),
        )
        startMobilePositionReporting(state)
        Log.i(
            TAG,
            "MobilePosition SUBSCRIBE accepted interval=${state.intervalSec}s " +
                "expires=${parsed.expiresSec}s call=$callId cseqBase=$cseqBase " +
                "event=${msg.header("Event") ?: "-"} notifyEvent=$notifyEvent " +
                "localFrom=$localFrom remoteTo=$from requestUri=$requestUri " +
                "subscribeBody=${sipPreview(msg.body, 1000)}",
        )
        onLog(
            "GB28181 收到 GPS 订阅：间隔=${state.intervalSec}s 有效期=${parsed.expiresSec}s " +
                "SN=${parsed.sn ?: "-"} DeviceID=${parsed.deviceId ?: config.deviceId}"
        )
        onLog("GB28181 GPS 上报已开启（间隔 ${state.intervalSec}s，Event=$notifyEvent）")
    }

    private fun startMobilePositionReporting(state: MobilePositionSub) {
        val oldThread: Thread?
        synchronized(mobilePositionLock) {
            oldThread = mobilePositionThread
            mobilePositionSub = state
            val thread = Thread({ mobilePositionLoop(state) }, "gb-mobilepos")
            thread.isDaemon = true
            mobilePositionThread = thread
            thread.start()
        }
        oldThread?.interrupt()
        gpsSource.start()
    }

    private fun cancelMobilePositionSubscription(reason: String?) {
        val state: MobilePositionSub?
        val thread: Thread?
        synchronized(mobilePositionLock) {
            state = mobilePositionSub
            thread = mobilePositionThread
            mobilePositionSub = null
            mobilePositionThread = null
        }
        thread?.interrupt()
        gpsSource.stop()
        if (state != null) {
            Log.i(TAG, "MobilePosition subscription stopped call=${state.callId} reason=$reason")
            if (reason != null) onLog("GB28181 GPS 订阅上报停止：$reason")
        }
    }

    private fun mobilePositionLoop(state: MobilePositionSub) {
        var nextReportAt = 0L
        var sentCount = 0
        var waitLogged = false
        try {
            while (running.get()) {
                if (Thread.currentThread().isInterrupted) break
                val current = synchronized(mobilePositionLock) { mobilePositionSub }
                if (current !== state) break
                val now = System.currentTimeMillis()
                if (now >= state.expiresAtMs) {
                    Log.i(TAG, "MobilePosition subscription expired call=${state.callId}")
                    onLog("GB28181 GPS 订阅已过期（${state.intervalSec}s 间隔）")
                    break
                }
                if (!gpsSource.isStarted()) {
                    if (!gpsSource.start()) {
                        Thread.sleep(1000)
                        continue
                    }
                }
                val fix = gpsSource.current()?.takeIf { now - it.timeMs <= AndroidGpsSource.MAX_FIX_AGE_MS }
                if (fix == null) {
                    if (!waitLogged) {
                        waitLogged = true
                        Log.i(TAG, "MobilePosition waiting for GPS fix call=${state.callId}")
                        onLog("GB28181 GPS 等待定位…")
                    }
                    Thread.sleep(500)
                    continue
                }
                if (now >= nextReportAt) {
                    val notifySn = nextSn()
                    val body = MobilePositionProtocol.buildNotify(notifySn, state.deviceId, now, fix)
                    sendMobilePositionNotify(state, notifySn, body, fix, sentCount)
                    sentCount++
                    nextReportAt = now + state.intervalSec * 1000L
                }
                val waitMs = (nextReportAt - System.currentTimeMillis()).coerceIn(100L, 1000L)
                Thread.sleep(waitMs)
            }
        } catch (_: InterruptedException) {
            // 订阅刷新/取消/设备停止
        } catch (e: Throwable) {
            Log.w(TAG, "MobilePosition loop failed", e)
            onLog("GB28181 GPS 上报异常：${e.message ?: e.javaClass.simpleName}")
        } finally {
            var expiredCurrent = false
            synchronized(mobilePositionLock) {
                if (mobilePositionSub === state) {
                    mobilePositionSub = null
                    mobilePositionThread = null
                    expiredCurrent = true
                }
            }
            if (expiredCurrent) gpsSource.stop()
        }
    }

    private fun sendMobilePositionNotify(
        state: MobilePositionSub,
        notifySn: Int,
        body: String,
        fix: GpsFix,
        sentIndex: Int,
    ): Boolean {
        val t = transport
        if (t == null || !t.isAlive()) {
            Log.w(TAG, "MobilePosition NOTIFY skipped: transport not ready call=${state.callId}")
            return false
        }
        val reqCseq = state.nextCSeq.getAndIncrement()
        val now = System.currentTimeMillis()
        val remaining = ((state.expiresAtMs - now + 999L) / 1000L).coerceAtLeast(1L)
        val contactSuffix = if (config.transport == GbTransport.TCP) ";transport=tcp" else ""
        val req = SipMessage()
        req.method = "NOTIFY"
        req.requestUri = state.requestUri
        req.setHeader(
            "Via",
            "SIP/2.0/${config.transport.name} $localIp:$localPort;rport;branch=z9hG4bK${SipMessage.randomHex(12)}",
        )
        req.setHeader("Max-Forwards", "70")
        req.setHeader("From", state.localFrom)
        req.setHeader("To", state.remoteTo)
        req.setHeader("Call-ID", state.callId)
        req.setHeader("CSeq", "$reqCseq NOTIFY")
        req.setHeader("Contact", "<sip:${config.deviceId}@$localIp:$localPort$contactSuffix>")
        req.setHeader("Event", state.notifyEvent)
        req.setHeader("Subscription-State", "active;expires=$remaining")
        req.setHeader("User-Agent", "CammerPhone/0.1")
        req.setHeader("Content-Type", "Application/MANSCDP+xml")
        req.body = body
        rememberOutbound(state.callId, "MobilePosition NOTIFY")
        Log.i(
            TAG,
            "MobilePosition SEND cseq=$reqCseq sn=$notifySn call=${state.callId} " +
                "uri=${state.requestUri} lon=${MobilePositionProtocol.formatCoordinate(fix.longitude)} " +
                "lat=${MobilePositionProtocol.formatCoordinate(fix.latitude)} fixTime=${fix.timeMs} " +
                "provider=${fix.provider ?: "-"} body=$body",
        )
        if (runCatching { send(t, req) }.isFailure) {
            Log.w(TAG, "MobilePosition NOTIFY send failed call=${state.callId} cseq=$reqCseq")
            onLog("GB28181 GPS 上报发送失败")
            return false
        }
        val ack = awaitResponse(state.callId, MOBILE_POSITION_ACK_TIMEOUT_MS)
        val ok = ack != null && ack.status in 200..299
        when {
            ack == null -> Log.w(TAG, "MobilePosition ACK timeout call=${state.callId} cseq=$reqCseq")
            !ok -> {
                Log.w(TAG, "MobilePosition ACK status=${ack.status} call=${state.callId} cseq=$reqCseq")
                onLog("GB28181 GPS 上报被平台拒绝：SIP ${ack.status}")
            }
            else -> Log.i(TAG, "MobilePosition ACK status=${ack.status} call=${state.callId} cseq=$reqCseq")
        }
        if (sentIndex == 0) {
            val capture = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(fix.timeMs))
            onLog(
                "GB28181 GPS 首次上报：经度=${MobilePositionProtocol.formatCoordinate(fix.longitude)} " +
                    "纬度=${MobilePositionProtocol.formatCoordinate(fix.latitude)} " +
                    "速度=${String.format(Locale.US, "%.1f", fix.speedKmh)}km/h " +
                    "定位时间=$capture" + (if (ok) "" else "（SIP 应答未确认）")
            )
        } else if (sentIndex % 12 == 11) {
            onLog(
                "GB28181 GPS 持续上报：第 ${sentIndex + 1} 次，经度=" +
                    "${MobilePositionProtocol.formatCoordinate(fix.longitude)} 纬度=" +
                    "${MobilePositionProtocol.formatCoordinate(fix.latitude)}"
            )
        }
        return ok
    }

    private fun handlePlaybackInfo(t: SipTransport, msg: SipMessage) {
        val ctl = PlaybackControlProtocol.parseManSrtsp(msg.body)
        if (ctl == null) {
            Log.w(
                TAG,
                "INFO UNSUPPORTED from=${msg.header("From")} body=${sipPreview(msg.body, 1000)}",
            )
            onLog("GB28181 未支持的 INFO 信令 body=${sipPreview(msg.body, 400)}，已回 SIP 200")
            sendResponse(t, msg, 200, "", null)
            return
        }
        val session = playback
        val detail: String
        val ok: Boolean
        when (ctl.method) {
            "PLAY" -> {
                ok = session?.playControl(ctl.scale, ctl.rangeStartSec) ?: false
                detail = buildString {
                    append("PLAY")
                    ctl.scale?.let { append(" Scale=${"%.2f".format(Locale.US, it)}") }
                    ctl.rangeRaw?.let { append(" Range=$it") }
                    if (ctl.rangeIsNow) append(" (now)")
                }
            }
            "PAUSE" -> {
                ok = session?.pauseControl() ?: false
                detail = "PAUSE"
            }
            "TEARDOWN" -> {
                ok = session?.vcr("stop", null, null) ?: false
                detail = "TEARDOWN"
            }
            else -> {
                ok = false
                detail = ctl.method
            }
        }
        Log.i(TAG, "PlaybackControl $detail ok=$ok session=${session != null} body=${sipPreview(msg.body, 500)}")
        onLog("GB28181 回放控制：$detail -> ${if (ok) "OK" else "未接受（无会话或不支持）"}")
        sendResponse(t, msg, 200, "", null)
    }

    private fun handlePlaybackInvite(t: SipTransport, msg: SipMessage, addr: InetAddress, sdp: String) {
        val rm = recording
        if (rm == null) {
            onLog("GB28181 回放：本机未启用录像")
            sendResponse(t, msg, 404, "", null)
            return
        }
        val mediaIp = Regex("c=IN IP4\\s+([^\\r\\n]+)").find(sdp)?.groupValues?.getOrNull(1)?.trim()
            ?: addr.hostAddress
        val mLine = Regex("m=video\\s+(\\d+)\\s+([^\\s]+)").find(sdp)
        if (mLine == null) {
            onLog("GB28181 回放：SDP 缺少 m=video")
            sendResponse(t, msg, 488, "", null)
            return
        }
        val mediaPort = mLine.groupValues[1].toIntOrNull() ?: 0
        if (mLine.groupValues[2].contains("TCP", true)) {
            onLog("GB28181 回放：TCP 媒体暂不支持")
            sendResponse(t, msg, 488, "", null)
            return
        }
        val req = PlaybackSdp.parse(sdp)
        if (req == null) {
            onLog("GB28181 回放：SDP 解析失败（需 u=通道:类型 + t=开始秒 结束秒，兼容旧版 u=通道:开始:结束）")
            sendResponse(t, msg, 400, "", null)
            return
        }
        val channel = req.channel
        if (channel != config.channelId && channel != config.deviceId) {
            onLog("GB28181 回放：通道不匹配 $channel")
            sendResponse(t, msg, 404, "", null)
            return
        }
        val start = req.startWallMs
        val end = req.endWallMs
        if (end <= start) {
            onLog("GB28181 回放：时间范围非法")
            sendResponse(t, msg, 400, "", null)
            return
        }
        val mode = if (req.modern2022) {
            "2022 u=$channel:${req.playbackType} t=${req.startSec} ${req.endSec}"
        } else {
            "旧版 u=$channel:${formatGbTime(start)}:${formatGbTime(end)}"
        }
        onLog("GB28181 回放请求：$mode")
        if (rm.query(start, end).isEmpty()) {
            onLog("GB28181 回放：该时间段没有录像")
            sendResponse(t, msg, 404, "", null)
            return
        }
        if (playback?.isRunning == true) {
            onLog("GB28181 回放：已有回放会话，拒绝新 INVITE")
            sendResponse(t, msg, 486, "", null)
            return
        }
        playback?.stop()
        playback = null
        val ssrc = Regex("y=(\\d+)").find(sdp)?.groupValues?.getOrNull(1)?.toLongOrNull()?.toInt()
            ?: Random.nextInt()
        var holder: GbPlaybackSession? = null
        val session = try {
            GbPlaybackSession(
                config = config,
                destIp = mediaIp ?: addr.hostAddress,
                destPort = mediaPort,
                ssrc = ssrc,
                recording = rm,
                startWallMs = start,
                endWallMs = end,
                onLog = onLog,
            ) { error ->
                if (playback === holder) {
                    playback = null
                    if (error != null) onLog("GB28181 回放结束：$error")
                    report(TargetState.STREAMING, "在线")
                }
            }
        } catch (e: Throwable) {
            onLog("GB28181 回放创建失败：${e.message}")
            sendResponse(t, msg, 500, "", null)
            return
        }
        holder = session
        playback = session
        val answer = PlaybackSdp.buildAnswer(
            answerIp = publicIp ?: localIp,
            deviceId = config.deviceId,
            mediaPort = session.localPort,
            ssrc = ssrc,
            request = req,
        )
        sendResponse(t, msg, 200, answer, "application/sdp")
        session.start()
        report(TargetState.STREAMING, "在线 · 回放 ${formatGbTime(start)}~${formatGbTime(end)}")
        onLog(
            "GB28181 回放：${mediaIp ?: addr.hostAddress}:$mediaPort ssrc=$ssrc " +
                "范围=${formatGbTime(start)}~${formatGbTime(end)}"
        )
    }

    private fun tagValue(xml: String, tag: String): String? =
        Regex("<$tag>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL)
            .find(xml)?.groupValues?.getOrNull(1)?.trim()

    private fun parseGbTime(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        return runCatching {
            val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
            f.isLenient = false
            f.parse(value)?.time
        }.getOrNull()
    }

    private fun formatGbTime(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date(ms))

    private fun xml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun report(state: TargetState, detail: String) {
        lastStatus = lastStatus.copy(state = state, detail = detail)
        onStatus(lastStatus)
    }

    private fun findLocalIp(): String {
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress?.let { return it }
        }
        return "0.0.0.0"
    }
}
