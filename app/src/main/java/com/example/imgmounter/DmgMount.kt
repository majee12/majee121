package com.example.imgmounter

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

private const val DMG_CACHE = "/sdcard/IMGMounter/DMG"

fun isDmg(path: String) = path.endsWith(".dmg", ignoreCase = true)

/**
 * The kernel can't mount a compressed .dmg, so it is unpacked to a raw .img first and that is mounted.
 * With [inside], the .dmg is read straight out of the package [file], so the package is never extracted.
 * The copy is kept, and reused while the source file's size and date stay the same.
 * Returns the .img path, or null with the reason.
 */
suspend fun prepareDmg(file: String, p: Prog, inside: PkgDmg? = null): Pair<String?, String> = withContext(Dispatchers.IO) {
    val src = File(file)
    val name = inside?.name?.substringBeforeLast('.')?.replace('/', '_') ?: src.nameWithoutExtension
    val out = File("$DMG_CACHE/${src.length()}-${src.lastModified()}", "$name.img")
    if (out.isFile) return@withContext out.path to "Disk image ready"
    val part = File(out.path + ".part")
    try {
        RandomAccessFile(src, "r").use { raf ->
            val start = inside?.offset ?: 0L
            val length = inside?.length ?: raf.length()
            // An image with no UDIF trailer is already raw and only needs copying out.
            val udif = length >= 512 && run { raf.seek(start + length - 512); raf.readInt() == 0x6B6F6C79 }
            val u = if (udif) parseUdif(raf, start, length) else null
            val total = u?.let { it.totalSectors * 512 } ?: length
            val dir = out.parentFile!!
            if (!dir.isDirectory && !dir.mkdirs()) return@withContext null to "Could not create ${dir.path}. Allow file access for the app."
            if (total > dir.usableSpace) return@withContext null to "Could not unpack: it must be at least ${human(total)} free on the phone"
            part.delete()
            p.begin("Opening DMG…", "Unpack disk image")
            fun report(done: Long) {
                Live.bytes(done, total)
                Live.add(out.name)
                p.at(0, "Unpacking", if (total > 0) done.toFloat() / total else -1f)
            }
            val sink = FileSink(part.path, 0L)
            try {
                if (u != null) udifConvert(raf, u, sink, { false }) { report(it) }
                else {
                    val buf = ByteArray(1 shl 20)
                    var done = 0L
                    raf.seek(start)
                    while (done < length) {
                        val n = minOf(length - done, buf.size.toLong()).toInt()
                        raf.readFully(buf, 0, n); sink.write(buf, 0, n); done += n
                        report(done)
                    }
                }
                sink.finish()
            } finally { sink.close() }
        }
        if (part.renameTo(out)) out.path to "Disk image ready" else null to "Could not save the unpacked image"
    } catch (e: Exception) {
        null to "Could not open the DMG: ${e.message}"
    } finally {
        part.delete()
    }
}
