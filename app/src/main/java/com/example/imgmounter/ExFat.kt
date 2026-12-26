package com.example.imgmounter

import android.content.res.AssetManager
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

// =============================================================================================
// exFAT writer. Same idea as the FAT32 one in WinUsb.kt: lay everything out up front, then stream
// it into a Sink in order. exFAT has no 4 GiB file limit, so install.wim never has to be split.
// UEFI firmware can't read exFAT by itself, so the media gets a second small FAT32 partition
// holding a UEFI:NTFS-style loader plus an exFAT driver (as Rufus does).
// =============================================================================================

/** The loader partition: 34 MiB so that a FAT32 volume with 512-byte clusters still has >= 65525 clusters. */
const val ESP_SECTORS = 69632L

class ExFatPlan(private val head: ByteArray, private val items: List<FatItem>, private val clusterBytes: Int) : VolWriter {
    /** Writes the whole used part of the volume at the sink's current position. */
    override fun write(sink: Sink, cancel: () -> Boolean, progress: (Long) -> Unit) {
        sink.write(head, 0, head.size)
        var done = 0L
        for (item in items) {
            if (cancel()) throw IOException("Cancelled")
            if (item.mem != null) sink.write(item.mem, 0, item.mem.size)
            else {
                val n = item.node!!
                Live.add(n.name)
                n.content!!.writeTo(sink, cancel) { b -> done += b; progress(done) }
                val pad = item.nclus.toLong() * clusterBytes - n.size
                if (pad > 0) sink.zeros(pad)
            }
        }
    }
}

private fun upc(c: Char): Int = if (c in 'a'..'z') c.code - 32 else c.code

/** Compressed up-case table: identity everywhere except a-z. */
private fun upcaseTable(): ByteArray {
    val v = ArrayList<Int>()
    v.add(0xFFFF); v.add(0x61)                    // 0x0000..0x0060 map to themselves
    for (c in 'a'..'z') v.add(c.code - 32)         // 0x61..0x7A -> A..Z
    v.add(0xFFFF); v.add(0x10000 - 0x7B)           // 0x7B..0xFFFF map to themselves
    val b = ByteArray(v.size * 2)
    for ((i, x) in v.withIndex()) { b[i * 2] = x.toByte(); b[i * 2 + 1] = (x shr 8).toByte() }
    return b
}

private fun tableChecksum(b: ByteArray): Int {
    var c = 0
    for (x in b) c = (((c and 1) shl 31) or (c ushr 1)) + (x.toInt() and 0xFF)
    return c
}

private fun nameHash(name: String): Int {
    var h = 0
    for (ch in name) {
        val u = upc(ch)
        for (byte in intArrayOf(u and 0xFF, u shr 8)) {
            val r = ((h and 1) shl 15) or (h ushr 1)
            h = (r + byte) and 0xFFFF
        }
    }
    return h
}

private fun setChecksum(set: ByteArray): Int {
    var cs = 0
    for (i in set.indices) {
        if (i == 2 || i == 3) continue
        val r = ((cs shl 15) or (cs ushr 1)) and 0xFFFF
        cs = (r + (set[i].toInt() and 0xFF)) and 0xFFFF
    }
    return cs
}

private fun bootChecksum(sectors: ByteArray): Int {
    var cs = 0
    for (i in 0 until 11 * 512) {
        if (i == 106 || i == 107 || i == 112) continue
        cs = (((cs and 1) shl 31) or (cs ushr 1)) + (sectors[i].toInt() and 0xFF)
    }
    return cs
}

private fun nameEntries(n: FNode) = (n.name.length + 14) / 15

