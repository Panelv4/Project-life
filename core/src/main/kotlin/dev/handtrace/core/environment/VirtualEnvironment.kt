package dev.handtrace.core.environment

import dev.handtrace.core.interaction.FingertipId
import dev.handtrace.core.interaction.FingertipRegistry
import dev.handtrace.core.interaction.FingerObjectState
import dev.handtrace.core.interaction.HandPose
import dev.handtrace.core.interaction.InteractionEngine
import dev.handtrace.core.interaction.InteractionEvent
import dev.handtrace.core.interaction.InteractionState
import dev.handtrace.core.manipulation.ManipulationController
import dev.handtrace.core.manipulation.ManipulationMode
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.scene.ObjectCapability
import dev.handtrace.core.scene.Scene
import dev.handtrace.core.scene.SceneObject

/** One frame of input to the environment, already in environment millimetres. */
data class EnvironmentInput(
    /** Raw fingertip positions this frame (environment frame). Missing fingers are simply absent. */
    val fingertipsMm: Map<FingertipId, Vec3> = emptyMap(),
    /** Hand poses for this frame, index 0 = primary hand. */
    val handPoses: List<HandPose> = emptyList(),
    /** False when the tracking pipeline reports no usable reconstruction. */
    val trackingOk: Boolean = true,
)

/** Everything the renderer/UI needs after one environment update. */
data class EnvironmentFrame(
    val atMs: Long,
    val events: List<InteractionEvent>,
    val states: List<FingerObjectState>,
    val visibleObjects: List<SceneObject>,
    /** Per-object depression 0..1, for keys/buttons. */
    val pressAmounts: Map<String, Float>,
    val selectedObjectId: String?,
    val manipulationMode: ManipulationMode,
    val grabbedObjectId: String?,
    /** Per-fingertip distance to the nearest surface, for the UI's interaction indicators. */
    val fingertipDistancesMm: Map<FingertipId, Double>,
    val activeFingertips: Int,
    val trackingOk: Boolean,
)

/**
 * The virtual environment: the single coordinator that owns the scene, the fingertip registry, the
 * interaction engine, the manipulation controller and the installed tools.
 *
 * It is pure logic — no Android, no GL, no audio device, no camera. The app feeds it fingertip positions
 * and hand poses and gets back events plus render state. That is what lets the entire interaction system be
 * unit-tested without a device, and what keeps the ten layers separate: the environment is layer 6/7
 * (spatial interaction), and rendering (8), audio (9) and recording (10) are separate consumers.
 */
