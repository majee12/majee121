package com.example.imgmounter

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tukaani.xz.XZInputStream
import java.io.*
import java.security.MessageDigest
import java.util.zip.InflaterInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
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

/** A .dmg inside a package: [offset] and [length] locate its bytes in the .pkg file itself. */
class PkgDmg(val name: String, val offset: Long, val length: Long, val stored: Boolean)

private fun Element.child(tag: String): Element? {
    var n = firstChild
    while (n != null) { if (n is Element && n.tagName == tag) return n; n = n.nextSibling }
    return null
}

/**
 * Lists the disk images in a xar package from its table of contents, without extracting anything.
 * Returns an empty list for a file that isn't a xar archive or can't be read.
 */
fun pkgDmgs(path: String): List<PkgDmg> = try {
    RandomAccessFile(path, "r").use { raf ->
        // Header: "xar!", header size (16 bit), version, compressed and full size of the zlib-packed XML list.
        if (raf.readInt() != 0x78617221) return emptyList()
        val header = raf.readUnsignedShort()
        raf.readUnsignedShort()
        val packed = raf.readLong()
        val full = raf.readLong()
        if (packed !in 1..(16L shl 20) || full !in 1..(64L shl 20)) return emptyList()
        val input = ByteArray(packed.toInt())
        raf.seek(header.toLong()); raf.readFully(input)
        val xml = InflaterInputStream(input.inputStream()).use { it.readBytes() }
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.inputStream())
        val files = doc.getElementsByTagName("file")
        (0 until files.length).mapNotNull { i ->
            val file = files.item(i) as Element
            val name = file.child("name")?.textContent.orEmpty()
            val data = file.child("data")
            if (!name.endsWith(".dmg", ignoreCase = true) || data == null) return@mapNotNull null
            val offset = data.child("offset")?.textContent?.trim()?.toLongOrNull() ?: return@mapNotNull null
            val length = data.child("length")?.textContent?.trim()?.toLongOrNull() ?: return@mapNotNull null
            val start = header + packed + offset
            if (offset < 0 || length <= 0 || start + length > raf.length()) return@mapNotNull null
            // "octet-stream" means the bytes are in the package exactly as they are.
            PkgDmg(name, start, length, data.child("encoding")?.getAttribute("style") == "application/octet-stream")
        }
    }
} catch (e: Exception) { emptyList() }

/** Size and SHA-1 that a package's own table of contents lists for [name]. */
class XarSum(val size: Long, val sha1: String?)

fun xarSum(path: String, name: String): XarSum? = try {
    RandomAccessFile(path, "r").use { raf ->
        if (raf.readInt() != 0x78617221) return null
        val header = raf.readUnsignedShort()
        raf.readUnsignedShort()
        val packed = raf.readLong()
        val full = raf.readLong()
        if (packed !in 1..(16L shl 20) || full !in 1..(64L shl 20)) return null
        val input = ByteArray(packed.toInt())
        raf.seek(header.toLong()); raf.readFully(input)
        val xml = InflaterInputStream(input.inputStream()).use { it.readBytes() }
        val files = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.inputStream()).getElementsByTagName("file")
        (0 until files.length).map { files.item(it) as Element }.firstOrNull { it.child("name")?.textContent == name }
            ?.child("data")?.let { data ->
                val size = data.child("size")?.textContent?.trim()?.toLongOrNull() ?: return null
                val sum = data.child("extracted-checksum")
                XarSum(size, sum?.takeIf { it.getAttribute("style").equals("sha1", true) }?.textContent?.trim())
            }
    }
} catch (e: Exception) { null }

/** Why [file], unpacked from a package, doesn't match [want]; null when it does. [read] gets the bytes hashed so far. */
fun xarProblem(file: File, want: XarSum, read: (Long) -> Unit = {}): String? {
    if (file.length() != want.size) return "${file.name} is ${file.length()} bytes and should be ${want.size}"
    if (want.sha1 == null) return null
    val hash = MessageDigest.getInstance("SHA-1")
    var done = 0L
    file.inputStream().use { input ->
        val buf = ByteArray(1 shl 20)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            hash.update(buf, 0, n); done += n; read(done)
        }
    }
    val got = hash.digest().joinToString("") { "%02x".format(it) }
    return if (got.equals(want.sha1, true)) null else "${file.name} doesn't match the package's checksum"
}

/** Decompresses a package Payload (pbzx or gzip) into the cpio archive inside it. */
fun decodePayload(src: File, out: OutputStream) {
    if (startsWith(src, 'p'.code, 'b'.code, 'z'.code, 'x'.code)) unpbzx(src, out)
    else GZIPInputStream(src.inputStream()).use { it.copyTo(out) }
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