/** [vs] volume sectors; the volume starts at LBA [partLba] of the disk. */
fun buildExFat(root: FNode, vs: Long, label: String, partLba: Long, spcOverride: Int = 0): ExFatPlan {
    val size = vs * 512
    val spc = if (spcOverride > 0) spcOverride else if (size <= (256L shl 20)) 8 else if (size <= (32L shl 30)) 64 else 256
    val cb = spc * 512
    val fatOff = 128L
    var heapOff = (fatOff + spc + spc - 1) / spc * spc
    var clusters = 0L
    var fatLen = 0L
    while (true) {
        val c = (vs - heapOff) / spc
        val fl = ((c + 2) * 4 + 511) / 512
        if (c < 16) throw IOException("The target is too small for an exFAT volume")
        if (fatOff + fl <= heapOff) { clusters = c; fatLen = fl; break }
        heapOff += spc
    }
    if (clusters > 0xFFFFFFF0L) throw IOException("The target is too large for this cluster size")

    val dirs = ArrayList<FNode>()
    val files = ArrayList<FNode>()
    fun walk(n: FNode) { dirs.add(n); for (k in n.kids) { if (k.name.length > 255) throw IOException(k.name + ": file name too long"); if (k.dir) walk(k) } }
    walk(root)
    fun collect(n: FNode) { for (k in n.kids.sortedBy { it.name.lowercase() }) { if (k.dir) collect(k) else if (k.size > 0) files.add(k) } }
    collect(root)

    val bitmapBytes = (clusters + 7) / 8
    val bitmapClus = ((bitmapBytes + cb - 1) / cb).toInt()
    val upcase = upcaseTable()
    val upClus = (upcase.size + cb - 1) / cb
    fun dirSize(n: FNode): Int {
        var e = 1                                  // end marker
        if (n === root) e += 3
        for (k in n.kids) e += 2 + nameEntries(k)
        return e * 32
    }
    var nxt = 2L
    val bitmapStart = nxt.toInt(); nxt += bitmapClus
    val upStart = nxt.toInt(); nxt += upClus
    for (n in dirs) { n.nclus = maxOf(1, (dirSize(n) + cb - 1) / cb); n.cluster = nxt.toInt(); nxt += n.nclus }
    for (f in files) { f.nclus = ((f.size + cb - 1) / cb).toInt(); f.cluster = nxt.toInt(); nxt += f.nclus }
    val used = nxt - 2
    if (used > clusters) throw IOException("The files don't fit: they need ${human(used * cb)} but the volume holds ${human(clusters * cb)}")

    // FAT (one table; every chain is written out, so readers that ignore NoFatChain are happy too)
    val fat = IntArray((clusters + 2).toInt())
    fat[0] = -8; fat[1] = -1
    fun chain(start: Int, n: Int) { for (i in 0 until n) fat[start + i] = if (i < n - 1) start + i + 1 else -1 }
    chain(bitmapStart, bitmapClus); chain(upStart, upClus)
    for (n in dirs) chain(n.cluster, n.nclus)
    for (f in files) chain(f.cluster, f.nclus)

    val bitmap = ByteArray((bitmapClus.toLong() * cb).toInt())
    for (i in 0 until used.toInt()) bitmap[i / 8] = (bitmap[i / 8].toInt() or (1 shl (i % 8))).toByte()

    fun entrySet(k: FNode): ByteArray {
        val ne = nameEntries(k)
        val set = ByteArray((2 + ne) * 32)
        val bb = ByteBuffer.wrap(set).order(ByteOrder.LITTLE_ENDIAN)
        set[0] = 0x85.toByte(); set[1] = (1 + ne).toByte()
        bb.putShort(4, (if (k.dir) 0x10 else 0x20).toShort())
        val (d, t) = fatDate(k.mtime)
        val ts = (d shl 16) or t
        bb.putInt(8, ts); bb.putInt(12, ts); bb.putInt(16, ts)
        set[22] = 0x80.toByte(); set[23] = 0x80.toByte(); set[24] = 0x80.toByte()
        val len = if (k.dir) k.nclus.toLong() * cb else k.size
        set[32] = 0xC0.toByte(); set[33] = (if (len > 0) 1 else 0).toByte()
        set[35] = k.name.length.toByte()
        bb.putShort(36, nameHash(k.name).toShort())
        bb.putLong(40, len); bb.putInt(52, if (len > 0) k.cluster else 0); bb.putLong(56, len)
        for (i in 0 until ne) {
            val o = 64 + i * 32
            set[o] = 0xC1.toByte()
            for (j in 0 until 15) {
                val idx = i * 15 + j
                if (idx >= k.name.length) break
                bb.putShort(o + 2 + j * 2, k.name[idx].code.toShort())
            }
        }
        bb.putShort(2, setChecksum(set).toShort())
        return set
    }

    fun dirBytes(n: FNode): ByteArray {
        val out = ByteArray(n.nclus * cb)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        var p = 0
        if (n === root) {
            val lbl = label.take(11)
            out[0] = 0x83.toByte(); out[1] = lbl.length.toByte()
            for ((i, ch) in lbl.withIndex()) bb.putShort(2 + i * 2, ch.code.toShort())
            out[32] = 0x81.toByte(); out[33] = 0
            bb.putInt(32 + 20, bitmapStart); bb.putLong(32 + 24, bitmapBytes)
            out[64] = 0x82.toByte()
            bb.putInt(64 + 4, tableChecksum(upcase)); bb.putInt(64 + 20, upStart); bb.putLong(64 + 24, upcase.size.toLong())
            p = 96
        }
        for (k in n.kids) { val s = entrySet(k); System.arraycopy(s, 0, out, p, s.size); p += s.size }
        return out
    }

    val items = ArrayList<FatItem>()
    items.add(FatItem(bitmap, null, bitmapClus))
    items.add(FatItem(upcase.copyOf(upClus * cb), null, upClus))
    for (n in dirs) items.add(FatItem(dirBytes(n), null, n.nclus))
    for (f in files) items.add(FatItem(null, f, f.nclus))

    // Boot region: 12 sectors, then an identical backup of them, then padding up to the FAT.
    val head = ByteArray((heapOff * 512).toInt())
    val bs = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
    bs.put(0, 0xEB.toByte()); bs.put(1, 0x76); bs.put(2, 0x90.toByte())
    System.arraycopy("EXFAT   ".toByteArray(Charsets.US_ASCII), 0, head, 3, 8)
    bs.putLong(64, partLba); bs.putLong(72, vs)
    bs.putInt(80, fatOff.toInt()); bs.putInt(84, fatLen.toInt()); bs.putInt(88, heapOff.toInt()); bs.putInt(92, clusters.toInt())
    bs.putInt(96, dirs[0].cluster); bs.putInt(100, Random.nextInt()); bs.putShort(104, 0x0100)
    bs.put(108, 9); bs.put(109, Integer.numberOfTrailingZeros(spc).toByte()); bs.put(110, 1); bs.put(111, 0x80.toByte()); bs.put(112, 0xFF.toByte())
    bs.put(510, 0x55); bs.put(511, 0xAA.toByte())
    for (i in 1..8) { head[i * 512 + 510] = 0x55; head[i * 512 + 511] = 0xAA.toByte() }
    val cs = bootChecksum(head)
    for (i in 0 until 128) bs.putInt(11 * 512 + i * 4, cs)
    System.arraycopy(head, 0, head, 12 * 512, 12 * 512)
    for (i in fat.indices) bs.putInt((fatOff * 512).toInt() + i * 4, fat[i])
    return ExFatPlan(head, items, cb)
}

