package com.example.imgmounter

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@Composable
private fun Choice(label: String, shown: String, options: List<Pair<String, String>>, pick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Box {
            OutlinedButton({ open = true }, Modifier.fillMaxWidth()) { Text(shown) }
            DropdownMenu(open, { open = false }) {
                options.forEach { (value, name) -> DropdownMenuItem({ Text(name) }, { open = false; pick(value) }) }
            }
        }
    }
}

@Composable
fun MacBuilderCard(busy: Boolean, act: (suspend () -> String) -> Unit) {
    val ctx = LocalContext.current
    // Kept, because the app may be closed while GitHub builds.
    val saved = remember { ctx.getSharedPreferences("oclp", Context.MODE_PRIVATE) }
    var id by remember { mutableStateOf(saved.getString("model", null) ?: "MacBookPro11,1") }
    var chosen by remember { mutableStateOf(OCLP_SETTINGS.associate { it.key to (saved.getString(it.key, "") ?: "") }) }
    var more by remember { mutableStateOf(chosen.values.any { it.isNotEmpty() }) }
    var note by remember { mutableStateOf("") }
    val request = oclpRequest(id, chosen)
    val custom = ' ' in request

    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("OpenCore Legacy Patcher $OCLP_VERSION", style = MaterialTheme.typography.titleMedium)
            Text("For Macs that Apple's macOS no longer supports: Big Sur to Sequoia.", style = MaterialTheme.typography.bodySmall)
            Choice("Mac model (About This Mac > System Report > Model Identifier)", id, OCLP_MODELS.map { it to it }) {
                id = it; note = ""; saved.edit().putString("model", it).apply()
            }
            TextButton({ more = !more }) { Text(if (more) "Hide EFI settings" else "Spoofing and other EFI settings") }
            if (more) {
                OCLP_SETTINGS.forEach { s ->
                    Choice(s.label, s.values.first { it.first == chosen[s.key] }.second, s.values) {
                        chosen = chosen + (s.key to it); note = ""
                        // A model to spoof does nothing at level None, which is many Macs' default.
                        if (s.key == "spoof" && it.isNotEmpty() && chosen["level"].isNullOrEmpty()) chosen = chosen + ("level" to "Moderate")
                        saved.edit().apply { chosen.forEach { (k, v) -> putString(k, v) } }.apply()
                    }
                }
                Text(
                    "OCLP default is right for most Macs. To report another model, set both the model and a Moderate level. " +
                        "Enabling SIP or SecureBootModel can block the graphics and Wi-Fi patches.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (custom) {
                Text("Changed settings need their own build: tap below, then Run workflow on GitHub, paste into the model box and run. " +
                    "When it finishes, tap Install.", style = MaterialTheme.typography.bodySmall)
                OutlinedButton({
                    (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("OCLP build", request))
                    note = "Copied: $request"
                    try {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/${BuildConfig.REPO}/actions/workflows/oclp-efi.yml")))
                    } catch (e: Exception) { note += ". No browser to open GitHub with" }
                }, Modifier.fillMaxWidth(), enabled = BuildConfig.REPO.isNotEmpty()) { Text("Copy settings and open GitHub") }
                if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall)
            }
            Button({
                val wanted = request
                act {
                    Live.clear()
                    try { copyOpenCore(downloadOclpEfi(ctx.cacheDir, wanted).absolutePath) }
                    catch (e: Exception) {
                        "Could not get the EFI for $wanted: ${e.message}. If it says not found, it hasn't been built yet: " +
                            "run Build OCLP EFIs on GitHub and wait for it to finish (the repository must be public)."
                    }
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
