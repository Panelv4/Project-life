package dev.handtrace.core.environment

import dev.handtrace.core.interaction.HandPose
import dev.handtrace.core.interaction.InteractionEvent
import dev.handtrace.core.interaction.InteractionState
import dev.handtrace.core.math.Quaternion
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.scene.ObjectCapability
import dev.handtrace.core.scene.ObjectKind
import dev.handtrace.core.scene.SceneObject
import dev.handtrace.core.scene.SurfaceGeometry
import dev.handtrace.core.support.EnvironmentHarness
import dev.handtrace.core.support.EnvironmentHarness.Companion.INDEX
import dev.handtrace.core.support.EnvironmentHarness.Companion.MIDDLE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Environment layer: the coordinator that ties scene, interaction, manipulation and tools together.
 *
 * These are integration tests: they feed the environment the same way the app does (fingertip positions in
 * millimetres plus hand poses) and check what a user would observe — a note, a command, a selected object,
 * a moved block, silence when tracking dies.
 */
class VirtualEnvironmentTest {

    private fun environment(
        onCommand: (EnvironmentCommand) -> Unit = {},
    ): EnvironmentHarness = EnvironmentHarness(VirtualEnvironment.standard(onCommand = onCommand))

    @Test
    fun `standard environment contains the piano and the control panel`() {
        val environment = VirtualEnvironment.standard()
        assertNotNull(environment.tool("piano"))
        assertNotNull(environment.tool("panel"))
        assertTrue(environment.scene.size >= 18)
        assertTrue(environment.scene.pressable().all { it.isPressable })
    }

    @Test
    fun `pressing a virtual button emits its command`() {
        val commands = ArrayList<EnvironmentCommand>()
        val harness = environment { commands.add(it) }
        val button = harness.environment.scene.get(ControlPanelTool.objectId(EnvironmentCommand.TOGGLE_LANDMARKS))!!
        val centre = button.transform.position
        harness.place(INDEX, centre + Vec3(0.0, 0.0, -20.0))
        harness.moveTo(INDEX, centre + Vec3(0.0, 0.0, -8.0), steps = 2)
        harness.moveTo(INDEX, centre + Vec3(0.0, 0.0, 12.0), steps = 3)
        harness.hold(8)
        assertEquals(listOf(EnvironmentCommand.TOGGLE_LANDMARKS), commands)
    }

    @Test
    fun `pressing a selectable object selects it`() {
        val harness = environment()
        val x = harness.environment.scene.get("piano.key.60")!!.transform.position.x
        harness.place(INDEX, Vec3(x, 0.0, 530.0))
        harness.moveTo(INDEX, Vec3(x, 0.0, 562.0), steps = 5)
        harness.hold(8)
        assertEquals("piano.key.60", harness.lastFrame.selectedObjectId)
        assertEquals("piano.key.60", harness.environment.selectedObjectId)
    }

    @Test
    fun `fingertip distances to the scene are reported for the UI`() {
        val harness = environment()
        val x = harness.environment.scene.get("piano.key.60")!!.transform.position.x
        harness.place(INDEX, Vec3(x, 0.0, 510.0))
        harness.hold(3)
        val distance = harness.lastFrame.fingertipDistancesMm[INDEX]
        assertNotNull("the indicator has a distance", distance)
        assertTrue("distance is positive in front of the key", distance!! > 20.0 && distance < 60.0)
        assertEquals(1, harness.lastFrame.activeFingertips)
    }

    @Test
    fun `a custom tool needs no engine changes`() {
        // This is the extensibility contract: objects + a handler, installed at runtime.
        class CountingTool : VirtualTool {
            override val id = "counter"
            override val displayName = "Counter"
            var presses = 0
            override fun objects(): List<SceneObject> = listOf(
                SceneObject(
                    id = "counter.ball",
                    label = "Ball",
                    kind = ObjectKind.SPHERE,
                    geometry = SurfaceGeometry.Sphere(30.0),
                    transform = dev.handtrace.core.math.Transform(position = Vec3(200.0, 0.0, 600.0)),
                    capabilities = setOf(ObjectCapability.PRESSABLE, ObjectCapability.SELECTABLE),
                ),
            )

            override fun owns(objectId: String) = objectId == "counter.ball"

            override fun onInteraction(event: InteractionEvent) {
                if (event is InteractionEvent.Press) presses++
            }
        }

        val tool = CountingTool()
        val scene = dev.handtrace.core.scene.Scene()
        val environment = VirtualEnvironment(scene = scene)
        environment.install(tool)
        val harness = EnvironmentHarness(environment)
        harness.place(INDEX, Vec3(200.0, 0.0, 540.0))
        harness.moveTo(INDEX, Vec3(200.0, 0.0, 570.0), steps = 3)
        harness.moveTo(INDEX, Vec3(200.0, 0.0, 580.0), steps = 3)
        harness.hold(8)
        assertEquals(1, tool.presses)
        assertEquals("counter.ball", harness.lastFrame.selectedObjectId)
    }

