package dev.handtrace.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val HandTraceTeal = Color(0xFF39E1B0)
val HandTraceBlue = Color(0xFF7AA2FF)
val HandTraceAmber = Color(0xFFF2A93B)
val HandTraceRed = Color(0xFFE86A6A)
val HandTraceBackground = Color(0xFF0B1020)
val HandTraceSurface = Color(0xFF151C33)
val HandTraceSurfaceAlt = Color(0xFF1E2745)

private val colorScheme = darkColorScheme(
    primary = HandTraceTeal,
    onPrimary = Color(0xFF04160F),
    secondary = HandTraceBlue,
    onSecondary = Color(0xFF06101F),
    tertiary = HandTraceAmber,
    background = HandTraceBackground,
    onBackground = Color(0xFFE6ECFF),
    surface = HandTraceSurface,
    onSurface = Color(0xFFE6ECFF),
    surfaceVariant = HandTraceSurfaceAlt,
    onSurfaceVariant = Color(0xFFB9C4E0),
    error = HandTraceRed,
)

@Composable
fun HandTraceTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colorScheme, content = content)
}
