package dev.handtrace.core.recording

import dev.handtrace.core.model.HandLandmarks
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import java.io.File

/**
 * Dataset serialisation.
 *
 * Every export contains the raw 2D observations *and* the derived 3D/angular data, together with
 * the calibration identifier, clock-sync state, filter and acceptance settings and the
 * measurement units. Processed values can therefore always be re-derived from the raw data.
 *
 * File layout written by [writeAll]:
 *  - `<session>.json`      — full session, schema-versioned (lossless)
 *  - `<session>_frames.csv`    — one row per reconstructed frame
 *  - `<session>_landmarks.csv` — one row per (frame, landmark), including missing states
 *  - `<session>_joints.csv`    — one row per (frame, joint angle)
 */
object DatasetExporter {

    @OptIn(ExperimentalSerializationApi::class)
    val json: Json = Json {
        prettyPrint = true
        // Documented dataset schema is snake_case; Kotlin property names stay idiomatic.
        namingStrategy = JsonNamingStrategy.SnakeCase
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
        allowSpecialFloatingPointValues = false
    }

    fun toJson(dataset: SessionDataset): String =
        json.encodeToString(SessionDataset.serializer(), dataset)

    fun fromJson(text: String): SessionDataset? = runCatching {
        json.decodeFromString(SessionDataset.serializer(), text)
    }.getOrNull()

    /** Compact single-line JSON for one frame — used by the append-only session log. */
    fun frameToJsonLine(frame: FrameRecord): String =
        compactJson.encodeToString(FrameRecord.serializer(), frame)

    fun frameFromJsonLine(line: String): FrameRecord? = runCatching {
        compactJson.decodeFromString(FrameRecord.serializer(), line)
    }.getOrNull()

    fun metadataToJson(metadata: SessionMetadata): String =
        json.encodeToString(SessionMetadata.serializer(), metadata)

    fun metadataFromJson(text: String): SessionMetadata? = runCatching {
        json.decodeFromString(SessionMetadata.serializer(), text)
    }.getOrNull()

    private val compactJson: Json = Json {
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
        allowSpecialFloatingPointValues = false
    }

    fun framesCsv(dataset: SessionDataset): String {
        val sb = StringBuilder()
        sb.append(
            listOf(
                "frame_index", "timestamp_ns", "secondary_timestamp_ns", "separation_ns",
                "sync_uncertainty_ns", "reliability", "valid_landmarks", "occluded", "low_confidence",
                "invalid_geometry", "missing", "temporal_mismatch", "mean_reprojection_px",
                "mean_confidence", "wrist_speed_mm_s", "mean_fingertip_speed_mm_s",
                "hand_span_mm", "palm_width_mm", "wrist_roll_deg", "wrist_pitch_deg", "wrist_yaw_deg",
                "primary_frame_id", "secondary_frame_id", "primary_capture_ns", "secondary_capture_ns",
                "end_to_end_ms", "reconstruction_mode", "estimated_scale_mm",
            ).joinToString(","),
        ).append('\n')

        for (f in dataset.frames) {
            val states = f.landmarks.groupingBy { it.state }.eachCount()
            val validPoints = f.landmarks.filter { it.isValid }
            val meanReproj = if (validPoints.isEmpty()) null else validPoints.mapNotNull { l ->
                val a = l.reprojectionPx1
                val b = l.reprojectionPx2
                if (a != null && b != null) (a + b) / 2.0 else null
            }.let { if (it.isEmpty()) null else it.average() }
            val meanConf = if (validPoints.isEmpty()) null else validPoints.map { it.confidence }.average()
            val row = listOf(
                f.frameIndex.toString(),
                f.timestampNs.toString(),
                f.secondaryTimestampNs.toString(),
                f.separationNs.toString(),
                f.syncUncertaintyNs.toString(),
                f.reliability,
                f.validLandmarkCount.toString(),
                (states["OCCLUDED"] ?: 0).toString(),
                (states["LOW_CONFIDENCE"] ?: 0).toString(),
                (states["INVALID_GEOMETRY"] ?: 0).toString(),
                (states["TEMPORARILY_MISSING"] ?: 0).toString(),
                (states["TEMPORALLY_MISMATCHED"] ?: 0).toString(),
                num(meanReproj),
                num(meanConf),
                num(f.wristSpeedMmPerSec),
                num(f.meanFingertipSpeedMmPerSec),
                num(f.handSpanMm),
                num(f.palmWidthMm),
                num(f.wristOrientationDeg?.getOrNull(0)),
                num(f.wristOrientationDeg?.getOrNull(1)),
                num(f.wristOrientationDeg?.getOrNull(2)),
                f.primary?.frameId?.toString() ?: "",
                f.secondary?.frameId?.toString() ?: "",
                f.primary?.captureTimestampNs?.toString() ?: "",
                f.secondary?.captureTimestampNs?.toString() ?: "",
                num(f.performance?.endToEndMs),
                f.reconstructionMode,
                num(f.estimatedScaleMm),
            )
            sb.append(row.joinToString(",")).append('\n')
        }
        return sb.toString()
    }

