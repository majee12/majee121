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
    var wtg by remember { mutableStateOf(false) }
    var wtgIndex by remember { mutableStateOf("1") }
    var wtgGb by remember { mutableStateOf("32") }
    var source by remember { mutableStateOf("") }
    var winIso by remember { mutableStateOf("") }
    var winDir by remember { mutableStateOf("") }
    var toUsb by remember { mutableStateOf(true) }
    var drives by remember { mutableStateOf(listUsbDrives(ctx)) }
    var sel by remember { mutableIntStateOf(0) }
    var folder by remember { mutableStateOf("/sdcard") }
    var name by remember { mutableStateOf("bootable.img") }
    var extra by remember { mutableStateOf("0") }
    var running by remember { mutableStateOf(false) }
    var phase by remember { mutableStateOf("") }
    var frac by remember { mutableFloatStateOf(-1f) }
    var status by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var wimList by remember { mutableStateOf<List<WimImageInfo>>(emptyList()) }
    val winSource = if (winIso.isNotBlank()) winIso else winDir
    val activeSource = if (wtg) winSource else source
    val isDmg = source.lowercase().endsWith(".dmg")

    LaunchedEffect(winDir) {
        wimList = withContext(Dispatchers.IO) {
            try {
                val s = File(winDir, "sources")
                val f = listOf("install.wim", "install.esd", "install.swm").map { File(s, it) }.firstOrNull { it.exists() }
                if (winDir.isBlank() || f == null) emptyList() else wimInfo(f)
            } catch (e: Exception) { emptyList() }
        }
    }

    fun start() {
        job = scope.launch {
            running = true; frac = -1f; phase = "Preparing"; status = ""
            status = try {
                val extraBytes = (extra.toLongOrNull() ?: 0L) shl 20
                val usbDrive = if (toUsb) (drives.getOrNull(sel) ?: throw IOException("No USB drive selected")) else null
                if (usbDrive != null && !requestUsbPermission(ctx, usbDrive.device)) throw IOException("USB permission was denied")
                val outPath = folder.trimEnd('/') + "/" + name.trim()
                withContext(Dispatchers.IO) {
                    if (usbDrive == null && File(outPath).exists()) throw IOException("A file with that name already exists")
                    val sink: Sink = if (usbDrive != null) UsbSink(UsbDisk.open(ctx, usbDrive)) else FileSink(outPath, if (wtg) 0L else extraBytes)
                    var staged: File? = null
                    try {
                        val cancel = { !isActive }
                        if (wtg) {
                            var dir = File(winSource)
                            if (!dir.isDirectory) {
                                val st = File(ctx.externalCacheDir ?: ctx.cacheDir, "winiso")
                                st.deleteRecursively(); st.mkdirs(); staged = st
                                val need = dir.length()
                                if (st.usableSpace < need + (256L shl 20)) throw IOException("Not enough free space to unpack the ISO (" + human(need) + " needed)")
                                phase = "Unpacking ISO"
                                extractIso(ctx.applicationInfo.nativeLibraryDir + "/lib7zz.so", dir, st, cancel) { f -> frac = f }
                                dir = st
                            }
                            phase = "Writing Windows To Go drive"; frac = 0f
                            buildWtgMedia(dir, sink, "BOOTABLE", wtgIndex.toIntOrNull() ?: 1, (wtgGb.toLongOrNull() ?: 32L) shl 30, cancel) { d, t -> frac = if (t > 0) d.toFloat() / t else -1f }
                        } else {
                            phase = "Writing image"
                            flashBlocking(source, sink, cancel) { d, t -> frac = if (t > 0) d.toFloat() / t else -1f }
                        }
                    } catch (e: Exception) {
                        if (usbDrive == null) { sink.close(); File(outPath).delete() }
                        throw e
                    } finally { sink.close(); staged?.deleteRecursively() }
                }
            } catch (e: CancellationException) { "Cancelled" }
            catch (e: Exception) { "Failed: " + (e.message ?: e.javaClass.simpleName) }
            running = false
        }
    }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp, 4.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!wtg, { wtg = false }, { Text("Disk image") })
            FilterChip(wtg, { wtg = true }, { Text("Windows To Go") })
        }
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(Ic.Disc, Hue.Orange); Spacer(Modifier.width(14.dp))
                    Text(if (wtg) "ISO or setup files" else "Image to write", style = MaterialTheme.typography.titleMedium)
                }
                if (wtg) {
                    PathField(winIso, "ISO file", true) { winIso = it; winDir = "" }
                    PathField(winDir, "or extracted folder", false) { winDir = it; winIso = "" }
                    Text(
                        "Windows To Go: the drive gets the installer plus a setup script. On the first PC boot (UEFI) it creates an NTFS partition in the free space, applies the edition below with DISM, writes the boot files with bcdboot and restarts into Windows. Needs a drive of 32 GB or more; a USB SSD works best.",
                        style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
                    )
                    if (wimList.isNotEmpty()) {
                        Text("Windows editions in this installer", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                        wimList.forEach { Text(it.index.toString() + " · " + it.name + if (it.bytes > 0) "  (" + human(it.bytes) + ")" else "", style = MaterialTheme.typography.bodyMedium) }
                    }
                    OutlinedTextField(wtgIndex, { wtgIndex = it.filter { c -> c.isDigit() }.take(3) }, label = { Text("Edition number to install") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
                        supportingText = { Text("Pick the extracted folder instead of the ISO to see the edition numbers here.") })
                } else {
                    PathField(source, "ISO / IMG / DMG", true) { source = it }
                    Text(
                        if (isDmg) "Apple disk image: converted to a raw disk and written. Zlib, raw and zero blocks are supported. Boots Intel Macs only, and only if the DMG itself is bootable (for example BaseSystem.dmg)."
                        else "Raw images (.iso, .img, .bin) are copied as they are. .gz and .zip are unpacked on the fly. Hybrid ISOs boot on PCs. Official Windows ISOs aren't hybrid, so they won't boot this way.",
                        style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
                    )
                }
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
                    if (wtg) OutlinedTextField(wtgGb, { wtgGb = it.filter { c -> c.isDigit() }.take(4) }, label = { Text("Windows partition size (GB)") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
                        supportingText = { Text("Free space reserved for Windows (32 or more). The image file is sparse, so it only uses what is written.") })
                    else OutlinedTextField(extra, { extra = it }, label = { Text("Extra free space (MB)") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
                        supportingText = { Text("Optional. Share the result from the USB tab to boot a PC from your phone.") })
                }
            }
        }
        if (running) ProgressCard(phase, frac, Modifier.padding(horizontal = 0.dp), onCancel = { job?.cancel() })
        else if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodyMedium, color = if (status.startsWith("Failed")) cs.error else cs.onSurface, modifier = Modifier.padding(horizontal = 8.dp))
        Button(
            onClick = { if (toUsb) confirm = true else start() },
            enabled = !running && activeSource.isNotBlank() && (!toUsb || drives.isNotEmpty()) && (toUsb || name.isNotBlank()),
            modifier = Modifier.fillMaxWidth().height(56.dp)
        ) { Text(if (toUsb) "Write to drive" else "Create virtual drive") }
        Text(
            "Windows To Go applies Windows on the PC at first boot because DISM and bcdboot only run on Windows. Install macOS .app bundles need Apple's createinstallmedia, which only runs on a Mac. Use BaseSystem.dmg from inside the app instead.",
            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp)
        )
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false }, shape = RoundedCornerShape(32.dp), containerColor = cs.surfaceContainerHigh,
        icon = { Icon(Ic.Delete, null, tint = cs.error) }, title = { Text("Erase this drive?") },
        text = { Text("Everything on " + (drives.getOrNull(sel)?.title ?: "the drive") + " will be erased and replaced with " + activeSource.substringAfterLast('/') + ".") },
        confirmButton = { TextButton({ confirm = false; start() }) { Text("Erase and write", color = cs.error) } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
    )
}
