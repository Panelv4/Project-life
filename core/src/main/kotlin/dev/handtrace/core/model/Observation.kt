package dev.handtrace.core.model

import dev.handtrace.core.math.Vec2

/** Handedness as reported by the platform, after the front-camera mirror correction is applied. */
enum class Handedness {
    LEFT,
    RIGHT,
    UNKNOWN;

    companion object {
        fun parse(raw: String?): Handedness = when (raw?.trim()?.uppercase()) {
            "LEFT" -> LEFT
            "RIGHT" -> RIGHT
            else -> UNKNOWN
        }
    }
}

/**
 * Provenance of a capture timestamp. HandTrace refuses to pretend that an arrival time is a
 * capture time, so this is carried with every observation and exported with the dataset.
 */
enum class TimestampSource {
    /** Timestamp reported by the camera/sensor pipeline (CameraX ImageInfo hardware timestamp). */
    SENSOR_HARDWARE,

    /** Device monotonic time captured the moment the analyser received the frame (fallback). */
    FRAME_RECEIPT_MONOTONIC,

    /** No device-local capture information; only usable for diagnostics. */
    UNKNOWN,
}

/** One hand landmark observation in one camera. */
data class LandmarkObservation(
    /** MediaPipe landmark index 0..20. */
    val index: Int,
    /** Normalized image coordinate X in [0,1] (analysis image space). */
    val xNorm: Double,
    /** Normalized image coordinate Y in [0,1]. */
    val yNorm: Double,
    /** Detector confidence (min of visibility/presence as exposed by the platform). */
    val confidence: Double,
    /** Raw presence score where available, NaN when the platform does not expose one. */
    val presence: Double = Double.NaN,
    /** Raw visibility score where available, NaN when the platform does not expose one. */
    val visibility: Double = Double.NaN,
    /**
     * MediaPipe's own relative-depth estimate (monocular, unitless). Kept for diagnostics and
     * display only: it is *never* used as a metric coordinate.
     */
    val monocularDepth: Double = Double.NaN,
)

/**
 * A complete single-camera observation of one hand at one capture instant.
 *
 * All coordinates are normalized to the *analysis image* — the upright image handed to the
 * landmark detector. Pixel coordinates are derived with [imageWidth]/[imageHeight].
 */
data class HandObservation(
    val deviceId: String,
    val frameId: Long,
    /** Capture timestamp on the *capturing device's* monotonic clock, nanoseconds. */
    val captureTimestampNs: Long,
    val timestampSource: TimestampSource,
    val imageWidth: Int,
    val imageHeight: Int,
    /** Rotation applied by the camera pipeline to produce the analysis image. */
    val rotationDegrees: Int,
    val handedness: Handedness,
    val handednessScore: Double,
    val landmarks: List<LandmarkObservation>,
    /** Number of hands the detector reported; HandTrace pairs only single-hand frames. */
    val detectedHandCount: Int = 1,
    /** Monotonic receive time on the capturing device, for latency diagnostics. */
    val processingLatencyNs: Long = 0L,
) {
    init {
        require(imageWidth > 0 && imageHeight > 0) { "image size must be positive" }
    }

    val landmarkCount: Int get() = landmarks.size

    fun landmark(index: Int): LandmarkObservation? = landmarks.firstOrNull { it.index == index }

    /** Pixel coordinate of a landmark in analysis-image space, or null when absent. */
    fun pixel(index: Int): Vec2? {
        val l = landmark(index) ?: return null
        if (!l.xNorm.isFinite() || !l.yNorm.isFinite()) return null
        return Vec2(l.xNorm * imageWidth, l.yNorm * imageHeight)
    }

    fun isInsideImage(index: Int, marginPx: Double = 0.0): Boolean {
        val p = pixel(index) ?: return false
        return p.x >= -marginPx && p.y >= -marginPx &&
            p.x <= imageWidth + marginPx && p.y <= imageHeight + marginPx
    }

    /** True when every one of the 21 landmarks is present with a finite coordinate. */
    val isComplete: Boolean
        get() = landmarks.size == HandLandmarks.COUNT && landmarks.all { it.xNorm.isFinite() && it.yNorm.isFinite() }

    fun withCorrectedTimestamp(commonTimelineNs: Long): CorrectedObservation =
        CorrectedObservation(observation = this, commonTimelineNs = commonTimelineNs)

    companion object {
        fun empty(deviceId: String, frameId: Long, timestampNs: Long): HandObservation = HandObservation(
            deviceId = deviceId,
            frameId = frameId,
            captureTimestampNs = timestampNs,
            timestampSource = TimestampSource.UNKNOWN,
            imageWidth = 1,
            imageHeight = 1,
            rotationDegrees = 0,
            handedness = Handedness.UNKNOWN,
            handednessScore = 0.0,
            landmarks = emptyList(),
            detectedHandCount = 0,
        )
    }
}

/** An observation expressed on a common (tablet) timeline, with its timing uncertainty. */
data class CorrectedObservation(
    val observation: HandObservation,
    /** Capture time mapped onto the common timeline, nanoseconds. */
    val commonTimelineNs: Long,
    /** 1-sigma-ish bound on the clock mapping error for this observation, nanoseconds. */
    val timingUncertaintyNs: Long = 0L,
)
