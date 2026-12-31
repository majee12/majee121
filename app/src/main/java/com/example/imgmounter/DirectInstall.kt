package com.example.imgmounter

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID

/** A GUID stored in GPT's mixed-endian form, as text. */
internal fun gptGuid(b: ByteArray, at: Int): String {
    val o = intArrayOf(3, 2, 1, 0, 5, 4, 7, 6, 8, 9, 10, 11, 12, 13, 14, 15)
    val bytes = ByteArray(16) { b[at + o[it]] }
    val bb = ByteBuffer.wrap(bytes)
    return UUID(bb.long, bb.long).toString()
}

/** A USB disk the kernel sees, such as one on an OTG adapter. [sectors] are 512 bytes. */
data class UsbBlock(val name: String, val sectors: Long, val model: String) {
    val path get() = "/dev/block/$name"
    val title get() = "${model.ifBlank { "USB drive" }} · ${human(sectors * 512)} ($name)"
}

/**
 * Disks attached over USB. The phone's own storage also shows up as sda, sdb and so on, so only disks
 * whose sysfs path goes through a USB controller are ever listed.
 */
suspend fun usbBlocks(): List<UsbBlock> {
    // A drive can be left without its kernel driver, for example after an app that took it over was closed.
    // Restarting the driver brings the disk back without unplugging. A drive in use has a driver and is left alone.
    val script = """
        new=
        for i in /sys/bus/usb/devices/*:*; do
          [ "@(cat @i/bInterfaceClass 2>/dev/null)" = 08 ] && [ ! -e @i/driver ] || continue
          for d in usb-storage uas; do
            echo "@{i##*/}" 2>/dev/null > /sys/bus/usb/drivers/@d/bind && { new=1; break; }
          done
        done
        [ -n "@new" ] && sleep 3
        for s in /sys/block/sd*; do
          case "@(readlink -f @s)" in */usb*)
            [ "@(cat @s/queue/logical_block_size)" = 512 ] && echo "@{s##*/}|@(cat @s/size)|@(cat @s/device/vendor) @(cat @s/device/model)" ;;
          esac
        done
    """.trimIndent().replace("@", "$")
    val (_, out) = Root.run(ns(script))
    return out.lines().mapNotNull {
        val p = it.split("|")
        val sectors = p.getOrNull(1)?.trim()?.toLongOrNull() ?: 0L
        if (p.size == 3 && sectors > 0 && p[0].matches(Regex("sd[a-z]+"))) UsbBlock(p[0], sectors, p[2].trim()) else null
    }
}

/** Why [usbBlocks] found nothing, in words for the person holding the phone. */
suspend fun usbProblem(): String {
    val script = """
        for i in /sys/bus/usb/devices/*:*; do
          [ "@(cat @i/bInterfaceClass 2>/dev/null)" = 08 ] || continue
          d=@(readlink @i/driver 2>/dev/null)
          echo "IF|@{d##*/}"
        done
        for s in /sys/block/sd*; do
          case "@(readlink -f @s)" in */usb*) echo "BLK|@(cat @s/queue/logical_block_size)|@(cat @s/size)" ;; esac
        done
    """.trimIndent().replace("@", "$")
    val (_, out) = Root.run(ns(script))
    val found = out.lines().map { it.split("|") }
    val drivers = found.filter { it[0] == "IF" }.map { it.getOrElse(1) { "" } }
    val disks = found.filter { it[0] == "BLK" && it.size == 3 }
    return when {
        disks.any { it[2] == "0" } -> "The USB adapter or reader is connected but reports no storage. Check the card or drive in it."
        disks.any { it[1] != "512" } -> "This drive uses 4K sectors, which isn't supported. Use a different drive."
        drivers.isEmpty() -> "The phone doesn't detect a USB drive. Reseat the drive and OTG adapter, and turn on OTG in the phone's settings if it has that switch."
        "usbfs" in drivers -> "Another app or flashing screen is holding the drive. Close it, then unplug the drive and plug it in again."
        drivers.any { it.isEmpty() } -> "The drive is detected, but the phone's USB storage driver won't start. Unplug it and plug it in again."
        else -> "The drive is detected, but the phone hasn't made a disk for it yet. Unplug it and plug it in again."
    }
}

