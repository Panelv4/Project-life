package dev.handtrace.core.calibration

import dev.handtrace.core.math.Rotation
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.synthetic.SyntheticStereo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CalibrationTest {

    @Test
    fun checkerboardObjectPointsFollowOpenCvOrder() {
        val target = CheckerboardTarget(columns = 9, rows = 6, squareSizeMm = 25.0)
        assertEquals(54, target.cornerCount)
        val points = target.objectPoints()
        assertEquals(54, points.size)
        assertEquals(Vec3(0.0, 0.0, 0.0), points[0])
        assertEquals(Vec3(200.0, 0.0, 0.0), points[8])
        assertEquals(Vec3(0.0, 25.0, 0.0), points[9])
        assertEquals(Vec3(200.0, 125.0, 0.0), points[53])
        assertTrue(target.isValid())
        assertFalse(CheckerboardTarget(columns = 2, rows = 2).isValid())
        assertFalse(CheckerboardTarget(columns = 9, rows = 6, squareSizeMm = 0.0).isValid())
    }

    @Test
    fun syntheticBundleIsGeometricallyConsistent() {
        val rig = SyntheticStereo.rig(
            secondaryTranslationMm = Vec3(250.0, 12.0, -8.0),
            secondaryRotationVectorDeg = Vec3(1.0, -9.0, 2.0),
        )
        val geometry = StereoGeometry(rig.bundle)
        assertEquals(0.0, geometry.rotationError(), 1e-12)
        assertEquals(rig.secondaryPose.translation.norm(), geometry.baselineMm, 1e-9)
        assertEquals(9.0, geometry.relativeRotationDeg(), 0.5)
        assertTrue(geometry.depthUncertaintyForDepth(500.0, 1.0).isFinite())
        // Depth uncertainty grows with the square of the distance.
        val near = geometry.depthUncertaintyForDepth(300.0)
        val far = geometry.depthUncertaintyForDepth(600.0)
        assertTrue(far > near * 3.5)
    }

    @Test
    fun bundleIdIsStableAndSensitive() {
        val rig = SyntheticStereo.rig()
        val id1 = rig.bundle.id
        val sameId = CalibrationBundle.computeId(rig.bundle.primary, rig.bundle.secondary, rig.bundle.extrinsics)
        assertEquals(id1, sameId)

        val changedExtrinsics = rig.bundle.extrinsics.copy(translationMm = listOf(300.0, 0.0, 5.0), baselineMm = 300.04)
        val id2 = CalibrationBundle.computeId(rig.bundle.primary, rig.bundle.secondary, changedExtrinsics)
        assertNotEquals(id1, id2)

        val changedPrimary = rig.bundle.primary.copy(fx = rig.bundle.primary.fx + 1.0)
        val id3 = CalibrationBundle.computeId(changedPrimary, rig.bundle.secondary, rig.bundle.extrinsics)
        assertNotEquals(id1, id3)
    }

    @Test
    fun calibrationSerialisationRoundTrip() {
        val rig = SyntheticStereo.rig(secondaryTranslationMm = Vec3(200.0, 0.0, 0.0))
        val json = kotlinx.serialization.json.Json { prettyPrint = true; encodeDefaults = true }
        val text = json.encodeToString(CalibrationBundle.serializer(), rig.bundle)
        val restored = json.decodeFromString(CalibrationBundle.serializer(), text)
        assertEquals(rig.bundle.id, restored.id)
        assertEquals(rig.bundle.primary.fx, restored.primary.fx, 1e-12)
        val restoredGeometry = StereoGeometry(restored)
        assertEquals(0.0, Rotation.orthonormalityError(restoredGeometry.secondaryPose.rotation), 1e-9)
        assertEquals(200.0, restoredGeometry.baselineMm, 1e-9)
    }

    @Test
    fun configurationChangeIsDetected() {
        val rig = SyntheticStereo.rig()
        val bundle = rig.bundle
        assertTrue(
            bundle.matchesConfiguration(
                "synthetic:primary", 1280, 720, 0, "synthetic:secondary", 1280, 720, 0,
            ),
        )
        val warnings = bundle.configurationWarnings(
            primaryCameraId = "synthetic:primary",
            primaryWidth = 640,
            primaryHeight = 480,
            primaryRotation = 90,
            secondaryCameraId = "other-camera",
            secondaryWidth = 1280,
            secondaryHeight = 720,
            secondaryRotation = 0,
        )
        assertEquals(3, warnings.size)
        assertTrue(warnings.any { it.contains("resolution changed") })
        assertTrue(warnings.any { it.contains("rotation changed") })
        assertTrue(warnings.any { it.contains("Secondary camera changed") })
    }

    @Test
    fun validatorAcceptsGoodCalibration() {
        val rig = SyntheticStereo.rig()
        val bundle = rig.bundle.copy(
            primary = rig.bundle.primary.copy(rmsReprojectionPx = 0.35, viewCount = 16),
            secondary = rig.bundle.secondary.copy(rmsReprojectionPx = 0.42, viewCount = 14),
            extrinsics = rig.bundle.extrinsics.copy(rmsReprojectionPx = 0.55, pairCount = 14),
        )
        val report = CalibrationValidator.validateStereo(bundle)
        assertFalse(report.hasErrors)
        assertTrue(report.usable)
        assertEquals(QualityGrade.GOOD, report.grade)
        assertTrue(report.baselineMm > 100.0)
    }

    @Test
    fun validatorRejectsTooFewViewsAndPairs() {
        val rig = SyntheticStereo.rig()
        val bad = rig.bundle.copy(
            primary = rig.bundle.primary.copy(rmsReprojectionPx = 0.4, viewCount = 3),
            secondary = rig.bundle.secondary.copy(rmsReprojectionPx = 0.4, viewCount = 5),
            extrinsics = rig.bundle.extrinsics.copy(rmsReprojectionPx = 0.4, pairCount = 2),
        )
        val report = CalibrationValidator.validateStereo(bad)
        assertTrue(report.hasErrors)
        assertFalse(report.usable)
        assertTrue(report.issues.any { it.code == "too_few_pairs" })
    }

    @Test
    fun validatorFlagsHighReprojectionError() {
        val rig = SyntheticStereo.rig()
        val bad = rig.bundle.copy(
            primary = rig.bundle.primary.copy(rmsReprojectionPx = 6.0, viewCount = 15),
            secondary = rig.bundle.secondary.copy(rmsReprojectionPx = 5.0, viewCount = 15),
            extrinsics = rig.bundle.extrinsics.copy(rmsReprojectionPx = 7.0, pairCount = 15),
        )
        val report = CalibrationValidator.validateStereo(bad)
        assertTrue(report.hasErrors)
        assertEquals(QualityGrade.UNUSABLE, report.grade)
        assertTrue(report.issues.any { it.code == "stereo_rms" })
    }

    @Test
    fun validatorFlagsTinyBaseline() {
        val rig = SyntheticStereo.rig(secondaryTranslationMm = Vec3(15.0, 0.0, 0.0))
        val bundle = rig.bundle.copy(
            primary = rig.bundle.primary.copy(rmsReprojectionPx = 0.4, viewCount = 15),
            secondary = rig.bundle.secondary.copy(rmsReprojectionPx = 0.4, viewCount = 15),
            extrinsics = rig.bundle.extrinsics.copy(rmsReprojectionPx = 0.4, pairCount = 15),
        )
        val report = CalibrationValidator.validateStereo(bundle)
        assertTrue(report.hasErrors)
        assertTrue(report.issues.any { it.code == "baseline_too_small" })
    }

    @Test
    fun intrinsicValidationExplainsWhenMoreViewsAreNeeded() {
        val rig = SyntheticStereo.rig()
        val intrinsic = rig.bundle.primary.copy(rmsReprojectionPx = 0.35, viewCount = 4)
        val report = CalibrationValidator.validateIntrinsic(intrinsic)
        assertTrue(report.needsMoreViews)
        assertTrue(report.issues.any { it.code == "too_few_views" })
        assertTrue(report.issues.first { it.code == "too_few_views" }.remediation.isNotBlank())

        val good = rig.bundle.primary.copy(rmsReprojectionPx = 0.3, viewCount = 16)
        val goodReport = CalibrationValidator.validateIntrinsic(good)
        assertTrue(goodReport.usable)
        assertFalse(goodReport.needsMoreViews)
        assertEquals(QualityGrade.EXCELLENT, goodReport.grade)
    }

    @Test
    fun sessionStateGuidesTheUser() {
        val empty = CalibrationSessionState()
        assertFalse(empty.intrinsicReady)
        assertTrue(empty.guidance().any { it.contains("Primary") })
        val ready = CalibrationSessionState(primaryViews = 12, secondaryViews = 10, stereoPairs = 8)
        assertTrue(ready.stereoReady)
        assertTrue(ready.guidance().any { it.contains("Enough observations") })
    }

    @Test
    fun distortionMagnitudeIsReported() {
        val rig = SyntheticStereo.rig(
            primaryDistortion = dev.handtrace.core.geometry.LensDistortion(k1 = -0.3, k2 = 0.1),
        )
        val mean = rig.bundle.primaryModel.meanDistortionPixels()
        assertTrue("expected non-zero distortion magnitude, got $mean", abs(mean) > 1.0)
    }
}
