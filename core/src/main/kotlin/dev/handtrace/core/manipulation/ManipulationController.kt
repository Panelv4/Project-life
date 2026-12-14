package dev.handtrace.core.manipulation

import dev.handtrace.core.interaction.HandPose
import dev.handtrace.core.math.Quaternion
import dev.handtrace.core.math.Transform
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.scene.Scene
import dev.handtrace.core.scene.SceneObject
import kotlin.math.abs

/** Which manipulation gesture is active. */
enum class ManipulationMode { NONE, MOVE, ROTATE, RESIZE }

/** Result of one manipulation update. */
data class ManipulationFrame(
    val mode: ManipulationMode,
    val objectId: String?,
    val selectedObjectId: String?,
    /** Objects whose transform changed this frame. */
    val changed: List<String>,
    val grabbedThisFrame: Boolean,
    val releasedThisFrame: Boolean,
)

/**
 * Tuning of the grab/move/rotate/resize behaviour. Distances in mm, angles in degrees.
 *
 * Every threshold is separate for entering and leaving the gesture, which is what keeps an object from
 * being dropped by a millimetre of pinch jitter.
 */
data class ManipulationConfig(
    /** Pinch point must be this close to a grabbable object's surface to grab it. */
    val grabDistanceMm: Double = 22.0,
    /** A pinch that jumps further than this in one frame is a tracking glitch: the object is dropped. */
    val releaseJumpMm: Double = 70.0,
    /** Opening the pinch past this distance releases the object. */
    val releasePinchMm: Double = 72.0,
    /** A hand moving faster than this cannot start a grab (avoids catching objects mid-swipe). */
    val maxGrabSpeedMmPerSec: Double = 1200.0,
    /** Rotation smaller than this is ignored (tremor). */
    val rotationDeadzoneDeg: Double = 2.5,
    /** Rotation applied per frame is clamped to this, so one bad frame cannot spin the object. */
    val maxRotationPerFrameDeg: Double = 12.0,
    /** Pinch-opening ratio deadzone for resize. */
    val resizeDeadzoneRatio: Double = 0.06,
    /** Per-frame clamp on the resize ratio. */
    val maxResizeRatioPerFrame: Double = 0.18,
    val minScaleFactor: Double = 0.35,
    val maxScaleFactor: Double = 4.0,
    /** Minimum centre-to-centre distance to other grabbable objects after a move. */
    val minSpacingMm: Double = 70.0,
    /** Optional world-space bounds the object's centre is clamped into. */
    val bounds: Bounds? = null,
    /** Fraction of the computed translation applied per frame (1 = exact following, lower = smoother). */
    val followGain: Double = 0.65,
) {
    data class Bounds(val min: Vec3, val max: Vec3) {
        fun clamp(point: Vec3): Vec3 = Vec3(
            point.x.coerceIn(min.x, max.x),
            point.y.coerceIn(min.y, max.y),
            point.z.coerceIn(min.z, max.z),
        )
    }
}

/** The object currently being manipulated. */
data class GrabState(
    val objectId: String,
    val mode: ManipulationMode,
    val startedAtMs: Long,
    /** World point that was grabbed; it is the pivot for rotation and scaling. */
    val grabPointWorld: Vec3,
    /** The same point in the object's own frame; it must stay under the hand for the whole grab. */
    val grabLocalOffset: Vec3,
    val startTransform: Transform,
    /** Hand orientation at the previous frame; rotation is applied as an incremental delta. */
    var lastHandOrientation: Quaternion,
    /** Pinch opening at the previous frame; resize is applied as an incremental ratio. */
    var lastPinchMm: Double,
    /** Pinch position at the previous frame, used to detect a tracking jump (shake-off). */
    var lastPinchWorld: Vec3,
)

/**
 * Grab / release / move / rotate / resize for grabbable scene objects, driven by the hand pose.
 *
 * The single rule that makes it feel right: **the point of the object that was grabbed stays under the
 * hand**. At grab time the controller stores that point in the object's own frame; every later frame it
 * re-solves the transform so the point is under the current pinch midpoint, rotating and scaling about that
 * same point. Nothing is derived from a stored hand offset in world space, so the first frame of a grab
 * cannot jump and releasing cannot snap the object back.
 *
 * Rotation comes from the incremental hand orientation delta, resize from the incremental pinch-opening
 * ratio; both are deadzoned and rate-limited so tracking noise cannot shake an object apart, and both only
 * advance their reference when a change was actually applied, so sub-deadzone motion cannot accumulate.
 * Translation is smoothed with [ManipulationConfig.followGain] because a pinch point is noisier than a
 * fingertip.
 */
