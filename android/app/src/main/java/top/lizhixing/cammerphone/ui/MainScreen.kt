package top.lizhixing.cammerphone.ui

import android.graphics.SurfaceTexture
import android.media.Image
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import top.lizhixing.cammerphone.config.AppConfig
import top.lizhixing.cammerphone.config.CameraFacing
import top.lizhixing.cammerphone.config.FillMode
import top.lizhixing.cammerphone.config.GbConfig
import top.lizhixing.cammerphone.config.GbTransport
import top.lizhixing.cammerphone.config.PushTarget
import top.lizhixing.cammerphone.config.TargetProtocol
import top.lizhixing.cammerphone.config.VideoConfig
import top.lizhixing.cammerphone.media.OsdText
import top.lizhixing.cammerphone.media.VideoGeometry
import top.lizhixing.cammerphone.stream.StreamState
import top.lizhixing.cammerphone.stream.TargetState
import top.lizhixing.cammerphone.stream.TargetStatus
import top.lizhixing.cammerphone.ui.theme.WebBorder
import top.lizhixing.cammerphone.ui.theme.WebBlueBg
import top.lizhixing.cammerphone.ui.theme.WebDisabledBg
import top.lizhixing.cammerphone.ui.theme.WebError
import top.lizhixing.cammerphone.ui.theme.WebErrorBg
import top.lizhixing.cammerphone.ui.theme.WebPageBg
import top.lizhixing.cammerphone.ui.theme.WebPrimary
import top.lizhixing.cammerphone.ui.theme.WebSuccess
import top.lizhixing.cammerphone.ui.theme.WebSuccessBg
import top.lizhixing.cammerphone.ui.theme.WebTextPrimary
import top.lizhixing.cammerphone.ui.theme.WebTextSecondary
import top.lizhixing.cammerphone.ui.theme.WebWarning
import top.lizhixing.cammerphone.ui.theme.WebWarningBg

private val TAB_TITLES = listOf("预览", "目标", "参数", "日志")

@Composable
fun MainScreen(
    config: AppConfig,
    state: StreamState,
    localIp: String,
    onConfigChange: (AppConfig) -> Unit,
    onTargetsChanged: (AppConfig) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSwitchCamera: () -> Unit,
    onRotate: () -> Unit,
    onToggleMirror: () -> Unit,
    onCycleFillMode: () -> Unit,
    onResetOrientation: () -> Unit,
    onTakePhoto: () -> Unit,
    onRecordingToggle: () -> Unit,
    onPreviewSurface: (Surface?) -> Unit,
    onPreviewView: (TextureView?) -> Unit,
    onScanFrameListener: (((Image) -> Unit)?) -> Boolean,
) {
    var tab by remember { mutableStateOf(0) }
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // D：宽屏/横屏走双栏；手机/平板竖屏走 B（固定底栏 + 内容滚动）
        val wide = maxWidth >= 600.dp && maxWidth > maxHeight
        Column(Modifier.fillMaxSize()) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.5.dp, WebBorder),
            ) {
                if (wide) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("CammerPhone", style = MaterialTheme.typography.headlineSmall, color = WebTextPrimary)
                            Text(
                                "手机 → 多平台实时推流",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TAB_TITLES.forEachIndexed { index, title ->
                                Column(
                                    modifier = Modifier
                                        .clickable { tab = index }
                                        .padding(horizontal = 14.dp, vertical = 4.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Text(
                                        title,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (tab == index) WebPrimary else WebTextSecondary,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Box(
                                        Modifier
                                            .width(28.dp)
                                            .height(2.dp)
                                            .background(if (tab == index) WebPrimary else Color.Transparent)
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.width(16.dp))
                        StatusPill(state)
                    }
                } else {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
                        Header(state)
                        Spacer(Modifier.height(6.dp))
                        TabRow(
                            selectedTabIndex = tab,
                            containerColor = MaterialTheme.colorScheme.surface,
                            contentColor = WebPrimary,
                            divider = { HorizontalDivider(thickness = 0.5.dp, color = WebBorder) },
                        ) {
                            TAB_TITLES.forEachIndexed { index, title ->
                                Tab(
                                    selected = tab == index,
                                    onClick = { tab = index },
                                    text = {
                                        Text(
                                            title,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = if (tab == index) WebPrimary else WebTextSecondary,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
            Box(modifier = Modifier.weight(1f)) {
                when (tab) {
                    0 -> PreviewTab(
                        config = config,
                        state = state,
                        localIp = localIp,
                        onPreviewSurface = onPreviewSurface,
                        onStart = onStart,
                        onStop = onStop,
                        onSwitchCamera = onSwitchCamera,
                        onRotate = onRotate,
                        onToggleMirror = onToggleMirror,
                        onCycleFillMode = onCycleFillMode,
                        onResetOrientation = onResetOrientation,
                        onTakePhoto = onTakePhoto,
                        onRecordingToggle = onRecordingToggle,
                        onPreviewView = onPreviewView,
                    )
                    1 -> Box(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp)) {
                        TargetsTab(config, state, onTargetsChanged, onScanFrameListener)
                    }
                    2 -> Box(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp)) {
                        ParamsTab(config, state, onConfigChange)
                    }
                    else -> Box(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp)) {
                        LogsTab(state)
                    }
                }
            }
        }
    }
}

@Composable
private fun Header(state: StreamState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text("CammerPhone", style = MaterialTheme.typography.headlineSmall, color = WebTextPrimary)
            Text(
                "手机 → 多平台实时推流",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        StatusPill(state)
    }
}

@Composable
private fun StatusPill(state: StreamState) {
    val (color, bg, text) = when {
        state.starting -> Triple(WebWarning, WebWarningBg, "启动中")
        state.pushActive -> Triple(WebSuccess, WebSuccessBg, "推流中")
        state.recording -> Triple(WebError, WebErrorBg, "录像中")
        state.running -> Triple(WebWarning, WebWarningBg, "就绪")
        state.lastError != null -> Triple(WebError, WebErrorBg, "异常")
        else -> Triple(WebTextSecondary, WebDisabledBg, "已停止")
    }
    Row(
        modifier = Modifier
            .background(bg, RoundedCornerShape(20.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = color)
    }
}

@Composable
private fun PreviewTab(
    config: AppConfig,
    state: StreamState,
    localIp: String,
    onPreviewSurface: (Surface?) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSwitchCamera: () -> Unit,
    onRotate: () -> Unit,
    onToggleMirror: () -> Unit,
    onCycleFillMode: () -> Unit,
    onResetOrientation: () -> Unit,
    onTakePhoto: () -> Unit,
    onRecordingToggle: () -> Unit,
    onPreviewView: (TextureView?) -> Unit,
) {
    var showCalibration by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp && maxWidth > maxHeight
        if (wide) {
            PreviewWide(
                config = config,
                state = state,
                localIp = localIp,
                onPreviewSurface = onPreviewSurface,
                onStart = onStart,
                onStop = onStop,
                onSwitchCamera = onSwitchCamera,
                onTakePhoto = onTakePhoto,
                onRecordingToggle = onRecordingToggle,
                onPreviewView = onPreviewView,
                onOpenCalibration = { showCalibration = true },
            )
        } else {
            PreviewPhone(
                config = config,
                state = state,
                localIp = localIp,
                onPreviewSurface = onPreviewSurface,
                onStart = onStart,
                onStop = onStop,
                onSwitchCamera = onSwitchCamera,
                onTakePhoto = onTakePhoto,
                onRecordingToggle = onRecordingToggle,
                onPreviewView = onPreviewView,
                onOpenCalibration = { showCalibration = true },
            )
        }
    }
    if (showCalibration) {
        CalibrationDialog(
            config = config,
            onRotate = onRotate,
            onToggleMirror = onToggleMirror,
            onCycleFillMode = onCycleFillMode,
            onResetOrientation = onResetOrientation,
            onDismiss = { showCalibration = false },
        )
    }
}

/** 方案 B：手机竖屏，中间滚动 + 固定底栏（状态 + 四个操作按钮）。 */
@Composable
private fun PreviewPhone(
    config: AppConfig,
    state: StreamState,
    localIp: String,
    onPreviewSurface: (Surface?) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSwitchCamera: () -> Unit,
    onTakePhoto: () -> Unit,
    onRecordingToggle: () -> Unit,
    onPreviewView: (TextureView?) -> Unit,
    onOpenCalibration: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val previewMaxHeight = if (maxWidth >= 600.dp) 420.dp else 300.dp
        Column(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CameraPreviewBox(
                    config = config,
                    state = state,
                    modifier = Modifier.fillMaxWidth(),
                    maxHeight = previewMaxHeight,
                    onPreviewSurface = onPreviewSurface,
                    onPreviewView = onPreviewView,
                )
                PreviewStatusCard(
                    config = config,
                    state = state,
                    localIp = localIp,
                    onOpenCalibration = onOpenCalibration,
                )
                CurrentTargetsCard(config = config, state = state)
                Spacer(Modifier.height(2.dp))
            }
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.5.dp, WebBorder),
                shadowElevation = 6.dp,
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DockStatusLines(config = config, state = state, localIp = localIp)
                    PreviewActionButtons(
                        config = config,
                        state = state,
                        onStart = onStart,
                        onStop = onStop,
                        onTakePhoto = onTakePhoto,
                        onSwitchCamera = onSwitchCamera,
                        onRecordingToggle = onRecordingToggle,
                    )
                }
            }
        }
    }
}

