package com.example.imgmounter

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

// =============================================================================================
// Windows To Go, direct-boot path. Steps 1 and 2 of 5:
//   1. GPT layout: 200 MiB EFI System partition, then one NTFS partition for Windows.
//   2. Format the NTFS partition with the bundled mkntfs (run on a standalone image file, then copied in).
// Steps 3 to 5 (apply the WIM, write boot files and BCD, portable-mode registry edits) come next.
// The EFI partition is left empty here.
// =============================================================================================

/** 200 MiB EFI System partition. */
const val WTG_ESP_SECTORS = 409600L

private const val SECTOR = 512L
private const val ALIGN = 2048L          // 1 MiB alignment
private const val GPT_TAIL_SECTORS = 33L // backup entries (32) + backup header (1)
private const val GPT_HEAD_SECTORS = 34L // protective MBR + primary header + entries
private const val MIN_NTFS_BYTES = 8L shl 30

class WtgLayout(val espLba: Long, val espSectors: Long, val ntfsLba: Long, val ntfsSectors: Long, val diskSectors: Long)

/** Computes the partitions for a disk of [diskSectors] 512-byte sectors. */
fun wtgLayout(diskSectors: Long): WtgLayout {
    val espLba = ALIGN
    val ntfsLba = espLba + WTG_ESP_SECTORS
    val lastUsable = diskSectors - GPT_HEAD_SECTORS           // last usable LBA of a GPT disk
    val raw = lastUsable - ntfsLba + 1
    val ntfsSectors = raw / ALIGN * ALIGN
    if (ntfsSectors * SECTOR < MIN_NTFS_BYTES) throw IOException("The disk is too small for Windows To Go (at least 8 GB is needed)")
    return WtgLayout(espLba, WTG_ESP_SECTORS, ntfsLba, ntfsSectors, diskSectors)
}

/** GPT head (protective MBR, headers, entries) and tail (backup entries and header) for the two partitions. */
fun wtgGpt(l: WtgLayout, label: String): Pair<ByteArray, ByteArray> =
    gptLayoutN(
        listOf(
            GptPart(GPT_ESP, l.espLba, l.espSectors, "EFI"),
            GptPart(GPT_BASIC, l.ntfsLba, l.ntfsSectors, label)
        ),
        l.diskSectors
    )

/**
 * The same two partitions in an MBR table: an active FAT32 system partition, then NTFS. The head and tail are
 * as long as GPT's and otherwise zero, so writing them also removes any old GPT from the drive.
 */
fun wtgMbr(l: WtgLayout, signature: Int): Pair<ByteArray, ByteArray> {
    if (l.diskSectors > 0xFFFFFFFFL) throw IOException("MBR only works up to 2 TB. Choose GPT for this drive.")
    val head = ByteArray((GPT_HEAD_SECTORS * SECTOR).toInt())
    val m = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
    MBR_BOOT_CODE.copyInto(head)                 // Legacy BIOS; UEFI firmware ignores it
    m.putInt(440, signature)
    fun entry(o: Int, active: Int, type: Int, lba: Long, n: Long) {
        m.put(o, active.toByte()); m.put(o + 1, 0xFE.toByte()); m.put(o + 2, 0xFF.toByte()); m.put(o + 3, 0xFF.toByte())
        m.put(o + 4, type.toByte()); m.put(o + 5, 0xFE.toByte()); m.put(o + 6, 0xFF.toByte()); m.put(o + 7, 0xFF.toByte())
        m.putInt(o + 8, lba.toInt()); m.putInt(o + 12, n.toInt())
    }
    entry(446, 0x80, 0x0C, l.espLba, l.espSectors)
    entry(462, 0x00, 0x07, l.ntfsLba, l.ntfsSectors)
    m.put(510, 0x55); m.put(511, 0xAA.toByte())
    return head to ByteArray((GPT_TAIL_SECTORS * SECTOR).toInt())
}

/**
 * Formats a standalone NTFS image of exactly [sectors] sectors in [file] with the bundled mkntfs.
 * It runs as the app's own process (no root needed); only the file in the app cache is touched.
 */
