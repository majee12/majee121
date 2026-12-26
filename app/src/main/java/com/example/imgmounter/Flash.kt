package com.example.imgmounter

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Base64
import java.io.DataInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

// ---------------------------------------------------------------------------------------------
// USB mass storage over OTG (Android USB Host API, Bulk-Only Transport + SCSI). No root needed.
// ---------------------------------------------------------------------------------------------

class UsbDrive(val device: UsbDevice, val intf: UsbInterface) {
    val title: String
        get() = try {
            listOfNotNull(device.manufacturerName, device.productName).joinToString(" ").ifBlank { "USB drive" }
        } catch (e: Exception) { "USB drive" }
}

fun listUsbDrives(ctx: Context): List<UsbDrive> {
    val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
    val out = ArrayList<UsbDrive>()
    for (d in um.deviceList.values) {
        for (i in 0 until d.interfaceCount) {
            val f = d.getInterface(i)
            if (f.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE && f.interfaceSubclass == 6 && f.interfaceProtocol == 0x50) {
                out.add(UsbDrive(d, f)); break
            }
        }
    }
    return out
}

suspend fun requestUsbPermission(ctx: Context, d: UsbDevice): Boolean {
    val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
    if (um.hasPermission(d)) return true
    return suspendCancellableCoroutine { cont ->
        val action = ctx.packageName + ".USB_PERMISSION"
        val rcv = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                try { ctx.unregisterReceiver(this) } catch (e: Exception) { }
                if (cont.isActive) cont.resume(i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
        val filter = IntentFilter(action)
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rcv, filter, Context.RECEIVER_NOT_EXPORTED)
        else ctx.registerReceiver(rcv, filter)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(ctx, 0, Intent(action).setPackage(ctx.packageName), flags)
        cont.invokeOnCancellation { try { ctx.unregisterReceiver(rcv) } catch (e: Exception) { } }
        um.requestPermission(d, pi)
    }
}

/** Sector access to a USB drive or a raw image file. */
interface BlockDev {
    val blockSize: Int
    val blocks: Long
    fun read(lba: Long, data: ByteArray, off: Int, len: Int)
    fun write(lba: Long, data: ByteArray, off: Int, len: Int)
    fun sync()
    fun close()
}

