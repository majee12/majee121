package com.example.imgmounter

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FlashScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    var source by remember { mutableStateOf("") }
    var toUsb by remember { mutableStateOf(true) }
    var drives by remember { mutableStateOf(listUsbDrives(ctx)) }
    var sel by remember { mutableIntStateOf(0) }
    var folder by remember { mutableStateOf("/sdcard") }
    var name by remember { mutableStateOf("bootable.img") }
    var extra by remember { mutableStateOf("0") }
    var running by remember { mutableStateOf(false) }
    var done by remember { mutableLongStateOf(0L) }
    var total by remember { mutableLongStateOf(0L) }
    var status by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    val isDmg = source.lowercase().endsWith(".dmg")

    fun start() {
        job = scope.launch {
            running = true; done = 0L; total = 0L; status = ""
            status = try {
                if (toUsb) {
                    val drive = drives.getOrNull(sel) ?: throw IOException("No USB drive selected")
                    if (!requestUsbPermission(ctx, drive.device)) throw IOException("USB permission was denied")
                    withContext(Dispatchers.IO) {
                        val sink = UsbSink(UsbDisk.open(ctx, drive))
                        try { flashBlocking(source, sink, { !isActive }) { d, t -> done = d; total = t } } finally { sink.close() }
                    }
                } else {
                    val path = folder.trimEnd('/') + "/" + name.trim()
                    withContext(Dispatchers.IO) {
                        if (File(path).exists()) throw IOException("A file with that name already exists")
                        val sink = FileSink(path, (extra.toLongOrNull() ?: 0L) shl 20)
                        try { flashBlocking(source, sink, { !isActive }) { d, t -> done = d; total = t } }
                        catch (e: Exception) { sink.close(); File(path).delete(); throw e }
                        finally { sink.close() }
                    }
                }
            } catch (e: CancellationException) { "Cancelled" }
            catch (e: Exception) { "Failed: " + (e.message ?: e.javaClass.simpleName) }
            running = false
        }
    }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp, 4.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(Ic.Disc, Hue.Orange); Spacer(Modifier.width(14.dp)); Text("Image to write", style = MaterialTheme.typography.titleMedium)
                }
                PathField(source, "ISO / IMG / DMG", true) { source = it }
                Text(
                    if (isDmg) "Apple disk image: converted to a raw disk and written. Zlib, raw and zero blocks are supported. Boots Intel Macs only, and only if the DMG itself is bootable (for example BaseSystem.dmg)."
                    else "Raw images (.iso, .img, .bin) are copied as they are. .gz and .zip are unpacked on the fly. Hybrid ISOs boot on PCs.",
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
                )
            }
        }
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(Ic.Usb, Hue.Blue); Spacer(Modifier.width(14.dp)); Text("Write to", style = MaterialTheme.typography.titleMedium)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(toUsb, { toUsb = true }, { Text("USB drive (OTG)") })
                    FilterChip(!toUsb, { toUsb = false }, { Text("Virtual image file") })
                }
                if (toUsb) {
                    if (drives.isEmpty()) Text("No USB drive found. Connect it through an OTG adapter, then tap Refresh.", style = MaterialTheme.typography.bodyMedium)
                    drives.forEachIndexed { i, d ->
                        Row(Modifier.fillMaxWidth().clickable { sel = i }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(sel == i, { sel = i })
                            Text(d.title, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    OutlinedButton({ drives = listUsbDrives(ctx); sel = 0 }) { Text("Refresh") }
                } else {
                    PathField(folder, "Save in", false) { folder = it }
                    OutlinedTextField(name, { name = it }, label = { Text("File name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(extra, { extra = it }, label = { Text("Extra free space (MB)") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
                        supportingText = { Text("Optional. Share the result from the USB tab to boot a PC from your phone.") })
                }
            }
        }
        if (running || status.isNotEmpty()) Surface(color = cs.surfaceContainer, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (running) {
                    if (total > 0) LinearProgressIndicator(progress = { (done.toFloat() / total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(human(done) + if (total > 0) " of " + human(total) else "", style = MaterialTheme.typography.bodyMedium)
                    TextButton({ job?.cancel() }) { Text("Cancel") }
                } else Text(status, style = MaterialTheme.typography.bodyMedium, color = if (status.startsWith("Failed")) cs.error else cs.onSurface)
            }
        }
        Button(
            onClick = { if (toUsb) confirm = true else start() },
            enabled = !running && source.isNotBlank() && (!toUsb || drives.isNotEmpty()) && (toUsb || name.isNotBlank()),
            modifier = Modifier.fillMaxWidth().height(56.dp)
        ) { Text(if (toUsb) "Write to drive" else "Create virtual drive") }
        Text(
            "Install macOS .app bundles can't be written directly. They need Apple's createinstallmedia tool, which only runs on a Mac. Use the BaseSystem.dmg or InstallESD.dmg found inside the app (Contents/SharedSupport) instead.",
            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp)
        )
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false }, shape = RoundedCornerShape(32.dp), containerColor = cs.surfaceContainerHigh,
        icon = { Icon(Ic.Delete, null, tint = cs.error) }, title = { Text("Erase this drive?") },
        text = { Text("Everything on " + (drives.getOrNull(sel)?.title ?: "the drive") + " will be erased and replaced with " + source.substringAfterLast('/') + ".") },
        confirmButton = { TextButton({ confirm = false; start() }) { Text("Erase and write", color = cs.error) } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
    )
}
