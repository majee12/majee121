package com.example.imgmounter

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException

// An "Install macOS ….app" folder copied from a Mac, used as the source of an installer drive.

/** The app's files as hfsedit manifest lines, and their total size. */
class MacAppFiles(val name: String, val lines: List<String>, val bytes: Long) {
    val support = "Contents/SharedSupport"
}

/** The "Install ….app" folder that [path] is, or is inside of. */
fun enclosingInstallApp(path: String): String? =
    Regex("^(.*?/Install [^/]*\\.app)(/.*)?$", RegexOption.IGNORE_CASE).find(path)?.groupValues?.get(1)

/** Installers in [folder] and up to five folders below it: apps first, then packages and disk images. */
suspend fun findInstallers(folder: String, newer: Boolean): List<String> {
    enclosingInstallApp(folder)?.let { return listOf(it) }
    val files = if (newer) listOf("InstallAssistant*.pkg", "Install*.dmg", "*macOS*.dmg")
        else listOf("InstallESD.dmg", "InstallOS.dmg", "InstallMacOSX.dmg", "InstallMacOSX.pkg", "Install*.dmg")
    val names = files.joinToString(" -o ") { "-iname ${q(it)}" }
    // An app is listed as a whole; the files inside it are not listed again.
    val script = "find ${q(folder.trimEnd('/') + "/")} -maxdepth 6 \\( -type d -iname 'Install *.app' -prune -print \\) " +
        "-o \\( -type f \\( $names \\) -print \\) 2>/dev/null"
    return Root.run(ns(script)).second.lines().filter { it.startsWith("/") }.map { it.replace("//", "/") }.distinct()
        .sortedBy { !it.endsWith(".app", ignoreCase = true) }
}

/** Why [dir] can't be used as a source, or null when it can. */
fun macAppProblem(dir: File): String? {
    if (!dir.isDirectory || !dir.name.startsWith("Install ") || !dir.name.endsWith(".app"))
        return "Choose the folder named \"Install macOS ….app\""
    val support = File(dir, "Contents/SharedSupport")
    if (File(support, "SharedSupport.dmg").isFile || File(support, "BaseSystem.dmg").isFile) return null
    if (File(support, "InstallESD.dmg").isFile) return null
    return "This app has no installer files inside. It may be the small download stub, or the copy is incomplete"
}

/** Phone storage drops Unix permissions, so programs are recognised by where they are and how they start. */
private fun isProgram(f: File): Boolean {
    if (f.path.contains("/Contents/MacOS/")) return true
    val h = ByteArray(4)
    val n = f.inputStream().use { it.read(h) }
    if (n >= 2 && h[0] == '#'.code.toByte() && h[1] == '!'.code.toByte()) return true
    if (n < 4) return false
    val magic = h.fold(0L) { a, b -> (a shl 8) or (b.toLong() and 0xFF) }
    return magic == 0xCFFAEDFEL || magic == 0xCEFAEDFEL || magic == 0xCAFEBABEL
}

fun scanMacApp(dir: File): MacAppFiles {
    val (lines, bytes) = scanTree(dir, "/" + dir.name)
    return MacAppFiles(dir.name, lines, bytes)
}

/** Manifest lines that copy [root] to [at] on the volume, and the bytes they add. */
fun scanTree(root: File, at: String): Pair<List<String>, Long> {
    val lines = mutableListOf<String>()
    var bytes = 0L
    fun add(f: File, path: String) {
        if (path.any { it == '\t' || it == '\n' }) throw IOException("A file name in the installer has a tab or line break")
        val mode = Os.lstat(f.path).st_mode
        when {
            OsConstants.S_ISLNK(mode) -> lines.add("L\t$path\t${Os.readlink(f.path)}")
            OsConstants.S_ISDIR(mode) -> {
                lines.add("D\t$path\t493")
                val children = f.listFiles() ?: throw IOException("Can't read ${f.path}")
                children.sortedBy { it.name }.forEach { add(it, "$path/${it.name}") }
            }
            else -> {
                bytes += f.length()
                lines.add("F\t$path\t${realPath(f.path)}\t${if (isProgram(f)) 493 else 420}")
            }
        }
    }
    add(root, at)
    return lines to bytes
}
