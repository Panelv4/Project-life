package dev.handtrace.core.interaction

import dev.handtrace.core.math.Vec3
import dev.handtrace.core.scene.Scene
import dev.handtrace.core.scene.SceneObject
import dev.handtrace.core.scene.SurfaceProbe

/** Interaction state of one fingertip against one object. */
enum class InteractionState {
    /** Fingertip is not near the object. */
    IDLE,

    /** Fingertip is near the object but not touching it. */
    HOVER,

    /** Fingertip is on the surface but has not pressed (yet). */
    CONTACT,

    /** A press is active: the object has received a press event and no release yet. */
    PRESSED,

    /** Transient state after a release; the engine returns to HOVER or IDLE on the next frame. */
    RELEASED,

    /** The fingertip was lost (occlusion, tracking failure) while interacting. */
    LOST_TRACKING,
}

/** Why a press ended. Every audio note and every object animation keys off this. */
enum class ReleaseReason { LIFTED, TRACKING_LOST, OBJECT_REMOVED, CANCELLED }

/**
 * Events produced by the interaction engine. Consumers (instruments, buttons, the environment UI) react
 * to these; they never read the engine's internal state machine directly.
 */
sealed interface InteractionEvent {
    val finger: FingertipId
    val objectId: String
    val atMs: Long
    val position: Vec3

    data class HoverEnter(
        override val finger: FingertipId,
        override val objectId: String,
        override val atMs: Long,
        override val position: Vec3,
        val distanceMm: Double,
    ) : InteractionEvent

    data class HoverExit(
        override val finger: FingertipId,
        override val objectId: String,
        override val atMs: Long,
        override val position: Vec3,
    ) : InteractionEvent

    data class ContactBegin(
        override val finger: FingertipId,
        override val objectId: String,
        override val atMs: Long,
        override val position: Vec3,
        val distanceMm: Double,
    ) : InteractionEvent

    data class ContactEnd(
        override val finger: FingertipId,
        override val objectId: String,
        override val atMs: Long,
        override val position: Vec3,
    ) : InteractionEvent

    data class Press(
        override val finger: FingertipId,
        override val objectId: String,
        override val atMs: Long,
        override val position: Vec3,
        val depthMm: Double,
        val speedMmPerSec: Double,
    ) : InteractionEvent

    data class Release(
        override val finger: FingertipId,
        override val objectId: String,
        override val atMs: Long,
        override val position: Vec3,
        val reason: ReleaseReason,
        val heldMs: Long,
    ) : InteractionEvent
}

/** A snapshot of one fingertip↔object interaction, for rendering and diagnostics. */
data class FingerObjectState(
    val finger: FingertipId,
    val objectId: String,
    val state: InteractionState,
    val distanceMm: Double,
    val depthMm: Double,
    val stateSinceMs: Long,
    val holdMs: Long,
)

/** Result of one engine update. */
data class InteractionFrame(
    val events: List<InteractionEvent>,
    val states: List<FingerObjectState>,
)

/**
 * Thresholds for turning noisy fingertip motion into reliable presses.
 *
 * Every number has a physical meaning in millimetres or milliseconds; none of them is a magic
 * workaround. Hysteresis (enter/exit pairs) and dwell times are what separate an intentional press from
 * tracking jitter, and they are the reason a hovering hand does not machine-gun a piano key.
 */
data class InteractionConfig(
    /** Fingertip closer than this (and over the face) starts hovering. */
    val hoverEnterMm: Double = 40.0,
    /** Fingertip must retreat past this to stop hovering (hysteresis). */
    val hoverExitMm: Double = 55.0,
    /** Fingertip closer than this counts as touching. */
    val contactMm: Double = 14.0,
    /** Fingertip must retreat past this to lose contact. */
    val contactExitMm: Double = 26.0,
    /** Penetration past the surface required for a press to become possible. */
    val pressDepthMm: Double = 6.0,
    /** Penetration must fall back below this to release. */
    val releaseDepthMm: Double = 1.5,
    /** Contact must persist this long before it is reported. */
    val contactDwellMs: Long = 16L,
    /** Depth must persist this long before a press fires. */
    val pressDwellMs: Long = 60L,
    /** Minimum time between two press events on the same fingertip and object. */
    val retriggerMs: Long = 90L,
    /** How long a press may survive total landmark loss before it is force-released. */
    val lostReleaseMs: Long = 200L,
    /** A fingertip moving faster than this cannot start or complete a press (a swipe is not a press). */
    val maxPressSpeedMmPerSec: Double = 1300.0,
    /** How many nearby objects one fingertip is evaluated against per frame. */
    val maxCandidatesPerFinger: Int = 3,
)