/** A raw block device behind a USB mass-storage interface. */
class UsbDisk private constructor(
    private val conn: UsbDeviceConnection, private val intf: UsbInterface,
    private val inEp: UsbEndpoint, private val outEp: UsbEndpoint
) : BlockDev {
    override var blockSize = 512
        private set
    override var blocks = 0L
        private set
    private var tag = 1

    companion object {
        fun open(ctx: Context, drive: UsbDrive): UsbDisk {
            val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
            val conn = um.openDevice(drive.device) ?: throw IOException("Could not open the USB device")
            val intf = drive.intf
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (k in 0 until intf.endpointCount) {
                val e = intf.getEndpoint(k)
                if (e.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (e.direction == UsbConstants.USB_DIR_IN) inEp = e else outEp = e
                }
            }
            if (inEp == null || outEp == null) { conn.close(); throw IOException("The drive has no bulk endpoints") }
            if (!conn.claimInterface(intf, true)) { conn.close(); throw IOException("Could not claim the USB interface") }
            val disk = UsbDisk(conn, intf, inEp, outEp)
            try { disk.init() } catch (e: Exception) { disk.close(); throw e }
            return disk
        }
    }

    private fun clearHalt(ep: UsbEndpoint) { conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 5000) }
    private fun resetRecovery() {
        conn.controlTransfer(0x21, 0xFF, 0, intf.id, null, 0, 5000)
        clearHalt(inEp); clearHalt(outEp)
    }

    private fun bulkOut(buf: ByteArray, off: Int, len: Int) {
        var p = 0
        while (p < len) {
            val r = conn.bulkTransfer(outEp, buf, off + p, minOf(16384, len - p), 15000)
            if (r < 0) throw IOException("USB write failed")
            p += r
        }
    }
    private fun bulkIn(buf: ByteArray, off: Int, len: Int) {
        var p = 0
        while (p < len) {
            val r = conn.bulkTransfer(inEp, buf, off + p, minOf(16384, len - p), 15000)
            if (r < 0) throw IOException("USB read failed")
            if (r == 0) break
            p += r
        }
    }

    /** Runs one SCSI command through Bulk-Only Transport; returns the CSW status (0 = good). */
    private fun scsi(cdb: ByteArray, dirIn: Boolean, data: ByteArray?, off: Int, len: Int): Int {
        try {
            val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN)
            val t = tag++
            cbw.putInt(0, 0x43425355); cbw.putInt(4, t); cbw.putInt(8, len)
            cbw.put(12, if (dirIn) 0x80.toByte() else 0.toByte()); cbw.put(13, 0.toByte()); cbw.put(14, cdb.size.toByte())
            System.arraycopy(cdb, 0, cbw.array(), 15, cdb.size)
            bulkOut(cbw.array(), 0, 31)
            if (len > 0 && data != null) { if (dirIn) bulkIn(data, off, len) else bulkOut(data, off, len) }
            val csw = ByteArray(13)
            var n = conn.bulkTransfer(inEp, csw, 13, 15000)
            if (n < 0) { clearHalt(inEp); n = conn.bulkTransfer(inEp, csw, 13, 15000) }
            if (n != 13) throw IOException("Bad USB status")
            val bb = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
            if (bb.getInt(0) != 0x53425355 || bb.getInt(4) != t) throw IOException("Bad USB status signature")
            return csw[12].toInt()
        } catch (e: IOException) {
            try { resetRecovery() } catch (x: Exception) { }
            throw e
        }
    }

    private fun senseKey(): String {
        val d = ByteArray(18)
        try { scsi(byteArrayOf(0x03, 0, 0, 0, 18, 0), true, d, 0, 18) } catch (e: Exception) { return "?" }
        return "key=${d[2].toInt() and 0x0F} asc=${d[12].toInt() and 0xFF}/${d[13].toInt() and 0xFF}"
    }

    private fun init() {
        var ready = false
        for (i in 0 until 12) {
            if (scsi(ByteArray(6), false, null, 0, 0) == 0) { ready = true; break }
            senseKey(); Thread.sleep(500)
        }
        if (!ready) throw IOException("The drive isn't ready (is a card inserted?)")
        val cap = ByteArray(8)
        val cdb = ByteArray(10); cdb[0] = 0x25
        if (scsi(cdb, true, cap, 0, 8) != 0) throw IOException("Could not read the drive size")
        val bb = ByteBuffer.wrap(cap)
        val last = bb.getInt(0).toLong() and 0xFFFFFFFFL
        blockSize = bb.getInt(4)
        blocks = last + 1
        if (last == 0xFFFFFFFFL) {
            val c16 = ByteArray(16); c16[0] = 0x9E.toByte(); c16[1] = 0x10; c16[13] = 32
            val d = ByteArray(32)
            if (scsi(c16, true, d, 0, 32) != 0) throw IOException("Could not read the drive size")
            val b2 = ByteBuffer.wrap(d)
            blocks = b2.getLong(0) + 1; blockSize = b2.getInt(8)
        }
        if (blockSize < 512 || blockSize > 65536) throw IOException("Unsupported block size $blockSize")
    }

    /** Writes [len] bytes (a multiple of the block size) starting at block [lba]. */
    override fun write(lba: Long, data: ByteArray, off: Int, len: Int) {
        require(len % blockSize == 0)
        val maxBytes = (minOf(262144L, 65535L * blockSize) / blockSize * blockSize).toInt()
        var done = 0
        var cur = lba
        while (done < len) {
            val n = minOf(maxBytes, len - done)
            val cnt = n / blockSize
            val cdb: ByteArray
            if (cur + cnt < 0xFFFFFFFFL) {
                cdb = ByteArray(10); cdb[0] = 0x2A
                ByteBuffer.wrap(cdb).putInt(2, cur.toInt()).putShort(7, cnt.toShort())
            } else {
                cdb = ByteArray(16); cdb[0] = 0x8A.toByte()
                ByteBuffer.wrap(cdb).putLong(2, cur).putInt(10, cnt)
            }
            val st = scsi(cdb, false, data, off + done, n)
            if (st != 0) throw IOException("Write failed at block $cur (${senseKey()})")
            done += n; cur += cnt
        }
    }

    /** Reads [len] bytes (a multiple of the block size) starting at block [lba]. */
    override fun read(lba: Long, data: ByteArray, off: Int, len: Int) {
        require(len % blockSize == 0)
        val maxBytes = 65536 / blockSize * blockSize
        var done = 0
        var cur = lba
        while (done < len) {
            val n = minOf(maxBytes, len - done)
            val cnt = n / blockSize
            val cdb: ByteArray
            if (cur + cnt < 0xFFFFFFFFL) {
                cdb = ByteArray(10); cdb[0] = 0x28
                ByteBuffer.wrap(cdb).putInt(2, cur.toInt()).putShort(7, cnt.toShort())
            } else {
                cdb = ByteArray(16); cdb[0] = 0x88.toByte()
                ByteBuffer.wrap(cdb).putLong(2, cur).putInt(10, cnt)
            }
            if (scsi(cdb, true, data, off + done, n) != 0) throw IOException("Read failed at block $cur (${senseKey()})")
            done += n; cur += cnt
        }
    }

    override fun sync() { try { scsi(ByteArray(10).also { it[0] = 0x35 }, false, null, 0, 0) } catch (e: Exception) { } }

    override fun close() {
        try { conn.releaseInterface(intf) } catch (e: Exception) { }
        try { conn.close() } catch (e: Exception) { }
    }
}

