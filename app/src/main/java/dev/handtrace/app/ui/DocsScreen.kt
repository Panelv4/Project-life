package dev.handtrace.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** In-app quick reference. The full documents live in `docs/` in the repository. */
@Composable
fun DocsScreen(onBack: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Docs", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = HandTraceTeal)
            TextButton(onClick = onBack) { Text("Back") }
        }

        SectionCard(title = "Device setup") {
            Text(
                "1. Put the tablet (MASTER) and the phone (SECONDARY) on the same Wi-Fi network. Guest networks and " +
                    "client-isolation break the WebSocket link.\n" +
                    "2. Mount both devices rigidly, roughly 40–80° apart, both seeing the same workspace. Baseline and " +
                    "convergence angle set the depth accuracy.\n" +
                    "3. Start MASTER on the tablet: it shows the listening address and port (default 45870).\n" +
                    "4. Start SECONDARY on the phone, press Discover (or type the tablet IP), then Connect.\n" +
                    "5. Wait until the clock sync indicator shows a bound of a few milliseconds before recording.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        SectionCard(title = "Calibration") {
            Text(
                "Print a checkerboard and enter its inner-corner counts and square size in Settings.\n" +
                    "Collect at least 8 views per camera and 6 simultaneous stereo pairs, covering the corners of the " +
                    "workspace and a range of tilts and distances.\n" +
                    "Solve intrinsics first, then stereo. The stereo report shows baseline, reprojection RMS, epipolar " +
                    "RMS and the expected depth uncertainty at 500 mm. Depth uncertainty scales with distance² / baseline.\n" +
                    "Changing the board, the lens or the analysis resolution invalidates a calibration: the stored camera " +
                    "fingerprint will not match and the app warns you instead of silently using stale intrinsics.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        SectionCard(title = "Coordinate systems and units") {
            Text(
                "All metric values are millimetres (angles in degrees, time in nanoseconds on a common monotonic timeline).\n" +
                    "Stereo world frame = the MASTER camera's optical frame at calibration time: x right, y down, z forward.\n" +
                    "Hand frame: origin at the wrist, x towards the little finger, y towards the fingertips, z = palm normal (right-handed).\n" +
                    "2D observations are normalized image coordinates in the analysis image and are undistorted before triangulation.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        SectionCard(title = "What is measured and what is not") {
            Text(
                "Measured: 2D landmarks per camera with confidence, capture timestamps, clock offset/RTT/uncertainty, " +
                    "per-landmark 3D positions with reprojection residuals, pair separation, joint angles from reconstructed " +
                    "points, velocities, fingertip trajectories, wrist orientation, hand span.\n" +
                    "Not measured: anything a landmark pair cannot observe. A landmark seen by one camera is OCCLUDED and has " +
                    "no 3D value. A landmark whose rays do not intersect within the thresholds is INVALID_GEOMETRY. " +
                    "MediaPipe's monocular world landmarks are a model estimate from a single camera and are never treated " +
                    "as metric data.\n" +
                    "Joint angles come from surface markers, not joint centres: they are consistent and repeatable but are " +
                    "not clinical goniometry.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        SectionCard(title = "Dataset") {
            Text(
                "Each recording is one JSON document (schema v1) plus a CSV of per-landmark rows. Per frame: timestamps, " +
                    "separation, sync uncertainty, reliability, raw observations from both cameras, every landmark with its " +
                    "validity state, raw and filtered 3D points, joint angles, velocities and performance timings. " +
                    "Metadata records device model, camera labels, calibration id, filter settings, thresholds and units. " +
                    "Replay uses the recorded data; nothing is re-generated.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        SectionCard(title = "Known limitations") {
            Text(
                "· Two Android devices with independent, drifting clocks: separation is corrected but never zero, and the " +
                    "residual uncertainty is reported with every frame.\n" +
                    "· MediaPipe landmark noise dominates accuracy at short baselines; expect millimetre-to-centimetre " +
                    "variation depending on distance, lighting and motion.\n" +
                    "· No temporal model: a landmark that is not observed in both cameras in the same instant stays missing.\n" +
                    "· Rolling shutter cameras: a moving hand produces small geometric distortions that calibration cannot remove.\n" +
                    "· Validation and performance numbers depend on the hardware and must be re-measured per device pair.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
