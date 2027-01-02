package com.example.imgmounter

import java.nio.ByteBuffer
import java.text.Normalizer

/** A file or folder to be packed into a new HFS+ volume. */
class HNode(val name: String, val dir: Boolean, val size: Long = 0, val mtime: Long = 0, val mode: Int = 420, val src: String = "", val link: Boolean = false) {
    val kids = ArrayList<HNode>()
}
/** [head] = blocks 0..dataStart (volume header, bitmap, trees); [copies] = (source file, start block, size) still to be written. */
class HfsImage(val head: ByteArray, val alt: ByteArray, val totalBytes: Long, val copies: List<Triple<String, Long, Long>>)

private typealias Item = Pair<ByteArray, ByteArray>

/** Pure-Kotlin HFS+ writer (no kernel driver). Builds a complete non-journaled volume with 4 KiB blocks. */
object HfsPlus {
    private const val BS = 4096
    private fun nfd(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD)
    private fun u16(s: String) = nfd(s).toByteArray(Charsets.UTF_16BE)
    private fun mac(t: Long) = ((t + 2082844800L) and 0xFFFFFFFFL).toInt()
    private class Rec(val parent: Int, val sname: String, val key: ByteArray, val data: ByteArray)
    private class Tree(val nodes: List<ByteArray>, val depth: Int, val root: Int, val leaves: Int)

    private fun key(parent: Int, nb: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(8 + nb.size)
        b.putShort(0, (6 + nb.size).toShort()); b.putInt(2, parent); b.putShort(6, (nb.size / 2).toShort())
        System.arraycopy(nb, 0, b.array(), 8, nb.size)
        return b.array()
    }
    private fun perms(b: ByteBuffer, p: Int, mode: Int, dir: Boolean) {
        b.putInt(p, 0); b.putInt(p + 4, 0); b.putShort(p + 10, ((if (dir) 0x4000 else 0x8000) or (mode and 0xFFF)).toShort())
    }
    private fun fork(b: ByteBuffer, p: Int, logical: Long, clump: Int, start: Int, count: Int) {
        b.putLong(p, logical); b.putInt(p + 8, clump); b.putInt(p + 12, count)
        if (count > 0) { b.putInt(p + 16, start); b.putInt(p + 20, count) }
    }

    private fun pack(items: List<Item>): List<List<Item>> {
        val groups = ArrayList<List<Item>>()
        var cur = ArrayList<Item>(); var used = 16
        for (item in items) {
            if (cur.isNotEmpty() && used + item.second.size + 2 > BS) { groups.add(cur); cur = ArrayList(); used = 16 }
            cur.add(item); used += item.second.size + 2
        }
        if (cur.isNotEmpty()) groups.add(cur)
        return groups
    }

    private fun mknode(recs: List<ByteArray>, kind: Int, height: Int, fl: Int, bl: Int): ByteArray {
        val b = ByteBuffer.allocate(BS)
        b.putInt(0, fl); b.putInt(4, bl); b.put(8, kind.toByte()); b.put(9, height.toByte()); b.putShort(10, recs.size.toShort())
        var off = 14
        for ((i, r) in recs.withIndex()) {
            b.putShort(BS - 2 * (i + 1), off.toShort()); System.arraycopy(r, 0, b.array(), off, r.size); off += r.size
        }
        b.putShort(BS - 2 * (recs.size + 1), off.toShort())
        return b.array()
    }

    private fun btree(items: List<Item>): Tree {
        var cur = pack(items)
        var nxt = 1; var height = 1
        var nums = (nxt until nxt + cur.size).toList(); nxt += cur.size
        val leaves = cur.size
        val all = ArrayList<Pair<Int, ByteArray>>()
        while (true) {
            for ((i, g) in cur.withIndex())
                all.add(nums[i] to mknode(g.map { it.second }, if (height == 1) -1 else 0, height,
                    if (i + 1 < nums.size) nums[i + 1] else 0, if (i > 0) nums[i - 1] else 0))
            if (cur.size == 1) break
            val idx = cur.mapIndexed { i, g -> g[0].first to (g[0].first + ByteBuffer.allocate(4).putInt(nums[i]).array()) }
            cur = pack(idx); height++
            nums = (nxt until nxt + cur.size).toList(); nxt += cur.size
        }
        all.sortBy { it.first }
        return Tree(all.map { it.second }, height, nums[0], leaves)
    }

