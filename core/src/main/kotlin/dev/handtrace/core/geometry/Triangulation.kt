package dev.handtrace.core.geometry

import dev.handtrace.core.math.Mat3
import dev.handtrace.core.math.ProjectionMatrix
import dev.handtrace.core.math.SymmetricEigen
import dev.handtrace.core.math.Vec2
import dev.handtrace.core.math.Vec3
import kotlin.math.abs
import kotlin.math.sqrt

/** Reasons a correspondence can fail to produce a trustworthy metric 3D point. */
enum class TriangulationFailure {
    NONE,
    NOT_FINITE,
    DEGENERATE_RAYS,
    ILL_CONDITIONED,
    BEHIND_CAMERA,
    OUT_OF_RANGE,
    REPROJECTION_TOO_LARGE,
}

/** Tunable acceptance criteria for a single stereo triangulation. */
data class TriangulationThresholds(
    /** Rays closer than this angle give a depth error that explodes; reject. */
    val minRayAngleDeg: Double = 2.0,
    /** Maximum reprojection RMS in pixels over both cameras. */
    val maxReprojectionPx: Double = 12.0,
    /**
     * Minimum sqrt(eigenvalue_min / eigenvalue_max) of the 3x3 normal matrix of the inhomogeneous
     * triangulation system. It is unit-free and measures how strongly a pixel of observation noise
     * is amplified into depth. Below ~1e-6 the system no longer determines a 3D point at all
     * (e.g. two co-located cameras, or a degenerate correspondence).
     */
    val minConditionRatio: Double = 1e-6,
    val minDepthMm: Double = 20.0,
    val maxDepthMm: Double = 6000.0,
    /** Distance from the midpoint of the baseline; a hand is never 3 m away in this rig. */
    val maxRangeMm: Double = 3000.0,
) {
    companion object {
        val DEFAULT = TriangulationThresholds()
    }
}

/**
 * Result of a stereo triangulation. Exactly one of [point] / [failure] is meaningful:
 * when [failure] is not [TriangulationFailure.NONE] the point must not be displayed or
 * recorded as a measurement (only diagnostics are kept).
 */
data class TriangulationResult(
    val point: Vec3?,
    val failure: TriangulationFailure,
    val rayAngleDeg: Double,
    val conditionRatio: Double,
    val reprojectionPx1: Double,
    val reprojectionPx2: Double,
    val depthMm1: Double,
    val depthMm2: Double,
    val rangeFromBaselineMm: Double,
) {
    val isValid: Boolean get() = failure == TriangulationFailure.NONE && point != null
    val reprojectionRmsPx: Double
        get() {
            if (reprojectionPx1.isNaN() || reprojectionPx2.isNaN()) return Double.NaN
            return sqrt((reprojectionPx1 * reprojectionPx1 + reprojectionPx2 * reprojectionPx2) / 2.0)
        }
}

/**
 * Genuine calibrated stereo triangulation.
 *
 * Both observations must already be *undistorted pixel* coordinates in the analysis image
 * space of each camera (see [CameraModel.undistortPixel]); the projection matrices are
 * P = K [R | t] with camera 1 as the stereo world frame.
 *
 * The linear method solves the homogeneous system A x = 0 (x = homogeneous 3D point) from
 * rows (u P^3 - P^1) and (v P^3 - P^2) of each view, taking the singular vector of the
 * smallest singular value of A (eigenvector of A^T A). The estimate is then validated:
 * cheirality, ray-intersection angle, conditioning of the design matrix, plausibility of
 * depth/range and the reprojection residual in both cameras. Nothing is ever averaged or
 * invented; failures are reported as such.
 */
object Triangulation {