    fun landmarksCsv(dataset: SessionDataset): String {
        val sb = StringBuilder()
        sb.append(
            listOf(
                "frame_index", "timestamp_ns", "landmark_id", "landmark_name", "state",
                "x_mm", "y_mm", "z_mm", "confidence", "reprojection_px_primary",
                "reprojection_px_secondary", "ray_angle_deg",
                "p2d_primary_x", "p2d_primary_y", "p2d_primary_conf",
                "p2d_secondary_x", "p2d_secondary_y", "p2d_secondary_conf",
                "filtered_x_mm", "filtered_y_mm", "filtered_z_mm",
                "velocity_x_mm_s", "velocity_y_mm_s", "velocity_z_mm_s", "speed_mm_s",
                "note",
            ).joinToString(","),
        ).append('\n')

        for (f in dataset.frames) {
            val primary2d = f.primary?.landmarks?.associateBy { it.id } ?: emptyMap()
            val secondary2d = f.secondary?.landmarks?.associateBy { it.id } ?: emptyMap()
            val filtered = f.filtered.associateBy { it.id }
            val velocities = f.velocities.associateBy { it.id }

            for (l in f.landmarks.sortedBy { it.id }) {
                val p = primary2d[l.id]
                val s = secondary2d[l.id]
                val fl = filtered[l.id]
                val v = velocities[l.id]
                val row = listOf(
                    f.frameIndex.toString(),
                    f.timestampNs.toString(),
                    l.id.toString(),
                    HandLandmarks.name(l.id),
                    l.state,
                    num(l.xMm), num(l.yMm), num(l.zMm),
                    num(l.confidence),
                    num(l.reprojectionPx1),
                    num(l.reprojectionPx2),
                    num(l.rayAngleDeg),
                    num(p?.xNorm), num(p?.yNorm), num(p?.confidence),
                    num(s?.xNorm), num(s?.yNorm), num(s?.confidence),
                    num(fl?.xMm), num(fl?.yMm), num(fl?.zMm),
                    num(v?.vxMmPerSec), num(v?.vyMmPerSec), num(v?.vzMmPerSec), num(v?.speedMmPerSec),
                    escape(l.note),
                )
                sb.append(row.joinToString(",")).append('\n')
            }
        }
        return sb.toString()
    }

    fun jointsCsv(dataset: SessionDataset): String {
        val sb = StringBuilder()
        sb.append(
            listOf(
                "frame_index", "timestamp_ns", "finger", "joint", "vertex_landmark_id",
                "angle_deg", "available", "convention", "angular_velocity_deg_s",
            ).joinToString(","),
        ).append('\n')
        for (f in dataset.frames) {
            for (j in f.joints) {
                val row = listOf(
                    f.frameIndex.toString(),
                    f.timestampNs.toString(),
                    j.finger,
                    j.joint,
                    j.vertexId.toString(),
                    num(j.angleDeg),
                    j.available.toString(),
                    j.convention,
                    num(j.angularVelocityDegPerSec),
                )
                sb.append(row.joinToString(",")).append('\n')
            }
        }
        return sb.toString()
    }

    /** Writes all export files into [directory] (created if needed) and returns them. */
    fun writeAll(directory: File, dataset: SessionDataset, baseName: String? = null): List<File> {
        if (!directory.exists()) directory.mkdirs()
        val safe = sanitise(baseName ?: dataset.metadata.name.ifBlank { dataset.metadata.sessionId })
        val jsonFile = File(directory, "$safe.json")
        jsonFile.writeText(toJson(dataset))
        val frames = File(directory, "${safe}_frames.csv")
        frames.writeText(framesCsv(dataset))
        val landmarks = File(directory, "${safe}_landmarks.csv")
        landmarks.writeText(landmarksCsv(dataset))
        val joints = File(directory, "${safe}_joints.csv")
        joints.writeText(jointsCsv(dataset))
        return listOf(jsonFile, frames, landmarks, joints)
    }

    fun sanitise(name: String): String {
        val cleaned = name.trim().replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_', '.')
        return cleaned.ifBlank { "session" }.take(64)
    }

    private fun num(value: Double?): String =
        if (value == null || !value.isFinite()) "" else String.format("%.6f", value)

    private fun escape(value: String): String =
        if (value.contains(',') || value.contains('"') || value.contains('\n')) {
            "\"" + value.replace("\"", "\"\"") + "\""
        } else {
            value
        }
}
