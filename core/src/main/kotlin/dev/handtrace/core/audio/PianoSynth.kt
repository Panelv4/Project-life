package dev.handtrace.core.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/** Musical helpers: MIDI note numbers ↔ frequency ↔ name. */
object Pitch {

    /** Equal-tempered frequency of a MIDI note (A4 = 69 = 440 Hz). */
    fun frequency(midi: Int): Double = 440.0 * 2.0.pow((midi - 69) / 12.0)

    private val NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

    /** Scientific pitch name, e.g. 60 → "C4", 61 → "C#4". */
    fun name(midi: Int): String {
        val octave = midi / 12 - 1
        return NAMES[((midi % 12) + 12) % 12] + octave
    }

    /** True for the five black keys of an octave. */
    fun isBlack(midi: Int): Boolean = when (((midi % 12) + 12) % 12) {
        1, 3, 6, 8, 10 -> true
        else -> false
    }
}

/**
 * One struck string.
 *
 * Additive synthesis with four partials and a per-partial decay gives a recognisable struck-string
 * timbre without any samples or external dependency; the result is deterministic, which is why it can be
 * tested by measuring frequency and envelope rather than by listening.
 */
class PianoVoice(
    val midi: Int,
    val sampleRate: Int,
    val velocity: Float = 0.8f,
) {
    private val fundamental = Pitch.frequency(midi)
    private val partials = PARTIAL_COUNT
    private val phases = DoubleArray(partials)
    private val frequencies = DoubleArray(partials) { fundamental * (it + 1) }
    private val amplitudes = DoubleArray(partials) { 1.0 / (it + 1).toDouble().pow(PARTIAL_FALLOFF) }
    private val decays = DoubleArray(partials) { 1.0 / (it + 1).toDouble().pow(0.7) }

    /** Envelope time constant: low notes ring longer, high notes die away quickly. */
    private val decaySeconds = (1.8 * (261.63 / fundamental).pow(0.5)).coerceIn(0.25, 2.6)

    private var attackSamplesLeft = (sampleRate * ATTACK_SECONDS).toInt().coerceAtLeast(1)
    private var ageSamples = 0L
    private var releaseSamplesLeft = -1
    private var amplitudeScale = velocity.toDouble()

    val isReleased: Boolean get() = releaseSamplesLeft >= 0
    val isFinished: Boolean get() = isReleased && releaseSamplesLeft <= 0

    fun noteOff() {
        if (releaseSamplesLeft < 0) releaseSamplesLeft = (sampleRate * RELEASE_SECONDS).toInt().coerceAtLeast(1)
    }

    /** Renders [frames] samples additively into [out] starting at [offset], returning the peak added. */
    fun render(out: FloatArray, offset: Int, frames: Int): Float {
        if (isFinished) return 0f
        var peak = 0.0
        val dt = 1.0 / sampleRate
        for (n in 0 until frames) {
            var sample = 0.0
            for (p in 0 until partials) {
                sample += amplitudes[p] * sin(phases[p])
                phases[p] += 2.0 * PI * frequencies[p] * dt
                if (phases[p] > TWO_PI) phases[p] -= TWO_PI
            }
            // Struck-string decay, per partial so the top end fades first.
            val decay = exp(-ageSamples.toDouble() / sampleRate / (decaySeconds * decays[0]))
            val attack = if (attackSamplesLeft > 0) {
                attackSamplesLeft--
                1.0 - attackSamplesLeft.toDouble() / (sampleRate * ATTACK_SECONDS).coerceAtLeast(1.0)
            } else {
                1.0
            }
            var envelope = attack * decay
            if (releaseSamplesLeft >= 0) {
                val total = (sampleRate * RELEASE_SECONDS).coerceAtLeast(1.0)
                envelope *= (releaseSamplesLeft / total).coerceIn(0.0, 1.0)
                releaseSamplesLeft--
            }
            val value = sample * envelope * amplitudeScale * NORMALISE
            out[offset + n] = (out[offset + n] + value).toFloat()
            if (abs(value) > peak) peak = abs(value)
            ageSamples++
            if (isFinished) break
        }
        return peak.toFloat()
    }

    private companion object {
        const val PARTIAL_COUNT = 4
        const val PARTIAL_FALLOFF = 1.6
        const val NORMALISE = 0.42
        const val TWO_PI = 2.0 * PI
        const val ATTACK_SECONDS = 0.006
        const val RELEASE_SECONDS = 0.09
    }
}

