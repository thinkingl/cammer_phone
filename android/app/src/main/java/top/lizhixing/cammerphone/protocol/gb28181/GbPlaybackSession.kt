package top.lizhixing.cammerphone.protocol.gb28181

import android.util.Log
import top.lizhixing.cammerphone.config.GbConfig
import top.lizhixing.cammerphone.media.TrackType
import top.lizhixing.cammerphone.recording.RecordedFrame
import top.lizhixing.cammerphone.recording.RecordingAbortedException
import top.lizhixing.cammerphone.recording.RecordingManager
import top.lizhixing.cammerphone.recording.RecordingSequenceReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.random.Random

/**
 * 一个 GB28181 历史回放会话：读取本地录像，按 PTS 节奏封装 PS/RTP 发往平台。
 * 支持暂停/继续/Seek/0.5-4x 倍速；Bwd 等不支持的命令由调用方拒绝。
 */
class GbPlaybackSession(
    private val config: GbConfig,
    private val destIp: String,
    private val destPort: Int,
    ssrc: Int,
    recording: RecordingManager,
    private val startWallMs: Long,
    private val endWallMs: Long,
    private val onLog: (String) -> Unit,
    private val onFinished: (String?) -> Unit,
) {
    private val socket = DatagramSocket()
    val localPort: Int = socket.localPort
    private val destAddress: InetAddress = InetAddress.getByName(destIp)
    private val mtu = config.rtpMtu.coerceIn(400, 1400)
    private val ssrcInt = if (ssrc == 0) Random.nextInt() else ssrc
    val ssrcOut: Int get() = ssrcInt
    private val reader: RecordingSequenceReader = recording.openReader(startWallMs, endWallMs)
        ?: throw IllegalStateException("没有可回放的录像")
    private val running = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)
    private val muxer = PsMuxer()
    private val lock = Object()
    private var thread: Thread? = null
    private var seq = Random.nextInt(0x10000)
    private var paused = false
    private var stopped = false
    private var speed = 1.0
    private var pendingSeekMs: Long? = null
    private var pendingSpeed: Double? = null
    private var generation = 0
    private var baseWallNs = 0L
    private var basePtsUs = 0L
    private var lastPtsUs = 0L
    private var loggedNoAudio = false
    private var frameCount = 0

    val isRunning: Boolean get() = running.get() && !finished.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val audio = reader.currentAudioConfig()
        Log.i(
            "GbPlayback",
            "start ${startWallMs}~${endWallMs} audio=${audio?.sampleRate ?: "none"} " +
                "ch=${audio?.channels ?: 0}",
        )
        onLog(
            "GB28181 回放开始：${startWallMs}~${endWallMs} → $destIp:$destPort " +
                "audio=${audio?.let { "${it.sampleRate}Hz/${it.channels}ch" } ?: "无"}"
        )
        thread = Thread(::loop, "gb-playback").apply { isDaemon = true; start() }
    }

    fun stop() {
        requestStop()
        runCatching { thread?.join(1500) }
        thread = null
    }

    /** 返回是否接受该 VCR 指令；不支持/冲突返回 false。 */
    fun vcr(command: String, seekTimeMs: Long?, scale: Double?): Boolean = synchronized(lock) {
        if (stopped || !running.get()) return false
        when (command.lowercase(Locale.US)) {
            "play" -> applyPlayLocked(scale, seekTimeMs)
            "pause" -> applyPauseLocked()
            "resume" -> applyPlayLocked(null, null)
            "stop" -> {
                stopped = true
                requestStopLocked()
                true
            }
            "seek" -> {
                val target = seekTimeMs ?: return false
                if (target < startWallMs || target > endWallMs) return false
                pendingSeekMs = target
                lock.notifyAll()
                true
            }
            "scale" -> {
                val s = scale ?: return false
                if (!validSpeed(s)) return false
                if (s != speed) pendingSpeed = s
                lock.notifyAll()
                true
            }
            "fast" -> {
                val s = scale?.takeIf { validSpeed(it) } ?: 2.0
                if (s != speed) pendingSpeed = s
                lock.notifyAll()
                true
            }
            "bwd" -> false
            else -> false
        }
    }

    /** MANSRTSP PLAY：可选 Scale 和 Range 起点（相对本回放起点秒数）。 */
    fun playControl(scale: Double?, rangeStartSec: Double?): Boolean = synchronized(lock) {
        if (stopped || !running.get()) return false
        val seekTarget = rangeStartSec?.let {
            if (it.isNaN() || it.isInfinite() || it < 0.0) return false
            startWallMs + (it * 1000.0).toLong()
        }
        applyPlayLocked(scale, seekTarget)
    }

    /** MANSRTSP PAUSE。 */
    fun pauseControl(): Boolean = synchronized(lock) {
        if (stopped || !running.get()) return false
        applyPauseLocked()
    }

    private fun validSpeed(s: Double): Boolean = s >= 0.25 && s <= 4.0

    private fun applyPauseLocked(): Boolean {
        paused = true
        lock.notifyAll()
        return true
    }

    private fun applyPlayLocked(scale: Double?, seekTimeMs: Long?): Boolean {
        if (scale != null && !validSpeed(scale)) return false
        if (seekTimeMs != null && (seekTimeMs < startWallMs || seekTimeMs > endWallMs)) {
            return false
        }
        val wasPaused = paused
        if (seekTimeMs != null) pendingSeekMs = seekTimeMs
        val speedChanged = scale != null && scale != speed
        if (speedChanged) pendingSpeed = scale
        paused = false
        // 恢复/变速/跳转后重新锚定当前发送进度，避免暂停后突发补帧或倍速计算使用旧基准。
        if (wasPaused || seekTimeMs != null || speedChanged) {
            baseWallNs = System.nanoTime()
            basePtsUs = lastPtsUs
        }
        lock.notifyAll()
        return true
    }

    private fun requestStop() {
        synchronized(lock) { requestStopLocked() }
    }

    private fun requestStopLocked() {
        running.set(false)
        lock.notifyAll()
        runCatching { socket.close() }
        runCatching { reader.close() }
    }

    private fun loop() {
        var error: String? = null
        try {
            var first = true
            while (running.get()) {
                var seek: Long? = null
                var newSpeed: Double? = null
                synchronized(lock) {
                    while (running.get() && paused && pendingSeekMs == null && pendingSpeed == null) {
                        lock.wait(200)
                    }
                    if (!running.get()) break
                    seek = pendingSeekMs
                    pendingSeekMs = null
                    newSpeed = pendingSpeed
                    pendingSpeed = null
                    if (newSpeed != null) {
                        speed = newSpeed
                        baseWallNs = System.nanoTime()
                        basePtsUs = lastPtsUs
                        onLog("GB28181 回放倍速 ${speed}x")
                    }
                }
                if (seek != null) {
                    if (!reader.seekTo(seek)) {
                        error = "Seek 失败"
                        break
                    }
                    synchronized(lock) { generation++ }
                    first = true
                    lastPtsUs = 0L
                    onLog("GB28181 回放 Seek ${seek}")
                    continue
                }

                val frame = try {
                    reader.readNext()
                } catch (_: RecordingAbortedException) {
                    error = "录像片段已被覆盖"
                    break
                } catch (t: Throwable) {
                    if (running.get()) error = "读取录像失败: ${t.message}"
                    break
                } ?: break

                if (first) {
                    baseWallNs = System.nanoTime()
                    basePtsUs = frame.ptsUs
                    first = false
                }
                frameCount++
                if (frameCount <= 10 || frameCount % 50 == 0) {
                    Log.i(
                        "GbPlayback",
                        "frame=$frameCount kind=${frame.track} pts=${frame.ptsUs} " +
                            "wall=${frame.wallMs} key=${frame.isKeyFrame}",
                    )
                }
                val gen = synchronized(lock) { generation }
                if (!waitUntil(frame.ptsUs, gen)) continue
                if (!running.get()) break
                lastPtsUs = frame.ptsUs
                sendFrame(frame)
            }
        } catch (t: Throwable) {
            if (running.get()) error = "回放失败: ${t.message ?: t.javaClass.simpleName}"
        } finally {
            finish(error)
        }
    }

    private fun waitUntil(ptsUs: Long, gen: Int): Boolean {
        while (running.get()) {
            synchronized(lock) {
                if (paused || pendingSeekMs != null || pendingSpeed != null || generation != gen) return false
                // ptsUs 是微秒，转纳秒应乘 1000；之前误乘 1e9，导致第二帧后等待约 23 天
                val due = baseWallNs + ((ptsUs - basePtsUs) * 1_000L / speed).toLong()
                val waitNs = due - System.nanoTime()
                if (waitNs <= 0L) return true
                lock.wait((waitNs / 1_000_000L).coerceIn(1L, 200L))
            }
        }
        return false
    }

    private fun sendFrame(frame: RecordedFrame) {
        val ts = ((frame.ptsUs * 90) / 1000L) and 0xFFFFFFFFL
        when (frame.track) {
            TrackType.VIDEO -> {
                val ps = muxer.writeVideo(frame.data, ts, frame.isKeyFrame)
                sendRtp(ps, ts)
            }
            TrackType.AUDIO -> {
                val audio = reader.currentAudioConfig()
                if (audio == null) {
                    if (!loggedNoAudio) {
                        loggedNoAudio = true
                        Log.w("GbPlayback", "audio frame but no config")
                    }
                    return
                }
                val adts = AdtsUtil.wrap(frame.data, audio.sampleRate, audio.channels)
                sendRtp(muxer.writeAudio(adts, ts), ts)
            }
        }
    }

    private fun sendRtp(ps: ByteArray, ts: Long) {
        var off = 0
        while (off < ps.size) {
            val end = min(off + mtu, ps.size)
            val marker = end == ps.size
            val packet = ByteArray(12 + end - off)
            packet[0] = 0x80.toByte()
            packet[1] = (0x60 or if (marker) 0x80 else 0).toByte()
            packet[2] = ((seq shr 8) and 0xFF).toByte()
            packet[3] = (seq and 0xFF).toByte()
            packet[4] = ((ts shr 24) and 0xFF).toByte()
            packet[5] = ((ts shr 16) and 0xFF).toByte()
            packet[6] = ((ts shr 8) and 0xFF).toByte()
            packet[7] = (ts and 0xFF).toByte()
            packet[8] = ((ssrcInt shr 24) and 0xFF).toByte()
            packet[9] = ((ssrcInt shr 16) and 0xFF).toByte()
            packet[10] = ((ssrcInt shr 8) and 0xFF).toByte()
            packet[11] = (ssrcInt and 0xFF).toByte()
            System.arraycopy(ps, off, packet, 12, end - off)
            socket.send(DatagramPacket(packet, packet.size, destAddress, destPort))
            seq = (seq + 1) and 0xFFFF
            off = end
        }
    }

    private fun finish(error: String?) {
        if (!finished.compareAndSet(false, true)) return
        Log.i("GbPlayback", "finish error=$error")
        running.set(false)
        runCatching { socket.close() }
        runCatching { reader.close() }
        onLog(if (error == null) "GB28181 回放结束" else "GB28181 回放停止：$error")
        onFinished(error)
    }
}
