package com.example.imgmounter

import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

val ICON_STYLES = listOf(
    "circle" to "Circle", "squircle" to "Squircle", "soft" to "Soft", "tonal" to "Themed", "plain" to "Plain",
    "outline" to "Outline", "gradient" to "Gradient", "neon" to "Neon", "square" to "Square", "diamond" to "Cut",
    "leaf" to "Leaf", "mono" to "Mono", "ink" to "Ink"
)

val ICON_SIZES = listOf(0.7f to "Smallest", 0.85f to "Small", 1f to "Normal", 1.2f to "Big", 1.4f to "Biggest")

/** A bare icon's size under the Icon size setting. Kept within what bars and buttons have room for. */
fun barIconSize() = 24.dp * Prefs.iconScale.coerceAtMost(1.3f)

/** Every boxed icon in the app is drawn here, in the style chosen in Settings. [accent] is the icon's own colour. */
@Composable
fun IconTile(icon: ImageVector, accent: Color, size: Dp = 44.dp, style: String = Prefs.iconStyle) {
    @Suppress("NAME_SHADOWING")
    val size = size * Prefs.iconScale
    val cs = MaterialTheme.colorScheme
    val square = RoundedCornerShape(size * 0.3f)
    val back = when (style) {
        "soft" -> accent.copy(alpha = 0.18f)
        "tonal" -> cs.primaryContainer
        "plain", "outline", "gradient" -> Color.Transparent
        "neon" -> Color.Black
        "mono" -> cs.surfaceContainerHighest
        "ink" -> cs.onSurface
        else -> accent
    }
    val glyph = when (style) {
        "soft", "plain", "outline", "neon" -> accent
        "tonal" -> cs.onPrimaryContainer
        "mono" -> cs.onSurface
        "ink" -> cs.surface
        // The theme's primary is light in dark mode, where white would not show.
        else -> if (accent == cs.primary) cs.onPrimary else if (accent.luminance() > 0.45f) Color.Black.copy(alpha = 0.8f) else Color.White
    }
    val shape = when (style) {
        "circle", "tonal", "neon" -> CircleShape
        "square" -> RoundedCornerShape(size * 0.08f)
        "diamond" -> CutCornerShape(size * 0.28f)
        "leaf" -> RoundedCornerShape(topStart = size * 0.5f, bottomEnd = size * 0.5f, topEnd = size * 0.12f, bottomStart = size * 0.12f)
        else -> square
    }
    val edge = when (style) {
        "outline" -> BorderStroke(2.dp, accent)
        "neon" -> BorderStroke(1.5.dp, accent)
        else -> null
    }
    Surface(color = back, shape = shape, border = edge, modifier = Modifier.size(size)) {
        Box(
            if (style == "gradient") Modifier.background(Brush.linearGradient(listOf(accent, lerp(accent, Color.Black, 0.45f)))) else Modifier,
            contentAlignment = Alignment.Center
        ) { Icon(icon, null, Modifier.size(size * if (style == "plain") 0.68f else 0.54f), tint = glyph) }
    }
}