// ---------------------------------------------------------------- loader partition support

class MemContent(private val bytes: ByteArray) : Content {
    override val size: Long = bytes.size.toLong()
    override fun writeTo(sink: Sink, cancel: () -> Boolean, progress: (Long) -> Unit) { sink.write(bytes, 0, bytes.size); progress(size) }
}

/** Reads the bundled UEFI loader tree (assets/uefi_ntfs/...). Null when this build doesn't carry it. */
fun loadEspTree(am: AssetManager, base: String = "uefi_ntfs"): FNode? {
    fun walk(path: String, name: String): FNode {
        val kids = am.list(path) ?: emptyArray()
        if (kids.isEmpty()) return FNode(name, false, MemContent(am.open(path).use { it.readBytes() }), 0)
        val n = FNode(name, true, null, 0)
        for (k in kids.sorted()) n.kids.add(walk("$path/$k", k))
        return n
    }
    return try { walk(base, "").takeIf { it.kids.isNotEmpty() } } catch (e: Exception) { null }
}

/** Writes a sequential stream at a fixed byte offset using aligned writeAt() calls. */
class AtSink(private val inner: Sink, base: Long) : Sink {
    override val capacity: Long get() = inner.capacity
    override val sparse: Boolean get() = inner.sparse
    override val logicalSector: Int get() = inner.logicalSector
    private val buf = ByteArray(1 shl 20)
    private var fill = 0
    private var pos = base
    private fun flush() {
        if (fill == 0) return
        val n = (fill + 511) / 512 * 512
        java.util.Arrays.fill(buf, fill, n, 0)
        inner.writeAt(pos, if (n == buf.size) buf else buf.copyOf(n))
        pos += n; fill = 0
    }
    override fun write(b: ByteArray, off: Int, len: Int) {
        var o = off; var left = len
        while (left > 0) {
            val n = minOf(left, buf.size - fill)
            System.arraycopy(b, o, buf, fill, n)
            fill += n; o += n; left -= n
            if (fill == buf.size) flush()
        }
    }
    override fun zeros(n: Long) { val z = ByteArray(65536); var left = n; while (left > 0) { val k = minOf(left, z.size.toLong()).toInt(); write(z, 0, k); left -= k } }
    override fun writeAt(offset: Long, data: ByteArray) = inner.writeAt(offset, data)
    override fun finish() = flush()
    override fun close() { }
}

