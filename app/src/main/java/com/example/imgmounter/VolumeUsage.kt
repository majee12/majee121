package com.example.imgmounter

import android.util.Base64
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bytes used and bytes in total of one volume. */
data class Usage(val used: Long, val total: Long) {
    val free get() = (total - used).coerceAtLeast(0)
}

/** Smaller text for the screens that list a volume's properties. */
@Composable
fun CompactText(content: @Composable () -> Unit) {
    val d = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(d.density, d.fontScale * 0.85f), content = content)
}

private suspend fun readBytesAt(path: String, at: Long, length: Int): ByteArray {
    val skip = at / 512
    val lead = (at % 512).toInt()
    val count = (lead + length + 511) / 512
    val (_, text) = Root.run(ns("dd if=${q(path)} bs=512 skip=$skip count=$count 2>/dev/null | base64"))
    val all = try { Base64.decode(text, Base64.DEFAULT) } catch (e: IllegalArgumentException) { ByteArray(0) }
    return if (all.size >= lead + length) all.copyOfRange(lead, lead + length) else ByteArray(0)
}

private fun le(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
private fun ByteBuffer.u8(at: Int) = get(at).toInt() and 0xff
private fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 0xffff
private fun ByteBuffer.u32(at: Int) = getInt(at).toLong() and 0xffffffffL
private fun text(b: ByteArray, at: Int, n: Int) = String(b, at, n, Charsets.US_ASCII)

/**
 * How full the volume at [offset] is, read from its own records, so it works without mounting.
 * Null for file systems that don't keep a count this can read (APFS, F2FS and so on).
 */
suspend fun volumeUsage(path: String, offset: Long): Usage? = try {
    val head = readBytesAt(path, offset, 2048)
    if (head.size < 2048) null else {
        val b = le(head)
        val be = ByteBuffer.wrap(head)
        when {
            text(head, 3, 8) == "NTFS    " -> ntfsUsage(path, offset, b)
            text(head, 3, 8) == "EXFAT   " -> {
                val total = b.getLong(72) shl b.u8(108)
                val percent = b.u8(112)
                if (percent <= 100) Usage(total * percent / 100, total) else null
            }
            text(head, 82, 5) == "FAT32" -> {
                val bytes = b.u16(11).toLong()
                val cluster = bytes * b.u8(13)
                val clusters = (b.u32(32) - b.u16(14) - b.u8(16) * b.u32(36)) / b.u8(13)
                val info = le(readBytesAt(path, offset + b.u16(48) * bytes, 512))
                val free = info.u32(488)
                if (free <= clusters) Usage((clusters - free) * cluster, clusters * cluster) else null
            }
            text(head, 54, 5) == "FAT16" -> {
                val bytes = b.u16(11)
                val per = b.u8(13)
                val sectors = if (b.u16(19) != 0) b.u16(19).toLong() else b.u32(32)
                val fatSize = b.u16(22)
                val rootSectors = (b.u16(17) * 32 + bytes - 1) / bytes
                val clusters = ((sectors - b.u16(14) - b.u8(16) * fatSize - rootSectors) / per).toInt()
                val fat = le(readBytesAt(path, offset + b.u16(14).toLong() * bytes, (clusters + 2) * 2))
                val used = (2 until clusters + 2).count { fat.u16(it * 2) != 0 }
                Usage(used.toLong() * per * bytes, clusters.toLong() * per * bytes)
            }
            be.getShort(1024).toInt() == 0x482B || be.getShort(1024).toInt() == 0x4858 -> {
                val block = be.u32(1064)
                val total = be.u32(1068)
                Usage((total - be.u32(1072)) * block, total * block)
            }
            b.u16(1080) == 0xEF53 -> {
                val block = 1024L shl b.u32(1048).toInt()
                val wide = b.u32(1120) and 0x80 != 0L
                val total = b.u32(1028) + if (wide) b.u32(1360) shl 32 else 0L
                val free = b.u32(1036) + if (wide) b.u32(1368) shl 32 else 0L
                Usage((total - free) * block, total * block)
            }
            else -> null
        }?.takeIf { it.total > 0 && it.used in 0..it.total }
    }
} catch (e: RuntimeException) { null } // damaged or unusual records: show no figure rather than a wrong one

/** NTFS keeps one bit per cluster in the file $Bitmap, which is record 6 of the master file table. */
private suspend fun ntfsUsage(path: String, offset: Long, boot: ByteBuffer): Usage? {
    val per = boot.u8(13).let { if (it > 128) 1 shl (256 - it) else it }
    val cluster = boot.u16(11).toLong() * per
    val clusters = boot.getLong(40) / per
    val size = boot.get(64).toInt()
    val recordSize = if (size < 0) 1 shl -size else (size * cluster).toInt()
    val record = readBytesAt(path, offset + boot.getLong(48) * cluster + 6L * recordSize, recordSize)
    if (record.size < recordSize || text(record, 0, 4) != "FILE") return null
    val r = le(record)
    val fix = r.u16(4)
    for (i in 1 until r.u16(6)) System.arraycopy(record, fix + 2 * i, record, i * 512 - 2, 2)
    var at = r.u16(20)
    while (at + 24 < recordSize && r.getInt(at) != -1) {
        if (r.getInt(at) == 0x80 && r.u8(at + 8) == 1) {
            var run = at + r.u16(at + 32)
            var lcn = 0L
            var left = (clusters + 7) / 8
            if (left > (16L shl 20)) return null
            var used = 0L
            while (left > 0 && r.u8(run) != 0) {
                val lengthBytes = r.u8(run) and 15
                val offsetBytes = r.u8(run) shr 4
                var length = 0L
                for (i in lengthBytes downTo 1) length = (length shl 8) or r.u8(run + i).toLong()
                var delta = 0L
                for (i in offsetBytes downTo 1) delta = (delta shl 8) or r.u8(run + lengthBytes + i).toLong()
                if (offsetBytes in 1..7 && delta and (1L shl (offsetBytes * 8 - 1)) != 0L) delta -= 1L shl (offsetBytes * 8)
                lcn += delta
                val take = minOf(left, length * cluster).toInt()
                val bits = readBytesAt(path, offset + lcn * cluster, take)
                if (bits.size < take) return null
                for (byte in bits) used += Integer.bitCount(byte.toInt() and 0xff)
                left -= take
                run += 1 + lengthBytes + offsetBytes
            }
            return if (left <= 0) Usage(minOf(used, clusters) * cluster, clusters * cluster) else null
        }
        val step = r.getInt(at + 4)
        if (step <= 0) break
        at += step
    }
    return null
}
