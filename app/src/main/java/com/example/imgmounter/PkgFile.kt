package com.example.imgmounter

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tukaani.xz.XZInputStream
import java.io.*
import java.util.zip.GZIPInputStream

fun isPkg(path: String) = path.endsWith(".pkg", ignoreCase = true)

/** Folder name for a package's contents. Not the file's own name, so it can be extracted next to the package. */
fun pkgFolder(name: String) = name.dropLast(4) + "_pkg"

private fun startsWith(f: File, vararg magic: Int): Boolean = f.inputStream().use { i -> magic.all { i.read() == it } }

/** pbzx: "pbzx", 8 bytes of flags, then chunks of (full size, stored size, data). A chunk is either XZ or stored as is. */
private fun unpbzx(src: File, out: OutputStream) {
    DataInputStream(src.inputStream().buffered()).use { input ->
        input.readFully(ByteArray(4))
        input.readLong()
        while (true) {
            input.mark(1)
            if (input.read() < 0) break
            input.reset()
            input.readLong()
            val size = input.readLong()
            if (size <= 0 || size > (64L shl 20)) throw IOException("unexpected pbzx chunk size")
            val chunk = ByteArray(size.toInt())
            input.readFully(chunk)
            if (chunk.size > 6 && chunk[0] == 0xFD.toByte() && String(chunk, 1, 4, Charsets.ISO_8859_1) == "7zXZ")
                XZInputStream(ByteArrayInputStream(chunk)).copyTo(out)
            else out.write(chunk)
        }
    }
}

/**
 * Extracts a macOS installer package (a xar archive) with 7-Zip, then unpacks each Payload and Scripts
 * archive inside it (pbzx or gzip around cpio) into a "..._files" folder beside it.
 */
suspend fun extractPkg(bin: String, file: String, name: String, dest: String): Pair<Boolean, String> {
    val isXar = try {
        withContext(Dispatchers.IO) { startsWith(File(file), 'x'.code, 'a'.code, 'r'.code, '!'.code) }
    } catch (e: IOException) {
        return false to "Could not read the package: ${e.message}"
    }
    if (!isXar) return false to "This isn't a macOS installer package (PlayStation and other .pkg files aren't supported)"
    val folder = pkgFolder(name)
    val first = extract7z(bin, file, folder, dest)
    if (!first.first) return first
    val out = File(extractDir(folder, dest))
    val payloads = withContext(Dispatchers.IO) {
        out.walkTopDown().filter { it.isFile && (it.name == "Payload" || it.name == "Scripts") }.toList()
    }
    var left = 0
    for (p in payloads) {
        val cpio = File(p.path + ".cpio")
        val ready = withContext(Dispatchers.IO) {
            try {
                cpio.outputStream().buffered().use { o ->
                    when {
                        startsWith(p, 'p'.code, 'b'.code, 'z'.code, 'x'.code) -> { unpbzx(p, o); true }
                        startsWith(p, 0x1F, 0x8B) -> { GZIPInputStream(p.inputStream()).use { it.copyTo(o) }; true }
                        else -> false
                    }
                }
            } catch (e: IOException) { false }
        }
        Live.add(p.parentFile?.name + "/" + p.name)
        val done = ready && extract7z(bin, cpio.path, p.name + "_files", p.parent!!).first
        withContext(Dispatchers.IO) {
            cpio.delete()
            if (done) p.delete() else left++
        }
    }
    val note = if (left > 0) " $left payload(s) were left packed." else ""
    return true to "Package extracted to ${out.path}.$note"
}
