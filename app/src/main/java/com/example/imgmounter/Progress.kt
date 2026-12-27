package com.example.imgmounter

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** Progress shared between a running job and the UI. fraction < 0 means "unknown". */
class Prog {
    var label by mutableStateOf("")
    var fraction by mutableFloatStateOf(-1f)
    /** What kind of work this is ("Extracting…"). Empty for quick jobs, which only get the small card. */
    var title by mutableStateOf("")
    val busy = mutableStateOf(false)
    var steps by mutableStateOf(listOf<String>())
    var step by mutableIntStateOf(0)
    fun reset() { Live.clear(); label = ""; fraction = -1f; title = ""; steps = emptyList(); step = 0 }
    fun begin(title: String, vararg steps: String) {
        reset(); this.title = title; this.steps = steps.toList(); label = steps.firstOrNull().orEmpty()
    }
    /** Moves to step [i]. */
    fun at(i: Int, label: String, fraction: Float = -1f) { step = i; this.label = label; this.fraction = fraction }
}

/** The running job, shared so that any screen can say what it is doing. */
val Operation = Prog()

/** Full-screen progress: what is happening, how far along it is and which steps are left. Covers the whole app. */
@Composable
fun OperationScreen(title: String, steps: List<String>, step: Int, label: String, fraction: Float, onCancel: (() -> Unit)? = null) {
    val cs = MaterialTheme.colorScheme
    val view = LocalView.current
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false)
    ) {
        DisposableEffect(view) { view.keepScreenOn = true; onDispose { view.keepScreenOn = false } }
        Surface(Modifier.fillMaxSize(), color = cs.surface) {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp).widthIn(max = 900.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(color = cs.primaryContainer, shape = RoundedCornerShape(20.dp), modifier = Modifier.size(64.dp)) {
                        Box(contentAlignment = Alignment.Center) { Icon(Ic.Disc, null, Modifier.size(30.dp)) }
                    }
                    Spacer(Modifier.width(16.dp))
                    Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                }
                Text("Keep IMG Mounter open and don't unplug any drive.")
                // This screen covers the Downloads card, so a download made for this job is paused from here.
                Downloads.tasks.filter { !it.keep }.forEach { t ->
                    OutlinedButton({ if (t.state == DlState.RUNNING) Downloads.pause(t) else Downloads.resume(t) }) {
                        Text(if (t.state == DlState.RUNNING) "Pause download" else "Resume download")
                    }
                }
                Surface(color = cs.surfaceContainerLow, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        val bar = Modifier.fillMaxWidth().height(6.dp)
                        if (fraction >= 0f) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("${(fraction * 100).toInt().coerceIn(1, 100)}%", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, color = cs.primary)
                                Text(Live.speed, style = MaterialTheme.typography.titleSmall)
                            }
                            LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, modifier = bar, strokeCap = StrokeCap.Round)
                        } else LinearProgressIndicator(modifier = bar, strokeCap = StrokeCap.Round)
                        Text(label.ifEmpty { "Working…" })
                        Live.lines.forEach {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (onCancel != null) TextButton(onCancel) { Text("Cancel") }
                    }
                }
                if (steps.isNotEmpty()) Surface(color = cs.surfaceContainerLow, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                        Text("Steps", style = MaterialTheme.typography.titleMedium)
                        steps.forEachIndexed { i, name ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                when {
                                    i < step -> Surface(color = cs.primary, shape = CircleShape, modifier = Modifier.size(26.dp)) {
                                        Box(contentAlignment = Alignment.Center) { Icon(Ic.Check, "Done", Modifier.size(18.dp)) }
                                    }
                                    i == step -> CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 3.dp)
                                    else -> Surface(color = cs.surfaceContainerLow, shape = CircleShape, border = BorderStroke(2.dp, cs.outline), modifier = Modifier.size(26.dp)) {}
                                }
                                Spacer(Modifier.width(16.dp))
                                Text(name, fontWeight = if (i == step) FontWeight.SemiBold else FontWeight.Normal)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Material You progress card: label, live percentage and a thick rounded bar. */
@Composable
fun ProgressCard(label: String, fraction: Float, modifier: Modifier = Modifier, onCancel: (() -> Unit)? = null) {
    val cs = MaterialTheme.colorScheme
    Surface(color = cs.secondaryContainer, shape = RoundedCornerShape(28.dp), modifier = modifier.fillMaxWidth().padding(16.dp, 4.dp)) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label.ifEmpty { "Working…" }, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = cs.onSecondaryContainer)
                if (Live.speed.isNotEmpty()) Text(Live.speed, Modifier.padding(end = 10.dp), style = MaterialTheme.typography.labelMedium)
                if (fraction >= 0f) Text("${(fraction * 100).toInt().coerceIn(1, 100)}%", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = cs.primary)
            }
            if (fraction >= 0f) LinearProgressIndicator(
                progress = { fraction.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(6.dp), color = cs.primary, trackColor = cs.surface, strokeCap = StrokeCap.Round
            ) else LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(6.dp), color = cs.primary, trackColor = cs.surface, strokeCap = StrokeCap.Round
            )
            Live.lines.lastOrNull()?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (onCancel != null) TextButton(onCancel) { Text("Cancel") }
        }
    }
}
