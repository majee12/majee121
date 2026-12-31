package com.example.imgmounter

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@Composable
private fun Choice(label: String, shown: String, options: List<Pair<String, String>>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Text(label, style = MaterialTheme.typography.labelMedium)
    Box {
        OutlinedButton({ open = true }, Modifier.fillMaxWidth()) { Text(shown) }
        DropdownMenu(open, { open = false }) {
            options.forEach { (key, text) -> DropdownMenuItem({ Text(text) }, { open = false; onPick(key) }) }
        }
    }
}

@Composable
private fun Option(text: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!on) }, verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f)); Switch(on, onChange)
    }
}

@Composable
fun MacBuilderCard(busy: Boolean, act: (suspend () -> String) -> Unit) {
    val ctx = LocalContext.current
    var id by remember { mutableStateOf("MacBookPro11,1") }
    var os by remember { mutableIntStateOf(15) }
    var spoof by remember { mutableStateOf("auto") }
    var tab by remember { mutableIntStateOf(0) }
    var picker by remember { mutableStateOf(true) }
    var timeout by remember { mutableStateOf("5") }
    var verbose by remember { mutableStateOf(false) }
    var kextDebug by remember { mutableStateOf(false) }
    var ocDebug by remember { mutableStateOf(false) }
    var sip by remember { mutableStateOf("patch") }
    var secureBoot by remember { mutableStateOf(false) }
    var noAmfi by remember { mutableStateOf(false) }
    var skipCheck by remember { mutableStateOf(true) }
    var updates by remember { mutableStateOf(true) }
    var kexts by remember { mutableStateOf(setOf<String>()) }
    var args by remember { mutableStateOf("") }

    val model = MAC_MODELS.first { it.id == id }
    val auto = suggestedSpoof(model, os)
    val target = when (spoof) { "auto" -> auto; "none" -> null; else -> spoof }

    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Build OpenCore for a Mac", style = MaterialTheme.typography.titleMedium)
            Choice("Target model", id, MAC_MODELS.map { it.id to it.id }) { id = it; spoof = "auto" }
            Choice("macOS", "$os ${MACOS.first { it.first == os }.second}", MACOS.map { it.first.toString() to "${it.first} ${it.second}" }) { os = it.toInt(); spoof = "auto" }
            Choice("Spoof as", if (spoof == "auto") "Automatic: ${auto ?: "none"}" else target ?: "None",
                listOf("auto" to "Automatic", "none" to "None") + MAC_MODELS.filter { it.max >= os }.map { it.id to it.id }) { spoof = it }
            if (model.max < os && (model.max == 10 || !model.avx2))
                Text("Old Mac: it may not boot without patches only OpenCore Legacy Patcher has.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)

            if (os == LAST_INTEL_MACOS && model.max < os)
                Text("Apple doesn't support Tahoe on this model, and neither does OpenCore Legacy Patcher 2.5.1. Sequoia is the safer choice.",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)

            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Build", "Extras", "Security", "Debug").forEachIndexed { i, n -> PopChip(tab == i, { tab = i }, { Text(n) }) }
            }
            when (tab) {
                0 -> {
                    Option("Show boot picker", picker) { picker = it }
                    OutlinedTextField(timeout, { timeout = it.filter(Char::isDigit).take(3) }, label = { Text("Picker timeout (0 = wait)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Option("Allow macOS updates (VMM spoof)", updates) { updates = it }
                    Option("Skip Mac model check", skipCheck) { skipCheck = it }
                }
                1 -> {
                    EXTRA_KEXTS.forEach { (n, why) -> Option("$n: $why", n in kexts) { kexts = if (it) kexts + n else kexts - n } }
                    OutlinedTextField(args, { args = it }, label = { Text("Extra boot arguments") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                2 -> {
                    Choice("System Integrity Protection", when (sip) { "on" -> "Fully on"; "patch" -> "Lowered for root patching"; else -> "Off" },
                        listOf("on" to "Fully on", "patch" to "Lowered for root patching", "off" to "Off")) { sip = it }
                    Option("Secure Boot Model", secureBoot) { secureBoot = it }
                    Option("Disable AMFI", noAmfi) { noAmfi = it }
                }
                else -> {
                    Option("Verbose boot", verbose) { verbose = it }
                    Option("Kext debugging", kextDebug) { kextDebug = it }
                    Option("OpenCore debugging", ocDebug) { ocDebug = it }
                }
            }
            Button({
                val o = EfiOptions(model, os, target, picker, timeout.toIntOrNull() ?: 5, verbose, kextDebug, ocDebug,
                    when (sip) { "on" -> 0L; "patch" -> 0x803L; else -> 0xFEFL }, secureBoot, noAmfi, skipCheck, updates, kexts, args)
                act {
                    Live.clear()
                    try { copyOpenCore(buildMacEfi(ctx.cacheDir, o).absolutePath) }
                    catch (e: Exception) { "Could not build the EFI: ${e.message}" }
                }
            }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Build and install to mounted EFI") }
            OutlinedButton({
                val m = id
                act {
                    try { copyOpenCore(downloadOclpEfi(ctx.cacheDir, m).absolutePath) }
                    catch (e: Exception) { "Could not get the OCLP build: ${e.message}" }
                }
            }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Install OCLP build for $id") }
            Text("The OCLP build uses default settings and ignores the choices above.", style = MaterialTheme.typography.bodySmall)
            Text("Mount an EFI partition above first. Graphics and Wi-Fi root patches still need OpenCore Legacy Patcher on the Mac.", style = MaterialTheme.typography.bodySmall)
        }
    }
}