/** 方案 D：宽屏/横屏双栏，左预览+状态，右操作+录像状态+当前目标。 */
@Composable
private fun PreviewWide(
    config: AppConfig,
    state: StreamState,
    localIp: String,
    onPreviewSurface: (Surface?) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSwitchCamera: () -> Unit,
    onTakePhoto: () -> Unit,
    onRecordingToggle: () -> Unit,
    onPreviewView: (TextureView?) -> Unit,
    onOpenCalibration: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.weight(1.55f).fillMaxHeight()) {
            CameraPreviewBox(
                config = config,
                state = state,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                maxHeight = null,
                onPreviewSurface = onPreviewSurface,
                onPreviewView = onPreviewView,
            )
            Spacer(Modifier.height(10.dp))
            PreviewStatusCard(
                config = config,
                state = state,
                localIp = localIp,
                onOpenCalibration = onOpenCalibration,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PreviewActionButtons(
                config = config,
                state = state,
                onStart = onStart,
                onStop = onStop,
                onTakePhoto = onTakePhoto,
                onSwitchCamera = onSwitchCamera,
                onRecordingToggle = onRecordingToggle,
                height = 50.dp,
            )
            PreviewRecordingStatus(state = state)
            CurrentTargetsCard(config = config, state = state)
        }
    }
}

@Composable
private fun CameraPreviewBox(
    config: AppConfig,
    state: StreamState,
    modifier: Modifier,
    maxHeight: Dp?,
    onPreviewSurface: (Surface?) -> Unit,
    onPreviewView: (TextureView?) -> Unit,
) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        // 输出分辨率固定为配置值。
        // 裁切模式：预览完整摄像头画面，并用蓝框标出实际推流裁切区域（方案 1）。
        // 拉伸模式：预览窗口按输出比例，直接显示最终拉伸画面（方案 2）。
        val targetAspect = when {
            state.running && state.width > 0 && state.height > 0 -> state.width.toFloat() / state.height
            config.video.height > 0 -> config.video.width.toFloat() / config.video.height
            else -> 16f / 9f
        }
        val fullAspect = when {
            state.running && state.previewAspect > 0f -> state.previewAspect
            else -> 4f / 3f
        }
        val aspect = if (config.video.fillMode == FillMode.CROP) fullAspect else targetAspect
        val limitH = if (maxHeight != null) minOf(maxHeight, this.maxHeight) else this.maxHeight
        val h = (maxWidth / aspect).coerceAtMost(limitH)
        val w = h * aspect
        Card(
            modifier = Modifier.width(w).height(h),
            colors = CardDefaults.cardColors(containerColor = Color.Black),
            shape = RoundedCornerShape(8.dp),
        ) {
            Box(Modifier.fillMaxSize()) {
                CameraPreview(onPreviewSurface, onPreviewView, Modifier.fillMaxSize())
                if (config.video.fillMode == FillMode.CROP) {
                    CropGuide(fullAspect, targetAspect, Modifier.fillMaxSize())
                }
            }
        }
    }
}

@Composable
private fun PreviewStatusCard(
    config: AppConfig,
    state: StreamState,
    localIp: String,
    onOpenCalibration: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(0.5.dp, WebBorder),
        shape = RoundedCornerShape(8.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val activeColor = when {
                    state.pushActive -> WebSuccess
                    state.recording -> WebError
                    else -> WebTextSecondary
                }
                Box(Modifier.size(8.dp).background(activeColor, CircleShape))
                Spacer(Modifier.width(6.dp))
                Text(
                    when {
                        state.pushActive -> "LIVE"
                        state.recording -> "REC"
                        state.running -> "预览"
                        else -> "摄像头预览"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = activeColor,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    if (state.running) "${state.width}x${state.height}@${state.fps}fps" else config.video.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = WebTextSecondary,
                )
                TextButton(onClick = onOpenCalibration) { Text("画面校准") }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                if (state.running) {
                    "实际 ${state.actualFps}fps · 发送 ${state.sentKbps}kbps · ${formatUptime(state.uptimeSec)}"
                } else {
                    "${config.video.facing.label} · 本机 $localIp"
                },
                style = MaterialTheme.typography.bodySmall,
                color = WebTextSecondary,
            )
        }
    }
}

