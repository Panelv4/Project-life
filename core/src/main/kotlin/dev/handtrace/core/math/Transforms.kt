package dev.handtrace.core.math

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Rotation represented as a unit quaternion `(w, x, y, z)`.
 *
 * Quaternions are used (instead of Euler angles) because every rotation in the virtual environment can
 * be composed without gimbal artefacts and without accumulating drift from repeated matrix
 * re-orthonormalisation: a grab-rotate that is interrupted and resumed must return to a stable
 * orientation.
 */
data class Quaternion(val w: Double, val x: Double, val y: Double, val z: Double) {

    fun normalized(): Quaternion {
        val n = sqrt(w * w + x * x + y * y + z * z)
        return if (n > 1e-12) Quaternion(w / n, x / n, y / n, z / n) else IDENTITY
    }

    /** Hamilton product: `this * other` means "apply other first, then this". */
    operator fun times(other: Quaternion): Quaternion = Quaternion(
        w * other.w - x * other.x - y * other.y - z * other.z,
        w * other.x + x * other.w + y * other.z - z * other.y,
        w * other.y - x * other.z + y * other.w + z * other.x,
        w * other.z + x * other.y - y * other.x + z * other.w,
    )

    fun conjugate(): Quaternion = Quaternion(w, -x, -y, -z)

    /** Rotates a vector. Inverse rotation is `conjugate().rotate(v)` for a unit quaternion. */
    fun rotate(v: Vec3): Vec3 {
        // t = 2 * (q_vec × v); v' = v + q.w * t + q_vec × t
        val qv = Vec3(x, y, z)
        val t = qv.cross(v) * 2.0
        return v + t * w + qv.cross(t)
    }

    /** Rotation matrix in row-major order, used by the renderer. */
    fun toMatrix3(): DoubleArray {
        val n = normalized()
        val xx = n.x * n.x
        val yy = n.y * n.y
        val zz = n.z * n.z
        val xy = n.x * n.y
        val xz = n.x * n.z
        val yz = n.y * n.z
        val wx = n.w * n.x
        val wy = n.w * n.y
        val wz = n.w * n.z
        return doubleArrayOf(
            1 - 2 * (yy + zz), 2 * (xy - wz), 2 * (xz + wy),
            2 * (xy + wz), 1 - 2 * (xx + zz), 2 * (yz - wx),
            2 * (xz - wy), 2 * (yz + wx), 1 - 2 * (xx + yy),
        )
    }

    /** Axis-angle form; returns NaN axis for a rotation of zero angle. */
    fun toAxisAngle(): Pair<Vec3, Double> {
        val n = normalized()
        val angle = 2.0 * kotlin.math.acos(n.w.coerceIn(-1.0, 1.0))
        val s = sqrt(1.0 - n.w * n.w)
        return if (s < 1e-9) Vec3.ZERO to 0.0 else Vec3(n.x / s, n.y / s, n.z / s) to angle
    }

    /** Angle of the shortest rotation between two orientations, in radians. */
    fun angleTo(other: Quaternion): Double {
        val d = abs(w * other.w + x * other.x + y * other.y + z * other.z).coerceIn(-1.0, 1.0)
        return 2.0 * kotlin.math.acos(d)
    }

    /** Shortest-arc interpolation; used to smooth object rotations during manipulation. */
    fun slerp(other: Quaternion, t: Double): Quaternion {
        var end = other.normalized()
        var dot = w * end.w + x * end.x + y * end.y + z * end.z
        if (dot < 0.0) {
            end = Quaternion(-end.w, -end.x, -end.y, -end.z)
            dot = -dot
        }
        if (dot > 0.9995) {
            return Quaternion(
                w + t * (end.w - w),
                x + t * (end.x - x),
                y + t * (end.y - y),
                z + t * (end.z - z),
            ).normalized()
        }
        val theta0 = kotlin.math.acos(dot.coerceIn(-1.0, 1.0))
        val theta = theta0 * t
        val sinTheta = sin(theta)
        val sinTheta0 = sin(theta0)
        val s0 = cos(theta) - dot * sinTheta / sinTheta0
        val s1 = sinTheta / sinTheta0
        return Quaternion(
            w * s0 + end.w * s1,
            x * s0 + end.x * s1,
            y * s0 + end.y * s1,
            z * s0 + end.z * s1,
        ).normalized()
    }

