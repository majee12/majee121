package com.example.imgmounter

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.text.DateFormat
import java.util.Date

private class Info(val size: Long, val used: Long, val modified: Long, val table: String, val parts: List<Part>, val whole: String, val mounted: Boolean)

private suspend fun readInfo(file: String): Info {
    val real = realPath(file)
    val (_, st) = Root.run(ns("stat -L -c '%s %b %B %Y' ${q(real)}"))
    val n = st.trim().split(" ").map { it.toLongOrNull() ?: 0L } + listOf(0L, 0L, 0L, 0L)
    val head = readBytes(real, 0, 1024)
    val table = when {
        head.size < 1024 -> "Unreadable"
        String(head, 512, 8, Charsets.ISO_8859_1) == "EFI PART" -> "GPT"
        String(head, 0, 2, Charsets.ISO_8859_1) == "ER" -> "Apple"
        head[510] == 0x55.toByte() && head[511] == 0xAA.toByte() -> "MBR"
        else -> "None"
    }
    val parts = parsePartitions(file)
    val whole = if (parts.isEmpty()) detectFs(real, 0) else "unknown"
    return Info(n[0], n[1] * n[2], n[3], table, parts, whole, listMounts().any { it.file == real })
}

@Composable
private fun IconTile(big: Boolean = false) {
    val cs = MaterialTheme.colorScheme
    Surface(color = cs.primaryContainer, shape = RoundedCornerShape(if (big) 22.dp else 14.dp), modifier = Modifier.size((if (big) 80.dp else 48.dp) * Prefs.iconScale)) {
        Box(contentAlignment = Alignment.Center) { Icon(Ic.Disc, null, Modifier.size((if (big) 36.dp else 24.dp) * Prefs.iconScale)) }
    }
}

