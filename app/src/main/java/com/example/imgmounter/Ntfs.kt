package com.example.imgmounter

import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.random.Random

// =============================================================================================
// NTFS 3.1 writer for bootable media. Everything is laid out up front: system files, one MFT
// record per file or folder, folder indexes as real B-trees, file data as one contiguous run.
// The volume is meant to be read (UEFI:NTFS loader, Windows Setup), not written back to.
// =============================================================================================

/** A volume that can be streamed into a Sink starting at its first sector. */
interface VolWriter {
    fun write(sink: Sink, cancel: () -> Boolean, progress: (Long) -> Unit)
}

class NtfsPlan(
    private val items: List<FatItem>, private val clusterBytes: Int,
    private val backupOffset: Long, private val boot: ByteArray
) : VolWriter {
    override fun write(sink: Sink, cancel: () -> Boolean, progress: (Long) -> Unit) {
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
        sink.writeAt(backupOffset, boot)   // backup boot sector: the last sector of the volume
    }
}

private const val REC = 1024
private const val IB = 4096
private const val SID = 0x100L

private fun al8(x: Int) = (x + 7) and 7.inv()
private fun ByteArray.p16(o: Int, v: Int) { this[o] = v.toByte(); this[o + 1] = (v shr 8).toByte() }
private fun ByteArray.p32(o: Int, v: Long) { for (i in 0 until 4) this[o + i] = (v shr (8 * i)).toByte() }
private fun ByteArray.p64(o: Int, v: Long) { for (i in 0 until 8) this[o + i] = (v shr (8 * i)).toByte() }
private fun bytesOf(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
private fun ntTime(unixSec: Long): Long = (maxOf(unixSec, 0L) + 11644473600L) * 10_000_000L
private fun ref(rec: Int, seq: Int): Long = rec.toLong() or (seq.toLong() shl 48)

/** Update-sequence fix-up: the last two bytes of every 512-byte sector are replaced by the USN. */
private fun fixups(b: ByteArray, usaOfs: Int, sectors: Int) {
    b.p16(usaOfs, 1)
    for (s in 0 until sectors) {
        val e = s * 512 + 510
        b[usaOfs + 2 + s * 2] = b[e]; b[usaOfs + 3 + s * 2] = b[e + 1]
        b[e] = 1; b[e + 1] = 0
    }
}

private fun bytesFor(v: Long, signed: Boolean): Int {
    for (n in 1 until 8) {
        val lo = if (signed) -(1L shl (8 * n - 1)) else 0L
        val hi = if (signed) (1L shl (8 * n - 1)) - 1 else (1L shl (8 * n)) - 1
        if (v in lo..hi) return n
    }
    return 8
}

/** Mapping pairs for (length, lcn) runs; lcn < 0 is a hole. */
private fun mp(runs: List<Pair<Long, Long>>): ByteArray {
    val out = ByteArrayOutputStream()
    var prev = 0L
    for ((len, lcn) in runs) {
        val lb = bytesFor(len, false)
        if (lcn < 0) {
            out.write(lb)
            for (i in 0 until lb) out.write(((len shr (8 * i)) and 0xFF).toInt())
        } else {
            val d = lcn - prev
            val ob = bytesFor(d, true)
            out.write((ob shl 4) or lb)
            for (i in 0 until lb) out.write(((len shr (8 * i)) and 0xFF).toInt())
            for (i in 0 until ob) out.write(((d shr (8 * i)) and 0xFF).toInt())
            prev = lcn
        }
    }
    out.write(0)
    return out.toByteArray()
}

private fun stdInfo(t: Long, attrs: Int): ByteArray {
    val v = ByteArray(72)
    v.p64(0, t); v.p64(8, t); v.p64(16, t); v.p64(24, t)
    v.p32(32, attrs.toLong()); v.p32(52, SID)
    return v
}

private fun fnKey(parent: Long, name: String, t: Long, alloc: Long, size: Long, flags: Long, nameType: Int): ByteArray {
    val v = ByteArray(66 + name.length * 2)
    v.p64(0, parent); v.p64(8, t); v.p64(16, t); v.p64(24, t); v.p64(32, t)
    v.p64(40, alloc); v.p64(48, size); v.p32(56, flags)
    v[64] = name.length.toByte(); v[65] = nameType.toByte()
    for ((i, c) in name.withIndex()) v.p16(66 + i * 2, c.code)
    return v
}

/** One 1 KiB MFT record under construction. */
private class MRec(val num: Int, seq: Int, flags: Int) {
    val buf = ByteArray(REC)
    private var off = 0x38
    private var inst = 0
    init {
        "FILE".toByteArray(Charsets.US_ASCII).copyInto(buf)
        buf.p16(4, 0x30); buf.p16(6, 3); buf.p16(16, seq); buf.p16(18, 1); buf.p16(20, 0x38); buf.p16(22, flags)
        buf.p32(28, REC.toLong()); buf.p32(44, num.toLong())
    }
    private fun room(len: Int) { if (off + len + 8 > REC) throw IOException("A name or folder is too long to fit an NTFS record") }

    fun resident(type: Int, name: String, value: ByteArray, resFlags: Int = 0) {
        val vo = al8(0x18 + name.length * 2)
        val len = al8(vo + value.size)
        room(len)
        val o = off
        buf.p32(o, type.toLong()); buf.p32(o + 4, len.toLong()); buf[o + 9] = name.length.toByte()
        buf.p16(o + 10, 0x18); buf.p16(o + 14, inst++)
        buf.p32(o + 16, value.size.toLong()); buf.p16(o + 20, vo); buf[o + 22] = resFlags.toByte()
        for ((i, c) in name.withIndex()) buf.p16(o + 0x18 + i * 2, c.code)
        value.copyInto(buf, o + vo)
        off += len
    }

    fun nonres(type: Int, name: String, runs: ByteArray, high: Long, alloc: Long, size: Long, init: Long, flags: Int = 0, sparse: Boolean = false) {
        val hs = if (sparse) 0x48 else 0x40
        val mo = al8(hs + name.length * 2)
        val len = al8(mo + runs.size)
        room(len)
        val o = off
        buf.p32(o, type.toLong()); buf.p32(o + 4, len.toLong()); buf[o + 8] = 1; buf[o + 9] = name.length.toByte()
        buf.p16(o + 10, hs); buf.p16(o + 12, flags); buf.p16(o + 14, inst++)
        buf.p64(o + 24, high); buf.p16(o + 32, mo); buf.p16(o + 34, if (sparse) 4 else 0)
        buf.p64(o + 40, alloc); buf.p64(o + 48, size); buf.p64(o + 56, init)
        for ((i, c) in name.withIndex()) buf.p16(o + hs + i * 2, c.code)
        runs.copyInto(buf, o + mo)
        off += len
    }

    fun finish(): ByteArray {
        buf.p32(off, 0xFFFFFFFFL)
        buf.p32(24, (off + 8).toLong()); buf.p16(40, inst)
        fixups(buf, 0x30, 2)
        return buf
    }
}

// ---------------------------------------------------------------- folder indexes (B-trees)

private class IEnt(val ref: Long, val name: String, val key: ByteArray) {
    var child = -1L
    val size: Int get() = al8(16 + key.size) + (if (child >= 0) 8 else 0)
    fun put(out: ByteArray, o: Int) {
        out.p64(o, ref); out.p16(o + 8, size); out.p16(o + 10, key.size); out.p16(o + 12, if (child >= 0) 1 else 0)
        key.copyInto(out, o + 16)
        if (child >= 0) out.p64(o + size - 8, child)
    }
}

private class Blk(val ents: List<IEnt>, val endChild: Long)
private class IdxLayout(val rootEnts: List<IEnt>, val rootEnd: Long, val blocks: List<Blk>)

private fun entsBytes(list: List<IEnt>, endChild: Long): ByteArray {
    val endSize = if (endChild >= 0) 24 else 16
    val out = ByteArray(list.sumOf { it.size } + endSize)
    var o = 0
    for (e in list) { e.put(out, o); o += e.size }
    out.p16(o + 8, endSize); out.p16(o + 12, if (endChild >= 0) 3 else 2)
    if (endChild >= 0) out.p64(o + 16, endChild)
    return out
}

/** Splits a sorted entry list into index blocks, promoting separators until the rest fits the MFT record. */
private fun layoutIndex(sorted: List<IEnt>, rootCap: Int, vcnStep: Long): IdxLayout {
    if (rootCap < 24) throw IOException("A folder name is too long to fit an NTFS record")
    var cur: List<IEnt> = sorted
    var curEnd = -1L
    val blocks = ArrayList<Blk>()
    val cap = IB - 0x40 - 24
    while (true) {
        val need = cur.sumOf { it.size } + (if (curEnd >= 0) 24 else 16)
        if (need <= rootCap) return IdxLayout(cur, curEnd, blocks)
        val groups = ArrayList<MutableList<IEnt>>()
        val seps = ArrayList<IEnt>()
        var g = ArrayList<IEnt>()
        var sz = 0
        for ((i, e) in cur.withIndex()) {
            val es = e.size
            if (sz + es > cap) {
                if (i == cur.size - 1) {
                    val s = g.removeAt(g.size - 1)
                    groups.add(g); seps.add(s)
                    g = arrayListOf(e); sz = es
                } else {
                    groups.add(g); seps.add(e)
                    g = ArrayList(); sz = 0
                }
            } else { g.add(e); sz += es }
        }
        groups.add(g)
        for ((j, grp) in groups.withIndex()) {
            val end = if (j < seps.size) seps[j].child else curEnd
            val idx = blocks.size
            blocks.add(Blk(grp, end))
            if (j < seps.size) seps[j].child = idx * vcnStep
        }
        curEnd = (blocks.size - 1) * vcnStep
        cur = seps
    }
}

private fun indxBlock(vcn: Long, b: Blk): ByteArray {
    val out = ByteArray(IB)
    "INDX".toByteArray(Charsets.US_ASCII).copyInto(out)
    out.p16(4, 0x28); out.p16(6, 9); out.p64(16, vcn)
    val body = entsBytes(b.ents, b.endChild)
    out.p32(0x18, 0x28); out.p32(0x1C, (0x28 + body.size).toLong()); out.p32(0x20, (IB - 0x18).toLong())
    out[0x24] = if (b.endChild >= 0) 1 else 0
    body.copyInto(out, 0x40)
    fixups(out, 0x28, 8)
    return out
}

private fun indexRoot(attrType: Int, collation: Int, entries: ByteArray, large: Boolean, cpb: Int): ByteArray {
    val v = ByteArray(32 + entries.size)
    v.p32(0, attrType.toLong()); v.p32(4, collation.toLong()); v.p32(8, IB.toLong()); v[12] = cpb.toByte()
    v.p32(16, 16); v.p32(20, (16 + entries.size).toLong()); v.p32(24, (16 + entries.size).toLong()); v[28] = if (large) 1 else 0
    entries.copyInto(v, 32)
    return v
}

private fun viewEntry(key: ByteArray, data: ByteArray): ByteArray {
    val dOff = 16 + key.size
    val len = al8(dOff + data.size)
    val e = ByteArray(len)
    e.p16(0, dOff); e.p16(2, data.size); e.p16(8, len); e.p16(10, key.size)
    key.copyInto(e, 16); data.copyInto(e, dOff)
    return e
}

private fun endEntry(): ByteArray { val e = ByteArray(16); e.p16(8, 16); e.p16(12, 2); return e }

private fun cmpName(a: String, b: String, up: ShortArray): Int {
    for (i in 0 until minOf(a.length, b.length)) {
        val x = up[a[i].code].toInt() and 0xFFFF
        val y = up[b[i].code].toInt() and 0xFFFF
        if (x != y) return x - y
    }
    return a.length - b.length
}

// ---------------------------------------------------------------- security descriptor ($Secure)

private fun defaultSd(): ByteArray {
    val parts = listOf(
        bytesOf(1, 0, 0x04, 0x80, 48, 0, 0, 0, 64, 0, 0, 0, 0, 0, 0, 0, 20, 0, 0, 0),         // header: owner, group, DACL
        bytesOf(2, 0, 28, 0, 1, 0, 0, 0),                                                        // ACL, one ACE
        bytesOf(0, 3, 20, 0, 0xFF, 0x01, 0x1F, 0x00),                                            // allow, full control
        bytesOf(1, 1, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0),                                             // Everyone
        bytesOf(1, 2, 0, 0, 0, 0, 0, 5, 0x20, 0, 0, 0, 0x20, 0x02, 0, 0),                        // owner: Administrators
        bytesOf(1, 1, 0, 0, 0, 0, 0, 5, 18, 0, 0, 0)                                             // group: SYSTEM
    )
    val out = ByteArray(76)
    var o = 0
    for (p in parts) { p.copyInto(out, o); o += p.size }
    return out
}

private fun sdHash(sd: ByteArray): Long {
    var h = 0
    var i = 0
    while (i + 4 <= sd.size) {
        val w = (sd[i].toInt() and 0xFF) or ((sd[i + 1].toInt() and 0xFF) shl 8) or ((sd[i + 2].toInt() and 0xFF) shl 16) or ((sd[i + 3].toInt() and 0xFF) shl 24)
        h = ((h shl 3) or (h ushr 29)) + w
        i += 4
    }
    return h.toLong() and 0xFFFFFFFFL
}

// ---------------------------------------------------------------- the volume

private val SYS_NAMES = listOf("\$MFT", "\$MFTMirr", "\$LogFile", "\$Volume", "\$AttrDef", ".", "\$Bitmap", "\$Boot", "\$BadClus", "\$Secure", "\$UpCase", "\$Extend")

/** [vs] sectors for the volume; it starts at LBA [partLba] of the disk. */
fun buildNtfs(root: FNode, vs: Long, label: String, partLba: Long, spcOverride: Int = 0): NtfsPlan {
    val size = vs * 512
    val spc = if (spcOverride > 0) minOf(spcOverride, 8) else if (size < (512L shl 20)) 2 else 8
    val cb = spc * 512
    val clusters = (vs - 1) / spc
    if (clusters < 4096) throw IOException("The target is too small for an NTFS volume")
    val now = System.currentTimeMillis() / 1000
    val t0 = ntTime(now)
    val up = ShortArray(65536) { Character.toUpperCase(it.toChar()).code.toShort() }
    fun cc(bytes: Long) = (bytes + cb - 1) / cb

    // nodes and record numbers
    val all = ArrayList<FNode>()
    fun walk(n: FNode) { for (k in n.kids) { if (k.name.length > 255) throw IOException(k.name + ": file name too long"); all.add(k); if (k.dir) walk(k) } }
    walk(root)
    val recOf = HashMap<FNode, Int>()
    for ((i, n) in all.withIndex()) recOf[n] = 24 + i
    val records = (24 + all.size + 3) / 4 * 4
    val parentOf = HashMap<FNode, FNode>()
    fun linkParents(n: FNode) { for (k in n.kids) { parentOf[k] = n; if (k.dir) linkParents(k) } }
    linkParents(root)

    // cluster plan, in on-disk order
    var nxt = 0L
    fun alloc(n: Long): Long { val s = nxt; nxt += n; return s }
    val items = ArrayList<FatItem>()
    fun mem(b: ByteArray, c: Long) = items.add(FatItem(b, null, c.toInt()))

    val bootC = cc(8192); val bootL = alloc(bootC); val bootB = ByteArray((bootC * cb).toInt()); mem(bootB, bootC)
    val mftC = cc(records.toLong() * REC); val mftL = alloc(mftC); val mftB = ByteArray((mftC * cb).toInt()); mem(mftB, mftC)
    val mbSize = al8((records + 7) / 8); val mbC = cc(mbSize.toLong()); val mbL = alloc(mbC); val mbB = ByteArray((mbC * cb).toInt()); mem(mbB, mbC)
    val mirC = cc(4096); val mirL = alloc(mirC); val mirB = ByteArray((mirC * cb).toInt()); mem(mirB, mirC)
    val logSize = 2L shl 20; val logC = cc(logSize); val logL = alloc(logC); val logB = ByteArray((logC * cb).toInt()) { 0xFF.toByte() }; mem(logB, logC)
    val adLen = 17 * 160; val adC = cc(adLen.toLong()); val adL = alloc(adC); val adB = ByteArray((adC * cb).toInt()); mem(adB, adC)
    val bmSize = al8(((clusters + 7) / 8).toInt()); val bmC = cc(bmSize.toLong()); val bmL = alloc(bmC); val bmB = ByteArray((bmC * cb).toInt()); mem(bmB, bmC)
    val ucC = cc(131072); val ucL = alloc(ucC); val ucB = ByteArray((ucC * cb).toInt()); mem(ucB, ucC)
    val sdsLen = 0x40000L + 96; val sdsC = cc(sdsLen); val sdsL = alloc(sdsC); val sdsB = ByteArray((sdsC * cb).toInt()); mem(sdsB, sdsC)

    // file sizes in clusters
    for (n in all) if (!n.dir) n.nclus = cc(n.size).toInt()

    val cpb = if (cb <= IB) IB / cb else 0xF4
    val vcnStep = (IB / cb).toLong()
    fun userKey(n: FNode, alloc: Long, size: Long): ByteArray {
        val parent = parentOf[n]!!
        val pRef = if (parent === root) ref(5, 5) else ref(recOf[parent]!!, 1)
        val t = if (n.mtime > 0) ntTime(n.mtime) else t0
        return fnKey(pRef, n.name, t, alloc, size, if (n.dir) 0x10000000L else 0x20L, 1)
    }
    fun sysKey(num: Int, alloc: Long, size: Long, flags: Long): ByteArray =
        fnKey(ref(5, 5), SYS_NAMES[num], t0, alloc, size, flags, 3)

    // 7-Zip style sizes of the system files, shared by their records and the root index
    val sysAlloc = longArrayOf(mftC * cb, mirC * cb, logC * cb, 0, adC * cb, 0, bmC * cb, bootC * cb, 0, 0, ucC * cb, 0)
    val sysSize = longArrayOf(records.toLong() * REC, 4096, logSize, 0, adLen.toLong(), 0, bmSize.toLong(), 8192, 0, 0, 131072, 0)
    val sysFlags = LongArray(12) { 0x06L }
    sysFlags[5] = 0x10000006L; sysFlags[11] = 0x10000006L; sysFlags[9] = 0x20000006L
    val sysKeys = Array(12) { sysKey(it, sysAlloc[it], sysSize[it], sysFlags[it]) }

    // folder indexes, children before parents
    val dirs = ArrayList<FNode>()
    fun dirsOf(n: FNode) { dirs.add(n); for (k in n.kids) if (k.dir) dirsOf(k) }
    dirsOf(root)
    val layoutOf = HashMap<FNode, IdxLayout>()
    val dirAlloc = HashMap<FNode, Long>()
    for (d in dirs.asReversed()) {
        val ents = ArrayList<IEnt>()
        for (k in d.kids) {
            val a = if (k.dir) dirAlloc[k]!! else k.nclus.toLong() * cb
            val s = if (k.dir) dirAlloc[k]!! else k.size
            val key = userKey(k, a, s)
            ents.add(IEnt(ref(recOf[k]!!, 1), k.name, key))
        }
        val nameLen = if (d === root) 1 else d.name.length
        if (d === root) for (i in 0 until 12) ents.add(IEnt(ref(i, if (i == 0) 1 else i), SYS_NAMES[i], sysKeys[i]))
        ents.sortWith { a, b -> cmpName(a.name, b.name, up) }
        val cap = REC - 0x38 - 8 - 96 - al8(0x18 + 66 + nameLen * 2) - 0x20 - 32 - 0x80
        val lay = layoutIndex(ents, cap, vcnStep)
        layoutOf[d] = lay
        dirAlloc[d] = if (d === root) 0L else lay.blocks.size.toLong() * IB
    }
    val dirLcn = HashMap<FNode, Long>()
    val dirBytes = HashMap<FNode, ByteArray>()
    for (d in dirs) {
        val lay = layoutOf[d]!!
        if (lay.blocks.isEmpty()) continue
        val c = lay.blocks.size.toLong() * IB / cb
        dirLcn[d] = alloc(c)
        val b = ByteArray((c * cb).toInt())
        for ((i, blk) in lay.blocks.withIndex()) indxBlock(i * vcnStep, blk).copyInto(b, i * IB)
        dirBytes[d] = b
        mem(b, c)
    }
    val fileLcn = HashMap<FNode, Long>()
    for (n in all) if (!n.dir && n.size > 0) { fileLcn[n] = alloc(n.nclus.toLong()); items.add(FatItem(null, n, n.nclus)) }
    if (nxt > clusters) throw IOException("The files don't fit: they need ${human(nxt * cb)} but the volume holds ${human(clusters * cb)}")

    // ---- system file contents
    val up16 = ByteArray(131072)
    for (i in 0 until 65536) up16.p16(i * 2, up[i].toInt() and 0xFFFF)
    up16.copyInto(ucB)

    val attrDefs = listOf(
        Triple("\$STANDARD_INFORMATION", 0x10, longArrayOf(0x40, 0x30, 0x48)), Triple("\$ATTRIBUTE_LIST", 0x20, longArrayOf(0x80, 0, -1)),
        Triple("\$FILE_NAME", 0x30, longArrayOf(0x42, 0x44, 0x242)), Triple("\$OBJECT_ID", 0x40, longArrayOf(0x40, 0, 0x100)),
        Triple("\$SECURITY_DESCRIPTOR", 0x50, longArrayOf(0x80, 0, -1)), Triple("\$VOLUME_NAME", 0x60, longArrayOf(0x40, 2, 0x100)),
        Triple("\$VOLUME_INFORMATION", 0x70, longArrayOf(0x40, 0xC, 0xC)), Triple("\$DATA", 0x80, longArrayOf(0, 0, -1)),
        Triple("\$INDEX_ROOT", 0x90, longArrayOf(0x40, 0, -1)), Triple("\$INDEX_ALLOCATION", 0xA0, longArrayOf(0x80, 0, -1)),
        Triple("\$BITMAP", 0xB0, longArrayOf(0x80, 0, -1)), Triple("\$REPARSE_POINT", 0xC0, longArrayOf(0x80, 0, 0x4000)),
        Triple("\$EA_INFORMATION", 0xD0, longArrayOf(0x40, 8, 8)), Triple("\$EA", 0xE0, longArrayOf(0, 0, 0x10000)),
        Triple("\$PROPERTY_SET", 0xF0, longArrayOf(0x40, 0, -1)), Triple("\$LOGGED_UTILITY_STREAM", 0x100, longArrayOf(0x80, 0, 0x10000))
    )
    for ((i, d) in attrDefs.withIndex()) {
        val o = i * 160
        for ((j, c) in d.first.withIndex()) adB.p16(o + j * 2, c.code)
        adB.p32(o + 128, d.second.toLong()); adB.p32(o + 140, d.third[0]); adB.p64(o + 144, d.third[1]); adB.p64(o + 152, d.third[2])
    }

    val sd = defaultSd()
    val hash = sdHash(sd)
    val sdsEntry = ByteArray(96)
    sdsEntry.p32(0, hash); sdsEntry.p32(4, SID); sdsEntry.p64(8, 0); sdsEntry.p32(16, 96)
    sd.copyInto(sdsEntry, 20)
    sdsEntry.copyInto(sdsB, 0); sdsEntry.copyInto(sdsB, 0x40000)
    val sdHeader = ByteArray(20)
    sdHeader.p32(0, hash); sdHeader.p32(4, SID); sdHeader.p64(8, 0); sdHeader.p32(16, 96)
    val shKey = ByteArray(8); shKey.p32(0, hash); shKey.p32(4, SID)
    val siKey = ByteArray(4); siKey.p32(0, SID)
    val sdhEntries = viewEntry(shKey, sdHeader + bytesOf(0x49, 0, 0x49, 0)).also { it.p16(2, sdHeader.size) } + endEntry()
    val siiEntries = viewEntry(siKey, sdHeader) + endEntry()

    // ---- records
    val recs = arrayOfNulls<ByteArray>(records)
    fun sysRec(num: Int, flags: Int, attrs: Int): MRec {
        val r = MRec(num, if (num == 0) 1 else num, flags)
        r.resident(0x10, "", stdInfo(t0, attrs))
        r.resident(0x30, "", sysKeys[num], 1)
        return r
    }
    fun data(r: MRec, type: Int, name: String, c: Long, lcn: Long, size: Long, alloc: Long = c * cb) =
        r.nonres(type, name, mp(listOf(c to lcn)), c - 1, alloc, size, size)

    run {
        val r = sysRec(0, 1, 0x06)
        data(r, 0x80, "", mftC, mftL, records.toLong() * REC)
        data(r, 0xB0, "", mbC, mbL, mbSize.toLong())
        recs[0] = r.finish()
    }
    run { val r = sysRec(1, 1, 0x06); data(r, 0x80, "", mirC, mirL, 4096); recs[1] = r.finish() }
    run { val r = sysRec(2, 1, 0x06); data(r, 0x80, "", logC, logL, logSize); recs[2] = r.finish() }
    run {
        val r = sysRec(3, 1, 0x06)
        val vn = ByteArray(minOf(label.length, 32) * 2)
        for ((i, c) in label.take(32).withIndex()) vn.p16(i * 2, c.code)
        r.resident(0x60, "", vn)
        r.resident(0x70, "", bytesOf(0, 0, 0, 0, 0, 0, 0, 0, 3, 1, 0, 0))
        r.resident(0x80, "", ByteArray(0))
        recs[3] = r.finish()
    }
    run { val r = sysRec(4, 1, 0x06); data(r, 0x80, "", adC, adL, adLen.toLong()); recs[4] = r.finish() }
    run {
        val lay = layoutOf[root]!!
        val r = sysRec(5, 3, 0x06)
        r.resident(0x90, "\$I30", indexRoot(0x30, 1, entsBytes(lay.rootEnts, lay.rootEnd), lay.blocks.isNotEmpty(), cpb))
        if (lay.blocks.isNotEmpty()) {
            val c = lay.blocks.size.toLong() * IB / cb
            data(r, 0xA0, "\$I30", c, dirLcn[root]!!, c * cb)
            r.resident(0xB0, "\$I30", ByteArray(al8((lay.blocks.size + 7) / 8)).also { for (i in 0 until lay.blocks.size) it[i / 8] = (it[i / 8].toInt() or (1 shl (i % 8))).toByte() })
        }
        recs[5] = r.finish()
    }
    run { val r = sysRec(6, 1, 0x06); data(r, 0x80, "", bmC, bmL, bmSize.toLong()); recs[6] = r.finish() }
    run { val r = sysRec(7, 1, 0x06); data(r, 0x80, "", bootC, bootL, 8192); recs[7] = r.finish() }
    run {
        val r = sysRec(8, 1, 0x06)
        r.resident(0x80, "", ByteArray(0))
        val total = clusters * cb
        r.nonres(0x80, "\$Bad", mp(listOf(clusters to -1L)), clusters - 1, total, total, 0, 0x8000, true)
        recs[8] = r.finish()
    }
    run {
        val r = sysRec(9, 9, 0x06)          // in use + view index
        r.nonres(0x80, "\$SDS", mp(listOf(sdsC to sdsL)), sdsC - 1, sdsC * cb, sdsLen, sdsLen)
        r.resident(0x90, "\$SDH", indexRoot(0, 0x12, sdhEntries, false, cpb))
        r.resident(0x90, "\$SII", indexRoot(0, 0x10, siiEntries, false, cpb))
        recs[9] = r.finish()
    }
    run { val r = sysRec(10, 1, 0x06); data(r, 0x80, "", ucC, ucL, 131072); recs[10] = r.finish() }
    run {
        val r = sysRec(11, 3, 0x06)
        r.resident(0x90, "\$I30", indexRoot(0x30, 1, endEntry(), false, cpb))
        recs[11] = r.finish()
    }
    for (i in 12 until 24) recs[i] = MRec(i, i, 1).finish()

    for (n in all) {
        val num = recOf[n]!!
        val r = MRec(num, 1, if (n.dir) 3 else 1)
        if (n.dir) {
            val lay = layoutOf[n]!!
            r.resident(0x10, "", stdInfo(if (n.mtime > 0) ntTime(n.mtime) else t0, 0))
            r.resident(0x30, "", userKey(n, dirAlloc[n]!!, dirAlloc[n]!!), 1)
            r.resident(0x90, "\$I30", indexRoot(0x30, 1, entsBytes(lay.rootEnts, lay.rootEnd), lay.blocks.isNotEmpty(), cpb))
            if (lay.blocks.isNotEmpty()) {
                val c = lay.blocks.size.toLong() * IB / cb
                data(r, 0xA0, "\$I30", c, dirLcn[n]!!, c * cb)
                r.resident(0xB0, "\$I30", ByteArray(al8((lay.blocks.size + 7) / 8)).also { for (i in 0 until lay.blocks.size) it[i / 8] = (it[i / 8].toInt() or (1 shl (i % 8))).toByte() })
            }
        } else {
            r.resident(0x10, "", stdInfo(if (n.mtime > 0) ntTime(n.mtime) else t0, 0x20))
            r.resident(0x30, "", userKey(n, n.nclus.toLong() * cb, n.size), 1)
            if (n.size > 0) data(r, 0x80, "", n.nclus.toLong(), fileLcn[n]!!, n.size) else r.resident(0x80, "", ByteArray(0))
        }
        recs[num] = r.finish()
    }
    for (i in 0 until records) recs[i]?.copyInto(mftB, i * REC)
    mftB.copyInto(mirB, 0, 0, 4096)
    for (i in 0 until 24 + all.size) mbB[i / 8] = (mbB[i / 8].toInt() or (1 shl (i % 8))).toByte()
    for (i in 0 until nxt.toInt()) bmB[i / 8] = (bmB[i / 8].toInt() or (1 shl (i % 8))).toByte()
    for (i in clusters.toInt() until bmSize * 8) bmB[i / 8] = (bmB[i / 8].toInt() or (1 shl (i % 8))).toByte()

    // ---- boot sector (also the backup in the last sector)
    val bs = ByteArray(512)
    bytesOf(0xEB, 0x52, 0x90).copyInto(bs)
    "NTFS    ".toByteArray(Charsets.US_ASCII).copyInto(bs, 3)
    bs.p16(11, 512); bs[13] = spc.toByte(); bs[21] = 0xF8.toByte(); bs.p16(24, 63); bs.p16(26, 255)
    bs.p32(28, partLba); bs.p32(36, 0x00800080L); bs.p64(40, vs - 1)
    bs.p64(48, mftL); bs.p64(56, mirL)
    bs[64] = (if (cb <= REC) REC / cb else 0xF6).toByte(); bs[68] = cpb.toByte()
    bs.p64(72, Random.nextLong())
    bs[510] = 0x55; bs[511] = 0xAA.toByte()
    bs.copyInto(bootB)

    return NtfsPlan(items, cb, (partLba + vs - 1) * 512, bs)
}
