package top.lizhixing.cammerphone.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import top.lizhixing.cammerphone.config.AppConfig
import top.lizhixing.cammerphone.config.PushTarget
import top.lizhixing.cammerphone.config.TargetQrCodec
import top.lizhixing.cammerphone.config.TargetQrResult
import top.lizhixing.cammerphone.qr.QrScannerController
import top.lizhixing.cammerphone.ui.theme.WebBorder
import top.lizhixing.cammerphone.ui.theme.WebError
import top.lizhixing.cammerphone.ui.theme.WebErrorBg
import top.lizhixing.cammerphone.ui.theme.WebPageBg
import top.lizhixing.cammerphone.ui.theme.WebPrimary
import top.lizhixing.cammerphone.ui.theme.WebTextPrimary
import top.lizhixing.cammerphone.ui.theme.WebTextSecondary

@Composable
fun QrAddTargetDialog(
    config: AppConfig,
    existingPipelineFront: Boolean?,
    onScanSurface: (Surface?) -> Boolean,
    onDismiss: () -> Unit,
    onAdd: (PushTarget) -> Unit,
) {
    val context = LocalContext.current
    var hasPermission by remember { mutableStateOf(hasCameraPermission(context)) }
    var permissionAttempted by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var accepted by remember { mutableStateOf(false) }
    var lastRejectedText by remember { mutableStateOf<String?>(null) }
    var lastRejectedAt by remember { mutableStateOf(0L) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPermission = granted
        permissionAttempted = true
        if (!granted) error = "未授予相机权限，无法扫码"
    }

    LaunchedEffect(Unit) {
        if (!hasPermission) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    fun handleScanned(raw: String) {
        if (accepted) return
        val now = SystemClock.elapsedRealtime()
        // 同一无效二维码连续入镜时避免每个解码周期都刷新错误
        if (raw == lastRejectedText && now - lastRejectedAt < 1500L) return
        when (val result = TargetQrCodec.decode(raw)) {
            is TargetQrResult.Success -> {
                val duplicate = TargetQrCodec.findDuplicate(config.targets, result.target)
                if (duplicate != null) {
                    lastRejectedText = raw
                    lastRejectedAt = now
                    error = "已存在相同目标：${duplicate.name.ifBlank { "未命名" }}，未重复添加"
                } else {
                    accepted = true
                    error = null
                    onAdd(result.target)
                }
            }
            is TargetQrResult.Error -> {
                lastRejectedText = raw
                lastRejectedAt = now
                error = result.message
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(0.5.dp, WebBorder),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "扫码添加目标",
                            style = MaterialTheme.typography.titleMedium,
                            color = WebTextPrimary,
                        )
                        Text(
                            "扫描平台工具按 cammerphone.target 规范生成的二维码",
                            style = MaterialTheme.typography.bodySmall,
                            color = WebTextSecondary,
                        )
                    }
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
                if (!hasPermission) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(300.dp)
                            .background(WebPageBg, RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                if (permissionAttempted) "未授予相机权限，无法扫码" else "扫码需要相机权限",
                                style = MaterialTheme.typography.bodyMedium,
                                color = WebTextPrimary,
                            )
                            Button(onClick = {
                                permissionLauncher.launch(Manifest.permission.CAMERA)
                            }) { Text("授权相机") }
                        }
                    }
                } else {
                    QrCameraPreview(
                        modifier = Modifier.fillMaxWidth().height(320.dp),
                        existingPipelineFront = existingPipelineFront,
                        onScanSurface = onScanSurface,
                        onDecoded = ::handleScanned,
                        onError = { error = it },
                    )
                }
                error?.let { message ->
                    Surface(
                        color = WebErrorBg,
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            message,
                            color = WebError,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                }
                Text(
                    "将二维码置于取景框内，识别成功后自动添加目标；解析失败会保留提示并继续扫描。",
                    style = MaterialTheme.typography.bodySmall,
                    color = WebTextSecondary,
                )
            }
        }
    }
}

@Composable
private fun QrCameraPreview(
    modifier: Modifier,
    existingPipelineFront: Boolean?,
    onScanSurface: (Surface?) -> Boolean,
    onDecoded: (String) -> Unit,
    onError: (String) -> Unit,
) {
    val decodedState = rememberUpdatedState(onDecoded)
    val errorState = rememberUpdatedState(onError)
    val surfaceState = rememberUpdatedState(onScanSurface)
    val controllerRef = remember { arrayOfNulls<QrScannerController>(1) }

    DisposableEffect(Unit) {
        onDispose {
            controllerRef[0]?.release()
            controllerRef[0] = null
        }
    }

    Box(
        modifier = modifier.background(Color.Black, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    val c = QrScannerController(
                        context = ctx,
                        textureView = this,
                        existingPipelineFront = existingPipelineFront,
                        attachExisting = { s -> surfaceState.value(s) },
                        onDecoded = { text -> decodedState.value(text) },
                        onError = { msg -> errorState.value(msg) },
                    )
                    controllerRef[0] = c
                    c.start()
                }
            },
            onRelease = {
                controllerRef[0]?.release()
                controllerRef[0] = null
            },
        )
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val side = minOf(w, h) * 0.62f
            val left = (w - side) / 2f
            val top = (h - side) / 2f
            val shade = Color.Black.copy(alpha = 0.38f)
            drawRect(shade, Offset(0f, 0f), Size(w, top))
            drawRect(shade, Offset(0f, top + side), Size(w, h - top - side))
            drawRect(shade, Offset(0f, top), Size(left, side))
            drawRect(shade, Offset(left + side, top), Size(w - left - side, side))
            val corner = side * 0.14f
            val stroke = 3.dp.toPx()
            val color = WebPrimary
            drawLine(color, Offset(left, top), Offset(left + corner, top), stroke)
            drawLine(color, Offset(left, top), Offset(left, top + corner), stroke)
            drawLine(color, Offset(left + side, top), Offset(left + side - corner, top), stroke)
            drawLine(color, Offset(left + side, top), Offset(left + side, top + corner), stroke)
            drawLine(color, Offset(left, top + side), Offset(left + corner, top + side), stroke)
            drawLine(color, Offset(left, top + side), Offset(left, top + side - corner), stroke)
            drawLine(color, Offset(left + side, top + side), Offset(left + side - corner, top + side), stroke)
            drawLine(color, Offset(left + side, top + side), Offset(left + side, top + side - corner), stroke)
        }
        Text(
            "将二维码置于框内",
            color = Color.White,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
        )
    }
}

private fun hasCameraPermission(context: Context): Boolean = ContextCompat.checkSelfPermission(
    context,
    Manifest.permission.CAMERA,
) == PackageManager.PERMISSION_GRANTED
