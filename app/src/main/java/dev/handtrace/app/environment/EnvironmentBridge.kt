package dev.handtrace.app.environment

import android.os.SystemClock
import android.util.Log
import dev.handtrace.app.audio.AndroidAudioEngine
import dev.handtrace.app.reconstruction.ReconstructionPipeline
import dev.handtrace.app.visualization.RenderLine
import dev.handtrace.app.visualization.RenderQuad
import dev.handtrace.app.visualization.SceneRender
import dev.handtrace.core.audio.PianoSynth
import dev.handtrace.core.diagnostics.FpsCounter
import dev.handtrace.core.diagnostics.RollingStat
import dev.handtrace.core.environment.ControlPanelTool
import dev.handtrace.core.environment.EnvironmentCommand
import dev.handtrace.core.environment.EnvironmentFrame
import dev.handtrace.core.environment.EnvironmentInput
import dev.handtrace.core.environment.VirtualEnvironment
import dev.handtrace.core.interaction.FingertipId
import dev.handtrace.core.interaction.HandPose
import dev.handtrace.core.interaction.InteractionEvent
import dev.handtrace.core.interaction.InteractionState
import dev.handtrace.core.math.Quaternion
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.piano.PianoEvent
import dev.handtrace.core.piano.PianoTool
import dev.handtrace.core.scene.EnvironmentFrame as CameraFrame
import dev.handtrace.core.scene.Rgb
import dev.handtrace.core.scene.SceneObject
import dev.handtrace.core.scene.SurfaceGeometry
import java.util.concurrent.atomic.AtomicReference

/**
 * Adapter between the measurement pipeline and the virtual environment.
 *
 * This is the seam between layers 3/4 (stereo reconstruction in camera millimetres) and layer 5+ (spatial
 * interaction in environment millimetres). It converts coordinates, builds the hand pose, drives
 * [VirtualEnvironment], feeds the audio engine, converts the scene into render primitives, and measures the
 * latencies the performance panel reports.
 *
 * Every number it exposes is measured on the running device — nothing is a constant and nothing is
 * estimated from a model.
 */