/**
 * Fingertip → object interaction state machine.
 *
 * One independent state machine exists per `(fingertip, object)` pair, which is what makes multi-finger
 * operation safe: a release from the index finger physically cannot touch the middle finger's state.
 *
 * Transitions (`IDLE → HOVER → CONTACT → PRESSED → RELEASED → HOVER/IDLE`), with `LOST_TRACKING`
 * reachable from any active state:
 *
 *  * `HOVER` requires the fingertip over the object's face within [InteractionConfig.hoverEnterMm] and
 *    survives until it retreats past [InteractionConfig.hoverExitMm].
 *  * `CONTACT` requires sustained closeness ([InteractionConfig.contactDwellMs]) inside
 *    [InteractionConfig.contactMm]; a single noisy frame is not contact.
 *  * `PRESSED` requires sustained penetration ([InteractionConfig.pressDepthMm] for
 *    [InteractionConfig.pressDwellMs]) and a fingertip slow enough to be intentional.
 *  * `RELEASED` fires once, the moment penetration falls below [InteractionConfig.releaseDepthMm].
 *  * `LOST_TRACKING` force-releases after [InteractionConfig.lostReleaseMs] so no note or press can get
 *    stuck when the hand disappears.
 */
class InteractionEngine(private val config: InteractionConfig = InteractionConfig()) {

    private data class Track(
        val finger: FingertipId,
        val objectId: String,
        var state: InteractionState = InteractionState.IDLE,
        var stateSinceMs: Long = 0L,
        var contactSinceMs: Long = 0L,
        var pressPendingSinceMs: Long = 0L,
        var lastPressMs: Long = Long.MIN_VALUE,
        var lastReleaseMs: Long = Long.MIN_VALUE,
        var lostSinceMs: Long = 0L,
        var pressedAtLoss: Boolean = false,
        var pressStartMs: Long = 0L,
        /** Set after a tracked press is lost in contact: the fingertip must retreat before it can press again. */
        var needsApproach: Boolean = false,
        var distanceMm: Double = Double.NaN,
        var depthMm: Double = Double.NaN,
    )

    private val tracks = LinkedHashMap<Pair<FingertipId, String>, Track>()
    private val fingerObjects = LinkedHashMap<FingertipId, MutableList<Track>>()

    var pressCount: Long = 0L
        private set
    var releaseCount: Long = 0L
        private set
    var lostEventCount: Long = 0L
        private set
    var suppressedPressCount: Long = 0L
        private set

    /**
     * Advances every fingertip↔object state machine by one frame.
     *
     * [samples] must contain the current fingertip samples (visible and not). Objects that are pressable
     * and within reach are considered; objects that were being interacted with are always re-evaluated so
     * a finger that leaves a pad still produces its exit events.
     */
    fun update(samples: List<FingertipSample>, scene: Scene, nowMs: Long): InteractionFrame {
        val events = ArrayList<InteractionEvent>()
        val seenFingers = HashSet<FingertipId>()

        for (sample in samples) {
            seenFingers.add(sample.id)
            if (!sample.visible) {
                handleFingerLost(sample, nowMs, events)
                continue
            }
            evaluateFinger(sample, scene, nowMs, events)
        }

        // Fingers that stopped being reported at all are treated exactly like a lost landmark.
        for ((finger, list) in fingerObjects) {
            if (seenFingers.contains(finger)) continue
            for (track in list) {
                if (track.state != InteractionState.LOST_TRACKING && track.state != InteractionState.IDLE) {
                    enterLostTracking(track, nowMs, events)
                } else if (track.state == InteractionState.LOST_TRACKING) {
                    maybeForceRelease(track, nowMs, events)
                }
            }
        }

        // A finger that has recovered returns to IDLE/HOVER on the next evaluation; drop stale tracks.
        pruneStale(nowMs)

        return InteractionFrame(events, snapshot(nowMs))
    }

    /** Current state of one fingertip against one object (IDLE when never seen). */
    fun stateOf(finger: FingertipId, objectId: String): InteractionState =
        tracks[finger to objectId]?.state ?: InteractionState.IDLE

