package dev.handtrace.core.recording

import dev.handtrace.core.model.Finger
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.HandReconstruction
import dev.handtrace.core.model.JointAngle
import dev.handtrace.core.model.LandmarkValidity
import dev.handtrace.core.model.PairReliability
import dev.handtrace.core.math.Vec3
import kotlinx.serialization.Serializable

const val DATASET_SCHEMA_VERSION = 1

/** Units used by every metric number in an export. */
const val UNITS_MM = "millimetres"
const val UNITS_DEG = "degrees"

/** Summary of the calibration that produced a recording (provenance, not the full matrices). */
@Serializable
data class CalibrationSummary(
    val calibrationId: String,
    val qualityGrade: String,
    val primaryRmsPx: Double,
    val secondaryRmsPx: Double,
    val stereoRmsPx: Double,
    val baselineMm: Double,
    val primaryImageWidth: Int,
    val primaryImageHeight: Int,
    val secondaryImageWidth: Int,
    val secondaryImageHeight: Int,
    val primaryCameraLabel: String,
    val secondaryCameraLabel: String,
    val targetColumns: Int,
    val targetRows: Int,
    val squareSizeMm: Double,
    val calibratedAtEpochMs: Long,
    val expectedDepthUncertaintyAt500Mm: Double,
)

/** Clock-sync state at the moment recording started. */
@Serializable
data class ClockSyncSummary(
    val synchronized: Boolean,
    val offsetNs: Long,
    val roundTripNs: Long,
    val uncertaintyNs: Long,
    val sampleCount: Int,
    val skewPpm: Double,
)

@Serializable
data class FilterSummary(
    val mode: String,
    val minCutoffHz: Double,
    val beta: Double,
    val derivativeCutoffHz: Double,
    val exponentialTimeConstantSec: Double,
)

@Serializable
data class ReconstructionPolicySummary(
    val minConfidence: Double,
    val minMetricConfidence: Double,
    val maxReprojectionPx: Double,
    val minRayAngleDeg: Double,
    val useEpipolarGate: Boolean,
    val maxEpipolarPx: Double,
    val pairMaxSeparationNs: Long,
)

/** Dataset-level metadata. Everything needed to interpret the numbers later. */
@Serializable
data class SessionMetadata(
    val schemaVersion: Int = DATASET_SCHEMA_VERSION,
    val sessionId: String,
    val name: String,
    val description: String,
    val appVersion: String,
    val createdAtEpochMs: Long,
    val startedAtEpochMs: Long,
    val stoppedAtEpochMs: Long,
    val primaryDeviceId: String,
    val secondaryDeviceId: String,
    val coordinateSystem: String = "stereo_world_primary_camera_optical_frame",
    val units: String = UNITS_MM,
    val angleUnits: String = UNITS_DEG,
    val calibration: CalibrationSummary?,
    val calibrationId: String?,
    val clockSync: ClockSyncSummary?,
    val filter: FilterSummary?,
    val reconstructionPolicy: ReconstructionPolicySummary?,
    val frameCount: Long = 0,
    val framesWithMeasurements: Long = 0,
    val totalLandmarkMeasurements: Long = 0,
    val droppedForTiming: Long = 0,
    val notes: List<String> = emptyList(),
)

/** Raw 2D landmark as observed by one camera (kept verbatim so processed data can be recomputed). */
@Serializable
data class ObservationRecord(
    val deviceId: String,
    val frameId: Long,
    val captureTimestampNs: Long,
    val timestampSource: String,
    /** Timestamp mapped onto the common (tablet) timeline. */
    val commonTimelineNs: Long,
    val imageWidth: Int,
    val imageHeight: Int,
    val rotationDegrees: Int,
    val handedness: String,
    val handednessScore: Double,
    val landmarks: List<Landmark2DRecord>,
)

@Serializable
data class Landmark2DRecord(
    val id: Int,
    val xNorm: Double,
    val yNorm: Double,
    val confidence: Double,
    val presence: Double? = null,
    val visibility: Double? = null,
)

/** One landmark of the reconstructed frame, including explicitly missing ones. */
@Serializable
data class Landmark3DRecord(
    val id: Int,
    val name: String,
    val state: String,
    val xMm: Double? = null,
    val yMm: Double? = null,
    val zMm: Double? = null,
    val confidence: Double = 0.0,
    val reprojectionPx1: Double? = null,
    val reprojectionPx2: Double? = null,
    val rayAngleDeg: Double? = null,
    val note: String = "",
) {
    val isValid: Boolean get() = xMm != null && yMm != null && zMm != null
}

