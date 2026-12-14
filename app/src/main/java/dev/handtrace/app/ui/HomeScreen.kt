package dev.handtrace.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Home screen: role selection, connection state, calibration state and recent sessions.
 * The wording deliberately distinguishes what is configured, what is measured and what is missing.
 */
@Composable
fun HomeScreen(
    deviceName: String,
    deviceId: String,
    appVersion: String,
    calibrationSummary: String,
    calibrationGrade: String?,
    sessionCount: Int,
    lastSessionSummary: String?,
    onStartMaster: () -> Unit,
    onStartSecondary: () -> Unit,
    onOpenCalibration: () -> Unit,
    onOpenSessions: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenValidation: () -> Unit,
    onOpenDocs: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("HandTrace", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = HandTraceTeal)
        Text(
            "Dual-Android stereo hand motion capture · v$appVersion",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SectionCard(title = "This device", subtitle = "$deviceName · $deviceId") {
            Column {
                StatRow("role", "not started")
                StatRow("calibration", calibrationGrade ?: "none")
                Text(
                    calibrationSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }

        SectionCard(title = "Start", subtitle = "Choose the role this device plays in the rig") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onStartMaster, modifier = Modifier.fillMaxWidth()) {
                    Text("MASTER mode (tablet)")
                }
                OutlinedButton(onClick = onStartSecondary, modifier = Modifier.fillMaxWidth()) {
                    Text("SECONDARY camera mode (phone)")
                }
                Text(
                    "The MASTER hosts the WebSocket server, reconstructs 3D and records. " +
                        "The SECONDARY detects landmarks locally and streams observations, not video.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionCard(title = "Calibration", subtitle = "Intrinsics per camera + relative stereo geometry") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOpenCalibration, modifier = Modifier.fillMaxWidth()) {
                    Text("Open calibration")
                }
                Text(
                    "Without a calibration the app will not report 3D measurements. " +
                        "MediaPipe's monocular world landmarks are shown separately and are never treated as metric.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionCard(title = "Recordings", subtitle = "$sessionCount session(s) stored") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (lastSessionSummary != null) {
                    Text(lastSessionSummary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onOpenSessions, modifier = Modifier.weight(1f)) { Text("Sessions") }
                    OutlinedButton(onClick = onOpenValidation, modifier = Modifier.weight(1f)) { Text("Validation") }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onOpenSettings, modifier = Modifier.weight(1f)) { Text("Settings") }
            OutlinedButton(onClick = onOpenDocs, modifier = Modifier.weight(1f)) { Text("Docs") }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            "Scientific note: HandTrace measures what two calibrated cameras can actually observe. " +
                "Landmarks that only one camera sees are reported as occluded, never interpolated.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(1.dp))
    }
}
