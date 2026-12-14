package dev.handtrace.core.lifecycle

import kotlin.jvm.Synchronized

/**
 * Explicit lifecycle for the camera → detector → UI pipeline of a HandTrace device.
 *
 * The controller used to switch between "tracking" and "calibration" with a single `mode` field,
 * which meant that camera bindings, the MediaPipe landmarker, the checkerboard detector and the
 * observation stream were all mutated ad hoc by both modes, and nothing detected a pipeline that had
 * silently stopped producing frames. This class replaces that with:
 *
 *  * one state per real activity, with a declared transition table,
 *  * a single *frame consumer* ([FrameSink]) at any moment — a frame is fed either to the hand
 *    tracker or to the checkerboard detector, never both, never neither by accident,
 *  * ownership of the expensive resources (camera binding, landmarker) expressed as
 *    [LifecycleCommand]s, so the owner of those resources is exactly one class and duplicate
 *    binds/starts are refused instead of being re-run,
 *  * a watchdog ([tick]) that notices "camera frames stopped", "frames arrive but the detector
 *    produces nothing" and "observations arrive but the UI is not updated", and drives a bounded
 *    recovery, and
 *  * an explicit [RecoveryStage] naming *which* stage failed, so a frozen hand can never be
 *    displayed without an explanation.
 *
 * The class is deliberately pure Kotlin (no Android types, no threads of its own): every method takes
 * the current monotonic time, and the Android controllers execute the commands. That makes the whole
 * state machine — including 100+ transition sequences — testable on the JVM.
 *
 * Transitions that are not valid in the current state are ignored and counted in
 * [ignoredEventCount] rather than throwing: a lifecycle bug must degrade into a logged no-op, never
 * into a crash in the middle of a capture session.
 */
class TrackingLifecycle(private val config: Config = Config()) {

    data class Config(
        /** No analysis frame for this long means the camera pipeline is dead. */
        val frameStaleMs: Long = 500,
        /** Frames arrive but the detector produced nothing for this long. */
        val observationStaleMs: Long = 900,
        /** Observations arrive but the UI was not updated for this long. */
        val uiDispatchStaleMs: Long = 1500,
        /** A recovery attempt that has not produced a healthy pipeline within this window fails. */
        val recoveryTimeoutMs: Long = 2500,
        /** How many recovery attempts are made before settling in [TrackingState.ERROR]. */
        val maxRecoveryAttempts: Int = 2,
        /** If the phone does not acknowledge calibration mode, capture locally after this delay. */
        val calibrationPrepareTimeoutMs: Long = 1500,
        /** Calibration solving runs on a worker thread; give up (and report) after this long. */
        val calibrationProcessingTimeoutMs: Long = 25_000,
        /** Automatic retry delay while in [TrackingState.ERROR]. */
        val errorRetryDelayMs: Long = 2000,
        val historyLimit: Int = 256,
    )

    /** Every state the device pipeline can be in; there is no other mode flag in the app. */
    enum class TrackingState {
        /** Not started, or fully stopped: every resource is released. */
        INITIALIZING,
        /** Camera bound, tracker fed, pipeline verified producing observations. */
        LIVE_TRACKING,
        /** Calibration requested: the frame consumer is being handed from tracker to detector. */
        CALIBRATION_PREPARATION,
        /** Board views are being captured by the checkerboard detector. */
        CALIBRATION_CAPTURE,
        /** Calibration is being solved; no frames are analysed. */
        CALIBRATION_PROCESSING,
        /** Calibration finished (successfully or not); the rig is about to resume tracking. */
        CALIBRATION_COMPLETE,
        /** The live pipeline is re-armed and being verified stage by stage. */
        TRACKING_RECOVERY,
        /** Recovery is exhausted: [TrackingLifecycle.stage] names exactly what failed. */
        ERROR,
    }

    /** Resource operations the owning controller must perform, in order, exactly once. */
    enum class LifecycleCommand {
        BIND_CAMERA,
        UNBIND_CAMERA,
        START_TRACKER,
        RESTART_TRACKER,
        STOP_TRACKER,
        START_CALIBRATION_COLLECTION,
        STOP_CALIBRATION_COLLECTION,
        NOTIFY_PEER_CAPTURE,
        NOTIFY_PEER_IDLE,
        /** Clears the reconstruction pipeline (pairing state, filters, mirror buffers). */
        RESET_PIPELINE,
    }

    /** One recorded transition, for diagnostics and for the UI. */
    data class Transition(val atMs: Long, val from: TrackingState, val to: TrackingState, val reason: String)

