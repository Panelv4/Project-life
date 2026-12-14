package dev.handtrace.core.interaction

import dev.handtrace.core.math.Quaternion
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.Finger
import dev.handtrace.core.model.HandLandmarks
import kotlin.math.min

/**
 * Stable identity of one fingertip.
 *
 * Identity is *anatomical*: `(hand slot, finger)`. It is created once and never reassigned, so a
 * fingertip that is temporarily occluded keeps its identity when it comes back, and one finger can never
 * inherit another finger's interaction state. Multi-hand use (a second tracked hand) only advances the
 * slot; nothing else in the engine changes.
 */
data class FingertipId(val hand: Int, val finger: Finger) : Comparable<FingertipId> {
    override fun compareTo(other: FingertipId): Int {
        val byHand = hand.compareTo(other.hand)
        return if (byHand != 0) byHand else finger.ordinal.compareTo(other.finger.ordinal)
    }

    val label: String
        get() = if (hand == 0) finger.displayName.lowercase() else "hand${hand + 1}.${finger.displayName.lowercase()}"

    companion object {
        /** Landmark index of the fingertip for this finger. */
        fun tipLandmark(finger: Finger): Int = when (finger) {
            Finger.THUMB -> HandLandmarks.THUMB_TIP
            Finger.INDEX -> HandLandmarks.INDEX_TIP
            Finger.MIDDLE -> HandLandmarks.MIDDLE_TIP
            Finger.RING -> HandLandmarks.RING_TIP
            Finger.PINKY -> HandLandmarks.PINKY_TIP
        }

        val DEFAULT_HAND_FINGERS: List<FingertipId> =
            Finger.entries.map { FingertipId(0, it) }
    }
}

/** One fingertip as the interaction engine sees it, in **environment millimetres**. */
data class FingertipSample(
    val id: FingertipId,
    /** Smoothed position used for all interaction decisions. */
    val position: Vec3,
    /** Last unfiltered measurement (diagnostics only). */
    val rawPosition: Vec3,
    val velocityMmPerSec: Double,
    val visible: Boolean,
    val lastSeenMs: Long,
) {
    val speedFinite: Boolean get() = velocityMmPerSec.isFinite()
}

/**
 * Tracks the five fingertips of a hand (or several hands), smooths them and handles loss/recovery.
 *
 * Design rules, all of which exist to prevent false interactions:
 *
 *  * **No invented coordinates.** When a landmark is missing the fingertip is reported as not visible
 *    after a short grace window; its position is never extrapolated.
 *  * **Identity is preserved.** The same [FingertipId] resumes when the landmark returns, and the
 *    smoothing history is reset instead of interpolating across the gap (a re-appearing fingertip can
 *    legitimately be 10 cm away).
 *  * **Jitter is damped, not amplified.** A small motion inside [Config.jitterRadiusMm] moves the
 *    smoothed point by only [Config.jitterDamping] of the measurement, so a hovering fingertip does not
 *    flicker in and out of contact.
 */
class FingertipRegistry(private val config: Config = Config()) {

    data class Config(
        /** Absence longer than this reports the fingertip as not visible. */
        val lostAfterMs: Long = 110L,
        /** Movement smaller than this is treated as tracking noise. */
        val jitterRadiusMm: Double = 2.0,
        /** Applied to sub-jitter movements (0 = ignore, 1 = follow exactly). */
        val jitterDamping: Double = 0.15,
        /** Base smoothing factor for real motion (higher = more responsive, less smooth). */
        val baseAlpha: Double = 0.55,
        /** Extra smoothing proportional to speed, so fast motion is not lagged. */
        val speedGainPerMmPerSec: Double = 0.0015,
        /** A reappearance farther than this resets the filter instead of interpolating. */
        val reacquireJumpMm: Double = 60.0,
        /** Positions implying a larger speed than this are treated as glitches and ignored. */
        val maxPlausibleSpeedMmPerSec: Double = 4000.0,
    )

    private data class Track(
        var id: FingertipId,
        var smoothed: Vec3 = Vec3.ZERO,
        var raw: Vec3 = Vec3.ZERO,
        var velocity: Double = 0.0,
        var lastSeenMs: Long = 0L,
        var initialized: Boolean = false,
        var visible: Boolean = false,
    )

    private val tracks = LinkedHashMap<FingertipId, Track>()
    private val lostListeners = ArrayList<(FingertipId, Long) -> Unit>()
    private val acquiredListeners = ArrayList<(FingertipId, Long) -> Unit>()

    var glitchCount: Long = 0L
        private set
    var lostCount: Long = 0L
        private set

    fun onLost(listener: (FingertipId, Long) -> Unit) {
        lostListeners.add(listener)
    }

    fun onAcquired(listener: (FingertipId, Long) -> Unit) {
        acquiredListeners.add(listener)
    }

