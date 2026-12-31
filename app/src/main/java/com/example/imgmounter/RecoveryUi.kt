package com.example.imgmounter

import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import android.os.Environment
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The one-time download of Apple's startup system for Big Sur and newer. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecoveryCard() {
    val ctx = LocalContext.current
    var pick by remember { mutableIntStateOf(0) }
    var running by remember { mutableStateOf(false) }
    var phase by remember { mutableStateOf("") }
    var frac by remember { mutableFloatStateOf(-1f) }
    var result by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    val release = RECOVERY_RELEASES[pick]
    val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    val ready = !running && findRecovery(downloads, release.major) != null

    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Startup system", style = MaterialTheme.typography.titleMedium)
            Text("Usually not needed: the app first builds the startup system from the installer. Download it only if creating the installer asks for it.")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RECOVERY_RELEASES.forEachIndexed { i, r ->
                    PopChip(pick == i, { if (!running) { pick = i; result = "" } }, { Text("${r.major} ${r.name}") })
                }
            }
            if (ready) Text("${release.name} is ready on this phone.")
            Button({
                running = true; result = ""; frac = -1f
                job = Background.scope.launch {
                    try {
                        Background.working(ctx) {
                            result = withContext(Dispatchers.IO) {
                                try {
                                    downloadRecovery(release, downloads, { phase = it; frac = -1f }, { frac = it }, cancel = { !isActive })
                                    "${release.name} startup system downloaded and verified"
                                } catch (e: Exception) {
                                    "Failed: ${e.message}"
                                }
                            }
                        }
                    } catch (e: CancellationException) { result = "Cancelled"; throw e }
                    finally { running = false }
                }
            }, Modifier.fillMaxWidth(), enabled = !running) { Text(if (ready) "Download again" else "Download (about 1 GB)") }
            if (running) OperationScreen("Downloading…", listOf("Download"), 0, phase, frac, onCancel = { job?.cancel() }) { if (running) Now(phase, frac) else null }
            if (result.isNotEmpty()) Text(result)
        }
    }
}
