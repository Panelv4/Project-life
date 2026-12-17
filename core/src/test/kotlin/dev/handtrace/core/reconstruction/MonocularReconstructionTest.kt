package dev.handtrace.core.reconstruction

import dev.handtrace.core.geometry.CameraIntrinsics
import dev.handtrace.core.geometry.CameraModel
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.Handedness
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.LandmarkObservation
import dev.handtrace.core.model.LandmarkValidity
import dev.handtrace.core.model.PairReliability
import dev.handtrace.core.model.ReconstructionMode
import dev.handtrace.core.model.TimestampSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * The monocular path is the one place in HandTrace where a coordinate is *estimated* rather than
 * measured, so these tests pin down both what it gets right and — deliberately — how it fails.
 */
class MonocularReconstructionTest {

    private val width = 1280
    private val height = 720
    private val intrinsics = CameraIntrinsics(fx = 900.0, fy = 900.0, cx = 640.0, cy = 360.0, imageWidth = width, imageHeight = height)
    private val camera = CameraModel(intrinsics)

    /** A right hand, palm facing the camera, at [depthMm]; +x right, +y down in the camera frame. */
    private fun handModel(depthMm: Double, palmWidthMm: Double = 85.0, palmLengthMm: Double = 95.0): Map<Int, Vec3> {
        val half = palmWidthMm / 2.0
        val points = HashMap<Int, Vec3>()
        points[HandLandmarks.WRIST] = Vec3(0.0, palmLengthMm, depthMm)
        points[HandLandmarks.INDEX_MCP] = Vec3(-half, 0.0, depthMm)
        points[HandLandmarks.MIDDLE_MCP] = Vec3(0.0, 0.0, depthMm)
        points[HandLandmarks.PINKY_MCP] = Vec3(half, 0.0, depthMm)
        // Fingers pointing away from the wrist (up in the image): the fingertips matter to the interaction
        // layer even though they do not take part in the scale estimate.
        val fingerOffsets = listOf(
            HandLandmarks.THUMB_CMC to Vec3(-half * 0.9, -6.0, depthMm),
            HandLandmarks.THUMB_MCP to Vec3(-half * 1.1, -22.0, depthMm),
            HandLandmarks.THUMB_IP to Vec3(-half * 1.2, -38.0, depthMm),
            HandLandmarks.THUMB_TIP to Vec3(-half * 1.3, -54.0, depthMm),
            HandLandmarks.INDEX_PIP to Vec3(-half * 0.55, -40.0, depthMm),
            HandLandmarks.INDEX_DIP to Vec3(-half * 0.6, -56.0, depthMm),
            HandLandmarks.INDEX_TIP to Vec3(-half * 0.62, -72.0, depthMm),
            HandLandmarks.MIDDLE_PIP to Vec3(0.0, -44.0, depthMm),
            HandLandmarks.MIDDLE_DIP to Vec3(0.0, -60.0, depthMm),
            HandLandmarks.MIDDLE_TIP to Vec3(0.0, -76.0, depthMm),
            HandLandmarks.RING_MCP to Vec3(half * 0.5, 2.0, depthMm),
            HandLandmarks.RING_PIP to Vec3(half * 0.55, -38.0, depthMm),
            HandLandmarks.RING_DIP to Vec3(half * 0.58, -54.0, depthMm),
            HandLandmarks.RING_TIP to Vec3(half * 0.6, -70.0, depthMm),
            HandLandmarks.PINKY_PIP to Vec3(half * 0.95, -34.0, depthMm),
            HandLandmarks.PINKY_DIP to Vec3(half * 0.98, -48.0, depthMm),
            HandLandmarks.PINKY_TIP to Vec3(half, -62.0, depthMm),
        )
        points.putAll(fingerOffsets)
        return points
    }

    private fun observe(
        points: Map<Int, Vec3>,
        confidence: Double = 0.9,
        frameId: Long = 1L,
        timestampNs: Long = 1_000_000_000L,
    ): HandObservation {
        val landmarks = (0 until HandLandmarks.COUNT).map { index ->
            val point = points[index]
            if (point == null) {
                LandmarkObservation(index, Double.NaN, Double.NaN, 0.0)
            } else {
                LandmarkObservation(
                    index = index,
                    xNorm = (intrinsics.fx * point.x / point.z + intrinsics.cx) / width,
                    yNorm = (intrinsics.fy * point.y / point.z + intrinsics.cy) / height,
                    confidence = confidence,
                )
            }
        }
        return HandObservation(
            deviceId = "tablet",
            frameId = frameId,
            captureTimestampNs = timestampNs,
            timestampSource = TimestampSource.SENSOR_HARDWARE,
            imageWidth = width,
            imageHeight = height,
            rotationDegrees = 0,
            handedness = Handedness.RIGHT,
            handednessScore = 0.95,
            landmarks = landmarks,
        )
    }

