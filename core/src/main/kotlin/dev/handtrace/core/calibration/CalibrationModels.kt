package dev.handtrace.core.calibration

import dev.handtrace.core.geometry.CameraIntrinsics
import dev.handtrace.core.geometry.CameraModel
import dev.handtrace.core.geometry.CameraPose
import dev.handtrace.core.geometry.LensDistortion
import dev.handtrace.core.math.Mat3
import dev.handtrace.core.math.ProjectionMatrix
import dev.handtrace.core.math.Vec2
import dev.handtrace.core.math.Vec3
import kotlinx.serialization.Serializable
import kotlin.math.abs

/** Physical checkerboard target used for calibration. */
@Serializable
data class CheckerboardTarget(
    /** Number of inner corners along the horizontal board axis (OpenCV patternSize.width). */
    val columns: Int = 9,
    /** Number of inner corners along the vertical board axis (OpenCV patternSize.height). */
    val rows: Int = 6,
    /** Physical size of one square edge, millimetres. This sets the metric scale of the rig. */
    val squareSizeMm: Double = 25.0,
) {
    val cornerCount: Int get() = columns * rows

    /** Board-frame object points, row-major, matching OpenCV's corner ordering. */
    fun objectPoints(): List<Vec3> {
        val pts = ArrayList<Vec3>(cornerCount)
        for (r in 0 until rows) {
            for (c in 0 until columns) {
                pts.add(Vec3(c * squareSizeMm, r * squareSizeMm, 0.0))
            }
        }
        return pts
    }

    fun isValid(): Boolean = columns >= 4 && rows >= 3 && columns * rows <= 400 && squareSizeMm > 0.0

    companion object {
        val DEFAULT = CheckerboardTarget()
    }
}

/** Detected pixel coordinates of the checkerboard corners in one camera frame. */
@Serializable
data class CheckerboardObservation(
    val deviceId: String,
    val frameId: Long,
    /** Capture timestamp on the capturing device's clock (nanoseconds). */
    val captureTimestampNs: Long,
    val imageWidth: Int,
    val imageHeight: Int,
    val rotationDegrees: Int,
    /** Corner pixel coordinates in analysis-image space, row-major. */
    val corners: List<CornerPx>,
    /** Board pose estimated locally by the capture device (rotation vector, board -> camera). */
    val rvec: List<Double>? = null,
    val tvec: List<Double>? = null,
) {
    val cornerCount: Int get() = corners.size
}

@Serializable
data class CornerPx(val x: Double, val y: Double) {
    fun toVec2(): Vec2 = Vec2(x, y)
}

/** Intrinsic calibration of a single physical camera. */
@Serializable
data class IntrinsicCalibrationData(
    val deviceId: String,
    /** Human readable camera label, e.g. "back (0)" — recorded so a rig change is detectable. */
    val cameraLabel: String,
    val cameraId: String,
    val imageWidth: Int,
    val imageHeight: Int,
    val rotationDegrees: Int,
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    val skew: Double = 0.0,
    val k1: Double = 0.0,
    val k2: Double = 0.0,
    val p1: Double = 0.0,
    val p2: Double = 0.0,
    val k3: Double = 0.0,
    /** RMS reprojection error of the calibration (pixels). */
    val rmsReprojectionPx: Double,
    /** Number of board views used. */
    val viewCount: Int,
    val target: CheckerboardTarget,
    val calibratedAtEpochMs: Long,
) {
    fun intrinsics(): CameraIntrinsics =
        CameraIntrinsics(fx = fx, fy = fy, cx = cx, cy = cy, imageWidth = imageWidth, imageHeight = imageHeight, skew = skew)

    fun distortion(): LensDistortion = LensDistortion(k1 = k1, k2 = k2, p1 = p1, p2 = p2, k3 = k3)

    fun cameraModel(): CameraModel = CameraModel(intrinsics(), distortion())
}

/** Relative stereo geometry: maps primary camera coordinates to secondary camera coordinates. */
@Serializable
data class StereoExtrinsicsData(
    /** Rotation (row-major, 9 values) of the transform X_secondary = R * X_primary + t. */
    val rotationRowMajor: List<Double>,
    /** Translation in millimetres. */
    val translationMm: List<Double>,
    /** RMS stereo reprojection error from `stereoCalibrate` (pixels). */
    val rmsReprojectionPx: Double,
    /** Number of simultaneous board pairs used. */
    val pairCount: Int,
    /** Baseline length in millimetres (|t|). */
    val baselineMm: Double,
    val calibratedAtEpochMs: Long,
) {
    init {
        require(rotationRowMajor.size == 9) { "rotation must have 9 elements" }
        require(translationMm.size == 3) { "translation must have 3 elements" }
    }

    fun rotation(): Mat3 = Mat3.fromList(rotationRowMajor)
    fun translation(): Vec3 = Vec3.of(translationMm)
}

