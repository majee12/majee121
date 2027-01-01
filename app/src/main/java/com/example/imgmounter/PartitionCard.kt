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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private val FORMATS = listOf(
    "exfat" to "exFAT", "fat32" to "FAT32", "ntfs" to "NTFS", "ext4" to "ext4", "ext3" to "ext3", "ext2" to "ext2",
    "f2fs" to "F2FS", "hfsplus" to "HFS+ (macOS)", "apfs" to "APFS (macOS)"
)

/** One block of the disk as drawn in the volume bar: a partition, or unused space when [entry] is null and [free] is set. */
private class DiskRegion(
    val start: Long, val count: Long, val entry: PEntry?, val fs: String, val label: String, val free: Boolean = false,
    val fsSectors: Long = 0, val blank: Boolean = false
)

private class DiskView(val table: PTable, val regions: List<DiskRegion>)

private fun readView(d: PDisk): DiskView {
    val t = Parts.load(d)
    fun region(e: PEntry): DiskRegion {
        val head = d.read(e.start * 512, 65536)
        val f = Parts.probe(head)
        val name = e.name.ifBlank { f?.label.orEmpty() }.ifBlank { Parts.typeName(t.scheme, e.type) }
        return DiskRegion(
            e.start, e.count, e, f?.fs ?: "unknown", name,
            fsSectors = f?.sectors ?: 0, blank = f == null && head.all { it.toInt() == 0 }
        )
    }
    // An extended partition only holds the logical ones, which are listed themselves.
    val parts = t.entries.filter { !(t.scheme == Scheme.MBR && Parts.isExtended(it.type)) }.map(::region)
    val inside = t.entries.filter { Parts.isExtended(it.type) }
    val free = if (t.readOnly == null) Parts.free(t).filter { r -> inside.none { r.first < it.end && it.start <= r.last } }
        .map { DiskRegion(it.first, it.last - it.first + 1, null, "unknown", "Free", true) } else emptyList()
    var all = (parts + free).sortedBy { it.start }
    if (t.scheme == Scheme.NONE) {
        val f = Parts.probe(d.read(0, 4096))
        all = listOf(DiskRegion(0, t.sectors, null, f?.fs ?: "unknown", f?.label?.ifBlank { "Whole disk" } ?: "Whole disk"))
    }
    return DiskView(t, all)
}

/** Folder on the phone for backups and recovered files. Made by the app so that it can write there. */
private fun outDir(name: String): File =
    File("/storage/emulated/0/IMGMounter/$name").apply { if (!isDirectory && !mkdirs()) throw IOException("Could not create $path. Allow All files access for the app.") }

private fun stamp() = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

private fun saveTable(d: PDisk, who: String): String {
    val f = File(outDir("table-backups"), "$who-${stamp()}.ptbak")
    f.writeBytes(Parts.backup(d))
    return f.path
}

/** Copies whole sectors with dd. With [rescue], unreadable blocks become zeros instead of stopping the copy. */
private suspend fun copySectors(
    from: String, skip: Long, to: String, seek: Long, count: Long, rescue: Boolean,
    cancel: AtomicBoolean, progress: (Float) -> Unit
): Long {
    var done = 0L
    var bad = 0L
    while (done < count) {
        if (cancel.get()) throw IOException("Cancelled")
        val n = minOf(131072L, count - done)
        fun dd(bs: Long, extra: String) = "dd if=${q(from)} of=${q(to)} bs=$bs skip=${(skip + done) / (bs / 512)} " +
            "seek=${(seek + done) / (bs / 512)} count=${(n + bs / 512 - 1) / (bs / 512)} conv=notrunc$extra 2>&1"
        val big = (skip + done) % 2048 == 0L && (seek + done) % 2048 == 0L && n % 2048 == 0L
        var r = Root.run(dd(if (big) 1048576 else 512, ""))
        if (r.first != 0 && rescue) { bad++; r = Root.run(dd(512, ",noerror,sync")) }
        else if (r.first != 0) throw IOException("Copy failed: " + r.second.lines().firstOrNull().orEmpty())
        done += n
        progress(done.toFloat() / count)
    }
    return bad
}

