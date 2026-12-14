package dev.handtrace.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.handtrace.core.lifecycle.TrackingLifecycle
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.HandReconstruction
import dev.handtrace.core.model.LandmarkValidity

@Composable
fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = HandTraceSurface),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = HandTraceTeal, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

@Composable
fun StatRow(label: String, value: String, highlight: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = if (highlight) HandTraceTeal else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
fun StatusPill(active: Boolean, activeText: String, inactiveText: String, modifier: Modifier = Modifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .background(if (active) HandTraceTeal else HandTraceRed, CircleShape),
        )
        Spacer(Modifier.size(6.dp))
        Text(
            if (active) activeText else inactiveText,
            style = MaterialTheme.typography.bodySmall,
            color = if (active) HandTraceTeal else HandTraceRed,
        )
    }
}

@Composable
fun MessageList(lines: List<String>, modifier: Modifier = Modifier, max: Int = 12) {
    Column(modifier = modifier) {
        if (lines.isEmpty()) {
            Text("—", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        lines.takeLast(max).forEach { line ->
            Text(
                line,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 1.dp),
            )
        }
    }
}

/**
 * 2D landmark overlay for one camera observation. Missing landmarks are drawn as hollow rings so
 * an incomplete detection is never confused with a measured one.
 */
@Composable
fun LandmarkOverlay2D(
    observation: HandObservation?,
    modifier: Modifier = Modifier,
    pointColor: Color = HandTraceBlue,
) {
    Box(
        modifier = modifier.background(Color(0xFF0A0F1E), RoundedCornerShape(10.dp)),
    ) {
        if (observation == null) {
            Text(
                "no observation",
                modifier = Modifier.align(Alignment.Center),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Box
        }
        Canvas(modifier = Modifier.fillMaxWidth().height(220.dp)) {
            val landmarks = observation.landmarks.associateBy { it.index }
            for ((a, b) in HandLandmarks.BONES) {
                val pa = landmarks[a]
                val pb = landmarks[b]
                if (pa == null || pb == null) continue
                drawLine(
                    color = pointColor.copy(alpha = 0.6f),
                    start = Offset(pa.xNorm.toFloat() * size.width, pa.yNorm.toFloat() * size.height),
                    end = Offset(pb.xNorm.toFloat() * size.width, pb.yNorm.toFloat() * size.height),
                    strokeWidth = 3f,
                )
            }
            for (index in 0 until HandLandmarks.COUNT) {
                val landmark = landmarks[index]
                val center = if (landmark != null) {
                    Offset(landmark.xNorm.toFloat() * size.width, landmark.yNorm.toFloat() * size.height)
                } else {
                    null
                }
                if (center != null) {
                    drawCircle(color = pointColor, radius = 5f, center = center)
                } else {
                    // Draw the "missing" ring in a corner so it is visible but not a fake position.
                    val placeholder = Offset(8f + index * 10f, size.height - 10f)
                    drawCircle(color = HandTraceRed.copy(alpha = 0.5f), radius = 3f, center = placeholder, style = Stroke(width = 1.5f))
                }
            }
        }
        Text(
            "capture ${observation.captureTimestampNs / 1_000_000} ms · ${observation.timestampSource.name.lowercase()} · ${observation.landmarks.size}/21 · ${observation.handedness.name}",
            modifier = Modifier.align(Alignment.BottomStart).padding(6.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Per-landmark validity table: the honest view of what was actually measured. */
@Composable
fun LandmarkStateTable(reconstruction: HandReconstruction?, modifier: Modifier = Modifier) {
    if (reconstruction == null) {
        Text("no reconstruction yet", style = MaterialTheme.typography.bodySmall)
        return
    }
    Column(modifier = modifier) {
        reconstruction.landmarks.chunked(7).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                row.forEach { landmark ->
                    val color = when (landmark.state) {
                        LandmarkValidity.VALID -> HandTraceTeal
                        LandmarkValidity.LOW_CONFIDENCE -> HandTraceAmber
                        LandmarkValidity.OCCLUDED -> HandTraceBlue
                        LandmarkValidity.INVALID_GEOMETRY -> HandTraceRed
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Column(
                        modifier = Modifier
                            .background(color.copy(alpha = 0.15f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    ) {
                        Text(HandLandmarks.name(landmark.index).take(10), style = MaterialTheme.typography.labelSmall, color = color)
                        Text(
                            landmark.state.name.take(8),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
fun KeyValueTable(rows: List<Pair<String, String>>, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        rows.forEach { (key, value) -> StatRow(key, value) }
    }
}

@Composable
fun ErrorBanner(message: String?, modifier: Modifier = Modifier) {
    if (message.isNullOrBlank()) return
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(HandTraceRed.copy(alpha = 0.18f), RoundedCornerShape(10.dp))
            .padding(10.dp),
    ) {
        Text(message, style = MaterialTheme.typography.bodySmall, color = HandTraceRed)
    }
}

@Composable
fun InfoBanner(message: String?, modifier: Modifier = Modifier, color: Color = HandTraceBlue) {
    if (message.isNullOrBlank()) return
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(color.copy(alpha = 0.15f), RoundedCornerShape(10.dp))
            .padding(10.dp),
    ) {
        Text(message, style = MaterialTheme.typography.bodySmall, color = color)
    }
}

/**
 * Shows what the pipeline is actually doing — and, when it is not healthy, exactly which stage
 * stopped working and a way to rebuild it without restarting the app. A frozen hand must never be
 * presented as if it were live tracking.
 */
@Composable
fun PipelineHealthCard(
    snapshot: TrackingLifecycle.Snapshot?,
    stage: TrackingLifecycle.RecoveryStage?,
    onRecover: () -> Unit,
    title: String = "Pipeline",
    modifier: Modifier = Modifier,
) {
    val stateLabel = snapshot?.state?.name?.replace('_', ' ')?.lowercase() ?: "not running"
    val healthy = snapshot != null && snapshot.state == TrackingLifecycle.TrackingState.LIVE_TRACKING
    SectionCard(
        title = title,
        subtitle = snapshot?.let { snapshot ->
            snapshot.message.ifBlank { snapshot.lastOutcome }
        }?.takeIf { it.isNotBlank() } ?: if (healthy) "live tracking verified" else stateLabel,
        modifier = modifier,
    ) {
        Column {
            StatusPill(healthy, "state: $stateLabel", "state: $stateLabel")
            if (snapshot != null) {
                Spacer(Modifier.height(4.dp))
                StatRow("frame consumer", snapshot.frameSink.name.lowercase())
                StatRow("last camera frame", formatAge(snapshot.lastFrameAgeMs))
                StatRow("last detector result", formatAge(snapshot.lastObservationAgeMs))
                StatRow("last UI update", formatAge(snapshot.lastUiDispatchAgeMs))
                StatRow("recoveries this session", "${snapshot.recoveryAttempts} attempts")
                if (stage != null) {
                    Spacer(Modifier.height(6.dp))
                    InfoBanner("pipeline stalled at: ${stageLabel(stage)}", color = HandTraceRed)
                    Spacer(Modifier.height(6.dp))
                    Button(onClick = onRecover, modifier = Modifier.fillMaxWidth()) { Text("Rebuild pipeline") }
                }
            } else {
                Spacer(Modifier.height(4.dp))
                Text("The pipeline has not been started yet.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun formatAge(ageMs: Long): String =
    if (ageMs == Long.MAX_VALUE || ageMs < 0) "never" else "$ageMs ms ago"

/** Human label for a recovery stage, used by the UI and by the diagnostics log. */
fun stageLabel(stage: TrackingLifecycle.RecoveryStage): String = when (stage) {
    TrackingLifecycle.RecoveryStage.NONE -> "healthy"
    TrackingLifecycle.RecoveryStage.CAMERA_FRAMES -> "camera frames (no frames arriving)"
    TrackingLifecycle.RecoveryStage.DETECTOR_OBSERVATIONS -> "hand detector (frames arrive, no observations)"
    TrackingLifecycle.RecoveryStage.UI_DISPATCH -> "UI update (observations arrive, nothing displayed)"
    TrackingLifecycle.RecoveryStage.CALIBRATION_PROCESSING -> "calibration solving"
}