    private fun header(depth: Int, root: Int, leafRecs: Int, first: Int, last: Int, total: Int, free: Int, clump: Int, maxKey: Int, attrs: Int): ByteArray {
        require(total - free <= (BS - 256) * 8) { "Too many files for one volume" }
        val n = ByteBuffer.allocate(BS)
        n.put(8, 1); n.putShort(10, 3)
        n.putShort(14, depth.toShort()); n.putInt(16, root); n.putInt(20, leafRecs); n.putInt(24, first); n.putInt(28, last)
        n.putShort(32, BS.toShort()); n.putShort(34, maxKey.toShort()); n.putInt(36, total); n.putInt(40, free); n.putInt(46, clump)
        n.put(51, 0xCF.toByte()); n.putInt(52, attrs)
        for (i in 0 until total - free) n.put(248 + i / 8, (n.get(248 + i / 8).toInt() or (0x80 shr (i % 8))).toByte())
        n.putShort(BS - 2, 14); n.putShort(BS - 4, 120); n.putShort(BS - 6, 248); n.putShort(BS - 8, (BS - 8).toShort())
        return n.array()
    }

    /** [forceTotal] = exact number of 4 KiB blocks (multiple of 8) when formatting an existing image; 0 = auto size. */
    /** [spareNodes] = empty catalog nodes to set aside, for a volume that another tool will add many files to. */
    fun build(root: HNode, label: String, forceTotal: Int = 0, spareNodes: Int = 0, bless: Boolean = false): HfsImage {
        val nowSec = System.currentTimeMillis() / 1000
        val top = HNode(label, true, 0, nowSec, 493); top.kids.addAll(root.kids)
        val flat = ArrayList<Triple<HNode, Int, Int>>()
        var next = 16
        fun walk(n: HNode, pid: Int, cid: Int) { flat.add(Triple(n, pid, cid)); for (k in n.kids) { val c = next++; walk(k, cid, c) } }
        walk(top, 1, 2)
        val files = flat.filter { !it.first.dir }
        val dataBlocks = files.sumOf { (it.first.size + BS - 1) / BS }

        fun catalog(starts: Map<Int, Pair<Int, Int>>): Pair<Tree, Int> {
            val recs = ArrayList<Rec>()
            for ((n, pid, cid) in flat) {
                val nb = u16(n.name); val sn = nfd(n.name).lowercase()
                val m = mac(if (n.mtime > 0) n.mtime else nowSec)
                if (n.dir) {
                    val d = ByteBuffer.allocate(88)
                    d.putShort(0, 1); d.putInt(4, n.kids.size); d.putInt(8, cid)
                    for (o in intArrayOf(12, 16, 20, 24)) d.putInt(o, m)
                    perms(d, 32, if (cid == 2) (n.mode or 493) else n.mode, true)
                    // Finder flag "has a custom icon", which makes Macs look for .VolumeIcon.icns.
                    if (cid == 2 && n.kids.any { it.name == ".VolumeIcon.icns" }) d.putShort(56, 0x0400)
                    recs.add(Rec(pid, sn, key(pid, nb), d.array()))
                    val t = ByteBuffer.allocate(10 + nb.size)
                    t.putShort(0, 3); t.putInt(4, pid); t.putShort(8, (nb.size / 2).toShort())
                    System.arraycopy(nb, 0, t.array(), 10, nb.size)
                    recs.add(Rec(cid, "", key(cid, ByteArray(0)), t.array()))
                } else {
                    val (st, bl) = starts[cid] ?: (0 to ((n.size + BS - 1) / BS).toInt())
                    val d = ByteBuffer.allocate(248)
                    d.putShort(0, 2); d.putInt(8, cid)
                    for (o in intArrayOf(12, 16, 20, 24)) d.putInt(o, m)
                    perms(d, 32, n.mode, false)
                    d.putShort(2, 2) // has a thread record
                    if (n.link) {
                        d.putShort(42, (0xA000 or (n.mode and 0xFFF)).toShort())
                        d.putInt(48, 0x736C6E6B); d.putInt(52, 0x72686170) // 'slnk', 'rhap'
                    }
                    fork(d, 88, n.size, 0, st, bl)
                    recs.add(Rec(pid, sn, key(pid, nb), d.array()))
                    // HFS+ requires a thread record for every file too.
                    val t = ByteBuffer.allocate(10 + nb.size)
                    t.putShort(0, 4); t.putInt(4, pid); t.putShort(8, (nb.size / 2).toShort())
                    System.arraycopy(nb, 0, t.array(), 10, nb.size)
                    recs.add(Rec(cid, "", key(cid, ByteArray(0)), t.array()))
                }
            }
            recs.sortWith(compareBy<Rec>({ it.parent }, { it.sname }))
            return btree(recs.map { it.key to (it.key + it.data) }) to recs.size
        }

        val catBlocks = 1 + catalog(emptyMap()).first.nodes.size + spareNodes
        val slack = maxOf(2048L, dataBlocks / 4)
        val aGuess = (dataBlocks + catBlocks) / 8 / BS + 2
        var total = if (forceTotal > 0) forceTotal.toLong() else 3 + aGuess + catBlocks + dataBlocks + slack + 1
        total = (total + 7) / 8 * 8
        require(total < Int.MAX_VALUE) { "Image too large" }
        val tot = total.toInt()
        val a = ((tot / 8) + BS - 1) / BS
        val dataStart = 1 + a + 1 + catBlocks
        require(dataStart + dataBlocks + 1 <= tot) { "Image is too small for this content" }

        val starts = HashMap<Int, Pair<Int, Int>>()
        var cur = dataStart
        for ((n, _, c) in files) { val b = ((n.size + BS - 1) / BS).toInt(); starts[c] = cur to b; cur += b }
        val (tree, nrecs) = catalog(starts)
        check(tree.nodes.size + 1 + spareNodes == catBlocks)

        val now = mac(nowSec)
        val arr = ByteArray(dataStart * BS)
        val vh = ByteBuffer.allocate(512)
        vh.putShort(0, 0x482B); vh.putShort(2, 4); vh.putInt(4, 0x100); vh.putInt(8, 0x31302E30)
        vh.putInt(16, now); vh.putInt(20, now); vh.putInt(28, now)
        vh.putInt(32, files.size); vh.putInt(36, flat.size - files.size - 1)
        vh.putInt(40, BS); vh.putInt(44, tot); vh.putInt(48, tot - cur - 1); vh.putInt(52, cur)
        vh.putInt(56, 65536); vh.putInt(60, 65536); vh.putInt(64, next); vh.putInt(68, 1); vh.putLong(72, 1)
        fork(vh, 112, a.toLong() * BS, a * BS, 1, a)
        fork(vh, 192, BS.toLong(), BS, 1 + a, 1)
        fork(vh, 272, catBlocks.toLong() * BS, catBlocks * BS, 2 + a, catBlocks)
        if (bless) {
            // What a Mac's firmware reads to find the loader: finderInfo[0] and [5] the folder, [1] boot.efi.
            var folder = top
            for (name in listOf("System", "Library", "CoreServices")) folder = folder.kids.first { it.name == name }
            val loader = folder.kids.first { it.name == "boot.efi" }
            val folderId = flat.first { it.first === folder }.third
            vh.putInt(80, folderId); vh.putInt(84, flat.first { it.first === loader }.third); vh.putInt(100, folderId)
        }
        System.arraycopy(vh.array(), 0, arr, 1024, 512)

        fun setBit(i: Int) { val p = BS + i / 8; arr[p] = (arr[p].toInt() or (0x80 shr (i % 8))).toByte() }
        for (i in 0 until cur) setBit(i)
        setBit(tot - 1)

        val ext = BS * (1 + a); val cat = BS * (2 + a)
        System.arraycopy(header(0, 0, 0, 0, 0, 1, 0, BS, 10, 2), 0, arr, ext, BS)
        System.arraycopy(header(tree.depth, tree.root, nrecs, 1, tree.leaves, catBlocks, spareNodes, catBlocks * BS, 516, 6), 0, arr, cat, BS)
        for ((i, nb) in tree.nodes.withIndex()) System.arraycopy(nb, 0, arr, cat + BS * (1 + i), BS)

        val copies = files.filter { it.first.size > 0 }.map { Triple(it.first.src, starts[it.third]!!.first.toLong(), it.first.size) }
        return HfsImage(arr, vh.array().copyOf(), tot.toLong() * BS, copies)
    }
}