/** Full-screen view of an image: its partitions, each of which can be mounted or formatted, and its file properties. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ImageProperties(start: String, onClose: () -> Unit, doJob: (suspend () -> String) -> Unit) {
    val cs = MaterialTheme.colorScheme
    var file by remember { mutableStateOf(start) }
    var info by remember { mutableStateOf<Info?>(null) }
    var sel by remember { mutableIntStateOf(0) }
    var page by remember { mutableIntStateOf(0) }
    var tick by remember { mutableIntStateOf(0) }
    var format by remember { mutableStateOf(false) }
    var resize by remember { mutableStateOf(false) }
    var images by remember { mutableStateOf(listOf<String>()) }
    val dir = start.substringBeforeLast('/')

    LaunchedEffect(dir) {
        images = listDir(dir).first
            .filter { it.substringAfterLast('.', "").lowercase() in setOf("img", "iso", "raw", "dmg") }
            .map { "$dir/$it" }
    }
    LaunchedEffect(file, tick) { info = null; info = readInfo(file) }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = cs.surface) {
            BoxWithConstraints(Modifier.safeDrawingPadding()) {
                val wide = maxWidth >= 720.dp
                Row(Modifier.fillMaxSize()) {
                    if (wide) Column(Modifier.width(260.dp).fillMaxHeight().padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TitleTile(Ic.Disc); Spacer(Modifier.width(12.dp)); Text("Images", style = MaterialTheme.typography.titleMedium)
                        }
                        Spacer(Modifier.height(12.dp))
                        LazyColumn {
                            items(images) { path ->
                                Surface(
                                    onClick = { file = path; sel = 0 }, shape = RoundedCornerShape(18.dp),
                                    color = if (path == file) cs.secondaryContainer else cs.surface, modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(path.substringAfterLast('/'), Modifier.padding(16.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 12.dp)) {
                        Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            listOf("Partitions", "Properties").forEachIndexed { i, t ->
                                PopChip(page == i, { page = i }, { Text(t) }, Modifier.padding(end = 6.dp))
                            }
                            Spacer(Modifier.weight(1f))
                            TextButton({ tick++ }) { Text("Refresh") }
                            TextButton(onClose) { Text("Close") }
                        }
                        Surface(color = cs.surfaceContainerLow, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxSize()) {
                            val d = info
                            if (d == null) Box(contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                            else Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconTile(big = true)
                                    Spacer(Modifier.width(16.dp))
                                    Column {
                                        Text(file.substringAfterLast('/'), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Pill(human(d.size)); Pill(d.table); Pill(disp(file)); Pill(if (d.mounted) "● Mounted" else "Not mounted")
                                        }
                                    }
                                }
                                if (page == 1) {
                                    DetailRow("Location", disp(file))
                                    DetailRow("Size", "${human(d.size)} (${d.size} bytes)")
                                    DetailRow("Used on phone", human(d.used))
                                    DetailRow("Modified", DateFormat.getDateTimeInstance().format(Date(d.modified * 1000)))
                                    DetailRow("Partition table", d.table)
                                    DetailRow("Partitions", d.parts.size.toString())
                                } else {
                                    val shown = d.parts.ifEmpty { listOf(Part("Whole image", 0L, d.size, d.whole)) }
                                    val i = sel.coerceIn(0, shown.lastIndex)
                                    val p = shown[i]
                                    Text("Volumes", style = MaterialTheme.typography.titleSmall)
                                    VolumeBar(shown, i, file) { sel = it }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconTile()
                                        Spacer(Modifier.width(12.dp))
                                        Column {
                                            Text(if (d.parts.isEmpty()) "Whole image" else "Partition ${i + 1}", style = MaterialTheme.typography.titleLarge)
                                            Text("${if (p.fs == "unknown") "No file system" else p.fs.removeSuffix("3").uppercase()} · ${human(p.size)}", color = cs.onSurfaceVariant)
                                        }
                                    }
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        FilledTonalButton({
                                            val part = d.parts.getOrNull(i)
                                            val f = file
                                            onClose()
                                            doJob {
                                                Operation.begin("Mounting…", "Mount")
                                                mountImage(f, part?.offset ?: 0L, if (part != null) "_p${i + 1}" else "", !Prefs.writable,
                                                    p.fs.takeIf { it != "unknown" } ?: "auto", true, part?.size ?: 0L).second
                                            }
                                        }) { Text("▶ Mount") }
                                        OutlinedButton({ format = true }) { Text("Format…", color = cs.error) }
                                        if (canResizeImage(file)) OutlinedButton({ resize = true }) { Text("Resize image…") }
                                        ShareUsbButton(file, before = onClose)
                                    }
                                    Column {
                                        DetailRow("Size", human(p.size))
                                        DetailRow("File system", if (p.fs == "unknown") "Not recognised" else p.fs.removeSuffix("3").uppercase())
                                        DetailRow("Type", p.label.substringAfterLast(" · "))
                                        DetailRow("Starts at", "${human(p.offset)} (byte ${p.offset})")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (resize) ResizeImageDialog(file, { resize = false }) { block -> resize = false; onClose(); doJob(block) }

    val d = info
    if (format && d != null) {
        var fs by remember { mutableStateOf("exfat") }
        var label by remember { mutableStateOf("") }
        val whole = d.parts.isEmpty()
        val i = if (whole) 0 else sel.coerceIn(0, d.parts.lastIndex)
        AlertDialog(
            onDismissRequest = { format = false },
            title = { Text(if (whole) "Format the whole image?" else "Format partition ${i + 1}?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Everything on ${if (whole) "this image" else "this partition"} will be erased. This can't be undone.", color = cs.error)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("exfat", "fat32", "ntfs", "ext4", "f2fs", "apfs").forEach { PopChip(fs == it, { fs = it }, { Text(it) }) }
                    }
                    OutlinedTextField(label, { label = it }, singleLine = true, label = { Text("Label") })
                }
            },
            confirmButton = {
                TextButton({
                    format = false
                    val f = file
                    val parts = d.parts
                    val kind = fs
                    val name = label
                    onClose()
                    doJob {
                        Operation.begin("Formatting…", "Format")
                        when {
                            !whole -> formatPartition(f, parts, i, kind, name).second
                            d.mounted || listMounts().any { it.mp.substringAfterLast('/').startsWith(f.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")) } ->
                                "Unmount the image first"
                            usbStatus()?.first == realPath(f) -> "Stop USB sharing first"
                            else -> formatExisting(f, kind, name).second
                        }
                    }
                }) { Text("Erase and format", color = cs.error) }
            },
            dismissButton = { TextButton({ format = false }) { Text("Cancel") } }
        )
    }
}
