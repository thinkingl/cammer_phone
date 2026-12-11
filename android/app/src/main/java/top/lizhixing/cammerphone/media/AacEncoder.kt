package top.lizhixing.cammerphone.media

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

class AacEncoder(
    private val sampleRate: Int,
    private val channels: Int,
    private val bitrateKbps: Int,
    private val onConfig: (AudioCodecConfig) -> Unit,
    private val onFrame: (EncodedFrame) -> Unit,
    private val onError: (String) -> Unit,
    private val onPcm: ((ByteArray, Int) -> Unit)? = null,
) {
    private companion object {
        const val TAG = "AacEncoder"
    }

    private var codec: MediaCodec? = null
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private val running = AtomicBoolean(false)
    private var configSent = false
    private var totalSamples = 0L

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        return try {
            codec = createCodec().also { it.start() }
            record = createRecord().also { it.startRecording() }
            thread = Thread({ loop() }, "aac-encoder").apply { start() }
            Log.i(TAG, "started ${sampleRate}Hz ch=$channels ${bitrateKbps}kbps")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "start failed", t)
            onError("音频初始化失败: ${t.message}")
            stop()
            false
        }
    }

    private fun createCodec(): MediaCodec {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    }

    @SuppressLint("MissingPermission")
    private fun createRecord(): AudioRecord {
        val channelMask = if (channels >= 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val min = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        check(min > 0) { "getMinBufferSize returned $min" }
        val bufferBytes = maxOf(min * 2, sampleRate / 5 * channels * 2)
        var rec: AudioRecord? = null
        for (source in intArrayOf(MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.MIC)) {
            try {
                val r = AudioRecord(source, sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT, bufferBytes)
                if (r.state == AudioRecord.STATE_INITIALIZED) {
                    rec = r
                    break
                }
                r.release()
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord source=$source failed: ${t.message}")
            }
        }
        return checkNotNull(rec) { "AudioRecord init failed" }
    }

    private fun loop() {
        val c = codec ?: return
        val r = record ?: return
        val bytesPerSample = 2 * channels
        val chunk = maxOf(sampleRate / 100 * bytesPerSample, 320)
        val pcm = ByteArray(chunk)
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            try {
                val n = r.read(pcm, 0, pcm.size)
                if (n <= 0) continue
                onPcm?.invoke(pcm, n)
                val inIdx = c.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = c.getInputBuffer(inIdx)
                    if (buf != null) {
                        buf.clear()
                        buf.put(pcm, 0, n)
                        val ptsUs = totalSamples * 1_000_000L / sampleRate
                        c.queueInputBuffer(inIdx, 0, n, ptsUs, 0)
                        totalSamples += n / bytesPerSample
                    } else {
                        c.queueInputBuffer(inIdx, 0, 0, 0, 0)
                    }
                }
                drain(c, info)
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.e(TAG, "audio loop failed", t)
                    onError("音频采集失败: ${t.message}")
                }
                break
            }
        }
    }

    private fun drain(c: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val idx = c.dequeueOutputBuffer(info, 0)
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = c.outputFormat
                    val csd = fmt.getByteBuffer("csd-0")?.let { b ->
                        ByteArray(b.remaining()).also { b.get(it) }
                    }
                    emitConfig(csd)
                }
                idx >= 0 -> {
                    val buf = c.getOutputBuffer(idx)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val data = ByteArray(info.size)
                        buf.get(data)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            emitConfig(data)
                        } else {
                            onFrame(
                                EncodedFrame(
                                    track = TrackType.AUDIO,
                                    data = data,
                                    ptsUs = info.presentationTimeUs,
                                    isKeyFrame = true,
                                )
                            )
                        }
                    }
                    c.releaseOutputBuffer(idx, false)
                }
                else -> return
            }
        }
    }

    private fun emitConfig(csd: ByteArray?) {
        if (configSent || csd == null || csd.isEmpty()) return
        configSent = true
        onConfig(AudioCodecConfig(csd, sampleRate, channels))
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { thread?.join(800) }
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        thread = null
    }
}
