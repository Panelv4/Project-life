package dev.handtrace.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.handtrace.app.core.AppSettings
import dev.handtrace.app.environment.EnvironmentBridge
import dev.handtrace.app.master.MasterController
import dev.handtrace.app.visualization.HandVisualization
import dev.handtrace.app.visualization.HandVisualizationView
import dev.handtrace.app.visualization.RenderFrame
import dev.handtrace.core.interaction.InteractionState
import dev.handtrace.core.piano.PianoTool

/**
 * The virtual environment screen: the product's primary interface.
 *
 * Everything here is driven by real interaction state — the keyboard strip shows which keys the engine has
 * pressed, the indicator row shows which fingertip is touching what, and the metric rows are measured on
 * this device (see [EnvironmentBridge]). Nothing on this screen is a mock-up or a constant.
 */
@Composable
fun SceneTab(
    controller: MasterController,
    state: MasterController.State,
    settings: AppSettings,
    onOpenRecord: () -> Unit,
) {
    val current by settings.settings.collectAsState()
    val viewHolder = remember { mutableStateOf<HandVisualizationView?>(null) }
    val snapshot = state.environment
    var renderFps by remember { mutableStateOf(0.0) }

    // Push one render frame per environment update: hand measurements plus the scene primitives.
    LaunchedEffect(viewHolder.value, state.latest, snapshot?.atMs, current.showLandmarks, current.showSceneAxes, current.showConfidence) {
        val view = viewHolder.value ?: return@LaunchedEffect
        val output = state.latest
        val points = output?.filtered?.points ?: output?.reconstruction?.validPoints.orEmpty()
        val states = output?.reconstruction?.landmarks?.associate { it.index to it.state }.orEmpty()
        view.submit(
            RenderFrame(
                points = points,
                states = states,
                scene = snapshot?.scene ?: dev.handtrace.app.visualization.SceneRender(),
                showAxes = current.showSceneAxes,
                showMonocularReference = current.showMonocularReference,
                showLandmarks = current.showLandmarks,
                showConfidence = current.showConfidence,
                label = "environment",
            ),
        )
        renderFps = view.renderer.renderFps
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionCard(
            title = "Virtual scene",
            subtitle = if (snapshot == null) "waiting for a reconstruction" else "${snapshot.scene.quads.size} surfaces · ${snapshot.pressedObjects.size} pressed",
        ) {
            Column {
                HandVisualization(modifier = Modifier.fillMaxWidth().height(320.dp)) { view ->
                    viewHolder.value = view
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    OutlinedButton(
                        onClick = { viewHolder.value?.resetCameraForEnvironment() },
                        modifier = Modifier.weight(1f),
                    ) { Text("Front view") }
                    OutlinedButton(
                        onClick = { controller.environment().reset() },
                        modifier = Modifier.weight(1f),
                    ) { Text("Reset scene") }
                }
                Text(
                    "Drag to orbit, pinch to zoom. Keys and buttons are pressed by moving a fingertip into them; a pinch grabs the solid objects.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }

        SectionCard(
            title = "Single-device mode",
            subtitle = "one tablet, no second phone — depth is estimated from a palm-size prior, not measured",
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                ToggleRow("run without the second device", current.singleDeviceMode) { checked ->
                    settings.update { it.copy(singleDeviceMode = checked) }
                    controller.applySettings()
                }
                if (current.singleDeviceMode) {
                    StatRow("intrinsics", state.monocularIntrinsics.ifEmpty { "—" })
                    val estimate = state.latest?.reconstruction?.estimatedScaleMm
                    StatRow(
                        "estimated palm distance",
                        if (estimate != null && estimate.isFinite()) "%.0f mm".format(estimate) else "—",
                    )
                    Text(
                        "Every coordinate in this mode is an estimate scaled from an assumed %.0f mm palm. A press " +
                            "is a relative motion and survives a wrong prior; the hand's absolute distance does not, " +
                            "so the keys may sit nearer or further than your hand actually is.".format(current.monocularPalmWidthMm),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        PianoStripCard(controller, snapshot)

        SectionCard(title = "Interaction") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val frame = snapshot?.frame
                if (frame == null) {
                    Text("no interaction data yet", style = MaterialTheme.typography.bodySmall)
                } else {
                    StatRow("active fingertips", "${snapshot.activeFingers}")
                    StatRow("tracking", if (frame.trackingOk) "live" else "lost — every press released")
                    StatRow("manipulation", "${frame.manipulationMode.name.lowercase()}${frame.grabbedObjectId?.let { " · $it" } ?: ""}")
                    StatRow("selected", frame.selectedObjectId ?: "—")
                    StatRow("notes sounding", if (snapshot.soundingNotes.isEmpty()) "—" else snapshot.soundingNotes.sorted().joinToString(" "), highlight = snapshot.soundingNotes.isNotEmpty())
                    val active = frame.states.filter { it.state != InteractionState.IDLE }
                    if (active.isEmpty()) {
                        Text("no fingertip is near an object", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        active.take(6).forEach { fingerState ->
                            Text(
                                "${fingerState.finger.label} → ${fingerState.objectId} · ${fingerState.state.name.lowercase()} · " +
                                    "%.1f mm".format(fingerState.distanceMm) +
                                    if (fingerState.state == InteractionState.PRESSED) " · held ${fingerState.holdMs} ms" else "",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = if (fingerState.state == InteractionState.PRESSED) HandTraceTeal else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }

        SectionCard(title = "Display options", subtitle = "the same switches are on the virtual panel") {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                ToggleRow("hand landmarks", current.showLandmarks) { checked ->
                    settings.update { it.copy(showLandmarks = checked) }
                }
                ToggleRow("3D coordinate axes", current.showSceneAxes) { checked ->
                    settings.update { it.copy(showSceneAxes = checked) }
                }
                ToggleRow("tracking confidence colours", current.showConfidence) { checked ->
                    settings.update { it.copy(showConfidence = checked) }
                }
                ToggleRow("MediaPipe monocular reference", current.showMonocularReference) { checked ->
                    settings.update { it.copy(showMonocularReference = checked) }
                }
            }
        }

        SectionCard(title = "Tracking confidence") {
            val reconstruction = state.latest?.reconstruction
            if (reconstruction == null) {
                Text("no reconstruction yet", style = MaterialTheme.typography.bodySmall)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    StatRow("pair reliability", reconstruction.reliability.label, highlight = reconstruction.reliability.name == "GOOD")
                    StatRow("metric landmarks", "${reconstruction.validCount} / 21")
                    StatRow("low confidence", "${reconstruction.lowConfidenceCount}")
                    StatRow("occluded / missing", "${reconstruction.occludedCount} / ${reconstruction.missingCount}")
                    StatRow("time separation", "%.1f ms".format(reconstruction.separationNs / 1e6))
                }
            }
        }

        SectionCard(title = "Performance (measured on this device)") {
            if (snapshot == null) {
                Text("no measurements yet", style = MaterialTheme.typography.bodySmall)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    StatRow("tracking rate", "%.1f fps".format(snapshot.trackingFps))
                    StatRow("render rate", "%.1f fps".format(renderFps))
                    StatRow("collision + interaction", "%.2f ms mean · %.2f ms p95".format(snapshot.updateMs, snapshot.updateP95Ms))
                    StatRow(
                        "camera → press",
                        if (snapshot.interactionLatencyMs.isFinite()) {
                            "%.1f ms mean · %.1f ms p95".format(snapshot.interactionLatencyMs, snapshot.interactionLatencyP95Ms)
                        } else {
                            "no press measured yet"
                        },
                        highlight = snapshot.interactionLatencyMs.isFinite(),
                    )
                    StatRow(
                        "press → audio buffer",
                        if (snapshot.audioLatencyMs.isFinite()) "%.1f ms p95 · %.1f ms buffer".format(snapshot.audioLatencyMs, snapshot.audioBufferMs) else "—",
                    )
                    StatRow("voices", "${snapshot.voices}")
                    StatRow("process memory", "%.0f MB".format(snapshot.memoryMb))
                    StatRow("process cpu", if (snapshot.cpuPercent.isFinite()) "%.0f %%".format(snapshot.cpuPercent) else "measuring…")
                    StatRow("audio output", if (snapshot.audioRunning) "running" else "unavailable", highlight = snapshot.audioRunning)
                }
                Text(
                    "These numbers come from the running pipeline: frame timestamps, the scene update, the audio buffer write and /proc/self/stat. Nothing is estimated.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }

        SectionCard(title = "Recording and replay") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    when (state.recordingState) {
                        dev.handtrace.app.recording.SessionRecorder.State.RECORDING -> "recording · ${state.recordedFrames} frames"
                        dev.handtrace.app.recording.SessionRecorder.State.PAUSED -> "paused · ${state.recordedFrames} frames"
                        else -> "not recording"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = onOpenRecord) { Text("Open recorder") }
            }
            Text(
                "Recorded sessions replay through the same 3D view; recorded frames are measurements, never interpolations.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

/** Keyboard strip: each key lights up when the interaction engine holds it. */
@Composable
private fun PianoStripCard(controller: MasterController, snapshot: EnvironmentBridge.Snapshot?) {
    val amounts = snapshot?.frame?.pressAmounts.orEmpty()
    val layout = remember {
        (controller.environment().environment.tool("piano") as? PianoTool)?.layout
    }
    val whiteKeys = remember(layout) { layout?.keys?.filter { !it.isBlack }.orEmpty() }
    val blackKeys = remember(layout) { layout?.keys?.filter { it.isBlack }.orEmpty() }
    val whiteIndices = remember(whiteKeys) { whiteKeys.mapIndexed { index, key -> key.objectId to index }.toMap() }

    SectionCard(
        title = "Keyboard",
        subtitle = layout?.let { "${it.keys.size} keys · C4–C5 · ${snapshot?.soundingNotes?.size ?: 0} sounding" } ?: "no keyboard installed",
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(modifier = Modifier.fillMaxWidth().height(96.dp)) {
                Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    whiteKeys.forEach { key ->
                        val pressed = (amounts[key.objectId] ?: 0f).coerceIn(0f, 1f)
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxSize()
                                .background(
                                    color = HandTraceTeal.copy(alpha = 0.18f + 0.82f * pressed),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(4.dp)),
                            verticalArrangement = Arrangement.Bottom,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                key.note,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (pressed > 0.5f) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.padding(bottom = 6.dp),
                                color = if (pressed > 0.5f) Color.White else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
                // Black keys drawn on top, offset by half a white key.
                Row(modifier = Modifier.fillMaxWidth().height(58.dp)) {
                    whiteKeys.forEachIndexed { index, white ->
                        Box(modifier = Modifier.weight(1f)) {
                            val nextWhite = whiteKeys.getOrNull(index + 1)
                            val between = blackKeys.firstOrNull { black ->
                                black.localCentre.x > white.localCentre.x &&
                                    (nextWhite == null || black.localCentre.x < nextWhite.localCentre.x)
                            }
                            if (between != null && nextWhite != null) {
                                val pressed = (amounts[between.objectId] ?: 0f).coerceIn(0f, 1f)
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.CenterEnd)
                                        .padding(end = 8.dp)
                                        .fillMaxSize(0.58f)
                                        .background(
                                            color = if (pressed > 0f) {
                                                HandTraceTeal.copy(alpha = 0.3f + 0.7f * pressed)
                                            } else {
                                                Color(0xFF20242E)
                                            },
                                            shape = RoundedCornerShape(3.dp),
                                        )
                                        .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(3.dp)),
                                )
                            }
                        }
                    }
                }
            }
            val pressed = amounts.filterValues { it > 0.01f }.keys.mapNotNull { id -> layout?.keys?.firstOrNull { it.objectId == id }?.note }
            Text(
                if (pressed.isEmpty()) "no key is down" else "down: " + pressed.joinToString(" "),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = if (pressed.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else HandTraceTeal,
            )
            Text(
                "keys: ${whiteIndices.size} white · ${blackKeys.size} black — the strip mirrors the engine's press state, it does not simulate touches",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
