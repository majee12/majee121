package com.example.imgmounter

import java.io.File
import java.io.IOException
import java.io.OutputStream

/** A deleted file found in a file system's own records. [extents] are (byte offset on disk, length). */
class Deleted(val path: String, val size: Long, val extents: List<Pair<Long, Long>>, val inline: ByteArray?, val overwritten: Boolean)

object Recover {
    // ---------- Shared ----------

    private fun safe(path: String): String = path.split('/').map { p ->
        p.replace(Regex("[\\\\:*?\"<>|\\p{Cntrl}]"), "_").take(120).let { if (it.isBlank() || it == "." || it == "..") "_" else it }
    }.joinToString("/")

    private fun unique(f: File): File {
        if (!f.exists()) return f
        var i = 2
        while (true) {
            val g = File(f.parentFile, f.nameWithoutExtension + " ($i)" + if (f.extension.isEmpty()) "" else "." + f.extension)
            if (!g.exists()) return g
            i++
        }
    }

    private fun copy(d: PDisk, off: Long, len: Long, out: OutputStream, cancel: () -> Boolean) {
        var done = 0L
        while (done < len) {
            if (cancel()) throw IOException("Cancelled")
            val want = minOf(len - done, 4L shl 20).toInt()
            val at = off + done
            // Reads are done on whole sectors.
            val head = (at % 512).toInt()
            val b = d.read(at - head, (head + want + 511) / 512 * 512)
            val got = minOf(want, b.size - head)
            if (got <= 0) throw IOException("The file runs past the end of the disk")
            out.write(b, head, got)
            done += got
        }
    }

    /** Copies deleted files into [dest]. Returns how many were written and how many failed. */
    fun restore(d: PDisk, files: List<Deleted>, dest: File, cancel: () -> Boolean, progress: (Long, Long) -> Unit): Pair<Int, Int> {
        val total = files.sumOf { it.size }
        var done = 0L
        var ok = 0
        var failed = 0
        for (f in files) {
            if (cancel()) break
            val target = unique(File(dest, safe(f.path)))
            try {
                target.parentFile?.mkdirs()
                target.outputStream().use { o ->
                    if (f.inline != null) o.write(f.inline)
                    else {
                        var left = f.size
                        for ((off, len) in f.extents) {
                            if (left <= 0) break
                            val n = minOf(left, len)
                            if (off < 0) { // a sparse run
                                var z = n; val zero = ByteArray(65536)
                                while (z > 0) { val k = minOf(z, 65536L).toInt(); o.write(zero, 0, k); z -= k }
                            } else copy(d, off, n, o, cancel)
                            left -= n
                        }
                    }
                }
                ok++
            } catch (e: Exception) { target.delete(); if (!cancel()) failed++ }
            done += f.size
            progress(done, total)
        }
        return ok to failed
    }

    // ---------- Undelete ----------

    /** Deleted files on the volume at [start] (in sectors). FAT16/32, exFAT and NTFS keep enough to find them. */
    fun deleted(d: PDisk, start: Long, cancel: () -> Boolean, progress: (Long, Long) -> Unit): List<Deleted> {
        val base = start * 512
        val boot = d.read(base, 4096)
        return when (Parts.probe(boot)?.fs) {
            "fat32", "fat16" -> Fat(d, base, boot, cancel).scan()
            "exfat" -> ExFatScan(d, base, boot, cancel).scan()
            "ntfs" -> NtfsScan(d, base, boot, cancel).scan(progress)
            "ext2", "ext3", "ext4" -> ExtScan(d, base, cancel).scan(progress)
            "hfsplus" -> HfsScan(d, base, cancel).scan(progress)
            else -> throw IOException("Undelete works on FAT, exFAT, NTFS, ext3, ext4 and HFS+. For other file systems use a deep scan.")
        }
    }

    /**
     * Files a format left behind in [count] sectors at [start]: NTFS file records anywhere on the volume, and on a
     * FAT or exFAT volume the folders still lying in its clusters. Names come back; the present files are listed too
     * on NTFS.
     */
    fun lost(d: PDisk, start: Long, count: Long, cancel: () -> Boolean, progress: (Long, Long) -> Unit): List<Deleted> {
        val base = start * 512
        val boot = d.read(base, 4096)
        val out = ArrayList<Deleted>()
        val fs = Parts.probe(boot)?.fs
        if (fs == "fat32" || fs == "fat16" || fs == "exfat") out += LostFolders(d, base, boot, cancel).scan(progress)
        if (!cancel()) out += NtfsScan(d, base, boot, cancel, minOf(count * 512, d.size - base)).scan(progress)
        return out
    }

    private const val MAX_FILES = 200_000

