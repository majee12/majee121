package com.example.imgmounter

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

private val Light = lightColorScheme(
    primary = Color(0xFF1B6B73), onPrimary = Color.White,
    primaryContainer = Color(0xFFCDE9EE), onPrimaryContainer = Color(0xFF001F24),
    secondaryContainer = Color(0xFFCDE5EA), onSecondaryContainer = Color(0xFF051F23),
    tertiaryContainer = Color(0xFFBBD9F7), onTertiaryContainer = Color(0xFF001D35),
    background = Color(0xFFF4FAFB), surface = Color(0xFFF4FAFB), onSurface = Color(0xFF171D1E),
    surfaceVariant = Color(0xFFDBE4E6), onSurfaceVariant = Color(0xFF3F484A), outlineVariant = Color(0xFFBFC8CB),
    surfaceContainerLow = Color(0xFFEEF4F5), surfaceContainer = Color(0xFFE8EEF0), surfaceContainerHigh = Color(0xFFE2E9EA)
)
private val Dark = darkColorScheme(
    primary = Color(0xFF82D3DE), onPrimary = Color(0xFF00363C),
    primaryContainer = Color(0xFF004F56), onPrimaryContainer = Color(0xFFA0EFFA),
    secondaryContainer = Color(0xFF334B4F), onSecondaryContainer = Color(0xFFCDE7EC),
    tertiaryContainer = Color(0xFF1D4A6E), onTertiaryContainer = Color(0xFFCFE5FF),
    background = Color(0xFF0E1415), surface = Color(0xFF0E1415), onSurface = Color(0xFFDEE3E5),
    surfaceVariant = Color(0xFF3F484A), onSurfaceVariant = Color(0xFFBFC8CB), outlineVariant = Color(0xFF3F484A),
    surfaceContainerLow = Color(0xFF161D1E), surfaceContainer = Color(0xFF1A2123), surfaceContainerHigh = Color(0xFF242B2D)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val ctx = LocalContext.current
            val cs = when {
                Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
                dark -> Dark
                else -> Light
            }
            MaterialTheme(
                colorScheme = cs,
                shapes = Shapes(
                    small = RoundedCornerShape(12.dp), medium = RoundedCornerShape(20.dp),
                    large = RoundedCornerShape(28.dp), extraLarge = RoundedCornerShape(36.dp)
                )
            ) { App() }
        }
    }
}

fun segShape(i: Int, n: Int): Shape {
    val big = 28.dp; val small = 6.dp
    val t = if (i == 0) big else small
    val b = if (i == n - 1) big else small
    return RoundedCornerShape(t, t, b, b)
}

fun human(b: Long) = when {
    b >= 1L shl 30 -> "%.1f GB".format(b / 1073741824.0)
    b >= 1L shl 20 -> "${b shr 20} MB"
    else -> "${b shr 10} KB"
}

@Composable
fun Badge(icon: String, bg: Color = MaterialTheme.colorScheme.primaryContainer) {
    Surface(color = bg, shape = CircleShape, modifier = Modifier.size(44.dp)) {
        Box(contentAlignment = Alignment.Center) { Text(icon, fontSize = 20.sp) }
    }
}

@Composable
fun Pill(text: String, bg: Color = MaterialTheme.colorScheme.secondaryContainer, fg: Color = MaterialTheme.colorScheme.onSecondaryContainer) {
    Surface(color = bg, shape = CircleShape) {
        Text(text, Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.labelMedium, color = fg)
    }
}

