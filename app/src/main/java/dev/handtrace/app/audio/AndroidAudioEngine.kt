package dev.handtrace.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import dev.handtrace.core.audio.PianoSynth
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the platform audio output for the virtual instruments.
 *
 * The synthesiser itself lives in `:core` (pure Kotlin, unit-tested); this class only moves PCM into an
 * [AudioTrack] on its own thread, which is the layer split the architecture asks for. Nothing here
 * decides *when* a note starts — the interaction engine and the piano tool do — it only guarantees that a
 * note that has been enqueued is rendered into the next buffer.
 *
 * Latency is measured, not assumed: [lastRenderLatencyMs] is the wall time between a note being enqueued
 * and the first buffer containing it being written to the track, and [bufferLatencyMs] is the buffer
 * duration the platform will play after that write.
 */
class AndroidAudioEngine(
    val synth: PianoSynth = PianoSynth(),
    private val sampleRate: Int = 48_000,
) {
    private val playing = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private var track: AudioTrack? = null
    private var thread: Thread? = null

    private val pendingNoteAtNs = AtomicLong(0L)
    private val lastRenderLatencyNs = AtomicLong(0L)
    private val renderedBuffers = AtomicLong(0L)
    private val underruns = AtomicLong(0L)

    private val bufferFrames: Int = AudioTrack.getMinBufferSize(
        sampleRate,
        AudioFormat.CHANNEL_OUT_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
    ).let { minBytes ->
        // Two buffers of at least 512 frames: responsive enough for a keyboard, safe against underruns.
        val frames = if (minBytes > 0) maxOf(minBytes / 2, 512) else 1024
        frames
    }

    /** Buffer duration in milliseconds: the floor on this output path's latency. */
    val bufferLatencyMs: Double = bufferFrames * 1000.0 / sampleRate

    val isRunning: Boolean get() = playing.get()

    val renderLatencyMs: Double
        get() = lastRenderLatencyNs.get().takeIf { it > 0 }?.div(1e6) ?: Double.NaN

    val underrunCount: Long get() = underruns.get()
    val bufferCount: Long get() = renderedBuffers.get()

    /** Starts the output thread. Safe to call repeatedly. */
    fun start() {
        if (playing.getAndSet(true)) return
        stopping.set(false)
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(bufferFrames * 2)
        val audioTrack = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBytes, bufferFrames * 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (t: Throwable) {
            Log.w(TAG, "audio output unavailable: ${t.message}")
            playing.set(false)
            return
        }
        if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
            Log.w(TAG, "audio track did not initialise")
            audioTrack.release()
            playing.set(false)
            return
        }
        track = audioTrack
        audioTrack.play()
        val worker = Thread({ pump(audioTrack) }, "handtrace-audio").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        thread = worker
        Log.i(TAG, "audio output started (${sampleRate}Hz, ${bufferFrames} frames/buffer, ${"%.1f".format(bufferLatencyMs)}ms)")
    }

    private fun pump(audioTrack: AudioTrack) {
        val buffer = ShortArray(bufferFrames)
        val floats = FloatArray(bufferFrames)
        while (!stopping.get()) {
            synth.render(floats, bufferFrames)
            for (i in 0 until bufferFrames) {
                buffer[i] = (floats[i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
            }
            val pending = pendingNoteAtNs.getAndSet(0L)
            if (pending > 0L) {
                lastRenderLatencyNs.set(SystemClock.elapsedRealtimeNanos() - pending)
            }
            val written = audioTrack.write(buffer, 0, bufferFrames)
            if (written < bufferFrames) underruns.incrementAndGet()
            renderedBuffers.incrementAndGet()
        }
        runCatching { audioTrack.stop() }
        audioTrack.release()
    }

    /** Marks the enqueue time of a note so the render latency can be measured. */
    fun noteEnqueued() {
        if (pendingNoteAtNs.get() == 0L) pendingNoteAtNs.set(SystemClock.elapsedRealtimeNanos())
    }

    fun stop() {
        stopping.set(true)
        playing.set(false)
        thread?.let { worker ->
            worker.join(500)
        }
        thread = null
        track = null
        synth.allNotesOff()
    }

    companion object {
        private const val TAG = "HandTraceAudio"

        /** True when the platform can give us a low-latency music stream. */
        fun hasAudioOutput(): Boolean = AudioTrack.getMinBufferSize(
            48_000,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ) > 0

        @Suppress("unused")
        private const val STREAM_MUSIC = AudioManager.STREAM_MUSIC
    }
}
