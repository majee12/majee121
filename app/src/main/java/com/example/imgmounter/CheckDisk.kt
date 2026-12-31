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
import kotlinx.coroutines.launch

/** The checker for a filesystem, with its read-only and repair options. Null when Android has none for it. */
private fun checker(fs: String): Triple<String, String, String>? = when (fs) {
    "vfat" -> Triple("fsck_msdos", "-n", "-y")
    "exfat" -> Triple("fsck.exfat", "-n", "-y")
    "ext4" -> Triple("e2fsck", "-f -n", "-f -y")
    else -> null
}

/** A volume of a USB drive is mounted in the app, so the drive must not be taken over. */
internal suspend fun usbMounted() = listMounts().any { it.file.startsWith("/dev/block/sd") }

/** Makes sure nothing is using the target. Returns why it can't be checked, or null. */
internal suspend fun releaseTarget(path: String, usb: UsbBlock?, forMount: Boolean = false): String? {
    val script = if (usb == null) """
        for l in @(losetup -j {{P}} 2>/dev/null | cut -d: -f1); do
          n=@{l##*/}
          # A failed or killed run can leave the image attached although nothing uses it. Only that is cleared.
          if grep -qE "^[^ ]*/@n " /proc/mounts; then echo "The image is mounted. Unmount it first"; break; fi
          if ls -l /proc/[0-9]*/fd 2>/dev/null | grep -qE "/@n@" || pgrep -f "/@n( |@)" >/dev/null 2>&1; then
            echo "A program is still using the image, perhaps an earlier run. Restart the phone and try again"; break
          fi
          losetup -d "@l" 2>/dev/null || { echo "The image is still attached to @n. Restart the phone and try again"; break; }
        done
        grep -qxF {{P}} /config/usb_gadget/*/functions/mass_storage*/lun*/file 2>/dev/null && echo "The image is shared over USB. Stop sharing it first"
    """ else """
        case "@(readlink -f /sys/block/{{N}})" in */usb*) ;; *) echo "The USB drive is gone. Tap Refresh"; exit ;; esac
        [ "@(cat /sys/block/{{N}}/size)" = {{S}} ] || { echo "A different drive is connected now. Tap Refresh"; exit; }
        {{OURS}}
        for d in /sys/block/{{N}} /sys/block/{{N}}/{{N}}*; do
          [ -f @d/dev ] || continue
          v=@(tr : , < @d/dev)
          sm unmount public:@v >/dev/null 2>&1
          umount /dev/block/@{d##*/} 2>/dev/null
          grep -qE "(vold/public:@v|/dev/block/@{d##*/}) " /proc/mounts && { echo "Android is still using the drive. Close apps that use it"; exit; }
        done
    """
    val (_, out) = Root.run(ns(script.trimIndent().replace("@", "$").replace("{{P}}", q(path))
        .replace("{{OURS}}", if (forMount) ":" else "[ -z \"$(losetup -j ${q(path)} 2>/dev/null)\" ] && ! pgrep -f ${q("libimgview[.]so .* $path ")} >/dev/null 2>&1 || { echo 'A partition of this drive is mounted in the app. Unmount it first'; exit; }")
        .replace("{{N}}", usb?.name ?: "").replace("{{S}}", usb?.sectors?.toString() ?: "")))
    return out.lines().firstOrNull { it.isNotBlank() }
}

