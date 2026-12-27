package com.example.imgmounter

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private const val OC_API = "https://api.github.com/repos/acidanthera/OpenCorePkg/releases/latest"

internal fun ghOpen(url: String): HttpURLConnection {
    val c = URL(url).openConnection() as HttpURLConnection
    c.connectTimeout = 15000; c.readTimeout = 30000
    c.setRequestProperty("User-Agent", "ImgMounter")
    if (c.responseCode != 200) throw IOException("GitHub answered ${c.responseCode}. Try again later.")
    return c
}

/** Downloads the newest OpenCore release (once), checks it and unpacks the parts the app uses. */
suspend fun downloadOpenCore(cacheDir: File): File = withContext(Dispatchers.IO) {
    val release = JSONObject(ghOpen(OC_API).inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
    val version = release.getString("tag_name")
    val out = File(cacheDir, "opencore/$version")
    if (File(out, "done").exists()) return@withContext out
    val assets = release.getJSONArray("assets")
    val asset = (0 until assets.length()).map { assets.getJSONObject(it) }
        .firstOrNull { it.getString("name").endsWith("-RELEASE.zip") } ?: throw IOException("The latest release has no RELEASE zip")
    val expected = asset.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
        ?: throw IOException("The release has no checksum, so it can't be verified")
    out.deleteRecursively(); out.mkdirs()
    // Downloaded outside [out], which is cleared above, so a partial file survives for the next try.
    val zip = File(cacheDir, "dl/OpenCore-$version.zip")
    val job = currentCoroutineContext()
    Downloads.fetch(asset.getString("browser_download_url"), zip, "OpenCore $version", { !job.isActive })
    val hash = MessageDigest.getInstance("SHA-256")
    zip.inputStream().use { input ->
        val buf = ByteArray(1 shl 16)
        while (true) { val n = input.read(buf); if (n < 0) break; hash.update(buf, 0, n) }
    }
    if (!hash.digest().joinToString("") { "%02x".format(it) }.equals(expected, ignoreCase = true)) {
        zip.delete(); out.deleteRecursively(); throw IOException("The download failed its checksum")
    }
    ZipInputStream(zip.inputStream().buffered()).use { z ->
        while (true) {
            val e = z.nextEntry ?: break
            val wanted = e.name.startsWith("X64/EFI/") || e.name.startsWith("Utilities/LegacyBoot/") || e.name == "Docs/Sample.plist"
            if (e.isDirectory || !wanted) continue
            val target = File(out, e.name)
            if (!target.canonicalPath.startsWith(out.canonicalPath + File.separator)) throw IOException("Unsafe path in the zip")
            target.parentFile?.mkdirs()
            target.outputStream().use { z.copyTo(it) }
        }
    }
    zip.delete()
    File(out, "done").createNewFile()
    out
}

/** Puts the downloaded OpenCore on the mounted EFI partition. An existing config.plist, kexts and ACPI files are kept. */
suspend fun installOpenCore(cacheDir: File): String {
    val source = try { downloadOpenCore(cacheDir) } catch (e: Exception) { return "Could not download OpenCore: ${e.message}" }
    val script = """
        S={{SRC}}; M={{MP}}
        fail() { echo "@1"; exit 1; }
        grep -q " @M " /proc/mounts || fail "Mount an EFI partition first"
        if [ -d "@M/EFI" ]; then
          cp -r "@M/EFI" "@M/EFI-backup-@(date +%s)" || fail "Could not back up the existing EFI folder (partition full?)"
        fi
        mkdir -p "@M/EFI/BOOT" "@M/EFI/OC"
        if [ -f "@M/EFI/OC/config.plist" ]; then
          cp "@S/X64/EFI/BOOT/BOOTx64.efi" "@M/EFI/BOOT/" && cp "@S/X64/EFI/OC/OpenCore.efi" "@M/EFI/OC/" || fail "Copy failed"
          for d in Drivers Tools; do
            for f in "@M/EFI/OC/@d"/*.efi; do
              n=@{f##*/}
              [ -f "@S/X64/EFI/OC/@d/@n" ] && { cp "@S/X64/EFI/OC/@d/@n" "@f" || fail "Copy failed"; }
            done
          done
          sync
          echo "Updated OpenCore to {{VER}}. Your config.plist was kept; check it matches this version"
        else
          cp -r "@S/X64/EFI/." "@M/EFI/" && cp "@S/Docs/Sample.plist" "@M/EFI/OC/config.plist" || fail "Copy failed: is the EFI partition big enough?"
          sync
          echo "Installed OpenCore {{VER}}. Replace OC/config.plist with one made for your machine before booting"
        fi
    """.trimIndent().replace("@", "$").replace("{{MP}}", EFI_MOUNT).replace("{{SRC}}", q(source.absolutePath)).replace("{{VER}}", source.name)
    return Root.run(ns(script)).second.trim()
}

/**
 * OpenCore's Legacy BIOS boot (DuetPkg), done the way its BootInstall script does it: boot0 into the
 * MBR's code area, boot1f32 into the EFI partition's boot sector, and the "boot" file on that partition.
 */
suspend fun addLegacyBoot(cacheDir: File, disk: String, usb: Boolean): String {
    val source = try { downloadOpenCore(cacheDir) } catch (e: Exception) { return "Could not download OpenCore: ${e.message}" }
    val files = File(source, "Utilities/LegacyBoot").listFiles().orEmpty()
    fun file(name: String) = files.firstOrNull { it.name.equals(name, ignoreCase = true) }
    val boot0 = file("boot0"); val boot1 = file("boot1f32"); val boot = file("bootX64")
    if (boot0 == null || boot1 == null || boot == null) return "This OpenCore release has no legacy boot files"

    val mounted = mountEfi(disk, usb)
    if (!mounted.startsWith("Mounted")) return mounted
    // Keep the first copy of both boot sectors, so they can be put back.
    val head = readSectors(disk, 0, 34)
    val esp = findEsp(head) ?: return "No EFI partition found on this disk"
    val first = esp.first / 512
    val (copied, _) = Root.run(ns(
        "[ -f $EFI_MOUNT/mbr-backup.bin ] || dd if=${q(disk)} of=$EFI_MOUNT/mbr-backup.bin bs=512 count=1 2>/dev/null; " +
        "[ -f $EFI_MOUNT/pbr-backup.bin ] || dd if=${q(disk)} of=$EFI_MOUNT/pbr-backup.bin bs=512 skip=$first count=1 2>/dev/null; " +
        "cp ${q(boot.absolutePath)} $EFI_MOUNT/boot && sync"))
    val unmounted = unmountEfi()
    if (copied != 0) return "Could not copy the boot file to the EFI partition"
    if (!unmounted.startsWith("Unmounted")) return unmounted

    val mbr = head.copyOfRange(0, 512)
    val pbr = readSectors(disk, first, 1)
    if (pbr.size != 512 || String(pbr, 82, 5, Charsets.US_ASCII) != "FAT32") return "The EFI partition must be FAT32 for legacy boot"
    val newPbr = boot1.readBytes().copyOf(512)
    System.arraycopy(pbr, 3, newPbr, 3, 87)          // the partition's own FAT32 description
    Random.nextBytes(newPbr, 496, 510)
    newPbr[510] = 0x55; newPbr[511] = 0xAA.toByte()
    boot0.readBytes().copyInto(mbr, 0, 0, 440)       // disk signature and partition table stay
    mbr[510] = 0x55; mbr[511] = 0xAA.toByte()
    if ((mbr[450].toInt() and 0xff) != 0xEE) {       // MBR disk: make the EFI partition the active one
        for (i in 0 until 4) {
            val at = 446 + i * 16
            var start = 0L
            for (b in 3 downTo 0) start = (start shl 8) or (mbr[at + 8 + b].toLong() and 0xff)
            mbr[at] = if (start == first && mbr[at + 4] != 0.toByte()) 0x80.toByte() else 0
        }
    }
    if (!writeSector(cacheDir, disk, first, newPbr) || !writeSector(cacheDir, disk, 0, mbr)) return "Could not write the boot sectors"
    return "Added OpenCore legacy boot. The old boot sectors are saved on the EFI partition"
}

private suspend fun readSectors(disk: String, start: Long, count: Int): ByteArray {
    val (_, text) = Root.run(ns("dd if=${q(disk)} bs=512 skip=$start count=$count 2>/dev/null | base64"))
    return try { android.util.Base64.decode(text, android.util.Base64.DEFAULT) } catch (e: IllegalArgumentException) { ByteArray(0) }
}

private suspend fun writeSector(cacheDir: File, disk: String, sector: Long, data: ByteArray): Boolean {
    val temp = File(cacheDir, "sector.bin")
    temp.writeBytes(data)
    val (c, _) = Root.run(ns("dd if=${q(temp.absolutePath)} of=${q(disk)} bs=512 seek=$sector count=1 conv=notrunc 2>/dev/null && sync"))
    temp.delete()
    return c == 0
}
