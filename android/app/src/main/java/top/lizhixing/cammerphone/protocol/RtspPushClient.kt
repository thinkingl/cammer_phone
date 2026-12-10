package top.lizhixing.cammerphone.protocol

import android.util.Log
import top.lizhixing.cammerphone.config.PushTarget
import top.lizhixing.cammerphone.media.AudioCodecConfig
import top.lizhixing.cammerphone.media.EncodedFrame
import top.lizhixing.cammerphone.media.FrameSink
import top.lizhixing.cammerphone.media.NalUtil
import top.lizhixing.cammerphone.media.StreamHub
import top.lizhixing.cammerphone.media.TrackType
import top.lizhixing.cammerphone.media.VideoCodecConfig
import top.lizhixing.cammerphone.stream.TargetState
import top.lizhixing.cammerphone.stream.TargetStatus
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RtspPushClient(
    private val target: PushTarget,
    private val hub: StreamHub,
    private val onStatus: (TargetStatus) -> Unit,
    private val onLog: (String) -> Unit,
) : FrameSink {
    private companion object {
        const val TAG = "RtspPushClient"
    }

    private val queue = ArrayBlockingQueue<EncodedFrame>(240)
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    @Volatile
    private var conn: RtspConnection? = null

    @Volatile
    private var session = ""

    private var baseUrl = ""
    private var bytesSent = 0L
    private var lastStatsAt = 0L
    private var lastStatsBytes = 0L
    private var currentBitrate = 0

    fun start() {
        if (!running.compareAndSet(false, true)) return
        report(TargetState.IDLE, "等待编码器")
        thread = Thread({ runLoop() }, "rtsp-push-${target.name}").apply { start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        queue.clear()
        runCatching { conn?.close() }
        runCatching { thread?.join(3000) }
        thread = null
        report(TargetState.STOPPED, "已停止")
    }

    override fun onFrame(frame: EncodedFrame) {
        if (!running.get()) return
        if (!queue.offer(frame)) {
            // 慢客户端：丢最旧的一帧，避免阻塞编码线程
            queue.poll()
            queue.offer(frame)
        }
    }

    private fun runLoop() {
        var backoff = 1000L
        while (running.get()) {
            try {
                val video = waitForVideoConfig() ?: break
                val audio = hub.audioConfig
                publishOnce(video, audio)
                backoff = 1000L
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.w(TAG, "${target.name} publish failed", t)
                    report(TargetState.RETRYING, t.message ?: t.javaClass.simpleName)
                    onLog("${target.name}: ${t.message ?: "连接失败"}，${backoff}ms 后重试")
                }
            } finally {
                hub.removeSink(this)
                runCatching { conn?.close() }
                conn = null
                session = ""
                queue.clear()
            }
            if (!running.get()) break
            try {
                Thread.sleep(backoff)
            } catch (_: InterruptedException) {
                break
            }
            backoff = (backoff * 2).coerceAtMost(5000L)
        }
        report(TargetState.STOPPED, "已停止")
    }

    private fun waitForVideoConfig(): VideoCodecConfig? {
        val deadline = System.currentTimeMillis() + 30_000
        while (running.get() && System.currentTimeMillis() < deadline) {
            hub.videoConfig?.let { return it }
            Thread.sleep(100)
        }
        if (running.get()) report(TargetState.ERROR, "等待编码器配置超时")
        return null
    }

    private fun publishOnce(video: VideoCodecConfig, audio: AudioCodecConfig?) {
        val uri = URI(target.url)
        require(uri.scheme.equals("rtsp", true)) { "URL 必须是 rtsp://" }
        val host = uri.host ?: throw IllegalArgumentException("URL 缺少主机")
        val port = if (uri.port > 0) uri.port else 554
        val rawPath = uri.rawPath?.takeIf { it.isNotBlank() } ?: "/live/cam"
        baseUrl = "rtsp://$host:$port${if (rawPath.startsWith("/")) rawPath else "/$rawPath"}"
        val setupBase = baseUrl.trimEnd('/')

        report(TargetState.CONNECTING, "连接 $host:$port")
        val socket = Socket()
        socket.connect(InetSocketAddress(host, port), 5000)
        socket.tcpNoDelay = true
        val c = RtspConnection(socket)
        conn = c

        val opt = c.request("OPTIONS", baseUrl)
        check(opt.status == 200) { "OPTIONS ${opt.status}" }

        val sdp = SdpBuilder.build(video, audio)
        val announce = c.request(
            "ANNOUNCE",
            baseUrl,
            mapOf("Content-Type" to "application/sdp"),
            sdp.toByteArray(Charsets.UTF_8),
        )
        check(announce.status == 200) { "ANNOUNCE ${announce.status} ${announce.body.toString(Charsets.UTF_8)}" }

        val videoSetup = setupTrack(c, "$setupBase/trackID=0", "0-1", "")
        check(videoSetup.status == 200) { "SETUP video ${videoSetup.status}" }
        session = videoSetup.header("session")?.substringBefore(";")?.trim() ?: ""
        if (audio != null) {
            val audioSetup = setupTrack(c, "$setupBase/trackID=1", "2-3", session)
            if (audioSetup.status != 200) {
                onLog("${target.name}: 音频 SETUP 失败 ${audioSetup.status}，仅推视频")
            } else if (session.isBlank()) {
                session = audioSetup.header("session")?.substringBefore(";")?.trim() ?: ""
            }
        }

        val recordHeaders = mutableMapOf("Range" to "npt=0.000-")
        if (session.isNotBlank()) recordHeaders["Session"] = session
        val record = c.request("RECORD", baseUrl, recordHeaders)
        check(record.status == 200) { "RECORD ${record.status}" }
        if (session.isBlank()) session = record.header("session")?.substringBefore(";")?.trim() ?: ""

        Thread { c.readLoop() }.apply {
            name = "rtsp-reader-${target.name}"
            isDaemon = true
            start()
        }

        hub.addSink(this)
        hub.requestKeyFrame()
        Log.i(TAG, "${target.name} publishing to $baseUrl")
        onLog("${target.name}: 已连接 $baseUrl")
        report(TargetState.STREAMING, baseUrl)
        streamLoop(c, video, audio)
    }

    private fun setupTrack(
        c: RtspConnection,
        url: String,
        channels: String,
        session: String,
    ): RtspConnection.Response {
        val headers = mutableMapOf(
            "Transport" to "RTP/AVP/TCP;unicast;interleaved=$channels;mode=record",
        )
        if (session.isNotBlank()) headers["Session"] = session
        return c.request("SETUP", url, headers)
    }

    private fun streamLoop(c: RtspConnection, video: VideoCodecConfig, audio: AudioCodecConfig?) {
        val videoPacketizer = RtpPacketizer(96, 90000)
        val audioPacketizer = audio?.let { RtpPacketizer(97, it.sampleRate) }
        var lastSrAt = 0L
        bytesSent = 0
        lastStatsAt = System.currentTimeMillis()
        lastStatsBytes = 0

        while (running.get() && !c.closed) {
            val frame = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
            when (frame.track) {
                TrackType.VIDEO -> {
                    val ts = videoPacketizer.timestampFromPts(frame.ptsUs)
                    videoPacketizer.setTimestamp(ts)
                    val nals = NalUtil.splitAnnexB(frame.data)
                    if (nals.isEmpty()) continue
                    for (i in nals.indices) {
                        val packets = videoPacketizer.packetizeH264(nals[i], ts, i == nals.lastIndex)
                        for (p in packets) {
                            c.sendInterleaved(0, p)
                            bytesSent += p.size
                        }
                    }
                }
                TrackType.AUDIO -> {
                    val ap = audioPacketizer ?: continue
                    val ts = ap.timestampFromPts(frame.ptsUs)
                    val p = ap.packetizeAac(frame.data, ts)
                    c.sendInterleaved(2, p)
                    bytesSent += p.size
                }
            }
            c.flush()

            val now = System.currentTimeMillis()
            if (now - lastSrAt >= 5000) {
                lastSrAt = now
                runCatching {
                    c.sendInterleaved(1, buildSr(videoPacketizer, video))
                    if (audio != null) c.sendInterleaved(3, buildSr(audioPacketizer!!, audio))
                    c.flush()
                }
            }
            if (now - lastStatsAt >= 1000) {
                val deltaBytes = bytesSent - lastStatsBytes
                currentBitrate = ((deltaBytes * 8) / 1000).toInt()
                lastStatsBytes = bytesSent
                lastStatsAt = now
                report(TargetState.STREAMING, baseUrl, bytesSent, currentBitrate)
            }
        }
        if (!running.get()) {
            runCatching {
                if (session.isNotBlank()) c.request("TEARDOWN", baseUrl, mapOf("Session" to session))
            }
        }
        if (c.closed && running.get()) error("服务端关闭连接")
    }

    private fun buildSr(packetizer: RtpPacketizer, config: Any): ByteArray {
        val now = System.currentTimeMillis()
        val ntpSec = now / 1000 + 2_208_988_800L
        val ntpFrac = ((now % 1000) * 4_294_967_296L / 1000L) and 0xFFFFFFFFL
        val pkt = ByteArray(28)
        pkt[0] = 0x80.toByte()
        pkt[1] = 200.toByte()
        pkt[2] = 0
        pkt[3] = 6
        putInt(pkt, 4, packetizer.ssrc)
        putInt(pkt, 8, ntpSec.toInt())
        putInt(pkt, 12, ntpFrac.toInt())
        putInt(pkt, 16, packetizer.lastTimestamp.toInt())
        putInt(pkt, 20, packetizer.packetCount.toInt())
        putInt(pkt, 24, packetizer.octetCount.toInt())
        return pkt
    }

    private fun putInt(b: ByteArray, off: Int, v: Int) {
        b[off] = ((v ushr 24) and 0xFF).toByte()
        b[off + 1] = ((v ushr 16) and 0xFF).toByte()
        b[off + 2] = ((v ushr 8) and 0xFF).toByte()
        b[off + 3] = (v and 0xFF).toByte()
    }

    private var lastReport = TargetStatus(
        id = target.id,
        name = target.name,
        url = target.url,
    )

    private fun report(
        state: TargetState,
        detail: String,
        bytes: Long = lastReport.bytesSent,
        kbps: Int = lastReport.bitrateKbps,
    ) {
        lastReport = TargetStatus(
            id = target.id,
            name = target.name,
            url = target.url,
            state = state,
            detail = detail,
            bytesSent = bytes,
            bitrateKbps = kbps,
        )
        onStatus(lastReport)
    }
}
