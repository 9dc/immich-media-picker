package com.immichpicker.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val EmeraldDarkScheme = darkColorScheme(
    primary = Color(0xFF34D399),
    onPrimary = Color(0xFF003824),
    primaryContainer = Color(0xFF005136),
    onPrimaryContainer = Color(0xFFA7F3D0),
    secondary = Color(0xFF818CF8),
    onSecondary = Color(0xFF171E5C),
    secondaryContainer = Color(0xFF2E3678),
    onSecondaryContainer = Color(0xFFE0E7FF),
    tertiary = Color(0xFFFBBF24),
    background = Color(0xFF0B0F0E),
    surface = Color(0xFF0F1412),
    surfaceVariant = Color(0xFF1A2220),
    onSurface = Color(0xFFECFDF5),
    onSurfaceVariant = Color(0xFF9CA8A4)
)

private val EmeraldLightScheme = lightColorScheme(
    primary = Color(0xFF059669),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD1FAE5),
    onPrimaryContainer = Color(0xFF002114),
    secondary = Color(0xFF4F46E5),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE0E7FF),
    onSecondaryContainer = Color(0xFF111852),
    tertiary = Color(0xFFD97706),
    background = Color(0xFFF8FAF9),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFECF2EF),
    onSurface = Color(0xFF111816),
    onSurfaceVariant = Color(0xFF4B5C56)
)

@Composable
fun ImmichPickerTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> EmeraldDarkScheme
        else -> EmeraldLightScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