@Composable
private fun DockStatusLines(
    config: AppConfig,
    state: StreamState,
    localIp: String,
) {
    val activeColor = when {
        state.pushActive -> WebSuccess
        state.recording -> WebError
        else -> WebTextSecondary
    }
    val label = when {
        state.pushActive -> "LIVE"
        state.recording -> "REC"
        state.running -> "预览"
        else -> "摄像头预览"
    }
    val runtime = if (state.running) {
        "实际 ${state.actualFps}fps · 发送 ${state.sentKbps}kbps · ${formatUptime(state.uptimeSec)}"
    } else {
        "${config.video.facing.label} · 本机 $localIp"
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(activeColor, CircleShape))
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = activeColor)
            Spacer(Modifier.width(6.dp))
            Text(
                runtime,
                style = MaterialTheme.typography.bodySmall,
                color = WebTextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        PreviewRecordingStatus(state = state)
    }
}

@Composable
private fun PreviewRecordingStatus(state: StreamState) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (state.recording) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(WebError, CircleShape))
                Spacer(Modifier.width(6.dp))
                Text(
                    "录像中 ${formatUptime(state.recordingSeconds)} · ${formatBytes(state.recordingBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = WebError,
                )
            }
        } else {
            Text(
                if (!state.running) "可独立录像，无需推流" else "录像未开启",
                style = MaterialTheme.typography.bodySmall,
                color = WebTextSecondary,
            )
        }
        state.recordingError?.let {
            Text(
                "录像错误: $it",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun PreviewActionButtons(
    config: AppConfig,
    state: StreamState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onTakePhoto: () -> Unit,
    onSwitchCamera: () -> Unit,
    onRecordingToggle: () -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 48.dp,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Button(
            onClick = { if (state.pushActive) onStop() else onStart() },
            modifier = Modifier.weight(1.4f).height(height),
            shape = RoundedCornerShape(8.dp),
            contentPadding = PaddingValues(horizontal = 4.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (state.pushActive) WebError else WebPrimary,
            ),
        ) {
            Text(
                if (state.pushActive) "停止推流" else "开始推流",
                maxLines = 1,
                fontSize = 13.sp,
            )
        }
        OutlinedButton(
            onClick = onRecordingToggle,
            enabled = !state.starting,
            modifier = Modifier.weight(1.25f).height(height),
            shape = RoundedCornerShape(8.dp),
            contentPadding = PaddingValues(horizontal = 4.dp),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = if (state.recording) WebError else WebPrimary,
                disabledContentColor = WebTextSecondary,
            ),
        ) {
            Text(
                if (state.recording) "停止录像" else "开始录像",
                maxLines = 1,
                fontSize = 13.sp,
            )
        }
        OutlinedButton(
            onClick = onTakePhoto,
            modifier = Modifier.weight(0.95f).height(height),
            shape = RoundedCornerShape(8.dp),
            contentPadding = PaddingValues(horizontal = 4.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = WebPrimary),
        ) {
            Text("拍照", maxLines = 1, fontSize = 13.sp)
        }
        OutlinedButton(
            onClick = onSwitchCamera,
            modifier = Modifier.weight(0.95f).height(height),
            shape = RoundedCornerShape(8.dp),
            contentPadding = PaddingValues(horizontal = 4.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = WebPrimary),
        ) {
            Text(
                if (config.video.facing == CameraFacing.BACK) "切前置" else "切后置",
                maxLines = 1,
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
private fun CurrentTargetsCard(
    config: AppConfig,
    state: StreamState,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(0.5.dp, WebBorder),
        shape = RoundedCornerShape(8.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val enabled = config.targets.filter { it.enabled }
            val statuses = state.targets.associateBy { it.id }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("当前目标", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                if (enabled.isNotEmpty()) {
                    Spacer(Modifier.weight(1f))
                    val streaming = enabled.count { statuses[it.id]?.state == TargetState.STREAMING }
                    val totalKbps = enabled.sumOf { statuses[it.id]?.bitrateKbps ?: 0 }
                    Text(
                        "${enabled.size} 个目标 · $streaming 个推流中" + if (totalKbps > 0) " · ${totalKbps}kbps" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (enabled.isEmpty()) {
                Text("没有启用的推流目标，请到「目标」页添加", style = MaterialTheme.typography.bodySmall)
            } else {
                enabled.forEach { target ->
                    val targetState = statuses[target.id]?.state ?: TargetState.IDLE
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ProtocolBadge(target.protocol)
                        Text(
                            targetIdentifier(target),
                            modifier = Modifier.weight(1f),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.size(7.dp).background(targetColor(targetState), CircleShape)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                targetState.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = targetColor(targetState),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            if (state.lastError != null) {
                Text("最近错误: ${state.lastError}", color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
            }
        }
    }
}

/** 当前目标行里显示的最有区分度标识：RTSP 用地址，GB28181 用平台地址。 */
private fun targetIdentifier(target: PushTarget): String = when (target.protocol) {
    TargetProtocol.RTSP_PUSH -> target.url
        .removePrefix("rtsp://")
        .removePrefix("rtsps://")
        .ifBlank { target.name.ifBlank { target.url } }

    TargetProtocol.GB28181 -> "${target.gb.platformIp}:${target.gb.platformPort}"
}

@Composable
private fun CalibrationDialog(
    config: AppConfig,
    onRotate: () -> Unit,
    onToggleMirror: () -> Unit,
    onCycleFillMode: () -> Unit,
    onResetOrientation: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("画面校准") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "当前：自动 + ${config.video.offsetFor(config.video.facing == CameraFacing.FRONT)}° · " +
                        "镜像 ${if (config.video.mirrorFor(config.video.facing == CameraFacing.FRONT)) "开" else "关"} · " +
                        "填充 ${config.video.fillMode.label}",
                    style = MaterialTheme.typography.bodySmall,
                    color = WebTextSecondary,
                )
                OutlinedButton(onClick = onRotate, modifier = Modifier.fillMaxWidth()) { Text("旋转 90°") }
                OutlinedButton(onClick = onToggleMirror, modifier = Modifier.fillMaxWidth()) {
                    Text(if (config.video.mirrorFor(config.video.facing == CameraFacing.FRONT)) "关闭镜像" else "开启镜像")
                }
                OutlinedButton(onClick = onCycleFillMode, modifier = Modifier.fillMaxWidth()) {
                    Text("填充模式：${config.video.fillMode.label} → ${config.video.fillMode.next.label}")
                }
                OutlinedButton(onClick = onResetOrientation, modifier = Modifier.fillMaxWidth()) { Text("重置方向（0° + 镜像开）") }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
private fun CropGuide(fullAspect: Float, targetAspect: Float, modifier: Modifier) {
    if (fullAspect <= 0f || targetAspect <= 0f) return
    Canvas(modifier) {
        val guide = VideoGeometry.guideBox(fullAspect, targetAspect, size.width, size.height)
        val left = guide.x
        val top = guide.y
        val cw = guide.width
        val ch = guide.height
        val mask = Color(0x66000000)
        drawRect(mask, Offset(0f, 0f), Size(size.width, top))
        drawRect(mask, Offset(0f, top + ch), Size(size.width, size.height - (top + ch)))
        drawRect(mask, Offset(0f, top), Size(left, ch))
        drawRect(mask, Offset(left + cw, top), Size(size.width - (left + cw), ch))
        drawRect(WebPrimary, Offset(left, top), Size(cw, ch), style = Stroke(width = 2.dp.toPx()))
    }
}

@Composable
private fun CameraPreview(
    onPreviewSurface: (Surface?) -> Unit,
    onPreviewView: (TextureView?) -> Unit,
    modifier: Modifier,
) {
    val surfaceRef = remember { arrayOfNulls<Surface>(1) }
    val lastSize = remember { intArrayOf(0, 0) }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).apply {
                onPreviewView(this)
                fun publishSurface(st: SurfaceTexture, width: Int, height: Int) {
                    if (width <= 0 || height <= 0) return
                    if (width == lastSize[0] && height == lastSize[1]) return
                    lastSize[0] = width
                    lastSize[1] = height
                    st.setDefaultBufferSize(width, height)
                    val s = Surface(st)
                    val old = surfaceRef[0]
                    surfaceRef[0] = s
                    onPreviewSurface(s)
                    if (old != null && old != s) {
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            runCatching { old.release() }
                        }, 1000)
                    }
                }

                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        Log.i("CameraPreview", "available ${width}x${height}")
                        publishSurface(st, width, height)
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                        Log.i("CameraPreview", "sizeChanged ${width}x${height}")
                        publishSurface(st, width, height)
                    }

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        onPreviewSurface(null)
                        surfaceRef[0]?.release()
                        surfaceRef[0] = null
                        lastSize[0] = 0
                        lastSize[1] = 0
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
        onRelease = { onPreviewView(null) },
    )
}

@Composable
private fun TargetsTab(
    config: AppConfig,
    state: StreamState,
    onTargetsChanged: (AppConfig) -> Unit,
    onScanFrameListener: (((Image) -> Unit)?) -> Boolean,
) {
    val context = LocalContext.current
    var page by remember { mutableStateOf(0) }
    var showAdd by remember { mutableStateOf(false) }
    var showScan by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<PushTarget?>(null) }

    LaunchedEffect(config.targets.size) {
        page = page.coerceIn(0, (config.targets.size - 1).coerceAtLeast(0))
    }
    val target = config.targets.getOrNull(page)
    LaunchedEffect(target?.id) { draft = null }

    val statuses = state.targets.associateBy { it.id }
    val running = state.running || state.starting

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (config.targets.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    TargetChipRow(
                        targets = config.targets,
                        selected = page,
                        statuses = statuses,
                        onSelect = {
                            page = it
                            draft = null
                        },
                        onAdd = { showAdd = true },
                    )
                }
                TextButton(
                    onClick = { showScan = true },
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) { Text("扫码添加", color = WebPrimary) }
            }
        }
        if (target == null) {
            EmptyTargetCard(
                onAdd = { showAdd = true },
                onScanAdd = { showScan = true },
            )
        } else {
            Box(Modifier.weight(1f)) {
                TargetCard(
                    target = target,
                    draft = draft,
                    status = statuses[target.id],
                    running = running,
                    onDraftChange = { draft = it },
                    onEdit = { draft = target },
                    onCancel = { draft = null },
                    onSave = {
                        draft?.let { d ->
                            onTargetsChanged(config.replaceTarget(page, d))
                            draft = null
                        }
                    },
                    onDelete = {
                        draft = null
                        onTargetsChanged(
                            config.copy(targets = config.targets.filterIndexed { i, _ -> i != page })
                        )
                    },
                )
            }
        }
    }

    if (showAdd) {
        AddTargetDialog(
            existingCount = config.targets.size,
            onDismiss = { showAdd = false },
            onAdd = { t ->
                val list = config.targets + t
                onTargetsChanged(config.copy(targets = list))
                page = list.lastIndex
                draft = null
                showAdd = false
            },
        )
    }
    if (showScan) {
        QrAddTargetDialog(
            config = config,
            existingPipelineFront = if (state.running || state.starting) {
                config.video.facing == CameraFacing.FRONT
            } else {
                null
            },
            onScanFrameListener = onScanFrameListener,
            onDismiss = { showScan = false },
            onAdd = { t ->
                val list = config.targets + t
                onTargetsChanged(config.copy(targets = list))
                page = list.lastIndex
                draft = null
                showScan = false
                Toast.makeText(
                    context,
                    "已扫码添加目标：${t.name.ifBlank { "未命名" }}",
                    Toast.LENGTH_SHORT,
                ).show()
            },
        )
    }
}

@Composable
private fun TargetChipRow(
    targets: List<PushTarget>,
    selected: Int,
    statuses: Map<String, TargetStatus>,
    onSelect: (Int) -> Unit,
    onAdd: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        targets.forEachIndexed { i, t ->
            val on = i == selected
            val st = statuses[t.id]?.state
            Surface(
                onClick = { onSelect(i) },
                shape = RoundedCornerShape(50),
                color = if (on) WebPrimary else MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, if (on) WebPrimary else WebBorder),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(7.dp).background(
                            when {
                                st != null -> targetColor(st)
                                on -> Color.White
                                else -> WebTextSecondary
                            },
                            CircleShape,
                        )
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        t.name.ifBlank { "未命名" },
                        style = MaterialTheme.typography.labelMedium,
                        color = if (on) Color.White else WebTextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 130.dp),
                    )
                }
            }
        }
        TextButton(onClick = onAdd, contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text("+ 添加", color = WebPrimary)
        }
    }
}

