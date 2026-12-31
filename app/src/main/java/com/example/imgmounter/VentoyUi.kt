package com.example.imgmounter

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VentoyCard() {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    var running by FlashState.running
    var phase by FlashState.phase
    var frac by FlashState.frac
    var status by FlashState.status
    var job by FlashState.job
    var drives by remember { mutableStateOf(listUsbDrives(ctx)) }
    var sel by remember { mutableIntStateOf(0) }
    var useImage by remember { mutableStateOf(false) }
    var image by remember { mutableStateOf("") }
    var gpt by remember { mutableStateOf(false) }
    var latest by remember { mutableStateOf<VentoyRelease?>(null) }
    var cached by remember { mutableStateOf(cachedVentoy(ctx)?.version) }
    var online by remember { mutableStateOf("Checking for the latest release…") }
    var found by remember { mutableStateOf<Pair<String, VentoyOnDrive?>?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var confirmWrite by remember { mutableStateOf(false) }
    var check by remember { mutableIntStateOf(0) }
    var canCancel by remember { mutableStateOf(true) }

    LaunchedEffect(check) {
        online = "Checking for the latest release…"
        try {
            val r = withContext(Dispatchers.IO) { latestVentoy() }
            latest = r; online = "Latest release: " + r.version
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { online = "Couldn't check for updates: " + (e.message ?: e.javaClass.simpleName) }
    }

    fun drive() = drives.getOrNull(sel) ?: throw IOException("No USB drive selected")

    fun targetId() = if (useImage) image else drives.getOrNull(sel)?.device?.deviceName

    fun background(first: String, also: String? = null, work: suspend (() -> Boolean) -> String) {
        val keys = listOfNotNull(if (useImage) Locks.file(image) else Locks.DRIVE, also).toTypedArray()
        Locks.take("Ventoy", *keys)?.let { status = it; Outcome.message = it; return }
        job = Background.scope.launch { Background.working(ctx) {
            running = true; canCancel = true; frac = -1f; phase = first; status = ""; Live.clear()
            status = try {
                withContext(Dispatchers.IO) { work { !isActive } }
            } catch (e: CancellationException) { "Cancelled" }
            catch (e: Exception) { "Failed: " + (e.message ?: e.javaClass.simpleName) }
                if (status.isNotEmpty()) Outcome.message = status
            running = false
        } }
        job?.invokeOnCompletion { Locks.free(*keys) }
    }

    suspend fun openUsb(): UsbDisk {
        val d = drive()
        if (usbMounted()) throw IOException("A USB partition is mounted. Unmount it in the Mounted tab first")
        if (!requestUsbPermission(ctx, d.device)) throw IOException("USB permission was denied")
        return UsbDisk.open(ctx, d)
    }

    /** A mounted or shared image must not be changed underneath. Without root the app can't do either. */
    suspend fun openImage(): BlockDev {
        val file = File(image)
        imageProblem(file, null, 1)?.let { throw IOException(it) }
        val path = q(realPath(image))
        val (_, out) = Root.run(ns("[ -n \"\$(losetup -j $path 2>/dev/null)\" ] && echo BUSY; grep -qxF $path /config/usb_gadget/*/functions/mass_storage*/lun*/file 2>/dev/null && echo BUSY"))
        if ("BUSY" in out) throw IOException("The image is mounted or shared over USB. Release it first")
        return FileDisk(file)
    }

    /** Runs [work] on the chosen drive or image. */
    fun onTarget(first: String, work: suspend (BlockDev, () -> Boolean) -> String) = background(first) { cancel ->
        val disk: BlockDev = if (useImage) openImage() else openUsb()
        try { work(disk, cancel) } finally { disk.close() }
    }

    fun writeImage() = background("Preparing", Locks.DRIVE) { cancel ->
        val file = File(image)
        imageProblem(file, null, 1)?.let { throw IOException(it) }
        val disk = openUsb()
        try {
            val probe = FileDisk(file)
            val hasVentoy = try { detectVentoy(probe) != null } finally { probe.close() }
            if (!hasVentoy) throw IOException("That image has no Ventoy in it. Install Ventoy into it first")
            phase = "Writing image to drive"
            Live.add("Disk image")
            flashBlocking(image, UsbSink(disk), cancel) { done, total -> Live.bytes(done); frac = if (total > 0) done.toFloat() / total else -1f }
            "Image written to the drive. Unplug and reconnect it."
        } finally { disk.close() }
    }

    /** Latest release when online, otherwise the copy kept on the phone. */
    fun release(cancel: () -> Boolean): VentoyFiles {
        val r = latest
            ?: try { latestVentoy().also { latest = it } } catch (e: Exception) { null }
            ?: return cachedVentoy(ctx) ?: throw IOException("Connect to the internet once to download Ventoy")
        phase = "Downloading Ventoy " + r.version
        val f = downloadVentoy(ctx, r, cancel) { frac = it }
        cached = f.version
        return f
    }

    fun install() = onTarget("Preparing") { disk, cancel ->
        val files = release(cancel)
        phase = "Installing Ventoy " + files.version; frac = -1f
        installVentoy(disk, files, gpt, cancel) { frac = it }
        found = null
        "Ventoy ${files.version} installed." + if (useImage) " You can now write the image to a drive." else " Unplug and reconnect the drive, then copy ISO files onto it."
    }

    fun scan() = onTarget("Reading") { disk, _ ->
        val on = detectVentoy(disk)
        found = targetId().orEmpty() to on
        if (on == null) "No Ventoy found." else "Ventoy ${on.version} found (${if (on.gpt) "GPT" else "MBR"})."
    }

    fun update() = onTarget("Preparing") { disk, cancel ->
        // Look again: the drive may have been swapped since it was checked.
        val on = detectVentoy(disk) ?: throw IOException("No Ventoy found")
        val files = release(cancel)
        if (versionNewer(on.version, files.version)) throw IOException("The drive has ${on.version}, newer than ${files.version}")
        if (cancel()) throw IOException("Cancelled")
        canCancel = false
        phase = "Updating to ${files.version}. Don't unplug the drive"; frac = -1f
        updateVentoy(disk, on, files) { frac = it }
        found = targetId().orEmpty() to VentoyOnDrive(files.version, on.gpt, on.efiStart)
        "Ventoy updated to ${files.version}. Your ISO files were not touched."
    }

    Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Badge(Ic.Usb, Hue.Blue); Spacer(Modifier.width(14.dp)); Text("Ventoy", style = MaterialTheme.typography.titleMedium)
            }
            Text("Install once, then copy ISO files to the drive and pick one from the boot menu. With Secure Boot on, the PC asks you to enroll Ventoy's key on first boot.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            Text(online + (cached?.let { " · on this phone: $it" } ?: ""), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton({ check++ }) { Text("Check again") }
            Text("Work on", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PopChip(!useImage, { useImage = false; found = null }, { Text("USB drive") })
                PopChip(useImage, { useImage = true; found = null }, { Text("Existing .img") })
            }
            if (useImage) {
                PathField(image, "Raw disk image (1 GB or more)", true) { image = it; found = null }
                Text("USB drive to write the image to", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
            }
            if (drives.isEmpty()) Text("No USB drive found. Connect it through an OTG adapter, then tap Refresh.", style = MaterialTheme.typography.bodyMedium)
            drives.forEachIndexed { i, d ->
                Row(Modifier.fillMaxWidth().clickable(enabled = !running) { sel = i; found = null }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(sel == i, { sel = i; found = null }, enabled = !running)
                    Text(d.title, style = MaterialTheme.typography.bodyLarge)
                }
            }
            OutlinedButton({ drives = listUsbDrives(ctx); sel = 0; found = null }, enabled = !running) { Text("Refresh") }
            Text("Partition scheme for a new install", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PopChip(!gpt, { gpt = false }, { Text("MBR") })
                PopChip(gpt, { gpt = true }, { Text("GPT") })
            }
        }
    }
    if (running) OperationScreen("Ventoy", listOf("Ventoy"), 0, phase, frac, onCancel = if (canCancel) ({ job?.cancel(); Unit }) else null) { if (running) Now(phase, frac) else null }
    else if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodyMedium, color = if (status.startsWith("Failed")) cs.error else cs.onSurface)

    val on = found?.takeIf { it.first == targetId() }?.second
    val blocked = if (running || (useImage && image.isBlank())) null else Locks.blocked(if (useImage) Locks.file(image) else Locks.DRIVE)
    blocked?.let { Text(it) }
    val ready = !running && blocked == null && if (useImage) image.isNotBlank() else drives.isNotEmpty()
    OutlinedButton({ scan() }, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text(if (useImage) "Check image for Ventoy" else "Check drive for Ventoy") }
    if (on != null) {
        val target = latest?.version ?: cached
        Button({ update() }, enabled = ready && target != null && !versionNewer(on.version, target), modifier = Modifier.fillMaxWidth()) {
            Text(if (target != null && versionNewer(target, on.version)) "Update ${on.version} → $target (keeps files)" else "Repair boot files (keeps files)")
        }
    }
    Button({ confirm = true }, enabled = ready, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text(if (useImage) "Install Ventoy into image (erases it)" else "Install Ventoy (erases drive)") }
    if (useImage) OutlinedButton({ confirmWrite = true }, enabled = ready && drives.isNotEmpty() && Locks.blocked(Locks.DRIVE) == null, modifier = Modifier.fillMaxWidth()) { Text("Write image to USB drive") }
    if (confirmWrite) AlertDialog(
        onDismissRequest = { confirmWrite = false },
        title = { Text("Erase this drive?") },
        text = { Text("Everything on " + (drives.getOrNull(sel)?.title ?: "the drive") + " will be replaced with " + image.substringAfterLast('/') + ". The drive keeps the image's partition sizes, so extra space stays unused.") },
        confirmButton = { TextButton({ confirmWrite = false; writeImage() }) { Text("Erase and write", color = cs.error) } },
        dismissButton = { TextButton({ confirmWrite = false }) { Text("Cancel") } }
    )

    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(if (useImage) "Erase this image?" else "Erase this drive?") },
        text = { Text("Everything on " + (if (useImage) image.substringAfterLast('/') else drives.getOrNull(sel)?.title ?: "the drive") + " will be permanently deleted.") },
        confirmButton = { TextButton({ confirm = false; install() }) { Text("Erase and install", color = cs.error) } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
    )
}
