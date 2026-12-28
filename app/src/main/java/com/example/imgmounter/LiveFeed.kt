package com.example.imgmounter

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** The last few file names being worked on, shared by the progress screen and the notification. */
object Live {
    var lines by mutableStateOf(listOf<String>())
        private set
    private val buffer = ArrayDeque<String>()
    private var shown = 0L

    /** Safe to call for every file: the screen is only refreshed a few times a second. */
    @Synchronized
    fun add(name: String) {
        buffer.addLast(name)
        while (buffer.size > 6) buffer.removeFirst()
        val now = SystemClock.elapsedRealtime()
        if (now - shown >= 120) { shown = now; lines = buffer.toList() }
    }

    /** Shows names held back by add()'s throttle, so a long copy doesn't sit under an earlier file's name. */
    @Synchronized
    fun flush() { if (lines != buffer.toList()) lines = buffer.toList() }

    /** Bytes done in the current stage and, when known, how many there are (0 = unknown). */
    var done by mutableStateOf(0L)
        private set
    var total by mutableStateOf(0L)
        private set
    /** Bytes per second; 0 until measured. */
    var rate by mutableStateOf(0.0)
        private set

    /** How fast the running job is going, such as "24.5 MB/s". Empty until it has been measured. */
    var speed by mutableStateOf("")
        private set
    private var mark = -1L
    private var markTime = 0L

    /** Takes the total number of bytes done so far; the speed is worked out about once a second. */
    @Synchronized
    fun bytes(done: Long, total: Long = 0L) {
        if (done < this.done) rate = 0.0
        this.done = done; this.total = total
        val now = SystemClock.elapsedRealtime()
        if (mark < 0 || done < mark) { mark = done; markTime = now; return }
        if (now - markTime >= 1000) {
            rate = (done - mark) * 1000.0 / (now - markTime)
            speed = "%.1f MB/s".format(rate / (1 shl 20))
            mark = done; markTime = now
        }
    }

    @Synchronized
    fun clear() { buffer.clear(); shown = 0L; lines = emptyList(); speed = ""; mark = -1L; done = 0L; total = 0L; rate = 0.0 }
}
