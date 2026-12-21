package com.example.imgmounter

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.TimeZone
import kotlin.random.Random

// =============================================================================================
// Windows installer media (UEFI): MBR + FAT32 written by the app itself, install.wim > 4 GiB is
// split into install.swm parts. Inspired by what Dism++ does with wimgapi/bcdboot, minus Windows.
// =============================================================================================

/** Anything that can stream its bytes into a [Sink]. */
interface Content {
    val size: Long
    fun writeTo(sink: Sink, cancel: () -> Boolean, progress: (Long) -> Unit)
}

class DiskContent(private val file: File) : Content {
    override val size: Long = file.length()
    override fun writeTo(sink: Sink, cancel: () -> Boolean, progress: (Long) -> Unit) {
        val buf = ByteArray(1 shl 20)
        var left = size
        FileInputStream(file).use { s ->
            while (left > 0) {
                if (cancel()) throw IOException("Cancelled")
                val n = s.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (n < 0) throw IOException(file.name + " changed while it was being copied")
                sink.write(buf, 0, n); left -= n; progress(n.toLong())
            }
        }
    }
}

class FNode(val name: String, val dir: Boolean, val content: Content? = null, val mtime: Long = 0) {
    val kids = ArrayList<FNode>()
    var cluster = 0
    var nclus = 0
    val size: Long get() = content?.size ?: 0L
}

/** Passes everything through while counting bytes. */
class CountingSink(private val inner: Sink) : Sink {
    var count = 0L
    override val capacity: Long get() = inner.capacity
    override val sparse: Boolean get() = inner.sparse
    override val logicalSector: Int get() = inner.logicalSector
    override fun writeAt(offset: Long, data: ByteArray) = inner.writeAt(offset, data)
    override fun write(b: ByteArray, off: Int, len: Int) { inner.write(b, off, len); count += len }
    override fun zeros(n: Long) { inner.zeros(n); count += n }
    override fun finish() = inner.finish()
    override fun close() = inner.close()
}

// ---------------------------------------------------------------- FAT32

private const val INVALID_SHORT = "\"*+,/:;<=>?[\\]|"
private fun isBad(c: Char) = INVALID_SHORT.indexOf(c) >= 0 || c.code > 127 || c == ' '
private fun clean(s: String) = s.replace(".", "").map { if (isBad(it)) '_' else it }.joinToString("")
private fun caseOf(s: String): Char {
    val lo = s.any { it.isLowerCase() }; val up = s.any { it.isUpperCase() }
    return if (lo && up) 'm' else if (lo) 'l' else 'u'
}

private class ShortName(val sn: ByteArray, val nt: Int, val lfn: Boolean)

private fun shortFor(name: String, taken: HashSet<String>): ShortName {
    val dot = name.lastIndexOf('.')
    val base = if (dot >= 0) name.substring(0, dot) else name
    val ext = if (dot >= 0) name.substring(dot + 1) else ""
    val ok83 = base.isNotEmpty() && base.length <= 8 && ext.length <= 3 && name.count { it == '.' } <= 1 && name.none { isBad(it) }
    val cb = caseOf(base); val ce = caseOf(ext)
    if (ok83 && cb != 'm' && ce != 'm') {
        val s = base.uppercase().padEnd(8) + ext.uppercase().padEnd(3)
        if (taken.add(s)) return ShortName(s.toByteArray(Charsets.US_ASCII), (if (cb == 'l') 0x08 else 0) or (if (ce == 'l') 0x10 else 0), false)
    }
    val b = clean(base.uppercase()).take(6).ifEmpty { "_" }
    val e = clean(ext.uppercase()).take(3)
    var i = 1
    while (true) {
        val tail = "~$i"
        val s = (b.take(8 - tail.length) + tail).padEnd(8) + e.padEnd(3)
        if (taken.add(s)) return ShortName(s.toByteArray(Charsets.US_ASCII), 0, true)
        i++
    }
}

private fun checksum(sn: ByteArray): Int {
    var s = 0
    for (c in sn) s = (((s and 1) shl 7) + (s shr 1) + (c.toInt() and 0xFF)) and 0xFF
    return s
}

private fun lfnEntries(name: String, sn: ByteArray): List<ByteArray> {
    val chk = checksum(sn)
    val ch = ArrayList<Int>()
    for (c in name) ch.add(c.code)
    if (ch.size % 13 != 0) ch.add(0)
    while (ch.size % 13 != 0) ch.add(0xFFFF)
    val n = ch.size / 13
    val out = ArrayList<ByteArray>()
    for (seq in n downTo 1) {
        val e = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        e.put(0, (seq or (if (seq == n) 0x40 else 0)).toByte()); e.put(11, 0x0F); e.put(13, chk.toByte())
        for (k in 0 until 13) {
            val off = if (k < 5) 1 + 2 * k else if (k < 11) 14 + 2 * (k - 5) else 28 + 2 * (k - 11)
            e.putShort(off, ch[(seq - 1) * 13 + k].toShort())
        }
        out.add(e.array())
    }
    return out
}

