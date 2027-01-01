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
    val scope = Background.scope
    val cs = MaterialTheme.colorScheme
    var gpt by remember { mutableStateOf(true) }
    var fs by remember { mutableStateOf("fat32") }
    var wtg by remember { mutableStateOf(false) }
    var ventoy by remember { mutableStateOf(false) }
    var efi by remember { mutableStateOf(false) }
    var dmg by remember { mutableStateOf(false) }
    var repair by remember { mutableStateOf(false) }
    var mac by remember { mutableStateOf(false) }
    var disks by remember { mutableStateOf(false) }
    var rec by remember { mutableStateOf(false) }
    var wtgIndex by remember { mutableStateOf("1") }
    var wtgGb by remember { mutableStateOf("32") }
    var cluster by remember { mutableIntStateOf(0) }
    var vlabel by remember { mutableStateOf("BOOTABLE") }
    var winIso by remember { mutableStateOf("") }
    var winDir by remember { mutableStateOf("") }
    var toUsb by remember { mutableStateOf(true) }
    var drives by remember { mutableStateOf(listUsbDrives(ctx)) }
    var sel by remember { mutableIntStateOf(0) }
    var folder by remember { mutableStateOf("/sdcard") }
    var name by remember { mutableStateOf("bootable.img") }
    var extra by remember { mutableStateOf("0") }
    var running by FlashState.running
    var phase by FlashState.phase
    var frac by FlashState.frac
    var status by FlashState.status
    var confirm by remember { mutableStateOf(false) }
    var job by FlashState.job
    var wimList by remember { mutableStateOf<List<WimImageInfo>>(emptyList()) }
    val source = if (winIso.isNotBlank()) winIso else winDir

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
        val key = if (toUsb) Locks.DRIVE else Locks.file(folder.trimEnd('/') + "/" + name.trim())
        Locks.take("the flash", key)?.let { status = it; Outcome.message = it; return }
        job = scope.launch { Background.working(ctx) {
            running = true; frac = -1f; phase = "Preparing"; status = ""; Live.clear()
            status = try {
                val extraBytes = (extra.toLongOrNull() ?: 0L) shl 20
                val usbDrive = if (toUsb) (drives.getOrNull(sel) ?: throw IOException("No USB drive selected")) else null
                if (usbDrive != null && usbMounted()) throw IOException("A USB partition is mounted. Unmount it in the Mounted tab first")
                if (usbDrive != null && !requestUsbPermission(ctx, usbDrive.device)) throw IOException("USB permission was denied")
                val outPath = folder.trimEnd('/') + "/" + name.trim()
                withContext(Dispatchers.IO) {
                    if (usbDrive == null && File(outPath).exists()) throw IOException("A file with that name already exists")
                    val sink: Sink = if (usbDrive != null) UsbSink(UsbDisk.open(ctx, usbDrive)) else FileSink(outPath, 0L)
                    var staged: File? = null
                    try {
                        val cancel = { !isActive }
                        var dir = File(source)
                        if (!dir.isDirectory) {
                            val st = File(ctx.externalCacheDir ?: ctx.cacheDir, "winiso")
                            st.deleteRecursively(); st.mkdirs(); staged = st
                            val need = dir.length()
                            if (st.usableSpace < need + (256L shl 20)) throw IOException("Not enough free space to unpack the ISO (" + human(need) + " needed)")
                            phase = "Unpacking ISO"
                            extractIso(ctx.applicationInfo.nativeLibraryDir + "/lib7zz.so", dir, st, cancel) { f -> Live.bytes((f * need).toLong()); frac = f }
                            dir = st
                        }
                        phase = if (wtg) "Writing Windows To Go drive" else "Writing Windows installer"; frac = 0f
                        if (wtg) buildWtgMedia(dir, sink, vlabel, wtgIndex.toIntOrNull() ?: 1, (wtgGb.toLongOrNull() ?: 32L) shl 30, cancel) { d, t -> Live.bytes(d); frac = if (t > 0) d.toFloat() / t else -1f }
                        else buildWindowsMedia(dir, sink, extraBytes, BootOptions(gpt, vlabel, cluster, fs), if (fs != "fat32") loadEspTree(ctx.assets) else null, cancel) { d, t -> Live.bytes(d); frac = if (t > 0) d.toFloat() / t else -1f }
                    } catch (e: Exception) {
                        if (usbDrive == null) { sink.close(); File(outPath).delete() }
                        throw e
                    } finally { sink.close(); staged?.deleteRecursively() }
                }
            } catch (e: CancellationException) { "Cancelled" }
            catch (e: Exception) { "Failed: " + (e.message ?: e.javaClass.simpleName) }
                if (status.isNotEmpty()) Outcome.message = status
            running = false
        } }
        job?.invokeOnCompletion { Locks.free(key) }
    }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp, 4.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FlashMenu(
            listOf(
                FlashTool("Bootable ISO (UEFI)", Ic.Disc, !rec && !disks && !mac && !repair && !efi && !dmg && !ventoy && !wtg) { rec = false; disks = false; mac = false; repair = false; dmg = false; efi = false; ventoy = false; wtg = false },
                FlashTool("Windows To Go", Ic.Apps, !rec && !disks && !mac && !repair && !efi && !dmg && !ventoy && wtg) { rec = false; disks = false; mac = false; repair = false; dmg = false; efi = false; ventoy = false; wtg = true },
                FlashTool("Ventoy", Ic.Usb, !rec && !disks && !mac && !repair && !efi && !dmg && ventoy) { rec = false; disks = false; mac = false; repair = false; dmg = false; efi = false; ventoy = true },
                FlashTool("EFI / OpenCore", Ic.Flash, !rec && !disks && !mac && !repair && efi) { rec = false; disks = false; mac = false; repair = false; dmg = false; efi = true },
                FlashTool("DMG → IMG", Ic.Copy, !rec && !disks && !mac && !repair && dmg) { rec = false; disks = false; mac = false; repair = false; dmg = true; efi = false; ventoy = false },
                FlashTool("Check & repair", Ic.Check, !rec && !disks && !mac && repair) { rec = false; disks = false; mac = false; repair = true },
                FlashTool("macOS installer", Ic.Laptop, !rec && !disks && mac) { rec = false; disks = false; mac = true },
                FlashTool("Partitions & recovery", Ic.Archive, !rec && disks) { rec = false; disks = true },
                FlashTool("Data recovery", Ic.Search, rec) { rec = true }
            )
        )
        // Bootable ISO uses the controls below; every other mode has its own card.
        DownloadsCard()
        val section = when { rec -> "rec"; disks -> "disks"; mac -> "mac"; repair -> "repair"; dmg -> "dmg"; efi -> "efi"; ventoy -> "ventoy"; wtg -> "wtg"; else -> "iso" }
        Kept(section == "rec") { DataRecoveryCard() }
        Kept(section == "disks") { PartitionCard() }
        Kept(section == "mac") { MacSetupCard() }
        Kept(section == "repair") { CheckDiskCard() }
        Kept(section == "dmg") { DmgCard() }
        Kept(section == "efi") { EfiCard() }
        Kept(section == "ventoy") { VentoyCard() }
        Kept(section == "wtg") { DirectInstallCard() }
        // Also the screen Windows To Go shares with the ISO writer.
        Kept(section == "iso") {
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(Ic.Disc, Hue.Orange); Spacer(Modifier.width(14.dp))
                    Text("ISO or setup files", style = MaterialTheme.typography.titleMedium)
                }
                PathField(winIso, "ISO file", true) { winIso = it; winDir = "" }
                PathField(winDir, "or extracted folder", false) { winDir = it; winIso = "" }
                if (wtg) Text(
                    "Windows To Go: the drive gets the installer plus a setup script. On the first PC boot (UEFI) it creates an NTFS partition in the free space, applies the edition below with DISM, writes the boot files with bcdboot and restarts into Windows. Needs a drive of 32 GB or more; a USB SSD works best.",
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
                ) else Text(
                    "Copies the ISO's files onto a FAT32 drive that boots in UEFI mode: Windows installers, most Linux live ISOs and many tools. A Windows install.wim over 4 GB is split into install.swm parts automatically, as Dism++ and Windows' own tools do on a PC.",
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
                )
                if (wimList.isNotEmpty()) {
                    Text("Windows editions in this installer", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                    wimList.forEach { Text(it.index.toString() + " · " + it.name + if (it.bytes > 0) "  (" + human(it.bytes) + ")" else "", style = MaterialTheme.typography.bodyMedium) }
                }
                if (wtg) OutlinedTextField(wtgIndex, { wtgIndex = it.filter { c -> c.isDigit() }.take(3) }, label = { Text("Edition number to install") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text("Pick the extracted folder instead of the ISO to see the edition numbers here.") })
            }
        }
        if (!wtg) Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(Ic.Folder, Hue.Green); Spacer(Modifier.width(14.dp)); Text("Drive properties", style = MaterialTheme.typography.titleMedium)
                }
                Text("Partition scheme", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PopChip(gpt, { gpt = true }, { Text("GPT") })
                    PopChip(!gpt, { gpt = false }, { Text("MBR") })
                }
                Text("Target system", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                Text("UEFI (non-CSM)", style = MaterialTheme.typography.bodyLarge)
                Text("Legacy BIOS boot needs boot code that isn't included. Hybrid Linux ISOs that must boot on BIOS PCs can be used with Ventoy instead.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                Text("File system", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PopChip(fs == "fat32", { fs = "fat32" }, { Text("FAT32") })
                    PopChip(fs == "exfat", { fs = "exfat" }, { Text("exFAT") })
                    PopChip(fs == "ntfs", { fs = "ntfs" }, { Text("NTFS") })
                }
                Text(when (fs) { "exfat" -> "exFAT has no 4 GB file limit, so install.wim stays in one piece. UEFI can't read exFAT natively, so the drive gets a second 34 MB FAT32 loader partition with an exFAT driver (UEFI:NTFS style). Secure Boot must be off."; "ntfs" -> "NTFS written by the app itself (cluster size up to 4 KB), no 4 GB limit. UEFI needs a driver, so the drive gets a second 34 MB FAT32 loader partition (UEFI:NTFS). Secure Boot must be off. Experimental: run chkdsk on the result."; else -> "FAT32 is what UEFI firmware reads natively. Files over 4 GB (install.wim) are split automatically." }, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                Text("Cluster size", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to "Default", 4096 to "4 KB", 8192 to "8 KB", 16384 to "16 KB", 32768 to "32 KB").forEach { (v, label) ->
                        PopChip(cluster == v, { cluster = v }, { Text(label) })
                    }
                }
                OutlinedTextField(vlabel, { vlabel = it.take(11) }, label = { Text("Volume label") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        }
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(Ic.Usb, Hue.Blue); Spacer(Modifier.width(14.dp)); Text("Write to", style = MaterialTheme.typography.titleMedium)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PopChip(toUsb, { toUsb = true }, { Text("USB drive (OTG)") })
                    PopChip(!toUsb, { toUsb = false }, { Text("Virtual image file") })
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
        if (running) {
            // The title follows the current phase: unpacking the ISO is extraction, writing Windows is installation.
            val unpacks = winIso.isNotBlank()
            val steps = if (unpacks) listOf("Prepare", "Extract ISO", "Write drive") else listOf("Prepare", "Write drive")
            val step = when { phase == "Preparing" -> 0; phase == "Unpacking ISO" -> 1; else -> steps.lastIndex }
            val title = when { phase == "Preparing" -> "Preparing…"; phase == "Unpacking ISO" -> "Extracting…"; else -> "Installing…" }
            OperationScreen(title, steps, step, phase, frac, onCancel = { job?.cancel() }) {
                val t = when (phase) { "Preparing" -> "Preparing…"; "Unpacking ISO" -> "Extracting…"; else -> "Installing…" }
                if (running) Now(phase, frac, t) else null
            }
        }
        else if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodyMedium, color = if (status.startsWith("Failed")) cs.error else cs.onSurface, modifier = Modifier.padding(horizontal = 8.dp))
        Button(
            onClick = { if (toUsb) confirm = true else start() },
            enabled = !running && Locks.blocked(if (toUsb) Locks.DRIVE else Locks.file(folder.trimEnd('/') + "/" + name.trim())) == null && source.isNotBlank() && (!toUsb || drives.isNotEmpty()) && (toUsb || name.isNotBlank()),
            modifier = Modifier.fillMaxWidth().height(56.dp).pop()
        ) { Text(if (toUsb) "Write to drive" else "Create virtual drive") }
        Text(
            "Windows To Go applies Windows on the PC at first boot because DISM and bcdboot only run on Windows. For a macOS .app installer, use the macOS installer tab.",
            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp)
        )
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false }, shape = RoundedCornerShape(32.dp), containerColor = cs.surfaceContainerHigh,
        icon = { Icon(Ic.Delete, null, tint = cs.error) }, title = { Text("Erase this drive?") },
        text = { Text("Everything on " + (drives.getOrNull(sel)?.title ?: "the drive") + " will be erased and replaced with " + source.substringAfterLast('/') + ".") },
        confirmButton = { TextButton({ confirm = false; start() }) { Text("Erase and write", color = cs.error) } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
    )
}
