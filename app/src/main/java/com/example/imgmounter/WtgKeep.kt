package com.example.imgmounter

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

// Installs Windows onto a disk that already has it, without partitioning or formatting: the old system
// folders move into Windows.old, the new image is applied beside them and the boot files are rewritten.

private const val ESP_TYPE = "c12a7328-f81f-11d2-ba4b-00a0c93ec93b"
private const val DATA_TYPE = "ebd0a0a2-b9e5-4433-87c0-68b6b72699c7"

/** An NTFS partition that may hold Windows, and how a BCD names it. */
data class WinPart(val lba: Long, val sectors: Long, val bcd: String)

/** The boot partition of an existing disk and the partitions Windows may be on, largest first. */
data class KeepTarget(
    val mbr: Boolean, val bootLba: Long, val bootSectors: Long, val bootNtfs: Boolean,
    val bcdDisk: String, val bcdBoot: String, val windows: List<WinPart>
)

/** Reads the partition table in [head], the first MiB of a disk with 512-byte sectors. */
fun findWindowsPartitions(head: ByteArray): KeepTarget {
    fun no(why: String): Nothing = throw IOException(why)
    if (head.size < 1024) no("The disk can't be read")
    val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
    fun u32(at: Int) = b.getInt(at).toLong() and 0xFFFFFFFFL
    if (String(head, 512, 8, Charsets.US_ASCII) == "EFI PART") {
        val first = b.getLong(512 + 72)
        val count = b.getInt(512 + 80)
        val size = b.getInt(512 + 84)
        if (first < 2 || count !in 1..1024 || size !in 128..4096 || first * 512 + count.toLong() * size > head.size)
            no("This partition table can't be read")
        val entries = (0 until count).map { (first * 512).toInt() + it * size }
        fun sectors(at: Int) = b.getLong(at + 40) - b.getLong(at + 32) + 1
        val boot = entries.firstOrNull { gptGuid(head, it) == ESP_TYPE } ?: no("This disk has no EFI partition")
        val windows = entries.filter { gptGuid(head, it) == DATA_TYPE }.sortedByDescending { sectors(it) }
            .map { WinPart(b.getLong(it + 32), sectors(it), gptGuid(head, it + 16)) }
        if (windows.isEmpty()) no("This disk has no Windows partition")
        return KeepTarget(false, b.getLong(boot + 32), sectors(boot), false,
            gptGuid(head, 512 + 56), gptGuid(head, boot + 16), windows)
    }
    if (head[510] != 0x55.toByte() || head[511] != 0xAA.toByte()) no("This disk has no partition table")
    val entries = (0..3).map { 446 + it * 16 }
    fun type(at: Int) = head[at + 4].toInt() and 0xFF
    // Active and either FAT32 (this app's disks) or NTFS (disks Windows set up, with or without "System Reserved").
    val boot = entries.firstOrNull { head[it] == 0x80.toByte() && type(it) in listOf(0x07, 0x0B, 0x0C) }
        ?: no("This disk has no active boot partition, so it doesn't start in Legacy BIOS")
    val windows = entries.filter { type(it) == 0x07 }.sortedByDescending { u32(it + 12) }
        .map { WinPart(u32(it + 8), u32(it + 12), (u32(it + 8) * 512).toString()) }
    if (windows.isEmpty()) no("This disk has no Windows partition")
    val signature = u32(440)
    if (signature == 0L) no("This disk has no MBR signature")
    return KeepTarget(true, u32(boot + 8), u32(boot + 12), type(boot) == 0x07,
        "mbr:" + signature.toString(16), (u32(boot + 8) * 512).toString(), windows)
}

