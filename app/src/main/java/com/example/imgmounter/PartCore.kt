package com.example.imgmounter

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.zip.CRC32

/** Anything that can be read and written in 512-byte sectors: an image file or a USB drive. */
interface PDisk {
    val size: Long
    fun read(off: Long, len: Int): ByteArray
    fun write(off: Long, data: ByteArray)
    /** Many small reads at once, so a slow transport can batch them. */
    fun readMany(offs: LongArray, len: Int): List<ByteArray> = offs.map { read(it, len) }
}

class FilePDisk(file: File) : PDisk, AutoCloseable {
    private val f = RandomAccessFile(file, "rw")
    override val size = f.length()
    override fun read(off: Long, len: Int): ByteArray {
        val n = minOf(len.toLong(), (size - off).coerceAtLeast(0)).toInt()
        val b = ByteArray(n); f.seek(off); f.readFully(b); return b
    }
    override fun write(off: Long, data: ByteArray) {
        if (off < 0 || off + data.size > size) throw IOException("Write outside the disk")
        f.seek(off); f.write(data)
    }
    override fun close() = f.close()
}

// Little- and big-endian helpers. Out-of-range reads give 0, so damaged structures can't crash a scan.
internal object Bin {
    fun u8(b: ByteArray, o: Int): Int = if (o >= 0 && o < b.size) b[o].toInt() and 255 else 0
    fun le(b: ByteArray, o: Int, n: Int): Long { var r = 0L; for (i in n - 1 downTo 0) r = (r shl 8) or u8(b, o + i).toLong(); return r }
    fun be(b: ByteArray, o: Int, n: Int): Long { var r = 0L; for (i in 0 until n) r = (r shl 8) or u8(b, o + i).toLong(); return r }
    fun putLe(b: ByteArray, o: Int, n: Int, v: Long) { for (i in 0 until n) b[o + i] = (v ushr (8 * i)).toByte() }
    fun putBe(b: ByteArray, o: Int, n: Int, v: Long) { for (i in 0 until n) b[o + i] = (v ushr (8 * (n - 1 - i))).toByte() }
    fun text(b: ByteArray, o: Int, n: Int): String =
        if (o + n > b.size) "" else String(b, o, n, Charsets.ISO_8859_1).substringBefore('\u0000').trimEnd()
    fun has(b: ByteArray, o: Int, s: String) = o + s.length <= b.size && s.indices.all { b[o + it].toInt() and 255 == s[it].code }
    fun zero(b: ByteArray) = b.all { it.toInt() == 0 }
    fun crc(b: ByteArray, len: Int = b.size): Long = CRC32().apply { update(b, 0, len) }.value
    fun guid(b: ByteArray, o: Int): String {
        fun h(i: Int) = "%02X".format(u8(b, o + i))
        return h(3) + h(2) + h(1) + h(0) + "-" + h(5) + h(4) + "-" + h(7) + h(6) + "-" + h(8) + h(9) + "-" + (10..15).joinToString("") { h(it) }
    }
    fun guidBytes(s: String): ByteArray {
        val h = s.replace("-", "")
        val r = ByteArray(16) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return byteArrayOf(r[3], r[2], r[1], r[0], r[5], r[4], r[7], r[6]) + r.copyOfRange(8, 16)
    }
    fun newGuid(): ByteArray = guidBytes(UUID.randomUUID().toString().uppercase())
}

enum class Scheme { GPT, MBR, APM, NONE }

/** One partition. [type] is a GPT type GUID, "0x.." for MBR, or an Apple partition type. */
class PEntry(
    val start: Long, val count: Long, val type: String, val name: String = "",
    val slot: Int = -1, val attrs: Long = 0, val guid: ByteArray? = null,
    val active: Boolean = false, val logical: Boolean = false, val locked: Boolean = false, val raw: ByteArray? = null
) {
    val end get() = start + count
    fun with(type: String = this.type, name: String = this.name, active: Boolean = this.active, slot: Int = this.slot) =
        PEntry(start, count, type, name, slot, attrs, guid, active, logical, locked, raw)
}

class PTable(
    val scheme: Scheme, val sectors: Long, val entries: List<PEntry>,
    val diskGuid: ByteArray? = null, val firstUsable: Long = 0, val lastUsable: Long = 0,
    val gptSlots: Int = 128, val readOnly: String? = null, val warnings: List<String> = emptyList(),
    /** True when a GPT copy is missing or bad and writing the table again would fix it. */
    val damaged: Boolean = false
) {
    fun with(entries: List<PEntry>) = PTable(scheme, sectors, entries, diskGuid, firstUsable, lastUsable, gptSlots, readOnly, warnings, damaged)
}

object Parts {
    const val SEC = 512L
    const val ALIGN = 2048L

    const val MS_DATA = "EBD0A0A2-B9E5-4433-87C0-68B6B72699C7"
    const val LINUX = "0FC63DAF-8483-4772-8E79-3D69D8477DE4"
    const val ESP = "C12A7328-F81F-11D2-BA4B-00A0C93EC93B"
    const val HFS = "48465300-0000-11AA-AA11-00306543ECAC"
    const val APFS = "7C3457EF-0000-11AA-AA11-00306543ECAC"

