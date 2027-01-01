package com.example.imgmounter

import android.annotation.SuppressLint
import android.content.Context
import android.os.Process as AndroidProcess
import androidx.compose.runtime.*
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

// ---------------------------------------------------------------------------------------------
// All file downloads go through here, so each one can be paused and resumed. aria2c (bundled as
// libaria2c.so) does the work; a plain single connection stands in if a build doesn't have it.
// Pausing stops the transfer and keeps the partial file; resuming carries on from it.
// ---------------------------------------------------------------------------------------------

enum class DlState { RUNNING, PAUSED, FAILED, CANCELLED }

/** [keep] downloads are listed again after the app restarts, and stay listed when they fail. */
class DlTask(val url: String, val dest: File, val title: String, val size: Long, val keep: Boolean, val headers: List<String> = emptyList()) {
    var state by mutableStateOf(DlState.RUNNING)
    var fraction by mutableFloatStateOf(-1f)
    var info by mutableStateOf("")
    /** Set once the transfer runs in this session, so downloads only restored from last time don't float. */
    var started by mutableStateOf(false)
    @Volatile var process: Process? = null
    var active = false
    @Volatile var interrupted = false
}

@SuppressLint("StaticFieldLeak") // the application context lives as long as the process
object Downloads {
    val tasks = mutableStateListOf<DlTask>()
    private lateinit var ctx: Context
    @Volatile private var ariaBroken = false

    fun init(context: Context) {
        if (::ctx.isInitialized) return
        ctx = context.applicationContext
        try {
            val saved = JSONArray(store().readText())
            for (i in 0 until saved.length()) saved.getJSONObject(i).let {
                val t = DlTask(it.getString("url"), File(it.getString("dest")), it.getString("title"), it.getLong("size"), true)
                t.state = DlState.PAUSED; t.info = "Paused"
                tasks.add(t)
            }
        } catch (_: Exception) { } // nothing saved yet
    }

    /** What the floating bar follows: background downloads, such as macOS installers. The biggest running one leads. */
    fun floating(): List<DlTask> = tasks.filter { it.keep && it.started }
        .sortedWith(compareBy<DlTask> { it.state != DlState.RUNNING }.thenByDescending { it.size })

    private fun store() = File(ctx.filesDir, "downloads.json")

    @Synchronized
    private fun save() {
        val a = JSONArray()
        tasks.toList().filter { it.keep }.forEach {
            a.put(JSONObject().put("url", it.url).put("dest", it.dest.path).put("title", it.title).put("size", it.size))
        }
        store().writeText(a.toString())
    }

    @Synchronized
    private fun register(url: String, dest: File, title: String, size: Long, keep: Boolean, headers: List<String> = emptyList()): DlTask? {
        if (tasks.any { it.dest == dest }) return null
        return DlTask(url, dest, title, size, keep, headers).also { tasks.add(it); save() }
    }

    private fun drop(t: DlTask) { tasks.remove(t); save() }

    /** A download that carries on in the background. Returns a line for the screen. */
    fun add(url: String, dest: File, title: String, size: Long): String {
        if (size > 0 && dest.length() == size && !control(dest).exists() && !sequential(dest).exists())
            return "${dest.name} is already downloaded"
        // Tapping an installer that is paused or has failed carries it on.
        tasks.firstOrNull { it.dest == dest }?.let {
            if (it.state == DlState.RUNNING) return "Already downloading. Progress is shown below."
            resume(it)
            return "Resuming ${dest.name}"
        }
        val t = register(url, dest, title, size, true) ?: return "Already downloading. Progress is shown below."
        start(t)
        return "Downloading ${dest.name}. Pause or resume it under Downloads."
    }

    private fun start(t: DlTask) {
        t.state = DlState.RUNNING; t.started = true
        Background.scope.launch {
            Background.working(ctx) { withContext(Dispatchers.IO) { try { transfer(t, { false }) } catch (_: IOException) { } } }
        }
    }

    /**
     * Downloads to [dest] and returns when it is complete, waiting while the user has it paused.
     * Blocks, so call it off the main thread.
     */
    fun fetch(
        url: String, dest: File, title: String, cancel: () -> Boolean = { false }, progress: (Float) -> Unit = {},
        headers: List<String> = emptyList()
    ) {
        val t = register(url, dest, title, 0, false, headers) ?: throw IOException("$title is already downloading")
        transfer(t, cancel, progress)
    }

    @Synchronized
    fun pause(t: DlTask) {
        if (t.state != DlState.RUNNING) return
        t.state = DlState.PAUSED; t.info = "Paused"; t.interrupted = true
        t.process?.destroy()
    }

    @Synchronized
    fun resume(t: DlTask) {
        t.state = DlState.RUNNING; t.info = ""
        if (t.keep && !t.active) { t.active = true; start(t) }
    }

    @Synchronized
    fun cancel(t: DlTask) {
        t.state = DlState.CANCELLED; t.interrupted = true
        t.process?.destroy()
        if (!t.active) { delete(t.dest); drop(t) }
    }

    private fun control(f: File) = File(f.path + ".aria2")
    private fun sequential(f: File) = File(f.path + ".seq")
    private fun delete(f: File) { f.delete(); control(f).delete(); sequential(f).delete() }