    /** Every non-idle interaction, for the renderer and the UI. */
    fun snapshot(nowMs: Long = 0L): List<FingerObjectState> = tracks.values
        .filter { it.state != InteractionState.IDLE }
        .map { track ->
            FingerObjectState(
                finger = track.finger,
                objectId = track.objectId,
                state = track.state,
                distanceMm = track.distanceMm,
                depthMm = track.depthMm,
                stateSinceMs = track.stateSinceMs,
                holdMs = if (track.state == InteractionState.PRESSED && track.pressStartMs > 0L) {
                    (nowMs - track.pressStartMs).coerceAtLeast(0L)
                } else {
                    0L
                },
            )
        }

    fun reset() {
        tracks.clear()
        fingerObjects.clear()
        pressCount = 0
        releaseCount = 0
        lostEventCount = 0
        suppressedPressCount = 0
    }

    // ------------------------------------------------------------------ internals

    private fun evaluateFinger(sample: FingertipSample, scene: Scene, nowMs: Long, events: MutableList<InteractionEvent>) {
        val candidates = LinkedHashMap<String, SurfaceProbe>()
        val existing = fingerObjects[sample.id].orEmpty().toList()

        // Existing interactions are always re-evaluated, even if the object left the "near" set: the
        // finger has to be able to leave a surface and produce its exit/release events.
        for (track in existing) {
            val obj = scene.get(track.objectId)
            if (obj == null) {
                if (track.state == InteractionState.PRESSED) {
                    events.add(
                        InteractionEvent.Release(sample.id, track.objectId, nowMs, sample.position, ReleaseReason.OBJECT_REMOVED, nowMs - track.pressStartMs),
                    )
                    releaseCount++
                }
                removeTrack(track)
                continue
            }
            candidates[obj.id] = obj.probe(sample.position)
        }

        // Only objects whose *face* is under the fingertip are candidates. A flat pad reports a distance
        // along its normal regardless of where the finger is across it, so without this check a fingertip
        // beside a key would be "20 mm from" every key in the row and the nearest-by-distance rule would
        // pick the wrong one.
        val nearby = scene.near(
            point = sample.position,
            maxDistanceMm = config.hoverExitMm,
            predicate = { it.isPressable && !it.locked },
        ).filter { it.second.insideFootprint }
            .take(config.maxCandidatesPerFinger)
        for ((obj, probe) in nearby) {
            candidates.putIfAbsent(obj.id, probe)
        }

        // One fingertip interacts with at most one object at a time. That is physically what a finger
        // does, and it is what stops a black piano key from also triggering the white key behind it.
        val pressed = existing.firstOrNull { it.state == InteractionState.PRESSED && candidates.containsKey(it.objectId) }
        val chosenId = pressed?.objectId ?: candidates.entries
            .sortedWith(compareBy({ if (it.value.insideFootprint) 0 else 1 }, { it.value.signedDistanceMm }))
            .firstOrNull()?.key

        for ((objectId, probe) in candidates) {
            val track = trackFor(sample.id, objectId)
            if (objectId != chosenId) {
                retire(track, sample, nowMs, events)
                continue
            }
            advance(track, probe, sample, nowMs, events)
        }
    }

    /** Ends an interaction that lost to a nearer object (or to the pressed object) without a press. */
    private fun retire(track: Track, sample: FingertipSample, nowMs: Long, events: MutableList<InteractionEvent>) {
        when (track.state) {
            InteractionState.IDLE, InteractionState.LOST_TRACKING, InteractionState.RELEASED -> {
                if (track.state == InteractionState.RELEASED) transition(track, InteractionState.IDLE, nowMs)
            }
            InteractionState.HOVER -> {
                events.add(InteractionEvent.HoverExit(track.finger, track.objectId, nowMs, sample.position))
                transition(track, InteractionState.IDLE, nowMs)
            }
            InteractionState.CONTACT -> {
                events.add(InteractionEvent.ContactEnd(track.finger, track.objectId, nowMs, sample.position))
                events.add(InteractionEvent.HoverExit(track.finger, track.objectId, nowMs, sample.position))
                transition(track, InteractionState.IDLE, nowMs)
            }
            InteractionState.PRESSED -> {
                // A finger that is already pressing something else keeps pressing it: never steal.
                if (track.finger == sample.id) emitRelease(track, sample, nowMs, ReleaseReason.CANCELLED, events)
            }
        }
    }