    /** Feeds one frame: [positions] maps fingertip ids to environment-space measurements. */
    fun update(positions: Map<FingertipId, Vec3>, nowMs: Long): List<FingertipSample> {
        // 1. Ingest the measurements of this frame.
        for ((id, raw) in positions) {
            if (!raw.isFinite()) continue
            val track = tracks.getOrPut(id) { Track(id) }
            // `lastSeenMs` is not a sentinel: the very first frame can legitimately be timestamped 0, so
            // the elapsed time is only meaningful once the track has a previous measurement.
            val dtSeconds = if (track.initialized && nowMs > track.lastSeenMs) (nowMs - track.lastSeenMs) / 1000.0 else 0.0
            val displacement = if (track.initialized) raw - track.smoothed else Vec3.ZERO
            val instantSpeed = if (dtSeconds > 1e-6) displacement.norm() / dtSeconds else 0.0
            if (track.initialized && instantSpeed > config.maxPlausibleSpeedMmPerSec) {
                // A teleport of more than 4 m/s between two frames is a tracking glitch, not motion.
                glitchCount++
                continue
            }
            val wasLost = track.initialized && !track.visible
            if (!track.initialized || (wasLost && displacement.norm() > config.reacquireJumpMm)) {
                // (Re)acquire: adopt the measurement, do not interpolate across the gap.
                track.smoothed = raw
                track.initialized = true
            } else {
                track.smoothed = applyFilter(track.smoothed, raw, instantSpeed)
            }
            track.raw = raw
            track.velocity = instantSpeed
            track.lastSeenMs = nowMs
            if (!track.visible) {
                track.visible = true
                acquiredListeners.forEach { it(id, nowMs) }
            }
        }

        // 2. Age out fingertips that were not measured in this frame.
        for (track in tracks.values) {
            if (positions.containsKey(track.id)) continue
            if (track.visible && nowMs - track.lastSeenMs > config.lostAfterMs) {
                track.visible = false
                track.velocity = 0.0
                lostCount++
                lostListeners.forEach { it(track.id, nowMs) }
            }
        }

        return tracks.values.map { it.toSample() }
    }

    private fun applyFilter(previous: Vec3, measurement: Vec3, speed: Double): Vec3 {
        val delta = measurement - previous
        val distance = delta.norm()
        val alpha = when {
            distance < config.jitterRadiusMm -> config.jitterDamping
            else -> min(1.0, config.baseAlpha + speed * config.speedGainPerMmPerSec)
        }.coerceIn(config.jitterDamping, 1.0)
        return previous + delta * alpha
    }

    private fun Track.toSample() = FingertipSample(
        id = id,
        position = smoothed,
        rawPosition = raw,
        velocityMmPerSec = if (visible) velocity else 0.0,
        visible = visible,
        lastSeenMs = lastSeenMs,
    )

    fun samples(): List<FingertipSample> = tracks.values.map { it.toSample() }

    fun visibleSamples(): List<FingertipSample> = samples().filter { it.visible }

    fun get(id: FingertipId): FingertipSample? = tracks[id]?.takeIf { it.initialized }?.toSample()

    fun isVisible(id: FingertipId): Boolean = tracks[id]?.visible == true

    /** Drops all history (used when tracking is rebuilt, so nothing stale survives). */
    fun reset() {
        tracks.clear()
        glitchCount = 0L
        lostCount = 0L
    }
}

/**
 * Hand-level pose derived from the reconstructed landmarks, in environment space.
 *
 * Only what the interaction/manipulation layers need is exposed: where the palm is, which way it points,
 * and how far the thumb and index fingertips are apart (the pinch signal). Nothing is fabricated: every
 * field is null when the underlying landmarks were not measured.
 */
data class HandPose(
    val palmCentre: Vec3,
    val orientation: Quaternion,
    val pinchMidpoint: Vec3?,
    val pinchDistanceMm: Double?,
    val pinchClosed: Boolean,
    val fingerSpreadMm: Double?,
    /** Palm speed this frame, mm/s (0 when the pose was just created). */
    val velocityMmPerSec: Double = 0.0,
) {
    companion object {
        /**
         * Builds the pose from landmarks already converted into the environment frame.
         *
         * [tipDistanceMm] is passed in so the caller decides which landmarks are trustworthy; this
         * function does not look at confidence at all.
         */
        fun of(
            palmCentre: Vec3,
            xAxis: Vec3,
            yAxis: Vec3,
            zAxis: Vec3,
            thumbTip: Vec3?,
            indexTip: Vec3?,
            middleTip: Vec3?,
            pinkyTip: Vec3?,
            pinchClosedMm: Double = 55.0,
            velocityMmPerSec: Double = 0.0,
        ): HandPose {
            val orientation = Quaternion.fromBasis(xAxis, yAxis, zAxis)
            val pinchMidpoint = if (thumbTip != null && indexTip != null) (thumbTip + indexTip) * 0.5 else null
            val pinchDistance = if (thumbTip != null && indexTip != null) thumbTip.distanceTo(indexTip) else null
            val spread = if (thumbTip != null && pinkyTip != null) thumbTip.distanceTo(pinkyTip) else null
            return HandPose(
                palmCentre = palmCentre,
                orientation = orientation,
                pinchMidpoint = pinchMidpoint,
                pinchDistanceMm = pinchDistance,
                pinchClosed = pinchDistance != null && pinchDistance <= pinchClosedMm,
                fingerSpreadMm = spread ?: if (indexTip != null && middleTip != null) indexTip.distanceTo(middleTip) else null,
                velocityMmPerSec = velocityMmPerSec,
            )
        }
    }
}

/** Small numeric helpers shared by the interaction layers. */
internal object InteractionMath {
    fun clamp(value: Double, low: Double, high: Double): Double = min(high, value.coerceAtLeast(low))

    fun isSane(value: Double): Boolean = value.isFinite() && value < 1e9
}
