package dev.handtrace.core.math

import kotlin.math.abs
import kotlin.math.sqrt

/** 2D point / vector (image plane coordinates). */
data class Vec2(val x: Double, val y: Double) {
    operator fun plus(o: Vec2) = Vec2(x + o.x, y + o.y)
    operator fun minus(o: Vec2) = Vec2(x - o.x, y - o.y)
    operator fun times(s: Double) = Vec2(x * s, y * s)
    fun dot(o: Vec2) = x * o.x + y * o.y
    fun norm() = sqrt(x * x + y * y)
    fun distanceTo(o: Vec2) = (this - o).norm()
    fun isFinite() = x.isFinite() && y.isFinite()
    override fun toString() = "(%.4f, %.4f)".format(x, y)
}

/**
 * 3D point / vector. Units are millimetres wherever a vector represents a metric
 * quantity (see docs/COORDINATE_SYSTEMS.md).
 */
data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Double) = Vec3(x * s, y * s, z * s)
    operator fun div(s: Double) = Vec3(x / s, y / s, z / s)
    operator fun unaryMinus() = Vec3(-x, -y, -z)
    fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
    fun cross(o: Vec3) = Vec3(
        y * o.z - z * o.y,
        z * o.x - x * o.z,
        x * o.y - y * o.x,
    )
    fun norm() = sqrt(x * x + y * y + z * z)
    fun squaredNorm() = x * x + y * y + z * z
    fun normalized(): Vec3 {
        val n = norm()
        return if (n > 1e-12) Vec3(x / n, y / n, z / n) else Vec3(0.0, 0.0, 0.0)
    }
    fun distanceTo(o: Vec3) = (this - o).norm()
    fun isFinite() = x.isFinite() && y.isFinite() && z.isFinite()
    /** Angle between two vectors in radians, clamped for numerical safety. */
    fun angleTo(o: Vec3): Double = angleBetween(this, o)
    fun toList(): List<Double> = listOf(x, y, z)
    override fun toString() = "(%.4f, %.4f, %.4f)".format(x, y, z)

    companion object {
        val ZERO = Vec3(0.0, 0.0, 0.0)
        val UNIT_X = Vec3(1.0, 0.0, 0.0)
        val UNIT_Y = Vec3(0.0, 1.0, 0.0)
        val UNIT_Z = Vec3(0.0, 0.0, 1.0)

        fun of(list: List<Double>): Vec3 = Vec3(list[0], list[1], list[2])

        /**
         * Angle between two vectors in radians using the numerically stable atan2 form.
         * Returns [Double.NaN] for degenerate inputs (zero-length vectors) instead of a
         * silently wrong value.
         */
        fun angleBetween(a: Vec3, b: Vec3): Double {
            val na = a.norm()
            val nb = b.norm()
            if (na < 1e-12 || nb < 1e-12) return Double.NaN
            val c = (a.dot(b) / (na * nb)).coerceIn(-1.0, 1.0)
            return kotlin.math.acos(c)
        }

        /** Unsigned angle between the lines containing a and b, in [0, pi/2] using |cos|. */
        fun lineAngleBetween(a: Vec3, b: Vec3): Double {
            val na = a.norm()
            val nb = b.norm()
            if (na < 1e-12 || nb < 1e-12) return Double.NaN
            val c = abs(a.dot(b) / (na * nb)).coerceIn(0.0, 1.0)
            return kotlin.math.acos(c)
        }
    }
}

/**
 * Row-major 3x3 matrix. Used for rotation matrices, intrinsics and generic linear algebra.
 * Not a data class: arrays compare by reference, so equality/hashCode are implemented explicitly.
 */
class Mat3 private constructor(val e: DoubleArray) {

    init {
        require(e.size == 9) { "Mat3 requires 9 elements" }
    }

    operator fun get(row: Int, col: Int): Double = e[row * 3 + col]

    fun row(row: Int): Vec3 = Vec3(e[row * 3], e[row * 3 + 1], e[row * 3 + 2])

    fun column(col: Int): Vec3 = Vec3(e[col], e[3 + col], e[6 + col])

    operator fun times(v: Vec3): Vec3 = Vec3(
        e[0] * v.x + e[1] * v.y + e[2] * v.z,
        e[3] * v.x + e[4] * v.y + e[5] * v.z,
        e[6] * v.x + e[7] * v.y + e[8] * v.z,
    )

    operator fun times(o: Mat3): Mat3 {
        val r = DoubleArray(9)
        for (i in 0 until 3) {
            for (j in 0 until 3) {
                var s = 0.0
                for (k in 0 until 3) s += this[i, k] * o[k, j]
                r[i * 3 + j] = s
            }
        }
        return Mat3(r)
    }

