package com.example.imgmounter

import android.util.Base64
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlinx.coroutines.delay

/** One partition of a GPT drive, in 512-byte sectors. */
data class Slot(val index: Int, val start: Long, val sectors: Long, val name: String, val esp: Boolean) {
    val title get() = "${index + 1}. ${name.ifBlank { "Partition" }} · ${human(sectors * 512)}"
}

private suspend fun readDisk(path: String, sector: Long, count: Int): ByteArray {
    val (_, text) = Root.run(ns("dd if=${q(path)} bs=512 skip=$sector count=$count 2>/dev/null | base64"))
    return try { Base64.decode(text, Base64.DEFAULT) } catch (e: IllegalArgumentException) { ByteArray(0) }
}

private fun little(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

/** The partitions of a GPT drive or image at [path]; empty for MBR or unpartitioned ones. */
suspend fun gptSlots(path: String): List<Slot> {
    val head = readDisk(path, 0, 34)
    if (head.size < 34 * 512 || String(head, 512, 8, Charsets.US_ASCII) != "EFI PART") return emptyList()
    val b = little(head)
    // 128 entries of 128 bytes from sector 2 is what every common tool writes.
    if (b.getLong(512 + 72) != 2L || b.getInt(512 + 84) != 128) return emptyList()
    val count = minOf(b.getInt(512 + 80), 128)
    val espType = byteArrayOf(0x28, 0x73, 0x2A, 0xC1.toByte(), 0x1F, 0xF8.toByte(), 0xD2.toByte(), 0x11,
        0xBA.toByte(), 0x4B, 0x00, 0xA0.toByte(), 0xC9.toByte(), 0x3E, 0xC9.toByte(), 0x3B)
    return (0 until count).mapNotNull { i ->
        val at = 1024 + i * 128
        val type = head.copyOfRange(at, at + 16)
        if (type.all { it == 0.toByte() }) return@mapNotNull null
        val first = b.getLong(at + 32)
        val name = String(head, at + 56, 72, Charsets.UTF_16LE).trimEnd('\u0000')
        Slot(i, first, b.getLong(at + 40) - first + 1, name, type.contentEquals(espType))
    }
}

/**
 * Gives a partition the Mac (HFS+) type, so the Mac's startup menu looks at it. Both copies of the
 * partition table are updated with new checksums. Returns why not, or null when done.
 */
suspend fun markHfs(path: String, slot: Slot, work: File): String? {
    // 48465300-0000-11AA-AA11-00306543ECAC as stored on disk
    val hfs = intArrayOf(0x00, 0x53, 0x46, 0x48, 0x00, 0x00, 0xAA, 0x11, 0xAA, 0x11, 0x00, 0x30, 0x65, 0x43, 0xEC, 0xAC)
    val header = readDisk(path, 1, 1)
    if (header.size != 512 || String(header, 0, 8, Charsets.US_ASCII) != "EFI PART") return "the partition table could not be read"
    val entries = readDisk(path, 2, 32)
    if (entries.size != 32 * 512) return "the partition table could not be read"
    val backupLba = little(header).getLong(32)
    val backup = readDisk(path, backupLba, 1)
    if (backup.size != 512 || String(backup, 0, 8, Charsets.US_ASCII) != "EFI PART") return "the backup partition table is damaged"
    hfs.forEachIndexed { i, v -> entries[slot.index * 128 + i] = v.toByte() }
    val count = little(header).getInt(80)
    val entriesCrc = CRC32().apply { update(entries, 0, count * 128) }.value.toInt()
    fun seal(h: ByteArray) {
        val b = little(h)
        val size = b.getInt(12)
        b.putInt(88, entriesCrc)
        b.putInt(16, 0)
        b.putInt(16, CRC32().apply { update(h, 0, size) }.value.toInt())
    }
    seal(header); seal(backup)
    val backupEntries = little(backup).getLong(72)
    var n = 0
    // Backup first: if this is interrupted, the main table is still the old, valid one.
    for ((lba, data) in listOf(backupEntries to entries, backupLba to backup, 2L to entries, 1L to header)) {
        val part = File(work, "gpt${n++}").apply { writeBytes(data) }
        val (code, _) = Root.run(ns("dd if=${q(part.absolutePath)} of=${q(path)} bs=512 seek=$lba conv=notrunc 2>/dev/null"))
        part.delete()
        if (code != 0) return "the partition table could not be written"
    }
    Root.run(ns("sync; blockdev --rereadpt ${q(path)} 2>/dev/null"))
    return null
}

/** The USB disks, looked for again every few seconds while none is found, so a drive plugged in later appears. */
@Composable
fun rememberUsbBlocks(active: Boolean, refresh: Int): List<UsbBlock> {
    var drives by remember { mutableStateOf<List<UsbBlock>>(emptyList()) }
    LaunchedEffect(active, refresh) {
        drives = emptyList()
        while (active) {
            drives = usbBlocks()
            if (drives.isNotEmpty()) break
            delay(3000)
        }
    }
    return drives
}

/** What to try when a plugged-in drive doesn't appear. */
@Composable
fun UsbHint() {
    // Says what the phone actually sees, so the person knows what to try.
    var why by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        while (true) { why = usbProblem(); delay(3000) }
    }
    Text(
        why.ifEmpty { "Still nothing? Reconnect the drive and adapter, and check that OTG is switched on." },
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}
