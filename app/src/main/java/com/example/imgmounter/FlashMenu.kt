package com.example.imgmounter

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
        tools.forEach { PopChip(it.chosen, it.open, { Text(it.label) }) }
    }
}
