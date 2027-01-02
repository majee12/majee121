package com.example.imgmounter

import android.util.Base64
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class Mount(val dev: String, val mp: String, val fs: String, val file: String, val offset: Long = 0L)
data class Part(val label: String, val offset: Long, val size: Long, val fs: String)

object Root {
    suspend fun run(cmd: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        try {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText().trim()
            p.waitFor() to out
        } catch (e: Exception) {
            -1 to "Root (su) not available: ${e.message}"
        }
    }

    /**
     * Like [run], but hands every output line to [onLine] as it arrives (a carriage return ends a line too).
     * Lines that [onLine] returns true for are used up; the last 30 of the others are returned.
     */
    suspend fun stream(cmd: String, onLine: (String) -> Boolean): Pair<Int, String> = withContext(Dispatchers.IO) {
        try {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val tail = ArrayDeque<String>()
            val line = StringBuilder()
            fun end() {
                val t = line.toString().trim(); line.setLength(0)
                if (t.isNotEmpty() && !onLine(t)) { tail.addLast(t); if (tail.size > 30) tail.removeFirst() }
            }
            p.inputStream.bufferedReader().use { r ->
                var c = r.read()
                while (c >= 0) {
                    if (c == '\r'.code || c == '\n'.code) end() else line.append(c.toChar())
                    c = r.read()
                }
            }
            end()
            p.waitFor() to tail.joinToString("\n")
        } catch (e: Exception) {
            -1 to "Root (su) not available: ${e.message}"
        }
    }
}

fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"
private const val BIND_LIST = "/mnt/pass_through/0/emulated/0/Mounted /mnt/user/0/emulated/0/Mounted /mnt/runtime/default/emulated/0/Mounted /mnt/runtime/read/emulated/0/Mounted /mnt/runtime/write/emulated/0/Mounted"
fun extractDir(name: String, root: String = "/sdcard/Extracted") = root.trimEnd('/') + "/" + name.replace(Regex("[^A-Za-z0-9._-]"), "_")
fun disp(p: String) = p.replace("/data/media/0", "/sdcard")

/** Runs a script in the global mount namespace (PID 1) so file managers and other apps see the result. */
fun ns(script: String) =
    "if command -v nsenter >/dev/null 2>&1; then nsenter --mount=/proc/1/ns/mnt -- sh -c ${q(script)}; else sh -c ${q(script)}; fi"

suspend fun listDir(dir: String): Pair<List<String>, String?> {
    val (c, o) = Root.run(ns("ls -1Ap ${q(dir)}"))
    if (c == 0) return (if (o.isEmpty()) emptyList<String>() else o.lines()) to null
    // No root (or root denied): plain file access works once "All files access" is granted, which keeps Flash root-free.
    val plain = withContext(Dispatchers.IO) {
        try {
            File(dir).listFiles()?.map { if (it.isDirectory) it.name + "/" else it.name }?.sortedBy { it.lowercase() }
        } catch (e: Exception) { null }
    }
    return if (plain != null) plain to null else emptyList<String>() to o
}

// ---------- Partition tables (Apple Partition Map, GPT, MBR) ----------

fun ByteArray.u(off: Int, n: Int, be: Boolean): Long {
    var r = 0L
    for (i in 0 until n) r = (r shl 8) or (this[if (be) off + i else off + n - 1 - i].toLong() and 0xFF)
    return r
}
fun ByteArray.str(off: Int, n: Int) = String(this, off, n, Charsets.US_ASCII).trimEnd('\u0000', ' ')
fun ByteArray.guid(o: Int): String {
    fun h(i: Int) = "%02X".format(this[o + i])
    return h(3) + h(2) + h(1) + h(0) + "-" + h(5) + h(4) + "-" + h(7) + h(6) + "-" + h(8) + h(9) + "-" + (10..15).joinToString("") { h(it) }
}
private val GPT = mapOf(
    "48465300-0000-11AA-AA11-00306543ECAC" to "Apple HFS+", 
    "7C3457EF-0000-11AA-AA11-00306543ECAC" to "Apple APFS",
    "426F6F74-0000-11AA-AA11-00306543ECAC" to "Apple Boot", "C12A7328-F81F-11D2-BA4B-00A0C93EC93B" to "EFI System",
    "EBD0A0A2-B9E5-4433-87C0-68B6B72699C7" to "Basic data", "0FC63DAF-8483-4772-9E79-3D69D8477DE4" to "Linux"
)

