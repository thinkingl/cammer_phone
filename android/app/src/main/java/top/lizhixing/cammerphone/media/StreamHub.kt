package top.lizhixing.cammerphone.media

import java.util.concurrent.CopyOnWriteArrayList

class StreamHub {
    @Volatile
    var videoConfig: VideoCodecConfig? = null

    @Volatile
    var audioConfig: AudioCodecConfig? = null

    /** 旋转后在预览中展示的完整画面尺寸/比例（裁切前） */
    @Volatile
    var previewWidth: Int = 0
    @Volatile
    var previewHeight: Int = 0
    @Volatile
    var previewAspect: Float = 0f
    @Volatile
    var rotationDeg: Int = 0

    @Volatile
    var keyFrameRequester: (() -> Unit)? = null

    private val sinks = CopyOnWriteArrayList<FrameSink>()
    private val pcmSinks = CopyOnWriteArrayList<(ByteArray, Int) -> Unit>()

    @Volatile
    var videoFrames: Long = 0
        private set

    @Volatile
    var videoBytes: Long = 0
        private set

    @Volatile
    var audioFrames: Long = 0
        private set

    fun addSink(sink: FrameSink) {
        if (!sinks.contains(sink)) sinks.add(sink)
    }

    fun removeSink(sink: FrameSink) {
        sinks.remove(sink)
    }

    /** 麦克风原始 PCM 的旁路，供语音对讲的 G.711 上行使用。 */
    fun addPcmSink(sink: (ByteArray, Int) -> Unit) {
        if (!pcmSinks.contains(sink)) pcmSinks.add(sink)
    }

    fun removePcmSink(sink: (ByteArray, Int) -> Unit) {
        pcmSinks.remove(sink)
    }

    fun publishPcm(data: ByteArray, length: Int) {
        if (pcmSinks.isEmpty()) return
        for (sink in pcmSinks) {
            runCatching { sink(data, length) }
        }
    }

    fun publish(frame: EncodedFrame) {
        if (frame.track == TrackType.VIDEO) {
            videoFrames++
            videoBytes += frame.data.size
        } else {
            audioFrames++
        }
        for (sink in sinks) {
            runCatching { sink.onFrame(frame) }
        }
    }

    fun requestKeyFrame() {
        keyFrameRequester?.invoke()
    }
}
