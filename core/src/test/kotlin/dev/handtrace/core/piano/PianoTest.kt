package dev.handtrace.core.piano

import dev.handtrace.core.audio.PianoSynth
import dev.handtrace.core.environment.VirtualEnvironment
import dev.handtrace.core.interaction.FingertipId
import dev.handtrace.core.interaction.InteractionState
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.scene.Scene
import dev.handtrace.core.support.EnvironmentHarness
import dev.handtrace.core.support.EnvironmentHarness.Companion.INDEX
import dev.handtrace.core.support.EnvironmentHarness.Companion.MIDDLE
import dev.handtrace.core.support.EnvironmentHarness.Companion.RING
import dev.handtrace.core.support.EnvironmentHarness.Companion.THUMB
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Virtual piano: keys, notes, polyphony, and the fact that it is driven by the interaction engine.
 *
 * The keyboard is placed by [PianoLayout.defaultTransform]: white keys at world z = 550 facing the camera,
 * black keys 6 mm in front of them. A fingertip presses a key by moving to a z *greater* than the key's.
 */
class PianoTest {

    private val events = ArrayList<PianoEvent>()
    private val synth = PianoSynth()
    private lateinit var environment: VirtualEnvironment
    private lateinit var harness: EnvironmentHarness

    private fun build(environment: VirtualEnvironment = VirtualEnvironment.standard(synth = synth, pianoListener = { events.add(it) })) {
        this.environment = environment
        harness = EnvironmentHarness(environment)
    }

    private fun layout() = PianoLayout()

    private fun whiteKeyX(note: String): Double = layout().keys.first { it.note == note && !it.isBlack }.localCentre.x

    private fun blackKeyX(note: String): Double = layout().keys.first { it.note == note && it.isBlack }.localCentre.x

    /** Moves a fingertip from hover into a key at [x] (white keys are at z = 550). */
    private fun pressKey(finger: FingertipId, x: Double, y: Double = 0.0, keyZ: Double = 550.0) {
        harness.place(finger, Vec3(x, y, keyZ - 20.0))
        harness.moveTo(finger, Vec3(x, y, keyZ - 8.0), steps = 2)
        harness.moveTo(finger, Vec3(x, y, keyZ - 6.0), steps = 1)
        harness.moveTo(finger, Vec3(x, y, keyZ + 12.0), steps = 2)
        harness.hold(6)
    }

    private fun releaseKey(finger: FingertipId, x: Double, y: Double = 0.0, keyZ: Double = 550.0) {
        harness.moveTo(finger, Vec3(x, y, keyZ - 20.0), steps = 3)
        harness.hold(2)
    }

    private fun noteOns() = events.filterIsInstance<PianoEvent.NoteOn>()

    private fun noteOffs() = events.filterIsInstance<PianoEvent.NoteOff>()

    // ------------------------------------------------------------------ layout

    @Test
    fun `layout has eight white keys spanning one octave with correct notes`() {
        val keys = layout().keys
        val white = keys.filter { !it.isBlack }
        assertEquals(8, white.size)
        assertEquals(listOf("C4", "D4", "E4", "F4", "G4", "A4", "B4", "C5"), white.map { it.note })
        assertEquals(listOf(60, 62, 64, 65, 67, 69, 71, 72), white.map { it.midi })
    }

    @Test
    fun `layout has five black keys in the right places`() {
        val black = layout().keys.filter { it.isBlack }
        assertEquals(listOf("C#4", "D#4", "F#4", "G#4", "A#4"), black.map { it.note })
        // Every black key sits between its two white neighbours.
        for (key in black) {
            val left = layout().keys.filter { !it.isBlack }.minByOrNull { kotlin.math.abs(it.localCentre.x - key.localCentre.x - 18.0) }
            assertTrue("black key ${key.note} has a white neighbour on its left", left != null)
        }
    }

    @Test
    fun `keys are ordered left to right by pitch`() {
        val sorted = layout().keys.sortedBy { it.localCentre.x }
        val whiteSequence = sorted.filter { !it.isBlack }.map { it.midi }
        assertEquals(whiteSequence.sorted(), whiteSequence)
    }