    companion object {
        val IDENTITY = Quaternion(1.0, 0.0, 0.0, 0.0)

        fun fromAxisAngle(axis: Vec3, angleRad: Double): Quaternion {
            val n = axis.normalized()
            if (n.squaredNorm() < 1e-12 || !angleRad.isFinite()) return IDENTITY
            val half = angleRad / 2.0
            val s = sin(half)
            return Quaternion(cos(half), n.x * s, n.y * s, n.z * s)
        }

        fun fromEuler(xRad: Double, yRad: Double, zRad: Double): Quaternion {
            val qx = fromAxisAngle(Vec3.UNIT_X, xRad)
            val qy = fromAxisAngle(Vec3.UNIT_Y, yRad)
            val qz = fromAxisAngle(Vec3.UNIT_Z, zRad)
            return (qz * qy * qx).normalized()
        }

        /**
         * Quaternion of the rotation whose columns are the given orthonormal axes.
         *
         * Used to turn a hand frame (`x` toward the little finger, `y` toward the fingertips, `z` the
         * palm normal, as built by `StereoReconstructor`) into a rotation that can be diffed between
         * frames: a grab-rotate gesture is exactly the delta of this rotation.
         */
        fun fromBasis(xAxis: Vec3, yAxis: Vec3, zAxis: Vec3): Quaternion {
            val x = xAxis.normalized()
            val yRaw = yAxis - x * x.dot(yAxis)
            val y = yRaw.normalized()
            val z = x.cross(y).normalized()
            // Rotation matrix with x, y, z as columns; convert with the branch-free Shepperd method.
            val m00 = x.x; val m10 = x.y; val m20 = x.z
            val m01 = y.x; val m11 = y.y; val m21 = y.z
            val m02 = z.x; val m12 = z.y; val m22 = z.z
            val trace = m00 + m11 + m22
            return if (trace > 1e-9) {
                val s0 = sqrt(trace + 1.0) * 2.0
                Quaternion(0.25 * s0, (m21 - m12) / s0, (m02 - m20) / s0, (m10 - m01) / s0).normalized()
            } else if (m00 > m11 && m00 > m22) {
                val s0 = sqrt(1.0 + m00 - m11 - m22) * 2.0
                Quaternion((m21 - m12) / s0, 0.25 * s0, (m01 + m10) / s0, (m02 + m20) / s0).normalized()
            } else if (m11 > m22) {
                val s0 = sqrt(1.0 + m11 - m00 - m22) * 2.0
                Quaternion((m02 - m20) / s0, (m01 + m10) / s0, 0.25 * s0, (m12 + m21) / s0).normalized()
            } else {
                val s0 = sqrt(1.0 + m22 - m00 - m11) * 2.0
                Quaternion((m10 - m01) / s0, (m02 + m20) / s0, (m12 + m21) / s0, 0.25 * s0).normalized()
            }
        }

        /** Rotation taking [from] onto [to] (both directions). */
        fun fromTo(from: Vec3, to: Vec3): Quaternion {
            val a = from.normalized()
            val b = to.normalized()
            if (a.squaredNorm() < 1e-12 || b.squaredNorm() < 1e-12) return IDENTITY
            val dot = a.dot(b).coerceIn(-1.0, 1.0)
            if (dot > 0.999999) return IDENTITY
            if (dot < -0.999999) {
                // Opposite directions: any perpendicular axis will do.
                val axis = if (abs(a.x) < 0.9) a.cross(Vec3.UNIT_X) else a.cross(Vec3.UNIT_Y)
                return fromAxisAngle(axis, kotlin.math.PI)
            }
            val axis = a.cross(b)
            return fromAxisAngle(axis, kotlin.math.acos(dot))
        }
    }
}

