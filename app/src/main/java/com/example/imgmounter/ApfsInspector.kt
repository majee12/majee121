package com.example.imgmounter

import java.io.IOException

/** Read-only APFS reader: finds the newest valid container superblock and describes each volume. Never writes. */
object Apfs {
    private const val NXSB = "NXSB"
    private const val APSB = "APSB"

    fun report(d: PDisk, startSector: Long, sectors: Long): String {
        val base = startSector * 512
        val zero = d.read(base, 4096)
        if (!Bin.has(zero, 32, NXSB)) throw IOException("No APFS container here")
        val bs = Bin.le(zero, 36, 4).toInt()
        if (bs < 4096 || bs > 65536 || bs % 4096 != 0) throw IOException("Unsupported APFS block size $bs")
        val blocks = Bin.le(zero, 40, 8)
        val limit = minOf(blocks, sectors * 512 / bs)
        fun block(n: Long): ByteArray {
            if (n < 0 || n >= limit) throw IOException("APFS points outside the partition (block $n)")
            return d.read(base + n * bs, bs)
        }
        fun good(n: Long): ByteArray = block(n).also { if (!checksum(it)) throw IOException("Bad APFS checksum at block $n") }

        // Block 0 can be stale. The checkpoint area holds newer copies.
        var best = block(0).takeIf { checksum(it) }
        val area = Bin.le(zero, 112, 8)
        val count = Bin.le(zero, 104, 4)
        if (count in 1..4096) for (i in 0 until count) {
            val b = block(area + i)
            if (Bin.has(b, 32, NXSB) && checksum(b) && (best == null || Bin.le(b, 16, 8) > Bin.le(best, 16, 8))) best = b
        }
        val sb = best ?: throw IOException("No container superblock passes its checksum")
        val xid = Bin.le(sb, 16, 8)
        val omap = good(Bin.le(sb, 160, 8))
        val root = Bin.le(omap, 48, 8)

        // Object map: virtual object id to physical block, newest version not after this checkpoint.
        var visited = 0
        fun find(oid: Long, at: Long, depth: Int): Pair<Long, Long>? {
            if (depth > 12 || ++visited > 20000) throw IOException("APFS object map looks damaged")
            val n = good(at)
            val flags = Bin.le(n, 32, 2).toInt()
            if (flags and 4 == 0) throw IOException("Unexpected APFS object map layout")
            val keys = 56 + Bin.le(n, 40, 2).toInt() + Bin.le(n, 42, 2).toInt()
            val valueEnd = bs - if (flags and 1 != 0) 40 else 0
            val toc = 56 + Bin.le(n, 40, 2).toInt()
            var found: Pair<Long, Long>? = null
            for (i in 0 until Bin.le(n, 36, 4).toInt().coerceAtMost(bs / 4)) {
                val k = keys + Bin.le(n, toc + i * 4, 2).toInt()
                val v = valueEnd - Bin.le(n, toc + i * 4 + 2, 2).toInt()
                val hit = if (flags and 2 == 0) find(oid, Bin.le(n, v, 8), depth + 1) else {
                    val x = Bin.le(n, k + 8, 8)
                    if (Bin.le(n, k, 8) == oid && x <= xid && Bin.le(n, v, 4) and 1L == 0L) x to Bin.le(n, v + 8, 8) else null
                }
                if (hit != null && (found == null || hit.first > found.first)) found = hit
            }
            return found
        }

        val out = StringBuilder("APFS container: ${human(blocks * bs)}, block size $bs, checkpoint $xid")
        if (blocks * bs > sectors * 512) out.append("\nWarning: the container is larger than its partition")
        var volumes = 0
        for (i in 0 until Bin.le(sb, 180, 4).toInt().coerceIn(0, 100)) {
            val oid = Bin.le(sb, 184 + i * 8, 8)
            if (oid == 0L) continue
            volumes++
            try {
                visited = 0
                val at = find(oid, root, 0)?.second ?: throw IOException("not in the object map")
                val v = good(at)
                if (!Bin.has(v, 32, APSB)) throw IOException("not a volume superblock")
                val name = String(v, 704, 256, Charsets.UTF_8).substringBefore('\u0000')
                val role = when (Bin.le(v, 964, 2).toInt()) {
                    0x01 -> "System"; 0x02 -> "User"; 0x04 -> "Recovery"; 0x08 -> "VM"
                    0x10 -> "Preboot"; 0x40 -> "Data"; else -> "no standard role"
                }
                val locked = if (Bin.le(v, 264, 8) and 1L == 0L) "encrypted" else "not encrypted"
                val case = if (Bin.le(v, 56, 8) and 1L != 0L) "case-insensitive" else "case-sensitive"
                out.append("\n\n$name ($role)\nUsed ${human(Bin.le(v, 88, 8) * bs)}, $locked, $case")
                out.append("\n${Bin.le(v, 184, 8)} files, ${Bin.le(v, 192, 8)} folders, ${Bin.le(v, 216, 8)} snapshots")
            } catch (e: IOException) {
                out.append("\n\nVolume ${i + 1}: could not be read (${e.message})")
            }
        }
        if (volumes == 0) out.append("\nNo volumes")
        return out.toString()
    }

    /** Fletcher-64 as APFS stores it in the first 8 bytes of every object. */
    private fun checksum(b: ByteArray): Boolean {
        val m = 0xFFFFFFFFL
        var a = 0L
        var c = 0L
        for (o in 8 until b.size step 4) { a = (a + Bin.le(b, o, 4)) % m; c = (c + a) % m }
        val low = m - (a + c) % m
        val high = m - (a + low) % m
        return Bin.le(b, 0, 4) == low && Bin.le(b, 4, 4) == high
    }
}
