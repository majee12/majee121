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
    val files = if (newer) listOf("InstallAssistant*.pkg", "Install*.dmg", "*macOS*.dmg", "Install*.img", "*macOS*.img")
        else listOf("InstallESD.dmg", "InstallOS.dmg", "InstallMacOSX.dmg", "InstallMacOSX.pkg", "Install*.dmg", "InstallESD.img", "InstallOS.img", "InstallMacOSX.img", "Install*.img")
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

// Sizes of source files that root listed, because the app itself may not be allowed to look at them
// (files on a mounted image). Keyed by the path written in the manifest.
private val rootSizes = java.util.concurrent.ConcurrentHashMap<String, Long>()

/** The size of a manifest source file, or null when it isn't there. */
fun sourceSize(path: String): Long? = rootSizes[path] ?: File(disp(path)).takeIf { it.isFile }?.length()

/**
 * Measures every source file in [manifest] with root, which is also what copies them. The app's own view of
 * storage can be out of date for files that root created, such as the unpacked boot files.
 */
suspend fun measureSources(manifest: List<String>, work: File) {
    val paths = manifest.filter { it.startsWith("F\t") }.map { it.split('\t')[2] }.distinct()
    if (paths.isEmpty()) return
    val list = File(work, "sources").apply { writeText(paths.joinToString("") { "$it\u0000" }) }
    val (code, out) = Root.run(ns("sync; xargs -0 stat -c '%s %n' < ${q(realPath(list.path))} 2>&1"))
    val sizes = out.lines().mapNotNull { line ->
        val size = line.substringBefore(' ').toLongOrNull()
        if (size == null) null else line.substringAfter(' ') to size
    }.toMap()
    val missing = paths.firstOrNull { it !in sizes }
    if (code != 0 || missing != null) throw IOException("can't read a source file: ${missing ?: out.takeLast(200)}")
    rootSizes.clear()
    rootSizes.putAll(sizes)
}

// One line for each entry: D path, L path target, or F path size firstFourBytes.
private val ROOT_LIST = """
find "@R" | while IFS= read -r p; do
  if [ -L "@p" ]; then printf 'L\t%s\t%s\n' "@p" "@(readlink "@p")"
  elif [ -d "@p" ]; then printf 'D\t%s\n' "@p"
  elif [ -f "@p" ]; then
    s=@(stat -c %s "@p") && m=@(head -c 4 "@p" | od -An -tx1 | tr -d ' \n') && printf 'F\t%s\t%s\t%s\n' "@p" "@s" "@m" || echo "BAD @p"
  else echo "BAD @p"; fi
done
""".trimIndent().replace("@", "$")

/** The app's manifest lines, read with root so that it also works from a mounted image. */
suspend fun scanMacApp(dir: File): MacAppFiles {
    val root = realPath(dir.path).trimEnd('/')
    val (_, out) = Root.run(ns("R=${q(root)}\n$ROOT_LIST 2>&1"))
    val all = out.lines().filter { it.isNotEmpty() }
    all.firstOrNull { !(it.startsWith("D\t") || it.startsWith("L\t") || it.startsWith("F\t")) }
        ?.let { throw IOException("could not read the installer app: ${it.take(200)}") }
    val entries = all.map { it.split('\t') }
    if (entries.none { it[1] == root }) throw IOException("could not read the installer app")
    rootSizes.clear()
    var bytes = 0L
    // A folder comes before what is in it, and names are in order.
    val lines = entries.sortedBy { it[1].replace('/', '\u0001') }.map { e ->
        val path = e[1]
        val at = "/" + dir.name + path.removePrefix(root)
        when (e[0]) {
            "L" -> "L\t$at\t${e[2]}"
            "D" -> "D\t$at\t493"
            else -> {
                val size = e.getOrNull(2)?.toLongOrNull() ?: throw IOException("could not read $path")
                val magic = e.getOrNull(3).orEmpty()
                val program = at.contains("/Contents/MacOS/") || magic.startsWith("2321") ||
                    magic in listOf("cffaedfe", "cefaedfe", "cafebabe")
                rootSizes[path] = size
                bytes += size
                "F\t$at\t$path\t${if (program) 493 else 420}"
            }
        }
    }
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
