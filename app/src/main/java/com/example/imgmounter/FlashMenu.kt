package com.example.imgmounter

import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

/** One choice in the Flash menu. */
class FlashTool(val label: String, val icon: ImageVector, val chosen: Boolean, val open: () -> Unit)

/** The Flash tools as a compact wrapping row of chips. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FlashMenu(tools: List<FlashTool>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        tools.forEach { tool ->
            PopChip(tool.chosen, tool.open, {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val cs = MaterialTheme.colorScheme
                    IconTile(tool.icon, if (tool.chosen) cs.tertiary else cs.primary, 24.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(tool.label)
                }
            })
        }
    }
}
