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

/** Formats an image file in place. [fs]: raw, ext2/3/4, fat32, exfat, ntfs, f2fs, hfsplus. */
suspend fun formatImage(file: String, bytes: Long, fs: String, label: String): Pair<Boolean, String> {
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
        val img = try { HfsPlus.build(HNode(l, true), l, (size / 4096).toInt()) }
        catch (e: Exception) { return false to (e.message ?: "HFS+ build failed") }
        val r1 = rootPipe("dd of=$f bs=4096 conv=notrunc 2>/dev/null", img.head)
        val r2 = rootPipe("dd of=$f bs=512 seek=${(size - 1024) / 512} conv=notrunc 2>/dev/null", img.alt)
        if (r1.first != 0 || r2.first != 0) { code = 1; msg = "Writing the HFS+ structures failed" }
    } else {
        val cmd = when (fs) {
            "ext2", "ext3", "ext4" -> tool("mke2fs", "-t $fs -F -L ${q(l)} $f")
            "fat32" -> tool("newfs_msdos", "-F 32 -L ${q(l.uppercase().take(11))} $f")
            "exfat" -> tool("mkfs.exfat", "-n ${q(l)} $f")
            "f2fs" -> tool("make_f2fs", "-l ${q(l)} $f")
            "ntfs" -> tool("${Drivers.nativeDir}/libmkntfs.so", "-Q -F -L ${q(l)} $f", "mkntfs")
            // Android has no APFS formatter, so this one is bundled with the app.
            // The size is given in 4 KiB blocks, so mkapfs doesn't have to measure the file itself.
            "apfs" -> tool("${Drivers.nativeDir}/libmkapfs.so", "-L ${q(l)} ${q(realPath(file))} ${bytes / 4096}", "mkapfs")
            else -> "true"
        }
        val (c, o) = Root.run(cmd)
        code = c; msg = o
    }
    if (code != 0) return false to msg.lines().lastOrNull().orEmpty().ifEmpty { "Formatting failed" }
    return true to "Formatted ${disp(file)}"
}

/**
 * Creates an image file of [bytes] and formats it. Like DriveDroid's blank images, every byte is written now
 * (zeros, not a sparse file), so a PC writing to it over USB never needs new space on the phone.
 */
suspend fun createImage(
    file: String, bytes: Long, fs: String, label: String, onProgress: (Float) -> Unit = {}
): Pair<Boolean, String> {
    val f = q(file)
    val (_, ex) = Root.run("[ -e $f ] && echo exists")
    if (ex == "exists") return false to "A file with that name already exists"
    // Free blocks and block size of the real storage behind the folder. If unreadable, skip the check.
    val dir = q(realPath(file).substringBeforeLast('/'))
    val (_, st) = Root.run("stat -f -c '%a %S' $dir 2>/dev/null")
    val free = st.trim().split(" ").mapNotNull { it.toLongOrNull() }.takeIf { it.size == 2 }?.let { it[0] * it[1] }
    if (free != null && bytes > free) {
        return false to "Not enough space: ${free / 1048576} MB free, ${bytes / 1048576} MB needed"
    }
    // Write in 64 MiB pieces so progress can be shown. Write to the real path to skip the /sdcard FUSE layer.
    val real = q(realPath(file))
    val mib = 1048576L
    val chunk = 64 * mib
    var done = 0L
    onProgress(0f)
    while (done < bytes) {
        val count = (minOf(chunk, bytes - done) + mib - 1) / mib
        val (code, out) = Root.run("dd if=/dev/zero of=$real bs=$mib seek=${done / mib} count=$count conv=notrunc 2>&1")
        if (code != 0) {
            Root.run("rm -f $real")
            return false to "Writing the image failed: ${out.lines().firstOrNull().orEmpty()}"
        }
        done += count * mib
        onProgress((done.toFloat() / bytes).coerceAtMost(1f))
    }
    // Trim to the exact size asked for, then make sure it's on storage before the PC sees it.
    Root.run("truncate -s $bytes $real; sync")
    val r = formatImage(file, bytes, fs, label)
    if (!r.first) { Root.run("rm -f $f"); return r }
    return true to "Created ${disp(file)}"
}

/** Wipes the start of an existing image (old partition table / signatures) and formats it, keeping its size. */
suspend fun formatExisting(file: String, fs: String, label: String): Pair<Boolean, String> {
    Locks.blocked(Locks.file(file))?.let { return false to it }
    val (_, sz) = Root.run("wc -c < ${q(file)}")
    val bytes = sz.trim().toLongOrNull() ?: return false to "Could not read the image size"
    if (bytes < (8L shl 20)) return false to "Image is smaller than 8 MB"
    Root.run("dd if=/dev/zero of=${q(file)} bs=1048576 count=1 conv=notrunc 2>/dev/null")
    return formatImage(file, bytes, fs, label)
}

