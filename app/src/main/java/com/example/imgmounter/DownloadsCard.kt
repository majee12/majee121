package com.example.imgmounter

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Every download in progress, with pause, resume and cancel. Draws nothing when there is none. */
@Composable
fun DownloadsCard() {
    if (Downloads.tasks.isEmpty()) return
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Downloads", style = MaterialTheme.typography.titleMedium)
            Downloads.tasks.forEach { t ->
                Text(t.title)
                if (t.fraction >= 0f) LinearProgressIndicator({ t.fraction }, Modifier.fillMaxWidth())
                else if (t.state == DlState.RUNNING) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (t.info.isNotEmpty()) Text(t.info, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (t.state == DlState.RUNNING) OutlinedButton({ Downloads.pause(t) }) { Text("Pause") }
                    else Button({ Downloads.resume(t) }) { Text("Resume") }
                    TextButton({ Downloads.cancel(t) }) { Text("Cancel") }
                }
            }
        }
    }
}