@Serializable
data class FilteredPointRecord(
    val id: Int,
    val xMm: Double,
    val yMm: Double,
    val zMm: Double,
)

@Serializable
data class JointAngleRecord(
    val finger: String,
    val joint: String,
    val vertexId: Int,
    val angleDeg: Double?,
    val available: Boolean,
    val convention: String,
    val angularVelocityDegPerSec: Double? = null,
)

@Serializable
data class VelocityRecord(
    val id: Int,
    val vxMmPerSec: Double,
    val vyMmPerSec: Double,
    val vzMmPerSec: Double,
    val speedMmPerSec: Double,
)

@Serializable
data class HandFrameRecord(
    val originMm: List<Double>,
    val xAxis: List<Double>,
    val yAxis: List<Double>,
    val zAxis: List<Double>,
    val supportPoints: Int,
)

@Serializable
data class PerformanceRecord(
    val cameraToLandmarksMs: Double = Double.NaN,
    val networkTransmitMs: Double = Double.NaN,
    val reconstructionMs: Double = Double.NaN,
    val endToEndMs: Double = Double.NaN,
)

/** One reconstructed stereo frame, exactly as recorded. */
@Serializable
data class FrameRecord(
    val frameIndex: Long,
    /** Common-timeline timestamp of the primary observation (nanoseconds). */
    val timestampNs: Long,
    val secondaryTimestampNs: Long,
    val separationNs: Long,
    val syncUncertaintyNs: Long,
    val reliability: String,
    val primary: ObservationRecord? = null,
    val secondary: ObservationRecord? = null,
    val landmarks: List<Landmark3DRecord> = emptyList(),
    val filtered: List<FilteredPointRecord> = emptyList(),
    val joints: List<JointAngleRecord> = emptyList(),
    val velocities: List<VelocityRecord> = emptyList(),
    val wristSpeedMmPerSec: Double? = null,
    val meanFingertipSpeedMmPerSec: Double? = null,
    val wristOrientationDeg: List<Double>? = null,
    val handSpanMm: Double? = null,
    val palmWidthMm: Double? = null,
    val handFrame: HandFrameRecord? = null,
    val validLandmarkCount: Int = 0,
    val notes: List<String> = emptyList(),
    val performance: PerformanceRecord? = null,
    /**
     * "STEREO" or "MONOCULAR". A monocular frame's millimetre coordinates come from a hand-size prior,
     * not from triangulation, so a dataset can never be read as if every frame were a measurement.
     */
    val reconstructionMode: String = "STEREO",
    /** Palm-plane distance the monocular prior settled on, millimetres. Null for stereo frames. */
    val estimatedScaleMm: Double? = null,
)

/** A complete recorded session: metadata + frames. This is the canonical export payload. */
@Serializable
data class SessionDataset(
    val metadata: SessionMetadata,
    val frames: List<FrameRecord>,
) {
    fun summaryLine(): String =
        "session '${metadata.name}': ${frames.size} frames, " +
            "${frames.sumOf { it.validLandmarkCount }} valid landmark measurements"
}

/** Conversion helpers between runtime objects and the dataset representation. */
object DatasetMapper {

    fun observationRecord(observation: HandObservation, commonTimelineNs: Long): ObservationRecord =
        ObservationRecord(
            deviceId = observation.deviceId,
            frameId = observation.frameId,
            captureTimestampNs = observation.captureTimestampNs,
            timestampSource = observation.timestampSource.name,
            commonTimelineNs = commonTimelineNs,
            imageWidth = observation.imageWidth,
            imageHeight = observation.imageHeight,
            rotationDegrees = observation.rotationDegrees,
            handedness = observation.handedness.name,
            handednessScore = observation.handednessScore,
            landmarks = observation.landmarks.map {
                Landmark2DRecord(
                    id = it.index,
                    xNorm = it.xNorm,
                    yNorm = it.yNorm,
                    confidence = it.confidence,
                    presence = it.presence.takeIf { v -> v.isFinite() },
                    visibility = it.visibility.takeIf { v -> v.isFinite() },
                )
            },
        )