private fun hasDriver(n: FNode, prefix: String): Boolean =
    (!n.dir && n.name.lowercase().startsWith(prefix)) || n.kids.any { hasDriver(it, prefix) }

private fun makeVol(fs: String, root: FNode, vs: Long, label: String, partLba: Long, spc: Int): VolWriter =
    if (fs == "ntfs") buildNtfs(root, vs, label, partLba, spc) else buildExFat(root, vs, label, partLba, spc)

/** exFAT or NTFS data partition first (Windows only mounts the first partition of a USB stick), loader partition after it. */
fun buildExFatMedia(
    root: FNode, total: Long, sink: Sink, extraBytes: Long, opts: BootOptions, label: String, esp: FNode?,
    cancel: () -> Boolean, progress: (Long, Long) -> Unit
): String {
    val drv = if (opts.fs == "ntfs") "ntfs_" else "exfat_"
    if (esp == null || !hasDriver(esp, drv)) throw IOException("The UEFI " + opts.fs.uppercase() + " driver isn't bundled in this build (its download step failed in GitHub). Use FAT32 instead.")
    val spc = if (opts.clusterBytes > 0) opts.clusterBytes / 512 else 0
    val part1 = 2048L
    val gptTail = if (opts.gpt) 34L else 0L
    var plan: VolWriter? = null
    var vs1: Long
    val espLba: Long
    val diskSectors: Long
    if (sink.capacity != Long.MAX_VALUE) {
        diskSectors = sink.capacity / 512
        espLba = (diskSectors - gptTail - ESP_SECTORS) / 2048 * 2048
        vs1 = if (opts.gpt) espLba - part1 else minOf(espLba - part1, 0xFFFFFFFFL - part1)
        if (vs1 < 65536) throw IOException("The drive is too small")
        plan = makeVol(opts.fs, root, vs1, label, part1, spc)
    } else {
        vs1 = (total + total / 50 + (96L shl 20) + extraBytes) / 512 / 2048 * 2048
        var last: IOException? = null
        for (i in 0 until 8) {
            try { plan = makeVol(opts.fs, root, vs1, label, part1, spc); break } catch (e: IOException) { last = e; vs1 = (vs1 + vs1 / 10) / 2048 * 2048 }
        }
        if (plan == null) throw last ?: IOException("Could not size the virtual image")
        espLba = part1 + vs1
        diskSectors = espLba + ESP_SECTORS + gptTail
    }
    val exPlan = plan ?: throw IOException("Could not size the volume")

    val prefix = ByteArray((part1 * 512).toInt())
    var tail: ByteArray? = null
    if (opts.gpt) {
        val (head, t) = gptLayoutN(listOf(GptPart(GPT_BASIC, part1, vs1, label), GptPart(GPT_ESP, espLba, ESP_SECTORS, "UEFI_LOADER")), diskSectors)
        System.arraycopy(head, 0, prefix, 0, head.size); tail = t
    } else {
        val m = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN)
        m.putInt(440, Random.nextInt())
        fun entry(o: Int, boot: Int, type: Int, lba: Long, n: Long) {
            m.put(o, boot.toByte()); m.put(o + 1, 0xFE.toByte()); m.put(o + 2, 0xFF.toByte()); m.put(o + 3, 0xFF.toByte())
            m.put(o + 4, type.toByte()); m.put(o + 5, 0xFE.toByte()); m.put(o + 6, 0xFF.toByte()); m.put(o + 7, 0xFF.toByte())
            m.putInt(o + 8, lba.toInt()); m.putInt(o + 12, n.toInt())
        }
        entry(446, 0x80, 0x07, part1, vs1)
        entry(462, 0x00, 0xEF, espLba, ESP_SECTORS)
        m.put(510, 0x55); m.put(511, 0xAA.toByte())
    }

    val counting = CountingSink(sink)
    counting.write(prefix, 0, prefix.size)
    exPlan.write(counting, cancel) { d -> progress(d, total) }

    val espPlan = buildFat32(esp, ESP_SECTORS, "UEFI_LOADER", false, 0, 0, espLba.toInt(), true)
    val at = AtSink(sink, espLba * 512)
    espPlan.write(at, cancel) { }
    at.finish()
    if (tail != null) sink.writeAt((diskSectors - 33) * 512, tail)
    sink.finish()
    return "Bootable drive written (" + human(total) + ", " + (if (opts.gpt) "GPT" else "MBR") + " + " + opts.fs.uppercase() + " + UEFI loader)."
}
