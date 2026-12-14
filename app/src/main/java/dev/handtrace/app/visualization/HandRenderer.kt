package dev.handtrace.app.visualization

import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.LandmarkValidity
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** One frame handed to the renderer. */
data class RenderFrame(
    /** Only landmarks that are genuine stereo measurements appear here. */
    val points: Map<Int, Vec3>,
    /** All 21 states, so unavailable measurements can be reported honestly in the UI. */
    val states: Map<Int, LandmarkValidity> = emptyMap(),
    /** Optional monocular (MediaPipe world-landmark) reference cloud, clearly a separate overlay. */
    val monocularReference: Map<Int, Vec3> = emptyMap(),
    /** Virtual scene primitives (piano, panel, grabbable solids) in the same millimetres. */
    val scene: SceneRender = SceneRender(),
    val showAxes: Boolean = true,
    val showMonocularReference: Boolean = false,
    /** Hide the skeleton entirely to look at the virtual scene alone. */
    val showLandmarks: Boolean = true,
    /** Colour joints by landmark confidence; when off, valid measurements share one colour. */
    val showConfidence: Boolean = true,
    val label: String = "",
)

/**
 * OpenGL ES 2.0 renderer for the reconstructed hand.
 *
 * Deliberately simple geometry (lines for bones, points for joints, a line triple for the
 * coordinate axes) because the interesting part is the data: only valid stereo measurements are
 * drawn, at their measured positions in millimetres.
 */
class HandRenderer : GLSurfaceView.Renderer {

    @Volatile
    private var frame: RenderFrame = RenderFrame(emptyMap())

    var yawDeg: Float = -35f
    var pitchDeg: Float = 18f
    var distanceMm: Float = 420f

    private var program = 0
    private var positionHandle = 0
    private var mvpHandle = 0
    private var colorHandle = 0
    private var pointSizeHandle = 0

    private val projection = FloatArray(16)
    private val view = FloatArray(16)
    private val mvp = FloatArray(16)
    private val eye = FloatArray(3)
    private val center = FloatArray(3)
    private val up = FloatArray(3)

    private val vertexBuffer: FloatBuffer = ByteBuffer.allocateDirect(MAX_VERTICES * 3 * 4).asFloatBuffer()
    private var viewportWidth = 1
    private var viewportHeight = 1

    // Render-rate measurement for the performance panel: frames actually drawn, measured here.
    private var drawnFrames = 0L
    private var fpsWindowStartNs = 0L
    private var fpsWindowFrames = 0

    @Volatile
    var renderFps: Double = 0.0
        private set

    @Volatile
    var drawnFrameCount: Long = 0L
        private set

    fun update(newFrame: RenderFrame) {
        frame = newFrame
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = buildProgram()
        positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        mvpHandle = GLES20.glGetUniformLocation(program, "uMvp")
        colorHandle = GLES20.glGetUniformLocation(program, "uColor")
        pointSizeHandle = GLES20.glGetUniformLocation(program, "uPointSize")
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glClearColor(0.043f, 0.063f, 0.125f, 1f)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width.coerceAtLeast(1)
        viewportHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        measureRenderRate()
        val current = frame
        if (current.points.isEmpty() && current.scene.isEmpty) return

        val aspect = viewportWidth.toFloat() / viewportHeight.toFloat()
        Matrix.perspectiveM(projection, 0, 45f, aspect, 10f, 5000f)

        // Look at the centroid of the measured points, falling back to the scene, then orbit around it.
        val centroid = if (current.points.isNotEmpty()) centroid(current.points) else (current.scene.centre ?: Vec3(0.0, 0.0, 550.0))
        val yawRad = Math.toRadians(yawDeg.toDouble()).toFloat()
        val pitchRad = Math.toRadians(pitchDeg.toDouble()).toFloat()
        eye[0] = (centroid.x + distanceMm * kotlin.math.cos(pitchRad) * kotlin.math.sin(yawRad)).toFloat()
        eye[1] = (centroid.y + distanceMm * kotlin.math.sin(pitchRad)).toFloat()
        eye[2] = (centroid.z + distanceMm * kotlin.math.cos(pitchRad) * kotlin.math.cos(yawRad)).toFloat()
        center[0] = centroid.x.toFloat()
        center[1] = centroid.y.toFloat()
        center[2] = centroid.z.toFloat()
        up[0] = 0f
        up[1] = 1f
        up[2] = 0f
        Matrix.setLookAtM(view, 0, eye[0], eye[1], eye[2], center[0], center[1], center[2], up[0], up[1], up[2])
        Matrix.multiplyMM(mvp, 0, projection, 0, view, 0)

        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(mvpHandle, 1, false, mvp, 0)

        if (!current.scene.isEmpty) drawScene(current.scene)
        if (current.showAxes) drawAxes(centroid)
        if (current.showLandmarks) {
            drawBones(current)
            drawJoints(current)
        }
        if (current.showMonocularReference) drawMonocular(current)
    }