internal fun fatDate(mtimeSec: Long): Pair<Int, Int> {
    val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
    c.timeInMillis = maxOf(mtimeSec, 315532800L) * 1000
    val d = ((c.get(Calendar.YEAR) - 1980) shl 9) or ((c.get(Calendar.MONTH) + 1) shl 5) or c.get(Calendar.DAY_OF_MONTH)
    val t = (c.get(Calendar.HOUR_OF_DAY) shl 11) or (c.get(Calendar.MINUTE) shl 5) or (c.get(Calendar.SECOND) / 2)
    return d to t
}

private fun dirent(sn: ByteArray, attr: Int, nt: Int, cluster: Int, size: Long, mtime: Long): ByteArray {
    val e = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
    System.arraycopy(sn, 0, e.array(), 0, 11)
    e.put(11, attr.toByte()); e.put(12, nt.toByte())
    val (d, t) = fatDate(mtime)
    e.putShort(14, t.toShort()); e.putShort(16, d.toShort()); e.putShort(18, d.toShort())
    e.putShort(20, (cluster ushr 16).toShort()); e.putShort(22, t.toShort()); e.putShort(24, d.toShort())
    e.putShort(26, (cluster and 0xFFFF).toShort()); e.putInt(28, size.toInt())
    return e.array()
}

/** [parentCluster] == null means this is the root directory. */
private fun dirBytes(node: FNode, parentCluster: Int?, label: String): ByteArray {
    val out = ByteArrayOutputStream()
    val taken = HashSet<String>()
    if (parentCluster == null) out.write(dirent(label.padEnd(11).toByteArray(Charsets.US_ASCII), 0x08, 0, 0, 0, 0))
    else {
        out.write(dirent(".".padEnd(11).toByteArray(Charsets.US_ASCII), 0x10, 0, node.cluster, 0, node.mtime))
        out.write(dirent("..".padEnd(11).toByteArray(Charsets.US_ASCII), 0x10, 0, parentCluster, 0, node.mtime))
    }
    for (k in node.kids.sortedBy { it.name.lowercase() }) {
        val s = shortFor(k.name, taken)
        if (s.lfn) lfnEntries(k.name, s.sn).forEach { out.write(it) }
        out.write(dirent(s.sn, if (k.dir) 0x10 else 0x20, s.nt, if (k.dir || k.size > 0) k.cluster else 0, if (k.dir) 0L else k.size, k.mtime))
    }
    return out.toByteArray()
}

private class VolPlan(val spc: Int, val fat: Int, val clusters: Int)

private fun volPlan(vs: Long, spcOverride: Int): VolPlan {
    if (vs < 66000) throw IOException("The target is too small for a FAT32 volume")
    val size = vs * 512
    var spc = if (spcOverride > 0) spcOverride else if (size <= (8L shl 30)) 8 else if (size <= (16L shl 30)) 16 else if (size <= (32L shl 30)) 32 else 64
    while (true) {
        var fat = 0L
        var c = 0L
        repeat(5) { c = (vs - 32 - 2 * fat) / spc; fat = ((c + 2) * 4 + 511) / 512 }
        c = (vs - 32 - 2 * fat) / spc
        if (c >= 65525 || spc == 1) return VolPlan(spc, fat.toInt(), c.toInt())
        spc /= 2
    }
}

class FatItem(val mem: ByteArray?, val node: FNode?, val nclus: Int)

class FatPlan(
    private val prefix: ByteArray, private val reserved: ByteArray, private val fat: ByteArray,
    private val items: List<FatItem>, private val clusterBytes: Int,
    private val tail: ByteArray?, private val tailOffset: Long
) {
    fun write(sink: Sink, cancel: () -> Boolean, progress: (Long) -> Unit) {
        sink.write(prefix, 0, prefix.size)
        sink.write(reserved, 0, reserved.size); sink.write(fat, 0, fat.size); sink.write(fat, 0, fat.size)
        var done = 0L
        for (item in items) {
            if (cancel()) throw IOException("Cancelled")
            if (item.mem != null) sink.write(item.mem, 0, item.mem.size)
            else {
                val n = item.node!!
                n.content!!.writeTo(sink, cancel) { b -> done += b; progress(done) }
                val pad = item.nclus.toLong() * clusterBytes - n.size
                if (pad > 0) sink.zeros(pad)
            }
        }
        if (tail != null) sink.writeAt(tailOffset, tail)
    }
}