    /** Which consumer currently owns incoming analysis frames. */
    enum class FrameSink { NONE, TRACKER, CHECKERBOARD }

    /** The stage that stopped working; [NONE] means "everything verified". */
    enum class RecoveryStage { NONE, CAMERA_FRAMES, DETECTOR_OBSERVATIONS, UI_DISPATCH, CALIBRATION_PROCESSING }

    /** Resources whose creation/destruction is owned by this state machine. */
    data class ResourceState(
        val cameraBound: Boolean = false,
        val trackerRunning: Boolean = false,
        val collectingBoardViews: Boolean = false,
        val peerNotifiedCapture: Boolean = false,
    )

    /** Staged proof that the live tracking pipeline is healthy again. */
    data class RecoveryVerification(
        val cameraFrames: Boolean = false,
        val observations: Boolean = false,
        val uiDispatched: Boolean = false,
    ) {
        val complete: Boolean get() = cameraFrames && observations && uiDispatched

        /** The first stage that is still missing — this is what the UI reports. */
        fun failingStage(): RecoveryStage = when {
            !cameraFrames -> RecoveryStage.CAMERA_FRAMES
            !observations -> RecoveryStage.DETECTOR_OBSERVATIONS
            !uiDispatched -> RecoveryStage.UI_DISPATCH
            else -> RecoveryStage.NONE
        }
    }

    /** Immutable view of the lifecycle for the UI. */
    data class Snapshot(
        val state: TrackingState,
        val frameSink: FrameSink,
        val running: Boolean,
        val suspended: Boolean,
        val resources: ResourceState,
        val verification: RecoveryVerification,
        val stage: RecoveryStage,
        val recoveryAttempts: Int,
        val lastFrameAgeMs: Long,
        val lastObservationAgeMs: Long,
        val lastUiDispatchAgeMs: Long,
        val peerLinked: Boolean,
        val message: String,
        val lastOutcome: String,
    )

    var state: TrackingState = TrackingState.INITIALIZING
        private set

    var resources: ResourceState = ResourceState()
        private set

    var verification: RecoveryVerification = RecoveryVerification()
        private set

    var stage: RecoveryStage = RecoveryStage.NONE
        private set

    var recoveryAttempts: Int = 0
        private set

    var running: Boolean = false
        private set

    var suspended: Boolean = false
        private set

    var peerLinked: Boolean = false
        private set

    var message: String = ""
        private set

    /**
     * Durable, user-facing outcome of the last deliberate operation (calibration result, failure
     * reason). Unlike [message] it is never cleared by a recovery, so "the solve failed because …"
     * cannot vanish the moment the pipeline comes back.
     */
    var lastOutcome: String = ""
        private set

    var duplicateStarts: Int = 0
        private set

    var ignoredEventCount: Int = 0
        private set

    var recoveryCount: Int = 0
        private set

    private val pending = ArrayDeque<LifecycleCommand>()
    private val transitionLog = ArrayDeque<Transition>()

    @get:Synchronized
    val history: List<Transition> get() = transitionLog.toList()

    private var lastFrameAtMs: Long = 0L
    private var lastObservationAtMs: Long = 0L
    private var lastUiDispatchAtMs: Long = 0L
    private var stateSinceMs: Long = 0L
    private var deadlineMs: Long = 0L
    private var lastNowMs: Long = 0L

    /** Frames may be fed to the hand tracker only while this is true. */
    @get:Synchronized
    val mayFeedTracker: Boolean get() = frameSink == FrameSink.TRACKER

    /** Frames may be fed to the checkerboard detector only while this is true. */
    @get:Synchronized
    val mayFeedCheckerboard: Boolean get() = frameSink == FrameSink.CHECKERBOARD

    @get:Synchronized
    val frameSink: FrameSink
        get() = when (state) {
            TrackingState.LIVE_TRACKING, TrackingState.TRACKING_RECOVERY -> FrameSink.TRACKER
            TrackingState.CALIBRATION_CAPTURE -> FrameSink.CHECKERBOARD
            // During preparation the consumer is deliberately nobody: the switch between tracker and
            // detector must never be observable as "both consumed this frame".
            TrackingState.INITIALIZING,
            TrackingState.CALIBRATION_PREPARATION,
            TrackingState.CALIBRATION_PROCESSING,
            TrackingState.CALIBRATION_COMPLETE,
            TrackingState.ERROR,
            -> FrameSink.NONE
        }

    @get:Synchronized
    val isCalibrating: Boolean
        get() = state == TrackingState.CALIBRATION_PREPARATION ||
            state == TrackingState.CALIBRATION_CAPTURE ||
            state == TrackingState.CALIBRATION_PROCESSING ||
            state == TrackingState.CALIBRATION_COMPLETE

