package com.example.imgmounter

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp

/** Icon for disk image files: an upright drive with a rounded base, in the theme's (Material You) colors. */
@Composable
fun DiskImageIcon() {
    val cs = MaterialTheme.colorScheme
    // The drawn drive belongs to the default look; the other styles treat images like every other icon.
    if (Prefs.iconStyle != "circle") { IconTile(Ic.Disc, cs.primary); return }
    val face = cs.primaryContainer
    val shade = lerp(face, cs.primary, 0.45f)
    Box(Modifier.size(44.dp * Prefs.iconScale)) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width * 0.82f
            val left = (size.width - w) / 2
            val round = CornerRadius(size.width * 0.11f)
            // Base: the darker end of the drive, showing under the front face.
            drawRoundRect(shade, Offset(left, size.height * 0.68f), Size(w, size.height * 0.32f), round)
            // Front face, a little lighter in the middle than at the curved sides.
            drawRoundRect(
                Brush.horizontalGradient(
                    0f to shade, 0.1f to face, 0.5f to lerp(face, Color.White, 0.12f), 0.9f to face, 1f to shade,
                    startX = left, endX = left + w
                ),
                Offset(left, 0f), Size(w, size.height * 0.86f), round
            )
        }
        // Centred on the front face.
        Box(Modifier.fillMaxWidth().fillMaxHeight(0.86f), contentAlignment = Alignment.Center) {
            Icon(Ic.Disc, null, Modifier.size(22.dp * Prefs.iconScale), tint = cs.onPrimaryContainer)
        }
    }
}
