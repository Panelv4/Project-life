package dev.handtrace.core.calibration

import kotlin.math.abs

enum class QualityGrade(val label: String) {
    EXCELLENT("excellent"),
    GOOD("good"),
    ACCEPTABLE("acceptable"),
    POOR("poor"),
    UNUSABLE("unusable"),
    ;

    val order: Int get() = ordinal
}

enum class IssueSeverity { INFO, WARNING, ERROR }

data class CalibrationIssue(
    val severity: IssueSeverity,
    val code: String,
    val message: String,
    val remediation: String = "",
)

/**
 * Calibration quality report. All numbers come from the actual calibration solve; the grades
 * are heuristic thresholds documented in docs/CALIBRATION.md — they are guidance, not a
 * guarantee of metric accuracy.
 */
data class CalibrationReport(
    val grade: QualityGrade,
    val issues: List<CalibrationIssue>,
    val primaryRmsPx: Double,
    val secondaryRmsPx: Double,
    val stereoRmsPx: Double,
    val baselineMm: Double,
    val rotationOrthonormalityError: Double,
    val primaryMeanDistortionPx: Double,
    val secondaryMeanDistortionPx: Double,
    val expectedDepthUncertaintyAt500Mm: Double,
) {
    val hasErrors: Boolean get() = issues.any { it.severity == IssueSeverity.ERROR }
    val hasWarnings: Boolean get() = issues.any { it.severity == IssueSeverity.WARNING }
    val usable: Boolean get() = !hasErrors && grade != QualityGrade.UNUSABLE
}

/** Result of a single-camera intrinsic calibration check. */
data class IntrinsicReport(
    val grade: QualityGrade,
    val issues: List<CalibrationIssue>,
    val rmsPx: Double,
    val viewCount: Int,
    val meanDistortionPx: Double,
    val recommendedViews: Int = CalibrationValidator.RECOMMENDED_INTRINSIC_VIEWS,
) {
    val needsMoreViews: Boolean get() = viewCount < CalibrationValidator.MIN_INTRINSIC_VIEWS
    val usable: Boolean get() = !issues.any { it.severity == IssueSeverity.ERROR }
}

object CalibrationValidator {

    const val MIN_INTRINSIC_VIEWS = 8
    const val RECOMMENDED_INTRINSIC_VIEWS = 15
    const val MIN_STEREO_PAIRS = 6
    const val RECOMMENDED_STEREO_PAIRS = 12

    private fun gradeForRms(rms: Double): QualityGrade = when {
        !rms.isFinite() -> QualityGrade.UNUSABLE
        rms <= 0.5 -> QualityGrade.EXCELLENT
        rms <= 1.0 -> QualityGrade.GOOD
        rms <= 2.0 -> QualityGrade.ACCEPTABLE
        rms <= 4.0 -> QualityGrade.POOR
        else -> QualityGrade.UNUSABLE
    }