    @get:Synchronized
    val isHealthy: Boolean
        get() = state == TrackingState.LIVE_TRACKING || state == TrackingState.CALIBRATION_CAPTURE

    // ------------------------------------------------------------------ commands

    @Synchronized
    fun takeCommands(): List<LifecycleCommand> {
        if (pending.isEmpty()) return emptyList()
        val copy = pending.toList()
        pending.clear()
        return copy
    }

    @Synchronized
    fun peekCommands(): List<LifecycleCommand> = pending.toList()

    /**
     * The controller reports whether a command actually succeeded. Failing to bind the camera is a
     * lifecycle event, not a silent log line.
     */
    @Synchronized
    fun onCommandResult(command: LifecycleCommand, succeeded: Boolean, nowMs: Long, detail: String = "") {
        when (command) {
            LifecycleCommand.BIND_CAMERA -> if (!succeeded) {
                onCameraFailure(nowMs, detail.ifBlank { "camera binding failed" })
            }
            LifecycleCommand.START_TRACKER -> if (!succeeded) {
                onTrackerFailure(nowMs, detail.ifBlank { "hand tracker failed to start" })
            }
            else -> Unit
        }
    }

    // ------------------------------------------------------------------ lifecycle entry points

    /** Starts tracking. Duplicate calls are refused (and counted) instead of re-binding anything. */
    @Synchronized
    fun start(nowMs: Long): Boolean {
        if (running) {
            duplicateStarts++
            note(nowMs, "start() ignored: lifecycle already running in $state")
            return false
        }
        running = true
        suspended = false
        lastNowMs = nowMs
        recoveryAttempts = 0
        stage = RecoveryStage.NONE
        markActivity(nowMs, frames = false, observations = false, ui = false)
        request(LifecycleCommand.RESET_PIPELINE)
        request(LifecycleCommand.START_TRACKER)
        request(LifecycleCommand.BIND_CAMERA)
        transition(nowMs, TrackingState.INITIALIZING, TrackingState.LIVE_TRACKING, "start")
        verification = RecoveryVerification()
        message = ""
        lastOutcome = ""
        return true
    }

    /** Releases every resource. Idempotent. */
    @Synchronized
    fun shutdown(nowMs: Long) {
        if (!running) {
            resources = ResourceState()
            return
        }
        lastNowMs = nowMs
        pending.clear()
        if (resources.collectingBoardViews) request(LifecycleCommand.STOP_CALIBRATION_COLLECTION)
        if (resources.peerNotifiedCapture) request(LifecycleCommand.NOTIFY_PEER_IDLE)
        if (resources.trackerRunning) request(LifecycleCommand.STOP_TRACKER)
        if (resources.cameraBound) request(LifecycleCommand.UNBIND_CAMERA)
        resources = ResourceState()
        running = false
        suspended = false
        peerLinked = false
        stage = RecoveryStage.NONE
        recoveryAttempts = 0
        transition(nowMs, state, TrackingState.INITIALIZING, "shutdown")
        message = ""
    }

    /** True when [LifecycleCommand.BIND_CAMERA] would be a no-op because the camera is already up. */
    @get:Synchronized
    val cameraBound: Boolean get() = resources.cameraBound

    @get:Synchronized
    val trackerRunning: Boolean get() = resources.trackerRunning

    /** Records that the peer (phone) is connected; used for diagnosing a 3D freeze honestly. */
    @Synchronized
    fun onPeerLinkChanged(linked: Boolean, nowMs: Long) {
        peerLinked = linked
        lastNowMs = nowMs
        if (!linked && state == TrackingState.LIVE_TRACKING) {
            // The local pipeline is fine; the stereo hand cannot update without the peer. Do not
            // start a local recovery storm: say what is actually missing.
            stage = RecoveryStage.NONE
            message = "phone disconnected — local tracking continues, 3D paused"
        }
    }

    // ------------------------------------------------------------------ calibration transitions

    /**
     * Enters calibration. Allowed from live tracking (and from a recovery that is still waiting for
     * confirmation, because the user may have pressed the button anyway).
     */
    @Synchronized
    fun enterCalibration(nowMs: Long): Boolean {
        if (!running) {
            note(nowMs, "enterCalibration() ignored: lifecycle not running")
            return false
        }
        if (isCalibrating) {
            note(nowMs, "enterCalibration() ignored: already in $state")
            return false
        }
        if (state == TrackingState.ERROR) {
            note(nowMs, "enterCalibration() ignored: pipeline is in ERROR (run recovery first)")
            return false
        }
        lastNowMs = nowMs
        request(LifecycleCommand.NOTIFY_PEER_CAPTURE)
        request(LifecycleCommand.START_CALIBRATION_COLLECTION)
        transition(nowMs, state, TrackingState.CALIBRATION_PREPARATION, "enterCalibration")
        deadlineMs = nowMs + config.calibrationPrepareTimeoutMs
        stage = RecoveryStage.NONE
        lastOutcome = ""
        message = "calibration: preparing board capture"
        return true
    }