suspend fun readBytes(file: String, byteOff: Long, count: Int): ByteArray {
    val (c, o) = Root.run("dd if=${q(file)} bs=512 skip=${byteOff / 512} count=${(count + 511) / 512} 2>/dev/null | base64 | tr -d '\\n'")
    return try { if (c == 0 && o.isNotEmpty()) Base64.decode(o, Base64.DEFAULT) else ByteArray(0) } catch (e: Exception) { ByteArray(0) }
}

suspend fun detectFs(file: String, off: Long): String {
    val b = readBytes(file, off, 2048)
    if (b.size < 1100) return "unknown"
    return when {
        b.str(1024, 2) == "H+" || b.str(1024, 2) == "HX" -> "hfsplus"
        b.str(1024, 2) == "BD" -> "hfs"
        b.str(32, 4) == "NXSB" -> "apfs"
        b.u(1080, 2, false) == 0xEF53L -> "ext4"
        b.str(3, 4) == "NTFS" -> "ntfs3"
        b.str(3, 5) == "EXFAT" -> "exfat"
        b.str(54, 3) == "FAT" || b.str(82, 5) == "FAT32" -> "vfat"
        else -> "unknown"
    }
}

suspend fun parsePartitions(file: String): List<Part> {
    val b = readBytes(file, 0, 65536)
    if (b.size < 1024) return emptyList()
    val raw = ArrayList<Triple<String, Long, Long>>()
    try {
        if (b.str(0, 2) == "ER") { // Apple Partition Map
            val bs = b.u(2, 2, true).toInt().coerceAtLeast(512)
            val n = b.u(bs + 4, 4, true).toInt().coerceAtMost(60)
            for (i in 0 until n) {
                val o = bs * (1 + i)
                if (o + 80 > b.size || b.str(o, 2) != "PM") break
                val type = b.str(o + 48, 32)
                if (type.startsWith("Apple_partition_map") || type == "Apple_Free" || type.startsWith("Apple_Driver")) continue
                raw += Triple("${b.str(o + 16, 32)} · $type", b.u(o + 8, 4, true) * bs, b.u(o + 12, 4, true) * bs)
            }
        } else if (b.str(512, 8) == "EFI PART") { // GPT
            val lba = b.u(512 + 72, 8, false).toInt()
            val n = b.u(512 + 80, 4, false).toInt().coerceAtMost(128)
            val sz = b.u(512 + 84, 4, false).toInt()
            for (i in 0 until n) {
                val o = lba * 512 + i * sz
                if (o + 128 > b.size) break
                if ((0 until 16).all { b[o + it].toInt() == 0 }) continue
                val first = b.u(o + 32, 8, false); val last = b.u(o + 40, 8, false)
                val name = String(b, o + 56, 72, Charsets.UTF_16LE).trimEnd('\u0000')
                raw += Triple("${name.ifEmpty { "Partition ${i + 1}" }} · ${GPT[b.guid(o)] ?: "GPT"}", first * 512, (last - first + 1) * 512)
            }
        } else if (b.u(510, 2, false) == 0xAA55L) { // MBR
            for (i in 0 until 4) {
                val o = 446 + 16 * i
                val t = b[o + 4].toInt() and 0xFF
                if (t == 0 || t == 0xEE) continue
                raw += Triple("Partition ${i + 1} · type 0x%02X".format(t), b.u(o + 8, 4, false) * 512, b.u(o + 12, 4, false) * 512)
            }
        }
    } catch (e: Exception) { return emptyList() }
    return raw.map { (l, off, size) -> Part(l, off, size, detectFs(file, off)) }
}

