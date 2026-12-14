package dev.handtrace.core.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Audio layer: pitch, envelope and polyphony.
 *
 * These tests measure the waveform — fundamental frequency by autocorrelation, decay by RMS, silence by
 * exact zeros — instead of trusting a "note was requested" flag.
 */
class PianoSynthTest {

    private val sampleRate = 48_000

    private fun render(voice: PianoVoice, seconds: Double = 1.0): FloatArray {
        val frames = (sampleRate * seconds).toInt()
        val out = FloatArray(frames)
        voice.render(out, 0, frames)
        return out
    }

    /** Fundamental frequency of [samples] by normalised autocorrelation over 100–1200 Hz. */
    private fun estimateFrequency(samples: FloatArray, sampleRate: Int): Double {
        val minLag = sampleRate / 1200
        val maxLag = sampleRate / 100
        var bestLag = -1
        var bestScore = -2.0
        for (lag in minLag..maxLag) {
            var sum = 0.0
            var energyA = 0.0
            var energyB = 0.0
            val n = minOf(samples.size - lag, sampleRate / 4)
            for (i in 0 until n) {
                val a = samples[i].toDouble()
                val b = samples[i + lag].toDouble()
                sum += a * b
                energyA += a * a
                energyB += b * b
            }
            if (energyA <= 0.0 || energyB <= 0.0) continue
            val score = sum / sqrt(energyA * energyB)
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }
        return if (bestLag > 0) sampleRate.toDouble() / bestLag else Double.NaN
    }

    @Test
    fun `equal tempered frequencies match the standard`() {
        assertEquals(440.0, Pitch.frequency(69), 1e-9)
        assertEquals(261.6255653, Pitch.frequency(60), 1e-6)
        assertEquals(880.0, Pitch.frequency(81), 1e-9)
        assertEquals(130.8127827, Pitch.frequency(48), 1e-6)
    }

    @Test
    fun `note names and black keys follow the keyboard`() {
        assertEquals("C4", Pitch.name(60))
        assertEquals("C#4", Pitch.name(61))
        assertEquals("A4", Pitch.name(69))
        assertEquals("C5", Pitch.name(72))
        assertEquals("B3", Pitch.name(59))
        val blackClasses = (0 until 12).filter { Pitch.isBlack(60 + it) }
        assertEquals(listOf(1, 3, 6, 8, 10), blackClasses)
    }

    @Test
    fun `rendered a4 sounds at 440 hz`() {
        val voice = PianoVoice(69, sampleRate)
        val samples = render(voice, 0.5)
        val measured = estimateFrequency(samples, sampleRate)
        assertTrue("measured $measured Hz", abs(measured - 440.0) / 440.0 < 0.02)
    }

    @Test
    fun `rendered c4 sounds at middle c`() {
        val voice = PianoVoice(60, sampleRate)
        val measured = estimateFrequency(render(voice, 0.5), sampleRate)
        assertTrue("measured $measured Hz", abs(measured - 261.63) / 261.63 < 0.02)
    }

    @Test
    fun `higher keys sound higher`() {
        // One octave apart is exactly a factor of two.
        val low = estimateFrequency(render(PianoVoice(60, sampleRate), 0.5), sampleRate)
        val high = estimateFrequency(render(PianoVoice(72, sampleRate), 0.4), sampleRate)
        assertEquals(2.0, high / low, 0.06)
    }

    @Test
    fun `envelope attacks then decays but keeps ringing`() {
        val voice = PianoVoice(60, sampleRate)
        val samples = render(voice, 1.0)
        val attackWindow = samples.copyOfRange(0, (sampleRate * 0.03).toInt())
        val middle = samples.copyOfRange((sampleRate * 0.2).toInt(), (sampleRate * 0.3).toInt())
        val late = samples.copyOfRange((sampleRate * 0.8).toInt(), (sampleRate * 0.9).toInt())
        assertTrue("attack is audible", rms(attackWindow) > 0.01)
        assertTrue("note decays", rms(late) < rms(middle))
        assertTrue("note still rings after one second", rms(late) > 1e-4)
    }

    @Test
    fun `release silences the voice`() {
        val voice = PianoVoice(60, sampleRate, velocity = 1f)
        render(voice, 0.2)
        voice.noteOff()
        val after = render(voice, 0.5)
        // The 90 ms release ramp still rings; by 150 ms after note-off everything must be exactly zero.
        val tailStart = (sampleRate * 0.15).toInt()
        val tail = after.copyOfRange(tailStart, after.size)
        assertTrue("tail is silent, rms=${rms(tail)}", rms(tail) < 1e-6)
        assertTrue(voice.isFinished)
    }

    @Test
    fun `polyphony keeps every note alive`() {
        val synth = PianoSynth(sampleRate, maxVoices = 24)
        val notes = listOf(60, 62, 64, 65, 67, 69, 71, 72)
        notes.forEach { assertTrue(synth.noteOn(it, 0.8f)) }
        assertEquals(8, synth.activeVoiceCount)
        assertEquals(8, synth.noteOnCount)
        val buffer = FloatArray(512)
        synth.render(buffer, 512)
        assertTrue("eight voices are audible", rms(buffer) > 0.01)
    }

    @Test
    fun `voice stealing keeps the pool bounded`() {
        val synth = PianoSynth(sampleRate, maxVoices = 4)
        repeat(10) { synth.noteOn(60 + it) }
        assertEquals(4, synth.soundingVoiceCount)
        assertTrue(synth.stolenVoiceCount > 0)
    }

    @Test
    fun `overlapping notes of the same pitch release individually`() {
        val synth = PianoSynth(sampleRate, maxVoices = 8)
        synth.noteOn(60)
        synth.noteOn(60)
        assertEquals(2, synth.soundingVoiceCount)
        assertEquals(2, synth.activeVoiceCount)
        synth.noteOff(60)
        assertEquals("one strike still sounding", 1, synth.activeVoiceCount)
        synth.noteOff(60)
        assertEquals(0, synth.activeVoiceCount)
        assertFalse(synth.noteOff(60))
    }

    @Test
    fun `silent synth renders exact zeros`() {
        val synth = PianoSynth(sampleRate)
        val buffer = FloatArray(256) { 1f }
        synth.render(buffer, 256)
        assertTrue(buffer.all { it == 0f })
    }

    @Test
    fun `stereo render duplicates the mono signal`() {
        val synth = PianoSynth(sampleRate)
        synth.noteOn(69, 1f)
        val stereo = FloatArray(2 * 256)
        synth.renderStereo(stereo, 256)
        for (i in 0 until 256) {
            assertEquals(stereo[2 * i], stereo[2 * i + 1], 1e-9f)
        }
        assertTrue(stereo.any { it != 0f })
    }

    @Test
    fun `all notes off silences everything`() {
        val synth = PianoSynth(sampleRate)
        listOf(60, 64, 67).forEach { synth.noteOn(it) }
        synth.allNotesOff()
        repeat(4) { synth.render(FloatArray(4096), 4096) }
        assertEquals(0, synth.soundingVoiceCount)
    }

    @Test
    fun `invalid and out of range notes are rejected without throwing`() {
        val synth = PianoSynth(sampleRate)
        assertFalse(synth.noteOn(-5))
        assertFalse(synth.noteOn(200))
        assertEquals(2, synth.droppedNoteCount)
    }

    private fun rms(samples: FloatArray): Double {
        if (samples.isEmpty()) return 0.0
        var sum = 0.0
        for (s in samples) sum += s.toDouble() * s
        return sqrt(sum / samples.size)
    }
}
