package com.example.imgmounter

import java.io.IOException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

/** Check, repair and grow, always through a loop device limited to exactly one partition. */
object FsTools {
    private val CHECK = setOf("ext2", "ext3", "ext4", "fat32", "fat16", "exfat", "ntfs", "f2fs", "hfsplus")

    fun canCheck(fs: String) = fs in CHECK
    fun canRepair(fs: String) = fs in CHECK && fs != "f2fs"
    fun canGrow(fs: String) = fs.startsWith("ext")

    private class Tool(val name: String, val check: String, val repair: String, val fixedCodes: Set<Int>)

    /** The copy of an ext tool that ships with the app, or else whatever the phone has. */
    private fun bundled(lib: String, name: String) = java.io.File(lib, "lib$name.so").let { if (it.exists()) it.path else name }

    private fun tool(fs: String, lib: String) = when (fs) {
        "ext2", "ext3", "ext4" -> Tool("e2fsck", "-f -n", "-f -p", setOf(0, 1, 2))
        "fat32", "fat16" -> Tool("fsck_msdos", "-n", "-y", setOf(0))
        "exfat" -> Tool("fsck.exfat", "-n", "-y", setOf(0, 1))
        "ntfs" -> Tool("$lib/libntfsfix.so", "-n", "", setOf(0))
        // Apple's own First Aid checker, started through the musl loader it was built for.
        "hfsplus" -> Tool("$lib/libmuslld.so", "--library-path '$lib' '$lib/libfsckhfs.so' -f -n", "--library-path '$lib' '$lib/libfsckhfs.so' -f -y", setOf(0))
        "f2fs" -> Tool("fsck.f2fs", "--dry-run", "", setOf(0))
        else -> throw IOException("No checker for $fs")
    }

    private suspend fun <T> onPartition(path: String, start: Long, count: Long, readOnly: Boolean, work: suspend (String) -> T): T {
        val off = start * 512
        val len = count * 512
        val ro = if (readOnly) "-r " else ""
        val (_, out) = Root.run(ns(
            "D=\$(losetup -f); [ -n \"\$D\" ] || exit 1; " +
                "losetup $ro-o $off -S $len \$D ${q(path)} 2>/dev/null || losetup $ro-o $off --sizelimit $len \$D ${q(path)} || exit 1; " +
                "if [ \"\$(blockdev --getsize64 \$D)\" = $len ]; then echo \"\$D\"; else losetup -d \$D; fi"
        ))
        val dev = out.lines().lastOrNull()?.trim().orEmpty()
        if (!dev.startsWith("/dev/")) throw IOException("Could not isolate the partition safely, so nothing was done")
        try { return work(dev) } finally { Root.run(ns("sync; losetup -d ${q(dev)}")) }
    }

    private suspend fun exec(name: String, args: String, dev: String): Pair<Int, String> {
        val (code, out) = Root.run("command -v ${q(name)} >/dev/null 2>&1 || { echo NOTOOL; exit 127; }; ${q(name)} $args ${q(dev)} 2>&1")
        if ("NOTOOL" in out) throw IOException("This phone has no ${name.substringAfterLast('/')}")
        return code to out.trim().lines().takeLast(80).joinToString("\n")
    }

    suspend fun check(path: String, start: Long, count: Long, fs: String, lib: String): String =
        onPartition(path, start, count, true) { dev ->
            val t = tool(fs, lib)
            val (code, out) = exec(t.name, t.check, dev)
            val verdict = when {
                code != 0 -> "Problems reported, or the check could not finish (code $code)"
                fs == "ntfs" -> "Basic NTFS check passed. Only Windows chkdsk checks NTFS fully"
                else -> "No problems found"
            }
            "$verdict\nNothing was changed\n\n$out"
        }

    suspend fun repair(path: String, start: Long, count: Long, fs: String, lib: String): String {
        val t = tool(fs, lib)
        var replayed = 0
        val (code, out) = onPartition(path, start, count, false) { dev ->
            // Unfinished writes go in first: fsck_hfs on Linux can't do it, and reports the volume as corrupt.
            if (fs == "hfsplus") replayed = withContext(Dispatchers.IO) { RootDisk(dev).use { replayHfsJournal(it) } }
            exec(t.name, t.repair, dev)
        }
        if (code !in t.fixedCodes) throw IOException("Repair did not finish (code $code)\n$out")
        // Never trust the repair's own exit code: look again, read-only.
        val journal = if (replayed > 0) "Finished the unwritten changes in the journal.\n" else ""
        return journal + "Repair ran. Check afterwards:\n" + check(path, start, count, fs, lib)
    }

    /**
     * Resizes the ext or NTFS file system that starts at [start], through a window of [window] sectors.
     * [to] is the new size in sectors, or null to fill the window. The tools refuse to cut off data.
     */
    suspend fun resize(path: String, start: Long, window: Long, fs: String, lib: String, to: Long?) {
        onPartition(path, start, window, false) { dev ->
            val command = if (fs == "hfsplus" || fs == "hfs" || fs == "fat16" || fs == "fat32") {
                // Unfinished journal writes go in first, or moving data would lose them.
                if (fs == "hfsplus") withContext(Dispatchers.IO) { RootDisk(dev).use { replayHfsJournal(it) } }
                "${q("$lib/libfsresize.so")} ${q(dev)} ${(to ?: window) * 512} 2>&1"
            } else if (fs == "ntfs") {
                val tool = q("$lib/libntfsresize.so")
                "echo y | $tool -f" + (to?.let { " -s ${it * 512}" } ?: "") + " ${q(dev)} 2>&1"
            } else {
                val (code, out) = exec(bundled(lib, "e2fsck"), "-f -p", dev)
                if (code !in setOf(0, 1, 2)) throw IOException("The file system has errors, so it was not resized\n$out")
                "${q(bundled(lib, "resize2fs"))} ${q(dev)}" + (to?.let { " ${it}s" } ?: "") + " 2>&1"
            }
            val (code, out) = Root.run(command)
            if (code != 0) throw IOException("The file system was not resized: " + out.trim().lines().takeLast(3).joinToString(" "))
        }
    }

    suspend fun grow(path: String, start: Long, count: Long, fs: String, lib: String): String {
        onPartition(path, start, count, false) { dev ->
            val (code, out) = exec(bundled(lib, "e2fsck"), "-f -p", dev)
            if (code !in setOf(0, 1, 2)) throw IOException("The file system has errors, so it was not resized\n$out")
            val (r, msg) = exec(bundled(lib, "resize2fs"), "", dev)
            if (r != 0) throw IOException("Resize failed\n$msg")
        }
        return "File system now fills the partition. Check afterwards:\n" + check(path, start, count, fs, lib)
    }
}
