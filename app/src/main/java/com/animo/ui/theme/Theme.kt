package com.animo.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Animo is dark-first: artists draw on dark UIs to keep focus on the canvas.
private val AnimoDarkColors = darkColorScheme(
    primary = Color(0xFF7AA2F7),
    onPrimary = Color(0xFF0F111A),
    secondary = Color(0xFF9ECE6A),
    onSecondary = Color(0xFF0F111A),
    background = Color(0xFF16161E),
    onBackground = Color(0xFFC0CAF5),
    surface = Color(0xFF1A1B26),
    onSurface = Color(0xFFC0CAF5),
    surfaceVariant = Color(0xFF24283B),
    onSurfaceVariant = Color(0xFF787C99),
    error = Color(0xFFF7768E)
)

@Composable
fun AnimoTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AnimoDarkColors,
        content = content
    )
}
