package dev.handtrace.core.model

import dev.handtrace.core.math.Mat3
import dev.handtrace.core.math.Vec3

/**
 * Per-landmark validity. Only [VALID] is a metric 3D measurement. Every other state means
 * "no metric value exists" — HandTrace never interpolates or reuses stale coordinates to
 * fill these in.
 */
enum class LandmarkValidity(val label: String) {
    /** Both cameras saw the landmark, geometry accepted, metric 3D point available. */
    VALID("valid"),

    /** Detected but below the configured confidence threshold in at least one camera. */
    LOW_CONFIDENCE("low_confidence"),

    /** Visible in only one camera (partial occlusion / self-occlusion). 2D only, no metric 3D. */
    OCCLUDED("occluded"),

    /** Not present in either camera for this frame (tracking loss). */
    TEMPORARILY_MISSING("temporarily_missing"),

    /** Both cameras saw it but the calibrated geometry rejected the point (cheirality, rays, residual). */
    INVALID_GEOMETRY("invalid_geometry"),

    /** The two camera frames were too far apart in time, or sync was not established. */
    TEMPORALLY_MISMATCHED("temporally_mismatched"),
    ;

    val isMetric: Boolean get() = this == VALID
}

/** Quality label for a paired stereo frame (based on *measured* separation and sync bound). */
enum class PairReliability(val label: String) {
    GOOD("good"),
    WARNING("warning"),
    UNRELIABLE("unreliable"),
    NOT_PAIRED("not_paired"),
}

/**
 * How a [HandReconstruction] was produced.
 *
 * [STEREO] points are triangulated measurements. [MONOCULAR] points are *estimates*: one camera cannot
 * observe depth, so the whole hand is scaled by a hand-size prior (see
 * `reconstruction/MonocularReconstruction.kt`). Nothing downstream may present a MONOCULAR point as a
 * measurement, which is why the mode travels with the reconstruction, the recorded frame and the UI.
 */
enum class ReconstructionMode(val label: String) {
    STEREO("stereo"),
    MONOCULAR("monocular"),
    ;

    val isMetric: Boolean get() = this == STEREO
}

/** One landmark of a reconstructed hand. */
data class StereoLandmark(
    val index: Int,
    val state: LandmarkValidity,
    /** Metric 3D point in the stereo world frame (camera-1 optical frame, millimetres) when VALID. */
    val point: Vec3?,
    /** Combined 0..1 confidence of the stereo measurement (0 when not a measurement). */
    val confidence: Double,
    /** Per-camera reprojection residual in pixels (NaN when not triangulated). */
    val reprojectionPx1: Double = Double.NaN,
    val reprojectionPx2: Double = Double.NaN,
    val rayAngleDeg: Double = Double.NaN,
    /** Detector confidence in each camera (NaN when the camera did not see it). */
    val confidencePrimary: Double = Double.NaN,
    val confidenceSecondary: Double = Double.NaN,
    val note: String = "",
) {
    val isMetric: Boolean get() = state.isMetric && point != null

    companion object {
        fun missing(index: Int, state: LandmarkValidity, note: String = ""): StereoLandmark =
            StereoLandmark(index = index, state = state, point = null, confidence = 0.0, note = note)
    }
}

/**
 * Hand coordinate system derived from reconstructed points (see docs/COORDINATE_SYSTEMS.md).
 *
 * origin = wrist, x = towards the little finger, y = towards the fingertips,
 * z = palm normal (right-handed: x cross y = z).
 */
data class HandFrame(
    val originMm: Vec3,
    val xAxis: Vec3,
    val yAxis: Vec3,
    val zAxis: Vec3,
    val rotation: Mat3,
    /** Number of landmarks used to build the frame (3 is the minimum). */
    val supportPoints: Int,
) {
    /** Expresses a stereo-world point in hand coordinates. */
    fun toHandCoordinates(worldPoint: Vec3): Vec3 {
        val d = worldPoint - originMm
        return Vec3(d.dot(xAxis), d.dot(yAxis), d.dot(zAxis))
    }
}

