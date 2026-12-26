package com.example.imgmounter

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MacRelease(val version: String, val build: String, val date: String, val size: Long, val url: String)

/** Channel name to the suffix in Apple's catalog address. */
private val CHANNELS = listOf("Public release" to "", "Public beta" to "beta", "Developer beta" to "seed", "AppleSeed" to "customerseed")

private const val TAIL = "-15-14-13-12-10.16-10.15-10.14-10.13-10.12-10.11-10.10-10.9-mountainlion-lion-snowleopard-leopard.merged-1.sucatalog"

private fun fetch(url: String): String {
    val c = URL(url).openConnection() as HttpURLConnection
    c.connectTimeout = 15000; c.readTimeout = 60000
    if (c.responseCode != 200) throw IOException("Apple answered ${c.responseCode}")
    return c.inputStream.bufferedReader().use { it.readText() }
}

/** The full installers (macOS 11 and later) listed in one catalog. */
private fun catalog(url: String): List<MacRelease> {
    val text = fetch(url)
    val products = Regex("<key>\\d{3}-\\d{4,6}</key>\\s*<dict>").split(text).drop(1)
    return products.mapNotNull { p ->
        val pkg = Regex("<dict>(?:(?!</dict>).)*?<string>(https?://[^<]*/InstallAssistant\\.pkg)</string>(?:(?!</dict>).)*?</dict>", RegexOption.DOT_MATCHES_ALL)
            .find(p) ?: return@mapNotNull null
        val size = Regex("<key>Size</key>\\s*<integer>(\\d+)").find(pkg.value)?.groupValues?.get(1)?.toLong() ?: 0L
        val dist = Regex("<key>English</key>\\s*<string>([^<]+\\.dist)").find(p)?.groupValues?.get(1) ?: return@mapNotNull null
        val info = try { fetch(dist) } catch (e: IOException) { return@mapNotNull null }
        fun value(key: String) = Regex("<key>$key</key>\\s*<string>([^<]+)").find(info)?.groupValues?.get(1) ?: "?"
        val date = Regex("<key>PostDate</key>\\s*<date>([^T<]+)").find(p)?.groupValues?.get(1) ?: ""
        MacRelease(value("VERSION"), value("BUILD"), date, size, pkg.groupValues[1])
    }
}

/** A channel's installers, newest first. Beta channels leave out what is already public. */
private suspend fun macReleases(suffix: String): List<MacRelease> = withContext(Dispatchers.IO) {
    fun load(s: String): List<MacRelease> {
        val base = "https://swscan.apple.com/content/catalogs/others/index-"
        val main = catalog(base + (if (s.isEmpty()) "26" else "26$s-26") + TAIL)
        // The macOS 27 catalog address is a guess from Apple's pattern, so a failure is ignored.
        val next = try { catalog(base + (if (s.isEmpty()) "27-26" else "27$s-27-26") + TAIL) } catch (e: IOException) { emptyList() }
        return (main + next).distinctBy { it.url }
    }
    val all = load(suffix)
    val public = if (suffix.isEmpty()) emptySet() else load("").map { it.url }.toSet()
    all.filter { it.url !in public }.sortedByDescending { it.date }
}

private fun download(ctx: Context, r: MacRelease): String = try {
    val name = "InstallAssistant-${r.version}-${r.build}.pkg"
    val request = DownloadManager.Request(Uri.parse(r.url.replace("http://", "https://")))
        .setTitle("macOS ${r.version} (${r.build})")
        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
    (ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
    "Downloading $name to Downloads. See the notification for progress."
} catch (e: Exception) { "Could not start the download: ${e.message}" }

@Composable
fun MacInstallerCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var channel by remember { mutableIntStateOf(0) }
    var list by remember { mutableStateOf<List<MacRelease>>(emptyList()) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Download macOS installer", style = MaterialTheme.typography.titleMedium)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CHANNELS.forEachIndexed { i, c -> PopChip(channel == i, { if (!busy) { channel = i; list = emptyList(); status = "" } }, { Text(c.first) }) }
            }
            Button({
                busy = true; status = ""; list = emptyList()
                scope.launch {
                    try {
                        list = macReleases(CHANNELS[channel].second)
                        if (list.isEmpty()) status = "Nothing in this channel right now."
                    } catch (e: Exception) { status = "Could not load the list: ${e.message}" }
                    finally { busy = false }
                }
            }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Show installers") }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotEmpty()) Text(status)
            list.forEach { r ->
                OutlinedButton({ status = download(ctx, r) }, Modifier.fillMaxWidth()) {
                    Text("macOS ${r.version} (${r.build})\n${r.date}  ${human(r.size)}")
                }
            }
            Text("Full installers for macOS 11 and later, from Apple. Opening the .pkg and making a bootable installer needs a Mac.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}
