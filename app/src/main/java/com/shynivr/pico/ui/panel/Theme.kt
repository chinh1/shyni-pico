package com.shynivr.pico.ui.panel

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object CinemaColors {
    val Background = Color(0xFF0A0D14)
    val Surface = Color(0xFF131824)
    val SurfaceHigh = Color(0xFF1D2434)
    val Border = Color(0xFF283248)
    val Accent = Color(0xFF4FC3F7)
    val AccentWarm = Color(0xFFFFB74D)
    val TextPrimary = Color(0xFFF3F6FC)
    val TextSecondary = Color(0xFF9AA7C0)
    val Danger = Color(0xFFFF6B6B)
    val Success = Color(0xFF66BB6A)
}

private val ShyniDarkColors = darkColorScheme(
    primary = CinemaColors.Accent,
    onPrimary = Color(0xFF041A26),
    secondary = CinemaColors.AccentWarm,
    background = CinemaColors.Background,
    surface = CinemaColors.Surface,
    surfaceVariant = CinemaColors.SurfaceHigh,
    onBackground = CinemaColors.TextPrimary,
    onSurface = CinemaColors.TextPrimary,
    onSurfaceVariant = CinemaColors.TextSecondary,
    error = CinemaColors.Danger
)

@Composable
fun ShyniVrTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ShyniDarkColors,
        content = content
    )
}