/** Reads the whole target once, then checks (or repairs) each partition through its own loop device. */
private suspend fun checkDisk(path: String, usb: UsbBlock?, repair: Boolean, step: (String) -> Unit): String {
    releaseTarget(path, usb)?.let { return it }
    val report = StringBuilder()
    step("Reading every sector. This can take a long time.")
    val (read, why) = Root.run(ns("dd if=${q(path)} of=/dev/null bs=1048576 2>&1"))
    if (read != 0) {
        // Writing to failing hardware can lose more data, so nothing is repaired.
        return "Read errors: the drive or file is damaged. Copy your data off before doing anything else.\n" + why.takeLast(300)
    }
    report.appendLine("Surface read: no errors")
    var parts = parsePartitions(path)
    if (parts.isEmpty()) {
        val size = usb?.let { it.sectors * 512 } ?: Root.run(ns("stat -c %s ${q(path)}")).second.trim().toLongOrNull() ?: 0L
        parts = listOf(Part("Whole disk", 0, size, detectFs(path, 0)))
    }
    parts.forEachIndexed { i, part ->
        val title = "Partition ${i + 1} (${part.fs}, ${human(part.size)})"
        val tool = checker(part.fs)
        if (tool == null) {
            report.appendLine("$title: not checked. " + when (part.fs) {
                "ntfs3" -> "Run chkdsk on Windows."
                "hfsplus", "hfs", "apfs" -> "Use First Aid in Disk Utility on a Mac."
                else -> "Unrecognised file system."
            })
            return@forEachIndexed
        }
        step((if (repair) "Repairing " else "Checking ") + title)
        val script = """
            command -v {{T}} >/dev/null 2>&1 || { echo NOTOOL; exit; }
            d=@(losetup -f)
            losetup {{RO}} -o {{O}} -S {{L}} @d {{P}} || { echo NOLOOP; exit; }
            {{T}} {{A}} @d 2>&1
            echo "RC @?"
            sync; losetup -d @d
        """.trimIndent().replace("@", "$").replace("{{T}}", tool.first).replace("{{A}}", if (repair) tool.third else tool.second)
            .replace("{{RO}}", if (repair) "" else "-r").replace("{{O}}", part.offset.toString())
            .replace("{{L}}", part.size.toString()).replace("{{P}}", q(path))
        val out = Root.run(ns(script)).second
        val code = out.lines().lastOrNull { it.startsWith("RC ") }?.substring(3)?.trim()?.toIntOrNull()
        report.appendLine("$title: " + when {
            "NOTOOL" in out -> "this phone has no ${tool.first}"
            code == null -> "could not open the partition"
            code == 0 -> "no problems"
            repair && part.fs == "ext4" && code <= 2 -> "problems repaired"
            else -> (if (repair) "the repair tool reported problems (code $code)" else "problems found (code $code)") +
                "\n" + out.lines().filterNot { it.startsWith("RC ") }.takeLast(4).joinToString("\n")
        })
    }
    return report.toString().trim()
}

@Composable
fun CheckDiskCard() {
    val ctx = LocalContext.current
    var toUsb by remember { mutableStateOf(false) }
    var image by remember { mutableStateOf("") }
    var drives by remember { mutableStateOf<List<UsbBlock>>(emptyList()) }
    var drive by remember { mutableStateOf<UsbBlock?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var running by remember { mutableStateOf(false) }
    var phase by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(toUsb, refresh) { drive = null; drives = if (toUsb) usbBlocks() else emptyList() }

    fun start(repair: Boolean) {
        val usb = if (toUsb) drive ?: return else null
        val path = usb?.path ?: realPath(image)
        val key = if (usb != null) Locks.DRIVE else Locks.file(path)
        Locks.take("the disk check", key)?.let { result = it; return }
        running = true; result = ""; Live.clear()
        val job = Background.scope.launch {
            try {
                Background.working(ctx) { result = checkDisk(path, usb, repair) { phase = it } }
            } finally { running = false }
        }
        job.invokeOnCompletion { Locks.free(key) }
    }

    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Check and repair", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PopChip(!toUsb, { toUsb = false; result = "" }, { Text("Image") })
                PopChip(toUsb, { toUsb = true; result = "" }, { Text("USB drive") })
            }
            if (toUsb) {
                if (drives.isEmpty()) Text("No USB drive found.")
                drives.forEach { d ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !running) { drive = d; result = "" }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(drive == d, { drive = d; result = "" }, enabled = !running)
                        Text(d.title)
                    }
                }
                OutlinedButton({ refresh++ }, enabled = !running) { Text("Refresh") }
            } else PathField(image, "Raw disk image", true) { image = it; result = "" }
            val blocked = if (running || (!toUsb && image.isBlank())) null else Locks.blocked(if (toUsb) Locks.DRIVE else Locks.file(image))
            blocked?.let { Text(it) }
            val ready = !running && blocked == null && if (toUsb) drive != null else image.isNotBlank()
            Button({ start(false) }, Modifier.fillMaxWidth(), enabled = ready) { Text("Scan (changes nothing)") }
            OutlinedButton({ confirm = true }, Modifier.fillMaxWidth(), enabled = ready) { Text("Repair") }
            if (running) OperationScreen("Checking disk…", listOf("Check"), 0, phase, -1f, onCancel = null) { if (running) Now(phase, -1f) else null }
            if (result.isNotEmpty()) Text(result, style = MaterialTheme.typography.bodySmall)
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Repair file systems?") },
        text = { Text("Repair changes the disk and can discard damaged files. Back up anything important first. Don't unplug the drive while it runs.") },
        confirmButton = { TextButton({ confirm = false; start(true) }) { Text("Repair") } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
    )
}