@Composable
private fun EmptyTargetCard(onAdd: () -> Unit, onScanAdd: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(0.5.dp, WebBorder),
        shape = RoundedCornerShape(8.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("还没有推流目标", style = MaterialTheme.typography.titleMedium, color = WebTextPrimary)
            Text(
                "添加目标时先选择协议，再填写对应参数。",
                style = MaterialTheme.typography.bodySmall,
                color = WebTextSecondary,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAdd, shape = RoundedCornerShape(8.dp)) {
                    Text("+ 添加目标")
                }
                OutlinedButton(onClick = onScanAdd, shape = RoundedCornerShape(8.dp)) {
                    Text("扫码添加")
                }
            }
        }
    }
}

@Composable
private fun TargetCard(
    target: PushTarget,
    draft: PushTarget?,
    status: TargetStatus?,
    running: Boolean,
    onDraftChange: (PushTarget) -> Unit,
    onEdit: () -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
) {
    val view = draft ?: target
    val editing = draft != null
    Card(
        modifier = Modifier.fillMaxSize(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(0.5.dp, WebBorder),
        shape = RoundedCornerShape(8.dp),
    ) {
        Column(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TargetHeader(
                    target = view,
                    editing = editing,
                    status = status,
                    onDraftChange = onDraftChange,
                )
                HorizontalDivider(thickness = 0.5.dp, color = WebBorder)
                if (view.protocol == TargetProtocol.GB28181) {
                    if (editing) {
                        GbEditForm(view.gb) { onDraftChange(view.copy(gb = it)) }
                    } else {
                        GbReadOnly(view.gb)
                    }
                } else {
                    if (editing) {
                        RtspEditForm(view) { onDraftChange(view.copy(url = it)) }
                    } else {
                        RtspReadOnly(view)
                    }
                }
                if (status != null) {
                    HorizontalDivider(thickness = 0.5.dp, color = WebBorder)
                    TargetStatusSection(status)
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = WebBorder)
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                if (running && editing) {
                    Text(
                        "保存后该目标会重新连接，其他目标不受影响",
                        style = MaterialTheme.typography.bodySmall,
                        color = WebTextSecondary,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (editing) {
                        Button(
                            onClick = onSave,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp),
                        ) { Text("保存") }
                        OutlinedButton(
                            onClick = onCancel,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp),
                        ) { Text("取消") }
                    } else {
                        Button(
                            onClick = onEdit,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp),
                        ) { Text("修改") }
                        TextButton(onClick = onDelete) {
                            Text("删除", color = WebError)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TargetHeader(
    target: PushTarget,
    editing: Boolean,
    status: TargetStatus?,
    onDraftChange: (PushTarget) -> Unit,
) {
    if (editing) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = target.name,
                    onValueChange = { onDraftChange(target.copy(name = it)) },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(10.dp))
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Switch(
                        checked = target.enabled,
                        onCheckedChange = { onDraftChange(target.copy(enabled = it)) },
                    )
                    Text(
                        if (target.enabled) "启用" else "停用",
                        style = MaterialTheme.typography.labelSmall,
                        color = WebTextSecondary,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProtocolBadge(target.protocol)
                Spacer(Modifier.width(8.dp))
                Text(
                    "协议不可直接切换，如需更换请删除后重新添加",
                    style = MaterialTheme.typography.bodySmall,
                    color = WebTextSecondary,
                )
            }
        }
    } else {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    target.name.ifBlank { "未命名" },
                    style = MaterialTheme.typography.titleMedium,
                    color = WebTextPrimary,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ProtocolBadge(target.protocol)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (target.enabled) "已启用" else "已停用",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (target.enabled) WebSuccess else WebTextSecondary,
                    )
                }
            }
            if (status != null) TargetStatePill(status)
        }
    }
}

