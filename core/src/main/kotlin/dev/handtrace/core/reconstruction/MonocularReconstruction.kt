package dev.handtrace.core.reconstruction

import dev.handtrace.core.geometry.CameraModel
import dev.handtrace.core.math.Vec2
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.CorrectedObservation
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.HandReconstruction
import dev.handtrace.core.model.LandmarkValidity
import dev.handtrace.core.model.PairReliability
import dev.handtrace.core.model.ReconstructionMode
import dev.handtrace.core.model.StereoLandmark
import kotlin.math.abs
import kotlin.math.hypot

/**
 * What a monocular reconstruction is allowed to assume.
 *
 * The only dimensional information a single camera lacks is depth. It is recovered from a hand-size
 * prior: a known palm width seen at a known focal length fixes the *scale* of the whole hand, and every
 * landmark is then placed on its own ray at that scale. That is an estimate, not a measurement.
 */
data class MonocularPolicy(
    /** Index MCP (5) to pinky MCP (17), millimetres. Adult mean ≈ 85 mm, spread ≈ ±7 mm. */
    val palmWidthMm: Double = 85.0,

    /** Wrist (0) to middle MCP (9), millimetres. Adult mean ≈ 95 mm. */
    val palmLengthMm: Double = 95.0,

    /** Landmarks below this detector confidence are not used, in the span or in the output. */
    val minConfidence: Double = 0.4,

    /** A palm axis shorter than this in pixels is too short to divide by. */
    val minSpanPx: Double = 12.0,

    /** Scale estimates outside this range are treated as a tracking failure, not as a reading. */
    val minDepthMm: Double = 150.0,
    val maxDepthMm: Double = 2200.0,

    /** Exponential weight of a new scale estimate while tracking continuously (0..1). */
    val scaleSmoothing: Double = 0.35,

    /** A jump larger than this fraction of the tracked scale re-acquires instead of smoothing. */
    val reacquireJumpRatio: Double = 0.35,

    /** A gap longer than this between frames re-acquires the scale. */
    val reacquireGapMs: Long = 400L,

    /** Disagreement between the two palm axes above this fraction is reported as a warning note. */
    val disagreementWarnRatio: Double = 0.20,

    val buildHandFrame: Boolean = true,
)

/**
 * Single-camera reconstruction: scale from the palm, back-projection onto each landmark's ray.
 *
 * Deliberately *not* a stereo reconstructor with a fake second view. The output carries
 * [ReconstructionMode.MONOCULAR] and no per-landmark reprojection residual, because a residual against
 * the camera that produced the input would be 0 by construction and would prove nothing.
 *
 * Coordinate frame: the primary camera's optical frame, millimetres — the same frame the stereo
 * reconstructor uses, so the filter, kinematics, environment and recorder need no special case.
 */
class MonocularReconstructor(private val policy: MonocularPolicy = MonocularPolicy()) {

    private var smoothedScaleMm: Double = Double.NaN
    private var lastTimestampMs: Long = Long.MIN_VALUE
    private var lastReacquired: Boolean = false
    private var lastDisagreement: Double = Double.NaN

    /** Scale currently applied, millimetres from camera to the palm plane. NaN before the first frame. */
    val scaleMm: Double get() = smoothedScaleMm

    /** True when the last frame adopted a new scale instead of smoothing towards it. */
    val lastFrameReacquired: Boolean get() = lastReacquired

    fun reset() {
        smoothedScaleMm = Double.NaN
        lastTimestampMs = Long.MIN_VALUE
        lastReacquired = false
        lastDisagreement = Double.NaN
    }