    private val GPT_TYPES = listOf(
        MS_DATA to "Windows / USB data", LINUX to "Linux data", ESP to "EFI System", HFS to "Apple HFS+", APFS to "Apple APFS",
        "426F6F74-0000-11AA-AA11-00306543ECAC" to "Apple Boot / Recovery",
        "53746F72-6167-11AA-AA11-00306543ECAC" to "Apple Core Storage",
        "52414944-0000-11AA-AA11-00306543ECAC" to "Apple RAID",
        "E3C9E316-0B5C-4DB8-817D-F92DF00215AE" to "Microsoft Reserved",
        "0657FD6D-A4AB-43C4-84E5-0933C84B4F4F" to "Linux swap"
    )
    private val MBR_TYPES = listOf(
        "0x0C" to "FAT32", "0x07" to "NTFS / exFAT", "0x83" to "Linux", "0xAF" to "Apple HFS / APFS", "0xAB" to "Apple Boot",
        "0xEF" to "EFI System", "0x0E" to "FAT16", "0x82" to "Linux swap", "0x0F" to "Extended", "0x05" to "Extended", "0x85" to "Extended"
    )
    private val APM_TYPES = listOf(
        "Apple_HFS" to "Apple HFS / HFS+", "Apple_APFS" to "Apple APFS", "Apple_Boot" to "Apple Boot", "DOS_FAT_32" to "FAT32",
        "Windows_NTFS" to "NTFS", "Linux" to "Linux", "Apple_partition_map" to "Partition map"
    )

    fun types(s: Scheme): List<Pair<String, String>> = when (s) {
        Scheme.GPT -> GPT_TYPES
        Scheme.MBR -> MBR_TYPES.filter { it.second != "Extended" }
        Scheme.APM -> APM_TYPES.filter { it.first != "Apple_partition_map" }
        Scheme.NONE -> emptyList()
    }
    fun typeName(s: Scheme, t: String): String =
        (when (s) { Scheme.GPT -> GPT_TYPES; Scheme.MBR -> MBR_TYPES; else -> APM_TYPES }).firstOrNull { it.first == t }?.second ?: t

    /** The partition type that matches a file system, so other systems recognise what is inside. */
    fun typeFor(s: Scheme, fs: String): String = when (s) {
        Scheme.GPT -> when (fs) { "ext2", "ext3", "ext4", "f2fs" -> LINUX; "hfsplus", "hfs" -> HFS; "apfs" -> APFS; else -> MS_DATA }
        Scheme.MBR -> when (fs) { "ext2", "ext3", "ext4", "f2fs" -> "0x83"; "hfsplus", "hfs", "apfs" -> "0xAF"; "fat32" -> "0x0C"; else -> "0x07" }
        else -> when (fs) { "ext2", "ext3", "ext4", "f2fs" -> "Linux"; "apfs" -> "Apple_APFS"; "fat32" -> "DOS_FAT_32"; "ntfs" -> "Windows_NTFS"; else -> "Apple_HFS" }
    }

    fun isExtended(t: String) = t == "0x05" || t == "0x0F" || t == "0x85"

    // ---------- Reading ----------

    fun load(d: PDisk): PTable {
        val n = d.size / SEC
        if (n < 68) return PTable(Scheme.NONE, n, emptyList())
        val s0 = d.read(0, 512)
        val s1 = d.read(SEC, 512)
        val mbrSig = Bin.le(s0, 510, 2) == 0xAA55L
        val protective = mbrSig && (0 until 4).any { Bin.u8(s0, 446 + 16 * it + 4) == 0xEE }
        if (Bin.has(s1, 0, "EFI PART") || protective) {
            val primary = gpt(d, 1, n)
            var alt = if (primary != null) Bin.le(s1, 32, 8) else n - 1
            if (alt <= 1 || alt >= n) alt = n - 1
            val backup = gpt(d, alt, n) ?: if (alt != n - 1) gpt(d, n - 1, n) else null
            val best = primary ?: backup
            if (best != null) {
                val warn = ArrayList<String>()
                if (primary == null) warn += "The main GPT is damaged. Showing the backup copy."
                if (backup == null) warn += "The backup GPT is missing or damaged."
                else if (primary != null && alt != n - 1) warn += "The backup GPT is not at the end of the disk."
                val hybrid = (0 until 4).count { Bin.u8(s0, 446 + 16 * it + 4) != 0 } > 1
                if (hybrid) warn += "Hybrid MBR (Boot Camp style): only the GPT is edited."
                return PTable(Scheme.GPT, n, best.entries, best.diskGuid, best.firstUsable, best.lastUsable, best.gptSlots,
                    best.readOnly, warn, damaged = primary == null || backup == null || alt != n - 1)
            }
            if (protective || Bin.has(s1, 0, "EFI PART"))
                return PTable(Scheme.GPT, n, emptyList(), readOnly = "Both GPT copies are damaged. Use Find lost partitions, or restore a table backup.",
                    warnings = listOf("Both GPT copies are damaged."))
        }
        if (Bin.has(s0, 0, "ER")) return apm(d, n, s0)
        // A file system written straight onto the disk also ends in 55 AA; it is not a partition table.
        if (mbrSig && fsName(d, 0) !in setOf("fat32", "fat16", "exfat", "ntfs")) return mbr(d, n, s0)
        return PTable(Scheme.NONE, n, emptyList())
    }

    private fun gpt(d: PDisk, at: Long, n: Long): PTable? {
        val h = d.read(at * SEC, 512)
        if (!Bin.has(h, 0, "EFI PART")) return null
        val hs = Bin.le(h, 12, 4).toInt()
        if (hs !in 92..512) return null
        val c = h.copyOf(); Bin.putLe(c, 16, 4, 0)
        if (Bin.crc(c, hs) != Bin.le(h, 16, 4)) return null
        val lba = Bin.le(h, 72, 8); val num = Bin.le(h, 80, 4).toInt(); val es = Bin.le(h, 84, 4).toInt()
        if (es != 128 || num !in 1..1024 || lba < 2 || lba >= n) return null
        val bytes = (num * es + 511) / 512 * 512
        val e = d.read(lba * SEC, bytes)
        if (e.size < num * es || Bin.crc(e, num * es) != Bin.le(h, 88, 4)) return null
        val list = ArrayList<PEntry>()
        var bad = false
        for (i in 0 until num) {
            val o = i * es
            if ((0 until 16).all { e[o + it].toInt() == 0 }) continue
            val first = Bin.le(e, o + 32, 8); val last = Bin.le(e, o + 40, 8)
            if (first <= 1 || last < first || last >= n) { bad = true; continue }
            val name = String(e, o + 56, 72, Charsets.UTF_16LE).substringBefore('\u0000')
            list += PEntry(first, last - first + 1, Bin.guid(e, o), name, i, Bin.le(e, o + 48, 8), e.copyOfRange(o + 16, o + 32))
        }
        return PTable(Scheme.GPT, n, list.sortedBy { it.start }, h.copyOfRange(56, 72), Bin.le(h, 40, 8), Bin.le(h, 48, 8), num,
            readOnly = if (bad) "Some entries point past the end of this disk, so editing is off (is the image cut short?)" else null)
    }

