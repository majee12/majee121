package com.example.imgmounter

import android.util.Base64
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val EFI_MOUNT = "/mnt/imgmount/EFI"

/** The EFI System partition of a raw image or disk, as a byte range. Falls back to the first FAT32 partition on MBR. */
internal fun findEsp(head: ByteArray): Pair<Long, Long>? {
    if (head.size < 34 * 512) return null
    val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
    if (String(head, 512, 8, Charsets.US_ASCII) == "EFI PART") {
        // C12A7328-F81F-11D2-BA4B-00A0C93EC93B as stored on disk
        val type = intArrayOf(0x28, 0x73, 0x2A, 0xC1, 0x1F, 0xF8, 0xD2, 0x11, 0xBA, 0x4B, 0x00, 0xA0, 0xC9, 0x3E, 0xC9, 0x3B)
        for (i in 0 until 128) {
            val at = 1024 + i * 128
            if (at + 128 > head.size) break
            if (type.indices.all { head[at + it] == type[it].toByte() }) {
                val first = b.getLong(at + 32)
                return first * 512 to (b.getLong(at + 40) - first + 1) * 512
            }
        }
        return null
    }
    if (head[510] != 0x55.toByte() || head[511] != 0xAA.toByte()) return null
    val parts = (0 until 4).map { 446 + it * 16 }.map {
        Triple(head[it + 4].toInt() and 0xff, b.getInt(it + 8).toLong() and 0xffffffffL, b.getInt(it + 12).toLong() and 0xffffffffL)
    }
    val p = parts.firstOrNull { it.first == 0xEF } ?: parts.firstOrNull { it.first == 0x0B || it.first == 0x0C } ?: return null
    return p.second * 512 to p.third * 512
}

internal suspend fun mountEfi(disk: String, usb: Boolean): String {
    val (c, text) = Root.run(ns("dd if=${q(disk)} bs=512 count=34 2>/dev/null | base64"))
    val head = try { Base64.decode(text, Base64.DEFAULT) } catch (e: IllegalArgumentException) { ByteArray(0) }
    if (c != 0 || head.isEmpty()) return "Could not read the disk"
    val (offset, size) = findEsp(head) ?: return "No EFI partition found on this disk"
    // Android has to let go of a USB drive first.
    val release = if (!usb) "" else """
        N=@{D##*/}
        for d in /sys/block/@N/@N*; do
          [ -f @d/dev ] || continue
          v=@(tr : , < @d/dev)
          sm unmount public:@v >/dev/null 2>&1
          umount /dev/block/@{d##*/} 2>/dev/null
        done
    """.trimIndent()
    val script = """
        D={{DISK}}
        grep -q " {{MP}} " /proc/mounts && { echo "An EFI partition is already mounted. Unmount it first"; exit 1; }
        {{RELEASE}}
        mkdir -p {{MP}}
        L=@(losetup -f)
        losetup -o {{OFF}} -S {{SIZE}} @L "@D" || { echo "Could not open the EFI partition"; exit 1; }
        mount -t vfat -o rw,noatime @L {{MP}} || { losetup -d @L; echo "Could not mount the EFI partition. Is it formatted?"; exit 1; }
        echo "Mounted the EFI partition at {{MP}}"
    """.trimIndent().replace("{{RELEASE}}", release).replace("@", "$")
        .replace("{{MP}}", EFI_MOUNT).replace("{{OFF}}", offset.toString()).replace("{{SIZE}}", size.toString())
        .replace("{{DISK}}", q(disk))
    return Root.run(ns(script)).second.trim()
}

internal suspend fun copyOpenCore(folder: String): String {
    val script = """
        S={{SRC}}; M={{MP}}
        fail() { echo "@1"; exit 1; }
        grep -q " @M " /proc/mounts || fail "Mount an EFI partition first"
        if [ -d "@S/EFI/OC" ]; then E="@S/EFI"; elif [ -d "@S/OC" ]; then E="@S"; elif [ -d "@S/X64/EFI/OC" ]; then E="@S/X64/EFI"
        else fail "No OpenCore found: choose the folder that contains EFI/OC"; fi
        [ -f "@E/OC/config.plist" ] || fail "OC/config.plist is missing. OpenCore can't start without it"
        if [ -d "@M/EFI" ]; then
          B="@M/EFI-backup-@(date +%s)"
          cp -r "@M/EFI" "@B" || { rm -rf "@B"; fail "Could not back up the existing EFI folder (partition full?)"; }
          rm -rf "@M/EFI/OC"
        fi
        mkdir -p "@M/EFI" && cp -r "@E/." "@M/EFI/" || fail "Copy failed: the EFI partition may be too small"
        sync
        echo "Copied OpenCore to the EFI partition"
    """.trimIndent().replace("@", "$").replace("{{MP}}", EFI_MOUNT).replace("{{SRC}}", q(realPath(folder)))
    return Root.run(ns(script)).second.trim()
}

