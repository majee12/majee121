package com.example.imgmounter

import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Runs a root command and feeds [data] to its stdin. */
suspend fun rootPipe(cmd: String, data: ByteArray): Pair<Int, String> = withContext(Dispatchers.IO) {
    try {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        p.outputStream.use { it.write(data) }
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor() to out
    } catch (e: Exception) {
        -1 to (e.message ?: "su not available")
    }
}

/**
 * Minimal HFS+ formatter: builds an empty, non-journaled volume (4 KiB blocks) with a root folder.
 * Returns the first blocks of the image and the 512-byte alternate volume header (placed 1024 bytes before the end).
 * [size] must be a multiple of 32 KiB.
 */
object HfsPlus {
    private const val BS = 4096

    fun build(size: Long, label: String): Pair<ByteArray, ByteArray> {
        val total = (size / BS).toInt()
        val a = ((total + 7) / 8 + BS - 1) / BS     // allocation-file blocks
        val used = a + 4                              // block 0 + bitmap + extents tree (1) + catalog tree (2)
        val arr = ByteArray(used * BS)
        val now = (System.currentTimeMillis() / 1000 + 2082844800L).toInt() // seconds since 1904
        val name = label.take(60).toByteArray(Charsets.UTF_16BE)

        // Volume header
        val vh = ByteBuffer.allocate(512)
        vh.putShort(0, 0x482B); vh.putShort(2, 4); vh.putInt(4, 0x100); vh.putInt(8, 0x31302E30)
        vh.putInt(16, now); vh.putInt(20, now); vh.putInt(28, now)
        vh.putInt(40, BS); vh.putInt(44, total); vh.putInt(48, total - used - 1); vh.putInt(52, used)
        vh.putInt(56, 65536); vh.putInt(60, 65536); vh.putInt(64, 16); vh.putInt(68, 1); vh.putLong(72, 1)
        fork(vh, 112, a.toLong() * BS, 1, a)        // allocation file
        fork(vh, 192, BS.toLong(), 1 + a, 1)        // extents overflow file
        fork(vh, 272, 2L * BS, 2 + a, 2)            // catalog file
        System.arraycopy(vh.array(), 0, arr, 1024, 512)

        // Allocation bitmap (block 1..): used blocks plus the last block (alternate header)
        fun setBit(i: Int) { val p = BS + i / 8; arr[p] = (arr[p].toInt() or (0x80 shr (i % 8))).toByte() }
        for (i in 0 until used) setBit(i)
        setBit(total - 1)

        // B-trees
        val ext = BS * (1 + a)
        val cat = BS * (2 + a)
        header(ByteBuffer.wrap(arr, ext, BS).slice(), 0, 0, 0, 0, 0, 1, 0, BS, 10, 2)
        header(ByteBuffer.wrap(arr, cat, BS).slice(), 1, 1, 2, 1, 1, 2, 0, 2 * BS, 516, 6)

        // Catalog leaf node: root folder record + root folder thread record
        val lf = ByteBuffer.wrap(arr, cat + BS, BS).slice()
        lf.put(8, 0xFF.toByte()); lf.put(9, 1); lf.putShort(10, 2)
        val nb = name.size
        var o = 14
        lf.putShort(o, (6 + nb).toShort()); lf.putInt(o + 2, 1); lf.putShort(o + 6, (nb / 2).toShort())
        for (i in name.indices) lf.put(o + 8 + i, name[i])
        o += 8 + nb
        lf.putShort(o, 1); lf.putShort(o + 2, 2); lf.putInt(o + 8, 2)
        lf.putInt(o + 12, now); lf.putInt(o + 16, now); lf.putInt(o + 20, now); lf.putInt(o + 24, now)
        lf.putShort(o + 42, 0x41ED)
        o += 88
        val r1 = o
        lf.putShort(o, 6); lf.putInt(o + 2, 2)
        lf.putShort(o + 8, 3); lf.putInt(o + 12, 1); lf.putShort(o + 16, (nb / 2).toShort())
        for (i in name.indices) lf.put(o + 18 + i, name[i])
        o += 18 + nb
        lf.putShort(BS - 2, 14); lf.putShort(BS - 4, r1.toShort()); lf.putShort(BS - 6, o.toShort())

        return arr to vh.array().copyOf()
    }

    private fun fork(b: ByteBuffer, p: Int, logical: Long, start: Int, count: Int) {
        b.putLong(p, logical); b.putInt(p + 8, logical.toInt()); b.putInt(p + 12, count)
        b.putInt(p + 16, start); b.putInt(p + 20, count)
    }

