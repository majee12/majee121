package com.example.imgmounter

import java.io.IOException

// Recovery that goes further than undelete on FAT and NTFS: folders left behind by a format,
// and deleted files on ext3/ext4 and Mac OS Extended. Everything here only reads the disk.

private const val LIMIT = 200_000

/** Runs of allocation units as (byte offset on disk, length), joining neighbours. */
private fun runsOf(base: Long, unit: Long, runs: List<Pair<Long, Long>>): List<Pair<Long, Long>> {
    val out = ArrayList<Pair<Long, Long>>()
    for ((first, n) in runs) {
        val off = if (first < 0) -1L else base + first * unit
        val last = out.lastOrNull()
        if (off >= 0 && last != null && last.first >= 0 && last.first + last.second == off) out[out.lastIndex] = last.first to last.second + n * unit
        else out += off to n * unit
    }
    return out
}

// ---------- FAT and exFAT folders that survived a format ----------

/**
 * A quick format empties the allocation table and the top folder, but not the folders under it. This looks at
 * every cluster for one of those and lists what it names. The layout is taken from the present boot sector, so
 * it finds files from before only if the drive was formatted the same way again.
 */
class LostFolders(private val d: PDisk, private val base: Long, b: ByteArray, private val cancel: () -> Boolean) {
    private val exfat = Bin.has(b, 3, "EXFAT   ")
    private val bps = if (exfat) 1 shl Bin.u8(b, 108).coerceIn(9, 12) else Bin.le(b, 11, 2).toInt()
    private val spc = if (exfat) 1 shl Bin.u8(b, 109).coerceIn(0, 16) else Bin.u8(b, 13)
    private val cluster = bps.toLong() * spc
    private val heap: Long
    private val count: Long

    init {
        if (bps !in 512..4096 || spc < 1 || cluster > (32L shl 20)) throw IOException("The boot sector is not usable")
        if (exfat) {
            heap = base + Bin.le(b, 88, 4) * bps
            count = Bin.le(b, 92, 4)
        } else {
            val fats = Bin.u8(b, 16)
            val fatSize = Bin.le(b, 22, 2).let { if (it != 0L) it else Bin.le(b, 36, 4) }
            val total = Bin.le(b, 19, 2).let { if (it != 0L) it else Bin.le(b, 32, 4) }
            val rootSectors = (Bin.le(b, 17, 2).toInt() * 32 + bps - 1) / bps
            val data = Bin.le(b, 14, 2) + fats * fatSize + rootSectors
            heap = base + data * bps
            count = if (spc > 0) (total - data) / spc else 0
        }
        if (count < 1) throw IOException("The boot sector is not usable")
    }

    private class Item(val name: String, val dir: Boolean, val start: Long, val size: Long, val erased: Boolean)

    private fun valid(c: Long) = c >= 2 && c < count + 2
    private fun at(c: Long) = heap + (c - 2) * cluster

    private fun startsFolder(b: ByteArray, o: Int): Boolean = if (exfat) {
        (Bin.u8(b, o) == 0x85 || Bin.u8(b, o) == 0x05) && Bin.u8(b, o + 1) in 2..18 && (Bin.u8(b, o + 32) and 0x7F) == 0x40
    } else {
        Bin.has(b, o, ".          ") && Bin.has(b, o + 32, "..         ") && Bin.u8(b, o + 11) == 0x10
    }

