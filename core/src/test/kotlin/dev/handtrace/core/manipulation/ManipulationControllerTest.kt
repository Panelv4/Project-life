package dev.handtrace.core.manipulation

import dev.handtrace.core.interaction.HandPose
import dev.handtrace.core.math.Quaternion
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.scene.Scene
import dev.handtrace.core.scene.SceneObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

/**
 * Manipulation layer: grab/move/rotate/resize with stable transforms and constraints.
 *
 * The box used here is 60 mm on a side, centred at z = 600, so its front face is at z = 570. A pinch point a
 * couple of millimetres inside that face grabs it.
 */
class ManipulationControllerTest {

    private val boxId = "box"

    private fun scene(): Scene {
        val scene = Scene()
        scene.register(SceneObject.block(boxId, "Box", Vec3(60.0, 60.0, 60.0), Vec3(0.0, 0.0, 600.0)))
        return scene
    }

    private fun pose(
        pinch: Vec3? = Vec3(0.0, 0.0, 568.0),
        pinchDistance: Double = 30.0,
        orientation: Quaternion = Quaternion.IDENTITY,
        velocity: Double = 200.0,
    ) = HandPose(
        palmCentre = Vec3(0.0, 0.0, 480.0),
        orientation = orientation,
        pinchMidpoint = pinch,
        pinchDistanceMm = if (pinch == null) null else pinchDistance,
        pinchClosed = pinch != null && pinchDistance <= 55.0,
        fingerSpreadMm = 90.0,
        velocityMmPerSec = velocity,
    )

    private class Driver(val scene: Scene, val controller: ManipulationController = ManipulationController()) {
        var now = 0L
        val frames = ArrayList<ManipulationFrame>()

        fun step(pose: HandPose): ManipulationFrame {
            now += 16
            val frame = controller.update(listOf(pose), scene, now)
            frames.add(frame)
            return frame
        }

        fun grab(pose: HandPose = HandPose(
            palmCentre = Vec3(0.0, 0.0, 480.0),
            orientation = Quaternion.IDENTITY,
            pinchMidpoint = Vec3(0.0, 0.0, 568.0),
            pinchDistanceMm = 30.0,
            pinchClosed = true,
            fingerSpreadMm = 90.0,
            velocityMmPerSec = 200.0,
        )) {
            step(pose)
        }
    }

    @Test
    fun `grabbing does not move the object`() {
        val scene = scene()
        val before = scene.get(boxId)!!.transform
        val controller = ManipulationController()
        val frame = controller.update(listOf(pose()), scene, 16)
        assertTrue(frame.grabbedThisFrame)
        assertEquals(before.position, scene.get(boxId)!!.transform.position)
        assertEquals(before.orientation, scene.get(boxId)!!.transform.orientation)
        assertEquals(ManipulationMode.MOVE, controller.mode)
        assertEquals(boxId, controller.selectedObjectId)
    }

    @Test
    fun `moving the hand moves the grabbed object and keeps the grabbed point under the hand`() {
        val scene = scene()
        val driver = Driver(scene)
        driver.grab()
        // 2 mm per frame: the smoothing lag for a *moving* hand is v·(1−gain)/gain ≈ 1 mm.
        repeat(20) { i -> driver.step(pose(pinch = Vec3(2.0 * (i + 1), 0.0, 568.0))) }
        val obj = scene.get(boxId)!!
        assertEquals("follows the hand in x", 40.0, obj.transform.position.x, 2.0)
        // The grabbed local point is still the one under the pinch.
        val heldWorld = obj.transform.toWorld(driver.controller.grab!!.grabLocalOffset)
        assertEquals("no drift between hand and object", 3.0, heldWorld.distanceTo(Vec3(40.0, 0.0, 568.0)), 3.0)
    }

    @Test
    fun `opening the pinch releases the object where it is`() {
        val scene = scene()
        val driver = Driver(scene)
        driver.grab()
        repeat(5) { i -> driver.step(pose(pinch = Vec3(6.0 * (i + 1), 0.0, 568.0))) }
        val held = scene.get(boxId)!!.transform
        val frame = driver.step(pose(pinch = Vec3(30.0, 0.0, 568.0), pinchDistance = 95.0))
        assertTrue(frame.releasedThisFrame)
        assertNull(driver.controller.grab)
        assertEquals("no snap back on release", held.position, scene.get(boxId)!!.transform.position)
        // Further hand motion does nothing.
        driver.step(pose(pinch = Vec3(200.0, 0.0, 568.0), pinchDistance = 95.0))
        assertEquals(held.position, scene.get(boxId)!!.transform.position)
    }

    @Test
    fun `twisting the hand rotates the object about the grabbed point`() {
        val scene = scene()
        val driver = Driver(scene)
        driver.grab()
        val before = scene.get(boxId)!!.transform
        val twist = Quaternion.fromAxisAngle(Vec3.UNIT_Y, Math.toRadians(25.0))
        val frame = driver.step(pose(orientation = twist))
        val after = scene.get(boxId)!!.transform
        assertEquals(ManipulationMode.ROTATE, frame.mode)
        assertTrue("orientation changed", after.orientation.angleTo(before.orientation) > 0.01)
        assertTrue("rotation is clamped per frame", Math.toDegrees(after.orientation.angleTo(before.orientation)) <= 12.5)
    }