    /** Cluster arithmetic and the allocation table shared by FAT and exFAT. */
    private class Clusters(val d: PDisk, val heap: Long, val size: Int, val count: Long, val fat: ByteArray, val wide: Boolean) {
        fun valid(c: Long) = c >= 2 && c < count + 2
        fun at(c: Long) = heap + (c - 2) * size
        fun next(c: Long): Long = if (wide) Bin.le(fat, (c * 4).toInt(), 4) and 0x0FFFFFFF else Bin.le(fat, (c * 2).toInt(), 2)
        fun chain(c: Long, max: Int = 4096): List<Long> {
            val out = ArrayList<Long>()
            val seen = HashSet<Long>()
            var x = c
            while (valid(x) && out.size < max && seen.add(x)) { out += x; x = next(x) }
            return out
        }
        /** A deleted directory has lost its chain, so only the cluster it started in is certain. */
        fun dir(c: Long, contiguous: Int): ByteArray {
            val list = if (contiguous > 0) (c until c + contiguous).filter(::valid) else chain(c).ifEmpty { listOf(c).filter(::valid) }
            val out = java.io.ByteArrayOutputStream()
            for (x in list) out.write(d.read(at(x), size))
            return out.toByteArray()
        }
        fun merged(list: List<Long>): List<Pair<Long, Long>> {
            val out = ArrayList<Pair<Long, Long>>()
            for (c in list) {
                val off = at(c)
                val last = out.lastOrNull()
                if (last != null && last.first + last.second == off) out[out.lastIndex] = last.first to last.second + size
                else out += off to size.toLong()
            }
            return out
        }
    }

    private class Fat(val d: PDisk, val base: Long, b: ByteArray, val cancel: () -> Boolean) {
        val bps = Bin.le(b, 11, 2).toInt()
        val spc = Bin.u8(b, 13)
        val reserved = Bin.le(b, 14, 2)
        val fats = Bin.u8(b, 16)
        val rootEntries = Bin.le(b, 17, 2).toInt()
        val fatSize = Bin.le(b, 22, 2).let { if (it != 0L) it else Bin.le(b, 36, 4) }
        val total = Bin.le(b, 19, 2).let { if (it != 0L) it else Bin.le(b, 32, 4) }
        val wide = Bin.le(b, 22, 2) == 0L
        val rootCluster = Bin.le(b, 44, 4)
        val rootSectors = (rootEntries * 32 + bps - 1) / bps
        val dataStart = reserved + fats * fatSize + rootSectors
        val count = (total - dataStart) / spc
        val c: Clusters
        val out = ArrayList<Deleted>()
        val seen = HashSet<Long>()

        init {
            val bytes = fatSize * bps
            if (bytes !in 1..(256L shl 20) || count < 1) throw IOException("The FAT boot sector is not usable")
            c = Clusters(d, base + dataStart * bps, spc * bps, count, d.read(base + reserved * bps, bytes.toInt()), wide)
        }

        fun scan(): List<Deleted> {
            if (wide) walk(c.dir(rootCluster, 0), "", false, 0)
            else walk(d.read(base + (reserved + fats * fatSize) * bps, rootSectors * bps), "", false, 0)
            return out
        }

        private fun walk(dir: ByteArray, path: String, gone: Boolean, depth: Int) {
            if (depth > 32 || cancel()) return
            val long = ArrayList<String>()
            var o = 0
            while (o + 32 <= dir.size && out.size < MAX_FILES) {
                val first = Bin.u8(dir, o)
                if (first == 0) break
                val attr = Bin.u8(dir, o + 11)
                if (attr == 0x0F) {
                    val s = StringBuilder()
                    for (i in intArrayOf(1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30)) {
                        val ch = Bin.le(dir, o + i, 2).toInt()
                        if (ch == 0 || ch == 0xFFFF) break
                        s.append(ch.toChar())
                    }
                    long.add(0, s.toString())
                    o += 32; continue
                }
                val erased = first == 0xE5
                var name = long.joinToString("")
                long.clear()
                if (name.isEmpty()) {
                    val stem = Bin.text(dir, o, 8).let { if (erased && it.isNotEmpty()) "_" + it.drop(1) else it }
                    val ext = Bin.text(dir, o + 8, 3)
                    name = if (ext.isEmpty()) stem else "$stem.$ext"
                }
                val start = (if (wide) Bin.le(dir, o + 20, 2) shl 16 else 0L) or Bin.le(dir, o + 26, 2)
                val size = Bin.le(dir, o + 28, 4)
                o += 32
                if (name == "." || name == ".." || name == "_" || attr and 0x08 != 0) continue
                if (attr and 0x10 != 0) {
                    if (c.valid(start) && seen.add(start)) walk(c.dir(start, 0), "$path$name/", gone || erased, depth + 1)
                } else if ((erased || gone) && size > 0 && c.valid(start)) {
                    // The chain is cleared on delete: assume the file continued in the next free clusters.
                    val need = ((size + c.size - 1) / c.size).toInt()
                    if (need > c.count) continue
                    val list = ArrayList<Long>()
                    list += start
                    var x = start + 1
                    while (list.size < need && c.valid(x)) { if (c.next(x) == 0L) list += x; x++ }
                    if (list.size == need) out += Deleted("$path$name", size, c.merged(list), null, c.next(start) != 0L)
                }
            }
        }
    }

    private class ExFatScan(val d: PDisk, val base: Long, b: ByteArray, val cancel: () -> Boolean) {
        val bps = 1 shl Bin.u8(b, 108).coerceIn(9, 12)
        val spc = 1 shl Bin.u8(b, 109).coerceIn(0, 16)
        val root = Bin.le(b, 96, 4)
        val c: Clusters
        val bitmap: ByteArray
        val out = ArrayList<Deleted>()
        val seen = HashSet<Long>()

