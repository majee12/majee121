package com.example.imgmounter

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/** Builds a bootable Windows To Go disk image (GPT: 100 MiB FAT32 ESP + NTFS OS volume), optionally flashing to USB OTG. */
suspend fun buildWindowsToGo(
    nativeDir: String,
    wimOrEsd: File,
    editionIndex: Int,
    sizeBytes: Long,
    label: String,
    outImgPath: String,
    usbDrive: UsbDrive?,
    usbSink: UsbSink?,
    opts: BootOptions,
    cancel: () -> Boolean,
    progress: (String, Float) -> Unit
): String {
    val totalSectors = sizeBytes / 512
    val espStart = 2048L
    val espSectors = 204800L // 100 MiB FAT32 ESP
    val osStart = espStart + espSectors
    val osSectors = totalSectors - osStart - 34L
    if (osSectors < (12L shl 21)) throw IOException("Target size must be at least 14 GB for Windows To Go")

    progress("Creating GPT disk layout", 0.02f)
    val f = q(outImgPath)
    Root.run("rm -f $f && truncate -s $sizeBytes $f")

    val diskGuid = Random.nextBytes(16)
    val espGuid = Random.nextBytes(16)
    val osPartGuid = Random.nextBytes(16)
    writeGptWithGuids(outImgPath, totalSectors, diskGuid, espStart, espSectors, espGuid, osStart, osSectors, osPartGuid, label)

    val mntBase = "/data/local/tmp/wtg_mnt"
    val espMnt = "$mntBase/esp"
    val osMnt = "$mntBase/os"
    val binDir = "/data/local/tmp/wtg_bin"

    try {
        Root.run("""
            mkdir -p $binDir $espMnt $osMnt
            cp ${q("$nativeDir/libmkntfs.so")} $binDir/mkntfs && chmod 755 $binDir/mkntfs
            cp ${q("$nativeDir/libntfs3g.so")} $binDir/ntfs-3g && chmod 755 $binDir/ntfs-3g
            cp ${q("$nativeDir/libwimapply.so")} $binDir/wimapply && chmod 755 $binDir/wimapply
        """.trimIndent())

        progress("Formatting ESP (FAT32) & OS (NTFS)", 0.06f)
        val (_, loopsOut) = Root.run("""
            L1=$(losetup -f) && losetup -o ${espStart * 512} --sizelimit ${espSectors * 512} "$L1" $f || exit 1
            L2=$(losetup -f) && losetup -o ${osStart * 512} --sizelimit ${osSectors * 512} "$L2" $f || { losetup -d "$L1"; exit 1; }
            newfs_msdos -F 32 -L "SYSTEM" "$L1" >/dev/null 2>&1 || mkfs.vfat -F 32 -n "SYSTEM" "$L1" >/dev/null 2>&1 || exit 1
            $binDir/mkntfs -f -F -L ${q(label.take(32))} "$L2" >/dev/null 2>&1 || exit 1
            mount -t vfat "$L1" $espMnt || exit 1
            mount -t ntfs3 "$L2" $osMnt 2>/dev/null || $binDir/ntfs-3g "$L2" $osMnt || exit 1
            echo "$L1|$L2"
        """.trimIndent())

        val loops = loopsOut.lines().lastOrNull().orEmpty().split("|")
        if (loops.size < 2 || !loops[0].startsWith("/dev/")) {
            throw IOException("Failed to format/mount virtual partitions: $loopsOut")
        }

        progress("Applying Windows image (this takes several minutes)", 0.12f)
        val idx = if (editionIndex > 0) editionIndex else 1
        val (applyCode, applyOut) = Root.run("$binDir/wimapply ${q(wimOrEsd.absolutePath)} $idx $osMnt 2>&1")
        if (applyCode != 0) throw IOException("wimapply failed: ${applyOut.lines().takeLast(3).joinToString(" ")}")

        progress("Configuring UEFI bootloader & BCD", 0.85f)
        val (_, bootCheck) = Root.run("""
            mkdir -p $espMnt/EFI/Microsoft/Boot $espMnt/EFI/Boot
            cp -r $osMnt/Windows/Boot/EFI/* $espMnt/EFI/Microsoft/Boot/ || exit 1
            cp $osMnt/Windows/Boot/EFI/bootmgfw.efi $espMnt/EFI/Boot/bootx64.efi || exit 1
            cp $osMnt/Windows/Boot/Resources/bootres.dll $espMnt/EFI/Microsoft/Boot/ 2>/dev/null || true
            echo ok
        """.trimIndent())
        if (!bootCheck.endsWith("ok")) throw IOException("Could not copy Windows UEFI boot files from applied image")

        val tmpBcd = "/data/local/tmp/wtg_bcd"
        Root.run("cp $osMnt/Windows/Boot/DVD/EFI/BCD $tmpBcd && chmod 666 $tmpBcd")
        patchBcdPartitionGuids(File(tmpBcd), diskGuid, osPartGuid)
        Root.run("cp $tmpBcd $espMnt/EFI/Microsoft/Boot/BCD && rm -f $tmpBcd")

        buildUnattendXml(opts)?.let { xml ->
            val tmpXml = "/data/local/tmp/wtg_unattend.xml"
            File(tmpXml).writeBytes(xml)
            Root.run("mkdir -p $osMnt/Windows/Panther && cp $tmpXml $osMnt/Windows/Panther/unattend.xml && rm -f $tmpXml")
        }

        progress("Syncing filesystems", 0.92f)
        Root.run("""
            sync
            umount $osMnt 2>/dev/null; umount $espMnt 2>/dev/null
            losetup -d ${q(loops[1])} 2>/dev/null; losetup -d ${q(loops[0])} 2>/dev/null
        """.trimIndent())

        if (usbDrive != null && usbSink != null) {
            progress("Writing Windows To Go to USB OTG drive", 0.94f)
            flashBlocking(outImgPath, usbSink, cancel) { done, tot ->
                val fFrac = if (tot > 0) done.toFloat() / tot else 0f
                progress("Writing to USB OTG", 0.94f + fFrac * 0.06f)
            }
            Root.run("rm -f $f")
            return "Windows To Go drive created on ${usbDrive.title}!"
        }

        return "Windows To Go virtual image created at ${disp(outImgPath)}"
    } finally {
        Root.run("""
            umount -l $osMnt 2>/dev/null; umount -l $espMnt 2>/dev/null
            rm -rf $mntBase $binDir
        """.trimIndent())
    }
}