// ---------------------------------------------------------------- GPT

internal fun guidBytes(s: String): ByteArray {
    val h = s.replace("-", "")
    val b = ByteArray(16) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    val o = ByteArray(16)
    for (i in 0 until 4) o[i] = b[3 - i]
    for (i in 0 until 2) { o[4 + i] = b[5 - i]; o[6 + i] = b[7 - i] }
    for (i in 8 until 16) o[i] = b[i]
    return o
}

internal fun crc32(b: ByteArray, len: Int = b.size): Long { val c = java.util.zip.CRC32(); c.update(b, 0, len); return c.value }

class GptPart(val type: String, val lba: Long, val sectors: Long, val name: String)

const val GPT_BASIC = "EBD0A0A2-B9E5-4433-87C0-68B6B72699C7"
const val GPT_ESP = "C12A7328-F81F-11D2-BA4B-00A0C93EC93B"

/** Protective MBR + primary GPT (first 34 sectors) and the backup GPT (last 33 sectors) for [parts]. */
fun gptLayoutN(parts: List<GptPart>, diskSectors: Long): Pair<ByteArray, ByteArray> {
    val diskGuid = Random.nextBytes(16)
    val entries = ByteArray(128 * 128)
    val eb = ByteBuffer.wrap(entries).order(ByteOrder.LITTLE_ENDIAN)
    for ((i, part) in parts.withIndex()) {
        val o = i * 128
        System.arraycopy(guidBytes(part.type), 0, entries, o, 16)
        System.arraycopy(Random.nextBytes(16), 0, entries, o + 16, 16)
        eb.putLong(o + 32, part.lba); eb.putLong(o + 40, part.lba + part.sectors - 1)
        val nm = part.name.toByteArray(Charsets.UTF_16LE)
        System.arraycopy(nm, 0, entries, o + 56, minOf(nm.size, 72))
    }
    val arrCrc = crc32(entries)
    fun header(my: Long, alt: Long, entLba: Long): ByteArray {
        val h = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        System.arraycopy("EFI PART".toByteArray(Charsets.US_ASCII), 0, h.array(), 0, 8)
        h.putInt(8, 0x00010000); h.putInt(12, 92)
        h.putLong(24, my); h.putLong(32, alt); h.putLong(40, 34); h.putLong(48, diskSectors - 34)
        System.arraycopy(diskGuid, 0, h.array(), 56, 16)
        h.putLong(72, entLba); h.putInt(80, 128); h.putInt(84, 128); h.putInt(88, arrCrc.toInt())
        h.putInt(16, crc32(h.array(), 92).toInt())
        return h.array()
    }
    val mbr = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
    mbr.put(448, 2); mbr.put(450, 0xEE.toByte()); mbr.put(451, 0xFF.toByte()); mbr.put(452, 0xFF.toByte()); mbr.put(453, 0xFF.toByte())
    mbr.putInt(454, 1); mbr.putInt(458, minOf(diskSectors - 1, 0xFFFFFFFFL).toInt())
    mbr.put(510, 0x55); mbr.put(511, 0xAA.toByte())
    val prefix = ByteArray(512 + 512 + entries.size)
    System.arraycopy(mbr.array(), 0, prefix, 0, 512)
    System.arraycopy(header(1, diskSectors - 1, 2), 0, prefix, 512, 512)
    System.arraycopy(entries, 0, prefix, 1024, entries.size)
    val tail = ByteArray(entries.size + 512)
    System.arraycopy(entries, 0, tail, 0, entries.size)
    System.arraycopy(header(diskSectors - 1, 1, diskSectors - 33), 0, tail, entries.size, 512)
    return prefix to tail
}

private fun gptLayout(partLba: Long, partSectors: Long, diskSectors: Long, label: String) =
    gptLayoutN(listOf(GptPart(GPT_BASIC, partLba, partSectors, label)), diskSectors)