        init {
            val fatBytes = Bin.le(b, 84, 4) * bps
            val count = Bin.le(b, 92, 4)
            if (fatBytes !in 1..(256L shl 20) || count < 1 || bps.toLong() * spc > (32L shl 20)) throw IOException("The exFAT boot sector is not usable")
            c = Clusters(d, base + Bin.le(b, 88, 4) * bps, bps * spc, count, d.read(base + Bin.le(b, 80, 4) * bps, fatBytes.toInt()), true)
            // The allocation bitmap says which clusters are in use now.
            val r = c.dir(root, 0)
            var map = ByteArray(0)
            var o = 0
            while (o + 32 <= r.size) {
                if (Bin.u8(r, o) == 0x81) {
                    val first = Bin.le(r, o + 20, 4); val len = Bin.le(r, o + 24, 8)
                    if (c.valid(first) && len in 1..(64L shl 20)) map = c.dir(first, ((len + c.size - 1) / c.size).toInt())
                    break
                }
                o += 32
            }
            bitmap = map
        }

        private fun used(x: Long) = Bin.u8(bitmap, ((x - 2) / 8).toInt()) and (1 shl ((x - 2) % 8).toInt()) != 0

        fun scan(): List<Deleted> { walk(c.dir(root, 0), "", false, 0); return out }

        private fun walk(dir: ByteArray, path: String, gone: Boolean, depth: Int) {
            if (depth > 32 || cancel()) return
            var o = 0
            while (o + 32 <= dir.size && out.size < MAX_FILES) {
                val t = Bin.u8(dir, o)
                if (t == 0) break
                if (t != 0x85 && t != 0x05) { o += 32; continue }
                val erased = t == 0x05
                val more = Bin.u8(dir, o + 1)
                val attr = Bin.le(dir, o + 4, 2).toInt()
                val s = o + 32
                if (more < 2 || s + 32 > dir.size || Bin.u8(dir, s) and 0x7F != 0x40) { o += 32; continue }
                val flags = Bin.u8(dir, s + 1)
                val nameLen = Bin.u8(dir, s + 3)
                val start = Bin.le(dir, s + 20, 4)
                val size = Bin.le(dir, s + 24, 8)
                val name = StringBuilder()
                for (i in 2..more) {
                    val e = o + 32 * i
                    if (e + 32 > dir.size || Bin.u8(dir, e) and 0x7F != 0x41) break
                    for (k in 0 until 15) if (name.length < nameLen) name.append(Bin.le(dir, e + 2 + 2 * k, 2).toInt().toChar())
                }
                o += 32 * (more + 1)
                if (name.isEmpty() || !c.valid(start) || size < 0) continue
                val contiguous = flags and 2 != 0
                val need = (size + c.size - 1) / c.size
                if (need > c.count) continue
                if (attr and 0x10 != 0) {
                    if (seen.add(start)) walk(c.dir(start, if (contiguous) need.toInt().coerceAtMost(4096) else 0), "$path$name/", gone || erased, depth + 1)
                } else if ((erased || gone) && size > 0) {
                    val list: List<Long> = if (contiguous) (start until start + need).filter(c::valid) else {
                        val chain = c.chain(start, need.toInt())
                        if (chain.size.toLong() == need) chain else {
                            val l = ArrayList<Long>(); var x = start
                            while (l.size < need && c.valid(x)) { if (x == start || !used(x)) l += x; x++ }
                            l
                        }
                    }
                    if (list.size.toLong() == need) out += Deleted("$path$name", size, c.merged(list), null, used(start))
                }
            }
        }
    }

    /** With [sweep] above 0, every record in that many bytes is read, not just the present file table. */
    private class NtfsScan(val d: PDisk, val base: Long, b: ByteArray, val cancel: () -> Boolean, val sweep: Long = 0) {
        // Without an NTFS boot sector (formatted as something else since) the usual sizes are assumed.
        val ntfs = Bin.has(b, 3, "NTFS")
        val bps = if (ntfs) Bin.le(b, 11, 2).toInt() else 512
        val spc = if (ntfs) Bin.u8(b, 13).let { if (it > 128) 1 shl (256 - it) else it } else 8
        val cluster = (bps * spc).toLong()
        val mftStart = base + Bin.le(b, 48, 8) * cluster
        val rec = if (ntfs) Bin.u8(b, 64).let { if (it > 127) 1 shl (256 - it) else (it * cluster).toInt() } else 1024

        private class Rec(val name: String, val parent: Long, val dir: Boolean, val live: Boolean)

        private fun fix(r: ByteArray): Boolean {
            if (!Bin.has(r, 0, "FILE")) return false
            val at = Bin.le(r, 4, 2).toInt(); val n = Bin.le(r, 6, 2).toInt()
            for (i in 1 until n) {
                val end = i * 512 - 2
                if (end + 2 > r.size || at + 2 * i + 2 > r.size) return false
                r[end] = r[at + 2 * i]; r[end + 1] = r[at + 2 * i + 1]
            }
            return true
        }

        private fun attrs(r: ByteArray, f: (type: Int, at: Int, len: Int) -> Unit) {
            var o = Bin.le(r, 20, 2).toInt()
            while (o + 24 <= r.size) {
                val t = Bin.le(r, o, 4)
                val len = Bin.le(r, o + 4, 4).toInt()
                if (t == 0xFFFFFFFFL || len < 24 || o + len > r.size) break
                f(t.toInt(), o, len)
                o += len
            }
        }