/**
 * Formats one partition inside an image. The formatter only ever sees a device or file limited to that partition:
 * a size-limited loop device (its size is checked), or else the imgview helper. If neither works, nothing is written.
 */
suspend fun formatPartition(file: String, parts: List<Part>, index: Int, fs: String, label: String): Pair<Boolean, String> {
    val p = parts.getOrNull(index) ?: return false to "No such partition"
    val real = realPath(file)
    val (_, sz) = Root.run(ns("stat -L -c %s ${q(real)}"))
    val total = sz.trim().toLongOrNull() ?: return false to "Could not read the image size"
    if (p.offset <= 0 || p.size < (1L shl 20) || p.offset > total - p.size) return false to "This partition's bounds are not valid"
    if (listOf("type 0x05", "type 0x0F", "type 0x85").any { p.label.contains(it) })
        return false to "That is an extended partition holding other partitions. It can't be formatted."
    if (parts.indices.any { it != index && parts[it].offset < p.offset + p.size && p.offset < parts[it].offset + parts[it].size })
        return false to "This partition overlaps another one, so it was left alone"
    val base = file.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
    if (listMounts().any { it.file == real || it.mp.substringAfterLast('/').startsWith(base) }) return false to "Unmount the image first"
    if (usbStatus()?.first == real) return false to "Stop USB sharing first"
    val l = q(label.replace(Regex("[^A-Za-z0-9 _.-]"), "").ifEmpty { "Untitled" })
    val (tool, args) = when (fs) {
        "ext4" -> "mke2fs" to "-t ext4 -F -L $l"
        "fat32" -> "newfs_msdos" to "-F 32 -L ${q(label.uppercase().replace(Regex("[^A-Z0-9_-]"), "").take(11).ifEmpty { "UNTITLED" })}"
        "exfat" -> "mkfs.exfat" to "-n $l"
        "f2fs" -> "make_f2fs" to "-l $l"
        "ntfs" -> "${Drivers.nativeDir}/libmkntfs.so" to "-Q -F -L $l"
        "apfs" -> "${Drivers.nativeDir}/libmkapfs.so" to "-L $l"
        else -> return false to "Unknown filesystem"
    }
    val view = "/mnt/imgview/fmt_$base"
    // '@' stands for the shell's '$'.
    val script = """
        command -v {{TOOL}} >/dev/null 2>&1 || { echo '{{TOOL}} not found on this device'; exit 1; }
        T=""; D=@(losetup -f 2>/dev/null)
        if [ -n "@D" ]; then
          losetup -o {{OFF}} -S {{LEN}} "@D" {{F}} 2>/dev/null || losetup -o {{OFF}} --sizelimit {{LEN}} "@D" {{F}} 2>/dev/null
          if [ "@(blockdev --getsize64 "@D" 2>/dev/null)" = "{{LEN}}" ]; then T="@D"; else losetup -d "@D" 2>/dev/null; D=""; fi
        fi
        if [ -z "@T" ]; then
          mkdir -p {{VIEW}} && {{IMGVIEW}} rw {{F}} {{OFF}} {{LEN}} {{VIEW}} >/dev/null 2>&1
          sleep 1
          [ "@(stat -c %s {{VIEW}}/disk 2>/dev/null)" = "{{LEN}}" ] && T={{VIEW}}/disk
        fi
        R=1
        if [ -z "@T" ]; then
          echo 'Could not isolate the partition safely, so nothing was written'
        else
          dd if=/dev/zero of="@T" bs=1048576 count=1 conv=notrunc 2>/dev/null
          O=@({{TOOL}} {{ARGS}} "@T" {{BLOCKS}} 2>&1); R=@?
          sync
          [ @R = 0 ] || echo "@O" | tail -n 2
        fi
        [ -n "@D" ] && losetup -d "@D" 2>/dev/null
        umount {{VIEW}} 2>/dev/null; rmdir {{VIEW}} 2>/dev/null
        exit @R
    """.trimIndent().replace("@", "$").replace("{{TOOL}}", tool).replace("{{ARGS}}", args)
        .replace("{{BLOCKS}}", if (fs == "apfs") (p.size / 4096).toString() else "")
        .replace("{{OFF}}", p.offset.toString()).replace("{{LEN}}", p.size.toString())
        .replace("{{VIEW}}", q(view)).replace("{{IMGVIEW}}", q("${Drivers.nativeDir}/${Drivers.IMGVIEW_LIB}"))
        .replace("{{F}}", q(real))
    val (code, out) = Root.run(ns(script))
    return if (code == 0) true to "Formatted partition ${index + 1} as ${fs.uppercase()}"
    else false to out.lines().lastOrNull().orEmpty().ifEmpty { "Formatting failed" }
}
