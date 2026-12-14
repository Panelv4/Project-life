package dev.handtrace.core.geometry

import dev.handtrace.core.math.Vec2
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.synthetic.SyntheticStereo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class GeometryTest {

    private val intrinsics = CameraIntrinsics(
        fx = 900.0,
        fy = 900.0,
        cx = 640.0,
        cy = 360.0,
        imageWidth = 1280,
        imageHeight = 720,
    )

    @Test
    fun pixelNormalizedRoundTrip() {
        val pixel = Vec2(320.0, 200.0)
        val normalized = intrinsics.normalizedFromPixel(pixel)
        val back = intrinsics.pixelFromNormalized(normalized)
        assertEquals(pixel.x, back.x, 1e-9)
        assertEquals(pixel.y, back.y, 1e-9)
    }

    @Test
    fun skewIsHonoured() {
        val skewed = intrinsics.copy(skew = 2.5)
        val normalized = Vec2(0.1, -0.05)
        val pixel = skewed.pixelFromNormalized(normalized)
        assertEquals(900.0 * 0.1 + 2.5 * -0.05 + 640.0, pixel.x, 1e-9)
        val back = skewed.normalizedFromPixel(pixel)
        assertEquals(normalized.x, back.x, 1e-9)
        assertEquals(normalized.y, back.y, 1e-9)
    }

    @Test
    fun distortionRoundTripWithRealisticLens() {
        val distortion = LensDistortion(k1 = -0.28, k2 = 0.07, p1 = 0.0012, p2 = -0.0018, k3 = 0.0)
        for (x in listOf(-0.6, -0.2, 0.0, 0.3, 0.55)) {
            for (y in listOf(-0.4, -0.1, 0.0, 0.25, 0.45)) {
                val ideal = Vec2(x, y)
                val distorted = distortion.distort(ideal)
                val recovered = distortion.undistort(distorted)
                assertEquals(ideal.x, recovered.x, 1e-9)
                assertEquals(ideal.y, recovered.y, 1e-9)
            }
        }
    }

    @Test
    fun distortionIsIdentityWhenZero() {
        val none = LensDistortion.NONE
        val ideal = Vec2(0.31, -0.22)
        assertEquals(ideal, none.undistort(none.distort(ideal)))
        assertTrue(none.isZero)
    }

    @Test
    fun undistortPixelRecoversDistortionFreePixel() {
        val distortion = LensDistortion(k1 = -0.2, k2 = 0.05)
        val model = CameraModel(intrinsics, distortion)
        val idealPixel = Vec2(1100.0, 620.0)
        val idealNormalized = intrinsics.normalizedFromPixel(idealPixel)
        val measuredPixel = intrinsics.pixelFromNormalized(distortion.distort(idealNormalized))
        val recovered = model.undistortPixel(measuredPixel)
        assertEquals(idealPixel.x, recovered.x, 1e-7)
        assertEquals(idealPixel.y, recovered.y, 1e-7)
        assertTrue(model.isInsideImage(measuredPixel))
        assertTrue(model.meanDistortionPixels() > 0.1)
    }

    @Test
    fun fieldOfViewIsPlausible() {
        val fov = intrinsics.horizontalFovDeg()
        assertTrue("fov=$fov", fov > 60.0 && fov < 90.0)
    }

    @Test
    fun triangulationIsExactWithoutNoise() {
        val rig = SyntheticStereo.rig(focalPx = 1000.0, secondaryTranslationMm = Vec3(300.0, 0.0, 0.0), secondaryRotationVectorDeg = Vec3(0.0, 0.0, 0.0))
        val hand = SyntheticStereo.handPoints(distanceMm = 500.0)
        val (primary, secondary) = SyntheticStereo.projectIdeal(rig, hand)

        var maxError = 0.0
        for ((index, truth) in hand) {
            val result = Triangulation.triangulate(
                rig.bundle.projectionPrimary,
                rig.bundle.primaryPose,
                rig.bundle.projectionSecondary,
                rig.bundle.secondaryPose,
                primary[index]!!,
                secondary[index]!!,
            )
            assertTrue("landmark $index rejected: ${result.failure}", result.isValid)
            maxError = maxOf(maxError, result.point!!.distanceTo(truth))
        }
        assertTrue("max error $maxError mm", maxError < 1e-6)
    }

    @Test
    fun triangulationWithPixelNoiseStaysSubMillimetre() {
        val rig = SyntheticStereo.rig(focalPx = 1000.0, secondaryTranslationMm = Vec3(300.0, 0.0, 0.0), secondaryRotationVectorDeg = Vec3(0.0, 0.0, 0.0))
        val hand = SyntheticStereo.handPoints(distanceMm = 600.0)
        val (primary, secondary) = SyntheticStereo.projectIdeal(rig, hand)
        val rnd = kotlin.random.Random(11)
        var sum = 0.0
        var count = 0
        for ((index, truth) in hand) {
            fun noisy(p: Vec2) = Vec2(p.x + rnd.nextDouble(-0.5, 0.5), p.y + rnd.nextDouble(-0.5, 0.5))
            val result = Triangulation.triangulate(
                rig.bundle.projectionPrimary,
                rig.bundle.primaryPose,
                rig.bundle.projectionSecondary,
                rig.bundle.secondaryPose,
                noisy(primary[index]!!),
                noisy(secondary[index]!!),
            )
            if (!result.isValid) continue
            sum += result.point!!.distanceTo(truth)
            count++
        }
        assertTrue("only $count valid", count >= 18)
        val meanError = sum / count
        // 0.5 px noise at a 300 mm baseline and ~600 mm depth => a few millimetres at most.
        assertTrue("mean error $meanError mm", meanError < 5.0)
    }

    @Test
    fun degenerateConfigurationIsRejected() {
        // Both cameras at the same place: rays are identical, depth is unobservable.
        val rig = SyntheticStereo.rig(secondaryTranslationMm = Vec3(0.0, 0.0, 0.0), secondaryRotationVectorDeg = Vec3(0.0, 0.0, 0.0))
        val hand = SyntheticStereo.handPoints()
        val (primary, secondary) = SyntheticStereo.projectIdeal(rig, hand)
        val result = Triangulation.triangulate(
            rig.bundle.projectionPrimary,
            rig.bundle.primaryPose,
            rig.bundle.projectionSecondary,
            rig.bundle.secondaryPose,
            primary[0]!!,
            secondary[0]!!,
        )
        assertTrue("expected rejection, got ${result.failure}", !result.isValid)
    }

    @Test
    fun mismatchedCorrespondenceIsRejectedByReprojectionGate() {
        val rig = SyntheticStereo.rig(secondaryTranslationMm = Vec3(300.0, 0.0, 0.0), secondaryRotationVectorDeg = Vec3(0.0, 0.0, 0.0))
        val hand = SyntheticStereo.handPoints()
        val (primary, secondary) = SyntheticStereo.projectIdeal(rig, hand)
        // Deliberately pair the wrist in camera 1 with the pinky tip in camera 2.
        val result = Triangulation.triangulate(
            rig.bundle.projectionPrimary,
            rig.bundle.primaryPose,
            rig.bundle.projectionSecondary,
            rig.bundle.secondaryPose,
            primary[0]!!,
            secondary[20]!!,
        )
        assertTrue("expected rejection, got ${result.failure}", !result.isValid)
    }

    @Test
    fun rayAngleIsReported() {
        val rig = SyntheticStereo.rig(secondaryTranslationMm = Vec3(300.0, 0.0, 0.0), secondaryRotationVectorDeg = Vec3(0.0, 0.0, 0.0))
        val hand = SyntheticStereo.handPoints(distanceMm = 500.0)
        val (primary, secondary) = SyntheticStereo.projectIdeal(rig, hand)
        val result = Triangulation.triangulate(
            rig.bundle.projectionPrimary,
            rig.bundle.primaryPose,
            rig.bundle.projectionSecondary,
            rig.bundle.secondaryPose,
            primary[0]!!,
            secondary[0]!!,
        )
        assertTrue(result.rayAngleDeg.isFinite())
        // 300 mm baseline at 500 mm depth => atan(300/500) = 30.96 deg between the rays.
        assertEquals(30.9638, result.rayAngleDeg, 0.01)
        assertTrue(result.reprojectionRmsPx < 1e-6)
        assertEquals(500.0, result.depthMm1, 1e-6)
    }

    @Test
    fun epipolarSampsonIsZeroForTrueCorrespondence() {
        val rig = SyntheticStereo.rig(
            focalPx = 1000.0,
            secondaryTranslationMm = Vec3(280.0, 10.0, -5.0),
            secondaryRotationVectorDeg = Vec3(1.0, -8.0, 2.0),
        )
        val hand = SyntheticStereo.handPoints()
        val (primary, secondary) = SyntheticStereo.projectIdeal(rig, hand)
        val f = Epipolar.fundamental(rig.primaryCam, rig.secondaryCam, rig.secondaryPose)
        assertNotNull(f)
        for (index in 0 until 21) {
            val d = Epipolar.sampsonDistancePx(f!!, primary[index]!!, secondary[index]!!)
            assertTrue("landmark $index sampson=$d", abs(d) < 1e-6)
        }
        // A wrong correspondence must be far from the epipolar line.
        val bad = Epipolar.sampsonDistancePx(f!!, primary[0]!!, secondary[20]!!)
        assertTrue("expected large sampson distance, got $bad", bad > 5.0)
    }
}
