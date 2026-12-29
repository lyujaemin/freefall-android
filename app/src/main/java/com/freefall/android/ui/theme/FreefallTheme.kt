package com.freefall.android.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/**
 * Freefall design tokens ported directly from Freefall's `Theme.swift`.
 */
object FreefallPalette {
    val Canopy = Color(0xFFFF6233)
    val CanopyDark = Color(0xFFFF7246)
    val CanopyHi = Color(0xFFFF8F61)
    val CanopyDeep = Color(0xFFE34A1C)
    val Sky = Color(0xFF5E9BFF)
    val Hold = Color(0xFFF2A600)
    val HoldDark = Color(0xFFFFBB2E)
    val Cutaway = Color(0xFFE3365A)
    val CutawayDark = Color(0xFFFF5577)
    val Landed = Color(0xFF1FA971)
    val LandedDark = Color(0xFF38C98B)
    val Stratos = Color(0xFF0E1222)

    val LightBg = Color(0xFFF5F6F8)
    val LightSurface = Color(0xFFFFFFFF)
    val LightSurfaceSunken = Color(0xFFECEEF2)
    val LightInk = Color(0xFF15171C)
    val LightInk2 = Color(0xFF5A606C)

    val DarkBg = Color(0xFF111319)
    val DarkSurface = Color(0xFF1D1F26)
    val DarkSurfaceSunken = Color(0xFF15171C)
    val DarkInk = Color(0xFFF3F4F7)
    val DarkInk2 = Color(0xFFA4A9B5)

    val AltitudeBrush = Brush.verticalGradient(
        colors = listOf(
            Color(0xFF8DB3EC),
            Color(0xFFC9D3EA),
            Color(0xFFF6C9A8),
            Color(0xFFF4A27C)
        )
    )
}

private val FreefallLightColors = lightColorScheme(
    primary = FreefallPalette.Canopy,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE5DC),
    onPrimaryContainer = FreefallPalette.CanopyDeep,
    secondary = FreefallPalette.Sky,
    onSecondary = Color.White,
    tertiary = FreefallPalette.Landed,
    onTertiary = Color.White,
    error = FreefallPalette.Cutaway,
    onError = Color.White,
    background = FreefallPalette.LightBg,
    onBackground = FreefallPalette.LightInk,
    surface = FreefallPalette.LightSurface,
    onSurface = FreefallPalette.LightInk,
    surfaceVariant = FreefallPalette.LightSurfaceSunken,
    onSurfaceVariant = FreefallPalette.LightInk2
)

private val FreefallDarkColors = darkColorScheme(
    primary = FreefallPalette.CanopyDark,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF472116),
    onPrimaryContainer = FreefallPalette.CanopyHi,
    secondary = Color(0xFF7EAFFF),
    onSecondary = FreefallPalette.Stratos,
    tertiary = FreefallPalette.LandedDark,
    onTertiary = FreefallPalette.Stratos,
    error = FreefallPalette.CutawayDark,
    onError = Color.White,
    background = FreefallPalette.DarkBg,
    onBackground = FreefallPalette.DarkInk,
    surface = FreefallPalette.DarkSurface,
    onSurface = FreefallPalette.DarkInk,
    surfaceVariant = FreefallPalette.DarkSurfaceSunken,
    onSurfaceVariant = FreefallPalette.DarkInk2
)

@Composable
fun FreefallTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) FreefallDarkColors else FreefallLightColors,
        content = content
    )
}
