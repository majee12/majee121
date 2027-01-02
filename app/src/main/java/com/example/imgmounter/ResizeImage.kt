package com.example.imgmounter

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MIB = 1048576L

/** Only raw images: an ISO or a compressed DMG has its own layout that a new length would break. */
fun canResizeImage(path: String) = path.substringAfterLast('.', "").lowercase() in setOf("img", "raw")

/** [d] seen as if it were already [size] bytes long, to write a table for the shorter disk before cutting it. */
private class Shorter(private val d: PDisk, override val size: Long) : PDisk {
    override fun read(off: Long, len: Int) = d.read(off, len)
    override fun write(off: Long, data: ByteArray) {
        if (off + data.size > size) throw IOException("Write outside the disk")
        d.write(off, data)
    }
}

/** What is inside an image, and so how far it can be resized. */
private class ImageShape(val size: Long, val table: PTable, val fs: Parts.Fs?, val lastFs: String, lib: String) {
    val partitioned = table.scheme != Scheme.NONE
    private val ntfsTool = File(lib, "libntfsresize.so").exists()
    private fun follows(name: String) = name.startsWith("ext") || name == "ntfs" && ntfsTool

    /** The whole image is one file system that can be resized with it. */
    val fsFollows = !partitioned && fs != null && follows(fs.fs)
    /** The last partition can take the new space. */
    val lastFollows = partitioned && follows(lastFs)

    /** The smallest length that cuts nothing off. [size] means it can't be made smaller. */
    val min: Long = run {
        val bytes = when {
            partitioned -> {
                val end = table.entries.maxOfOrNull { it.end } ?: 2048L
                // GPT keeps a second copy of itself after the last partition.
                val tail = if (table.scheme == Scheme.GPT) (maxOf(table.gptSlots, 128) * 128 + 511) / 512 + 1 else 0
                (end + tail) * 512
            }
            fsFollows -> 8 * MIB // the resize tool refuses anything that would lose data
            fs != null && fs.sectors > 0 -> fs.sectors * 512
            else -> size // unknown contents: never cut
        }
        minOf((bytes + MIB - 1) / MIB * MIB, size)
    }
}

/** The last partition, if it is one that may be grown. */
private fun lastPartition(t: PTable): PEntry? = t.entries.filter { !it.logical }.maxByOrNull { it.start }
    ?.takeUnless { it.locked || Parts.isExtended(it.type) }

private suspend fun readShape(path: String, lib: String): ImageShape = withContext(Dispatchers.IO) {
    RootDisk(realPath(path)).use { d ->
        val t = Parts.load(d)
        t.readOnly?.let { throw IOException(it) }
        val whole = if (t.scheme == Scheme.NONE) Parts.probe(d.read(0, 4096)) else null
        val last = lastPartition(t)?.let { Parts.probe(d.read(it.start * 512, 4096))?.fs }.orEmpty()
        ImageShape(d.size, t, whole, last, lib)
    }
}

private suspend fun length(path: String): Long =
    Root.run(ns("stat -L -c %s ${q(path)}")).second.trim().toLongOrNull() ?: throw IOException("Could not read the file size")

private suspend fun cut(path: String, bytes: Long) {
    val (code, out) = Root.run(ns("truncate -s $bytes ${q(path)} && sync"))
    if (code != 0 || length(path) != bytes) throw IOException("Could not shorten the file: $out")
}

/** Adds real zeros (not a sparse hole), like a newly created image, and undoes it all if the phone runs out. */
private suspend fun extend(path: String, from: Long, to: Long) {
    val (_, st) = Root.run("stat -f -c '%a %S' ${q(path.substringBeforeLast('/'))} 2>/dev/null")
    val free = st.trim().split(" ").mapNotNull { it.toLongOrNull() }.takeIf { it.size == 2 }?.let { it[0] * it[1] }
    if (free != null && to - from > free) throw IOException("Not enough space: ${human(free)} free, ${human(to - from)} needed")
    var done = from
    while (done < to) {
        val n = minOf(64 * MIB, to - done)
        val (code, out) = Root.run(ns("head -c $n /dev/zero >> ${q(path)}"))
        if (code != 0) {
            cut(path, from)
            throw IOException("Could not grow the file: " + out.lines().lastOrNull().orEmpty())
        }
        done += n
        Operation.at(0, "Writing", (done - from).toFloat() / (to - from))
    }
    Root.run("sync")
    if (length(path) != to) throw IOException("The file did not reach the new size")
}

