package dev.handtrace.app.visualization

import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.LandmarkValidity
import dev.handtrace.core.recording.FrameRecord

/**
 * Converts a recorded frame into something the renderer can draw.
 *
 * This is deliberately a pure function of the recording (no Android types, no re-triangulation, no
 * interpolation): what was recorded is what gets replayed. Landmarks without a metric value are
 * excluded from the point set and keep their recorded validity state, so the renderer can show that
 * something is missing instead of drawing a guess.
 */
object PlaybackMapper {

    fun toRenderFrame(frame: FrameRecord, filtered: Boolean): RenderFrame {
        val states = frame.landmarks.associate { record -> record.id to parseState(record.state) }
        val points: Map<Int, Vec3>
        if (filtered) {
            points = frame.filtered.associate { it.id to Vec3(it.xMm, it.yMm, it.zMm) }
        } else {
            points = frame.landmarks
                .filter { it.isValid }
                .associate { it.id to Vec3(it.xMm!!, it.yMm!!, it.zMm!!) }
        }
        return RenderFrame(
            points = points,
            states = states,
            label = "frame ${frame.frameIndex}${if (filtered) " (filtered)" else ""}",
        )
    }

    fun parseState(state: String): LandmarkValidity =
        runCatching { LandmarkValidity.valueOf(state.uppercase()) }
            .getOrDefault(LandmarkValidity.TEMPORARILY_MISSING)

    /** Human-readable one-liner for the replay header. */
    fun describe(frame: FrameRecord): String =
        "frame ${frame.frameIndex} · valid ${frame.validLandmarkCount}/21 · separation %.2f ms · %s"
            .format(frame.separationNs / 1e6, frame.reliability)
}
