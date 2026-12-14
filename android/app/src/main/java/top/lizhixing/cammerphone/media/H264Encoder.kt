package top.lizhixing.cammerphone.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean

class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrateKbps: Int,
    private val keyFrameIntervalSec: Int,
    private val ptsClock: PtsClock = PtsClock(),
    private val onConfig: (VideoCodecConfig) -> Unit,
    private val onFrame: (EncodedFrame) -> Unit,
    private val onError: (String) -> Unit,
) {
    companion object {
        private const val TAG = "H264Encoder"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

        /** 检查编码器能力，不支持时回退到最近的常用分辨率。 */
        fun resolveSize(width: Int, height: Int): Pair<Int, Int> {
            val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .firstOrNull { it.isEncoder && it.supportedTypes.contains(MIME) } ?: return width to height
            val caps = runCatching { info.getCapabilitiesForType(MIME).videoCapabilities }.getOrNull()
                ?: return width to height
            runCatching {
                Log.i(
                    TAG,
                    "AVC caps widths=${caps.supportedWidths} heights=${caps.supportedHeights} " +
                        "fps=${caps.supportedFrameRates} bitrate=${caps.bitrateRange} " +
                        "align=${caps.widthAlignment}x${caps.heightAlignment}",
                )
                for ((w, h) in listOf(3840 to 2160, 2560 to 1440, 1920 to 1080, 1280 to 720)) {
                    Log.i(TAG, "AVC support ${w}x$h = ${caps.isSizeSupported(w, h)}")
                }
            }
            if (caps.isSizeSupported(width, height)) return width to height
            val candidates = listOf(
                3840 to 2160, 2560 to 1440, 1920 to 1080, 1280 to 720,
                960 to 540, 640 to 480, 640 to 360, 480 to 360,
            )
            for ((w, h) in candidates) {
                if (caps.isSizeSupported(w, h)) {
                    Log.w(TAG, "encoder doesn't support ${width}x$height, fallback to ${w}x$h")
                    return w to h
                }
            }
            return width to height
        }
    }

    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var thread: Thread? = null
    private val running = AtomicBoolean(false)
    private var configSent = false
    private var lastPtsUs = 0L
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    val inputSurface: Surface get() = checkNotNull(surface) { "encoder not started" }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val c = createCodec()
        codec = c
        surface = c.createInputSurface()
        c.start()
        thread = Thread({ drainLoop() }, "h264-encoder").apply { start() }
        Log.i(TAG, "started ${width}x$height@$fps ${bitrateKbps}kbps gop=${keyFrameIntervalSec}s")
    }

    private fun createCodec(): MediaCodec {
        fun configure(bare: Boolean): MediaCodec {
            val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyFrameIntervalSec)
                runCatching {
                    setInteger(
                        MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                    )
                }
                if (!bare) {
                    runCatching {
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                        setInteger(
                            MediaFormat.KEY_LEVEL,
                            when {
                                width * height >= 3840 * 2160 ->
                                    MediaCodecInfo.CodecProfileLevel.AVCLevel51
                                width * height >= 2560 * 1440 ->
                                    MediaCodecInfo.CodecProfileLevel.AVCLevel5
                                width * height >= 1920 * 1080 ->
                                    MediaCodecInfo.CodecProfileLevel.AVCLevel41
                                else ->
                                    MediaCodecInfo.CodecProfileLevel.AVCLevel31
                            },
                        )
                    }
                }
            }
            val c = MediaCodec.createEncoderByType(MIME)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return c
        }
        return runCatching { configure(false) }.getOrElse { first ->
            Log.w(TAG, "configure with profile failed: ${first.message}, retry bare")
            configure(true)
        }
    }

    private fun drainLoop() {
        val c = codec ?: return
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            try {
                val idx = c.dequeueOutputBuffer(info, 10_000)
                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = c.outputFormat
                        val csd0 = fmt.getByteBuffer("csd-0")?.let { b ->
                            ByteArray(b.remaining()).also { b.get(it) }
                        }
                        val csd1 = fmt.getByteBuffer("csd-1")?.let { b ->
                            ByteArray(b.remaining()).also { b.get(it) }
                        }
                        emitConfig(csd0, csd1)
                    }
                    idx >= 0 -> {
                        val buf = c.getOutputBuffer(idx)
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val data = ByteArray(info.size)
                            buf.get(data)
                            var out = data
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                emitConfig(data, null)
                            } else {
                                // 使用共享 PTS 基准：编码器重建后时间戳继续前进，
                                // 不会回跳，也不会和从 0 开始的音频时间轴错位。
                                var pts = ptsClock.toMediaUs(info.presentationTimeUs)
                                if (pts <= lastPtsUs) pts = lastPtsUs + 1
                                lastPtsUs = pts
                                val keyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                                // 运行中切换分辨率后，SDP 里的旧分辨率不会变；把新的
                                // SPS/PPS 跟随关键帧带内发送，解码端可以及时切换。
                                if (keyFrame) out = withParamSets(data)
                                onFrame(
                                    EncodedFrame(
                                        track = TrackType.VIDEO,
                                        data = out,
                                        ptsUs = pts,
                                        isKeyFrame = keyFrame,
                                    )
                                )
                            }
                        }
                        c.releaseOutputBuffer(idx, false)
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.e(TAG, "drain failed", t)
                    onError("H.264 编码失败: ${t.message}")
                }
                break
            }
        }
    }

    private fun emitConfig(csd0: ByteArray?, csd1: ByteArray?) {
        if (configSent) return
        val spsPps = NalUtil.extractSpsPps(csd0, csd1) ?: return
        configSent = true
        sps = spsPps.first
        pps = spsPps.second
        onConfig(VideoCodecConfig(spsPps.first, spsPps.second, width, height, fps))
    }

    /** 关键帧缺少 SPS/PPS 时补上，保证带内也能感知分辨率变化。 */
    private fun withParamSets(data: ByteArray): ByteArray {
        val s = sps ?: return data
        val p = pps ?: return data
        val types = NalUtil.splitAnnexB(data).map {
            it.firstOrNull()?.toInt()?.and(0x1F) ?: -1
        }.toSet()
        if (types.contains(7) && types.contains(8)) return data
        val out = java.io.ByteArrayOutputStream(data.size + s.size + p.size + 8)
        if (!types.contains(7)) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(s)
        }
        if (!types.contains(8)) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(p)
        }
        out.write(data)
        return out.toByteArray()
    }

    /** 运行中修改码率，不重建编码器/推流。 */
    fun setBitrate(kbps: Int) {
        val c = codec ?: return
        runCatching {
            c.setParameters(
                Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, kbps * 1000)
                },
            )
            Log.i(TAG, "bitrate -> ${kbps}kbps")
        }.onFailure { Log.w(TAG, "set bitrate failed", it) }
    }

    fun requestKeyFrame() {
        val c = codec ?: return
        runCatching {
            c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { thread?.join(1500) }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { surface?.release() }
        surface = null
        codec = null
        thread = null
    }
}