    fun validateIntrinsic(data: IntrinsicCalibrationData): IntrinsicReport {
        val issues = ArrayList<CalibrationIssue>()
        val grade = gradeForRms(data.rmsReprojectionPx)
        val meanDistortion = data.cameraModel().meanDistortionPixels()

        if (data.viewCount < MIN_INTRINSIC_VIEWS) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.ERROR,
                    "too_few_views",
                    "Only ${data.viewCount} board views; at least $MIN_INTRINSIC_VIEWS are required.",
                    "Tilt the board into different orientations (30-45 deg) and capture more views across the whole image.",
                ),
            )
        } else if (data.viewCount < RECOMMENDED_INTRINSIC_VIEWS) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.INFO,
                    "few_views",
                    "${data.viewCount} views collected; ${RECOMMENDED_INTRINSIC_VIEWS}+ improves stability.",
                    "Add views with the board near the image corners and at oblique angles.",
                ),
            )
        }

        if (grade == QualityGrade.UNUSABLE) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.ERROR,
                    "high_rms",
                    "Reprojection RMS %.2f px is too high for metric work.".format(data.rmsReprojectionPx),
                    "Recapture with a rigid, flat board, sharp focus (lock focus if possible) and no motion blur.",
                ),
            )
        } else if (grade == QualityGrade.POOR) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.WARNING,
                    "elevated_rms",
                    "Reprojection RMS %.2f px is elevated.".format(data.rmsReprojectionPx),
                    "Consider recapturing; check that the printed square size matches the configured size.",
                ),
            )
        }

        if (abs(data.cx - data.imageWidth / 2.0) > 0.25 * data.imageWidth) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.WARNING,
                    "principal_point_far",
                    "Principal point is far from the image centre; usually a sign of a one-sided capture set.",
                    "Collect views that cover all four image quadrants.",
                ),
            )
        }
        if (data.fx <= 0 || data.fy <= 0) {
            issues.add(CalibrationIssue(IssueSeverity.ERROR, "invalid_focal", "Focal lengths must be positive."))
        }
        if (data.fx > 0 && (data.fx / data.fy > 1.2 || data.fy / data.fx > 1.2)) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.WARNING,
                    "anisotropic_focal",
                    "fx and fy differ by more than 20%; square pixels are expected.",
                    "Recapture; heavy non-square scaling usually indicates a capture or cropping issue.",
                ),
            )
        }
        if (meanDistortion > 0.15 * maxOf(data.imageWidth, data.imageHeight)) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.WARNING,
                    "extreme_distortion",
                    "Distortion model displaces pixels by %.1f px on average; the model may be over-fitting.".format(meanDistortion),
                    "Collect more views spread across the image and avoid a single dominant board orientation.",
                ),
            )
        }

        return IntrinsicReport(
            grade = grade,
            issues = issues,
            rmsPx = data.rmsReprojectionPx,
            viewCount = data.viewCount,
            meanDistortionPx = meanDistortion,
        )
    }

    fun validateStereo(bundle: CalibrationBundle): CalibrationReport {
        val issues = ArrayList<CalibrationIssue>()
        val secondaryPose = bundle.secondaryPose
        val rotationError = dev.handtrace.core.math.Rotation.orthonormalityError(secondaryPose.rotation)
        val geom = StereoGeometry(bundle)
        val baseline = bundle.baselineMm

        val primaryGrade = gradeForRms(bundle.primary.rmsReprojectionPx)
        val secondaryGrade = gradeForRms(bundle.secondary.rmsReprojectionPx)
        val stereoGrade = gradeForRms(bundle.extrinsics.rmsReprojectionPx)
        val grade = listOf(primaryGrade, secondaryGrade, stereoGrade).maxBy { it.order }

        if (bundle.primary.rmsReprojectionPx > 2.0) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.WARNING,
                    "primary_rms",
                    "Primary intrinsic RMS is %.2f px.".format(bundle.primary.rmsReprojectionPx),
                    "Recalibrate the primary camera intrinsics.",
                ),
            )
        }
        if (bundle.secondary.rmsReprojectionPx > 2.0) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.WARNING,
                    "secondary_rms",
                    "Secondary intrinsic RMS is %.2f px.".format(bundle.secondary.rmsReprojectionPx),
                    "Recalibrate the secondary camera intrinsics.",
                ),
            )
        }

        if (bundle.extrinsics.pairCount < MIN_STEREO_PAIRS) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.ERROR,
                    "too_few_pairs",
                    "Only ${bundle.extrinsics.pairCount} simultaneous board pairs; at least $MIN_STEREO_PAIRS are required.",
                    "Hold the board where both cameras see it and capture more pairs (10-20 deg apart in orientation).",
                ),
            )
        } else if (bundle.extrinsics.pairCount < RECOMMENDED_STEREO_PAIRS) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.INFO,
                    "few_pairs",
                    "${bundle.extrinsics.pairCount} pairs collected; $RECOMMENDED_STEREO_PAIRS+ improves the extrinsics.",
                    "Capture pairs at several distances and board orientations.",
                ),
            )
        }

        if (!bundle.extrinsics.rmsReprojectionPx.isFinite() || bundle.extrinsics.rmsReprojectionPx > 4.0) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.ERROR,
                    "stereo_rms",
                    "Stereo reprojection RMS %.2f px is too high to triangulate reliably.".format(bundle.extrinsics.rmsReprojectionPx),
                    "Recalibrate with more simultaneous pairs and confirm the board did not move between the two captures.",
                ),
            )
        } else if (bundle.extrinsics.rmsReprojectionPx > 2.0) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.WARNING,
                    "stereo_rms_high",
                    "Stereo reprojection RMS is %.2f px.".format(bundle.extrinsics.rmsReprojectionPx),
                    "Add pairs; verify timestamp separation of the pairs was small.",
                ),
            )
        }

        if (rotationError > 1e-3) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.ERROR,
                    "rotation_not_orthonormal",
                    "Relative rotation is not orthonormal (residual %.2e).".format(rotationError),
                    "The extrinsics are corrupted; rerun stereo calibration.",
                ),
            )
        }

        if (!baseline.isFinite() || baseline < 30.0) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.ERROR,
                    "baseline_too_small",
                    "Baseline %.1f mm is far too small; depth would be dominated by noise.".format(baseline),
                    "Separate the devices (200-600 mm is a good starting point) and recalibrate.",
                ),
            )
        } else if (baseline < 80.0) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.WARNING,
                    "baseline_small",
                    "Baseline %.0f mm is small; depth uncertainty will be high.".format(baseline),
                    "Increase the device separation and recalibrate.",
                ),
            )
        } else if (baseline > 1500.0) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.WARNING,
                    "baseline_large",
                    "Baseline %.0f mm is large; the two views may differ too much for reliable 2D landmark matching.".format(baseline),
                    "Use 200-800 mm for hand capture.",
                ),
            )
        }

        val depthUncertainty = geom.depthUncertaintyForDepth(500.0, 1.0)
        if (depthUncertainty.isFinite() && depthUncertainty > 30.0) {
            issues.add(
                CalibrationIssue(
                    IssueSeverity.WARNING,
                    "depth_uncertainty",
                    "At 500 mm, 1 px of disparity noise corresponds to %.1f mm of depth error.".format(depthUncertainty),
                    "Increase baseline, improve focus/sharpness, or capture closer.",
                ),
            )
        }

        issues.add(
            CalibrationIssue(
                IssueSeverity.INFO,
                "rig_reminder",
                "The calibration is only valid while both devices stay in exactly the same physical position and orientation.",
                "Any bump, pan, zoom, autofocus oscillation or camera switch invalidates the extrinsics — recalibrate.",
            ),
        )

        return CalibrationReport(
            grade = grade,
            issues = issues,
            primaryRmsPx = bundle.primary.rmsReprojectionPx,
            secondaryRmsPx = bundle.secondary.rmsReprojectionPx,
            stereoRmsPx = bundle.extrinsics.rmsReprojectionPx,
            baselineMm = baseline,
            rotationOrthonormalityError = rotationError,
            primaryMeanDistortionPx = bundle.primaryModel.meanDistortionPixels(),
            secondaryMeanDistortionPx = bundle.secondaryModel.meanDistortionPixels(),
            expectedDepthUncertaintyAt500Mm = depthUncertainty,
        )
    }
}

