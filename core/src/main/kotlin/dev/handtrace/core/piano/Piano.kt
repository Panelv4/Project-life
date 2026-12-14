package dev.handtrace.core.piano

import dev.handtrace.core.audio.Pitch
import dev.handtrace.core.environment.ToolVisualState
import dev.handtrace.core.environment.VirtualTool
import dev.handtrace.core.interaction.InteractionEvent
import dev.handtrace.core.math.Quaternion
import dev.handtrace.core.math.Transform
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.scene.ObjectCapability
import dev.handtrace.core.scene.ObjectKind
import dev.handtrace.core.scene.Rgb
import dev.handtrace.core.scene.SceneObject
import dev.handtrace.core.scene.SurfaceGeometry
import kotlin.math.PI
import kotlin.math.abs

/** One key of the virtual keyboard. */
data class PianoKey(
    val midi: Int,
    val note: String,
    val isBlack: Boolean,
    val objectId: String,
    /** Centre of the key in the keyboard's local frame (mm, z = key face offset). */
    val localCentre: Vec3,
    val widthMm: Double,
    val lengthMm: Double,
)

/**
 * Geometry and note assignment of the virtual keyboard.
 *
 * The keyboard is a rigid assembly: keys are placed in the keyboard's local frame and the whole thing is
 * positioned/rotated by [transform]. Its local +Z is the direction the player pushes into, so the
 * assembly's orientation is what decides which way the keyboard faces; by default it faces the primary
 * camera (local +Z → world −Z, the camera's viewing direction).
 *
 * White keys are laid out with equal widths in the order C, D, E, F, G, A, B; black keys sit between them,
 * shifted half a key and raised toward the top edge (as on a real keyboard), which is also why a black key
 * is physically 6 mm in front of the white keys: when a fingertip is over both, the black key is the
 * nearer surface and wins the touch unambiguously.
 */
data class PianoLayout(
    val startMidi: Int = 60,
    val octaves: Int = 1,
    val whiteKeyWidthMm: Double = 34.0,
    val whiteKeyLengthMm: Double = 132.0,
    val blackKeyWidthMm: Double = 21.0,
    val blackKeyLengthMm: Double = 82.0,
    val keyGapMm: Double = 2.0,
    /** Black keys are this far in front of the white key plane. */
    val blackKeyOffsetMm: Double = 6.0,
    val transform: Transform = defaultTransform(),
) {
    init {
        require(octaves >= 1) { "a keyboard needs at least one octave" }
        require(startMidi in 0..127) { "start MIDI note out of range" }
        require(whiteKeyWidthMm > 4.0) { "keys must be wider than 4 mm" }
    }

    /** Number of white keys: seven per octave plus the closing C. */
    val whiteKeyCount: Int get() = 7 * octaves + 1
    val totalWidthMm: Double get() = whiteKeyCount * (whiteKeyWidthMm + keyGapMm)

    /** Every key, in left-to-right order, with its local geometry. */
    val keys: List<PianoKey> = buildKeys()

    fun keyFor(midi: Int): PianoKey? = keys.firstOrNull { it.midi == midi }

    fun keyForObject(objectId: String): PianoKey? = keys.firstOrNull { it.objectId == objectId }

    /** All MIDI notes reachable on this keyboard. */
    val midiNotes: List<Int> get() = keys.map { it.midi }

    private fun buildKeys(): List<PianoKey> {
        val result = ArrayList<PianoKey>()
        val whiteIndexByPitch = HashMap<Int, Int>()
        var whiteIndex = 0
        // White keys first: they define the x positions black keys are measured from.
        for (offset in 0..(octaves * 12)) {
            val midi = startMidi + offset
            if (Pitch.isBlack(midi)) continue
            val x = (whiteIndex - (whiteKeyCount - 1) / 2.0) * (whiteKeyWidthMm + keyGapMm)
            whiteIndexByPitch[offset] = whiteIndex
            result.add(
                PianoKey(
                    midi = midi,
                    note = Pitch.name(midi),
                    isBlack = false,
                    objectId = objectIdFor(midi),
                    localCentre = Vec3(x, 0.0, 0.0),
                    widthMm = whiteKeyWidthMm,
                    lengthMm = whiteKeyLengthMm,
                ),
            )
            whiteIndex++
        }
        // Black keys: positioned between their two white neighbours, raised and pushed forward.
        for (offset in 0..(octaves * 12)) {
            val midi = startMidi + offset
            if (!Pitch.isBlack(midi)) continue
            val leftWhite = whiteIndexByPitch[offset - 1] ?: continue
            val xLeft = (leftWhite - (whiteKeyCount - 1) / 2.0) * (whiteKeyWidthMm + keyGapMm)
            val x = xLeft + (whiteKeyWidthMm + keyGapMm) / 2.0
            val y = (whiteKeyLengthMm - blackKeyLengthMm) / 2.0
            result.add(
                PianoKey(
                    midi = midi,
                    note = Pitch.name(midi),
                    isBlack = true,
                    objectId = objectIdFor(midi),
                    localCentre = Vec3(x, y, blackKeyOffsetMm),
                    widthMm = blackKeyWidthMm,
                    lengthMm = blackKeyLengthMm,
                ),
            )
        }
        return result.sortedBy { it.localCentre.x }
    }

    companion object {
        fun objectIdFor(midi: Int): String = "piano.key.$midi"

        /**
         * Default placement: centred, about 550 mm in front of the primary camera, upright and facing it.
         *
         * The rotation is π about X, which maps local +Z onto world −Z (toward the camera) and local +Y
         * onto world −Y. That is what makes "in front of the key" mean "closer to the camera", i.e. a
         * positive signed distance for a fingertip that has not pressed yet.
         */
        fun defaultTransform(distanceMm: Double = 550.0, heightOffsetMm: Double = 0.0): Transform = Transform(
            position = Vec3(0.0, heightOffsetMm, distanceMm),
            orientation = Quaternion.fromAxisAngle(Vec3.UNIT_X, PI),
        )
    }
}

