package dev.handtrace.core.interaction

import dev.handtrace.core.math.Quaternion
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.Finger
import dev.handtrace.core.scene.Scene
import dev.handtrace.core.scene.SceneObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

/**
 * Interaction layer: the press/release state machine.
 *
 * Every test drives the engine with explicit fingertip samples and an explicit clock, so the assertions are
 * about the state machine's rules — dwell times, hysteresis, tracking loss — and never about wall-clock
 * behaviour.
 *
 * Geometry convention: all pads face the camera (normal −Z) at z = 500, so a fingertip at z = 500 − d is `d`
 * millimetres *in front of* the pad, and z > 500 means it has pressed into the surface.
 */
class InteractionEngineTest {

    private val index = FingertipId(0, Finger.INDEX)
    private val middle = FingertipId(0, Finger.MIDDLE)

    /** Point `distanceMm` in front of a pad plane at [planeZ] (negative = penetrating). */
    private fun at(distanceMm: Double, x: Double = 0.0, y: Double = 0.0, planeZ: Double = 500.0) =
        Vec3(x, y, planeZ - distanceMm)

    private fun padScene(id: String = "pad", z: Double = 500.0, x: Double = 0.0): Scene {
        val scene = Scene()
        scene.register(
            SceneObject.pad(
                id = id,
                label = id,
                widthMm = 200.0,
                heightMm = 200.0,
                position = Vec3(x, 0.0, z),
                orientation = Quaternion.fromAxisAngle(Vec3.UNIT_X, PI),
            ),
        )
        return scene
    }

    private fun tip(
        position: Vec3,
        velocity: Double = 60.0,
        visible: Boolean = true,
        id: FingertipId = index,
    ) = FingertipSample(id = id, position = position, rawPosition = position, velocityMmPerSec = velocity, visible = visible, lastSeenMs = 0L)

    private class Driver(val scene: Scene, val engine: InteractionEngine = InteractionEngine()) {
        var now = 0L
        val all = ArrayList<InteractionEvent>()

        fun frame(samples: List<FingertipSample>, stepMs: Long = 16L): List<InteractionEvent> {
            now += stepMs
            val result = engine.update(samples, scene, now)
            all.addAll(result.events)
            return result.events
        }

        fun presses() = all.filterIsInstance<InteractionEvent.Press>()
        fun releases() = all.filterIsInstance<InteractionEvent.Release>()
        fun contacts() = all.filterIsInstance<InteractionEvent.ContactBegin>()
    }

    @Test
    fun `full sequence idle hover contact pressed released`() {
        val driver = Driver(padScene())

        driver.frame(listOf(tip(at(100.0)))) // far away
        assertEquals(InteractionState.IDLE, driver.engine.stateOf(index, "pad"))

        driver.frame(listOf(tip(at(20.0)))) // 20 mm: hover
        assertEquals(InteractionState.HOVER, driver.engine.stateOf(index, "pad"))

        driver.frame(listOf(tip(at(8.0)))) // inside contact range, dwell starts
        driver.frame(listOf(tip(at(6.0)))) // second frame: contact confirmed
        assertEquals(InteractionState.CONTACT, driver.engine.stateOf(index, "pad"))
        assertTrue(driver.contacts().isNotEmpty())

        repeat(6) { driver.frame(listOf(tip(at(-12.0)))) } // 12 mm deep, past the press dwell
        assertEquals(InteractionState.PRESSED, driver.engine.stateOf(index, "pad"))
        assertEquals(1, driver.presses().size)

        driver.frame(listOf(tip(at(20.0)))) // lifted away
        assertEquals(1, driver.releases().size)
        assertEquals(ReleaseReason.LIFTED, driver.releases().first().reason)
        assertTrue(driver.engine.stateOf(index, "pad") != InteractionState.PRESSED)
    }

    @Test
    fun `hovering near but not touching never presses`() {
        val driver = Driver(padScene())
        repeat(40) { i ->
            val distance = 20.0 + if (i % 2 == 0) 1.5 else -1.5
            driver.frame(listOf(tip(at(distance))))
        }
        assertTrue(driver.presses().isEmpty())
        assertEquals(0, driver.engine.pressCount)
    }

