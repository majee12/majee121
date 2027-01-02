package com.example.imgmounter

import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** "Share over USB" from anywhere: the main screen sees [request] and opens the USB tab with that image filled in. */
object UsbShare {
    var request by mutableStateOf<String?>(null)

    /** Disk images a computer can read as a drive or a disc. */
    fun supports(path: String) = path.substringAfterLast('.', "").lowercase() in setOf("img", "iso", "raw", "dmg")
}

/** Shows nothing when [file] can't be shared. [before] closes whatever window the button sits in. */
@Composable
fun ShareUsbButton(file: String, enabled: Boolean = true, before: () -> Unit = {}) {
    if (UsbShare.supports(file)) OutlinedButton({ before(); UsbShare.request = file }, enabled = enabled) { Text("Share over USB") }
}
