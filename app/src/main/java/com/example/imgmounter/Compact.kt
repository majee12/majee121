package com.example.imgmounter

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp

/** How much smaller buttons, icons and gaps are drawn. 1 is Android's normal size. */
private const val SCALE = 0.9f

/** Makes the whole interface tighter while text stays the size the person chose. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompactUi(content: @Composable () -> Unit) {
    val d = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides Density(d.density * SCALE, d.fontScale / SCALE),
        // Material pads every small control out to 48 dp, which leaves wide gaps between rows of buttons.
        LocalMinimumInteractiveComponentSize provides 40.dp,
        content = content
    )
}