    private fun entries(dir: ByteArray): List<Item> {
        val out = ArrayList<Item>()
        val long = ArrayList<String>()
        var o = 0
        while (o + 32 <= dir.size) {
            val t = Bin.u8(dir, o)
            if (t == 0) break
            if (exfat) {
                if (t != 0x85 && t != 0x05) { o += 32; continue }
                val more = Bin.u8(dir, o + 1)
                val s = o + 32
                if (more < 2 || s + 32 > dir.size || (Bin.u8(dir, s) and 0x7F) != 0x40) { o += 32; continue }
                val name = StringBuilder()
                val len = Bin.u8(dir, s + 3)
                for (i in 2..more) {
                    val e = o + 32 * i
                    if (e + 32 > dir.size || (Bin.u8(dir, e) and 0x7F) != 0x41) break
                    for (k in 0 until 15) if (name.length < len) name.append(Bin.le(dir, e + 2 + 2 * k, 2).toInt().toChar())
                }
                if (name.isNotEmpty()) out += Item(name.toString(), Bin.le(dir, o + 4, 2).toInt() and 0x10 != 0,
                    Bin.le(dir, s + 20, 4), Bin.le(dir, s + 24, 8), t == 0x05)
                o += 32 * (more + 1)
            } else {
                val attr = Bin.u8(dir, o + 11)
                if (attr == 0x0F) {
                    val s = StringBuilder()
                    for (i in intArrayOf(1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30)) {
                        val ch = Bin.le(dir, o + i, 2).toInt()
                        if (ch == 0 || ch == 0xFFFF) break
                        s.append(ch.toChar())
                    }
                    long.add(0, s.toString()); o += 32; continue
                }
                var name = long.joinToString("")
                long.clear()
                if (name.isEmpty()) {
                    val stem = Bin.text(dir, o, 8).let { if (t == 0xE5 && it.isNotEmpty()) "_" + it.drop(1) else it }
                    val ext = Bin.text(dir, o + 8, 3)
                    name = if (ext.isEmpty()) stem else "$stem.$ext"
                }
                val start = (Bin.le(dir, o + 20, 2) shl 16) or Bin.le(dir, o + 26, 2)
                if (attr and 0x08 == 0 && name != "." && name != "..") out += Item(name, attr and 0x10 != 0, start, Bin.le(dir, o + 28, 4), t == 0xE5)
                o += 32
            }
        }
        return out
    }

    fun scan(progress: (Long, Long) -> Unit): List<Deleted> {
        val folders = LinkedHashMap<Long, List<Item>>()
        val perRead = maxOf(1L, (1L shl 20) / cluster)
        var c = 2L
        while (c < count + 2 && !cancel() && folders.size < LIMIT) {
            val n = minOf(perRead, count + 2 - c)
            val block = d.read(at(c), (n * cluster).toInt())
            var i = 0L
            while (i < n) {
                val o = (i * cluster).toInt()
                if (o + 64 <= block.size && startsFolder(block, o)) {
                    // A large folder carries on in the next clusters until an unused entry.
                    val all = java.io.ByteArrayOutputStream()
                    var k = c + i
                    var part = block.copyOfRange(o, minOf(block.size, o + cluster.toInt()))
                    while (true) {
                        all.write(part)
                        val ended = (0 until part.size / 32).any { Bin.u8(part, it * 32) == 0 }
                        k++
                        if (ended || !valid(k) || all.size() >= (4 shl 20)) break
                        part = d.read(at(k), cluster.toInt())
                        val kind = Bin.u8(part, 0)
                        if (if (exfat) kind !in setOf(0x85, 0x05, 0xC0, 0xC1, 0x40, 0x41) else startsFolder(part, 0)) break
                    }
                    folders[c + i] = entries(all.toByteArray())
                }
                i++
            }
            c += n
            progress(c - 2, count)
        }
        val parent = HashMap<Long, Pair<Long, String>>()
        for ((at, list) in folders) for (e in list) if (e.dir && e.start in folders && e.start != at) parent[e.start] = at to e.name
        fun path(start: Long): String {
            val names = ArrayList<String>()
            var x = start
            val seen = HashSet<Long>()
            while (seen.add(x)) {
                val p = parent[x]
                if (p == null) { names.add(0, "Folder_$x"); break }
                names.add(0, p.second); x = p.first
            }
            return names.joinToString("/")
        }
        val out = ArrayList<Deleted>()
        val used = HashSet<Long>()
        for ((folder, list) in folders) {
            val where = path(folder)
            for (e in list) {
                if (e.dir || e.size <= 0 || !valid(e.start)) continue
                val need = (e.size + cluster - 1) / cluster
                // The chain is gone with the table: the file is taken to lie in one piece.
                if (need > count + 2 - e.start || !used.add(e.start) || out.size >= LIMIT) continue
                out += Deleted("$where/${e.name}", e.size, listOf(at(e.start) to need * cluster), null, false)
            }
        }
        return out
    }
}