class ManipulationController(private val config: ManipulationConfig = ManipulationConfig()) {

    var grab: GrabState? = null
        private set

    var selectedObjectId: String? = null
        private set

    var grabCount: Long = 0L
        private set
    var releaseCount: Long = 0L
        private set
    var rejectedGrabCount: Long = 0L
        private set

    /** Selects an object without grabbing it (UI selection / touch selection). */
    fun select(objectId: String?) {
        selectedObjectId = objectId
    }

    val mode: ManipulationMode get() = grab?.mode ?: ManipulationMode.NONE

    /** True while an object is held. */
    val isHolding: Boolean get() = grab != null

    /**
     * Advances manipulation by one frame for the given hand poses (environment-space, slot 0 = primary
     * hand). Only the primary hand manipulates: that is a documented limitation, because a second,
     * independent grab state would be needed for two-handed manipulation.
     */
    fun update(poses: List<HandPose>, scene: Scene, nowMs: Long): ManipulationFrame {
        val pose = poses.firstOrNull() ?: return releaseHolding()
        val pinch = pose.pinchMidpoint ?: return releaseHolding()

        val current = grab
        if (current == null) return tryGrab(pose, pinch, scene, nowMs)

        val obj = scene.get(current.objectId)
        if (obj == null) {
            grab = null
            releaseCount++
            return ManipulationFrame(ManipulationMode.NONE, current.objectId, selectedObjectId, emptyList(), false, true)
        }

        val pinchNow = pose.pinchDistanceMm ?: Double.MAX_VALUE
        val pinchOpen = pinchNow > config.releasePinchMm
        // A jump this large in a single frame cannot be a hand movement: it is a tracking discontinuity.
        val jumped = pinch.distanceTo(current.lastPinchWorld) > config.releaseJumpMm
        if (pinchOpen || jumped) {
            grab = null
            releaseCount++
            return ManipulationFrame(ManipulationMode.NONE, obj.id, selectedObjectId, emptyList(), false, true)
        }

        return applyGesture(obj, current, pose, pinch, scene)
    }

    private fun tryGrab(pose: HandPose, pinch: Vec3, scene: Scene, nowMs: Long): ManipulationFrame {
        if (!pose.pinchClosed) return idle()
        if (pose.velocityMmPerSec > config.maxGrabSpeedMmPerSec) {
            rejectedGrabCount++
            return idle()
        }
        val candidate = scene.grabbable()
            .map { it to it.distanceTo(pinch) }
            .filter { it.second <= config.grabDistanceMm }
            .minByOrNull { it.second }
            ?: return idle()

        val grabbed = candidate.first
        grab = GrabState(
            objectId = grabbed.id,
            mode = ManipulationMode.MOVE,
            startedAtMs = nowMs,
            grabPointWorld = pinch,
            grabLocalOffset = grabbed.transform.toLocal(pinch),
            startTransform = grabbed.transform,
            lastHandOrientation = pose.orientation,
            lastPinchMm = (pose.pinchDistanceMm ?: 1.0).coerceAtLeast(1.0),
            lastPinchWorld = pinch,
        )
        selectedObjectId = grabbed.id
        grabCount++
        return ManipulationFrame(ManipulationMode.MOVE, grabbed.id, selectedObjectId, listOf(grabbed.id), true, false)
    }