/**
 * Applies Windows straight into a new virtual disk, or onto a USB drive, the way Dism++ does, so the PC never sees Setup's installer.
 * Only ever writes to the new image file or the chosen USB drive, through size-limited loop devices.
 */
/**
 * Shell step that turns SRC from an ISO into the Windows image inside it, for both kinds of install.
 * '@' stands for the shell's '$'. Uses fail, T, S and X; the caller's cleanup frees S, X and T/source.iso.
 */
internal val OPEN_ISO = """
        if [ -n "{{SLEN}}" ]; then
          # A short link, in case losetup can't cope with a very long ISO name.
          ln -sf "@SRC" @T/source.iso
          # The loop device can be busy, so try fresh ones. The last attempts leave out the size limit:
          # the device then runs to the end of the ISO, which wimlib doesn't mind.
          LERR=""
          for try in 1 2 3 4 5 6; do
            S=@(losetup -f)
            if [ @try -le 4 ]; then
              LERR=@(losetup -r -o {{SOFF}} -S {{SLEN}} @S @T/source.iso 2>&1) && [ "@(blockdev --getsize64 @S)" = "{{SLEN}}" ] && break
            else
              LERR=@(losetup -r -o {{SOFF}} @S @T/source.iso 2>&1) && break
            fi
            S=""; sleep 1
          done
          if [ -n "@S" ]; then SRC=@S
          else
            # No loop device: copy the Windows image out of the ISO instead. It is deleted afterwards.
            X=/data/local/tmp/imgmounter-install.wim
            echo "Copying the Windows image out of the ISO"
            { dd if="@SRC" of="@X" bs=1M iflag=skip_bytes,count_bytes skip={{SOFF}} count={{SLEN}} 2>/dev/null ||
              DERR=@(dd if="@SRC" of="@X" bs=2048 skip={{SBLOCK}} count={{SCOUNT}} 2>&1); } &&
              [ "@(stat -c %s "@X")" = "{{SLEN}}" ] ||
              fail "Could not get the Windows image out of the ISO. It needs {{SMB}} MB free on the phone. Loop: @LERR. Copy: @DERR"
            SRC="@X"
          fi
        fi
        [ -e "@SRC" ] || fail 'No install.wim or install.esd found'
""".trimIndent()

/** install.wim or install.esd inside an extracted Windows ISO folder, matching names in any case. */
internal fun wimInFolder(dir: File): File? {
    fun child(d: File, name: String) = d.listFiles()?.firstOrNull { it.name.equals(name, ignoreCase = true) }
    val sources = child(dir, "sources") ?: dir
    return child(sources, "install.wim") ?: child(sources, "install.esd")
}

/** Why [file] can't be used as the disk to install into, or null when it can. */
fun imageProblem(file: File, source: File?, minGb: Int = 20): String? {
    if (!file.isFile || !file.canRead()) return "Can't read that image. Allow file access for the app and try again."
    if (file.canonicalPath == source?.canonicalPath) return "The image and the Windows source are the same file"
    val size = file.length()
    if (size < (minGb.toLong() shl 30)) return "The image is ${human(size)}. It must be at least $minGb GB."
    if (size % 512 != 0L) return "This isn't a raw disk image (its size isn't a whole number of sectors)"
    val head = ByteArray(8)
    val foot = ByteArray(8)
    java.io.RandomAccessFile(file, "r").use { it.readFully(head); it.seek(size - 512); it.readFully(foot) }
    val h = String(head, Charsets.ISO_8859_1)
    if (h == "vhdxfile" || h.startsWith("QFI\u00fb") || h.startsWith("KDMV") || String(foot, Charsets.ISO_8859_1) == "conectix")
        return "VHD, VHDX, VMDK and QCOW2 files aren't supported. Choose a raw .img."
    return null
}

