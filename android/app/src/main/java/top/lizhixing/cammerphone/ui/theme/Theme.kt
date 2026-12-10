package top.lizhixing.cammerphone.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
    primary = Color(0xFF3DDC97),
    onPrimary = Color(0xFF002114),
    primaryContainer = Color(0xFF005236),
    onPrimaryContainer = Color(0xFF9CF7C7),
    secondary = Color(0xFF8FD5FF),
    onSecondary = Color(0xFF00344A),
    background = Color(0xFF0B0F12),
    onBackground = Color(0xFFE1E7EA),
    surface = Color(0xFF12181D),
    onSurface = Color(0xFFE1E7EA),
    surfaceVariant = Color(0xFF1C252B),
    onSurfaceVariant = Color(0xFFB8C4CB),
    error = Color(0xFFFFB4AB),
)

@Composable
fun CammerPhoneTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = DarkColors, content = content)
}
