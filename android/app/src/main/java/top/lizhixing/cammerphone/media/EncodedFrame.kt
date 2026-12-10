package top.lizhixing.cammerphone.media

enum class TrackType { VIDEO, AUDIO }

data class EncodedFrame(
    val track: TrackType,
    val data: ByteArray,
    val ptsUs: Long,
    val isKeyFrame: Boolean,
)

interface FrameSink {
    fun onFrame(frame: EncodedFrame)
}
