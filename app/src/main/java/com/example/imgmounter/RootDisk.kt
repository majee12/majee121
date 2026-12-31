package com.example.imgmounter

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream

/**
 * A disk (USB block device or image file) reached through one long-lived root shell, so that thousands of
 * small reads don't each start a new "su". Every request is padded to the exact size asked for.
 */
class RootDisk(private val path: String, private val shell: List<String> = listOf("su")) : PDisk, AutoCloseable {
    private var p: Process? = null
    private var toShell: OutputStream? = null
    private var from: DataInputStream? = null

    private fun quoted() = "'" + path.replace("'", "'\\''") + "'"

    private fun start() {
        if (p != null) return
        val pr = ProcessBuilder(shell).start()
        p = pr
        toShell = pr.outputStream
        from = DataInputStream(pr.inputStream.buffered(1 shl 16))
        // Nothing reads the error stream, so it must never fill up.
        send("exec 2>/dev/null")
    }

    private fun send(cmd: String) {
        try { toShell!!.write((cmd + "\n").toByteArray()); toShell!!.flush() }
        catch (e: IOException) { throw IOException("The root shell stopped (was root access denied?)") }
    }

    private fun line(): String {
        val b = StringBuilder()
        while (true) {
            val c = from!!.read()
            if (c < 0) throw IOException("The root shell stopped (was root access denied?)")
            if (c == '\n'.code) return b.toString()
            b.append(c.toChar())
        }
    }

    override val size: Long by lazy {
        start()
        send("f=${quoted()}; if [ -b \"\$f\" ]; then blockdev --getsize64 \"\$f\"; else stat -L -c %s \"\$f\"; fi || echo -1; echo END")
        val first = line()
        if (first == "END") throw IOException("Could not read the size of the disk")
        while (line() != "END") { /* skip */ }
        first.trim().toLongOrNull()?.takeIf { it > 0 } ?: throw IOException("Could not read the size of the disk")
    }

    /** A command that prints exactly [len] bytes from [off] (both multiples of 512). */
    private fun command(off: Long, len: Int): String {
        val bs = if (off % 4096 == 0L && len % 4096 == 0) 4096 else 512
        // A read error must not shift the data: the rest is filled with zeros up to the exact length.
        return "{ dd if=${quoted()} bs=$bs skip=${off / bs} count=${len / bs} conv=noerror,sync 2>/dev/null; cat /dev/zero; } | head -c $len"
    }

    private fun checked(off: Long, len: Int): Int {
        if (off < 0 || off % 512 != 0L) throw IOException("Unaligned read")
        val max = size / 512 * 512 - off
        return minOf((len + 511L) / 512 * 512, max.coerceAtLeast(0)).toInt()
    }

    @Synchronized
    override fun read(off: Long, len: Int): ByteArray {
        val n = checked(off, len)
        if (n == 0) return ByteArray(0)
        start()
        send(command(off, n))
        val b = ByteArray(n)
        try { from!!.readFully(b) } catch (e: IOException) { throw IOException("Reading the disk failed") }
        return if (n > len) b.copyOf(len) else b
    }

    @Synchronized
    override fun readMany(offs: LongArray, len: Int): List<ByteArray> {
        if (offs.isEmpty()) return emptyList()
        val sizes = IntArray(offs.size) { checked(offs[it], len) }
        start()
        // Sent from a second thread: the shell blocks on its output while commands are still arriving.
        val script = offs.indices.filter { sizes[it] > 0 }.joinToString("\n") { command(offs[it], sizes[it]) }
        var failed: IOException? = null
        val writer = Thread { try { send(script) } catch (e: IOException) { failed = e } }.apply { start() }
        val out = sizes.map { n -> ByteArray(n).also { if (n > 0) from!!.readFully(it) } }
        writer.join()
        failed?.let { throw it }
        return out
    }

    @Synchronized
    override fun write(off: Long, data: ByteArray) {
        if (off < 0 || off % 512 != 0L || data.size % 512 != 0 || off + data.size > size) throw IOException("Write outside the disk")
        val w = ProcessBuilder(shell + listOf("-c", "dd of=${quoted()} bs=512 seek=${off / 512} conv=notrunc,fsync 2>&1"))
            .redirectErrorStream(true).start()
        w.outputStream.use { it.write(data) }
        val msg = w.inputStream.bufferedReader().readText()
        if (w.waitFor() != 0) throw IOException("Writing failed: " + msg.lines().firstOrNull().orEmpty())
        // Drop cached pages so the next read shows what is really there.
        start(); send("sync; echo END"); while (line() != "END") { /* wait */ }
    }

    @Synchronized
    override fun close() {
        try { toShell?.close() } catch (e: IOException) { }
        p?.destroy()
        p = null
    }
}
