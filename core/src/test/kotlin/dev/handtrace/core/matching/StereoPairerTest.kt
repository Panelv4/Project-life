package dev.handtrace.core.matching

import dev.handtrace.core.model.CorrectedObservation
import dev.handtrace.core.model.Handedness
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.LandmarkObservation
import dev.handtrace.core.model.PairReliability
import dev.handtrace.core.model.TimestampSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StereoPairerTest {

    private val ms = 1_000_000L

    private fun observation(
        device: String,
        frameId: Long,
        handedness: Handedness = Handedness.RIGHT,
        source: TimestampSource = TimestampSource.SENSOR_HARDWARE,
    ): HandObservation = HandObservation(
        deviceId = device,
        frameId = frameId,
        captureTimestampNs = frameId * 33 * ms,
        timestampSource = source,
        imageWidth = 1280,
        imageHeight = 720,
        rotationDegrees = 0,
        handedness = handedness,
        handednessScore = 0.95,
        landmarks = (0 until 21).map {
            LandmarkObservation(it, 0.5 + it * 0.001, 0.5, 0.9)
        },
    )

    @Test
    fun pairsWithinWindow() {
        val pairer = StereoPairer()
        val primary = CorrectedObservation(observation("tablet", 1), commonTimelineNs = 1_000 * ms, timingUncertaintyNs = 1 * ms)
        val secondary = CorrectedObservation(observation("phone", 10), commonTimelineNs = 1_008 * ms, timingUncertaintyNs = 2 * ms)

        val waiting = pairer.submitPrimary(primary, nowLocalNs = 1_010 * ms)
        assertTrue(waiting is PairOutcome.Waiting)
        val outcome = pairer.submitSecondary(secondary, nowLocalNs = 1_012 * ms)
        assertTrue(outcome is PairOutcome.Paired)
        val paired = outcome as PairOutcome.Paired
        assertEquals(8 * ms, paired.separationNs)
        assertEquals(PairReliability.GOOD, paired.reliability)
        assertEquals(3 * ms, paired.combinedUncertaintyNs)
        assertEquals(1L, pairer.pairedCount)
    }

    @Test
    fun rejectsSeparationAboveLimit() {
        val pairer = StereoPairer()
        pairer.submitPrimary(CorrectedObservation(observation("tablet", 1), 1_000 * ms), nowLocalNs = 1_030 * ms)
        val outcome = pairer.submitSecondary(CorrectedObservation(observation("phone", 2), 1_035 * ms), nowLocalNs = 1_040 * ms)
        assertTrue(outcome is PairOutcome.Rejected)
        val rejected = outcome as PairOutcome.Rejected
        assertEquals(35 * ms, rejected.separationNs)
        assertTrue(rejected.reason.contains("separation"))
        assertEquals(1L, pairer.rejectedCount)
        assertEquals(0L, pairer.pairedCount)
    }

    @Test
    fun warnsAboveWarningThreshold() {
        val pairer = StereoPairer()
        pairer.submitPrimary(CorrectedObservation(observation("tablet", 1), 1_000 * ms), nowLocalNs = 1_010 * ms)
        val outcome = pairer.submitSecondary(CorrectedObservation(observation("phone", 2), 1_012 * ms), nowLocalNs = 1_014 * ms)
        val paired = outcome as PairOutcome.Paired
        assertEquals(PairReliability.WARNING, paired.reliability)
        assertFalse(paired.reasons.isEmpty())
    }

    @Test
    fun flagsUnreliableWhenSyncIsPoor() {
        val pairer = StereoPairer()
        pairer.submitPrimary(
            CorrectedObservation(observation("tablet", 1), 1_000 * ms, timingUncertaintyNs = 25 * ms),
            nowLocalNs = 1_005 * ms,
        )
        val outcome = pairer.submitSecondary(
            CorrectedObservation(observation("phone", 2), 1_002 * ms, timingUncertaintyNs = 25 * ms),
            nowLocalNs = 1_006 * ms,
        )
        val paired = outcome as PairOutcome.Paired
        assertEquals(PairReliability.UNRELIABLE, paired.reliability)
    }

    @Test
    fun dropsStaleFrames() {
        val pairer = StereoPairer()
        pairer.submitPrimary(CorrectedObservation(observation("tablet", 1), 1_000 * ms), nowLocalNs = 1_000 * ms)
        val outcome = pairer.submitSecondary(
            CorrectedObservation(observation("phone", 2), 1_000 * ms),
            nowLocalNs = 2_000 * ms, // 1 second later: the primary frame is stale
        )
        assertTrue(outcome is PairOutcome.Rejected)
        assertTrue(pairer.droppedStaleCount > 0)
    }

    @Test
    fun eachFrameIsPairedOnlyOnce() {
        val pairer = StereoPairer()
        val primary = CorrectedObservation(observation("tablet", 1), 1_000 * ms)
        val secondary = CorrectedObservation(observation("phone", 2), 1_000 * ms)
        pairer.submitPrimary(primary, nowLocalNs = 1_001 * ms)
        assertTrue(pairer.submitSecondary(secondary, nowLocalNs = 1_002 * ms) is PairOutcome.Paired)
        // Re-submitting the same frames must not produce a second pair.
        pairer.submitPrimary(primary, nowLocalNs = 1_003 * ms)
        val second = pairer.submitSecondary(secondary, nowLocalNs = 1_004 * ms)
        assertTrue(second is PairOutcome.Waiting)
        assertEquals(1L, pairer.pairedCount)
    }

    @Test
    fun rejectsHandednessMismatch() {
        val pairer = StereoPairer()
        pairer.submitPrimary(CorrectedObservation(observation("tablet", 1, Handedness.LEFT), 1_000 * ms), nowLocalNs = 1_002 * ms)
        val outcome = pairer.submitSecondary(CorrectedObservation(observation("phone", 2, Handedness.RIGHT), 1_000 * ms), nowLocalNs = 1_003 * ms)
        assertTrue(outcome is PairOutcome.Rejected)
        assertTrue((outcome as PairOutcome.Rejected).reason.contains("handedness"))
    }

    @Test
    fun unknownHandednessDoesNotVeto() {
        val pairer = StereoPairer()
        pairer.submitPrimary(CorrectedObservation(observation("tablet", 1, Handedness.UNKNOWN), 1_000 * ms), nowLocalNs = 1_002 * ms)
        val outcome = pairer.submitSecondary(CorrectedObservation(observation("phone", 2, Handedness.RIGHT), 1_000 * ms), nowLocalNs = 1_003 * ms)
        assertTrue(outcome is PairOutcome.Paired)
    }

    @Test
    fun receiptTimestampsAreFlagged() {
        val pairer = StereoPairer()
        pairer.submitPrimary(
            CorrectedObservation(observation("tablet", 1, source = TimestampSource.FRAME_RECEIPT_MONOTONIC), 1_000 * ms),
            nowLocalNs = 1_002 * ms,
        )
        val outcome = pairer.submitSecondary(CorrectedObservation(observation("phone", 2), 1_000 * ms), nowLocalNs = 1_003 * ms)
        val paired = outcome as PairOutcome.Paired
        assertEquals(PairReliability.WARNING, paired.reliability)
        assertTrue(paired.reasons.any { it.contains("receipt") })
    }
}
