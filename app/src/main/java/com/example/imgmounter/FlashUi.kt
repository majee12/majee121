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

    var mode by remember { mutableIntStateOf(0) } // 0 = Disk image, 1 = Bootable ISO, 2 = Windows To Go
    var gpt by remember { mutableStateOf(true) }
    var exfat by remember { mutableStateOf(false) }
    var cluster by remember { mutableIntStateOf(0) }
    var vlabel by remember { mutableStateOf("BOOTABLE") }

    var source by remember { mutableStateOf("") }
    var winIso by remember { mutableStateOf("") }
    var winDir by remember { mutableStateOf("") }

    var bypassWin11 by remember { mutableStateOf(true) }
    var bypassNro by remember { mutableStateOf(true) }
    var selectedEdition by remember { mutableIntStateOf(0) }
    var driverDir by remember { mutableStateOf("") }
    var wtgSizeGb by remember { mutableStateOf("32") }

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

    val isWinMode = mode == 1 || mode == 2
    val winSource = if (winIso.isNotBlank()) winIso else winDir
    val activeSource = if (isWinMode) winSource else source
    val isDmg = source.lowercase().endsWith(".dmg")

    LaunchedEffect(winDir) {
        selectedEdition = 0
        wimList = withContext(Dispatchers.IO) {
            try {
                val s = File(winDir, "sources")
                val f = listOf("install.wim", "install.esd", "install.swm").map { File(s, it) }.firstOrNull { it.exists() }
                if (winDir.isBlank() || f == null) emptyList() else wimInfo(f)
            } catch (e: Exception) {
                emptyList()
            }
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
                    val nativeDir = ctx.applicationInfo.nativeLibraryDir
                    val cancel = { !isActive }

                    if (mode == 2) {
                        val usbDisk = if (usbDrive != null) UsbDisk.open(ctx, usbDrive) else null
                        val usbSink = if (usbDisk != null) UsbSink(usbDisk) else null
                        val stageImgPath = if (usbDrive != null) {
                            File(ctx.externalCacheDir ?: ctx.cacheDir, "wtg_stage.img").absolutePath
                        } else outPath

                        val targetBytes = if (usbSink != null) {
                            usbSink.capacity
                        } else {
                            val gb = wtgSizeGb.toLongOrNull() ?: 32L
                            if (gb < 16L) throw IOException("Windows To Go requires at least 16 GB")
                            gb shl 30
                        }

                        var stagedIsoDir: File? = null
                        try {
                            var dir = File(winSource)
                            if (!dir.isDirectory) {
                                val st = File(ctx.externalCacheDir ?: ctx.cacheDir, "winiso")
                                st.deleteRecursively(); st.mkdirs(); stagedIsoDir = st
                                phase = "Unpacking Windows ISO"
                                extractIso("$nativeDir/lib7zz.so", dir, st, cancel) { f -> frac = f }
                                dir = st
                            }
                            val sDir = File(dir, "sources")
                            val wimFile = listOf("install.wim", "install.esd").map { File(sDir, it) }.firstOrNull { it.exists() }
                                ?: throw IOException("No install.wim or install.esd found in sources/")

                            val opts = BootOptions(
                                gpt = true,
                                label = vlabel.ifBlank { "WINTOGO" },
                                clusterBytes = cluster,
                                exfat = false,
                                bypassWin11 = bypassWin11,
                                bypassNro = bypassNro,
                                editionIndex = if (selectedEdition > 0) selectedEdition else 1,
                                driverDir = driverDir
                            )

                            buildWindowsToGo(
                                nativeDir = nativeDir,
                                wimOrEsd = wimFile,
                                editionIndex = opts.editionIndex,
                                sizeBytes = targetBytes,
                                label = opts.label,
                                outImgPath = stageImgPath,
                                usbDrive = usbDrive,
                                usbSink = usbSink,
                                opts = opts,
                                cancel = cancel
                            ) { pLabel, pFrac ->
                                phase = pLabel
                                frac = pFrac
                            }
                        } catch (e: Exception) {
                            if (usbDrive == null) File(outPath).delete()
                            throw e
                        } finally {
                            usbSink?.close()
                            stagedIsoDir?.deleteRecursively()
                            if (usbDrive != null) File(stageImgPath).delete()
                        }
                    } else {
                        val sink: Sink = if (usbDrive != null) UsbSink(UsbDisk.open(ctx, usbDrive)) else FileSink(outPath, extraBytes)
                        var staged: File? = null
                        try {
                            if (mode == 1) {
                                var dir = File(winSource)
                                if (!dir.isDirectory) {
                                    val st = File(ctx.externalCacheDir ?: ctx.cacheDir, "winiso")
                                    st.deleteRecursively(); st.mkdirs(); staged = st
                                    val need = dir.length()
                                    if (st.usableSpace < need + (256L shl 20)) throw IOException("Not enough free space to unpack the ISO (" + human(need) + " needed)")
                                    phase = "Unpacking ISO"
                                    extractIso("$nativeDir/lib7zz.so", dir, st, cancel) { f -> frac = f }
                                    dir = st
                                }
                                phase = "Writing Windows installer"; frac = 0f
                                val opts = BootOptions(gpt, vlabel, cluster, exfat, bypassWin11, bypassNro, selectedEdition, driverDir)
                                buildWindowsMedia(
                                    dir, sink, extraBytes, opts,
                                    if (exfat) loadEspTree(ctx.assets) else null,
                                    cancel
                                ) { d, t -> frac = if (t > 0) d.toFloat() / t else -1f }
                            } else {
                                phase = "Writing image"
                                flashBlocking(source, sink, cancel) { d, t -> frac = if (t > 0) d.toFloat() / t else -1f }
                            }
                        } catch (e: Exception) {
                            if (usbDrive == null) { sink.close(); File(outPath).delete() }
                            throw e
                        } finally {
                            sink.close()
                            staged?.deleteRecursively()
                        }
                    }
                }
            } catch (e: CancellationException) {
                "Cancelled"
            } catch (e: Exception) {
                "Failed: " + (e.message ?: e.javaClass.simpleName)
            }
            running = false
        }
    }