// ---------------------------------------------------------------------------------------------
// Sinks: where the image bytes go (a USB drive or a virtual .img file)
// ---------------------------------------------------------------------------------------------

interface Sink {
    val capacity: Long
    val sparse: Boolean
    val logicalSector: Int
    fun writeAt(offset: Long, data: ByteArray)
    fun write(b: ByteArray, off: Int, len: Int)
    fun zeros(n: Long)
    fun finish()
    fun close()
}

class UsbSink(private val disk: UsbDisk) : Sink {
    override val capacity: Long = disk.blocks * disk.blockSize
    override val sparse: Boolean = false
    override val logicalSector: Int = disk.blockSize
    private val cap = (1 shl 20) / disk.blockSize * disk.blockSize
    private val buf = ByteArray(cap)
    private var fill = 0
    private var lba = 0L
    private var written = 0L
    override fun write(b: ByteArray, off: Int, len: Int) {
        written += len
        if (written > capacity) throw IOException("The image is larger than the drive")
        var o = off; var left = len
        while (left > 0) {
            val n = minOf(left, cap - fill)
            System.arraycopy(b, o, buf, fill, n)
            fill += n; o += n; left -= n
            if (fill == cap) flush()
        }
    }
    private fun flush() {
        if (fill == 0) return
        val padded = (fill + disk.blockSize - 1) / disk.blockSize * disk.blockSize
        java.util.Arrays.fill(buf, fill, padded, 0)
        disk.write(lba, buf, 0, padded)
        lba += padded / disk.blockSize
        fill = 0
    }
    override fun zeros(n: Long) {
        val z = ByteArray(65536)
        var left = n
        while (left > 0) { val k = minOf(left, z.size.toLong()).toInt(); write(z, 0, k); left -= k }
    }
    override fun writeAt(offset: Long, data: ByteArray) {
        flush()
        if (offset % disk.blockSize != 0L || data.size % disk.blockSize != 0) throw IOException("Unaligned write")
        disk.write(offset / disk.blockSize, data, 0, data.size)
    }
    override fun finish() { flush(); disk.sync() }
    override fun close() = disk.close()
}

class FileSink(private val path: String, private val extraBytes: Long) : Sink {
    override val capacity: Long = Long.MAX_VALUE
    override val sparse: Boolean = true
    override val logicalSector: Int = 512
    private val f = RandomAccessFile(path, "rw")
    override fun write(b: ByteArray, off: Int, len: Int) { f.write(b, off, len) }
    override fun zeros(n: Long) { f.seek(f.filePointer + n) }                     // sparse
    override fun writeAt(offset: Long, data: ByteArray) { val p = f.filePointer; f.seek(offset); f.write(data); f.seek(p) }
    override fun finish() { f.setLength(maxOf(f.length(), f.filePointer + extraBytes)) }
    override fun close() { try { f.close() } catch (e: Exception) { } }
}

