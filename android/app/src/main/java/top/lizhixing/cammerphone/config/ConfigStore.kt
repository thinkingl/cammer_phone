package top.lizhixing.cammerphone.config

import android.annotation.SuppressLint
import android.content.Context

class ConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("cammer_phone", Context.MODE_PRIVATE)

    fun load(): AppConfig = ConfigCodec.decode(prefs.getString(KEY_CONFIG, null))

    fun save(config: AppConfig) {
        prefs.edit().putString(KEY_CONFIG, ConfigCodec.encode(config)).apply()
    }

    /** 录像开关的用户意图，独立于配置持久化，用于强杀/重启后恢复录像。 */
    fun loadRecordingWanted(): Boolean = prefs.getBoolean(KEY_RECORDING_WANTED, false)

    /** 同步写入，避免刚点开始录像/强制停止 App 时丢状态。 */
    @SuppressLint("ApplySharedPref")
    fun saveRecordingWanted(wanted: Boolean) {
        prefs.edit().putBoolean(KEY_RECORDING_WANTED, wanted).commit()
    }

    private companion object {
        const val KEY_CONFIG = "config"
        const val KEY_RECORDING_WANTED = "recording_wanted"
    }
}
