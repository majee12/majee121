package com.example.imgmounter

import android.content.Context
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kotlin.random.Random
import org.json.JSONObject
import org.tukaani.xz.XZInputStream

// ---------------------------------------------------------------------------------------------
// Ventoy install/update over USB OTG. The boot files come from the official GitHub release, so a
// new Ventoy version is picked up without a new app build. Layout follows VentoyWorker.sh.
// ---------------------------------------------------------------------------------------------

private const val API = "https://api.github.com/repos/ventoy/Ventoy/releases/latest"
private const val PART1 = 2048L
private const val EFI_SECTORS = 65536L
private const val CORE_SECTORS = 2047
private const val RSV_LBA = 2040L

class VentoyRelease(val version: String, val url: String, val sha256: String)

/** A downloaded and verified release: the three files an install needs, already unpacked. */
class VentoyFiles(val version: String, private val dir: File) {
    fun boot() = File(dir, "boot.img").readBytes()
    fun core() = File(dir, "core.img").readBytes()
    val disk get() = File(dir, "disk.img")
}

/** What is already on a drive. */
class VentoyOnDrive(val version: String, val gpt: Boolean, val efiStart: Long)

fun versionNewer(a: String, b: String): Boolean {
    val x = a.split('.').map { it.toIntOrNull() ?: 0 }
    val y = b.split('.').map { it.toIntOrNull() ?: 0 }
    for (i in 0 until maxOf(x.size, y.size)) {
        val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
        if (d != 0) return d > 0
    }
    return false
}

private fun http(url: String): HttpURLConnection {
    val c = URL(url).openConnection() as HttpURLConnection
    c.connectTimeout = 15000; c.readTimeout = 30000
    c.setRequestProperty("User-Agent", "ImgMounter")
    if (c.responseCode != 200) throw IOException("GitHub answered ${c.responseCode}. Try again later.")
    return c
}

private fun httpText(url: String) = http(url).inputStream.use { it.readBytes().toString(Charsets.UTF_8) }

fun latestVentoy(): VentoyRelease {
    val j = JSONObject(httpText(API))
    val assets = j.getJSONArray("assets")
    val all = (0 until assets.length()).map { assets.getJSONObject(it) }
    val tar = all.firstOrNull { it.getString("name").endsWith("-linux.tar.gz") }
        ?: throw IOException("The latest release has no Linux package")
    val name = tar.getString("name")
    var sha = tar.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
    if (sha == null) {
        val list = all.firstOrNull { it.getString("name") == "sha256.txt" }
        sha = list?.let { a ->
            httpText(a.getString("browser_download_url")).lines().firstOrNull { it.trim().endsWith(name) }?.trim()?.substringBefore(' ')
        }
    }
    if (sha == null) throw IOException("The release has no checksum, so it can't be verified")
    return VentoyRelease(j.getString("tag_name").removePrefix("v"), tar.getString("browser_download_url"), sha.lowercase())
}

private fun root(ctx: Context) = File(ctx.filesDir, "ventoy")

/** The newest release kept on the phone, usable offline. */
fun cachedVentoy(ctx: Context): VentoyFiles? {
    var best: File? = null
    for (d in root(ctx).listFiles().orEmpty()) {
        if (!d.isDirectory || !d.name.first().isDigit()) continue
        if (best == null || versionNewer(d.name, best.name)) best = d
    }
    return best?.let { VentoyFiles(it.name, it) }
}

