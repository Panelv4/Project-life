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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.handtrace.app.core.AppSettings
import dev.handtrace.app.networking.DeviceDiscovery
import dev.handtrace.app.secondary.SecondaryController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SecondaryScreen(
    controller: SecondaryController,
    settings: AppSettings,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    var host by remember { mutableStateOf(settings.current.lastServerHost) }
    var discoveryMessage by remember { mutableStateOf<String?>(null) }
    var discovering by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("SECONDARY", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = HandTraceTeal)
            TextButton(onClick = onBack) { Text("Exit") }
        }

        Box(modifier = Modifier.fillMaxWidth().height(220.dp)) {
            AndroidView(
                factory = { context -> controller.cachedPreviewView(context) },
                update = { view -> controller.attachPreview(view) },
                modifier = Modifier.fillMaxWidth().height(220.dp),
            )
        }
        ErrorBanner(state.cameraError)
        PipelineHealthCard(
            snapshot = state.lifecycle,
            stage = state.stalledStage,
            onRecover = { controller.recoverPipeline() },
            title = "Capture pipeline",
        )

        SectionCard(title = "Tablet connection") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("Tablet IP address") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("192.168.1.42") },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { controller.connect(host) }, modifier = Modifier.weight(1f)) { Text("Connect") }
                    OutlinedButton(
                        onClick = {
                            discovering = true
                            discoveryMessage = null
                            scope.launch {
                                val found = withContext(Dispatchers.IO) { DeviceDiscovery().discover() }
                                discovering = false
                                if (found.isEmpty()) {
                                    discoveryMessage = "No tablet answered the broadcast. Enter the IP manually (check that both devices are on the same Wi-Fi and that the network allows broadcast)."
                                } else {
                                    host = found.first().host
                                    discoveryMessage = "found ${found.first().name} at ${found.first().host}:${found.first().port}"
                                    controller.connect(host)
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !discovering,
                    ) { Text(if (discovering) "Searching…" else "Discover") }
                }
                InfoBanner(discoveryMessage)
                StatusPill(state.connected, "connected to ${state.serverName}", "not connected")
                Spacer(Modifier.height(2.dp))
                StatusPill(
                    state.synced,
                    "clock offset %.2f ms ± %.2f ms (${state.syncSamples} samples)".format(state.syncOffsetMs, state.syncUncertaintyMs),
                    "clock not synchronised",
                )
                StatRow("round trip", "%.2f ms".format(state.syncRoundTripMs))
            }
        }

        SectionCard(title = "Capture") {
            Column {
                StatRow("camera", state.cameraLabel)
                StatRow("capture rate", "%.1f fps".format(state.captureFps))
                StatRow("transmit rate", "%.1f fps".format(state.transmissionFps))
                StatRow("frames sent", "${state.framesSent}")
                StatRow("detection latency", "%.1f ms".format(state.trackingLatencyMs))
                StatRow("uplink estimate", "%.0f kB/s".format(state.bytesPerSecond / 1000.0))
                StatRow("model delegate", state.modelDelegate)
                StatusPill(state.handDetected, "hand detected (${state.lastObservation?.landmarks?.size ?: 0}/21 landmarks)", "no hand in view")
            }
        }

        SectionCard(title = "Calibration mode", subtitle = "The tablet drives this remotely during calibration") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusPill(state.calibrationMode, "detecting checkerboard", "idle (tracking mode)")
                StatRow("boards sent", "${state.boardsDetected}")
                if (state.lastDetectionInfo.isNotBlank()) InfoBanner(state.lastDetectionInfo)
                OutlinedButton(onClick = { controller.setCalibrationMode(!state.calibrationMode) }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (state.calibrationMode) "Stop board detection" else "Start board detection")
                }
            }
        }

        SectionCard(title = "Landmarks seen here") {
            LandmarkOverlay2D(state.lastObservation, pointColor = HandTraceTeal)
        }

        SectionCard(title = "Pipeline transitions", subtitle = "every capture/calibration state change") {
            if (state.transitions.isEmpty()) {
                Text("no transitions recorded yet", style = MaterialTheme.typography.bodySmall)
            } else {
                MessageList(
                    state.transitions.takeLast(16).map { transition ->
                        "${transition.atMs} ms: ${transition.from.name} → ${transition.to.name} · ${transition.reason}"
                    }.reversed(),
                    max = 16,
                )
            }
        }
        SectionCard(title = "Diagnostics") {
            MessageList(state.diagnostics.reversed(), max = 15)
        }

        OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) { Text("Settings") }
    }
}