    private fun mbr(d: PDisk, n: Long, s0: ByteArray): PTable {
        val list = ArrayList<PEntry>()
        var bad = false
        for (i in 0 until 4) {
            val o = 446 + 16 * i
            val t = Bin.u8(s0, o + 4)
            val boot = Bin.u8(s0, o)
            if (t == 0) continue
            val start = Bin.le(s0, o + 8, 4); val count = Bin.le(s0, o + 12, 4)
            if (start < 1 || count < 1 || start + count > n || (boot != 0 && boot != 0x80)) { bad = true; continue }
            list += PEntry(start, count, "0x%02X".format(t), "", i, active = boot == 0x80, raw = s0.copyOfRange(o, o + 16))
        }
        // Logical partitions: a chain of boot records inside the extended partition. Shown, not edited.
        list.firstOrNull { isExtended(it.type) }?.let { ext ->
            var at = ext.start
            val seen = HashSet<Long>()
            while (at < n && seen.add(at) && seen.size <= 64) {
                val s = d.read(at * SEC, 512)
                if (Bin.le(s, 510, 2) != 0xAA55L) break
                val t = Bin.u8(s, 450); val start = at + Bin.le(s, 454, 4); val count = Bin.le(s, 458, 4)
                if (t != 0 && count > 0 && start + count <= n)
                    list += PEntry(start, count, "0x%02X".format(t), "", 4 + seen.size - 1, logical = true, locked = true)
                val next = Bin.le(s, 470, 4)
                if (next == 0L) break
                at = ext.start + next
            }
        }
        return PTable(Scheme.MBR, n, list.sortedBy { it.start },
            readOnly = if (bad) "This table has entries that don't fit the disk, so editing is off" else null)
    }

    private fun apm(d: PDisk, n: Long, s0: ByteArray): PTable {
        val bs = Bin.be(s0, 2, 2).toInt().let { if (it in intArrayOf(512, 1024, 2048, 4096)) it else 512 }
        val per = (bs / 512).toLong()
        val first = d.read(bs.toLong(), 512)
        val num = if (Bin.has(first, 0, "PM")) Bin.be(first, 4, 4).toInt().coerceIn(0, 128) else 0
        val list = ArrayList<PEntry>()
        for (i in 0 until num) {
            val e = d.read(bs.toLong() * (1 + i), 512)
            if (!Bin.has(e, 0, "PM")) break
            val type = Bin.text(e, 48, 32)
            val start = Bin.be(e, 8, 4) * per; val count = Bin.be(e, 12, 4) * per
            if (type == "Apple_Free" || count < 1 || start + count > n) continue
            val protect = type == "Apple_partition_map" || type.startsWith("Apple_Driver") || type == "Apple_Patches"
            list += PEntry(start, count, type, Bin.text(e, 16, 32), i, locked = protect, raw = e)
        }
        return PTable(Scheme.APM, n, list.sortedBy { it.start },
            readOnly = if (bs != 512) "This Apple map uses $bs-byte blocks (CD style), so it is read-only" else null)
    }

    // ---------- Editing ----------

    /** Unused stretches that can hold a new partition, aligned to 1 MiB. */
    fun free(t: PTable): List<LongRange> {
        val lo: Long; val hi: Long
        when (t.scheme) {
            Scheme.GPT -> { lo = maxOf(t.firstUsable, 34); hi = minOf(if (t.lastUsable > 0) t.lastUsable + 1 else t.sectors - 33, t.sectors - 33) }
            Scheme.MBR -> { lo = 1; hi = minOf(t.sectors, 0xFFFFFFFFL) }
            Scheme.APM -> { lo = 64; hi = minOf(t.sectors, 0xFFFFFFFFL) }
            Scheme.NONE -> return emptyList()
        }
        val out = ArrayList<LongRange>()
        var at = lo
        fun gap(to: Long) {
            val a = (at + ALIGN - 1) / ALIGN * ALIGN
            val len = (to - a) / ALIGN * ALIGN
            if (len >= ALIGN) out += a until a + len
        }
        for (e in t.entries.filter { !it.logical }.sortedBy { it.start }) { gap(minOf(e.start, hi)); at = maxOf(at, e.end) }
        gap(hi)
        return out
    }

    private fun check(t: PTable) {
        t.readOnly?.let { throw IOException(it) }
        if (t.scheme == Scheme.NONE) throw IOException("Create a partition table first")
    }

