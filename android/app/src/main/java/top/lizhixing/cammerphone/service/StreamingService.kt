package top.lizhixing.cammerphone.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import top.lizhixing.cammerphone.CammerApp
import top.lizhixing.cammerphone.MainActivity
import top.lizhixing.cammerphone.R

class StreamingService : Service() {
    companion object {
        private const val TAG = "StreamingService"
        private const val CHANNEL_ID = "cammer_stream"
        private const val NOTIF_ID = 0xCA01
        private const val WAKE_TAG = "cammer:stream"
        private const val WIFI_TAG = "cammer:wifi"
        const val ACTION_START = "top.lizhixing.cammerphone.START"
        const val ACTION_STOP = "top.lizhixing.cammerphone.STOP"
        const val ACTION_STOP_PUSH = "top.lizhixing.cammerphone.STOP_PUSH"
        const val ACTION_START_RECORDING = "top.lizhixing.cammerphone.START_RECORDING"

        fun start(context: Context) {
            val intent = Intent(context, StreamingService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun startRecording(context: Context) {
            val intent = Intent(context, StreamingService::class.java).setAction(ACTION_START_RECORDING)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopPush(context: Context) {
            val intent = Intent(context, StreamingService::class.java).setAction(ACTION_STOP_PUSH)
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, StreamingService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var foreground = false

    private val app: CammerApp get() = application as CammerApp

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "推流服务", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "CammerPhone 实时推流"
                    setShowBadge(false)
                }
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_STOP -> {
                // 用户主动停止：清除录像意图，下次启动不恢复。
                app.engine.stop()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_PUSH -> {
                app.engine.stopPush()
                // 录像仍开启时保持前台服务；否则 engine.stop() 已停管线，服务可以退出
                if (!app.engine.state.value.running) {
                    stopForegroundCompat()
                    stopSelf()
                    return START_NOT_STICKY
                }
                runCatching {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(NOTIF_ID, buildNotification(recordingOnly = true))
                }
                return if (app.configStore.loadRecordingWanted()) START_STICKY else START_NOT_STICKY
            }
        }
        val config = app.configStore.load()
        // 系统以 null intent 重建被杀的 Service，或服务以无 action 方式被拉起：
        // 只在用户之前确实开着录像时恢复“仅录像”，不擅自重连推流目标。
        val stickyRestore = action == null
        if (stickyRestore && !app.configStore.loadRecordingWanted()) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        val recordingOnly = stickyRestore || action == ACTION_START_RECORDING
        // Android 14+ 只申请当前真正需要的类型：关闭音频时不要声明麦克风，
        // 否则会因 while-in-use 麦克风权限校验直接抛 SecurityException。
        startForegroundCompat(includeMicrophone = config.audio.enabled, recordingOnly = recordingOnly)
        if (!foreground) return START_NOT_STICKY
        acquireLocks()
        if (recordingOnly) {
            if (!app.engine.startRecording(config)) {
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
        } else {
            app.engine.start(config)
        }
        // 返回 STICKY 以便系统杀进程后尝试恢复；恢复时若 desired=false 会自行退出。
        return START_STICKY
    }

    @SuppressLint("InlinedApi")
    private fun startForegroundCompat(includeMicrophone: Boolean, recordingOnly: Boolean = false) {
        if (foreground) return
        val notification = buildNotification(recordingOnly)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (includeMicrophone) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (!recordingOnly &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                hasLocationPermission()
            ) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                // API 29 只接受已定义的类型位；相机/麦克风位在 30 才完整
                type = 0
            }
            try {
                if (type == 0) {
                    startForeground(NOTIF_ID, notification)
                } else {
                    startForeground(NOTIF_ID, notification, type)
                }
            } catch (t: SecurityException) {
                // 例如 App 不在前台时启动相机/麦克风前台服务会失败。
                // 不崩溃，记录原因并停止服务，等用户回到前台再启动。
                Log.e(TAG, "startForeground failed type=$type audio=$includeMicrophone", t)
                runCatching { stopSelf() }
                return
            }
        } else {
            startForeground(NOTIF_ID, notification)
        }
        foreground = true
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun stopForegroundCompat() {
        if (!foreground) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        foreground = false
    }

    private fun buildNotification(recordingOnly: Boolean = false): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, StreamingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(if (recordingOnly) "CammerPhone 正在录像" else "CammerPhone 正在推流")
            .setContentText(
                if (recordingOnly) "录像独立运行，点击返回应用或在此停止" else "点击返回应用，或在此停止推流"
            )
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "停止", stop)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wifiLock?.isHeld != true) {
            runCatching {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WIFI_TAG).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
    }

    override fun onDestroy() {
        // 系统回收/强杀导致 Service 销毁时保留录像意图；下次启动或回到前台恢复。
        // 用户主动停止已由 ACTION_STOP / 界面停止清除意图，这里保留不会误恢复。
        app.engine.stop(preserveRecordingDesired = true)
        releaseLocks()
        stopForegroundCompat()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
