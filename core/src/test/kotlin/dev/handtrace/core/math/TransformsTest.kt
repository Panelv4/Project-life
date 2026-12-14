package dev.handtrace.core.math

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

/** Spatial layer: rotations, transforms, frame composition. */
class TransformsTest {

    private val tolerance = 1e-6

    @Test
    fun `quaternion rotates a vector by 90 degrees about z`() {
        val q = Quaternion.fromAxisAngle(Vec3.UNIT_Z, PI / 2)
        val rotated = q.rotate(Vec3(1.0, 0.0, 0.0))
        assertEquals(0.0, rotated.x, tolerance)
        assertEquals(1.0, rotated.y, tolerance)
        assertEquals(0.0, rotated.z, tolerance)
    }

    @Test
    fun `quaternion from basis recovers the rotation it was built from`() {
        val original = Quaternion.fromEuler(0.31, -0.42, 1.05)
        val x = original.rotate(Vec3.UNIT_X)
        val y = original.rotate(Vec3.UNIT_Y)
        val z = original.rotate(Vec3.UNIT_Z)
        val rebuilt = Quaternion.fromBasis(x, y, z)
        assertTrue("angle between quaternions", rebuilt.angleTo(original) < 1e-5)
    }

    @Test
    fun `from basis orthonormalises slightly skewed axes`() {
        val skewed = Quaternion.fromBasis(
            Vec3(1.0, 0.2, 0.0),
            Vec3(0.1, 1.0, 0.3),
            Vec3(0.0, 0.2, 1.0),
        )
        val matrix = skewed.toMatrix3()
        // Columns of a rotation matrix are unit length and mutually orthogonal.
        val col0 = Vec3(matrix[0], matrix[3], matrix[6])
        val col1 = Vec3(matrix[1], matrix[4], matrix[7])
        assertEquals(1.0, col0.norm(), 1e-6)
        assertEquals(0.0, col0.dot(col1), 1e-6)
    }

    @Test
    fun `transform round trips between local and world`() {
        val transform = Transform(
            position = Vec3(120.0, -45.0, 610.0),
            orientation = Quaternion.fromEuler(0.2, 0.9, -0.4),
            scale = Vec3(1.7, 1.7, 1.7),
        )
        val local = Vec3(18.0, -22.0, 3.0)
        val world = transform.toWorld(local)
        val back = transform.toLocal(world)
        assertEquals(local.x, back.x, 1e-6)
        assertEquals(local.y, back.y, 1e-6)
        assertEquals(local.z, back.z, 1e-6)
    }

    @Test
    fun `rotation about a pivot keeps the pivot fixed`() {
        val pivot = Vec3(10.0, 20.0, 30.0)
        val transform = Transform(position = Vec3(100.0, 0.0, 0.0))
        val rotated = transform.rotateBy(Quaternion.fromAxisAngle(Vec3.UNIT_Y, 1.2), pivot)
        // The pivot is not the object origin, so the origin moves but the pivot's own offset is preserved.
        assertEquals(transform.position.distanceTo(pivot), rotated.position.distanceTo(pivot), 1e-6)
    }

    @Test
    fun `scaling about a pivot leaves the pivot in place and scales the offset`() {
        val pivot = Vec3(0.0, 0.0, 0.0)
        val transform = Transform(position = Vec3(50.0, 0.0, 0.0))
        val scaled = transform.scaleBy(Vec3(2.0, 2.0, 2.0), pivot)
        assertEquals(100.0, scaled.position.x, 1e-6)
        assertEquals(2.0, scaled.scale.x, 1e-6)
    }

    @Test
    fun `compose child places a part rigidly in the parent frame`() {
        val parent = Transform(position = Vec3(0.0, 0.0, 500.0), orientation = Quaternion.fromAxisAngle(Vec3.UNIT_X, PI))
        val child = Transform(position = Vec3(30.0, 10.0, 0.0))
        val world = parent.composeChild(child)
        // Rotation by pi about X maps (x, y, z) to (x, -y, -z).
        assertEquals(30.0, world.position.x, 1e-6)
        assertEquals(-10.0, world.position.y, 1e-6)
        assertEquals(500.0, world.position.z, 1e-6)
        // The child's frame is rotated too, so its local +Z now points at the camera.
        val normal = world.orientation.rotate(Vec3.UNIT_Z)
        assertEquals(-1.0, normal.z, 1e-6)
    }

    @Test
    fun `slerp stays on the unit sphere and hits both endpoints`() {
        val a = Quaternion.IDENTITY
        val b = Quaternion.fromAxisAngle(Vec3.UNIT_Y, PI / 2)
        val mid = a.slerp(b, 0.5)
        assertNotNull(mid)
        assertEquals(1.0, mid.w * mid.w + mid.x * mid.x + mid.y * mid.y + mid.z * mid.z, 1e-9)
        assertEquals(0.0, a.slerp(b, 0.0).angleTo(a), 1e-6)
        assertTrue(a.slerp(b, 1.0).angleTo(b) < 1e-4)
    }

    @Test
    fun `angle between quaternions is sign insensitive`() {
        val q = Quaternion.fromAxisAngle(Vec3.UNIT_X, 0.7)
        val negated = Quaternion(-q.w, -q.x, -q.y, -q.z)
        assertEquals(0.0, q.angleTo(negated), 1e-6)
    }

    @Test
    fun `direction helpers apply orientation but not translation`() {
        val transform = Transform(position = Vec3(1000.0, 500.0, 700.0), orientation = Quaternion.fromAxisAngle(Vec3.UNIT_Z, PI / 2))
        val worldDir = transform.directionToWorld(Vec3(1.0, 0.0, 0.0))
        assertEquals(0.0, worldDir.x, 1e-6)
        assertEquals(1.0, worldDir.y, 1e-6)
        val back = transform.directionToLocal(worldDir)
        assertEquals(1.0, back.x, 1e-6)
        assertEquals(0.0, abs(back.y), 1e-6)
    }
}
