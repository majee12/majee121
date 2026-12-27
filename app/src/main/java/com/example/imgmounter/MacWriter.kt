package com.example.imgmounter

import android.os.Environment
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Builds an offline installer: Apple's BaseSystem volume, grown, with the installer app added.

private val APP_NAME = Regex("Install [^/]+\\.app")
private const val GPT_HFS = "48465300-0000-11AA-AA11-00306543ECAC"

private fun downloads() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

/** A finished download folder, found on the phone so that no internet is needed. */
private fun sourceFolder(): File? = downloads().listFiles()?.filter { d ->
    d.name.startsWith("macOS-10.13") && HS_FILES.all { File(d, it).isFile && !File(d, "$it.aria2").exists() && !File(d, "$it.seq").exists() }
}?.maxByOrNull { it.name }

/** Reads an "odc" cpio archive, saving the installer app's files and listing them for hfsedit. */
private fun unpackApp(cpio: File, into: File, lines: MutableList<String>): String? {
    var app: String? = null
    DataInputStream(cpio.inputStream().buffered(1 shl 20)).use { input ->
        val buf = ByteArray(1 shl 16)
        var n = 0
        while (true) {
            val h = ByteArray(76).also { input.readFully(it) }.toString(Charsets.US_ASCII)
            if (!h.startsWith("070707")) throw IOException("unexpected archive format in the installer")
            val mode = h.substring(18, 24).toInt(8)
            val nameBytes = ByteArray(h.substring(59, 65).toInt(8)).also { input.readFully(it) }
            val name = String(nameBytes, 0, nameBytes.size - 1, Charsets.UTF_8)
            var size = h.substring(65, 76).toLong(8)
            if (name == "TRAILER!!!") break
            val match = APP_NAME.find(name)
            if (match != null && app == null) app = match.value
            val path = if (match != null) "/" + name.substring(match.range.first) else null
            val type = mode and 61440            // S_IFMT
            val perms = mode and 4095
            var out: OutputStream? = null
            var link: ByteArrayOutputStream? = null
            if (path != null) when (type) {
                16384 -> lines.add("D\t$path\t$perms")
                32768 -> {
                    val f = File(into, "f${n++}")
                    out = f.outputStream()
                    lines.add("F\t$path\t${realPath(f.path)}\t$perms")
                }
                40960 -> { link = ByteArrayOutputStream(); out = link }
            }
            while (size > 0) {
                val r = minOf(size, buf.size.toLong()).toInt()
                input.readFully(buf, 0, r)
                out?.write(buf, 0, r)
                size -= r
            }
            out?.close()
            link?.let { lines.add("L\t$path\t${it.toString("UTF-8")}") }
        }
    }
    return app
}

/** InstallInfo.plist points at a .pkg; on the drive that file is InstallESD.dmg and has no chunklist. */
private fun patchInfo(text: String): String {
    val at = text.indexOf("<key>Payload Image Info</key>")
    val end = text.indexOf("</dict>", at)
    if (at < 0 || end < 0) throw IOException("InstallInfo.plist isn't as expected")
    val part = text.substring(at, end)
        .replace(Regex("<key>(chunklistURL|chunklistid)</key>\\s*<string>[^<]*</string>\\s*"), "")
        .replace(Regex("(<key>URL</key>\\s*<string>)[^<]*"), "$1InstallESD.dmg")
        .replace(Regex("(<key>id</key>\\s*<string>)[^<]*"), "$1com.apple.dmg.InstallESD")
    return text.substring(0, at) + part + text.substring(end)
}