// ---------- Mounting ----------

/**
 * Filesystem order to try for an image. ISO 9660 and UDF are recognised from the volume descriptors:
 * Windows ISOs are UDF bridge images, so UDF is tried first; ISO 9660 can't show files over 4 GB.
 */
suspend fun fsOrderFor(file: String, offset: Long, fs: String): String {
    if (fs != "auto") return fs
    // An APFS container says "NXSB" 32 bytes in. Only the bundled apfs-fuse can read it.
    val start = readBytes(realPath(file), offset, 4096)
    if (start.size >= 36 && String(start, 32, 4, Charsets.ISO_8859_1) == "NXSB") return "apfs"
    val head = readBytes(realPath(file), offset + 32768, 16384)
    if (head.size < 2100) return "ext4 vfat exfat ntfs3 hfsplus hfs iso9660 udf"
    val iso = String(head, 1, 5, Charsets.ISO_8859_1) == "CD001"
    val udf = String(head, Charsets.ISO_8859_1).let { it.contains("NSR02") || it.contains("NSR03") }
    return when {
        udf -> if (Drivers.forTypes(listOf("udf")).isEmpty()) "udf iso9660" else "udf"
        iso -> "iso9660 udf ext4 vfat exfat ntfs3 hfsplus hfs"
        else -> "ext4 vfat exfat ntfs3 hfsplus hfs iso9660 udf"
    }
}

/**
 * Mounts one filesystem from an image. Order:
 *   1. kernel loop device + kernel filesystem driver (fastest)
 *   2. bundled FUSE driver on the loop device, if a loop device exists
 *   3. bundled FUSE driver on an imgview file, if the kernel has no loop device at all (no kernel support needed)
 * [length] is the byte length of the range (0 = to the end of the image).
 */
suspend fun mountImage(file: String, offset: Long, tag: String, ro: Boolean, fs: String, visible: Boolean, length: Long = 0L): Pair<Boolean, String> {
    var from = offset
    var size = length
    var want = fs
    if (want == "auto") {
        // "Whole image" of a partitioned disk has no file system at its start: take the volume worth opening.
        if (from == 0L && size == 0L && detectFs(realPath(file), 0L) == "unknown" &&
            !fsOrderFor(file, 0L, "auto").let { it.startsWith("udf") || it.startsWith("iso9660") }
        ) mainVolume(parsePartitions(file))?.let { from = it.offset; size = it.size }
        // A recognised file system is tried alone, so a failure is reported by the right driver.
        val found = detectFs(realPath(file), from)
        if (found != "unknown") want = found
    }
    return mountRange(file, from, tag, ro, want, visible, size)
}

/** The volume a person most likely means: a Mac one, else the biggest that is recognised (not the small EFI one). */
fun mainVolume(parts: List<Part>): Part? {
    val known = parts.filter { it.fs != "unknown" }
    return known.filter { it.fs == "hfsplus" || it.fs == "apfs" }.maxByOrNull { it.size } ?: known.maxByOrNull { it.size }
}

/**
 * Linux, and so the HFS+ writing driver, wants a spare copy of the volume header 1 KB before the end of the
 * device it mounts; the read-only driver doesn't look. Returns the byte length to give the loop device: the
 * volume's own size, writing the spare copy there if it is missing. [window] is the partition's length (0 = to the end).
 */