    private fun advance(
        track: Track,
        probe: SurfaceProbe,
        sample: FingertipSample,
        nowMs: Long,
        events: MutableList<InteractionEvent>,
    ) {
        track.distanceMm = probe.signedDistanceMm
        track.depthMm = probe.depthMm
        val d = probe.signedDistanceMm
        val depth = probe.depthMm
        val overFace = probe.insideFootprint
        val slowEnough = sample.velocityMmPerSec <= config.maxPressSpeedMmPerSec
        // Re-arm a fingertip that lost tracking while it was on the surface: it has to lift off first.
        if (d > config.contactExitMm) track.needsApproach = false

        when (track.state) {
            InteractionState.IDLE -> {
                if (overFace && d <= config.hoverEnterMm) {
                    transition(track, InteractionState.HOVER, nowMs)
                    events.add(InteractionEvent.HoverEnter(track.finger, track.objectId, nowMs, sample.position, d.coerceAtLeast(0.0)))
                }
            }

            InteractionState.HOVER -> {
                if (!overFace || d > config.hoverExitMm) {
                    leaveHover(track, sample, nowMs, events)
                } else if (d <= config.contactMm && !track.needsApproach) {
                    if (track.contactSinceMs == 0L) track.contactSinceMs = nowMs
                    if (nowMs - track.contactSinceMs >= config.contactDwellMs) {
                        transition(track, InteractionState.CONTACT, nowMs)
                        events.add(InteractionEvent.ContactBegin(track.finger, track.objectId, nowMs, sample.position, d.coerceAtLeast(0.0)))
                    }
                } else {
                    track.contactSinceMs = 0L
                }
            }

            InteractionState.CONTACT -> {
                if (!overFace || d > config.contactExitMm) {
                    events.add(InteractionEvent.ContactEnd(track.finger, track.objectId, nowMs, sample.position))
                    track.contactSinceMs = 0L
                    track.pressPendingSinceMs = 0L
                    if (overFace && d <= config.hoverExitMm) {
                        transition(track, InteractionState.HOVER, nowMs)
                    } else {
                        transition(track, InteractionState.IDLE, nowMs)
                        events.add(InteractionEvent.HoverExit(track.finger, track.objectId, nowMs, sample.position))
                    }
                } else if (depth >= config.pressDepthMm) {
                    if (!slowEnough) {
                        // Moving too fast to be an intentional press: do not arm the press.
                        suppressedPressCount++
                        track.pressPendingSinceMs = 0L
                    } else {
                        if (track.pressPendingSinceMs == 0L) track.pressPendingSinceMs = nowMs
                        val dwellSatisfied = nowMs - track.pressPendingSinceMs >= config.pressDwellMs
                        val retriggerClear = track.lastPressMs == Long.MIN_VALUE || nowMs - track.lastPressMs >= config.retriggerMs
                        if (dwellSatisfied && retriggerClear) {
                            transition(track, InteractionState.PRESSED, nowMs)
                            track.pressStartMs = nowMs
                            track.lastPressMs = nowMs
                            pressCount++
                            events.add(
                                InteractionEvent.Press(track.finger, track.objectId, nowMs, sample.position, depth, sample.velocityMmPerSec),
                            )
                        }
                    }
                } else {
                    track.pressPendingSinceMs = 0L
                }
            }

            InteractionState.PRESSED -> {
                val lifted = depth <= config.releaseDepthMm || !overFace || d > config.contactExitMm
                if (lifted) {
                    emitRelease(track, sample, nowMs, ReleaseReason.LIFTED, events)
                }
            }

            InteractionState.RELEASED -> {
                // Purely transient; decide where the finger belongs now.
                if (overFace && d <= config.hoverEnterMm) {
                    transition(track, InteractionState.HOVER, nowMs)
                } else {
                    transition(track, InteractionState.IDLE, nowMs)
                }
            }

            InteractionState.LOST_TRACKING -> {
                // The fingertip is visible again: resume at HOVER/IDLE, never straight into a press.
                track.pressedAtLoss = false
                if (overFace && d <= config.hoverEnterMm) {
                    transition(track, InteractionState.HOVER, nowMs)
                } else {
                    transition(track, InteractionState.IDLE, nowMs)
                }
            }
        }
    }

