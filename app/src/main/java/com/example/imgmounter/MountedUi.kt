package com.example.imgmounter

import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.foundation.horizontalScroll
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import java.io.IOException

/** Same effect as "diskutil disableJournal": clears one flag, and only when the journal is provably empty. */
private suspend fun journalOff(file: String, offset: Long, length: Long): String = withContext(Dispatchers.IO) {
    try {
        if (listMounts().any { it.file == realPath(file) }) throw IOException("Unmount every volume of this image or drive first")
        fun num(b: ByteArray, at: Int, n: Int, little: Boolean = false): Long =
            (0 until n).fold(0L) { v, i -> (v shl 8) or (b[at + if (little) n - 1 - i else i].toLong() and 255) }
        RootDisk(file).use { d ->
            val head = d.read(offset + 1024, 512)
            val sig = num(head, 0, 2)
            if (sig != 0x482BL && sig != 0x4858L) throw IOException("Not an HFS+ volume")
            val attr = num(head, 4, 4)
            if (attr and 0x2000L == 0L) return@use "Journaling is already off"
            if (attr and 0x100L == 0L || attr and 0x800L != 0L)
                throw IOException("The volume was not ejected cleanly. Tap Repair under First Aid, then try again")
            val block = num(head, 40, 4)
            val info = d.read(offset + num(head, 12, 4) * block, 512)
            if (num(info, 0, 4) and 1L == 0L) throw IOException("The journal is on another device")
            val journal = d.read(offset + num(info, 36, 8), 512)
            val little = num(journal, 4, 4, true) == 0x12345678L
            if (num(journal, 0, 4, little) != 0x4A4E4C78L) throw IOException("The journal could not be read")
            if (num(journal, 8, 8, little) != num(journal, 16, 8, little))
                throw IOException("The journal still holds unfinished writes. Tap Repair under First Aid, which finishes them, then try again")
            // Primary header, then the spare copy 1024 bytes before the end of the volume.
            val end = minOf(length, num(head, 44, 4) * block)
            for (at in listOf(offset + 1024, offset + end - 1024)) {
                val h = d.read(at, 512)
                if (num(h, 0, 2) != sig) continue
                h[6] = (h[6].toInt() and 0x20.inv()).toByte()
                d.write(at, h)
            }
            "Journaling is off. Mount with Read-only switched off. On a Mac, turn it back on with diskutil enableJournal"
        }
    } catch (e: Exception) { "Failed: ${e.message}" }
}

/** Apple's HFS+ checker (fsck_hfs) on one partition of [file], which must not be in use. */
private suspend fun firstAid(file: String, part: Part, lib: String, repair: Boolean): String = try {
    if (listOf("libmuslld.so", "libfsckhfs.so").any { !java.io.File(lib, it).exists() })
        throw IOException("This build doesn't include fsck_hfs. Check fsckhfs.log of the driver build")
    if (listMounts().any { it.file == realPath(file) }) throw IOException("Unmount every volume of this image or drive first")
    val path = realPath(file)
    val (shared, _) = Root.run("grep -qxF ${q(path)} /config/usb_gadget/*/functions/mass_storage*/lun*/file 2>/dev/null")
    if (shared == 0) throw IOException("Stop sharing this image over USB first")
    val start = part.offset / 512
    val count = part.size / 512
    if (repair) FsTools.repair(path, start, count, "hfsplus", lib) else FsTools.check(path, start, count, "hfsplus", lib)
} catch (e: IOException) { "Failed: ${e.message}" }

@Composable
private fun FirstAid(file: String, part: Part) {
    val ctx = LocalContext.current
    var busy by remember(file, part) { mutableStateOf(false) }
    var armed by remember(file, part) { mutableStateOf(false) }
    var report by remember(file, part) { mutableStateOf("") }
    val lib = ctx.applicationInfo.nativeLibraryDir
    // Runs outside the window's scope, so closing the window doesn't cut a repair off halfway.
    fun start(repair: Boolean) {
        busy = true; armed = false; report = ""
        Background.scope.launch {
            try { report = Background.working(ctx) { firstAid(file, part, lib, repair) } } finally { busy = false }
        }
    }
    Text("First Aid", style = MaterialTheme.typography.titleSmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton({ start(false) }, enabled = !busy) { Text("Check") }
        OutlinedButton({ if (armed) { start(true) } else { armed = true } }, enabled = !busy) {
            Text(if (armed) "Backed up? Tap again" else "Repair")
        }
    }
    if (busy) {
        Text("Working… a large volume can take several minutes.", style = MaterialTheme.typography.bodySmall)
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    if (report.isNotEmpty()) SelectionContainer { Text(report, style = MaterialTheme.typography.bodySmall) }
}

@Composable
fun JournalButton(file: String, part: Part) {
    FirstAid(file, part)
    var armed by remember(file, part) { mutableStateOf(false) }
    var note by remember(file, part) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    OutlinedButton({
        if (!armed) armed = true
        else { armed = false; scope.launch { note = journalOff(file, part.offset, part.size) } }
    }) { Text(if (armed) "Backed up? Tap again" else "Turn journal off to allow writing") }
    if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall)
}

