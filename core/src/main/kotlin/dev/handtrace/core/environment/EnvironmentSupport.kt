package dev.handtrace.core.environment

/**
 * The virtual environment is deliberately composed of small, replaceable parts:
 *
 * ```
 * camera acquisition    → :app camera package
 * hand tracking         → :app tracking package (MediaPipe)
 * stereo reconstruction → :core reconstruction
 * coordinate transform  → :core scene/EnvironmentFrame + math/Transforms
 * spatial interaction   → :core interaction (Fingertips, InteractionEngine)
 * collision             → :core scene (SurfaceGeometry, Scene.near)
 * manipulation          → :core manipulation
 * rendering             → :app visualization
 * audio                 → :core audio (synthesis) + :app audio (AudioTrack output)
 * recording/replay      → :core recording + :app recording/visualization/PlaybackMapper
 * ```
 *
 * Tools are registered in a plain id→tool map; the environment never switches on a tool's concrete type.
 * Time is injected so tests can drive the environment deterministically.
 */
typealias ToolRegistry = LinkedHashMap<String, VirtualTool>

/** Monotonic millisecond clock abstraction; tests use a [ManualClock]. */
interface EnvironmentClock {
    fun nowMs(): Long
}

/** Wall clock based on [System.nanoTime] (monotonic, unaffected by user clock changes). */
object MonotonicClock : EnvironmentClock {
    override fun nowMs(): Long = System.nanoTime() / 1_000_000L
}

/** Deterministic clock for tests and replay. */
class ManualClock(private var timeMs: Long = 0L) : EnvironmentClock {
    override fun nowMs(): Long = timeMs

    fun advance(deltaMs: Long): Long {
        timeMs += deltaMs
        return timeMs
    }

    fun set(timeMs: Long) {
        this.timeMs = timeMs
    }
}
