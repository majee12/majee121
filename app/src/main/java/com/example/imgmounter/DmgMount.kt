package com.example.imgmounter

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

private const val DMG_CACHE = "/sdcard/IMGMounter/DMG"

fun isDmg(path: String) = path.endsWith(".dmg", ignoreCase = true)

/**
 * The kernel can't mount a compressed .dmg, so it is unpacked to a raw .img first and that is mounted.
 * The copy is kept, and reused while the .dmg's size and date stay the same.
 * Returns the .img path, or null with the reason.
 */
suspend fun prepareDmg(file: String, p: Prog): Pair<String?, String> = withContext(Dispatchers.IO) {
    val src = File(file)
    val out = File("$DMG_CACHE/${src.length()}-${src.lastModified()}", src.nameWithoutExtension + ".img")
    if (out.isFile) return@withContext out.path to "Disk image ready"
    val part = File(out.path + ".part")
    try {
        val total = RandomAccessFile(src, "r").use { parseUdif(it).totalSectors * 512 }
        val dir = out.parentFile!!
        if (!dir.isDirectory && !dir.mkdirs()) return@withContext null to "Could not create ${dir.path}. Allow file access for the app."
        if (total > dir.usableSpace) return@withContext null to "Could not unpack: it must be at least ${human(total)} free on the phone"
        part.delete()
        p.begin("Opening DMG…", "Unpack disk image")
        val sink = FileSink(part.path, 0L)
        try {
            flashBlocking(file, sink, { false }) { done, all ->
                Live.bytes(done)
                p.at(0, "Unpacking", if (all > 0) done.toFloat() / all else -1f)
            }
        } finally { sink.close() }
        if (part.renameTo(out)) out.path to "Disk image ready" else null to "Could not save the unpacked image"
    } catch (e: Exception) {
        null to "Could not open the DMG: ${e.message}"
    } finally {
        part.delete()
    }
}