/** Packs a folder into a brand-new HFS+ image using the built-in writer. */
private suspend fun runBatches(lines: List<Pair<String, Long>>, onProgress: (Float) -> Unit) {
    val total = maxOf(1L, lines.sumOf { it.second })
    var done = 0L; var batchBytes = 0L; var n = 0
    val sb = StringBuilder()
    suspend fun flush() {
        if (sb.isEmpty()) return
        rootPipe("sh", sb.toString().toByteArray())
        done += batchBytes; onProgress(done.toFloat() / total)
        sb.setLength(0); batchBytes = 0; n = 0
    }
    for ((l, b) in lines) { sb.append(l).append('\n'); batchBytes += b; n++; if (n >= 100 || batchBytes >= (256L shl 20)) flush() }
    flush()
}

suspend fun packFolder(src: String, img: String, label: String, onProgress: (Float) -> Unit = {}): Pair<Boolean, String> {
    val f = q(img)
    val (_, ex) = Root.run("[ -e $f ] && echo exists")
    if (ex == "exists") return false to "A file with that name already exists"
    val base = src.trimEnd('/')
    val (_, out) = Root.run(ns("find ${q(base)} -mindepth 1 -exec stat -c '%F|%s|%Y|%a|%n' {} +"))
    val root = HNode(label, true, 0, 0, 493)
    val byPath = HashMap<String, HNode>(); byPath[base] = root
    var skipped = 0; var count = 0
    for (line in out.lines()) {
        val p = line.split("|", limit = 5)
        if (p.size < 5) continue
        val path = p[4]
        val parent = byPath[path.substringBeforeLast('/')]
        val name = path.substringAfterLast('/')
        if (parent == null || name.length > 255) { skipped++; continue }
        val mtime = p[2].toLongOrNull() ?: 0L
        when {
            p[0] == "directory" -> { val n = HNode(name, true, 0, mtime, p[3].toIntOrNull(8) ?: 493); parent.kids.add(n); byPath[path] = n }
            p[0].startsWith("regular") -> { parent.kids.add(HNode(name, false, p[1].toLongOrNull() ?: 0L, mtime, p[3].toIntOrNull(8) ?: 420, path)); count++ }
            else -> skipped++
        }
    }
    val image = try { HfsPlus.build(root, label.replace(Regex("[^A-Za-z0-9 _.-]"), "").ifEmpty { "Untitled" }) }
    catch (e: Exception) { return false to (e.message ?: "Could not build the HFS+ volume") }
    Root.run("truncate -s ${image.totalBytes} $f")
    val r1 = rootPipe("dd of=$f bs=4096 conv=notrunc 2>/dev/null", image.head)
    val r2 = rootPipe("dd of=$f bs=512 seek=${(image.totalBytes - 1024) / 512} conv=notrunc 2>/dev/null", image.alt)
    if (r1.first != 0 || r2.first != 0) { Root.run("rm -f $f"); return false to "Writing the image failed" }
    runBatches(image.copies.map { (s, blk, size) -> "dd if=${q(s)} of=$f bs=4096 seek=$blk conv=notrunc 2>/dev/null" to size }, onProgress)
    return true to "Packed $count files into ${disp(img)}" + if (skipped > 0) " ($skipped items skipped)" else ""
}