        /** The run list: (byte offset on disk or -1 for sparse, length in bytes). */
        private fun runs(r: ByteArray, at: Int, len: Int): List<Pair<Long, Long>> {
            val out = ArrayList<Pair<Long, Long>>()
            var o = at + Bin.le(r, at + 32, 2).toInt()
            var lcn = 0L
            while (o < at + len) {
                val h = Bin.u8(r, o++)
                if (h == 0) break
                val ln = h and 15; val on = h shr 4
                if (ln == 0 || ln > 8 || on > 8) break
                val count = Bin.le(r, o, ln); o += ln
                if (on == 0) out += -1L to count * cluster
                else {
                    var delta = Bin.le(r, o, on)
                    if (on < 8 && delta and (1L shl (8 * on - 1)) != 0L) delta -= 1L shl (8 * on)
                    o += on
                    lcn += delta
                    if (lcn < 0 || count <= 0) break
                    out += base + lcn * cluster to count * cluster
                }
            }
            return out
        }

        fun scan(progress: (Long, Long) -> Unit): List<Deleted> {
            if (rec !in 512..4096 || cluster <= 0 || bps < 512) throw IOException("The NTFS boot sector is not usable")
            var mft = emptyList<Pair<Long, Long>>()
            var size = 0L
            if (sweep > 0) { mft = listOf(base to sweep / rec * rec); size = sweep / rec * rec }
            else {
                val zero = d.read(mftStart, rec)
                if (!fix(zero)) throw IOException("The NTFS file table can't be read")
                attrs(zero) { t, o, len -> if (t == 0x80 && Bin.u8(zero, o + 8) != 0) { mft = runs(zero, o, len); size = Bin.le(zero, o + 48, 8) } }
            }
            if (mft.isEmpty()) throw IOException("The NTFS file table can't be read")

            val names = HashMap<Long, Rec>()
            class Hit(val id: Long, val size: Long, val extents: List<Pair<Long, Long>>, val inline: ByteArray?)
            val hits = ArrayList<Hit>()
            var id = 0L
            var done = 0L
            for ((off, len) in mft) {
                var at = 0L
                while (at < len && done < size) {
                    if (cancel()) return emptyList()
                    val n = minOf(len - at, 1L shl 20).toInt()
                    val block = if (off < 0) ByteArray(n) else d.read(off + at, n)
                    var o = 0
                    while (o + rec <= block.size) {
                        val r = block.copyOfRange(o, o + rec)
                        if (fix(r) && Bin.le(r, 32, 8) == 0L) {
                            if (sweep > 0) id = Bin.le(r, 44, 4) // the record states its own number
                            val flags = Bin.le(r, 22, 2).toInt()
                            val live = flags and 1 != 0
                            var name = ""; var parent = 5L; var space = 9
                            var data: List<Pair<Long, Long>>? = null
                            var inline: ByteArray? = null
                            var bytes = 0L
                            attrs(r) { t, a, al ->
                                val resident = Bin.u8(r, a + 8) == 0
                                if (t == 0x30 && resident) {
                                    val v = a + Bin.le(r, a + 20, 2).toInt()
                                    val nl = Bin.u8(r, v + 64); val ns = Bin.u8(r, v + 65)
                                    // Prefer the long name over the DOS 8.3 one.
                                    if (v + 66 + nl * 2 <= r.size && (space == 9 || space == 2)) {
                                        name = String(r, v + 66, nl * 2, Charsets.UTF_16LE); parent = Bin.le(r, v, 6); space = ns
                                    }
                                }
                                // Only the unnamed stream; compressed (1) and encrypted (0x4000) data can't be copied raw.
                                if (t == 0x80 && Bin.u8(r, a + 9) == 0 && Bin.le(r, a + 12, 2) and 0x4001L == 0L) {
                                    if (resident) {
                                        val v = a + Bin.le(r, a + 20, 2).toInt(); val vl = Bin.le(r, a + 16, 4).toInt()
                                        if (vl >= 0 && v + vl <= r.size) { inline = r.copyOfRange(v, v + vl); bytes = vl.toLong() }
                                    } else if (Bin.le(r, a + 16, 8) == 0L) { data = runs(r, a, al); bytes = Bin.le(r, a + 48, 8) }
                                }
                            }
                            if (name.isNotEmpty()) {
                                val dir = flags and 2 != 0
                                if (dir) names[id] = Rec(name, parent, true, live)
                                else if ((!live || sweep > 0) && (sweep == 0L || id >= 24) && bytes > 0 && hits.size < MAX_FILES) {
                                    val ext = data
                                    if (inline != null || (ext != null && ext.sumOf { it.second } >= bytes)) {
                                        names[id] = Rec(name, parent, false, false)
                                        hits += Hit(id, bytes, ext ?: emptyList(), inline)
                                    }
                                }
                            }
                        }
                        id++; o += rec
                    }
                    at += n; done += n
                    progress(done, size)
                }
            }
            return hits.map { h ->
                val parts = ArrayList<String>()
                var x = names[h.id]
                var guard = 0
                while (x != null && guard++ < 64) { parts.add(0, x.name); x = if (x.parent == 5L) null else names[x.parent] }
                Deleted(parts.joinToString("/"), h.size, h.extents, h.inline, false)
            }
        }
    }

    // ---------- Recover by file type (carving) ----------

    val KINDS = listOf("Photos", "Video & audio", "Documents", "Archives", "Databases")