    fun frameRecord(
        frameIndex: Long,
        reconstruction: HandReconstruction,
        joints: List<JointAngle>,
        velocities: Map<Int, Vec3>,
        secordaryCommonNs: Long,
        filteredPoints: Map<Int, Vec3> = emptyMap(),
        wristSpeedMmPerSec: Double = Double.NaN,
        meanFingertipSpeed: Double = Double.NaN,
        wristOrientationDeg: Vec3? = null,
        handSpanMm: Double = Double.NaN,
        palmWidthMm: Double = Double.NaN,
        angularVelocities: Map<String, Double> = emptyMap(),
        performance: PerformanceRecord? = null,
        notes: List<String> = emptyList(),
    ): FrameRecord {
        val angularByJoint = angularVelocities
        return FrameRecord(
            frameIndex = frameIndex,
            timestampNs = reconstruction.primaryTimelineNs,
            secondaryTimestampNs = if (secordaryCommonNs != 0L) secordaryCommonNs else reconstruction.secondaryTimelineNs,
            separationNs = reconstruction.separationNs,
            syncUncertaintyNs = reconstruction.syncUncertaintyNs,
            reliability = reconstruction.reliability.name,
            reconstructionMode = reconstruction.mode.name,
            estimatedScaleMm = reconstruction.estimatedScaleMm.takeIf { v -> v.isFinite() },
            primary = reconstruction.primary?.let { observationRecord(it.observation, it.commonTimelineNs) },
            secondary = reconstruction.secondary?.let { observationRecord(it.observation, it.commonTimelineNs) },
            landmarks = reconstruction.landmarks.map { l ->
                Landmark3DRecord(
                    id = l.index,
                    name = dev.handtrace.core.model.HandLandmarks.name(l.index),
                    state = l.state.name,
                    xMm = l.point?.x,
                    yMm = l.point?.y,
                    zMm = l.point?.z,
                    confidence = l.confidence,
                    reprojectionPx1 = l.reprojectionPx1.takeIf { v -> v.isFinite() },
                    reprojectionPx2 = l.reprojectionPx2.takeIf { v -> v.isFinite() },
                    rayAngleDeg = l.rayAngleDeg.takeIf { v -> v.isFinite() },
                    note = l.note,
                )
            },
            filtered = filteredPoints.entries.sortedBy { it.key }.map {
                FilteredPointRecord(it.key, it.value.x, it.value.y, it.value.z)
            },
            joints = joints.map { j ->
                JointAngleRecord(
                    finger = j.finger.displayName,
                    joint = j.joint,
                    vertexId = j.vertexIndex,
                    angleDeg = j.valueDeg.takeIf { v -> v.isFinite() },
                    available = j.available,
                    convention = j.kind.name,
                    angularVelocityDegPerSec = angularByJoint["${j.finger.displayName}.${j.joint}"]?.takeIf { v -> v.isFinite() },
                )
            },
            velocities = velocities.map { (index, v) ->
                VelocityRecord(index, v.x, v.y, v.z, v.norm())
            }.sortedBy { it.id },
            wristSpeedMmPerSec = wristSpeedMmPerSec.takeIf { v -> v.isFinite() },
            meanFingertipSpeedMmPerSec = meanFingertipSpeed.takeIf { v -> v.isFinite() },
            wristOrientationDeg = wristOrientationDeg?.toList(),
            handSpanMm = handSpanMm.takeIf { v -> v.isFinite() },
            palmWidthMm = palmWidthMm.takeIf { v -> v.isFinite() },
            handFrame = reconstruction.handFrame?.let { f ->
                HandFrameRecord(
                    originMm = f.originMm.toList(),
                    xAxis = f.xAxis.toList(),
                    yAxis = f.yAxis.toList(),
                    zAxis = f.zAxis.toList(),
                    supportPoints = f.supportPoints,
                )
            },
            validLandmarkCount = reconstruction.validCount,
            notes = reconstruction.notes + notes,
            performance = performance,
        )
    }

    fun reliabilityOf(frame: FrameRecord): PairReliability =
        runCatching { PairReliability.valueOf(frame.reliability) }.getOrDefault(PairReliability.NOT_PAIRED)

    fun stateOf(record: Landmark3DRecord): LandmarkValidity =
        runCatching { LandmarkValidity.valueOf(record.state) }.getOrDefault(LandmarkValidity.TEMPORARILY_MISSING)

    fun fingerOf(name: String): Finger? = Finger.entries.firstOrNull { it.displayName == name }
}
