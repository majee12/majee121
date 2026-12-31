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
    private val resumes = mutableIntStateOf(0)
    override fun onResume() { super.onResume(); resumes.intValue++ }
    override fun onStart() { super.onStart(); TaskOverlay.hide() }
    override fun onStop() { super.onStop(); if (!isChangingConfigurations) TaskOverlay.show(this) }
    override fun onDestroy() { TaskOverlay.hide(); super.onDestroy() }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Drivers.nativeDir = applicationInfo.nativeLibraryDir
        Downloads.init(this)
        Prefs.load(this)
        Background.askNotifications(this)
        Background.scope.launch { TaskOverlay.allow(applicationContext) }
        if (Prefs.keepRunning) Background.startService(this)
        setContent {
            val dark = when (Prefs.theme) { "light" -> false; "dark" -> true; else -> isSystemInDarkTheme() }
            val ctx = LocalContext.current
            val base = when {
                Build.VERSION.SDK_INT >= 31 && Prefs.dynamicColor -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
                dark -> Dark
                else -> Light
            }
            val cs = if (dark && Prefs.black) base.copy(background = Color.Black, surface = Color.Black) else base
            // Status and navigation bar icons must follow the chosen theme, not the system's.
            SideEffect {
                val bars = androidx.activity.SystemBarStyle.auto(0, 0) { dark }
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            MaterialTheme(
                shapes = AppShapes,
                colorScheme = cs
            ) { CompactUi { App(resumes.intValue) } }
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
    b >= 1L shl 10 -> "${b shr 10} KB"
    else -> "$b B"
}

@Composable
fun Badge(icon: ImageVector, bg: Color = Hue.Blue) {
    IconTile(icon, bg)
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
fun App(resumeTick: Int = 0) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val cs = MaterialTheme.colorScheme
    var tab by remember { mutableIntStateOf(0) }
    var settings by remember { mutableStateOf(false) }
    var propsFor by remember { mutableStateOf<String?>(null) }
    var history by remember { mutableStateOf(listOf("/sdcard")) } // folders visited, newest last
    val path = history.last()
    fun go(dir: String) { if (dir != history.last()) history = history + dir }
    var mounts by remember { mutableStateOf(listOf<Mount>()) }
    var busy by Operation.busy
    var pick by remember { mutableStateOf<String?>(null) }
    var usb by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var usbFile by remember { mutableStateOf("") }
    var diag by remember { mutableStateOf("") }
    var clip by remember { mutableStateOf<Clip?>(null) }
    var extractFor by remember { mutableStateOf<String?>(null) }
    var pkgChoice by remember { mutableStateOf<Pair<String, List<PkgDmg>>?>(null) }
    var askExtract by remember { mutableStateOf<String?>(null) }
    var hfs by remember { mutableStateOf<HfsVolume?>(null) }
    var hfsCopy by remember { mutableStateOf<List<HEntry>?>(null) }
    val prefs = remember { ctx.getSharedPreferences("prefs", android.content.Context.MODE_PRIVATE) }
    var storageOk by remember { mutableStateOf(Storage.granted(ctx)) }
    var askStorage by remember { mutableStateOf(!Storage.granted(ctx) && !prefs.getBoolean("storage_asked", false)) }
    LaunchedEffect(resumeTick) { storageOk = Storage.granted(ctx) }
    val legacyLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { storageOk = Storage.granted(ctx) }
    fun grantStorage() = Storage.request(ctx) { legacyLauncher.launch(Storage.LEGACY) }
    var usbOn by remember { mutableStateOf(false) }
    fun refresh() = scope.launch { mounts = listMounts(); usb = usbStatus() ?: usb.takeIf { usbOn } }
    val prog = Operation
    fun job(block: suspend (Prog) -> String) = Background.scope.launch {
        // Beside a running job (a mount during an extraction, say): leave that job's progress alone.
        if (busy) {
            prog.held++
            val msg = try { Background.working(ctx) { block(Prog().apply { quickOnly = true }) } }
                catch (e: java.io.IOException) { "Failed: ${e.message}" } finally { prog.held-- }
            scope.launch { refresh(); snack.showSnackbar(Outcome.mark(msg)) }
            return@launch
        }
        prog.reset(); busy = true
        val msg = try { Background.working(ctx) { block(prog) } } finally { busy = false }
        // Long tasks get a window that stays until it is closed; quick ones a short message.
        if (prog.title.isNotEmpty()) Outcome.message = msg
        scope.launch { refresh(); if (prog.title.isEmpty()) snack.showSnackbar(Outcome.mark(msg)) }
    }
    LaunchedEffect(Unit) { refresh() }

    // Swiping back never closes the app: it returns to Browse, then to the previous folder, and then stays put.
    // Declared before the screens, so their own back handling (such as clearing a selection) comes first.
    androidx.activity.compose.BackHandler {
        when {
            tab != 0 -> tab = 0
            history.size > 1 -> history = history.dropLast(1)
            else -> scope.launch { snack.currentSnackbarData?.dismiss(); snack.showSnackbar("Use the home gesture to leave the app") }
        }
    }
    if (settings) SettingsDialog { settings = false }
    OutcomeDialog()
    propsFor?.let { ImageProperties(it, { propsFor = null }) { block -> job { block() } } }

    val wide = LocalConfiguration.current.screenWidthDp >= 720
    val titles = listOf("Browse", "Mounted images", "Create image", "USB drive", "Flash drive")
    val icons = listOf(Ic.Folder, Ic.Disc, Ic.Add, Ic.Usb, Ic.Flash)
    fun select(i: Int) { tab = i; if (i == 1 || i == 3) refresh() }

    Row(Modifier.fillMaxSize()) {
    if (wide) SideBar(
        listOf("Files and images", "${mounts.size} mounted", "New or format", "Share with a PC", "Write to a drive")
            .mapIndexed { i, sub -> Triple(icons[i], titles[i], sub) }, tab
    ) { select(it) }
    Scaffold(
        modifier = Modifier.weight(1f),
        containerColor = cs.surface,
        topBar = {
            TopAppBar(
                title = { Text(titles[tab], fontWeight = FontWeight.SemiBold) },
                navigationIcon = { if (!wide) Box(Modifier.padding(horizontal = 12.dp)) { TitleTile(icons[tab]) } },
                actions = { FilledTonalButton({ settings = true }, Modifier.padding(end = 12.dp).pop()) { Text("Settings", fontWeight = FontWeight.Bold) } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.surface)
            )
        },
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            if (!wide) NavigationBar(containerColor = cs.surfaceContainer) {
                NavigationBarItem(tab == 0, { tab = 0 }, { Icon(Ic.Folder, null, Modifier.size(barIconSize())) }, label = { Text("Browse") })
                NavigationBarItem(tab == 1, { tab = 1; refresh() }, { Icon(Ic.Disc, null, Modifier.size(barIconSize())) }, label = { Text("Mounted (${mounts.size})") })
                NavigationBarItem(tab == 2, { tab = 2 }, { Icon(Ic.Add, null, Modifier.size(barIconSize())) }, label = { Text("Create") })
                NavigationBarItem(tab == 3, { tab = 3; refresh() }, { Icon(Ic.Usb, null, Modifier.size(barIconSize())) }, label = { Text("USB") })
                NavigationBarItem(tab == 4, { tab = 4 }, { Icon(Ic.Flash, null, Modifier.size(barIconSize())) }, label = { Text("Flash") })
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (busy && prog.title.isEmpty()) ProgressCard(prog.label, prog.fraction)
            if (busy && prog.title.isNotEmpty()) OperationScreen(prog.title, prog.steps, prog.step, prog.label, prog.fraction) { if (busy) Now(prog.label, prog.fraction, prog.title) else null }
            if (!storageOk && !askStorage) StorageBanner { grantStorage() }
            Box(Modifier.weight(1f)) {
                when (tab) {
                    0 -> Browse(path, clip, { clip = it }, { go(it) }, { f ->
                        when {
                            // A package holding disk images offers to open them; any other one is extracted.
                            isPkg(f) -> scope.launch {
                                val dmgs = withContext(Dispatchers.IO) { pkgDmgs(f).filter { it.stored } }
                                if (dmgs.isEmpty()) extractFor = f else pkgChoice = f to dmgs
                            }
                            isDmg(f) -> job { pr ->
                                val (img, msg) = prepareDmg(f, pr)
                                // On success the mount window opens, so no result window is needed.
                                if (img != null) { pr.reset(); pick = img }
                                msg
                            }
                            else -> { pick = f }
                        }
                    }, { b -> job { b() } })
                    1 -> MountedList(mounts, onOpen = { go(disp(it)); tab = 0 }) { m -> job { p -> p.begin("Unmounting…", "Unmount"); unmountImage(m) } }
                    2 -> CreateScreen { file, bytes, fs, label, mnt, mode, src ->
                        job { p ->
                            if (mounts.any { it.file == realPath(file) }) "Unmount that image first"
                            else if (Locks.blocked(Locks.file(file)) != null) Locks.blocked(Locks.file(file)).orEmpty()
                            else {
                                when (mode) {
                                    1 -> p.begin("Formatting…", "Format", "Finish")
                                    2 -> p.begin("Creating…", "Pack folder", "Finish")
                                    else -> p.begin("Creating…", "Write image", "Format", "Finish")
                                }
                                val r = when (mode) {
                                    1 -> formatExisting(file, fs, label)
                                    2 -> packFolder(src, file, label) { f -> p.at(0, "Packing folder", f) }
                                    else -> createImage(file, bytes, fs, label) { f ->
                                        Live.bytes((f * bytes).toLong()); Live.add(file.substringAfterLast('/'))
                                        if (f < 1f) p.at(0, "Writing image", f) else p.at(1, "Formatting")
                                    }
                                }
                                if (r.first) p.at(p.steps.lastIndex, "Finishing")
                                if (r.first && mnt && fs != "raw") {
                                    val mt = when (fs) { "fat32" -> "vfat"; "ntfs" -> "ntfs3"; else -> fs }
                                    r.second + ". " + mountImage(file, 0L, "", false, mt, true).second
                                } else r.second
                            }
                        }
                    }
                    4 -> {}
                    else -> UsbScreen(usbFile, { usbFile = it }, usb, diag,
                        onStart = { ro, cd, mode ->
                            job {
                                mounts.firstOrNull { it.file == realPath(usbFile) }?.let { unmountImage(it) }
                                val m = shareUsb(usbFile, ro, cd, mode)
                                if (m.startsWith("Sharing")) { usbOn = true; usb = usbFile to ro }
                                m
                            }
                        },
                        onStop = { job { val m = stopUsb(); usbOn = false; usb = null; m } },
                        onDiag = { scope.launch { busy = true; diag = usbDiag(); busy = false } },
                        onCopy = {
                            val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("usb", diag))
                        })
                }
                Kept(tab == 4) { FlashScreen() }
            }
        }
    }
    }

    pkgChoice?.let { (pkg, dmgs) ->
        AlertDialog(
            onDismissRequest = { pkgChoice = null },
            title = { Text("Open package") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Mount a disk image from inside it. Only that image is unpacked, which needs about its own size in free space.")
                    dmgs.forEach { dmg ->
                        Button({
                            pkgChoice = null
                            job { pr ->
                                val (img, msg) = prepareDmg(pkg, pr, dmg)
                                if (img != null) { pr.reset(); pick = img }
                                msg
                            }
                        }, Modifier.fillMaxWidth()) { Text("Mount ${dmg.name} (${human(dmg.length)})") }
                    }
                }
            },
            confirmButton = { TextButton({ extractFor = pkg; pkgChoice = null }) { Text("Extract everything") } },
            dismissButton = { TextButton({ pkgChoice = null }) { Text("Cancel") } }
        )
    }
    pick?.let { f ->
        MountDialog(f, onDismiss = { pick = null }, onUsb = { pick = null; usbFile = f; tab = 3 },
            onExtract = { extractFor = f; pick = null },
            onProperties = { pick = null; propsFor = f },
            onBrowse = { part ->
                pick = null
                job {
                    val (v, msg) = openHfs(f, part?.offset ?: 0L)
                    if (v != null) { hfs = v; "Opened ${v.label} (read-only)" } else msg
                }
            },
            onMount = { idx, part, ro, fs, vis ->
                pick = null
                job { p ->
                    p.begin("Mounting…", "Mount")
                    val r = mountImage(f, part?.offset ?: 0L, if (part != null) "_p${idx + 1}" else "", ro, fs, vis, part?.size ?: 0L)
                    if (r.first || !f.lowercase().endsWith(".iso")) r.second
                    else {
                        // The phone can't mount this ISO (usually no UDF driver). Ask before extracting: it writes the whole ISO to storage.
                        askExtract = f
                        "Couldn't mount this ISO (${r.second}). You can extract it instead."
                    }
                }
            })
    }

    if (askStorage) CleanDialog(
        Ic.Folder, cs.primary, "Allow file access?",
        { askStorage = false; prefs.edit().putBoolean("storage_asked", true).apply() }, "Allow", cs.primary,
        { askStorage = false; prefs.edit().putBoolean("storage_asked", true).apply(); grantStorage() },
        dismissLabel = "Not now"
    ) { Text("IMG Mounter opens and creates disk images in your shared storage, and Android needs your permission for that. Root features keep working if you choose Not now. You can allow it later from the banner.") }

    hfs?.let { v -> HfsBrowser(v, { hfs = null }) { hfsCopy = it } }
    hfsCopy?.let { items ->
        PathPicker("/sdcard", false, "Copy to…", { hfsCopy = null }) { dest ->
            hfsCopy = null
            job { p ->
                val v = hfs
                p.begin("Extracting…", "Copy files")
                if (v == null) "Volume closed" else copyOut(v, items, dest) { f -> p.at(0, "Copying files", f) }
            }
        }
    }

    askExtract?.let { f ->
        CleanDialog(Ic.Folder, cs.primary, "Extract this ISO?", { askExtract = null }, "Choose folder", cs.primary, {
            extractFor = f; askExtract = null
        }) { Text(f.substringAfterLast('/') + " can't be mounted on this phone. Extracting copies its files to a folder you choose, and needs about the ISO's size in free space.") }
    }

    extractFor?.let { f ->
        PathPicker("/sdcard", false, "Extract to…", { extractFor = null }) { dest ->
            extractFor = null
            val nm = f.substringAfterLast('/')
            job { p ->
                p.begin("Extracting…", "Extract files")
                val bin = ctx.applicationInfo.nativeLibraryDir + "/lib7zz.so"
                val r = if (isPkg(f)) extractPkg(bin, f, nm, dest) else extract7z(bin, f, nm, dest)
                if (r.first) { go(extractDir(if (isPkg(f)) pkgFolder(nm) else nm, dest)); tab = 0 }
                r.second
            }
        }
    }
    FloatingTasks()
}