    /** A forward-moving window over the disk. */
    private class Window(val d: PDisk, val start: Long, val end: Long) {
        private var at = -1L
        private var buf = ByteArray(0)
        fun bytes(off: Long, len: Int): ByteArray {
            val n = minOf(len.toLong(), end - off).toInt()
            if (n <= 0) return ByteArray(0)
            if (at < 0 || off < at || off + n > at + buf.size) {
                at = off / 512 * 512
                val want = maxOf((off - at).toInt() + n, 4 shl 20)
                buf = d.read(at, minOf(want.toLong(), (end - at + 511) / 512 * 512).toInt())
            }
            val from = (off - at).toInt()
            return if (from >= buf.size) ByteArray(0) else buf.copyOfRange(from, minOf(from + n, buf.size))
        }
        fun u(off: Long, n: Int, be: Boolean): Long { val b = bytes(off, n); return if (b.size < n) -1 else if (be) Bin.be(b, 0, n) else Bin.le(b, 0, n) }

        /** First position of [mark] in [from, from+max), or -1. */
        fun find(from: Long, mark: ByteArray, max: Long, cancel: () -> Boolean): Long {
            var o = from
            while (o < minOf(end, from + max)) {
                if (cancel()) return -1
                val b = bytes(o, 1 shl 16)
                if (b.size < mark.size) return -1
                for (i in 0..b.size - mark.size) if (b[i] == mark[0] && mark.indices.all { b[i + it] == mark[it] }) return o + i
                o += b.size - mark.size + 1
            }
            return -1
        }
    }

    private class Found(val length: Long, val ext: String, val kind: String)

    private fun identify(w: Window, at: Long, h: ByteArray, cancel: () -> Boolean): Found? {
        if (h.size < 32) return null
        return when {
            Bin.u8(h, 0) == 0xFF && Bin.u8(h, 1) == 0xD8 && Bin.u8(h, 2) == 0xFF -> jpeg(w, at, cancel)
            Bin.u8(h, 0) == 0x89 && Bin.has(h, 1, "PNG\r\n") -> png(w, at)
            Bin.has(h, 0, "GIF87a") || Bin.has(h, 0, "GIF89a") -> gif(w, at)
            Bin.has(h, 4, "ftyp") -> media(w, at)
            Bin.has(h, 0, "RIFF") -> {
                val len = Bin.le(h, 4, 4) + 8
                when {
                    len < 44 -> null
                    Bin.has(h, 8, "WEBP") -> Found(len, "webp", "Photos")
                    Bin.has(h, 8, "WAVE") -> Found(len, "wav", "Video & audio")
                    Bin.has(h, 8, "AVI ") -> Found(len, "avi", "Video & audio")
                    else -> null
                }
            }
            Bin.has(h, 0, "%PDF-") -> pdf(w, at, cancel)
            Bin.has(h, 0, "PK\u0003\u0004") -> zip(w, at, cancel)
            Bin.has(h, 0, "7z\u00BC\u00AF\u0027\u001C") -> {
                val len = 32 + Bin.le(h, 12, 8) + Bin.le(h, 20, 8)
                if (len in 33..(1L shl 40)) Found(len, "7z", "Archives") else null
            }
            Bin.has(h, 0, "SQLite format 3\u0000") -> {
                val page = Bin.be(h, 16, 2).let { if (it == 1L) 65536L else it }
                val len = page * Bin.be(h, 28, 4)
                if (page >= 512 && len > 0) Found(len, "db", "Databases") else null
            }
            Bin.has(h, 0, "BM") && Bin.le(h, 6, 4) == 0L && Bin.le(h, 14, 4) in setOf(12L, 40L, 108L, 124L) -> {
                val len = Bin.le(h, 2, 4)
                if (len > 54 && Bin.le(h, 10, 4) < len) Found(len, "bmp", "Photos") else null
            }
            Bin.has(h, 0, "II*\u0000") -> tiff(w, at, false)
            Bin.has(h, 0, "MM\u0000*") -> tiff(w, at, true)
            Bin.be(h, 0, 4) == 0x1A45DFA3L -> matroska(w, at)
            Bin.has(h, 0, "OggS") && Bin.u8(h, 4) == 0 && Bin.u8(h, 5) and 2 != 0 -> ogg(w, at, cancel)
            Bin.has(h, 0, "ID3") && Bin.u8(h, 3) in 2..4 -> mp3(w, at, h, cancel)
            Bin.be(h, 0, 8) == 0xD0CF11E0A1B11AE1uL.toLong() -> office(w, at, h)
            Bin.has(h, 0, "{\\rtf1") -> rtf(w, at, cancel)
            Bin.has(h, 0, "FLV\u0001") && Bin.be(h, 5, 4) == 9L -> flv(w, at, cancel)
            else -> null
        }
    }

