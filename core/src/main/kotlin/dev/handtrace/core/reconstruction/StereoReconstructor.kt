package dev.handtrace.core.reconstruction

import dev.handtrace.core.calibration.StereoGeometry
import dev.handtrace.core.geometry.CameraModel
import dev.handtrace.core.geometry.Epipolar
import dev.handtrace.core.geometry.Triangulation
import dev.handtrace.core.geometry.TriangulationFailure
import dev.handtrace.core.geometry.TriangulationResult
import dev.handtrace.core.geometry.TriangulationThresholds
import dev.handtrace.core.matching.PairOutcome
import dev.handtrace.core.math.Vec2
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.CorrectedObservation
import dev.handtrace.core.model.HandFrame
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.HandReconstruction
import dev.handtrace.core.model.LandmarkObservation
import dev.handtrace.core.model.LandmarkValidity
import dev.handtrace.core.model.PairReliability
import dev.handtrace.core.model.StereoLandmark
import kotlin.math.max
import kotlin.math.min

/** Rules applied per landmark during reconstruction. */
data class ReconstructionPolicy(
    /** Minimum detector confidence in a camera for its observation to be used at all. */
    val minConfidence: Double = 0.4,
    /** Minimum confidence required for a landmark to become a metric measurement. */
    val minMetricConfidence: Double = 0.5,
    /** Confidence at which the combined stereo confidence drops to zero (linear falloff). */
    val residualConfidenceScalePx: Double = 6.0,
    val thresholds: TriangulationThresholds = TriangulationThresholds.DEFAULT,
    /** Optional epipolar consistency gate; rejects mis-matched correspondences. */
    val useEpipolarGate: Boolean = true,
    val maxEpipolarPx: Double = 10.0,
    /** Landmarks must be inside the image (with this margin) to be used. */
    val edgeMarginPx: Double = 1.0,
    /** Build the hand coordinate frame when the palm landmarks are available. */
    val buildHandFrame: Boolean = true,
) {
    companion object {
        val BALANCED = ReconstructionPolicy()
        /** Shinier filter-friendly preset used in demonstrations; still honest about validity. */
        val STRICT = ReconstructionPolicy(
            minConfidence = 0.6,
            minMetricConfidence = 0.65,
            thresholds = TriangulationThresholds(maxReprojectionPx = 6.0, minRayAngleDeg = 3.0),
            useEpipolarGate = true,
            maxEpipolarPx = 6.0,
        )
    }
}

/**
 * Turns one pair of 2D observations into metric 3D landmark positions.
 *
 * For each of the 21 landmarks the outcome is one of the [LandmarkValidity] states. A point is
 * only reported as a measurement when both cameras observed it, its confidence passed the
 * thresholds, and the calibrated geometry validated the triangulation. When either camera is
 * missing the landmark, nothing is fabricated.
 */