// ---------- ext3 and ext4 ----------

/**
 * Deleting on ext4 wipes a file's block list, but the journal usually still holds the file's record from
 * before. Names come from folder blocks, which keep deleted entries in their unused space.
 */
class ExtScan(private val d: PDisk, private val base: Long, private val cancel: () -> Boolean) {
    private val sb = d.read(base + 1024, 1024)
    private val bs = 1024L shl Bin.le(sb, 24, 4).toInt().coerceIn(0, 6)
    private val inodesPerGroup = Bin.le(sb, 40, 4)
    private val blocksPerGroup = Bin.le(sb, 32, 4)
    private val inodeSize = if (Bin.le(sb, 76, 4) == 0L) 128 else Bin.le(sb, 88, 2).toInt()
    private val wide = Bin.le(sb, 96, 4) and 0x80L != 0L
    private val totalBlocks = Bin.le(sb, 4, 4) or (if (wide) Bin.le(sb, 0x150, 4) shl 32 else 0L)
    private val firstData = Bin.le(sb, 20, 4)
    private val tables: LongArray
    private val bitmaps: LongArray

    init {
        if (Bin.le(sb, 56, 2) != 0xEF53L || inodesPerGroup < 1 || blocksPerGroup < 1 || inodeSize < 128 || totalBlocks < 1)
            throw IOException("The ext superblock is not usable")
        val groups = ((totalBlocks - firstData + blocksPerGroup - 1) / blocksPerGroup).toInt()
        val each = if (wide) Bin.le(sb, 254, 2).toInt().coerceAtLeast(32) else 32
        if (groups !in 1..(1 shl 20)) throw IOException("The ext superblock is not usable")
        val gd = d.read(base + (firstData + 1) * bs, (groups * each + 511) / 512 * 512)
        fun field(g: Int, lo: Int, hi: Int) = Bin.le(gd, g * each + lo, 4) or (if (each >= 64) Bin.le(gd, g * each + hi, 4) shl 32 else 0L)
        tables = LongArray(groups) { field(it, 8, 40) }
        bitmaps = LongArray(groups) { field(it, 0, 32) }
    }

    private fun block(n: Long): ByteArray = if (n <= 0 || n >= totalBlocks) ByteArray(bs.toInt()) else d.read(base + n * bs, bs.toInt())

    private fun liveInode(ino: Long): ByteArray? {
        val g = ((ino - 1) / inodesPerGroup).toInt()
        if (ino < 1 || g >= tables.size) return null
        val off = ((ino - 1) % inodesPerGroup) * inodeSize
        val b = block(tables[g] + off / bs)
        val o = (off % bs).toInt()
        return b.copyOfRange(o, minOf(b.size, o + inodeSize))
    }