/** What the piano did, exposed for the audio layer and for tests. */
sealed interface PianoEvent {
    val atMs: Long
    val midi: Int
    val keyId: String

    data class NoteOn(override val atMs: Long, override val midi: Int, override val keyId: String, val velocity: Float) : PianoEvent
    data class NoteOff(override val atMs: Long, override val midi: Int, override val keyId: String, val reason: String) : PianoEvent
}

/**
 * The virtual piano as a [VirtualTool]: it owns its keys and turns interaction events into notes.
 *
 * It has no knowledge of the interaction engine's state machine, of the camera, or of Android: it receives
 * [InteractionEvent]s and emits [PianoEvent]s. Nothing here fabricates a touch; a note can only sound
 * because the engine reported a press on that key's object id.
 */
class PianoTool(
    override val id: String = "piano",
    val layout: PianoLayout = PianoLayout(),
    val synth: dev.handtrace.core.audio.PianoSynth? = null,
    private val listener: (PianoEvent) -> Unit = {},
) : VirtualTool {

    override val displayName: String = "Piano"

    private val keyObjects: Map<String, SceneObject> = layout.keys.associate { it.objectId to buildKeyObject(it) }
    private val keyByObject: Map<String, PianoKey> = layout.keys.associateBy { it.objectId }

    /** Object ids currently pressed, with the fingers pressing them (multi-finger safe). */
    private val heldBy = HashMap<String, MutableList<dev.handtrace.core.interaction.FingertipId>>()

    /** Last note-off time per key, used for the visual release animation. */
    private val releasedAtMs = HashMap<String, Long>()

    var noteOnCount: Long = 0L
        private set
    var noteOffCount: Long = 0L
        private set

    /** Presses that landed on a key another finger was already holding (no new strike). */
    var repeatedHoldCount: Long = 0L
        private set

    /** MIDI notes currently sounding because of this tool. */
    val soundingNotes: Set<Int>
        get() = heldBy.keys.mapNotNull { keyByObject[it]?.midi }.toSet()

    override fun objects(): List<SceneObject> = keyObjects.values.toList()

    override fun owns(objectId: String): Boolean = keyObjects.containsKey(objectId)

    override fun onInteraction(event: InteractionEvent) {
        val key = keyByObject[event.objectId] ?: return
        when (event) {
            is InteractionEvent.Press -> {
                val holders = heldBy.getOrPut(event.objectId) { ArrayList() }
                if (holders.contains(event.finger)) return
                // A key that is already down does not strike again: a second finger on the same key just
                // keeps it held, which is what a real keyboard does.
                val alreadyDown = holders.isNotEmpty()
                holders.add(event.finger)
                if (alreadyDown) {
                    repeatedHoldCount++
                    return
                }
                val velocity = velocityFor(event.depthMm)
                synth?.noteOn(key.midi, velocity)
                noteOnCount++
                listener(PianoEvent.NoteOn(event.atMs, key.midi, key.objectId, velocity))
            }

            is InteractionEvent.Release -> {
                val holders = heldBy[event.objectId] ?: return
                if (!holders.remove(event.finger)) return
                if (holders.isNotEmpty()) {
                    // Another finger still holds this key: the note stays down.
                    return
                }
                heldBy.remove(event.objectId)
                synth?.noteOff(key.midi)
                noteOffCount++
                releasedAtMs[event.objectId] = event.atMs
                listener(PianoEvent.NoteOff(event.atMs, key.midi, key.objectId, event.reason.name))
            }

            else -> Unit
        }
    }

    override fun visualState(): Map<String, ToolVisualState> = keyObjects.keys.associateWith { objectId ->
        val pressed = heldBy.containsKey(objectId)
        val amount = if (pressed) {
            1f
        } else {
            val releasedAt = releasedAtMs[objectId]
            if (releasedAt == null) 0f else 0f
        }
        ToolVisualState(
            objectId = objectId,
            pressAmount = amount,
            label = keyByObject[objectId]?.note,
        )
    }

    /**
     * Visual depression of each key at [nowMs]: 1 while held, decaying to 0 over [releaseAnimationMs].
     * The renderer pushes the key backwards along its own normal by `pressAmount * travel` millimetres.
     */
    fun pressAmounts(nowMs: Long, releaseAnimationMs: Long = 140L): Map<String, Float> {
        val result = HashMap<String, Float>(keyObjects.size)
        for (objectId in keyObjects.keys) {
            result[objectId] = if (heldBy.containsKey(objectId)) {
                1f
            } else {
                val releasedAt = releasedAtMs[objectId]
                if (releasedAt == null || releaseAnimationMs <= 0L) {
                    0f
                } else {
                    val age = nowMs - releasedAt
                    if (age <= 0L) 1f else (1.0 - age.toDouble() / releaseAnimationMs).coerceIn(0.0, 1.0).toFloat()
                }
            }
        }
        return result
    }

    /** True while at least one finger holds this key. */
    fun isHeld(objectId: String): Boolean = heldBy.containsKey(objectId)

    override fun reset() {
        heldBy.clear()
        releasedAtMs.clear()
        synth?.allNotesOff()
    }

    /** Fingertips currently holding a key (for the UI's interaction indicators). */
    fun holders(objectId: String): List<dev.handtrace.core.interaction.FingertipId> =
        heldBy[objectId]?.toList() ?: emptyList()

    private fun velocityFor(depthMm: Double): Float {
        // 6 mm of penetration is a light press, 22 mm or more is a firm one.
        val t = ((depthMm - 6.0) / 16.0).coerceIn(0.0, 1.0)
        return (0.42 + 0.58 * t).toFloat()
    }

    private fun buildKeyObject(key: PianoKey): SceneObject {
        val geometry = SurfaceGeometry.Plane(key.widthMm - layout.keyGapMm, key.lengthMm - layout.keyGapMm)
        val transform = layout.transform.composeChild(Transform(position = key.localCentre))
        return SceneObject(
            id = key.objectId,
            label = key.note,
            kind = ObjectKind.KEY,
            geometry = geometry,
            transform = transform,
            color = if (key.isBlack) Rgb(0.16f, 0.18f, 0.24f) else Rgb(0.92f, 0.93f, 0.96f),
            pressedColor = if (key.isBlack) Rgb(0.35f, 0.55f, 0.95f) else Rgb(0.35f, 0.86f, 0.72f),
            capabilities = setOf(ObjectCapability.PRESSABLE, ObjectCapability.SELECTABLE),
            metadata = mapOf(
                "midi" to key.midi.toString(),
                "note" to key.note,
                "black" to key.isBlack.toString(),
            ),
        )
    }

    /** Sanity check used by tests: does the layout cover an octave with the expected notes? */
    fun describe(): String =
        "Piano(${layout.keys.size} keys, ${layout.keys.count { !it.isBlack }} white, " +
            "${layout.keys.count { it.isBlack }} black, ${layout.midiNotes.first()}-${layout.midiNotes.last()})"
}

/** Utility: pitch-class distance between two MIDI notes, used to validate note assignment in tests. */
internal fun semitoneDistance(a: Int, b: Int): Int = abs(a - b)