    fun add(t: PTable, start: Long, count: Long, type: String, name: String): PTable {
        check(t)
        if (count < 1 || start < 1 || start + count > t.sectors) throw IOException("The partition doesn't fit on the disk")
        if (t.entries.any { !it.logical && it.start < start + count && start < it.end }) throw IOException("It would overlap another partition")
        val slot = when (t.scheme) {
            Scheme.GPT -> {
                if (start < t.firstUsable || start + count > t.sectors - 33) throw IOException("That space is used by the GPT itself")
                (0 until t.gptSlots).firstOrNull { i -> t.entries.none { it.slot == i } } ?: throw IOException("The table is full")
            }
            Scheme.MBR -> {
                if (start + count > 0xFFFFFFFFL) throw IOException("MBR can't address past 2 TB. Use GPT.")
                (0 until 4).firstOrNull { i -> t.entries.none { it.slot == i } } ?: throw IOException("MBR allows only 4 primary partitions")
            }
            else -> { if (start < 64) throw IOException("That space is used by the partition map"); (t.entries.maxOfOrNull { it.slot } ?: 0) + 1 }
        }
        return t.with((t.entries + PEntry(start, count, type, name, slot, guid = Bin.newGuid())).sortedBy { it.start })
    }

    private fun editable(t: PTable, e: PEntry) {
        check(t)
        if (e.logical) throw IOException("Logical (extended) partitions are read-only here")
        if (e.locked) throw IOException("The system partition map entry can't be changed")
    }

    fun remove(t: PTable, e: PEntry): PTable {
        editable(t, e)
        return t.with(t.entries.filter { it !== e && !(it.logical && isExtended(e.type)) })
    }

    /** The most sectors [e] can have without moving: up to the next partition or the end of the usable space. */
    fun room(t: PTable, e: PEntry): Long {
        val end = when (t.scheme) {
            Scheme.GPT -> minOf(if (t.lastUsable > 0) t.lastUsable + 1 else t.sectors - 33, t.sectors - 33)
            else -> minOf(t.sectors, 0xFFFFFFFFL)
        }
        return (t.entries.filter { !it.logical && it.start > e.start }.minOfOrNull { it.start }?.let { minOf(it, end) } ?: end) - e.start
    }

    /** Changes where [e] ends. Only the table changes; the file system is resized separately. */
    fun resize(t: PTable, e: PEntry, count: Long): PTable {
        editable(t, e)
        if (isExtended(e.type)) throw IOException("An extended partition can't be resized here")
        if (count < 2048 || count > room(t, e)) throw IOException("That size doesn't fit")
        return t.with(t.entries.map {
            if (it === e) PEntry(it.start, count, it.type, it.name, it.slot, it.attrs, it.guid, it.active, it.logical, it.locked, it.raw) else it
        })
    }

    fun change(t: PTable, e: PEntry, type: String = e.type, name: String = e.name, active: Boolean = e.active): PTable {
        editable(t, e)
        if (t.scheme == Scheme.MBR && isExtended(type) != isExtended(e.type)) throw IOException("A partition can't be turned into or out of an extended one")
        return t.with(t.entries.map {
            if (it === e) it.with(type, name, active) else if (active && it.active) it.with(active = false) else it
        })
    }

    fun newTable(d: PDisk, scheme: Scheme): PTable {
        val n = d.size / SEC
        if (n < 8192) throw IOException("The disk is too small")
        return when (scheme) {
            Scheme.GPT -> PTable(Scheme.GPT, n, emptyList(), Bin.newGuid(), 34, n - 34)
            Scheme.MBR -> PTable(Scheme.MBR, n, emptyList())
            Scheme.APM -> PTable(Scheme.APM, n, listOf(PEntry(1, 63, "Apple_partition_map", "Apple", 0, locked = true)))
            Scheme.NONE -> throw IOException("Pick GPT, MBR or Apple")
        }
    }

    // ---------- Writing ----------

    /** Writes [t]. [fresh] also erases whatever table was there before. */
    fun write(d: PDisk, t: PTable, fresh: Boolean = false) {
        t.readOnly?.let { throw IOException(it) }
        if (fresh) {
            // Leftover headers of another scheme would make systems read the old table.
            d.write(0, ByteArray(34 * 512))
            d.write((t.sectors - 33) * SEC, ByteArray(33 * 512))
        }
        when (t.scheme) {
            Scheme.GPT -> writeGpt(d, t)
            Scheme.MBR -> {
                val s = d.read(0, 512)
                s.fill(0, 446, 512)
                if (fresh) Bin.putLe(s, 440, 4, Bin.le(Bin.newGuid(), 0, 4))
                for (e in t.entries.filter { !it.logical }) {
                    val o = 446 + 16 * e.slot
                    val r = e.raw?.copyOf() ?: ByteArray(16).also {
                        it[1] = 0xFE.toByte(); it[2] = 0xFF.toByte(); it[3] = 0xFF.toByte()
                        it[5] = 0xFE.toByte(); it[6] = 0xFF.toByte(); it[7] = 0xFF.toByte()
                    }
                    r[0] = if (e.active) 0x80.toByte() else 0
                    r[4] = e.type.removePrefix("0x").toInt(16).toByte()
                    Bin.putLe(r, 8, 4, e.start); Bin.putLe(r, 12, 4, e.count)
                    System.arraycopy(r, 0, s, o, 16)
                }
                s[510] = 0x55; s[511] = 0xAA.toByte()
                d.write(0, s)
            }
            Scheme.APM -> writeApm(d, t)
            Scheme.NONE -> throw IOException("No partition table to write")
        }
    }

