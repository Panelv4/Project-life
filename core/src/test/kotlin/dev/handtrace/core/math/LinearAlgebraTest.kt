package dev.handtrace.core.math

import dev.handtrace.core.geometry.CameraPose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class LinearAlgebraTest {

    private val eps = 1e-9

    @Test
    fun vectorArithmetic() {
        val a = Vec3(1.0, 2.0, 3.0)
        val b = Vec3(4.0, 5.0, 6.0)
        assertEquals(Vec3(5.0, 7.0, 9.0), a + b)
        assertEquals(Vec3(-3.0, -3.0, -3.0), a - b)
        assertEquals(32.0, a.dot(b), eps)
        assertEquals(Vec3(-3.0, 6.0, -3.0), a.cross(b))
        assertEquals(sqrt(14.0), a.norm(), eps)
        assertEquals(Vec3(0.0, 0.0, 0.0), Vec3(0.0, 0.0, 0.0).normalized())
    }

    @Test
    fun angleBetweenIsAccurateAndGuarded() {
        val a = Vec3(1.0, 0.0, 0.0)
        val b = Vec3(0.0, 1.0, 0.0)
        assertEquals(90.0, a.angleTo(b) * 180.0 / Math.PI, 1e-9)
        assertEquals(180.0, a.angleTo(-a) * 180.0 / Math.PI, 1e-9)
        assertEquals(0.0, a.angleTo(a * 5.0) * 180.0 / Math.PI, 1e-9)
        assertTrue(Vec3.angleBetween(a, Vec3.ZERO).isNaN())
    }

    @Test
    fun mat3MultiplyAndInverse() {
        val m = Mat3.of(4.0, 7.0, 2.0, 3.0, 6.0, 1.0, 2.0, 5.0, 3.0)
        val inv = m.inverseOrNull()
        assertNotNull(inv)
        val identity = m * inv!!
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                val expected = if (r == c) 1.0 else 0.0
                assertEquals(expected, identity[r, c], 1e-9)
            }
        }
        assertNull(Mat3.zeros().inverseOrNull())
    }

    @Test
    fun mat3TimesVectorUsesCameraConvention() {
        val k = Mat3.of(500.0, 0.0, 320.0, 0.0, 500.0, 240.0, 0.0, 0.0, 1.0)
        val projected = k * Vec3(0.2, -0.1, 1.0)
        assertEquals(500.0 * 0.2 + 320.0, projected.x, 1e-9)
        assertEquals(500.0 * -0.1 + 240.0, projected.y, 1e-9)
        assertEquals(1.0, projected.z, 1e-9)
    }

    @Test
    fun rodriguesRoundTrip() {
        val rvec = Vec3(0.12, -0.4, 0.25)
        val r = Rotation.fromRodrigues(rvec)
        assertEquals(0.0, Rotation.orthonormalityError(r), 1e-12)
        val back = Rotation.toRodrigues(r)
        assertEquals(rvec.x, back.x, 1e-9)
        assertEquals(rvec.y, back.y, 1e-9)
        assertEquals(rvec.z, back.z, 1e-9)
    }

    @Test
    fun rodriguesKnownRotation() {
        // 90 degrees about z
        val r = Rotation.fromRodrigues(Vec3(0.0, 0.0, Math.PI / 2))
        val rotated = r * Vec3(1.0, 0.0, 0.0)
        assertEquals(0.0, rotated.x, 1e-12)
        assertEquals(1.0, rotated.y, 1e-12)
        assertEquals(0.0, rotated.z, 1e-12)
    }

    @Test
    fun symmetricEigenDecomposition() {
        // A = [[2,1],[1,2]] has eigenvalues 1 and 3, eigenvectors (1,-1)/sqrt2 and (1,1)/sqrt2
        val result = SymmetricEigen.decompose(doubleArrayOf(2.0, 1.0, 1.0, 2.0), 2)
        val sorted = result.values.sorted()
        assertEquals(1.0, sorted[0], 1e-9)
        assertEquals(3.0, sorted[1], 1e-9)
        val smallest = result.smallestVector()
        assertEquals(1.0, abs(smallest[0]), 1.0 / sqrt(2.0) + 1e-9)
    }

    @Test
    fun symmetricEigenReconstructsMatrix() {
        val a = doubleArrayOf(4.0, 1.0, 2.0, 1.0, 3.0, 0.5, 2.0, 0.5, 6.0)
        val r = SymmetricEigen.decompose(a, 3)
        val reconstructed = DoubleArray(9)
        for (i in 0 until 3) {
            for (j in 0 until 3) {
                var s = 0.0
                for (k in 0 until 3) s += r.vectors[k][i] * r.values[k] * r.vectors[k][j]
                reconstructed[i * 3 + j] = s
            }
        }
        for (i in 0 until 9) assertEquals(a[i], reconstructed[i], 1e-9)
    }

    @Test
    fun solvesLinearSystem() {
        val a = arrayOf(
            doubleArrayOf(2.0, 1.0),
            doubleArrayOf(1.0, 3.0),
        )
        val b = doubleArrayOf(5.0, 10.0)
        val x = LinearAlgebra.solve(a, b)
        assertNotNull(x)
        assertEquals(1.0, x!![0], 1e-12)
        assertEquals(3.0, x[1], 1e-12)
    }

    @Test
    fun singularSystemReturnsNull() {
        val a = arrayOf(
            doubleArrayOf(1.0, 2.0),
            doubleArrayOf(2.0, 4.0),
        )
        assertNull(LinearAlgebra.solve(a, doubleArrayOf(1.0, 2.0)))
    }

    @Test
    fun leastSquaresFitsLine() {
        // y = 3 + 2x with 4 samples
        val xs = doubleArrayOf(0.0, 1.0, 2.0, 3.0)
        val design = xs.map { doubleArrayOf(1.0, it) }.toTypedArray()
        val targets = xs.map { 3.0 + 2.0 * it }.toDoubleArray()
        val coeffs = LinearAlgebra.leastSquares(design, targets)
        assertNotNull(coeffs)
        assertEquals(3.0, coeffs!![0], 1e-9)
        assertEquals(2.0, coeffs[1], 1e-9)
    }

    @Test
    fun projectionMatrixProjection() {
        val k = Mat3.of(600.0, 0.0, 320.0, 0.0, 600.0, 240.0, 0.0, 0.0, 1.0)
        val p = ProjectionMatrix.fromPose(k, Mat3.identity(), Vec3(10.0, 20.0, 30.0))
        val point = Vec3(0.0, 0.0, 100.0)
        val pixel = p.project(point)
        assertNotNull(pixel)
        assertEquals(600.0 * (0.0 + 10.0) / (100.0 + 30.0) + 320.0, pixel!!.x, 1e-9)
        assertEquals(600.0 * (0.0 + 20.0) / (100.0 + 30.0) + 240.0, pixel.y, 1e-9)
    }

    @Test
    fun cameraPoseCenterAndInverse() {
        val r = Rotation.fromRodrigues(Vec3(0.1, 0.2, 0.3))
        val t = Vec3(100.0, -50.0, 25.0)
        val pose = CameraPose(r, t)
        val world = Vec3(10.0, 20.0, 500.0)
        val camera = pose.toCameraFrame(world)
        val backToWorld = pose.toWorldFrame(camera)
        assertEquals(world.x, backToWorld.x, 1e-9)
        assertEquals(world.y, backToWorld.y, 1e-9)
        assertEquals(world.z, backToWorld.z, 1e-9)
        // Camera centre maps to the origin of its own frame.
        val centre = pose.center
        val centreInCamera = pose.toCameraFrame(centre)
        assertEquals(0.0, centreInCamera.norm(), 1e-9)
        val identity = pose.compose(pose.inverse())
        assertEquals(0.0, Rotation.orthonormalityError(identity.rotation), 1e-12)
        assertEquals(0.0, identity.translation.norm(), 1e-9)
    }
}
