@file:OptIn(ExperimentalTextApi::class)

package net.sisyphos.app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import net.sisyphos.app.R

private fun variable(res: Int, weight: Int) = Font(
    res, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)),
)

/** The interface: its capital I has serifs, so I, ı and l stay apart in Turkish and in model names. */
val Grotesk = FontFamily(
    variable(R.font.schibsted_grotesk, 400), variable(R.font.schibsted_grotesk, 500),
    variable(R.font.schibsted_grotesk, 600), variable(R.font.schibsted_grotesk, 700),
)

/** Titles: strokes that widen towards their ends, like letters cut into stone. Never for labels or buttons. */
val Carved = FontFamily(Font(R.font.proza_libre_medium, FontWeight.Medium), Font(R.font.proza_libre_regular, FontWeight.Normal))

val Mono = FontFamily(variable(R.font.jetbrains_mono, 400), variable(R.font.jetbrains_mono, 500))

private fun text(size: Int, line: Int, weight: Int = 400) = TextStyle(
    fontFamily = Grotesk, fontWeight = FontWeight(weight), fontSize = size.sp, lineHeight = line.sp,
)

private fun carved(size: Int, line: Int) = TextStyle(
    fontFamily = Carved, fontWeight = FontWeight.Medium, fontSize = size.sp, lineHeight = line.sp,
    lineBreak = LineBreak.Heading, // no single word on a last line
)

val SisyphosTypography = Typography(
    displaySmall = carved(40, 46),
    headlineLarge = carved(32, 38),
    headlineMedium = carved(27, 34),
    headlineSmall = carved(23, 30),
    titleLarge = carved(21, 28),
    titleMedium = text(16, 22, 600),
    titleSmall = text(14, 20, 600),
    bodyLarge = text(16, 25),
    bodyMedium = text(14, 21),
    bodySmall = text(13, 18),
    labelLarge = text(15, 20, 600),
    labelMedium = text(13, 18, 500),
    labelSmall = text(12, 16, 500),
)

/** Measured values. (Figures of one width would push the comma of "21,3" away: only the rolling digits needs them.) */
val MetricStyle = text(14, 20, 500)