    private fun writeGpt(d: PDisk, t: PTable) {
        val n = t.sectors
        val slots = maxOf(t.gptSlots, 128)
        val esec = (slots * 128 + 511) / 512
        val first = if (t.firstUsable >= 2 + esec) t.firstUsable else 2L + esec
        val last = n - 2 - esec
        if (t.entries.any { it.start < first || it.end - 1 > last })
            throw IOException("A partition reaches into the space the GPT needs, so the table was not written")
        val e = ByteArray(esec * 512)
        for (p in t.entries) {
            val o = p.slot * 128
            System.arraycopy(Bin.guidBytes(p.type), 0, e, o, 16)
            System.arraycopy(p.guid ?: Bin.newGuid(), 0, e, o + 16, 16)
            Bin.putLe(e, o + 32, 8, p.start); Bin.putLe(e, o + 40, 8, p.end - 1); Bin.putLe(e, o + 48, 8, p.attrs)
            val name = p.name.take(36).toByteArray(Charsets.UTF_16LE)
            System.arraycopy(name, 0, e, o + 56, name.size)
        }
        val arr = Bin.crc(e, slots * 128)
        val guid = t.diskGuid ?: Bin.newGuid()
        fun header(my: Long, alt: Long, ent: Long): ByteArray {
            val h = ByteArray(512)
            "EFI PART".forEachIndexed { i, c -> h[i] = c.code.toByte() }
            Bin.putLe(h, 8, 4, 0x10000); Bin.putLe(h, 12, 4, 92)
            Bin.putLe(h, 24, 8, my); Bin.putLe(h, 32, 8, alt); Bin.putLe(h, 40, 8, first); Bin.putLe(h, 48, 8, last)
            System.arraycopy(guid, 0, h, 56, 16)
            Bin.putLe(h, 72, 8, ent); Bin.putLe(h, 80, 4, slots.toLong()); Bin.putLe(h, 84, 4, 128); Bin.putLe(h, 88, 4, arr)
            Bin.putLe(h, 16, 4, Bin.crc(h, 92))
            return h
        }
        // Backup first: if power is lost, one good copy always exists.
        d.write((n - 1 - esec) * SEC, e)
        d.write((n - 1) * SEC, header(n - 1, 1, n - 1 - esec))
        val s0 = d.read(0, 512)
        if ((0 until 4).none { Bin.u8(s0, 446 + 16 * it + 4) == 0xEE }) {
            s0.fill(0, 446, 512)
            s0[448] = 2; s0[450] = 0xEE.toByte(); s0[451] = 0xFF.toByte(); s0[452] = 0xFF.toByte(); s0[453] = 0xFF.toByte()
            Bin.putLe(s0, 454, 4, 1); Bin.putLe(s0, 458, 4, minOf(n - 1, 0xFFFFFFFFL))
            s0[510] = 0x55; s0[511] = 0xAA.toByte()
            d.write(0, s0)
        }
        d.write(2 * SEC, e)
        d.write(SEC, header(1, n - 1, 2))
    }

    private fun writeApm(d: PDisk, t: PTable) {
        val map = t.entries.firstOrNull { it.type == "Apple_partition_map" } ?: throw IOException("The Apple map has no entry for itself")
        val all = ArrayList<PEntry>()
        all += map
        var at = 1L
        for (e in t.entries.sortedBy { it.start }) {
            if (e.start > at) all += PEntry(at, e.start - at, "Apple_Free", "")
            if (e !== map) all += e
            at = maxOf(at, e.end)
        }
        val n = minOf(t.sectors, 0xFFFFFFFFL)
        if (at < n) all += PEntry(at, n - at, "Apple_Free", "")
        if (all.size > map.count) throw IOException("The Apple partition map is full")
        val out = ByteArray((map.count * 512).toInt().coerceAtMost(128 * 512))
        if (all.size * 512 > out.size) throw IOException("The Apple partition map is full")
        all.forEachIndexed { i, e ->
            val b = e.raw?.copyOf() ?: ByteArray(512)
            b[0] = 'P'.code.toByte(); b[1] = 'M'.code.toByte()
            Bin.putBe(b, 4, 4, all.size.toLong()); Bin.putBe(b, 8, 4, e.start); Bin.putBe(b, 12, 4, e.count)
            b.fill(0, 16, 80)
            e.name.toByteArray(Charsets.ISO_8859_1).let { System.arraycopy(it, 0, b, 16, minOf(it.size, 31)) }
            e.type.toByteArray(Charsets.ISO_8859_1).let { System.arraycopy(it, 0, b, 48, minOf(it.size, 31)) }
            if (e.raw == null) { Bin.putBe(b, 80, 4, 0); Bin.putBe(b, 84, 4, e.count); Bin.putBe(b, 88, 4, if (e.type == "Apple_Free") 0 else 0x33) }
            System.arraycopy(b, 0, out, i * 512, 512)
        }
        val s0 = d.read(0, 512)
        if (!Bin.has(s0, 0, "ER")) {
            s0.fill(0); s0[0] = 'E'.code.toByte(); s0[1] = 'R'.code.toByte()
            Bin.putBe(s0, 2, 2, 512); Bin.putBe(s0, 4, 4, n)
            d.write(0, s0)
        }
        d.write(SEC, out)
    }

    // ---------- Table backup ----------

    /** The raw sectors that make up the partition tables, so any edit can be undone. */
    fun backup(d: PDisk): ByteArray {
        val n = d.size / SEC
        val areas = ArrayList<Pair<Long, Long>>()
        val t = load(d)
        // Only what a table (or writing a new one) touches: a partition may start right after, as at sector 40 on a Mac.
        val mapEnd = if (t.scheme == Scheme.APM) t.entries.firstOrNull { it.type == "Apple_partition_map" }?.end ?: 64L else 0L
        val head = if (t.scheme == Scheme.GPT) maxOf(t.firstUsable, 34L) else maxOf(mapEnd, 34L)
        areas += 0L to minOf(head, 129L, n)
        if (n > 129 + 33) areas += n - 33 to 33L
        if (t.scheme == Scheme.MBR) t.entries.firstOrNull { isExtended(it.type) }?.let { ext ->
            t.entries.filter { it.logical }.let {
                var at = ext.start
                val seen = HashSet<Long>()
                while (at < n && seen.add(at) && seen.size <= 64) {
                    val s = d.read(at * SEC, 512)
                    if (Bin.le(s, 510, 2) != 0xAA55L) break
                    areas += at to 1L
                    val next = Bin.le(s, 470, 4)
                    if (next == 0L) break
                    at = ext.start + next
                }
            }
        }
        val out = java.io.ByteArrayOutputStream()
        val w = java.io.DataOutputStream(out)
        w.writeBytes("IMGPT1"); w.writeLong(n); w.writeInt(areas.size)
        for ((at, len) in areas) {
            val b = d.read(at * SEC, (len * 512).toInt())
            w.writeLong(at); w.writeInt(b.size); w.write(b)
        }
        w.flush()
        return out.toByteArray()
    }