    /** The capture loop is ready (or the peer acknowledged): board views may be collected. */
    @Synchronized
    fun calibrationCaptureReady(nowMs: Long) {
        if (state != TrackingState.CALIBRATION_PREPARATION) {
            note(nowMs, "calibrationCaptureReady() ignored in $state")
            return
        }
        lastNowMs = nowMs
        transition(nowMs, TrackingState.CALIBRATION_PREPARATION, TrackingState.CALIBRATION_CAPTURE, "capture ready")
        message = "calibration: capturing board views"
    }

    @Synchronized
    fun beginCalibrationProcessing(nowMs: Long): Boolean {
        if (state != TrackingState.CALIBRATION_CAPTURE && state != TrackingState.CALIBRATION_PREPARATION) {
            note(nowMs, "beginCalibrationProcessing() ignored in $state")
            return false
        }
        lastNowMs = nowMs
        pending.clear()
        if (resources.collectingBoardViews) request(LifecycleCommand.STOP_CALIBRATION_COLLECTION)
        transition(nowMs, state, TrackingState.CALIBRATION_PROCESSING, "solving")
        deadlineMs = nowMs + config.calibrationProcessingTimeoutMs
        message = "calibration: solving"
        return true
    }

    /**
     * Finishes one solve (intrinsics or stereo) *inside* an open calibration session.
     *
     * When [returnToCapture] is true the session stays open and the frame stream goes back to the
     * board detector — the user is still collecting views. Otherwise the session ends and live
     * tracking resumes through the verified recovery path.
     */
    @Synchronized
    fun finishCalibrationStep(nowMs: Long, succeeded: Boolean, detail: String, returnToCapture: Boolean) {
        if (state != TrackingState.CALIBRATION_PROCESSING &&
            state != TrackingState.CALIBRATION_PREPARATION &&
            state != TrackingState.CALIBRATION_CAPTURE
        ) {
            note(nowMs, "finishCalibrationStep() ignored in $state")
            return
        }
        lastNowMs = nowMs
        message = detail
        if (detail.isNotBlank()) lastOutcome = detail
        if (!returnToCapture) {
            finishCalibration(nowMs, succeeded, detail)
            return
        }
        request(LifecycleCommand.START_CALIBRATION_COLLECTION)
        transition(
            nowMs,
            state,
            TrackingState.CALIBRATION_CAPTURE,
            if (succeeded) "solve finished, still capturing" else "solve failed, still capturing",
        )
        stage = RecoveryStage.NONE
    }

    /**
     * Finishes calibration — successfully or not — and returns to live tracking.
     * A failed solve is a user-facing error message, not a dead pipeline: the collected views are
     * kept and tracking resumes.
     */
    @Synchronized
    fun finishCalibration(nowMs: Long, succeeded: Boolean, detail: String = "") {
        if (!isCalibrating && state != TrackingState.ERROR) {
            note(nowMs, "finishCalibration() ignored in $state")
            return
        }
        lastNowMs = nowMs
        pending.clear()
        if (resources.collectingBoardViews) request(LifecycleCommand.STOP_CALIBRATION_COLLECTION)
        if (resources.peerNotifiedCapture) request(LifecycleCommand.NOTIFY_PEER_IDLE)
        transition(nowMs, state, TrackingState.CALIBRATION_COMPLETE, if (succeeded) "calibration complete" else "calibration failed: $detail")
        message = if (succeeded) detail.ifBlank { "calibration complete" } else "calibration failed: $detail"
        lastOutcome = message
        resumeTracking(nowMs, if (succeeded) "resume after calibration" else "resume after failed calibration")
    }

    /** User cancelled calibration (or the camera died while calibrating). */
    @Synchronized
    fun cancelCalibration(nowMs: Long, reason: String = "cancelled"): Boolean {
        if (!isCalibrating) {
            note(nowMs, "cancelCalibration() ignored in $state")
            return false
        }
        lastNowMs = nowMs
        pending.clear()
        if (resources.collectingBoardViews) request(LifecycleCommand.STOP_CALIBRATION_COLLECTION)
        if (resources.peerNotifiedCapture) request(LifecycleCommand.NOTIFY_PEER_IDLE)
        message = "calibration $reason"
        lastOutcome = message
        resumeTracking(nowMs, "calibration $reason")
        return true
    }

