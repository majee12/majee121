package com.example.imgmounter

import java.io.File
import java.io.IOException

private const val CHUNK = 1L shl 20
private const val PIECE = 4096L

/**
 * Copies a failing drive (or part of one) to an image. The first pass takes everything that reads at once and
 * only marks the bad places; the second goes back over them in small pieces. A map file beside the image
 * records what has been copied, so a stopped or unplugged copy carries on where it left off.
 */
class Rescue(
    private val source: String, private val start: Long, private val length: Long,
    private val image: File, private val shell: List<String> = listOf("su"), private val path: (String) -> String = ::realPath
) {
    private val map = File(image.path + ".map")

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    fun run(cancel: () -> Boolean, progress: (done: Long, bad: Long, pass: Int) -> Unit): String {
        val chunks = ((length + CHUNK - 1) / CHUNK).toInt()
        // '.' not tried, '+' copied, 'x' did not read
        var state = map.takeIf { it.isFile }?.readLines()?.takeIf { it.size >= 2 && it[0] == "$start $length" }?.get(1)
            ?.takeIf { it.length == chunks }?.toCharArray() ?: CharArray(chunks) { '.' }
        val proc = ProcessBuilder(shell).redirectErrorStream(false).start()
        val out = proc.outputStream
        val input = proc.inputStream.bufferedReader()
        fun ask(command: String): Boolean {
            out.write("$command >/dev/null 2>&1; echo \$?\n".toByteArray()); out.flush()
            val answer = input.readLine() ?: throw IOException("The root shell stopped (was root access denied?)")
            return answer.trim() == "0"
        }
        val target = q(path(image.path))
        fun copy(at: Long, n: Long) = ask(
            "dd if=${q(source)} of=$target bs=65536 iflag=skip_bytes,count_bytes oflag=seek_bytes skip=${start + at} seek=$at count=$n conv=notrunc"
        )
        fun save() = map.writeText("$start $length\n${String(state)}\n")
        var done = 0L
        var bad = 0L
        fun size(i: Int) = minOf(CHUNK, length - i * CHUNK)
        try {
            if (!ask("truncate -s $length $target")) throw IOException("Could not create the image. Is there room on the phone?")
            state.indices.forEach { if (state[it] == '+') done += size(it) else if (state[it] == 'x') bad += size(it) }
            save()
            var last = System.currentTimeMillis()
            fun tick(pass: Int, force: Boolean = false) {
                progress(done, bad, pass)
                if (force || System.currentTimeMillis() - last > 3000) { save(); last = System.currentTimeMillis() }
            }
            for (i in state.indices) {
                if (cancel()) break
                if (state[i] != '.') continue
                if (copy(i * CHUNK, size(i))) { state[i] = '+'; done += size(i) }
                else {
                    if (!ask("[ -e ${q(source)} ]")) { save(); throw IOException("The drive disappeared. Plug it in again and start the rescue again to carry on") }
                    state[i] = 'x'; bad += size(i)
                }
                tick(1)
            }
            var lost = 0L
            for (i in state.indices) {
                if (cancel()) break
                if (state[i] != 'x') continue
                var failed = 0L
                var at = i * CHUNK
                val end = at + size(i)
                while (at < end && !cancel()) {
                    val n = minOf(PIECE, end - at)
                    if (!copy(at, n)) {
                        failed += n
                        if (!ask("[ -e ${q(source)} ]")) { save(); throw IOException("The drive disappeared. Plug it in again and start the rescue again to carry on") }
                    }
                    at += n
                }
                if (at < end) break
                bad -= size(i) - failed; done += size(i) - failed
                lost += failed
                if (failed == 0L) state[i] = '+'
                tick(2)
            }
            tick(2, true)
            return when {
                cancel() -> "Rescue stopped at ${human(done)} of ${human(length)}. Start it again to carry on. Image: ${image.path}"
                lost > 0 -> "Rescue image saved to ${image.path}. ${human(lost)} could not be read and is left as zeros. Run it again to retry those places."
                else -> { map.delete(); "Rescue image saved to ${image.path}. Every sector was read." }
            }
        } finally {
            try { out.close() } catch (e: IOException) { }
            proc.destroy()
        }
    }

    companion object {
        /** An unfinished rescue in [dir] of the same stretch of disk, if there is one. */
        fun unfinished(dir: File, start: Long, length: Long): File? = dir.listFiles().orEmpty()
            .filter { it.name.startsWith("rescue-") && it.name.endsWith(".img") }
            .sortedByDescending { it.name }
            .firstOrNull { img -> File(img.path + ".map").let { m -> m.isFile && m.useLines { l -> l.firstOrNull() == "$start $length" } } }
    }
}
