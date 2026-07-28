package com.capture.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

private val LightColorScheme = lightColorScheme(
    primary = CaptureIndigo,
    secondary = CapturePurple,
    error = CaptureRed,
)

private val DarkColorScheme = darkColorScheme(
    primary = CaptureIndigoDark,
    secondary = CapturePurpleDark,
    error = CaptureRed,
)

/**
 * Capture's Material 3 theme.
 *
 * It respects the system dark/light preference and applies the palette defined
 * in [Color.kt]. No dynamic colour (Material You) to keep things predictable on
 * all devices.
 */
@Composable
fun CaptureTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = CaptureTypography,
        content = content,
    )
}
