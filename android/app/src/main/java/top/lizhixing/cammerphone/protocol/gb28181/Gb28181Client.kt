package top.lizhixing.cammerphone.protocol.gb28181

import android.util.Log
import top.lizhixing.cammerphone.config.GbConfig
import top.lizhixing.cammerphone.media.AudioCodecConfig
import top.lizhixing.cammerphone.media.EncodedFrame
import top.lizhixing.cammerphone.media.FrameSink
import top.lizhixing.cammerphone.media.NalUtil
import top.lizhixing.cammerphone.media.StreamHub
import top.lizhixing.cammerphone.media.TrackType
import top.lizhixing.cammerphone.media.VideoCodecConfig
import top.lizhixing.cammerphone.stream.TargetState
import top.lizhixing.cammerphone.stream.TargetStatus
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * 最小 GB28181 UAC：REGISTER + 心跳 + 目录/设备信息 + INVITE/BYE + PS/RTP 推流。
 * 信令 UDP，媒体 UDP；参考 x-media 的 gb28181/device 与 psmux 实现。
 */
class Gb28181Client(
    private val config: GbConfig,
    private val hub: StreamHub,
    private val onStatus: (TargetStatus) -> Unit,
    private val onLog: (String) -> Unit,
    private val targetId: String = "gb28181",
    private val targetName: String = "GB28181",
) {
    private companion object {
        const val TAG = "Gb28181"
    }

    private val running = AtomicBoolean(false)
    private var socket: DatagramSocket? = null
    private var localIp: String = "0.0.0.0"
    private var localPort: Int = 0
    private var receiver: Thread? = null
    private var lifecycle: Thread? = null
    private var media: GbMediaSession? = null
    private val responses = LinkedBlockingQueue<SipMessage>()
    private var cseq = Random.nextInt(1, 10000)
    private var registered = false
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
        try {
            localIp = findLocalIp()
            val s = DatagramSocket(null)
            s.reuseAddress = true
            runCatching { s.bind(InetSocketAddress(5060)) }
                .onFailure {
                    runCatching { s.bind(InetSocketAddress(0)) }
                }
            socket = s
            localPort = s.localPort
            onLog("GB28181 启动：$localIp:$localPort → ${config.platformIp}:${config.platformPort}")
            receiver = Thread({ receiveLoop(s) }, "gb28181-sip-rx").apply { isDaemon = true; start() }
            lifecycle = Thread({ lifecycleLoop(s) }, "gb28181-life").apply { isDaemon = true; start() }
            report(TargetState.CONNECTING, "注册中")
        } catch (t: Throwable) {
            Log.e(TAG, "start failed", t)
            report(TargetState.ERROR, t.message ?: "启动失败")
            running.set(false)
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        media?.stop()
        media = null
        runCatching { socket?.close() }
        socket = null
        receiver = null
        lifecycle = null
        report(TargetState.STOPPED, "已停止")
    }

    private fun lifecycleLoop(s: DatagramSocket) {
        while (running.get()) {
            try {
                if (!registered) {
                    if (register(s)) {
                        registered = true
                        lastRegisterAt = System.currentTimeMillis()
                        lastKeepaliveAt = System.currentTimeMillis()
                        report(TargetState.STREAMING, "在线 ${config.deviceId}")
                    } else {
                        report(TargetState.RETRYING, "注册失败，5s 后重试")
                        Thread.sleep(5000)
                    }
                } else {
                    val now = System.currentTimeMillis()
                    if (now - lastKeepaliveAt >= config.heartbeatSec * 1000L) {
                        lastKeepaliveAt = now
                        sendKeepalive(s)
                    }
                    if (now - lastRegisterAt >= 3000_000L) {
                        registered = false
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

    private fun register(s: DatagramSocket): Boolean {
        val callId = "${Random.nextInt()}@$localIp"
        fun attempt(auth: String?): SipMessage? {
            cseq++
            val req = buildRequest(
                method = "REGISTER",
                requestUri = "sip:${config.platformId}@${config.sipDomain}",
                toUser = config.deviceId,
                callId = callId,
                cseq = cseq,
                body = "",
                contentType = null,
                auth = auth,
            )
            req.setHeader("Expires", "3600")
            send(s, req)
            return awaitResponse(callId, 5000)
        }
        val first = attempt(null) ?: return false
        if (first.status == 401 || first.status == 407) {
            val challengeHeader = first.header("WWW-Authenticate") ?: first.header("Proxy-Authenticate") ?: return false
            val challenge = DigestAuth.parseChallenge(challengeHeader)
            val nc = "00000001"
            val cnonce = SipMessage.randomHex(16)
            val auth = DigestAuth.buildAuthorization(
                username = config.deviceId,
                password = config.password,
                method = "REGISTER",
                uri = "sip:${config.platformId}@${config.sipDomain}",
                challenge = challenge,
                nc = nc,
                cnonce = cnonce,
            )
            val second = attempt(auth) ?: return false
            onLog("GB28181 REGISTER ${second.status}")
            return second.status in 200..299
        }
        onLog("GB28181 REGISTER ${first.status}")
        return first.status in 200..299
    }

    private fun awaitResponse(callId: String, timeoutMs: Long): SipMessage? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val msg = responses.poll(200, TimeUnit.MILLISECONDS) ?: continue
            msg.header("Via")?.let { via ->
                Regex("received=([^;\\s]+)").find(via)?.groupValues?.getOrNull(1)?.let { publicIp = it }
            }
            if (msg.status > 0 && msg.header("Call-ID") == callId) return msg
        }
        return null
    }

    private fun sendKeepalive(s: DatagramSocket) {
        cseq++
        sn++
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<Notify><CmdType>Keepalive</CmdType><SN>$sn</SN>" +
            "<DeviceID>${config.deviceId}</DeviceID><Status>OK</Status></Notify>"
        val req = buildRequest(
            "MESSAGE",
            "sip:${config.platformId}@${config.sipDomain}",
            config.platformId,
            "${Random.nextInt()}@$localIp",
            cseq,
            body,
            "Application/MANSCDP+xml",
            null,
        )
        send(s, req)
    }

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
        req.setHeader("Via", "SIP/2.0/UDP $localIp:$localPort;rport;branch=z9hG4bK${SipMessage.randomHex(12)}")
        req.setHeader("From", "<sip:${config.deviceId}@${config.sipDomain}>;tag=${SipMessage.randomHex(8)}")
        req.setHeader("To", "<sip:$toUser@${config.sipDomain}>")
        req.setHeader("Call-ID", callId)
        req.setHeader("CSeq", "$cseq $method")
        req.setHeader("Contact", "<sip:${config.deviceId}@$localIp:$localPort>")
        req.setHeader("Max-Forwards", "70")
        req.setHeader("User-Agent", "CammerPhone/0.1")
        if (contentType != null) req.setHeader("Content-Type", contentType)
        if (auth != null) req.setHeader("Authorization", auth)
        req.body = body
        return req
    }

    private fun receiveLoop(s: DatagramSocket) {
        val buf = ByteArray(65535)
        while (running.get()) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                s.receive(packet)
                val msg = SipMessage.parse(packet.data.copyOf(packet.length)) ?: continue
                if (msg.status > 0) {
                    responses.offer(msg)
                } else {
                    handleRequest(s, msg, packet.address, packet.port)
                }
            } catch (_: Throwable) {
                if (!running.get()) break
            }
        }
    }

    private fun handleRequest(s: DatagramSocket, msg: SipMessage, addr: InetAddress, port: Int) {
        when (msg.method) {
            "MESSAGE" -> {
                sendResponse(s, msg, 200, "", null)
                val cmd = Regex("<CmdType>(.*?)</CmdType>").find(msg.body)?.groupValues?.getOrNull(1) ?: return
                val querySn = Regex("<SN>(.*?)</SN>").find(msg.body)?.groupValues?.getOrNull(1) ?: "$sn"
                when (cmd) {
                    "Catalog" -> sendCatalog(s, querySn)
                    "DeviceInfo" -> sendDeviceInfo(s, querySn)
                    "DeviceStatus" -> sendDeviceStatus(s, querySn)
                    "ConfigDownload" -> sendBasicParam(s, querySn)
                    "DeviceControl" -> sendControlAck(s, querySn)
                    else -> onLog("GB28181 忽略 MESSAGE: $cmd")
                }
            }
            "INVITE" -> handleInvite(s, msg, addr, port)
            "ACK" -> Unit
            "BYE" -> {
                sendResponse(s, msg, 200, "", null)
                media?.stop()
                media = null
                report(TargetState.STREAMING, "在线，平台停止点播")
            }
            "OPTIONS" -> sendResponse(s, msg, 200, "", null)
            "SUBSCRIBE" -> {
                val r = msg.response(200)
                r.setHeader("Expires", "3600")
                send(s, r)
            }
            "CANCEL" -> sendResponse(s, msg, 200, "", null)
            else -> sendResponse(s, msg, 200, "", null)
        }
    }

    private fun handleInvite(s: DatagramSocket, msg: SipMessage, addr: InetAddress, port: Int) {
        val sdp = msg.body
        val mediaIp = Regex("c=IN IP4\\s+([^\\r\\n]+)").find(sdp)?.groupValues?.getOrNull(1)?.trim()
            ?: addr.hostAddress
        val mLine = Regex("m=video\\s+(\\d+)\\s+([^\\s]+)").find(sdp) ?: run {
            sendResponse(s, msg, 488, "", null)
            return
        }
        val mediaPort = mLine.groupValues[1].toIntOrNull() ?: 0
        val proto = mLine.groupValues[2]
        if (proto.contains("TCP", true)) {
            onLog("GB28181 平台要求 TCP 媒体，暂不支持")
            sendResponse(s, msg, 488, "", null)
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
        val answerSdp = buildSdp(session.localPort, ssrc)
        sendResponse(s, msg, 200, answerSdp, "application/sdp")
        session.start()
        report(TargetState.STREAMING, "平台点播 ${mediaIp}:$mediaPort")
        onLog("GB28181 点播：$mediaIp:$mediaPort ssrc=$ssrc")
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

    private fun sendResponse(s: DatagramSocket, req: SipMessage, code: Int, body: String, contentType: String?) {
        val r = req.response(code, bodyText = body, contentType = contentType)
        r.setHeader("Contact", "<sip:${config.deviceId}@$localIp:$localPort>")
        send(s, r)
    }

    private fun send(s: DatagramSocket, msg: SipMessage) {
        val data = msg.serialize()
        s.send(DatagramPacket(data, data.size, InetAddress.getByName(config.platformIp), config.platformPort))
    }

    private fun sendXml(body: String) {
        val s = socket ?: return
        cseq++
        val req = buildRequest(
            "MESSAGE",
            "sip:${config.platformId}@${config.sipDomain}",
            config.platformId,
            "${Random.nextInt()}@$localIp",
            cseq,
            body,
            "Application/MANSCDP+xml",
            null,
        )
        send(s, req)
    }

    private fun sendCatalog(s: DatagramSocket, querySn: String) {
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
        sendXml(body)
    }

    private fun sendDeviceInfo(s: DatagramSocket, querySn: String) {
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<Response><CmdType>DeviceInfo</CmdType><SN>$querySn</SN><DeviceID>${config.deviceId}</DeviceID>" +
            "<DeviceName>${config.deviceName}</DeviceName><Result>OK</Result>" +
            "<Manufacturer>${config.manufacturer}</Manufacturer><Model>${config.model}</Model>" +
            "<Firmware>${config.firmware}</Firmware><Channel>1</Channel></Response>"
        sendXml(body)
    }

    private fun sendDeviceStatus(s: DatagramSocket, querySn: String) {
        val now = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<Response><CmdType>DeviceStatus</CmdType><SN>$querySn</SN><DeviceID>${config.deviceId}</DeviceID>" +
            "<Result>OK</Result><Online>ONLINE</Online><Status>OK</Status><Encode>ON</Encode>" +
            "<Record>OFF</Record><DeviceTime>$now</DeviceTime></Response>"
        sendXml(body)
    }

    private fun sendBasicParam(s: DatagramSocket, querySn: String) {
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<Response><CmdType>ConfigDownload</CmdType><SN>$querySn</SN><DeviceID>${config.deviceId}</DeviceID>" +
            "<Result>OK</Result><BasicParam><Name>${config.deviceName}</Name><Expiration>3600</Expiration>" +
            "<HeartBeatInterval>${config.heartbeatSec}</HeartBeatInterval><HeartBeatCount>3</HeartBeatCount>" +
            "</BasicParam></Response>"
        sendXml(body)
    }

    private fun sendControlAck(s: DatagramSocket, querySn: String) {
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<Response><CmdType>DeviceControl</CmdType><SN>$querySn</SN><DeviceID>${config.deviceId}</DeviceID>" +
            "<Result>OK</Result></Response>"
        sendXml(body)
    }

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