fun downloadVentoy(ctx: Context, r: VentoyRelease, cancel: () -> Boolean, progress: (Float) -> Unit): VentoyFiles {
    if (!r.version.matches(Regex("[0-9]+(\\.[0-9]+)*"))) throw IOException("Unexpected version name: ${r.version}")
    val done = File(root(ctx), r.version)
    if (done.isDirectory) return VentoyFiles(r.version, done)
    val tmp = File(root(ctx), "tmp")
    tmp.deleteRecursively()
    if (!tmp.mkdirs()) throw IOException("Can't create the download folder")
    try {
        val archive = File(tmp, "release.tar.gz")
        val md = MessageDigest.getInstance("SHA-256")
        val c = http(r.url)
        val total = c.contentLength.toLong()
        c.inputStream.use { inp ->
            archive.outputStream().use { out ->
                val buf = ByteArray(65536)
                var got = 0L
                while (true) {
                    if (cancel()) throw IOException("Cancelled")
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n); md.update(buf, 0, n); got += n
                    Live.bytes(got.toLong()); Live.add("Ventoy " + r.version + " download")
                    progress(if (total > 0) got.toFloat() / total else -1f)
                }
            }
        }
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        if (sha != r.sha256) throw IOException("Checksum mismatch: the download is damaged or altered")
        untar(archive, tmp)
        archive.delete()
        // A release with a different layout is refused instead of being written to a drive.
        if (File(tmp, "boot.img").length() < 446 || File(tmp, "core.img").length() != CORE_SECTORS * 512L ||
            File(tmp, "disk.img").length() != EFI_SECTORS * 512
        ) throw IOException("Ventoy ${r.version} has a layout this app doesn't support. Update the app.")
        if (!tmp.renameTo(done)) throw IOException("Can't save the release")
        return VentoyFiles(r.version, done)
    } finally { tmp.deleteRecursively() }
}

private fun untar(archive: File, out: File) {
    DataInputStream(GZIPInputStream(BufferedInputStream(archive.inputStream()))).use { tar ->
        val h = ByteArray(512)
        var found = 0
        while (found < 3) {
            tar.readFully(h)
            if (h[0] == 0.toByte()) break
            val name = String(h, 0, 100, Charsets.US_ASCII).substringBefore('\u0000')
            val size = String(h, 124, 12, Charsets.US_ASCII).trim(' ', '\u0000').ifEmpty { "0" }.toLong(8)
            var left = size
            val part = object : InputStream() {
                override fun read(): Int = if (left <= 0) -1 else tar.read().also { if (it >= 0) left-- }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (left <= 0) return -1
                    val n = tar.read(b, off, minOf(len.toLong(), left).toInt())
                    if (n > 0) left -= n
                    return n
                }
            }
            val target = when {
                name.endsWith("/boot/boot.img") -> "boot.img"
                name.endsWith("/boot/core.img.xz") -> "core.img"
                name.endsWith("/ventoy/ventoy.disk.img.xz") -> "disk.img"
                else -> null
            }
            if (target != null) {
                val src = if (name.endsWith(".xz")) XZInputStream(part) else part
                File(out, target).outputStream().use { src.copyTo(it, 65536) }
                found++
            }
            // Skip whatever is left of this entry plus its padding to 512 bytes.
            var skip = left + (512 - size % 512) % 512
            val junk = ByteArray(65536)
            while (skip > 0) { val n = minOf(skip, junk.size.toLong()).toInt(); tar.readFully(junk, 0, n); skip -= n }
        }
        if (found != 3) throw IOException("The release package is missing boot files")
    }
}

/** An existing raw image used like a drive. It is never resized. */
class FileDisk(file: File) : BlockDev {
    private val f = RandomAccessFile(file, "rw")
    override val blockSize = 512
    override val blocks = f.length() / 512
    private fun at(lba: Long, len: Int) {
        if (lba < 0 || lba + len / 512 > blocks) throw IOException("Access past the end of the image")
        f.seek(lba * 512)
    }
    override fun read(lba: Long, data: ByteArray, off: Int, len: Int) { at(lba, len); f.readFully(data, off, len) }
    override fun write(lba: Long, data: ByteArray, off: Int, len: Int) { at(lba, len); f.write(data, off, len) }
    override fun sync() = f.fd.sync()
    override fun close() = f.close()
}