/** Rectification output from OpenCV's `stereoRectify`, kept for diagnostics/reprojection checks. */
@Serializable
data class RectificationParams(
    val r1RowMajor: List<Double>,
    val r2RowMajor: List<Double>,
    val p1RowMajor: List<Double>,
    val p2RowMajor: List<Double>,
    val qRowMajor: List<Double>,
    val alpha: Double = -1.0,
)

/**
 * Everything needed to convert pairs of 2D observations into metric 3D points, plus the
 * provenance required to know whether those numbers may be trusted.
 */
@Serializable
data class CalibrationBundle(
    val schemaVersion: Int = SCHEMA_VERSION,
    val id: String,
    val createdAtEpochMs: Long,
    val appVersion: String,
    val primaryDeviceId: String,
    val secondaryDeviceId: String,
    val target: CheckerboardTarget,
    val primary: IntrinsicCalibrationData,
    val secondary: IntrinsicCalibrationData,
    val extrinsics: StereoExtrinsicsData,
    val rectification: RectificationParams? = null,
    val notes: List<String> = emptyList(),
) {
    val primaryModel: CameraModel get() = primary.cameraModel()
    val secondaryModel: CameraModel get() = secondary.cameraModel()

    /** Stereo world frame = primary camera optical frame, so the primary pose is the identity. */
    val primaryPose: CameraPose get() = CameraPose.IDENTITY
    val secondaryPose: CameraPose get() = CameraPose(extrinsics.rotation(), extrinsics.translation())

    val projectionPrimary: ProjectionMatrix
        get() = ProjectionMatrix.fromPose(primary.intrinsics().matrix, Mat3.identity(), Vec3.ZERO)

    val projectionSecondary: ProjectionMatrix
        get() = ProjectionMatrix.fromPose(
            secondary.intrinsics().matrix,
            secondaryPose.rotation,
            secondaryPose.translation,
        )

    val baselineMm: Double get() = extrinsics.baselineMm

    /** Camera configuration fingerprint — a change here invalidates the calibration. */
    fun configurationFingerprint(): String = buildString {
        append(primary.cameraId).append('|').append(primary.imageWidth).append('x').append(primary.imageHeight)
        append('@').append(primary.rotationDegrees)
        append("||")
        append(secondary.cameraId).append('|').append(secondary.imageWidth).append('x').append(secondary.imageHeight)
        append('@').append(secondary.rotationDegrees)
    }

    /** True when the live camera configuration still matches what was calibrated. */
    fun matchesConfiguration(
        primaryCameraId: String,
        primaryWidth: Int,
        primaryHeight: Int,
        primaryRotation: Int,
        secondaryCameraId: String,
        secondaryWidth: Int,
        secondaryHeight: Int,
        secondaryRotation: Int,
    ): Boolean =
        primary.cameraId == primaryCameraId &&
            primary.imageWidth == primaryWidth &&
            primary.imageHeight == primaryHeight &&
            primary.rotationDegrees == primaryRotation &&
            secondary.cameraId == secondaryCameraId &&
            secondary.imageWidth == secondaryWidth &&
            secondary.imageHeight == secondaryHeight &&
            secondary.rotationDegrees == secondaryRotation

    fun configurationWarnings(
        primaryCameraId: String,
        primaryWidth: Int,
        primaryHeight: Int,
        primaryRotation: Int,
        secondaryCameraId: String,
        secondaryWidth: Int,
        secondaryHeight: Int,
        secondaryRotation: Int,
    ): List<String> {
        val out = ArrayList<String>()
        if (primary.cameraId != primaryCameraId) out.add("Primary camera changed (calibrated ${primary.cameraId}, now $primaryCameraId) — recalibrate.")
        if (secondary.cameraId != secondaryCameraId) out.add("Secondary camera changed (calibrated ${secondary.cameraId}, now $secondaryCameraId) — recalibrate.")
        if (primary.imageWidth != primaryWidth || primary.imageHeight != primaryHeight) {
            out.add("Primary resolution changed (${primary.imageWidth}x${primary.imageHeight} -> ${primaryWidth}x$primaryHeight) — intrinsic parameters are invalid.")
        }
        if (secondary.imageWidth != secondaryWidth || secondary.imageHeight != secondaryHeight) {
            out.add("Secondary resolution changed (${secondary.imageWidth}x${secondary.imageHeight} -> ${secondaryWidth}x$secondaryHeight) — intrinsic parameters are invalid.")
        }
        if (primary.rotationDegrees != primaryRotation) out.add("Primary rotation changed (${primary.rotationDegrees} -> $primaryRotation) — recalibrate.")
        if (secondary.rotationDegrees != secondaryRotation) out.add("Secondary rotation changed (${secondary.rotationDegrees} -> $secondaryRotation) — recalibrate.")
        return out
    }

    companion object {
        const val SCHEMA_VERSION = 1

        /**
         * Stable identity for a calibration: derived from the calibrated numbers themselves, so
         * datasets can be traced back to the exact calibration used to produce them.
         */
        fun computeId(
            primary: IntrinsicCalibrationData,
            secondary: IntrinsicCalibrationData,
            extrinsics: StereoExtrinsicsData,
        ): String {
            val canonical = buildString {
                append(primary.deviceId).append(primary.cameraId).append(primary.imageWidth).append('x').append(primary.imageHeight)
                append(String.format("%.9f,%.9f,%.9f,%.9f", primary.fx, primary.fy, primary.cx, primary.cy))
                append(String.format("%.6f,%.6f,%.6f,%.6f,%.6f", primary.k1, primary.k2, primary.p1, primary.p2, primary.k3))
                append(secondary.deviceId).append(secondary.cameraId).append(secondary.imageWidth).append('x').append(secondary.imageHeight)
                append(String.format("%.9f,%.9f,%.9f,%.9f", secondary.fx, secondary.fy, secondary.cx, secondary.cy))
                append(String.format("%.6f,%.6f,%.6f,%.6f,%.6f", secondary.k1, secondary.k2, secondary.p1, secondary.p2, secondary.k3))
                append(extrinsics.rotationRowMajor.joinToString(",") { String.format("%.8f", it) })
                append(extrinsics.translationMm.joinToString(",") { String.format("%.6f", it) })
            }
            return sha256Hex(canonical).take(16)
        }

        private fun sha256Hex(text: String): String {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val digest = md.digest(text.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) sb.append(String.format("%02x", b))
            return sb.toString()
        }
    }
}

