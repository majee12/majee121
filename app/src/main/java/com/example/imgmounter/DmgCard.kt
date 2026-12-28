package com.example.imgmounter

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Turns an Apple .dmg into a raw .img, like dmg2img. */
@Composable
fun DmgCard() {
    val ctx = LocalContext.current
    var source by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf("/sdcard") }
    var running by remember { mutableStateOf(false) }
    var frac by remember { mutableFloatStateOf(-1f) }

    fun convert() {
        running = true; frac = -1f; Live.clear()
        Background.scope.launch {
            var result = ""
            try {
                Background.working(ctx) {
                    result = withContext(Dispatchers.IO) {
                        val name = source.substringAfterLast('/').substringBeforeLast('.') + ".img"
                        val out = File(folder, name)
                        if (out.exists()) return@withContext "$name already exists in that folder"
                        val sink = FileSink(out.path, 0L)
                        var finished = false
                        try {
                            Live.add(name)
                            flashBlocking(source, sink, { !isActive }) { d, t -> Live.bytes(d); frac = if (t > 0) d.toFloat() / t else -1f }
                            finished = true
                            "Created ${out.path}"
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { "Failed: ${e.message}" }
                        finally { sink.close(); if (!finished) out.delete() }
                    }
                }
            } finally {
                running = false
                if (result.isNotEmpty()) Outcome.message = result
            }
        }
    }

    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("DMG to IMG", style = MaterialTheme.typography.titleMedium)
            PathField(source, "Apple .dmg file", true) { source = it }
            PathField(folder, "Save .img in", false) { folder = it }
            if (running) OperationScreen("Converting…", listOf("Convert"), 0, "Writing the raw image", frac, onCancel = null) { if (running) Now("Writing the raw image", frac) else null }
            Button({ convert() }, Modifier.fillMaxWidth(), enabled = !running && source.endsWith(".dmg", ignoreCase = true)) { Text("Convert") }
            Text("Supports raw, zlib, bzip2, ADC and LZMA images. LZFSE and encrypted images aren't supported.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