/** Lets AtSink stream a volume onto a block device; it only ever calls writeAt(). */
private class DevSink(private val dev: BlockDev) : Sink {
    override val capacity get() = dev.blocks * dev.blockSize
    override val sparse = false
    override val logicalSector get() = dev.blockSize
    override fun writeAt(offset: Long, data: ByteArray) = dev.write(offset / 512, data, 0, data.size)
    override fun write(b: ByteArray, off: Int, len: Int) { throw IOException("Sequential writes aren't used here") }
    override fun zeros(n: Long) { throw IOException("Sequential writes aren't used here") }
    override fun finish() = dev.sync()
    override fun close() { }
}

private fun BlockDev.sectors(lba: Long, count: Int) = ByteArray(count * 512).also { read(lba, it, 0, it.size) }

private fun check512(disk: BlockDev) {
    if (disk.blockSize != 512) throw IOException("Only drives with 512-byte sectors are supported")
}

/** Null when the drive doesn't have a Ventoy layout. */
fun detectVentoy(disk: BlockDev): VentoyOnDrive? {
    check512(disk)
    val mbr = disk.sectors(0, 1)
    if (mbr[510] != 0x55.toByte() || mbr[511] != 0xAA.toByte()) return null
    val gpt = mbr[450] == 0xEE.toByte()
    val start: Long
    if (gpt) {
        val e = ByteBuffer.wrap(disk.sectors(2, 1)).order(ByteOrder.LITTLE_ENDIAN)
        start = e.getLong(128 + 32)
        val name = String(e.array(), 128 + 56, 14, Charsets.UTF_16LE)
        if (e.getLong(32) != PART1 || name != "VTOYEFI" || e.getLong(128 + 40) - start + 1 != EFI_SECTORS) return null
    } else {
        val m = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)
        start = m.getInt(470).toLong() and 0xFFFFFFFFL
        val len = m.getInt(474).toLong() and 0xFFFFFFFFL
        if (m.getInt(454).toLong() != PART1 || mbr[466] != 0xEF.toByte() || len != EFI_SECTORS) return null
    }
    if (start < PART1 || start + EFI_SECTORS > disk.blocks) return null
    // grub.cfg inside VTOYEFI carries the version.
    val pattern = Regex("VENTOY_VERSION=\"([0-9.]+)\"")
    var carry = ""
    var at = 0L
    while (at < EFI_SECTORS) {
        val text = carry + String(disk.sectors(start + at, 2048), Charsets.ISO_8859_1)
        pattern.find(text)?.let { return VentoyOnDrive(it.groupValues[1], gpt, start) }
        carry = text.takeLast(64)
        at += 2048
    }
    return null
}

private fun writeEfi(disk: BlockDev, image: File, start: Long, progress: (Float) -> Unit) {
    DataInputStream(image.inputStream()).use { inp ->
        val buf = ByteArray(1 shl 20)
        var at = 0L
        while (at < EFI_SECTORS) {
            inp.readFully(buf)
            disk.write(start + at, buf, 0, buf.size)
            at += buf.size / 512
            Live.bytes(at.toLong() * 512); Live.add("ventoy.disk.img")
        progress(at.toFloat() / EFI_SECTORS)
        }
    }
}

