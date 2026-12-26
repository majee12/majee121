package com.example.imgmounter

import androidx.compose.material3.*
import androidx.compose.runtime.*

/** The result of the last long task, shown as a "success" or "failed" window. */
object Outcome {
    var message by mutableStateOf<String?>(null)

    private val bad = Regex(
        "(?i)\\b(fail\\w*|could not|couldn't|can't|cannot|error|invalid|refus\\w*|unsupported|not supported|aren't supported|" +
            "doesn't|isn't|not mounted|not found|no install|nothing|cancel\\w*|already exists|too small|must be|at least|" +
            "denied|busy|missing|unmount it|enter|choose a|stop usb|no ventoy|no usb drive|has no|newer than|connect to|answered|release it first)\\b"
    )

    /** File names and paths are left out of the check, so a file called "error.log" isn't a failure. */
    fun failed(text: String) = !text.startsWith("Windows applied") && bad.containsMatchIn(text.split(' ').filterNot { '/' in it || Regex("\\.\\w{2,4}$").containsMatchIn(it) }.joinToString(" "))

    fun mark(text: String) = (if (failed(text)) "✗ " else "✓ ") + text
}

@Composable
fun OutcomeDialog() {
    val text = Outcome.message ?: return
    val bad = Outcome.failed(text)
    AlertDialog(
        onDismissRequest = { Outcome.message = null },
        icon = { Icon(if (bad) Ic.Close else Ic.Check, null, tint = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary) },
        title = { Text(if (bad) "Task failed" else "Completed successfully") },
        text = { Text(text) },
        confirmButton = { TextButton({ Outcome.message = null }) { Text("OK") } }
    )
}