    private fun transfer(t: DlTask, cancel: () -> Boolean, progress: (Float) -> Unit = {}) {
        synchronized(this) { t.active = true }
        try {
            while (true) {
                if (t.state == DlState.CANCELLED || cancel()) {
                    delete(t.dest); drop(t); throw IOException("Cancelled")
                }
                if (t.state == DlState.PAUSED) {
                    // A background download gives up its thread; resume() starts another.
                    synchronized(this) { if (t.keep && t.state == DlState.PAUSED) { t.active = false; return } }
                    Thread.sleep(200)
                    continue
                }
                t.dest.parentFile?.mkdirs()
                val aria = File(ctx.applicationInfo.nativeLibraryDir, "libaria2c.so")
                synchronized(this) { t.interrupted = t.state != DlState.RUNNING }
                val stop = { t.interrupted || cancel() }
                val done = if (!ariaBroken && aria.canExecute()) {
                    try { withAria(aria, t, stop, progress) } catch (e: IOException) {
                        // This build's aria2 can't start its TLS library: use the built-in downloader instead.
                        if ("OSSL_PROVIDER" !in e.message.orEmpty()) throw e
                        ariaBroken = true; t.process = null; false
                    }
                } else plain(t, stop, progress)
                if (!done) continue
                if (t.size > 0 && t.dest.length() != t.size) { delete(t.dest); throw IOException("The file has the wrong size") }
                drop(t)
                return
            }
        } catch (e: IOException) {
            if (t.state != DlState.CANCELLED && t.keep) { t.state = DlState.FAILED; t.info = "Failed: ${e.message}" }
            else if (tasks.contains(t)) drop(t)
            throw e
        } finally { synchronized(this) { if (t.state != DlState.RUNNING || !t.keep) t.active = false } }
    }

    /** True when finished, false when stopped by pause or cancel. */
    private fun withAria(aria: File, t: DlTask, stop: () -> Boolean, progress: (Float) -> Unit): Boolean {
        // A file without aria2's control file may have holes or be stale, unless the plain downloader wrote it.
        if (t.dest.exists() && !control(t.dest).exists() && !sequential(t.dest).exists()) t.dest.delete()
        val command = listOf(
            aria.path, "--dir=" + t.dest.parent, "--out=" + t.dest.name, "--continue=true", "--allow-overwrite=true",
            "--auto-file-renaming=false", "--file-allocation=none", "--auto-save-interval=1", "--summary-interval=1",
            "--max-connection-per-server=8", "--split=8", "--min-split-size=1M", "--max-tries=5", "--retry-wait=3",
            "--enable-color=false", "--ca-certificate=" + certificates().path,
            "--stop-with-process=" + AndroidProcess.myPid()
        ) + t.headers.map { if (it.startsWith("User-Agent: ")) "--user-agent=" + it.substringAfter(": ") else "--header=$it" } + t.url
        val p = ProcessBuilder(command).redirectErrorStream(true).start()
        synchronized(this) { t.process = p; if (stop()) p.destroy() }
        val status = Regex("""\[#\w+ (\S+?)/(\S+?)\((\d+)%\).*?DL:([^\s\]]+)""")
        var error = ""
        try {
            p.inputStream.bufferedReader().use { out ->
                while (true) {
                    val line = out.readLine() ?: break
                    if (stop()) p.destroy()
                    status.find(line)?.destructured?.let { (got, total, percent, speed) ->
                        t.fraction = percent.toInt() / 100f; t.info = "$got of $total · $speed/s"; progress(t.fraction)
                    }
                    if ("errorCode=" in line || "Exception:" in line) error = line.substringAfter("] ").take(200)
                }
            }
        } catch (e: IOException) { if (!stop()) throw e } // destroy() closes the stream under the reader
        val code = p.waitFor()
        t.process = null
        if (stop()) return false
        if (code != 0) throw IOException(error.ifEmpty { "aria2 stopped with code $code" })
        sequential(t.dest).delete()
        return true
    }

    private fun plain(t: DlTask, stop: () -> Boolean, progress: (Float) -> Unit): Boolean {
        // Only a file this function wrote front to back can be continued by its length.
        if (control(t.dest).exists() || !sequential(t.dest).exists()) delete(t.dest)
        sequential(t.dest).createNewFile()
        var have = t.dest.length()
        val c = URL(t.url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000
        c.setRequestProperty("User-Agent", "ImgMounter")
        t.headers.forEach { c.setRequestProperty(it.substringBefore(": "), it.substringAfter(": ")) }
        if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
        val code = c.responseCode
        if (code == 416) { t.dest.delete(); c.disconnect(); return false }
        if (code != 200 && code != 206) throw IOException("The server answered $code")
        if (code == 200) have = 0
        val length = c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
        val total = if (length < 0) -1L else have + length
        c.inputStream.use { input ->
            FileOutputStream(t.dest, code == 206).use { out ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    if (stop()) return false
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n); have += n
                    if (total > 0) { t.fraction = have.toFloat() / total; t.info = "${human(have)} of ${human(total)}"; progress(t.fraction) }
                }
            }
        }
        if (total > 0 && have < total) throw IOException("The connection closed early")
        sequential(t.dest).delete()
        return true
    }

    /** aria2's TLS library can't read Android's certificate store, so the system certificates go in one file. */
    @Synchronized
    private fun certificates(): File {
        val f = File(ctx.cacheDir, "cacert.pem")
        val keys = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        val pem = StringBuilder()
        for (alias in keys.aliases()) {
            if (!alias.startsWith("system:")) continue
            val der = keys.getCertificate(alias)?.encoded ?: continue
            pem.append("-----BEGIN CERTIFICATE-----\n")
                .append(android.util.Base64.encodeToString(der, android.util.Base64.DEFAULT))
                .append("-----END CERTIFICATE-----\n")
        }
        f.writeText(pem.toString())
        return f
    }
}