/** Erases the drive: exFAT partition "Ventoy" for ISO files, then the 32 MB VTOYEFI partition. */
fun installVentoy(disk: BlockDev, files: VentoyFiles, gpt: Boolean, cancel: () -> Boolean, progress: (Float) -> Unit) {
    check512(disk)
    val total = disk.blocks
    if (total < (1L shl 30) / 512) throw IOException("The drive is too small (1 GB or more is needed)")
    if (!gpt && total > 0xFFFFFFFFL) throw IOException("Drives over 2 TB need GPT")
    val efi = (total - (if (gpt) 33 else 0) - EFI_SECTORS) / 8 * 8
    val size1 = efi - PART1
    val boot = files.boot()
    val core = files.core()

    // Remove the old partition tables first, so a half-written drive is never mistaken for a good one.
    disk.write(0, ByteArray(34 * 512), 0, 34 * 512)
    disk.write(total - 33, ByteArray(33 * 512), 0, 33 * 512)

    val at = AtSink(DevSink(disk), PART1 * 512)
    // 1 MB clusters above 256 GB keep the in-memory allocation table small enough for a phone.
    val spc = if (size1 > (256L shl 30) / 512) 2048 else 0
    buildExFat(FNode("", true), size1, "Ventoy", PART1, spc).write(at, cancel) { }
    at.finish()
    writeEfi(disk, files.disk, efi, progress)
    if (cancel()) throw IOException("Cancelled")

    val first: ByteArray
    if (gpt) {
        val (head, tail) = gptLayoutN(
            listOf(GptPart(GPT_BASIC, PART1, size1, "Ventoy"), GptPart(GPT_BASIC, efi, EFI_SECTORS, "VTOYEFI", Long.MIN_VALUE)), total
        )
        core[500] = 0x23
        disk.write(34, core, 0, (CORE_SECTORS - 33) * 512)
        disk.write(total - 33, tail, 0, tail.size)
        disk.write(1, head, 512, 33 * 512)
        first = head.copyOf(512)
    } else {
        disk.write(1, core, 0, core.size)
        first = ByteArray(512)
        val m = ByteBuffer.wrap(first).order(ByteOrder.LITTLE_ENDIAN)
        fun entry(o: Int, active: Int, type: Int, lba: Long, n: Long) {
            m.put(o, active.toByte()); m.put(o + 1, 0xFE.toByte()); m.put(o + 2, 0xFF.toByte()); m.put(o + 3, 0xFF.toByte())
            m.put(o + 4, type.toByte()); m.put(o + 5, 0xFE.toByte()); m.put(o + 6, 0xFF.toByte()); m.put(o + 7, 0xFF.toByte())
            m.putInt(o + 8, lba.toInt()); m.putInt(o + 12, n.toInt())
        }
        entry(446, 0x80, 0x07, PART1, size1)
        entry(462, 0x00, 0xEF, efi, EFI_SECTORS)
        first[510] = 0x55; first[511] = 0xAA.toByte()
    }
    System.arraycopy(boot, 0, first, 0, 446)
    if (gpt) first[92] = 0x22
    Random.nextBytes(16).copyInto(first, 384)      // Ventoy disk UUID
    Random.nextBytes(4).copyInto(first, 440)       // disk signature
    disk.write(0, first, 0, 512)
    disk.sync()
}

/** Replaces only the boot files. The partition table and the ISO partition are not touched. */
fun updateVentoy(disk: BlockDev, on: VentoyOnDrive, files: VentoyFiles, progress: (Float) -> Unit) {
    val boot = files.boot()
    val core = files.core()
    val first = disk.sectors(0, 1)
    val reserved = disk.sectors(RSV_LBA, 8)
    val uuid = first.copyOfRange(384, 400)
    System.arraycopy(boot, 0, first, 0, 440)        // disk signature and partition table stay
    uuid.copyInto(first, 384)
    // As VentoyWorker.sh does: if only the VTOYEFI partition is marked active, move the flag to the first.
    if (!on.gpt && first[446] == 0.toByte() && first[462] == 0x80.toByte()) {
        first[446] = 0x80.toByte(); first[462] = 0
    }
    writeEfi(disk, files.disk, on.efiStart, progress)
    if (on.gpt) {
        first[92] = 0x22
        core[500] = 0x23
        disk.write(34, core, 0, (CORE_SECTORS - 33) * 512)
    } else disk.write(1, core, 0, core.size)
    disk.write(RSV_LBA, reserved, 0, reserved.size)
    disk.write(0, first, 0, 512)
    disk.sync()
}