private suspend fun hfsForWriting(real: String, offset: Long, window: Long): Long {
    fun isHeader(b: ByteArray) = b.size >= 512 && b[0] == 'H'.code.toByte() && (b[1] == '+'.code.toByte() || b[1] == 'X'.code.toByte())
    val head = readBytes(real, offset + 1024, 512)
    if (!isHeader(head)) return window
    val fields = java.nio.ByteBuffer.wrap(head)
    val size = (fields.getInt(44).toLong() and 0xFFFFFFFFL) * fields.getInt(40)
    val room = if (window > 0) window else {
        val (_, out) = Root.run("blockdev --getsize64 ${q(real)} 2>/dev/null || stat -L -c %s ${q(real)}")
        (out.trim().toLongOrNull() ?: 0L) - offset
    }
    // A volume that doesn't fit its partition is damaged: leave it alone.
    if (size < 4096 || size % 512 != 0L || size > room) return window
    if (!isHeader(readBytes(real, offset + size - 1024, 512)) && listMounts().none { it.file == real }) {
        Root.run(
            "dd if=${q(real)} of=${q(real)} bs=512 skip=${(offset + 1024) / 512} seek=${(offset + size - 1024) / 512} " +
                "count=1 conv=notrunc 2>/dev/null; sync"
        )
    }
    return size
}