data class Clip(val items: List<String>, val move: Boolean)

@Composable
private fun SheetAction(icon: ImageVector, label: String, tint: Color = MaterialTheme.colorScheme.onSurface, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label, color = tint) },
        leadingContent = {
            val cs = MaterialTheme.colorScheme
            IconTile(icon, if (tint == cs.onSurface) cs.primary else tint, 36.dp)
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick)
    )
}

@Composable
private fun CleanDialog(
    icon: ImageVector, iconTint: Color, title: String, onDismiss: () -> Unit,
    confirm: String, confirmTint: Color, onConfirm: () -> Unit, dismissLabel: String = "Cancel", body: @Composable () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss, shape = RoundedCornerShape(32.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        icon = { Icon(icon, null, tint = iconTint) }, title = { Text(title) }, text = body,
        confirmButton = { TextButton(onConfirm) { Text(confirm, color = confirmTint) } },
        dismissButton = { TextButton(onDismiss) { Text(dismissLabel) } }
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun Browse(
    path: String, clip: Clip?, onClip: (Clip?) -> Unit, onPath: (String) -> Unit,
    onPick: (String) -> Unit, onJob: (suspend () -> String) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var tick by remember { mutableIntStateOf(0) }
    var items by remember(path) { mutableStateOf(listOf<String>()) }
    var err by remember(path) { mutableStateOf<String?>(null) }
    var refreshing by remember(path) { mutableStateOf(false) }
    LaunchedEffect(path, tick) { val (l, e) = listDir(path); items = l; err = e; refreshing = false }
    var sizes by remember(path) { mutableStateOf(mapOf<String, Long>()) }
    var sizing by remember(path) { mutableStateOf(true) }
    // Files are quick, so show them first; adding up folders can take a while.
    var editing by remember { mutableStateOf<String?>(null) }
    var playingFile by remember { mutableStateOf<String?>(null) }
    var viewing by remember { mutableStateOf<String?>(null) }
    var props by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(path, tick, Prefs.folderSizes) {
        sizing = Prefs.folderSizes
        val files = entrySizes(path, false)
        sizes = files
        if (Prefs.folderSizes) sizes = files + entrySizes(path, true)
        sizing = false
    }
    var sel by remember(path) { mutableStateOf(setOf<String>()) }
    var menu by remember { mutableStateOf<String?>(null) }
    var dlg by remember { mutableStateOf("") }
    var targets by remember { mutableStateOf(listOf<String>()) }
    var input by remember { mutableStateOf("") }
    var jump by remember { mutableStateOf(false) }
    var searching by remember(path) { mutableStateOf(false) }
    var query by remember(path) { mutableStateOf("") }
    var wanted by remember(path) { mutableStateOf("") } // the text being searched for in subfolders
    var found by remember(path) { mutableStateOf<List<String>?>(null) }
    var busySearch by remember(path) { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    var times by remember(path) { mutableStateOf(mapOf<String, Long>()) }
    LaunchedEffect(path, tick, Prefs.sortKey) { if (Prefs.sortKey == "date") times = entryTimes(path) }
    LaunchedEffect(path, tick, wanted) {
        found = null
        if (wanted.isNotEmpty()) {
            busySearch = true
            found = searchTree(path, wanted)
            busySearch = false
        } else busySearch = false
    }
    fun base(n: String) = n.trimEnd('/').substringAfterLast('/')
    var shown = (found ?: items.filter { query.isBlank() || base(it).contains(query.trim(), ignoreCase = true) })
        .filter { Prefs.showHidden || !base(it).startsWith(".") }
    val byName = compareBy<String> { base(it).lowercase() }
    val order = when (Prefs.sortKey) {
        "size" -> compareBy<String> { sizes[it.trimEnd('/')] ?: 0L }.then(byName)
        "date" -> compareBy<String> { times[it.trimEnd('/')] ?: 0L }.then(byName)
        "type" -> compareBy<String> { if (it.endsWith("/")) "" else base(it).substringAfterLast('.', "").lowercase() }.then(byName)
        else -> byName
    }
    shown = shown.sortedWith(if (Prefs.sortDesc) order.reversed() else order)
    if (Prefs.foldersFirst) shown = shown.sortedByDescending { it.endsWith("/") }
    fun closeSearch() { searching = false; query = ""; wanted = "" }
    fun sortBy(key: String) {
        // Picking the same order again flips it; sizes and dates start with the largest and newest.
        Prefs.sortDesc = if (Prefs.sortKey == key) !Prefs.sortDesc else key == "size" || key == "date"
        Prefs.sortKey = key
        Prefs.save()
        sortMenu = false
    }
    val imgExt = setOf("img", "iso", "raw", "dmg", "sqsh", "squashfs")
    fun full(n: String) = path.trimEnd('/') + "/" + n.trimEnd('/')
    fun doJob(block: suspend () -> String) = onJob { val m = block(); tick++; m }

    // Back closes the search; selection mode, registered after it, is left first.
    androidx.activity.compose.BackHandler(searching) { closeSearch() }
    androidx.activity.compose.BackHandler(sel.isNotEmpty()) { sel = emptySet() }

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize()) {
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth().padding(16.dp, 4.dp)) {
            Column(Modifier.padding(16.dp)) {
                if (sel.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ sel = emptySet() }) { Icon(Ic.Close, "Clear selection") }
                        Text("${sel.size} selected", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    }
                    // Actions get their own row so the count isn't squeezed on narrow phones.
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        IconButton({ onClip(Clip(sel.toList(), false)); sel = emptySet() }) { Icon(Ic.Copy, "Copy") }
                        IconButton({ onClip(Clip(sel.toList(), true)); sel = emptySet() }) { Icon(Ic.Move, "Move") }
                        IconButton({ sel = shown.map { full(it) }.toSet() }) { Icon(Ic.Check, "Select all") }
                        if (sel.size == 1) IconButton({ targets = sel.toList(); input = targets[0].substringAfterLast('/'); dlg = "rename" }) { Icon(Ic.Edit, "Rename") }
                        IconButton({ targets = sel.toList(); dlg = "delete" }) { Icon(Ic.Delete, "Delete", tint = cs.error) }
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable { jump = true }) {
                            Text("Location", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                            Text(path, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton({ if (searching) closeSearch() else searching = true }) { Icon(if (searching) Ic.Close else Ic.Search, "Search", Modifier.size(barIconSize())) }
                        Box {
                            IconButton({ sortMenu = true }) { Icon(Ic.Sort, "Sort", Modifier.size(barIconSize())) }
                            DropdownMenu(sortMenu, { sortMenu = false }) {
                                listOf("name" to "Name", "size" to "Size", "date" to "Date modified", "type" to "Type").forEach { (key, label) ->
                                    val arrow = if (Prefs.sortKey != key) "" else if (Prefs.sortDesc) "  ↓" else "  ↑"
                                    DropdownMenuItem({ Text(label + arrow) }, { sortBy(key) })
                                }
                                HorizontalDivider()
                                DropdownMenuItem({ Text((if (Prefs.foldersFirst) "✓ " else "") + "Folders first") }, { Prefs.foldersFirst = !Prefs.foldersFirst; Prefs.save(); sortMenu = false })
                                DropdownMenuItem({ Text((if (Prefs.showHidden) "✓ " else "") + "Show hidden files") }, { Prefs.showHidden = !Prefs.showHidden; Prefs.save(); sortMenu = false })
                            }
                        }
                        IconButton({ input = ""; dlg = "newfile" }) { Icon(Ic.File, "New text file", Modifier.size(barIconSize())) }
                    }
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton({ onPath(path.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }) }) {
                            Icon(Ic.Up, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Up")
                        }
                        FilledTonalButton({ onPath("/sdcard") }) { Text("Internal storage") }
                    }
                }
                if (searching) {
                    OutlinedTextField(query, { query = it; wanted = "" }, Modifier.fillMaxWidth().padding(top = 8.dp),
                        label = { Text("Search this folder") }, singleLine = true)
                    TextButton({ wanted = query.trim() }, enabled = query.isNotBlank() && !busySearch) { Text("Search subfolders too") }
                    if (busySearch) ScanBars()
                    found?.let { Text(if (it.size >= 500) "First 500 matches shown" else "${it.size} found", style = MaterialTheme.typography.bodySmall) }
                }
                clip?.let { c ->
                    HorizontalDivider(Modifier.padding(vertical = 10.dp), color = cs.outlineVariant)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${c.items.size} to ${if (c.move) "move" else "copy"}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        TextButton({ onClip(null) }) { Text("Clear") }
                        Button({ onClip(null); doJob { Operation.begin(if (c.move) "Moving…" else "Copying…", "Transfer files"); pasteItems(c.items, path, c.move) } }) { Text("Paste here") }
                    }
                }
            }
        }
        // Swipe down on the list to read the folder again.
        PullToRefreshBox(isRefreshing = refreshing, onRefresh = { refreshing = true; tick++ }, modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                err?.let { item { Text(it, Modifier.padding(16.dp), color = cs.error) } }
                if (err == null && shown.isEmpty() && !busySearch) item { Text(if (query.isBlank()) "Empty folder" else "No matches", Modifier.padding(16.dp), color = cs.onSurfaceVariant) }
                itemsIndexed(shown, key = { _, n -> n }) { i, n ->
                    val biggest = items.filter { it.endsWith("/") }.maxOfOrNull { sizes[it.trimEnd('/')] ?: 0L } ?: 0L
                    val dir = n.endsWith("/")
                    val name = n.trimEnd('/')
                    val title = name.substringAfterLast('/')
                    val fp = full(n)
                    val img = name.substringAfterLast('.', "").lowercase() in imgExt
                    val picked = fp in sel
                    val shape = segShape(i, shown.size)
                    Surface(
                        shape = shape, color = if (picked) cs.secondaryContainer else cs.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth().clip(shape).combinedClickable(
                            // Tap: open a folder or show a file's action window. Hold: start or extend a selection.
                            onClick = { if (sel.isNotEmpty()) sel = if (picked) sel - fp else sel + fp else if (dir) onPath(fp) else menu = fp },
                            onLongClick = { sel = if (picked) sel - fp else sel + fp }
                        )
                    ) {
                        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Badge(if (picked) Ic.Check else if (dir) Ic.Folder else FileKind.of(name).icon,
                                if (picked || dir) cs.primary else FileKind.of(name).color)
                            Spacer(Modifier.width(14.dp))
                            val bytes = sizes[name]
                            Column(Modifier.weight(1f)) {
                                Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val changed = if (Prefs.sortKey == "date") times[name]?.let { " · " + java.text.DateFormat.getDateInstance().format(java.util.Date(it * 1000)) }.orEmpty() else ""
                                val where = if (name != title) " · in " + name.substringBeforeLast('/') else ""
                                Text((if (dir) "Folder" else FileKind.of(name).label) + changed + where, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                                // Material You capacity bar: this folder's size compared with the largest one here.
                                if (dir && bytes != null && biggest > 0) Surface(
                                    color = cs.secondaryContainer, shape = CircleShape,
                                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp, end = 4.dp).height(4.dp)
                                ) {
                                    Box(contentAlignment = Alignment.CenterStart) {
                                        Surface(color = cs.primary, shape = CircleShape,
                                            modifier = Modifier.fillMaxWidth((bytes.toFloat() / biggest).coerceIn(0.03f, 1f)).fillMaxHeight()) {}
                                    }
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            if (bytes != null) Pill(human(bytes), if (dir) cs.primaryContainer else cs.surfaceContainerHighest, if (dir) cs.onPrimaryContainer else cs.onSurface)
                            else if (dir && sizing && Prefs.folderSizes && found == null) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        }
                    }
                }
            }
        }
    }
    if (sel.isEmpty()) FloatingActionButton(
        onClick = { input = ""; dlg = "mkdir" },
        modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp),
        containerColor = cs.primaryContainer, contentColor = cs.onPrimaryContainer, shape = RoundedCornerShape(20.dp)
    ) { Icon(Ic.NewFolder, "New folder") }
    }

    if (jump) PathPicker(path, false, "Go to folder", { jump = false }) { onPath(it); jump = false }

    menu?.let { fp ->
        ModalBottomSheet(onDismissRequest = { menu = null }, containerColor = cs.surfaceContainerHigh) {
            Column(Modifier.padding(horizontal = 24.dp, vertical = 4.dp)) {
                Text(fp.substringAfterLast('/'), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(fp.substringBeforeLast('/'), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(8.dp))
            if (items.none { it == fp.substringAfterLast('/') + "/" }) {
                val kind = FileKind.of(fp)
                if (kind == FileKind.Video || kind == FileKind.Audio) SheetAction(Ic.Play, "Play") { menu = null; playingFile = fp }
                if (kind == FileKind.Photo) SheetAction(Ic.Photo, "View") { menu = null; viewing = fp }
                SheetAction(Ic.Edit, "Edit as text") { menu = null; editing = fp }
                if (kind == FileKind.Package) SheetAction(Ic.Archive, "Open package") { menu = null; onPick(fp) }
                else {
                    SheetAction(Ic.Disc, "Mount options") { menu = null; onPick(fp) }
                    SheetAction(Ic.File, "Image properties and partitions") { menu = null; props = fp }
                }
            }
            SheetAction(Ic.Copy, "Copy") { menu = null; onClip(Clip(listOf(fp), false)) }
            SheetAction(Ic.Move, "Move") { menu = null; onClip(Clip(listOf(fp), true)) }
            SheetAction(Ic.Edit, "Rename") { menu = null; targets = listOf(fp); input = fp.substringAfterLast('/'); dlg = "rename" }
            SheetAction(Ic.Delete, "Delete", cs.error) { menu = null; targets = listOf(fp); dlg = "delete" }
            Spacer(Modifier.height(24.dp))
        }
    }

    editing?.let { TextEditor(it) { editing = null; tick++ } }
    playingFile?.let { MediaPlayerScreen(it) { playingFile = null } }
    viewing?.let { first ->
        val photos = shown.filter { !it.endsWith("/") && FileKind.of(it) == FileKind.Photo }.map { full(it) }
        PhotoViewer(first, photos) { viewing = null }
    }
    props?.let { ImageProperties(it, { props = null }) { block -> doJob(block) } }

    when (dlg) {
        "newfile" -> CleanDialog(Ic.File, cs.primary, "New text file", { dlg = "" }, "Create", cs.primary, {
            dlg = ""; val nn = input; doJob { makeFile(path, nn) }
        }) { OutlinedTextField(input, { input = it }, singleLine = true, label = { Text("File name") }) }
        "delete" -> CleanDialog(Ic.Delete, cs.error, if (targets.size == 1) "Delete this item?" else "Delete ${targets.size} items?", { dlg = "" }, "Delete", cs.error, {
            dlg = ""; sel = emptySet(); val t = targets; doJob { deleteItems(t) }
        }) { Text(if (targets.size == 1) targets[0].substringAfterLast('/') else "They will be removed permanently.") }
        "rename" -> CleanDialog(Ic.Edit, cs.primary, "Rename", { dlg = "" }, "Rename", cs.primary, {
            dlg = ""; sel = emptySet(); val t = targets[0]; val nn = input; doJob { renameItem(t, nn) }
        }) { OutlinedTextField(input, { input = it }, singleLine = true) }
        "mkdir" -> CleanDialog(Ic.NewFolder, cs.primary, "New folder", { dlg = "" }, "Create", cs.primary, {
            dlg = ""; val nn = input; doJob { makeDir(path, nn) }
        }) { OutlinedTextField(input, { input = it }, singleLine = true, label = { Text("Folder name") }) }
    }
}

@Composable
fun MountedList(mounts: List<Mount>, onOpen: (String) -> Unit, onUnmount: (Mount) -> Unit) {
    val cs = MaterialTheme.colorScheme
    if (mounts.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(32.dp), Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Badge(Ic.Disc, Hue.Green); Spacer(Modifier.height(12.dp))
                Text("Nothing mounted", style = MaterialTheme.typography.titleMedium)
                Text("Pick an image in Browse to mount it", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            }
        }
        return
    }
    LazyColumn(contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        itemsIndexed(mounts) { _, m ->
            Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Badge(Ic.Disc, Hue.Green); Spacer(Modifier.width(14.dp))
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MountDialog(
    file: String, onDismiss: () -> Unit, onUsb: () -> Unit, onExtract: () -> Unit, onBrowse: (Part?) -> Unit, onProperties: () -> Unit,
    onMount: (Int, Part?, Boolean, String, Boolean) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var parts by remember { mutableStateOf<List<Part>?>(null) }
    var sel by remember { mutableIntStateOf(-1) }
    var ro by remember { mutableStateOf(!Prefs.writable) }
    var vis by remember { mutableStateOf(true) }
    var fs by remember { mutableStateOf("auto") }
    LaunchedEffect(file) { val p = parsePartitions(file); parts = p; if (p.isNotEmpty()) sel = mainVolume(p)?.let { p.indexOf(it) } ?: 0 }
    val part = parts?.getOrNull(sel)
    val eff = if (fs == "auto") (part?.fs?.takeIf { it != "unknown" } ?: "auto") else fs
    AlertDialog(
        onDismissRequest = onDismiss, shape = RoundedCornerShape(32.dp), containerColor = cs.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 760.dp),
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        title = {
            Column {
                Text("Mount image")
                Text(file.substringAfterLast('/'), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Volumes", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                val ps = parts
                if (ps == null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp)); Text("Reading partition table…")
                    }
                } else {
                    PopChip(sel == -1, { sel = -1 }, { Text(if (ps.isEmpty()) "Whole image (no partition table)" else "Whole image") })
                    if (ps.isNotEmpty()) VolumeBar(ps, sel) { sel = it }
                    ps.getOrNull(sel)?.let { p ->
                        Column {
                            Text("Partition ${sel + 1}", style = MaterialTheme.typography.titleLarge)
                            DetailRow("Name", p.label)
                            DetailRow("Size", human(p.size))
                            DetailRow("File system", if (p.fs == "unknown") "Not recognised" else p.fs.uppercase())
                            DetailRow("Starts at", human(p.offset))
                        }
                    }
                }
                Text("Filesystem", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("auto", "iso9660", "udf", "ext4", "vfat", "exfat", "ntfs3", "hfsplus", "hfs", "apfs").forEach {
                        PopChip(fs == it, { fs = it }, { Text(it) })
                    }
                }
                if (eff in setOf("hfsplus", "hfs"))
                    Text("HFS+ needs kernel support. If mounting fails, use Extract (read-only copy).", style = MaterialTheme.typography.bodySmall, color = cs.primary)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ onBrowse(part) }) { Text("Browse (no mount)") }
                    OutlinedButton(onProperties) { Text("Properties and format") }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HfsBrowser(vol: HfsVolume, onDismiss: () -> Unit, onCopy: (List<HEntry>) -> Unit) {
    val cs = MaterialTheme.colorScheme
    var stack by remember { mutableStateOf(listOf(2 to vol.label)) }
    val cur = stack.last()
    val list = remember(cur) { (vol.kids[cur.first] ?: emptyList()).sortedWith(compareBy({ !it.dir }, { it.name.lowercase() })) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = cs.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.9f)) {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ if (stack.size > 1) stack = stack.dropLast(1) else onDismiss() }) { Icon(Ic.Up, "Up") }
                Column(Modifier.weight(1f)) {
                    Text("${vol.label} · opened without mounting (read-only)", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                    Text(stack.joinToString(" / ") { it.second }, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                TextButton({ onCopy(list) }, enabled = list.isNotEmpty()) { Text("Copy all") }
            }
            HorizontalDivider(color = cs.outlineVariant)
            LazyColumn(Modifier.weight(1f)) {
                if (list.isEmpty()) item { Text("Empty folder", Modifier.padding(16.dp), color = cs.onSurfaceVariant) }
                itemsIndexed(list) { _, e ->
                    ListItem(
                        headlineContent = { Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        supportingContent = { Text(if (e.dir) "Folder" else human(e.size)) },
                        leadingContent = { IconTile(if (e.dir) Ic.Folder else Ic.File, if (e.dir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, 38.dp) },
                        trailingContent = { IconButton({ onCopy(listOf(e)) }) { Icon(Ic.Copy, "Copy out") } },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable { if (e.dir) stack = stack + (e.id to e.name) }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PathPicker(start: String, pickFile: Boolean, title: String? = null, onDismiss: () -> Unit, types: Set<String> = emptySet(), onPick: (String) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var cur by remember { mutableStateOf(start) }
    var items by remember { mutableStateOf(listOf<String>()) }
    var err by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    var mkOpen by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var note by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(cur, tick, Prefs.showHidden) {
        val (l, e) = listDir(cur)
        items = l.filter { (it.endsWith("/") || pickFile && (types.isEmpty() || it.substringAfterLast('.').lowercase() in types)) && (Prefs.showHidden || !it.startsWith(".")) }
            .sortedByDescending { it.endsWith("/") }
        err = e
    }
    val imgExt = setOf("img", "iso", "raw", "dmg", "pkg", "sqsh", "squashfs")
    fun up() { cur = cur.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }; note = null }
    // A full screen window, so scrolling can't drag it shut. Back goes up a folder and closes only at the top.
    androidx.compose.ui.window.Dialog(
        onDismissRequest = { if (cur == "/sdcard" || cur == "/") onDismiss() else up() },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)
    ) {
      Surface(Modifier.fillMaxSize(), color = cs.surfaceContainerHigh) {
        Column(Modifier.fillMaxSize().padding(top = 12.dp)) {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                TitleTile(if (pickFile) Ic.Disc else Ic.Folder)
                Spacer(Modifier.width(14.dp))
                Text(title ?: if (pickFile) "Choose a file" else "Choose a folder", Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                if (!pickFile) FilledTonalIconButton({ newName = ""; mkOpen = true }, Modifier.pop()) { Icon(Ic.NewFolder, "New folder") }
                TextButton(onDismiss) { Text("Cancel") }
            }
            // Where you are: one pill per folder in the path. Tap any of them to go back to it.
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalIconButton({ up() }, Modifier.pop()) { Icon(Ic.Up, "Up") }
                PopChip(cur == "/sdcard", { cur = "/sdcard"; note = null }, { Text("Internal") })
                val inside = cur == "/sdcard" || cur.startsWith("/sdcard/")
                val root = if (inside) "/sdcard" else ""
                var walk = root
                cur.removePrefix(root).split('/').filter { it.isNotEmpty() }.forEach { part ->
                    walk = "$walk/$part"
                    val target = walk
                    PopChip(cur == target, { cur = target; note = null }, { Text(part, maxLines = 1) })
                }
            }
            note?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant) }
            val list = remember(cur) { androidx.compose.foundation.lazy.LazyListState() }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp), state = list, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                err?.let { item { Text(it, Modifier.padding(16.dp), color = cs.error) } }
                if (err == null && items.isEmpty()) item { Text(if (pickFile) "Nothing here" else "No subfolders. Use the new folder button to create one.", Modifier.padding(16.dp), color = cs.onSurfaceVariant) }
                itemsIndexed(items, key = { _, n -> n }) { i, n ->
                    val dir = n.endsWith("/")
                    val nm = n.trimEnd('/')
                    val fp = cur.trimEnd('/') + "/" + nm
                    val img = nm.substringAfterLast('.', "").lowercase() in imgExt
                    Surface(
                        onClick = { if (dir) { cur = fp; note = null } else onPick(fp) },
                        shape = segShape(i, items.size), color = cs.surfaceContainerHighest,
                        modifier = Modifier.fillMaxWidth().pop()
                    ) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Badge(if (dir) Ic.Folder else if (img) Ic.Disc else Ic.File,
                                if (dir) MaterialTheme.colorScheme.primary else if (img) FileKind.DiskImage.color else MaterialTheme.colorScheme.outline)
                            Spacer(Modifier.width(14.dp))
                            Text(nm, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            if (!pickFile) Button({ onPick(cur) }, Modifier.fillMaxWidth().padding(16.dp).height(52.dp)) { Text("Use this folder") }
        }
      }
    }
    if (mkOpen) CleanDialog(Ic.NewFolder, cs.primary, "New folder", { mkOpen = false }, "Create", cs.primary, {
        mkOpen = false
        val n = newName
        scope.launch { note = makeDir(cur, n); tick++ }
    }) { OutlinedTextField(newName, { newName = it }, singleLine = true, label = { Text("Folder name") }) }
}

/** Read-only field; tapping it opens the folder/image picker. */
@Composable
fun PathField(value: String, label: String, pickFile: Boolean, types: Set<String> = emptySet(), onChange: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    Surface(onClick = { open = true }, shape = RoundedCornerShape(24.dp), color = cs.surfaceContainerHighest, modifier = Modifier.fillMaxWidth().pop()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Badge(if (pickFile) Ic.Disc else Ic.Folder, if (pickFile) Hue.Green else Hue.Blue)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                Text(value.ifBlank { "Tap to choose" }, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    if (open) PathPicker(
        if (pickFile) value.substringBeforeLast('/', "/sdcard").ifBlank { "/sdcard" } else value.ifBlank { "/sdcard" },
        pickFile, onDismiss = { open = false }, types = types) { onChange(it); open = false }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CreateScreen(onCreate: (String, Long, String, String, Boolean, Int, String) -> Unit) {
    val cs = MaterialTheme.colorScheme
    var mode by remember { mutableIntStateOf(0) }          // 0 new, 1 format existing, 2 pack folder
    var folder by remember { mutableStateOf("/sdcard") }
    var existingFile by remember { mutableStateOf("") }
    var source by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("new.img") }
    var size by remember { mutableStateOf("512") }
    var gb by remember { mutableStateOf(false) }
    var fs by remember { mutableStateOf("hfsplus") }
    var label by remember { mutableStateOf("Untitled") }
    var mount by remember { mutableStateOf(true) }
    var err by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    val types = listOf(
        "raw" to "Blank", "ext4" to "ext4", "ext3" to "ext3", "ext2" to "ext2", "fat32" to "FAT32", "exfat" to "exFAT",
        "ntfs" to "NTFS", "f2fs" to "F2FS", "hfsplus" to "HFS+ (macOS)",
        "apfs" to "APFS (macOS)"
    )
    val eff = if (mode == 2) "hfsplus" else fs
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp, 4.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PopChip(mode == 0, { mode = 0 }, { Text("New image") })
            PopChip(mode == 1, { mode = 1 }, { Text("Format existing") })
            PopChip(mode == 2, { mode = 2 }, { Text("From folder (HFS+)") })
        }
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(Ic.Disc, Hue.Orange); Spacer(Modifier.width(14.dp))
                    Text(listOf("Image file", "Image to format", "Pack a folder")[mode], style = MaterialTheme.typography.titleMedium)
                }
                when (mode) {
                    1 -> {
                        PathField(existingFile, "Image file", true) { existingFile = it }
                        Text("Everything in the image will be erased.", style = MaterialTheme.typography.bodySmall, color = cs.error)
                    }
                    2 -> {
                        PathField(source, "Folder to pack", false) { source = it }
                        PathField(folder, "Save image in", false) { folder = it }
                        OutlinedTextField(name, { name = it }, label = { Text("File name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Text("Size is chosen automatically from the folder's content.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                    else -> {
                        PathField(folder, "Folder", false) { folder = it }
                        OutlinedTextField(name, { name = it }, label = { Text("File name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(size, { size = it }, label = { Text("Size") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                            PopChip(!gb, { gb = false }, { Text("MB") })
                            PopChip(gb, { gb = true }, { Text("GB") })
                        }
                    }
                }
            }
        }
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(Ic.Folder, Hue.Blue); Spacer(Modifier.width(14.dp)); Text(if (mode == 2) "Format" else "Format as", style = MaterialTheme.typography.titleMedium)
                }
                if (mode == 2) Text("HFS+ (macOS), written by the app's own engine. No kernel driver needed to create it.", style = MaterialTheme.typography.bodyMedium)
                else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    types.forEach { (id, text) -> PopChip(fs == id, { fs = id }, { Text(text) }) }
                }
                if (eff == "hfsplus") Text("Built-in formatter (experimental). Check the result with fsck.hfsplus or on a Mac before trusting it.", style = MaterialTheme.typography.bodySmall, color = cs.primary)
                if (eff == "apfs") Text("Experimental. The app can only read APFS, so add files to this volume on a Mac, and check it there with Disk Utility first.", style = MaterialTheme.typography.bodySmall, color = cs.primary)
                if (eff != "raw") OutlinedTextField(label, { label = it }, label = { Text("Volume name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        }
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Mount after finishing")
                    Text("Needs kernel support. Otherwise use Browse (no mount).", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
                Switch(mount, { mount = it })
            }
        }
        err?.let { Text(it, color = cs.error) }
        Button(
            onClick = {
                when (mode) {
                    1 -> { err = if (existingFile.isBlank()) "Choose an image first" else null; if (err == null) confirm = true }
                    2 -> {
                        err = when { source.isBlank() -> "Choose the folder to pack"; name.isBlank() -> "Enter a file name"; else -> null }
                        if (err == null) onCreate(folder.trimEnd('/') + "/" + name.trim(), 0L, "hfsplus", label, mount, 2, source)
                    }
                    else -> {
                        val v = size.toDoubleOrNull()
                        val bytes = if (v == null) 0L else ((v * (if (gb) 1073741824.0 else 1048576.0)).toLong() / 32768) * 32768
                        err = when { name.isBlank() -> "Enter a file name"; bytes < 8L shl 20 -> "Minimum size is 8 MB"; else -> null }
                        if (err == null) onCreate(folder.trimEnd('/') + "/" + name.trim(), bytes, fs, label, mount, 0, "")
                    }
                }
            },
            modifier = Modifier.fillMaxWidth().height(56.dp).pop()
        ) { Text(listOf("Create image", "Format image", "Pack folder into image")[mode]) }
    }
    if (confirm) CleanDialog(Ic.Delete, cs.error, "Erase this image?", { confirm = false }, "Format", cs.error, {
        confirm = false; onCreate(existingFile, 0L, fs, label, mount, 1, "")
    }) { Text(existingFile.substringAfterLast('/') + " will be erased and formatted as " + (types.firstOrNull { it.first == fs }?.second ?: fs) + ".") }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UsbScreen(
    file: String, onFile: (String) -> Unit, status: Pair<String, Boolean>?, diag: String,
    onStart: (Boolean, Boolean, String) -> Unit, onStop: () -> Unit, onDiag: () -> Unit, onCopy: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var rw by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf("auto") }
    var cd by remember(file) { mutableStateOf(file.endsWith(".iso", true)) }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp, 4.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(color = if (status != null) cs.primaryContainer else cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(Ic.Usb, if (status != null) Hue.Green else Hue.Blue)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (status != null) "Sharing over USB" else "Not sharing", style = MaterialTheme.typography.titleMedium)
                        Text(status?.first?.substringAfterLast('/') ?: "Plug in the cable, then start sharing", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    status?.let { Pill(if (it.second) "Read-only" else "Read-write", cs.surface, cs.onSurface) }
                }
                if (status != null) { Spacer(Modifier.height(12.dp)); FilledTonalButton(onStop) { Text("Disconnect USB") } }
            }
        }
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                PathField(file, "Image", true, onChange = onFile)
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
                Text("USB method", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("auto" to "Auto", "setprop" to "setprop", "configfs" to "configfs", "legacy" to "Legacy").forEach { (id, t) ->
                        PopChip(mode == id, { mode = id }, { Text(t) })
                    }
                }
                if (rw) Text(
                    "Before unplugging: eject the drive on the PC and wait until it says it's safe. Pulling the cable during a write can corrupt files. NTFS copes with this better than exFAT or FAT32.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
                )
                Button({ onStart(!rw, cd, mode) }, enabled = file.isNotBlank() && status == null, modifier = Modifier.fillMaxWidth().height(56.dp).pop()) { Text("Start sharing") }
                OutlinedButton(onDiag, modifier = Modifier.fillMaxWidth()) { Text("Run diagnostics") }
            }
        }
        if (diag.isNotEmpty()) Surface(color = cs.surfaceContainer, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                SelectionContainer { Text(diag, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                TextButton(onCopy) { Text("Copy") }
            }
        }
        Text(
            "Needs root and a kernel with USB mass-storage support. File transfer (MTP) is switched off while sharing, and Android may reset this if you replug the cable or change the USB mode. If the computer shows no drive, set the phone's USB mode to charging only, then start sharing again.",
            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp)
        )
    }
}