    /** Puts the pipeline back into verified live tracking, re-arming the watchdog. */
    @Synchronized
    fun resumeTracking(nowMs: Long, reason: String) {
        if (!running) return
        lastNowMs = nowMs
        request(LifecycleCommand.RESET_PIPELINE)
        transition(nowMs, state, TrackingState.TRACKING_RECOVERY, reason)
        recoveryAttempts = 0
        stage = RecoveryStage.NONE
        verification = RecoveryVerification()
        markActivity(nowMs, frames = false, observations = false, ui = false)
        deadlineMs = nowMs + config.recoveryTimeoutMs
    }

    // ------------------------------------------------------------------ activity reports

    @Synchronized
    fun onFrame(nowMs: Long) {
        lastNowMs = nowMs
        lastFrameAtMs = nowMs
        if (state == TrackingState.TRACKING_RECOVERY) verification = verification.copy(cameraFrames = true)
        evaluateRecovery(nowMs)
    }

    @Synchronized
    fun onObservation(nowMs: Long) {
        lastNowMs = nowMs
        lastObservationAtMs = nowMs
        if (state == TrackingState.TRACKING_RECOVERY) verification = verification.copy(observations = true)
        evaluateRecovery(nowMs)
    }

    @Synchronized
    fun onUiDispatch(nowMs: Long) {
        lastNowMs = nowMs
        lastUiDispatchAtMs = nowMs
        if (state == TrackingState.TRACKING_RECOVERY) verification = verification.copy(uiDispatched = true)
        evaluateRecovery(nowMs)
    }

    @Synchronized
    fun onCameraFailure(nowMs: Long, detail: String) {
        if (!running) {
            note(nowMs, "camera failure ignored: lifecycle not running ($detail)")
            return
        }
        lastNowMs = nowMs
        message = detail
        if (isCalibrating) {
            // A dead camera during calibration must not leave the rig half-calibrating.
            if (resources.collectingBoardViews) request(LifecycleCommand.STOP_CALIBRATION_COLLECTION)
            if (resources.peerNotifiedCapture) request(LifecycleCommand.NOTIFY_PEER_IDLE)
        }
        beginRecovery(nowMs, RecoveryStage.CAMERA_FRAMES, detail)
    }

    @Synchronized
    fun onTrackerFailure(nowMs: Long, detail: String) {
        if (!running) {
            note(nowMs, "tracker failure ignored: lifecycle not running ($detail)")
            return
        }
        lastNowMs = nowMs
        message = detail
        if (isCalibrating) {
            if (resources.collectingBoardViews) request(LifecycleCommand.STOP_CALIBRATION_COLLECTION)
            if (resources.peerNotifiedCapture) request(LifecycleCommand.NOTIFY_PEER_IDLE)
        }
        beginRecovery(nowMs, RecoveryStage.DETECTOR_OBSERVATIONS, detail)
    }

    // ------------------------------------------------------------------ suspend / resume

    /** Application went to the background. The watchdog is paused, resources stay owned. */
    @Synchronized
    fun onSuspend(nowMs: Long) {
        if (!running) return
        suspended = true
        lastNowMs = nowMs
    }

    /**
     * Application came back. The watchdog is re-armed with a grace window: if frames do not resume,
     * [tick] drives the same camera recovery as any other stall (this is what prevents a hand that
     * stays frozen after backgrounding).
     */
    @Synchronized
    fun onResume(nowMs: Long) {
        if (!running) return
        suspended = false
        lastNowMs = nowMs
        markActivity(nowMs, frames = false, observations = false, ui = false)
        verification = RecoveryVerification()
        if (state == TrackingState.LIVE_TRACKING) {
            deadlineMs = nowMs + config.recoveryTimeoutMs
        } else if (state == TrackingState.TRACKING_RECOVERY) {
            deadlineMs = nowMs + config.recoveryTimeoutMs
        }
    }

    // ------------------------------------------------------------------ watchdog