    private fun measureRenderRate() {
        drawnFrames++
        drawnFrameCount = drawnFrames
        val now = System.nanoTime()
        if (fpsWindowStartNs == 0L) {
            fpsWindowStartNs = now
            fpsWindowFrames = 0
            return
        }
        fpsWindowFrames++
        val elapsed = now - fpsWindowStartNs
        if (elapsed >= 1_000_000_000L) {
            renderFps = fpsWindowFrames * 1e9 / elapsed
            fpsWindowStartNs = now
            fpsWindowFrames = 0
        }
    }

    /** Filled scene quads (keys, buttons, block faces), then their outlines. */
    private fun drawScene(scene: SceneRender) {
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        for (quad in scene.quads) {
            if (quad.corners.size < 3) continue
            val vertices = FloatArray(quad.corners.size * 3)
            quad.corners.forEachIndexed { index, corner ->
                vertices[index * 3] = corner.x.toFloat()
                vertices[index * 3 + 1] = corner.y.toFloat()
                vertices[index * 3 + 2] = corner.z.toFloat()
            }
            val color = floatArrayOf(quad.color.r, quad.color.g, quad.color.b, 0.92f)
            drawVertices(vertices, GLES20.GL_TRIANGLE_FAN, color, 1f)
        }
        for (line in scene.lines) {
            val vertices = floatArrayOf(
                line.a.x.toFloat(), line.a.y.toFloat(), line.a.z.toFloat(),
                line.b.x.toFloat(), line.b.y.toFloat(), line.b.z.toFloat(),
            )
            GLES20.glLineWidth(2f)
            drawVertices(vertices, GLES20.GL_LINES, floatArrayOf(line.color.r, line.color.g, line.color.b, 1f), 1f)
        }
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun drawAxes(origin: Vec3) {
        val scale = 60f
        val ox = origin.x.toFloat()
        val oy = origin.y.toFloat()
        val oz = origin.z.toFloat()
        val axes = floatArrayOf(
            ox, oy, oz, ox + scale, oy, oz,
            ox, oy, oz, ox, oy + scale, oz,
            ox, oy, oz, ox, oy, oz + scale,
        )
        GLES20.glLineWidth(2f)
        for (axis in 0 until 3) {
            val color = when (axis) {
                0 -> floatArrayOf(0.95f, 0.35f, 0.35f, 1f)
                1 -> floatArrayOf(0.45f, 0.9f, 0.45f, 1f)
                else -> floatArrayOf(0.45f, 0.65f, 1f, 1f)
            }
            drawVertices(axes.copyOfRange(axis * 6, axis * 6 + 6), GLES20.GL_LINES, color, 1f)
        }
    }

    private fun drawBones(current: RenderFrame) {
        val vertices = ArrayList<Float>(HandLandmarks.BONES.size * 6)
        for ((a, b) in HandLandmarks.BONES) {
            val pa = current.points[a] ?: continue
            val pb = current.points[b] ?: continue
            vertices.add(pa.x.toFloat()); vertices.add(pa.y.toFloat()); vertices.add(pa.z.toFloat())
            vertices.add(pb.x.toFloat()); vertices.add(pb.y.toFloat()); vertices.add(pb.z.toFloat())
        }
        if (vertices.isEmpty()) return
        GLES20.glLineWidth(3f)
        drawVertices(vertices.toFloatArray(), GLES20.GL_LINES, floatArrayOf(0.22f, 0.88f, 0.69f, 1f), 1f)
    }

    private fun drawJoints(current: RenderFrame) {
        for ((index, point) in current.points) {
            val reported = current.states[index] ?: LandmarkValidity.VALID
            // With the confidence colouring switched off, every measured joint looks the same.
            val state = if (current.showConfidence) reported else LandmarkValidity.VALID
            val color = when (state) {
                LandmarkValidity.VALID -> if (index in HandLandmarks.TIPS) {
                    floatArrayOf(0.98f, 0.85f, 0.35f, 1f)
                } else {
                    floatArrayOf(0.55f, 0.75f, 1f, 1f)
                }
                LandmarkValidity.LOW_CONFIDENCE -> floatArrayOf(0.95f, 0.65f, 0.2f, 1f)
                else -> floatArrayOf(0.6f, 0.6f, 0.6f, 1f)
            }
            val size = if (index in HandLandmarks.TIPS) 12f else 9f
            drawVertices(
                floatArrayOf(point.x.toFloat(), point.y.toFloat(), point.z.toFloat()),
                GLES20.GL_POINTS,
                color,
                size,
            )
        }
    }

    private fun drawMonocular(current: RenderFrame) {
        val vertices = ArrayList<Float>()
        for ((a, b) in HandLandmarks.BONES) {
            val pa = current.monocularReference[a] ?: continue
            val pb = current.monocularReference[b] ?: continue
            vertices.add(pa.x.toFloat()); vertices.add(pa.y.toFloat()); vertices.add(pa.z.toFloat())
            vertices.add(pb.x.toFloat()); vertices.add(pb.y.toFloat()); vertices.add(pb.z.toFloat())
        }
        if (vertices.isEmpty()) return
        GLES20.glLineWidth(1f)
        drawVertices(vertices.toFloatArray(), GLES20.GL_LINES, floatArrayOf(0.7f, 0.5f, 0.9f, 0.7f), 1f)
    }

    private fun drawVertices(vertices: FloatArray, mode: Int, color: FloatArray, pointSize: Float) {
        if (vertices.isEmpty()) return
        vertexBuffer.clear()
        val count = minOf(vertices.size, MAX_VERTICES * 3)
        vertexBuffer.put(vertices, 0, count)
        vertexBuffer.position(0)
        GLES20.glVertexAttribPointer(positionHandle, 3, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glUniform4fv(colorHandle, 1, color, 0)
        GLES20.glUniform1f(pointSizeHandle, pointSize)
        GLES20.glDrawArrays(mode, 0, count / 3)
        GLES20.glDisableVertexAttribArray(positionHandle)
    }

    private fun centroid(points: Map<Int, Vec3>): Vec3 {
        if (points.isEmpty()) return Vec3.ZERO
        var x = 0.0
        var y = 0.0
        var z = 0.0
        for (p in points.values) {
            x += p.x; y += p.y; z += p.z
        }
        val n = points.size
        return Vec3(x / n, y / n, z / n)
    }

    private fun buildProgram(): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        return shader
    }

    companion object {
        private const val MAX_VERTICES = 4096

        private const val VERTEX_SHADER = """
            uniform mat4 uMvp;
            uniform float uPointSize;
            attribute vec3 aPosition;
            void main() {
                gl_Position = uMvp * vec4(aPosition, 1.0);
                gl_PointSize = uPointSize;
            }
        """

        private const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform vec4 uColor;
            void main() {
                gl_FragColor = uColor;
            }
        """
    }
}
