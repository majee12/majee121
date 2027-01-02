package com.example.imgmounter

import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Builds an offline installer. Big Sur and newer use InstallMedia.kt; older ones grow Apple's BaseSystem volume.

private val APP_NAME = Regex("Install [^/]+\\.app")
private const val GPT_HFS = "48465300-0000-11AA-AA11-00306543ECAC"

/** Run in the Mac's startup system: copies the installer to the chosen disk and opens it. */
private val START_SCRIPT = """
    #!/bin/bash
    cd "@(dirname "@0")" || exit 1
    # Apple's installers refuse to run when the Mac's clock has been reset.
    if [ "@(date +%Y)" -lt 2020 ]; then
        echo "The Mac's clock is wrong: @(date)"
        echo "Set it with: date MMDDhhmmYYYY (month, day, hour, minute, year), then run this again."
        exit 1
    fi
    for APP in "Install "*.app; do break; done
    [ -d "@APP" ] || { echo "No installer app found next to this script"; exit 1; }
    ls /Volumes
    read -r -p "Type the name of the disk to install macOS on: " NAME
    TARGET="/Volumes/@NAME"
    [ -n "@NAME" ] && [ -d "@TARGET" ] && [ "@NAME" != InstallData ] || { echo "No such disk"; exit 1; }
    DEST="@TARGET/macOS-Installer"
    echo "Copying @APP. This takes a while."
    mkdir -p "@DEST" && cp -R "@APP" "@DEST/" || { echo "Copy failed: is the disk big enough?"; exit 1; }
    for RUN in "@DEST/@APP/Contents/MacOS/"Install*; do break; done
    echo "Opening the installer. Leave Terminal open."
    "@RUN"
""".trimIndent().replace("@", "$") + "\n"

/** Reports how much has passed through, for steps that have no other measure. */
private class CountingStream(private val out: OutputStream) : OutputStream() {
    private var done = 0L
    override fun write(b: Int) { out.write(b); done++ }
    override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); done += len; Live.bytes(done) }
}

/** Runs 7-Zip and passes on the file it is working on and its percentage. */
private suspend fun run7z(command: String, progress: (Float) -> Unit): Pair<Int, String> {
    val percent = Regex("^(\\d{1,3})%")
    return Root.stream(ns("$command 2>&1")) { line ->
        val pct = percent.find(line)
        if (pct != null) progress(pct.groupValues[1].toInt() / 100f)
        val name = if (line.startsWith("- ")) line.drop(2) else if (pct != null && " - " in line) line.substringAfter(" - ") else null
        if (name != null) Live.add(name)
        pct != null || name != null
    }
}

private fun downloads() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

/** Finished download folders, found on the phone so that no internet is needed. Newest first. */
private fun sourceFolders(): List<File> = downloads().listFiles().orEmpty().filter { d ->
    d.name.matches(Regex("macOS-10\\.1[345].*")) && HS_FILES.all { File(d, it).isFile && !File(d, "$it.aria2").exists() && !File(d, "$it.seq").exists() }
}.sortedByDescending { it.name }

/** Checks, with no internet, the downloaded files that Apple gives a checksum list for. Returns the damaged one. */
private fun damaged(dir: File): String? = listOf("BaseSystem", "AppleDiagnostics").map { "$it.dmg" to "$it.chunklist" }
    .firstOrNull { (dmg, list) -> !matchesChunklist(File(dir, dmg), File(dir, list)) {} }?.first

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
            if (match != null) Live.add(name.substring(match.range.first))
            val path = if (match != null && !name.substringAfterLast('/').startsWith("._")) "/" + name.substring(match.range.first) else null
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

/** Removes the temporary folder with root. Returns why it couldn't, or null when it is gone. */
private suspend fun clearWork(work: File): String? {
    val path = q(realPath(work.path))
    // Deleting would reach into anything mounted inside, so that is checked first.
    val (code, out) = Root.run(ns(
        "if grep -qE '^[^ ]+ [^ ]*/IMGMounter/mac(/[^ ]*)? ' /proc/mounts; then echo MOUNTED; exit 1; fi; rm -rf $path 2>&1"
    ))
    return when {
        code == 0 -> null
        out == "MOUNTED" -> "something is mounted inside ${work.path}. Unmount it or restart the phone, then try again"
        else -> "could not remove the old ${work.path}: ${out.takeLast(200)}"
    }
}

/** True for a package: Apple's InstallAssistant.pkg is still one after being renamed to SharedSupport.dmg. */
private fun isXar(file: File): Boolean = try {
    RandomAccessFile(file, "r").use { it.length() >= 4 && it.readInt() == 0x78617221 }
} catch (e: IOException) { false }

