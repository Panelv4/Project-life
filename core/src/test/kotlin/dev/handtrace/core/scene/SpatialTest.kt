package dev.handtrace.core.scene

import dev.handtrace.core.math.Quaternion
import dev.handtrace.core.math.Transform
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.piano.PianoLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

/** Spatial layer: environment frame, geometry probes, scene registry. */
class SpatialTest {

    @Test
    fun `environment frame mirrors the camera y axis and is its own inverse`() {
        val camera = Vec3(120.0, -80.0, 640.0)
        val environment = EnvironmentFrame.fromCamera(camera)
        assertEquals(120.0, environment.x, 1e-9)
        assertEquals(80.0, environment.y, 1e-9)
        assertEquals(640.0, environment.z, 1e-9)
        val back = EnvironmentFrame.toCamera(environment)
        assertEquals(camera.x, back.x, 1e-9)
        assertEquals(camera.y, back.y, 1e-9)
        assertEquals(camera.z, back.z, 1e-9)
    }

    @Test
    fun `orientation conversion flips the rotation axis sign consistently`() {
        val cameraRotation = Quaternion.fromAxisAngle(Vec3.UNIT_Z, PI / 3)
        val environment = EnvironmentFrame.orientationFromCamera(cameraRotation)
        val back = EnvironmentFrame.orientationFromCamera(environment)
        assertTrue(back.angleTo(cameraRotation) < 1e-9)
    }

    @Test
    fun `plane probe measures distance along its normal and reports the footprint`() {
        val plane = SurfaceGeometry.Plane(100.0, 50.0)
        val inFront = plane.probe(Vec3(10.0, 5.0, 25.0))
        assertEquals(25.0, inFront.signedDistance, 1e-9)
        assertTrue(inFront.footprintMargin > 0)
        val penetrated = plane.probe(Vec3(0.0, 0.0, -8.0))
        assertEquals(-8.0, penetrated.signedDistance, 1e-9)
        assertEquals(8.0, SurfaceProbe(-8.0, Vec3.UNIT_Z, Vec3.ZERO, 0.0).depthMm, 1e-9)
        val offFace = plane.probe(Vec3(80.0, 0.0, 10.0))
        assertTrue("past the right edge the footprint margin is negative", offFace.footprintMargin < 0)
    }

    @Test
    fun `box probe is negative inside and positive outside`() {
        val box = SurfaceGeometry.Box(Vec3(100.0, 60.0, 40.0))
        val outside = box.probe(Vec3(0.0, 0.0, 120.0))
        assertEquals(100.0, outside.signedDistance, 1e-9)
        val inside = box.probe(Vec3(0.0, 0.0, 10.0))
        assertEquals(-10.0, inside.signedDistance, 1e-9)
        assertEquals(Vec3.UNIT_Z, inside.normalLocal)
    }

    @Test
    fun `sphere probe matches the analytic distance`() {
        val sphere = SurfaceGeometry.Sphere(40.0)
        assertEquals(10.0, sphere.probe(Vec3(50.0, 0.0, 0.0)).signedDistance, 1e-9)
        assertEquals(-40.0, sphere.probe(Vec3.ZERO).signedDistance, 1e-9)
    }

    @Test
    fun `object probe applies the world transform and uniform scale`() {
        val pad = SceneObject.pad(
            id = "pad",
            label = "Pad",
            widthMm = 100.0,
            heightMm = 100.0,
            position = Vec3(0.0, 0.0, 500.0),
            orientation = Quaternion.fromAxisAngle(Vec3.UNIT_X, PI),
        )
        val twoCmInFront = pad.probe(Vec3(0.0, 0.0, 480.0))
        assertEquals(20.0, twoCmInFront.signedDistanceMm, 1e-6)
        assertEquals(-1.0, twoCmInFront.normalWorld.z, 1e-6)
        // Scaling about the pad's own centre does not change the distance along its normal…
        val scaled = pad.scaledBy(2.0)
        assertEquals(20.0, scaled.probe(Vec3(0.0, 0.0, 480.0)).signedDistanceMm, 1e-6)
        // …but it does grow the face: a point 60 mm off-centre is off the small pad and on the large one.
        val offset = Vec3(60.0, 0.0, 490.0)
        assertTrue("off the 100 mm pad", !pad.probe(offset).insideFootprint)
        assertTrue("on the 200 mm pad", scaled.probe(offset).insideFootprint)
    }