class EnvironmentBridge(
    private val audio: AndroidAudioEngine,
    val environment: VirtualEnvironment = VirtualEnvironment(),
    private val onCommand: (EnvironmentCommand) -> Unit = {},
    private val onPianoEvent: (PianoEvent) -> Unit = {},
) {
    private val synth: PianoSynth get() = audio.synth

    private val trackingFps = FpsCounter()
    private val updateMs = RollingStat(120)
    private val interactionMs = RollingStat(120)
    private val audioMs = RollingStat(120)

    private val latest = AtomicReference<Snapshot?>(null)
    private var lastAudioLatencySeen = Double.NaN

    private var previousPalm: Vec3? = null
    private var previousPalmAtMs = 0L

    var updates: Long = 0L
        private set
    var pressCount: Long = 0L
        private set
    var framesSincePress = 0
        private set

    /** Everything the UI and the renderer need for one environment frame. */
    data class Snapshot(
        val atMs: Long,
        val frame: EnvironmentFrame,
        val scene: SceneRender,
        val soundingNotes: Set<Int>,
        val trackingFps: Double,
        val updateMs: Double,
        val updateP95Ms: Double,
        val interactionLatencyMs: Double,
        val interactionLatencyP95Ms: Double,
        val audioLatencyMs: Double,
        val audioBufferMs: Double,
        val audioRunning: Boolean,
        val voices: Int,
        val memoryMb: Double,
        val cpuPercent: Double,
        val pressCount: Long,
    ) {
        val pressedObjects: List<String>
            get() = frame.states.filter { it.state == InteractionState.PRESSED }.map { it.objectId }.distinct()

        val activeFingers: Int
            get() = frame.states.filter { it.state != InteractionState.IDLE }.size
    }

    init {
        environment.install(PianoTool(synth = synth, listener = { onPianoEvent(it) }))
        environment.install(ControlPanelTool(onCommand = { onCommand(it) }))
    }

    fun start() {
        audio.start()
        Log.i(TAG, "environment started: ${environment.scene.size} objects, audio=${audio.isRunning}")
    }

    fun stop() {
        environment.reset()
        audio.stop()
        previousPalm = null
    }

    /** Called for every accepted stereo reconstruction, on the measurement thread. */
    fun onReconstruction(output: ReconstructionPipeline.Output, nowNs: Long) {
        val nowMs = nowNs / 1_000_000L
        val tracking = trackingFps.tick(nowNs)

        val points = HashMap<Int, Vec3>(21)
        points.putAll(output.reconstruction.validPoints)
        points.putAll(output.filtered.points)

        val fingertips = HashMap<FingertipId, Vec3>(5)
        for (finger in FingertipId.DEFAULT_HAND_FINGERS) {
            val point = points[FingertipId.tipLandmark(finger.finger)] ?: continue
            fingertips[finger] = CameraFrame.fromCamera(point)
        }

        val pose = buildPose(output, points, nowMs)
        if (pose == null) {
            // No usable pose this frame: report the fingertips anyway, but tell the environment nothing is
            // measured, which makes it release presses through the LOST_TRACKING path.
            onNoReconstruction(nowMs)
            return
        }

        val startedAt = SystemClock.elapsedRealtimeNanos()
        val frame = environment.update(
            EnvironmentInput(fingertipsMm = fingertips, handPoses = listOf(pose), trackingOk = true),
            nowMs,
        )
        val elapsedMs = (SystemClock.elapsedRealtimeNanos() - startedAt) / 1e6
        updateMs.add(elapsedMs)
        updates++

        val pressEvents = frame.events.filterIsInstance<InteractionEvent.Press>()
        if (pressEvents.isNotEmpty()) {
            pressCount += pressEvents.size
            framesSincePress = 0
            audio.noteEnqueued()
            // End-to-end: primary camera capture → press reported by the interaction engine.
            val captureMs = output.primary.commonTimelineNs / 1e6
            val latency = nowMs - captureMs
            if (latency in -50.0..2000.0) interactionMs.add(latency)
        } else {
            framesSincePress++
        }

        val renderLatency = audio.renderLatencyMs
        if (renderLatency.isFinite() && renderLatency != lastAudioLatencySeen) {
            audioMs.add(renderLatency)
            lastAudioLatencySeen = renderLatency
        }

        publish(nowMs, frame, tracking, output)
    }

    /** Called when the pipeline produced nothing usable this cycle. */
    fun onNoReconstruction(nowMs: Long) {
        val frame = environment.update(EnvironmentInput(trackingOk = false), nowMs)
        framesSincePress++
        val current = latest.get() ?: return
        latest.set(current.copy(atMs = nowMs, frame = frame, scene = buildScene(frame), soundingNotes = emptySet()))
    }

    fun snapshot(): Snapshot? = latest.get()

    fun reset() {
        environment.resetTools()
        previousPalm = null
    }

    private fun publish(nowMs: Long, frame: EnvironmentFrame, trackingFpsRate: Double, output: ReconstructionPipeline.Output) {
        val updateStat = updateMs.snapshot()
        val interactionStat = interactionMs.snapshot()
        latest.set(
            Snapshot(
                atMs = nowMs,
                frame = frame,
                scene = buildScene(frame),
                soundingNotes = soundingNotes(),
                trackingFps = trackingFpsRate,
                updateMs = updateStat.mean,
                updateP95Ms = updateStat.p95,
                interactionLatencyMs = interactionStat.mean,
                interactionLatencyP95Ms = interactionStat.p95,
                audioLatencyMs = audioMs.snapshot().p95,
                audioBufferMs = audio.bufferLatencyMs,
                audioRunning = audio.isRunning,
                voices = synth.activeVoiceCount,
                memoryMb = memoryMb(),
                cpuPercent = cpuPercent(),
                pressCount = pressCount,
            ),
        )
        // Keep the output referenced so a future replay recorder can persist the exact frame that produced
        // these interactions; nothing is derived from it here.
        lastOutputAtMs = output.reconstruction.primaryTimelineNs / 1_000_000L
    }

    private var lastOutputAtMs = 0L

    private fun soundingNotes(): Set<Int> = (environment.tool("piano") as? PianoTool)?.soundingNotes ?: emptySet()

    // ------------------------------------------------------------------ conversion

    /** Mean of the wrist and the four measured MCP joints; only measured landmarks contribute. */
    private fun palmCentre(points: Map<Int, Vec3>): Vec3? {
        val indices = listOf(
            HandLandmarks.WRIST,
            HandLandmarks.INDEX_MCP,
            HandLandmarks.MIDDLE_MCP,
            HandLandmarks.RING_MCP,
            HandLandmarks.PINKY_MCP,
        )
        val measured = indices.mapNotNull { points[it] }
        if (measured.isEmpty()) return null
        var sum = Vec3.ZERO
        for (point in measured) sum += point
        return sum / measured.size.toDouble()
    }

    private fun buildPose(output: ReconstructionPipeline.Output, points: Map<Int, Vec3>, nowMs: Long): HandPose? {
        val palm = palmCentre(points) ?: return null
        val handFrame = output.reconstruction.handFrame
        val orientation = if (handFrame != null) {
            // The reconstructed hand frame is in camera coordinates. Convert the *rotation* into the
            // environment frame rather than mirroring its basis vectors, because a mirror flips handedness
            // and would turn a right hand into a left one.
            val cameraRotation = Quaternion.fromBasis(handFrame.xAxis, handFrame.yAxis, handFrame.zAxis)
            CameraFrame.orientationFromCamera(cameraRotation)
        } else {
            Quaternion.IDENTITY
        }

        val palmEnvironment = CameraFrame.fromCamera(palm)
        val velocity = previousPalm?.let { previous ->
            val dt = (nowMs - previousPalmAtMs) / 1000.0
            if (dt > 1e-3) palmEnvironment.distanceTo(previous) / dt else 0.0
        } ?: 0.0
        previousPalm = palmEnvironment
        previousPalmAtMs = nowMs

        return HandPose.of(
            palmCentre = palmEnvironment,
            xAxis = orientation.rotate(Vec3.UNIT_X),
            yAxis = orientation.rotate(Vec3.UNIT_Y),
            zAxis = orientation.rotate(Vec3.UNIT_Z),
            thumbTip = points[HandLandmarks.THUMB_TIP]?.let { CameraFrame.fromCamera(it) },
            indexTip = points[HandLandmarks.INDEX_TIP]?.let { CameraFrame.fromCamera(it) },
            middleTip = points[HandLandmarks.MIDDLE_TIP]?.let { CameraFrame.fromCamera(it) },
            pinkyTip = points[HandLandmarks.PINKY_TIP]?.let { CameraFrame.fromCamera(it) },
            velocityMmPerSec = velocity.coerceIn(0.0, 10_000.0),
        )
    }

    // ------------------------------------------------------------------ render data

    /**
     * Converts the scene into line/quad primitives in environment millimetres.
     *
     * Done here, not in the renderer, so the renderer stays a dumb consumer and so the same conversion can
     * later be reused for scene replay.
     */
    fun buildScene(frame: EnvironmentFrame): SceneRender {
        val quads = ArrayList<RenderQuad>()
        val lines = ArrayList<RenderLine>()
        for (obj in frame.visibleObjects) {
            val pressed = (frame.pressAmounts[obj.id] ?: 0f).coerceIn(0f, 1f)
            val color = obj.color.mix(obj.pressedColor, pressed.toDouble())
            val outline = if (frame.selectedObjectId == obj.id) Rgb.WHITE else color.mix(Rgb.BLACK, 0.45)
            when (val geometry = obj.geometry) {
                is SurfaceGeometry.Plane -> {
                    // Pressed keys sink along their own normal: the visual state *is* the engine state.
                    val z = -pressed * SINK_MM
                    val halfW = geometry.widthMm / 2
                    val halfH = geometry.heightMm / 2
                    val corners = listOf(
                        Vec3(-halfW, -halfH, z),
                        Vec3(halfW, -halfH, z),
                        Vec3(halfW, halfH, z),
                        Vec3(-halfW, halfH, z),
                    ).map { obj.transform.toWorld(it) }
                    quads.add(RenderQuad(corners, color))
                    for (i in corners.indices) {
                        lines.add(RenderLine(corners[i], corners[(i + 1) % corners.size], outline))
                    }
                }

                is SurfaceGeometry.Box -> {
                    val h = Vec3(geometry.sizeMm.x / 2, geometry.sizeMm.y / 2, geometry.sizeMm.z / 2)
                    val corners = boxCorners(h).map { obj.transform.toWorld(it) }
                    quads.addAll(boxFaces(corners, color))
                    lines.addAll(boxEdges(corners, outline))
                }

                is SurfaceGeometry.Sphere -> {
                    lines.addAll(sphereWireframe(obj, geometry.radiusMm, outline))
                }
            }
        }
        return SceneRender(quads, lines)
    }

    private fun boxCorners(h: Vec3): List<Vec3> = listOf(
        Vec3(-h.x, -h.y, -h.z), Vec3(h.x, -h.y, -h.z), Vec3(h.x, h.y, -h.z), Vec3(-h.x, h.y, -h.z),
        Vec3(-h.x, -h.y, h.z), Vec3(h.x, -h.y, h.z), Vec3(h.x, h.y, h.z), Vec3(-h.x, h.y, h.z),
    )

    private fun boxFaces(c: List<Vec3>, color: Rgb): List<RenderQuad> = listOf(
        RenderQuad(listOf(c[0], c[1], c[2], c[3]), color.mix(Rgb.BLACK, 0.3)),
        RenderQuad(listOf(c[4], c[5], c[6], c[7]), color),
        RenderQuad(listOf(c[0], c[1], c[5], c[4]), color.mix(Rgb.BLACK, 0.12)),
        RenderQuad(listOf(c[3], c[2], c[6], c[7]), color.mix(Rgb.BLACK, 0.18)),
        RenderQuad(listOf(c[0], c[3], c[7], c[4]), color.mix(Rgb.BLACK, 0.24)),
        RenderQuad(listOf(c[1], c[2], c[6], c[5]), color.mix(Rgb.BLACK, 0.24)),
    )

    private fun boxEdges(c: List<Vec3>, color: Rgb): List<RenderLine> {
        val pairs = listOf(
            0 to 1, 1 to 2, 2 to 3, 3 to 0,
            4 to 5, 5 to 6, 6 to 7, 7 to 4,
            0 to 4, 1 to 5, 2 to 6, 3 to 7,
        )
        return pairs.map { (a, b) -> RenderLine(c[a], c[b], color) }
    }

    private fun sphereWireframe(obj: SceneObject, radiusMm: Double, color: Rgb): List<RenderLine> {
        val lines = ArrayList<RenderLine>()
        val segments = 24
        val radius = radiusMm * obj.scaleFactor
        for (axis in 0 until 3) {
            var previous: Vec3? = null
            for (i in 0..segments) {
                val angle = 2.0 * Math.PI * i / segments
                val point = when (axis) {
                    0 -> Vec3(0.0, Math.cos(angle) * radius, Math.sin(angle) * radius)
                    1 -> Vec3(Math.cos(angle) * radius, 0.0, Math.sin(angle) * radius)
                    else -> Vec3(Math.cos(angle) * radius, Math.sin(angle) * radius, 0.0)
                }
                val world = obj.transform.toWorld(point)
                previous?.let { lines.add(RenderLine(it, world, color)) }
                previous = world
            }
        }
        return lines
    }

    // ------------------------------------------------------------------ metrics

    private fun memoryMb(): Double {
        val runtime = Runtime.getRuntime()
        return (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0)
    }

    private var lastCpuSampleNs = 0L
    private var lastCpuTicks = 0L
    private var cpuPercentCache = Double.NaN

    /** Process CPU usage from `/proc/self/stat`; NaN until two samples exist (the UI shows "—"). */
    private fun cpuPercent(): Double {
        val now = SystemClock.elapsedRealtimeNanos()
        val ticks = readProcessTicks()
        if (ticks < 0) return Double.NaN
        val previousNs = lastCpuSampleNs
        val previousTicks = lastCpuTicks
        lastCpuSampleNs = now
        lastCpuTicks = ticks
        if (previousNs == 0L) return Double.NaN
        val elapsedSec = (now - previousNs) / 1e9
        if (elapsedSec <= 1e-6) return cpuPercentCache
        val totalCpuSec = (ticks - previousTicks) / 100.0 // USER_HZ
        cpuPercentCache = (totalCpuSec / elapsedSec * 100.0).coerceIn(0.0, 100.0 * Runtime.getRuntime().availableProcessors())
        return cpuPercentCache
    }

    private fun readProcessTicks(): Long = try {
        val stat = java.io.File("/proc/self/stat").readText()
        val fields = stat.substringAfterLast(") ").split(' ')
        val utime = fields.getOrNull(11)?.toLongOrNull() ?: 0L
        val stime = fields.getOrNull(12)?.toLongOrNull() ?: 0L
        utime + stime
    } catch (t: Throwable) {
        -1L
    }

    companion object {
        private const val TAG = "HandTraceEnv"

        /** How far a pressed key sinks, in millimetres. */
        const val SINK_MM = 5.0
    }
}