    @Test
    fun `a single noisy frame does not create contact`() {
        val driver = Driver(padScene())
        driver.frame(listOf(tip(at(20.0)))) // hover
        driver.frame(listOf(tip(at(8.0)))) // one frame inside contact range
        driver.frame(listOf(tip(at(60.0)))) // back out
        assertTrue(driver.contacts().isEmpty())
        assertEquals(InteractionState.IDLE, driver.engine.stateOf(index, "pad"))
    }

    @Test
    fun `hysteresis prevents chatter at the hover threshold`() {
        val driver = Driver(padScene())
        driver.frame(listOf(tip(at(25.0)))) // inside hover-enter (40 mm)
        assertEquals(InteractionState.HOVER, driver.engine.stateOf(index, "pad"))
        // 45 mm out is beyond hover-enter but inside hover-exit (55 mm): stay hovering.
        driver.frame(listOf(tip(at(45.0))))
        assertEquals(InteractionState.HOVER, driver.engine.stateOf(index, "pad"))
        driver.frame(listOf(tip(at(70.0))))
        assertEquals(InteractionState.IDLE, driver.engine.stateOf(index, "pad"))
    }

    @Test
    fun `a fast swipe through the surface does not press`() {
        val driver = Driver(padScene())
        driver.frame(listOf(tip(at(20.0))))
        driver.frame(listOf(tip(at(5.0), velocity = 2400.0)))
        repeat(6) { driver.frame(listOf(tip(at(-15.0), velocity = 2400.0))) }
        assertTrue("no press while moving too fast", driver.presses().isEmpty())
        assertTrue(driver.engine.suppressedPressCount > 0)
    }

    @Test
    fun `holding a key produces exactly one press`() {
        val driver = Driver(padScene())
        pressAndHold(driver)
        repeat(120) { driver.frame(listOf(tip(at(-12.0)))) } // two seconds
        assertEquals(1, driver.presses().size)
        assertTrue(driver.releases().isEmpty())
    }

    @Test
    fun `release fires once and a re-press needs the retrigger window`() {
        val driver = Driver(padScene())
        pressAndHold(driver)
        driver.frame(listOf(tip(at(20.0)))) // release
        assertEquals(1, driver.releases().size)
        driver.frame(listOf(tip(at(-12.0))))
        driver.frame(listOf(tip(at(-12.0))))
        assertEquals("no second press inside the retrigger window", 1, driver.presses().size)
        repeat(10) { driver.frame(listOf(tip(at(-12.0)))) }
        assertEquals(2, driver.presses().size)
    }

    @Test
    fun `losing the fingertip force-releases after the grace window`() {
        val driver = Driver(padScene())
        pressAndHold(driver)
        driver.frame(listOf(tip(at(-12.0), visible = false)))
        assertEquals(InteractionState.LOST_TRACKING, driver.engine.stateOf(index, "pad"))
        assertTrue("still holding inside the grace window", driver.releases().isEmpty())
        var guard = 0
        while (driver.releases().isEmpty() && guard++ < 30) {
            driver.frame(listOf(tip(at(-12.0), visible = false)))
        }
        assertEquals(1, driver.releases().size)
        assertEquals(ReleaseReason.TRACKING_LOST, driver.releases().first().reason)
        assertEquals(InteractionState.IDLE, driver.engine.stateOf(index, "pad"))
    }

    @Test
    fun `a recovered fingertip never resumes a press without a new contact`() {
        val driver = Driver(padScene())
        pressAndHold(driver)
        repeat(20) { driver.frame(listOf(tip(at(-12.0), visible = false))) }
        assertEquals(1, driver.releases().size)
        val pressesBefore = driver.presses().size
        // The finger comes back already deep inside the surface: it must not press again on its own.
        repeat(20) { driver.frame(listOf(tip(at(-12.0)))) }
        assertTrue(driver.engine.stateOf(index, "pad") != InteractionState.PRESSED)
        assertEquals(pressesBefore, driver.presses().size)
        // Lifting clear of the surface re-arms it, and a normal approach then presses again.
        driver.frame(listOf(tip(at(40.0))))
        driver.frame(listOf(tip(at(8.0))))
        driver.frame(listOf(tip(at(6.0))))
        repeat(6) { driver.frame(listOf(tip(at(-12.0)))) }
        assertEquals(pressesBefore + 1, driver.presses().size)
    }

