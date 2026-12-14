package dev.handtrace.app.visualization

import dev.handtrace.core.math.Vec3
import dev.handtrace.core.scene.Rgb

/**
 * Render primitives for the virtual scene, in environment millimetres.
 *
 * The environment bridge converts scene objects into these; the GL renderer only knows how to draw filled
 * quads and lines. Keeping the conversion out of the renderer means the same primitives could be replayed
 * or recorded later, and it keeps the OpenGL layer free of scene logic.
 */
data class RenderQuad(val corners: List<Vec3>, val color: Rgb) {
    /** Centre of the quad, used for camera framing when the hand is not visible. */
    val centre: Vec3
        get() {
            if (corners.isEmpty()) return Vec3.ZERO
            var sum = Vec3.ZERO
            for (corner in corners) sum += corner
            return sum / corners.size.toDouble()
        }
}

data class RenderLine(val a: Vec3, val b: Vec3, val color: Rgb)

/** A complete scene for one frame. */
data class SceneRender(
    val quads: List<RenderQuad> = emptyList(),
    val lines: List<RenderLine> = emptyList(),
) {
    val isEmpty: Boolean get() = quads.isEmpty() && lines.isEmpty()

    val centre: Vec3?
        get() {
            if (quads.isNotEmpty()) {
                var sum = Vec3.ZERO
                for (quad in quads) sum += quad.centre
                return sum / quads.size.toDouble()
            }
            if (lines.isEmpty()) return null
            var sum = Vec3.ZERO
            for (line in lines) sum += (line.a + line.b) * 0.5
            return sum / lines.size.toDouble()
        }
}
