package net.jwalter.lotsofmedia.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** The "Cinema" look shared with iPhone, iPad and Apple TV: near-black ground, the icon's green. */
object Cinema {
    /** The icon's green (#5CD98C). Labels drawn on it are black. */
    val accent = Color(0.36f, 0.85f, 0.55f)
    val background = Color(0.027f, 0.035f, 0.051f)
    val glass = Color(0.11f, 0.13f, 0.17f).copy(alpha = 0.72f)
    val muted = Color(0.55f, 0.59f, 0.65f)
    val surface = Color(0.08f, 0.10f, 0.14f)
    val placeholder = Color(0.13f, 0.15f, 0.20f)
    val border = Color.White.copy(alpha = 0.12f)
    /** Distinct from the accent so "converting" never reads as "downloading". */
    val converting = Color(0.66f, 0.55f, 1.0f)
    const val GRID_POSTER_WIDTH = 108
}

@Composable
fun CinemaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Cinema.accent,
            onPrimary = Color.Black,
            secondary = Cinema.accent,
            onSecondary = Color.Black,
            background = Cinema.background,
            onBackground = Color.White,
            surface = Cinema.background,
            onSurface = Color.White,
            surfaceVariant = Cinema.surface,
            onSurfaceVariant = Cinema.muted,
            surfaceContainer = Cinema.surface,
            surfaceContainerHigh = Cinema.placeholder,
            surfaceContainerHighest = Cinema.placeholder,
            surfaceContainerLow = Cinema.surface,
            outline = Cinema.border,
            error = Color(0xFFFF6B6B),
        ),
        content = content,
    )
}