private suspend fun writeInstaller(
    libDir: String, src: File?, picked: File?, usb: UsbBlock?, image: String, step: (String) -> Unit
): String = withContext(Dispatchers.IO) {
    val tool = "$libDir/libhfsedit.so"
    if (!File(tool).exists()) return@withContext "Failed: this build has no HFS+ writer. Check the hfsedit log in the GitHub build"
    val work = File("/sdcard/IMGMounter/mac")
    try {
        work.deleteRecursively()
        if (!work.mkdirs()) return@withContext "Failed: could not create ${work.path}"
        val isPkgFile = picked != null && isPkg(picked.path)
        val need = if (isPkgFile) picked!!.length() * 3 + (5L shl 30) else 9L shl 30
        if (work.usableSpace < need) return@withContext "Failed: free at least ${human(need)} on the phone first"

        val sevenZip = "$libDir/lib7zz.so"
        val found = mutableListOf<String>()
        var app: String? = null
        var shared = emptyList<Pair<String, File>>()
        val baseDmg: File

        /** Unpacks the installer app from the package's Payload. */
        suspend fun unpackPackage(file: File): File? {
            val x = extract7z(sevenZip, file.path, "pkg", work.path)
            if (!x.first) throw IOException(x.second)
            val pkg = File(work, "pkg")
            val payload = pkg.walkTopDown().firstOrNull { it.isFile && it.name == "Payload" }
                ?: throw IOException("the installer package has no Payload")
            val cpio = File(work, "app.cpio")
            cpio.outputStream().buffered().use { decodePayload(payload, it) }
            app = unpackApp(cpio, work, found)
            cpio.delete(); payload.delete()
            if (app == null) throw IOException("no macOS installer app was found in the package")
            return pkg.walkTopDown().firstOrNull { it.isFile && it.name == "SharedSupport.dmg" }
        }

        /** Takes the files matching [pattern] out of a disk image or zip. */
        suspend fun take(archive: File, pattern: String, into: String): File {
            val dir = File(work, into)
            val (code, out) = Root.run(ns("${q(sevenZip)} e -y -r -o${q(realPath(dir.path))} ${q(realPath(archive.path))} ${q(pattern)} 2>&1"))
            return dir.listFiles()?.maxByOrNull { it.length() }
                ?: throw IOException("$pattern wasn't found in ${archive.name} (code $code) ${out.takeLast(200)}")
        }

        if (picked == null) {
            val dir = src ?: return@withContext "Failed: choose a .pkg or .dmg file first"
            step("Unpacking the installer app")
            unpackPackage(File(dir, "InstallAssistantAuto.pkg"))
            val info = File(work, "InstallInfo.plist").apply { writeText(patchInfo(File(dir, "InstallInfo.plist").readText())) }
            shared = listOf(
                "BaseSystem.dmg" to File(dir, "BaseSystem.dmg"), "BaseSystem.chunklist" to File(dir, "BaseSystem.chunklist"),
                "InstallESD.dmg" to File(dir, "InstallESDDmg.pkg"), "AppleDiagnostics.dmg" to File(dir, "AppleDiagnostics.dmg"),
                "AppleDiagnostics.chunklist" to File(dir, "AppleDiagnostics.chunklist"), "InstallInfo.plist" to info
            )
            baseDmg = File(dir, "BaseSystem.dmg")
        } else if (isPkgFile) {
            step("Unpacking the package. This takes a long time.")
            val support = unpackPackage(picked)
                ?: return@withContext "Failed: this package has no SharedSupport.dmg. Choose InstallAssistant.pkg (Big Sur or newer)"
            step("Finding the startup system inside SharedSupport.dmg")
            val zip = take(support, "*.zip", "zip")
            baseDmg = take(zip, "BaseSystem.dmg", "basesystem")
            zip.delete()
            shared = listOf("SharedSupport.dmg" to support)
        } else {
            if (picked.name.equals("SharedSupport.dmg", true)) return@withContext "Failed: SharedSupport.dmg can't start a Mac. Choose InstallAssistant.pkg"
            baseDmg = picked
        }

        step("Unpacking ${baseDmg.name}")
        val base = File(work, "base.img")
        RandomAccessFile(baseDmg, "r").use { raf ->
            val compressed = raf.length() >= 512 && run { raf.seek(raf.length() - 512); raf.readInt() == 0x6B6F6C79 }
            if (compressed) {
                val sink = FileSink(base.path, 0L)
                try { udifConvert(raf, parseUdif(raf), sink, { false }) {}; sink.finish() } finally { sink.close() }
            } else baseDmg.copyTo(base)
        }
        val parts = parsePartitions(base.path)
        val hfs = parts.firstOrNull { it.fs == "hfsplus" }
            ?: Part("Whole disk", 0, base.length(), detectFs(base.path, 0)).takeIf { parts.isEmpty() && it.fs == "hfsplus" }
            ?: return@withContext "Failed: ${baseDmg.name} has no HFS+ volume (it may be APFS, which this can't write yet)"

        val top = "/$app/Contents/SharedSupport"
        // Parent folders first, each listed once.
        val dirs = linkedMapOf<String, String>()
        fun parents(path: String) {
            var i = path.indexOf('/', 1)
            while (i > 0) { val d = path.substring(0, i); dirs.getOrPut(d) { "D\t$d\t493" }; i = path.indexOf('/', i + 1) }
        }
        found.forEach { parents(it.split('\t')[1]) }
        if (app != null) parents("$top/x")
        found.filter { it.startsWith("D\t") }.forEach { dirs[it.split('\t')[1]] = it }
        val lines = dirs.entries.sortedBy { it.key.count { c -> c == '/' } }.map { it.value } +
            found.filterNot { it.startsWith("D\t") } +
            shared.map { (name, f) -> "F\t$top/$name\t${realPath(f.path)}\t420" }
        val manifest = File(work, "manifest").apply { writeText(lines.joinToString("\n", postfix = "\n")) }

        // Layout: GPT, a 200 MB EFI partition, then the installer volume.
        val espStart = 2048L
        val espSectors = 409600L
        val hfsStart = espStart + espSectors
        val wanted = (hfs.size + shared.sumOf { it.second.length() } + (1L shl 30)) / 512 / 2048 * 2048
        val disk = usb?.sectors ?: (hfsStart + wanted + 2048)
        val hfsSectors = (disk - 34 - hfsStart) / 2048 * 2048
        if (hfsSectors < wanted) return@withContext "Failed: the drive is too small. Use 16 GB or more"
        if (usb == null && File(image).exists()) return@withContext "Failed: $image already exists. Choose another name"
        val (head, tail) = gptLayoutN(
            listOf(GptPart(GPT_ESP, espStart, espSectors, "EFI"), GptPart(GPT_HFS, hfsStart, hfsSectors, "Install macOS")), disk
        )
        val headFile = File(work, "head").apply { writeBytes(head) }
        val tailFile = File(work, "tail").apply { writeBytes(tail) }

        val target = usb?.path ?: realPath(image)
        if (usb != null) releaseTarget(usb.path, usb)?.let { return@withContext "Failed: $it" }
        step("Writing the installer. This takes a long time; don't unplug anything.")
        val prepare = if (usb == null) "truncate -s ${disk * 512} ${q(target)} || fail 'Could not create the image (FAT32 storage cannot hold it)'"
        else "[ \"$(cat /sys/block/${usb.name}/queue/logical_block_size)\" = 512 ] || fail '4K-sector drives are not supported'"
        val script = """
            fail() { echo "FAIL $1"; [ -n "${'$'}e" ] && losetup -d ${'$'}e; [ -n "${'$'}d" ] && losetup -d ${'$'}d; exit 1; }
            $prepare
            dd if=${q(headFile.path)} of=${q(target)} bs=512 conv=notrunc 2>/dev/null || fail 'Could not write the partition table'
            dd if=${q(tailFile.path)} of=${q(target)} bs=512 seek=${disk - 33} conv=notrunc 2>/dev/null || fail 'Could not write the backup table'
            e=${'$'}(losetup -f); losetup -o ${espStart * 512} -S ${espSectors * 512} ${'$'}e ${q(target)} || fail 'No loop device'
            newfs_msdos -F 32 -L EFI ${'$'}e >/dev/null 2>&1
            losetup -d ${'$'}e; e=
            d=${'$'}(losetup -f); losetup -o ${hfsStart * 512} -S ${hfsSectors * 512} ${'$'}d ${q(target)} || fail 'No loop device'
            dd if=${q(base.path)} of=${'$'}d bs=1048576 iflag=skip_bytes,count_bytes skip=${hfs.offset} count=${hfs.size} 2>/dev/null || fail 'Could not copy BaseSystem'
            ${q(tool)} ${'$'}d ${hfsSectors * 512} ${q(manifest.path)} 2>&1 || fail 'Could not add the installer files'
            sync; losetup -d ${'$'}d
            echo OK
        """.trimIndent()
        val (code, out) = Root.run(ns(script))
        if (code == 0 && out.lines().any { it == "OK" })
            "Installer written to ${usb?.title ?: image}. Hold Option while the Mac starts and pick the installer."
        else "Failed:\n" + out.lines().takeLast(6).joinToString("\n")
    } catch (e: Exception) {
        "Failed: ${e.message}"
    } finally {
        work.deleteRecursively()
    }
}