    fun restore(d: PDisk, data: ByteArray) {
        val r = java.io.DataInputStream(data.inputStream())
        val magic = ByteArray(6).also { r.readFully(it) }
        if (String(magic) != "IMGPT1") throw IOException("That is not a partition table backup")
        val n = r.readLong()
        if (n != d.size / SEC) throw IOException("This backup is from a disk of another size")
        val areas = List(r.readInt().also { if (it !in 1..80) throw IOException("The backup is damaged") }) {
            val at = r.readLong(); val len = r.readInt()
            if (len !in 512..(129 * 512) || len % 512 != 0 || at < 0 || at + len / 512 > n) throw IOException("The backup is damaged")
            at to ByteArray(len).also { b -> r.readFully(b) }
        }
        val wasGpt = areas.any { (at, b) -> at == 0L && Bin.has(b, 512, "EFI PART") }
        // The end of the disk first, the start last.
        for ((at, b) in areas.asReversed()) {
            // Without a GPT the last sectors are ordinary data: put them back only if a new table had replaced them.
            if (at == n - 33 && !wasGpt) {
                val now = d.read(at * SEC, b.size)
                if (!Bin.zero(now) && !Bin.has(now, now.size - 512, "EFI PART")) continue
            }
            d.write(at * SEC, b)
        }
    }

    // ---------- File system identification ----------

    class Fs(val fs: String, val sectors: Long, val label: String)

    /** Reads a file system header from [b] (at least 2 KiB from the start of a volume). */
    fun probe(b: ByteArray): Fs? {
        if (b.size < 2048) return null
        // Recognised by name only: their size isn't read, so they are never shrunk.
        if (Bin.has(b, 0, "XFSB")) return Fs("xfs", 0, "")
        if (Bin.has(b, 0, "LUKS")) return Fs("luks (encrypted)", 0, "")
        if (Bin.has(b, 3, "-FVE-FS-")) return Fs("bitlocker (encrypted)", 0, "")
        if (Bin.has(b, 3, "ReFS")) return Fs("refs", 0, "")
        if (Bin.has(b, 4086, "SWAPSPACE2")) return Fs("linux swap", 0, "")
        val boot = Bin.le(b, 510, 2) == 0xAA55L
        if (boot && Bin.has(b, 3, "NTFS    ")) {
            val bps = Bin.le(b, 11, 2); val total = Bin.le(b, 40, 8)
            return if (bps >= 512 && total > 0) Fs("ntfs", (total + 1) * (bps / 512), "") else null
        }
        if (boot && Bin.has(b, 3, "EXFAT   ")) {
            val shift = Bin.u8(b, 108); val len = Bin.le(b, 72, 8)
            return if (shift in 9..12 && len > 0) Fs("exfat", len shl (shift - 9), "") else null
        }
        if (boot && (Bin.has(b, 82, "FAT32") || Bin.has(b, 54, "FAT"))) {
            val bps = Bin.le(b, 11, 2); val spc = Bin.u8(b, 13)
            val total = Bin.le(b, 19, 2).let { if (it != 0L) it else Bin.le(b, 32, 4) }
            if (bps !in longArrayOf(512, 1024, 2048, 4096) || spc == 0 || total == 0L || Bin.u8(b, 16) !in 1..2) return null
            val is32 = Bin.le(b, 22, 2) == 0L
            return Fs(if (is32) "fat32" else "fat16", total * (bps / 512), Bin.text(b, if (is32) 71 else 43, 11).takeIf { it != "NO NAME" } ?: "")
        }
        if (Bin.le(b, 1080, 2) == 0xEF53L) {
            val log = Bin.le(b, 1048, 4)
            if (log > 6) return null
            val incompat = Bin.le(b, 1024 + 96, 4); val compat = Bin.le(b, 1024 + 92, 4)
            var blocks = Bin.le(b, 1028, 4)
            if (incompat and 0x80 != 0L) blocks = blocks or (Bin.le(b, 1024 + 0x150, 4) shl 32)
            val fs = if (incompat and 0x40 != 0L || incompat and 0x80 != 0L) "ext4" else if (compat and 4 != 0L) "ext3" else "ext2"
            return if (blocks > 0) Fs(fs, blocks * (2L shl log.toInt()), Bin.text(b, 1024 + 120, 16)) else null
        }
        if (Bin.le(b, 1024, 4) == 0xF2F52010L) {
            val log = Bin.le(b, 1040, 4); val blocks = Bin.le(b, 1060, 8)
            return if (log == 12L && blocks > 0) Fs("f2fs", blocks * 8, "") else null
        }
        if (Bin.has(b, 1024, "H+") || Bin.has(b, 1024, "HX")) {
            val bs = Bin.be(b, 1064, 4); val blocks = Bin.be(b, 1068, 4)
            val version = Bin.be(b, 1026, 2)
            return if (version in 4..5 && bs >= 512 && bs % 512 == 0L && blocks > 0) Fs("hfsplus", blocks * (bs / 512), "") else null
        }
        if (Bin.has(b, 1024, "BD")) {
            val n = Bin.be(b, 1042, 2); val bs = Bin.be(b, 1044, 4); val first = Bin.be(b, 1052, 2)
            return if (n > 0 && bs >= 512 && bs % 512 == 0L && first > 2) Fs("hfs", first + n * (bs / 512) + 2, Bin.text(b, 1061, Bin.u8(b, 1060).coerceAtMost(27))) else null
        }
        if (Bin.has(b, 32, "NXSB")) {
            val bs = Bin.le(b, 36, 4); val blocks = Bin.le(b, 40, 8)
            return if (bs >= 4096 && bs % 4096 == 0L && blocks > 0) Fs("apfs", blocks * (bs / 512), "") else null
        }
        return null
    }