    @Test
    fun `two fingertips hold two different pads independently`() {
        val scene = Scene()
        scene.register(SceneObject.pad("left", "L", 60.0, 60.0, Vec3(-40.0, 0.0, 500.0), orientation = Quaternion.fromAxisAngle(Vec3.UNIT_X, PI)))
        scene.register(SceneObject.pad("right", "R", 60.0, 60.0, Vec3(40.0, 0.0, 500.0), orientation = Quaternion.fromAxisAngle(Vec3.UNIT_X, PI)))
        val driver = Driver(scene)

        driver.frame(listOf(tip(at(20.0, x = -40.0), id = index), tip(at(20.0, x = 40.0), id = middle)))
        driver.frame(listOf(tip(at(8.0, x = -40.0), id = index), tip(at(8.0, x = 40.0), id = middle)))
        driver.frame(listOf(tip(at(6.0, x = -40.0), id = index), tip(at(6.0, x = 40.0), id = middle)))
        repeat(6) { driver.frame(listOf(tip(at(-12.0, x = -40.0), id = index), tip(at(-12.0, x = 40.0), id = middle))) }

        assertEquals(2, driver.presses().size)
        assertEquals(InteractionState.PRESSED, driver.engine.stateOf(index, "left"))
        assertEquals(InteractionState.PRESSED, driver.engine.stateOf(middle, "right"))

        // Release the index finger only: the middle finger's press must survive.
        driver.frame(listOf(tip(at(20.0, x = -40.0), id = index), tip(at(-12.0, x = 40.0), id = middle)))
        assertEquals(1, driver.releases().size)
        assertEquals("left", driver.releases().first().objectId)
        assertEquals(InteractionState.PRESSED, driver.engine.stateOf(middle, "right"))
    }

    @Test
    fun `one fingertip never presses two overlapping surfaces`() {
        val scene = Scene()
        scene.register(SceneObject.pad("front", "F", 100.0, 100.0, Vec3(0.0, 0.0, 500.0), orientation = Quaternion.fromAxisAngle(Vec3.UNIT_X, PI)))
        scene.register(SceneObject.pad("back", "B", 100.0, 100.0, Vec3(0.0, 0.0, 505.0), orientation = Quaternion.fromAxisAngle(Vec3.UNIT_X, PI)))
        val driver = Driver(scene)
        driver.frame(listOf(tip(at(20.0))))
        driver.frame(listOf(tip(at(8.0))))
        driver.frame(listOf(tip(at(6.0))))
        repeat(6) { driver.frame(listOf(tip(at(-12.0)))) }
        assertEquals("exactly one press across both pads", 1, driver.presses().size)
        assertEquals("the nearer pad wins", "front", driver.presses().first().objectId)
    }

    @Test
    fun `a hand behind a pad is not near it`() {
        val driver = Driver(padScene())
        // 60 mm behind the pad (larger z) is beyond the one-sided limit: no hover, no press.
        repeat(10) { driver.frame(listOf(tip(Vec3(0.0, 0.0, 560.0)))) }
        assertEquals(InteractionState.IDLE, driver.engine.stateOf(index, "pad"))
        assertTrue(driver.presses().isEmpty())
    }

    @Test
    fun `removing a pressed object releases it`() {
        val driver = Driver(padScene())
        pressAndHold(driver)
        driver.scene.remove("pad")
        driver.frame(listOf(tip(at(-12.0))))
        assertEquals(1, driver.releases().size)
        assertEquals(ReleaseReason.OBJECT_REMOVED, driver.releases().first().reason)
    }

    @Test
    fun `engine reports per finger state for the UI`() {
        val driver = Driver(padScene())
        pressAndHold(driver)
        val snapshot = driver.engine.snapshot(driver.now)
        val state = snapshot.first { it.objectId == "pad" }
        assertEquals(index, state.finger)
        assertEquals(InteractionState.PRESSED, state.state)
        assertFalse(snapshot.isEmpty())
    }

    private fun pressAndHold(driver: Driver) {
        driver.frame(listOf(tip(at(20.0))))
        driver.frame(listOf(tip(at(8.0))))
        driver.frame(listOf(tip(at(6.0))))
        repeat(6) { driver.frame(listOf(tip(at(-12.0)))) }
        assertTrue("setup: expected a press", driver.presses().isNotEmpty())
    }
}
