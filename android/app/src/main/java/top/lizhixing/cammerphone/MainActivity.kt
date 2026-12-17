package top.lizhixing.cammerphone

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Environment
import android.widget.TextView
import android.widget.Toast
import android.view.Surface
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import top.lizhixing.cammerphone.config.AppConfig
import top.lizhixing.cammerphone.config.CameraFacing
import top.lizhixing.cammerphone.config.TargetProtocol
import top.lizhixing.cammerphone.service.StreamingService
import top.lizhixing.cammerphone.ui.MainScreen
import top.lizhixing.cammerphone.ui.theme.CammerPhoneTheme
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.net.NetworkInterface

class MainActivity : ComponentActivity() {
    private val app: CammerApp get() = application as CammerApp
    private var previewView: TextureView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CammerPhoneTheme {
                androidx.compose.material3.Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = androidx.compose.material3.MaterialTheme.colorScheme.background,
                ) {
                    AppRoot()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        restoreRecordingIfNeeded()
    }

    /**
     * App 重启/从后台回到前台时，如果之前处于录像状态且当前未在录像，
     * 在 Activity 前台恢复录像（仅录像模式，不自动重连推流目标）。
     */
    private fun restoreRecordingIfNeeded() {
        val store = app.configStore
        if (!store.loadRecordingWanted()) return
        val state = app.engine.state.value
        if (state.recording || state.starting) return
        val config = store.load()
        val cameraOk = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        val micOk = !config.audio.enabled || ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!cameraOk || !micOk) return
        StreamingService.startRecording(this)
    }

    override fun onDestroy() {
        app.engine.setPreviewSurface(null)
        previewView = null
        super.onDestroy()
    }

    private fun takePhoto() {
        val view = previewView
        if (view == null || !view.isAvailable) {
            Toast.makeText(this, "预览未就绪，请先开始推流", Toast.LENGTH_SHORT).show()
            return
        }
        val bitmap = runCatching { view.bitmap }.getOrNull()
        if (bitmap == null) {
            Toast.makeText(this, "拍照失败", Toast.LENGTH_SHORT).show()
            return
        }
        val dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: filesDir
        dir.mkdirs()
        val name = "cammer_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".png"
        val file = File(dir, name)
        val ok = runCatching {
            FileOutputStream(file).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        }.isSuccess
        bitmap.recycle()
        Toast.makeText(
            this,
            if (ok) "已拍照: ${file.absolutePath}" else "保存失败",
            Toast.LENGTH_LONG,
        ).show()
    }

    @Composable
    private fun AppRoot() {
        val context = LocalContext.current
        val engine = app.engine
        val store = app.configStore
        val state by engine.state.collectAsStateWithLifecycle()
        var config by remember { mutableStateOf(store.load()) }
        var pendingStart by remember { mutableStateOf(false) }
        var pendingRecording by remember { mutableStateOf(false) }
        val localIp = remember { localIpAddress() }

        fun persist(newConfig: AppConfig) {
            val oldOsd = config.osd
            val oldVideo = config.video
            val oldRecording = config.recording
            config = newConfig
            store.save(newConfig)
            if (newConfig.osd != oldOsd && (state.running || state.starting)) {
                engine.updateOsd(newConfig.osd)
            }
            // 视频参数（分辨率/帧率/码率/GOP/画面几何）运行中实时应用，不重启推流
            if (newConfig.video != oldVideo && (state.running || state.starting)) {
                engine.updateVideoTransform(newConfig.video)
            }
            if (newConfig.recording != oldRecording && (state.running || state.starting)) {
                engine.updateRecordingConfig(newConfig.recording)
            }
        }

        fun hasCamera() = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        fun hasMic() = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        fun hasLocation() = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

        fun hasGbTarget() = config.targets.any {
            it.enabled && it.protocol == TargetProtocol.GB28181
        }

        val permissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) {
            if (pendingRecording) {
                pendingRecording = false
                if (hasCamera() && (!config.audio.enabled || hasMic())) {
                    StreamingService.startRecording(context)
                }
            }
            if (pendingStart) {
                pendingStart = false
                if (hasCamera() && (!config.audio.enabled || hasMic())) {
                    StreamingService.start(context)
                }
            }
        }

        fun requestPermissions(includeLocation: Boolean = hasGbTarget()) {
            val perms = buildList {
                add(Manifest.permission.CAMERA)
                if (config.audio.enabled) add(Manifest.permission.RECORD_AUDIO)
                if (includeLocation) {
                    add(Manifest.permission.ACCESS_FINE_LOCATION)
                    add(Manifest.permission.ACCESS_COARSE_LOCATION)
                }
                if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            }
            permissionLauncher.launch(perms.toTypedArray())
        }

        fun start() {
            persist(config)
            if (!hasCamera() || (config.audio.enabled && !hasMic())) {
                pendingStart = true
                requestPermissions(includeLocation = hasGbTarget())
                return
            }
            // GB28181 目标需要定位权限才能响应平台 GPS 订阅；拒绝定位不阻塞推流。
            if (hasGbTarget() && !hasLocation()) {
                pendingStart = true
                requestPermissions(includeLocation = true)
                return
            }
            StreamingService.start(context)
        }

        fun startRecording() {
            persist(config)
            if (!hasCamera() || (config.audio.enabled && !hasMic())) {
                pendingRecording = true
                requestPermissions(includeLocation = false)
                return
            }
            StreamingService.startRecording(context)
        }

        fun stop() {
            // 录像独立于协议：停止推流只断开目标，录像继续
            if (state.recording) StreamingService.stopPush(context) else StreamingService.stop(context)
        }

        fun toggleRecording() {
            if (state.recording) {
                engine.setRecording(false)
                if (!state.pushActive) StreamingService.stop(context)
            } else if (state.running) {
                engine.setRecording(true)
            } else {
                startRecording()
            }
        }

        fun switchCamera() {
            val next = config.video.facing.let {
                if (it == CameraFacing.BACK) CameraFacing.FRONT else CameraFacing.BACK
            }
            val updated = config.copy(video = config.video.copy(facing = next))
            persist(updated)
        }

        MainScreen(
            config = config,
            state = state,
            localIp = localIp,
            onConfigChange = ::persist,
            onTargetsChanged = { updated ->
                persist(updated)
                if (state.running || state.starting) engine.applyTargets(updated.targets)
            },
            onStart = ::start,
            onStop = ::stop,
            onSwitchCamera = ::switchCamera,
            onRotate = {
                val front = config.video.facing == CameraFacing.FRONT
                val current = config.video.offsetFor(front)
                val updated = config.copy(video = config.video.withOffsetFor(front, (current + 90) % 360))
                persist(updated)
            },
            onToggleMirror = {
                val front = config.video.facing == CameraFacing.FRONT
                val updated = config.copy(video = config.video.withMirrorFor(front, !config.video.mirrorFor(front)))
                persist(updated)
            },
            onCycleFillMode = {
                val updated = config.copy(video = config.video.copy(fillMode = config.video.fillMode.next))
                persist(updated)
            },
            onResetOrientation = {
                val front = config.video.facing == CameraFacing.FRONT
                val updated = config.copy(
                    video = config.video
                        .withOffsetFor(front, 0)
                        .withMirrorFor(front, if (front) false else true),
                )
                persist(updated)
            },
            onTakePhoto = ::takePhoto,
            onRecordingToggle = ::toggleRecording,
            onPreviewSurface = { surface: Surface? -> engine.setPreviewSurface(surface) },
            onPreviewView = { view -> previewView = view },
            onScanFrameListener = { listener -> engine.setQrScanFrameListener(listener) },
        )
    }
}

private fun localIpAddress(): String {
    fun from(name: String): String? = runCatching {
        NetworkInterface.getByName(name)?.inetAddresses?.toList()
            ?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress
    }.getOrNull()

    from("wlan0")?.let { return it }
    return runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress
    }.getOrNull() ?: "0.0.0.0"
}