// ---------------------------------------------------------------------------------------------
// Apple DMG (UDIF) -> raw disk image
// ---------------------------------------------------------------------------------------------

class UdifChunk(val type: Long, val sector: Long, val sectors: Long, val off: Long, val len: Long)
class Udif(val chunks: List<UdifChunk>, val totalSectors: Long)

fun parseUdif(raf: RandomAccessFile): Udif {
    val size = raf.length()
    if (size < 1024) throw IOException("Not an Apple disk image")
    val k = ByteArray(512)
    raf.seek(size - 512); raf.readFully(k)
    val bb = ByteBuffer.wrap(k)
    if (bb.getInt(0) != 0x6B6F6C79) throw IOException("Not an Apple UDIF disk image (no 'koly' trailer)")
    val dataFork = bb.getLong(24)
    val xmlOff = bb.getLong(216); val xmlLen = bb.getLong(224)
    if (xmlLen <= 0 || xmlLen > (64L shl 20)) throw IOException("This DMG variant has no block map")
    val x = ByteArray(xmlLen.toInt())
    raf.seek(xmlOff); raf.readFully(x)
    val text = String(x, Charsets.UTF_8)
    val chunks = ArrayList<UdifChunk>()
    for (m in Regex("<data>([^<]*)</data>").findAll(text)) {
        val blob = try { Base64.decode(m.groupValues[1], Base64.DEFAULT) } catch (e: Exception) { continue }
        if (blob.size < 204) continue
        val mb = ByteBuffer.wrap(blob)
        if (mb.getInt(0) != 0x6D697368) continue                       // 'mish'
        val first = mb.getLong(8); val base = mb.getLong(24); val n = mb.getInt(200)
        for (i in 0 until n) {
            val p = 204 + 40 * i
            if (p + 40 > blob.size) break
            val type = mb.getInt(p).toLong() and 0xFFFFFFFFL
            if (type == 0xFFFFFFFFL || type == 0x7FFFFFFEL) continue
            chunks.add(UdifChunk(type, first + mb.getLong(p + 8), mb.getLong(p + 16), dataFork + base + mb.getLong(p + 24), mb.getLong(p + 32)))
        }
    }
    if (chunks.isEmpty()) throw IOException("No data blocks found in this DMG")
    chunks.sortBy { it.sector }
    return Udif(chunks, chunks.maxOf { it.sector + it.sectors })
}

/** Apple Data Compression, used by old disk images (UDCO). */
private fun adcDecode(src: ByteArray, out: ByteArray) {
    var i = 0
    var at = 0
    fun next() = if (i < src.size) src[i++].toInt() and 0xff else throw IOException("Corrupt ADC block in the DMG")
    while (at < out.size) {
        val b = next()
        if (b and 0x80 != 0) {
            val n = (b and 0x7f) + 1
            if (i + n > src.size || at + n > out.size) throw IOException("Corrupt ADC block in the DMG")
            System.arraycopy(src, i, out, at, n); i += n; at += n
        } else {
            val n: Int
            val back: Int
            if (b and 0x40 != 0) { n = (b and 0x3f) + 4; back = (next() shl 8) or next() }
            else { n = ((b and 0x3c) shr 2) + 3; back = ((b and 3) shl 8) or next() }
            var from = at - back - 1
            if (from < 0 || at + n > out.size) throw IOException("Corrupt ADC block in the DMG")
            repeat(n) { out[at++] = out[from++] }
        }
    }
}