private suspend fun mountRange(file: String, offset: Long, tag: String, ro: Boolean, fs: String, visible: Boolean, length: Long): Pair<Boolean, String> {
    Locks.blocked(Locks.file(file))?.let { return false to it }
    val base = file.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_") + tag
    val root = if (visible) "/data/media/0/Mounted" else "/mnt/imgmount"
    val mp = "$root/$base"
    val view = "/mnt/imgview/$base"
    val bindCmd = if (visible) "for BT in $BIND_LIST; do [ -d \"\${BT%/Mounted}\" ] && mkdir -p \"\$BT/$base\" 2>/dev/null && mount --bind ${q(mp)} \"\$BT/$base\" 2>/dev/null; done" else ":"
    // Writable mounts: ext4 keeps its own permissions, so open up its top folder for other apps.
    val binds = if (visible && !ro) "chmod 0777 ${q(mp)} 2>/dev/null; $bindCmd" else bindCmd
    val types = fsOrderFor(file, offset, fs)
    val real = realPath(file)
    val imgview = "${Drivers.nativeDir}/${Drivers.IMGVIEW_LIB}"
    // Bundled FUSE driver, tried only after the kernel attempts. Source is the loop device if one was attached,
    // otherwise an imgview file that exposes the same byte range.
    // The writing driver goes first when writing was asked for; if it fails, the read-only one still opens the volume.
    val names = types.split(" ")
    // A journaled volume can only open read-only, so the writing driver has nothing to add there.
    val journaled = !ro && isJournaledHfs(real, offset) && Drivers.forTypes(listOf("hfsplus")).isNotEmpty()
    val writer = when {
        ro -> emptyList()
        "apfs" in names -> Drivers.forTypes(listOf("apfs-rw"))
        "hfsplus" in names && !journaled -> Drivers.forTypes(listOf("hfsplus-rw"))
        else -> emptyList()
    }
    val drivers = writer + Drivers.forTypes(names)
    // The loop device must end where the partition ends, not where the image does.
    val window = if (length > 0 || offset == 0L) length else parsePartitions(file).firstOrNull { it.offset == offset }?.size ?: 0L
    val span = if (writer.any { it.fs == "hfsplus-rw" }) hfsForWriting(real, offset, window) else window
    val attempts = drivers.joinToString("\n") { d ->
        val bin = "${Drivers.nativeDir}/${d.libName}"
        val lkl = d.libName == "liblklfuse.so"
        // The APFS code may quietly open a volume read-only (encryption, unsupported features). Find out.
        // The read-only HFS+ driver used although writing was asked for: pass on why. LAST ends with the writer's error.
        val fallback = if (ro || journaled || d.fs != "hfsplus") "" else if (writer.isEmpty())
            "NOTE='. Opened for READING ONLY: this build has no HFS+ writing driver (lklfuse)'"
            else "NOTE=\". Opened for READING ONLY because writing failed: @{LAST##*; }\""
        val probe = if (d.fs != "apfs-rw") fallback else
            "if ! touch ${q("$mp/.imgm_probe")} 2>/dev/null; then NOTE='. This volume only opened for reading (encrypted or an unsupported APFS feature)'; fi; rm -f ${q("$mp/.imgm_probe")}"
        """
        ${if (lkl) "setsid " else ""}${q(bin)} ${if (lkl) "-f " else ""}${d.args(ro)} ${if (visible) d.shared else ""} "@SRC" ${q(mp)} >/data/local/tmp/imgmounter.err 2>&1 ${if (lkl) "</dev/null & W=@!" else ""}
        # A driver can need a while to read a large volume, so keep looking for up to 15 seconds.
        # Only a FUSE entry counts: a leftover bind of the empty folder also shows up at this path.
        for I in @(seq 1 30); do grep -q ' ${mp} fuse' /proc/mounts && break; sleep 0.5; done
        # lklfuse mounts first and reads the volume afterwards. Listing it waits for that, and fails if it gave up.
        ${if (lkl) "timeout 60 ls ${q(mp)} >/dev/null 2>&1 && kill -0 @W 2>/dev/null &&" else ""}
        if grep -q ' ${mp} fuse' /proc/mounts; then
          NOTE=""
          ${probe}
          ${binds}
          echo "Mounted with the bundled ${d.title} driver at ${disp(mp)}@NOTE"
          exit 0
        fi
        ${if (lkl) "kill @W 2>/dev/null; sleep 1; umount -l ${q(mp)} 2>/dev/null" else ""}
        WHY=@(grep -v 'reboot:' /data/local/tmp/imgmounter.err 2>/dev/null | tail -n 5 | tr '\n' ' ')
        LAST="@LAST; the bundled ${d.title} driver could not mount it (@{WHY:-it gave no message})"
        """.trimIndent().replace("@", "$")
    }
    val userspace = if (drivers.isEmpty()) "" else """
        if [ -c /dev/fuse ]; then
          SRC=""
          if [ "@LOOPED" = 1 ]; then
            SRC=@DEV
          elif [ -x ${q(imgview)} ]; then
            mkdir -p ${q(view)}
            ${q(imgview)} ${if (ro) "ro" else "rw"} ${q(real)} $offset $span ${q(view)} >/dev/null 2>&1
            sleep 1
            [ -e ${q("$view/disk")} ] && SRC=${q("$view/disk")}
          fi
          if [ -n "@SRC" ]; then
{{ATTEMPTS}}
          fi
          umount ${q(view)} 2>/dev/null
          rmdir ${q(view)} 2>/dev/null
        else
          LAST="this phone has no FUSE device (/dev/fuse)"
        fi
    """.trimIndent().replace("@", "$").replace("{{ATTEMPTS}}", attempts)
    // Written with '@' for shell '$' so Kotlin doesn't read them as templates. Plain double quotes inside raw strings.
    val script = """
        DEV=@(losetup -f 2>/dev/null)
        # Mounting over an existing mount would report the old one, still read-only, as a success.
        if grep -F {{SPACED}} /proc/mounts | grep -qE '^/dev/block/loop| fuse'; then
          echo "Already mounted at {{SHOW}}. Unmount it in the Mounted tab first, then mount again."
          exit 1
        fi
        LOOPED=0
        if [ -n "@DEV" ]; then
          losetup {{RO}} {{OFF}} @DEV {{F}} 2>/dev/null && LOOPED=1
          [ "@LOOPED" = 0 ] && losetup {{OFF}} @DEV {{F}} 2>/dev/null && LOOPED=1
        fi
        mkdir -p {{MP}}
        chmod 777 {{ROOT}} 2>/dev/null
        CTX=",context=u:object_r:media_rw_data_file:s0"
        LAST="the kernel has no loop device"
        if [ "@LOOPED" = 1 ]; then
          LAST="no kernel filesystem type worked"
          for T in {{TYPES}}; do
            case "@T" in vfat|exfat|ntfs3|hfsplus|hfs|udf) X=",uid=1023,gid=1023{{UMASK}}" ;; iso9660) X=",uid=1023,gid=1023" ;; *) X="" ;; esac
            for E in "@CTX@X" "@CTX" "@X" ""; do
              OUT=@(mount -t @T -o {{OPT}}@E @DEV {{MP}} 2>&1) && {
                {{BINDS}}
                echo "Mounted at {{SHOW}}"
                exit 0
              }
              LAST="@T: @OUT"
            done
          done
        fi
{{USERSPACE}}
        if [ "@LOOPED" = 1 ]; then losetup -d @DEV 2>/dev/null; fi
        rmdir {{MP}} 2>/dev/null
        echo "Mount failed. @LAST"
        exit 1
    """.trimIndent().replace("@", "$")
        .replace("{{RO}}", if (ro) "-r" else "").replace("{{OFF}}", if (offset > 0 || span > 0) "-o $offset" + (if (span > 0) " -S $span" else "") else "")
        .replace("{{OPT}}", if (ro) "ro" else "rw").replace("{{F}}", q(real))
        .replace("{{SPACED}}", q(" $mp ")).replace("{{MP}}", q(mp)).replace("{{ROOT}}", q(root)).replace("{{TYPES}}", types).replace("{{SHOW}}", disp(mp)).replace("{{BINDS}}", binds)
        .replace("{{USERSPACE}}", userspace).replace("{{UMASK}}", if (visible) ",umask=0000" else "")
    val (c, o) = Root.run(ns(script))
    var message = o.lines().lastOrNull().orEmpty()
    if (c == 0 && !ro && isJournaledHfs(real, offset)) message += ". This volume is journaled, so it opened for reading only. " +
        "To write to it, turn journaling off on a Mac: diskutil disableJournal /Volumes/NAME"
    mountsChanged.intValue++
    return (c == 0) to message
}

