package com.example.imgmounter

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private const val MAX_SIDE = 3072  // Larger pictures are scaled down so they fit in memory.

/** Reads a picture, scaled to at most [MAX_SIDE]. Returns null if this phone can't decode it. */
private fun decode(file: File): Bitmap? = try {
    if (Build.VERSION.SDK_INT >= 28) {
        // ImageDecoder also applies the camera's rotation tag.
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            var sample = 1
            while (maxOf(info.size.width, info.size.height) / sample > MAX_SIDE) sample *= 2
            decoder.setTargetSampleSize(sample)
        }
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE) sample *= 2
        BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }
} catch (_: Exception) {
    null
} catch (_: OutOfMemoryError) {
    null
}

/** Full-screen picture viewer: pinch to zoom, double tap to reset, buttons to move through [all]. */
@Composable
fun PhotoViewer(start: String, all: List<String>, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var index by remember { mutableIntStateOf(all.indexOf(start).coerceAtLeast(0)) }
    val path = all.getOrElse(index) { start }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var msg by remember { mutableStateOf("Loading…") }
    var scale by remember { mutableFloatStateOf(1f) }
    var shift by remember { mutableStateOf(Offset.Zero) }

    LaunchedEffect(path) {
        bitmap = null; msg = "Loading…"; scale = 1f; shift = Offset.Zero
        val file = File(path)
        var result = withContext(Dispatchers.IO) { if (file.canRead()) decode(file) else null }
        if (result == null && !withContext(Dispatchers.IO) { file.canRead() }) {
            // Inside some mounts only root can read, so decode a temporary copy.
            val tmp = withContext(Dispatchers.IO) { File.createTempFile("view", null, ctx.cacheDir) }
            try {
                val (code, _) = Root.run(ns("cat ${q(path)} > ${q(tmp.absolutePath)}"))
                if (code == 0) result = withContext(Dispatchers.IO) { decode(tmp) }
            } finally { tmp.delete() }
        }
        bitmap = result
        msg = if (result == null) "This phone can't show this picture" else ""
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClose) { Icon(Ic.Close, "Close viewer") }
                    Text(path.substringAfterLast('/'), Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Box(
                    Modifier.weight(1f).fillMaxWidth().clipToBounds()
                        .pointerInput(path) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                scale = (scale * zoom).coerceIn(1f, 8f)
                                val maxX = size.width * (scale - 1) / 2
                                val maxY = size.height * (scale - 1) / 2
                                shift = Offset((shift.x + pan.x).coerceIn(-maxX, maxX), (shift.y + pan.y).coerceIn(-maxY, maxY))
                            }
                        }
                        .pointerInput(path) { detectTapGestures(onDoubleTap = { scale = 1f; shift = Offset.Zero }) },
                    contentAlignment = Alignment.Center
                ) {
                    bitmap?.let {
                        Image(
                            it.asImageBitmap(), path.substringAfterLast('/'),
                            Modifier.fillMaxSize().graphicsLayer {
                                scaleX = scale; scaleY = scale; translationX = shift.x; translationY = shift.y
                            }
                        )
                    }
                    if (msg.isNotEmpty()) Text(msg)
                }
                if (all.size > 1) Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    FilledTonalButton({ index-- }, enabled = index > 0) { Text("Previous") }
                    Text("${index + 1} of ${all.size}")
                    FilledTonalButton({ index++ }, enabled = index < all.lastIndex) { Text("Next") }
                }
            }
        }
    }
}