    operator fun plus(o: Mat3): Mat3 {
        val r = DoubleArray(9)
        for (i in 0 until 9) r[i] = e[i] + o.e[i]
        return Mat3(r)
    }

    operator fun minus(o: Mat3): Mat3 {
        val r = DoubleArray(9)
        for (i in 0 until 9) r[i] = e[i] - o.e[i]
        return Mat3(r)
    }

    operator fun times(s: Double): Mat3 = Mat3(DoubleArray(9) { e[it] * s })

    fun transpose(): Mat3 = Mat3(
        doubleArrayOf(
            e[0], e[3], e[6],
            e[1], e[4], e[7],
            e[2], e[5], e[8],
        ),
    )

    fun det(): Double =
        e[0] * (e[4] * e[8] - e[5] * e[7]) -
            e[1] * (e[3] * e[8] - e[5] * e[6]) +
            e[2] * (e[3] * e[7] - e[4] * e[6])

    /** Matrix inverse; returns null when the matrix is numerically singular. */
    fun inverseOrNull(): Mat3? {
        val d = det()
        if (!d.isFinite() || abs(d) < 1e-15) return null
        val inv = DoubleArray(9)
        inv[0] = (e[4] * e[8] - e[5] * e[7]) / d
        inv[1] = (e[2] * e[7] - e[1] * e[8]) / d
        inv[2] = (e[1] * e[5] - e[2] * e[4]) / d
        inv[3] = (e[5] * e[6] - e[3] * e[8]) / d
        inv[4] = (e[0] * e[8] - e[2] * e[6]) / d
        inv[5] = (e[2] * e[3] - e[0] * e[5]) / d
        inv[6] = (e[3] * e[7] - e[4] * e[6]) / d
        inv[7] = (e[1] * e[6] - e[0] * e[7]) / d
        inv[8] = (e[0] * e[4] - e[1] * e[3]) / d
        return Mat3(inv)
    }

    fun isFinite(): Boolean = e.all { it.isFinite() }

    fun toList(): List<Double> = e.toList()

    /** Frobenius norm — used by rotation-orthonormality checks. */
    fun frobenius(): Double = sqrt(e.sumOf { it * it })

    override fun equals(other: Any?): Boolean = other is Mat3 && e.contentEquals(other.e)
    override fun hashCode(): Int = e.contentHashCode()
    override fun toString(): String = buildString {
        for (i in 0 until 3) {
            append("[")
            append("%.6f %.6f %.6f".format(e[i * 3], e[i * 3 + 1], e[i * 3 + 2]))
            append("]")
            if (i < 2) append("\n")
        }
    }

    companion object {
        fun identity(): Mat3 = Mat3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))

        fun zeros(): Mat3 = Mat3(DoubleArray(9))

        fun of(vararg values: Double): Mat3 {
            require(values.size == 9) { "Mat3.of requires 9 values" }
            return Mat3(values.copyOf())
        }

        fun fromList(values: List<Double>): Mat3 {
            require(values.size == 9) { "Mat3.fromList requires 9 values" }
            return Mat3(DoubleArray(9) { values[it] })
        }

        fun rows(r0: Vec3, r1: Vec3, r2: Vec3): Mat3 = Mat3(
            doubleArrayOf(r0.x, r0.y, r0.z, r1.x, r1.y, r1.z, r2.x, r2.y, r2.z),
        )

        fun columns(c0: Vec3, c1: Vec3, c2: Vec3): Mat3 = Mat3(
            doubleArrayOf(c0.x, c1.x, c2.x, c0.y, c1.y, c2.y, c0.z, c1.z, c2.z),
        )

        /** Skew-symmetric "cross product matrix" [v]_x such that [v]_x * u = v x u. */
        fun skew(v: Vec3): Mat3 = Mat3(
            doubleArrayOf(
                0.0, -v.z, v.y,
                v.z, 0.0, -v.x,
                -v.y, v.x, 0.0,
            ),
        )
    }
}

/** Row-major 3x4 projection matrix (pixel coordinates, world -> image). */
class ProjectionMatrix private constructor(val p: DoubleArray) {

    init {
        require(p.size == 12) { "ProjectionMatrix requires 12 elements" }
    }

    operator fun get(row: Int, col: Int): Double = p[row * 4 + col]

    fun row(row: Int): DoubleArray = doubleArrayOf(p[row * 4], p[row * 4 + 1], p[row * 4 + 2], p[row * 4 + 3])

