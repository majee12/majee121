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
        while (buffer.size > 4) buffer.removeFirst()
        val now = SystemClock.elapsedRealtime()
        if (now - shown >= 120) { shown = now; lines = buffer.toList() }
    }

    @Synchronized
    fun clear() { buffer.clear(); shown = 0L; lines = emptyList() }
}