    @Test
    fun `grabbing a block through the environment moves it`() {
        val scene = dev.handtrace.core.scene.Scene()
        scene.register(SceneObject.block("cube", "Cube", Vec3(60.0, 60.0, 60.0), Vec3(0.0, 0.0, 600.0)))
        val environment = VirtualEnvironment(scene = scene)
        val harness = EnvironmentHarness(environment)

        fun pinch(x: Double, distance: Double = 30.0) = HandPose(
            palmCentre = Vec3(x, 0.0, 480.0),
            orientation = Quaternion.IDENTITY,
            pinchMidpoint = Vec3(x, 0.0, 568.0),
            pinchDistanceMm = distance,
            pinchClosed = distance <= 55.0,
            fingerSpreadMm = 90.0,
            velocityMmPerSec = 150.0,
        )

        harness.handPoses = listOf(pinch(0.0))
        harness.step()
        assertEquals("cube", harness.lastFrame.grabbedObjectId)
        repeat(8) { i ->
            harness.handPoses = listOf(pinch(6.0 * (i + 1)))
            harness.step()
        }
        val moved = scene.get("cube")!!
        assertTrue("the cube followed the hand", moved.transform.position.x > 20.0)
        assertEquals("the cube keeps its identity", "cube", moved.id)
        harness.handPoses = listOf(pinch(48.0, distance = 95.0))
        harness.step()
        assertNull(harness.lastFrame.grabbedObjectId)
        val restingX = scene.get("cube")!!.transform.position.x
        harness.handPoses = listOf(pinch(300.0, distance = 95.0))
        harness.step()
        assertEquals("released objects stay where they were left", restingX, scene.get("cube")!!.transform.position.x, 1e-9)
    }

    @Test
    fun `tracking loss releases presses and stops manipulation`() {
        val scene = dev.handtrace.core.scene.Scene()
        scene.register(SceneObject.block("cube", "Cube", Vec3(60.0, 60.0, 60.0), Vec3(0.0, 0.0, 600.0)))
        val environment = VirtualEnvironment(scene = scene)
        val harness = EnvironmentHarness(environment)
        val pose = HandPose(
            palmCentre = Vec3(0.0, 0.0, 480.0),
            orientation = Quaternion.IDENTITY,
            pinchMidpoint = Vec3(0.0, 0.0, 568.0),
            pinchDistanceMm = 30.0,
            pinchClosed = true,
            fingerSpreadMm = 90.0,
            velocityMmPerSec = 100.0,
        )
        harness.handPoses = listOf(pose)
        harness.step()
        assertNotNull(harness.lastFrame.grabbedObjectId)

        harness.trackingOk = false
        harness.hold(3)
        assertNull("the grab is cancelled immediately", harness.lastFrame.grabbedObjectId)
        val inactive = harness.lastFrame
        assertTrue("no fingertip is reported as active", inactive.activeFingertips == 0)
        assertTrue(
            "nothing is pressed or in contact while tracking is lost",
            inactive.states.none { it.state == InteractionState.PRESSED || it.state == InteractionState.CONTACT },
        )
    }

    @Test
    fun `identical input produces identical events`() {
        fun run(): List<String> {
            val events = ArrayList<String>()
            val environment = VirtualEnvironment.standard(pianoListener = { events.add("${it::class.simpleName}:${it.midi}@${it.atMs}") })
            val harness = EnvironmentHarness(environment)
            val x = environment.scene.get("piano.key.60")!!.transform.position.x
            harness.place(INDEX, Vec3(x, 0.0, 530.0))
            harness.moveTo(INDEX, Vec3(x, 0.0, 562.0), steps = 5)
            harness.hold(8)
            harness.moveTo(INDEX, Vec3(x, 0.0, 530.0), steps = 4)
            harness.hold(4)
            return events
        }
        val first = run()
        val second = run()
        assertEquals(first, second)
        assertTrue(first.any { it.startsWith("NoteOn") })
        assertTrue(first.any { it.startsWith("NoteOff") })
    }

    @Test
    fun `one finger per object keeps simultaneous touches independent`() {
        val harness = environment()
        val c = harness.environment.scene.get("piano.key.60")!!.transform.position.x
        val d = harness.environment.scene.get("piano.key.62")!!.transform.position.x
        harness.place(INDEX, Vec3(c, 0.0, 530.0))
        harness.place(MIDDLE, Vec3(d, 0.0, 530.0))
        harness.moveTo(INDEX, Vec3(c, 0.0, 562.0), steps = 5)
        harness.moveTo(MIDDLE, Vec3(d, 0.0, 562.0), steps = 5)
        harness.hold(8)
        val pressed = harness.lastFrame.states.filter { it.state == InteractionState.PRESSED }.map { it.objectId }.toSet()
        assertEquals(setOf("piano.key.60", "piano.key.62"), pressed)
        assertEquals(2, harness.presses().size)
    }

    @Test
    fun `reset returns the environment to a clean state`() {
        val harness = environment()
        val x = harness.environment.scene.get("piano.key.60")!!.transform.position.x
        harness.place(INDEX, Vec3(x, 0.0, 530.0))
        harness.moveTo(INDEX, Vec3(x, 0.0, 562.0), steps = 5)
        harness.hold(8)
        harness.environment.reset()
        assertNull(harness.environment.selectedObjectId)
        assertTrue(harness.environment.engine.snapshot().isEmpty())
        // The scene itself survives a reset: objects keep their identity.
        assertNotNull(harness.environment.scene.get("piano.key.60"))
    }
}