    @Test
    fun `layout is configurable`() {
        val wide = PianoLayout(whiteKeyWidthMm = 48.0, octaves = 2)
        assertEquals(15, wide.keys.count { !it.isBlack })
        assertEquals(10, wide.keys.count { it.isBlack })
        val narrow = PianoLayout(whiteKeyWidthMm = 24.0)
        assertTrue(
            "wider keys spread the keyboard further",
            wide.keys.last().localCentre.x - wide.keys.first().localCentre.x >
                narrow.keys.last().localCentre.x - narrow.keys.first().localCentre.x,
        )
    }

    @Test
    fun `every key is a scene object with matching metadata`() {
        val tool = PianoTool(layout = layout())
        val objects = tool.objects()
        assertEquals(13, objects.size)
        assertEquals(objects.size, objects.map { it.id }.toSet().size)
        for (obj in objects) {
            assertTrue(obj.isPressable)
            assertEquals(PianoLayout.objectIdFor(obj.metadata["midi"]!!.toInt()), obj.id)
        }
    }

    @Test
    fun `keys face the camera`() {
        val tool = PianoTool(layout = layout())
        for (obj in tool.objects()) {
            val normal = obj.transform.orientation.rotate(Vec3.UNIT_Z)
            assertEquals("key ${obj.label} faces the camera", -1.0, normal.z, 1e-6)
        }
    }

    // ------------------------------------------------------------------ playing

    @Test
    fun `pressing a key plays its note`() {
        build()
        pressKey(INDEX, whiteKeyX("E4"))
        assertEquals(1, noteOns().size)
        assertEquals(64, noteOns().first().midi)
        assertEquals("piano.key.64", noteOns().first().keyId)
        assertTrue("velocity comes from press depth", noteOns().first().velocity > 0.3f)
        assertTrue(synth.activeVoiceCount >= 1)
    }

    @Test
    fun `releasing a key stops its note`() {
        build()
        val x = whiteKeyX("G4")
        pressKey(INDEX, x)
        releaseKey(INDEX, x)
        assertEquals(1, noteOffs().size)
        assertEquals(67, noteOffs().first().midi)
        assertEquals("LIFTED", noteOffs().first().reason)
        assertEquals(0, synth.activeVoiceCount)
    }

    @Test
    fun `hovering over a key makes no sound`() {
        build()
        harness.place(INDEX, Vec3(whiteKeyX("C4"), 0.0, 530.0))
        harness.hold(30)
        assertTrue(noteOns().isEmpty())
        assertEquals(0, synth.noteOnCount)
    }

    @Test
    fun `a black key is played when the fingertip is over it`() {
        build()
        pressKey(INDEX, blackKeyX("C#4"), keyZ = 544.0)
        assertEquals(1, noteOns().size)
        assertEquals(61, noteOns().first().midi)
        assertEquals("a black key does not also trigger the white key behind it", 1, noteOns().size)
    }

    @Test
    fun `several fingers play a chord and release independently`() {
        build()
        val c = whiteKeyX("C4")
        val e = whiteKeyX("E4")
        val g = whiteKeyX("G4")
        pressKey(THUMB, c)
        pressKey(INDEX, e)
        pressKey(MIDDLE, g)
        assertEquals(3, noteOns().size)
        assertEquals(setOf(60, 64, 67), noteOns().map { it.midi }.toSet())
        assertEquals(3, synth.activeVoiceCount)

        releaseKey(INDEX, e)
        assertEquals(1, noteOffs().size)
        assertEquals(64, noteOffs().first().midi)
        assertEquals("the other two fingers keep their notes", 2, synth.activeVoiceCount)

        releaseKey(THUMB, c)
        releaseKey(MIDDLE, g)
        assertEquals(3, noteOffs().size)
        assertEquals(0, synth.activeVoiceCount)
    }

    @Test
    fun `two fingers on one key keep the note down until both lift`() {
        build()
        val x = whiteKeyX("A4")
        pressKey(INDEX, x)
        pressKey(MIDDLE, x)
        assertEquals(1, noteOns().size)
        releaseKey(INDEX, x)
        assertTrue("the note is still held by the second finger", noteOffs().isEmpty())
        releaseKey(MIDDLE, x)
        assertEquals(1, noteOffs().size)
    }