/** Installs image [index] of [chosen] onto the USB drive [usb], or else the .img [image], keeping its files. */
suspend fun keepInstall(cacheDir: File, chosen: String, index: Int, image: String, usb: UsbBlock?, portableMode: Boolean, force: Boolean): String {
    val dir = Drivers.nativeDir
    listOfNotNull("libwimlib.so", "libmkbcd.so", "libntfsfix.so".takeIf { force }).firstOrNull { !File(dir, it).exists() }
        ?.let { return "This build doesn't include $it. Check the driver build log." }
    val source: String
    var wim: Udf.Range? = null
    val target: KeepTarget
    try {
        source = if (!File(chosen).isDirectory) chosen else withContext(Dispatchers.IO) { wimInFolder(File(chosen))?.path }
            ?: return "No install.wim or install.esd in that folder (split install.swm files aren't supported)"
        if (source.endsWith(".iso", ignoreCase = true)) wim = withContext(Dispatchers.IO) {
            Udf.find(File(source), "sources/install.wim") ?: Udf.find(File(source), "sources/install.esd")
        } ?: return "No install.wim or install.esd found in the ISO"
        if (usb == null) withContext(Dispatchers.IO) { imageProblem(File(image), File(source)) }?.let { return it }
        Operation.begin("Installing…", "Check the disk", "Apply Windows and boot files")
        val head = withContext(Dispatchers.IO) {
            if (usb == null) ByteArray(1 shl 20).also { bytes ->
                File(image).inputStream().use { java.io.DataInputStream(it).readFully(bytes) }
            } else {
                // The app creates the file first, so it can still read it after root has filled it.
                val copy = File(cacheDir, "disk-head").apply { writeBytes(ByteArray(0)) }
                val (code, out) = Root.run(ns("dd if=${q(usb.path)} of=${q(copy.path)} bs=1048576 count=1 2>&1"))
                if (code != 0) throw IOException("Could not read the drive: ${out.takeLast(200)}")
                copy.readBytes().also { copy.delete() }
            }
        }
        target = findWindowsPartitions(head)
    } catch (e: IOException) {
        return e.message ?: "Could not read the disk or the Windows source"
    }

    val real = usb?.path ?: realPath(image)
    val portableFile = File(cacheDir, "portable.xml").apply { writeText(portableXml()) }
    val inUse = if (usb == null) """
        [ -f "@IMG" ] || fail 'The image is gone'
        [ -z "@(losetup -j "@IMG" 2>/dev/null)" ] || fail 'The image is mounted. Unmount it first'
        grep -qxF "@IMG" /config/usb_gadget/*/functions/mass_storage*/lun*/file 2>/dev/null && fail 'The image is shared over USB. Stop sharing it first'
    """.trimIndent() else """
        N={{NAME}}
        case "@(readlink -f /sys/block/@N)" in */usb*) ;; *) fail 'The USB drive is gone. Reconnect it and tap Refresh' ;; esac
        [ "@(cat /sys/block/@N/size)" = {{SECTORS}} ] || fail 'A different drive is connected now. Tap Refresh'
        for d in /sys/block/@N /sys/block/@N/@N*; do
          [ -f @d/dev ] || continue
          v=@(tr : , < @d/dev)
          sm unmount public:@v >/dev/null 2>&1
          umount /dev/block/@{d##*/} 2>/dev/null
          grep -qE "(vold/public:@v|/dev/block/@{d##*/}) " /proc/mounts && fail 'Android is still using the drive. Close apps that use it and try again'
        done
        [ -f "@SRC" ] || fail 'The Windows source is on this drive. Copy it to the phone first'
    """.trimIndent()

    // '@' stands for the shell's '$'.
    val script = """
        fail() { echo "@1"; exit 1; }
        IMG={{IMG}}; SRC={{SRC}}; T=/mnt/imgmount/.direct; E=""; W=""; S=""; X=""; OLD=""; EBCD=""; BBCD=""
        NTFSBOOT={{NTFSBOOT}}; BP=""; WOFF=""; WLEN=""; WID=""; SEP=""; FORCE={{FORCE}}
        # Android's umount also frees the loop device, and the next attach would take it. So a partition is
        # attached each time it is mounted, and its device is forgotten as soon as it is closed.
        attach() {
          d=@(losetup -f)
          losetup -o @1 -S @2 @d "@IMG" 2>/dev/null || losetup -o @1 --sizelimit @2 @d "@IMG" || return 1
          [ "@(blockdev --getsize64 @d)" = "@2" ] || { losetup -d @d; return 1; }
          D=@d
        }
        openwin() { [ -n "@W" ] || { attach "@WOFF" "@WLEN" && W=@D; }; }
        closewin() { [ -z "@W" ] || losetup -d @W 2>/dev/null; W=""; }
        mountwin() { openwin && { mount -t ntfs3 @W @T/win 2>/dev/null || {{BIN}}/libntfs3g.so @W @T/win; }; }
        unmountwin() {
          umount @T/win || return 1
          for i in @(seq 120); do pidof libntfs3g.so >/dev/null || break; sleep 1; done
          sync
          closewin
        }
        mountboot() {
          [ -n "@E" ] || { attach {{EOFF}} {{ELEN}} && E=@D; } || return 1
          [ -z "@FORCE" ] || [ -z "@NTFSBOOT" ] || {{BIN}}/libntfsfix.so @E >/dev/null 2>&1
          if [ -z "@NTFSBOOT" ]; then mount -t vfat @E @T/esp
          else mount -t ntfs3 @E @T/esp 2>/dev/null || {{BIN}}/libntfs3g.so @E @T/esp; fi
        }
        # Makes a partition writable that Windows left in Fast Startup or hibernation: its journal is reset and
        # the saved session deleted. Two rounds, because a hibernated disk needs its file gone before the reset.
        forcewin() {
          for round in 1 2; do
            openwin || return 1
            {{BIN}}/libntfsfix.so @W >/dev/null 2>&1
            if {{BIN}}/libntfs3g.so -o remove_hiberfile @W @T/win >/dev/null 2>&1; then
              ok=""; touch @T/win/.imgmounter 2>/dev/null && rm @T/win/.imgmounter && ok=1
              unmountwin || return 1
              [ -z "@ok" ] || return 0
            fi
          done
          return 1
        }
        unmountboot() {
          umount @T/esp || return 1
          losetup -d @E 2>/dev/null; E=""
        }
        # The entry of folder @1 called @2, whatever its capitals.
        entry() { find "@1" -mindepth 1 -maxdepth 1 -iname "@2" 2>/dev/null | head -n 1; }
        restore() {
          grep -q " @T/win " /proc/mounts || mountwin
          [ -d "@T/win/@OLD" ] || { echo "Could not put the old Windows back. Its files are in the @OLD folder on the disk"; return; }
          bad=""
          for f in "@T/win/@OLD"/*; do
            [ -e "@f" ] || [ -L "@f" ] || continue
            name="@{f##*/}"
            new="@(entry "@T/win" "@name")"
            [ -z "@new" ] || rm -rf "@new"
            mv "@f" "@T/win/@name" || bad=1
          done
          if [ -z "@bad" ]; then rmdir "@T/win/@OLD"; echo 'The old Windows was put back'
          else echo "Could not put everything back. The rest is in the @OLD folder on the disk"; fi
          [ -z "@EBCD" ] || cp "@EBCD.old" "@EBCD"
          [ -z "@BBCD" ] || cp "@BBCD.old" "@BBCD"
        }
        cleanup() {
          [ -z "@OLD" ] || restore
          umount @T/win 2>/dev/null; umount @T/esp 2>/dev/null
          [ -n "@E" ] && losetup -d @E 2>/dev/null; [ -n "@W" ] && losetup -d @W 2>/dev/null; [ -n "@S" ] && losetup -d @S 2>/dev/null; [ -n "@X" ] && rm -f "@X"; rm -f @T/source.iso
          rmdir @T/win @T/esp @T 2>/dev/null
        }
        trap cleanup EXIT
        mkdir -p @T/win @T/esp
{{INUSE}}
        # Opened before anything on the disk changes.
{{OPENISO}}
        # Look through the NTFS partitions, largest first, for the one with Windows on it.
        locked=""
        for c in {{CANDIDATES}}; do
          off=@{c%%:*}; rest=@{c#*:}; len=@{rest%%:*}
          attach @off @len || continue
          W=@D
          if [ "@(dd if=@W bs=1 skip=3 count=8 2>/dev/null)" = "-FVE-FS-" ]; then locked=1
          elif mount -t ntfs3 -o ro @W @T/win 2>/dev/null || {{BIN}}/libntfs3g.so -o ro @W @T/win; then
            sys="@(entry "@T/win" Windows)"
            [ -z "@sys" ] || [ -z "@(entry "@sys" System32)" ] || { WOFF=@off; WLEN=@len; WID=@{rest#*:}; }
            unmountwin || fail 'Could not close a partition after reading it'
          fi
          closewin
          [ -z "@WOFF" ] || break
        done
        if [ -z "@WOFF" ]; then
          [ -z "@locked" ] || fail 'A partition is locked with BitLocker. Turn BitLocker off on the PC first'
          fail 'There is no Windows on this disk to keep'
        fi
        # On many MBR disks Windows starts from its own partition; otherwise the boot partition is opened too.
        if [ "@WOFF" != {{EOFF}} ]; then SEP=1; BP=@T/esp; else BP=@T/win; fi
        if [ -n "@FORCE" ]; then
          echo "Discarding the saved Windows session"
          forcewin || fail 'Could not force the Windows partition open. It may be damaged: check it on a PC with chkdsk /f'
        fi
        mountwin || fail 'Could not open the Windows partition. If the PC did not shut down fully, start it and shut it down with Shift held'
        if [ -n "@NTFSBOOT" ]; then
          [ -z "@SEP" ] || mountboot || fail 'Could not open the boot partition'
          [ -n "@(entry "@BP" bootmgr)" ] || fail 'The active partition has no bootmgr, so Windows does not start from it'
          [ -z "@SEP" ] || unmountboot || fail 'Could not close the boot partition'
        fi
        hib="@(entry "@T/win" hiberfil.sys)"
        [ -z "@hib" ] || [ -n "@FORCE" ] || [ "@(head -c 4 "@hib" | tr A-Z a-z)" != hibr ] || fail 'Windows on this disk is hibernated. Shut it down fully on the PC, or tick Force'
        touch @T/win/.imgmounter 2>/dev/null && rm @T/win/.imgmounter || fail 'Windows did not shut this disk down fully (Fast Startup or hibernation). Shut it down fully on the PC, or tick Force'
        free=@(stat -f -c %a @T/win); block=@(stat -f -c %S @T/win)
        [ @((free / (1048576 / block))) -ge 20480 ] || fail 'Keeping the old Windows needs at least 20 GB free on the Windows partition'
        name=Windows.old; n=1
        while [ -n "@(entry "@T/win" "@name")" ]; do name=Windows.old.@n; n=@((n+1)); done
        mkdir "@T/win/@name" || fail 'Could not create the folder for the old Windows'
        OLD="@name"
        echo "Moving the old Windows into @OLD"
        for part in Windows "Program Files" "Program Files (x86)" "Program Files (Arm)" ProgramData Users PerfLogs inetpub "Documents and Settings"; do
          found="@(entry "@T/win" "@part")"
          if [ -n "@found" ] || [ -L "@T/win/@part" ]; then
            [ -n "@found" ] || found="@T/win/@part"
            mv "@found" "@T/win/@OLD/" || fail "Could not move @part"
          fi
        done
        # Applying onto NTFS stops if a name is already taken, so whatever else the image has at its top
        # level (Recovery, the recycle bin and the like, depending on the image) moves into the old folder too.
        {{BIN}}/libwimlib.so dir "@SRC" {{INDEX}} 2>/dev/null | grep -E '^/[^/]+@' > @T/roots
        [ -s @T/roots ] || fail 'Could not list the files in the Windows image'
        while IFS= read -r line; do
          part="@{line#/}"
          found="@(entry "@T/win" "@part")"
          [ -n "@found" ] || [ -L "@T/win/@part" ] || continue
          [ -n "@found" ] || found="@T/win/@part"
          echo "Also moving @part"
          mv "@found" "@T/win/@OLD/" || { rm -f @T/roots; fail "Could not move @part"; }
        done < @T/roots
        rm -f @T/roots
        unmountwin || fail 'Could not finish moving the old files'
        openwin || fail 'No usable loop device for the Windows partition'
        {{BIN}}/libwimlib.so apply "@SRC" {{INDEX}} @W 2>&1 || fail 'Applying failed'
        mountwin || fail 'Could not open the new Windows'
        # A FAT32 boot partition is always separate.
        [ -z "@SEP" ] || mountboot || fail 'Could not open the boot partition'
        if [ -n "@NTFSBOOT" ]; then
          # Legacy BIOS only: the existing boot sector on this NTFS partition loads bootmgr.
          [ -f @T/win/Windows/Boot/PCAT/bootmgr ] || fail 'This Windows image has no Legacy BIOS boot files. Use a 64-bit x86 Windows ISO'
          boot="@(entry "@BP" Boot)"
          [ -n "@boot" ] || { boot="@BP/Boot"; mkdir "@boot" || fail 'Could not create the Boot folder'; }
          bcd="@(entry "@boot" BCD)"; [ -n "@bcd" ] || bcd="@boot/BCD"
          if [ -f "@bcd" ]; then cp "@bcd" "@bcd.old" || fail 'Could not back up the boot menu'; BBCD="@bcd"; fi
          mgr="@(entry "@BP" bootmgr)"
          cp @T/win/Windows/Boot/PCAT/bootmgr "@BP/bootmgr.new" && mv -f "@BP/bootmgr.new" "@mgr" &&
            cp -r @T/win/Windows/Boot/Fonts "@boot/" || fail 'Could not copy the BIOS boot files'
          rm -f "@bcd"
          {{BIN}}/libmkbcd.so "@bcd" {{DISK}} {{EGUID}} "@WID" bios || fail 'Could not create the BIOS BCD'
        else
          [ -f @T/win/Windows/Boot/EFI/bootmgfw.efi ] || fail 'bootmgfw.efi is missing from this Windows image'
          M=@T/esp/EFI/Microsoft/Boot
          mkdir -p @T/esp/EFI/Boot @M
          if [ -f @M/BCD ]; then cp @M/BCD @M/BCD.old || fail 'Could not back up the boot menu'; EBCD=@M/BCD; fi
          cp @T/win/Windows/Boot/EFI/bootmgfw.efi @T/esp/EFI/Boot/bootx64.efi && cp @T/win/Windows/Boot/EFI/bootmgfw.efi @M/ &&
            cp -r @T/win/Windows/Boot/Fonts @M/ || fail 'Could not copy boot files'
          rm -f @M/BCD
          {{BIN}}/libmkbcd.so @M/BCD {{DISK}} {{EGUID}} "@WID" || fail 'Could not create the BCD'
          if [ -n "{{BIOS}}" ]; then
            if [ -f @T/win/Windows/Boot/PCAT/bootmgr ]; then
              mkdir -p @T/esp/Boot
              if [ -f @T/esp/Boot/BCD ]; then cp @T/esp/Boot/BCD @T/esp/Boot/BCD.old || fail 'Could not back up the BIOS boot menu'; BBCD=@T/esp/Boot/BCD; fi
              cp @T/win/Windows/Boot/PCAT/bootmgr @T/esp/bootmgr && cp -r @T/win/Windows/Boot/Fonts @T/esp/Boot/ || fail 'Could not copy the BIOS boot files'
              rm -f @T/esp/Boot/BCD
              {{BIN}}/libmkbcd.so @T/esp/Boot/BCD {{DISK}} {{EGUID}} "@WID" bios || fail 'Could not create the BIOS BCD'
            else echo NOBIOS; fi
          fi
        fi
        if [ -n "{{PORTABLEON}}" ]; then
          mkdir -p @T/win/Windows/Panther
          if [ -e @T/win/Windows/Panther/unattend.xml ]; then echo NOPORTABLE
          else cp {{PORTABLE}} @T/win/Windows/Panther/unattend.xml || fail 'Could not write the portable-mode settings'; fi
        fi
        echo "KEPT @OLD"
        OLD=""
        [ -z "@SEP" ] || unmountboot || fail 'Could not finish writing the boot partition'
        unmountwin || fail 'Could not finish writing the Windows partition'
        sync; blockdev --flushbufs "@IMG" 2>/dev/null
        echo DONE
    """.trimIndent().replace("{{INUSE}}", inUse).replace("{{OPENISO}}", OPEN_ISO).replace("@", "$")
        .replace("{{NAME}}", usb?.name ?: "").replace("{{SECTORS}}", usb?.sectors?.toString() ?: "")
        .replace("{{IMG}}", q(real)).replace("{{SRC}}", q(realPath(source))).replace("{{BIN}}", q(dir))
        .replace("{{PORTABLEON}}", if (portableMode) "1" else "").replace("{{PORTABLE}}", q(portableFile.path))
        .replace("{{BIOS}}", if (target.mbr) "1" else "").replace("{{FORCE}}", if (force) "1" else "").replace("{{NTFSBOOT}}", if (target.bootNtfs) "1" else "")
        .replace("{{CANDIDATES}}", target.windows.joinToString(" ") { "${it.lba * 512}:${it.sectors * 512}:${it.bcd}" }).replace("{{INDEX}}", index.toString())
        .replace("{{EOFF}}", (target.bootLba * 512).toString()).replace("{{ELEN}}", (target.bootSectors * 512).toString())
        .replace("{{SOFF}}", (wim?.offset ?: 0).toString()).replace("{{SLEN}}", wim?.length?.toString() ?: "")
        .replace("{{SBLOCK}}", ((wim?.offset ?: 0) / 2048).toString()).replace("{{SCOUNT}}", ((wim?.length ?: 0) / 2048).toString())
        .replace("{{DISK}}", target.bcdDisk).replace("{{EGUID}}", target.bcdBoot)

    Operation.at(1, "Moving the old Windows and applying the new one")
    val progress = Regex("^([^:]+): .*\\((\\d{1,3})%\\)")
    val (code, out) = Root.stream(ns(script)) { line ->
        val m = progress.find(line)
        if (m != null) Operation.at(1, line.removeSuffix(" done"), m.groupValues[2].toInt() / 100f)
        m != null
    }
    withContext(Dispatchers.IO) { portableFile.delete() }
    if (code != 0) {
        // wimlib names the file it stopped on in an [ERROR] line above its closing summary.
        val lines = out.lines()
        return (lines.filter { "[ERROR]" in it }.take(3) + lines.takeLast(4)).distinct().joinToString("\n").ifBlank { "Install failed" }
    }
    val old = out.lines().lastOrNull { it.startsWith("KEPT ") }?.removePrefix("KEPT ") ?: "Windows.old"
    val modes = if (target.bootNtfs) "Legacy BIOS only" else if (target.mbr && "NOBIOS" !in out) "UEFI or Legacy BIOS" else "UEFI only"
    val note = if ("NOPORTABLE" in out) " This image has its own unattend.xml, so portable mode wasn't set." else ""
    return "Windows applied ($modes). The old system is in the $old folder. Its programs and accounts don't carry over, " +
        "but your files are in $old\\Users.$note"
}
