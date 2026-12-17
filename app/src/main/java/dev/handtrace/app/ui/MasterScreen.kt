package dev.handtrace.app.ui

import androidx.camera.view.PreviewView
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.handtrace.app.core.AppSettings
import dev.handtrace.app.master.MasterController
import dev.handtrace.app.recording.SessionRecorder
import dev.handtrace.app.visualization.HandVisualization
import dev.handtrace.app.visualization.HandVisualizationView
import dev.handtrace.app.visualization.RenderFrame
import dev.handtrace.core.model.Finger
import dev.handtrace.core.model.LandmarkValidity

private enum class MasterTab(val label: String) {
    SCENE("Scene"),
    TRACK("Track"),
    VIEW3D("3D"),
    DIAGNOSTICS("Diag"),
    RECORD("Record"),
}

@Composable
fun MasterScreen(
    controller: MasterController,
    settings: AppSettings,
    onBack: () -> Unit,
    onOpenCalibration: () -> Unit,
    onOpenSessions: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val state by controller.state.collectAsState()
    var tab by remember { mutableStateOf(MasterTab.SCENE) }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("MASTER", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = HandTraceTeal)
            TextButton(onClick = onBack) { Text("Exit") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            MasterTab.entries.forEach { entry ->
                if (entry == tab) {
                    Button(onClick = { tab = entry }, modifier = Modifier.weight(1f)) { Text(entry.label, style = MaterialTheme.typography.labelMedium) }
                } else {
                    OutlinedButton(onClick = { tab = entry }, modifier = Modifier.weight(1f)) { Text(entry.label, style = MaterialTheme.typography.labelMedium) }
                }
            }
        }

        when (tab) {
            MasterTab.SCENE -> SceneTab(controller, state, settings, onOpenRecord = { tab = MasterTab.RECORD })
            MasterTab.TRACK -> TrackTab(controller, state, onOpenCalibration, onOpenSettings)
            MasterTab.VIEW3D -> View3DTab(controller, state, settings)
            MasterTab.DIAGNOSTICS -> DiagnosticsTab(controller, state)
            MasterTab.RECORD -> RecordTab(controller, state, onOpenSessions)
        }
    }
}

@Composable
private fun TrackTab(
    controller: MasterController,
    state: MasterController.State,
    onOpenCalibration: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(modifier = Modifier.fillMaxWidth().height(200.dp)) {
            // The controller owns a single PreviewView instance: switching tabs only re-attaches the
            // surface, it never restarts the camera session.
            AndroidView(
                factory = { context -> controller.cachedPreviewView(context) },
                update = { view -> controller.attachPreview(view) },
                modifier = Modifier.fillMaxWidth().height(200.dp),
            )
        }
        ErrorBanner(state.cameraError)
        PipelineHealthCard(
            snapshot = state.lifecycle,
            stage = state.stalledStage,
            onRecover = { controller.recoverPipeline() },
        )

        SectionCard(title = "Link", subtitle = "WebSocket server on this tablet") {
            Column {
                StatusPill(state.serverRunning, "server listening on ${state.bindAddress}", state.serverError ?: "server stopped")
                Spacer(Modifier.height(4.dp))
                StatusPill(state.peerConnected, "phone: ${state.peerName ?: "?"}", "phone not connected")
                Spacer(Modifier.height(4.dp))
                StatusPill(state.syncSamples >= 4, "clock sync: ${"%.1f".format(state.syncUncertaintyMs)} ms bound (${state.syncSamples} samples)", "clock not synchronised")
                Spacer(Modifier.height(4.dp))
                StatRow("pair separation (last)", "%.1f ms".format(state.separationMs))
                state.peerStatus?.let { status ->
                    StatRow("phone capture", "%.1f fps".format(status.captureFps))
                    StatRow("phone transmit", "%.1f fps".format(status.transmissionFps))
                    StatRow("phone detection latency", "%.1f ms".format(status.processingLatencyMs))
                }
            }
        }

        SectionCard(title = "Calibration", subtitle = state.calibrationSummaryLine) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                state.calibrationWarnings.forEach { warning -> InfoBanner(warning, color = HandTraceAmber) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onOpenCalibration, modifier = Modifier.weight(1f)) { Text("Calibrate") }
                    OutlinedButton(onClick = { controller.loadActiveCalibration() }, modifier = Modifier.weight(1f)) { Text("Reload") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { controller.applyCalibration(null) }, modifier = Modifier.weight(1f)) { Text("Unload") }
                    OutlinedButton(onClick = onOpenSettings, modifier = Modifier.weight(1f)) { Text("Settings") }
                }
            }
        }

        SectionCard(title = "Live stereo", subtitle = "Only calibrated triangulation is reported as 3D") {
            Column {
                StatusPill(state.latest != null, "reconstructions: ${state.reconstructions}", "no stereo pairs yet")
                Spacer(Modifier.height(6.dp))
                StatRow("valid landmarks", "${state.reconstruction?.validCount ?: 0}/21", highlight = true)
                StatRow("occluded (one camera)", "${state.reconstruction?.occludedCount ?: 0}")
                StatRow("invalid geometry", "${state.reconstruction?.invalidGeometryCount ?: 0}")
                StatRow("mean reprojection", "%.2f px".format(state.reconstruction?.meanReprojectionPx ?: Double.NaN))
                StatRow("mean confidence", "%.2f".format(state.reconstruction?.meanConfidence ?: 0.0))
                StatRow("hand span", "%.1f mm".format(state.motion?.handSpanMm ?: Double.NaN))
                StatRow("wrist speed", "%.1f mm/s".format(state.motion?.wristSpeedMmPerSec ?: Double.NaN))
                if (state.pipelineMessage.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    InfoBanner(state.pipelineMessage, color = HandTraceAmber)
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionCard(title = "Tablet camera", modifier = Modifier.weight(1f)) {
                LandmarkOverlay2D(state.primaryObservation, pointColor = HandTraceBlue)
            }
        }
        SectionCard(title = "Phone camera", subtitle = "Received observations (no video is streamed)") {
            LandmarkOverlay2D(state.secondaryObservation, pointColor = HandTraceTeal)
        }
    }
}