private suspend fun writeInstaller(
    libDir: String, src: File?, picked: File?, appDir: File?, usb: UsbBlock?, image: String, slot: Slot?, withOclp: Boolean, onWriting: () -> Unit, report: (String) -> Unit, progress: (Float) -> Unit): String = withContext(Dispatchers.IO) {
    val running = coroutineContext
    // Every new step first checks for Cancel.
    val step: (String) -> Unit = { running.ensureActive(); report(it) }
    val tool = "$libDir/libhfsedit.so"
    if (!File(tool).exists()) return@withContext "Failed: this build has no HFS+ writer. Check the hfsedit log in the GitHub build"
    val work = File("/sdcard/IMGMounter/mac")
    try {
        // An interrupted run leaves files made with root, which the app alone may not be able to remove.
        clearWork(work)?.let { return@withContext "Failed: $it" }
        if (!work.mkdirs() && !work.isDirectory) {
            val why = Root.run(ns("ls -ld ${q(realPath(work.parentFile!!.path))} ${q(realPath(work.path))} 2>&1")).second
            return@withContext "Failed: could not create ${work.path}\n$why"
        }
        val isPkgFile = picked != null && isPkg(picked.path)
        // Sierra and older: the input is InstallESD.dmg or Apple's download that wraps it.
        val esdInApp = appDir?.let { File(it, "Contents/SharedSupport") }
            ?.takeIf { !File(it, "SharedSupport.dmg").isFile && !File(it, "BaseSystem.dmg").isFile }
            ?.let { File(it, "InstallESD.dmg") }
        val legacy = esdInApp ?: picked?.takeIf { isLegacyInstaller(it) }
        // Refuse early when the file name already shows an Apple silicon release. The version is checked
        // again against the installer's own files, because a name may not carry it.
        val named = installerMajor(picked?.name ?: "")
        val modernApp = appDir != null && File(appDir, "Contents/SharedSupport/SharedSupport.dmg").isFile
        if (legacy == null && named != null && named > LAST_INTEL_MACOS)
            return@withContext "Failed: macOS $named runs only on Apple silicon. Tahoe (26) is the last for Intel Macs. Nothing was erased"
        // Big Sur and newer are laid out as createinstallmedia does it: one volume that boots into the installer.
        val media = legacy == null && (isPkgFile || modernApp)
        val need = if (legacy != null) legacy.length() * 3 + (3L shl 30)
            else if (media && isPkgFile) picked!!.length() * 2 + (5L shl 30)
            else if (media) File(appDir, "Contents/SharedSupport/SharedSupport.dmg").length() * 3 + (5L shl 30)
            else if (isPkgFile) picked!!.length() * 3 + (5L shl 30) else maxOf(9L shl 30, (picked?.length() ?: 0L) * 2 + (3L shl 30))
        if (work.usableSpace < need) return@withContext "Failed: free at least ${human(need)} on the phone first"

        val sevenZip = "$libDir/lib7zz.so"
        val found = mutableListOf<String>()
        var app: String? = null
        var shared = emptyList<Pair<String, File>>()
        val baseDmg: File
        var appBytes = 0L
        var removals = emptyList<String>()
        val boot = File(work, "boot")
        var chunklist: File? = null

        /** Unpacks the installer app from the package's Payload. */
        suspend fun unpackPackage(file: File): File? {
            val x = extract7z(sevenZip, file.path, "pkg", work.path)
            if (!x.first) throw IOException(x.second)
            val pkg = File(work, "pkg")
            val payload = pkg.walkTopDown().firstOrNull { it.isFile && it.name == "Payload" }
                ?: throw IOException("the installer package has no Payload")
            step("Checking the installer package")
            // Unpacking carries on past a damaged or cut-off file, and the Mac only notices at install time.
            for (unpacked in pkg.walkTopDown().filter { it.isFile && (it.name == "Payload" || it.name == "SharedSupport.dmg") }) {
                val want = xarSum(file.path, unpacked.name) ?: continue
                xarProblem(unpacked, want) { done ->
                    running.ensureActive(); Live.bytes(done, want.size); progress(done.toFloat() / want.size.coerceAtLeast(1))
                }?.let { throw IOException("$it. Download the installer again, and keep enough free space. Nothing was erased") }
            }
            val cpio = File(work, "app.cpio")
            step("Decompressing the installer app")
            cpio.outputStream().buffered().use { decodePayload(payload, CountingStream(it)) }
            step("Saving the installer app's files")
            app = unpackApp(cpio, work, found)
            cpio.delete(); payload.delete()
            if (app == null) throw IOException("no macOS installer app was found in the package")
            return pkg.walkTopDown().firstOrNull { it.isFile && it.name == "SharedSupport.dmg" }
        }

        /** Takes the files matching [pattern] out of a disk image or zip. */
        suspend fun take(archive: File, pattern: String, into: String): File {
            val dir = File(work, into)
            step("Taking $pattern out of ${archive.name}")
            val (code, out) = run7z("${q(sevenZip)} e -y -r -bb1 -bsp1 -o${q(realPath(dir.path))} ${q(realPath(archive.path))} ${q(pattern)}", progress)
            return dir.listFiles()?.maxByOrNull { it.length() }
                ?: throw IOException("$pattern wasn't found in ${archive.name} (code $code) ${out.takeLast(200)}")
        }

        /** Only Big Sur's installer still carries a whole BaseSystem.dmg; later ones hold a patch. */
        suspend fun zipBaseSystem(zip: File): File = try {
            take(zip, "BaseSystem.dmg", "basesystem")
        } catch (e: IOException) {
            throw IOException("this installer has no ready-made startup system. Download it in the Startup system card")
        }

        /** Takes the boot files, and the startup system if none was downloaded, out of SharedSupport.dmg. */
        suspend fun mediaParts(support: File): File {
            step("Opening SharedSupport.dmg")
            // In a complete installer this file is the whole package, with the disk image inside it.
            val image = if (isXar(support)) take(support, "SharedSupport.dmg", "inner") else support
            val zip = take(image, "*.zip", "zip")
            if (image != support) image.delete()
            step("Taking the boot files out of the installer")
            val paths = MEDIA_ZIP_PATHS.joinToString(" ") { q(it) }
            val (code, out) = run7z("${q(sevenZip)} x -y -bb1 -bsp1 -o${q(realPath(boot.path))} ${q(realPath(zip.path))} $paths", progress)
            if (code != 0) throw IOException("the boot files could not be unpacked (code $code) ${out.takeLast(200)}")
            // The startup system must be the same macOS as the installer.
            val major = systemMajor(File(boot, MEDIA_VERSION_PATH))
                ?: throw IOException("the installer doesn't say which macOS it is")
            if (major > LAST_INTEL_MACOS)
                throw IOException("macOS $major runs only on Apple silicon. Tahoe (26) is the last for Intel Macs. Nothing was erased")
            /** The startup system out of the installer itself, or null with the reason in [why]. */
            var why = ""
            suspend fun rebuilt(): File? = try {
                val patch = take(zip, BASE_PATCH_PATH, "patch")
                val list = take(zip, BASE_LIST_PATH, "chunklist")
                val size = chunklistSize(list) ?: throw IOException("its checksum list can't be read")
                if (work.usableSpace < size + (1L shl 30)) throw IOException("there isn't enough free space on the phone")
                step("Rebuilding the startup system")
                val image = File(work, "BaseSystem.dmg")
                unpackReplacementPatch(patch, image, size, { !running.isActive }) { done ->
                    Live.bytes(done, size); progress(done.toFloat() / size)
                }
                patch.delete()
                step("Checking the startup system")
                if (!matchesChunklist(image, list) {}) throw IOException("the result doesn't match Apple's checksums")
                chunklist = list
                image
            } catch (e: IOException) {
                running.ensureActive()
                why = e.message ?: "unknown error"
                File(work, "patch").deleteRecursively(); File(work, "BaseSystem.dmg").delete()
                null
            }

            /** A startup system downloaded earlier, for when the installer's own can't be used. */
            fun downloaded(): File? {
                val image = findRecovery(downloads(), major) ?: return null
                step("Checking the downloaded startup system")
                val list = File(image.parentFile, "BaseSystem.chunklist")
                if (!appleImageIntact(image, list))
                    throw IOException("the downloaded startup system is damaged. Download it again. Nothing was erased")
                chunklist = list
                return image
            }

            // Only Big Sur carries a whole BaseSystem.dmg; later ones are rebuilt from the installer's patch.
            val base = if (major >= 12) rebuilt() ?: downloaded()
                ?: throw IOException("the startup system couldn't be taken from this installer: $why. " +
                    "Download $major in the Startup system card and try again. Nothing was erased")
            else downloaded() ?: zipBaseSystem(zip).also {
                chunklist = try { take(zip, "BaseSystem.chunklist", "chunklist") } catch (e: IOException) { null }
            }
            zip.delete()
            return base
        }

        if (legacy != null) {
            val source = legacySource(sevenZip, legacy, work, step)
            baseDmg = source.baseDmg
            removals = source.removals
            found.addAll(source.lines)
            appBytes = source.bytes
        } else if (appDir != null) {
            step("Reading the installer app")
            val files = scanMacApp(appDir)
            app = files.name
            found.addAll(files.lines)
            appBytes = files.bytes
            val inside = File(appDir, files.support)
            val support = File(inside, "SharedSupport.dmg")
            if (support.isFile && !isXar(support)) return@withContext "Failed: the SharedSupport.dmg in this app folder " +
                "is only part of the installer, so a Mac would call it damaged. Choose InstallAssistant.pkg instead. Nothing was erased"
            baseDmg = if (support.isFile) mediaParts(support) else File(inside, "BaseSystem.dmg")
        } else if (picked == null) {
            val dir = src ?: return@withContext "Failed: choose a .pkg or .dmg file first"
            step("Checking the downloaded files")
            damaged(dir)?.let { return@withContext "Failed: $it is damaged. Download it again. Nothing was erased" }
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
            baseDmg = mediaParts(support)
            support.delete()
            // Apple's own installer puts the whole package here, renamed. macOS checks it as one and
            // calls the installer "damaged" if it only finds the disk image that is inside.
            shared = listOf("SharedSupport.dmg" to picked)
        } else {
            if (picked.name.equals("SharedSupport.dmg", true)) return@withContext "Failed: SharedSupport.dmg can't start a Mac. Choose InstallAssistant.pkg"
            baseDmg = picked
        }

        val base = File(work, "base.img")
        // The new layout keeps the startup system as it is, a file on the volume. Older ones copy its contents.
        val hfs = if (media) Part("Installer", 0, 0, "hfsplus") else {
            step("Unpacking ${baseDmg.name}")
            RandomAccessFile(baseDmg, "r").use { raf ->
                val compressed = raf.length() >= 512 && run { raf.seek(raf.length() - 512); raf.readInt() == 0x6B6F6C79 }
                if (compressed) {
                    val sink = FileSink(base.path, 0L)
                    try {
                        val udif = parseUdif(raf)
                        val size = udif.totalSectors * 512
                        udifConvert(raf, udif, sink, { !running.isActive }) { done ->
                            Live.bytes(done, size); Live.add(baseDmg.name)
                            if (size > 0) progress(done.toFloat() / size)
                        }
                        sink.finish()
                    } catch (e: IOException) {
                        if (e.message?.contains("LZFSE") != true) throw e
                        // 7-Zip reads LZFSE. It gives the volumes on their own, and the largest is the startup system.
                        val dir = File(work, "volumes")
                        val (code, out) = run7z("${q(sevenZip)} x -y -bb1 -bsp1 -tdmg -o${q(realPath(dir.path))} ${q(realPath(baseDmg.path))}", progress)
                        val volume = dir.listFiles()?.maxByOrNull { it.length() }
                            ?: throw IOException("7-Zip could not unpack ${baseDmg.name} (code $code) ${out.takeLast(200)}")
                        sink.close()
                        base.delete()
                        if (!volume.renameTo(base)) throw IOException("Can't move the startup system")
                    } finally { sink.close() }
                } else baseDmg.copyTo(base)
            }
            val parts = parsePartitions(base.path)
            parts.firstOrNull { it.fs == "hfsplus" }
                ?: Part("Whole disk", 0, base.length(), detectFs(base.path, 0)).takeIf { parts.isEmpty() && it.fs == "hfsplus" }
                ?: return@withContext "Failed: ${baseDmg.name} has no startup volume this can use"
        }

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
        val lines = removals + dirs.entries.sortedBy { it.key.count { c -> c == '/' } }.map { it.value } +
            found.filterNot { it.startsWith("D\t") } +
            shared.map { (name, f) -> "F\t$top/$name\t${realPath(f.path)}\t420" }
        val manifest = File(work, "manifest").apply { writeText(lines.joinToString("\n", postfix = "\n")) }

        if (media) {
            val name = app ?: return@withContext "Failed: no installer app was found. Nothing was erased"
            manifest.appendText(mediaLines(boot, baseDmg, chunklist, name, work).joinToString("\n", postfix = "\n"))
            // The installer's own icon, so the Mac's startup menu shows the macOS version, not a plain drive.
            found.map { it.split('\t') }.firstOrNull { it[0] == "F" && it[1].endsWith("/Contents/Resources/InstallAssistant.icns") }
                ?.let { manifest.appendText("F\t/.VolumeIcon.icns\t${it[2]}\t420\n") }
            if (withOclp) {
                step("Getting OpenCore Legacy Patcher")
                // Kept outside the work folder, so that it is downloaded only once.
                val pkg = downloadOclpApp(File("/sdcard/IMGMounter/oclp"))
                manifest.appendText("F\t/OpenCore-Patcher.pkg\t${realPath(pkg.path)}\t420\n")
            }
        } else if (app != null) {
            // Every older installer can be opened from Terminal, so installing never depends on a download.
            val start = File(work, "start.command").apply { writeText(START_SCRIPT) }
            manifest.appendText("F\t/start.command\t${realPath(start.path)}\t493\n")
        }

        // Layout: GPT, a 200 MB EFI partition, then the installer volume.
        val espStart = 2048L
        val espSectors = 409600L
        // In one-partition mode only that partition is written; the table and the other partitions stay.
        val hfsStart = slot?.start ?: (espStart + espSectors)
        val allLines = manifest.readLines()
        step("Measuring the installer files")
        measureSources(allLines, work)
        // A disk image keeps its footer in the last 512 bytes. A cut-off copy lacks it, and the installer then
        // only says it is "damaged", so it is looked for here, before anything is erased.
        for (line in allLines) {
            val part = line.split('\t')
            if (part.size < 3 || part[0] != "F") continue
            val name = part[1].substringAfterLast('/')
            if (name != "SharedSupport.dmg" && name != "BaseSystem.dmg") continue
            val (_, footer) = Root.run(ns("tail -c 512 ${q(part[2])} | head -c 4"))
            if (footer.trim() != "koly")
                return@withContext "Failed: $name is incomplete, it has no disk image footer. Download the installer again. Nothing was erased"
        }
        val content = if (media) allLines.filter { it.startsWith("F\t") }.sumOf { sourceSize(it.split('\t')[2]) ?: 0L }
            else appBytes + shared.sumOf { it.second.length() } + hfs.size
        val label = if (media) app!!.removeSuffix(".app") else "Install macOS"
        val wanted = (content + (1L shl 30)) / 512 / 2048 * 2048
        val disk = usb?.sectors ?: if (slot != null) File(image).length() / 512 else hfsStart + wanted + 2048
        val hfsSectors = if (slot != null) slot.sectors / 2048 * 2048 else (disk - 34 - hfsStart) / 2048 * 2048
        if (slot != null && (slot.esp || slot !in gptSlots(usb?.path ?: realPath(image)) || slot.start + slot.sectors > disk))
            return@withContext "Failed: that partition changed, is the EFI partition or runs past the end. Tap Refresh. Nothing was erased"
        if (usb == null && File(image).canonicalPath.startsWith(work.canonicalPath + "/"))
            return@withContext "Failed: move the image out of ${work.path} first. Nothing was erased"
        if (hfsSectors < wanted) return@withContext "Failed: the ${if (slot != null) "partition" else "drive"} is too small. It needs ${human(wanted * 512)}"
        if (usb == null && slot == null && File(image).exists()) return@withContext "Failed: $image already exists. Choose another name"
        val layout = mutableListOf(GptPart(GPT_ESP, espStart, espSectors, "EFI"))
        layout.add(GptPart(GPT_HFS, hfsStart, hfsSectors, label))
        val (head, tail) = gptLayoutN(layout, disk)
        val headFile = File(work, "head").apply { writeBytes(head) }
        val tailFile = File(work, "tail").apply { writeBytes(tail) }

        val target = usb?.path ?: realPath(image)
        // The volume is either built complete here, or starts as a copy of the startup system and is added to.
        val copySystem = "track dd if=${q(base.path)} of=${'$'}d bs=1048576 iflag=skip_bytes,count_bytes skip=${hfs.offset} count=${hfs.size} 2>/dev/null || fail 'Could not copy BaseSystem'"
        var checks = "" // reads every file back from the target
        val fillVolume = if (!media) copySystem else {
            val bytes = hfsSectors * 512
            report("Laying out the installer volume")
            // Built with all the files in it. Adding them afterwards failed with "BTree inconsistent".
            val volume = buildInstallVolume(allLines, (bytes / 4096).toInt(), work, label)
            File(work, "copy.sh").writeText(copyScript(volume))
            val first = File(work, "data-head").apply { writeBytes(volume.head) }
            val last = File(work, "data-alt").apply { writeBytes(volume.alt) }
            File(work, "check.sh").writeText(checkScript(volume, realPath(first.path), realPath(File(work, "sum").path)))
            checks = ". ${q(File(work, "check.sh").path)}"
            "dd if=${q(first.path)} of=${'$'}d bs=4096 conv=notrunc 2>/dev/null || fail 'Could not format the installer volume'\n" +
                "dd if=${q(last.path)} of=${'$'}d bs=512 seek=${(bytes - 1024) / 512} conv=notrunc 2>/dev/null || fail 'Could not format the installer volume'"
        }
        if (usb != null || slot != null) releaseTarget(usb?.path ?: realPath(image), usb)?.let { return@withContext "Failed: $it" }
        step("Writing the installer. This takes a long time; don't unplug anything.")
        val prepare = if (usb == null && slot != null) "[ -f ${q(target)} ] || fail 'The image is gone'"
        else if (usb == null) "truncate -s ${disk * 512} ${q(target)} || fail 'Could not create the image (FAT32 storage cannot hold it)'"
        else "[ \"$(cat /sys/block/${usb.name}/queue/logical_block_size)\" = 512 ] || fail '4K-sector drives are not supported'"
        val sourceCheck = appDir?.let { "[ -f ${q(realPath(File(it, "Contents/Info.plist").path))} ] || fail 'The installer app is missing or is on the drive being erased'" } ?: ":"
        // Runs a command and reports every second how much it has read, as the only sign of life on a huge file.
        val track = "track() { \"${'$'}@\" & P=${'$'}!; while kill -0 ${'$'}P 2>/dev/null; do sleep 1; " +
            "set -- ${'$'}(grep '^rchar' /proc/${'$'}P/io 2>/dev/null); [ -n \"${'$'}2\" ] && echo \"AT ${'$'}2\"; done; wait ${'$'}P; }"
        // A failed run must not leave a half-written image behind. It is ours: an existing file is never reused.
        val discard = if (usb == null && slot == null) "rm -f ${q(target)}" else ":"
        val script = listOf(
            track,
            "fail() { echo \"FAIL ${'$'}1\"; [ -n \"${'$'}e\" ] && losetup -d ${'$'}e; [ -n \"${'$'}d\" ] && losetup -d ${'$'}d; $discard; exit 1; }",
            // Also when the script is stopped from outside: never leave the target attached.
            "trap '[ -n \"${'$'}e\" ] && losetup -d ${'$'}e 2>/dev/null; [ -n \"${'$'}d\" ] && losetup -d ${'$'}d 2>/dev/null' EXIT",
            "echo 'STEP Preparing the target'",
            prepare,
            sourceCheck,
            *(if (slot != null) emptyArray() else arrayOf(
                "echo 'STEP Writing the partition table'",
                "dd if=${q(headFile.path)} of=${q(target)} bs=512 conv=notrunc 2>/dev/null || fail 'Could not write the partition table'",
                "dd if=${q(tailFile.path)} of=${q(target)} bs=512 seek=${disk - 33} conv=notrunc 2>/dev/null || fail 'Could not write the backup table'",
                "echo 'STEP Formatting the EFI partition'",
                "e=${'$'}(losetup -f); losetup -o ${espStart * 512} -S ${espSectors * 512} ${'$'}e ${q(target)} || fail 'No loop device'",
                "newfs_msdos -F 32 -c 2 -L EFI ${'$'}e >/dev/null 2>&1 || fail 'Could not format the EFI partition'",
                "losetup -d ${'$'}e; e="
            )),
            "d=${'$'}(losetup -f); losetup -o ${hfsStart * 512} -S ${hfsSectors * 512} ${'$'}d ${q(target)} || fail 'No loop device'",
            if (media) "echo 'STEP Formatting the installer volume'" else "echo 'STEP Copying the startup system'",
            fillVolume,
            "echo 'STEP Adding the installer files'",
            if (media) ". ${q(File(work, "copy.sh").path)}"
            else "track ${q(tool)} ${'$'}d ${hfsSectors * 512} ${q(manifest.path)} 2>&1 || fail 'Could not add the installer files'",
            "echo 'STEP Saving everything to the drive. This can take several minutes'",
            "sync; losetup -d ${'$'}d; d=",
            *(if (!media) emptyArray() else arrayOf(
                "echo 'STEP Checking what was written'",
                // Forget what is cached, so the reads come from the drive itself.
                "blockdev --flushbufs ${q(target)} 2>/dev/null; echo 3 > /proc/sys/vm/drop_caches",
                "d=${'$'}(losetup -f); losetup -r -o ${hfsStart * 512} -S ${hfsSectors * 512} ${'$'}d ${q(target)} || fail 'No loop device'",
                checks,
                "losetup -d ${'$'}d; d="
            )),
            if (usb != null) "blockdev --flushbufs ${q(target)}; blockdev --rereadpt ${q(target)} 2>/dev/null" else ":",
            "echo OK"
        ).joinToString("\n")
        // Progress by bytes: hfsedit names each file as it starts it.
        val sizes = allLines.filter { it.startsWith("F\t") }.map { it.split('\t') }.associate { it[1] to (sourceSize(it[2]) ?: 0L) }
        val total = sizes.values.sum().coerceAtLeast(1)
        var expected = 0L
        var copiedBefore = 0L
        // The last chance to stop. A half-written drive can't be used, so there is no Cancel from here on.
        running.ensureActive()
        onWriting()
        val (code, out) = Root.stream(ns(script)) { line ->
            when {
                line.startsWith("STEP ") -> {
                    val stage = line.removePrefix("STEP ")
                    expected = when {
                        stage == "Adding the installer files" -> total
                        stage == "Checking what was written" -> total
                        stage.startsWith("Copying") -> hfs.size
                        else -> 0L
                    }
                    copiedBefore = 0L
                    Live.bytes(0, expected); progress(-1f); report(stage)
                    true
                }
                line.startsWith("BASE ") -> {
                    copiedBefore = line.removePrefix("BASE ").trim().toLongOrNull() ?: 0L
                    Live.bytes(copiedBefore, expected)
                    if (expected > 0) progress((copiedBefore.toFloat() / expected).coerceAtMost(0.99f))
                    true
                }
                line.startsWith("AT ") -> {
                    val read = copiedBefore + (line.removePrefix("AT ").trim().toLongOrNull() ?: 0L)
                    Live.bytes(if (expected > 0) minOf(read, expected) else read, expected)
                    if (expected > 0) progress((read.toFloat() / expected).coerceAtMost(0.99f))
                    true
                }
                line.startsWith("checking ") -> {
                    val path = line.removePrefix("checking ")
                    report("Checking $path")
                    Live.add(path)
                    true
                }
                line.startsWith("adding ") -> {
                    val path = line.removePrefix("adding ")
                    report("Adding " + path.substringAfterLast('/') + (sizes[path]?.let { " (" + human(it) + ")" } ?: ""))
                    Live.add(path)
                    true
                }
                else -> false
            }
        }
        val marked = if (slot != null && code == 0 && out.lines().any { it == "OK" }) markHfs(usb?.path ?: target, slot, work) else null
        if (marked != null) "Failed: the installer was written, but $marked, so the Mac may not show it"
        else if (code == 0 && out.lines().any { it == "OK" } && media)
            "Installer written to ${usb?.title ?: image}. Hold Option while the Mac starts (on a PC, use your OpenCore menu) " +
                "and pick $label. The installer opens by itself. On a Mac with a T2 chip, first allow booting from external " +
                "media: start with Command-R and open Startup Security Utility.\nEvery file was read back and matches. If the Mac still " +
                "says the installer is damaged, check its clock: Utilities > Terminal, type date."
        else if (code == 0 && out.lines().any { it == "OK" } && app != null)
            "Installer written to ${usb?.title ?: image}. Hold Option while the Mac starts and pick it. To install with no internet, " +
                "don't use Reinstall macOS: open Utilities > Terminal and run:\nbash /start.command"
        else if (code == 0 && out.lines().any { it == "OK" })
            "Installer written to ${usb?.title ?: image}. Hold Option while the Mac starts and pick the installer."
        else "Failed:\n" + out.lines().takeLast(6).joinToString("\n")
    } catch (e: Exception) {
        "Failed: ${e.message}"
    } finally {
        // Also after Cancel: these temporary files can take tens of gigabytes.
        withContext(NonCancellable) { clearWork(work) }
    }
}

