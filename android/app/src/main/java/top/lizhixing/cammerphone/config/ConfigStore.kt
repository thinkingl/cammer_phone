package top.lizhixing.cammerphone.config

import android.content.Context

class ConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("cammer_phone", Context.MODE_PRIVATE)

    fun load(): AppConfig = ConfigCodec.decode(prefs.getString(KEY_CONFIG, null))

    fun save(config: AppConfig) {
        prefs.edit().putString(KEY_CONFIG, ConfigCodec.encode(config)).apply()
    }

    private companion object {
        const val KEY_CONFIG = "config"
    }
}