@Composable
private fun ProtocolBadge(protocol: TargetProtocol) {
    Text(
        protocol.label,
        style = MaterialTheme.typography.labelSmall,
        color = WebPrimary,
        modifier = Modifier
            .background(WebBlueBg, RoundedCornerShape(4.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

@Composable
private fun TargetStatePill(status: TargetStatus) {
    val (bg, fg) = when (status.state) {
        TargetState.STREAMING -> WebSuccessBg to WebSuccess
        TargetState.ERROR -> WebErrorBg to WebError
        TargetState.CONNECTING, TargetState.RETRYING, TargetState.IDLE -> WebWarningBg to WebWarning
        TargetState.STOPPED -> WebDisabledBg to WebTextSecondary
    }
    Text(
        status.state.label,
        style = MaterialTheme.typography.labelMedium,
        color = fg,
        modifier = Modifier
            .background(bg, RoundedCornerShape(20.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.labelSmall,
            color = WebPrimary,
            modifier = Modifier.padding(bottom = 2.dp),
        )
        content()
    }
}

@Composable
private fun InfoRow(
    label: String,
    value: String,
    mono: Boolean = false,
    copy: Boolean = false,
) {
    val clipboard = LocalClipboardManager.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            modifier = Modifier.width(88.dp),
            style = MaterialTheme.typography.bodySmall,
            color = WebTextSecondary,
        )
        Text(
            value,
            modifier = Modifier.weight(1f),
            style = if (mono) {
                MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            } else {
                MaterialTheme.typography.bodyMedium
            },
            color = WebTextPrimary,
        )
        if (copy) {
            TextButton(
                onClick = { clipboard.setText(AnnotatedString(value)) },
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
            ) {
                Text("复制", fontSize = 11.sp, color = WebPrimary)
            }
        }
    }
}

@Composable
private fun GbReadOnly(gb: GbConfig) {
    Section("平台连接") {
        InfoRow("地址", "${gb.platformIp}:${gb.platformPort}", mono = true)
        InfoRow("SIP 传输", gb.transport.label)
    }
    HorizontalDivider(thickness = 0.5.dp, color = WebBorder)
    Section("认证") {
        InfoRow("用户名", gb.username.ifBlank { gb.deviceId }, mono = gb.username.isNotBlank())
        InfoRow("密码", "••••••••")
    }
    HorizontalDivider(thickness = 0.5.dp, color = WebBorder)
    Section("SIP 设备") {
        InfoRow("SIP 域", gb.sipDomain, mono = true)
        InfoRow("设备名称", gb.deviceName)
        InfoRow("设备 ID", gb.deviceId, mono = true, copy = true)
        InfoRow("通道 ID", gb.channelId, mono = true, copy = true)
        InfoRow("报警 ID", gb.alarmChannelId, mono = true, copy = true)
    }
    HorizontalDivider(thickness = 0.5.dp, color = WebBorder)
    Section("高级") {
        InfoRow("平台 ID", gb.platformId, mono = true, copy = true)
        InfoRow("心跳", "${gb.heartbeatSec}s")
        InfoRow("RTP MTU", "${gb.rtpMtu}B")
    }
}

@Composable
private fun RtspReadOnly(target: PushTarget) {
    Section("连接") {
        InfoRow("地址", target.url, mono = true, copy = true)
    }
    Text(
        "RTSP 推流目标。修改保存后只重连当前目标。",
        style = MaterialTheme.typography.bodySmall,
        color = WebTextSecondary,
    )
}

@Composable
private fun GbEditForm(gb: GbConfig, onChange: (GbConfig) -> Unit) {
    Section("平台连接") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GbField("平台 IP", gb.platformIp, Modifier.weight(1.8f), true) {
                onChange(gb.copy(platformIp = it))
            }
            GbField("端口", gb.platformPort.toString(), Modifier.weight(1f), true, number = true) {
                it.toIntOrNull()?.let { p -> onChange(gb.copy(platformPort = p)) }
            }
        }
        ChoiceDropdown(
            "SIP 传输",
            gb.transport.label,
            GbTransport.entries.map { it.label },
            Modifier.fillMaxWidth(),
        ) { text ->
            onChange(gb.copy(transport = GbTransport.entries.first { it.label == text }))
        }
    }
    HorizontalDivider(thickness = 0.5.dp, color = WebBorder)
    Section("认证") {
        GbField(
            "SIP 认证用户名（留空使用设备 ID）",
            gb.username,
            Modifier.fillMaxWidth(),
            true,
            mono = true,
        ) { onChange(gb.copy(username = it)) }
        PasswordField(
            "密码",
            gb.password,
            Modifier.fillMaxWidth(),
        ) { onChange(gb.copy(password = it)) }
    }
    HorizontalDivider(thickness = 0.5.dp, color = WebBorder)
    Section("SIP 设备") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GbField("SIP 域", gb.sipDomain, Modifier.weight(1f), true, number = true) {
                onChange(gb.copy(sipDomain = it))
            }
            GbField("设备名称", gb.deviceName, Modifier.weight(1f), true) {
                onChange(gb.copy(deviceName = it))
            }
        }
        GbField("设备 SIP ID", gb.deviceId, Modifier.fillMaxWidth(), true, number = true, mono = true) {
            onChange(gb.copy(deviceId = it))
        }
        GbField("通道 SIP ID", gb.channelId, Modifier.fillMaxWidth(), true, number = true, mono = true) {
            onChange(gb.copy(channelId = it))
        }
        GbField("报警通道 SIP ID", gb.alarmChannelId, Modifier.fillMaxWidth(), true, number = true, mono = true) {
            onChange(gb.copy(alarmChannelId = it))
        }
    }
    HorizontalDivider(thickness = 0.5.dp, color = WebBorder)
    Section("高级") {
        GbField("平台 ID", gb.platformId, Modifier.fillMaxWidth(), true, number = true, mono = true) {
            onChange(gb.copy(platformId = it))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GbField("心跳 (s)", gb.heartbeatSec.toString(), Modifier.weight(1f), true, number = true) {
                it.toIntOrNull()?.let { s -> onChange(gb.copy(heartbeatSec = s)) }
            }
            GbField("RTP MTU", gb.rtpMtu.toString(), Modifier.weight(1f), true, number = true) {
                it.toIntOrNull()?.let { m -> onChange(gb.copy(rtpMtu = m)) }
            }
        }
    }
}