    fun triangulate(
        projection1: ProjectionMatrix,
        pose1: CameraPose,
        projection2: ProjectionMatrix,
        pose2: CameraPose,
        uv1: Vec2,
        uv2: Vec2,
        thresholds: TriangulationThresholds = TriangulationThresholds.DEFAULT,
    ): TriangulationResult {
        if (!uv1.isFinite() || !uv2.isFinite()) {
            return failed(TriangulationFailure.NOT_FINITE)
        }

        // Inhomogeneous form: with X_h = (X, Y, Z, 1) every observation gives
        //   (u P3 - P1) . X_h = 0  and  (v P3 - P2) . X_h = 0,
        // i.e. two linear equations in the three unknowns (X, Y, Z). Four equations (two cameras),
        // three unknowns: solved by normal equations. Unlike the homogeneous DLT this does not
        // square the conditioning through an eigen-decomposition of A^T A with a known null
        // direction, and it reproduces exact correspondences to machine precision.
        val m = DoubleArray(12)
        val b = DoubleArray(4)
        val camRows = arrayOf(
            projection1.row(0), projection1.row(1), projection1.row(2),
            projection2.row(0), projection2.row(1), projection2.row(2),
        )
        val coords = doubleArrayOf(uv1.x, uv1.y, uv2.x, uv2.y)
        for (i in 0 until 4) {
            val camera = i / 2
            val r3 = camRows[camera * 3 + 2]
            val r = camRows[camera * 3 + (i % 2)]
            val scale = coords[i]
            for (j in 0 until 3) {
                m[i * 3 + j] = scale * r3[j] - r[j]
            }
            b[i] = -(scale * r3[3] - r[3])
        }

        val normal = DoubleArray(9)
        val rhs = DoubleArray(3)
        for (i in 0 until 3) {
            for (j in 0 until 3) {
                var sum = 0.0
                for (k in 0 until 4) sum += m[k * 3 + i] * m[k * 3 + j]
                normal[i * 3 + j] = sum
            }
            var sum = 0.0
            for (k in 0 until 4) sum += m[k * 3 + i] * b[k]
            rhs[i] = sum
        }

        val normalMatrix = Mat3.rows(
            Vec3(normal[0], normal[1], normal[2]),
            Vec3(normal[3], normal[4], normal[5]),
            Vec3(normal[6], normal[7], normal[8]),
        )
        val inverse = normalMatrix.inverseOrNull() ?: return failed(TriangulationFailure.ILL_CONDITIONED)
        val xyz = inverse.times(Vec3(rhs[0], rhs[1], rhs[2]))
        val point = Vec3(xyz.x, xyz.y, xyz.z)
        if (!point.isFinite()) return failed(TriangulationFailure.NOT_FINITE)

        // Conditioning: the ratio of the smallest to the largest eigenvalue of the normal matrix.
        // It is unit-free and tells how much a pixel of noise is amplified into 3D.
        val eigen = SymmetricEigen.decompose(normal, 3)
        val sorted = eigen.values.sorted()
        val conditionRatio = if (sorted[2] > 0.0) sqrt(sorted[0].coerceAtLeast(0.0) / sorted[2]) else 0.0

        val c1 = pose1.center
        val c2 = pose2.center
        val ray1 = point - c1
        val ray2 = point - c2
        val rayAngle = if (ray1.norm() < 1e-9 || ray2.norm() < 1e-9) Double.NaN else Vec3.angleBetween(ray1, ray2)
        val rayAngleDeg = rayAngle * 180.0 / Math.PI

        val depth1 = pose1.depthOf(point)
        val depth2 = pose2.depthOf(point)
        val baselineMid = (c1 + c2) * 0.5
        val range = point.distanceTo(baselineMid)

        val reproj1 = reprojectionErrorPx(projection1, uv1, point)
        val reproj2 = reprojectionErrorPx(projection2, uv2, point)
        val rms = sqrt((reproj1 * reproj1 + reproj2 * reproj2) / 2.0)

        val failure = when {
            depth1 < thresholds.minDepthMm || depth2 < thresholds.minDepthMm -> TriangulationFailure.BEHIND_CAMERA
            depth1 > thresholds.maxDepthMm || depth2 > thresholds.maxDepthMm -> TriangulationFailure.OUT_OF_RANGE
            range > thresholds.maxRangeMm -> TriangulationFailure.OUT_OF_RANGE
            rayAngleDeg.isNaN() || rayAngleDeg < thresholds.minRayAngleDeg -> TriangulationFailure.DEGENERATE_RAYS
            !conditionRatio.isFinite() || conditionRatio < thresholds.minConditionRatio -> TriangulationFailure.ILL_CONDITIONED
            rms > thresholds.maxReprojectionPx -> TriangulationFailure.REPROJECTION_TOO_LARGE
            else -> TriangulationFailure.NONE
        }

        return TriangulationResult(
            point = point,
            failure = failure,
            rayAngleDeg = rayAngleDeg,
            conditionRatio = conditionRatio,
            reprojectionPx1 = reproj1,
            reprojectionPx2 = reproj2,
            depthMm1 = depth1,
            depthMm2 = depth2,
            rangeFromBaselineMm = range,
        )
    }

    /** Euclidean distance in pixels between the re-projection of [point] and the measurement. */
    fun reprojectionErrorPx(projection: ProjectionMatrix, measured: Vec2, point: Vec3): Double {
        val projected = projection.project(point) ?: return Double.NaN
        return projected.distanceTo(measured)
    }

    private fun failed(reason: TriangulationFailure) = TriangulationResult(
        point = null,
        failure = reason,
        rayAngleDeg = Double.NaN,
        conditionRatio = Double.NaN,
        reprojectionPx1 = Double.NaN,
        reprojectionPx2 = Double.NaN,
        depthMm1 = Double.NaN,
        depthMm2 = Double.NaN,
        rangeFromBaselineMm = Double.NaN,
    )
}

/**
 * Epipolar consistency test. A correspondence that is inconsistent with the calibrated
 * geometry is a mis-match (e.g. the two cameras tracked different hands), not noise, so
 * HandTrace rejects it before triangulation.
 */
object Epipolar {

    /**
     * Fundamental matrix F (x1^T F x2 = 0 convention: F maps points in image 1 to lines in
     * image 2) for camera 2 posed relative to camera 1 by [pose2] (X2 = R X1 + t).
     */
    fun fundamental(camera1: CameraModel, camera2: CameraModel, pose2: CameraPose): dev.handtrace.core.math.Mat3? {
        val k1inv = camera1.intrinsics.matrix.inverseOrNull() ?: return null
        val k2invT = camera2.intrinsics.matrix.inverseOrNull()?.transpose() ?: return null
        val e = dev.handtrace.core.math.Mat3.skew(pose2.translation) * pose2.rotation
        return k2invT * e * k1inv
    }

    /**
     * Sampson distance in pixels (first-order approximation) between an ideal pixel
     * observation in camera 1 and one in camera 2.
     */
    fun sampsonDistancePx(
        f: dev.handtrace.core.math.Mat3,
        idealPixel1: Vec2,
        idealPixel2: Vec2,
    ): Double {
        val x1 = Vec3(idealPixel1.x, idealPixel1.y, 1.0)
        val x2 = Vec3(idealPixel2.x, idealPixel2.y, 1.0)
        // F maps a point in camera 1 to a line in camera 2, i.e. x2^T F x1 = 0.
        val fx1 = f * x1
        val ftx2 = f.transpose() * x2
        val algebraic = x2.dot(fx1)
        val denom = fx1.x * fx1.x + fx1.y * fx1.y + ftx2.x * ftx2.x + ftx2.y * ftx2.y
        if (!algebraic.isFinite() || denom < 1e-20) return Double.NaN
        return abs(algebraic) / sqrt(denom)
    }
}
