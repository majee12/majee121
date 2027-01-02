package com.example.imgmounter

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A partition, or the whole disk, that can be scanned. Sectors. */
private class Target(val name: String, val start: Long, val count: Long, val fs: String)

private val TYPES = linkedMapOf(
    "Pictures" to "jpg jpeg png gif webp heic avif bmp tif tiff raw cr2 nef dng psd svg",
    "Video" to "mp4 mov avi mkv m4v 3gp wmv flv webm mpg mpeg",
    "Audio" to "mp3 m4a wav flac aac ogg wma opus",
    "Documents" to "pdf doc docx xls xlsx ppt pptx txt rtf odt ods odp csv html xml json md pages numbers key",
    "Archives" to "zip 7z rar gz tar apk iso dmg img"
).mapValues { it.value.split(' ').toSet() }

private fun ext(f: Deleted) = f.path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
private fun typeOf(f: Deleted) = TYPES.entries.firstOrNull { ext(f) in it.value }?.key ?: "Other"
private fun byContent(f: Deleted) = f.path.contains("Found by content/")
/** How likely the file comes back whole. */
private fun chance(f: Deleted) = when { f.overwritten -> "Poor"; byContent(f) -> "Fair"; else -> "Good" }

private const val HOME = "/storage/emulated/0/IMGMounter"
private fun stamp() = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
private fun folder(name: String) = File("$HOME/$name").apply {
    if (!isDirectory && !mkdirs()) throw IOException("Could not create $path. Allow All files access for the app.")
}

/** The first [max] bytes of a found file. */
private fun headOf(d: PDisk, f: Deleted, max: Int): ByteArray {
    f.inline?.let { return it.copyOf(minOf(it.size, max)) }
    val out = java.io.ByteArrayOutputStream()
    var left = minOf(f.size, max.toLong())
    for ((off, len) in f.extents) {
        if (left <= 0) break
        val n = minOf(left, len).toInt()
        if (off < 0) out.write(ByteArray(n)) else {
            val skip = (off % 512).toInt()
            val b = d.read(off - skip, (skip + n + 511) / 512 * 512)
            out.write(b, skip, minOf(n, (b.size - skip).coerceAtLeast(0)))
        }
        left -= n
    }
    return out.toByteArray()
}

private fun saveSession(source: String, size: Long, files: List<Deleted>): File {
    val list = JSONArray()
    for (f in files) list.put(
        JSONObject().put("p", f.path).put("s", f.size).put("o", f.overwritten)
            .put("e", JSONArray().apply { f.extents.forEach { put(it.first); put(it.second) } })
            .put("i", f.inline?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) } ?: JSONObject.NULL)
    )
    val out = File(folder("Sessions"), "scan-${stamp()}.json")
    out.writeText(JSONObject().put("source", source).put("size", size).put("files", list).toString())
    return out
}

