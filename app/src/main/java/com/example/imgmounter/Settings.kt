package com.example.imgmounter

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** User settings. Compose state, so the interface updates as soon as one changes. */
object Prefs {
    private var store: SharedPreferences? = null
    var theme by mutableStateOf("system")   // system, light, dark
    var dynamicColor by mutableStateOf(false)
    var black by mutableStateOf(false)
    var showHidden by mutableStateOf(true)
    var foldersFirst by mutableStateOf(true)
    var sortKey by mutableStateOf("name")
    var sortDesc by mutableStateOf(false)
    var folderSizes by mutableStateOf(true)
    var writable by mutableStateOf(false)
    var keepRunning by mutableStateOf(false)
    var panelLook by mutableStateOf("signal")
    var bubbleLook by mutableStateOf("signal")
    var bubbleSize by mutableStateOf(1)     // small, normal, large
    var bubbleOpacity by mutableStateOf(1f)
    var iconStyle by mutableStateOf("circle")
    var iconScale by mutableStateOf(1f)

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        store = p
        theme = p.getString("theme", "system") ?: "system"
        dynamicColor = p.getBoolean("dynamic", false)
        black = p.getBoolean("black", false)
        showHidden = p.getBoolean("hidden", true)
        foldersFirst = p.getBoolean("folders_first", true)
        val oldSize = p.getBoolean("sort_size", false)
        sortKey = p.getString("sort_key", null) ?: if (oldSize) "size" else "name"
        sortDesc = p.getBoolean("sort_desc", oldSize)
        folderSizes = p.getBoolean("folder_sizes_v2", true)
        writable = p.getBoolean("writable", false)
        keepRunning = p.getBoolean("keep_running", false)
        panelLook = p.getString("panel_look", "signal") ?: "signal"
        bubbleLook = p.getString("bubble_look", "signal") ?: "signal"
        bubbleSize = p.getInt("bubble_size", 1)
        bubbleOpacity = p.getFloat("bubble_opacity", 1f)
        iconStyle = p.getString("icon_style", "circle") ?: "circle"
        iconScale = p.getFloat("icon_scale", 1f)
    }

    fun save() {
        store?.edit()?.putString("theme", theme)?.putBoolean("dynamic", dynamicColor)?.putBoolean("black", black)
            ?.putBoolean("hidden", showHidden)?.putBoolean("folders_first", foldersFirst)?.putString("sort_key", sortKey)?.putBoolean("sort_desc", sortDesc)
            ?.putBoolean("folder_sizes_v2", folderSizes)?.putBoolean("writable", writable)
            ?.putBoolean("keep_running", keepRunning)?.putString("panel_look", panelLook)?.putString("bubble_look", bubbleLook)
            ?.putInt("bubble_size", bubbleSize)?.putFloat("bubble_opacity", bubbleOpacity)?.putString("icon_style", iconStyle)?.putFloat("icon_scale", iconScale)?.apply()
    }
}

@Composable
private fun Toggle(title: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Switch(on, { set(it); Prefs.save() })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LookChips(chosen: String, set: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LOOK_CHOICES.forEach { (id, name) -> PopChip(chosen == id, { set(id); Prefs.save() }, { Text(name) }) }
    }
}

@Composable
private fun LookSettings() {
    Text("Progress bar", style = MaterialTheme.typography.titleSmall)
    LookChips(Prefs.panelLook) { Prefs.panelLook = it }
    SignalPanel(0.62f, Modifier.padding(vertical = 8.dp))
    Text("Floating bar", style = MaterialTheme.typography.titleSmall)
    LookChips(Prefs.bubbleLook) { Prefs.bubbleLook = it }
    // A coloured backing shows how see-through the chosen look is.
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.medium, modifier = Modifier.padding(vertical = 8.dp)) {
        Box(Modifier.padding(10.dp)) { SignalBubble("Applying Windows", "42 MB/s · install.wim", 0.62f, false) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("Small", "Normal", "Large").forEachIndexed { i, name ->
            PopChip(Prefs.bubbleSize == i, { Prefs.bubbleSize = i; Prefs.save() }, { Text(name) })
        }
    }
    Text("Floating bar background: ${(Prefs.bubbleOpacity * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
    Slider(Prefs.bubbleOpacity, { Prefs.bubbleOpacity = it }, valueRange = 0.2f..1f, onValueChangeFinished = { Prefs.save() })
}

/** A card in a group: round corners at the ends of the group, nearly square between neighbours. */
@Composable
private fun SettingCard(
    icon: ImageVector, title: String, subtitle: String, first: Boolean = false, last: Boolean = false,
    onClick: (() -> Unit)? = null, trailing: @Composable () -> Unit = {}, below: @Composable ColumnScope.() -> Unit = {}
) {
    val top = if (first) 28.dp else 6.dp
    val bottom = if (last) 28.dp else 6.dp
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(top, top, bottom, bottom),
        modifier = Modifier.fillMaxWidth().padding(bottom = if (last) 14.dp else 3.dp)
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                IconTile(icon, MaterialTheme.colorScheme.primary, 38.dp)
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                trailing()
            }
            below()
        }
    }
}