/** Live progress of a calibration session, used to drive the UI and its guidance text. */
data class CalibrationSessionState(
    val primaryViews: Int = 0,
    val secondaryViews: Int = 0,
    val stereoPairs: Int = 0,
    val lastPrimaryDetectionMs: Long = 0L,
    val lastSecondaryDetectionMs: Long = 0L,
    val lastPairErrorPx: Double = Double.NaN,
    val notes: List<String> = emptyList(),
) {
    val intrinsicReady: Boolean
        get() = primaryViews >= CalibrationValidator.MIN_INTRINSIC_VIEWS &&
            secondaryViews >= CalibrationValidator.MIN_INTRINSIC_VIEWS

    val stereoReady: Boolean get() = intrinsicReady && stereoPairs >= CalibrationValidator.MIN_STEREO_PAIRS

    fun guidance(): List<String> {
        val out = ArrayList<String>()
        if (primaryViews < CalibrationValidator.MIN_INTRINSIC_VIEWS) {
            out.add("Primary (tablet): ${primaryViews}/${CalibrationValidator.MIN_INTRINSIC_VIEWS} intrinsic views — show the board from different angles.")
        }
        if (secondaryViews < CalibrationValidator.MIN_INTRINSIC_VIEWS) {
            out.add("Secondary (phone): ${secondaryViews}/${CalibrationValidator.MIN_INTRINSIC_VIEWS} intrinsic views — show the board from different angles.")
        }
        if (intrinsicReady && stereoPairs < CalibrationValidator.MIN_STEREO_PAIRS) {
            out.add("Stereo: $stereoPairs/${CalibrationValidator.MIN_STEREO_PAIRS} simultaneous pairs — hold the board in the shared field of view.")
        }
        if (stereoReady) out.add("Enough observations collected: you can run intrinsics, then stereo calibration.")
        return out
    }
}