    /** TIFF and the camera formats built on it: the file ends where the furthest thing it points to ends. */
    private fun tiff(w: Window, at: Long, be: Boolean): Found? {
        val sizes = intArrayOf(0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8, 4)
        var end = 8L
        val seen = HashSet<Long>()
        var dng = false
        fun ifd(off: Long, depth: Int): Boolean {
            if (off < 8 || depth > 4 || !seen.add(off) || seen.size > 64) return off == 0L
            val n = w.u(at + off, 2, be)
            if (n !in 1..512) return false
            end = maxOf(end, off + 6 + 12 * n)
            var offsets = emptyList<Long>(); var counts = emptyList<Long>()
            for (i in 0 until n) {
                val e = at + off + 2 + 12 * i
                val tag = w.u(e, 2, be).toInt(); val type = w.u(e + 2, 2, be).toInt(); val num = w.u(e + 4, 4, be)
                if (type !in 1..13 || num < 0 || num > (1L shl 26)) continue
                val bytes = num * sizes[type]
                val where = if (bytes <= 4) e + 8 else at + w.u(e + 8, 4, be).also { end = maxOf(end, it + bytes) }
                fun values() = (0 until minOf(num, 4096L)).map { w.u(where + it * sizes[type], sizes[type], be) }
                when (tag) {
                    273, 324 -> offsets = values()
                    279, 325 -> counts = values()
                    513 -> offsets = values()
                    514 -> counts = values()
                    330, 34665 -> values().forEach { ifd(it, depth + 1) }
                    50706 -> dng = true
                }
                if ((tag == 279 || tag == 325 || tag == 514) && offsets.size == counts.size)
                    offsets.indices.forEach { end = maxOf(end, offsets[it] + counts[it]) }
            }
            end = maxOf(end, if (offsets.size == counts.size && offsets.isNotEmpty()) offsets.indices.maxOf { offsets[it] + counts[it] } else 0L)
            val next = w.u(at + off + 2 + 12 * n, 4, be)
            if (next > 0) ifd(next, depth + 1)
            return true
        }
        if (!ifd(w.u(at + 4, 4, be), 0) || end < 64) return null
        return Found(end, if (dng) "dng" else "tif", "Photos")
    }

    /** An EBML number: the count of leading zero bits gives its width. */
    private fun vint(w: Window, at: Long): Pair<Long, Int>? {
        val first = w.u(at, 1, true).toInt()
        if (first <= 0) return null
        val width = Integer.numberOfLeadingZeros(first) - 23
        val raw = w.u(at, width, true)
        return if (raw < 0) null else (raw and ((1L shl (7 * width)) - 1)) to width
    }

    private fun matroska(w: Window, at: Long): Found? {
        val (head, hw) = vint(w, at + 4) ?: return null
        if (head !in 1..4096) return null
        val body = at + 4 + hw + head
        if (w.u(body, 4, true) != 0x18538067L) return null
        val (len, lw) = vint(w, body + 4) ?: return null
        if (len == (1L shl (7 * lw)) - 1) return null // written live, so no length
        val doc = String(w.bytes(at, (body - at).toInt()), Charsets.ISO_8859_1)
        return Found(body + 4 + lw + len - at, if ("webm" in doc) "webm" else "mkv", "Video & audio")
    }

    private fun ogg(w: Window, at: Long, cancel: () -> Boolean): Found? {
        var o = at
        val open = HashSet<Long>()
        var pages = 0
        while (o - at < (1L shl 30) && !cancel()) {
            val h = w.bytes(o, 27)
            if (h.size < 27 || !Bin.has(h, 0, "OggS")) break
            val segments = Bin.u8(h, 26)
            val table = w.bytes(o + 27, segments)
            if (table.size < segments) break
            val stream = Bin.le(h, 14, 4)
            if (Bin.u8(h, 5) and 2 != 0) open += stream
            o += 27 + segments + table.sumOf { it.toInt() and 255 }
            pages++
            if (Bin.u8(h, 5) and 4 != 0) { open -= stream; if (open.isEmpty()) break }
        }
        return if (pages < 3) null else Found(o - at, "ogg", "Video & audio")
    }

    /** MP3 with an ID3 tag: the tag, then sound frames one after another. */
    private fun mp3(w: Window, at: Long, h: ByteArray, cancel: () -> Boolean): Found? {
        var o = at + 10 + ((Bin.u8(h, 6) and 127 shl 21) or (Bin.u8(h, 7) and 127 shl 14) or (Bin.u8(h, 8) and 127 shl 7) or (Bin.u8(h, 9) and 127))
        val rates1 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
        val rates2 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
        val freq = intArrayOf(44100, 48000, 32000)
        var pad = 0
        while (pad < 4096 && w.u(o, 1, true) == 0L) { o++; pad++ }
        var frames = 0
        while (o - at < (512L shl 20) && !cancel()) {
            val f = w.bytes(o, 4)
            if (f.size < 4 || Bin.u8(f, 0) != 0xFF || Bin.u8(f, 1) and 0xE0 != 0xE0) break
            val version = Bin.u8(f, 1) shr 3 and 3 // 3 = MPEG1, 2 = MPEG2, 0 = MPEG2.5
            val layer = Bin.u8(f, 1) shr 1 and 3
            val bit = Bin.u8(f, 2) shr 4
            val rate = Bin.u8(f, 2) shr 2 and 3
            if (layer != 1 || version == 1 || bit == 0 || bit == 15 || rate == 3) break
            val kbps = if (version == 3) rates1[bit] else rates2[bit]
            val hz = freq[rate] / (if (version == 3) 1 else if (version == 2) 2 else 4)
            o += (if (version == 3) 144 else 72) * kbps * 1000 / hz + (Bin.u8(f, 2) shr 1 and 1)
            frames++
        }
        if (frames < 8) return null
        if (Bin.has(w.bytes(o, 3), 0, "TAG")) o += 128
        return Found(o - at, "mp3", "Video & audio")
    }

