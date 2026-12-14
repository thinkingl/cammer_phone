package top.lizhixing.cammerphone.media

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Process
import android.os.SystemClock
import java.io.File

data class DevicePerf(
    val cpuPercent: Int,
    val cpuCurMhz: Int,
    val cpuMaxMhz: Int,
    val cpuHwMaxMhz: Int,
    val tempC: Int,
    val batteryPercent: Int,
)

/**
 * 每秒采样一次设备性能：
 * - App 进程 CPU 占用（/proc/stat 在 App uid 下不可读，用 Process CPU 时间）
 * - CPU 当前/允许最高主频（sysfs cpufreq）
 * - 最高温区温度（thermal_zone，失败回退电池温度）
 * - 电池电量
 */
class PerfSampler(private val context: Context) {
    private val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    private var lastCpuMs = Process.getElapsedCpuTime()
    private var lastAtMs = SystemClock.elapsedRealtime()

    fun sample(): DevicePerf {
        val now = SystemClock.elapsedRealtime()
        val cpuMs = runCatching { Process.getElapsedCpuTime() }.getOrDefault(lastCpuMs)
        val dt = (now - lastAtMs).coerceAtLeast(1L)
        val used = (cpuMs - lastCpuMs).coerceAtLeast(0L)
        val cpuPercent = ((used * 100) / (dt * cores)).toInt().coerceIn(0, 100)
        lastCpuMs = cpuMs
        lastAtMs = now

        val (curMhz, maxMhz, hwMaxMhz) = readCpuFreqMhz()
        return DevicePerf(
            cpuPercent = cpuPercent,
            cpuCurMhz = curMhz,
            cpuMaxMhz = maxMhz,
            cpuHwMaxMhz = hwMaxMhz,
            tempC = readTemperatureC(),
            batteryPercent = readBatteryPercent(),
        )
    }

    private fun readCpuFreqMhz(): Triple<Int, Int, Int> {
        var current = 0
        var max = 0
        var hardware = 0
        for (i in 0 until 8) {
            val base = "/sys/devices/system/cpu/cpu$i/cpufreq"
            val cur = readInt("$base/scaling_cur_freq") ?: continue
            val limit = readInt("$base/scaling_max_freq") ?: cur
            val hw = readInt("$base/cpuinfo_max_freq") ?: limit
            if (cur > current) current = cur
            if (limit > max) max = limit
            if (hw > hardware) hardware = hw
        }
        return if (current > 0) {
            Triple(
                current / 1000,
                max.coerceAtLeast(current) / 1000,
                hardware.coerceAtLeast(max) / 1000,
            )
        } else {
            Triple(0, 0, 0)
        }
    }

    private fun readTemperatureC(): Int {
        var hottest = 0
        for (i in 0 until 32) {
            val raw = readInt("/sys/class/thermal/thermal_zone$i/temp") ?: continue
            val celsius = when {
                raw > 1000 -> raw / 1000
                raw > 100 -> raw / 10
                else -> raw
            }
            if (celsius in 1..150 && celsius > hottest) hottest = celsius
        }
        return if (hottest > 0) hottest else readBatteryTempC()
    }

    private fun readBatteryTempC(): Int {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return 0
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
        return if (tenths > 0) tenths / 10 else 0
    }

    private fun readBatteryPercent(): Int {
        val manager = runCatching {
            context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        }.getOrNull()
        manager?.let { bm ->
            val capacity = runCatching {
                bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            }.getOrDefault(-1)
            if (capacity in 0..100) return capacity
        }
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return -1
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level >= 0 && scale > 0) level * 100 / scale else -1
    }

    private fun readInt(path: String): Int? = runCatching {
        File(path).readText().trim().toInt()
    }.getOrNull()
}