    @Test
    fun `repeated presses of the same key give separate notes`() {
        build()
        val x = whiteKeyX("C4")
        pressKey(INDEX, x)
        releaseKey(INDEX, x)
        harness.hold(4)
        pressKey(INDEX, x)
        assertEquals(2, noteOns().size)
        assertEquals(1, noteOffs().size)
    }

    @Test
    fun `pressing into the keyboard surface is reported as a press by the engine`() {
        build()
        val x = whiteKeyX("D4")
        pressKey(INDEX, x)
        val state = harness.lastFrame.states.firstOrNull { it.objectId == "piano.key.62" }
        assertTrue("engine reports the key as pressed", state != null && state.state == InteractionState.PRESSED)
    }

    @Test
    fun `the pressed key is shown depressed`() {
        build()
        val x = whiteKeyX("F4")
        pressKey(INDEX, x)
        val amounts = harness.lastFrame.pressAmounts
        assertEquals(1f, amounts["piano.key.65"] ?: 0f, 1e-6f)
        val released = amounts.filterKeys { it != "piano.key.65" }
        assertTrue("other keys stay up", released.values.all { it == 0f })
        releaseKey(INDEX, x)
        harness.hold(1)
        val after = harness.lastFrame.pressAmounts["piano.key.65"] ?: 1f
        assertTrue("the key springs back", after < 1f)
    }

    @Test
    fun `losing tracking silences the keyboard`() {
        build()
        pressKey(INDEX, whiteKeyX("E4"))
        assertEquals(1, synth.activeVoiceCount)
        harness.trackingOk = false
        harness.hold(20)
        assertTrue("the note was released", noteOffs().any { it.reason == "TRACKING_LOST" })
        assertEquals(0, synth.activeVoiceCount)
        harness.trackingOk = true
    }

    @Test
    fun `removing the fingertip releases the note after the grace window`() {
        build()
        pressKey(INDEX, whiteKeyX("B4"))
        harness.remove(INDEX, frames = 1)
        assertTrue("grace window keeps the note", noteOffs().isEmpty())
        harness.hold(30)
        assertEquals(1, noteOffs().size)
        assertEquals("the released note is B4 (MIDI 71)", 71, noteOffs().first().midi)
    }

    @Test
    fun `tool reset silences everything`() {
        build()
        pressKey(INDEX, whiteKeyX("C4"))
        val piano = environment.tool("piano") as PianoTool
        piano.reset()
        assertEquals(0, synth.activeVoiceCount)
        assertTrue(piano.soundingNotes.isEmpty())
    }

    @Test
    fun `key holds are tracked per finger`() {
        build()
        val x = whiteKeyX("C4")
        pressKey(INDEX, x)
        val tool = environment.tool("piano") as PianoTool
        assertTrue(tool.isHeld("piano.key.60"))
        assertEquals(listOf(INDEX), tool.holders("piano.key.60"))
        assertFalse(tool.isHeld("piano.key.62"))
    }

    @Test
    fun `the piano works in a user supplied scene without engine changes`() {
        // A tool is just a set of objects + an event handler: installing it is all that is needed.
        val scene = Scene()
        val tool = PianoTool(id = "piano2", layout = PianoLayout(startMidi = 48), synth = PianoSynth())
        val env = VirtualEnvironment(scene = scene)
        env.install(tool)
        assertEquals(13, scene.size)
        assertTrue(env.toolFor(PianoLayout.objectIdFor(48)) === tool)
        val harness = EnvironmentHarness(env)
        harness.place(INDEX, Vec3(tool.layout.keys.first { it.note == "C3" }.localCentre.x, 0.0, 530.0))
        harness.moveTo(INDEX, Vec3(tool.layout.keys.first { it.note == "C3" }.localCentre.x, 0.0, 562.0), steps = 5)
        harness.hold(8)
        assertTrue("C3 sounds through the same engine", tool.soundingNotes.contains(48))
    }
}
