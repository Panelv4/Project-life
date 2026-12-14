package dev.handtrace.core.matching

import dev.handtrace.core.model.CorrectedObservation
import dev.handtrace.core.model.Handedness
import dev.handtrace.core.model.PairReliability
import dev.handtrace.core.model.TimestampSource
import kotlin.math.abs

/** Acceptance rules for pairing one primary (tablet) frame with one secondary (phone) frame. */
data class PairingPolicy(
    /** Hard limit: pairs separated by more than this are rejected, never silently used. */
    val maxSeparationNs: Long = 20_000_000L,
    /** Above this separation the pair is usable but flagged as a warning. */
    val warnSeparationNs: Long = 10_000_000L,
    /** A pair whose clock-sync uncertainty is worse than this is flagged unreliable. */
    val maxSyncUncertaintyNs: Long = 30_000_000L,
    /** Frames older than this (on the common timeline) are discarded instead of paired. */
    val maxFrameAgeNs: Long = 400_000_000L,
    /** Refuse to pair frames from cameras that do not see the same hand. */
    val requireHandednessMatch: Boolean = true,
    /** Minimum handedness score needed before handedness may veto a pair. */
    val handednessVetoScore: Double = 0.55,
    /** Frames whose capture timestamp is only a receipt time are still usable but flagged. */
    val penalizeReceiptTimestamps: Boolean = true,
)

/** Outcome of submitting an observation to the pairer. */
sealed interface PairOutcome {
    /** A pair was formed. [separationNs] is the measured separation on the common timeline. */
    data class Paired(
        val primary: CorrectedObservation,
        val secondary: CorrectedObservation,
        val separationNs: Long,
        val reliability: PairReliability,
        val reasons: List<String>,
        /** Sum of both observations' timing uncertainty bounds, nanoseconds. */
        val combinedUncertaintyNs: Long,
    ) : PairOutcome

    /** A frame is buffered and waiting for its counterpart. */
    data class Waiting(val havePrimary: Boolean, val haveSecondary: Boolean) : PairOutcome

    /** The submission was dropped (too old, superseded, or no counterpart within the window). */
    data class Rejected(val reason: String, val separationNs: Long = 0L) : PairOutcome
}

/**
 * Pairs primary and secondary observations by *corrected capture time* (never by network
 * arrival time). Each frame is consumed at most once; stale frames are dropped so that a
 * stalled camera can never masquerade as fresh data.
 */
class StereoPairer(private val policy: PairingPolicy = PairingPolicy()) {

    private var pendingPrimary: CorrectedObservation? = null
    private var pendingSecondary: CorrectedObservation? = null
    private var consumedPrimaryFrame = Long.MIN_VALUE
    private var consumedSecondaryFrame = Long.MIN_VALUE

    var pairedCount: Long = 0L
        private set
    var rejectedCount: Long = 0L
        private set
    var droppedStaleCount: Long = 0L
        private set
    var lastSeparationNs: Long = 0L
        private set

    fun reset() {
        pendingPrimary = null
        pendingSecondary = null
        consumedPrimaryFrame = Long.MIN_VALUE
        consumedSecondaryFrame = Long.MIN_VALUE
        pairedCount = 0
        rejectedCount = 0
        droppedStaleCount = 0
        lastSeparationNs = 0
    }

    fun submitPrimary(observation: CorrectedObservation, nowLocalNs: Long): PairOutcome {
        pendingPrimary = observation
        return tryPair(nowLocalNs)
    }

    fun submitSecondary(observation: CorrectedObservation, nowLocalNs: Long): PairOutcome {
        pendingSecondary = observation
        return tryPair(nowLocalNs)
    }

    fun hasPendingPrimary(): Boolean = pendingPrimary != null

    fun hasPendingSecondary(): Boolean = pendingSecondary != null

