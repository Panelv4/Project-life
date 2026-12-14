package dev.handtrace.core.reconstruction

import dev.handtrace.core.calibration.StereoGeometry
import dev.handtrace.core.geometry.LensDistortion
import dev.handtrace.core.matching.PairOutcome
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.CorrectedObservation
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.LandmarkValidity
import dev.handtrace.core.model.PairReliability
import dev.handtrace.core.synthetic.SyntheticStereo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StereoReconstructionTest {

    private val ms = 1_000_000L

    private fun rigWithNoise(noisePx: Double = 0.5, distortion: Boolean = false): Pair<SyntheticStereo.Rig, Map<Int, Vec3>> {
        val lens = if (distortion) LensDistortion(k1 = -0.25, k2 = 0.06, p1 = 0.0008, p2 = -0.001) else LensDistortion.NONE
        val rig = SyntheticStereo.rig(
            focalPx = 1000.0,
            secondaryTranslationMm = Vec3(300.0, 8.0, -4.0),
            secondaryRotationVectorDeg = Vec3(0.5, -7.0, 1.5),
            primaryDistortion = lens,
            secondaryDistortion = lens,
        )
        val hand = SyntheticStereo.handPoints(distanceMm = 550.0, lateralMm = 35.0, verticalMm = -20.0)
        return rig to hand
    }

    private fun paired(
        primary: HandObservation,
        secondary: HandObservation,
        separationMs: Long = 4,
        reliability: PairReliability = PairReliability.GOOD,
        uncertaintyNs: Long = 2 * ms,
    ): PairOutcome.Paired = PairOutcome.Paired(
        primary = CorrectedObservation(primary, primary.captureTimestampNs, uncertaintyNs),
        secondary = CorrectedObservation(secondary, secondary.captureTimestampNs, uncertaintyNs),
        separationNs = separationMs * ms,
        reliability = reliability,
        reasons = emptyList(),
        combinedUncertaintyNs = uncertaintyNs * 2,
    )

    @Test
    fun reconstructsSyntheticHandToSubMillimetreAccuracy() {
        val (rig, truth) = rigWithNoise(noisePx = 0.0)
        val (primary, secondary) = SyntheticStereo.observations(rig, truth)
        val reconstructor = StereoReconstructor(StereoGeometry(rig.bundle))
        val reconstruction = reconstructor.reconstruct(paired(primary, secondary))

        assertEquals(21, reconstruction.validCount)
        assertTrue(reconstruction.landmarks.all { it.state == LandmarkValidity.VALID })
        var maxError = 0.0
        for ((index, expected) in truth) {
            val actual = reconstruction.point(index)
            assertNotNull("landmark $index missing", actual)
            maxError = maxOf(maxError, actual!!.distanceTo(expected))
        }
        assertTrue("max error $maxError mm", maxError < 1e-3)
        assertTrue(reconstruction.meanReprojectionPx < 1e-6)
        assertNotNull(reconstruction.handFrame)
    }

    @Test
    fun reconstructsWithNoiseAndDistortion() {
        val (rig, truth) = rigWithNoise(noisePx = 0.5, distortion = true)
        val (primary, secondary) = SyntheticStereo.observations(rig, truth, noisePx = 0.5)
        val reconstructor = StereoReconstructor(StereoGeometry(rig.bundle))
        val reconstruction = reconstructor.reconstruct(paired(primary, secondary))

        assertTrue("only ${reconstruction.validCount} valid", reconstruction.validCount >= 19)
        val errors = truth.mapNotNull { (index, expected) ->
            reconstruction.point(index)?.distanceTo(expected)
        }
        val meanError = errors.average()
        assertTrue("mean error $meanError mm", meanError < 4.0)
        assertTrue(reconstruction.meanReprojectionPx < 5.0)
    }

    @Test
    fun occludedLandmarkIsNotFabricated() {
        val (rig, truth) = rigWithNoise(noisePx = 0.0)
        val (primary, secondaryRaw) = SyntheticStereo.observations(rig, truth)
        // The phone cannot see the thumb tip.
        val secondary = secondaryRaw.copy(
            landmarks = secondaryRaw.landmarks.filter { it.index != HandLandmarks.THUMB_TIP },
        )
        val reconstructor = StereoReconstructor(StereoGeometry(rig.bundle))
        val reconstruction = reconstructor.reconstruct(paired(primary, secondary, separationMs = 2))

        val thumbTip = reconstruction.landmarks.first { it.index == HandLandmarks.THUMB_TIP }
        assertEquals(LandmarkValidity.OCCLUDED, thumbTip.state)
        assertNull("occluded landmark must not have a 3D point", thumbTip.point)
        assertTrue(!thumbTip.isMetric)
        assertEquals(20, reconstruction.validCount)
        assertEquals(1, reconstruction.occludedCount)
    }

    @Test
    fun lowConfidenceInOneCameraIsFlagged() {
        val (rig, truth) = rigWithNoise(noisePx = 0.0)
        val (primary, secondaryRaw) = SyntheticStereo.observations(rig, truth)
        val secondary = secondaryRaw.copy(
            landmarks = secondaryRaw.landmarks.map {
                if (it.index == HandLandmarks.INDEX_DIP) it.copy(confidence = 0.1) else it
            },
        )
        val reconstruction = StereoReconstructor(StereoGeometry(rig.bundle))
            .reconstruct(paired(primary, secondary))
        val dip = reconstruction.landmarks.first { it.index == HandLandmarks.INDEX_DIP }
        assertEquals(LandmarkValidity.LOW_CONFIDENCE, dip.state)
        assertNull(dip.point)
    }

    @Test
    fun unreliablePairProducesNoMeasurements() {
        val (rig, truth) = rigWithNoise(noisePx = 0.0)
        val (primary, secondary) = SyntheticStereo.observations(rig, truth)
        val reconstruction = StereoReconstructor(StereoGeometry(rig.bundle))
            .reconstruct(paired(primary, secondary, separationMs = 45, reliability = PairReliability.UNRELIABLE))

        assertEquals(0, reconstruction.validCount)
        assertEquals(21, reconstruction.temporalMismatchCount)
        assertTrue(reconstruction.landmarks.all { it.point == null })
    }

    @Test
    fun wrongCorrespondenceIsRejectedRatherThanAveraged() {
        val (rig, truth) = rigWithNoise(noisePx = 0.0)
        val (primary, secondary) = SyntheticStereo.observations(rig, truth)
        // Swap two landmarks in the secondary observation: geometrically inconsistent.
        val swapped = secondary.copy(
            landmarks = secondary.landmarks.map {
                when (it.index) {
                    HandLandmarks.INDEX_TIP -> it.copy(xNorm = secondary.landmark(HandLandmarks.PINKY_TIP)!!.xNorm, yNorm = secondary.landmark(HandLandmarks.PINKY_TIP)!!.yNorm)
                    HandLandmarks.PINKY_TIP -> it.copy(xNorm = secondary.landmark(HandLandmarks.INDEX_TIP)!!.xNorm, yNorm = secondary.landmark(HandLandmarks.INDEX_TIP)!!.yNorm)
                    else -> it
                }
            },
        )
        val reconstruction = StereoReconstructor(StereoGeometry(rig.bundle)).reconstruct(paired(primary, swapped))
        val indexTip = reconstruction.landmarks.first { it.index == HandLandmarks.INDEX_TIP }
        val pinkyTip = reconstruction.landmarks.first { it.index == HandLandmarks.PINKY_TIP }
        assertTrue("swapped correspondences must be rejected", !indexTip.isMetric && !pinkyTip.isMetric)
        assertEquals(LandmarkValidity.INVALID_GEOMETRY, indexTip.state)
    }

    @Test
    fun handFrameIsBuiltFromPalmLandmarks() {
        val (rig, truth) = rigWithNoise(noisePx = 0.0)
        val (primary, secondary) = SyntheticStereo.observations(rig, truth)
        val reconstruction = StereoReconstructor(StereoGeometry(rig.bundle)).reconstruct(paired(primary, secondary))
        val frame = reconstruction.handFrame
        assertNotNull(frame)
        // Orthonormal, right handed, origin at the wrist.
        assertEquals(0.0, frame!!.xAxis.norm() - 1.0, 1e-9)
        assertEquals(0.0, frame.yAxis.norm() - 1.0, 1e-9)
        assertEquals(0.0, frame.zAxis.norm() - 1.0, 1e-9)
        assertEquals(0.0, frame.xAxis.dot(frame.yAxis), 1e-9)
        assertEquals(0.0, frame.originMm.distanceTo(truth[HandLandmarks.WRIST]!!), 1e-6)
        // The little finger is on the +x side of the hand frame, fingertips on +y.
        val pinkyTip = frame.toHandCoordinates(truth[HandLandmarks.PINKY_TIP]!!)
        val indexTip = frame.toHandCoordinates(truth[HandLandmarks.INDEX_TIP]!!)
        assertTrue("pinky x=${pinkyTip.x} should exceed index x=${indexTip.x}", pinkyTip.x > indexTip.x)
        assertTrue("fingertip y=${indexTip.y} should be positive", indexTip.y > 0.0)
    }

    @Test
    fun emptyObservationProducesAllMissingStates() {
        val (rig, _) = rigWithNoise()
        val empty = HandObservation.empty("phone", 5, 1_000 * ms)
        val (primary, _) = SyntheticStereo.observations(rig, SyntheticStereo.handPoints())
        val reconstruction = StereoReconstructor(StereoGeometry(rig.bundle)).reconstruct(paired(primary, empty))
        assertEquals(0, reconstruction.validCount)
        assertEquals(21, reconstruction.missingCount)
        assertNull(reconstruction.handFrame)
    }
}
