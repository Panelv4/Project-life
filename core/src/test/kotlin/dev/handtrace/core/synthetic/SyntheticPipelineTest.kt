package dev.handtrace.core.synthetic

import dev.handtrace.core.calibration.StereoGeometry
import dev.handtrace.core.kinematics.JointAngleCalculator
import dev.handtrace.core.matching.PairOutcome
import dev.handtrace.core.matching.StereoPairer
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.CorrectedObservation
import dev.handtrace.core.model.Finger
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.PairReliability
import dev.handtrace.core.reconstruction.ReconstructionPolicy
import dev.handtrace.core.reconstruction.StereoReconstructor
import dev.handtrace.core.recording.DatasetExporter
import dev.handtrace.core.recording.DatasetMapper
import dev.handtrace.core.recording.SessionDataset
import dev.handtrace.core.recording.SessionMetadata
import dev.handtrace.core.sync.ClockSample
import dev.handtrace.core.sync.ClockSynchronizer
import dev.handtrace.core.validation.ValidationStudies
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * Integration test of the whole measurement chain with synthetic ground truth:
 * clock synchronisation -> pairing -> stereo reconstruction -> joint angles -> dataset export ->
 * validation analysis.
 */
class SyntheticPipelineTest {

    private val ms = 1_000_000L