    private fun tryPair(nowLocalNs: Long): PairOutcome {
        val primary = pendingPrimary
        val secondary = pendingSecondary

        // Drop frames that are too old on the common timeline: a frozen camera must not pair
        // with fresh frames from the other device.
        if (primary != null && nowLocalNs - primary.commonTimelineNs > policy.maxFrameAgeNs) {
            pendingPrimary = null
            droppedStaleCount++
            return PairOutcome.Rejected("primary frame is stale (${(nowLocalNs - primary.commonTimelineNs) / 1_000_000} ms old)")
        }
        if (secondary != null && nowLocalNs - secondary.commonTimelineNs > policy.maxFrameAgeNs) {
            pendingSecondary = null
            droppedStaleCount++
            return PairOutcome.Rejected("secondary frame is stale (${(nowLocalNs - secondary.commonTimelineNs) / 1_000_000} ms old)")
        }

        if (primary == null || secondary == null) {
            return PairOutcome.Waiting(primary != null, secondary != null)
        }

        if (primary.observation.frameId == consumedPrimaryFrame ||
            secondary.observation.frameId == consumedSecondaryFrame
        ) {
            return PairOutcome.Waiting(primary != null, secondary != null)
        }

        val separation = abs(primary.commonTimelineNs - secondary.commonTimelineNs)
        if (separation > policy.maxSeparationNs) {
            rejectedCount++
            // The older frame can never be paired with a *future* frame, so drop it.
            if (primary.commonTimelineNs <= secondary.commonTimelineNs) pendingPrimary = null else pendingSecondary = null
            return PairOutcome.Rejected(
                "capture separation ${separation / 1_000_000} ms exceeds the ${policy.maxSeparationNs / 1_000_000} ms limit",
                separation,
            )
        }

        val reasons = ArrayList<String>()
        var reliability = PairReliability.GOOD

        val combinedUncertainty = primary.timingUncertaintyNs + secondary.timingUncertaintyNs
        if (combinedUncertainty > policy.maxSyncUncertaintyNs) {
            reliability = PairReliability.UNRELIABLE
            reasons.add("clock-sync bound ${combinedUncertainty / 1_000_000} ms is too large")
        }
        if (separation > policy.warnSeparationNs && reliability == PairReliability.GOOD) {
            reliability = PairReliability.WARNING
            reasons.add("capture separation ${separation / 1_000_000} ms above the ${policy.warnSeparationNs / 1_000_000} ms warning level")
        }

        if (policy.requireHandednessMatch) {
            val a = primary.observation
            val b = secondary.observation
            if (a.handedness != Handedness.UNKNOWN && b.handedness != Handedness.UNKNOWN &&
                a.handedness != b.handedness &&
                a.handednessScore >= policy.handednessVetoScore &&
                b.handednessScore >= policy.handednessVetoScore
            ) {
                rejectedCount++
                pendingPrimary = null
                pendingSecondary = null
                return PairOutcome.Rejected(
                    "handedness mismatch (${a.handedness} vs ${b.handedness}) — the cameras are tracking different hands",
                    separation,
                )
            }
        }

        if (policy.penalizeReceiptTimestamps) {
            val a = primary.observation.timestampSource
            val b = secondary.observation.timestampSource
            if (reliability == PairReliability.GOOD &&
                (a != TimestampSource.SENSOR_HARDWARE || b != TimestampSource.SENSOR_HARDWARE)
            ) {
                reliability = PairReliability.WARNING
                reasons.add("capture timestamps come from frame receipt, not the sensor")
            }
        }

        consumedPrimaryFrame = primary.observation.frameId
        consumedSecondaryFrame = secondary.observation.frameId
        pendingPrimary = null
        pendingSecondary = null
        pairedCount++
        lastSeparationNs = separation

        return PairOutcome.Paired(
            primary = primary,
            secondary = secondary,
            separationNs = separation,
            reliability = reliability,
            reasons = reasons,
            combinedUncertaintyNs = combinedUncertainty,
        )
    }
}
