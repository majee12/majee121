package com.example.imgmounter

import android.os.Environment
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// High Sierra and older. Big Sur and newer is kept apart, so changes to one can't break the other.

private const val HS_CATALOG = "https://swscan.apple.com/content/catalogs/others/" +
    "index-10.13-10.12-10.11-10.10-10.9-mountainlion-lion-snowleopard-leopard.merged-1.sucatalog"

/** What an offline High Sierra installer is put together from. */
private val HS_FILES = listOf(
    "InstallAssistantAuto.pkg", "InstallESDDmg.pkg", "BaseSystem.dmg", "BaseSystem.chunklist",
    "InstallInfo.plist", "AppleDiagnostics.dmg", "AppleDiagnostics.chunklist"
)

class MacFile(val name: String, val url: String, val size: Long, val sha1: String?)
class MacOld(val version: String, val build: String, val files: List<MacFile>) {
    val size get() = files.sumOf { it.size }
}

private fun text(url: String): String {
    val c = URL(url.replace("http://", "https://")).openConnection() as HttpURLConnection
    c.connectTimeout = 15000; c.readTimeout = 60000
    if (c.responseCode != 200) throw IOException("Apple answered ${c.responseCode}")
    return c.inputStream.bufferedReader().use { it.readText() }
}

/** The newest High Sierra in Apple's software update catalog. */
suspend fun findHighSierra(): MacOld = withContext(Dispatchers.IO) {
    val products = Regex("<key>\\d{3}-\\d{4,6}</key>\\s*<dict>").split(text(HS_CATALOG)).drop(1)
    val dict = Regex("<dict>((?:(?!<dict>|</dict>).)*?)</dict>", RegexOption.DOT_MATCHES_ALL)
    val found = products.filter { "/InstallESDDmg.pkg</string>" in it }.mapNotNull { p ->
        val files = dict.findAll(p).mapNotNull { m ->
            val body = m.groupValues[1]
            val url = Regex("<key>URL</key>\\s*<string>([^<]+)</string>").find(body)?.groupValues?.get(1) ?: return@mapNotNull null
            val name = url.substringAfterLast('/')
            if (name !in HS_FILES) return@mapNotNull null
            val size = Regex("<key>Size</key>\\s*<integer>(\\d+)").find(body)?.groupValues?.get(1)?.toLong() ?: 0L
            val sha1 = Regex("<key>Digest</key>\\s*<string>([0-9a-fA-F]{40})</string>").find(body)?.groupValues?.get(1)
            MacFile(name, url.replace("http://", "https://"), size, sha1)
        }.toList().distinctBy { it.name }
        if (files.size != HS_FILES.size) return@mapNotNull null
        val dist = Regex("<key>English</key>\\s*<string>([^<]+\\.dist)").find(p)?.groupValues?.get(1) ?: return@mapNotNull null
        val info = try { text(dist) } catch (e: IOException) { return@mapNotNull null }
        fun value(key: String) = Regex("<key>$key</key>\\s*<string>([^<]+)").find(info)?.groupValues?.get(1) ?: ""
        if (!value("VERSION").startsWith("10.13")) null else MacOld(value("VERSION"), value("BUILD"), files)
    }
    found.maxWithOrNull(compareBy<MacOld> { it.version }.thenBy { it.build.length }.thenBy { it.build })
        ?: throw IOException("High Sierra isn't listed in Apple's catalog right now")
}

private fun folder(r: MacOld) =
    File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "macOS-${r.version}-${r.build}")

private fun complete(f: File, size: Long) =
    f.isFile && f.length() == size && !File(f.path + ".aria2").exists() && !File(f.path + ".seq").exists()

private fun startDownloads(r: MacOld): String = try {
    val dir = folder(r)
    val missing = r.files.filterNot { complete(File(dir, it.name), it.size) }
    if (!dir.isDirectory && !dir.mkdirs() || !dir.canWrite()) "Allow file access for the app, then try again"
    else if (missing.isEmpty()) "All files are downloaded. Tap Verify."
    else if (dir.usableSpace < missing.sumOf { it.size }) "Could not start: free up ${human(missing.sumOf { it.size })} first"
    else {
        missing.forEach { Downloads.add(it.url, File(dir, it.name), "High Sierra: ${it.name}", it.size) }
        "Downloading ${missing.size} files. When they finish, tap Verify."
    }
} catch (e: Exception) { "Could not start the download: ${e.message}" }

