package com.example.imgmounter

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** One choice in the Flash menu. */
class FlashTool(val label: String, val icon: ImageVector, val chosen: Boolean, val open: () -> Unit)

/** The Flash tools as an even grid of tiles, four to a row. */
@Composable
fun FlashMenu(tools: List<FlashTool>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        tools.chunked(4).forEach { row ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { Tile(it, Modifier.weight(1f).fillMaxHeight()) }
                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun Tile(tool: FlashTool, modifier: Modifier) {
    val cs = MaterialTheme.colorScheme
    Surface(
        onClick = tool.open, shape = RoundedCornerShape(18.dp),
        color = if (tool.chosen) cs.primary else cs.surfaceContainerHigh,
        contentColor = if (tool.chosen) cs.onPrimary else cs.onSurface,
        modifier = modifier.semantics { selected = tool.chosen }
    ) {
        Column(
            Modifier.heightIn(min = 76.dp).padding(horizontal = 4.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center
        ) {
            Icon(tool.icon, null, Modifier.size(24.dp), tint = if (tool.chosen) cs.onPrimary else cs.primary)
            Spacer(Modifier.height(6.dp))
            Text(
                tool.label, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center, maxLines = 2,
                fontWeight = if (tool.chosen) FontWeight.Bold else FontWeight.Medium
            )
        }
    }
}