    /**
     * Periodic health check. Returns true when it changed something (so the caller can execute the
     * queued commands immediately).
     */
    @Synchronized
    fun tick(nowMs: Long): Boolean {
        lastNowMs = nowMs
        if (!running || suspended) return false
        val before = state to pending.size

        when (state) {
            TrackingState.LIVE_TRACKING -> {
                val frameAge = nowMs - lastFrameAtMs
                val observationAge = nowMs - lastObservationAtMs
                val uiAge = nowMs - lastUiDispatchAtMs
                when {
                    frameAge > config.frameStaleMs ->
                        beginRecovery(nowMs, RecoveryStage.CAMERA_FRAMES, "no camera frames for $frameAge ms")
                    observationAge > config.observationStaleMs ->
                        beginRecovery(nowMs, RecoveryStage.DETECTOR_OBSERVATIONS, "frames arrive but the detector produced nothing for $observationAge ms")
                    uiAge > config.uiDispatchStaleMs ->
                        beginRecovery(nowMs, RecoveryStage.UI_DISPATCH, "observations arrive but the UI was not updated for $uiAge ms")
                }
            }

            TrackingState.TRACKING_RECOVERY -> {
                evaluateRecovery(nowMs)
                if (state == TrackingState.TRACKING_RECOVERY && nowMs >= deadlineMs) {
                    // Re-arm exactly the resource that is still missing, which is not necessarily the
                    // one that failed first (a dead camera repairs into a tracker that also died).
                    val target = verification.failingStage().takeIf { it != RecoveryStage.NONE } ?: stage
                    stage = target
                    if (recoveryAttempts >= config.maxRecoveryAttempts) {
                        fail(nowMs, target, "recovery failed after $recoveryAttempts attempts: ${describeStage(target)}")
                    } else {
                        recoveryAttempts++
                        recoveryCount++
                        beginRecoveryCommands(nowMs)
                        deadlineMs = nowMs + config.recoveryTimeoutMs
                        message = "recovery attempt $recoveryAttempts (${describeStage(target)})"
                    }
                }
            }

            TrackingState.CALIBRATION_PREPARATION -> {
                if (nowMs >= deadlineMs) {
                    // The phone may be slow or absent; the tablet can capture on its own.
                    calibrationCaptureReady(nowMs)
                    message = "calibration: capturing board views (peer did not acknowledge)"
                }
            }

            TrackingState.CALIBRATION_CAPTURE -> {
                if (nowMs - lastFrameAtMs > config.frameStaleMs) {
                    onCameraFailure(nowMs, "camera stopped during calibration")
                }
            }

            TrackingState.CALIBRATION_PROCESSING -> {
                if (nowMs >= deadlineMs) {
                    fail(nowMs, RecoveryStage.CALIBRATION_PROCESSING, "calibration solving did not finish in ${config.calibrationProcessingTimeoutMs} ms")
                }
            }

            TrackingState.ERROR -> {
                if (nowMs >= deadlineMs) recover(nowMs, "automatic retry")
            }

            TrackingState.INITIALIZING, TrackingState.CALIBRATION_COMPLETE -> Unit
        }
        return before != (state to pending.size)
    }

    /**
     * Forces a recovery (also used by the UI's "Recover" button). Always allowed while running.
     */
    @Synchronized
    fun recover(nowMs: Long, reason: String = "manual recovery"): Boolean {
        if (!running) {
            note(nowMs, "recover() ignored: lifecycle not running")
            return false
        }
        lastNowMs = nowMs
        if (isCalibrating) {
            if (resources.collectingBoardViews) request(LifecycleCommand.STOP_CALIBRATION_COLLECTION)
            if (resources.peerNotifiedCapture) request(LifecycleCommand.NOTIFY_PEER_IDLE)
        }
        val from = state
        // Keep the failing stage so the retry re-arms the resource that actually failed. A manual
        // recovery of an apparently healthy pipeline is treated as a full pipeline restart.
        if (stage == RecoveryStage.NONE) stage = RecoveryStage.CAMERA_FRAMES
        recoveryAttempts = 0
        verification = RecoveryVerification()
        markActivity(nowMs, frames = false, observations = false, ui = false)
        transition(nowMs, from, TrackingState.TRACKING_RECOVERY, reason)
        request(LifecycleCommand.RESET_PIPELINE)
        beginRecoveryCommands(nowMs)
        deadlineMs = nowMs + config.recoveryTimeoutMs
        message = "recovering: $reason"
        recoveryCount++
        return true
    }

    // ------------------------------------------------------------------ internals