    private fun rotateAboutY(points: Map<Int, Vec3>, degrees: Double, pivotZ: Double): Map<Int, Vec3> {
        val a = Math.toRadians(degrees)
        return points.mapValues { (_, p) ->
            val z = p.z - pivotZ
            Vec3(p.x * cos(a) + z * sin(a), p.y, pivotZ - p.x * sin(a) + z * cos(a))
        }
    }

    private fun rotateAboutX(points: Map<Int, Vec3>, degrees: Double, pivotZ: Double): Map<Int, Vec3> {
        val a = Math.toRadians(degrees)
        return points.mapValues { (_, p) ->
            val z = p.z - pivotZ
            Vec3(p.x, p.y * cos(a) - z * sin(a), pivotZ + p.y * sin(a) + z * cos(a))
        }
    }

    @Test
    fun `facing hand at 500 mm is recovered to within a millimetre`() {
        val reconstructor = MonocularReconstructor()
        val result = reconstructor.reconstruct(observe(handModel(500.0)), camera, nowMs = 1_000L)

        assertEquals(ReconstructionMode.MONOCULAR, result.mode)
        assertEquals(PairReliability.NOT_PAIRED, result.reliability)
        assertEquals(500.0, result.estimatedScaleMm, 1.0)
        assertEquals(21, result.validCount)

        val wrist = result.point(HandLandmarks.WRIST)!!
        assertEquals(500.0, wrist.z, 1.5)
        assertEquals(0.0, wrist.x, 0.5)
        assertEquals(95.0, wrist.y, 1.5)

        val middleTip = result.point(HandLandmarks.MIDDLE_TIP)!!
        assertEquals(0.0, middleTip.x, 1.0)
        assertEquals(-76.0, middleTip.y, 2.0)
    }

    @Test
    fun `a wrong palm width scales the whole reconstruction, never just the depth`() {
        // The hand is 10 % smaller than the prior assumes; the reconstruction therefore places it 10 % too
        // far away. Every distance inside the hand is scaled by the same factor, which is why relative
        // motion (a press) survives a wrong prior while absolute position does not.
        val reconstructor = MonocularReconstructor(MonocularPolicy(palmWidthMm = 93.5, palmLengthMm = 104.5))
        val result = reconstructor.reconstruct(observe(handModel(500.0)), camera, nowMs = 1_000L)

        assertEquals(550.0, result.estimatedScaleMm, 3.0)
        val tip = result.point(HandLandmarks.MIDDLE_TIP)!!
        val span = tip.y - result.point(HandLandmarks.WRIST)!!.y
        assertEquals(-188.1, span, 6.0) // 76 + 95 mm, scaled by 1.1
    }

    @Test
    fun `one rotated palm axis does not inflate the depth estimate`() {
        // Rotating about the vertical axis foreshortens the *width* axis only, so the width prior alone would
        // report 41 % too far. The length axis is untouched, and the estimator takes the smaller of the two,
        // which here is the correct one.
        val reconstructor = MonocularReconstructor()
        val rotated = rotateAboutY(handModel(500.0), 45.0, pivotZ = 500.0)
        val result = reconstructor.reconstruct(observe(rotated), camera, nowMs = 1_000L)

        assertTrue(
            "depth ${result.estimatedScaleMm} mm should stay near 500 mm",
            abs(result.estimatedScaleMm - 500.0) / 500.0 < 0.05,
        )
    }

    @Test
    fun `two rotated palm axes inflate the depth estimate`() {
        // Yaw then pitch. One rotation always leaves one palm axis nearly unforeshortened, which is what the
        // smaller-estimate rule exploits; two rotations at once have no such escape hatch. This pose measures
        // +15 % (the other order +26 %, and a grid of yaw/pitch up to 90 deg peaks at +46 % near edge-on —
        // KNOWN_LIMITATIONS §27). The test pins the behaviour instead of pretending it away.
        val reconstructor = MonocularReconstructor()
        val rotated = rotateAboutX(rotateAboutY(handModel(500.0), 45.0, pivotZ = 500.0), 45.0, pivotZ = 500.0)
        val result = reconstructor.reconstruct(observe(rotated), camera, nowMs = 1_000L)

        val error = (result.estimatedScaleMm - 500.0) / 500.0
        assertTrue("expected an inflated depth for a doubly rotated palm, got ${error * 100} %", error > 0.10)
        assertTrue("expected the inflation to stay bounded, got ${error * 100} %", error < 0.30)
        assertTrue(result.notes.any { it.contains("monocular") })
    }

