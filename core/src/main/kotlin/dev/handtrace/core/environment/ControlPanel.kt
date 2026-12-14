package dev.handtrace.core.environment

import dev.handtrace.core.interaction.InteractionEvent
import dev.handtrace.core.math.Quaternion
import dev.handtrace.core.math.Transform
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.scene.ObjectCapability
import dev.handtrace.core.scene.ObjectKind
import dev.handtrace.core.scene.Rgb
import dev.handtrace.core.scene.SceneObject
import dev.handtrace.core.scene.SurfaceGeometry
import kotlin.math.PI

/** Commands a [ControlPanelTool] button can emit. The app decides what each one does. */
enum class EnvironmentCommand {
    TOGGLE_LANDMARKS,
    TOGGLE_AXES,
    TOGGLE_CONFIDENCE,
    RESET_SCENE,
    CLEAR_SELECTION,
}

/** One button of the virtual control panel. */
data class ControlButton(
    val command: EnvironmentCommand,
    val label: String,
    val localCentre: Vec3,
    val widthMm: Double = 78.0,
    val heightMm: Double = 46.0,
)

/**
 * A 2×3 control panel floating beside the keyboard.
 *
 * These are real scene objects driven by the same interaction engine as the piano, which is what makes the
 * virtual scene the primary interface instead of a debug overlay: toggling the landmark overlay or
 * resetting the scene is done with a finger in mid-air, exactly like pressing a key.
 */
class ControlPanelTool(
    override val id: String = "panel",
    val transform: Transform = defaultTransform(),
    private val onCommand: (EnvironmentCommand) -> Unit = {},
) : VirtualTool {

    override val displayName: String = "Controls"

    val buttons: List<ControlButton> = buildButtons()

    private val objects: Map<String, SceneObject> = buttons.associate { button ->
        objectId(button.command) to SceneObject(
            id = objectId(button.command),
            label = button.label,
            kind = ObjectKind.BUTTON,
            geometry = SurfaceGeometry.Plane(button.widthMm, button.heightMm),
            transform = transform.composeChild(Transform(position = button.localCentre)),
            color = Rgb(0.30f, 0.34f, 0.44f),
            pressedColor = Rgb(0.35f, 0.86f, 0.72f),
            capabilities = setOf(ObjectCapability.PRESSABLE, ObjectCapability.SELECTABLE),
            metadata = mapOf("command" to button.command.name, "label" to button.label),
        )
    }

    private val pressed = HashMap<String, Long>()
    private val lastRelease = HashMap<String, Long>()

    override fun objects(): List<SceneObject> = objects.values.toList()

    override fun owns(objectId: String): Boolean = objects.containsKey(objectId)

    override fun onInteraction(event: InteractionEvent) {
        val command = objects[event.objectId]?.metadata?.get("command")?.let { name ->
            EnvironmentCommand.entries.firstOrNull { it.name == name }
        } ?: return
        when (event) {
            is InteractionEvent.Press -> {
                pressed[event.objectId] = event.atMs
                onCommand(command)
            }

            is InteractionEvent.Release -> {
                if (pressed.remove(event.objectId) != null) lastRelease[event.objectId] = event.atMs
            }
            else -> Unit
        }
    }

    /** Visual depression, decaying after release like the piano keys do. */
    fun pressAmounts(nowMs: Long, releaseAnimationMs: Long = 160L): Map<String, Float> =
        objects.keys.associateWith { objectId ->
            if (pressed.containsKey(objectId)) {
                1f
            } else {
                val releasedAt = lastRelease[objectId] ?: return@associateWith 0f
                val age = nowMs - releasedAt
                if (age <= 0L) 1f else (1.0 - age.toDouble() / releaseAnimationMs).coerceIn(0.0, 1.0).toFloat()
            }
        }

    override fun reset() {
        pressed.clear()
        lastRelease.clear()
    }

    companion object {
        fun objectId(command: EnvironmentCommand): String = "panel.${command.name.lowercase()}"

        /** Upright panel facing the camera, to the left of a default keyboard. */
        fun defaultTransform(centre: Vec3 = Vec3(-280.0, 40.0, 560.0)): Transform =
            Transform(position = centre, orientation = Quaternion.fromAxisAngle(Vec3.UNIT_X, PI))
    }
}

private fun buildButtons(): List<ControlButton> {
    val spacingX = 92.0
    val spacingY = 58.0
    return listOf(
        ControlButton(EnvironmentCommand.TOGGLE_LANDMARKS, "Landmarks", Vec3(-spacingX / 2, spacingY / 2, 0.0)),
        ControlButton(EnvironmentCommand.TOGGLE_AXES, "3D axes", Vec3(spacingX / 2, spacingY / 2, 0.0)),
        ControlButton(EnvironmentCommand.TOGGLE_CONFIDENCE, "Confidence", Vec3(-spacingX / 2, -spacingY / 2, 0.0)),
        ControlButton(EnvironmentCommand.RESET_SCENE, "Reset", Vec3(spacingX / 2, -spacingY / 2, 0.0)),
        ControlButton(EnvironmentCommand.CLEAR_SELECTION, "Deselect", Vec3(0.0, -spacingY * 1.5, 0.0)),
    )
}
