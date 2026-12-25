package net.sisyphos.app.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

/** The owner's choice in the settings; the system decides until they choose. */
enum class ThemeChoice(val key: String) {
    SYSTEM("system"), LIGHT("light"), DARK("dark");

    companion object {
        fun parse(key: String?): ThemeChoice = entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

private val StoneShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun SisyphosTheme(choice: ThemeChoice = ThemeChoice.SYSTEM, content: @Composable () -> Unit) {
    val wanted = when (choice) {
        ThemeChoice.SYSTEM -> isSystemInDarkTheme()
        ThemeChoice.LIGHT -> false
        ThemeChoice.DARK -> true
    }
    Daybreak(wanted) { dark -> Colors(dark, content) }
}

@Composable
private fun Colors(dark: Boolean, content: @Composable () -> Unit) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        // Runs before the effects of the screens inside: a sky under the status bar has the last word.
        DisposableEffect(view, dark) {
            (view.context as? Activity)?.window?.let { WindowCompat.getInsetsController(it, view) }?.run {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
            onDispose {}
        }
    }
    CompositionLocalProvider(
        LocalStoneColors provides if (dark) NightColors else DayColors,
        LocalStill provides rememberStill(),
    ) {
        MaterialTheme(
            colorScheme = if (dark) NightStone else DayStone,
            typography = SisyphosTypography,
            shapes = StoneShapes,
            content = content,
        )
    }
}

/** Short for the colours that the Material scheme does not have. */
val MaterialTheme.stone: StoneColors
    @Composable @ReadOnlyComposable get() = LocalStoneColors.current