    private fun header(n: ByteBuffer, depth: Int, root: Int, leafRecs: Int, first: Int, last: Int,
                       total: Int, free: Int, clump: Int, maxKey: Int, attrs: Int) {
        n.put(8, 1); n.putShort(10, 3)
        n.putShort(14, depth.toShort()); n.putInt(16, root); n.putInt(20, leafRecs)
        n.putInt(24, first); n.putInt(28, last); n.putShort(32, BS.toShort()); n.putShort(34, maxKey.toShort())
        n.putInt(36, total); n.putInt(40, free); n.putInt(46, clump)
        n.put(51, 0xCF.toByte()); n.putInt(52, attrs)
        for (i in 0 until total - free) n.put(248 + i / 8, (n.get(248 + i / 8).toInt() or (0x80 shr (i % 8))).toByte())
        n.putShort(BS - 2, 14); n.putShort(BS - 4, 120); n.putShort(BS - 6, 248); n.putShort(BS - 8, (BS - 8).toShort())
    }
}

/** Formats an image file in place. [fs]: raw, ext2/3/4, fat32, exfat, ntfs, f2fs, hfsplus, apfs. */
suspend fun formatImage(file: String, bytes: Long, fs: String, label: String, apfsTool: String): Pair<Boolean, String> {
    val f = q(file)
    val l = label.replace(Regex("[^A-Za-z0-9 _.-]"), "").ifEmpty { "Untitled" }
    fun tool(t: String, args: String, name: String = t) =
        "command -v $t >/dev/null 2>&1 || { echo '$name not found on this device'; exit 1; }; " +
            "O=\$($t $args 2>&1) || { echo \"\$O\" | tail -n 2; exit 1; }"

    var code = 0
    var msg = ""
    if (fs == "hfsplus") {
        val size = bytes / 32768 * 32768
        if (size < (4L shl 20)) return false to "Image is too small for HFS+"
        val (main, alt) = HfsPlus.build(size, l)
        val r1 = rootPipe("dd of=$f bs=4096 conv=notrunc 2>/dev/null", main)
        val r2 = rootPipe("dd of=$f bs=512 seek=${(size - 1024) / 512} conv=notrunc 2>/dev/null", alt)
        if (r1.first != 0 || r2.first != 0) { code = 1; msg = "Writing the HFS+ structures failed" }
    } else {
        val cmd = when (fs) {
            "ext2", "ext3", "ext4" -> tool("mke2fs", "-t $fs -F -L ${q(l)} $f")
            "fat32" -> tool("newfs_msdos", "-F 32 -L ${q(l.uppercase().take(11))} $f")
            "exfat" -> tool("mkfs.exfat", "-n ${q(l)} $f")
            "f2fs" -> tool("make_f2fs", "-l ${q(l)} $f")
            "ntfs" -> tool("mkntfs", "-F -f -L ${q(l)} $f")
            "apfs" -> tool(q(apfsTool), "-v ${q(l)} $f", "mkapfs (APFS formatter, not bundled in this build)")
            else -> "true"
        }
        val (c, o) = Root.run(cmd)
        code = c; msg = o
    }
    if (code != 0) return false to msg.lines().lastOrNull().orEmpty().ifEmpty { "Formatting failed" }
    return true to "Formatted ${disp(file)}"
}

/** Creates a sparse image file of [bytes] and formats it. */
suspend fun createImage(file: String, bytes: Long, fs: String, label: String, apfsTool: String): Pair<Boolean, String> {
    val f = q(file)
    val (_, ex) = Root.run("[ -e $f ] && echo exists")
    if (ex == "exists") return false to "A file with that name already exists"
    Root.run("truncate -s $bytes $f 2>/dev/null || dd if=/dev/zero of=$f bs=1048576 seek=${bytes / 1048576 - 1} count=1 2>/dev/null")
    val (_, ok) = Root.run("[ -f $f ] && echo ok")
    if (ok != "ok") return false to "Could not create the file (check the folder and root access)"
    val r = formatImage(file, bytes, fs, label, apfsTool)
    if (!r.first) { Root.run("rm -f $f"); return r }
    return true to "Created ${disp(file)}"
}

/** Wipes the start of an existing image (old partition table / signatures) and formats it, keeping its size. */
suspend fun formatExisting(file: String, fs: String, label: String, apfsTool: String): Pair<Boolean, String> {
    val (_, sz) = Root.run("wc -c < ${q(file)}")
    val bytes = sz.trim().toLongOrNull() ?: return false to "Could not read the image size"
    if (bytes < (8L shl 20)) return false to "Image is smaller than 8 MB"
    Root.run("dd if=/dev/zero of=${q(file)} bs=1048576 count=1 conv=notrunc 2>/dev/null")
    return formatImage(file, bytes, fs, label, apfsTool)
}