@Composable
fun Stat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val cs = MaterialTheme.colorScheme
    var tab by remember { mutableIntStateOf(0) }
    var path by remember { mutableStateOf("/sdcard") }
    var mounts by remember { mutableStateOf(listOf<Mount>()) }
    var busy by remember { mutableStateOf(false) }
    var pick by remember { mutableStateOf<String?>(null) }
    var usb by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var usbFile by remember { mutableStateOf("") }
    fun refresh() = scope.launch { mounts = listMounts(); usb = usbStatus() }
    fun job(block: suspend () -> String) = scope.launch {
        busy = true; val msg = block(); busy = false
        refresh(); snack.showSnackbar(msg)
    }
    LaunchedEffect(Unit) { refresh() }

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = cs.surface,
        topBar = {
            LargeTopAppBar(
                title = { Text(listOf("IMG Mounter", "Mounted images", "Create image", "USB drive")[tab], fontWeight = FontWeight.SemiBold) },
                scrollBehavior = scroll,
                colors = TopAppBarDefaults.largeTopAppBarColors(containerColor = cs.surface, scrolledContainerColor = cs.surfaceContainer)
            )
        },
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            NavigationBar(containerColor = cs.surfaceContainer) {
                NavigationBarItem(tab == 0, { tab = 0 }, { Text("📁") }, label = { Text("Browse") })
                NavigationBarItem(tab == 1, { tab = 1; refresh() }, { Text("💿") }, label = { Text("Mounted (${mounts.size})") })
                NavigationBarItem(tab == 2, { tab = 2 }, { Text("➕") }, label = { Text("Create") })
                NavigationBarItem(tab == 3, { tab = 3; refresh() }, { Text("🔌") }, label = { Text("USB") })
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Box(Modifier.weight(1f)) {
                when (tab) {
                    0 -> Browse(path, { path = it }) { pick = it }
                    1 -> MountedList(mounts, onOpen = { path = disp(it); tab = 0 }) { m -> job { unmountImage(m) } }
                    2 -> CreateScreen { file, bytes, fs, label, mnt ->
                        job {
                            val r = createImage(file, bytes, fs, label, ctx.applicationInfo.nativeLibraryDir + "/libmkapfs.so")
                            if (r.first && mnt && fs != "raw") {
                                val mt = when (fs) { "fat32" -> "vfat"; "ntfs" -> "ntfs3"; else -> fs }
                                r.second + ". " + mountImage(file, 0L, "", fs == "apfs", mt, true).second
                            } else r.second
                        }
                    }
                    else -> UsbScreen(usbFile, { usbFile = it }, usb,
                        onStart = { ro, cd ->
                            job {
                                mounts.firstOrNull { it.file == realPath(usbFile) }?.let { unmountImage(it) }
                                shareUsb(usbFile, ro, cd)
                            }
                        },
                        onStop = { job { stopUsb() } })
                }
            }
        }
    }

    pick?.let { f ->
        MountDialog(f, onDismiss = { pick = null }, onUsb = { pick = null; usbFile = f; tab = 3 },
            onExtract = {
                pick = null
                job { extract7z(ctx.applicationInfo.nativeLibraryDir + "/lib7zz.so", f, f.substringAfterLast('/')) }
            },
            onMount = { idx, part, ro, fs, vis ->
                pick = null
                job { mountImage(f, part?.offset ?: 0L, if (part != null) "_p${idx + 1}" else "", ro, fs, vis).second }
            })
    }
}

@Composable
fun Browse(path: String, onPath: (String) -> Unit, onPick: (String) -> Unit) {
    var items by remember(path) { mutableStateOf(listOf<String>()) }
    var err by remember(path) { mutableStateOf<String?>(null) }
    LaunchedEffect(path) { val (l, e) = listDir(path); items = l; err = e }
    val imgExt = setOf("img", "iso", "raw", "dmg", "sqsh", "squashfs")
    val cs = MaterialTheme.colorScheme
    LazyColumn(contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item {
            Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
                Column(Modifier.padding(20.dp)) {
                    Text("Location", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                    Text(path, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton({ onPath(path.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }) }) { Text("↑ Up") }
                        FilledTonalButton({ onPath("/sdcard") }) { Text("Internal storage") }
                    }
                }
            }
        }
        err?.let { item { Text(it, Modifier.padding(16.dp), color = cs.error) } }
        if (err == null && items.isEmpty()) item { Text("Empty folder", Modifier.padding(16.dp), color = cs.onSurfaceVariant) }
        itemsIndexed(items) { i, n ->
            val dir = n.endsWith("/")
            val name = n.trimEnd('/')
            val full = path.trimEnd('/') + "/" + name
            val img = name.substringAfterLast('.', "").lowercase() in imgExt
            Surface(
                onClick = { if (dir) onPath(full) else onPick(full) },
                shape = segShape(i, items.size), color = cs.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Badge(if (dir) "📁" else if (img) "💿" else "📄", if (img) cs.primaryContainer else if (dir) cs.tertiaryContainer else cs.surfaceVariant)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (dir) "Folder" else if (img) "Disk image" else "File", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                    if (img) Pill("Mount", cs.primaryContainer, cs.onPrimaryContainer)
                }
            }
        }
    }
}

