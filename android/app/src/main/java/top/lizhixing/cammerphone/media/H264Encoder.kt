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
    private var basePtsUs = -1L
    private var lastPtsUs = 0L

    val inputSurface: Surface get() = checkNotNull(surface) { "encoder not started" }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val c = createCodec()
        codec = c
        surface = c.createInputSurface()
        c.start()
        thread = Thread({ drainLoop() }, "h264-encoder").apply { start() }
        Log.i(TAG, "started ${width}x$height@$fps ${bitrateKbps}kbps")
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
                            if (width * height > 1280 * 720) {
                                MediaCodecInfo.CodecProfileLevel.AVCLevel41
                            } else {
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
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                emitConfig(data, null)
                            } else {
                                var pts = info.presentationTimeUs
                                if (basePtsUs < 0) basePtsUs = pts
                                pts -= basePtsUs
                                if (pts <= lastPtsUs) pts = lastPtsUs + 1
                                lastPtsUs = pts
                                onFrame(
                                    EncodedFrame(
                                        track = TrackType.VIDEO,
                                        data = data,
                                        ptsUs = pts,
                                        isKeyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0,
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
        onConfig(VideoCodecConfig(spsPps.first, spsPps.second, width, height, fps))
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