// ---------- Read-only HFS+ browsing without mounting ----------

class HEntry(val id: Int, val name: String, val dir: Boolean, val size: Long, val extents: List<Pair<Long, Long>>)
class HfsVolume(val file: String, val base: Long, val bs: Int, val label: String, val kids: Map<Int, List<HEntry>>)

suspend fun openHfs(file: String, base: Long): Pair<HfsVolume?, String> {
    val h = readBytes(file, base, 2048)
    if (h.size < 1536) return null to "Could not read the image"
    val sig = h.str(1024, 2)
    if (sig != "H+" && sig != "HX") return null to "Not an HFS+ volume"
    val bs = h.u(1024 + 40, 4, true).toInt()
    val logical = h.u(1024 + 272, 8, true)
    if (bs < 512 || logical > (48L shl 20)) return null to "Catalog too large to open (${logical shr 20} MB)"
    val exts = (0 until 8).map { h.u(1024 + 272 + 16 + 8 * it, 4, true) to h.u(1024 + 272 + 20 + 8 * it, 4, true) }.filter { it.second > 0 }
    if (exts.sumOf { it.second * bs } < logical) return null to "This volume's catalog uses overflow extents (not supported)"
    val out = java.io.ByteArrayOutputStream()
    for ((s, c) in exts) out.write(readBytes(file, base + s * bs, (c * bs).toInt()))
    val cat = out.toByteArray()
    if (cat.size < logical) return null to "Could not read the catalog"
    val ns = cat.u(32, 2, true).toInt()
    if (ns < 512 || ns > 65536) return null to "Unreadable catalog"
    val kids = HashMap<Int, MutableList<HEntry>>()
    var label = "HFS+"
    var node = cat.u(24, 4, true).toInt()
    var guard = 0
    while (node != 0 && guard++ < 5_000_000) {
        val b = node * ns
        if (b + ns > cat.size) break
        val fl = cat.u(b, 4, true).toInt()
        val n = cat.u(b + 10, 2, true).toInt()
        for (i in 0 until n) {
            val r = b + cat.u(b + ns - 2 * (i + 1), 2, true).toInt()
            val kl = cat.u(r, 2, true).toInt(); val parent = cat.u(r + 2, 4, true).toInt(); val nl = cat.u(r + 6, 2, true).toInt()
            val name = Normalizer.normalize(String(cat, r + 8, nl * 2, Charsets.UTF_16BE), Normalizer.Form.NFC)
            if (name.startsWith("\u0000")) continue
            var d = r + 2 + kl
            if ((d - r) % 2 == 1) d++
            when (cat.u(d, 2, true).toInt()) {
                1 -> { val e = HEntry(cat.u(d + 8, 4, true).toInt(), name, true, 0, emptyList()); if (parent == 1) label = name else kids.getOrPut(parent) { ArrayList() }.add(e) }
                2 -> {
                    val ex = (0 until 8).map { cat.u(d + 88 + 16 + 8 * it, 4, true) to cat.u(d + 88 + 20 + 8 * it, 4, true) }.filter { it.second > 0 }
                    kids.getOrPut(parent) { ArrayList() }.add(HEntry(cat.u(d + 8, 4, true).toInt(), name, false, cat.u(d + 88, 8, true), ex))
                }
            }
        }
        node = fl
    }
    return HfsVolume(file, base, bs, label, kids) to "ok"
}

