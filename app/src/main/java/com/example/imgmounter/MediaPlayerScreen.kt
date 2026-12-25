package com.example.imgmounter

import android.widget.VideoView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

private fun clock(ms: Int): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/**
 * Full-screen player for audio and video, using Android's own decoders.
 * Files the app can't read itself (inside some mounts) are first copied to the cache with root.
 */
@Composable
fun MediaPlayerScreen(path: String, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val video = FileKind.of(path) == FileKind.Video
    var source by remember { mutableStateOf<String?>(null) }
    var msg by remember { mutableStateOf("Preparing…") }
    var player by remember { mutableStateOf<VideoView?>(null) }
    var ready by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(true) }
    var pos by remember { mutableIntStateOf(0) }
    var length by remember { mutableIntStateOf(0) }
    var drag by remember { mutableStateOf<Float?>(null) }
    var temp by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(path) {
        if (withContext(Dispatchers.IO) { File(path).canRead() }) source = path
        else {
            val f = withContext(Dispatchers.IO) { File.createTempFile("play", null, ctx.cacheDir) }
            temp = f
            val (code, _) = Root.run(ns("cat ${q(path)} > ${q(f.absolutePath)}"))
            if (code == 0) source = f.absolutePath else msg = "Could not read the file (it may be too large to copy)"
        }
    }
    DisposableEffect(Unit) { onDispose { temp?.delete() } }
    LaunchedEffect(ready) {
        while (ready) {
            player?.let { pos = it.currentPosition }
            delay(250)
        }
    }

    fun seek(to: Int) { pos = to.coerceIn(0, length); player?.seekTo(pos) }
    fun toggle() {
        val v = player ?: return
        playing = !playing
        if (playing) v.start() else v.pause()
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClose) { Icon(Ic.Close, "Close player") }
                    Text(path.substringAfterLast('/'), Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    source?.let { src ->
                        AndroidView(
                            factory = { c ->
                                VideoView(c).apply {
                                    setOnPreparedListener {
                                        length = duration.coerceAtLeast(0)
                                        ready = true; msg = ""
                                        seekTo(pos)
                                        if (playing) start()
                                    }
                                    setOnCompletionListener { playing = false }
                                    setOnErrorListener { _, _, _ -> ready = false; msg = "This phone can't play this file"; true }
                                    setVideoPath(src)
                                    player = this
                                }
                            },
                            update = { it.keepScreenOn = video && playing },
                            onRelease = { it.stopPlayback() },
                            // Audio still needs the view (that is what loads it), just not visibly.
                            modifier = if (video) Modifier else Modifier.size(1.dp)
                        )
                    }
                    if (!video) Surface(color = cs.primaryContainer, shape = MaterialTheme.shapes.extraLarge, modifier = Modifier.size(220.dp)) {
                        Box(contentAlignment = Alignment.Center) { Icon(Ic.Audio, null, Modifier.size(96.dp), tint = cs.onPrimaryContainer) }
                    }
                    if (msg.isNotEmpty()) Text(msg, Modifier.align(Alignment.BottomCenter).padding(8.dp))
                }
                Slider(
                    value = drag ?: pos.toFloat(),
                    onValueChange = { drag = it },
                    onValueChangeFinished = { drag?.let { seek(it.toInt()) }; drag = null },
                    valueRange = 0f..length.coerceAtLeast(1).toFloat(),
                    enabled = ready
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(clock(drag?.toInt() ?: pos), style = MaterialTheme.typography.labelMedium)
                    Text(clock(length), style = MaterialTheme.typography.labelMedium)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    FilledTonalButton({ seek(pos - 10_000) }, enabled = ready) { Text("−10 s") }
                    FilledIconButton({ toggle() }, Modifier.size(72.dp), enabled = ready) {
                        Icon(if (playing) Ic.Pause else Ic.Play, if (playing) "Pause" else "Play", Modifier.size(36.dp))
                    }
                    FilledTonalButton({ seek(pos + 10_000) }, enabled = ready) { Text("+10 s") }
                }
            }
        }
    }
}
