package com.example.imgmounter

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/** What was chosen: [first] sectors stay; for a split the rest becomes a second partition. */
class ResizeChoice(val first: Long, val secondFs: String, val secondName: String, val erase: Boolean)

private const val MB = 2048L

/**
 * Resize or split, by dragging the bar or typing a size. [min] is the smallest the current contents allow,
 * [max] the room up to the next partition. All sizes are in sectors.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ResizeDialog(
    split: Boolean, name: String, fs: String, now: Long, min: Long, max: Long, canGrowFs: Boolean,
    formats: List<Pair<String, String>>, onDismiss: () -> Unit, onApply: (ResizeChoice) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var erase by remember { mutableStateOf(false) }
    // Splitting leaves at least 1 MB for the second part.
    val full = if (split) now else max
    val hi = if (split) now - MB else max
    val lo = (if (erase) MB else min).coerceIn(MB, hi.coerceAtLeast(MB))
    var value by remember { mutableLongStateOf(if (split) (now / 2 / MB * MB).coerceIn(min.coerceAtMost(hi), hi) else now) }
    var typed by remember { mutableStateOf((value / MB).toString()) }
    var second by remember { mutableStateOf("exfat") }
    var secondName by remember { mutableStateOf("") }
    var width by remember { mutableIntStateOf(1) }
    fun set(sectors: Long) {
        value = (sectors / MB * MB).coerceIn(lo, hi.coerceAtLeast(lo))
        typed = (value / MB).toString()
    }
    fun at(x: Float) = set(((x / width).coerceIn(0f, 1f).toDouble() * full).toLong())
    val typedSectors = (typed.toLongOrNull() ?: -1L) * MB
    // Never offer a size below what the contents need, and only apply what the box shows.
    val possible = (if (erase) MB else min) <= hi
    val fits = possible && typedSectors >= lo / MB * MB && typedSectors <= hi && value / MB == typed.toLongOrNull()
    val track = cs.surfaceContainerHighest; val fill = cs.primary; val rest = cs.tertiaryContainer; val knob = cs.onSurface

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (split) "Split partition" else "Resize partition") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("$name · ${human(now * 512)}" + if (fs == "unknown") "" else " · ${fs.uppercase()}")
                Canvas(
                    Modifier.fillMaxWidth().height(56.dp).onSizeChanged { width = it.width.coerceAtLeast(1) }
                        .pointerInput(lo, hi, full) { detectTapGestures { at(it.x) } }
                        .pointerInput(lo, hi, full) { detectHorizontalDragGestures { change, _ -> change.consume(); at(change.position.x) } }
                ) {
                    val x = size.width * (value.toDouble() / full).toFloat()
                    drawRoundRect(if (split) rest else track, cornerRadius = CornerRadius(18f))
                    drawRoundRect(fill, size = Size(x, size.height), cornerRadius = CornerRadius(18f))
                    drawRoundRect(knob, Offset((x - 9f).coerceIn(0f, size.width - 18f), 0f), Size(18f, size.height), CornerRadius(9f))
                }
                Text(
                    if (split) "First ${human(value * 512)} · second ${human((now - value) * 512)}"
                    else "${human(value * 512)} · ${human((max - value) * 512)} left free"
                )
                OutlinedTextField(
                    typed, { s -> typed = s.filter(Char::isDigit).take(10); val v = (typed.toLongOrNull() ?: 0L) * MB; if (v in lo..hi) value = v },
                    singleLine = true, isError = !fits, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text(if (split) "First partition (MB)" else "New size (MB)") },
                    supportingText = { Text("Between ${lo / MB} and ${hi / MB} MB") }
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PopChip(false, { set(lo) }, { Text("Smallest") })
                    PopChip(false, { set(full / 2) }, { Text("Half") })
                    PopChip(false, { set(hi) }, { Text("Largest") })
                }
                if (min >= now && !erase) Text(
                    "This file system can't be made smaller on a phone" + if (split) " without erasing it." else ". It can only grow.",
                    style = MaterialTheme.typography.bodySmall, color = cs.error
                )
                if (!split && !canGrowFs && fs != "unknown") Text(
                    "A bigger partition is made, but the ${fs.uppercase()} file system inside keeps its current size.",
                    style = MaterialTheme.typography.bodySmall
                )
                if (split) {
                    if (min >= now) Row { Checkbox(erase, { erase = it; value = (now / 2 / MB * MB); typed = (value / MB).toString() }); Text("Erase the partition and format both parts") }
                    Text("Format the second part as")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        (listOf("" to "Don't format") + formats).forEach { (k, n) -> PopChip(second == k, { second = k }, { Text(n) }) }
                    }
                    OutlinedTextField(secondName, { secondName = it.take(31) }, singleLine = true, label = { Text("Name of the second part") })
                }
                Text("The start stays where it is. Back up important files first.", style = MaterialTheme.typography.bodySmall, color = cs.error)
            }
        },
        confirmButton = {
            TextButton({ onApply(ResizeChoice(value, second, secondName.trim(), erase)) }, enabled = fits && (split || value != now)) {
                Text(if (split) "Split" else "Resize")
            }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } }
    )
}