fun udifConvert(raf: RandomAccessFile, u: Udif, sink: Sink, cancel: () -> Boolean, progress: (Long) -> Unit) {
    var pos = 0L
    val inf = Inflater()
    val tmp = ByteArray(1 shl 20)
    try {
        for (c in u.chunks) {
            if (cancel()) throw IOException("Cancelled")
            if (c.sector > pos) sink.zeros((c.sector - pos) * 512)
            val bytes = c.sectors * 512
            when (c.type) {
                0L, 2L -> sink.zeros(bytes)
                1L -> {
                    raf.seek(c.off)
                    var left = bytes
                    while (left > 0) { val n = minOf(left, tmp.size.toLong()).toInt(); raf.readFully(tmp, 0, n); sink.write(tmp, 0, n); left -= n }
                }
                0x80000004L, 0x80000005L, 0x80000006L, 0x80000008L -> {
                    if (bytes > (64L shl 20) || c.len > (64L shl 20)) throw IOException("DMG block too large")
                    val comp = ByteArray(c.len.toInt())
                    raf.seek(c.off); raf.readFully(comp)
                    val out = ByteArray(bytes.toInt())
                    when (c.type) {
                        0x80000004L -> adcDecode(comp, out)
                        0x80000005L -> {
                            inf.reset(); inf.setInput(comp)
                            var got = 0
                            while (got < out.size) {
                                val n = inf.inflate(out, got, out.size - got)
                                if (n == 0 && (inf.finished() || inf.needsInput())) break
                                got += n
                            }
                            if (got < out.size) throw IOException("Corrupt compressed block in the DMG")
                        }
                        0x80000006L -> DataInputStream(BZip2CompressorInputStream(comp.inputStream())).use { it.readFully(out) }
                        else -> DataInputStream(XZInputStream(comp.inputStream())).use { it.readFully(out) }
                    }
                    sink.write(out, 0, out.size)
                }
                0x80000007L -> throw IOException("This DMG uses LZFSE compression (ULFO), which isn't supported yet")
                else -> throw IOException("Unknown DMG block type 0x" + c.type.toString(16))
            }
            pos = c.sector + c.sectors
            progress(pos * 512)
        }
    } finally { inf.end() }
}

// ---------------------------------------------------------------------------------------------
// The flash itself
// ---------------------------------------------------------------------------------------------

private fun openSource(path: String): Pair<InputStream, Long> {
    val f = File(path)
    if (!f.canRead()) throw IOException("Can't read the file. Allow file access for the app and try again.")
    val lower = path.lowercase()
    return when {
        lower.endsWith(".gz") -> GZIPInputStream(BufferedInputStream(FileInputStream(f), 1 shl 20), 1 shl 20) to -1L
        lower.endsWith(".zip") -> {
            val z = ZipInputStream(BufferedInputStream(FileInputStream(f), 1 shl 20))
            var e = z.nextEntry
            while (e != null && e.isDirectory) e = z.nextEntry
            if (e == null) throw IOException("The zip file is empty")
            z to e.size
        }
        else -> BufferedInputStream(FileInputStream(f), 1 shl 20) to f.length()
    }
}

/** Streams [source] (.iso/.img/.bin raw, .gz/.zip compressed, or Apple .dmg) into [sink]. Blocking; run on an IO thread. */
fun flashBlocking(source: String, sink: Sink, cancel: () -> Boolean, progress: (Long, Long) -> Unit): String {
    if (source.lowercase().endsWith(".dmg")) {
        val f = File(source)
        if (!f.canRead()) throw IOException("Can't read the file. Allow file access for the app and try again.")
        return RandomAccessFile(f, "r").use { raf ->
            val u = parseUdif(raf)
            val total = u.totalSectors * 512
            if (total > sink.capacity) throw IOException("The disk image (${human(total)}) is larger than the target (${human(sink.capacity)})")
            udifConvert(raf, u, sink, cancel) { progress(it, total) }
            sink.finish()
            "macOS disk image converted and written (${human(total)})"
        }
    }
    val (inp, size) = openSource(source)
    return inp.use { s ->
        if (size > sink.capacity) throw IOException("The image (${human(size)}) is larger than the target (${human(sink.capacity)})")
        val buf = ByteArray(1 shl 20)
        var done = 0L
        while (true) {
            if (cancel()) throw IOException("Cancelled")
            val n = s.read(buf)
            if (n < 0) break
            sink.write(buf, 0, n); done += n
            progress(done, size)
        }
        sink.finish()
        "Written ${human(done)}"
    }
}
