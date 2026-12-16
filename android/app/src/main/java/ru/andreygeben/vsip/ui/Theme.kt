package ru.andreygeben.vsip.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val VSipColors = darkColorScheme(
    primary = Color(0xFF4A90D9),
    onPrimary = Color.White,
    secondary = Color(0xFF28B446),
    onSecondary = Color.White,
    background = Color(0xFF1C1E22),
    onBackground = Color(0xFFE0E2E8),
    surface = Color(0xFF2E3035),
    onSurface = Color(0xFFE0E2E8),
    surfaceVariant = Color(0xFF3A3D44),
    onSurfaceVariant = Color(0xFFC8CAD0),
    outline = Color(0xFF606268),
)

@Composable
fun VSipTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = VSipColors,
        content = content,
    )
}
