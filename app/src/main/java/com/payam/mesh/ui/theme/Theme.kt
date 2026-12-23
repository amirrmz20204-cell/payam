package com.payam.mesh.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection

val PayamBlue = Color(0xFF1E88E5)
val PayamBlueDark = Color(0xFF0D47A1)
val PayamBackground = Color(0xFFF4F6F9)
val PayamSurface = Color(0xFFFFFFFF)
val PayamOwnBubble = Color(0xFFDCF8C6)
val PayamOtherBubble = Color(0xFFFFFFFF)
val PayamDanger = Color(0xFFD32F2F)

private val colors = lightColorScheme(
    primary = PayamBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E9FF),
    onPrimaryContainer = PayamBlueDark,
    secondary = PayamBlueDark,
    background = PayamBackground,
    onBackground = Color(0xFF111827),
    surface = PayamSurface,
    onSurface = Color(0xFF111827),
    surfaceVariant = Color(0xFFE9EEF5),
    onSurfaceVariant = Color(0xFF4B5563),
    error = PayamDanger,
    onError = Color.White
)

/**
 * Material 3 theme. The whole app is laid out right-to-left because Persian is the
 * primary language; [LocalLayoutDirection] is set to Rtl here once, so every screen
 * mirrors automatically.
 */
@Composable
fun PayamTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        MaterialTheme(colorScheme = colors, content = content)
    }
}
