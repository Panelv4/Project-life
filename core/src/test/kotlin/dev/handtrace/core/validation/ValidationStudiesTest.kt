package dev.handtrace.core.validation

import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.recording.FrameRecord
import dev.handtrace.core.recording.Landmark3DRecord
import dev.handtrace.core.recording.JointAngleRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ValidationStudiesTest {

    private fun landmark(id: Int, p: Vec3?, state: String = if (p != null) "VALID" else "OCCLUDED"): Landmark3DRecord =
        Landmark3DRecord(
            id = id,
            name = HandLandmarks.name(id),
            state = state,
            xMm = p?.x,
            yMm = p?.y,
            zMm = p?.z,
            confidence = if (p != null) 0.9 else 0.0,
            reprojectionPx1 = if (p != null) 1.0 else null,
            reprojectionPx2 = if (p != null) 1.2 else null,
        )

    private fun frame(
        index: Long,
        points: Map<Int, Vec3>,
        separationNs: Long = 3_000_000L,
        reliability: String = "GOOD",
        joints: List<JointAngleRecord> = emptyList(),
    ): FrameRecord = FrameRecord(
        frameIndex = index,
        timestampNs = 1_000_000_000L + index * 33_000_000L,
        secondaryTimestampNs = 1_000_000_000L + index * 33_000_000L + separationNs,
        separationNs = separationNs,
        syncUncertaintyNs = 1_000_000L,
        reliability = reliability,
        landmarks = (0 until 21).map { id -> landmark(id, points[id]) },
        joints = joints,
        validLandmarkCount = points.size,
    )

    @Test
    fun staticStabilityMeasuresSpread() {
        val random = Random(1)
        val base = 500.0
        val frames = (0 until 30).map { i ->
            val points = (0 until 21).associateWith { id ->
                Vec3(
                    10.0 + id * 3.0 + random.nextDouble(-0.5, 0.5),
                    -20.0 - id * 2.0 + random.nextDouble(-0.5, 0.5),
                    base + random.nextDouble(-0.5, 0.5),
                )
            }
            frame(i.toLong(), points)
        }
        val report = ValidationStudies.staticStability(frames)
        assertEquals(30, report.frames)
        assertEquals(21, report.perLandmark.count { it.samples == 30 })
        // Uniform noise of width 1 mm has a standard deviation of ~0.29 mm per axis.
        assertTrue("mean sigma ${report.meanStdMm}", report.meanStdMm in 0.3..1.2)
        assertTrue(report.meanValidLandmarksPerFrame in 20.9..21.1)
        assertTrue(report.summary().startsWith("A."))
    }

    @Test
    fun knownDistancesCompareAgainstReferences() {
        // Reconstructed wrist-index tip distance is 100 mm; the reference says 104 mm.
        val points = mapOf(
            HandLandmarks.WRIST to Vec3(0.0, 0.0, 500.0),
            HandLandmarks.INDEX_TIP to Vec3(0.0, -100.0, 500.0),
        )
        val frames = listOf(frame(0, points))
        val report = ValidationStudies.knownDistances(
            listOf(Triple(HandLandmarks.WRIST, HandLandmarks.INDEX_TIP, 104.0)),
            frames,
        )
        assertEquals(1, report.samples)
        assertEquals(100.0, report.checks.first().reconstructedMm, 1e-9)
        assertEquals(-4.0, report.checks.first().errorMm, 1e-9)
        assertEquals(-3.846, report.checks.first().relativeErrorPercent, 0.01)
        assertEquals(4.0, report.meanAbsoluteErrorMm, 1e-9)
    }

    @Test
    fun articulationCollectsRanges() {
        val joints = listOf(
            JointAngleRecord("index", "pip", HandLandmarks.INDEX_PIP, 10.0, true, "FLEXION"),
            JointAngleRecord("index", "pip", HandLandmarks.INDEX_PIP, 70.0, true, "FLEXION"),
            JointAngleRecord("index", "pip", HandLandmarks.INDEX_PIP, null, false, "FLEXION"),
        )
        val frames = listOf(frame(0, SyntheticPoints.hand(), joints = joints))
        val report = ValidationStudies.articulation(frames)
        val pip = report.joints.first { it.joint == "index.pip" }
        assertEquals(10.0, pip.minDeg, 1e-9)
        assertEquals(70.0, pip.maxDeg, 1e-9)
        assertEquals(60.0, pip.rangeDeg, 1e-9)
        assertEquals(2, pip.samples)
    }

    @Test
    fun rotationConsistencyUsesRigidPalmDistances() {
        val base = SyntheticPoints.hand()
        val random = Random(9)
        val frames = (0 until 10).map { i ->
            val points = base.mapValues { (_, p) -> p + Vec3(random.nextDouble(-0.2, 0.2), random.nextDouble(-0.2, 0.2), random.nextDouble(-0.2, 0.2)) }
            frame(i.toLong(), points)
        }
        val report = ValidationStudies.rotationConsistency(frames)
        assertFalse(report.rigidity.isEmpty())
        assertTrue("CV ${report.meanCoefficientOfVariation}", report.meanCoefficientOfVariation < 0.02)
        assertTrue(report.summary().startsWith("D."))
    }

    @Test
    fun repeatabilityIsZeroForIdenticalRuns() {
        val trajectory = (0 until 20).map { Vec3(it * 5.0, 0.0, 500.0) }
        val report = ValidationStudies.repeatability(listOf(trajectory, trajectory, trajectory))
        assertEquals(3, report.repetitions)
        assertEquals(0.0, report.meanDeviationMm, 1e-9)
        assertEquals(0.0, report.maxDeviationMm, 1e-9)
        assertEquals(95.0, report.meanTrajectoryLengthMm, 1e-9)
    }

    @Test
    fun repeatabilityDetectsScatter() {
        val a = (0 until 20).map { Vec3(it * 5.0, 0.0, 500.0) }
        val b = (0 until 20).map { Vec3(it * 5.0, 3.0, 500.0) }
        val report = ValidationStudies.repeatability(listOf(a, b))
        assertEquals(2, report.repetitions)
        // Trajectories differ by 3 mm perpendicular to their direction.
        assertTrue("mean deviation ${report.meanDeviationMm}", report.meanDeviationMm in 1.0..3.0)
        assertEquals(2, report.perRepetitionRmsMm.size)
    }

    @Test
    fun repeatabilityNeedsTwoRuns() {
        val report = ValidationStudies.repeatability(listOf(listOf(Vec3.ZERO)))
        assertEquals(0, report.normalizedSamples)
        assertTrue(report.summary().contains("at least two"))
    }

    @Test
    fun occlusionDetectionRateIsMeasured() {
        val points = SyntheticPoints.hand()
        // Frame 1 hides landmarks 4 and 8; the reconstruction correctly omitted them.
        val partial = points - 4 - 8
        val frames = listOf(frame(0, points), frame(1, partial), frame(2, points))
        val report = ValidationStudies.occlusion(
            frames,
            mapOf(0L to emptySet(), 1L to setOf(4, 8)),
        )
        assertEquals(1, report.annotatedFrames)
        assertEquals(2, report.expectedOccludedLandmarks)
        assertEquals(2, report.correctlyNonMetric)
        assertEquals(0, report.incorrectlyMetric)
        assertEquals(1.0, report.detectionRate, 1e-9)
    }

    @Test
    fun occlusionDetectsFabricatedMeasurements() {
        val points = SyntheticPoints.hand()
        val frames = listOf(frame(0, points)) // landmark 4 IS reported as a measurement
        val report = ValidationStudies.occlusion(frames, mapOf(0L to setOf(4)))
        assertEquals(1, report.incorrectlyMetric)
        assertEquals(0.0, report.detectionRate, 1e-9)
        assertEquals(1.0, report.falseMeasurementRate, 1e-9)
    }

    @Test
    fun separationImpactBinsFrames() {
        val points = SyntheticPoints.hand()
        val frames = listOf(
            frame(0, points, separationNs = 1_000_000L, reliability = "GOOD"),
            frame(1, points, separationNs = 3_000_000L, reliability = "GOOD"),
            frame(2, points, separationNs = 15_000_000L, reliability = "UNRELIABLE"),
            frame(3, points, separationNs = 16_500_000L, reliability = "UNRELIABLE"),
        )
        val report = ValidationStudies.separationImpact(frames, binWidthMs = 5.0)
        assertEquals(4, report.frames)
        assertTrue(report.bins.size >= 3)
        val firstBin = report.bins.first()
        assertEquals(1.0, firstBin.reliableFraction, 1e-9)
        val lastBin = report.bins.last()
        assertEquals(0.0, lastBin.reliableFraction, 1e-9)
        assertTrue(report.summary().startsWith("G."))
    }

    @Test
    fun fullReportCoversAllExperiments() {
        val points = SyntheticPoints.hand()
        val lines = ValidationStudies.fullReport(
            frames = listOf(frame(0, points), frame(1, points)),
        )
        assertEquals(7, lines.size)
        assertTrue(lines[0].startsWith("A."))
        assertTrue(lines[6].startsWith("G."))
    }

    @Test
    fun resampleTrajectoryNormalisesLength() {
        val trajectory = (0 until 5).map { Vec3(it.toDouble(), 0.0, 0.0) }
        val resampled = ValidationStudies.resampleTrajectory(trajectory, 9)
        assertEquals(9, resampled.size)
        assertEquals(0.0, resampled.first().x, 1e-9)
        assertEquals(4.0, resampled.last().x, 1e-9)
        assertEquals(2.0, resampled[4].x, 1e-9)
    }

    @Test
    fun trajectoryOfLandmarkSkipsGaps() {
        val points = SyntheticPoints.hand()
        val frames = listOf(frame(0, points), frame(1, points - 8), frame(2, points))
        val trajectory = ValidationStudies.trajectory(frames, 8)
        assertEquals(2, trajectory.size)
    }

    private object SyntheticPoints {
        fun hand(): Map<Int, Vec3> = dev.handtrace.core.synthetic.SyntheticStereo.handPoints(distanceMm = 500.0)
    }
}