fun buildFat32(root: FNode, vs: Long, label: String, gpt: Boolean = false, diskSectors: Long = 0, spcOverride: Int = 0, partLba: Int = 2048, embedded: Boolean = false): FatPlan {
    val p = volPlan(vs, spcOverride)
    val cb = p.spc * 512
    val dirs = ArrayList<Pair<FNode, FNode?>>()
    val files = ArrayList<FNode>()
    fun walk(n: FNode, parent: FNode?) { dirs.add(n to parent); for (k in n.kids) if (k.dir) walk(k, n) }
    walk(root, null)
    fun collect(n: FNode) { for (k in n.kids.sortedBy { it.name.lowercase() }) { if (k.dir) collect(k) else if (k.size > 0) files.add(k) } }
    collect(root)
    root.cluster = 2
    for ((n, par) in dirs) n.nclus = maxOf(1, (dirBytes(n, if (par == null) null else 0, label).size + cb - 1) / cb)
    var nxt = 2L
    for ((n, _) in dirs) { n.cluster = nxt.toInt(); nxt += n.nclus }
    for (f in files) { f.nclus = ((f.size + cb - 1) / cb).toInt(); f.cluster = nxt.toInt(); nxt += f.nclus }
    val used = nxt - 2
    if (used > p.clusters) throw IOException("The files don't fit: they need ${human(used * cb)} but the volume holds ${human(p.clusters.toLong() * cb)}")

    val fat = IntArray(p.clusters + 2)
    fat[0] = 0x0FFFFFF8; fat[1] = 0x0FFFFFFF
    fun chain(start: Int, n: Int) { for (i in 0 until n) fat[start + i] = if (i < n - 1) start + i + 1 else 0x0FFFFFFF }
    for ((n, _) in dirs) chain(n.cluster, n.nclus)
    for (f in files) chain(f.cluster, f.nclus)
    val fatBytes = ByteArray(p.fat * 512)
    val fb = ByteBuffer.wrap(fatBytes).order(ByteOrder.LITTLE_ENDIAN)
    for (i in fat.indices) fb.putInt(i * 4, fat[i])

    val vol = label.padEnd(11).toByteArray(Charsets.US_ASCII)
    val bs = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
    bs.put(0, 0xEB.toByte()); bs.put(1, 0x58); bs.put(2, 0x90.toByte())
    System.arraycopy("MSWIN4.1".toByteArray(Charsets.US_ASCII), 0, bs.array(), 3, 8)
    bs.putShort(11, 512); bs.put(13, p.spc.toByte()); bs.putShort(14, 32); bs.put(16, 2); bs.put(21, 0xF8.toByte())
    bs.putShort(24, 63); bs.putShort(26, 255); bs.putInt(28, partLba); bs.putInt(32, vs.toInt())
    bs.putInt(36, p.fat); bs.putInt(44, 2); bs.putShort(48, 1); bs.putShort(50, 6)
    bs.put(64, 0x80.toByte()); bs.put(66, 0x29); bs.putInt(67, Random.nextInt())
    System.arraycopy(vol, 0, bs.array(), 71, 11)
    System.arraycopy("FAT32   ".toByteArray(Charsets.US_ASCII), 0, bs.array(), 82, 8)
    bs.put(510, 0x55); bs.put(511, 0xAA.toByte())

    val fsi = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
    fsi.putInt(0, 0x41615252); fsi.putInt(484, 0x61417272)
    fsi.putInt(488, (p.clusters - used).toInt()); fsi.putInt(492, (used + 2).toInt())
    fsi.put(510, 0x55); fsi.put(511, 0xAA.toByte())

    val res = ByteArray(32 * 512)
    System.arraycopy(bs.array(), 0, res, 0, 512); System.arraycopy(fsi.array(), 0, res, 512, 512)
    System.arraycopy(bs.array(), 0, res, 6 * 512, 512); System.arraycopy(fsi.array(), 0, res, 7 * 512, 512)

    val mbr = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
    mbr.putInt(440, Random.nextInt())
    mbr.put(446, 0x80.toByte()); mbr.put(447, 0xFE.toByte()); mbr.put(448, 0xFF.toByte()); mbr.put(449, 0xFF.toByte())
    mbr.put(450, 0x0C); mbr.put(451, 0xFE.toByte()); mbr.put(452, 0xFF.toByte()); mbr.put(453, 0xFF.toByte())
    mbr.putInt(454, partLba); mbr.putInt(458, vs.toInt())
    mbr.put(510, 0x55); mbr.put(511, 0xAA.toByte())

    val items = ArrayList<FatItem>()
    for ((n, par) in dirs) {
        val b = dirBytes(n, if (par == null) null else if (par.cluster == 2) 0 else par.cluster, label)
        val padded = ByteArray(n.nclus * cb)
        System.arraycopy(b, 0, padded, 0, b.size)
        items.add(FatItem(padded, null, n.nclus))
    }
    for (f in files) items.add(FatItem(null, f, f.nclus))
    val prefix = ByteArray(if (embedded) 0 else partLba * 512)
    var tail: ByteArray? = null
    if (embedded) {
    } else if (gpt) {
        val (head, t) = gptLayout(partLba.toLong(), vs, diskSectors, label)
        System.arraycopy(head, 0, prefix, 0, head.size); tail = t
    } else System.arraycopy(mbr.array(), 0, prefix, 0, 512)
    return FatPlan(prefix, res, fatBytes, items, cb, tail, (diskSectors - 33) * 512)
}

// ---------------------------------------------------------------- WIM

class WimRes(val size: Long, val flags: Int, val off: Long, val orig: Long, val ref: Int, val hash: ByteArray)

