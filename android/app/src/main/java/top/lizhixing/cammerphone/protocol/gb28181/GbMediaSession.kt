package top.lizhixing.cammerphone.protocol.gb28181

import android.util.Log
import top.lizhixing.cammerphone.config.GbConfig
import top.lizhixing.cammerphone.media.EncodedFrame
import top.lizhixing.cammerphone.media.FrameSink
import top.lizhixing.cammerphone.media.NalUtil
import top.lizhixing.cammerphone.media.StreamHub
import top.lizhixing.cammerphone.media.TrackType
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/** 一路 GB28181 点播媒体会话：PS 封装 + RTP/UDP 发送。 */
class GbMediaSession(
    private val config: GbConfig,
    private val destIp: String,
    private val destPort: Int,
    ssrc: Int,
    private val hub: StreamHub,
    private val onLog: (String) -> Unit,
) : FrameSink {
    private companion object {
        const val TAG = "GbMedia"
    }

    val localPort: Int
    private val socket = DatagramSocket()
    private val muxer = PsMuxer()
    private val mtu = config.rtpMtu.coerceIn(400, 1400)
    private val running = AtomicBoolean(false)
    private val ssrcInt = if (ssrc == 0) Random.nextInt() else ssrc
    val ssrcOut: Int get() = ssrcInt
    private var seq = Random.nextInt(0x10000)
    private val audio = LinkedBlockingQueue<Pair<ByteArray, Long>>()
    private var lastVideoPts = 0L
    private var loggedPts = false
    private var gotKeyFrame = false
    private var sender: Thread? = null

    init {
        localPort = socket.localPort
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        hub.addSink(this)
        hub.requestKeyFrame()
        sender = Thread({ loop() }, "gb28181-media").apply { isDaemon = true; start() }
        onLog("GB28181 媒体发送 $destIp:$destPort (local $localPort)")
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        hub.removeSink(this)
        runCatching { socket.close() }
        sender?.interrupt()
        sender = null
    }

    override fun onFrame(frame: EncodedFrame) {
        if (!running.get()) return
        if (frame.track == TrackType.AUDIO) {
            val asc = hub.audioConfig ?: return
            val adts = adts(frame.data, asc.sampleRate, asc.channels)
            if (audio.size > 50) audio.poll()
            audio.offer(adts to (frame.ptsUs * 90 / 1000L))
        } else {
            // 有些 ROM 不给 BUFFER_FLAG_KEY_FRAME，直接看 NAL 里有没有 IDR(5)
            val isIdr = frame.isKeyFrame || NalUtil.splitAnnexB(frame.data).any {
                it.isNotEmpty() && (it[0].toInt() and 0x1F) == 5
            }
            // 点播开始时先丢弃非关键帧，等第一个 IDR 再起流，
            // 保证平台收到的第一帧带 SPS/PPS + system header/PSM。
            if (!gotKeyFrame) {
                if (!isIdr) return
                gotKeyFrame = true
            }
            frames.offer(if (isIdr) frame.copy(isKeyFrame = true) else frame)
            if (frames.size > 30) frames.poll()
        }
    }

    private val frames = LinkedBlockingQueue<EncodedFrame>()

    private fun loop() {
        while (running.get()) {
            val frame = try {
                frames.poll(200, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                null
            } ?: continue
            try {
                val v = hub.videoConfig
                var data = frame.data
                if (frame.isKeyFrame && v != null) data = ensureConfig(data, v.sps, v.pps)
                val ts = (frame.ptsUs * 90 / 1000L) and 0xFFFFFFFFL
                if (!loggedPts) {
                    loggedPts = true
                    Log.i(TAG, "first video ptsUs=${frame.ptsUs} rtpTs=$ts")
                }
                lastVideoPts = ts
                var ps = muxer.writeVideo(data, ts, frame.isKeyFrame)
                // 把当前攒下的音频 PES 追加到同一个 burst
                while (true) {
                    val a = audio.poll() ?: break
                    ps = muxer.appendAudioPes(ps, a.first, a.second and 0xFFFFFFFFL)
                }
                sendRtp(ps, ts)
            } catch (t: Throwable) {
                Log.w(TAG, "send video failed", t)
            }
        }
    }

    private fun ensureConfig(data: ByteArray, sps: ByteArray, pps: ByteArray): ByteArray {
        val nals = NalUtil.splitAnnexB(data)
        val types = nals.map { it.firstOrNull()?.toInt()?.and(0x1F) ?: -1 }.toSet()
        if (types.contains(7) && types.contains(8)) return data
        val out = java.io.ByteArrayOutputStream()
        if (!types.contains(7)) {
            out.write(byteArrayOf(0, 0, 0, 1)); out.write(sps)
        }
        if (!types.contains(8)) {
            out.write(byteArrayOf(0, 0, 0, 1)); out.write(pps)
        }
        out.write(data)
        return out.toByteArray()
    }

    private fun sendRtp(ps: ByteArray, ts: Long) {
        var off = 0
        while (off < ps.size) {
            val end = minOf(off + mtu, ps.size)
            val marker = end == ps.size
            val pkt = ByteArray(12 + end - off)
            pkt[0] = 0x80.toByte()
            pkt[1] = (0x60 or if (marker) 0x80 else 0).toByte()
            pkt[2] = ((seq shr 8) and 0xFF).toByte()
            pkt[3] = (seq and 0xFF).toByte()
            pkt[4] = ((ts shr 24) and 0xFF).toByte()
            pkt[5] = ((ts shr 16) and 0xFF).toByte()
            pkt[6] = ((ts shr 8) and 0xFF).toByte()
            pkt[7] = (ts and 0xFF).toByte()
            pkt[8] = ((ssrcInt shr 24) and 0xFF).toByte()
            pkt[9] = ((ssrcInt shr 16) and 0xFF).toByte()
            pkt[10] = ((ssrcInt shr 8) and 0xFF).toByte()
            pkt[11] = (ssrcInt and 0xFF).toByte()
            System.arraycopy(ps, off, pkt, 12, end - off)
            socket.send(DatagramPacket(pkt, pkt.size, InetAddress.getByName(destIp), destPort))
            seq = (seq + 1) and 0xFFFF
            off = end
        }
    }

    private fun adts(aac: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val freqIndex = when (sampleRate) {
            96000 -> 0; 88200 -> 1; 64000 -> 2; 48000 -> 3
            44100 -> 4; 32000 -> 5; 24000 -> 6; 22050 -> 7
            16000 -> 8; 12000 -> 9; 11025 -> 10; 8000 -> 11
            else -> 8
        }
        val len = aac.size + 7
        val ch = channels.coerceIn(1, 7)
        return byteArrayOf(
            0xFF.toByte(), 0xF1.toByte(),
            ((1 shl 6) or (freqIndex shl 2) or (ch shr 2)).toByte(),
            (((ch and 3) shl 6) or (len shr 11)).toByte(),
            ((len shr 3) and 0xFF).toByte(),
            (((len and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte(),
        ) + aac
    }
}