private suspend fun space(mp: String): Pair<Long, Long>? {
    val (_, out) = Root.run(ns("df -k ${q(mp)} | tail -n +2"))
    val t = out.trim().split(Regex("\\s+"))
    val p = t.indexOfLast { it.endsWith("%") }
    if (p < 3) return null
    return (t[p - 2].toLongOrNull() ?: return null) * 1024 to (t[p - 1].toLongOrNull() ?: return null) * 1024
}

@Composable
private fun MountCard(m: Mount, onOpen: (String) -> Unit, onUnmount: (Mount) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val use by produceState<Pair<Long, Long>?>(null, m.mp) { value = space(m.mp) }
    Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Surface(color = cs.primaryContainer, contentColor = cs.onPrimaryContainer, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(m.mp.substringAfterLast('/'), style = MaterialTheme.typography.titleMedium)
                    Text("${m.fs.uppercase()} · ${m.file.substringAfterLast('/')}", style = MaterialTheme.typography.bodySmall)
                    use?.let { (used, free) ->
                        val all = (used + free).coerceAtLeast(1)
                        LinearProgressIndicator(progress = { used.toFloat() / all }, modifier = Modifier.fillMaxWidth())
                        Text("${human(used)} used · ${human(free)} free of ${human(all)}")
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                TextButton({ onUnmount(m) }) { Text("Unmount") }
                FilledTonalButton({ onOpen(m.mp) }) { Text("Open files") }
            }
        }
    }
}

@Composable
private fun UsbCard(usb: UsbBlock, mounts: List<Mount>, onJob: (suspend () -> String) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val dev = "/dev/block/${usb.name}"
    val parts by produceState<List<Part>?>(null, usb) {
        val found = parsePartitions(dev)
        value = found.ifEmpty { listOf(Part("Whole drive", 0L, usb.sectors * 512, detectFs(dev, 0L))) }
    }
    var sel by remember(usb) { mutableIntStateOf(0) }
    var ro by remember(usb) { mutableStateOf(!Prefs.writable) }
    Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("USB · ${usb.model}", style = MaterialTheme.typography.titleMedium)
            val ps = parts ?: return@Column Text("Reading partition table…")
            VolumeBar(ps, sel) { sel = it }
            val p = ps.getOrNull(sel) ?: return@Column
            DetailRow("Name", p.label)
            DetailRow("Size", human(p.size))
            DetailRow("File system", if (p.fs == "unknown") "Not recognised" else p.fs.uppercase())
            DetailRow("Starts at", human(p.offset))
            if (p.fs == "hfsplus") JournalButton(dev, p)
            Row(verticalAlignment = Alignment.CenterVertically) { Text("Read-only", Modifier.weight(1f)); Switch(ro, { ro = it }) }
            FilledTonalButton({
                onJob {
                    // Android's own mount of the same drive must go first: two writers would corrupt it.
                    Root.run(ns(("for f in /sys/block/${usb.name}/dev /sys/block/${usb.name}/${usb.name}*/dev; do " +
                        "m=@(cat @f 2>/dev/null) && sm unmount public:@{m%:*},@{m#*:} 2>/dev/null; done; sync").replace("@", "$")))
                    val fs = p.fs.takeIf { it != "unknown" } ?: "auto"
                    mountImage(dev, p.offset, "p${sel + 1}", ro, fs, true, p.size).second
                }
            }, enabled = mounts.none { it.file == dev && it.mp.endsWith("p${sel + 1}") }) { Text("Mount") }
        }
    }
}

@Composable
fun MountedList(mounts: List<Mount>, onOpen: (String) -> Unit, onJob: (suspend () -> String) -> Unit, onUnmount: (Mount) -> Unit) {
    var tick by remember { mutableIntStateOf(0) }
    val drives = rememberUsbBlocks(true, tick) // rescans by itself when a drive is plugged in or removed
    LazyColumn(contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        itemsIndexed(mounts) { _, m -> MountCard(m, onOpen, onUnmount) }
        itemsIndexed(drives) { _, d -> UsbCard(d, mounts, onJob) }
        item {
            if (mounts.isEmpty() && drives.isEmpty()) Text("Nothing mounted and no USB drive found", Modifier.padding(16.dp))
            if (drives.isEmpty()) UsbHint()
            OutlinedButton({ tick++ }) { Text("Look for USB drives") }
        }
    }
}