@Composable
fun MountedList(mounts: List<Mount>, onOpen: (String) -> Unit, onUnmount: (Mount) -> Unit) {
    val cs = MaterialTheme.colorScheme
    if (mounts.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(32.dp), Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Badge("💿"); Spacer(Modifier.height(12.dp))
                Text("Nothing mounted", style = MaterialTheme.typography.titleMedium)
                Text("Pick an image in Browse to mount it", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            }
        }
        return
    }
    LazyColumn(contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        itemsIndexed(mounts) { _, m ->
            Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Badge("💿"); Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(m.file.substringAfterLast('/'), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(disp(m.mp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Pill("● Mounted", cs.primaryContainer, cs.onPrimaryContainer)
                    }
                    HorizontalDivider(Modifier.padding(vertical = 14.dp), color = cs.outlineVariant)
                    Row {
                        Stat("Filesystem", m.fs, Modifier.weight(1f))
                        Stat("Loop device", m.dev.substringAfterLast('/'), Modifier.weight(1f))
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        TextButton({ onUnmount(m) }) { Text("Unmount") }
                        FilledTonalButton({ onOpen(m.mp) }) { Text("Open files") }
                    }
                }
            }
        }
    }
}

@Composable
private fun PartRow(title: String, sub: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick)
        Column {
            Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MountDialog(
    file: String, onDismiss: () -> Unit, onUsb: () -> Unit, onExtract: () -> Unit,
    onMount: (Int, Part?, Boolean, String, Boolean) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var parts by remember { mutableStateOf<List<Part>?>(null) }
    var sel by remember { mutableIntStateOf(-1) }
    var ro by remember { mutableStateOf(true) }
    var vis by remember { mutableStateOf(true) }
    var fs by remember { mutableStateOf("auto") }
    LaunchedEffect(file) { val p = parsePartitions(file); parts = p; if (p.isNotEmpty()) sel = 0 }
    val part = parts?.getOrNull(sel)
    val eff = if (fs == "auto") (part?.fs?.takeIf { it != "unknown" } ?: "auto") else fs
    AlertDialog(
        onDismissRequest = onDismiss, shape = RoundedCornerShape(32.dp), containerColor = cs.surfaceContainerHigh,
        title = {
            Column {
                Text("Mount image")
                Text(file.substringAfterLast('/'), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Partition", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                val ps = parts
                if (ps == null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp)); Text("Reading partition table…")
                    }
                } else {
                    PartRow("Whole image", if (ps.isEmpty()) "No partition table found" else "Ignore partitions", sel == -1) { sel = -1 }
                    ps.forEachIndexed { i, p -> PartRow(p.label, "${human(p.size)} · ${p.fs}", sel == i) { sel = i } }
                }
                Text("Filesystem", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("auto", "iso9660", "udf", "ext4", "vfat", "exfat", "ntfs3", "hfsplus", "hfs", "apfs").forEach {
                        FilterChip(fs == it, { fs = it }, { Text(it) })
                    }
                }
                if (eff in setOf("hfsplus", "hfs", "apfs"))
                    Text("HFS+/APFS need kernel support. If mounting fails, use Extract (read-only copy).", style = MaterialTheme.typography.bodySmall, color = cs.primary)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onExtract) { Text("Extract") }
                    OutlinedButton(onUsb) { Text("Share over USB") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Read-only", Modifier.weight(1f)); Switch(ro, { ro = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Show in file managers")
                        Text("Mounts under /sdcard/Mounted", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                    Switch(vis, { vis = it })
                }
            }
        },
        confirmButton = { FilledTonalButton({ onMount(sel, part, ro, eff, vis) }) { Text("Mount") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CreateScreen(onCreate: (String, Long, String, String, Boolean) -> Unit) {
    val cs = MaterialTheme.colorScheme
    var folder by remember { mutableStateOf("/sdcard") }
    var name by remember { mutableStateOf("new.img") }
    var size by remember { mutableStateOf("512") }
    var gb by remember { mutableStateOf(false) }
    var fs by remember { mutableStateOf("hfsplus") }
    var label by remember { mutableStateOf("Untitled") }
    var mount by remember { mutableStateOf(true) }
    var err by remember { mutableStateOf<String?>(null) }
    val types = listOf(
        "raw" to "Blank", "ext4" to "ext4", "ext3" to "ext3", "ext2" to "ext2", "fat32" to "FAT32", "exfat" to "exFAT",
        "ntfs" to "NTFS", "f2fs" to "F2FS", "hfsplus" to "HFS+ (macOS)", "apfs" to "APFS (macOS)"
    )
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp, 4.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge("💾"); Spacer(Modifier.width(14.dp)); Text("Image file", style = MaterialTheme.typography.titleMedium)
                }
                OutlinedTextField(folder, { folder = it }, label = { Text("Folder") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(name, { name = it }, label = { Text("File name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(size, { size = it }, label = { Text("Size") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                    FilterChip(!gb, { gb = false }, { Text("MB") })
                    FilterChip(gb, { gb = true }, { Text("GB") })
                }
            }
        }
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge("🗂️", cs.tertiaryContainer); Spacer(Modifier.width(14.dp)); Text("Format as", style = MaterialTheme.typography.titleMedium)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    types.forEach { (id, text) -> FilterChip(fs == id, { fs = id }, { Text(text) }) }
                }
                if (fs == "hfsplus") Text("Built-in formatter (experimental). Check the result with fsck.hfsplus or on a Mac before trusting it.", style = MaterialTheme.typography.bodySmall, color = cs.primary)
                if (fs == "apfs") Text("Needs the optional mkapfs tool, which may not be in this build. Experimental.", style = MaterialTheme.typography.bodySmall, color = cs.primary)
                if (fs != "raw") OutlinedTextField(label, { label = it }, label = { Text("Volume name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        }
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Mount after creating")
                    Text("Needs kernel support for the filesystem", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
                Switch(mount, { mount = it })
            }
        }
        err?.let { Text(it, color = cs.error) }
        Button(
            onClick = {
                val v = size.toDoubleOrNull()
                val bytes = if (v == null) 0L else ((v * (if (gb) 1073741824.0 else 1048576.0)).toLong() / 32768) * 32768
                err = when {
                    name.isBlank() -> "Enter a file name"
                    bytes < 8L shl 20 -> "Minimum size is 8 MB"
                    else -> null
                }
                if (err == null) onCreate(folder.trimEnd('/') + "/" + name.trim(), bytes, fs, label, mount)
            },
            modifier = Modifier.fillMaxWidth().height(56.dp)
        ) { Text("Create image") }
    }
}

@Composable
fun UsbScreen(
    file: String, onFile: (String) -> Unit, status: Pair<String, Boolean>?,
    onStart: (Boolean, Boolean) -> Unit, onStop: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var rw by remember { mutableStateOf(false) }
    var cd by remember(file) { mutableStateOf(file.endsWith(".iso", true)) }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp, 4.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(color = if (status != null) cs.primaryContainer else cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge("🔌", if (status != null) cs.surface else cs.primaryContainer)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (status != null) "Sharing over USB" else "Not sharing", style = MaterialTheme.typography.titleMedium)
                        Text(status?.first?.substringAfterLast('/') ?: "Plug in the cable, then start sharing", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    status?.let { Pill(if (it.second) "Read-only" else "Read-write", cs.surface, cs.onSurface) }
                }
                if (status != null) { Spacer(Modifier.height(12.dp)); FilledTonalButton(onStop) { Text("Stop sharing") } }
            }
        }
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(file, onFile, label = { Text("Image path") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text("Or: Browse → tap an image → Share over USB") })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Allow computer to write")
                        Text(if (rw) "Read-write" else "Read-only (safer)", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                    Switch(rw, { rw = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Present as CD-ROM", Modifier.weight(1f)); Switch(cd, { cd = it })
                }
                if (rw) Text("Eject the drive safely on the computer before stopping, and don't use the image on the phone meanwhile.", style = MaterialTheme.typography.bodySmall, color = cs.error)
                Button({ onStart(!rw, cd) }, enabled = file.isNotBlank() && status == null, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text("Start sharing") }
            }
        }
        Text(
            "Needs root and a kernel with USB mass-storage support. The phone's other USB functions (file transfer) are switched off while sharing, and Android may reset this when you replug the cable or change the USB mode. If your PC doesn't show a drive, set the phone's USB mode to charging only, then start sharing again.",
            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp)
        )
    }
}