    /** Projects a 3D point into pixel coordinates; returns null if behind the camera or degenerate. */
    fun project(point: Vec3): Vec2? {
        val u = p[0] * point.x + p[1] * point.y + p[2] * point.z + p[3]
        val v = p[4] * point.x + p[5] * point.y + p[6] * point.z + p[7]
        val w = p[8] * point.x + p[9] * point.y + p[10] * point.z + p[11]
        if (!w.isFinite() || abs(w) < 1e-12) return null
        return Vec2(u / w, v / w)
    }

    fun toList(): List<Double> = p.toList()

    override fun toString(): String = p.joinToString(", ") { "%.5f".format(it) }

    companion object {
        fun of(vararg values: Double): ProjectionMatrix {
            require(values.size == 12)
            return ProjectionMatrix(values.copyOf())
        }

        fun fromList(values: List<Double>): ProjectionMatrix {
            require(values.size == 12) { "ProjectionMatrix.fromList requires 12 values" }
            return ProjectionMatrix(DoubleArray(12) { values[it] })
        }

        /**
         * Builds P = K [R | t] for a camera whose extrinsics map world points into the
         * camera frame as X_cam = R * X_world + t.
         */
        fun fromPose(k: Mat3, r: Mat3, t: Vec3): ProjectionMatrix {
            val rt = Mat3.rows(
                Vec3(r[0, 0], r[0, 1], r[0, 2]),
                Vec3(r[1, 0], r[1, 1], r[1, 2]),
                Vec3(r[2, 0], r[2, 1], r[2, 2]),
            )
            val kr = k * rt
            val kt = k * t
            val out = DoubleArray(12)
            for (i in 0 until 3) {
                out[i * 4] = kr[i, 0]
                out[i * 4 + 1] = kr[i, 1]
                out[i * 4 + 2] = kr[i, 2]
                out[i * 4 + 3] = kt.component(i)
            }
            return ProjectionMatrix(out)
        }
    }
}

private fun Vec3.component(i: Int): Double = when (i) {
    0 -> x
    1 -> y
    2 -> z
    else -> throw IndexOutOfBoundsException("component $i")
}

/** Rotation helpers: Rodrigues vector <-> rotation matrix. */
object Rotation {

    /** Exponential map: rotation vector (axis * angle, radians) -> rotation matrix. */
    fun fromRodrigues(rvec: Vec3): Mat3 {
        val theta = rvec.norm()
        if (theta < 1e-12) return Mat3.identity()
        val k = rvec / theta
        val kx = Mat3.skew(k)
        val kx2 = kx * kx
        val sinT = kotlin.math.sin(theta)
        val cosT = kotlin.math.cos(theta)
        val result = Mat3.identity() + kx * sinT + kx2 * (1.0 - cosT)
        return result
    }

    /** Log map: rotation matrix -> rotation vector (axis * angle). */
    fun toRodrigues(r: Mat3): Vec3 {
        val trace = r[0, 0] + r[1, 1] + r[2, 2]
        val cosTheta = ((trace - 1.0) / 2.0).coerceIn(-1.0, 1.0)
        val theta = kotlin.math.acos(cosTheta)
        if (theta < 1e-9) return Vec3.ZERO
        if (theta > Math.PI - 1e-6) {
            // Near pi: recover axis from the symmetric part.
            val xx = (r[0, 0] + 1.0) / 2.0
            val yy = (r[1, 1] + 1.0) / 2.0
            val zz = (r[2, 2] + 1.0) / 2.0
            val axis = when {
                xx >= yy && xx >= zz -> Vec3(sqrt(xx), r[0, 1] / (2 * sqrt(xx)), r[0, 2] / (2 * sqrt(xx)))
                yy >= zz -> Vec3(r[0, 1] / (2 * sqrt(yy)), sqrt(yy), r[1, 2] / (2 * sqrt(yy)))
                else -> Vec3(r[0, 2] / (2 * sqrt(zz)), r[1, 2] / (2 * sqrt(zz)), sqrt(zz))
            }
            return axis.normalized() * theta
        }
        val axis = Vec3(r[2, 1] - r[1, 2], r[0, 2] - r[2, 0], r[1, 0] - r[0, 1]) / (2.0 * kotlin.math.sin(theta))
        return axis * theta
    }

    /** Orthonormality residual: ||R^T R - I||_F. Zero for a perfect rotation. */
    fun orthonormalityError(r: Mat3): Double {
        val shouldBeIdentity = r.transpose() * r
        return (shouldBeIdentity - Mat3.identity()).frobenius()
    }
}
