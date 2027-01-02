package com.example.imgmounter

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@Composable
fun MacBuilderCard(busy: Boolean, act: (suspend () -> String) -> Unit) {
    val ctx = LocalContext.current
    var id by remember { mutableStateOf("MacBookPro11,1") }
    var open by remember { mutableStateOf(false) }

    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("OpenCore Legacy Patcher $OCLP_VERSION", style = MaterialTheme.typography.titleMedium)
            Text("For Macs that Apple's macOS no longer supports: Big Sur to Sequoia.", style = MaterialTheme.typography.bodySmall)
            Text("Mac model (About This Mac > System Report > Model Identifier)", style = MaterialTheme.typography.labelMedium)
            Box {
                OutlinedButton({ open = true }, Modifier.fillMaxWidth()) { Text(id) }
                DropdownMenu(open, { open = false }) {
                    OCLP_MODELS.forEach { m -> DropdownMenuItem({ Text(m) }, { open = false; id = m }) }
                }
            }
            Button({
                val m = id
                act {
                    Live.clear()
                    try { copyOpenCore(downloadOclpEfi(ctx.cacheDir, m).absolutePath) }
                    catch (e: Exception) { "Could not get the OpenCore Legacy Patcher build for $m: ${e.message}" }
                }
            }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Install to mounted EFI") }
            Text(
                "Mount the installer drive's EFI partition above first. On the Mac, hold Option and pick EFI Boot, then the installer. " +
                    "After macOS is installed, run OpenCore Legacy Patcher: Build and Install OpenCore to the internal disk, then Post-Install Root Patch.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
