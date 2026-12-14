package dev.handtrace.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.handtrace.app.data.SessionEntity
import dev.handtrace.app.data.SessionRepository
import dev.handtrace.app.visualization.HandVisualization
import dev.handtrace.app.visualization.HandVisualizationView
import dev.handtrace.app.visualization.RenderFrame
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.LandmarkValidity
import dev.handtrace.core.recording.FrameRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SessionsScreen(
    repository: SessionRepository,
    onBack: () -> Unit,
) {
    val sessions by repository.sessions.collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var playing by remember { mutableStateOf<SessionEntity?>(null) }
    val dateFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Sessions", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = HandTraceTeal)
            TextButton(onClick = onBack) { Text("Back") }
        }
        InfoBanner("Exports go to ${repository.exportDirectory().absolutePath} (JSON + CSV, schema v1).")
        ErrorBanner(message)

        if (sessions.isEmpty()) {
            SectionCard(title = "No recordings yet") {
                Text(
                    "Start a recording from MASTER → Record. Frames are written as JSONL while recording, so a crash " +
                        "loses at most the frames in the write buffer.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        sessions.forEach { session ->
            SectionCard(
                title = session.name,
                subtitle = "${dateFormat.format(Date(session.startedAtMs))} · ${session.frameCount} frames · ${session.validMeasurements} measurements",
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (session.description.isNotBlank()) {
                        Text(session.description, style = MaterialTheme.typography.bodySmall)
                    }
                    StatRow("calibration", session.calibrationId ?: "none", highlight = session.calibrationId != null)
                    StatRow("calibration grade", session.calibrationGrade ?: "n/a")
                    StatRow("frames with measurements", "${session.framesWithMeasurements}")
                    StatRow("duration", "%.1f s".format((session.stoppedAtMs - session.startedAtMs) / 1000.0))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { playing = session }, modifier = Modifier.weight(1f)) { Text("Replay 3D") }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val files = withContext(Dispatchers.IO) { repository.export(session) }
                                    message = if (files.isEmpty()) {
                                        "export failed: dataset could not be rebuilt"
                                    } else {
                                        "exported: " + files.joinToString(", ") { it.name }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Export") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    repository.delete(session)
                                    message = "deleted ${session.name}"
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Delete") }
                    }
                }
            }
        }
    }

    playing?.let { session ->
        PlaybackOverlay(
            repository = repository,
            session = session,
            onClose = { playing = null },
        )
    }
}

@Composable
private fun PlaybackOverlay(repository: SessionRepository, session: SessionEntity, onClose: () -> Unit) {
    var frames by remember { mutableStateOf<List<FrameRecord>?>(null) }
    var index by remember { mutableStateOf(0) }
    var playing by remember { mutableStateOf(true) }
    var filtered by remember { mutableStateOf(false) }
    val viewHolder = remember { mutableStateOf<HandVisualizationView?>(null) }

    LaunchedEffect(session.id) {
        frames = withContext(Dispatchers.IO) { repository.frames(session) }
    }

    val list = frames
    LaunchedEffect(list, playing, filtered, index, viewHolder.value) {
        val view = viewHolder.value ?: return@LaunchedEffect
        val current = list?.getOrNull(index) ?: return@LaunchedEffect
        val points = if (filtered) {
            current.filtered.associate { it.id to Vec3(it.xMm, it.yMm, it.zMm) }
        } else {
            current.landmarks.filter { it.isValid }.associate {
                it.id to Vec3(it.xMm ?: 0.0, it.yMm ?: 0.0, it.zMm ?: 0.0)
            }
        }
        val states = current.landmarks.associate { record ->
            record.id to (runCatching { LandmarkValidity.valueOf(record.state.uppercase()) }.getOrDefault(LandmarkValidity.TEMPORARILY_MISSING))
        }
        view.submit(RenderFrame(points = points, states = states, label = "replay frame $index"))
    }

    LaunchedEffect(playing, list) {
        if (!playing || list.isNullOrEmpty()) return@LaunchedEffect
        while (playing && list!!.isNotEmpty()) {
            delay(33)
            index = (index + 1) % list!!.size
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(HandTraceBackground).padding(12.dp)) {
        Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Replay · ${session.name}", style = MaterialTheme.typography.titleMedium, color = HandTraceTeal)
                TextButton(onClick = onClose) { Text("Close") }
            }
            if (list == null) {
                Spacer(Modifier.height(200.dp))
                Text("loading frames…", style = MaterialTheme.typography.bodyMedium)
            } else if (list.isEmpty()) {
                Text("this session has no frames", style = MaterialTheme.typography.bodyMedium)
            } else {
                HandVisualization(modifier = Modifier.fillMaxWidth().height(360.dp)) { view -> viewHolder.value = view }
                val current = list.getOrNull(index)
                Text(
                    "frame ${index + 1} / ${list.size} · valid ${current?.validLandmarkCount ?: 0}/21 · separation %.2f ms · %s".format(
                        (current?.separationNs ?: 0L) / 1e6,
                        current?.reliability ?: "?",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                Slider(
                    value = index.toFloat(),
                    onValueChange = { value -> index = value.toInt().coerceIn(0, list.size - 1) },
                    valueRange = 0f..(list.size - 1).coerceAtLeast(1).toFloat(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { playing = !playing }, modifier = Modifier.weight(1f)) {
                        Text(if (playing) "Pause" else "Play")
                    }
                    OutlinedButton(onClick = { filtered = !filtered }, modifier = Modifier.weight(1f)) {
                        Text(if (filtered) "Show raw" else "Show filtered")
                    }
                }
                Text(
                    "Replay renders the recorded raw measurements or the recorded filtered trajectory. Nothing is re-triangulated " +
                        "and nothing is generated.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
