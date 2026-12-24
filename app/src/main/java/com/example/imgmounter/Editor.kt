package com.example.imgmounter

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

private const val MAX_EDIT = 512 * 1024

val TEXT_EXT = setOf("txt", "md", "log", "xml", "json", "ini", "cfg", "conf", "prop", "sh", "cmd", "bat", "csv",
    "yml", "yaml", "kt", "java", "c", "h", "py", "js", "html", "css", "gradle", "properties", "reg", "plist")

/**
 * Full-screen text editor. Files are copied through the app's cache with root, so files inside mounts work too.
 * Writing with cat keeps the target's owner and permissions.
 */
@Composable
fun TextEditor(path: String, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf("") }
    var crlf by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("Loading…") }
    var confirm by remember { mutableStateOf(false) }

    LaunchedEffect(path) {
        val tmp = withContext(Dispatchers.IO) { File.createTempFile("edit", null, ctx.cacheDir) }
        // One byte over the limit is enough to tell that the file is too big.
        val (code, _) = Root.run(ns("head -c ${MAX_EDIT + 1} ${q(path)} > ${q(tmp.absolutePath)}"))
        val bytes = withContext(Dispatchers.IO) { tmp.readBytes().also { tmp.delete() } }
        val decoded = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Exception) { null }
        msg = when {
            code != 0 -> "Could not read the file"
            bytes.size > MAX_EDIT -> "Too large to edit (over 512 KB)"
            decoded == null || decoded.contains('\u0000') -> "This isn't a UTF-8 text file"
            else -> {
                crlf = decoded.contains("\r\n")
                saved = decoded.replace("\r\n", "\n"); text = saved; ready = true
                ""
            }
        }
    }

    fun save() = scope.launch {
        busy = true
        val content = text
        val tmp = withContext(Dispatchers.IO) {
            File.createTempFile("edit", null, ctx.cacheDir).apply { writeText(if (crlf) content.replace("\n", "\r\n") else content) }
        }
        val (code, out) = Root.run(ns("cat ${q(tmp.absolutePath)} > ${q(path)} && sync"))
        withContext(Dispatchers.IO) { tmp.delete() }
        if (code == 0) { saved = content; msg = "Saved" } else msg = "Save failed: ${out.lines().lastOrNull().orEmpty()}"
        busy = false
    }

    fun close() { if (ready && text != saved) confirm = true else onClose() }

    Dialog(onDismissRequest = { close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ close() }) { Text("Close") }
                    Text(path.substringAfterLast('/'), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Button({ save() }, enabled = ready && !busy && text != saved) { Text("Save") }
                }
                if (msg.isNotEmpty()) Text(msg, Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall)
                if (ready) OutlinedTextField(
                    text, { text = it; msg = "" }, Modifier.fillMaxWidth().weight(1f),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                )
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Discard changes?") },
        confirmButton = { TextButton({ confirm = false; onClose() }) { Text("Discard") } },
        dismissButton = { TextButton({ confirm = false }) { Text("Keep editing") } }
    )
}