private fun rhPack(size: Long, flags: Int, off: Long, orig: Long): ByteArray {
    val b = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
    b.putLong(0, size or (flags.toLong() shl 56)); b.putLong(8, off); b.putLong(16, orig)
    return b.array()
}
private fun rhUnpack(b: ByteBuffer, p: Int): LongArray {
    val v = b.getLong(p)
    return longArrayOf(v and 0xFFFFFFFFFFFFFFL, (v ushr 56) and 0xFF, b.getLong(p + 8), b.getLong(p + 16))
}

class Wim(val raf: RandomAccessFile) {
    val hdr = ByteArray(208)
    val flags: Int
    val rhLookup: LongArray
    val rhXml: LongArray
    val rhBoot: LongArray
    val entries = ArrayList<WimRes>()
    val xml: ByteArray

    init {
        raf.seek(0); raf.readFully(hdr)
        if (String(hdr, 0, 5, Charsets.US_ASCII) != "MSWIM") throw IOException("Not a WIM file")
        val h = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        if (h.getInt(12) != 0x10D00) throw IOException("This WIM variant (for example a solid ESD) can't be split")
        flags = h.getInt(16)
        rhLookup = rhUnpack(h, 48); rhXml = rhUnpack(h, 72); rhBoot = rhUnpack(h, 96)
        if (rhLookup[0] <= 0 || rhLookup[0] > (256L shl 20)) throw IOException("Unreadable WIM resource table")
        val lt = ByteArray(rhLookup[0].toInt())
        raf.seek(rhLookup[2]); raf.readFully(lt)
        val lb = ByteBuffer.wrap(lt).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until lt.size / 50) {
            val r = rhUnpack(lb, i * 50)
            if ((r[1].toInt() and 0x10) != 0) throw IOException("This WIM uses solid compression and can't be split")
            entries.add(WimRes(r[0], r[1].toInt(), r[2], r[3], lb.getInt(i * 50 + 26), lt.copyOfRange(i * 50 + 30, i * 50 + 50)))
        }
        if (rhXml[0] <= 0 || rhXml[0] > (64L shl 20)) throw IOException("Unreadable WIM image info")
        xml = ByteArray(rhXml[0].toInt())
        raf.seek(rhXml[2]); raf.readFully(xml)
    }
}

class WimPart(val entries: List<WimRes>, val size: Long)

fun planSplit(w: Wim, limit: Long): List<WimPart> {
    val meta = w.entries.filter { (it.flags and 2) != 0 }
    val data = w.entries.filter { (it.flags and 2) == 0 }.sortedBy { it.off }
    val xml = w.xml.size.toLong()
    val lists = arrayListOf(ArrayList(meta))
    val used = arrayListOf(208L + meta.sumOf { it.size } + xml)
    for (e in data) {
        var i = lists.size - 1
        if (used[i] + e.size + 50L * (lists[i].size + 1) > limit && lists[i].isNotEmpty()) { lists.add(ArrayList()); used.add(208L + xml); i++ }
        if (used[i] + e.size + 50L * (lists[i].size + 1) > limit) throw IOException("A single resource in this WIM is larger than the split size")
        lists[i].add(e); used[i] += e.size
    }
    return lists.indices.map { WimPart(lists[it], used[it] + 50L * lists[it].size) }
}

class WimPartContent(private val w: Wim, private val part: WimPart, private val idx: Int, private val total: Int) : Content {
    override val size: Long = part.size
    override fun writeTo(sink: Sink, cancel: () -> Boolean, progress: (Long) -> Unit) {
        var cur = 208L
        val newOff = HashMap<WimRes, Long>()
        for (e in part.entries) { newOff[e] = cur; cur += e.size }
        val xmlOff = cur; cur += w.xml.size
        val ltOff = cur
        val n = part.entries.size
        val h = ByteBuffer.wrap(w.hdr.copyOf()).order(ByteOrder.LITTLE_ENDIAN)
        h.putInt(16, w.flags or 0x8)
        h.putShort(40, (idx + 1).toShort()); h.putShort(42, total.toShort())
        System.arraycopy(rhPack(50L * n, w.rhLookup[1].toInt(), ltOff, 50L * n), 0, h.array(), 48, 24)
        System.arraycopy(rhPack(w.xml.size.toLong(), w.rhXml[1].toInt(), xmlOff, w.xml.size.toLong()), 0, h.array(), 72, 24)
        val bootIndex = h.getInt(120)
        java.util.Arrays.fill(h.array(), 96, 120, 0); h.putInt(120, 0)
        if (idx == 0 && w.rhBoot[0] > 0) {
            for (e in part.entries) if (e.off == w.rhBoot[2]) {
                System.arraycopy(rhPack(e.size, w.rhBoot[1].toInt(), newOff[e]!!, e.orig), 0, h.array(), 96, 24)
                h.putInt(120, bootIndex)
            }
        }
        java.util.Arrays.fill(h.array(), 124, 148, 0)
        sink.write(h.array(), 0, 208); progress(208)
        val buf = ByteArray(1 shl 20)
        for (e in part.entries) {
            var left = e.size; var o = e.off
            while (left > 0) {
                if (cancel()) throw IOException("Cancelled")
                val k = minOf(left, buf.size.toLong()).toInt()
                w.raf.seek(o); w.raf.readFully(buf, 0, k)
                sink.write(buf, 0, k); progress(k.toLong()); o += k; left -= k
            }
        }
        sink.write(w.xml, 0, w.xml.size); progress(w.xml.size.toLong())
        for (e in part.entries) {
            val b = ByteBuffer.allocate(50).order(ByteOrder.LITTLE_ENDIAN)
            System.arraycopy(rhPack(e.size, e.flags, newOff[e]!!, e.orig), 0, b.array(), 0, 24)
            b.putShort(24, (idx + 1).toShort()); b.putInt(26, e.ref)
            System.arraycopy(e.hash, 0, b.array(), 30, 20)
            sink.write(b.array(), 0, 50); progress(50)
        }
    }
}