/** Linux only writes to HFS+ without a journal. The flag is bit 13 of the volume header's attributes. */
private suspend fun isJournaledHfs(file: String, offset: Long): Boolean {
    if (detectFs(file, offset) != "hfsplus") return false
    val header = readBytes(file, offset + 1024, 8)
    return header.size >= 8 && header[6].toInt() and 0x20 != 0
}

/** Goes up after every mount or unmount, from any screen, so the Mounted list is read again. */
val mountsChanged = androidx.compose.runtime.mutableIntStateOf(0)

suspend fun unmountImage(m: Mount): String {
    val nm = m.mp.substringAfterLast('/')
    val s = "for BT in $BIND_LIST; do umount -l \"\$BT/$nm\" 2>/dev/null; done; " +
        "umount ${q(m.mp)} || umount -l ${q(m.mp)}; " +
        // Remove any further copies stacked on the same folder.
        "for i in 1 2 3 4 5 6; do grep -qF ${q(" " + m.mp + " ")} /proc/mounts || break; umount -l ${q(m.mp)} || break; done; " +
        "umount -l ${q("/mnt/imgview/$nm")} 2>/dev/null; rmdir ${q("/mnt/imgview/$nm")} 2>/dev/null; losetup -d ${m.dev} 2>/dev/null; rmdir ${q(m.mp)}; " +
        "i=0; while pgrep -f ${q("liblklfuse[.]so .*/" + nm + "\$")} >/dev/null 2>&1; do " +
        "i=\$((i+1)); [ \$i -gt 120 ] && { echo 'Still writing to the volume. Wait before unplugging it'; exit 1; }; sleep 0.5; done; " +
        "sync; echo done"
    val (_, o) = Root.run(ns(s))
    mountsChanged.intValue++
    return if (o.endsWith("done")) "Unmounted ${disp(m.mp)}" else o
}