@Composable
private fun SwitchCard(icon: ImageVector, title: String, subtitle: String, on: Boolean, first: Boolean = false, last: Boolean = false, set: (Boolean) -> Unit) {
    SettingCard(icon, title, subtitle, first, last, onClick = { set(!on); Prefs.save() }, trailing = { Switch(on, { set(it); Prefs.save() }) })
}

@Composable
private fun Value(text: String) = Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    var themeMenu by remember { mutableStateOf(false) }
    var looks by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                IconButton(onClose, Modifier.padding(top = 8.dp)) { Icon(Ic.Close, "Close settings") }
                Text("Settings", style = MaterialTheme.typography.displayMedium, modifier = Modifier.padding(top = 24.dp, bottom = 20.dp))

                SettingCard(Ic.Palette, "Theme", "Choose the app theme mode.", first = true, onClick = { themeMenu = true }, trailing = {
                    Box {
                        Value(Prefs.theme.replaceFirstChar(Char::uppercase))
                        DropdownMenu(themeMenu, { themeMenu = false }) {
                            listOf("system", "light", "dark").forEach {
                                DropdownMenuItem({ Text(it.replaceFirstChar(Char::uppercase)) }, { Prefs.theme = it; Prefs.save(); themeMenu = false })
                            }
                        }
                    }
                })
                SwitchCard(Ic.Photo, "Wallpaper colors", "Material You, on Android 12 and newer.", Prefs.dynamicColor) { Prefs.dynamicColor = it }
                SettingCard(Ic.Apps, "Icon style", "How icons look throughout the app.") {
                    FlowRow(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ICON_STYLES.forEach { (id, name) ->
                            Column(Modifier.clickable { Prefs.iconStyle = id; Prefs.save() }.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                IconTile(Ic.Folder, Hue.Blue, 40.dp, id)
                                Text(name, style = MaterialTheme.typography.labelMedium,
                                    color = if (Prefs.iconStyle == id) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontWeight = if (Prefs.iconStyle == id) FontWeight.Bold else FontWeight.Normal)
                            }
                        }
                    }
                }
                SettingCard(Ic.Apps, "Icon size", "Makes icons smaller or bigger throughout the app.") {
                    FlowRow(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ICON_SIZES.forEach { (scale, name) ->
                            PopChip(Prefs.iconScale == scale, { Prefs.iconScale = scale; Prefs.save() }, { Text(name) })
                        }
                    }
                }
                SwitchCard(Ic.Disc, "Pure black", "True black in the dark theme.", Prefs.black) { Prefs.black = it }
                SettingCard(Ic.Apps, "Progress looks", "Progress bar and floating bar style.", last = true, onClick = { looks = !looks },
                    trailing = { Value(if (looks) "Hide" else "Show") }) {
                    if (looks) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) { LookSettings() }
                }

                SwitchCard(Ic.File, "Show hidden files", "Files whose names start with a dot.", Prefs.showHidden, first = true) { Prefs.showHidden = it }
                SwitchCard(Ic.Folder, "Folders first", "List folders above files.", Prefs.foldersFirst) { Prefs.foldersFirst = it }
                SwitchCard(Ic.Sort, "Folder sizes", "Calculate and show how big folders are.", Prefs.folderSizes, last = true) { Prefs.folderSizes = it }

                SwitchCard(Ic.Disc, "Mount read-write", "Allow writing to mounted images by default.", Prefs.writable, first = true, last = true) { Prefs.writable = it }

                SwitchCard(Ic.Play, "Always keep running", "Shows a persistent notification.", Prefs.keepRunning, first = true) {
                    Prefs.keepRunning = it
                    if (it) Background.startService(ctx)
                }
                // Read again each time the screen is rebuilt, for after the system prompt.
                val free = Background.batteryUnrestricted(ctx)
                SettingCard(Ic.Check, "Battery use", if (free) "Unrestricted." else "Tap to allow unrestricted battery use.", last = true,
                    onClick = if (free) null else ({ Background.askBattery(ctx); onClose() }))
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}