internal suspend fun unmountEfi(): String {
    val script = """
        L=@(awk '@2 == "{{MP}}" {print @1}' /proc/mounts)
        [ -n "@L" ] || { echo "No EFI partition is mounted"; exit 1; }
        sync
        umount {{MP}} || { echo "Could not unmount: the folder is busy"; exit 1; }
        losetup -d "@L" 2>/dev/null
        rmdir {{MP}}
        echo "Unmounted the EFI partition"
    """.trimIndent().replace("@", "$").replace("{{MP}}", EFI_MOUNT)
    return Root.run(ns(script)).second.trim()
}

@Composable
fun EfiCard() {
    val scope = rememberCoroutineScope()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var toUsb by remember { mutableStateOf(false) }
    var image by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf("") }
    var drives by remember { mutableStateOf<List<UsbBlock>>(emptyList()) }
    var drive by remember { mutableStateOf<UsbBlock?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var confirmLegacy by remember { mutableStateOf(false) }
    LaunchedEffect(toUsb, refresh) {
        drive = null
        drives = if (toUsb) usbBlocks() else emptyList()
    }
    fun act(action: suspend () -> String) {
        busy = true; status = ""
        scope.launch {
            try { status = Outcome.mark(action()) } finally { busy = false }
        }
    }
    if (confirmLegacy) AlertDialog(
        onDismissRequest = { confirmLegacy = false },
        title = { Text("Replace the boot code?") },
        text = { Text("OpenCore's legacy boot replaces the disk's BIOS boot code, including Windows Legacy boot. Unmount the EFI partition first.") },
        confirmButton = { TextButton({
            confirmLegacy = false
            val usb = toUsb
            val disk = if (usb) drive?.path else realPath(image)
            if (disk != null) act { addLegacyBoot(ctx.cacheDir, disk, usb) }
        }) { Text("Replace") } },
        dismissButton = { TextButton({ confirmLegacy = false }) { Text("Cancel") } }
    )
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("EFI partition", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PopChip(!toUsb, { toUsb = false }, { Text("Disk image") })
                PopChip(toUsb, { toUsb = true }, { Text("USB drive (OTG)") })
            }
            if (toUsb) {
                if (drives.isEmpty()) Text("No USB drive found. Connect it and tap Refresh.", style = MaterialTheme.typography.bodySmall)
                drives.forEach { d ->
                    Row(Modifier.fillMaxWidth().clickable { drive = d }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(drive == d, { drive = d })
                        Text(d.title)
                    }
                }
                OutlinedButton({ refresh++ }) { Text("Refresh") }
            } else PathField(image, "IMG file", true) { image = it }
            Button({
                val usb = toUsb
                val disk = if (usb) drive?.path else realPath(image)
                if (disk != null) act { mountEfi(disk, usb) }
            }, Modifier.fillMaxWidth(), enabled = !busy && if (toUsb) drive != null else image.isNotBlank()) { Text("Mount EFI") }
            Button({ act { Live.clear(); installOpenCore(ctx.cacheDir) } }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Install / update latest OpenCore") }
            Text("Or copy an EFI you already built:", style = MaterialTheme.typography.labelMedium)
            PathField(folder, "OpenCore folder (with EFI/OC inside)", false) { folder = it }
            Button({ act { copyOpenCore(folder) } }, Modifier.fillMaxWidth(), enabled = !busy && folder.isNotBlank()) { Text("Copy OpenCore to EFI") }
            OutlinedButton({ act { unmountEfi() } }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Unmount EFI") }
            // Legacy boot rewrites boot sectors, so it asks first.
            OutlinedButton({ confirmLegacy = true }, Modifier.fillMaxWidth(), enabled = !busy && if (toUsb) drive != null else image.isNotBlank()) { Text("Add legacy (BIOS) boot") }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotEmpty()) Text(status)
            Text("While mounted, the partition is at $EFI_MOUNT in Browse. An existing EFI folder is backed up first. Unmount before unplugging the drive.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    MacBuilderCard(busy) { act(it) }
    MacInstallerCard()
}