    /**
     * Reconstructs one hand from one observation.
     *
     * [nowMs] is *this device's* monotonic time and only drives the smoothing/re-acquisition rules; the
     * reconstruction is timestamped with the observation's own capture time, because in single-device
     * mode there is exactly one clock and inventing a second one would be dishonest.
     */
    fun reconstruct(
        observation: HandObservation,
        camera: CameraModel,
        nowMs: Long,
    ): HandReconstruction {
        val intrinsics = camera.intrinsics
        val notes = ArrayList<String>()

        val pixels = trustedPixels(observation, camera)
        val widthScale = spanScale(pixels, intrinsics, HandLandmarks.INDEX_MCP, HandLandmarks.PINKY_MCP, policy.palmWidthMm)
        val lengthScale = spanScale(pixels, intrinsics, HandLandmarks.WRIST, HandLandmarks.MIDDLE_MCP, policy.palmLengthMm)

        // Foreshortening can only ever *shorten* an apparent span, and a shorter span implies a larger
        // scale, so rotation always inflates an estimate and the smallest of the two is the least biased.
        val available = listOfNotNull(widthScale, lengthScale)
        lastDisagreement = if (widthScale != null && lengthScale != null) {
            abs(widthScale - lengthScale) / maxOf(widthScale, lengthScale)
        } else {
            Double.NaN
        }

        if (available.isEmpty()) {
            smoothedScaleMm = Double.NaN
            lastReacquired = false
            notes += "monocular: no usable palm span in this frame, no reconstruction"
            return emptyReconstruction(observation, notes)
        }

        val rawScale = available.min()
        if (rawScale < policy.minDepthMm || rawScale > policy.maxDepthMm) {
            smoothedScaleMm = Double.NaN
            lastReacquired = false
            notes += "monocular: palm span implies %.0f mm, outside the accepted %.0f–%.0f mm range"
                .format(rawScale, policy.minDepthMm, policy.maxDepthMm)
            return emptyReconstruction(observation, notes)
        }

        val previous = smoothedScaleMm
        val gapMs = nowMs - lastTimestampMs
        val jumpRatio = if (previous.isFinite() && previous > 0.0) abs(rawScale / previous - 1.0) else Double.POSITIVE_INFINITY
        val reacquire = !previous.isFinite() || previous <= 0.0 ||
            gapMs > policy.reacquireGapMs ||
            jumpRatio > policy.reacquireJumpRatio
        val scale = if (reacquire) rawScale else previous + policy.scaleSmoothing * (rawScale - previous)

        smoothedScaleMm = scale
        lastTimestampMs = nowMs
        lastReacquired = reacquire

        notes += "monocular: depth from the palm span prior (%.0f mm assumed palm width), not triangulated"
            .format(policy.palmWidthMm)
        if (reacquire && previous.isFinite()) {
            notes += "monocular: scale re-acquired at %.0f mm (was %.0f mm)".format(scale, previous)
        }
        if (lastDisagreement.isFinite() && lastDisagreement > policy.disagreementWarnRatio) {
            notes += "monocular: palm axes disagree by %.0f %% — the palm is probably rotated; depth may be inflated"
                .format(lastDisagreement * 100.0)
        }

        val landmarks = buildLandmarks(observation, camera, scale)
        val frame = if (policy.buildHandFrame) buildHandFrameFromPoints(landmarks) else null
        val valid = landmarks.count { it.isMetric }
        if (valid < 3) {
            notes += "monocular: only $valid landmarks survived, too few for a hand frame"
        }

        return HandReconstruction(
            primaryTimelineNs = observation.captureTimestampNs,
            secondaryTimelineNs = 0L,
            separationNs = 0L,
            syncUncertaintyNs = 0L,
            reliability = PairReliability.NOT_PAIRED,
            primary = CorrectedObservation(
                observation = observation,
                commonTimelineNs = observation.captureTimestampNs,
                timingUncertaintyNs = 0L,
            ),
            secondary = null,
            landmarks = landmarks,
            handFrame = frame,
            notes = notes,
            mode = ReconstructionMode.MONOCULAR,
            estimatedScaleMm = scale,
        )
    }

    private fun trustedPixels(observation: HandObservation, camera: CameraModel): Map<Int, Vec2> {
        val result = HashMap<Int, Vec2>(HandLandmarks.COUNT)
        for (landmark in observation.landmarks) {
            if (!landmark.xNorm.isFinite() || !landmark.yNorm.isFinite()) continue
            if (landmark.confidence < policy.minConfidence) continue
            val pixel = Vec2(landmark.xNorm * observation.imageWidth, landmark.yNorm * observation.imageHeight)
            result[landmark.index] = camera.undistortPixel(pixel)
        }
        return result
    }

    /** Millimetres per unit of normalised ray length, i.e. the palm plane distance for one palm axis. */
    private fun spanScale(
        pixels: Map<Int, Vec2>,
        intrinsics: dev.handtrace.core.geometry.CameraIntrinsics,
        a: Int,
        b: Int,
        physicalMm: Double,
    ): Double? {
        val pa = pixels[a] ?: return null
        val pb = pixels[b] ?: return null
        val na = intrinsics.normalizedFromPixel(pa)
        val nb = intrinsics.normalizedFromPixel(pb)
        val spanNorm = hypot(na.x - nb.x, na.y - nb.y)
        if (!spanNorm.isFinite() || spanNorm <= 0.0) return null
        if (spanNorm * intrinsics.fx < policy.minSpanPx) return null
        return physicalMm / spanNorm
    }

    private fun buildLandmarks(
        observation: HandObservation,
        camera: CameraModel,
        scale: Double,
    ): List<StereoLandmark> {
        val intrinsics = camera.intrinsics
        val present = observation.landmarks.associateBy { it.index }
        return (0 until HandLandmarks.COUNT).map { index ->
            val landmark = present[index]
            when {
                landmark == null || !landmark.xNorm.isFinite() || !landmark.yNorm.isFinite() ->
                    StereoLandmark.missing(index, LandmarkValidity.TEMPORARILY_MISSING, "not detected")

                landmark.confidence < policy.minConfidence ->
                    StereoLandmark.missing(index, LandmarkValidity.LOW_CONFIDENCE, "confidence below threshold")

                else -> {
                    val pixel = Vec2(landmark.xNorm * observation.imageWidth, landmark.yNorm * observation.imageHeight)
                    val n = intrinsics.normalizedFromPixel(camera.undistortPixel(pixel))
                    StereoLandmark(
                        index = index,
                        state = LandmarkValidity.VALID,
                        point = Vec3(n.x * scale, n.y * scale, scale),
                        confidence = landmark.confidence,
                        confidencePrimary = landmark.confidence,
                        note = "monocular",
                    )
                }
            }
        }
    }

    private fun emptyReconstruction(observation: HandObservation, notes: List<String>): HandReconstruction =
        HandReconstruction(
            primaryTimelineNs = observation.captureTimestampNs,
            secondaryTimelineNs = 0L,
            separationNs = 0L,
            syncUncertaintyNs = 0L,
            reliability = PairReliability.NOT_PAIRED,
            primary = CorrectedObservation(
                observation = observation,
                commonTimelineNs = observation.captureTimestampNs,
                timingUncertaintyNs = 0L,
            ),
            secondary = null,
            landmarks = emptyList(),
            handFrame = null,
            notes = notes,
            mode = ReconstructionMode.MONOCULAR,
            estimatedScaleMm = Double.NaN,
        )
}