    private fun leaveHover(track: Track, sample: FingertipSample, nowMs: Long, events: MutableList<InteractionEvent>) {
        if (track.state == InteractionState.CONTACT || track.state == InteractionState.PRESSED) {
            emitRelease(track, sample, nowMs, ReleaseReason.LIFTED, events)
        }
        events.add(InteractionEvent.HoverExit(track.finger, track.objectId, nowMs, sample.position))
        track.contactSinceMs = 0L
        track.pressPendingSinceMs = 0L
        transition(track, InteractionState.IDLE, nowMs)
    }

    private fun emitRelease(
        track: Track,
        sample: FingertipSample,
        nowMs: Long,
        reason: ReleaseReason,
        events: MutableList<InteractionEvent>,
    ) {
        val held = if (track.pressStartMs > 0L) nowMs - track.pressStartMs else 0L
        events.add(InteractionEvent.Release(track.finger, track.objectId, nowMs, sample.position, reason, held.coerceAtLeast(0L)))
        releaseCount++
        track.lastReleaseMs = nowMs
        track.pressPendingSinceMs = 0L
        transition(track, InteractionState.RELEASED, nowMs)
    }

    private fun handleFingerLost(sample: FingertipSample, nowMs: Long, events: MutableList<InteractionEvent>) {
        for (track in fingerObjects[sample.id].orEmpty()) {
            if (track.state == InteractionState.IDLE || track.state == InteractionState.LOST_TRACKING) {
                maybeForceRelease(track, nowMs, events)
                continue
            }
            enterLostTracking(track, nowMs, events)
        }
    }

    private fun enterLostTracking(track: Track, nowMs: Long, events: MutableList<InteractionEvent>) {
        if (track.state == InteractionState.LOST_TRACKING) return
        track.pressedAtLoss = track.state == InteractionState.PRESSED
        track.needsApproach = track.state == InteractionState.PRESSED || track.state == InteractionState.CONTACT
        track.lostSinceMs = nowMs
        lostEventCount++
        if (track.state == InteractionState.CONTACT) {
            events.add(InteractionEvent.ContactEnd(track.finger, track.objectId, nowMs, Vec3.ZERO))
        }
        transition(track, InteractionState.LOST_TRACKING, nowMs)
    }

    private fun maybeForceRelease(track: Track, nowMs: Long, events: MutableList<InteractionEvent>) {
        if (track.state != InteractionState.LOST_TRACKING) return
        if (nowMs - track.lostSinceMs < config.lostReleaseMs) return
        if (track.pressedAtLoss) {
            val held = if (track.pressStartMs > 0L) track.lostSinceMs - track.pressStartMs else 0L
            events.add(
                InteractionEvent.Release(track.finger, track.objectId, nowMs, Vec3.ZERO, ReleaseReason.TRACKING_LOST, held.coerceAtLeast(0L)),
            )
            releaseCount++
        }
        track.pressedAtLoss = false
        transition(track, InteractionState.IDLE, nowMs)
        events.add(InteractionEvent.HoverExit(track.finger, track.objectId, nowMs, Vec3.ZERO))
    }

    private fun pruneStale(nowMs: Long) {
        val drop = tracks.values.filter {
            it.state == InteractionState.IDLE && nowMs - it.stateSinceMs > STALE_TRACK_MS
        }
        drop.forEach { removeTrack(it) }
    }

    private fun removeTrack(track: Track) {
        tracks.remove(track.finger to track.objectId)
        fingerObjects[track.finger]?.remove(track)
        if (fingerObjects[track.finger]?.isEmpty() == true) fingerObjects.remove(track.finger)
    }

    private fun trackFor(finger: FingertipId, objectId: String): Track {
        val key = finger to objectId
        val existing = tracks[key]
        if (existing != null) return existing
        val created = Track(finger, objectId, state = InteractionState.IDLE)
        tracks[key] = created
        fingerObjects.getOrPut(finger) { ArrayList() }.add(created)
        return created
    }

    private fun transition(track: Track, next: InteractionState, nowMs: Long) {
        if (track.state == next) return
        // Any interaction that ends must also clear the pending flags, otherwise a stale timestamp can
        // make the next contact look "already dwelled".
        if (next != InteractionState.CONTACT) track.contactSinceMs = 0L
        if (next != InteractionState.PRESSED) track.pressPendingSinceMs = 0L
        track.state = next
        track.stateSinceMs = nowMs
    }

    companion object {
        /** Idle tracks are kept this long so re-hovering keeps its history (and debounce timing). */
        private const val STALE_TRACK_MS = 1500L
    }
}