/** Result of a single stereo reconstruction. */
data class HandReconstruction(
    /** Common-timeline (tablet monotonic) timestamp of the primary observation. */
    val primaryTimelineNs: Long,
    /** Common-timeline timestamp of the secondary observation (corrected). */
    val secondaryTimelineNs: Long,
    val separationNs: Long,
    val syncUncertaintyNs: Long,
    val reliability: PairReliability,
    val primary: CorrectedObservation?,
    val secondary: CorrectedObservation?,
    val landmarks: List<StereoLandmark>,
    val handFrame: HandFrame?,
    val notes: List<String> = emptyList(),
    /** Stereo by default so existing call sites keep their meaning. */
    val mode: ReconstructionMode = ReconstructionMode.STEREO,
    /**
     * Palm-plane distance estimated from the hand-size prior, millimetres. NaN for stereo
     * reconstructions, whose depth needs no prior.
     */
    val estimatedScaleMm: Double = Double.NaN,
) {
    val validCount: Int get() = landmarks.count { it.isMetric }
    val invalidGeometryCount: Int get() = landmarks.count { it.state == LandmarkValidity.INVALID_GEOMETRY }
    val occludedCount: Int get() = landmarks.count { it.state == LandmarkValidity.OCCLUDED }
    val lowConfidenceCount: Int get() = landmarks.count { it.state == LandmarkValidity.LOW_CONFIDENCE }
    val missingCount: Int get() = landmarks.count { it.state == LandmarkValidity.TEMPORARILY_MISSING }
    val temporalMismatchCount: Int get() = landmarks.count { it.state == LandmarkValidity.TEMPORALLY_MISMATCHED }

    /** Map of only the metric points, keyed by landmark index. */
    val validPoints: Map<Int, Vec3>
        get() = landmarks.filter { it.isMetric }.associate { it.index to it.point!! }

    fun point(index: Int): Vec3? = landmarks.firstOrNull { it.index == index }?.takeIf { it.isMetric }?.point

    fun state(index: Int): LandmarkValidity =
        landmarks.firstOrNull { it.index == index }?.state ?: LandmarkValidity.TEMPORARILY_MISSING

    /** Mean reprojection residual over the accepted measurements, in pixels. */
    val meanReprojectionPx: Double
        get() {
            val valid = landmarks.filter { it.isMetric }
            if (valid.isEmpty()) return Double.NaN
            return valid.sumOf { (it.reprojectionPx1 + it.reprojectionPx2) / 2.0 } / valid.size
        }

    val meanConfidence: Double
        get() {
            val valid = landmarks.filter { it.isMetric }
            if (valid.isEmpty()) return 0.0
            return valid.sumOf { it.confidence } / valid.size
        }

    val hasAnyMeasurement: Boolean get() = validCount > 0

    companion object {
        fun empty(notes: List<String> = emptyList()): HandReconstruction = HandReconstruction(
            primaryTimelineNs = 0L,
            secondaryTimelineNs = 0L,
            separationNs = 0L,
            syncUncertaintyNs = 0L,
            reliability = PairReliability.NOT_PAIRED,
            primary = null,
            secondary = null,
            landmarks = emptyList(),
            handFrame = null,
            notes = notes,
        )
    }
}

/**
 * Which convention a joint angle uses. Both are computed from the same three landmarks; they
 * differ only in the reported zero point. Neither is a true anatomical joint angle: MediaPipe
 * landmarks are surface markers, not joint centres, and bone length / soft tissue effects are
 * not modelled (see docs/JOINT_ANGLES.md).
 */
enum class JointAngleKind {
    /** Angle between the two vectors emanating from the joint vertex: 180 deg = straight. */
    INTER_BONE_VECTOR,

    /** Flexion = 180 deg - [INTER_BONE_VECTOR]: 0 deg = straight, grows as the finger bends. */
    FLEXION,
}

/** A single joint angle measurement. [valueDeg] is NaN when the estimate is unavailable. */
data class JointAngle(
    val finger: Finger,
    val joint: String,
    val vertexIndex: Int,
    val valueDeg: Double,
    val kind: JointAngleKind = JointAngleKind.FLEXION,
    val validity: LandmarkValidity = LandmarkValidity.VALID,
) {
    val available: Boolean get() = valueDeg.isFinite() && validity == LandmarkValidity.VALID
}