class WimImageInfo(val index: Int, val name: String, val description: String, val bytes: Long)

/** Reads the image list (edition names) from a .wim or .esd header: what DISM calls Get-WimInfo. */
fun wimInfo(f: File): List<WimImageInfo> {
    return RandomAccessFile(f, "r").use { raf ->
        val hdr = ByteArray(208); raf.readFully(hdr)
        val h = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val rh = rhUnpack(h, 72)
        if (String(hdr, 0, 5, Charsets.US_ASCII) != "MSWIM" || rh[0] <= 0 || rh[0] > (64L shl 20)) return@use emptyList<WimImageInfo>()
        val x = ByteArray(rh[0].toInt()); raf.seek(rh[2]); raf.readFully(x)
        val text = String(x, Charsets.UTF_16LE).trimStart('\uFEFF')
        val out = ArrayList<WimImageInfo>()
        for (m in Regex("<IMAGE INDEX=\"(\\d+)\"[^>]*>([\\s\\S]*?)</IMAGE>").findAll(text)) {
            val body = m.groupValues[2]
            fun tag(t: String) = Regex("<$t>([\\s\\S]*?)</$t>").find(body)?.groupValues?.get(1)?.trim() ?: ""
            out.add(WimImageInfo(m.groupValues[1].toInt(), tag("DISPLAYNAME").ifEmpty { tag("NAME") }, tag("DESCRIPTION"), tag("TOTALBYTES").toLongOrNull() ?: 0L))
        }
        out
    }
}

// ---------------------------------------------------------------- orchestration

private fun scanTree(dir: File, closers: MutableList<RandomAccessFile>, top: Boolean, split: Boolean): FNode {
    val node = FNode(if (top) "" else dir.name, true, null, dir.lastModified() / 1000)
    val list = dir.listFiles()?.sortedBy { it.name.lowercase() } ?: throw IOException("Can't read " + dir.path)
    for (f in list) {
        if (f.name == "[BOOT]") continue
        if (f.isDirectory) { node.kids.add(scanTree(f, closers, false, split)); continue }
        if (split && f.length() >= (1L shl 32)) {
            if (!f.name.equals("install.wim", ignoreCase = true)) throw IOException(f.name + " is larger than 4 GiB and can't be stored on FAT32")
            val raf = RandomAccessFile(f, "r"); closers.add(raf)
            val w = Wim(raf)
            val parts = planSplit(w, 3800L shl 20)
            for ((i, p) in parts.withIndex())
                node.kids.add(FNode(if (i == 0) "install.swm" else "install${i + 1}.swm", false, WimPartContent(w, p, i, parts.size), f.lastModified() / 1000))
        } else node.kids.add(FNode(f.name, false, DiskContent(f), f.lastModified() / 1000))
    }
    return node
}

private fun totalBytes(n: FNode): Long = n.size + n.kids.sumOf { totalBytes(it) }

class BootOptions(
    val gpt: Boolean = true,
    val label: String = "BOOTABLE",
    val clusterBytes: Int = 0,
    val exfat: Boolean = false,
    val bypassWin11: Boolean = false,
    val bypassNro: Boolean = false,
    val editionIndex: Int = 0,          // 0 = prompt during Setup; >0 = auto-select WIM index
    val driverDir: String = ""          // Optional folder of .inf/.sys/.cat drivers -> $WinPEDriver$
)