    /** Old Word, Excel and PowerPoint files: their own table says which of their sectors are used. */
    private fun office(w: Window, at: Long, h: ByteArray): Found? {
        val shift = Bin.le(h, 30, 2).toInt()
        if (shift != 9 && shift != 12) return null
        val size = 1L shl shift
        val tables = Bin.le(w.bytes(at + 44, 4), 0, 4)
        if (tables !in 1..109) return null // larger than about 7 MB with 512-byte sectors
        var last = -1L
        for (t in 0 until tables) {
            val sector = w.u(at + 76 + 4 * t, 4, false)
            val b = w.bytes(at + (sector + 1) * size, size.toInt())
            if (b.size < size) return null
            for (i in 0 until (size / 4).toInt()) if (Bin.le(b, 4 * i, 4) != 0xFFFFFFFFL) last = maxOf(last, t * (size / 4) + i)
        }
        if (last < 0) return null
        val len = (last + 2) * size
        val dir = w.u(at + 48, 4, false)
        val names = String(w.bytes(at + (dir + 1) * size, size.toInt()), Charsets.UTF_16LE)
        val ext = when { "WordDocument" in names -> "doc"; "Workbook" in names -> "xls"; "PowerPoint" in names -> "ppt"; else -> "doc" }
        return Found(len, ext, "Documents")
    }

    private fun rtf(w: Window, at: Long, cancel: () -> Boolean): Found? {
        var o = at
        var depth = 0
        var escaped = false
        while (o - at < (32L shl 20) && !cancel()) {
            val b = w.bytes(o, 1 shl 16)
            if (b.isEmpty()) return null
            for (i in b.indices) {
                val c = b[i].toInt()
                if (c == 0) return null
                if (escaped) { escaped = false; continue }
                if (c == '\\'.code) escaped = true
                else if (c == '{'.code) depth++
                else if (c == '}'.code && --depth == 0) return Found(o + i + 1 - at, "rtf", "Documents")
            }
            o += b.size
        }
        return null
    }

    private fun flv(w: Window, at: Long, cancel: () -> Boolean): Found? {
        var o = at + 13
        var tags = 0
        while (o - at < (1L shl 32) && !cancel()) {
            val h = w.bytes(o, 11)
            if (h.size < 11 || Bin.u8(h, 0) !in setOf(8, 9, 18) || Bin.be(h, 8, 3) != 0L) break
            val len = Bin.be(h, 1, 3)
            if (w.u(o + 11 + len, 4, true) != len + 11) break
            o += 15 + len
            tags++
        }
        return if (tags < 2) null else Found(o - at, "flv", "Video & audio")
    }

    private fun jpeg(w: Window, at: Long, cancel: () -> Boolean): Found? {
        var o = at + 2
        // Header segments carry their own length (this skips the thumbnail's end marker inside EXIF).
        while (true) {
            val m = w.bytes(o, 4)
            if (m.size < 4 || Bin.u8(m, 0) != 0xFF) return null
            val len = Bin.be(m, 2, 2)
            if (len < 2) return null
            o += 2 + len
            if (Bin.u8(m, 1) == 0xDA) break
        }
        // Inside picture data FF D9 can only be the end marker.
        val e = w.find(o, byteArrayOf(0xFF.toByte(), 0xD9.toByte()), 64L shl 20, cancel)
        return if (e < 0) null else Found(e + 2 - at, "jpg", "Photos")
    }

    private fun png(w: Window, at: Long): Found? {
        var o = at + 8
        while (o - at < (256L shl 20)) {
            val c = w.bytes(o, 8)
            if (c.size < 8 || !(4..7).all { Bin.u8(c, it).toChar().isLetter() }) return null
            val len = Bin.be(c, 0, 4)
            o += 12 + len
            if (Bin.has(c, 4, "IEND")) return Found(o - at, "png", "Photos")
        }
        return null
    }

    private fun gif(w: Window, at: Long): Found? {
        var o = at + 13
        val flags = w.u(at + 10, 1, false).toInt()
        if (flags and 0x80 != 0) o += 3L shl ((flags and 7) + 1)
        fun blocks(): Boolean {
            while (o - at < (64L shl 20)) {
                val n = w.u(o, 1, false)
                if (n < 0) return false
                o += 1 + n
                if (n == 0L) return true
            }
            return false
        }
        while (o - at < (64L shl 20)) {
            when (w.u(o, 1, false).toInt()) {
                0x3B -> return Found(o + 1 - at, "gif", "Photos")
                0x21 -> { o += 2; if (!blocks()) return null }
                0x2C -> {
                    val f = w.u(o + 9, 1, false).toInt()
                    o += 10
                    if (f and 0x80 != 0) o += 3L shl ((f and 7) + 1)
                    o += 1
                    if (!blocks()) return null
                }
                else -> return null
            }
        }
        return null
    }

    /** MP4, MOV, M4A, HEIC: a list of boxes that each state their size. */
    private fun media(w: Window, at: Long): Found? {
        val known = setOf("ftyp", "moov", "mdat", "free", "skip", "wide", "meta", "moof", "mfra", "uuid", "pdin", "udta", "sidx", "styp", "pnot")
        var o = at
        var body = false
        while (o - at < (1L shl 40)) {
            val b = w.bytes(o, 16)
            if (b.size < 8) break
            var len = Bin.be(b, 0, 4)
            val type = Bin.text(b, 4, 4)
            if (type !in known || (type == "ftyp" && o != at)) break
            if (len == 1L) len = if (b.size >= 16) Bin.be(b, 8, 8) else break
            if (len < 8 || o + len > w.end) break
            if (type == "mdat" || type == "moov") body = true
            o += len
        }
        if (!body) return null
        val brand = Bin.text(w.bytes(at + 8, 4), 0, 4)
        return when {
            brand.startsWith("hei") || brand.startsWith("mif") || brand == "avif" -> Found(o - at, if (brand == "avif") "avif" else "heic", "Photos")
            brand.startsWith("M4A") -> Found(o - at, "m4a", "Video & audio")
            brand.startsWith("qt") -> Found(o - at, "mov", "Video & audio")
            else -> Found(o - at, "mp4", "Video & audio")
        }
    }

