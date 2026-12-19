package com.example.imgmounter

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

private val Light = lightColorScheme(
    primary = Color(0xFF1B6B73), onPrimary = Color.White,
    primaryContainer = Color(0xFFCDE9EE), onPrimaryContainer = Color(0xFF001F24),
    secondaryContainer = Color(0xFFCDE5EA), onSecondaryContainer = Color(0xFF051F23),
    tertiaryContainer = Color(0xFFBBD9F7), onTertiaryContainer = Color(0xFF001D35),
    background = Color(0xFFE9F0F2), onBackground = Color(0xFF171D1E),
    surface = Color(0xFFF7FAFB), onSurface = Color(0xFF171D1E),
    surfaceVariant = Color(0xFFDBE4E6), onSurfaceVariant = Color(0xFF3F484A),
    outlineVariant = Color(0xFFD3DCDE)
)
private val Dark = darkColorScheme(
    primary = Color(0xFF82D3DE), onPrimary = Color(0xFF00363C),
    primaryContainer = Color(0xFF004F56), onPrimaryContainer = Color(0xFFA0EFFA),
    secondaryContainer = Color(0xFF334B4F), onSecondaryContainer = Color(0xFFCDE7EC),
    tertiaryContainer = Color(0xFF1D4A6E), onTertiaryContainer = Color(0xFFCFE5FF),
    background = Color(0xFF0E1415), onBackground = Color(0xFFDEE3E5),
    surface = Color(0xFF171D1E), onSurface = Color(0xFFDEE3E5),
    surfaceVariant = Color(0xFF2C3638), onSurfaceVariant = Color(0xFFBFC8CB),
    outlineVariant = Color(0xFF2F393B)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light) { App() } }
    }
}

@Composable
fun Badge(icon: String, bg: Color = MaterialTheme.colorScheme.primaryContainer) {
    Box(Modifier.size(44.dp).background(bg, RoundedCornerShape(14.dp)), Alignment.Center) { Text(icon, fontSize = 20.sp) }
}

@Composable
fun Panel(
    modifier: Modifier = Modifier, pad: Dp = 20.dp, radius: Dp = 28.dp,
    onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(radius)
    Surface(
        color = MaterialTheme.colorScheme.surface, shape = shape,
        modifier = modifier.fillMaxWidth().clip(shape).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
    ) { Column(Modifier.padding(pad), content = content) }
}

@Composable
fun Stat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun Pill(text: String, bg: Color = MaterialTheme.colorScheme.surfaceVariant, fg: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Box(Modifier.background(bg, CircleShape).padding(horizontal = 12.dp, vertical = 6.dp)) {
        Text(text, style = MaterialTheme.typography.labelMedium, color = fg)
    }
}

@Composable
fun Header(busy: Boolean) {
    Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Badge("💿")
            Spacer(Modifier.width(14.dp))
            Column {
                Text("IMG Mounter", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text("Loop-mount .img and .iso with root", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (busy) LinearProgressIndicator(Modifier.padding(top = 12.dp).fillMaxWidth().clip(CircleShape))
    }
}

@Composable
fun App() {
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    var tab by remember { mutableIntStateOf(0) }
    var path by remember { mutableStateOf("/sdcard") }
    var mounts by remember { mutableStateOf(listOf<Mount>()) }
    var busy by remember { mutableStateOf(false) }
    var pick by remember { mutableStateOf<String?>(null) }
    fun refresh() = scope.launch { mounts = listMounts() }
    LaunchedEffect(Unit) { refresh() }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.background) {
                NavigationBarItem(tab == 0, { tab = 0 }, { Text("📁") }, label = { Text("Browse") })
                NavigationBarItem(tab == 1, { tab = 1; refresh() }, { Text("💿") }, label = { Text("Mounted (${mounts.size})") })
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Header(busy)
            Box(Modifier.weight(1f)) {
                if (tab == 0) Browse(path, { path = it }) { pick = it }
                else MountedList(mounts, onOpen = { path = it; tab = 0 }) { m ->
                    scope.launch { busy = true; snack.showSnackbar(unmountImage(m)); busy = false; refresh() }
                }
            }
        }
    }

    pick?.let { f ->
        MountDialog(f, onDismiss = { pick = null }) { ro, fs ->
            pick = null
            scope.launch {
                busy = true
                val r = mountImage(f, ro, fs)
                busy = false
                snack.showSnackbar(r.second)
                refresh()
            }
        }
    }
}