/** Formats one stretch of the disk through a loop device limited to exactly that stretch. */
private suspend fun formatRange(path: String, start: Long, count: Long, fs: String, label: String): String {
    val off = start * 512
    val len = count * 512
    val (_, out) = Root.run(ns(
        "D=\$(losetup -f); [ -n \"\$D\" ] || exit 1; " +
            "losetup -o $off -S $len \$D ${q(path)} 2>/dev/null || losetup -o $off --sizelimit $len \$D ${q(path)} || exit 1; " +
            "if [ \"\$(blockdev --getsize64 \$D)\" = $len ]; then echo \"\$D\"; else losetup -d \$D; fi"
    ))
    val dev = out.lines().lastOrNull()?.trim().orEmpty()
    if (!dev.startsWith("/dev/")) throw IOException("Could not isolate the partition safely, so nothing was formatted")
    try {
        Root.run("dd if=/dev/zero of=${q(dev)} bs=1048576 count=1 conv=notrunc 2>/dev/null")
        val (ok, msg) = formatImage(dev, len, fs, label)
        if (!ok) throw IOException(msg)
        Root.run("sync")
        if (Parts.probe(readBytes(dev, 0, 8192)) == null)
            throw IOException("The formatter finished, but no file system was written. ${if (fs == "apfs") "mkapfs is experimental: try HFS+, or erase it as APFS on a Mac." else msg}")
    } finally { Root.run(ns("losetup -d ${q(dev)}")) }
    return "Formatted as ${FORMATS.firstOrNull { it.first == fs }?.second ?: fs}"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PartitionCard() {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    var toUsb by remember { mutableStateOf(false) }
    var image by remember { mutableStateOf("") }
    var drives by remember { mutableStateOf<List<UsbBlock>>(emptyList()) }
    var drive by remember { mutableStateOf<UsbBlock?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var view by remember { mutableStateOf<DiskView?>(null) }
    var sel by remember { mutableIntStateOf(0) }
    var running by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var phase by remember { mutableStateOf("") }
    var frac by remember { mutableFloatStateOf(-1f) }
    var result by remember { mutableStateOf("") }
    var lost by remember { mutableStateOf<List<Parts.LostPart>>(emptyList()) }
    var deleted by remember { mutableStateOf<List<Deleted>>(emptyList()) }
    var filter by remember { mutableStateOf("") }
    var ask by remember { mutableStateOf("") }
    val cancel = remember { AtomicBoolean(false) }
    // Fields of the dialogs.
    var fs by remember { mutableStateOf("exfat") }
    var label by remember { mutableStateOf("") }
    var mb by remember { mutableStateOf("") }
    var type by remember { mutableStateOf("") }
    var flag by remember { mutableStateOf(false) }
    var file by remember { mutableStateOf("") }
    var imagePick by remember { mutableIntStateOf(-1) }   // -1 is the whole drive
    var scheme by remember { mutableStateOf(Scheme.GPT) }
    var kinds by remember { mutableStateOf(Recover.KINDS.toSet()) }

    fun forget() { view = null; lost = emptyList(); deleted = emptyList(); result = ""; sel = 0 }
    LaunchedEffect(toUsb, refresh) { drive = null; forget(); drives = if (toUsb) usbBlocks() else emptyList() }

    fun path(): String? = if (toUsb) drive?.path else image.takeIf { it.isNotBlank() }?.let(::realPath)

    /** Runs [work] with the disk open and locked. [writes] first makes sure nothing else is using it. */
    fun task(name: String, writes: Boolean, work: suspend (RootDisk, String) -> String) {
        val usb = if (toUsb) drive ?: return else null
        val p = path() ?: return
        val key = if (usb != null) Locks.DRIVE else Locks.file(p)
        Locks.take("the partition tool", key)?.let { result = it; return }
        running = true; title = name; phase = name; frac = -1f; result = ""; cancel.set(false); Live.clear()
        val job = Background.scope.launch {
            try {
                Background.working(ctx) {
                    withContext(Dispatchers.IO) {
                        var message: String
                        try {
                            val busy = if (writes) releaseTarget(p, usb) else if (usb != null) releaseCheck(usb) else null
                            if (busy != null) throw IOException(busy)
                            RootDisk(p).use { d ->
                                message = work(d, p)
                                view = readView(d)
                            }
                        } catch (e: Exception) {
                            // Show what is on the disk now, even after a half-finished job.
                            try { RootDisk(p).use { view = readView(it) } } catch (x: Exception) { view = null }
                            message = if (cancel.get()) "Cancelled" else "Failed: " + (e.message ?: e.javaClass.simpleName)
                        } finally {
                            // Only now may Android look at the new table: earlier it could mount a partition being formatted.
                            if (writes && usb != null) Root.run("sync; blockdev --rereadpt ${q(p)} 2>/dev/null")
                        }
                        result = message
                        if (message.startsWith("Failed")) Outcome.message = message
                    }
                }
            } finally { running = false }
        }
        job.invokeOnCompletion { Locks.free(key) }
    }

    /** Mounts one volume of the image or USB drive, so its files show under Browse. */
    fun mount(r: DiskRegion, number: Int) {
        val usb = if (toUsb) drive ?: return else null
        val p = path() ?: return
        Locks.blocked(if (usb != null) Locks.DRIVE else Locks.file(p))?.let { result = it; return }
        running = true; title = "Mounting…"; phase = "Mounting…"; frac = -1f; result = ""
        Background.scope.launch {
            try {
                Background.working(ctx) {
                    val already = listMounts().any {
                        it.file == p && Root.run("cat /sys/block/${it.dev.substringAfterLast('/')}/loop/offset").second.trim() == (r.start * 512).toString()
                    }
                    val busy = if (usb != null) releaseTarget(p, usb, forMount = true) else null
                    result = when {
                        already -> "This partition is already mounted"
                        busy != null -> "Failed: $busy"
                        else -> {
                            val (ok, message) = mountImage(p, r.start * 512, "_p$number", !Prefs.writable, "auto", true, r.count * 512)
                            if (!ok) "Failed: $message"
                            else message + (if (Prefs.writable) "" else "\nRead-only. To copy files onto it, unmount, turn on Mount read-write in Settings and mount again.") +
                                (if (usb != null) "\nUnmount it in the Mounted tab before unplugging the drive." else "")
                        }
                    }
                }
            } finally { running = false }
        }
    }

    /** Saves the old table, applies [change], writes it. */
    fun edit(name: String, done: String, change: (PDisk, PTable) -> PTable) = task(name, true) { d, _ ->
        val old = Parts.load(d)
        val new = change(d, old)
        val backup = saveTable(d, drive?.name?.takeIf { toUsb } ?: "image")
        Parts.write(d, new)
        "$done\nPrevious table saved to $backup"
    }

    Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Badge(Ic.Disc, Hue.Blue); Spacer(Modifier.width(14.dp))
                Text("Partitions and recovery", style = MaterialTheme.typography.titleMedium)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PopChip(!toUsb, { if (!running) { toUsb = false; forget() } }, { Text("Image") })
                PopChip(toUsb, { if (!running) { toUsb = true; forget() } }, { Text("USB drive (OTG)") })
            }
            if (toUsb) {
                if (drives.isEmpty()) Text("No USB drive found.")
                drives.forEach { u ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !running) { drive = u; forget() }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(drive == u, { drive = u; forget() }, enabled = !running)
                        Text(u.title)
                    }
                }
                OutlinedButton({ refresh++ }, enabled = !running) { Text("Refresh") }
            } else PathField(image, "Raw disk image", true) { image = it; forget() }
            val ready = !running && if (toUsb) drive != null else image.isNotBlank()
            Button({ task("Reading the disk…", false) { _, _ -> "" } }, Modifier.fillMaxWidth(), enabled = ready) { Text("Open (changes nothing)") }
        }
    }

    val v = view
    if (v != null) Surface(color = cs.surfaceContainerLow, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val t = v.table
            val i = sel.coerceIn(0, v.regions.lastIndex.coerceAtLeast(0))
            val r = v.regions.getOrNull(i)
            val editable = !running && t.readOnly == null
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Pill(human(t.sectors * 512))
                Pill(when (t.scheme) { Scheme.GPT -> "GPT"; Scheme.MBR -> "MBR"; Scheme.APM -> "Apple map"; Scheme.NONE -> "No partition table" })
            }
            (t.warnings + listOfNotNull(t.readOnly)).distinct().forEach { Text(it, color = cs.error, style = MaterialTheme.typography.bodySmall) }
            if (t.damaged && t.readOnly == null) Button({ edit("Repairing the table…", "Both GPT copies rewritten") { _, old -> old } }, enabled = !running) { Text("Repair GPT") }

            Text("Volumes", style = MaterialTheme.typography.titleSmall)
            VolumeBar(v.regions.map { Part(it.label, it.start * 512, it.count * 512, it.fs) }, i) { sel = it; deleted = emptyList() }

            if (r != null) {
                val e = r.entry
                Text(when { r.free -> "Unused space"; e == null -> "Whole disk"; else -> r.label }, style = MaterialTheme.typography.titleLarge)
                Column {
                    DetailRow("Size", human(r.count * 512))
                    if (!r.free) DetailRow("File system", if (r.blank) "Not formatted" else if (r.fs == "unknown") "Not recognised" else r.fs.uppercase())
                    if (e != null) DetailRow("Type", Parts.typeName(t.scheme, e.type) + (if (e.logical) " (logical)" else "") + (if (e.active) " · active" else ""))
                    DetailRow("Starts at", "sector ${r.start}")
                }
                if (e != null && r.blank) Text(
                    "The type says ${Parts.typeName(t.scheme, e.type)}, but there is nothing inside yet. Tap Format to put a file system on it.",
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (r.free) FilledTonalButton({
                        mb = (r.count / 2048).toString(); fs = "exfat"; label = ""; ask = "new"
                    }, enabled = editable) { Text("New partition…") }
                    else {
                        FilledTonalButton({ fs = "exfat"; label = ""; ask = "format" }, enabled = !running && e?.locked != true || e?.logical == true && !running) {
                            Text("Format…", color = cs.error)
                        }
                        if (e != null) {
                            val fixed = e.locked || e.logical || Parts.isExtended(e.type)
                            OutlinedButton({ ask = "resize" }, enabled = editable && !fixed) { Text("Resize…") }
                            OutlinedButton({ ask = "split" }, enabled = editable && !fixed && r.count >= 4096) { Text("Split…") }
                            OutlinedButton({ type = e.type; label = e.name; flag = e.active; ask = "change" }, enabled = editable && !e.locked) { Text("Name / type…") }
                            OutlinedButton({ ask = "delete" }, enabled = editable && !e.locked) { Text("Delete", color = cs.error) }
                        }
                        if (r.fs in setOf("apfs", "hfsplus", "hfs", "ntfs", "exfat", "fat32", "fat16", "ext2", "ext3", "ext4"))
                            FilledTonalButton({ mount(r, i + 1) }, enabled = !running) { Text("Mount") }
                        if (r.fs == "apfs") OutlinedButton({
                            task("Reading APFS…", false) { d, _ -> Apfs.report(d, r.start, r.count) }
                        }, enabled = !running) { Text("Inspect APFS") }
                        val lib = ctx.applicationInfo.nativeLibraryDir
                        var armed by remember(r.start, r.fs, toUsb) { mutableStateOf("") }
                        if (FsTools.canCheck(r.fs)) OutlinedButton({
                            armed = ""; task("Checking…", true) { _, p -> FsTools.check(p, r.start, r.count, r.fs, lib) }
                        }, enabled = !running) { Text("Check") }
                        if (FsTools.canRepair(r.fs)) OutlinedButton({
                            if (armed != "repair") armed = "repair"
                            else { armed = ""; task("Repairing…", true) { _, p -> FsTools.repair(p, r.start, r.count, r.fs, lib) } }
                        }, enabled = !running) { Text(if (armed == "repair") "Backed up? Tap to repair" else "Repair", color = cs.error) }
                        if (FsTools.canGrow(r.fs)) OutlinedButton({
                            if (armed != "grow") armed = "grow"
                            else { armed = ""; task("Growing…", true) { _, p -> FsTools.grow(p, r.start, r.count, r.fs, lib) } }
                        }, enabled = !running) { Text(if (armed == "grow") "Backed up? Tap to grow" else "Grow to fill") }
                        OutlinedButton({ ask = "bootfix" }, enabled = !running) { Text("Repair boot sector") }
                        OutlinedButton({ ask = "imageout" }, enabled = !running) { Text("Image this partition") }
                        OutlinedButton({ file = ""; ask = "imagein" }, enabled = !running && (e?.locked != true || e.logical)) { Text("Restore from .img…", color = cs.error) }
                        if (r.fs in setOf("fat32", "fat16", "exfat", "ntfs")) OutlinedButton({
                            task("Looking for deleted files…", false) { d, _ ->
                                val list = Recover.deleted(d, r.start, { cancel.get() }) { a, b -> frac = a.toFloat() / b.coerceAtLeast(1) }
                                deleted = list; filter = ""
                                if (list.isEmpty()) "No recoverable deleted files were found" else "${list.size} deleted files found"
                            }
                        }, enabled = !running) { Text("Undelete files") }
                    }
                }
            }

            HorizontalDivider(color = cs.outlineVariant)
            Text("Recovery", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(false to "Find lost partitions", true to "Deep search").forEach { (deep, name) ->
                    OutlinedButton({
                        task(if (deep) "Searching every sector…" else "Searching for partitions…", false) { d, _ ->
                            val found = Parts.scan(d, deep, { cancel.get() }) { a, b -> frac = a.toFloat() / b.coerceAtLeast(1) }
                            lost = found
                            if (cancel.get()) "Stopped. ${found.size} volumes found so far" else "${found.size} volumes found"
                        }
                    }, enabled = !running) { Text(name) }
                }
                OutlinedButton({ ask = "carve" }, enabled = !running && r != null) { Text("Recover by file type…") }
                OutlinedButton({ imagePick = -1; ask = "imageall" }, enabled = !running) { Text("Create image…") }
            }
            if (lost.isNotEmpty()) lost.forEach { l ->
                val listed = t.entries.any { it.start == l.start }
                val whole = t.scheme == Scheme.NONE && l.start == 0L
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${l.fs.uppercase()} · ${human(l.sectors * 512)} ${l.label}")
                        Text("sector ${l.start}" + (if (l.bootDamaged) " · boot sector damaged" else "") + (if (listed) " · in the table" else ""),
                            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                    if (!listed && !whole) TextButton({
                        edit("Restoring the partition…", "Partition added back" + if (l.bootDamaged) ". Select it and tap Repair boot sector." else "") { d, old ->
                            // With the table gone entirely, a new GPT is started. Nothing else on the disk is erased.
                            val base = if (old.scheme == Scheme.NONE) Parts.newTable(d, Scheme.GPT) else old
                            val count = minOf(l.sectors, base.sectors - l.start)
                            Parts.add(base, l.start, count, Parts.typeFor(base.scheme, l.fs), l.label)
                        }
                    }, enabled = !running && t.readOnly == null) { Text("Add to table") }
                }
            }

            if (deleted.isNotEmpty()) {
                OutlinedTextField(filter, { filter = it }, label = { Text("Filter by name or folder") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                val shown = deleted.filter { it.path.contains(filter, ignoreCase = true) }
                shown.take(60).forEach {
                    Text("${it.path} · ${human(it.size)}" + if (it.overwritten) " · probably overwritten" else "", style = MaterialTheme.typography.bodySmall)
                }
                if (shown.size > 60) Text("… and ${shown.size - 60} more", style = MaterialTheme.typography.bodySmall)
                Button({
                    task("Recovering files…", false) { d, _ ->
                        val dest = File(outDir("Recovered"), "undelete-${stamp()}")
                        if (dest.parentFile!!.usableSpace < shown.sumOf { it.size }) throw IOException("Not enough space on the phone. Filter to fewer files.")
                        val (ok, failed) = Recover.restore(d, shown, dest, { cancel.get() }) { a, b -> frac = a.toFloat() / b.coerceAtLeast(1) }
                        "Recovered $ok files to ${dest.path}" + if (failed > 0) " ($failed failed)" else ""
                    }
                }, Modifier.fillMaxWidth(), enabled = !running && shown.isNotEmpty()) { Text("Recover ${shown.size} files to the phone") }
            }

            HorizontalDivider(color = cs.outlineVariant)
            Text("Partition table", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ task("Saving the table…", false) { d, _ -> "Saved to " + saveTable(d, "manual") } }, enabled = !running) { Text("Back up table") }
                OutlinedButton({ file = ""; ask = "restore" }, enabled = !running) { Text("Restore table…") }
                OutlinedButton({ scheme = Scheme.GPT; ask = "table" }, enabled = !running) { Text("New table…", color = cs.error) }
            }
        }
    }

    if (running) OperationScreen(title, listOf("Working"), 0, phase, frac, onCancel = { cancel.set(true) }) { if (running) Now(phase, frac) else null }
    if (result.isNotEmpty()) Text(result, style = MaterialTheme.typography.bodyMedium, color = if (result.startsWith("Failed")) cs.error else cs.onSurface,
        modifier = Modifier.padding(horizontal = 8.dp))

    val now = view ?: return
    val r = now.regions.getOrNull(sel.coerceIn(0, now.regions.lastIndex.coerceAtLeast(0)))
    val where = if (toUsb) drive?.title ?: return else disp(image)
    if (ask.isEmpty()) return

    val target = r?.entry
    if ((ask == "resize" || ask == "split") && r != null && target != null) {
        val split = ask == "split"
        val lib = ctx.applicationInfo.nativeLibraryDir
        val hfs = r.fs == "hfsplus" || r.fs == "hfs"
        val resizable = r.fs.startsWith("ext") || r.fs == "ntfs" && File(lib, "libntfsresize.so").exists() ||
            (hfs || r.fs == "fat16" || r.fs == "fat32") && File(lib, "libfsresize.so").exists()
        val canGrowInside = resizable && !hfs // libparted can only make HFS+ smaller
        // Smallest size that loses nothing: the tools decide for ext and NTFS, others can't go below their own size.
        val min = when {
            r.blank || resizable -> 2048L
            r.fsSectors > 0 -> (r.fsSectors + 2047) / 2048 * 2048
            else -> r.count
        }
        ResizeDialog(split, r.label, r.fs, r.count, min, Parts.room(now.table, target), canGrowInside, FORMATS, { ask = "" }) { c ->
            ask = ""
            task(if (split) "Splitting the partition…" else "Resizing the partition…", true) { d, p ->
                val old = Parts.load(d)
                val entry = old.entries.first { it.start == r.start && !it.logical }
                var table = Parts.resize(old, entry, c.first)
                val secondStart = r.start + c.first
                val secondSize = r.count - c.first
                // Worked out before anything is touched, so a full table stops it here.
                if (split) table = Parts.add(
                    table, secondStart, secondSize,
                    Parts.typeFor(old.scheme, c.secondFs.ifEmpty { "exfat" }), c.secondName
                )
                val backup = saveTable(d, if (split) "before-split" else "before-resize")
                val smaller = c.first < r.count
                // The file system shrinks before the partition does, and grows after it.
                if (smaller && resizable && !c.erase) FsTools.resize(p, r.start, r.count, r.fs, lib, c.first)
                Parts.write(d, table)
                var note = ""
                if (!smaller && canGrowInside) FsTools.resize(p, r.start, c.first, r.fs, lib, null)
                else if (!smaller && !r.blank) note = " The file system inside kept its old size."
                if (split) {
                    if (c.erase) {
                        val kind = if (r.fs in FORMATS.map { it.first }) r.fs else "exfat"
                        formatRange(p, r.start, c.first, kind, r.label)
                    }
                    if (c.secondFs.isNotEmpty()) formatRange(p, secondStart, secondSize, c.secondFs, c.secondName)
                }
                (if (split) "Partition split." else "Partition resized.") + note + "\nPrevious table saved to $backup"
            }
        }
        return
    }

    val heading = when (ask) {
        "new" -> "New partition"
        "format" -> "Format?"
        "change" -> "Name and type"
        "delete" -> "Delete partition?"
        "bootfix" -> "Repair boot sector?"
        "imageout", "imageall" -> "Create an image"
        "imagein" -> "Restore from an image?"
        "carve" -> "Recover by file type"
        "restore" -> "Restore a table backup?"
        else -> "New partition table?"
    }
    AlertDialog(
        onDismissRequest = { ask = "" },
        title = { Text(heading) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(where, style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                when (ask) {
                    "new", "format" -> {
                        if (ask == "format") Text("Everything on it will be erased.", color = cs.error)
                        if (ask == "new") OutlinedTextField(mb, { mb = it.filter(Char::isDigit).take(9) }, label = { Text("Size (MB)") }, singleLine = true)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (ask == "new") PopChip(fs == "", { fs = "" }, { Text("Don't format") })
                            FORMATS.forEach { (k, n) -> PopChip(fs == k, { fs = k }, { Text(n) }) }
                        }
                        OutlinedTextField(label, { label = it.take(36) }, singleLine = true, label = { Text("Name / label") })
                    }
                    "change" -> {
                        if (now.table.scheme != Scheme.MBR) OutlinedTextField(label, { label = it.take(31) }, singleLine = true, label = { Text("Name") })
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Parts.types(now.table.scheme).forEach { (k, n) -> PopChip(type == k, { type = k }, { Text(n) }) }
                        }
                        if (now.table.scheme == Scheme.MBR) Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(flag, { flag = it }); Text("Active (bootable)")
                        }
                    }
                    "delete" -> Text("Only the table entry is removed. The data stays until something writes over it, so Find lost partitions can bring it back.")
                    "bootfix" -> Text("Copies the backup boot sector (FAT32, exFAT, NTFS) or alternate header (HFS+) over the main one. On ext2/3/4 it runs e2fsck with a backup superblock.")
                    "imageout", "imageall" -> {
                        if (ask == "imageall") {
                            val choices = listOf(-1 to "Whole drive · ${human(now.table.sectors * 512)}") +
                                now.regions.mapIndexedNotNull { n, g ->
                                    if (g.free || g.entry == null) null else n to "${g.label} · ${human(g.count * 512)}"
                                }
                            choices.forEach { (n, text) ->
                                Row(Modifier.fillMaxWidth().clickable { imagePick = n }, verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(imagePick == n, { imagePick = n }); Text(text)
                                }
                            }
                        }
                        Text("The copy is saved in IMGMounter/Images on the phone and needs as much free space as the source. Unreadable sectors are filled with zeros. Unmount the volume first for a consistent copy.")
                    }
                    "imagein" -> {
                        Text("The image overwrites this volume.", color = cs.error)
                        PathField(file, "Image file", true) { file = it }
                    }
                    "carve" -> {
                        Text("Reads the selected block sector by sector and saves whole files to IMGMounter/Recovered on the phone. Works after formatting, but names are lost and fragmented files come out broken.")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Recover.KINDS.forEach { k -> PopChip(k in kinds, { kinds = if (k in kinds) kinds - k else kinds + k }, { Text(k) }) }
                        }
                    }
                    "restore" -> {
                        Text("The current partition table is replaced by the saved one.", color = cs.error)
                        PathField(file, "Backup file (.ptbak)", true, setOf("ptbak")) { file = it }
                    }
                    else -> {
                        Text("All partitions disappear from the table. Their data is not wiped, but treat it as lost.", color = cs.error)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            PopChip(scheme == Scheme.GPT, { scheme = Scheme.GPT }, { Text("GPT (PC and Mac)") })
                            PopChip(scheme == Scheme.MBR, { scheme = Scheme.MBR }, { Text("MBR") })
                            PopChip(scheme == Scheme.APM, { scheme = Scheme.APM }, { Text("Apple map (old Macs)") })
                        }
                    }
                }
            }
        },
        confirmButton = {
            val valid = when (ask) {
                "imagein", "restore" -> file.isNotBlank()
                "new" -> (mb.toLongOrNull() ?: 0) > 0
                "carve" -> kinds.isNotEmpty()
                else -> true
            }
            TextButton({
                val action = ask
                ask = ""
                val e = r?.entry
                val kind = fs
                val name = label.trim()
                when (action) {
                    "new" -> if (r != null) {
                        val count = minOf(r.count, (mb.toLongOrNull() ?: 0L) * 2048)
                        task("Creating the partition…", true) { d, p ->
                            val old = Parts.load(d)
                            val typed = Parts.typeFor(old.scheme, kind.ifEmpty { "exfat" })
                            val new = Parts.add(old, r.start, count, typed, name)
                            saveTable(d, "before-new")
                            Parts.write(d, new)
                            if (kind.isEmpty()) "Partition created" else "Partition created. " + formatRange(p, r.start, count, kind, name)
                        }
                    }
                    "format" -> if (r != null) task("Formatting…", true) { d, p ->
                        val done = formatRange(p, r.start, r.count, kind, name)
                        // Make the table's type match, so other systems recognise the new file system.
                        val old = Parts.load(d)
                        old.entries.firstOrNull { it.start == r.start && !it.logical && !it.locked }?.let {
                            if (old.readOnly == null) Parts.write(d, Parts.change(old, it, Parts.typeFor(old.scheme, kind), name.ifEmpty { it.name }))
                        }
                        done
                    }
                    "change" -> if (e != null) edit("Saving…", "Saved") { _, old ->
                        Parts.change(old, old.entries.first { it.start == e.start }, type, name, flag)
                    }
                    "delete" -> if (e != null) edit("Deleting…", "Partition deleted") { _, old ->
                        Parts.remove(old, old.entries.first { it.start == e.start })
                    }
                    "bootfix" -> if (r != null) task("Repairing the boot sector…", true) { d, p ->
                        if (r.fs.startsWith("ext") || r.fs == "unknown" && e?.type in setOf(Parts.LINUX, "0x83", "Linux")) repairExt(p, r.start, r.count)
                        else Parts.repairBoot(d, r.start, r.count)
                    }
                    "imageout", "imageall" -> {
                        val part = if (action == "imageout") r else now.regions.getOrNull(imagePick)
                        val start = part?.start ?: 0L
                        val whole = part == null
                        task("Copying to an image…", false) { d, p ->
                            val count = part?.count ?: (d.size / 512)
                            val dir = outDir("Images")
                            if (dir.usableSpace < count * 512 + (64L shl 20)) throw IOException("Not enough space on the phone: ${human(count * 512)} needed")
                            val out = File(dir, (if (whole) "disk" else "part-" + (part?.fs ?: "raw")) + "-${stamp()}.img")
                            val target = realPath(out.path)
                            try {
                                val bad = copySectors(p, start, target, 0, count, true, cancel) { frac = it }
                                "Saved ${out.path}" + if (bad > 0) "\nSome areas could not be read and are zeros in the image." else ""
                            } catch (x: Exception) { out.delete(); throw x }
                        }
                    }
                    "imagein" -> if (r != null) {
                        val source = realPath(file)
                        task("Writing the image…", true) { _, p ->
                            if (source == p) throw IOException("The image can't be written onto itself")
                            val bytes = Root.run("stat -L -c %s ${q(source)}").second.trim().toLongOrNull() ?: throw IOException("Could not read that image")
                            val count = (bytes + 511) / 512
                            if (count == 0L || count > r.count) throw IOException("The image (${human(bytes)}) doesn't fit in ${human(r.count * 512)}")
                            copySectors(source, 0, p, r.start, count, false, cancel) { frac = it }
                            Root.run("sync")
                            "Image written"
                        }
                    }
                    "carve" -> if (r != null) {
                        val picked = kinds
                        task("Recovering by file type…", false) { d, _ ->
                            val dest = File(outDir("Recovered"), "types-${stamp()}").apply { mkdirs() }
                            val n = Recover.carve(d, r.start, r.count, picked, dest, { cancel.get() }) { a, b, found ->
                                frac = a.toFloat() / b.coerceAtLeast(1); phase = "$found files found"
                            }
                            "Recovered $n files to ${dest.path}"
                        }
                    }
                    "restore" -> {
                        val source = File(file)
                        task("Restoring the table…", true) { d, _ ->
                            if (source.length() !in 1..(1L shl 20)) throw IOException("That is not a partition table backup")
                            val data = source.readBytes()
                            saveTable(d, "before-restore")
                            Parts.restore(d, data)
                            "Partition table restored"
                        }
                    }
                    "table" -> {
                        val kindOfTable = scheme
                        task("Writing a new table…", true) { d, _ ->
                            val backup = saveTable(d, "before-new-table")
                            Parts.write(d, Parts.newTable(d, kindOfTable), fresh = true)
                            "New table written\nPrevious table saved to $backup"
                        }
                        lost = emptyList(); deleted = emptyList()
                    }
                }
            }, enabled = valid) { Text(if (ask in setOf("format", "delete", "imagein", "table", "restore")) "Yes, continue" else "OK", color = if (ask in setOf("format", "delete", "imagein", "table", "restore")) cs.error else cs.primary) }
        },
        dismissButton = { TextButton({ ask = "" }) { Text("Cancel") } }
    )
}

