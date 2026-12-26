package com.example.imgmounter

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
    }

    fun save() {
        store?.edit()?.putString("theme", theme)?.putBoolean("dynamic", dynamicColor)?.putBoolean("black", black)
            ?.putBoolean("hidden", showHidden)?.putBoolean("folders_first", foldersFirst)?.putString("sort_key", sortKey)?.putBoolean("sort_desc", sortDesc)
            ?.putBoolean("folder_sizes_v2", folderSizes)?.putBoolean("writable", writable)
            ?.putBoolean("keep_running", keepRunning)?.apply()
    }
}

@Composable
private fun Toggle(title: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Switch(on, { set(it); Prefs.save() })
    }
}

@Composable
fun SettingsDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Settings") },
        confirmButton = { TextButton(onClose) { Text("Done") } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Theme", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("system", "light", "dark").forEach {
                        PopChip(Prefs.theme == it, { Prefs.theme = it; Prefs.save() }, { Text(it.replaceFirstChar(Char::uppercase)) })
                    }
                }
                Toggle("Wallpaper colors (Android 12+)", Prefs.dynamicColor) { Prefs.dynamicColor = it }
                Toggle("Pure black in dark theme", Prefs.black) { Prefs.black = it }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("Files", style = MaterialTheme.typography.titleSmall)
                Toggle("Show hidden files", Prefs.showHidden) { Prefs.showHidden = it }
                Toggle("Folders first", Prefs.foldersFirst) { Prefs.foldersFirst = it }
                Toggle("Calculate folder sizes", Prefs.folderSizes) { Prefs.folderSizes = it }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("Mounting", style = MaterialTheme.typography.titleSmall)
                Toggle("Mount read-write by default", Prefs.writable) { Prefs.writable = it }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("Background", style = MaterialTheme.typography.titleSmall)
                Toggle("Always keep running (persistent notification)", Prefs.keepRunning) {
                    Prefs.keepRunning = it
                    if (it) Background.startService(ctx)
                }
                Text("Long jobs always show a notification while they run.", style = MaterialTheme.typography.bodySmall)
                // Read again each time the dialog is rebuilt, for after the system prompt.
                if (Background.batteryUnrestricted(ctx)) Text("Battery use is unrestricted.", style = MaterialTheme.typography.bodySmall)
                else OutlinedButton({ Background.askBattery(ctx); onClose() }) { Text("Allow unrestricted battery use") }
            }
        }
    )
}