@Composable
fun Browse(path: String, onPath: (String) -> Unit, onPick: (String) -> Unit) {
    var items by remember(path) { mutableStateOf(listOf<String>()) }
    var err by remember(path) { mutableStateOf<String?>(null) }
    LaunchedEffect(path) { val (l, e) = listDir(path); items = l; err = e }
    val imgExt = setOf("img", "iso", "raw", "sqsh", "squashfs")
    val cs = MaterialTheme.colorScheme
    LazyColumn(contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge("📂", cs.tertiaryContainer)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Browse", style = MaterialTheme.typography.titleMedium)
                        Text(path, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 14.dp), color = cs.outlineVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton({ onPath(path.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }) }) { Text("↑ Up") }
                    FilledTonalButton({ onPath("/sdcard") }) { Text("Internal storage") }
                }
            }
        }
        err?.let { item { Panel(pad = 16.dp, radius = 20.dp) { Text(it, color = cs.error) } } }
        if (err == null && items.isEmpty()) item { Text("Empty folder", Modifier.padding(16.dp), color = cs.onSurfaceVariant) }
        items(items) { n ->
            val dir = n.endsWith("/")
            val name = n.trimEnd('/')
            val full = path.trimEnd('/') + "/" + name
            val img = name.substringAfterLast('.', "").lowercase() in imgExt
            Panel(pad = 14.dp, radius = 20.dp, onClick = { if (dir) onPath(full) else onPick(full) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(if (dir) "📁" else if (img) "💿" else "📄", if (img) cs.primaryContainer else cs.surfaceVariant)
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
        Box(Modifier.fillMaxSize().padding(16.dp), Alignment.Center) {
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge("💿"); Spacer(Modifier.width(14.dp))
                    Column {
                        Text("Nothing mounted", style = MaterialTheme.typography.titleMedium)
                        Text("Pick an image in Browse to mount it", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                }
            }
        }
        return
    }
    LazyColumn(contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(mounts) { m ->
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge("💿"); Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(m.file.substringAfterLast('/'), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(m.mp, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Pill("● Mounted", cs.primaryContainer, cs.onPrimaryContainer)
                }
                HorizontalDivider(Modifier.padding(vertical = 14.dp), color = cs.outlineVariant)
                Row {
                    Stat("Filesystem", m.fs, Modifier.weight(1f))
                    Stat("Loop device", m.dev.substringAfterLast('/'), Modifier.weight(1f))
                }
                HorizontalDivider(Modifier.padding(vertical = 14.dp), color = cs.outlineVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton({ onUnmount(m) }) { Text("Unmount") }
                    FilledTonalButton({ onOpen(m.mp) }) { Text("Open files") }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MountDialog(file: String, onDismiss: () -> Unit, onMount: (Boolean, String) -> Unit) {
    var ro by remember { mutableStateOf(true) }
    var fs by remember { mutableStateOf("auto") }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Badge("💿"); Spacer(Modifier.width(14.dp))
                Column {
                    Text("Mount image")
                    Text(file.substringAfterLast('/'), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Read-only")
                        Text("Safer, recommended for ISOs", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(ro, { ro = it })
                }
                Text("Filesystem", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("auto", "iso9660", "udf", "ext4", "vfat", "exfat").forEach {
                        FilterChip(fs == it, { fs = it }, { Text(it) })
                    }
                }
            }
        },
        confirmButton = { FilledTonalButton({ onMount(ro, fs) }) { Text("Mount") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
