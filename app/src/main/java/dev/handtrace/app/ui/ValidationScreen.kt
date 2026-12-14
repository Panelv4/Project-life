package dev.handtrace.app.ui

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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.handtrace.app.data.SessionEntity
import dev.handtrace.app.data.SessionRepository
import dev.handtrace.core.validation.ValidationStudies
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Validation mode. Every number shown here is computed from a recording that the user actually made
 * on this device; if a recording cannot support an experiment the report says so instead of guessing.
 */
@Composable
fun ValidationScreen(
    repository: SessionRepository,
    onBack: () -> Unit,
) {
    val sessions by repository.sessions.collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<SessionEntity?>(null) }
    var report by remember { mutableStateOf<List<String>>(emptyList()) }
    var status by remember { mutableStateOf<String?>(null) }
    var refA by remember { mutableStateOf("0") }
    var refB by remember { mutableStateOf("5") }
    var refMm by remember { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Validation", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = HandTraceTeal)
            TextButton(onClick = onBack) { Text("Back") }
        }

        InfoBanner(
            "Experiments run on a recorded session: A static stability, B known distances, C articulation range, " +
                "D rigid-body consistency, E repeatability, F occlusion, G timestamp separation impact.",
        )

        SectionCard(title = "Select a recording") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (sessions.isEmpty()) Text("no recordings available", style = MaterialTheme.typography.bodySmall)
                sessions.forEach { session ->
                    OutlinedButton(
                        onClick = { selected = session; report = emptyList(); status = null },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            (if (selected?.id == session.id) "● " else "") + "${session.name} · ${session.frameCount} frames",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }

        SectionCard(title = "Reference distance (experiment B, optional)") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Measure a rigid object with callipers while a landmark pair rests on its ends, then enter the true distance. " +
                        "Without a reference the experiment reports that no data exists.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(refA, { refA = it.filter(Char::isDigit).take(2) }, label = { Text("Landmark A") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(refB, { refB = it.filter(Char::isDigit).take(2) }, label = { Text("Landmark B") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(refMm, { refMm = it.filter { c -> c.isDigit() || c == '.' }.take(6) }, label = { Text("mm") }, modifier = Modifier.weight(1f), singleLine = true)
                }
            }
        }

        Button(
            onClick = {
                val session = selected
                if (session == null) {
                    status = "select a recording first"
                    return@Button
                }
                status = "running experiments on ${session.frameCount} frames…"
                scope.launch {
                    val frames = withContext(Dispatchers.IO) { repository.frames(session) }
                    val references = buildList {
                        val a = refA.toIntOrNull()
                        val b = refB.toIntOrNull()
                        val mm = refMm.toDoubleOrNull()
                        if (a != null && b != null && mm != null && mm > 0) add(Triple(a, b, mm))
                    }
                    val lines = withContext(Dispatchers.Default) {
                        ValidationStudies.fullReport(frames, references)
                    }
                    report = lines
                    status = "report ready (${frames.size} frames, ${references.size} reference distance(s))"
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Run experiments") }

        InfoBanner(status)

        if (report.isNotEmpty()) {
            SectionCard(title = "Report", subtitle = "Values are measured, not simulated") {
                Column {
                    report.forEach { line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(vertical = 3.dp),
                        )
                    }
                }
            }
            OutlinedButton(
                onClick = {
                    val session = selected ?: return@OutlinedButton
                    scope.launch {
                        val directory = File(repository.exportDirectory(), "validation").apply { mkdirs() }
                        val file = File(directory, "${session.id}-validation.txt")
                        withContext(Dispatchers.IO) {
                            file.writeText(
                                buildString {
                                    appendLine("HandTrace validation report")
                                    appendLine("session: ${session.name} (${session.id})")
                                    appendLine("frames: ${session.frameCount}")
                                    appendLine("calibration: ${session.calibrationId ?: "none"}")
                                    appendLine()
                                    report.forEach { appendLine(it) }
                                },
                            )
                        }
                        status = "saved to ${file.absolutePath}"
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Save report") }
        }

        SectionCard(title = "How to produce usable validation data") {
            Text(
                "A · static: hold the hand still 20 s. B · known distance: see above. C · articulation: perform full finger " +
                    "flexion/extension. D · rigid body: rotate the hand without changing finger pose. E · repeatability: record the " +
                    "same motion three times as separate sessions — the report states that it needs repeated runs. F · occlusion: " +
                    "occlude one camera deliberately. G · separation: run as normal; bins come from the recorded timestamps.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
