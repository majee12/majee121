package com.example.imgmounter

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Progress shared between a running job and the UI. fraction < 0 means "unknown". */
class Prog {
    var label by mutableStateOf("")
    var fraction by mutableFloatStateOf(-1f)
    fun reset() { label = ""; fraction = -1f }
}

/** Material You progress card: label, live percentage and a thick rounded bar. */
@Composable
fun ProgressCard(label: String, fraction: Float, modifier: Modifier = Modifier, onCancel: (() -> Unit)? = null) {
    val cs = MaterialTheme.colorScheme
    Surface(color = cs.secondaryContainer, shape = RoundedCornerShape(28.dp), modifier = modifier.fillMaxWidth().padding(16.dp, 4.dp)) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label.ifEmpty { "Working…" }, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = cs.onSecondaryContainer)
                if (fraction >= 0f) Text("${(fraction.coerceIn(0f, 1f) * 100).toInt()}%", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = cs.primary)
            }
            if (fraction >= 0f) LinearProgressIndicator(
                progress = { fraction.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(12.dp), color = cs.primary, trackColor = cs.surface, strokeCap = StrokeCap.Round
            ) else LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(12.dp), color = cs.primary, trackColor = cs.surface, strokeCap = StrokeCap.Round
            )
            if (onCancel != null) TextButton(onCancel) { Text("Cancel") }
        }
    }
}
