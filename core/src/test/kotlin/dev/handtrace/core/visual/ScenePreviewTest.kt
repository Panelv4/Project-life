package dev.handtrace.core.visual

import dev.handtrace.core.environment.ControlPanelTool
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.Finger
import dev.handtrace.core.piano.PianoTool
import dev.handtrace.core.scene.SceneObject
import dev.handtrace.core.scene.SurfaceGeometry
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * Writes `docs/assets/scene-preview.svg` — the only "picture" the project can produce without a device.
 *
 * It is **not** a screenshot and says so inside the image: the geometry comes from the real
 * [PianoTool]/[ControlPanelTool] objects, the hand is a scripted five-finger pose, and the drawing is a
 * pinhole projection from the environment origin. Because every coordinate is computed from the shipped
 * scene, the picture cannot drift away from the code the way a hand-drawn diagram would. Run
 * `./gradlew :core:test --tests '*ScenePreviewTest*'` to regenerate it.
 */
class ScenePreviewTest {

    private val width = 900
    private val height = 440
    private val focalPx = 560.0
    private val keyPlaneZ = 550.0

    @Test
    fun `write the synthetic scene preview`() {
        val piano = PianoTool()
        val panel = ControlPanelTool()
        val objects: List<SceneObject> = piano.objects() + panel.objects()

        // A scripted hand: thumb on C4, index on E4 and pinky on C5 pressed 9 mm into their keys; middle on
        // G4 and ring on B4 hovering 25 mm in front of theirs. Nothing here comes from stereo reconstruction.
        val layout = piano.layout
        val whiteKeyX = { note: String -> layout.keys.first { it.note == note && !it.isBlack }.localCentre.x }
        val fingerPlan = listOf(
            Triple(Finger.THUMB, whiteKeyX("C4"), 9.0),
            Triple(Finger.INDEX, whiteKeyX("E4"), 9.0),
            Triple(Finger.MIDDLE, whiteKeyX("G4"), -25.0),
            Triple(Finger.RING, whiteKeyX("B4"), -25.0),
            Triple(Finger.PINKY, whiteKeyX("C5"), 9.0),
        )
        val fingertips = fingerPlan.map { (finger, x, zOffset) ->
            finger to Vec3(x, -12.0 + finger.ordinal * 6.0, keyPlaneZ + zOffset)
        }

        val keys = objects.mapNotNull { obj ->
            val plane = obj.geometry as? SurfaceGeometry.Plane ?: return@mapNotNull null
            val corners = listOf(
                Vec3(-plane.widthMm / 2, -plane.heightMm / 2, 0.0),
                Vec3(plane.widthMm / 2, -plane.heightMm / 2, 0.0),
                Vec3(plane.widthMm / 2, plane.heightMm / 2, 0.0),
                Vec3(-plane.widthMm / 2, plane.heightMm / 2, 0.0),
            ).map { obj.transform.toWorld(it) }
            KeyShape(
                corners = corners,
                pressed = fingertips.any { (_, point) ->
                    point.z - obj.transform.position.z > 0 && obj.probe(point).insideFootprint
                },
                isBlack = obj.metadata["black"] == "true",
                isButton = obj.metadata["command"] != null,
                note = obj.metadata["note"],
                bottomCentre = obj.transform.toWorld(Vec3(0.0, -plane.heightMm / 2, 0.0)),
            )
        }

        val svg = buildString {
            appendLine("""<svg xmlns="http://www.w3.org/2000/svg" width="$width" height="$height" viewBox="0 0 $width $height">""")
            appendLine("""<rect width="$width" height="$height" fill="#0b0f19"/>""")
            appendLine(millimetreGrid())
            appendLine(caption())
            keys.forEach { appendLine(it.toPolygon()) }
            keys.filter { !it.isBlack && !it.isButton }.forEach { key ->
                val (x, y) = project(key.bottomCentre)
                appendLine(
                    """<text x="${fmt(x)}" y="${fmt(y + 16)}" text-anchor="middle" font-family="monospace" """ +
                        """font-size="12" fill="#5b6478">${key.note}</text>""",
                )
            }
            fingertips.forEach { (finger, point) ->
                val (x, y) = project(point)
                val colour = if (point.z > keyPlaneZ) "#ffd166" else "#8ab4ff"
                appendLine("""<circle cx="${fmt(x)}" cy="${fmt(y)}" r="9" fill="$colour" opacity="0.95"/>""")
                appendLine(
                    """<text x="${fmt(x + 13)}" y="${fmt(y + 4)}" font-family="monospace" font-size="12" """ +
                        """fill="#e6e9f0">${finger.displayName.lowercase()}</text>""",
                )
            }
            appendLine(footer())
            append("</svg>")
        }

        val target = File("../docs/assets/scene-preview.svg")
        target.parentFile?.mkdirs()
        target.writeText(svg)

        assertTrue("preview written", target.length() > 2_000)
        println("scene preview: ${target.absolutePath} (${target.length()} bytes)")
    }