    @Test
    fun `scene keeps object identity and bumps revision on change`() {
        val scene = Scene()
        val pad = SceneObject.pad("a", "A", 50.0, 50.0, Vec3.ZERO)
        scene.register(pad)
        val revision = scene.revision
        assertNotNull(scene.get("a"))
        scene.update("a") { it.translatedBy(Vec3(10.0, 0.0, 0.0)) }
        assertTrue(scene.revision > revision)
        assertEquals(10.0, scene.get("a")!!.transform.position.x, 1e-9)
        scene.remove("a")
        assertNull(scene.get("a"))
        assertEquals(0, scene.size)
    }

    @Test
    fun `near returns objects ordered by surface distance`() {
        val scene = Scene()
        scene.register(SceneObject.pad("far", "Far", 50.0, 50.0, Vec3(0.0, 0.0, 700.0), orientation = Quaternion.fromAxisAngle(Vec3.UNIT_X, PI)))
        scene.register(SceneObject.pad("near", "Near", 50.0, 50.0, Vec3(0.0, 0.0, 500.0), orientation = Quaternion.fromAxisAngle(Vec3.UNIT_X, PI)))
        val hits = scene.near(Vec3(0.0, 0.0, 480.0), 300.0)
        assertEquals(listOf("near", "far"), hits.map { it.first.id })
        val nearest = scene.nearest(Vec3(0.0, 0.0, 480.0), 300.0)
        assertEquals("near", nearest!!.first.id)
        assertNull(scene.nearest(Vec3(0.0, 0.0, 480.0), 5.0))
    }

    @Test
    fun `scene rejects objects outside the query radius`() {
        val scene = Scene()
        scene.register(SceneObject.sphere("ball", "Ball", 30.0, Vec3(0.0, 0.0, 1000.0)))
        assertTrue(scene.near(Vec3.ZERO, 100.0).isEmpty())
        assertEquals(1, scene.near(Vec3(0.0, 0.0, 900.0), 200.0).size)
    }

    @Test
    fun `piano layout places keys left to right facing the camera`() {
        val layout = PianoLayout()
        val keys = layout.objects()
        assertEquals(13, keys.size)
        val white = keys.filter { it.metadata["black"] == "false" }.sortedBy { it.transform.position.x }
        assertEquals(8, white.size)
        assertEquals("C4", white.first().label)
        assertEquals("C5", white.last().label)
        // Every key faces the camera: its world normal points along -Z.
        for (key in keys) {
            val normal = key.transform.orientation.rotate(Vec3.UNIT_Z)
            assertEquals(-1.0, normal.z, 1e-6)
            assertEquals(0.0, normal.x, 1e-6)
        }
        // Black keys sit in front of the white key plane so they win when a fingertip is over both.
        val blackZ = keys.filter { it.metadata["black"] == "true" }.map { it.transform.position.z }.average()
        val whiteZ = white.map { it.transform.position.z }.average()
        assertTrue("black keys are nearer the camera", blackZ < whiteZ)
    }

    @Test
    fun `piano key probes agree with the layout geometry`() {
        val layout = PianoLayout()
        val key = layout.keys.first { it.note == "E4" }
        val obj = layout.objects().first { it.id == key.objectId }
        val centre = obj.transform.position
        val inFront = centre + Vec3(0.0, 0.0, -12.0)
        assertEquals(12.0, obj.probe(inFront).signedDistanceMm, 1e-6)
        val pressed = centre + Vec3(0.0, 0.0, 9.0)
        assertEquals(-9.0, obj.probe(pressed).signedDistanceMm, 1e-6)
        assertTrue(obj.probe(centre).insideFootprint)
    }

    @Test
    fun `transform composition keeps a child assembly rigid`() {
        val parent = Transform(position = Vec3(0.0, 100.0, 500.0), orientation = Quaternion.fromAxisAngle(Vec3.UNIT_Y, PI))
        val childA = parent.composeChild(Transform(position = Vec3(40.0, 0.0, 0.0)))
        val childB = parent.composeChild(Transform(position = Vec3(-40.0, 0.0, 0.0)))
        // Rotation by pi about Y maps +X to -X: the two children swap sides but stay 80 mm apart.
        assertEquals(80.0, childA.position.distanceTo(childB.position), 1e-6)
        assertEquals(500.0, childA.position.z, 1e-6)
    }

    @Test
    fun `capabilities gate behaviour`() {
        val key = SceneObject.pad("k", "K", 20.0, 20.0, Vec3.ZERO)
        assertTrue(key.isPressable)
        assertFalse(key.isGrabbable)
        val block = SceneObject.block("b", "B", Vec3(50.0, 50.0, 50.0), Vec3.ZERO)
        assertTrue(block.isGrabbable)
        assertFalse(block.isPressable)
    }
}

/** Convenience used by the layout tests. */
private fun PianoLayout.objects() = dev.handtrace.core.piano.PianoTool(layout = this).objects()
