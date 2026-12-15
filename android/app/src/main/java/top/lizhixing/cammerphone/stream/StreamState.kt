package top.lizhixing.cammerphone.stream

enum class TargetState(val label: String) {
    IDLE("未启动"),
    CONNECTING("连接中"),
    STREAMING("推流中"),
    RETRYING("重试中"),
    ERROR("错误"),
    STOPPED("已停止"),
}

data class TargetStatus(
    val id: String,
    val name: String,
    val url: String,
    val state: TargetState = TargetState.IDLE,
    val detail: String = "",
    val bytesSent: Long = 0,
    val bitrateKbps: Int = 0,
)

data class StreamState(
    /** 摄像头/编码管线在运行（推流或独立录像） */
    val running: Boolean = false,
    /** 至少一个协议目标正在推流 */
    val pushActive: Boolean = false,
    val starting: Boolean = false,
    val cameraLabel: String = "",
    val width: Int = 0,
    val height: Int = 0,
    /** 裁切前完整画面（旋转后）的宽高比，用于预览裁切框 */
    val previewAspect: Float = 0f,
    val previewWidth: Int = 0,
    val previewHeight: Int = 0,
    val rotationDeg: Int = 0,
    val fps: Int = 0,
    val videoBitrateKbps: Int = 0,
    val audioEnabled: Boolean = false,
    val audioLabel: String = "",
    val uptimeSec: Long = 0,
    val actualFps: Int = 0,
    val sentKbps: Int = 0,
    val recording: Boolean = false,
    val recordingSeconds: Long = 0,
    val recordingBytes: Long = 0,
    val recordingSegments: Int = 0,
    val recordingError: String? = null,
    val targets: List<TargetStatus> = emptyList(),
    val lastError: String? = null,
    val logs: List<String> = emptyList(),
)
