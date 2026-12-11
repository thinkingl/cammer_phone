package top.lizhixing.cammerphone.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * GB28181 语音对讲媒体会话：
 * - 接收平台下发的 G.711 RTP，解码后用 AudioTrack 播放；
 * - 需要上行时，从 [StreamHub] 的 PCM 采样源取麦克风数据，重采样到 8 kHz，
 *   G.711 编码后按 20 ms 一包发回平台。
 *
 * 只负责媒体；INVITE/BYE 由 Gb28181Client 处理。
 */
class GbTalkbackSession(
    private val context: Context,
    private val law: G711Law,
    private val destIp: String,
    private val destPort: Int,
    ssrc: Int,
    private val sendAudio: Boolean,
    private val receiveAudio: Boolean,
    private val hub: StreamHub,
    private val sourceSampleRate: Int,
    private val sourceChannels: Int,
    private val onLog: (String) -> Unit,
) {
    private companion object {
        const val TAG = "GbTalkback"
        const val FRAME_BYTES = 320   // 160 samples × 2 bytes, 20 ms @ 8 kHz
    }

    private val socket = DatagramSocket()
    val localPort: Int = socket.localPort

    private val running = AtomicBoolean(false)
    private val ssrcInt = if (ssrc == 0) Random.nextInt() else ssrc
    val ssrc: Int get() = ssrcInt
    private var seq = Random.nextInt(0x10000)
    private var timestamp = Random.nextInt()
    private var player: AudioTrack? = null
    private var audioManager: AudioManager? = null
    private var oldMode = AudioManager.MODE_NORMAL
    private var oldSpeaker = false
    private var receiveThread: Thread? = null
    private var sendThread: Thread? = null
    private val pcmQueue = LinkedBlockingQueue<ByteArray>(30)
    private var receivedPackets = 0L
    private var sentPackets = 0L

    private val pcmSink: (ByteArray, Int) -> Unit = { data, len ->
        if (running.get() && sendAudio) {
            val pcm8 = PcmResampler.to8kMono(data, len, sourceSampleRate, sourceChannels)
            if (pcm8.isNotEmpty()) {
                if (pcmQueue.size >= 30) pcmQueue.poll()
                pcmQueue.offer(pcm8)
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        if (receiveAudio) startPlayer()
        if (sendAudio) {
            hub.addPcmSink(pcmSink)
            startSender()
        }
        // 先向平台媒体地址发一个空 RTP，建立 NAT 映射，再等平台下发音频
        if (receiveAudio) punch(destIp, destPort)
        startReceiver()
        onLog(
            "GB28181 对讲开始：${law.sdpName} " +
                (if (receiveAudio) "播放" else "") +
                (if (sendAudio) " + 麦克风上行" else "")
        )
    }

    /** 向平台媒体地址发一个空 RTP，用于打通 NAT；地址未知时忽略。 */
    fun punch(ip: String, port: Int) {
        if (ip.isBlank() || port <= 0) return
        val pkt = ByteArray(12)
        pkt[0] = 0x80.toByte()
        pkt[1] = law.payloadType.toByte()
        pkt[2] = ((seq shr 8) and 0xFF).toByte()
        pkt[3] = (seq and 0xFF).toByte()
        pkt[8] = ((ssrcInt shr 24) and 0xFF).toByte()
        pkt[9] = ((ssrcInt shr 16) and 0xFF).toByte()
        pkt[10] = ((ssrcInt shr 8) and 0xFF).toByte()
        pkt[11] = (ssrcInt and 0xFF).toByte()
        runCatching {
            socket.send(DatagramPacket(pkt, pkt.size, InetAddress.getByName(ip), port))
            seq = (seq + 1) and 0xFFFF
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        hub.removePcmSink(pcmSink)
        pcmQueue.clear()
        runCatching { socket.close() }
        receiveThread?.interrupt()
        sendThread?.interrupt()
        receiveThread = null
        sendThread = null
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        restoreAudioRoute()
        onLog("GB28181 对讲结束（收 ${receivedPackets} 包 / 发 ${sentPackets} 包）")
    }

    private fun startPlayer() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager = am
            oldMode = am.mode
            oldSpeaker = am.isSpeakerphoneOn
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isSpeakerphoneOn = true

            val min = AudioTrack.getMinBufferSize(
                8000,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(8000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(min, 16000))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.play()
            player = track
        } catch (t: Throwable) {
            Log.w(TAG, "audio player failed", t)
            onLog("对讲播放初始化失败: ${t.message}")
        }
    }

    private fun startReceiver() {
        if (!receiveAudio || player == null) return
        receiveThread = Thread({
            val buf = ByteArray(2048)
            val track = player ?: return@Thread
            while (running.get()) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val n = packet.length
                    if (n < 12) continue
                    var header = 12 + (buf[0].toInt() and 0x0F) * 4
                    if (buf[0].toInt() and 0x10 != 0) {
                        if (n < header + 4) continue
                        val ext = ((buf[header + 2].toInt() and 0xFF) shl 8) or
                            (buf[header + 3].toInt() and 0xFF)
                        header += 4 + ext * 4
                    }
                    if (n <= header) continue
                    val payload = buf.copyOfRange(header, n)
                    val pcm = G711.decode(payload, law)
                    if (pcm.isNotEmpty()) track.write(pcm, 0, pcm.size)
                    receivedPackets++
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }, "gb-talk-recv").apply { isDaemon = true; start() }
    }

    private fun startSender() {
        sendThread = Thread({
            var pending = ByteArray(0)
            while (running.get()) {
                try {
                    val chunk = pcmQueue.poll(60, TimeUnit.MILLISECONDS) ?: continue
                    pending += chunk
                    while (pending.size >= FRAME_BYTES) {
                        val frame = pending.copyOfRange(0, FRAME_BYTES)
                        pending = pending.copyOfRange(FRAME_BYTES, pending.size)
                        sendFrame(frame)
                        Thread.sleep(20)
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }, "gb-talk-send").apply { isDaemon = true; start() }
    }

    private fun sendFrame(pcm16: ByteArray) {
        if (destIp.isBlank() || destPort <= 0) return
        val samples = ShortArray(pcm16.size / 2)
        for (i in samples.indices) {
            val lo = pcm16[i * 2].toInt() and 0xFF
            val hi = pcm16[i * 2 + 1].toInt()
            samples[i] = ((hi shl 8) or lo).toShort()
        }
        val payload = G711.encode(samples, law)
        val pkt = ByteArray(12 + payload.size)
        pkt[0] = 0x80.toByte()
        pkt[1] = law.payloadType.toByte()
        pkt[2] = ((seq shr 8) and 0xFF).toByte()
        pkt[3] = (seq and 0xFF).toByte()
        pkt[4] = ((timestamp shr 24) and 0xFF).toByte()
        pkt[5] = ((timestamp shr 16) and 0xFF).toByte()
        pkt[6] = ((timestamp shr 8) and 0xFF).toByte()
        pkt[7] = (timestamp and 0xFF).toByte()
        pkt[8] = ((ssrcInt shr 24) and 0xFF).toByte()
        pkt[9] = ((ssrcInt shr 16) and 0xFF).toByte()
        pkt[10] = ((ssrcInt shr 8) and 0xFF).toByte()
        pkt[11] = (ssrcInt and 0xFF).toByte()
        System.arraycopy(payload, 0, pkt, 12, payload.size)
        runCatching {
            socket.send(
                DatagramPacket(
                    pkt,
                    pkt.size,
                    InetAddress.getByName(destIp),
                    destPort,
                )
            )
            sentPackets++
        }
        seq = (seq + 1) and 0xFFFF
        timestamp += samples.size
    }

    private fun restoreAudioRoute() {
        val am = audioManager ?: return
        runCatching {
            am.mode = oldMode
            am.isSpeakerphoneOn = oldSpeaker
        }
        audioManager = null
    }
}