Use code with caution.
Column(
Modifier.verticalScroll(rememberScrollState()).padding(16.dp, 4.dp, 16.dp, 24.dp),
verticalArrangement = Arrangement.spacedBy(12.dp)
) {
FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
FilterChip(mode == 0, { mode = 0 }, { Text("Disk image") })
FilterChip(mode == 1, { mode = 1; if (vlabel == "WINTOGO") vlabel = "BOOTABLE" }, { Text("Bootable ISO (UEFI)") })
FilterChip(mode == 2, { mode = 2; gpt = true; if (vlabel == "BOOTABLE") vlabel = "WINTOGO"; if (name == "bootable.img") name = "wintogo.img" }, { Text("Windows To Go") })
}
Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
Row(verticalAlignment = Alignment.CenterVertically) {
Badge(Ic.Disc, Hue.Orange); Spacer(Modifier.width(14.dp))
Text(
when (mode) {
1 -> "ISO or setup files"
2 -> "Windows ISO or extracted folder"
else -> "Image to write"
},
style = MaterialTheme.typography.titleMedium
)
}
if (isWinMode) {
PathField(winIso, "ISO file", true) { winIso = it; winDir = "" }
PathField(winDir, "or extracted folder", false) { winDir = it; winIso = "" }
Text(
if (mode == 2)
"Deploys Windows directly onto an NTFS partition + 100 MB FAT32 EFI boot partition (requires root + bundled wimapply/mkntfs)."
else
"Copies the ISO's files onto a FAT32/exFAT drive that boots in UEFI mode. Over 4 GB install.wim files split automatically on FAT32.",
style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
)
if (wimList.isNotEmpty()) {
Text("Windows editions in this image", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
wimList.forEach {
Text(
"${it.index} · ${it.name}" + if (it.bytes > 0) "  (${human(it.bytes)})" else "",
style = MaterialTheme.typography.bodyMedium
)
}
}
} else {
PathField(source, "ISO / IMG / DMG", true) { source = it }
Text(
if (isDmg)
"Apple disk image: converted to a raw disk and written. Zlib, raw and zero blocks are supported."
else
"Raw images (.iso, .img, .bin) are copied as they are. .gz and .zip are unpacked on the fly.",
style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
)
}
}
}
if (isWinMode) {
Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
Row(verticalAlignment = Alignment.CenterVertically) {
Badge(Ic.Folder, Hue.Green); Spacer(Modifier.width(14.dp))
Text(if (mode == 2) "Windows To Go & Dism++ options" else "Drive properties & Dism++ options", style = MaterialTheme.typography.titleMedium)
}
if (mode == 1) {
Text("Partition scheme", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
FilterChip(gpt, { gpt = true }, { Text("GPT") })
FilterChip(!gpt, { gpt = false }, { Text("MBR") })
}
Text("File system", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
FilterChip(!exfat, { exfat = false }, { Text("FAT32") })
FilterChip(exfat, { exfat = true }, { Text("exFAT") })
}
Text(
if (exfat) "exFAT keeps install.wim intact and adds a 34 MB FAT32 UEFI loader partition (Secure Boot off)."
else "FAT32 boots natively with Secure Boot on; install.wim > 4 GB splits into install.swm parts.",
style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
)
Text("Cluster size", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
listOf(0 to "Default", 4096 to "4 KB", 8192 to "8 KB", 16384 to "16 KB", 32768 to "32 KB").forEach { (v, label) ->
FilterChip(cluster == v, { cluster = v }, { Text(label) })
}
}
} else {
Text("Layout: GPT + 100 MB FAT32 ESP + NTFS Windows Partition (UEFI)", style = MaterialTheme.typography.bodySmall, color = cs.primary)
}
OutlinedTextField(
vlabel, { vlabel = it.take(11) },
label = { Text("Volume label") }, singleLine = true, modifier = Modifier.fillMaxWidth()
)
HorizontalDivider(color = cs.outlineVariant)
Text("Dism++ Unattended & Driver Tweaks", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
Row(verticalAlignment = Alignment.CenterVertically) {
Column(Modifier.weight(1f)) {
Text("Bypass Windows 11 hardware checks")
Text("Skips TPM 2.0, Secure Boot, RAM & CPU checks", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
}
Switch(bypassWin11, { bypassWin11 = it })
}
Row(verticalAlignment = Alignment.CenterVertically) {
Column(Modifier.weight(1f)) {
Text("Skip Microsoft Account (BypassNRO)")
Text("Allows offline local account creation in OOBE", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
}
Switch(bypassNro, { bypassNro = it })
}
if (wimList.isNotEmpty()) {
Text(if (mode == 2) "Windows edition to deploy" else "Auto-select edition in Setup", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
if (mode == 1) {
FilterChip(selectedEdition == 0, { selectedEdition = 0 }, { Text("Ask in Setup") })
}
wimList.forEach { ed ->
val isSel = if (mode == 2 && selectedEdition == 0) ed.index == 1 else selectedEdition == ed.index
FilterChip(isSel, { selectedEdition = ed.index }, { Text("${ed.index}. ${ed.name}") })
}
}
}
if (mode == 1) {
PathField(driverDir, "Inject drivers folder ($WinPEDriver$)", false) { driverDir = it }
}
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
if (mode == 2) {
Text("Virtual disk size (GB)", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
listOf("24", "32", "64", "128").forEach { preset ->
FilterChip(wtgSizeGb == preset, { wtgSizeGb = preset }, { Text("$preset GB") })
}
}
OutlinedTextField(
wtgSizeGb, { wtgSizeGb = it },
label = { Text("Custom virtual size (GB, min 16)") }, singleLine = true,
keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
supportingText = { Text("Created as a sparse file—only uses space for deployed Windows files.") }
)
} else {
OutlinedTextField(
extra, { extra = it }, label = { Text("Extra free space (MB)") }, singleLine = true,
keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
supportingText = { Text("Optional. Share the result from the USB tab to boot a PC from your phone.") }
)
}
}
}
}
if (running) ProgressCard(phase, frac, Modifier.padding(horizontal = 0.dp), onCancel = { job?.cancel() })
else if (status.isNotEmpty()) Text(
status, style = MaterialTheme.typography.bodyMedium,
color = if (status.startsWith("Failed")) cs.error else cs.onSurface,
modifier = Modifier.padding(horizontal = 8.dp)
)
Button(
onClick = { if (toUsb) confirm = true else start() },
enabled = !running && activeSource.isNotBlank() && (!toUsb || drives.isNotEmpty()) && (toUsb || name.isNotBlank()),
modifier = Modifier.fillMaxWidth().height(56.dp)
) {
Text(
when {
mode == 2 && toUsb -> "Create Windows To Go on USB"
mode == 2 -> "Create Windows To Go image"
toUsb -> "Write to drive"
else -> "Create virtual drive"
}
)
}
}
if (confirm) AlertDialog(
onDismissRequest = { confirm = false }, shape = RoundedCornerShape(32.dp), containerColor = cs.surfaceContainerHigh,
icon = { Icon(Ic.Delete, null, tint = cs.error) }, title = { Text("Erase this drive?") },
text = { Text("Everything on " + (drives.getOrNull(sel)?.title ?: "the drive") + " will be erased and replaced with " + activeSource.substringAfterLast('/') + ".") },
confirmButton = { TextButton({ confirm = false; start() }) { Text("Erase and write", color = cs.error) } },
dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
)
}