suspend fun listMounts(): List<Mount> {
    val s = ("grep -E ' (/data/media/0/Mounted|/mnt/imgmount)/' /proc/mounts | while read d m f o r; do " +
        "n=@{d##*/}; echo \"@d|@m|@f|@(cat /sys/block/@n/loop/backing_file 2>/dev/null)|@(cat /sys/block/@n/loop/offset 2>/dev/null)\"; done").replace("@", "$")
    val (_, o) = Root.run(ns(s))
    return o.lines().mapNotNull {
        val p = it.split("|")
        if (p.size >= 4) Mount(p[0], p[1], p[2], p[3], p.getOrNull(4)?.trim()?.toLongOrNull() ?: 0L) else null
    }.distinctBy { it.mp } // A bind onto another view of the same folder can stack a second entry on one mount point.
}

/** Fallback for filesystems the kernel can't mount (HFS+): extract with bundled 7-Zip (handles GPT/APM wrappers). */
suspend fun extract7z(bin: String, file: String, name: String, root: String = "/sdcard/Extracted"): Pair<Boolean, String> {
    val out = extractDir(name, root)
    val script = """
        B={{BIN}}; IMG={{IMG}}; OUT={{OUT}}
        [ -e "@B" ] || { echo "7-Zip is not bundled in this build (its download step failed in GitHub)"; exit 1; }
        X="@B"
        "@X" i >/dev/null 2>&1 || { cp "@B" /data/local/tmp/7zz 2>/dev/null && chmod 755 /data/local/tmp/7zz && X=/data/local/tmp/7zz; }
        "@X" i >/dev/null 2>&1 || { echo "7-Zip can't run on this device"; exit 1; }
        mkdir -p "@OUT"
        base=@(du -sk "@OUT" 2>/dev/null | cut -f1)
        ( while sleep 1; do k=@(du -sk "@OUT" 2>/dev/null | cut -f1); echo "AT @((@{k:-0} - @{base:-0}))"; done ) & P=@!
        trap "kill @P 2>/dev/null" EXIT
        T=@("@X" l -slt "@IMG" 2>/dev/null | grep -m1 '^Type = ' | cut -d' ' -f3 | tr a-z A-Z)
        case "@T" in
          GPT|APM|MBR)
            P="@OUT/.parts"; mkdir -p "@P"
            "@X" x -y -bb1 -bsp1 -o"@P" "@IMG" 2>&1
            for f in "@P"/*; do
              [ -f "@f" ] || continue
              n=@{f##*/}; mkdir -p "@OUT/@{n%.*}"
              "@X" x -y -bb1 -bsp1 -o"@OUT/@{n%.*}" "@f" 2>&1
            done
            rm -rf "@P" ;;
          XAR) "@X" x -txar -y -bb1 -bsp1 -o"@OUT" "@IMG" 2>&1 ;;
          *) "@X" x -y -bb1 -bsp1 -o"@OUT" "@IMG" 2>&1 ;;
        esac
        N=@(find "@OUT" -type f | wc -l)
        if [ "@N" -gt 0 ]; then echo "Extracted @N files to @OUT"; else echo "Nothing could be extracted (type: @T). It may be encrypted or unsupported."; exit 1; fi
    """.trimIndent().replace("@", "$")
        .replace("{{BIN}}", q(bin)).replace("{{IMG}}", q(file)).replace("{{OUT}}", q(out))
    val percent = Regex("^(\\d{1,3})%")
    val (c, o) = Root.stream("sh -c " + q(script)) { line ->
        if (line.startsWith("AT ")) {
            line.substring(3).trim().toLongOrNull()?.let { if (it >= 0) Live.bytes(it * 1024) }
            return@stream true
        }
        val pct = percent.find(line)
        if (pct != null) Operation.fraction = pct.groupValues[1].toInt() / 100f
        val name = if (line.startsWith("- ")) line.drop(2) else if (pct != null && " - " in line) line.substringAfter(" - ") else null
        if (name != null) Live.add(name)
        pct != null || name != null
    }
    return (c == 0) to o.lines().lastOrNull().orEmpty()
}