suspend fun directInstall(cacheDir: File, chosen: String, index: Int, image: String, gigabytes: Int, usb: UsbBlock? = null, mbr: Boolean = false, existing: Boolean = false, legacyOnly: Boolean = false): String {
    val dir = Drivers.nativeDir
    listOf("libwimlib.so", "libmkbcd.so", "libmkntfs.so").firstOrNull { !File(dir, it).exists() }
        ?.let { return "This build doesn't include $it. Check the driver build log." }
    if (mbr && !File(dir, "libmkbcd.so").readBytes().toString(Charsets.ISO_8859_1).contains("[bios]"))
        return "This build's BCD writer doesn't support MBR yet. Rebuild the drivers."
    val source = if (!File(chosen).isDirectory) chosen else withContext(Dispatchers.IO) { wimInFolder(File(chosen))?.path }
        ?: return "No install.wim or install.esd in that folder (split install.swm files aren't supported)"
    // Find install.wim or install.esd inside an ISO first, so a bad ISO fails before a large disk is created.
    var wim: Udf.Range? = null
    if (source.endsWith(".iso", ignoreCase = true)) {
        try {
            wim = withContext(Dispatchers.IO) {
                Udf.find(File(source), "sources/install.wim") ?: Udf.find(File(source), "sources/install.esd")
            } ?: return "No install.wim or install.esd found in the ISO"
        } catch (e: java.io.IOException) {
            return "Could not read the ISO: ${e.message}"
        }
    }
    if (usb == null && existing) {
        val problem = try {
            withContext(Dispatchers.IO) { imageProblem(File(image), File(source)) }
        } catch (e: java.io.IOException) { "Could not read the image: ${e.message}" }
        if (problem != null) return problem
    }
    val bytes = if (usb != null) usb.sectors * 512 else if (existing) File(image).length() else gigabytes.toLong() shl 30
    if (bytes < (20L shl 30)) return "The disk must be at least 20 GB"
    if (mbr && bytes / 512 > 0xFFFFFFFFL) return "MBR only works up to 2 TB. Choose GPT for this drive."
    Operation.begin("Installing…", if (usb != null) "Prepare drive" else if (existing) "Prepare disk" else "Create disk", "Apply Windows and boot files")
    if (usb == null && !existing) {
        val (made, why) = createImage(image, bytes, "raw", "Windows") { Live.bytes((it * bytes).toLong()); Live.add(File(image).name); Operation.at(0, "Creating the virtual disk", it) }
        if (!made) return why
    }

    val layout = wtgLayout(bytes / 512)
    val signature = kotlin.random.Random.nextInt(1, Int.MAX_VALUE)
    val (head, tail) = if (mbr) wtgMbr(layout, signature) else wtgGpt(layout, "Windows")
    // How the BCD names the disk and its two partitions: GUIDs on GPT, signature and byte offsets on MBR.
    // GPT: the disk GUID is in the header at sector 1; partition GUIDs are 16 bytes into each 128-byte entry.
    val bcdDisk = if (mbr) "mbr:" + signature.toString(16) else gptGuid(head, 512 + 56)
    val bcdEsp = if (mbr) (layout.espLba * 512).toString() else gptGuid(head, 1024 + 16)
    val bcdWindows = if (mbr) (layout.ntfsLba * 512).toString() else gptGuid(head, 1024 + 128 + 16)
    val headFile = File(cacheDir, "gpt-head").apply { writeBytes(head) }
    val tailFile = File(cacheDir, "gpt-tail").apply { writeBytes(tail) }
    val real = usb?.path ?: realPath(image)
    // Legacy BIOS boot sector for the FAT32 partition: jump, BPB "hidden sectors", and our code at offset 90.
    val jumpFile = File(cacheDir, "vbr-jump").apply { writeBytes(byteArrayOf(0xEB.toByte(), 0x58, 0x90.toByte())) }
    val hiddenFile = File(cacheDir, "vbr-hidden").apply { writeBytes(ByteArray(4) { (layout.espLba shr (8 * it)).toByte() }) }
    val codeFile = File(cacheDir, "vbr-code").apply { writeBytes(FAT32_BOOT_CODE) }
    // Sector 0 of the volume and its backup at sector 6.
    val bootSector = if (!mbr) "" else """
        for s in 0 3072; do
          dd if={{JUMP}} of="@E" bs=1 seek=@s conv=notrunc 2>/dev/null &&
          dd if={{HIDDEN}} of="@E" bs=1 seek=@((s+28)) conv=notrunc 2>/dev/null &&
          dd if={{CODE}} of="@E" bs=1 seek=@((s+90)) conv=notrunc 2>/dev/null || fail 'Could not write the BIOS boot sector'
        done
    """.trimIndent()
    // bootmgr and \Boot\BCD on the active partition. ARM64 images have no BIOS files and stay UEFI only.
    val biosFiles = if (!mbr) "" else """
        if [ -f @T/win/Windows/Boot/PCAT/bootmgr ]; then
          mkdir -p @T/esp/Boot
          cp @T/win/Windows/Boot/PCAT/bootmgr @T/esp/bootmgr && cp -r @T/win/Windows/Boot/Fonts @T/esp/Boot/ || fail 'Could not copy the BIOS boot files'
          {{BIN}}/libmkbcd.so @T/esp/Boot/BCD {{DISK}} {{EGUID}} {{WGUID}} bios || fail 'Could not create the BIOS BCD'
        else
          {{NOBIOS}}
        fi
    """.trimIndent()
    val efiFiles = if (mbr && legacyOnly) "" else """
        B=@T/esp/EFI/Microsoft/Boot
        mkdir -p @T/esp/EFI/Boot @B
        cp @T/win/Windows/Boot/EFI/bootmgfw.efi @T/esp/EFI/Boot/bootx64.efi || fail 'bootmgfw.efi is missing from this Windows image'
        cp @T/win/Windows/Boot/EFI/bootmgfw.efi @B/ && cp -r @T/win/Windows/Boot/Fonts @B/ || fail 'Could not copy boot files'
        {{BIN}}/libmkbcd.so @B/BCD {{DISK}} {{EGUID}} {{WGUID}} || fail 'Could not create the BCD'
    """.trimIndent()
    // Portable-mode settings for a disk that boots over USB. "Legacy only" drives go inside a Mac, so they're left alone.
    val portableFile = File(cacheDir, "portable.xml").apply { writeText(portableXml()) }
    val portable = if (legacyOnly) "" else """
        mkdir -p @T/win/Windows/Panther
        if [ -e @T/win/Windows/Panther/unattend.xml ]; then echo NOPORTABLE
        else cp {{PORTABLE}} @T/win/Windows/Panther/unattend.xml || fail 'Could not write the portable-mode settings'
        fi
    """.trimIndent()
    val writeTables = """
        dd if={{HEAD}} of="@IMG" conv=notrunc 2>/dev/null || fail 'Could not write the partition table'
        dd if={{TAIL}} of="@IMG" bs=512 seek={{TAILSEEK}} conv=notrunc 2>/dev/null || fail 'Could not write the backup table'
    """.trimIndent()
    // An existing image must not be in use, then its old partition tables are removed.
    val prepareImage = if (!existing) writeTables else """
        [ -f "@IMG" ] || fail 'The image is gone'
        [ -z "@(losetup -j "@IMG" 2>/dev/null)" ] || fail 'The image is mounted. Unmount it first'
        grep -qxF "@IMG" /config/usb_gadget/*/functions/mass_storage*/lun*/file 2>/dev/null && fail 'The image is shared over USB. Stop sharing it first'
        dd if=/dev/zero of="@IMG" bs=512 count=2048 conv=notrunc 2>/dev/null || fail 'Could not write to the image'
        dd if=/dev/zero of="@IMG" bs=512 count={{TAILCOUNT}} seek={{TAILSEEK}} conv=notrunc 2>/dev/null || fail 'Could not write to the image'
    """.trimIndent() + "\n" + writeTables
    // A USB drive is checked again, released by Android, and wiped. Its new partition table is written
    // last, so Android doesn't mount the new partitions while Windows is being applied.
    val prepare = if (usb == null) prepareImage else """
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
        [ -f "@SRC" ] || fail 'The Windows source is on the drive being erased. Copy it to the phone first'
        dd if=/dev/zero of="@IMG" bs=512 count=2048 2>/dev/null || fail 'Could not write to the USB drive'
        dd if=/dev/zero of="@IMG" bs=512 count={{TAILCOUNT}} seek={{TAILSEEK}} 2>/dev/null || fail 'Could not write to the USB drive'
    """.trimIndent()
    // GPT or MBR: the drive is partitioned before anything is installed. The partitions aren't re-read yet, so Android
    // doesn't mount them; the table is written once more and re-read when the install is complete.
    val partitionFirst = if (usb == null) "" else
        writeTables + "\nsync; blockdev --flushbufs \"@IMG\" || fail 'Could not write the partition table'"
    // If Android mounted a new partition anyway, two writers touched it, so the result can't be trusted.
    val stillFree = if (usb == null) "" else """
        for d in /sys/block/@N/@N*; do
          [ -f @d/dev ] || continue
          grep -qE "(vold/public:@(tr : , < @d/dev)|/dev/block/@{d##*/}) " /proc/mounts && fail 'Android mounted the drive during the install. Eject it in Android and try again'
        done
    """.trimIndent()
    val finish = if (usb == null) "sync" else """
        umount @T/win || fail 'Could not finish writing the Windows partition'
        umount @T/esp || fail 'Could not finish writing the EFI partition'
        for i in @(seq 120); do pidof libntfs3g.so >/dev/null || break; sleep 1; done
        sync
    """.trimIndent() + "\n" + writeTables + "\nsync\nblockdev --flushbufs \"@IMG\"\nblockdev --rereadpt \"@IMG\" 2>/dev/null"
    Operation.at(1, "Applying Windows. This can take a long time.")

    // '@' stands for the shell's '$'.
    val script = """
        fail() { echo "@1"; exit 1; }
        IMG={{IMG}}; SRC={{SRC}}; T=/mnt/imgmount/.direct; E=""; W=""; S=""; X=""
        cleanup() {
          umount @T/win 2>/dev/null; umount @T/esp 2>/dev/null
          [ -n "@E" ] && losetup -d @E; [ -n "@W" ] && losetup -d @W; [ -n "@S" ] && losetup -d @S; [ -n "@X" ] && rm -f "@X"; rm -f @T/source.iso
          rmdir @T/win @T/esp @T 2>/dev/null
        }
        trap cleanup EXIT
        mkdir -p @T/win @T/esp
{{PREPARE}}
{{PARTITION}}
        attach() {
          d=@(losetup -f)
          losetup -o @1 -S @2 @d "@IMG" 2>/dev/null || losetup -o @1 --sizelimit @2 @d "@IMG" || return 1
          [ "@(blockdev --getsize64 @d)" = "@2" ] || { losetup -d @d; return 1; }
          D=@d
        }
        attach {{EOFF}} {{ELEN}} || fail 'No usable loop device for the EFI partition'; E=@D
        attach {{WOFF}} {{WLEN}} || fail 'No usable loop device for the Windows partition'; W=@D
        newfs_msdos -F 32 -c 2 -L EFI @E >/dev/null 2>&1 || fail 'Could not format the EFI partition'
{{BOOTSECTOR}}
        {{BIN}}/libmkntfs.so -Q -F -L Windows -p {{WLBA}} -H 255 -S 63 @W >/dev/null || fail 'mkntfs failed'
{{OPENISO}}
        {{BIN}}/libwimlib.so apply "@SRC" {{INDEX}} @W 2>&1 || fail 'Applying failed'
{{STILLFREE}}
        mount -t ntfs3 @W @T/win 2>/dev/null || {{BIN}}/libntfs3g.so @W @T/win || fail 'Could not mount the new Windows partition'
        mount -t vfat @E @T/esp || fail 'Could not mount the EFI partition'
{{EFIFILES}}
{{BIOSFILES}}
{{PORTABLEMODE}}
{{FINISH}}
        echo DONE
    """.trimIndent().replace("{{PREPARE}}", prepare).replace("{{PARTITION}}", partitionFirst).replace("{{OPENISO}}", OPEN_ISO).replace("{{STILLFREE}}", stillFree).replace("{{FINISH}}", finish)
        .replace("{{EFIFILES}}", efiFiles).replace("{{BOOTSECTOR}}", bootSector).replace("{{BIOSFILES}}", biosFiles).replace("{{PORTABLEMODE}}", portable)
        .replace("{{NOBIOS}}", if (legacyOnly) "fail 'This Windows image has no Legacy BIOS boot files. Use a 64-bit x86 Windows ISO'" else "echo NOBIOS").replace("@", "$")
        .replace("{{JUMP}}", q(jumpFile.path)).replace("{{HIDDEN}}", q(hiddenFile.path)).replace("{{CODE}}", q(codeFile.path)).replace("{{PORTABLE}}", q(portableFile.path))
        .replace("{{NAME}}", usb?.name ?: "").replace("{{SECTORS}}", usb?.sectors?.toString() ?: "")
        .replace("{{IMG}}", q(real)).replace("{{SRC}}", q(realPath(source)))
        .replace("{{HEAD}}", q(headFile.path)).replace("{{TAIL}}", q(tailFile.path))
        .replace("{{TAILSEEK}}", (layout.diskSectors - tail.size / 512).toString()).replace("{{TAILCOUNT}}", (tail.size / 512).toString())
        .replace("{{EOFF}}", (layout.espLba * 512).toString()).replace("{{ELEN}}", (layout.espSectors * 512).toString())
        .replace("{{WOFF}}", (layout.ntfsLba * 512).toString()).replace("{{WLEN}}", (layout.ntfsSectors * 512).toString())
        .replace("{{WLBA}}", layout.ntfsLba.toString()).replace("{{INDEX}}", index.toString())
        .replace("{{BIN}}", q(dir))
        .replace("{{SOFF}}", (wim?.offset ?: 0).toString()).replace("{{SLEN}}", wim?.length?.toString() ?: "")
        // Worked out here: Android's shell arithmetic is 32-bit and overflows on images over 2 GB.
        .replace("{{SBLOCK}}", ((wim?.offset ?: 0) / 2048).toString()).replace("{{SCOUNT}}", ((wim?.length ?: 0) / 2048).toString())
        .replace("{{SMB}}", ((wim?.length ?: 0) shr 20).toString())
        .replace("{{DISK}}", bcdDisk).replace("{{EGUID}}", bcdEsp).replace("{{WGUID}}", bcdWindows)
    val progress = Regex("^([^:]+): .*\\((\\d{1,3})%\\)")
    var stage = ""
    val (code, out) = Root.stream(ns(script)) { line ->
        val m = progress.find(line)
        if (m != null) {
            if (m.groupValues[1] != stage) { stage = m.groupValues[1]; Live.add(stage) }
            // "1234 MiB of 4567 MiB": the amount done, for the speed.
            Regex("(\\d+) ([KMG])iB of").find(line)?.let {
                val unit = when (it.groupValues[2]) { "K" -> 10; "M" -> 20; else -> 30 }
                Live.bytes(it.groupValues[1].toLong() shl unit)
            }
            Operation.at(1, line.removeSuffix(" done"), m.groupValues[2].toInt() / 100f)
        }
        m != null
    }
    withContext(Dispatchers.IO) { headFile.delete(); tailFile.delete(); jumpFile.delete(); hiddenFile.delete(); codeFile.delete(); portableFile.delete() }
    val modes = if (mbr && legacyOnly) "Legacy BIOS only" else if (mbr && "NOBIOS" !in out) "UEFI or Legacy BIOS" else "UEFI only"
    val note = if ("NOPORTABLE" in out) " This image has its own unattend.xml, so portable mode wasn't set." else ""
    return if (code == 0) {
        if (usb != null) "Windows applied. Unplug the drive, connect it to the PC and boot from it ($modes).$note"
        else "Windows applied. Share the image from the USB tab, writable, and boot the PC from it ($modes).$note"
    }
    else out.lines().takeLast(3).joinToString(" ").ifEmpty { "Direct install failed" }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DirectInstallCard() {
    val ctx = LocalContext.current
    var source by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf("/sdcard") }
    var size by remember { mutableStateOf("32") }
    var edition by remember { mutableStateOf("1") }
    var result by remember { mutableStateOf("") }
    var toUsb by remember { mutableStateOf(false) }
    var existing by remember { mutableStateOf(false) }
    var oldImage by remember { mutableStateOf("") }
    var sourceDir by remember { mutableStateOf("") }
    var mbr by remember { mutableStateOf(false) }
    var legacyOnly by remember { mutableStateOf(false) }
    var drives by remember { mutableStateOf<List<UsbBlock>>(emptyList()) }
    var drive by remember { mutableStateOf<UsbBlock?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var keep by remember { mutableStateOf(false) }
    var keepPortable by remember { mutableStateOf(true) }
    var keepForce by remember { mutableStateOf(false) }
    val keeping = keep && (toUsb || existing)
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(toUsb, refresh) {
        drive = null
        drives = if (toUsb) usbBlocks() else emptyList()
    }
    fun install(target: UsbBlock?) {
        val reuse = target == null && existing
        val image = if (reuse) oldImage else folder.trimEnd('/') + "/windows.img"
        val key = if (target != null) Locks.DRIVE else Locks.file(image)
        Locks.take("the Windows install", key)?.let { result = it; return }
        val from = source.ifBlank { sourceDir }
        val index = edition.toIntOrNull() ?: 1
        val gb = size.toIntOrNull() ?: 0
        val useMbr = mbr
        val useLegacyOnly = mbr && legacyOnly
        val keepFiles = keep && (target != null || reuse)
        val portableMode = keepPortable
        val force = keepForce
        result = ""
        Operation.reset(); Operation.busy.value = true
        val runningJob = Background.scope.launch {
            result = try {
                Background.working(ctx) {
                    if (keepFiles) keepInstall(ctx.cacheDir, from, index, image, target, portableMode, force)
                    else directInstall(ctx.cacheDir, from, index, image, gb, target, useMbr, reuse, useLegacyOnly)
                }
            } finally { Operation.busy.value = false }
            // Anything but the success line is a failure, however the script worded it.
            Outcome.message = if (result.startsWith("Windows applied") || Outcome.failed(result)) result else "Install failed: $result"
        }
        runningJob.invokeOnCompletion { Locks.free(key) }
    }
    if (confirm) {
        val target = if (toUsb) drive else null
        val what = target?.title ?: oldImage.substringAfterLast('/')
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(if (keeping) "Replace Windows?" else if (toUsb) "Erase this drive?" else "Erase this image?") },
            text = {
                Text(if (keeping) "The Windows on $what moves to a Windows.old folder and a new one is installed. Nothing is formatted. The boot menu is replaced, so other boot entries are lost. Back up anything important first." +
                    (if (keepForce) " Force is on: unsaved work in the old Windows is lost, and recent file changes can be lost or damaged." else "")
                    else "Everything on $what will be permanently deleted. It will be partitioned as ${if (mbr) "MBR" else "GPT"}.")
            },
            confirmButton = { TextButton({ confirm = false; if (!toUsb || target != null) install(target) }) { Text(if (keeping) "Install" else "Erase and install") } },
            dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
        )
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Windows To Go (experimental)", style = MaterialTheme.typography.titleMedium)
            Text("Applies Windows onto a USB drive, a new virtual disk or an existing .img. No installer runs on the PC. Secure Boot may need to be off.", style = MaterialTheme.typography.bodySmall)
            if (keeping) Text("The disk keeps its own partition scheme. GPT and MBR are detected from it.", style = MaterialTheme.typography.bodySmall)
            if (!keeping) {
                Text("Partition scheme", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PopChip(!mbr, { mbr = false; legacyOnly = false }, { Text("GPT") })
                    PopChip(mbr && !legacyOnly, { mbr = true; legacyOnly = false }, { Text("MBR") })
                    PopChip(mbr && legacyOnly, { mbr = true; legacyOnly = true }, { Text("Legacy only (old Mac)") })
                }
                Text("GPT boots UEFI PCs. MBR boots UEFI and Legacy BIOS. Legacy only is for older Macs: write the drive, then fit it inside the Mac.", style = MaterialTheme.typography.bodySmall)
            }
            PathField(source, "Windows ISO, install.wim or install.esd", true) { source = it; sourceDir = "" }
            PathField(sourceDir, "or extracted Windows folder", false) { sourceDir = it; source = "" }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PopChip(!toUsb && !existing, { toUsb = false; existing = false }, { Text("New disk") })
                PopChip(!toUsb && existing, { toUsb = false; existing = true }, { Text("Existing .img") })
                PopChip(toUsb, { toUsb = true }, { Text("USB drive (OTG)") })
            }
            if (toUsb) {
                if (drives.isEmpty()) Text("No USB drive found. Connect it with an OTG adapter and tap Refresh.", style = MaterialTheme.typography.bodySmall)
                drives.forEach { d ->
                    Row(Modifier.fillMaxWidth().clickable { drive = d }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(drive == d, { drive = d })
                        Text(d.title)
                    }
                }
                OutlinedButton({ refresh++ }) { Text("Refresh") }
            } else if (existing) {
                PathField(oldImage, if (keep) "Image with Windows on it" else "Image to install into (will be erased)", true) { oldImage = it }
            } else {
                PathField(folder, "Save windows.img in", false) { folder = it }
                OutlinedTextField(size, { size = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(), label = { Text("Disk size (GB, at least 20)") }, singleLine = true)
            }
            if (toUsb || existing) {
                Row(Modifier.fillMaxWidth().clickable { keep = !keep }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(keep, { keep = it })
                    Text("Keep the files: move the old Windows to Windows.old")
                }
            }
            if (keeping) {
                Row(Modifier.fillMaxWidth().clickable { keepPortable = !keepPortable }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(keepPortable, { keepPortable = it })
                    Text("Portable mode (the disk boots over USB)")
                }
                Row(Modifier.fillMaxWidth().clickable { keepForce = !keepForce }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(keepForce, { keepForce = it })
                    Text("Force: discard the saved Windows session (Fast Startup or hibernation)")
                }
            }
            OutlinedTextField(edition, { edition = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(), label = { Text("Edition number") }, singleLine = true)
            val ready = if (toUsb) drive != null else if (existing) oldImage.isNotBlank() else (size.toIntOrNull() ?: 0) in 20..2000
            Button({ if (toUsb || existing) confirm = true else install(null) }, Modifier.fillMaxWidth(),
                enabled = (source.isNotBlank() || sourceDir.isNotBlank()) && ready && !Operation.busy.value && (!toUsb || Locks.blocked(Locks.DRIVE) == null)) {
                Text(if (toUsb) "Install to USB drive" else if (existing) "Install into image" else "Create Windows disk")
            }
            if (result.isNotEmpty()) Text(result)
        }
    }
}
