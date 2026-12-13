package com.geminid.hunter.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Palette: matte black, midnight-blue surfaces, emerald highlights (or deep red in night mode). */
data class Palette(
    val background: Color = Color(0xFF000000),
    val surface: Color = Color(0xFF0B1426),
    val surfaceHigh: Color = Color(0xFF13203A),
    val outline: Color = Color(0xFF1F2E4D),
    val accent: Color = Color(0xFF2ECC8F),
    val accentDim: Color = Color(0xFF1B6B4D),
    val text: Color = Color(0xFFD6E2F5),
    val textDim: Color = Color(0xFF7F8FAD),
    val warn: Color = Color(0xFFE0B04A),
    val danger: Color = Color(0xFFE0605A),
)

val EmeraldPalette = Palette()

/** Red-only palette that preserves dark-adapted night vision. */
val RedPalette = Palette(
    surface = Color(0xFF120404),
    surfaceHigh = Color(0xFF1C0707),
    outline = Color(0xFF3A0E0E),
    accent = Color(0xFFD03A2F),
    accentDim = Color(0xFF6A1A15),
    text = Color(0xFFC84A40),
    textDim = Color(0xFF7A2A24),
    warn = Color(0xFFD03A2F),
    danger = Color(0xFFFF4A3A),
)

val LocalPalette = staticCompositionLocalOf { EmeraldPalette }

val Mono = FontFamily.Monospace

@Composable
fun HunterTheme(palette: Palette, content: @Composable () -> Unit) {
    val scheme = darkColorScheme(
        primary = palette.accent,
        onPrimary = Color.Black,
        secondary = palette.accentDim,
        background = palette.background,
        onBackground = palette.text,
        surface = palette.surface,
        onSurface = palette.text,
        surfaceVariant = palette.surfaceHigh,
        onSurfaceVariant = palette.textDim,
        outline = palette.outline,
        error = palette.danger,
    )
    val base = Typography()
    val typography = base.copy(
        titleLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 20.sp, letterSpacing = 2.sp),
        labelSmall = TextStyle(fontSize = 11.sp, letterSpacing = 1.2.sp, fontWeight = FontWeight.Medium),
    )
    androidx.compose.runtime.CompositionLocalProvider(LocalPalette provides palette) {
        MaterialTheme(colorScheme = scheme, typography = typography, content = content)
    }
}
