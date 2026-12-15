package top.lizhixing.cammerphone

import android.app.Application
import top.lizhixing.cammerphone.config.ConfigStore
import top.lizhixing.cammerphone.stream.StreamEngine

class CammerApp : Application() {
    lateinit var engine: StreamEngine
        private set
    lateinit var configStore: ConfigStore
        private set

    override fun onCreate() {
        super.onCreate()
        configStore = ConfigStore(this)
        engine = StreamEngine(this, configStore)
    }
}