/** Reading only: refuses when the drive in that slot is no longer the one that was picked. */
private suspend fun releaseCheck(usb: UsbBlock): String? =
    if (usbBlocks().any { it.name == usb.name && it.sectors == usb.sectors }) null else "The USB drive is gone. Tap Refresh"

/** e2fsck can rebuild the main superblock from one of the copies spread through the volume. */
private suspend fun repairExt(path: String, start: Long, count: Long): String {
    val script = """
        command -v e2fsck >/dev/null 2>&1 || { echo NOTOOL; exit; }
        D=@(losetup -f); losetup -o {{O}} -S {{L}} @D {{P}} || { echo NOLOOP; exit; }
        R=9
        for s in "32768 4096" "98304 4096" "8193 1024" "163840 4096"; do
          set -- @s
          e2fsck -y -b @1 -B @2 @D >/dev/null 2>&1; R=@?
          [ @R -le 2 ] && break
        done
        sync; losetup -d @D; echo "RC @R"
    """.trimIndent().replace("@", "$").replace("{{O}}", (start * 512).toString())
        .replace("{{L}}", (count * 512).toString()).replace("{{P}}", q(path))
    val out = Root.run(ns(script)).second
    if ("NOTOOL" in out) throw IOException("This phone has no e2fsck")
    val code = out.lines().lastOrNull { it.startsWith("RC ") }?.substring(3)?.toIntOrNull()
    if (code == null || code > 2) throw IOException("e2fsck could not repair it from a backup superblock")
    return "ext file system repaired from a backup superblock"
}