/** Checks a .dmg against Apple's chunklist: a SHA-256 for every piece of the file. */
private fun matchesChunklist(dmg: File, list: File, read: (Long) -> Unit): Boolean {
    val bytes = list.readBytes()
    if (bytes.size < 36 || String(bytes, 0, 4, Charsets.US_ASCII) != "CNKL") return false
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val count = b.getLong(12)
    var at = b.getLong(20).toInt()
    if (count <= 0 || at < 36 || at + count * 36 > bytes.size) return false
    var total = 0L
    DataInputStream(dmg.inputStream().buffered(1 shl 20)).use { input ->
        repeat(count.toInt()) {
            val length = b.getInt(at)
            if (length <= 0 || length > (64 shl 20)) return false
            val data = ByteArray(length)
            try { input.readFully(data) } catch (e: IOException) { return false }
            val hash = MessageDigest.getInstance("SHA-256").digest(data)
            if (!hash.indices.all { hash[it] == bytes[at + 4 + it] }) return false
            at += 36; total += length; read(length.toLong())
        }
    }
    return total == dmg.length()
}

private suspend fun verify(r: MacOld, progress: (Float, String) -> Unit): String = withContext(Dispatchers.IO) {
    val dir = folder(r)
    val missing = r.files.filterNot { complete(File(dir, it.name), it.size) }
    if (missing.isNotEmpty()) return@withContext "Not ready: ${missing.joinToString { it.name }} still missing"
    var done = 0L
    val total = r.size.coerceAtLeast(1)
    fun tick(n: Long, name: String) { done += n; Live.bytes(done); progress(done.toFloat() / total, name) }
    for (f in r.files) {
        val file = File(dir, f.name)
        Live.add(f.name)
        val list = r.files.firstOrNull { it.name == f.name.removeSuffix(".dmg") + ".chunklist" }
        val ok = if (f.name.endsWith(".dmg") && list != null) matchesChunklist(file, File(dir, list.name)) { tick(it, f.name) }
        else {
            val hash = MessageDigest.getInstance("SHA-1")
            file.inputStream().use { input ->
                val buf = ByteArray(1 shl 20)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    hash.update(buf, 0, n); tick(n.toLong(), f.name)
                }
            }
            // Apple doesn't publish a checksum for every file; then the exact size is all there is to check.
            f.sha1 == null || hash.digest().joinToString("") { "%02x".format(it) }.equals(f.sha1, ignoreCase = true)
        }
        if (!ok) { file.delete(); return@withContext "Failed: ${f.name} is damaged and was deleted. Tap Download again" }
    }
    "High Sierra files verified"
}

@Composable
fun MacSetupCard() {
    var newer by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("macOS installer", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PopChip(!newer, { newer = false }, { Text("High Sierra & older") })
                PopChip(newer, { newer = true }, { Text("Big Sur & newer") })
            }
            Text(
                if (newer) "You can download the installer here. Writing it to a drive comes later."
                else "Step 1 of the High Sierra installer: get and check Apple's files. Writing the drive comes next.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
    if (newer) MacInstallerCard() else HighSierraCard()
}

@Composable
private fun HighSierraCard() {
    val scope = rememberCoroutineScope()
    var release by remember { mutableStateOf<MacOld?>(null) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var frac by remember { mutableFloatStateOf(-1f) }
    var file by remember { mutableStateOf("") }
    var drives by remember { mutableStateOf<List<UsbBlock>>(emptyList()) }
    var drive by remember { mutableStateOf<UsbBlock?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(refresh) { drive = null; drives = usbBlocks() }

    fun find() {
        busy = true; status = ""
        scope.launch {
            try { release = findHighSierra() }
            catch (e: Exception) { status = "Could not load Apple's catalog: ${e.message}" }
            finally { busy = false }
        }
    }

    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Button({ find() }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Find High Sierra") }
            release?.let { r ->
                Text("macOS High Sierra ${r.version} (${r.build}) · ${human(r.size)}")
                Button({ status = startDownloads(r) }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Download") }
                OutlinedButton({
                    busy = true; status = ""; frac = 0f; Live.clear()
                    scope.launch {
                        try { status = verify(r) { f, name -> frac = f; file = name }; Outcome.message = status }
                        catch (e: Exception) { status = "Could not verify: ${e.message}" }
                        finally { busy = false; frac = -1f }
                    }
                }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Verify") }
                Text("Saved in Download/macOS-${r.version}-${r.build}", style = MaterialTheme.typography.bodySmall)
            }
            if (busy && frac >= 0f) OperationScreen("Verifying…", listOf("Verify"), 0, file, frac, onCancel = null)
            else if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotEmpty()) Text(status)
        }
    }
    DownloadsCard(installers = true)

    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Installer drive", style = MaterialTheme.typography.titleMedium)
            if (drives.isEmpty()) Text("No USB drive found. Connect one of 16 GB or more and tap Refresh.", style = MaterialTheme.typography.bodySmall)
            drives.forEach { d ->
                Row(Modifier.fillMaxWidth().clickable { drive = d }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(drive == d, { drive = d })
                    Text(d.title)
                }
            }
            OutlinedButton({ refresh++ }) { Text("Refresh") }
            drive?.let { Text("Writing will erase everything on ${it.title}.", color = MaterialTheme.colorScheme.error) }
            Button({}, Modifier.fillMaxWidth(), enabled = false) { Text("Write boot volume (next step)") }
        }
    }
}
