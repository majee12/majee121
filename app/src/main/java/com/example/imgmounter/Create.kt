package com.example.imgmounter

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

/** Formats an image file in place. [fs]: raw, ext2/3/4, fat32, exfat, ntfs, f2fs, hfsplus, apfs. */
suspend fun formatImage(file: String, bytes: Long, fs: String, label: String, apfsTool: String): Pair<Boolean, String> {
    val f = q(file)
    val l = label.replace(Regex("[^A-Za-z0-9 _.-]"), "").ifEmpty { "Untitled" }
    val fatLabel = label.uppercase().map { if (it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-') it else '_' }
        .joinToString("").take(11).ifEmpty { "UNTITLED" }

    fun tool(t: String, args: String, name: String = t) =
        "command -v $t >/dev/null 2>&1 || { echo '$name not found on this device'; exit 1; }; " +
            "O=\$($t $args 2>&1) || { echo \"\$O\" | tail -n 2; exit 1; }"

    var code = 0
    var msg = ""
    if (fs == "hfsplus") {
        val size = bytes / 32768 * 32768
        if (size < (4L shl 20)) return false to "Image is too small for HFS+"
        val img = try { HfsPlus.build(HNode(l, true), l, (size / 4096).toInt()) }
        catch (e: Exception) { return false to (e.message ?: "HFS+ build failed") }
        val r1 = rootPipe("dd of=$f bs=4096 conv=notrunc 2>/dev/null", img.head)
        val r2 = rootPipe("dd of=$f bs=512 seek=${(size - 1024) / 512} conv=notrunc 2>/dev/null", img.alt)
        if (r1.first != 0 || r2.first != 0) { code = 1; msg = "Writing the HFS+ structures failed" }
    } else if (fs == "apfs") {
        val script = """
            B={{BIN}}; IMG={{IMG}}; LBL={{LBL}}
            [ -e "@B" ] || { echo "mkapfs (APFS formatter, not bundled in this build)"; exit 1; }
            X="@B"
            [ -x "@X" ] || { cp "@B" /data/local/tmp/mkapfs 2>/dev/null && chmod 755 /data/local/tmp/mkapfs && X=/data/local/tmp/mkapfs; }
            O=@("@X" -v "@LBL" "@IMG" 2>&1) || {
              if [ "@X" != "/data/local/tmp/mkapfs" ]; then
                cp "@B" /data/local/tmp/mkapfs 2>/dev/null && chmod 755 /data/local/tmp/mkapfs && X=/data/local/tmp/mkapfs
                O=@("@X" -v "@LBL" "@IMG" 2>&1) || { echo "@O" | tail -n 2; exit 1; }
              else
                echo "@O" | tail -n 2; exit 1
              fi
            }
        """.trimIndent().replace("@", "$")
            .replace("{{BIN}}", q(apfsTool)).replace("{{IMG}}", f).replace("{{LBL}}", q(l))
        val (c, o) = Root.run(script)
        code = c; msg = o
    } else {
        val cmd = when (fs) {
            "ext2", "ext3", "ext4" -> tool("mke2fs", "-t $fs -F -L ${q(l)} $f")
            "fat32" -> tool("newfs_msdos", "-F 32 -L ${q(fatLabel)} $f")
            "exfat" -> tool("mkfs.exfat", "-n ${q(l)} $f")
            "f2fs" -> tool("make_f2fs", "-l ${q(l)} $f")
            "ntfs" -> tool("mkntfs", "-F -f -L ${q(l)} $f")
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

/** Wipes the start and end of an existing image (old partition tables / backup headers) and formats it, keeping its size. */
suspend fun formatExisting(file: String, fs: String, label: String, apfsTool: String): Pair<Boolean, String> {
    val f = q(file)
    val (_, sz) = Root.run("stat -c '%s' $f 2>/dev/null || wc -c < $f")
    val bytes = sz.trim().toLongOrNull() ?: return false to "Could not read the image size"
    if (bytes < (8L shl 20)) return false to "Image is smaller than 8 MB"
    val tailSeek = (bytes - (1L shl 20)) / 4096
    Root.run("dd if=/dev/zero of=$f bs=1048576 count=1 conv=notrunc 2>/dev/null; dd if=/dev/zero of=$f bs=4096 seek=$tailSeek count=256 conv=notrunc 2>/dev/null")
    return formatImage(file, bytes, fs, label, apfsTool)
}
