package com.example.imgmounter

import org.tukaani.xz.XZInputStream
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

// macOS 12 and newer keep the startup system inside the installer as a "replacement" patch: a BXDIFF50
// header followed by the whole image as a pbzx stream, with nothing needed from an older system.
// The layout is inferred from public research (blacktop/ipsw), so the result is only used when it matches
// the checksum list that comes in the same installer.

const val BASE_PATCH_PATH = "AssetData/payloadv2/basesystem_patches/x86_64BaseSystem.dmg"
const val BASE_LIST_PATH = "AssetData/Restore/BaseSystem.chunklist"

/** The size of the image a chunk list describes, or null if [list] isn't a chunk list. */
fun chunklistSize(list: File): Long? {
    val data = list.readBytes()
    if (data.size < 36 || String(data, 0, 4, Charsets.US_ASCII) != "CNKL") return null
    val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val count = b.getLong(12)
    val at = b.getLong(20)
    if (count !in 1..100000 || at < 36 || at > data.size || count * 36 > data.size - at) return null
    return (0 until count.toInt()).sumOf { b.getInt(at.toInt() + it * 36).toLong() and 0xFFFFFFFFL }
}

/** Writes the [size]-byte image held in the replacement patch [patch] to [out]. */
fun unpackReplacementPatch(patch: File, out: File, size: Long, cancel: () -> Boolean, progress: (Long) -> Unit) {
    val head = ByteArray(512)
    DataInputStream(patch.inputStream()).use { it.readFully(head) }
    val text = String(head, Charsets.ISO_8859_1)
    if (!text.startsWith("BXDIFF50")) throw IOException("it uses a patch format this app can't read")
    val start = text.indexOf("pbzx")
    if (start < 0) throw IOException("it is compressed in a way this app can't read")
    DataInputStream(patch.inputStream().buffered(1 shl 20)).use { input ->
        input.readFully(ByteArray(start + 4))
        input.readLong()
        var done = 0L
        out.outputStream().buffered(1 shl 20).use { output ->
            val buf = ByteArray(1 shl 16)
            while (done < size) {
                if (cancel()) throw IOException("Cancelled")
                input.readLong()
                val stored = input.readLong()
                if (stored <= 0 || stored > (64L shl 20)) throw IOException("unexpected chunk size")
                val chunk = ByteArray(stored.toInt())
                input.readFully(chunk)
                val xz = chunk.size > 6 && chunk[0] == 0xFD.toByte() && String(chunk, 1, 4, Charsets.ISO_8859_1) == "7zXZ"
                val data: InputStream = if (xz) XZInputStream(ByteArrayInputStream(chunk)) else ByteArrayInputStream(chunk)
                while (true) {
                    val n = data.read(buf)
                    if (n < 0) break
                    done += n
                    if (done > size) throw IOException("it holds more data than expected")
                    output.write(buf, 0, n)
                }
                progress(done)
            }
        }
    }
}
