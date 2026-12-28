package com.example.imgmounter

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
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

/** Progress shared between a running job and the UI. fraction < 0 means "unknown". */
class Prog {
    /** Set while a quick job runs beside a long one, so it can't take over the long job's display. */
    @Volatile var held = 0
    /** A job running beside another may only do short work. */
    var quickOnly = false
    var label by mutableStateOf("")
    var fraction by mutableFloatStateOf(-1f)
    /** What kind of work this is ("Extracting…"). Empty for quick jobs, which only get the small card. */
    var title by mutableStateOf("")
    val busy = mutableStateOf(false)
    var steps by mutableStateOf(listOf<String>())
    var step by mutableIntStateOf(0)
    fun reset() { if (!Floating.busy) Live.clear(); label = ""; fraction = -1f; title = ""; steps = emptyList(); step = 0 }
    fun begin(title: String, vararg steps: String) {
        if ((quickOnly || held > 0) && title != "Mounting…" && title != "Unmounting…") throw java.io.IOException("Finish the running task first")
        if (held > 0) return
        reset(); this.title = title; this.steps = steps.toList(); label = steps.firstOrNull().orEmpty()
    }
    /** Moves to step [i]. */
    fun at(i: Int, label: String, fraction: Float = -1f) { step = i; this.label = label; this.fraction = fraction }
}

/** The running job, shared so that any screen can say what it is doing. */
val Operation = Prog()

/** Where a job stands right now. [title] is only needed when it changes while the job runs. */
class Now(val label: String, val fraction: Float, val title: String? = null)

/** A running job as the floating layer sees it. */
class FloatTask {
    var title by mutableStateOf("")
    var steps by mutableStateOf(listOf<String>())
    var step by mutableIntStateOf(0)
    var label by mutableStateOf("")
    var fraction by mutableFloatStateOf(-1f)
    var onCancel by mutableStateOf<(() -> Unit)?>(null)
    var expanded by mutableStateOf(true)
    /** Reads the job's state directly, for the overlay; null once the job has ended. */
    var live: () -> Now? = { null }
    var done by mutableStateOf(false)
    val started = android.os.SystemClock.elapsedRealtime()
}

/** The jobs on screen. FloatingTasks() draws them above the whole app. */
object Floating {
    val tasks = mutableStateListOf<FloatTask>()
    /** True while a long job runs, so a second one can't be started on top of it. */
    val busy get() = tasks.any { !it.done }
}

/** Shows a job as a window that can be shrunk to a bubble. It stays for as long as this call is composed. */
@Composable
fun OperationScreen(title: String, steps: List<String>, step: Int, label: String, fraction: Float, onCancel: (() -> Unit)? = null, live: () -> Now?) {
    val task = remember { FloatTask() }
    SideEffect {
        task.title = title; task.steps = steps; task.step = step
        task.label = label; task.fraction = fraction; task.onCancel = onCancel; task.live = live
    }
    DisposableEffect(task) {
        Floating.tasks.removeAll { it.done }
        Floating.tasks.add(task)
        // A minimized job leaves a note behind, so it doesn't just vanish.
        onDispose { if (task.expanded) Floating.tasks.remove(task) else task.done = true }
    }
}

private fun clock(s: Long) = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)

@Composable
fun FloatingTasks() {
    if (Floating.tasks.isEmpty()) return
    val view = LocalView.current
    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    val busy = Floating.busy
    DisposableEffect(view, busy) { view.keepScreenOn = busy; onDispose { view.keepScreenOn = false } }
    LaunchedEffect(Unit) {
        while (true) { kotlinx.coroutines.delay(1000); now = android.os.SystemClock.elapsedRealtime(); Live.flush() }
    }
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.align(Alignment.BottomEnd).safeDrawingPadding().padding(end = 12.dp, bottom = 96.dp),
            horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Floating.tasks.forEach { t -> key(t) { Bubble(t) } }
        }
        Floating.tasks.forEach { t ->
            key(t) {
                val shown = remember { MutableTransitionState(false) }
                shown.targetState = t.expanded && !t.done
                val corner = TransformOrigin(0.9f, 0.9f)
                AnimatedVisibility(
                    shown,
                    enter = scaleIn(spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow), 0.2f, corner) + fadeIn(),
                    exit = scaleOut(tween(250), 0.2f, corner) + fadeOut(tween(250))
                ) {
                    androidx.activity.compose.BackHandler(t.expanded) { t.expanded = false }
                    FullProgress(t, (now - t.started) / 1000)
                }
            }
        }
    }
}

