package top.lizhixing.cammerphone.media

import java.util.Locale

/** 右上角性能 OSD 的原始数据。 */
data class PerfMetrics(
    val width: Int = 0,
    val height: Int = 0,
    val actualFps: Int = 0,
    val targetFps: Int = 0,
    /** 编码器实际输出码率 */
    val encodedKbps: Int = 0,
    /** 配置的视频码率 */
    val configuredKbps: Int = 0,
    /** App 进程 CPU 占用，按全部核心归一化到 0-100 */
    val cpuPercent: Int = 0,
    /** 当前最高 CPU 主频（MHz） */
    val cpuCurMhz: Int = 0,
    /** 当前允许的最高 CPU 主频（MHz），被限频时会低于硬件上限 */
    val cpuMaxMhz: Int = 0,
    /** CPU 硬件最高主频（MHz），用于判断是否被限频 */
    val cpuHwMaxMhz: Int = 0,
    val tempC: Int = 0,
    val batteryPercent: Int = -1,
    val uptimeSec: Long = 0,
    val targetsOnline: Int = 0,
    val targetsTotal: Int = 0,
)

/** 性能 OSD 的文本格式，纯函数，便于单测。 */
object PerfText {
    fun resolution(m: PerfMetrics): String =
        if (m.width > 0 && m.height > 0) "${m.width}x${m.height}" else "--"

    fun fps(m: PerfMetrics): String =
        if (m.actualFps > 0 || m.targetFps > 0) {
            "${m.actualFps}/${m.targetFps}fps"
        } else {
            "--/--fps"
        }

    fun ratePair(actualKbps: Int, configuredKbps: Int): String {
        val actual = actualKbps.coerceAtLeast(0)
        val configured = configuredKbps.coerceAtLeast(0)
        return if (configured >= 1000 || actual >= 1000) {
            String.format(Locale.US, "%.1f/%.1fMbps", actual / 1000f, configured / 1000f)
        } else {
            "$actual/$configured kbps"
        }
    }

    fun freqPair(currentMhz: Int, maxMhz: Int, hardwareMaxMhz: Int = 0): String {
        if (currentMhz <= 0 && maxMhz <= 0) return "--/--"
        val base = if (maxMhz >= 1000) {
            String.format(Locale.US, "%.2f/%.2fGHz", currentMhz / 1000f, maxMhz / 1000f)
        } else {
            "$currentMhz/$maxMhz MHz"
        }
        val throttled = hardwareMaxMhz > 0 && maxMhz > 0 &&
            maxMhz * 100 < hardwareMaxMhz * 85
        return if (throttled) "$base↓" else base
    }

    fun temperature(celsius: Int): String = if (celsius > 0) "${celsius}°C" else "--°C"

    fun battery(percent: Int): String = if (percent in 0..100) "$percent%" else "--%"

    fun uptime(seconds: Long): String {
        val total = seconds.coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h >= 24) {
            String.format(Locale.US, "%dd %02d:%02d", h / 24, h % 24, m)
        } else {
            String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
        }
    }

    fun targets(m: PerfMetrics): String =
        if (m.targetsTotal > 0) "${m.targetsOnline}/${m.targetsTotal}" else "--"

    /** 5 行详情面板文本。 */
    fun lines(m: PerfMetrics): List<String> = listOf(
        "${resolution(m)}  ${fps(m)}",
        "码率 ${ratePair(m.encodedKbps, m.configuredKbps)}",
        "APP ${m.cpuPercent.coerceIn(0, 100)}%  ${freqPair(m.cpuCurMhz, m.cpuMaxMhz, m.cpuHwMaxMhz)}",
        "温度 ${temperature(m.tempC)}  电量 ${battery(m.batteryPercent)}",
        "运行 ${uptime(m.uptimeSec)}  目标 ${targets(m)}",
    )

    /** 对应 5 行中哪一行需要高亮告警。 */
    fun isWarning(m: PerfMetrics, line: Int): Boolean = when (line) {
        0 -> m.targetFps > 0 && m.actualFps > 0 && m.actualFps * 100 < m.targetFps * 80
        2 -> m.cpuMaxMhz > 0 && m.cpuCurMhz > 0 && (
            m.cpuCurMhz * 100 < m.cpuMaxMhz * 70 ||
                (m.cpuHwMaxMhz > 0 && m.cpuMaxMhz * 100 < m.cpuHwMaxMhz * 85)
            )
        3 -> m.tempC >= 60
        4 -> m.targetsTotal > 0 && m.targetsOnline < m.targetsTotal
        else -> false
    }
}
