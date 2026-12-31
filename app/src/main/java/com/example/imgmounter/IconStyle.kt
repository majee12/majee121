package com.example.imgmounter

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

val ICON_STYLES = listOf("circle" to "Circle", "squircle" to "Squircle", "soft" to "Soft", "tonal" to "Themed", "plain" to "Plain")

/** Every boxed icon in the app is drawn here, in the style chosen in Settings. [accent] is the icon's own colour. */
@Composable
fun IconTile(icon: ImageVector, accent: Color, size: Dp = 44.dp, style: String = Prefs.iconStyle) {
    val cs = MaterialTheme.colorScheme
    val square = RoundedCornerShape(size * 0.3f)
    val back = when (style) {
        "soft" -> accent.copy(alpha = 0.18f)
        "tonal" -> cs.primaryContainer
        "plain" -> Color.Transparent
        else -> accent
    }
    val glyph = when (style) {
        "soft", "plain" -> accent
        "tonal" -> cs.onPrimaryContainer
        // The theme's primary is light in dark mode, where white would not show.
        else -> if (accent == cs.primary) cs.onPrimary else Color.White
    }
    Surface(color = back, shape = if (style == "circle" || style == "tonal") CircleShape else square, modifier = Modifier.size(size)) {
        Box(contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(size * if (style == "plain") 0.68f else 0.54f), tint = glyph) }
    }
}