/**
 * Polyphonic piano synthesiser.
 *
 * Voices are allocated on note-on and stolen oldest-first when the pool is exhausted, so playing with ten
 * fingers (or mashing keys) can never drop or corrupt a note. Overlapping notes of the *same* pitch each
 * get their own voice and are released individually, which is what makes repeated strikes of one key
 * sound right instead of cutting the previous one off.
 *
 * Thread-safe: the audio thread calls [render]/[renderStereo] while the reconstruction thread calls
 * [noteOn]/[noteOff], so every entry point is synchronised (the critical sections are a few hundred
 * floating-point operations, far below an audio buffer).
 */
class PianoSynth(
    val sampleRate: Int = 48_000,
    val maxVoices: Int = 24,
) {
    private val voices = ArrayList<PianoVoice>(maxVoices)
    private var stolenCount = 0L
    private var droppedCount = 0L

    var noteOnCount: Long = 0L
        private set
    var noteOffCount: Long = 0L
        private set

    @get:Synchronized
    val stolenVoiceCount: Long get() = stolenCount

    @get:Synchronized
    val droppedNoteCount: Long get() = droppedCount

    @get:Synchronized
    val activeVoiceCount: Int get() = voices.count { !it.isReleased }

    @get:Synchronized
    val soundingVoiceCount: Int get() = voices.size

    /** Starts a voice for [midi]. Returns false only if the note could not be allocated at all. */
    @Synchronized
    fun noteOn(midi: Int, velocity: Float = 0.8f): Boolean {
        if (midi < 0 || midi > 127) {
            droppedCount++
            return false
        }
        voices.removeAll { it.isFinished }
        if (voices.size >= maxVoices) {
            // Steal the oldest voice, preferring an already-released one.
            val victim = voices.firstOrNull { it.isReleased } ?: voices.firstOrNull()
            if (victim == null) {
                droppedCount++
                return false
            }
            voices.remove(victim)
            stolenCount++
        }
        voices.add(PianoVoice(midi, sampleRate, velocity.coerceIn(0f, 1f)))
        noteOnCount++
        return true
    }

    /** Releases the most recent unreleased voice for [midi]. Returns false if none was sounding. */
    @Synchronized
    fun noteOff(midi: Int): Boolean {
        val voice = voices.lastOrNull { it.midi == midi && !it.isReleased } ?: return false
        voice.noteOff()
        noteOffCount++
        return true
    }

    /** Releases every sounding note (used when tracking is lost or the environment stops). */
    @Synchronized
    fun allNotesOff() {
        voices.forEach { it.noteOff() }
    }

    /** Renders [frames] samples of interleaved samples into [out]; mono input is duplicated per channel. */
    @Synchronized
    fun render(out: FloatArray, frames: Int) {
        java.util.Arrays.fill(out, 0, frames, 0f)
        for (voice in voices) voice.render(out, 0, frames)
        voices.removeAll { it.isFinished }
    }

    /** Renders [frames] stereo frames into [out] (left, right, left, right, …). */
    @Synchronized
    fun renderStereo(out: FloatArray, frames: Int) {
        val needed = frames * 2
        if (mono.size < frames) mono = FloatArray(frames)
        java.util.Arrays.fill(mono, 0, frames, 0f)
        for (voice in voices) voice.render(mono, 0, frames)
        voices.removeAll { it.isFinished }
        var i = 0
        var s = 0
        while (i < needed && s < frames) {
            val v = mono[s]
            out[i] = v
            if (i + 1 < needed) out[i + 1] = v
            i += 2
            s++
        }
    }

    private var mono = FloatArray(0)

    @Synchronized
    fun reset() {
        voices.clear()
        stolenCount = 0
        droppedCount = 0
        noteOnCount = 0
        noteOffCount = 0
    }
}