    fun fsName(d: PDisk, sector: Long): String = probe(d.read(sector * SEC, 4096))?.fs ?: "unknown"

    // ---------- Lost partitions ----------

    class LostPart(val start: Long, val sectors: Long, val fs: String, val label: String, val bootDamaged: Boolean)

    /**
     * Looks for file systems whether or not the table lists them. A quick scan checks the places partitions
     * normally start (every 1 MiB, plus the old sector 63 and Apple's 40 and 64); a deep scan checks every sector.
     */
    fun scan(d: PDisk, deep: Boolean, cancel: () -> Boolean, progress: (Long, Long) -> Unit): List<LostPart> {
        val n = d.size / SEC
        val out = ArrayList<LostPart>()
        var covered = 0L
        fun sane(p: LostPart) = p.start >= 0 && p.sectors >= 64 && p.start + p.sectors <= n + 1
        // A whole-disk file system (no partition table) starts at 0 and is reported too.
        fun take(p: LostPart?) {
            if (p == null || p.start < covered || !sane(p)) return
            out += p
            covered = p.start + p.sectors
        }
        // Hits worked out from a header at the end of a volume can arrive out of order.
        fun result(): List<LostPart> {
            var end = 0L
            return out.sortedWith(compareBy<LostPart>({ it.start }, { it.bootDamaged })).filter { p ->
                (p.start >= end).also { if (it) end = p.start + p.sectors }
            }
        }
        fun look(at: Long, b: ByteArray) {
            val f = probe(b)
            if (f != null) {
                // Backup superblocks and backup boot sectors sit inside a volume; don't take them for a new one.
                if (f.fs.startsWith("ext") && Bin.le(b, 1024 + 90, 2) != 0L) return
                if (f.fs == "ntfs") { take(ntfs(d, at, b, f)); return }
                if (f.fs == "hfsplus") { take(hfs(d, at, b, f)); return }
                if (f.fs == "fat32" || f.fs == "exfat") { take(fatLike(d, at, b, f)); return }
                take(LostPart(at, f.sectors, f.fs, f.label, false))
            }
        }
        val starts = sequence {
            yield(0L); yield(40L); yield(63L); yield(64L)
            var a = ALIGN
            while (a < n) { yield(a); a += ALIGN }
        }
        if (!deep) {
            var done = 0L
            for (batch in starts.chunked(256)) {
                if (cancel()) return result()
                val want = batch.filter { it >= covered && it + 8 <= n }
                if (want.isNotEmpty()) {
                    val heads = d.readMany(LongArray(want.size) { want[it] * SEC }, 4096)
                    want.forEachIndexed { i, at ->
                        if (at >= covered) {
                            look(at, heads[i])
                            if (at >= covered && Bin.zero(heads[i].copyOfRange(0, minOf(512, heads[i].size)))) fromBackup(d, at)?.let(::take)
                        }
                    }
                }
                // NTFS and HFS+ keep a second header at the very end, which survives when the first is wiped.
                val ends = (batch.filter { it >= ALIGN } + listOf(n / ALIGN * ALIGN).filter { batch.last() + ALIGN >= n }).distinct().filter { it in ALIGN..n }
                if (ends.isNotEmpty()) {
                    val tails = d.readMany(LongArray(ends.size) { (ends[it] - 8) * SEC }, 4096)
                    ends.forEachIndexed { i, end -> fromTail(d, end, tails[i])?.let { if (sane(it)) out += it } }
                }
                done = batch.last()
                progress(done * SEC, n * SEC)
            }
        } else {
            val chunk = 4 shl 20
            var at = 0L
            while (at < n * SEC) {
                if (cancel()) return result()
                val b = d.read(at, minOf(chunk.toLong() + 4096, n * SEC - at).toInt())
                var o = 0
                while (o < chunk && o + 2048 <= b.size) {
                    val s = (at + o) / SEC
                    // Cheap test first: the signatures probe() knows about.
                    if (s >= covered && (Bin.le(b, o + 510, 2) == 0xAA55L || Bin.le(b, o + 1080, 2) == 0xEF53L ||
                            Bin.le(b, o + 1024, 4) == 0xF2F52010L || Bin.has(b, o + 32, "NXSB") || Bin.has(b, o + 1024, "H+") ||
                            Bin.has(b, o + 1024, "HX") || Bin.has(b, o + 1024, "BD")))
                        look(s, b.copyOfRange(o, minOf(o + 4096, b.size)))
                    o += 512
                }
                at += chunk
                progress(minOf(at, n * SEC), n * SEC)
            }
        }
        return result()
    }

    /** NTFS keeps its backup boot sector right after the volume, so a hit may be either one. */
    private fun ntfs(d: PDisk, at: Long, b: ByteArray, f: Fs): LostPart? {
        val per = Bin.le(b, 11, 2) / 512
        val spc = Bin.u8(b, 13).let { if (it > 128) 1L shl (256 - it) else it.toLong() }
        val mft = Bin.le(b, 48, 8) * spc * per
        fun mftAt(start: Long) = start >= 0 && (start + mft) * SEC + 512 <= d.size && Bin.has(d.read((start + mft) * SEC, 512), 0, "FILE")
        if (mftAt(at)) return LostPart(at, f.sectors, "ntfs", "", false)
        val real = at - (f.sectors - per)
        return if (mftAt(real)) LostPart(real, f.sectors, "ntfs", "", true) else null
    }