    @Test
    fun `hand tremor below the deadzone does not rotate`() {
        val scene = scene()
        val driver = Driver(scene)
        driver.grab()
        val before = scene.get(boxId)!!.transform
        val tremor = Quaternion.fromAxisAngle(Vec3.UNIT_Y, Math.toRadians(1.0))
        repeat(5) { driver.step(pose(orientation = tremor)) }
        assertEquals(before.orientation, scene.get(boxId)!!.transform.orientation)
    }

    @Test
    fun `opening thumb and index resizes the object`() {
        val scene = scene()
        val driver = Driver(scene)
        driver.grab()
        repeat(4) { driver.step(pose(pinchDistance = 45.0)) }
        val obj = scene.get(boxId)!!
        assertTrue("object grew", obj.transform.scale.x > 1.1)
        assertTrue("resize is rate limited", obj.transform.scale.x < 2.0)
        assertTrue("uniform scale is preserved", abs(obj.transform.scale.x - obj.transform.scale.y) < 1e-9)
    }

    @Test
    fun `scale limits are enforced`() {
        val scene = scene()
        val controller = ManipulationController(ManipulationConfig(maxScaleFactor = 1.3))
        val driver = Driver(scene, controller)
        driver.grab()
        repeat(30) { driver.step(pose(pinchDistance = 54.0)) }
        assertTrue(scene.get(boxId)!!.transform.scale.x <= 1.3 + 1e-9)
    }

    @Test
    fun `bounds keep the object inside the workspace`() {
        val scene = scene()
        val config = ManipulationConfig(bounds = ManipulationConfig.Bounds(Vec3(-20.0, -20.0, 550.0), Vec3(20.0, 20.0, 650.0)))
        val controller = ManipulationController(config)
        val driver = Driver(scene, controller)
        driver.grab()
        // Move the hand in 20 mm steps: a grab is released by a single-frame jump, not by travel.
        repeat(20) { i -> driver.step(pose(pinch = Vec3(20.0 * (i + 1), 0.0, 568.0))) }
        assertEquals(20.0, scene.get(boxId)!!.transform.position.x, 1e-6)
    }

    @Test
    fun `objects cannot be dragged into each other`() {
        val scene = scene()
        scene.register(SceneObject.block("other", "Other", Vec3(40.0, 40.0, 40.0), Vec3(130.0, 0.0, 600.0)))
        val driver = Driver(scene)
        driver.grab()
        repeat(20) { i -> driver.step(pose(pinch = Vec3(6.5 * (i + 1), 0.0, 568.0))) }
        val spacing = scene.get(boxId)!!.transform.position.distanceTo(scene.get("other")!!.transform.position)
        assertTrue("spacing ${spacing}mm is respected", spacing >= 70.0 - 1e-6)
    }

    @Test
    fun `a single-frame tracking jump drops the object instead of dragging it`() {
        val scene = scene()
        val driver = Driver(scene)
        driver.grab()
        val held = scene.get(boxId)!!.transform
        val frame = driver.step(pose(pinch = Vec3(300.0, 0.0, 568.0)))
        assertTrue("the grab is abandoned", frame.releasedThisFrame)
        assertEquals(held.position, scene.get(boxId)!!.transform.position)
    }

    @Test
    fun `a fast hand cannot grab`() {
        val scene = scene()
        val controller = ManipulationController()
        val frame = controller.update(listOf(pose(velocity = 2600.0)), scene, 16)
        assertTrue(frame.objectId == null)
        assertEquals(1, controller.rejectedGrabCount)
        assertNull(controller.grab)
    }

    @Test
    fun `pressable only objects cannot be grabbed`() {
        val scene = Scene()
        scene.register(
            SceneObject.pad("pad", "Pad", 100.0, 100.0, Vec3(0.0, 0.0, 570.0), orientation = Quaternion.fromAxisAngle(Vec3.UNIT_X, PI)),
        )
        val controller = ManipulationController()
        val frame = controller.update(listOf(pose(pinch = Vec3(0.0, 0.0, 568.0))), scene, 16)
        assertNull(frame.objectId)
        assertEquals(0, controller.grabCount)
    }

    @Test
    fun `an object beyond the grab distance is not grabbed`() {
        val scene = scene()
        val controller = ManipulationController()
        val frame = controller.update(listOf(pose(pinch = Vec3(0.0, 0.0, 500.0))), scene, 16)
        assertNull(frame.objectId)
    }

    @Test
    fun `losing the hand releases the grab without moving the object`() {
        val scene = scene()
        val driver = Driver(scene)
        driver.grab()
        val held = scene.get(boxId)!!.transform
        val frame = driver.step(pose(pinch = null))
        assertTrue(frame.releasedThisFrame)
        assertEquals(held.position, scene.get(boxId)!!.transform.position)
        assertNotNull(scene.get(boxId))
    }

    @Test
    fun `manipulation reports the object it changed`() {
        val scene = scene()
        val driver = Driver(scene)
        driver.grab()
        val frame = driver.step(pose(pinch = Vec3(0.0, 0.0, 568.0), orientation = Quaternion.fromAxisAngle(Vec3.UNIT_X, 0.4)))
        assertEquals(listOf(boxId), frame.changed)
        assertEquals(boxId, frame.objectId)
    }

    @Test
    fun `reset clears the grab and the selection`() {
        val scene = scene()
        val controller = ManipulationController()
        controller.update(listOf(pose()), scene, 16)
        assertNotNull(controller.grab)
        controller.reset()
        assertNull(controller.grab)
        assertNull(controller.selectedObjectId)
    }
}