internal fun buildUnattendXml(opts: BootOptions): ByteArray? {
    if (!opts.bypassWin11 && !opts.bypassNro && opts.editionIndex <= 0) return null
    val peCommands = ArrayList<String>()
    if (opts.bypassWin11) {
        peCommands += "reg add HKLM\\SYSTEM\\Setup\\LabConfig /v BypassTPMCheck /t REG_DWORD /d 1 /f"
        peCommands += "reg add HKLM\\SYSTEM\\Setup\\LabConfig /v BypassSecureBootCheck /t REG_DWORD /d 1 /f"
        peCommands += "reg add HKLM\\SYSTEM\\Setup\\LabConfig /v BypassRAMCheck /t REG_DWORD /d 1 /f"
        peCommands += "reg add HKLM\\SYSTEM\\Setup\\LabConfig /v BypassCPUCheck /t REG_DWORD /d 1 /f"
    }
    val peXml = if (peCommands.isEmpty()) "" else """
        <RunSynchronous>
          ${peCommands.mapIndexed { i, cmd -> """
          <RunSynchronousCommand wcm:action="add">
            <Order>${i + 1}</Order>
            <Path>$cmd</Path>
          </RunSynchronousCommand>""" }.joinToString("")}
        </RunSynchronous>
    """.trimIndent()

    val installFromXml = if (opts.editionIndex <= 0) "" else """
        <ImageInstall>
          <OSImage>
            <InstallFrom>
              <MetaData wcm:action="add">
                <Key>/IMAGE/INDEX</Key>
                <Value>${opts.editionIndex}</Value>
              </MetaData>
            </InstallFrom>
          </OSImage>
        </ImageInstall>
    """.trimIndent()

    val oobeXml = if (!opts.bypassNro) "" else """
      <settings pass="oobeSystem">
        <component name="Microsoft-Windows-Shell-Setup" processorArchitecture="amd64" publicKeyToken="31bf3856ad364e35" language="neutral" versionScope="nonSxS" xmlns:wcm="http://microsoft.com">
          <OOBE>
            <HideEULAPage>true</HideEULAPage>
            <HideOnlineAccountScreens>true</HideOnlineAccountScreens>
            <ProtectYourPC>3</ProtectYourPC>
          </OOBE>
          <FirstLogonCommands>
            <SynchronousCommand wcm:action="add">
              <Order>1</Order>
              <CommandLine>reg add HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\OOBE /v BypassNRO /t REG_DWORD /d 1 /f</CommandLine>
            </SynchronousCommand>
          </FirstLogonCommands>
        </component>
      </settings>
    """.trimIndent()

    val xml = """<?xml version="1.0" encoding="utf-8"?>
<unattend xmlns="urn:schemas-microsoft-com:unattend">
  <settings pass="windowsPE">
    <component name="Microsoft-Windows-Setup" processorArchitecture="amd64" publicKeyToken="31bf3856ad364e35" language="neutral" versionScope="nonSxS" xmlns:wcm="http://microsoft.com">
      $peXml
      $installFromXml
      <UserData>
        <AcceptEula>true</AcceptEula>
      </UserData>
    </component>
  </settings>
  $oobeXml
</unattend>
""".trimIndent()
    return xml.toByteArray(Charsets.UTF_8)
}