    private fun pdf(w: Window, at: Long, cancel: () -> Boolean): Found? {
        // Saved-again PDFs have several end marks: keep the last one before unused space or another PDF.
        val mark = "%%EOF".toByteArray()
        var end = -1L
        var o = at
        while (o - at < (128L shl 20) && !cancel()) {
            val b = w.bytes(o, (1 shl 16) + 4)
            if (b.isEmpty()) break
            val s = String(b, Charsets.ISO_8859_1)
            val other = s.indexOf("%PDF-", if (o == at) 5 else 0)
            val limit = if (other >= 0) other else s.length
            val last = s.lastIndexOf("%%EOF", limit)
            if (last >= 0 && last < limit) end = o + last + mark.size
            if (other >= 0 || (end >= 0 && b.size >= 4096 && Bin.zero(b.copyOfRange(b.size - 4096, b.size)))) break
            if (b.size <= 1 shl 16) break
            o += 1 shl 16
        }
        if (end < 0) return null
        // The line ending after the mark belongs to the file.
        val tail = w.bytes(end, 2)
        var e = end
        if (tail.isNotEmpty() && tail[0] == '\r'.code.toByte()) e++
        if (Bin.u8(tail, (e - end).toInt()) == '\n'.code) e++
        return Found(e - at, "pdf", "Documents")
    }

    private fun zip(w: Window, at: Long, cancel: () -> Boolean): Found? {
        var o = at + 4
        val mark = byteArrayOf(0x50, 0x4B, 5, 6)
        while (true) {
            val e = w.find(o, mark, at + (1L shl 32) - o, cancel)
            if (e < 0) return null
            val r = w.bytes(e, 22)
            if (r.size < 22) return null
            val dirSize = Bin.le(r, 12, 4); val dirAt = Bin.le(r, 16, 4)
            // Only the archive's own end record points back exactly to its directory.
            if (dirAt + dirSize == e - at && Bin.has(w.bytes(at + dirAt, 4), 0, "PK\u0001\u0002")) {
                val names = String(w.bytes(at + dirAt, minOf(dirSize, 1L shl 16).toInt()), Charsets.ISO_8859_1)
                val ext = when {
                    "word/" in names -> "docx"; "xl/" in names -> "xlsx"; "ppt/" in names -> "pptx"
                    "AndroidManifest.xml" in names -> "apk"; else -> "zip"
                }
                val kind = if (ext == "zip" || ext == "apk") "Archives" else "Documents"
                return Found(e - at + 22 + Bin.le(r, 20, 2), ext, kind)
            }
            o = e + 4
        }
    }

    /** Like [carve], but only lists what is there, so that it can be looked through before anything is saved. */
    fun find(
        d: PDisk, start: Long, count: Long, cancel: () -> Boolean, progress: (Long, Long) -> Unit, hit: (Deleted) -> Unit
    ) {
        val begin = start * 512
        val end = minOf(d.size, (start + count) * 512)
        val scan = Window(d, begin, end)
        val look = Window(d, begin, end)
        var at = begin
        var n = 0
        var shown = begin
        while (at < end && !cancel()) {
            val h = scan.bytes(at, 32)
            val f = if (h.size == 32) identify(look, at, h, cancel) else null
            var step = 512L
            if (f != null && f.length > 0 && at + f.length <= end) {
                hit(Deleted("Found by content/${f.ext}/%06d.%s".format(++n, f.ext), f.length, listOf(at to f.length), null, false))
                step = (f.length + 511) / 512 * 512
            }
            at += step
            if (at - shown >= (8L shl 20)) { shown = at; progress(at - begin, end - begin) }
        }
    }

    /**
     * Reads every sector of [start, start+count) looking for the beginnings of known files and copies them to [dest].
     * Works on any file system, or none. Names are lost, and files stored in pieces come out incomplete.
     */
    fun carve(
        d: PDisk, start: Long, count: Long, kinds: Set<String>, dest: File,
        cancel: () -> Boolean, progress: (Long, Long, Int) -> Unit
    ): Int {
        val begin = start * 512
        val end = minOf(d.size, (start + count) * 512)
        val scan = Window(d, begin, end)
        val look = Window(d, begin, end)
        var at = begin
        var found = 0
        var shown = begin
        while (at < end && !cancel()) {
            val h = scan.bytes(at, 32)
            val f = if (h.size == 32) identify(look, at, h, cancel) else null
            var step = 512L
            if (f != null && f.length > 0 && at + f.length <= end && f.kind in kinds) {
                if (dest.usableSpace in 1 until f.length + (64L shl 20)) throw IOException("Phone storage is almost full. $found files were recovered.")
                val dir = File(dest, f.ext).apply { mkdirs() }
                val out = unique(File(dir, "%06d.%s".format(found + 1, f.ext)))
                try { out.outputStream().use { copy(d, at, f.length, it, cancel) }; found++; step = (f.length + 511) / 512 * 512 }
                catch (e: IOException) { out.delete(); if (!cancel()) throw e }
            }
            at += step
            if (at - shown >= (8L shl 20)) { shown = at; progress(at - begin, end - begin, found) }
        }
        progress(end - begin, end - begin, found)
        return found
    }
}