/** The two places outside the table proper that record the disk's length. */
private fun noteLength(d: PDisk, scheme: Scheme) {
    val s0 = d.read(0, 512)
    val sectors = d.size / 512
    if (scheme == Scheme.GPT) {
        // Only a plain protective entry; a hybrid MBR is left as it is.
        val used = (0 until 4).map { 446 + 16 * it }.filter { s0[it + 4] != 0.toByte() }
        if (used.size != 1 || s0[used[0] + 4] != 0xEE.toByte()) return
        Bin.putLe(s0, used[0] + 12, 4, minOf(sectors - 1, 0xFFFFFFFFL))
    } else if (scheme == Scheme.APM && Bin.has(s0, 0, "ER")) Bin.putBe(s0, 4, 4, minOf(sectors, 0xFFFFFFFFL))
    else return
    d.write(0, s0)
}

private suspend fun inUse(path: String): String? {
    val folder = path.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
    if (listMounts().any { it.file == path || it.mp.substringAfterLast('/').startsWith(folder) }) return "Unmount the image first"
    if (usbStatus()?.first == path) return "Stop USB sharing first"
    // Anything else still holding the file open as a disk.
    if (Root.run(ns("losetup -a 2>/dev/null | grep -qF ${q("($path)")}")).first == 0) return "The image is still attached to a loop device. Unmount it first"
    return null
}

