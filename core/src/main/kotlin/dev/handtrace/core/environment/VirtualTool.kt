package dev.handtrace.core.environment

import dev.handtrace.core.interaction.InteractionEvent
import dev.handtrace.core.scene.SceneObject

/**
 * A virtual tool: a bundle of scene objects plus the behaviour they perform when touched.
 *
 * The interaction engine knows nothing about tools. It produces [InteractionEvent]s; the environment
 * routes those events to whichever tool owns the object the event names. Adding a new interactive object
 * therefore requires a new [VirtualTool] implementation and nothing else — no engine change, exactly as
 * the platform requirements demand.
 */
interface VirtualTool {
    /** Stable identifier, unique within an environment. */
    val id: String

    /** Human-readable name shown in the UI. */
    val displayName: String

    /** The objects this tool owns. Called once when the tool is attached to an environment. */
    fun objects(): List<SceneObject>

    /** Whether this tool owns [objectId]. */
    fun owns(objectId: String): Boolean

    /** Receives every interaction event for the objects this tool owns. */
    fun onInteraction(event: InteractionEvent)

    /** Called when the environment is stopped/torn down: must silence anything still running. */
    fun reset() {}

    /** Optional per-tool UI metadata (e.g. the pressed amount of each key, for rendering). */
    fun visualState(): Map<String, ToolVisualState> = emptyMap()

    /**
     * Depression of each owned object at [nowMs], 0..1. The renderer pushes the geometry along its normal
     * by this amount, so a pressed key visibly sinks and a released one springs back.
     */
    fun pressAmounts(nowMs: Long): Map<String, Float> = visualState().mapValues { it.value.pressAmount }
}

/** Visual feedback a tool wants the renderer to apply to its objects. */
data class ToolVisualState(
    val objectId: String,
    /** 0 = at rest, 1 = fully pressed. */
    val pressAmount: Float = 0f,
    /** Extra label the renderer may draw (e.g. note name). */
    val label: String? = null,
)
