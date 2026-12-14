package dev.handtrace.core.kinematics

import dev.handtrace.core.filter.ConstantVelocityKalman3D
import dev.handtrace.core.filter.ExponentialSmoother
import dev.handtrace.core.filter.FilterMode
import dev.handtrace.core.filter.FilterSettings
import dev.handtrace.core.filter.HandMotionFilter
import dev.handtrace.core.filter.OneEuroConfig
import dev.handtrace.core.filter.OneEuroFilter
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.CorrectedObservation
import dev.handtrace.core.model.Finger
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.HandReconstruction
import dev.handtrace.core.model.JointAngleKind
import dev.handtrace.core.model.LandmarkValidity
import dev.handtrace.core.model.PairReliability
import dev.handtrace.core.model.StereoLandmark
import dev.handtrace.core.synthetic.SyntheticStereo
import dev.handtrace.core.calibration.StereoGeometry
import dev.handtrace.core.reconstruction.StereoReconstructor
import dev.handtrace.core.matching.PairOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class KinematicsTest {

    private fun straightFingerPoints(): Map<Int, Vec3> = mapOf(
        HandLandmarks.WRIST to Vec3(0.0, 0.0, 0.0),
        HandLandmarks.INDEX_MCP to Vec3(0.0, -90.0, 0.0),
        HandLandmarks.INDEX_PIP to Vec3(0.0, -130.0, 0.0),
        HandLandmarks.INDEX_DIP to Vec3(0.0, -158.0, 0.0),
        HandLandmarks.INDEX_TIP to Vec3(0.0, -178.0, 0.0),
    )

    @Test
    fun straightFingerHasZeroFlexion() {
        val calculator = JointAngleCalculator()
        val angles = calculator.computeFromPoints(straightFingerPoints())
        val indexAngles = angles.filter { it.finger == Finger.INDEX }
        assertEquals(3, indexAngles.size)
        for (angle in indexAngles) {
            assertTrue("joint ${angle.joint} flexion ${angle.valueDeg}", abs(angle.valueDeg) < 1e-9)
            assertTrue(angle.available)
        }
        // The vector convention reports 180 degrees for a straight finger.
        val vectorAngles = calculator.computeFromPoints(straightFingerPoints(), JointAngleKind.INTER_BONE_VECTOR)
        val pip = vectorAngles.first { it.finger == Finger.INDEX && it.joint == "pip" }
        assertEquals(180.0, pip.valueDeg, 1e-9)
    }

    @Test
    fun rightAngleBendIsMeasured() {
        val points = mapOf(
            HandLandmarks.WRIST to Vec3(0.0, 0.0, 0.0),
            HandLandmarks.INDEX_MCP to Vec3(0.0, -90.0, 0.0),
            // Proximal phalanx points up, middle phalanx points forward: 90 degree flexion at the PIP.
            HandLandmarks.INDEX_PIP to Vec3(0.0, -130.0, 0.0),
            HandLandmarks.INDEX_DIP to Vec3(0.0, -130.0, 40.0),
            HandLandmarks.INDEX_TIP to Vec3(0.0, -130.0, 70.0),
        )
        val angles = JointAngleCalculator().computeFromPoints(points)
        val pip = angles.first { it.finger == Finger.INDEX && it.joint == "pip" }
        assertEquals(90.0, pip.valueDeg, 1e-9)
        // Upstream MCP stays straight, downstream DIP also straight.
        assertEquals(0.0, angles.first { it.finger == Finger.INDEX && it.joint == "mcp" }.valueDeg, 1e-9)
        assertEquals(0.0, angles.first { it.finger == Finger.INDEX && it.joint == "dip" }.valueDeg, 1e-9)
    }

    @Test
    fun missingLandmarkYieldsUnavailableAngleNotZero() {
        val points = straightFingerPoints() - HandLandmarks.INDEX_PIP
        val angles = JointAngleCalculator().computeFromPoints(points)
        val pip = angles.first { it.finger == Finger.INDEX && it.joint == "pip" }
        assertTrue(pip.valueDeg.isNaN())
        assertTrue(!pip.available)
        assertTrue(pip.validity != LandmarkValidity.VALID)
    }

    @Test
    fun degenerateBonesAreRejected() {
        val points = straightFingerPoints() + (HandLandmarks.INDEX_PIP to Vec3(0.0, -90.0, 0.0)) // coincides with MCP
        val angles = JointAngleCalculator().computeFromPoints(points)
        val mcp = angles.first { it.finger == Finger.INDEX && it.joint == "mcp" }
        assertTrue("zero-length bone must not produce an angle", mcp.valueDeg.isNaN())
        assertEquals(LandmarkValidity.INVALID_GEOMETRY, mcp.validity)
    }

    @Test
    fun allFifteenJointsAreReported() {
        val angles = JointAngleCalculator().computeFromPoints(SyntheticStereo.handPoints())
        assertEquals(15, angles.size)
        assertEquals(5, angles.map { it.finger }.distinct().size)
        assertEquals(3, angles.count { it.finger == Finger.THUMB })
    }

    @Test
    fun oneEuroFilterReducesNoise() {
        val random = Random(5)
        val filter = OneEuroFilter(OneEuroConfig(minCutoffHz = 1.0, beta = 0.0))
        var sumSquared = 0.0
        var rawSumSquared = 0.0
        var count = 0
        for (i in 0 until 200) {
            val t = i / 30.0
            val noisy = 100.0 + random.nextDouble(-2.0, 2.0)
            val filtered = filter.filter(noisy, t)
            if (i > 20) {
                sumSquared += (filtered - 100.0) * (filtered - 100.0)
                rawSumSquared += (noisy - 100.0) * (noisy - 100.0)
                count++
            }
        }
        assertTrue("filter did not reduce noise", sumSquared < rawSumSquared * 0.5)
        assertTrue(count > 100)
    }

    @Test
    fun oneEuroTracksRealMotionWithBoundedLag() {
        val filter = OneEuroFilter(OneEuroConfig(minCutoffHz = 2.0, beta = 0.5))
        var value = 0.0
        var lastFiltered = 0.0
        for (i in 0 until 30) {
            val t = i / 30.0
            value = 50.0 * t // slow ramp, 50 mm over 1 s
            lastFiltered = filter.filter(value, t)
        }
        assertEquals(value, lastFiltered, 5.0)
    }

    @Test
    fun exponentialSmootherRespectsTimeConstant() {
        val smoother = ExponentialSmoother(timeConstantSec = 0.1)
        assertEquals(0.0, smoother.filter(0.0, 0.0), 1e-12)
        val afterOneTau = smoother.filter(100.0, 0.1)
        assertEquals(63.2, afterOneTau, 0.5)
    }

    @Test
    fun kalmanConvergesOnConstantVelocity() {
        val kalman = ConstantVelocityKalman3D(positionNoiseMm = 2.0, accelNoiseMmPerSec2 = 400.0)
        var last = Vec3.ZERO
        for (i in 0 until 60) {
            val t = i / 30.0
            val measurement = Vec3(100.0 * t, 0.0, 0.0)
            last = kalman.update(measurement, t)
        }
        assertEquals(100.0 * 59 / 30.0, last.x, 4.0)
        assertEquals(100.0, kalman.velocity.x, 10.0)
    }

    @Test
    fun reconstructionFilterKeepsRawSeparateAndResetsOnGaps() {
        val settings = FilterSettings(mode = FilterMode.ONE_EURO)
        val filter = HandMotionFilter(settings)
        val points = SyntheticStereo.handPoints()
        val withAll = reconstructionOf(points, 1_000_000_000L)
        val first = filter.filter(withAll)
        assertEquals(21, first.size)

        val withoutIndex = reconstructionOf(points - HandLandmarks.INDEX_TIP, 1_033_000_000L)
        val second = filter.filter(withoutIndex)
        assertNull(second.point(HandLandmarks.INDEX_TIP))
        // The raw reconstruction still has all points except the removed one; nothing was invented.
        assertEquals(20, withoutIndex.validCount)
        assertNull(withoutIndex.point(HandLandmarks.INDEX_TIP))
    }

    @Test
    fun motionAnalyzerComputesVelocitiesFromConsecutiveFrames() {
        val analyzer = MotionAnalyzer()
        val points1 = SyntheticStereo.handPoints(distanceMm = 500.0)
        val points2 = SyntheticStereo.handPoints(distanceMm = 520.0) // +20 mm toward the camera in 40 ms
        val r1 = reconstructionOf(points1, 1_000_000_000L)
        val r2 = reconstructionOf(points2, 1_040_000_000L)
        val angles1 = JointAngleCalculator().compute(r1)
        val angles2 = JointAngleCalculator().compute(r2)

        analyzer.update(r1, angles1)
        val motion = analyzer.update(r2, angles2)
        assertTrue(motion.velocities.isNotEmpty())
        // 20 mm in 40 ms => 500 mm/s along z.
        assertEquals(500.0, motion.speeds[HandLandmarks.WRIST]!!, 1.0)
        assertEquals(5, motion.fingertips.size)
        assertTrue(motion.handSpanMm > 50.0)
        assertTrue(motion.palmWidthMm > 30.0)
        assertNotNull(motion.wristOrientationDeg)
    }

    @Test
    fun motionAnalyzerDoesNotInventVelocityAcrossGaps() {
        val analyzer = MotionAnalyzer()
        val r1 = reconstructionOf(SyntheticStereo.handPoints(distanceMm = 500.0), 1_000_000_000L)
        val r2 = reconstructionOf(SyntheticStereo.handPoints(distanceMm = 520.0), 2_000_000_000L) // 1 s gap
        analyzer.update(r1, emptyList())
        val motion = analyzer.update(r2, emptyList())
        assertEquals(0, motion.velocities.size)
        assertTrue(motion.wristSpeedMmPerSec.isNaN())
    }

    @Test
    fun angularVelocityIsComputedForAvailableJoints() {
        val analyzer = MotionAnalyzer()
        val straight = straightFingerPoints()
        // PIP at (0,-120,30) gives the MCP->PIP bone (0,30,-30); placing the DIP so that the
        // PIP->DIP bone is exactly perpendicular to it makes the PIP flexion change exactly 90°.
        val bent = straight + mapOf(
            HandLandmarks.INDEX_PIP to Vec3(0.0, -120.0, 30.0),
            HandLandmarks.INDEX_DIP to Vec3(0.0, -90.0, 60.0),
            HandLandmarks.INDEX_TIP to Vec3(0.0, -80.0, 90.0),
        )
        val r1 = reconstructionOf(straight, 1_000_000_000L)
        val r2 = reconstructionOf(bent, 1_100_000_000L)
        val a1 = JointAngleCalculator().compute(r1)
        val a2 = JointAngleCalculator().compute(r2)
        analyzer.update(r1, a1)
        val motion = analyzer.update(r2, a2)
        val key = "index.pip"
        assertTrue("missing angular velocity for $key", motion.jointAngularVelocities.containsKey(key))
        // 90 degrees of flexion over 100 ms => 900 deg/s.
        assertEquals(900.0, abs(motion.jointAngularVelocities[key]!!), 1.0)
    }

    private fun reconstructionOf(points: Map<Int, Vec3>, timestampNs: Long): HandReconstruction {
        val landmarks = (0 until HandLandmarks.COUNT).map { index ->
            val p = points[index]
            if (p == null) {
                StereoLandmark.missing(index, LandmarkValidity.TEMPORARILY_MISSING)
            } else {
                StereoLandmark(
                    index = index,
                    state = LandmarkValidity.VALID,
                    point = p,
                    confidence = 0.9,
                    reprojectionPx1 = 0.5,
                    reprojectionPx2 = 0.6,
                    rayAngleDeg = 25.0,
                    confidencePrimary = 0.95,
                    confidenceSecondary = 0.93,
                )
            }
        }
        val frame = buildFrame(points)
        return HandReconstruction(
            primaryTimelineNs = timestampNs,
            secondaryTimelineNs = timestampNs,
            separationNs = 0L,
            syncUncertaintyNs = 1_000_000L,
            reliability = PairReliability.GOOD,
            primary = null,
            secondary = null,
            landmarks = landmarks,
            handFrame = frame,
            notes = emptyList(),
        )
    }

    private fun buildFrame(points: Map<Int, Vec3>): dev.handtrace.core.model.HandFrame? {
        val wrist = points[HandLandmarks.WRIST] ?: return null
        val indexMcp = points[HandLandmarks.INDEX_MCP] ?: return null
        val pinkyMcp = points[HandLandmarks.PINKY_MCP] ?: return null
        val x = (pinkyMcp - indexMcp).normalized()
        val middleMcp = points[HandLandmarks.MIDDLE_MCP] ?: return null
        val z = x.cross(middleMcp - wrist).normalized()
        val y = z.cross(x).normalized()
        return dev.handtrace.core.model.HandFrame(
            originMm = wrist,
            xAxis = x,
            yAxis = y,
            zAxis = z,
            rotation = dev.handtrace.core.math.Mat3.columns(x, y, z),
            supportPoints = 4,
        )
    }
}