    private fun applyGesture(
        obj: SceneObject,
        state: GrabState,
        pose: HandPose,
        pinch: Vec3,
        scene: Scene,
    ): ManipulationFrame {
        val pivot = obj.transform.toWorld(state.grabLocalOffset)

        // --- rotation: incremental hand orientation delta, deadzoned and clamped per frame
        val delta = (pose.orientation * state.lastHandOrientation.conjugate()).normalized()
        val (axis, angle) = delta.toAxisAngle()
        var rotation = Quaternion.IDENTITY
        if (angle.isFinite()) {
            val degrees = Math.toDegrees(angle)
            if (abs(degrees) > config.rotationDeadzoneDeg) {
                val clamped = degrees.coerceIn(-config.maxRotationPerFrameDeg, config.maxRotationPerFrameDeg)
                rotation = Quaternion.fromAxisAngle(axis, Math.toRadians(clamped))
            }
        }

        // --- resize: incremental pinch-opening ratio, deadzoned and clamped per frame
        var scaleFactor = 1.0
        val pinchNow = pose.pinchDistanceMm
        if (pinchNow != null && state.lastPinchMm > 5.0) {
            val ratio = pinchNow / state.lastPinchMm
            if (abs(ratio - 1.0) > config.resizeDeadzoneRatio) {
                scaleFactor = ratio.coerceIn(1.0 - config.maxResizeRatioPerFrame, 1.0 + config.maxResizeRatioPerFrame)
            }
        }

        var next = obj.transform
        if (rotation != Quaternion.IDENTITY) next = next.rotateBy(rotation, pivot = pivot)
        if (scaleFactor != 1.0) {
            val targetScale = (next.scale.x * scaleFactor).coerceIn(config.minScaleFactor, config.maxScaleFactor)
            val applied = if (next.scale.x > 1e-9) targetScale / next.scale.x else 1.0
            next = next.scaleBy(Vec3(applied, applied, applied), pivot = pivot)
        }

        // Put the held point back under the hand: no drift, no jump, regardless of what rotated or resized.
        val heldOffset = next.directionToWorld(state.grabLocalOffset)
        val targetPosition = pinch - heldOffset
        val smoothedPosition = if (config.followGain >= 1.0) targetPosition else next.position + (targetPosition - next.position) * config.followGain
        next = next.copy(position = smoothedPosition)

        // Record what was actually consumed, so a held pose stops driving the object instead of
        // rotating/scaling it once per frame forever.
        // Only advance the reference when a change was actually applied; otherwise small sub-deadzone
        // movements would accumulate silently (a 5%-per-frame drift would double the object in 15 frames).
        if (rotation != Quaternion.IDENTITY) state.lastHandOrientation = pose.orientation
        if (scaleFactor != 1.0 && pinchNow != null) state.lastPinchMm = pinchNow.coerceAtLeast(1.0)
        state.lastPinchWorld = pinch

        val constrained = constrain(next, obj, scene)
        val updated = obj.withTransform(constrained)
        val moved = updated.transform.position.distanceTo(obj.transform.position) > 1e-6
        val turned = updated.transform.orientation.angleTo(obj.transform.orientation) > 1e-6
        val resized = abs(updated.transform.scale.x - obj.transform.scale.x) > 1e-6
        if (moved || turned || resized) {
            scene.register(updated)
            val mode = when {
                resized -> ManipulationMode.RESIZE
                turned -> ManipulationMode.ROTATE
                else -> ManipulationMode.MOVE
            }
            return ManipulationFrame(mode, obj.id, selectedObjectId, listOf(obj.id), false, false)
        }
        return ManipulationFrame(ManipulationMode.MOVE, obj.id, selectedObjectId, emptyList(), false, false)
    }

    /** Applies bounds, scale limits and minimum spacing so objects cannot be dragged into each other. */
    private fun constrain(transform: Transform, obj: SceneObject, scene: Scene): Transform {
        var position = transform.position
        val scale = transform.scale.x.coerceIn(config.minScaleFactor, config.maxScaleFactor)
        val bounds = config.bounds
        if (bounds != null) position = bounds.clamp(position)

        repeat(2) {
            for (other in scene.grabbable()) {
                if (other.id == obj.id) continue
                val delta = position - other.transform.position
                val distance = delta.norm()
                if (distance >= config.minSpacingMm) continue
                val push = if (distance < 1e-6) Vec3(0.0, 0.0, 1.0) else delta / distance
                position = other.transform.position + push * config.minSpacingMm
            }
            if (bounds != null) position = bounds.clamp(position)
        }
        return transform.copy(position = position, scale = Vec3(scale, scale, scale))
    }

    private fun idle() = ManipulationFrame(ManipulationMode.NONE, null, selectedObjectId, emptyList(), false, false)

    private fun releaseHolding(): ManipulationFrame {
        val current = grab ?: return idle()
        grab = null
        releaseCount++
        return ManipulationFrame(ManipulationMode.NONE, current.objectId, selectedObjectId, emptyList(), false, true)
    }

    /** Drops the current grab without touching the scene (used when tracking is lost). */
    fun cancel() {
        if (grab != null) {
            grab = null
            releaseCount++
        }
    }

    fun reset() {
        grab = null
        selectedObjectId = null
        grabCount = 0
        releaseCount = 0
        rejectedGrabCount = 0
    }

    /** Exposed so the UI can show the active constraints. */
    val constraints: ManipulationConfig get() = config
}