    @Test
    fun endToEndPipelineRecoversKnownGeometry() {
        val rig = SyntheticStereo.rig(
            focalPx = 1050.0,
            secondaryTranslationMm = Vec3(350.0, 15.0, -10.0),
            secondaryRotationVectorDeg = Vec3(0.5, -6.0, 1.0),
            primaryDistortion = dev.handtrace.core.geometry.LensDistortion(k1 = -0.22, k2 = 0.05),
            secondaryDistortion = dev.handtrace.core.geometry.LensDistortion(k1 = -0.18, k2 = 0.04),
        )

        // The phone's monotonic clock is 42 s behind the tablet's; sync must recover that.
        val phoneClockOffsetNs = -42_000_000_000L
        val sync = ClockSynchronizer()
        var clientClock = 0L
        repeat(15) { round ->
            clientClock += 1_000_000_000L
            val t0 = clientClock
            val outDelay = 1_200_000L + (round % 3) * 100_000L
            val backDelay = 1_400_000L
            val t1 = t0 + outDelay + phoneClockOffsetNs
            val t2 = t1 + 300_000L
            val t3 = t2 - phoneClockOffsetNs + backDelay
            sync.addSample(ClockSample(t0, t1, t2, t3))
        }
        val clockModel = sync.estimate(nowClientNs = clientClock)!!
        val syncErrorMs = abs(clockModel.offsetNs - phoneClockOffsetNs) / 1e6
        assertTrue("clock sync error $syncErrorMs ms", syncErrorMs < 2.0)

        val pairer = StereoPairer()
        val reconstructor = StereoReconstructor(StereoGeometry(rig.bundle), ReconstructionPolicy.BALANCED)
        val calculator = JointAngleCalculator()
        val frames = ArrayList<dev.handtrace.core.recording.FrameRecord>()
        val errors = ArrayList<Double>()
        val random = Random(21)

        var tabletClock = 1_000_000_000L
        for (i in 0 until 20) {
            // 700 mm keeps the whole hand (≈180 mm across) inside a 1280x720 image at f=1050 px;
            // closer than that the fingertips legitimately fall outside the frame.
            val hand = SyntheticStereo.handPoints(
                distanceMm = 700.0 + i * 2.0,
                lateralMm = 10.0 * kotlin.math.sin(i / 3.0),
                curlDeg = 8.0 * (i % 5),
            )
            // Ground truth expressed on the tablet timeline.
            tabletClock += 33 * ms
            val phoneClock = tabletClock - phoneClockOffsetNs - 4 * ms // captured 4 ms earlier
            val (primary, secondary) = SyntheticStereo.observations(
                rig = rig,
                points = hand,
                primaryTimestampNs = tabletClock,
                secondaryTimestampNs = phoneClock,
                primaryFrameId = i.toLong(),
                secondaryFrameId = (500 + i).toLong(),
                noisePx = 0.35,
                random = random,
            )

            val nowNs = tabletClock + 30 * ms
            pairer.submitPrimary(CorrectedObservation(primary, tabletClock, 1 * ms), nowNs)
            val outcome = pairer.submitSecondary(
                CorrectedObservation(
                    observation = secondary,
                    commonTimelineNs = clockModel.serverFromClient(secondary.captureTimestampNs),
                    timingUncertaintyNs = clockModel.uncertaintyNs,
                ),
                nowNs,
            )
            assertTrue("frame $i did not pair: $outcome", outcome is PairOutcome.Paired)
            val paired = outcome as PairOutcome.Paired
            assertEquals(PairReliability.GOOD, paired.reliability)
            assertTrue("separation ${paired.separationNs}", paired.separationNs < 10 * ms)

            val reconstruction = reconstructor.reconstruct(paired)
            assertTrue(
                "frame $i had only ${reconstruction.validCount} valid landmarks: " +
                    reconstruction.landmarks.filter { !it.isMetric }
                        .joinToString { "#${it.index} ${it.state} (${it.note})" },
                reconstruction.validCount >= 18,
            )

            for ((index, truth) in hand) {
                val measured = reconstruction.point(index) ?: continue
                errors.add(measured.distanceTo(truth))
            }

            val joints = calculator.compute(reconstruction)
            val indexPip = joints.first { it.finger == Finger.INDEX && it.joint == "pip" }
            assertTrue("index pip angle should be available", indexPip.available)

            frames.add(
                DatasetMapper.frameRecord(
                    frameIndex = i.toLong(),
                    reconstruction = reconstruction,
                    joints = joints,
                    velocities = reconstruction.validPoints,
                    secordaryCommonNs = paired.secondary.commonTimelineNs,
                ),
            )
        }

        assertEquals(0L, pairer.rejectedCount)
        assertEquals(20L, pairer.pairedCount)
        assertTrue("only ${errors.size} landmark measurements", errors.size > 300)
        val meanError = errors.average()
        val maxError = errors.max()
        // 0.35 px of pixel noise at a 350 mm baseline and ~700 mm depth: a few millimetres.
        assertTrue("mean error $meanError mm", meanError < 3.0)
        assertTrue("max error $maxError mm", maxError < 12.0)

        // Dataset export must work on the real pipeline output.
        val metadata = SessionMetadata(
            sessionId = "synthetic",
            name = "synthetic pipeline",
            description = "generated",
            appVersion = "0.1.0",
            createdAtEpochMs = 0,
            startedAtEpochMs = 0,
            stoppedAtEpochMs = 1,
            primaryDeviceId = "tablet",
            secondaryDeviceId = "phone",
            calibration = null,
            calibrationId = rig.bundle.id,
            clockSync = null,
            filter = null,
            reconstructionPolicy = null,
        )
        val dataset = SessionDataset(metadata, frames)
        val json = DatasetExporter.toJson(dataset)
        assertTrue(json.length > 10_000)
        assertNotNull(DatasetExporter.fromJson(json))

        // Validation studies run on the exported frames.
        val stability = ValidationStudies.staticStability(frames)
        assertTrue(stability.frames == 20)
        val rotation = ValidationStudies.rotationConsistency(frames)
        assertTrue(rotation.meanCoefficientOfVariation < 0.05)
        val sync1 = ValidationStudies.separationImpact(frames)
        assertEquals(20, sync1.frames)
    }

    @Test
    fun largeTimestampSeparationDegradesMeasurement() {
        // Same geometry, but the two frames are too far apart in time to be paired.
        val rig = SyntheticStereo.rig(secondaryTranslationMm = Vec3(300.0, 0.0, 0.0))
        val hand = SyntheticStereo.handPoints()
        val (primary, secondary) = SyntheticStereo.observations(
            rig, hand,
            primaryTimestampNs = 1_000 * ms,
            secondaryTimestampNs = 1_040 * ms,
        )
        val pairer = StereoPairer()
        pairer.submitPrimary(CorrectedObservation(primary, 1_000 * ms), nowLocalNs = 1_010 * ms)
        val outcome = pairer.submitSecondary(CorrectedObservation(secondary, 1_040 * ms), nowLocalNs = 1_050 * ms)
        assertTrue(outcome is PairOutcome.Rejected)
    }
}
