package dev.handtrace.core.geometry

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
     * Minimum ratio between the second-smallest and the largest singular value of the DLT design
     * matrix. The smallest singular value is expected to vanish for any correspondence (that is
     * what the DLT solves for), so it carries no information; the ratio below 1e-6 means the
     * remaining system no longer determines a 3D point (e.g. two co-located cameras).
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

        val a = DoubleArray(16)
        val rows = arrayOf(projection1.row(0), projection1.row(1), projection1.row(2),
            projection2.row(0), projection2.row(1), projection2.row(2))
        val coords = doubleArrayOf(uv1.x, uv1.y, uv2.x, uv2.y)

        // Row 0: uv1.x * P1[2] - P1[0];  Row 1: uv1.y * P1[2] - P1[1]
        // Row 2: uv2.x * P2[2] - P2[0];  Row 3: uv2.y * P2[2] - P2[1]
        for (i in 0 until 4) {
            val camera = i / 2
            val base = camera * 3
            val scale = coords[i]
            for (j in 0 until 4) {
                a[i * 4 + j] = scale * rows[base + 2][j] - rows[base + (i % 2)][j]
            }
        }

        // Normalise the design matrix to keep the eigen-solver well scaled.
        var norm = 0.0
        for (v in a) norm += v * v
        norm = sqrt(norm)
        if (!norm.isFinite() || norm < 1e-12) return failed(TriangulationFailure.NOT_FINITE)
        val normalized = DoubleArray(16) { a[it] / norm }

        // A^T A (4x4 symmetric)
        val ata = DoubleArray(16)
        for (i in 0 until 4) {
            for (j in 0 until 4) {
                var s = 0.0
                for (k in 0 until 4) s += normalized[k * 4 + i] * normalized[k * 4 + j]
                ata[i * 4 + j] = s
            }
        }

        val eigen = SymmetricEigen.decompose(ata, 4)
        val sorted = eigen.values.sorted()
        // One eigenvalue is ~0 for an exact correspondence (that is the whole point of the DLT),
        // so it must never be used as a conditioning measure. What matters is whether the *rest*
        // of the system still spans 3D: the second-smallest singular value relative to the largest.
        val secondSmallest = sorted[1].coerceAtLeast(0.0)
        val largest = sorted[3].coerceAtLeast(1e-300)
        val conditionRatio = sqrt(secondSmallest / largest)
        val vector = eigen.smallestVector()

        val w = vector[3]
        if (!w.isFinite() || abs(w) < 1e-9) {
            return TriangulationResult(
                point = null,
                failure = TriangulationFailure.ILL_CONDITIONED,
                rayAngleDeg = Double.NaN,
                conditionRatio = conditionRatio,
                reprojectionPx1 = Double.NaN,
                reprojectionPx2 = Double.NaN,
                depthMm1 = Double.NaN,
                depthMm2 = Double.NaN,
                rangeFromBaselineMm = Double.NaN,
            )
        }

        val point = Vec3(vector[0] / w, vector[1] / w, vector[2] / w)
        if (!point.isFinite()) return failed(TriangulationFailure.NOT_FINITE)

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