    /** FAT32 and exFAT: the file allocation table says where the volume really starts, so a backup isn't taken for it. */
    private fun fatLike(d: PDisk, at: Long, b: ByteArray, f: Fs): LostPart? {
        val exfat = f.fs == "exfat"
        val table = if (exfat) Bin.le(b, 80, 4) shl (Bin.u8(b, 108) - 9) else Bin.le(b, 14, 2) * (Bin.le(b, 11, 2) / 512)
        fun fits(start: Long) = start >= 0 && (start + table) * SEC + 512 <= d.size &&
            d.read((start + table) * SEC, 512).let { Bin.u8(it, 0) >= 0xF0 && Bin.u8(it, 1) == 0xFF && Bin.u8(it, 2) == 0xFF }
        if (fits(at)) return LostPart(at, f.sectors, f.fs, f.label, false)
        val real = at - if (exfat) 12 else 6
        if (fits(real)) return LostPart(real, f.sectors, f.fs, f.label, true)
        // Table unreadable or also damaged: report the header where it is.
        return LostPart(at, f.sectors, f.fs, f.label, false)
    }

    /** Tells an HFS+ header from its alternate copy by looking for the catalog where each would put it. */
    private fun hfs(d: PDisk, at: Long, b: ByteArray, f: Fs): LostPart? {
        val per = Bin.be(b, 1064, 4) / 512
        val catalog = Bin.be(b, 1024 + 272 + 16, 4) * per
        fun fits(start: Long) = start >= 0 && (start + catalog) * SEC + 512 <= d.size &&
            d.read((start + catalog) * SEC, 512).let { Bin.u8(it, 8) == 1 && Bin.be(it, 10, 2) == 3L }
        if (fits(at)) return LostPart(at, f.sectors, "hfsplus", "", false)
        // [at] + 2 is where this header sits; as the alternate it is two sectors before the end.
        val real = at + 4 - f.sectors
        return if (fits(real)) LostPart(real, f.sectors, "hfsplus", "", true) else null
    }

    /** [b] holds the eight sectors before [end]. */
    private fun fromTail(d: PDisk, end: Long, b: ByteArray): LostPart? {
        if (b.size < 4096) return null
        val last = b.copyOfRange(7 * 512, 8 * 512) + ByteArray(1536)
        probe(last)?.let { f ->
            if (f.fs == "ntfs") return ntfs(d, end - 1, last, f)?.takeIf { it.bootDamaged }
        }
        val alt = ByteArray(1024) + b.copyOfRange(6 * 512, 8 * 512)
        probe(alt)?.let { f -> if (f.fs == "hfsplus") return hfs(d, end - 4, alt, f)?.takeIf { it.bootDamaged } }
        return null
    }

    /** A volume whose first sector was wiped can still be found by its backup boot sector. */
    private fun fromBackup(d: PDisk, at: Long): LostPart? {
        if ((at + 16) * SEC > d.size) return null
        val fat = d.read((at + 6) * SEC, 4096)
        probe(fat)?.let { if (it.fs == "fat32" && Bin.le(fat, 50, 2) == 6L) return LostPart(at, it.sectors, it.fs, it.label, true) }
        val ex = d.read((at + 12) * SEC, 4096)
        probe(ex)?.let { if (it.fs == "exfat") return LostPart(at, it.sectors, it.fs, "", true) }
        return null
    }

    // ---------- Boot sector repair ----------

    private fun exfatSum(b: ByteArray): Long {
        var s = 0L
        for (i in 0 until 11 * 512) {
            if (i == 106 || i == 107 || i == 112) continue
            s = (((s and 1L) shl 31) + (s ushr 1) + Bin.u8(b, i)) and 0xFFFFFFFFL
        }
        return s
    }

    /**
     * Puts a partition's backup boot sector (FAT32, exFAT, NTFS) or volume header (HFS+) back in place.
     * Returns what was done. ext2/3/4 is repaired with e2fsck instead.
     */
    fun repairBoot(d: PDisk, start: Long, count: Long): String {
        val base = start * SEC
        if (count < 64) throw IOException("The partition is too small")
        val main = probe(d.read(base, 4096))
        val fat = d.read(base + 6 * SEC, 3 * 512)
        if (Bin.has(fat, 82, "FAT32") && Bin.le(fat, 510, 2) == 0xAA55L && Bin.le(fat, 50, 2) == 6L) {
            d.write(base, fat); return "FAT32 boot sector restored from its backup"
        }
        val ex = d.read(base + 12 * SEC, 12 * 512)
        if (Bin.has(ex, 3, "EXFAT   ") && exfatSum(ex) == Bin.le(ex, 11 * 512, 4)) {
            d.write(base, ex); return "exFAT boot region restored from its backup"
        }
        // NTFS: the backup is the last sector of the partition.
        val nt = d.read(base + (count - 1) * SEC, 512)
        if (Bin.has(nt, 3, "NTFS    ") && Bin.le(nt, 510, 2) == 0xAA55L && (Bin.le(nt, 40, 8) + 1) * (Bin.le(nt, 11, 2) / 512) <= count) {
            d.write(base, nt); return "NTFS boot sector restored from its backup"
        }
        // HFS+: the alternate volume header is 1024 bytes before the end of the volume.
        val alt = d.read(base + (count - 2) * SEC, 512)
        if ((Bin.has(alt, 0, "H+") || Bin.has(alt, 0, "HX")) && Bin.be(alt, 2, 2) in 4..5) {
            d.write(base + 1024, alt); return "HFS+ volume header restored from its alternate copy"
        }
        throw IOException(
            if (main != null) "No usable backup found. The main ${main.fs} header is readable, so nothing was changed."
            else "No usable backup boot sector found, so nothing was changed"
        )
    }
}