/** The minimized job: a progress ring with what it is doing. Drag to move, tap to open. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Bubble(t: FloatTask) {
    val cs = MaterialTheme.colorScheme
    var drag by remember { mutableStateOf(Offset.Zero) }
    val ring by animateFloatAsState(t.fraction.coerceIn(0f, 1f), tween(600), label = "ring")
    val pulse by rememberInfiniteTransition(label = "pulse").animateFloat(
        1f, 1.03f, infiniteRepeatable(tween(1100), RepeatMode.Reverse), label = "scale"
    )
    AnimatedVisibility(
        visible = !t.expanded,
        enter = scaleIn(spring(dampingRatio = Spring.DampingRatioMediumBouncy)) + fadeIn(),
        exit = scaleOut() + fadeOut()
    ) {
        Surface(
            onClick = { if (t.done) Floating.tasks.remove(t) else t.expanded = true },
            color = if (t.done) cs.tertiaryContainer else cs.primaryContainer, shape = CircleShape, shadowElevation = 8.dp,
            modifier = Modifier.offset { IntOffset(drag.x.roundToInt(), drag.y.roundToInt()) }
                .graphicsLayer { if (!t.done) { scaleX = pulse; scaleY = pulse } }
                .pointerInput(Unit) { detectDragGestures { change, amount -> change.consume(); drag += amount } }
        ) {
            Row(Modifier.padding(8.dp).padding(end = 14.dp).animateContentSize(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                    if (t.done) Icon(Ic.Check, null, Modifier.size(28.dp))
                    else {
                        if (t.fraction >= 0f) CircularProgressIndicator(progress = { ring }, modifier = Modifier.fillMaxSize(), strokeWidth = 5.dp)
                        else CircularProgressIndicator(Modifier.fillMaxSize(), strokeWidth = 5.dp)
                        if (t.fraction >= 0f) Text("${(t.fraction * 100).toInt()}%", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                        else Icon(Ic.Disc, null, Modifier.size(24.dp))
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.widthIn(max = 170.dp)) {
                    Text(t.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (t.done) "Ended. See its screen" else t.label, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (!t.done && Floating.tasks.count { !it.done } == 1 && Live.speed.isNotEmpty()) Text(Live.speed, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun FullProgress(task: FloatTask, seconds: Long) {
    val cs = MaterialTheme.colorScheme
    val title = task.title
    val steps = task.steps
    val step = task.step
    val label = task.label
    val fraction = task.fraction
    val onCancel = task.onCancel
    val alone = Floating.tasks.count { !it.done } == 1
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
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                    FilledTonalButton({ task.expanded = false }) { Text("Minimize") }
                }
                Text("You can minimize this and keep using the app. Don't unplug any drive.")
                // This screen covers the Downloads card, so a download made for this job is paused from here.
                Downloads.tasks.filter { !it.keep }.forEach { t ->
                    Text("Downloading " + t.title + if (t.info.isEmpty()) "" else "\n" + t.info)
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
                                if (alone) Text(Live.speed, style = MaterialTheme.typography.titleSmall)
                            }
                            LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, modifier = bar, strokeCap = StrokeCap.Round)
                        } else LinearProgressIndicator(modifier = bar, strokeCap = StrokeCap.Round)
                        Text(label.ifEmpty { "Working…" }, style = MaterialTheme.typography.titleMedium)
                        if (alone && Live.done > 0) Text(
                            human(Live.done) + if (Live.total > 0) " of " + human(Live.total) else " done",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        val left = if (alone && Live.total > Live.done && Live.rate > 0) ((Live.total - Live.done) / Live.rate).toLong() else -1L
                        Text(
                            "Running for " + clock(seconds) + if (left >= 0) " · about " + clock(left) + " left" else "",
                            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
                        )
                        // Newest last and in full: it is the file being worked on now.
                        if (alone) Live.lines.forEachIndexed { i, name ->
                            val current = i == Live.lines.lastIndex
                            Text(
                                name, style = MaterialTheme.typography.bodySmall,
                                color = if (current) cs.onSurface else cs.onSurfaceVariant,
                                maxLines = if (current) 6 else 2, overflow = TextOverflow.Ellipsis
                            )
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

/** Keeps a screen composed, so its running job and result survive a visit to another screen. */
@Composable
fun Kept(active: Boolean, content: @Composable ColumnScope.() -> Unit) {
    var seen by remember { mutableStateOf(false) }
    if (active) seen = true
    if (seen) Column(
        Modifier.layout { measurable, constraints ->
            val p = measurable.measure(constraints)
            // Hidden screens take no room and sit far off the side, out of reach of touches.
            if (active) layout(p.width, p.height) { p.place(0, 0) } else layout(0, 0) { p.place(100000, 0) }
        },
        verticalArrangement = Arrangement.spacedBy(12.dp), content = content
    )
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
