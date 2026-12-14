package dev.handtrace.app.calibration

import dev.handtrace.core.calibration.CalibrationBundle
import dev.handtrace.core.calibration.CheckerboardObservation
import dev.handtrace.core.calibration.CheckerboardTarget
import dev.handtrace.core.calibration.IntrinsicCalibrationData
import dev.handtrace.core.calibration.RectificationParams
import dev.handtrace.core.calibration.StereoExtrinsicsData
import dev.handtrace.core.math.Vec3
import org.opencv.calib3d.Calib3d
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.MatOfPoint3f
import org.opencv.core.Size
import org.opencv.core.TermCriteria

/**
 * Camera calibration using OpenCV's nonlinear solvers.
 *
 * The mathematics is OpenCV's (Zhang's method for intrinsics, Levenberg-Marquardt bundle adjustment
 * for the stereo extrinsics); HandTrace's contribution is the data collection, the pairing of
 * simultaneous observations and the validation of the result (see CalibrationValidator in :core).
 *
 * All points are in analysis-image pixels, so the parameters are directly usable for the landmark
 * observations produced by the same pipeline.
 */
class CalibrationEngine {

    sealed interface Result<out T> {
        data class Success<T>(val value: T) : Result<T>
        data class Failure(val message: String) : Result<Nothing>
    }

    /** Intrinsic calibration from a set of board views collected by one camera. */
    fun calibrateIntrinsic(
        deviceId: String,
        cameraLabel: String,
        cameraId: String,
        views: List<CheckerboardObservation>,
        target: CheckerboardTarget,
        appVersion: String,
        nowMs: Long,
    ): Result<IntrinsicCalibrationData> {
        if (!OpenCvBootstrap.initialize()) {
            return Result.Failure(OpenCvBootstrap.lastError ?: "OpenCV unavailable")
        }
        if (views.size < MIN_VIEWS) {
            return Result.Failure("at least $MIN_VIEWS board views are required (have ${views.size})")
        }
        val imageWidth = views.first().imageWidth
        val imageHeight = views.first().imageHeight
        if (views.any { it.imageWidth != imageWidth || it.imageHeight != imageHeight }) {
            return Result.Failure("board views were captured at different resolutions — recapture")
        }
        val rotation = views.first().rotationDegrees
        if (views.any { it.rotationDegrees != rotation }) {
            return Result.Failure("board views were captured at different rotations — recapture")
        }

        return try {
            val objectPoints = views.map { toObjectPoints(target) }
            val imagePoints = views.map { toImagePoints(it) }
            val cameraMatrix = Mat.eye(3, 3, CvType.CV_64F)
            val distCoeffs = Mat.zeros(5, 1, CvType.CV_64F)
            val rvecs = ArrayList<Mat>()
            val tvecs = ArrayList<Mat>()
            val criteria = TermCriteria(TermCriteria.EPS + TermCriteria.MAX_ITER, 100, 1e-9)

            val rms = Calib3d.calibrateCamera(
                objectPoints,
                imagePoints,
                Size(imageWidth.toDouble(), imageHeight.toDouble()),
                cameraMatrix,
                distCoeffs,
                rvecs,
                tvecs,
                0, // no constraints: focal lengths, principal point and distortion are all free
                criteria,
            )

            val k = cameraMatrix.doubles()
            val d = distCoeffs.doubles()
            if (k.size < 9 || d.size < 5) return Result.Failure("OpenCV returned an incomplete calibration")

            val data = IntrinsicCalibrationData(
                deviceId = deviceId,
                cameraLabel = cameraLabel,
                cameraId = cameraId,
                imageWidth = imageWidth,
                imageHeight = imageHeight,
                rotationDegrees = rotation,
                fx = k[0], fy = k[4], cx = k[2], cy = k[5], skew = k[1],
                k1 = d[0], k2 = d[1], p1 = d[2], p2 = d[3], k3 = d[4],
                rmsReprojectionPx = rms,
                viewCount = views.size,
                target = target,
                calibratedAtEpochMs = nowMs,
            )
            if (data.fx <= 0 || data.fy <= 0 || !data.fx.isFinite()) {
                Result.Failure("calibration produced invalid focal lengths — recapture with more board views")
            } else {
                Result.Success(data)
            }
        } catch (t: Throwable) {
            Result.Failure("intrinsic calibration failed: ${t.message}")
        }
    }

