package dev.handtrace.core.support

import dev.handtrace.core.environment.EnvironmentFrame
import dev.handtrace.core.environment.EnvironmentInput
import dev.handtrace.core.environment.VirtualEnvironment
import dev.handtrace.core.interaction.FingertipId
import dev.handtrace.core.interaction.HandPose
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.Finger

/**
 * Drives a [VirtualEnvironment] with synthetic fingertip motion at a fixed frame rate.
 *
 * This is a *test harness*, not the product: the app feeds the environment from real stereo
 * reconstruction. Here the motion is scripted so that timing (dwell, hysteresis, tracking loss) can be
 * asserted deterministically.
 */
class EnvironmentHarness(
    val environment: VirtualEnvironment,
    val stepMs: Long = 16L,
) {
    var nowMs: Long = 0L
        private set

    val positions = LinkedHashMap<FingertipId, Vec3>()
    val frames = ArrayList<EnvironmentFrame>()

    /** Hand poses fed to the manipulation layer (empty unless a test sets them). */
    var handPoses: List<HandPose> = emptyList()

    /** False simulates a lost reconstruction (no usable landmarks at all). */
    var trackingOk: Boolean = true

    val lastFrame: EnvironmentFrame get() = frames.last()

    fun step(): EnvironmentFrame {
        nowMs += stepMs
        val frame = environment.update(
            EnvironmentInput(
                fingertipsMm = positions.toMap(),
                handPoses = handPoses,
                trackingOk = trackingOk,
            ),
            nowMs,
        )
        frames.add(frame)
        return frame
    }

    /** Places a fingertip instantly and reports it for [frames] frames (lets the filter settle). */
    fun place(id: FingertipId, position: Vec3, frames: Int = 2): EnvironmentHarness {
        positions[id] = position
        repeat(frames) { step() }
        return this
    }

    /** Linear move of [id] from its current position to [target] over [steps] frames. */
    fun moveTo(id: FingertipId, target: Vec3, steps: Int = 4): EnvironmentHarness {
        val start = positions[id] ?: target
        for (i in 1..steps) {
            val t = i.toDouble() / steps
            positions[id] = start + (target - start) * t
            step()
        }
        return this
    }

    /** Removes a fingertip entirely (tracking lost for that finger). */
    fun remove(id: FingertipId, frames: Int = 1): EnvironmentHarness {
        positions.remove(id)
        repeat(frames) { step() }
        return this
    }

    fun hold(frames: Int): EnvironmentHarness {
        repeat(frames) { step() }
        return this
    }

    fun allEvents() = frames.flatMap { it.events }

    fun presses() = allEvents().filterIsInstance<dev.handtrace.core.interaction.InteractionEvent.Press>()

    fun releases() = allEvents().filterIsInstance<dev.handtrace.core.interaction.InteractionEvent.Release>()

    /** Convenience ids for the five fingers of the primary hand. */
    companion object {
        val THUMB = FingertipId(0, Finger.THUMB)
        val INDEX = FingertipId(0, Finger.INDEX)
        val MIDDLE = FingertipId(0, Finger.MIDDLE)
        val RING = FingertipId(0, Finger.RING)
        val PINKY = FingertipId(0, Finger.PINKY)
    }
}
