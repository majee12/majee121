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
private fun gptGuid(b: ByteArray, at: Int): String {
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
    val script = """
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

/**
 * Applies Windows straight into a new virtual disk, or onto a USB drive, the way Dism++ does, so the PC never sees Setup's installer.
 * Only ever writes to the new image file or the chosen USB drive, through size-limited loop devices.
 */
suspend fun directInstall(cacheDir: File, source: String, index: Int, image: String, gigabytes: Int, usb: UsbBlock? = null): String {
    val dir = Drivers.nativeDir
    listOf("libwimlib.so", "libmkbcd.so", "libmkntfs.so").firstOrNull { !File(dir, it).exists() }
        ?.let { return "This build doesn't include $it. Check the driver build log." }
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
    val bytes = if (usb != null) usb.sectors * 512 else gigabytes.toLong() shl 30
    if (bytes < (20L shl 30)) return "The disk must be at least 20 GB"
    Operation.begin("Installing…", if (usb != null) "Prepare drive" else "Create disk", "Apply Windows and boot files")
    if (usb == null) {
        val (made, why) = createImage(image, bytes, "raw", "Windows") { Operation.at(0, "Creating the virtual disk", it) }
        if (!made) return why
    }

    val layout = wtgLayout(bytes / 512)
    val (head, tail) = wtgGpt(layout, "Windows")
    val headFile = File(cacheDir, "gpt-head").apply { writeBytes(head) }
    val tailFile = File(cacheDir, "gpt-tail").apply { writeBytes(tail) }
    val real = usb?.path ?: realPath(image)
    val writeTables = """
        dd if={{HEAD}} of="@IMG" conv=notrunc 2>/dev/null || fail 'Could not write the partition table'
        dd if={{TAIL}} of="@IMG" bs=512 seek={{TAILSEEK}} conv=notrunc 2>/dev/null || fail 'Could not write the backup table'
    """.trimIndent()
    // A USB drive is checked again, released by Android, and wiped. Its new partition table is written
    // last, so Android doesn't mount the new partitions while Windows is being applied.
    val prepare = if (usb == null) writeTables else """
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
        IMG={{IMG}}; SRC={{SRC}}; T=/mnt/imgmount/.direct; E=""; W=""; S=""
        cleanup() {
          umount @T/win 2>/dev/null; umount @T/esp 2>/dev/null
          [ -n "@E" ] && losetup -d @E; [ -n "@W" ] && losetup -d @W; [ -n "@S" ] && losetup -d @S
          rmdir @T/win @T/esp @T 2>/dev/null
        }
        trap cleanup EXIT
        mkdir -p @T/win @T/esp
{{PREPARE}}
        attach() {
          d=@(losetup -f)
          losetup -o @1 -S @2 @d "@IMG" 2>/dev/null || losetup -o @1 --sizelimit @2 @d "@IMG" || return 1
          [ "@(blockdev --getsize64 @d)" = "@2" ] || { losetup -d @d; return 1; }
          D=@d
        }
        attach {{EOFF}} {{ELEN}} || fail 'No usable loop device for the EFI partition'; E=@D
        attach {{WOFF}} {{WLEN}} || fail 'No usable loop device for the Windows partition'; W=@D
        newfs_msdos -F 32 -c 2 -L EFI @E >/dev/null || fail 'Could not format the EFI partition'
        {{BIN}}/libmkntfs.so -Q -F -L Windows -p {{WLBA}} -H 255 -S 63 @W >/dev/null || fail 'mkntfs failed'
        if [ -n "{{SLEN}}" ]; then
          S=@(losetup -f)
          losetup -r -o {{SOFF}} -S {{SLEN}} @S "@SRC" 2>/dev/null || losetup -r -o {{SOFF}} --sizelimit {{SLEN}} @S "@SRC" || fail 'Could not open the image inside the ISO'
          [ "@(blockdev --getsize64 @S)" = "{{SLEN}}" ] || fail 'The loop device cut off the Windows image'
          SRC=@S
        fi
        [ -e "@SRC" ] || fail 'No install.wim or install.esd found'
        OUT=@({{BIN}}/libwimlib.so apply "@SRC" {{INDEX}} @W 2>&1) || fail "Applying failed: @(echo "@OUT" | tail -n 2)"
        mount -t ntfs3 @W @T/win 2>/dev/null || {{BIN}}/libntfs3g.so @W @T/win || fail 'Could not mount the new Windows partition'
        mount -t vfat @E @T/esp || fail 'Could not mount the EFI partition'
        B=@T/esp/EFI/Microsoft/Boot
        mkdir -p @T/esp/EFI/Boot @B
        cp @T/win/Windows/Boot/EFI/bootmgfw.efi @T/esp/EFI/Boot/bootx64.efi || fail 'bootmgfw.efi is missing from this Windows image'
        cp @T/win/Windows/Boot/EFI/bootmgfw.efi @B/ && cp -r @T/win/Windows/Boot/Fonts @B/ || fail 'Could not copy boot files'
        {{BIN}}/libmkbcd.so @B/BCD {{DISK}} {{EGUID}} {{WGUID}} || fail 'Could not create the BCD'
{{FINISH}}
        echo DONE
    """.trimIndent().replace("{{PREPARE}}", prepare).replace("{{FINISH}}", finish).replace("@", "$")
        .replace("{{NAME}}", usb?.name ?: "").replace("{{SECTORS}}", usb?.sectors?.toString() ?: "")
        .replace("{{IMG}}", q(real)).replace("{{SRC}}", q(realPath(source)))
        .replace("{{HEAD}}", q(headFile.path)).replace("{{TAIL}}", q(tailFile.path))
        .replace("{{TAILSEEK}}", (layout.diskSectors - tail.size / 512).toString()).replace("{{TAILCOUNT}}", (tail.size / 512).toString())
        .replace("{{EOFF}}", (layout.espLba * 512).toString()).replace("{{ELEN}}", (layout.espSectors * 512).toString())
        .replace("{{WOFF}}", (layout.ntfsLba * 512).toString()).replace("{{WLEN}}", (layout.ntfsSectors * 512).toString())
        .replace("{{WLBA}}", layout.ntfsLba.toString()).replace("{{INDEX}}", index.toString())
        .replace("{{BIN}}", q(dir))
        .replace("{{SOFF}}", (wim?.offset ?: 0).toString()).replace("{{SLEN}}", wim?.length?.toString() ?: "")
        // Disk GUID is in the header at sector 1; partition GUIDs are 16 bytes into each 128-byte entry.
        .replace("{{DISK}}", gptGuid(head, 512 + 56))
        .replace("{{EGUID}}", gptGuid(head, 1024 + 16)).replace("{{WGUID}}", gptGuid(head, 1024 + 128 + 16))
    val (code, out) = Root.run(ns(script))
    withContext(Dispatchers.IO) { headFile.delete(); tailFile.delete() }
    return if (code == 0) {
        if (usb != null) "Windows applied. Unplug the drive, connect it to the PC and boot from it (UEFI)."
        else "Windows applied. Share the image from the USB tab, writable, and boot the PC from it."
    }
    else out.lines().takeLast(3).joinToString(" ").ifEmpty { "Direct install failed" }
}

@Composable
fun DirectInstallCard() {
    val ctx = LocalContext.current
    var source by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf("/sdcard") }
    var size by remember { mutableStateOf("32") }
    var edition by remember { mutableStateOf("1") }
    var result by remember { mutableStateOf("") }
    var toUsb by remember { mutableStateOf(false) }
    var drives by remember { mutableStateOf<List<UsbBlock>>(emptyList()) }
    var drive by remember { mutableStateOf<UsbBlock?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(toUsb, refresh) {
        drive = null
        drives = if (toUsb) usbBlocks() else emptyList()
    }
    fun install(target: UsbBlock?) {
        val image = folder.trimEnd('/') + "/windows.img"
        val index = edition.toIntOrNull() ?: 1
        val gb = size.toIntOrNull() ?: 0
        result = ""
        Operation.reset(); Operation.busy.value = true
        Background.scope.launch {
            result = try {
                Background.working(ctx) { directInstall(ctx.cacheDir, source, index, image, gb, target) }
            } finally { Operation.busy.value = false }
        }
    }
    if (confirm) drive?.let { target ->
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Erase this drive?") },
            text = { Text("Everything on ${target.title} will be permanently deleted.") },
            confirmButton = { TextButton({ confirm = false; install(target) }) { Text("Erase and install") } },
            dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
        )
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Windows To Go (experimental)", style = MaterialTheme.typography.titleMedium)
            Text("Applies Windows onto a USB drive or into a virtual disk. No installer runs on the PC. UEFI only, Secure Boot may need to be off.", style = MaterialTheme.typography.bodySmall)
            PathField(source, "Windows ISO, install.wim or install.esd", true) { source = it }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PopChip(!toUsb, { toUsb = false }, { Text("Virtual disk") })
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
            } else {
                PathField(folder, "Save windows.img in", false) { folder = it }
                OutlinedTextField(size, { size = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(), label = { Text("Disk size (GB, at least 20)") }, singleLine = true)
            }
            OutlinedTextField(edition, { edition = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(), label = { Text("Edition number") }, singleLine = true)
            val ready = if (toUsb) drive != null else (size.toIntOrNull() ?: 0) in 20..2000
            Button({ if (toUsb) confirm = true else install(null) }, Modifier.fillMaxWidth(),
                enabled = source.isNotBlank() && ready && !Operation.busy.value) {
                Text(if (toUsb) "Install to USB drive" else "Create Windows disk")
            }
            if (result.isNotEmpty()) Text(result)
        }
    }
}