    /** The file's blocks in order as (first block or -1 for a hole, count). Null if the list is incomplete. */
    private fun layout(node: ByteArray, size: Long): List<Pair<Long, Long>>? {
        val need = (size + bs - 1) / bs
        val out = ArrayList<Pair<Long, Long>>()
        var next = 0L
        fun add(logical: Long, first: Long, n: Long) {
            if (logical > next) { out += -1L to logical - next; next = logical }
            out += first to n; next += n
        }
        if (Bin.le(node, 32, 4) and 0x80000L != 0L) {
            fun tree(b: ByteArray, at: Int, depth: Int): Boolean {
                if (Bin.le(b, at, 2) != 0xF30AL) return false
                val entries = Bin.le(b, at + 2, 2).toInt()
                val level = Bin.le(b, at + 6, 2).toInt()
                if (depth > 5 || entries > (b.size - at - 12) / 12) return false
                for (i in 0 until entries) {
                    val e = at + 12 + 12 * i
                    val logical = Bin.le(b, e, 4)
                    if (level > 0) {
                        if (!tree(block(Bin.le(b, e + 4, 4) or (Bin.le(b, e + 8, 2) shl 32)), 0, depth + 1)) return false
                    } else {
                        var n = Bin.le(b, e + 4, 2)
                        val unwritten = n > 32768
                        if (unwritten) n -= 32768
                        val first = Bin.le(b, e + 8, 4) or (Bin.le(b, e + 6, 2) shl 32)
                        if (n < 1 || first + n > totalBlocks || logical < next) return false
                        add(logical, if (unwritten) -1L else first, n)
                    }
                }
                return true
            }
            if (!tree(node, 40, 0)) return null
        } else {
            var logical = 0L
            val per = bs / 4
            fun indirect(n: Long, level: Int): Boolean {
                if (logical >= need) return true
                if (level == 0) { if (n != 0L) add(logical, n, 1); logical++; return n < totalBlocks }
                if (n == 0L) return false
                val b = block(n)
                if (Bin.zero(b)) return false
                for (i in 0 until per.toInt()) { if (logical >= need) break; if (!indirect(Bin.le(b, i * 4, 4), level - 1)) return false }
                return true
            }
            for (i in 0 until 12) if (!indirect(Bin.le(node, 40 + 4 * i, 4), 0)) return null
            for (level in 1..3) if (!indirect(Bin.le(node, 40 + 4 * (11 + level), 4), level)) return null
        }
        if (next < need) out += -1L to need - next
        return out.takeIf { list -> list.any { it.first >= 0 } }
    }

    private fun size(node: ByteArray) = Bin.le(node, 4, 4) or (if (Bin.le(node, 0, 2) and 0xF000L == 0x8000L) Bin.le(node, 108, 4) shl 32 else 0L)