    private inner class KeyShape(
        val corners: List<Vec3>,
        val pressed: Boolean,
        val isBlack: Boolean,
        val isButton: Boolean,
        val note: String?,
        val bottomCentre: Vec3,
    ) {
        fun toPolygon(): String {
            val points = corners.joinToString(" ") { (x, y) -> project(x, y) }
            val colour = when {
                isButton -> "#2f374a"
                pressed && isBlack -> "#3e8fbf"
                pressed -> "#3fc9a3"
                isBlack -> "#20242e"
                else -> "#c9cfdd"
            }
            return """<polygon points="$points" fill="$colour" stroke="#0b0f19" stroke-width="1.5" opacity="0.96"/>"""
        }
    }

    /** Pinhole projection from the environment origin looking down +z, y up in the image. */
    private fun project(point: Vec3): Pair<Double, Double> {
        val scale = focalPx / point.z.coerceAtLeast(1.0)
        return width / 2.0 + point.x * scale to height / 2.0 - point.y * scale
    }

    private fun project(x: Double, y: Double): String {
        val scale = focalPx / keyPlaneZ
        return "${fmt(width / 2.0 + x * scale)},${fmt(height / 2.0 - y * scale)}"
    }

    private fun fmt(value: Double): String = String.format(Locale.ROOT, "%.1f", value)

    private fun millimetreGrid(): String = buildString {
        var x = -400.0
        while (x <= 400.0) {
            val (sx, top) = project(Vec3(x, 200.0, keyPlaneZ))
            val (_, bottom) = project(Vec3(x, -200.0, keyPlaneZ))
            appendLine(
                """<line x1="${fmt(sx)}" y1="${fmt(top)}" x2="${fmt(sx)}" y2="${fmt(bottom)}" """ +
                    """stroke="#1a2133" stroke-width="1"/>""",
            )
            x += 50.0
        }
    }.trimEnd()

    private fun caption() = listOf(
        """<text x="24" y="34" font-family="monospace" font-size="18" fill="#e6e9f0">HandTrace v0.4.0 — virtual scene geometry</text>""",
        """<text x="24" y="58" font-family="monospace" font-size="13" fill="#ff9f6e">SYNTHETIC PREVIEW — not a device screenshot</text>""",
        """<text x="24" y="78" font-family="monospace" font-size="12" fill="#9aa4b8">geometry: the real PianoTool/ControlPanelTool objects, in millimetres</text>""",
        """<text x="24" y="96" font-family="monospace" font-size="12" fill="#9aa4b8">hand: a scripted five-finger pose (no stereo reconstruction was involved)</text>""",
    ).joinToString("\n")

    private fun footer() = listOf(
        """<text x="24" y="${height - 46}" font-family="monospace" font-size="13" fill="#9aa4b8">""" +
            "three fingers pressed (amber, 9 mm into the key) · two hovering (blue, 25 mm in front)</text>",
        """<text x="24" y="${height - 26}" font-family="monospace" font-size="13" fill="#9aa4b8">""" +
            "keys: 8 white (C4–C5) + 5 black · panel: 5 buttons · pitch increases to the right</text>",
    ).joinToString("\n")
}