/** Download/name.img, or name-2.img, name-3.img... so an earlier image is never overwritten. */
private fun freeImage(name: String): String =
    generateSequence(1) { it + 1 }
        .map { File(downloads(), if (it == 1) "$name.img" else "$name-$it.img") }
        .first { !it.exists() }.path

@Composable
fun MacWriterCard(newer: Boolean) {
    var chosen by remember { mutableStateOf("") }
    var appPath by remember { mutableStateOf("") }
    var searchDir by remember { mutableStateOf("") }
    var matches by remember { mutableStateOf<List<String>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    var toUsb by remember { mutableStateOf(true) }
    var drive by remember { mutableStateOf<UsbBlock?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var running by remember { mutableStateOf(false) }
    var phase by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("") }
    var frac by remember { mutableFloatStateOf(-1f) }
    var confirm by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var writing by remember { mutableStateOf(false) }
    var withOclp by remember { mutableStateOf(false) }
    val legacyPicked = chosen.isNotBlank() && isLegacyInstaller(File(chosen))
    val imageName = if (legacyPicked) "OSX-installer" else if (newer) "macOS-installer" else "HighSierra-installer"
    val image = freeImage(imageName)
    // The name in use, so the card doesn't move on to the next free one while the file is being written.
    var saving by remember { mutableStateOf("") }
    val drives = rememberUsbBlocks(true, refresh)
    var onePartition by remember { mutableStateOf(false) }
    var slots by remember { mutableStateOf<List<Slot>>(emptyList()) }
    var slot by remember { mutableStateOf<Slot?>(null) }
    var intoImage by remember { mutableStateOf(false) }
    var oldImage by remember { mutableStateOf("") }
    // True when only one partition of the chosen drive or image is to be written.
    val part = if (toUsb) onePartition else intoImage
    LaunchedEffect(toUsb, drive, intoImage, oldImage, refresh, running) {
        if (!running) { val path = if (toUsb) drive?.path else oldImage.takeIf { intoImage && it.isNotBlank() }?.let { realPath(it) }
            slots = path?.let { gptSlots(it) } ?: emptyList(); slot = slots.firstOrNull { it == slot } }
    }
    LaunchedEffect(drives) { drive = drives.firstOrNull { it == drive } }
    var folders by remember { mutableStateOf<List<File>>(emptyList()) }
    var folder by remember { mutableStateOf<File?>(null) }
    LaunchedEffect(newer, refresh) {
        if (!newer) { folders = withContext(Dispatchers.IO) { sourceFolders() }; if (folder !in folders) folder = folders.firstOrNull() }
    }
    val missingTools = listOf("libhfsedit.so" to "HFS+ writer", "lib7zz.so" to "7-Zip")
        .filterNot { File(ctx.applicationInfo.nativeLibraryDir, it.first).exists() }.map { it.second }
    // Installers already on the phone, wherever they were saved (packages over 1 GB, up to 4 folders deep).
    var onPhone by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(newer, refresh) {
        val names = if (newer) "-iname 'InstallAssistant*.pkg'"
            else "\\( -iname InstallESD.dmg -o -iname InstallOS.dmg -o -iname InstallMacOSX.dmg -o -iname InstallESD.img -o -iname InstallOS.img -o -iname InstallMacOSX.img -o -iname 'Install *.app' \\)"
        onPhone = Root.run(ns("find /sdcard/ -maxdepth 4 $names 2>/dev/null"))
            .second.lines().filter { it.startsWith("/") }.map { it.replace("//", "/") }
    }

    // A file picked from inside an installer app means the app itself.
    fun use(path: String) {
        val app = enclosingInstallApp(path)
        if (app != null) { appPath = app; chosen = "" } else { chosen = path; appPath = "" }
        result = ""
    }
    LaunchedEffect(searchDir, newer) {
        matches = emptyList()
        if (searchDir.isBlank()) return@LaunchedEffect
        searching = true
        matches = findInstallers(searchDir, newer)
        searching = false
        if (matches.size == 1) use(matches[0])
    }

    fun start() {
        val appDir = appPath.takeIf { it.isNotBlank() }?.let { File(it) }
        appDir?.let { dir -> macAppProblem(dir)?.let { result = it; return } }
        val picked = chosen.takeIf { it.isNotBlank() }?.let { File(it) }
        if (picked != null && !isPkg(chosen) && !isDmg(chosen) && !chosen.endsWith(".img", ignoreCase = true)) { result = "Choose a .pkg, .dmg or .img file"; return }
        val src = if (appDir == null && picked == null && !newer) folder else null
        if (appDir == null && picked == null && src == null) {
            result = if (newer) "Choose an Install macOS app, InstallAssistant.pkg or a .dmg first" else "Download all the files first, or choose an app or .dmg"
            return
        }
        val usb = if (toUsb) drive ?: return else null
        val into = if (part) slot ?: return else null
        // Looked up again on tap: files may have been added or deleted since the card was drawn.
        val image = if (!toUsb && intoImage) oldImage else freeImage(imageName)
        saving = image
        val keys = arrayOf(Locks.MAC_WORK, if (usb != null) Locks.DRIVE else Locks.file(image))
        Locks.take("the Mac installer", *keys)?.let { result = it; return }
        running = true; writing = false; result = ""; frac = -1f; Live.clear()
        job = Background.scope.launch {
            try {
                Background.working(ctx) { result = writeInstaller(ctx.applicationInfo.nativeLibraryDir, src, picked, appDir, usb, image, into, newer && withOclp, { writing = true }, { phase = it }) { frac = it } }
            } catch (e: CancellationException) {
                result = "Cancelled. Nothing was written to the target"
                throw e
            } finally { running = false }
        }
        job?.invokeOnCompletion { Locks.free(*keys) }
    }

    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Offline installer (experimental)", style = MaterialTheme.typography.titleMedium)
            PathField(chosen, if (newer) "InstallAssistant.pkg, .dmg or .img" else "Own .dmg, .img or .pkg (blank uses the downloads)", true, setOf("pkg", "dmg", "img")) { use(it) }
            PathField(appPath, "Or an Install macOS .app folder", false) { appPath = enclosingInstallApp(it) ?: it; chosen = ""; result = "" }
            PathField(searchDir, "Or search a folder for an installer", false) { searchDir = it }
            if (searching) Text("Searching…")
            else if (searchDir.isNotBlank() && matches.isEmpty()) Text("No installer found in that folder.")
            if (matches.size > 1) matches.forEach { p ->
                OutlinedButton({ use(p) }, Modifier.fillMaxWidth(), enabled = !running) {
                    Text("Use ${p.removePrefix(searchDir.trimEnd('/') + "/")}")
                }
            }
            if (appPath.isNotBlank() && !running) TextButton({ appPath = "" }) { Text("Clear app") }
            if (chosen.isBlank() && appPath.isBlank()) {
                if (!newer) folders.forEach { d ->
                    PopChip(folder == d, { folder = d }, { Text("Downloaded ${d.name}") })
                }
                onPhone.forEach { p ->
                    OutlinedButton({ use(p) }, Modifier.fillMaxWidth(), enabled = !running) { Text("Use ${p.substringAfterLast('/')}") }
                }
            }
            if (missingTools.isNotEmpty()) Text("This build is missing: ${missingTools.joinToString()}. Check the GitHub build log.", color = MaterialTheme.colorScheme.error)
            if (chosen.isNotBlank() && !running) TextButton({ chosen = "" }) { Text("Clear file") }
            if (newer) Row(Modifier.fillMaxWidth().clickable(enabled = !running) { withOclp = !withOclp }, verticalAlignment = Alignment.CenterVertically) {
                Text("Add OpenCore Legacy Patcher (unsupported Macs, about 700 MB)", Modifier.weight(1f))
                Switch(withOclp, { withOclp = it }, enabled = !running)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PopChip(toUsb, { toUsb = true }, { Text("USB drive") })
                PopChip(!toUsb, { toUsb = false }, { Text(".img file") })
            }
            if (toUsb) {
                if (drives.isEmpty()) {
                    Text("No USB drive found. Connect one of 16 GB or more (32 GB for Big Sur and newer).")
                    UsbHint()
                }
                drives.forEach { d ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !running) { drive = d }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(drive == d, { drive = d }, enabled = !running)
                        Text(d.title)
                    }
                }
                OutlinedButton({ refresh++ }, enabled = !running) { Text("Refresh") }
                if (drive != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PopChip(!onePartition, { onePartition = false }, { Text("Whole drive") })
                        PopChip(onePartition, { onePartition = true }, { Text("One partition") })
                    }
                    if (onePartition) SlotList(slots, slot, running) { slot = it }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PopChip(!intoImage, { if (!running) { intoImage = false; slot = null } }, { Text("New image") })
                    PopChip(intoImage, { if (!running) { intoImage = true; slot = null } }, { Text("Partition in an image") })
                }
                if (intoImage) {
                    PathField(oldImage, "Image with a GPT partition", true, setOf("img")) { if (!running) { oldImage = it; slot = null } }
                    if (oldImage.isNotBlank()) SlotList(slots, slot, running) { slot = it }
                } else Text("Saves Download/${File(if (running) saving else image).name}")
            }
            val blocked = if (running) null else Locks.blocked(Locks.MAC_WORK, if (toUsb) Locks.DRIVE else Locks.file(if (intoImage && oldImage.isNotBlank()) oldImage else image))
            blocked?.let { Text(it) }
            Button({ if (toUsb || part) confirm = true else start() }, Modifier.fillMaxWidth(), enabled = !running && blocked == null && missingTools.isEmpty() && (!toUsb || drive != null) && (!part || slot != null)) {
                Text("Create installer")
            }
            if (running) OperationScreen("Creating installer…", listOf("Create"), 0, phase, frac,
                onCancel = if (writing) null else ({ phase = "Cancelling after this step…"; job?.cancel(); Unit })) { if (running) Now(phase, frac) else null }
            if (result.isNotEmpty()) Text(result)
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(if (part) "Erase this partition?" else "Erase the USB drive?") },
        text = { Text(if (part) "Everything on partition ${slot?.title} will be lost. Other partitions are kept." else "Everything on ${drive?.title ?: "the drive"} will be lost.") },
        confirmButton = { TextButton({ confirm = false; start() }) { Text("Erase and create") } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
    )
}

/** The partitions that can be written to; the EFI partition is left out. */
@Composable
private fun SlotList(slots: List<Slot>, chosen: Slot?, running: Boolean, onPick: (Slot) -> Unit) {
    val usable = slots.filterNot { it.esp }
    if (usable.isEmpty()) Text("No usable partition. It must use GPT and already be partitioned.")
    usable.forEach { p ->
        Row(Modifier.fillMaxWidth().clickable(enabled = !running) { onPick(p) }, verticalAlignment = Alignment.CenterVertically) {
            RadioButton(chosen == p, { onPick(p) }, enabled = !running)
            Text(p.title)
        }
    }
}