    /** Stereo extrinsics from simultaneous board observations in both cameras. */
    fun calibrateStereo(
        pairs: List<Pair<CheckerboardObservation, CheckerboardObservation>>,
        target: CheckerboardTarget,
        primaryIntrinsic: IntrinsicCalibrationData,
        secondaryIntrinsic: IntrinsicCalibrationData,
        nowMs: Long,
        alpha: Double = -1.0,
    ): Result<Pair<StereoExtrinsicsData, RectificationParams?>> {
        if (!OpenCvBootstrap.initialize()) {
            return Result.Failure(OpenCvBootstrap.lastError ?: "OpenCV unavailable")
        }
        if (pairs.size < MIN_PAIRS) {
            return Result.Failure("at least $MIN_PAIRS simultaneous board views are required (have ${pairs.size})")
        }
        return try {
            val objectPoints = pairs.map { toObjectPoints(target) }
            val primaryPoints = pairs.map { toImagePoints(it.first) }
            val secondaryPoints = pairs.map { toImagePoints(it.second) }

            val k1 = Mat(3, 3, CvType.CV_64F)
            val d1 = Mat(5, 1, CvType.CV_64F)
            val k2 = Mat(3, 3, CvType.CV_64F)
            val d2 = Mat(5, 1, CvType.CV_64F)
            fillK(k1, primaryIntrinsic)
            fillD(d1, primaryIntrinsic)
            fillK(k2, secondaryIntrinsic)
            fillD(d2, secondaryIntrinsic)

            val r = Mat.eye(3, 3, CvType.CV_64F)
            val t = Mat.zeros(3, 1, CvType.CV_64F)
            val e = Mat.zeros(3, 3, CvType.CV_64F)
            val f = Mat.zeros(3, 3, CvType.CV_64F)
            val criteria = TermCriteria(TermCriteria.EPS + TermCriteria.MAX_ITER, 200, 1e-9)
            val imageSize = Size(primaryIntrinsic.imageWidth.toDouble(), primaryIntrinsic.imageHeight.toDouble())

            val rms = Calib3d.stereoCalibrate(
                objectPoints,
                primaryPoints,
                secondaryPoints,
                k1, d1, k2, d2,
                imageSize,
                r, t, e, f,
                Calib3d.CALIB_FIX_INTRINSIC,
                criteria,
            )

            val rValues = r.doubles()
            val tValues = t.doubles()
            if (rValues.size < 9 || tValues.size < 3) return Result.Failure("OpenCV returned incomplete extrinsics")

            val translation = Vec3(tValues[0], tValues[1], tValues[2])
            val baseline = translation.norm()
            if (baseline < 20.0) {
                return Result.Failure(
                    "estimated baseline is only %.1f mm — the cameras must be separated and see the board from different angles".format(baseline),
                )
            }

            val extrinsics = StereoExtrinsicsData(
                rotationRowMajor = rValues.toList(),
                translationMm = translation.x.let { listOf(it, translation.y, translation.z) },
                rmsReprojectionPx = rms,
                pairCount = pairs.size,
                baselineMm = baseline,
                calibratedAtEpochMs = nowMs,
            )

            val rectification = runCatching {
                val r1 = Mat.eye(3, 3, CvType.CV_64F)
                val r2 = Mat.eye(3, 3, CvType.CV_64F)
                val p1 = Mat.zeros(3, 4, CvType.CV_64F)
                val p2 = Mat.zeros(3, 4, CvType.CV_64F)
                val q = Mat.zeros(4, 4, CvType.CV_64F)
                Calib3d.stereoRectify(
                    k1, d1, k2, d2, imageSize, r, t,
                    r1, r2, p1, p2, q,
                    Calib3d.CALIB_ZERO_DISPARITY,
                    alpha,
                )
                RectificationParams(
                    r1RowMajor = r1.doubles().toList(),
                    r2RowMajor = r2.doubles().toList(),
                    p1RowMajor = p1.doubles().toList(),
                    p2RowMajor = p2.doubles().toList(),
                    qRowMajor = q.doubles().toList(),
                    alpha = alpha,
                )
            }.getOrNull()

            Result.Success(extrinsics to rectification)
        } catch (t: Throwable) {
            Result.Failure("stereo calibration failed: ${t.message}")
        }
    }

    /** Assembles the final bundle, computing the identity used for provenance. */
    fun buildBundle(
        primary: IntrinsicCalibrationData,
        secondary: IntrinsicCalibrationData,
        extrinsics: StereoExtrinsicsData,
        rectification: RectificationParams?,
        target: CheckerboardTarget,
        appVersion: String,
        nowMs: Long,
        notes: List<String> = emptyList(),
    ): CalibrationBundle = CalibrationBundle(
        id = CalibrationBundle.computeId(primary, secondary, extrinsics),
        createdAtEpochMs = nowMs,
        appVersion = appVersion,
        primaryDeviceId = primary.deviceId,
        secondaryDeviceId = secondary.deviceId,
        target = target,
        primary = primary,
        secondary = secondary,
        extrinsics = extrinsics,
        rectification = rectification,
        notes = notes,
    )

    private fun toObjectPoints(target: CheckerboardTarget): Mat {
        val points = target.objectPoints()
        val mat = MatOfPoint3f()
        mat.fromList(points.map { org.opencv.core.Point3(it.x, it.y, it.z) })
        return mat
    }

    private fun toImagePoints(observation: CheckerboardObservation): Mat {
        val mat = MatOfPoint2f()
        mat.fromList(observation.corners.map { org.opencv.core.Point(it.x, it.y) })
        return mat
    }

    private fun fillK(mat: Mat, data: IntrinsicCalibrationData) {
        mat.put(0, 0, doubleArrayOf(data.fx, data.skew, data.cx))
        mat.put(1, 0, doubleArrayOf(0.0, data.fy, data.cy))
        mat.put(2, 0, doubleArrayOf(0.0, 0.0, 1.0))
    }

    private fun fillD(mat: Mat, data: IntrinsicCalibrationData) {
        mat.put(0, 0, doubleArrayOf(data.k1, data.k2, data.p1, data.p2, data.k3))
    }

    private fun Mat.doubles(): DoubleArray {
        if (isEmpty()) return DoubleArray(0)
        val values = DoubleArray((rows() * cols()).toInt())
        get(0, 0, values)
        return values
    }

    companion object {
        const val MIN_VIEWS = 8
        const val MIN_PAIRS = 6
    }
}