    private fun beginRecovery(nowMs: Long, failedStage: RecoveryStage, detail: String) {
        if (!running) return
        if (state == TrackingState.TRACKING_RECOVERY) {
            // Already recovering: record what is failing now, but keep the existing attempt budget
            // and deadline. Restarting the budget on every failed repair would retry forever.
            stage = failedStage
            message = detail
            verification = when (failedStage) {
                RecoveryStage.CAMERA_FRAMES -> RecoveryVerification()
                RecoveryStage.DETECTOR_OBSERVATIONS -> verification.copy(observations = false, uiDispatched = false)
                else -> verification.copy(uiDispatched = false)
            }
            return
        }
        stage = failedStage
        message = detail
        verification = RecoveryVerification(
            cameraFrames = failedStage != RecoveryStage.CAMERA_FRAMES,
            observations = false,
            uiDispatched = false,
        )
        recoveryAttempts = 1
        recoveryCount++
        transition(nowMs, state, TrackingState.TRACKING_RECOVERY, "recovery: $detail")
        request(LifecycleCommand.RESET_PIPELINE)
        beginRecoveryCommands(nowMs)
        deadlineMs = nowMs + config.recoveryTimeoutMs
    }

    /** Re-arms exactly the resources that the given stage needs — never duplicates them. */
    private fun beginRecoveryCommands(nowMs: Long, target: RecoveryStage = stage) {
        when (target) {
            RecoveryStage.CAMERA_FRAMES -> {
                // Force a full rebind: the camera may be bound to a surface that no longer exists or
                // the session may have been released by the system.
                if (resources.cameraBound) request(LifecycleCommand.UNBIND_CAMERA)
                request(LifecycleCommand.BIND_CAMERA)
                request(LifecycleCommand.RESTART_TRACKER)
            }
            RecoveryStage.DETECTOR_OBSERVATIONS,
            RecoveryStage.UI_DISPATCH,
            -> {
                request(LifecycleCommand.RESTART_TRACKER)
                request(LifecycleCommand.RESET_PIPELINE)
            }
            RecoveryStage.CALIBRATION_PROCESSING, RecoveryStage.NONE -> Unit
        }
        lastNowMs = nowMs
    }

    private fun evaluateRecovery(nowMs: Long) {
        if (state != TrackingState.TRACKING_RECOVERY) return
        if (!verification.complete) return
        val framesFresh = nowMs - lastFrameAtMs <= config.frameStaleMs
        val observationsFresh = nowMs - lastObservationAtMs <= config.observationStaleMs
        val uiFresh = nowMs - lastUiDispatchAtMs <= config.uiDispatchStaleMs
        if (!framesFresh || !observationsFresh || !uiFresh) return
        stage = RecoveryStage.NONE
        recoveryAttempts = 0
        transition(nowMs, TrackingState.TRACKING_RECOVERY, TrackingState.LIVE_TRACKING, "recovered")
        message = ""
        verification = RecoveryVerification()
    }

    private fun fail(nowMs: Long, failedStage: RecoveryStage, detail: String) {
        stage = failedStage
        message = detail
        lastOutcome = detail
        transition(nowMs, state, TrackingState.ERROR, detail)
        deadlineMs = nowMs + config.errorRetryDelayMs
    }

    private fun markActivity(nowMs: Long, frames: Boolean, observations: Boolean = false, ui: Boolean = false) {
        if (frames) lastFrameAtMs = nowMs
        if (observations) lastObservationAtMs = nowMs
        if (ui) lastUiDispatchAtMs = nowMs
        if (!frames && !observations && !ui) {
            // Start the grace window from "nothing observed yet at this instant".
            lastFrameAtMs = nowMs
            lastObservationAtMs = nowMs
            lastUiDispatchAtMs = nowMs
        }
    }