class StereoReconstructor(
    private val geometry: StereoGeometry,
    private val policy: ReconstructionPolicy = ReconstructionPolicy.BALANCED,
) {
    val stereoGeometry: StereoGeometry get() = geometry

    /** Diagnostics counter: triangulations that failed for geometric reasons. */
    var invalidGeometryTotal: Long = 0L
        private set
    var triangulatedTotal: Long = 0L
        private set

    fun resetCounters() {
        invalidGeometryTotal = 0
        triangulatedTotal = 0
    }

    fun reconstruct(pair: PairOutcome.Paired): HandReconstruction {
        val primary = pair.primary
        val secondary = pair.secondary
        val notes = ArrayList<String>(pair.reasons)

        if (pair.reliability == PairReliability.UNRELIABLE) {
            // Temporal alignment is not trustworthy: report every landmark as mismatched rather
            // than producing points that look like measurements.
            val landmarks = (0 until HandLandmarks.COUNT).map { index ->
                StereoLandmark(
                    index = index,
                    state = LandmarkValidity.TEMPORALLY_MISMATCHED,
                    point = null,
                    confidence = 0.0,
                    confidencePrimary = primary.observation.landmark(index)?.confidence ?: Double.NaN,
                    confidenceSecondary = secondary.observation.landmark(index)?.confidence ?: Double.NaN,
                    note = "pair rejected: ${pair.reasons.joinToString("; ")}",
                )
            }
            return HandReconstruction(
                primaryTimelineNs = primary.commonTimelineNs,
                secondaryTimelineNs = secondary.commonTimelineNs,
                separationNs = pair.separationNs,
                syncUncertaintyNs = pair.combinedUncertaintyNs,
                reliability = pair.reliability,
                primary = primary,
                secondary = secondary,
                landmarks = landmarks,
                handFrame = null,
                notes = notes,
            )
        }

        val anyPrimary = primary.observation.landmarks.isNotEmpty()
        val anySecondary = secondary.observation.landmarks.isNotEmpty()
        if (!anyPrimary || !anySecondary) {
            // A camera that detected nothing at all lost tracking. Saying "occluded" per landmark
            // would be a fabricated explanation; the honest statement is that nothing was observed.
            val blind = if (!anyPrimary) "primary" else "secondary"
            notes.add("no detections at all from the $blind camera in this frame")
            val landmarks = (0 until HandLandmarks.COUNT).map { index ->
                StereoLandmark(
                    index = index,
                    state = LandmarkValidity.TEMPORARILY_MISSING,
                    point = null,
                    confidence = 0.0,
                    confidencePrimary = primary.observation.landmark(index)?.confidence ?: Double.NaN,
                    confidenceSecondary = secondary.observation.landmark(index)?.confidence ?: Double.NaN,
                    note = "no observation from the $blind camera",
                )
            }
            return HandReconstruction(
                primaryTimelineNs = primary.commonTimelineNs,
                secondaryTimelineNs = secondary.commonTimelineNs,
                separationNs = pair.separationNs,
                syncUncertaintyNs = pair.combinedUncertaintyNs,
                reliability = pair.reliability,
                primary = primary,
                secondary = secondary,
                landmarks = landmarks,
                handFrame = null,
                notes = notes,
            )
        }

        val landmarks = (0 until HandLandmarks.COUNT).map { index ->
            reconstructLandmark(index, primary, secondary, pair.reliability)
        }

        val frame = if (policy.buildHandFrame) buildHandFrame(landmarks) else null

        return HandReconstruction(
            primaryTimelineNs = primary.commonTimelineNs,
            secondaryTimelineNs = secondary.commonTimelineNs,
            separationNs = pair.separationNs,
            syncUncertaintyNs = pair.combinedUncertaintyNs,
            reliability = pair.reliability,
            primary = primary,
            secondary = secondary,
            landmarks = landmarks,
            handFrame = frame,
            notes = notes,
        )
    }

    private fun reconstructLandmark(
        index: Int,
        primary: CorrectedObservation,
        secondary: CorrectedObservation,
        reliability: PairReliability,
    ): StereoLandmark {
        val obsA = primary.observation
        val obsB = secondary.observation
        val la = obsA.landmark(index)
        val lb = obsB.landmark(index)
        val confA = la?.confidence ?: Double.NaN
        val confB = lb?.confidence ?: Double.NaN

        // "Detected" is a statement about the detector; "usable" additionally applies the
        // confidence and image-border gates. Keeping them apart is what makes it possible to say
        // "both cameras saw it, one weakly" (LOW_CONFIDENCE) instead of mislabelling it as an
        // occlusion.
        val detectedA = la != null && la.xNorm.isFinite() && la.yNorm.isFinite()
        val detectedB = lb != null && lb.xNorm.isFinite() && lb.yNorm.isFinite()
        val usableA = detectedA && la!!.confidence >= policy.minConfidence && obsA.isInsideImage(index, policy.edgeMarginPx)
        val usableB = detectedB && lb!!.confidence >= policy.minConfidence && obsB.isInsideImage(index, policy.edgeMarginPx)

        if (!detectedA && !detectedB) {
            return StereoLandmark(
                index = index,
                state = LandmarkValidity.TEMPORARILY_MISSING,
                point = null,
                confidence = 0.0,
                confidencePrimary = confA,
                confidenceSecondary = confB,
                note = "not detected in either camera",
            )
        }

        if (detectedA != detectedB) {
            // Genuinely present in one camera only: keep the 2D observation, never a 3D value.
            val which = if (detectedA) "primary" else "secondary"
            val visibleConfidence = if (detectedA) confA else confB
            val state = if (visibleConfidence >= policy.minMetricConfidence) {
                LandmarkValidity.OCCLUDED
            } else {
                LandmarkValidity.LOW_CONFIDENCE
            }
            return StereoLandmark(
                index = index,
                state = state,
                point = null,
                confidence = 0.0,
                confidencePrimary = confA,
                confidenceSecondary = confB,
                note = "only observed by the $which camera",
            )
        }

        if (!usableA || !usableB) {
            val reasons = ArrayList<String>(2)
            if (!usableA) reasons.add("primary")
            if (!usableB) reasons.add("secondary")
            return StereoLandmark(
                index = index,
                state = LandmarkValidity.LOW_CONFIDENCE,
                point = null,
                confidence = 0.0,
                confidencePrimary = confA,
                confidenceSecondary = confB,
                note = "detected in both cameras but not usable in ${reasons.joinToString(" and ")} (confidence/border gate)",
            )
        }

        val minConf = min(confA, confB)
        if (minConf < policy.minMetricConfidence) {
            return StereoLandmark(
                index = index,
                state = LandmarkValidity.LOW_CONFIDENCE,
                point = null,
                confidence = 0.0,
                confidencePrimary = confA,
                confidenceSecondary = confB,
                note = "detector confidence %.2f below the %.2f metric threshold".format(minConf, policy.minMetricConfidence),
            )
        }

        val pixelA = obsA.pixel(index)!!
        val pixelB = obsB.pixel(index)!!
        val idealA = geometry.idealPrimary(pixelA)
        val idealB = geometry.idealSecondary(pixelB)

        if (policy.useEpipolarGate) {
            val f = geometry.fundamental
            val sampson = if (f != null) Epipolar.sampsonDistancePx(f, idealA, idealB) else Double.NaN
            if (sampson.isFinite() && sampson > policy.maxEpipolarPx) {
                return StereoLandmark(
                    index = index,
                    state = LandmarkValidity.INVALID_GEOMETRY,
                    point = null,
                    confidence = 0.0,
                    confidencePrimary = confA,
                    confidenceSecondary = confB,
                    note = "epipolar inconsistency (%.1f px > %.1f px)".format(sampson, policy.maxEpipolarPx),
                )
            }
        }

        val result = Triangulation.triangulate(
            projection1 = geometry.projectionPrimary,
            pose1 = geometry.primaryPose,
            projection2 = geometry.projectionSecondary,
            pose2 = geometry.secondaryPose,
            uv1 = idealA,
            uv2 = idealB,
            thresholds = policy.thresholds,
        )

        if (!result.isValid || result.point == null) {
            invalidGeometryTotal++
            return failedLandmark(index, result, confA, confB)
        }

        triangulatedTotal++
        val residual = result.reprojectionRmsPx
        val residualFactor = max(0.0, 1.0 - residual / policy.residualConfidenceScalePx)
        val confidence = (minConf * residualFactor).coerceIn(0.0, 1.0)

        return StereoLandmark(
            index = index,
            state = LandmarkValidity.VALID,
            point = result.point,
            confidence = confidence,
            reprojectionPx1 = result.reprojectionPx1,
            reprojectionPx2 = result.reprojectionPx2,
            rayAngleDeg = result.rayAngleDeg,
            confidencePrimary = confA,
            confidenceSecondary = confB,
            note = "",
        )
    }

    private fun failedLandmark(
        index: Int,
        result: TriangulationResult,
        confA: Double,
        confB: Double,
    ): StereoLandmark {
        val (state, note) = when (result.failure) {
            TriangulationFailure.REPROJECTION_TOO_LARGE ->
                LandmarkValidity.INVALID_GEOMETRY to "reprojection residual %.1f px exceeds %.1f px".format(result.reprojectionRmsPx, policy.thresholds.maxReprojectionPx)
            TriangulationFailure.DEGENERATE_RAYS ->
                LandmarkValidity.INVALID_GEOMETRY to "rays intersect at only %.1f deg".format(result.rayAngleDeg)
            TriangulationFailure.BEHIND_CAMERA ->
                LandmarkValidity.INVALID_GEOMETRY to "point falls behind a camera (cheirality failure)"
            TriangulationFailure.ILL_CONDITIONED ->
                LandmarkValidity.INVALID_GEOMETRY to "ill-conditioned triangulation (condition ratio %.1e)".format(result.conditionRatio)
            TriangulationFailure.OUT_OF_RANGE ->
                LandmarkValidity.INVALID_GEOMETRY to "point outside the plausible working volume (%.0f mm)".format(result.rangeFromBaselineMm)
            TriangulationFailure.NOT_FINITE ->
                LandmarkValidity.INVALID_GEOMETRY to "non-finite triangulation result"
            TriangulationFailure.NONE ->
                LandmarkValidity.TEMPORARILY_MISSING to "no correspondence"
        }
        return StereoLandmark(
            index = index,
            state = state,
            point = null,
            confidence = 0.0,
            reprojectionPx1 = result.reprojectionPx1,
            reprojectionPx2 = result.reprojectionPx2,
            rayAngleDeg = result.rayAngleDeg,
            confidencePrimary = confA,
            confidenceSecondary = confB,
            note = note,
        )
    }

    /**
     * Hand coordinate frame: origin at the wrist, x toward the little finger, y toward the
     * fingertips (orthogonalised), z = palm normal such that (x, y, z) is right-handed.
     * Requires the wrist, index MCP and pinky MCP to be valid measurements.
     */
    private fun buildHandFrame(landmarks: List<StereoLandmark>): HandFrame? {
        val points = landmarks.filter { it.isMetric }.associate { it.index to it.point!! }
        val wrist = points[HandLandmarks.WRIST] ?: return null
        val indexMcp = points[HandLandmarks.INDEX_MCP] ?: return null
        val pinkyMcp = points[HandLandmarks.PINKY_MCP] ?: return null
        val middleMcp = points[HandLandmarks.MIDDLE_MCP]

        val xRaw = pinkyMcp - indexMcp
        if (xRaw.norm() < 1e-6) return null
        val xAxis = xRaw.normalized()

        val forwardSource = middleMcp ?: ((indexMcp + pinkyMcp) * 0.5)
        val yRaw = forwardSource - wrist
        val zRaw = xAxis.cross(yRaw)
        if (zRaw.norm() < 1e-9) return null
        val zAxis = zRaw.normalized()
        val yAxis = zAxis.cross(xAxis).normalized()

        val rotation = dev.handtrace.core.math.Mat3.columns(xAxis, yAxis, zAxis)
        val support = 3 + (if (middleMcp != null) 1 else 0)
        return HandFrame(
            originMm = wrist,
            xAxis = xAxis,
            yAxis = yAxis,
            zAxis = zAxis,
            rotation = rotation,
            supportPoints = support,
        )
    }

    /** Utility: 2D-only projection of a 3D point into each camera, used by 2D overlays. */
    fun projectIntoCameras(point: Vec3): Pair<Vec2?, Vec2?> =
        geometry.projectionPrimary.project(point) to geometry.projectionSecondary.project(point)

    fun cameraModels(): Pair<CameraModel, CameraModel> = geometry.primary to geometry.secondary

    /** Mean of the accepted measurements' reprojection residuals, for the diagnostics panel. */
    fun qualitySnapshot(reconstruction: HandReconstruction): String {
        val valid = reconstruction.landmarks.count { it.isMetric }
        return "valid=$valid/21 reproj=%.2fpx".format(reconstruction.meanReprojectionPx)
    }
}
