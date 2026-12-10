package top.lizhixing.cammerphone.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = WebPrimary,
    onPrimary = Color.White,
    primaryContainer = WebBlueBg,
    onPrimaryContainer = WebPrimaryDark,
    secondary = WebPrimaryHover,
    onSecondary = Color.White,
    background = WebPageBg,
    onBackground = WebTextPrimary,
    surface = Color.White,
    onSurface = WebTextPrimary,
    surfaceVariant = WebPageBg,
    onSurfaceVariant = WebTextSecondary,
    outline = WebBorder,
    error = WebError,
    onError = Color.White,
    errorContainer = WebErrorBg,
    onErrorContainer = Color(0xFF8C1D18),
)

@Composable
fun CammerPhoneTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = LightColors, content = content)
}