    @Test
    fun `low confidence landmarks produce no measurements`() {
        val reconstructor = MonocularReconstructor()
        val result = reconstructor.reconstruct(observe(handModel(500.0), confidence = 0.1), camera, nowMs = 1_000L)

        assertEquals(0, result.validCount)
        assertFalse(result.hasAnyMeasurement)
        assertEquals(ReconstructionMode.MONOCULAR, result.mode)
        assertTrue(result.notes.any { it.contains("no usable palm span") })
    }

    @Test
    fun `an implausible depth is rejected instead of clamped`() {
        val reconstructor = MonocularReconstructor()
        val result = reconstructor.reconstruct(observe(handModel(3000.0)), camera, nowMs = 1_000L)

        assertEquals(0, result.validCount)
        assertTrue(result.notes.any { it.contains("outside the accepted") })
    }

    @Test
    fun `scale is smoothed between nearby frames and re-acquired after a jump`() {
        val reconstructor = MonocularReconstructor()
        reconstructor.reconstruct(observe(handModel(500.0), frameId = 1), camera, nowMs = 1_000L)
        assertEquals(500.0, reconstructor.scaleMm, 1.0)

        // A 20 % step is inside the re-acquisition threshold: follow it partially, not instantly.
        reconstructor.reconstruct(observe(handModel(600.0), frameId = 2, timestampNs = 1_016_000_000L), camera, nowMs = 1_016L)
        val smoothed = reconstructor.scaleMm
        assertTrue("smoothed scale $smoothed should lag the 600 mm step", smoothed > 500.0 && smoothed < 600.0)
        assertFalse(reconstructor.lastFrameReacquired)

        // An 80 % jump means the old scale is worthless: adopt the new one immediately.
        reconstructor.reconstruct(observe(handModel(900.0), frameId = 3, timestampNs = 1_032_000_000L), camera, nowMs = 1_032L)
        assertEquals(900.0, reconstructor.scaleMm, 1.0)
        assertTrue(reconstructor.lastFrameReacquired)
    }

    @Test
    fun `hand frame is built from estimated points and is right handed`() {
        val reconstructor = MonocularReconstructor()
        val result = reconstructor.reconstruct(observe(handModel(500.0)), camera, nowMs = 1_000L)

        val frame = result.handFrame
        assertNotNull(frame)
        val wrist = result.point(HandLandmarks.WRIST)!!
        assertEquals(0.0, (frame!!.originMm - wrist).norm(), 1e-6)
        assertEquals(1.0, frame.xAxis.norm(), 1e-9)
        assertEquals(1.0, frame.yAxis.norm(), 1e-9)
        assertEquals(1.0, frame.xAxis.cross(frame.yAxis).dot(frame.zAxis), 1e-6)
    }

    @Test
    fun `a frame without the palm landmarks is reported as having no span`() {
        val points = handModel(500.0).filterKeys { it != HandLandmarks.INDEX_MCP && it != HandLandmarks.PINKY_MCP && it != HandLandmarks.MIDDLE_MCP }
        val reconstructor = MonocularReconstructor()
        val result = reconstructor.reconstruct(observe(points), camera, nowMs = 1_000L)

        assertEquals(0, result.validCount)
        assertTrue(result.notes.any { it.contains("no usable palm span") })
    }

    @Test
    fun `reprojection residuals are absent rather than zero`() {
        // A residual measured against the same camera that produced the input is zero by construction and
        // would look like a perfect fit. It is reported as absent instead.
        val reconstructor = MonocularReconstructor()
        val result = reconstructor.reconstruct(observe(handModel(500.0)), camera, nowMs = 1_000L)

        val landmark = result.landmarks.first { it.isMetric }
        assertTrue(landmark.reprojectionPx1.isNaN())
        assertTrue(landmark.reprojectionPx2.isNaN())
        assertTrue(result.meanReprojectionPx.isNaN())
        assertEquals(LandmarkValidity.VALID, landmark.state)
    }
}