@Composable
private fun View3DTab(controller: MasterController, state: MasterController.State, settings: AppSettings) {
    var showFiltered by remember { mutableStateOf(false) }
    val viewHolder = remember { mutableStateOf<HandVisualizationView?>(null) }

    LaunchedEffect(viewHolder.value, state.latest, showFiltered) {
        val view = viewHolder.value ?: return@LaunchedEffect
        val output = state.latest
        val points = if (showFiltered) output?.filtered?.points.orEmpty() else output?.reconstruction?.validPoints.orEmpty()
        val states = output?.reconstruction?.landmarks?.associate { it.index to it.state }.orEmpty()
        view.submit(RenderFrame(points = points, states = states, label = if (showFiltered) "filtered" else "raw"))
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionCard(
            title = "Reconstructed hand (millimetres)",
            subtitle = if (showFiltered) "filtered display · ${state.filtered?.size ?: 0} points" else "raw measurements · ${state.reconstruction?.validCount ?: 0} points",
        ) {
            Column {
                if (state.latest == null) {
                    InfoBanner(
                        if (state.lifecycle?.state == dev.handtrace.core.lifecycle.TrackingLifecycle.TrackingState.TRACKING_RECOVERY ||
                            state.lifecycle?.state == dev.handtrace.core.lifecycle.TrackingLifecycle.TrackingState.ERROR
                        ) {
                            "No reconstruction yet: the pipeline is recovering (${state.stateLabel}). Nothing is being interpolated."
                        } else {
                            "No reconstruction yet: waiting for a calibrated stereo pair. Nothing is being interpolated."
                        },
                        color = HandTraceAmber,
                    )
                }
                HandVisualization(modifier = Modifier.fillMaxWidth().height(320.dp)) { view ->
                    viewHolder.value = view
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    if (showFiltered) {
                        Button(onClick = { showFiltered = false }, modifier = Modifier.weight(1f)) { Text("Raw") }
                    } else {
                        OutlinedButton(onClick = { showFiltered = true }, modifier = Modifier.weight(1f)) { Text("Filtered") }
                    }
                    OutlinedButton(onClick = { viewHolder.value?.resetCamera() }, modifier = Modifier.weight(1f)) { Text("Reset view") }
                }
                Text(
                    "Drag to orbit, pinch to zoom. Grey/absent points are not measurements; nothing is interpolated.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }

        SectionCard(title = "Joint angles (flexion, 0° = straight)") {
            val joints = state.joints
            if (joints.isEmpty()) {
                Text("no angle data", style = MaterialTheme.typography.bodySmall)
            } else {
                Column {
                    Finger.entries.forEach { finger ->
                        val row = joints.filter { it.finger == finger }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(finger.displayName, style = MaterialTheme.typography.bodySmall, color = HandTraceTeal)
                            Text(
                                row.joinToString("  ") { joint ->
                                    val value = if (joint.available) "%.0f°".format(joint.valueDeg) else "—"
                                    "${joint.joint}: $value"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }
        }

        SectionCard(title = "Per-landmark validity") {
            LandmarkStateTable(state.reconstruction)
        }

        SectionCard(title = "Display options") {
            Column {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text("show MediaPipe monocular reference", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(
                        checked = settings.current.showMonocularReference,
                        onCheckedChange = { checked -> settings.update { it.copy(showMonocularReference = checked) } },
                    )
                }
                Text(
                    "The monocular reference is MediaPipe's own estimate from a single camera. It is shown only for comparison and is never used as a measurement.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DiagnosticsTab(controller: MasterController, state: MasterController.State) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionCard(title = "Performance (measured on this device)") {
            MessageList(controller.performanceLines(), max = 12)
        }
        SectionCard(title = "Reconstruction truth table") {
            Column {
                StatRow("pairs accepted", "${state.reconstructions}")
                StatRow("pairs rejected", "${state.rejectedPairs}")
                StatRow("detections", "${state.detections}")
                StatRow("last separation", "%.1f ms".format(state.separationMs))
                StatRow("sync uncertainty", "±%.1f ms".format(state.syncUncertaintyMs))
                StatRow("model delegate", state.modelDelegate)
                StatRow("OpenCV", if (state.openCvReady) "loaded" else "unavailable")
            }
        }
        SectionCard(
            title = "Pipeline transitions",
            subtitle = "every state change with its reason — this is the log to read when the hand stops",
        ) {
            val transitions = state.transitions
            if (transitions.isEmpty()) {
                Text("no transitions recorded yet", style = MaterialTheme.typography.bodySmall)
            } else {
                MessageList(
                    transitions.takeLast(24).map { transition ->
                        "${transition.atMs} ms: ${transition.from.name} → ${transition.to.name} · ${transition.reason}"
                    }.reversed(),
                    max = 24,
                )
            }
        }
        SectionCard(title = "Event log") {
            MessageList(state.diagnostics.reversed(), max = 20)
        }
        state.latest?.let { output ->
            SectionCard(title = "Last frame details") {
                Column {
                    StatRow("primary frame", "${output.reconstruction.primary?.observation?.frameId ?: -1}")
                    StatRow("secondary frame", "${output.reconstruction.secondary?.observation?.frameId ?: -1}")
                    StatRow("primary ts", "${output.reconstruction.primary?.observation?.captureTimestampNs}")
                    StatRow("secondary ts (corrected)", output.secondary?.commonTimelineNs?.toString() ?: "none (single-device mode)")
                    StatRow("separation", "%.2f ms".format(output.reconstruction.separationNs / 1e6))
                    StatRow("reconstruction time", "%.2f ms".format(output.reconstructionMs))
                    StatRow("reliability", output.reconstruction.reliability.name)
                    output.pairReasons.forEach { reason -> InfoBanner(reason, color = HandTraceAmber) }
                    val invalid = output.reconstruction.landmarks.filter { it.state == LandmarkValidity.INVALID_GEOMETRY }
                    invalid.take(4).forEach { landmark -> InfoBanner("${dev.handtrace.core.model.HandLandmarks.name(landmark.index)}: ${landmark.note}", color = HandTraceRed) }
                }
            }
        }
    }
}

@Composable
private fun RecordTab(
    controller: MasterController,
    state: MasterController.State,
    onOpenSessions: () -> Unit,
) {
    var name by remember { mutableStateOf("session") }
    var description by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionCard(title = "Recording", subtitle = "Stored on this tablet as JSONL + exported JSON/CSV") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Session name") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description (movement, conditions, subject)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                StatusPill(state.recordingState != SessionRecorder.State.IDLE, "state: ${state.recordingState}", "idle")
                StatRow("frames recorded", "${state.recordedFrames}")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (state.recordingState) {
                        SessionRecorder.State.IDLE -> Button(
                            onClick = { message = controller.startRecording(name, description) },
                            modifier = Modifier.weight(1f),
                        ) { Text("Start") }
                        SessionRecorder.State.RECORDING -> Button(
                            onClick = { controller.pauseRecording() },
                            modifier = Modifier.weight(1f),
                        ) { Text("Pause") }
                        SessionRecorder.State.PAUSED -> Button(
                            onClick = { controller.resumeRecording() },
                            modifier = Modifier.weight(1f),
                        ) { Text("Resume") }
                    }
                    OutlinedButton(
                        onClick = { controller.stopRecording { result -> message = result?.let { "saved ${it.frameCount} frames" } } },
                        modifier = Modifier.weight(1f),
                        enabled = state.recordingState != SessionRecorder.State.IDLE,
                    ) { Text("Stop") }
                }
                ErrorBanner(message)
                if (state.lastRecording != null) {
                    InfoBanner("last session: ${state.lastRecording!!.frameCount} frames, ${state.lastRecording!!.validMeasurements} landmark measurements")
                }
                OutlinedButton(onClick = onOpenSessions, modifier = Modifier.fillMaxWidth()) {
                    Text("Session history / playback / export")
                }
                Text(
                    "Recording refuses to start without a calibration or clock sync? It does not: it starts and the metadata records the exact " +
                        "conditions, so a session without a calibration can never be mistaken for metric data.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