/** Changes the length of the raw image [file] to [bytes]. With [fill], the last partition takes the new space. */
suspend fun resizeImage(file: String, bytes: Long, fill: Boolean, lib: String): String {
    val path = realPath(file)
    val key = Locks.file(path)
    Locks.take("the resize", key)?.let { return "Failed: $it" }
    return try {
        Operation.begin("Resizing image…", "Resize")
        inUse(path)?.let { throw IOException(it) }
        val shape = readShape(path, lib)
        val old = shape.size
        val sectors = bytes / 512
        if (bytes == old) throw IOException("The image already has that size")
        if (bytes < shape.min) throw IOException("It can't be smaller than ${human(shape.min)}")
        if (shape.table.scheme == Scheme.MBR && sectors > 0xFFFFFFFFL) throw IOException("An MBR disk can't be larger than 2 TB")
        var note = ""
        if (shape.partitioned) withContext(Dispatchers.IO) {
            val backup = File(outDir("table-backups"), "before-image-resize-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".ptbak")
            RootDisk(path).use { backup.writeBytes(Parts.backup(it)) }
        }
        if (bytes > old) {
            extend(path, old, bytes)
            if (shape.partitioned) withContext(Dispatchers.IO) {
                RootDisk(path).use { d ->
                    // MBR needs nothing. GPT and Apple maps are written again so that they cover the new end.
                    if (shape.table.scheme != Scheme.MBR) {
                        Parts.write(d, Parts.load(d))
                        noteLength(d, shape.table.scheme)
                        val oldEnd = old / 512
                        // The old GPT backup is now in the middle of free space.
                        if (shape.table.scheme == Scheme.GPT && sectors - 33 >= oldEnd) d.write((oldEnd - 33) * 512, ByteArray(33 * 512))
                    }
                }
            }
            Operation.at(0, "Resizing the file system")
            if (shape.fsFollows) FsTools.resize(path, 0, sectors, shape.fs!!.fs, lib, null)
            else if (shape.lastFollows && fill) {
                val grown = withContext(Dispatchers.IO) {
                    RootDisk(path).use { d ->
                        val t = Parts.load(d)
                        val e = lastPartition(t)!!
                        val count = Parts.room(t, e)
                        if (count > e.count) Parts.write(d, Parts.resize(t, e, count))
                        e.start to maxOf(count, e.count)
                    }
                }
                FsTools.resize(path, grown.first, grown.second, shape.lastFs, lib, null)
            } else note = if (shape.partitioned) " The new space is unused: add or resize a partition in the Partition tool."
                else " The file system inside kept its old size."
        } else {
            Operation.at(0, "Shrinking")
            if (shape.fsFollows) {
                FsTools.resize(path, 0, old / 512, shape.fs!!.fs, lib, sectors)
                // Never cut unless the file system really is inside the new length.
                val now = withContext(Dispatchers.IO) { RootDisk(path).use { Parts.probe(it.read(0, 4096)) } }
                if (now == null || now.sectors > sectors) throw IOException("The file system did not shrink enough, so the file was not cut")
            }
            if (shape.partitioned && shape.table.scheme != Scheme.MBR) withContext(Dispatchers.IO) {
                RootDisk(path).use { d ->
                    val t = Parts.load(d)
                    val short = Shorter(d, bytes)
                    Parts.write(short, PTable(t.scheme, sectors, t.entries, t.diskGuid, t.firstUsable, 0, t.gptSlots))
                    noteLength(short, t.scheme)
                }
            }
            cut(path, bytes)
        }
        "Resized ${file.substringAfterLast('/')} from ${human(old)} to ${human(bytes)}.$note"
    } catch (e: Exception) {
        "Failed: ${e.message ?: e.javaClass.simpleName}"
    } finally { Locks.free(key) }
}

@Composable
fun ResizeImageDialog(file: String, onDismiss: () -> Unit, onStart: (suspend () -> String) -> Unit) {
    val lib = LocalContext.current.applicationInfo.nativeLibraryDir
    val cs = MaterialTheme.colorScheme
    var shape by remember(file) { mutableStateOf<ImageShape?>(null) }
    var error by remember(file) { mutableStateOf("") }
    var mb by remember(file) { mutableStateOf("") }
    var fill by remember(file) { mutableStateOf(true) }
    LaunchedEffect(file) {
        try { readShape(file, lib).let { shape = it; mb = (it.size / MIB).toString() } }
        catch (e: Exception) { error = e.message ?: "Could not read the image" }
    }
    val s = shape
    val bytes = (mb.toLongOrNull() ?: 0L) * MIB
    val ok = s != null && bytes >= s.min && bytes > 0 && mb != (s.size / MIB).toString()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Resize image") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(file.substringAfterLast('/'), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                if (error.isNotEmpty()) Text(error, color = cs.error)
                else if (s == null) Text("Reading the image…")
                else {
                    Text("Now ${human(s.size)}. " + if (s.min < s.size) "Smallest: ${human(s.min)}." else "It can only be made larger.")
                    OutlinedTextField(mb, { mb = it.filter(Char::isDigit).take(8) }, singleLine = true, label = { Text("New size (MB)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(1, 4, 16).forEach { g ->
                            OutlinedButton({ mb = ((mb.toLongOrNull() ?: 0L) + g * 1024).toString() }) { Text("+$g GB") }
                        }
                    }
                    if (s.lastFollows && bytes > s.size) Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(fill, { fill = it }); Text("Give the new space to the last partition")
                    }
                    if (bytes > s.size && !s.fsFollows && !s.lastFollows) Text(
                        if (s.partitioned) "The new space will be unused until you add or resize a partition in the Partition tool."
                        else "Only the file gets longer. This file system can't be resized here (ext and NTFS can).",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (bytes < s.size && s.partitioned) Text("Partitions aren't moved or shrunk here. To go lower, shrink the last one in the Partition tool first.",
                        style = MaterialTheme.typography.bodySmall)
                    Text("Unmount it first. Copy the image if its data matters, and don't interrupt the resize.",
                        style = MaterialTheme.typography.bodySmall, color = cs.error)
                }
            }
        },
        confirmButton = {
            TextButton({
                val wanted = bytes
                val take = fill
                onStart { resizeImage(file, wanted, take, lib) }
            }, enabled = ok) { Text("Resize") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } }
    )
}
