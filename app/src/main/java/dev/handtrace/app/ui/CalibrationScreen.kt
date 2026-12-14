package dev.handtrace.app.ui

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.handtrace.app.core.AppSettings
import dev.handtrace.app.master.MasterController
import dev.handtrace.core.calibration.CalibrationValidator

@Composable
fun CalibrationScreen(
    controller: MasterController,
    settings: AppSettings,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val coordinator = controller.calibration
    val state by coordinator.state.collectAsState()
    val master by controller.state.collectAsState()
    var message by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableStateOf(0) }
    val saved = remember(refresh) { coordinator.savedCalibrations() }
    val settingsValue = settings.current

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Calibration", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = HandTraceTeal)
            TextButton(onClick = onBack) { Text("Back") }
        }

        PipelineHealthCard(
            snapshot = master.lifecycle,
            stage = master.stalledStage,
            onRecover = { controller.recoverPipeline() },
            title = "Pipeline during calibration",
        )

        SectionCard(
            title = "Step 1 · Checkerboard",
            subtitle = "Inner corners ${settingsValue.targetColumns} × ${settingsValue.targetRows}, square ${settingsValue.squareSizeMm} mm",
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Print the board and mount it rigidly on a flat surface. The square size is the metric scale of the " +
                        "whole rig: if it is wrong, every 3D distance is wrong by the same factor.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
                    Text("Change board geometry")
                }
            }
        }

        SectionCard(title = "Step 2 · Intrinsics (per camera)") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusPill(state.primaryViews >= CalibrationValidator.MIN_INTRINSIC_VIEWS, "tablet views: ${state.primaryViews}", "tablet views: ${state.primaryViews} (need ${CalibrationValidator.MIN_INTRINSIC_VIEWS})")
                StatusPill(state.secondaryViews >= CalibrationValidator.MIN_INTRINSIC_VIEWS, "phone views: ${state.secondaryViews}", "phone views: ${state.secondaryViews} (need ${CalibrationValidator.MIN_INTRINSIC_VIEWS})")
                StatRow("stereo pairs", "${state.stereoPairs} / ${CalibrationValidator.MIN_STEREO_PAIRS} minimum")
                StatRow("stereo separation window", "%.0f ms".format(dev.handtrace.app.master.CalibrationCoordinator.MAX_PAIR_SEPARATION_MS))
                StatusPill(master.peerConnected, "phone connected: ${master.peerName ?: "?"}", "phone not connected — the phone cannot send board views")
                Spacer(Modifier.height(2.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.collecting) {
                        OutlinedButton(onClick = { controller.exitCalibrationMode(); message = "collection stopped" }, modifier = Modifier.weight(1f)) {
                            Text("Stop collecting")
                        }
                    } else {
                        Button(onClick = { controller.enterCalibrationMode() }, modifier = Modifier.weight(1f)) { Text("Start collecting") }
                    }
                    OutlinedButton(
                        onClick = { message = controller.runIntrinsicCalibration() ?: "intrinsic calibration solved" },
                        modifier = Modifier.weight(1f),
                        enabled = !state.busy,
                    ) { Text("Solve intrinsics") }
                }
                Text(
                    "Move the board slowly through the view: corners, edges, several distances and tilts. Both cameras must " +
                        "see the board for stereo; at least ${CalibrationValidator.MIN_STEREO_PAIRS} simultaneous views are required.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionCard(title = "Step 3 · Stereo extrinsics") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusPill(state.stereoReady, "ready (${state.stereoPairs} pairs)", "not ready")
                OutlinedButton(
                    onClick = { message = controller.runStereoCalibration() ?: "stereo calibration complete and activated" },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = state.stereoReady && !state.busy,
                ) { Text("Solve stereo") }
                state.report?.let { report ->
                    StatRow("grade", report.grade.label, highlight = true)
                    StatRow("baseline", "%.1f mm".format(report.baselineMm))
                    StatRow("primary RMS", "%.2f px".format(report.primaryRmsPx))
                    StatRow("secondary RMS", "%.2f px".format(report.secondaryRmsPx))
                    StatRow("stereo RMS", "%.2f px".format(report.stereoRmsPx))
                    StatRow("rotation orthonormality", "%.2e".format(report.rotationOrthonormalityError))
                    StatRow("depth uncertainty @500 mm", "%.1f mm".format(report.expectedDepthUncertaintyAt500Mm))
                    StatRow("usable", if (report.usable) "yes" else "no", highlight = report.usable)
                    Spacer(Modifier.height(4.dp))
                    report.issues.forEach { issue ->
                        InfoBanner(
                            "${issue.message} ${issue.remediation}",
                            color = if (issue.severity == dev.handtrace.core.calibration.IssueSeverity.ERROR) HandTraceRed else HandTraceAmber,
                        )
                    }
                }
                ErrorBanner(message)
            }
        }

        SectionCard(title = "Saved calibrations", subtitle = "Activating a calibration reloads the projection matrices") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (saved.isEmpty()) {
                    Text("none yet", style = MaterialTheme.typography.bodySmall)
                }
                saved.forEach { bundle ->
                    val active = bundle.id == state.activeBundle?.id
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "${bundle.id}${if (active) "  ● active" else ""}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = if (active) HandTraceTeal else MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            "${bundle.target.columns}×${bundle.target.rows} @ ${bundle.target.squareSizeMm} mm · ${bundle.createdAtEpochMs}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { controller.activateCalibration(bundle.id); refresh++ },
                                enabled = !active,
                            ) { Text("Activate") }
                            OutlinedButton(
                                onClick = { coordinator.deleteCalibration(bundle.id); refresh++ },
                            ) { Text("Delete") }
                        }
                    }
                }
                OutlinedButton(
                    onClick = {
                        val error = controller.runIntrinsicCalibration()
                        message = error ?: "intrinsics solved"
                        refresh++
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Refresh list") }
            }
        }

        SectionCard(title = "Active calibration") {
            if (master.calibrationId == null) {
                Text(
                    "No calibration is loaded. HandTrace will not report 3D measurements until a stereo calibration is active.",
                    style = MaterialTheme.typography.bodySmall,
                    color = HandTraceAmber,
                )
            } else {
                Column {
                    StatRow("id", master.calibrationId ?: "", highlight = true)
                    StatRow("grade", master.calibrationGrade ?: "?")
                    Text(master.calibrationSummaryLine, style = MaterialTheme.typography.bodySmall)
                    master.calibrationWarnings.forEach { warning -> InfoBanner(warning, color = HandTraceAmber) }
                }
            }
        }

        SectionCard(title = "Collection log") {
            MessageList(state.messages.reversed(), max = 20)
        }
    }
}