private fun writeGptWithGuids(
    path: String, diskSectors: Long, diskGuid: ByteArray,
    p1Lba: Long, p1Sec: Long, p1Guid: ByteArray,
    p2Lba: Long, p2Sec: Long, p2Guid: ByteArray, label: String
) {
    val entries = ByteArray(128 * 128)
    val eb = ByteBuffer.wrap(entries).order(ByteOrder.LITTLE_ENDIAN)
    fun putPart(idx: Int, type: String, uniq: ByteArray, lba: Long, sec: Long, name: String) {
        val o = idx * 128
        System.arraycopy(guidBytes(type), 0, entries, o, 16)
        System.arraycopy(uniq, 0, entries, o + 16, 16)
        eb.putLong(o + 32, lba); eb.putLong(o + 40, lba + sec - 1)
        val nm = name.toByteArray(Charsets.UTF_16LE)
        System.arraycopy(nm, 0, entries, o + 56, minOf(nm.size, 72))
    }
    putPart(0, GPT_ESP, p1Guid, p1Lba, p1Sec, "EFI System Partition")
    putPart(1, GPT_BASIC, p2Guid, p2Lba, p2Sec, label)

    val arrCrc = crc32(entries)
    fun hdr(my: Long, alt: Long, entLba: Long): ByteArray {
        val h = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        System.arraycopy("EFI PART".toByteArray(Charsets.US_ASCII), 0, h.array(), 0, 8)
        h.putInt(8, 0x00010000); h.putInt(12, 92)
        h.putLong(24, my); h.putLong(32, alt); h.putLong(40, 34); h.putLong(48, diskSectors - 34)
        System.arraycopy(diskGuid, 0, h.array(), 56, 16)
        h.putLong(72, entLba); h.putInt(80, 128); h.putInt(84, 128); h.putInt(88, arrCrc.toInt())
        h.putInt(16, crc32(h.array(), 92).toInt())
        return h.array()
    }
    val mbr = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
    mbr.put(448, 2); mbr.put(450, 0xEE.toByte()); mbr.put(451, 0xFF.toByte()); mbr.put(452, 0xFF.toByte()); mbr.put(453, 0xFF.toByte())
    mbr.putInt(454, 1); mbr.putInt(458, minOf(diskSectors - 1, 0xFFFFFFFFL).toInt())
    mbr.put(510, 0x55); mbr.put(511, 0xAA.toByte())

    RandomAccessFile(path, "rw").use { raf ->
        raf.seek(0); raf.write(mbr.array()); raf.write(hdr(1, diskSectors - 1, 2)); raf.write(entries)
        raf.seek((diskSectors - 33) * 512); raf.write(entries); raf.write(hdr(diskSectors - 1, 1, diskSectors - 33))
    }
}

private fun patchBcdPartitionGuids(bcdFile: File, diskGuid: ByteArray, partGuid: ByteArray) {
    val bytes = bcdFile.readBytes()
    val locator = ByteArray(72)
    System.arraycopy(partGuid, 0, locator, 0, 16)
    System.arraycopy(diskGuid, 0, locator, 24, 16)
    var i = 4096
    while (i + 88 <= bytes.size) {
        if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 4] == 5.toByte() && bytes[i + 8] == 0x58.toByte()) {
            System.arraycopy(locator, 0, bytes, i + 16, 72)
        }
        i += 4
    }
    bcdFile.writeBytes(bytes)
}