@Composable
private fun RtspEditForm(target: PushTarget, onUrlChange: (String) -> Unit) {
    Section("连接") {
        OutlinedTextField(
            value = target.url,
            onValueChange = onUrlChange,
            label = { Text("RTSP 推流地址") },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun TargetStatusSection(status: TargetStatus) {
    Section("运行状态") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(targetColor(status.state), CircleShape))
            Spacer(Modifier.width(6.dp))
            Text(
                "${status.state.label} · ${status.detail}",
                style = MaterialTheme.typography.bodySmall,
                color = WebTextSecondary,
            )
        }
        if (status.bitrateKbps > 0) {
            Text(
                "${status.bitrateKbps} kbps",
                style = MaterialTheme.typography.bodySmall,
                color = WebTextSecondary,
            )
        }
    }
}

@Composable
private fun AddTargetDialog(
    existingCount: Int,
    onDismiss: () -> Unit,
    onAdd: (PushTarget) -> Unit,
) {
    val defaults = remember { GbConfig() }
    var protocol by remember { mutableStateOf(TargetProtocol.RTSP_PUSH) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf(PushTarget.DEFAULT_URL) }
    var gbIp by remember { mutableStateOf(defaults.platformIp) }
    var gbPort by remember { mutableStateOf(defaults.platformPort.toString()) }
    var gbTransport by remember { mutableStateOf(defaults.transport) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf(defaults.password) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加推流目标") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ChoiceDropdown(
                    "协议",
                    protocol.label,
                    TargetProtocol.entries.map { it.label },
                    Modifier.fillMaxWidth(),
                ) { text ->
                    protocol = TargetProtocol.entries.first { it.label == text }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                when (protocol) {
                    TargetProtocol.RTSP_PUSH -> OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text("RTSP 推流地址") },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    TargetProtocol.GB28181 -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GbField("平台 IP", gbIp, Modifier.weight(1.8f), true) { gbIp = it }
                            GbField("端口", gbPort, Modifier.weight(1f), true, number = true) { gbPort = it }
                        }
                        ChoiceDropdown(
                            "SIP 传输",
                            gbTransport.label,
                            GbTransport.entries.map { it.label },
                            Modifier.fillMaxWidth(),
                        ) { text ->
                            gbTransport = GbTransport.entries.first { it.label == text }
                        }
                        GbField(
                            "SIP 认证用户名（留空使用设备 ID）",
                            username,
                            Modifier.fillMaxWidth(),
                            true,
                            mono = true,
                        ) { username = it }
                        PasswordField(
                            "密码",
                            password,
                            Modifier.fillMaxWidth(),
                        ) { password = it }
                        Text(
                            "创建后可在目标卡片里继续修改 SIP ID 等参数。",
                            style = MaterialTheme.typography.bodySmall,
                            color = WebTextSecondary,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val n = name.ifBlank { "${protocol.label} ${existingCount + 1}" }
                val target = when (protocol) {
                    TargetProtocol.RTSP_PUSH -> PushTarget(
                        name = n,
                        protocol = TargetProtocol.RTSP_PUSH,
                        url = url,
                    )

                    TargetProtocol.GB28181 -> PushTarget(
                        name = n,
                        protocol = TargetProtocol.GB28181,
                        gb = GbConfig(
                            platformIp = gbIp,
                            platformPort = gbPort.toIntOrNull() ?: defaults.platformPort,
                            transport = gbTransport,
                            username = username,
                            password = password,
                        ),
                    )
                }
                onAdd(target)
            }) { Text("添加") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

private fun AppConfig.replaceTarget(index: Int, target: PushTarget): AppConfig {
    val list = targets.toMutableList()
    if (index in list.indices) list[index] = target
    return copy(targets = list)
}

@Composable
private fun ParamsTab(
    config: AppConfig,
    state: StreamState,
    onConfigChange: (AppConfig) -> Unit,
) {
    val running = state.running || state.starting
    val v = config.video
    val actualW = if (state.running && state.width > 0) state.width else v.width
    val actualH = if (state.running && state.height > 0) state.height else v.height
    var showCustom by remember { mutableStateOf(false) }
    var customW by remember { mutableStateOf(v.width.toString()) }
    var customH by remember { mutableStateOf(v.height.toString()) }
    var showOsd by remember { mutableStateOf(false) }
    var showRecording by remember { mutableStateOf(false) }
    val osdDeviceName = config.targets.firstOrNull { it.protocol == TargetProtocol.GB28181 }
        ?.gb?.deviceName
        ?: config.targets.firstOrNull()?.name
        ?: "CammerPhone"
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "输出分辨率 ${v.width}x${v.height}" +
                if (state.running) "（内容旋转 ${state.rotationDeg}°）" else "",
            style = MaterialTheme.typography.bodySmall,
            color = WebTextSecondary,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceDropdown(
                "分辨率", "${v.width}x${v.height}",
                listOf("3840x2160", "1920x1080", "1280x720", "960x540", "640x480", "640x360", "自定义…"),
                Modifier.weight(1f), true,
            ) { text ->
                if (text == "自定义…") {
                    customW = v.width.toString()
                    customH = v.height.toString()
                    showCustom = true
                } else {
                    val (w, h) = text.split("x").map { it.toInt() }
                    onConfigChange(config.copy(video = v.copy(width = w, height = h)))
                }
            }
            ChoiceDropdown(
                "帧率", v.fpsLabel,
                listOf("Auto", "15fps", "20fps", "24fps", "25fps", "30fps"),
                Modifier.weight(1f), true,
            ) {
                val next = if (it == "Auto") VideoConfig.FPS_AUTO else it.removeSuffix("fps").toInt()
                onConfigChange(config.copy(video = v.copy(fps = next)))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceDropdown(
                "视频码率", "${v.bitrateKbps}kbps",
                listOf(
                    "1000kbps", "1500kbps", "2000kbps", "3000kbps", "4000kbps",
                    "6000kbps", "8000kbps", "12000kbps", "16000kbps", "20000kbps",
                ),
                Modifier.weight(1f), true,
            ) {
                onConfigChange(config.copy(video = v.copy(bitrateKbps = it.removeSuffix("kbps").toInt())))
            }
            ChoiceDropdown("关键帧", "${v.keyFrameIntervalSec}s", listOf("1s", "2s", "3s", "5s"), Modifier.weight(1f), true) {
                onConfigChange(config.copy(video = v.copy(keyFrameIntervalSec = it.removeSuffix("s").toInt())))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceDropdown("摄像头", v.facing.label, listOf("后置", "前置"), Modifier.weight(1f), true) {
                onConfigChange(config.copy(video = v.copy(facing = if (it == "前置") CameraFacing.FRONT else CameraFacing.BACK)))
            }
            ChoiceDropdown(
                "画面旋转（自动偏移）", if (v.offsetFor(v.facing == CameraFacing.FRONT) == 0) "自动" else "自动 + ${v.offsetFor(v.facing == CameraFacing.FRONT)}°",
                listOf("自动", "自动 + 90°", "自动 + 180°", "自动 + 270°"),
                Modifier.weight(1f), true,
            ) {
                val next = when (it) {
                    "自动 + 90°" -> 90
                    "自动 + 180°" -> 180
                    "自动 + 270°" -> 270
                    else -> 0
                }
                onConfigChange(config.copy(video = v.withOffsetFor(v.facing == CameraFacing.FRONT, next)))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceDropdown(
                "画面填充",
                v.fillMode.label,
                FillMode.entries.map { it.label },
                Modifier.weight(1f),
                true,
            ) { text ->
                val mode = FillMode.entries.first { it.label == text }
                onConfigChange(config.copy(video = v.copy(fillMode = mode)))
            }
            Spacer(Modifier.weight(1f))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("画面镜像（左右翻转）", modifier = Modifier.weight(1f))
            Switch(checked = v.mirrorFor(v.facing == CameraFacing.FRONT), enabled = true, onCheckedChange = { onConfigChange(config.copy(video = v.withMirrorFor(v.facing == CameraFacing.FRONT, it))) })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("采集音频", modifier = Modifier.weight(1f))
            Switch(checked = config.audio.enabled, enabled = !running, onCheckedChange = {
                onConfigChange(config.copy(audio = config.audio.copy(enabled = it)))
            })
        }
        if (config.audio.enabled) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceDropdown("采样率", "${config.audio.sampleRate}Hz", listOf("16000Hz", "32000Hz", "44100Hz"), Modifier.weight(1f), !running) {
                    onConfigChange(config.copy(audio = config.audio.copy(sampleRate = it.removeSuffix("Hz").toInt())))
                }
                ChoiceDropdown(
                    "声道", if (config.audio.channels == 1) "单声道" else "双声道",
                    listOf("单声道", "双声道"), Modifier.weight(1f), !running,
                ) {
                    onConfigChange(config.copy(audio = config.audio.copy(channels = if (it == "双声道") 2 else 1)))
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("OSD 字幕", style = MaterialTheme.typography.bodyMedium)
                Text(
                    buildString {
                        if (config.osd.enabled) {
                            val first = config.osd.line1.ifBlank { osdDeviceName }
                            append("$first / 本地时间(ms)")
                        }
                        if (config.osd.perfEnabled) {
                            if (isNotEmpty()) append(" + ")
                            append("右上角性能")
                        }
                        if (isEmpty()) append("已关闭")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = WebTextSecondary,
                )
            }
            TextButton(onClick = { showOsd = true }) { Text("设置") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("本地录像", style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (state.recording) {
                        "录像中 ${formatUptime(state.recordingSeconds)} · " +
                            "${formatBytes(state.recordingBytes)} · ${state.recordingSegments} 段"
                    } else {
                        "上限 ${config.recording.maxSizeMb / 1024}GB · " +
                            "片段 ${config.recording.segmentSeconds}s · 循环覆盖"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.recording) WebError else WebTextSecondary,
                )
                state.recordingError?.let {
                    Text("录像错误: $it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
            TextButton(onClick = { showRecording = true }) { Text("设置") }
        }
        if (running) {
            Text(
                "分辨率/帧率/码率/画面方向实时生效，不重启推流；音频参数需停止后修改",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(8.dp))
    }

    if (showOsd) {
        AlertDialog(
            onDismissRequest = { showOsd = false },
            title = { Text("OSD 字幕") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("显示设备名/时间（左上角）", modifier = Modifier.weight(1f))
                        Switch(
                            checked = config.osd.enabled,
                            onCheckedChange = {
                                onConfigChange(config.copy(osd = config.osd.copy(enabled = it)))
                            },
                        )
                    }
                    OutlinedTextField(
                        value = config.osd.line1,
                        onValueChange = {
                            onConfigChange(config.copy(osd = config.osd.copy(line1 = it)))
                        },
                        label = { Text("第一行字幕") },
                        placeholder = { Text(osdDeviceName) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "留空使用设备名：$osdDeviceName",
                        style = MaterialTheme.typography.bodySmall,
                        color = WebTextSecondary,
                    )
                    Text(
                        "第二行：本地时间 ${OsdText.TIME_PATTERN}",
                        style = MaterialTheme.typography.bodySmall,
                        color = WebTextSecondary,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("右上角性能信息", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "分辨率 / 帧率 / 码率 / CPU / 主频 / 温度 / 电量 / 运行时长",
                                style = MaterialTheme.typography.bodySmall,
                                color = WebTextSecondary,
                            )
                        }
                        Switch(
                            checked = config.osd.perfEnabled,
                            onCheckedChange = {
                                onConfigChange(config.copy(osd = config.osd.copy(perfEnabled = it)))
                            },
                        )
                    }
                    Text(
                        "OSD 修改实时生效，不会重启推流",
                        style = MaterialTheme.typography.bodySmall,
                        color = WebSuccess,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showOsd = false }) { Text("关闭") }
            },
        )
    }

    if (showRecording) {
        var recPath by remember(config.recording.directory) { mutableStateOf(config.recording.directory) }
        var recMaxMb by remember(config.recording.maxSizeMb) { mutableStateOf(config.recording.maxSizeMb.toString()) }
        var recSegment by remember(config.recording.segmentSeconds) { mutableStateOf(config.recording.segmentSeconds.toString()) }
        var recAuto by remember(config.recording.autoStart) { mutableStateOf(config.recording.autoStart) }
        AlertDialog(
            onDismissRequest = { showRecording = false },
            title = { Text("本地录像") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = recPath,
                        onValueChange = { recPath = it },
                        label = { Text("录像目录") },
                        placeholder = { Text("留空使用默认目录") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "默认目录：App 外部文件目录/recordings；自定义路径必须绝对、可写。",
                        style = MaterialTheme.typography.bodySmall,
                        color = WebTextSecondary,
                    )
                    if (recPath.isNotBlank()) {
                        TextButton(onClick = { recPath = "" }) { Text("恢复默认目录") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = recMaxMb,
                            onValueChange = { recMaxMb = it.filter(Char::isDigit).take(7) },
                            label = { Text("最大空间(MB)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = recSegment,
                            onValueChange = { recSegment = it.filter(Char::isDigit).take(4) },
                            label = { Text("片段秒数") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        "当前占用 ${formatBytes(state.recordingBytes)} · ${state.recordingSegments} 个片段" +
                            if (state.recording) "（录像中）" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = WebTextSecondary,
                    )
                    if (!config.audio.enabled) {
                        Text(
                            "音频未开启，录像只会保存视频；需要音视频请先在参数页开启采集音频。",
                            style = MaterialTheme.typography.bodySmall,
                            color = WebWarning,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("开始推流时自动录像", modifier = Modifier.weight(1f))
                        Switch(checked = recAuto, onCheckedChange = { recAuto = it })
                    }
                    Text(
                        "录像开关状态会自动保存；App 被强杀或重启后，回到 App 会自动恢复录像。",
                        style = MaterialTheme.typography.bodySmall,
                        color = WebTextSecondary,
                    )
                    if (running) {
                        Text(
                            "修改路径会重启录像；容量/片段时长在下一次切换或清理时生效。",
                            style = MaterialTheme.typography.labelSmall,
                            color = WebTextSecondary,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val maxMb = recMaxMb.toIntOrNull()?.coerceIn(256, 1_048_576)
                        ?: config.recording.maxSizeMb
                    val seg = recSegment.toIntOrNull()?.coerceIn(10, 3600)
                        ?: config.recording.segmentSeconds
                    onConfigChange(
                        config.copy(
                            recording = config.recording.copy(
                                directory = recPath.trim(),
                                maxSizeMb = maxMb,
                                segmentSeconds = seg,
                                autoStart = recAuto,
                            )
                        )
                    )
                    showRecording = false
                }) { Text("应用") }
            },
            dismissButton = {
                TextButton(onClick = { showRecording = false }) { Text("取消") }
            },
        )
    }

    if (showCustom) {
        AlertDialog(
            onDismissRequest = { showCustom = false },
            title = { Text("自定义分辨率") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = customW,
                            onValueChange = { customW = it.filter(Char::isDigit).take(4) },
                            label = { Text("宽") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = customH,
                            onValueChange = { customH = it.filter(Char::isDigit).take(4) },
                            label = { Text("高") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        "宽高需为偶数，且不超过手机编码能力；不支持时会自动回退到最近的支持分辨率。",
                        style = MaterialTheme.typography.bodySmall,
                        color = WebTextSecondary,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val w = ((customW.toIntOrNull() ?: v.width) / 2 * 2).coerceIn(160, 4096)
                    val h = ((customH.toIntOrNull() ?: v.height) / 2 * 2).coerceIn(120, 4096)
                    onConfigChange(config.copy(video = v.copy(width = w, height = h)))
                    showCustom = false
                }) { Text("应用") }
            },
            dismissButton = { TextButton(onClick = { showCustom = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun PasswordField(
    label: String,
    value: String,
    modifier: Modifier,
    onChange: (String) -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (visible) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                EyeIcon(visible)
            }
        },
        modifier = modifier,
    )
}

@Composable
private fun EyeIcon(visible: Boolean) {
    val color = if (visible) WebPrimary else WebTextSecondary
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.6.dp.toPx()
        drawOval(
            color = color,
            topLeft = Offset(w * 0.08f, h * 0.28f),
            size = Size(w * 0.84f, h * 0.44f),
            style = Stroke(width = stroke),
        )
        drawCircle(
            color = color,
            radius = h * 0.12f,
            center = Offset(w / 2f, h / 2f),
        )
        if (!visible) {
            drawLine(
                color = color,
                start = Offset(w * 0.20f, h * 0.80f),
                end = Offset(w * 0.80f, h * 0.20f),
                strokeWidth = stroke,
            )
        }
    }
}

@Composable
private fun GbField(
    label: String,
    value: String,
    modifier: Modifier,
    enabled: Boolean,
    number: Boolean = false,
    mono: Boolean = false,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        textStyle = if (mono) {
            MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
        } else {
            MaterialTheme.typography.bodyMedium
        },
        keyboardOptions = KeyboardOptions(keyboardType = if (number) KeyboardType.Number else KeyboardType.Text),
        modifier = modifier,
    )
}

@Composable
private fun LogsTab(state: StreamState) {
    val lines = state.logs.takeLast(100)
    val listState = rememberLazyListState()
    LaunchedEffect(lines.size, lines.lastOrNull()) {
        if (lines.isNotEmpty()) listState.scrollToItem(lines.lastIndex)
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Card(
            modifier = Modifier.weight(1f),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(0.5.dp, WebBorder),
            shape = RoundedCornerShape(8.dp),
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "运行日志",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "最近 ${lines.size} 条",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HorizontalDivider(thickness = 0.5.dp, color = WebBorder)
                if (lines.isEmpty()) {
                    Box(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "暂无日志",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(lines.size) { index ->
                            Text(
                                lines[index],
                                modifier = Modifier.fillMaxWidth(),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (state.lastError != null) {
                    HorizontalDivider(thickness = 0.5.dp, color = WebBorder)
                    Text(
                        "最近错误: ${state.lastError}",
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 11.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChoiceDropdown(
    label: String,
    value: String,
    options: List<String>,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box {
            OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                Text(value)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option) },
                        onClick = {
                            expanded = false
                            onSelect(option)
                        },
                    )
                }
            }
        }
    }
}

private fun targetColor(state: TargetState): Color = when (state) {
    TargetState.STREAMING -> WebSuccess
    TargetState.CONNECTING, TargetState.RETRYING, TargetState.IDLE -> WebWarning
    TargetState.ERROR -> WebError
    TargetState.STOPPED -> WebTextSecondary
}

private fun formatUptime(sec: Long): String {
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

private fun formatBytes(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return when {
        mb >= 1024 -> "%.1fGB".format(mb / 1024.0)
        mb >= 1 -> "%.0fMB".format(mb)
        else -> "${bytes}B"
    }
}


