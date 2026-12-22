package net.sisyphos.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Stone, and three colours that each mean one thing: lichen (the scheme's primary) is alive, ready, chosen or the main
 * action; ochre is at work or needs a look; brick (the scheme's error) went wrong. Every text pair reaches 4.5:1.
 */
internal val NightStone: ColorScheme = darkColorScheme(
    primary = Color(0xFFC9CF7E),
    onPrimary = Color(0xFF23260B),
    primaryContainer = Color(0xFF3B3E28),
    onPrimaryContainer = Color(0xFFE1E6A8),
    secondary = Color(0xFFBFBFB4),
    onSecondary = Color(0xFF22221F),
    secondaryContainer = Color(0xFF3B3E28),
    onSecondaryContainer = Color(0xFFE1E6A8),
    tertiary = Color(0xFFE2AE5C),
    onTertiary = Color(0xFF2B1D05),
    tertiaryContainer = Color(0xFF3A2F19),
    onTertiaryContainer = Color(0xFFF2D9AC),
    background = Color(0xFF1B1B19),
    onBackground = Color(0xFFECEBE3),
    surface = Color(0xFF1B1B19),
    onSurface = Color(0xFFECEBE3),
    surfaceVariant = Color(0xFF343530),
    onSurfaceVariant = Color(0xFFBFBFB4),
    surfaceContainerLowest = Color(0xFF141412),
    surfaceContainerLow = Color(0xFF22221F),
    surfaceContainer = Color(0xFF292A26),
    surfaceContainerHigh = Color(0xFF343530),
    surfaceContainerHighest = Color(0xFF42433D),
    inverseSurface = Color(0xFFECEBE3),
    inverseOnSurface = Color(0xFF22221F),
    inversePrimary = Color(0xFF565F1B),
    outline = Color(0xFF9FA095),
    outlineVariant = Color(0xFF42433D),
    error = Color(0xFFEE917C),
    onError = Color(0xFF3A1208),
    errorContainer = Color(0xFF43261F),
    onErrorContainer = Color(0xFFFAD3C8),
    surfaceTint = Color.Transparent,
)

internal val DayStone: ColorScheme = lightColorScheme(
    primary = Color(0xFF565F1B),
    onPrimary = Color(0xFFFBFCEE),
    primaryContainer = Color(0xFFDCE2A6),
    onPrimaryContainer = Color(0xFF2B3007),
    secondary = Color(0xFF4B4E45),
    onSecondary = Color(0xFFFDFDFA),
    secondaryContainer = Color(0xFFDCE2A6),
    onSecondaryContainer = Color(0xFF2B3007),
    tertiary = Color(0xFF85570B),
    onTertiary = Color(0xFFFFFBF3),
    tertiaryContainer = Color(0xFFF4E2BF),
    onTertiaryContainer = Color(0xFF3F2903),
    background = Color(0xFFF0F0EA),
    onBackground = Color(0xFF1C1E19),
    surface = Color(0xFFF0F0EA),
    onSurface = Color(0xFF1C1E19),
    surfaceVariant = Color(0xFFE5E6DD),
    onSurfaceVariant = Color(0xFF4B4E45),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F7F2),
    surfaceContainer = Color(0xFFFDFDFA),
    surfaceContainerHigh = Color(0xFFE5E6DD),
    surfaceContainerHighest = Color(0xFFD8DACE),
    inverseSurface = Color(0xFF343530),
    inverseOnSurface = Color(0xFFECEBE3),
    inversePrimary = Color(0xFFC9CF7E),
    outline = Color(0xFF65685D),
    outlineVariant = Color(0xFFD8DACE),
    error = Color(0xFFA43E29),
    onError = Color(0xFFFFF8F5),
    errorContainer = Color(0xFFF7DAD1),
    onErrorContainer = Color(0xFF531B0E),
    surfaceTint = Color.Transparent,
)

/** What the Material scheme has no name for. */
@Immutable
data class StoneColors(
    /** Meta text and quiet icons. */
    val muted: Color,
    /** Something is under way, or wants a look. */
    val working: Color,
    val hairline: Color,
    val code: Color,
    val codeText: Color,
    /** The stone itself and its lit side. */
    val stone: Color,
    val stoneLight: Color,
    val dark: Boolean,
)

internal val NightColors = StoneColors(
    muted = Color(0xFF9FA095), working = Color(0xFFE2AE5C), hairline = Color(0x17ECEBE3), code = Color(0xFF141412),
    codeText = Color(0xFFD9D9CE), stone = Color(0xFF8D9084), stoneLight = Color(0xFFB4B7A9), dark = true,
)

internal val DayColors = StoneColors(
    muted = Color(0xFF65685D), working = Color(0xFF85570B), hairline = Color(0x1A1C1E19), code = Color(0xFFE5E6DD),
    codeText = Color(0xFF2B2E26), stone = Color(0xFF787B6F), stoneLight = Color(0xFFA0A396), dark = false,
)

val LocalStoneColors = staticCompositionLocalOf { NightColors }