@Composable
fun MacWriterCard(newer: Boolean) {
    var chosen by remember { mutableStateOf("") }
    val ctx = LocalContext.current
    var toUsb by remember { mutableStateOf(true) }
    var drives by remember { mutableStateOf<List<UsbBlock>>(emptyList()) }
    var drive by remember { mutableStateOf<UsbBlock?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var running by remember { mutableStateOf(false) }
    var phase by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    val image = File(downloads(), if (newer) "macOS-installer.img" else "HighSierra-installer.img").path
    LaunchedEffect(refresh) { drive = null; drives = usbBlocks() }
    // Installers already on the phone, wherever they were saved (packages over 1 GB, up to 4 folders deep).
    var onPhone by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(newer, refresh) {
        if (newer) onPhone = Root.run(ns("find /sdcard/ -maxdepth 4 -iname '*.pkg' -size +1048576k 2>/dev/null"))
            .second.lines().filter { it.startsWith("/") }.map { it.replace("//", "/") }
    }

    fun start() {
        val picked = chosen.takeIf { it.isNotBlank() }?.let { File(it) }
        if (picked != null && !isPkg(chosen) && !isDmg(chosen)) { result = "Choose a .pkg or .dmg file"; return }
        val src = if (picked == null && !newer) sourceFolder() else null
        if (picked == null && src == null) {
            result = if (newer) "Choose InstallAssistant.pkg or a .dmg first" else "Download all the High Sierra files first, or choose a .dmg"
            return
        }
        val usb = if (toUsb) drive ?: return else null
        running = true; result = ""; Live.clear()
        Background.scope.launch {
            try {
                Background.working(ctx) { result = writeInstaller(ctx.applicationInfo.nativeLibraryDir, src, picked, usb, image) { phase = it } }
            } finally { running = false }
        }
    }

    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Offline installer (experimental)", style = MaterialTheme.typography.titleMedium)
            PathField(chosen, if (newer) "InstallAssistant.pkg or .dmg" else "Own .dmg (blank uses the downloads)", true, setOf("pkg", "dmg")) { chosen = it; result = "" }
            if (chosen.isBlank()) onPhone.forEach { p ->
                OutlinedButton({ chosen = p; result = "" }, Modifier.fillMaxWidth(), enabled = !running) { Text("Use ${p.substringAfterLast('/')}") }
            }
            if (chosen.isNotBlank() && !running) TextButton({ chosen = "" }) { Text("Clear file") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PopChip(toUsb, { toUsb = true }, { Text("USB drive") })
                PopChip(!toUsb, { toUsb = false }, { Text(".img file") })
            }
            if (toUsb) {
                if (drives.isEmpty()) Text("No USB drive found. Connect one of 16 GB or more.")
                drives.forEach { d ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !running) { drive = d }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(drive == d, { drive = d }, enabled = !running)
                        Text(d.title)
                    }
                }
                OutlinedButton({ refresh++ }, enabled = !running) { Text("Refresh") }
            } else Text("Saves Download/${File(image).name}")
            Button({ if (toUsb) confirm = true else start() }, Modifier.fillMaxWidth(), enabled = !running && (!toUsb || drive != null)) {
                Text("Create installer")
            }
            if (running) OperationScreen("Creating installer…", listOf("Create"), 0, phase, -1f, onCancel = null)
            if (result.isNotEmpty()) Text(result)
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Erase the USB drive?") },
        text = { Text("Everything on ${drive?.title ?: "the drive"} will be lost.") },
        confirmButton = { TextButton({ confirm = false; start() }) { Text("Erase and create") } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
    )
}
