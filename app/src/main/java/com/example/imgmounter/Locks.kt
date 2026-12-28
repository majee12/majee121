package com.example.imgmounter

import androidx.compose.runtime.mutableStateMapOf

/**
 * What running tasks are using, so that only tasks which would get in each other's way are held back.
 * A key is a USB drive, an image file or a shared work folder.
 */
object Locks {
    /** The phone has one USB port, so every USB drive counts as the same one. */
    const val DRIVE = "drive"
    const val MAC_WORK = "mac-work"
    fun file(path: String) = "file:" + realPath(path)

    private val held = mutableStateMapOf<String, String>()

    /** Why these can't be used right now, or null when they are free. */
    @Synchronized
    fun blocked(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
        held[k]?.let { "Wait for $it to finish: it is using " + if (k == DRIVE) "the USB port" else if (k == MAC_WORK) "the installer work folder" else "this image" }
    }

    /** Claims all the keys, or none. Returns why not. */
    @Synchronized
    fun take(owner: String, vararg keys: String): String? = blocked(*keys) ?: run { keys.forEach { held[it] = owner }; null }

    @Synchronized
    fun free(vararg keys: String) { keys.forEach { held.remove(it) } }
}
