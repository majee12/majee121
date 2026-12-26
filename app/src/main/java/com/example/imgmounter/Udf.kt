package com.example.imgmounter

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Just enough UDF to find a file inside a Windows ISO without mounting it: many phone kernels have no UDF driver.
 * The result is the file's byte range in the ISO, which a read-only loop device can expose.
 */
object Udf {
    private const val SECTOR = 2048L

    data class Range(val offset: Long, val length: Long)

    private class Extent(val block: Long, val length: Long)
    private class Entry(val size: Long, val extents: List<Extent>, val inline: ByteArray?)

    private fun ByteBuffer.u8(at: Int) = get(at).toInt() and 0xff
    private fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 0xffff
    private fun ByteBuffer.u32(at: Int) = getInt(at).toLong() and 0xffffffffL
    private fun ByteBuffer.tag() = u16(0)

    private fun RandomAccessFile.read(offset: Long, length: Int): ByteBuffer {
        val b = ByteArray(length)
        seek(offset)
        readFully(b)
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun RandomAccessFile.sector(n: Long) = read(n * SECTOR, SECTOR.toInt())

    /** The byte range of [path], such as "sources/install.wim", or null if the ISO has no such file. */
    fun find(iso: File, path: String): Range? {
        RandomAccessFile(iso, "r").use { f ->
            val anchor = f.sector(256)
            if (anchor.tag() != 2) throw IOException("This is not a UDF ISO")
            val sequence = anchor.u32(20)
            var partition = -1L
            var fileSet = -1L
            for (i in 0 until anchor.u32(16) / SECTOR) {
                val d = f.sector(sequence + i)
                when (d.tag()) {
                    5 -> partition = d.u32(188)
                    6 -> fileSet = d.u32(252)
                    8 -> break
                }
            }
            if (partition < 0 || fileSet < 0) throw IOException("Unsupported UDF layout")
            val set = f.sector(partition + fileSet)
            if (set.tag() != 256) throw IOException("Unsupported UDF layout")

            var entry = entry(f, partition, set.u32(404))
            for (name in path.split('/')) {
                val next = child(f, partition, entry, name) ?: return null
                entry = entry(f, partition, next)
            }

            // A loop device needs one unbroken run; large files are split into several extents that follow each other.
            val first = entry.extents.firstOrNull() ?: throw IOException("$path is empty")
            var end = first.block
            for (e in entry.extents) {
                if (e.block != end) throw IOException("$path is fragmented inside this ISO")
                end += (e.length + SECTOR - 1) / SECTOR
            }
            return Range((partition + first.block) * SECTOR, (entry.size + SECTOR - 1) / SECTOR * SECTOR)
        }
    }

    /** Reads a File Entry (261) or Extended File Entry (266). */
    private fun entry(f: RandomAccessFile, partition: Long, block: Long): Entry {
        val d = f.sector(partition + block)
        val extended = d.tag() == 266
        if (!extended && d.tag() != 261) throw IOException("Unsupported UDF file entry")
        val type = d.u16(34) and 7
        val size = d.getLong(56)
        val attributes = d.u32(if (extended) 208 else 168).toInt()
        val bytes = d.u32(if (extended) 212 else 172).toInt()
        var at = (if (extended) 216 else 176) + attributes
        if (type == 3) return Entry(size, emptyList(), d.array().copyOfRange(at, at + bytes))
        if (type != 0 && type != 1) throw IOException("Unsupported UDF allocation type")
        val step = if (type == 0) 8 else 16
        val end = at + bytes
        val extents = mutableListOf<Extent>()
        while (at + step <= end) {
            val raw = d.u32(at)
            val length = raw and 0x3fffffffL
            if (length == 0L) break
            if (raw shr 30 != 0L) throw IOException("Unsupported UDF extent")
            extents += Extent(d.u32(at + 4), length)
            at += step
        }
        return Entry(size, extents, null)
    }

    /** Looks [name] up in a directory, ignoring case, and returns the block of its file entry. */
    private fun child(f: RandomAccessFile, partition: Long, dir: Entry, name: String): Long? {
        if (dir.size > 4L shl 20) throw IOException("Unsupported UDF directory")
        val data = dir.inline ?: ByteArray(dir.size.toInt()).also { out ->
            var at = 0
            for (e in dir.extents) {
                val n = minOf(e.length, (out.size - at).toLong()).toInt()
                f.seek((partition + e.block) * SECTOR)
                f.readFully(out, at, n)
                at += n
            }
        }
        val d = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var at = 0
        while (at + 38 <= data.size && d.u16(at) == 257) {
            val flags = d.u8(at + 18)
            val nameLength = d.u8(at + 19)
            val use = d.u16(at + 36)
            val start = at + 38 + use
            // Flag 4 is a deleted entry, 8 is the parent directory.
            if (flags and 12 == 0 && nameLength > 1) {
                val charset = if (d.u8(start) == 16) Charsets.UTF_16BE else Charsets.ISO_8859_1
                if (String(data, start + 1, nameLength - 1, charset).equals(name, ignoreCase = true)) return d.u32(at + 24)
            }
            at += (38 + use + nameLength + 3) and 3.inv()
        }
        return null
    }
}