private fun loadSession(file: File, size: Long): List<Deleted> {
    val j = JSONObject(file.readText())
    if (j.getLong("size") != size) throw IOException("That scan was made on a disk of a different size")
    val list = j.getJSONArray("files")
    return (0 until list.length()).map { i ->
        val f = list.getJSONObject(i)
        val e = f.getJSONArray("e")
        Deleted(
            f.getString("p"), f.getLong("s"), (0 until e.length() step 2).map { e.getLong(it) to e.getLong(it + 1) },
            if (f.isNull("i")) null else android.util.Base64.decode(f.getString("i"), android.util.Base64.NO_WRAP), f.getBoolean("o")
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DataRecoveryCard() {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    var toUsb by remember { mutableStateOf(false) }
    var image by remember { mutableStateOf("") }
    var drives by remember { mutableStateOf<List<UsbBlock>>(emptyList()) }
    var drive by remember { mutableStateOf<UsbBlock?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var targets by remember { mutableStateOf<List<Target>>(emptyList()) }
    var target by remember { mutableIntStateOf(0) }
    var mode by remember { mutableStateOf("all") }
    var found by remember { mutableStateOf<List<Deleted>>(emptyList()) }
    var picked by remember { mutableStateOf<Set<Deleted>>(emptySet()) }
    var running by remember { mutableStateOf(false) }
    var paused by remember { mutableStateOf(false) }
    var phase by remember { mutableStateOf("") }
    var frac by remember { mutableFloatStateOf(-1f) }
    var status by remember { mutableStateOf("") }
    var type by remember { mutableStateOf("All") }
    var search by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf("Name") }
    var hidePoor by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<Deleted?>(null) }
    var session by remember { mutableStateOf("") }
    val stop = remember { AtomicBoolean(false) }
    val hold = remember { AtomicBoolean(false) }

    val path = if (toUsb) drive?.path else image.takeIf { it.isNotBlank() }?.let { realPath(it) }
    LaunchedEffect(toUsb, refresh) { drive = null; drives = if (toUsb) usbBlocks() else emptyList() }
    LaunchedEffect(path) { targets = emptyList(); found = emptyList(); picked = emptySet(); status = ""; target = 0 }

    // Recovery only ever reads the source. Image files need no root.
    fun <T> onDisk(work: (PDisk) -> T): T =
        if (toUsb) RootDisk(drive?.path ?: throw IOException("No USB drive selected")).use(work)
        else FilePDisk(File(image)).use(work)

    /** Runs [work] as a job that can be paused and stopped. */
    fun task(name: String, work: (() -> Boolean) -> String) {
        val key = if (toUsb) Locks.DRIVE else Locks.file(image)
        Locks.take("data recovery", key)?.let { status = it; return }
        running = true; paused = false; stop.set(false); hold.set(false); phase = name; frac = -1f; status = ""
        val job = Background.scope.launch {
            try {
                Background.working(ctx) {
                    status = withContext(Dispatchers.IO) {
                        // Every long loop asks this often, so waiting here is what pauses it.
                        work { while (hold.get() && !stop.get()) Thread.sleep(200); stop.get() }
                    }
                }
            } catch (e: Exception) { status = if (stop.get()) "Stopped" else "Failed: " + (e.message ?: e.javaClass.simpleName) }
            finally { running = false }
        }
        job.invokeOnCompletion { Locks.free(key) }
    }

    fun open() = task("Reading the disk…") {
        onDisk { d ->
            val table = Parts.load(d)
            fun fsAt(start: Long) = Parts.probe(d.read(start * 512, 4096))?.fs ?: "unknown"
            val parts = table.entries.filter { !(table.scheme == Scheme.MBR && Parts.isExtended(it.type)) }.mapIndexed { i, e ->
                Target("Partition ${i + 1}", e.start, e.count, fsAt(e.start))
            }
            val whole = Target("Whole disk", 0, d.size / 512, if (parts.isEmpty()) fsAt(0) else "unknown")
            targets = listOf(whole) + parts
            ""
        }
    }

    fun scan() = task("Scanning…") { cancel ->
        val chosen = targets[target]
        val all = ArrayList<Deleted>()
        val starts = HashSet<Long>()
        var published = 0L
        fun publish(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (force || now - published > 700) { published = now; found = all.toList() }
        }
        found = emptyList(); picked = emptySet(); page = 0
        val notes = StringBuilder()
        onDisk { d ->
            if (mode == "lost") {
                // A format is looked for on each volume, or over the whole disk when it has no partitions left.
                val volumes = if (chosen.start == 0L && targets.size > 1 && target == 0) targets.drop(1) else listOf(chosen)
                for (v in volumes) {
                    if (cancel()) break
                    phase = "Looking for files from before: ${v.name}"
                    try {
                        for (f in Recover.lost(d, v.start, v.count, cancel) { a, b -> frac = a.toFloat() / b.coerceAtLeast(1) })
                            all += if (volumes.size > 1) Deleted("${v.name}/${f.path}", f.size, f.extents, f.inline, f.overwritten) else f
                    } catch (e: IOException) { if (!cancel()) notes.append("\n${v.name}: ${e.message}") }
                    publish(true)
                }
            }
            if (mode == "all" || mode == "quick") {
                // The file system's own records: names and folders survive.
                val volumes = if (chosen.start == 0L && targets.size > 1 && target == 0) targets.drop(1) else listOf(chosen)
                for (v in volumes) {
                    if (cancel()) break
                    phase = "Quick scan: ${v.name}"
                    try {
                        for (f in Recover.deleted(d, v.start, cancel) { a, b -> frac = a.toFloat() / b.coerceAtLeast(1) }) {
                            all += if (volumes.size > 1) Deleted("${v.name}/${f.path}", f.size, f.extents, f.inline, f.overwritten) else f
                            f.extents.firstOrNull()?.let { starts += it.first }
                        }
                    } catch (e: IOException) { if (!cancel()) notes.append("\n${v.name}: ${e.message}") }
                    publish(true)
                }
            }
            if ((mode == "all" || mode == "deep") && !cancel()) {
                frac = 0f
                Recover.find(d, chosen.start, chosen.count, cancel, { a, b ->
                    frac = a.toFloat() / b.coerceAtLeast(1); phase = "Deep scan: ${all.size} files found"; publish()
                }) { f -> if (f.extents.first().first !in starts) all += f }
            }
        }
        publish(true)
        (if (stop.get()) "Scan stopped. " else "") + "${all.size} files found" + notes
    }

    val shown = remember(found, type, search, sort, hidePoor) {
        val list = found.filter {
            (type == "All" || typeOf(it) == type) && it.path.contains(search, ignoreCase = true) && !(hidePoor && it.overwritten)
        }
        when (sort) { "Size" -> list.sortedByDescending { it.size }; "Type" -> list.sortedBy { ext(it) }; else -> list.sortedBy { it.path.lowercase() } }
    }
    val counts = remember(found) { found.groupBy { typeOf(it) } }

    Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Badge(Ic.Archive, Hue.Blue); Spacer(Modifier.width(14.dp)); Text("Data recovery", style = MaterialTheme.typography.titleMedium)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PopChip(!toUsb, { if (!running) toUsb = false }, { Text("Disk image") })
                PopChip(toUsb, { if (!running) toUsb = true }, { Text("USB drive (OTG)") })
            }
            if (toUsb) {
                if (drives.isEmpty()) Text("Connect a drive through OTG, then tap Refresh.")
                drives.forEach { u ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !running) { drive = u }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(drive == u, { drive = u }, enabled = !running); Text(u.title)
                    }
                }
                OutlinedButton({ refresh++ }, enabled = !running) { Text("Refresh") }
            } else PathField(image, "Raw disk image (.img)", true) { if (!running) image = it }
            Button({ open() }, Modifier.fillMaxWidth(), enabled = !running && path != null) { Text("Open disk") }

            if (targets.isNotEmpty()) {
                Text("What to scan", style = MaterialTheme.typography.titleSmall)
                targets.forEachIndexed { i, t ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !running) { target = i }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(target == i, { target = i }, enabled = !running)
                        Text("${t.name} · ${human(t.count * 512)}" + if (t.fs == "unknown") "" else " · ${t.fs.uppercase()}")
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("all" to "All methods", "quick" to "Quick scan", "deep" to "Deep scan", "lost" to "After a format").forEach { (k, n) -> PopChip(mode == k, { mode = k }, { Text(n) }) }
                }
                Text("Quick lists deleted files with their names (FAT, exFAT, NTFS, ext3/4, Mac HFS+). Deep finds files by their content " +
                    "on any disk, without names. After a format brings back names on NTFS, and on FAT or exFAT formatted the same way again.",
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                if (!running) Button({ scan() }, Modifier.fillMaxWidth()) { Text("Start scan") }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({
                        task("Backing up the disk…") { cancel ->
                            val t = targets[target]
                            val dir = folder("Recovered")
                            if (dir.usableSpace < t.count * 512 + (200L shl 20)) throw IOException("Free ${human(t.count * 512)} on the phone first")
                            val out = File(dir, "backup-${stamp()}.img")
                            try {
                                out.outputStream().use { o ->
                                    onDisk { d ->
                                        var at = t.start * 512
                                        val end = (t.start + t.count) * 512
                                        while (at < end) {
                                            if (cancel()) throw IOException("Stopped")
                                            val b = d.read(at, minOf(end - at, 4L shl 20).toInt())
                                            if (b.isEmpty()) throw IOException("The disk ended early")
                                            o.write(b); at += b.size
                                            frac = (at - t.start * 512).toFloat() / (t.count * 512)
                                        }
                                    }
                                }
                                "Backup saved to ${out.path}"
                            } catch (e: IOException) { out.delete(); throw e }
                        }
                    }, enabled = !running) { Text("Back up to image") }
                    OutlinedButton({
                        task("Rescue copy…") { cancel ->
                            val t = targets[target]
                            val begin = t.start * 512
                            val length = t.count * 512
                            val dir = folder("Recovered")
                            val old = Rescue.unfinished(dir, begin, length)
                            if (old == null && dir.usableSpace < length + (200L shl 20)) throw IOException("Free ${human(length)} on the phone first")
                            val source = (if (toUsb) path else image) ?: throw IOException("Nothing selected")
                            Rescue(source, begin, length, old ?: File(dir, "rescue-${stamp()}.img"), if (toUsb) listOf("su") else listOf("sh"),
                                if (toUsb) ::realPath else { p -> p }).run(cancel) { done, bad, pass ->
                                frac = done.toFloat() / length
                                phase = (if (pass == 1) "Rescue copy" else "Retrying bad places") + ": ${human(done)} copied" +
                                    if (bad > 0) ", ${human(bad)} unread" else ""
                            }
                        }
                    }, enabled = !running) { Text("Rescue failing drive") }
                    OutlinedButton({
                        task("Loading the scan…") {
                            found = loadSession(File(session), onDisk { it.size }); picked = emptySet(); page = 0
                            "${found.size} files loaded"
                        }
                    }, enabled = !running && session.isNotBlank()) { Text("Load saved scan") }
                }
                PathField(session, "Saved scan (.json)", true) { session = it }
            }

            if (running) {
                Text(if (paused) "Paused" else phase)
                if (frac >= 0f) LinearProgressIndicator({ frac.coerceIn(0f, 1f) }, Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton({ paused = !paused; hold.set(paused) }) { Text(if (paused) "Resume" else "Pause") }
                    OutlinedButton({ stop.set(true) }) { Text("Stop") }
                }
            }
            if (status.isNotEmpty()) Text(status, color = if (status.startsWith("Failed")) cs.error else cs.onSurface)

            if (found.isNotEmpty()) {
                HorizontalDivider()
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PopChip(type == "All", { type = "All"; page = 0 }, { Text("All ${found.size}") })
                    (TYPES.keys + "Other").forEach { k ->
                        counts[k]?.let { list -> PopChip(type == k, { type = k; page = 0 }, { Text("$k ${list.size} · ${human(list.sumOf { it.size })}") }) }
                    }
                }
                OutlinedTextField(search, { search = it; page = 0 }, singleLine = true, label = { Text("Search by name or folder") }, modifier = Modifier.fillMaxWidth())
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("Name", "Size", "Type").forEach { s -> PopChip(sort == s, { sort = s; page = 0 }, { Text("By ${s.lowercase()}") }) }
                    PopChip(hidePoor, { hidePoor = !hidePoor; page = 0 }, { Text("Hide poor") })
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ picked = picked + shown }) { Text("Select all ${shown.size}") }
                    TextButton({ picked = emptySet() }, enabled = picked.isNotEmpty()) { Text("Clear") }
                }
                val pages = ((shown.size + 39) / 40).coerceAtLeast(1)
                val at = page.coerceIn(0, pages - 1)
                shown.drop(at * 40).take(40).forEach { f ->
                    Row(Modifier.fillMaxWidth().clickable { preview = f }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(f in picked, { on -> picked = if (on) picked + f else picked - f })
                        Column(Modifier.weight(1f)) {
                            Text(f.path.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${human(f.size)} · ${chance(f)} · ${f.path.substringBeforeLast('/', "")}",
                                style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ page = at - 1 }, enabled = at > 0) { Text("Previous") }
                    Text("Page ${at + 1} of $pages", Modifier.weight(1f))
                    TextButton({ page = at + 1 }, enabled = at < pages - 1) { Text("Next") }
                }
                Button({
                    val files = found.filter { it in picked }
                    task("Recovering…") { cancel ->
                        val dest = File(folder("Recovered"), "scan-${stamp()}").apply { mkdirs() }
                        val need = files.sumOf { it.size }
                        if (dest.usableSpace < need + (100L shl 20)) throw IOException("Free ${human(need)} on the phone first")
                        val (ok, failed) = onDisk { d -> Recover.restore(d, files, dest, cancel) { a, b -> frac = a.toFloat() / b.coerceAtLeast(1) } }
                        "$ok files recovered to ${dest.path}" + if (failed > 0) ", $failed failed" else ""
                    }
                }, Modifier.fillMaxWidth(), enabled = !running && picked.isNotEmpty()) {
                    Text("Recover ${picked.size} files · ${human(picked.sumOf { it.size })}")
                }
                OutlinedButton({
                    val files = found
                    task("Saving the scan…") { "Scan saved to ${saveSession(path.orEmpty(), onDisk { it.size }, files).path}" }
                }, enabled = !running) { Text("Save scan for later") }
            }
        }
    }

    preview?.let { f ->
        var bytes by remember(f) { mutableStateOf<ByteArray?>(null) }
        var why by remember(f) { mutableStateOf("") }
        LaunchedEffect(f) {
            try { bytes = withContext(Dispatchers.IO) { onDisk { headOf(it, f, if (typeOf(f) == "Pictures") 24 shl 20 else 4096) } } }
            catch (e: Exception) { why = "Can't read it: ${e.message}" }
        }
        val picture = remember(bytes) {
            bytes?.takeIf { typeOf(f) == "Pictures" }?.let { b ->
                val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(b, 0, b.size, size)
                val small = BitmapFactory.Options().apply { inSampleSize = (maxOf(size.outWidth, size.outHeight) / 900).coerceAtLeast(1) }
                BitmapFactory.decodeByteArray(b, 0, b.size, small)?.asImageBitmap()
            }
        }
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text(f.path.substringAfterLast('/'), maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${human(f.size)} · ${typeOf(f)} · chance: ${chance(f)}")
                    val b = bytes
                    when {
                        why.isNotEmpty() -> Text(why, color = cs.error)
                        b == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        picture != null -> Image(picture, null, Modifier.fillMaxWidth())
                        ext(f) in setOf("txt", "csv", "xml", "json", "html", "md", "rtf") ->
                            Text(String(b, Charsets.UTF_8).take(1500), style = MaterialTheme.typography.bodySmall)
                        else -> Text(
                            b.take(128).chunked(8).joinToString("\n") { row -> row.joinToString(" ") { "%02X".format(it) } },
                            fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = { TextButton({ picked = picked + f; preview = null }) { Text("Select") } },
            dismissButton = { TextButton({ preview = null }) { Text("Close") } }
        )
    }
}