/** Writes a UEFI-bootable drive (MBR or GPT + FAT32/exFAT) from extracted ISO contents in [dir]. Windows install.wim over 4 GiB is split. */
fun buildWindowsMedia(dir: File, sink: Sink, extraBytes: Long, opts: BootOptions, esp: FNode?, cancel: () -> Boolean, progress: (Long, Long) -> Unit): String {
    val closers = ArrayList<RandomAccessFile>()
    try {
        if (sink.logicalSector != 512) throw IOException("This drive uses " + sink.logicalSector + "-byte sectors, which this mode doesn't support. Use Disk image mode.")
        val root = scanTree(dir, closers, true, !opts.exfat)

        buildUnattendXml(opts)?.let { xmlBytes ->
            root.kids.removeAll { it.name.equals("autounattend.xml", ignoreCase = true) }
            root.kids.add(FNode("autounattend.xml", false, MemContent(xmlBytes), System.currentTimeMillis() / 1000))
        }
        if (opts.driverDir.isNotBlank()) {
            val dDir = File(opts.driverDir)
            if (dDir.isDirectory) {
                val drvNode = scanTree(dDir, closers, false, false)
                val winPeNode = FNode("\$WinPEDriver\$", true, null, dDir.lastModified() / 1000)
                winPeNode.kids.addAll(drvNode.kids)
                root.kids.removeAll { it.name.equals("\$WinPEDriver\$", ignoreCase = true) }
                root.kids.add(winPeNode)
            }
        }

        val efi = root.kids.firstOrNull { it.name.equals("efi", ignoreCase = true) }?.kids?.firstOrNull { it.name.equals("boot", ignoreCase = true) }
        if (efi == null || efi.kids.none { val n = it.name.lowercase(); n.startsWith("boot") && n.endsWith(".efi") })
            throw IOException("No UEFI boot files (efi/boot/boot*.efi) found. This ISO is probably BIOS-only: use Disk image mode instead.")
        val total = totalBytes(root)
        val label = opts.label.uppercase().map { if (it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-') it else '_' }.joinToString("").take(11).ifEmpty { "BOOTABLE" }
        if (opts.exfat) return buildExFatMedia(root, total, sink, extraBytes, opts, label, esp, cancel, progress)
        val spc = if (opts.clusterBytes > 0) opts.clusterBytes / 512 else 0
        var vs: Long
        val plan: FatPlan
        if (sink.capacity != Long.MAX_VALUE) {
            val diskSectors = sink.capacity / 512
            vs = if (opts.gpt) (diskSectors - 2048 - 34) / 2048 * 2048 else minOf(diskSectors - 2048, 0xFFFFFFFFL - 2048)
            plan = buildFat32(root, vs, label, opts.gpt, diskSectors, spc)
        } else {
            vs = (total + total / 50 + (96L shl 20) + extraBytes) / 512
            var p: FatPlan? = null
            for (i in 0 until 8) {
                try { p = buildFat32(root, vs, label, opts.gpt, 2048 + vs + 33, spc); break } catch (e: IOException) { vs += vs / 10 }
            }
            plan = p ?: throw IOException("Could not size the virtual image")
        }
        val counting = CountingSink(sink)
        plan.write(counting, cancel) { done -> progress(done, total) }
        if (sink.sparse) {
            val remaining = (2048L + vs) * 512 - counting.count
            if (remaining > 0) counting.zeros(remaining)
        }
        counting.finish()
        return "Bootable drive written (" + human(total) + ", " + (if (opts.gpt) "GPT" else "MBR") + " + FAT32, UEFI)."
    } finally {
        for (c in closers) try { c.close() } catch (e: Exception) { }
    }
}

/** Extracts an ISO using root + /data/local/tmp/7zz executable fallback to avoid Android 10+ SELinux blocks. */
suspend fun extractIso(bin: String, iso: File, out: File, cancel: () -> Boolean, progress: (Float) -> Unit) {
    val script = """
        B={{BIN}}; ISO={{ISO}}; OUT={{OUT}}
        [ -e "@B" ] || { echo "NO_BIN"; exit 1; }
        X="@B"
        "@X" i >/dev/null 2>&1 || { cp "@B" /data/local/tmp/7zz 2>/dev/null && chmod 755 /data/local/tmp/7zz && X=/data/local/tmp/7zz; }
        "@X" i >/dev/null 2>&1 || { echo "NO_EXEC"; exit 1; }
        mkdir -p "@OUT"
        "@X" x -y -bsp1 -o"@OUT" "@ISO"
    """.trimIndent().replace("@", "$")
        .replace("{{BIN}}", q(bin))
        .replace("{{ISO}}", q(iso.absolutePath))
        .replace("{{OUT}}", q(out.absolutePath))

    val p = try {
        ProcessBuilder("su", "-c", "sh -c " + q(script)).redirectErrorStream(true).start()
    } catch (e: IOException) {
        throw IOException("Root (su) is required to unpack ISOs, or extract the ISO to a folder first.")
    }
    val tail = ArrayDeque<String>()
    try {
        val r = p.inputStream.bufferedReader()
        val sb = StringBuilder()
        var c = r.read()
        while (c >= 0) {
            if (cancel()) { p.destroyForcibly(); throw IOException("Cancelled") }
            if (c == '\r'.code || c == '\n'.code) {
                val line = sb.toString().trim()
                if (line.isNotEmpty()) {
                    Regex("(\\d{1,3})%").find(line)?.let { progress(it.groupValues[1].toFloat() / 100f) }
                    if (tail.size >= 5) tail.removeFirst()
                    tail.addLast(line)
                }
                sb.setLength(0)
            } else sb.append(c.toChar())
            c = r.read()
        }
        val code = p.waitFor()
        if (code != 0) {
            val err = tail.lastOrNull().orEmpty()
            when (err) {
                "NO_BIN" -> throw IOException("7-Zip isn't bundled in this APK. Extract the ISO to a folder and select the folder instead.")
                "NO_EXEC" -> throw IOException("7-Zip could not execute on this device architecture.")
                else -> throw IOException("ISO extraction failed: ${err.ifEmpty { "exit code $code" }}")
            }
        }
    } finally {
        p.destroy()
    }
}
