package net.sisyphos.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val SisyphosColors = darkColorScheme(
    primary = Amber,
    onPrimary = OnAmber,
    primaryContainer = SurfaceHigh,
    onPrimaryContainer = Amber,
    secondary = Amber,
    onSecondary = OnAmber,
    background = Ground,
    onBackground = TextPrimary,
    surface = SurfaceLow,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceHigh,
    onSurfaceVariant = TextMuted,
    surfaceContainerLowest = Ground,
    surfaceContainerLow = SurfaceLow,
    surfaceContainer = SurfaceLow,
    surfaceContainerHigh = SurfaceHigh,
    surfaceContainerHighest = SurfaceHigh,
    outline = TextMuted,
    outlineVariant = Outline,
    error = ErrorRed,
)

/** Dark only, no dynamic color (A16). */
@Composable
fun SisyphosTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = SisyphosColors, typography = SisyphosTypography, content = content)
}
