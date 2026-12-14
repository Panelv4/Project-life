package dev.handtrace.app.ui

import androidx.camera.core.CameraSelector
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.handtrace.app.core.AppSettings
import dev.handtrace.core.filter.FilterMode

@Composable
fun SettingsScreen(
    settings: AppSettings,
    onBack: () -> Unit,
    onReapply: () -> Unit,
) {
    val current = settings.current
    var portText by remember { mutableStateOf(current.serverPort.toString()) }
    var columnsText by remember { mutableStateOf(current.targetColumns.toString()) }
    var rowsText by remember { mutableStateOf(current.targetRows.toString()) }
    var squareText by remember { mutableStateOf(current.squareSizeMm.toString()) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = HandTraceTeal)
            TextButton(onClick = onBack) { Text("Back") }
        }

        SectionCard(title = "Network") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = { text ->
                        portText = text.filter { it.isDigit() }.take(5)
                        portText.toIntOrNull()?.let { port ->
                            if (port in 1024..65535) settings.update { it.copy(serverPort = port) }
                        }
                    },
                    label = { Text("WebSocket port") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = current.lastServerHost,
                    onValueChange = { host -> settings.update { it.copy(lastServerHost = host.trim()) } },
                    label = { Text("Last tablet address (phone only)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Changing the port requires restarting the MASTER server (exit and re-enter MASTER mode).",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionCard(title = "Cameras") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("MASTER camera", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LensButton("Back", current.primaryCameraLensFacing == CameraSelector.LENS_FACING_BACK) {
                        settings.update { it.copy(primaryCameraLensFacing = CameraSelector.LENS_FACING_BACK) }
                    }
                    LensButton("Front", current.primaryCameraLensFacing == CameraSelector.LENS_FACING_FRONT) {
                        settings.update { it.copy(primaryCameraLensFacing = CameraSelector.LENS_FACING_FRONT) }
                    }
                }
                Text("SECONDARY camera", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LensButton("Back", current.secondaryCameraLensFacing == CameraSelector.LENS_FACING_BACK) {
                        settings.update { it.copy(secondaryCameraLensFacing = CameraSelector.LENS_FACING_BACK) }
                    }
                    LensButton("Front", current.secondaryCameraLensFacing == CameraSelector.LENS_FACING_FRONT) {
                        settings.update { it.copy(secondaryCameraLensFacing = CameraSelector.LENS_FACING_FRONT) }
                    }
                }
                Text("Analysis resolution", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1280 to 720, 960 to 540, 640 to 480).forEach { (w, h) ->
                        OutlinedButton(
                            onClick = { settings.update { it.copy(targetWidth = w, targetHeight = h) } },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                if (current.targetWidth == w && current.targetHeight == h) "● ${w}x$h" else "$w x $h",
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
                Text(
                    "Resolution and lens changes take effect when the role is restarted (exit and re-enter MASTER/SECONDARY). " +
                        "They also invalidate the active calibration: intrinsics depend on both, and the stored camera " +
                        "fingerprint will no longer match.",
                    style = MaterialTheme.typography.labelSmall,
                    color = HandTraceAmber,
                )
            }
        }

        SectionCard(title = "Checkerboard") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = columnsText,
                        onValueChange = { text ->
                            columnsText = text.filter { it.isDigit() }.take(2)
                            columnsText.toIntOrNull()?.let { value ->
                                if (value in 3..20) settings.update { it.copy(targetColumns = value) }
                            }
                        },
                        label = { Text("Columns (inner)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = rowsText,
                        onValueChange = { text ->
                            rowsText = text.filter { it.isDigit() }.take(2)
                            rowsText.toIntOrNull()?.let { value ->
                                if (value in 3..20) settings.update { it.copy(targetRows = value) }
                            }
                        },
                        label = { Text("Rows (inner)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(
                    value = squareText,
                    onValueChange = { text ->
                        squareText = text.filter { it.isDigit() || it == '.' }.take(6)
                        squareText.toDoubleOrNull()?.let { value ->
                            if (value in 5.0..200.0) settings.update { it.copy(squareSizeMm = value) }
                        }
                    },
                    label = { Text("Square size (mm)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Count inner corners, not squares. The square size sets the metric scale of every measurement.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionCard(title = "Reconstruction thresholds") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SliderSetting("Minimum detector confidence", current.minConfidence.toFloat(), 0.1f..0.9f) { value ->
                    settings.update { it.copy(minConfidence = value.toDouble()) }
                }
                SliderSetting("Minimum metric confidence", current.minMetricConfidence.toFloat(), 0.1f..0.95f) { value ->
                    settings.update { it.copy(minMetricConfidence = value.toDouble()) }
                }
                SliderSetting("Maximum reprojection error (px)", current.maxReprojectionPx.toFloat(), 2f..25f) { value ->
                    settings.update { it.copy(maxReprojectionPx = value.toDouble()) }
                }
                SliderSetting("Minimum ray angle (°)", current.minRayAngleDeg.toFloat(), 0.5f..15f) { value ->
                    settings.update { it.copy(minRayAngleDeg = value.toDouble()) }
                }
                SliderSetting("Maximum separation (ms)", current.maxSeparationMs.toFloat(), 5f..50f) { value ->
                    settings.update { it.copy(maxSeparationMs = value.toDouble()) }
                }
                SliderSetting("Warning separation (ms)", current.warnSeparationMs.toFloat(), 2f..30f) { value ->
                    settings.update { it.copy(warnSeparationMs = value.toDouble()) }
                }
                Text(
                    "Rejecting more is always honest; accepting more is not. Raising the reprojection threshold " +
                        "admits points whose 3D position the geometry cannot support.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionCard(title = "Filtering (display only; raw values are always stored)") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterMode.entries.forEach { mode ->
                        OutlinedButton(
                            onClick = { settings.update { it.copy(filterMode = mode) } },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                if (current.filterMode == mode) "● ${mode.name.lowercase()}" else mode.name.lowercase(),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
                SliderSetting("One Euro min cutoff (Hz)", current.oneEuroMinCutoff.toFloat(), 0.2f..5f) { value ->
                    settings.update { it.copy(oneEuroMinCutoff = value.toDouble()) }
                }
                SliderSetting("One Euro beta", current.oneEuroBeta.toFloat(), 0f..0.2f) { value ->
                    settings.update { it.copy(oneEuroBeta = value.toDouble()) }
                }
                Text(
                    "Lower cutoff = smoother and laggier. Raw and filtered trajectories are both kept in the recording " +
                        "so that any smoothing claim can be re-checked offline.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Button(onClick = onReapply, modifier = Modifier.fillMaxWidth()) {
            Text("Apply to running session")
        }
    }
}

@Composable
private fun LensButton(label: String, selected: Boolean, onClick: () -> Unit) {
    if (selected) {
        Button(onClick = onClick) { Text("● $label") }
    } else {
        OutlinedButton(onClick = onClick) { Text(label) }
    }
}

@Composable
private fun SliderSetting(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("%.2f".format(value), style = MaterialTheme.typography.bodySmall, color = HandTraceTeal)
        }
        Slider(value = value, onValueChange = onChange, valueRange = range)
    }
}