fun formatNtfsFile(mkntfs: String, file: File, sectors: Long, label: String): Pair<Boolean, String> {
    if (!File(mkntfs).canExecute()) return false to "mkntfs isn't bundled in this build (see scripts/build-drivers.sh)"
    RandomAccessFile(file, "rw").use { it.setLength(sectors * SECTOR) }
    val p = try {
        ProcessBuilder(mkntfs, "-Q", "-F", "-L", label.take(32), file.absolutePath).redirectErrorStream(true).start()
    } catch (e: IOException) {
        return false to "Could not start mkntfs: " + (e.message ?: "unknown error")
    }
    val out = p.inputStream.bufferedReader().readText()
    val code = p.waitFor()
    return if (code == 0) true to "NTFS formatted" else false to ("mkntfs failed: " + out.trim().takeLast(300))
}

/** Checks the boot sector of a formatted image: NTFS OEM id and the 0x55AA signature. */
fun isNtfsBootSector(file: File): Boolean {
    RandomAccessFile(file, "r").use { raf ->
        val b = ByteArray(512)
        if (raf.read(b) != 512) return false
        return String(b, 3, 8, Charsets.US_ASCII) == "NTFS    " && (b[510].toInt() and 0xFF) == 0x55 && (b[511].toInt() and 0xFF) == 0xAA
    }
}

/**
 * Writes the two-partition GPT disk to [sink]: GPT head, empty EFI region (filled in step 4), the formatted NTFS
 * partition streamed from [ntfsImage], then the backup GPT. Only sequential writes, so it works on USB and files.
 */
fun writeWtgDisk(
    sink: Sink, l: WtgLayout, head: ByteArray, tail: ByteArray, ntfsImage: File,
    cancel: () -> Boolean, progress: (Long, Long) -> Unit
) {
    val total = l.diskSectors * SECTOR
    val ntfsBytes = l.ntfsSectors * SECTOR
    if (ntfsImage.length() != ntfsBytes) throw IOException("The NTFS image has the wrong size")
    sink.write(head, 0, head.size)
    sink.zeros(l.espLba * SECTOR - head.size)
    sink.zeros(l.espSectors * SECTOR)
    val buf = ByteArray(1 shl 20)
    var done = 0L
    ntfsImage.inputStream().use { s ->
        while (done < ntfsBytes) {
            if (cancel()) throw IOException("Cancelled")
            val n = s.read(buf, 0, minOf(buf.size.toLong(), ntfsBytes - done).toInt())
            if (n < 0) throw IOException("The NTFS image ended early")
            sink.write(buf, 0, n)
            done += n
            progress(done, ntfsBytes)
        }
    }
    val tailOffset = (l.diskSectors - GPT_TAIL_SECTORS) * SECTOR
    val gap = tailOffset - (l.ntfsLba * SECTOR + ntfsBytes)
    if (gap < 0) throw IOException("Layout overlaps the backup GPT")
    sink.zeros(gap)
    sink.write(tail, 0, tail.size)
    if (total != tailOffset + tail.size) throw IOException("Internal layout size mismatch")
    sink.finish()
}

/**
 * Steps 1 and 2 together: lay out the disk, format NTFS in [workDir], and write the partitioned disk to [sink].
 * [diskSectors] is the disk size in 512-byte sectors (for a USB drive, the drive's own size).
 */
fun buildWtgPartitions(
    sink: Sink, diskSectors: Long, label: String, mkntfs: String, workDir: File,
    cancel: () -> Boolean, progress: (Long, Long) -> Unit
): String {
    if (sink.logicalSector != 512) throw IOException("This drive uses " + sink.logicalSector + "-byte sectors. Windows To Go here needs 512-byte sectors.")
    if (sink.capacity != Long.MAX_VALUE && sink.capacity / SECTOR < diskSectors) throw IOException("The drive is smaller than the requested size")
    val lbl = label.replace(Regex("[^A-Za-z0-9 _.-]"), "").take(32).ifEmpty { "WTG" }
    val l = wtgLayout(diskSectors)
    val (head, tail) = wtgGpt(l, lbl)
    val img = File(workDir, "wtg-ntfs.img")
    img.delete()
    try {
        val (ok, msg) = formatNtfsFile(mkntfs, img, l.ntfsSectors, lbl)
        if (!ok) throw IOException(msg)
        if (!isNtfsBootSector(img)) throw IOException("mkntfs produced an image without a valid NTFS boot sector")
        writeWtgDisk(sink, l, head, tail, img, cancel, progress)
    } finally {
        img.delete()
    }
    return "Partitioned: 200 MB EFI (empty for now) + " + human(l.ntfsSectors * SECTOR) + " NTFS \"" + lbl + "\"."
}
