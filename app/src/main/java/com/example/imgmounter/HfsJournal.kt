package com.example.imgmounter

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

// Writes an HFS+ volume's unfinished journal transactions to their places, as a Mac does when it next mounts
// the disk. The Linux fsck_hfs can't do this. Layout and checksum follow Apple's hfs_journal.c.

private const val JOURNALED = 0x2000
private const val JOURNAL_MAGIC = 0x4A4E4C78
private const val ENDIAN = 0x12345678
private const val CHECK_BLOCKS = 1

private fun checksum(b: ByteArray, from: Int, length: Int): Int {
    var sum = 0
    for (i in from until from + length) sum = (sum shl 8) xor (sum + (b[i].toInt() and 0xFF))
    return sum.inv()
}

/** The checksum of [length] bytes with the four at [field], where it is stored, counted as zero. */
private fun headerSum(b: ByteArray, length: Int, field: Int): Int =
    checksum(b.copyOf(length).also { it.fill(0, field, field + 4) }, 0, length)

private fun bad(what: String): Nothing = throw IOException("The journal is damaged ($what), so nothing was changed")

/**
 * Replays the journal of the HFS+ volume that starts at the beginning of [disk]. Returns the number of blocks
 * written, 0 when there was nothing to do. Everything is checked before the first write, and the journal is
 * only marked empty at the end, so an interrupted replay can simply be run again.
 */
fun replayHfsJournal(disk: PDisk): Int {
    val head = ByteBuffer.wrap(disk.read(1024, 512))
    val signature = head.getShort(0).toInt()
    if (signature != 0x482B && signature != 0x4858) return 0
    if (head.getInt(4) and JOURNALED == 0) return 0
    val blockSize = head.getInt(40).toLong() and 0xFFFFFFFFL
    val volume = (head.getInt(44).toLong() and 0xFFFFFFFFL) * blockSize
    val info = ByteBuffer.wrap(disk.read((head.getInt(12).toLong() and 0xFFFFFFFFL) * blockSize, 512))
    val flags = info.getInt(0)
    if (flags and 1 == 0) throw IOException("The journal is on another device")
    if (flags and 4 != 0) return 0 // not initialised yet, so it holds nothing
    val journalAt = info.getLong(36)

    val headerBytes = disk.read(journalAt, 512)
    val header = ByteBuffer.wrap(headerBytes)
    if (header.getInt(4) != ENDIAN) header.order(ByteOrder.LITTLE_ENDIAN)
    val order = header.order()
    if (header.getInt(0) != JOURNAL_MAGIC || header.getInt(4) != ENDIAN) bad("unknown header")
    if (header.getInt(36) != headerSum(headerBytes, 44, 36)) bad("header checksum")
    val start = header.getLong(8)
    val end = header.getLong(16)
    val size = header.getLong(24)
    val listSize = header.getInt(32)
    val sector = header.getInt(40)
    if (start == end) return 0
    if (sector !in 512..65536 || sector % 512 != 0 || listSize < sector || listSize > 1 shl 20 || listSize % sector != 0 ||
        size <= sector + listSize || journalAt + size > volume || start !in sector.toLong() until size || end !in sector.toLong()..size
    ) bad("impossible sizes")

    // The journal is a ring: what runs past its end continues just after the header.
    fun wrap(at: Long) = if (at >= size) sector + (at - size) else at
    fun readRing(at: Long, length: Int): ByteArray {
        val first = minOf(length.toLong(), size - at).toInt()
        val out = disk.read(journalAt + at, first)
        return if (first == length) out else out + disk.read(journalAt + sector, length - first)
    }

    // Disk sector to where its newest copy sits in the journal: later transactions replace earlier ones.
    val newest = LinkedHashMap<Long, Long>()
    var at = start
    var walked = 0L
    while (at != wrap(end)) {
        val list = readRing(at, listSize)
        val h = ByteBuffer.wrap(list).order(order)
        if (h.getInt(8) != headerSum(list, 32, 8)) bad("block list checksum")
        val count = h.getShort(2).toInt() and 0xFFFF
        val checkData = h.getInt(12) and CHECK_BLOCKS != 0
        if (count < 1 || 16 + count * 16 > listSize) bad("block count")
        var data = wrap(at + listSize)
        walked += listSize
        // Entry 0 only links the lists together.
        for (i in 1 until count) {
            val entry = 16 + i * 16
            val number = h.getLong(entry)
            val length = h.getInt(entry + 8)
            if (length <= 0 || length % 512 != 0 || length >= size) bad("block size")
            if (number != -1L) {
                if (number < 0 || number > volume / sector || number * sector + length > volume) bad("block outside the volume")
                val stored = h.getInt(entry + 12)
                if (checkData && stored != 0) {
                    val block = readRing(data, length)
                    if (checksum(block, 0, block.size) != stored) bad("data checksum")
                }
                for (s in 0 until length / 512) newest[number * sector / 512 + s] = wrap(data + s * 512L)
            }
            data = wrap(data + length)
            walked += length
            if (walked > size) bad("it loops")
        }
        at = data
    }

    // Neighbouring sectors are written together: every write is one command on the phone.
    val sectors = newest.keys.sorted()
    var i = 0
    while (i < sectors.size) {
        var n = 1
        while (i + n < sectors.size && n < 2048 && sectors[i + n] == sectors[i] + n) n++
        val out = ByteArray(n * 512)
        var k = 0
        while (k < n) {
            val from = newest.getValue(sectors[i + k])
            var run = 1
            while (k + run < n && newest.getValue(sectors[i + k + run]) == from + run * 512L) run++
            readRing(from, run * 512).copyInto(out, k * 512)
            k += run
        }
        disk.write(sectors[i] * 512, out)
        i += n
    }

    header.putLong(8, end)
    header.putInt(36, headerSum(headerBytes, 44, 36))
    disk.write(journalAt, headerBytes)
    return sectors.size
}
