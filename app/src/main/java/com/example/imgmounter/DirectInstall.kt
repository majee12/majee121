package com.example.imgmounter

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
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

/**
 * Applies Windows straight into a new virtual disk, the way Dism++ does, so the PC never sees Setup's installer.
 * Only ever writes to the new image file and to size-limited loop devices on it.
 */
suspend fun directInstall(cacheDir: File, source: String, index: Int, image: String, gigabytes: Int): String {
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
    val bytes = gigabytes.toLong() shl 30
    Operation.begin("Installing…", "Create disk", "Apply Windows and boot files")
    val (made, why) = createImage(image, bytes, "raw", "Windows") { Operation.at(0, "Creating the virtual disk", it) }
    if (!made) return why

    val layout = wtgLayout(bytes / 512)
    val (head, tail) = wtgGpt(layout, "Windows")
    val headFile = File(cacheDir, "gpt-head").apply { writeBytes(head) }
    val tailFile = File(cacheDir, "gpt-tail").apply { writeBytes(tail) }
    val real = realPath(image)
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
        dd if={{HEAD}} of="@IMG" conv=notrunc 2>/dev/null || fail 'Could not write the partition table'
        dd if={{TAIL}} of="@IMG" bs=512 seek={{TAILSEEK}} conv=notrunc 2>/dev/null || fail 'Could not write the backup table'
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
        sync
        echo DONE
    """.trimIndent().replace("@", "$")
        .replace("{{IMG}}", q(real)).replace("{{SRC}}", q(realPath(source)))
        .replace("{{HEAD}}", q(headFile.path)).replace("{{TAIL}}", q(tailFile.path))
        .replace("{{TAILSEEK}}", (layout.diskSectors - tail.size / 512).toString())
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
    return if (code == 0) "Windows applied. Share the image from the USB tab, writable, and boot the PC from it."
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
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Windows To Go (experimental)", style = MaterialTheme.typography.titleMedium)
            Text("Applies Windows into a new virtual disk on this phone. No installer runs on the PC. UEFI only, Secure Boot may need to be off.", style = MaterialTheme.typography.bodySmall)
            PathField(source, "Windows ISO, install.wim or install.esd", true) { source = it }
            PathField(folder, "Save windows.img in", false) { folder = it }
            OutlinedTextField(size, { size = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(), label = { Text("Disk size (GB, at least 20)") }, singleLine = true)
            OutlinedTextField(edition, { edition = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(), label = { Text("Edition number") }, singleLine = true)
            val gb = size.toIntOrNull() ?: 0
            Button({
                val image = folder.trimEnd('/') + "/windows.img"
                val index = edition.toIntOrNull() ?: 1
                Operation.reset(); Operation.busy.value = true
                Background.scope.launch {
                    result = try {
                        Background.working(ctx) { directInstall(ctx.cacheDir, source, index, image, gb) }
                    } finally { Operation.busy.value = false }
                }
            }, Modifier.fillMaxWidth(), enabled = source.isNotBlank() && gb in 20..2000 && !Operation.busy.value) { Text("Create Windows disk") }
            if (result.isNotEmpty()) Text(result)
        }
    }
}