    private fun request(command: LifecycleCommand) {
        // Resource-owning commands are deduplicated so a repeated recovery can never stack two
        // bindings, two landmarkers or two collection sessions on the same resource.
        when (command) {
            LifecycleCommand.BIND_CAMERA -> {
                if (resources.cameraBound && !pending.contains(LifecycleCommand.UNBIND_CAMERA)) return
                if (pending.contains(LifecycleCommand.BIND_CAMERA)) return
                resources = resources.copy(cameraBound = true)
            }
            LifecycleCommand.UNBIND_CAMERA -> {
                if (pending.contains(LifecycleCommand.BIND_CAMERA)) {
                    // The pending bind has not run yet: cancelling it releases the camera just as well
                    // and avoids a pointless unbind of a session that never started.
                    pending.remove(LifecycleCommand.BIND_CAMERA)
                    resources = resources.copy(cameraBound = false)
                    return
                }
                if (!resources.cameraBound && !pending.contains(LifecycleCommand.UNBIND_CAMERA)) return
                resources = resources.copy(cameraBound = false)
            }
            LifecycleCommand.START_TRACKER, LifecycleCommand.RESTART_TRACKER -> {
                if (pending.contains(LifecycleCommand.START_TRACKER) ||
                    pending.contains(LifecycleCommand.RESTART_TRACKER) ||
                    pending.contains(LifecycleCommand.STOP_TRACKER)
                ) {
                    return
                }
                if (resources.trackerRunning && command == LifecycleCommand.START_TRACKER) return
                resources = resources.copy(trackerRunning = true)
            }
            LifecycleCommand.STOP_TRACKER -> {
                if (!resources.trackerRunning && !pending.contains(LifecycleCommand.START_TRACKER) &&
                    !pending.contains(LifecycleCommand.RESTART_TRACKER)
                ) {
                    return
                }
                if (pending.contains(LifecycleCommand.STOP_TRACKER)) return
                pending.remove(LifecycleCommand.RESTART_TRACKER)
                pending.remove(LifecycleCommand.START_TRACKER)
                resources = resources.copy(trackerRunning = false)
            }
            LifecycleCommand.START_CALIBRATION_COLLECTION -> {
                if (resources.collectingBoardViews && !pending.contains(LifecycleCommand.STOP_CALIBRATION_COLLECTION)) return
                if (pending.contains(LifecycleCommand.START_CALIBRATION_COLLECTION)) return
                resources = resources.copy(collectingBoardViews = true)
            }
            LifecycleCommand.STOP_CALIBRATION_COLLECTION -> {
                if (pending.contains(LifecycleCommand.START_CALIBRATION_COLLECTION)) {
                    pending.remove(LifecycleCommand.START_CALIBRATION_COLLECTION)
                    resources = resources.copy(collectingBoardViews = false)
                    return
                }
                resources = resources.copy(collectingBoardViews = false)
            }
            LifecycleCommand.NOTIFY_PEER_CAPTURE -> {
                if (resources.peerNotifiedCapture) return
                resources = resources.copy(peerNotifiedCapture = true)
            }
            LifecycleCommand.NOTIFY_PEER_IDLE -> {
                if (!resources.peerNotifiedCapture) return
                resources = resources.copy(peerNotifiedCapture = false)
            }
            LifecycleCommand.RESET_PIPELINE -> if (pending.contains(LifecycleCommand.RESET_PIPELINE)) return
        }
        pending.addLast(command)
    }

    private fun transition(nowMs: Long, from: TrackingState, to: TrackingState, reason: String) {
        // The machine is authoritative about the state it is leaving; `from` documents intent only.
        val previous = state
        state = to
        stateSinceMs = nowMs
        lastNowMs = nowMs
        transitionLog.addLast(Transition(nowMs, previous, to, reason))
        while (transitionLog.size > config.historyLimit) transitionLog.removeFirst()
    }

    private fun note(nowMs: Long, detail: String) {
        ignoredEventCount++
        lastNowMs = nowMs
        message = detail
    }

    /** Age of the last camera frame at [nowMs]; [Long.MAX_VALUE] when none has been seen. */
    @Synchronized
    fun frameAgeMs(nowMs: Long): Long = if (lastFrameAtMs == 0L) Long.MAX_VALUE else nowMs - lastFrameAtMs

    @Synchronized
    fun observationAgeMs(nowMs: Long): Long = if (lastObservationAtMs == 0L) Long.MAX_VALUE else nowMs - lastObservationAtMs

    @Synchronized
    fun uiDispatchAgeMs(nowMs: Long): Long = if (lastUiDispatchAtMs == 0L) Long.MAX_VALUE else nowMs - lastUiDispatchAtMs

    @Synchronized
    fun snapshot(nowMs: Long): Snapshot = Snapshot(
        state = state,
        frameSink = frameSink,
        running = running,
        suspended = suspended,
        resources = resources,
        verification = verification,
        stage = stage,
        recoveryAttempts = recoveryAttempts,
        lastFrameAgeMs = frameAgeMs(nowMs),
        lastObservationAgeMs = observationAgeMs(nowMs),
        lastUiDispatchAgeMs = uiDispatchAgeMs(nowMs),
        peerLinked = peerLinked,
        message = message,
        lastOutcome = lastOutcome,
    )

    @Synchronized
    fun describeStage(stage: RecoveryStage): String = when (stage) {
        RecoveryStage.NONE -> "healthy"
        RecoveryStage.CAMERA_FRAMES -> "camera frames"
        RecoveryStage.DETECTOR_OBSERVATIONS -> "hand detector observations"
        RecoveryStage.UI_DISPATCH -> "UI update dispatch"
        RecoveryStage.CALIBRATION_PROCESSING -> "calibration processing"
    }

    /** Milliseconds spent in the current state. */
    @Synchronized
    fun stateAgeMs(nowMs: Long): Long = nowMs - stateSinceMs

    /** Last time the machine was driven (for diagnostics). */
    @Synchronized
    fun lastUpdateMs(): Long = lastNowMs
}
