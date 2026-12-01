package com.aqm.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.aqm.app.R
import com.aqm.app.logic.Level

/** Palette from the approved mockup ("AQM app mockup" design canvas). */
object AqmColors {
    val Ground = Color(0xFFF3F5F4)
    val Card = Color(0xFFFFFFFF)
    val Ink = Color(0xFF111816)
    val Body = Color(0xFF1E2A26)
    val Body2 = Color(0xFF2E3A36)
    val Muted = Color(0xFF4A5551)
    val Faint = Color(0xFF9AA5A0)
    val Line = Color(0xFFDDE3E0)
    val Track = Color(0xFFE6EBE9)
    val Primary = Color(0xFF14473A)

    val GoodFg = Color(0xFF1D6B50)
    val GoodBg = Color(0xFFDFF0E7)
    val ModerateFg = Color(0xFF8A5300)
    val ModerateBg = Color(0xFFFBEBD0)
    val PoorFg = Color(0xFFA8291F)
    val PoorBg = Color(0xFFF9DEDB)
    val NeutralFg = Color(0xFF2E3A36)
    val NeutralBg = Color(0xFFE6EBE9)
}

/** (text colour, tint colour) for a level. */
fun levelColors(level: Level): Pair<Color, Color> = when (level) {
    Level.GOOD -> AqmColors.GoodFg to AqmColors.GoodBg
    Level.NEUTRAL -> AqmColors.NeutralFg to AqmColors.NeutralBg
    Level.MODERATE -> AqmColors.ModerateFg to AqmColors.ModerateBg
    Level.POOR -> AqmColors.PoorFg to AqmColors.PoorBg
}

val Manrope = FontFamily(
    Font(R.font.manrope_regular, FontWeight.Normal),
    Font(R.font.manrope_medium, FontWeight.Medium),
    Font(R.font.manrope_semibold, FontWeight.SemiBold),
    Font(R.font.manrope_bold, FontWeight.Bold),
    Font(R.font.manrope_extrabold, FontWeight.ExtraBold),
)

/** Text style shorthand: size in sp, weight, colour; tabular figures throughout. */
fun ts(
    size: Int,
    weight: FontWeight = FontWeight.Normal,
    color: Color = AqmColors.Ink,
    letterSpacing: Double = 0.0,
    lineHeight: TextUnit = TextUnit.Unspecified,
): TextStyle = TextStyle(
    fontFamily = Manrope,
    fontSize = size.sp,
    fontWeight = weight,
    color = color,
    letterSpacing = letterSpacing.sp,
    lineHeight = lineHeight,
    fontFeatureSettings = "tnum",
)

@Composable
fun AqmTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = AqmColors.Primary,
            onPrimary = Color.White,
            background = AqmColors.Ground,
            onBackground = AqmColors.Ink,
            surface = AqmColors.Card,
            onSurface = AqmColors.Ink,
            surfaceVariant = AqmColors.Track,
            onSurfaceVariant = AqmColors.Muted,
            outline = AqmColors.Line,
        ),
        content = content,
    )
}