    /** Copies that the journal holds of inode table blocks: inode number to its newest record with a block list. */
    private fun journalInodes(progress: (Long, Long) -> Unit): Map<Long, ByteArray> {
        val inum = Bin.le(sb, 224, 4).takeIf { it > 0 } ?: 8L
        if (Bin.le(sb, 92, 4) and 4L == 0L) throw IOException("This ext volume has no journal, so deleted files can't be listed. Use a deep scan.")
        val journal = liveInode(inum) ?: throw IOException("The journal can't be read")
        val places = layout(journal, size(journal)) ?: throw IOException("The journal can't be read")
        val map = ArrayList<Long>()
        for ((first, n) in places) for (i in 0 until n) if (map.size < (1 shl 21)) map += if (first < 0) -1L else first + i
        val jsb = block(map.firstOrNull() ?: 0L)
        if (Bin.be(jsb, 0, 4) != 0xC03B3998L) throw IOException("The journal can't be read")
        val features = Bin.be(jsb, 0x28, 4)
        val v3 = features and 0x10L != 0L
        val tag = if (v3) 16 else 12 + (if (features and 0x8L != 0L) 2 else 0) - (if (features and 0x2L != 0L) 0 else 4)
        // Which block of the inode tables is this, and what is the first inode in it?
        val perTable = (inodesPerGroup * inodeSize + bs - 1) / bs
        val starts = tables.indices.sortedBy { tables[it] }
        fun firstInode(target: Long): Long? {
            var lo = 0; var hi = starts.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) / 2
                val t = tables[starts[mid]]
                if (target < t) hi = mid - 1 else if (target >= t + perTable) lo = mid + 1
                else return starts[mid] * inodesPerGroup + (target - t) * (bs / inodeSize) + 1
            }
            return null
        }
        val best = HashMap<Long, Pair<Long, ByteArray>>()
        var i = 1
        while (i < map.size && !cancel()) {
            if (i % 512 == 0) progress(i.toLong(), map.size.toLong())
            val head = block(map[i])
            i++
            if (Bin.be(head, 0, 4) != 0xC03B3998L || Bin.be(head, 4, 4) != 1L) continue
            val sequence = Bin.be(head, 8, 4)
            var o = 12
            var at = i
            while (o + tag <= head.size) {
                var target = Bin.be(head, o, 4)
                val flags = if (v3) Bin.be(head, o + 4, 4) else Bin.be(head, o + 6, 2)
                if (features and 0x2L != 0L) target = target or (Bin.be(head, o + 8, 4) shl 32)
                o += tag
                if (flags and 2L == 0L) o += 16
                if (at >= map.size) break
                val first = firstInode(target)
                if (first != null) {
                    val copy = block(map[at])
                    var k = 0
                    while (k * inodeSize + inodeSize <= copy.size) {
                        val node = copy.copyOfRange(k * inodeSize, (k + 1) * inodeSize)
                        val mode = Bin.le(node, 0, 2) and 0xF000L
                        val ino = first + k
                        if ((mode == 0x8000L || mode == 0x4000L) && Bin.le(node, 26, 2) > 0 && size(node) > 0 && Bin.le(node, 20, 4) == 0L &&
                            (best[ino]?.first ?: -1L) <= sequence) best[ino] = sequence to node
                        k++
                    }
                }
                at++
                if (flags and 8L != 0L) break
            }
        }
        return best.mapValues { it.value.second }
    }

    fun scan(progress: (Long, Long) -> Unit): List<Deleted> {
        val old = journalInodes(progress)
        // Names: every folder reachable from the top, plus deleted ones from the journal.
        val names = HashMap<Long, Pair<Long, String>>()
        val seen = HashSet<Long>()
        val queue = ArrayDeque<Long>()
        queue.add(2L)
        old.forEach { (ino, node) -> if (Bin.le(node, 0, 2) and 0xF000L == 0x4000L) queue.add(ino) }
        while (queue.isNotEmpty() && !cancel() && seen.size < LIMIT) {
            val dir = queue.removeFirst()
            if (!seen.add(dir)) continue
            val live = liveInode(dir)
            val node = if (live != null && Bin.le(live, 26, 2) > 0 && Bin.le(live, 0, 2) and 0xF000L == 0x4000L) live else old[dir] ?: continue
            val places = layout(node, size(node).coerceAtMost(16L shl 20)) ?: continue
            for ((first, n) in places) for (i in 0 until n) {
                if (first < 0) continue
                val b = block(first + i)
                // Records start on 4-byte steps; looking at every step also finds the deleted ones.
                var o = 0
                while (o + 12 <= b.size) {
                    val ino = Bin.le(b, o, 4)
                    val rec = Bin.le(b, o + 4, 2).toInt()
                    val len = Bin.u8(b, o + 6)
                    val type = Bin.u8(b, o + 7)
                    if (ino in 1..inodesPerGroup * tables.size && len > 0 && rec >= 8 + len && rec % 4 == 0 && o + 8 + len <= b.size && type in 1..7) {
                        val name = String(b, o + 8, len, Charsets.UTF_8)
                        if (name != "." && name != ".." && name.none { it == '/' || it == '\u0000' }) {
                            if (ino !in names) names[ino] = dir to name
                            if (type == 2) queue.add(ino)
                        }
                    }
                    o += 4
                }
            }
        }
        fun path(ino: Long): String {
            val parts = ArrayList<String>()
            var x = ino
            var guard = 0
            while (x != 2L && guard++ < 64) {
                val p = names[x]
                if (p == null) { parts.add(0, if (x == ino) "inode_$ino" else "Folder_$x"); break }
                parts.add(0, p.second); x = p.first
            }
            return parts.joinToString("/")
        }
        val bitmapCache = HashMap<Int, ByteArray>()
        fun inUse(b: Long): Boolean {
            val g = ((b - firstData) / blocksPerGroup).toInt()
            if (g !in bitmaps.indices) return false
            val map = bitmapCache.getOrPut(g) { block(bitmaps[g]) }
            val bit = ((b - firstData) % blocksPerGroup).toInt()
            return Bin.u8(map, bit / 8) and (1 shl (bit % 8)) != 0
        }
        val out = ArrayList<Deleted>()
        for ((ino, node) in old) {
            if (cancel() || out.size >= LIMIT) break
            if (Bin.le(node, 0, 2) and 0xF000L != 0x8000L) continue
            val now = liveInode(ino) ?: continue
            if (Bin.le(now, 26, 2) > 0 && Bin.le(now, 20, 4) == 0L) continue // still there
            val bytes = size(node)
            val places = layout(node, bytes) ?: continue
            val taken = places.any { (first, _) -> first >= 0 && inUse(first) }
            out += Deleted(path(ino), bytes, runsOf(base, bs, places), null, taken)
        }
        return out.sortedBy { it.path }
    }
}