/**
 * Runtime stereo geometry: builds projection matrices, the fundamental matrix and the valid
 * working volume from a [CalibrationBundle].
 */
class StereoGeometry(val bundle: CalibrationBundle) {

    val primary: CameraModel = bundle.primaryModel
    val secondary: CameraModel = bundle.secondaryModel
    val primaryPose: CameraPose = CameraPose.IDENTITY
    val secondaryPose: CameraPose = bundle.secondaryPose
    val projectionPrimary: ProjectionMatrix = bundle.projectionPrimary
    val projectionSecondary: ProjectionMatrix = bundle.projectionSecondary
    val baselineMm: Double = bundle.baselineMm

    val fundamental: Mat3? = dev.handtrace.core.geometry.Epipolar.fundamental(primary, secondary, secondaryPose)

    /** Converts a distorted pixel in the primary camera to ideal (pinhole) pixel coordinates. */
    fun idealPrimary(pixel: Vec2): Vec2 = primary.undistortPixel(pixel)

    fun idealSecondary(pixel: Vec2): Vec2 = secondary.undistortPixel(pixel)

    /** Rotation orthonormality residual of the calibrated extrinsics (should be ~0). */
    fun rotationError(): Double = dev.handtrace.core.math.Rotation.orthonormalityError(secondaryPose.rotation)

    /** Relative rotation angle between cameras in degrees. */
    fun relativeRotationDeg(): Double {
        val trace = secondaryPose.rotation[0, 0] + secondaryPose.rotation[1, 1] + secondaryPose.rotation[2, 2]
        val cos = ((trace - 1.0) / 2.0).coerceIn(-1.0, 1.0)
        return kotlin.math.acos(cos) * 180.0 / Math.PI
    }

    /** Depth uncertainty (mm) expected for a point at [depthMm] with 1 px of disparity noise. */
    fun depthUncertaintyForDepth(depthMm: Double, disparityNoisePx: Double = 1.0): Double {
        val f = 0.5 * (primary.intrinsics.fx + secondary.intrinsics.fx)
        if (abs(baselineMm) < 1e-6 || f < 1e-6) return Double.NaN
        return depthMm * depthMm * disparityNoisePx / (f * baselineMm)
    }
}