/**
 * Rigid transform with a non-uniform scale: `world = position + R * (scale ⊙ local)`.
 *
 * This is the single representation every virtual object uses (position, orientation, dimensions), so
 * grabbing, moving, rotating and resizing all operate on one well-defined object.
 */
data class Transform(
    val position: Vec3 = Vec3.ZERO,
    val orientation: Quaternion = Quaternion.IDENTITY,
    val scale: Vec3 = Vec3(1.0, 1.0, 1.0),
) {
    fun withPosition(newPosition: Vec3): Transform = copy(position = newPosition)

    fun withOrientation(newOrientation: Quaternion): Transform = copy(orientation = newOrientation.normalized())

    fun withScale(newScale: Vec3): Transform = copy(scale = newScale)

    /** Local point → world. */
    fun toWorld(local: Vec3): Vec3 = position + orientation.rotate(Vec3(local.x * scale.x, local.y * scale.y, local.z * scale.z))

    /** World point → local. Returns NaN for a degenerate (zero) scale component. */
    fun toLocal(world: Vec3): Vec3 {
        val rotated = orientation.conjugate().rotate(world - position)
        val sx = if (abs(scale.x) > 1e-9) scale.x else Double.NaN
        val sy = if (abs(scale.y) > 1e-9) scale.y else Double.NaN
        val sz = if (abs(scale.z) > 1e-9) scale.z else Double.NaN
        return Vec3(rotated.x / sx, rotated.y / sy, rotated.z / sz)
    }

    /** Local direction → world, ignoring translation but applying scale. */
    fun directionToWorld(local: Vec3): Vec3 = orientation.rotate(Vec3(local.x * scale.x, local.y * scale.y, local.z * scale.z))

    /** World direction → local, ignoring translation but applying scale. */
    fun directionToLocal(worldDir: Vec3): Vec3 {
        val rotated = orientation.conjugate().rotate(worldDir)
        val sx = if (abs(scale.x) > 1e-9) scale.x else Double.NaN
        val sy = if (abs(scale.y) > 1e-9) scale.y else Double.NaN
        val sz = if (abs(scale.z) > 1e-9) scale.z else Double.NaN
        return Vec3(rotated.x / sx, rotated.y / sy, rotated.z / sz)
    }

    fun translateBy(delta: Vec3): Transform = copy(position = position + delta)

    fun rotateBy(delta: Quaternion, pivot: Vec3 = position): Transform {
        val offset = position - pivot
        return copy(
            position = pivot + delta.rotate(offset),
            orientation = (delta * orientation).normalized(),
        )
    }

    fun scaleBy(factor: Vec3, pivot: Vec3 = position): Transform {
        val offset = position - pivot
        return copy(
            position = pivot + Vec3(offset.x * factor.x, offset.y * factor.y, offset.z * factor.z),
            scale = Vec3(scale.x * factor.x, scale.y * factor.y, scale.z * factor.z),
        )
    }

    /**
     * Composes this transform with a child transform expressed in *this* frame.
     *
     * Used to place parts of an assembly (the keys of a piano, the buttons of a panel) relative to the
     * assembly's own transform, so moving or rotating the assembly moves everything rigidly.
     */
    fun composeChild(child: Transform): Transform = Transform(
        position = toWorld(child.position),
        orientation = (orientation * child.orientation).normalized(),
        scale = Vec3(scale.x * child.scale.x, scale.y * child.scale.y, scale.z * child.scale.z),
    )

    /** Largest extent of the object in world millimetres, used for picking tolerances. */
    fun boundingRadiusMm(localExtent: Double): Double =
        localExtent * maxOf(abs(scale.x), abs(scale.y), abs(scale.z))

    companion object {
        val IDENTITY = Transform()
    }
}