// ---------- Mac OS Extended (HFS+) ----------

/**
 * A deleted file's record often stays behind in unused space of the catalog, and in the journal. Both are
 * searched for records of files that the volume no longer lists.
 */
class HfsScan(private val d: PDisk, private val base: Long, private val cancel: () -> Boolean) {
    private val vh = d.read(base + 1024, 512)
    private val bs = Bin.be(vh, 40, 4)
    private val total = Bin.be(vh, 44, 4)

    init {
        if (!(Bin.has(vh, 0, "H+") || Bin.has(vh, 0, "HX")) || bs < 512 || bs > (1 shl 20) || bs % 512 != 0L || total < 1)
            throw IOException("The HFS+ volume header is not usable")
    }

    private fun extents(b: ByteArray, at: Int): List<Pair<Long, Long>> =
        (0 until 8).map { Bin.be(b, at + 16 + 8 * it, 4) to Bin.be(b, at + 20 + 8 * it, 4) }
            .takeWhile { it.second > 0 }.filter { it.first + it.second <= total }

    private class Rec(val parent: Long, val name: String, val size: Long, val extents: List<Pair<Long, Long>>)

    fun scan(progress: (Long, Long) -> Unit): List<Deleted> {
        val catalog = extents(vh, 272).map { (s, n) -> base + s * bs to n * bs }
        if (catalog.isEmpty()) throw IOException("The HFS+ catalog can't be found")
        val areas = ArrayList(catalog)
        if (Bin.be(vh, 4, 4) and 0x2000L != 0L) { // journaled
            val info = d.read(base + Bin.be(vh, 12, 4) * bs, 512)
            val off = Bin.be(info, 36, 8); val len = Bin.be(info, 44, 8)
            if (off > 0 && len > 0 && len <= (1L shl 30) && off + len <= total * bs) areas += base + off to len
        }

        // What the volume lists now: every record in the chain of leaf nodes.
        val head = d.read(catalog[0].first, 512)
        val nodeSize = Bin.be(head, 32, 2).toInt()
        if (nodeSize < 512 || nodeSize > 32768) throw IOException("The HFS+ catalog is not usable")
        fun nodeAt(n: Long): ByteArray? {
            var off = n * nodeSize
            for ((start, len) in catalog) { if (off + nodeSize <= len) return d.read(start + off, nodeSize); off -= len }
            return null
        }
        val live = HashSet<Long>()
        val folders = HashMap<Long, Pair<Long, String>>()
        var n = Bin.be(head, 24, 4)
        val visited = HashSet<Long>()
        while (n != 0L && visited.add(n) && !cancel()) {
            val node = nodeAt(n) ?: break
            val count = Bin.be(node, 10, 2).toInt()
            for (i in 0 until minOf(count, nodeSize / 8)) {
                val r = Bin.be(node, nodeSize - 2 * (i + 1), 2).toInt()
                val data = r + 2 + Bin.be(node, r, 2).toInt()
                if (Bin.be(node, data, 2) == 2L) live += Bin.be(node, data + 8, 4)
                if (Bin.be(node, data, 2) == 1L) folders[Bin.be(node, data + 8, 4)] = Bin.be(node, r + 2, 4) to name(node, r + 6)
            }
            n = Bin.be(node, 0, 4)
        }

        val found = LinkedHashMap<Long, Rec>()
        val all = areas.sumOf { it.second }
        var done = 0L
        for ((start, len) in areas) {
            var at = 0L
            while (at < len && !cancel()) {
                // Pieces overlap so that a record on a boundary is still seen whole.
                val want = minOf(len - at, (1L shl 20) + 1024).toInt()
                val b = d.read(start + at, want)
                var o = 0
                while (o + 10 < minOf(b.size, 1 shl 20)) {
                    val kl = Bin.be(b, o, 2).toInt()
                    if (kl in 8..516 && kl == 6 + 2 * Bin.be(b, o + 6, 2).toInt()) {
                        val data = o + 2 + kl
                        val type = Bin.be(b, data, 2)
                        val parent = Bin.be(b, o + 2, 4)
                        if (type == 2L && parent >= 2 && data + 248 <= b.size) {
                            val id = Bin.be(b, data + 8, 4)
                            val size = Bin.be(b, data + 88, 8)
                            val list = extents(b, data + 88)
                            val blocks = list.sumOf { it.second }
                            if (id >= 16 && id !in live && size > 0 && size <= total * bs && blocks * bs >= size && blocks == Bin.be(b, data + 100, 4))
                                found[id] = Rec(parent, name(b, o + 6), size, list)
                        } else if (type == 1L && parent >= 1 && data + 88 <= b.size) {
                            folders.putIfAbsent(Bin.be(b, data + 8, 4), parent to name(b, o + 6))
                        }
                    }
                    o += 2
                }
                at += 1L shl 20
                done += minOf(1L shl 20, len)
                progress(minOf(done, all), all)
            }
        }

        val mapRuns = extents(vh, 112)
        val cache = HashMap<Long, ByteArray>()
        fun inUse(block: Long): Boolean {
            var byte = block / 8
            for ((s, c) in mapRuns) {
                if (byte < c * bs) {
                    val sector = (s * bs + byte) / 512
                    val page = cache.getOrPut(sector) { d.read(base + sector * 512, 512) }
                    return Bin.u8(page, ((s * bs + byte) % 512).toInt()) and (0x80 shr (block % 8).toInt()) != 0
                }
                byte -= c * bs
            }
            return false
        }
        fun path(rec: Rec): String {
            val parts = ArrayList<String>()
            parts.add(rec.name)
            var x = rec.parent
            var guard = 0
            while (x > 2 && guard++ < 64) {
                val p = folders[x]
                if (p == null) { parts.add(0, "Folder_$x"); break }
                parts.add(0, p.second); x = p.first
            }
            return parts.joinToString("/")
        }
        return found.values.take(LIMIT).map { r ->
            Deleted(path(r), r.size, runsOf(base, bs, r.extents), null, r.extents.any { inUse(it.first) })
        }.sortedBy { it.path }
    }

    private fun name(b: ByteArray, at: Int): String {
        val n = Bin.be(b, at, 2).toInt()
        if (at + 2 + 2 * n > b.size) return ""
        return java.text.Normalizer.normalize(String(b, at + 2, 2 * n, Charsets.UTF_16BE), java.text.Normalizer.Form.NFC).replace('/', ':')
    }
}
