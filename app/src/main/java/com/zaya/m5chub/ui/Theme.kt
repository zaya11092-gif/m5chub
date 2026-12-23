package com.zaya.m5chub.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

@Immutable
object AppTheme {
    val Purple = Color(0xFFB388FF)
    val Teal = Color(0xFF64FFDA)
    val Amber = Color(0xFFFFB74D)
    val Pink = Color(0xFFFF80AB)
    val Green = Color(0xFF69F0AE)
    val Blue = Color(0xFF82B1FF)
    val Orange = Color(0xFFFF6E40)

    val dark: ColorScheme = darkColorScheme(
        primary = Purple,
        onPrimary = Color(0xFF1A1030),
        primaryContainer = Color(0xFF4A2E9E),
        onPrimaryContainer = Color(0xFFEADDFF),
        secondary = Teal,
        onSecondary = Color(0xFF00382E),
        secondaryContainer = Color(0xFF005048),
        onSecondaryContainer = Color(0xFFB8FFF2),
        tertiary = Amber,
        onTertiary = Color(0xFF3D2600),
        tertiaryContainer = Color(0xFF6B4400),
        onTertiaryContainer = Color(0xFFFFDDB4),
        background = Color(0xFF101218),
        onBackground = Color(0xFFE4E2EC),
        surface = Color(0xFF181A22),
        onSurface = Color(0xFFE4E2EC),
        surfaceVariant = Color(0xFF232634),
        onSurfaceVariant = Color(0xFFC3C3D6),
    )

    val light: ColorScheme = lightColorScheme(
        primary = Color(0xFF6750A4),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFEADDFF),
        onPrimaryContainer = Color(0xFF21005D),
        secondary = Color(0xFF625B71),
        onSecondary = Color.White,
        secondaryContainer = Color(0xFFE8DEF8),
        onSecondaryContainer = Color(0xFF1D192B),
        tertiary = Color(0xFF7D5260),
        onTertiary = Color.White,
        tertiaryContainer = Color(0xFFFFD8E4),
        onTertiaryContainer = Color(0xFF31111D),
        background = Color(0xFFFEF7FF),
        onBackground = Color(0xFF1D1B20),
        surface = Color(0xFFFEF7FF),
        onSurface = Color(0xFF1D1B20),
        surfaceVariant = Color(0xFFE7E0EC),
        onSurfaceVariant = Color(0xFF49454F),
    )

    fun scheme(isDark: Boolean): ColorScheme = if (isDark) dark else light
}