/** Copies items out of the image to [dest] by reading the data blocks directly (no mount). */
suspend fun copyOut(v: HfsVolume, items: List<HEntry>, dest: String, onProgress: (Float) -> Unit = {}): String {
    val lines = ArrayList<Pair<String, Long>>()
    lines.add("mkdir -p ${q(dest)}" to 0L)
    var sb = StringBuilder()
    val img = q(v.file)
    var files = 0; var incomplete = 0
    fun dd(off: Long, len: Long, out: String) {
        var o = off; var left = len
        if (o % 4096 == 0L && left >= 4096) {
            val n = left / 4096
            sb.append("dd if=$img bs=4096 skip=${o / 4096} count=$n 2>/dev/null >> $out\n"); o += n * 4096; left -= n * 4096
        }
        if (left > 0) sb.append("dd if=$img bs=512 skip=${o / 512} count=${(left + 511) / 512} 2>/dev/null >> $out\n")
    }
    fun emit(e: HEntry, dir: String) {
        val path = dir + "/" + e.name.replace('/', '_')
        val p = q(path)
        if (e.dir) { lines.add("mkdir -p $p" to 0L); v.kids[e.id]?.forEach { emit(it, path) } }
        else {
            sb = StringBuilder()
            sb.append(": > $p\n")
            var left = e.size
            for ((s, c) in e.extents) { if (left <= 0) break; val len = minOf(c * v.bs, left); dd(v.base + s * v.bs, len, p); left -= len }
            if (left > 0) incomplete++
            sb.append("truncate -s ${e.size} $p"); files++
            lines.add(sb.toString() to e.size)
        }
    }
    items.forEach { emit(it, dest.trimEnd('/')) }
    runBatches(lines, onProgress)
    return "Copied $files file${if (files == 1) "" else "s"} to ${disp(dest)}" + if (incomplete > 0) " ($incomplete incomplete: fragmented files)" else ""
}