class VirtualEnvironment(
    val scene: Scene = Scene(),
    val fingertipRegistry: FingertipRegistry = FingertipRegistry(),
    val engine: InteractionEngine = InteractionEngine(),
    val manipulator: ManipulationController = ManipulationController(),
) {
    private val tools = LinkedHashMap<String, VirtualTool>()

    var selectedObjectId: String? = null
        private set

    var lastFrame: EnvironmentFrame? = null
        private set

    var updateCount: Long = 0L
        private set

    val installedTools: List<VirtualTool> get() = tools.values.toList()

    /** Registers a tool and its objects. Re-installing the same id replaces it. */
    fun install(tool: VirtualTool) {
        tools[tool.id]?.objects()?.forEach { scene.remove(it.id) }
        tools[tool.id] = tool
        scene.registerAll(tool.objects())
    }

    fun uninstall(toolId: String) {
        val tool = tools.remove(toolId) ?: return
        tool.reset()
        tool.objects().forEach { scene.remove(it.id) }
    }

    fun tool(toolId: String): VirtualTool? = tools[toolId]

    fun toolFor(objectId: String): VirtualTool? = tools.values.firstOrNull { it.owns(objectId) }

    fun select(objectId: String?) {
        selectedObjectId = objectId
        manipulator.select(objectId)
    }

    fun update(input: EnvironmentInput, nowMs: Long): EnvironmentFrame {
        updateCount++
        if (!input.trackingOk) {
            // Nothing is measured this frame. The grab is cancelled immediately, and every fingertip is
            // reported as lost so the engine runs its LOST_TRACKING path: a press survives the grace window
            // (brief occlusion must not cut a note) and is force-released afterwards, which the tools turn
            // into note-offs. Nothing is silenced behind the tools' backs.
            manipulator.cancel()
            val lost = fingertipRegistry.samples().map { it.copy(visible = false) }
            val frame = engine.update(lost, scene, nowMs)
            frame.events.forEach { dispatch(it) }
            val out = buildFrame(nowMs, frame.events, frame.states, emptyMap(), false)
            lastFrame = out
            return out
        }

        val samples = fingertipRegistry.update(input.fingertipsMm, nowMs)
        val interaction = engine.update(samples, scene, nowMs)
        for (event in interaction.events) dispatch(event)

        // Pressing a selectable object selects it (the UI highlights it); nothing else changes.
        val pressedSelectable = interaction.events
            .filterIsInstance<InteractionEvent.Press>()
            .mapNotNull { event -> scene.get(event.objectId)?.takeIf { ObjectCapability.SELECTABLE in it.capabilities }?.id }
            .lastOrNull()
        if (pressedSelectable != null) {
            selectedObjectId = pressedSelectable
            manipulator.select(pressedSelectable)
        }

        val manipulation = manipulator.update(input.handPoses, scene, nowMs)
        if (manipulation.releasedThisFrame) selectedObjectId = manipulator.selectedObjectId

        val pressAmounts = HashMap<String, Float>()
        for (tool in tools.values) pressAmounts.putAll(tool.pressAmounts(nowMs))
        // A finger that is pressing something depresses it immediately, even before the tool's own decay
        // bookkeeping has run (keeps the visual and the audio in the same frame).
        for (state in interaction.states) {
            if (state.state == InteractionState.PRESSED) pressAmounts[state.objectId] = 1f
        }

        val distances = HashMap<FingertipId, Double>()
        for (sample in samples) {
            if (!sample.visible) continue
            val nearest = scene.nearest(sample.position, INPUT_DISTANCE_LIMIT_MM) { !it.locked && it.visible }
            if (nearest != null) distances[sample.id] = nearest.second.signedDistanceMm
        }

        val out = buildFrame(nowMs, interaction.events, interaction.states, pressAmounts, true, distances, samples.count { it.visible })
        lastFrame = out
        return out
    }

    private fun buildFrame(
        nowMs: Long,
        events: List<InteractionEvent>,
        states: List<FingerObjectState>,
        pressAmounts: Map<String, Float>,
        trackingOk: Boolean,
        distances: Map<FingertipId, Double> = emptyMap(),
        activeFingertips: Int = 0,
    ): EnvironmentFrame = EnvironmentFrame(
        atMs = nowMs,
        events = events,
        states = states,
        visibleObjects = scene.visible(),
        pressAmounts = pressAmounts,
        selectedObjectId = selectedObjectId,
        manipulationMode = manipulator.mode,
        grabbedObjectId = manipulator.grab?.objectId,
        fingertipDistancesMm = distances,
        activeFingertips = activeFingertips,
        trackingOk = trackingOk,
    )

    private fun dispatch(event: InteractionEvent) {
        toolFor(event.objectId)?.onInteraction(event)
    }

    /** Silent everything: used when the environment is torn down or the pipeline stops. */
    fun reset() {
        tools.values.forEach { it.reset() }
        engine.reset()
        manipulator.reset()
        fingertipRegistry.reset()
        selectedObjectId = null
        lastFrame = null
    }

    /** Resets only the tools (e.g. "Reset" button) while keeping the scene and selection. */
    fun resetTools() {
        tools.values.forEach { it.reset() }
        engine.reset()
        manipulator.cancel()
    }

    companion object {
        /** Distances beyond this are not reported per fingertip (the UI shows "far"). */
        const val INPUT_DISTANCE_LIMIT_MM = 120.0

        /**
         * Builds the default environment: a one-octave piano facing the camera plus the control panel.
         * The app can install further tools with [install]; no engine code changes are needed.
         */
        fun standard(
            synth: dev.handtrace.core.audio.PianoSynth? = null,
            onCommand: (EnvironmentCommand) -> Unit = {},
            pianoListener: (dev.handtrace.core.piano.PianoEvent) -> Unit = {},
        ): VirtualEnvironment {
            val environment = VirtualEnvironment()
            environment.install(dev.handtrace.core.piano.PianoTool(synth = synth, listener = pianoListener))
            environment.install(ControlPanelTool(onCommand = onCommand))
            return environment
        }
    }
}
