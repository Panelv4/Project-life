package dev.handtrace.app.master

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import dev.handtrace.app.audio.AndroidAudioEngine
import dev.handtrace.app.camera.CameraController
import dev.handtrace.app.camera.FrameTimestamps
import dev.handtrace.app.calibration.CalibrationStorage
import dev.handtrace.app.calibration.CheckerboardDetector
import dev.handtrace.app.calibration.OpenCvBootstrap
import dev.handtrace.app.core.AppSettings
import dev.handtrace.app.environment.EnvironmentBridge
import dev.handtrace.app.data.SessionDao
import dev.handtrace.app.networking.MasterServer
import dev.handtrace.app.recording.RecordingContext
import dev.handtrace.app.recording.RecordingResult
import dev.handtrace.app.recording.SessionRecorder
import dev.handtrace.app.reconstruction.ReconstructionPipeline
import dev.handtrace.app.tracking.MediaPipeHandTracker
import dev.handtrace.core.calibration.CalibrationBundle
import dev.handtrace.core.calibration.CalibrationValidator
import dev.handtrace.core.calibration.CheckerboardObservation
import dev.handtrace.core.diagnostics.FpsCounter
import dev.handtrace.core.environment.EnvironmentCommand
import dev.handtrace.core.diagnostics.RollingStat
import dev.handtrace.core.filter.FilteredReconstruction
import dev.handtrace.core.lifecycle.TrackingLifecycle
import dev.handtrace.core.kinematics.FrameMotion
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.HandReconstruction
import dev.handtrace.core.model.JointAngle
import dev.handtrace.core.protocol.StatusPacket
import dev.handtrace.core.recording.CalibrationSummary
import dev.handtrace.core.recording.ClockSyncSummary
import dev.handtrace.core.sync.ClockSample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * MASTER-role orchestration: camera, hand tracking, WebSocket server, clock model, reconstruction,
 * calibration and recording.
 *
 * Only this class knows about all of those; the viewers and screens read [state].
 */
class MasterController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val settings: AppSettings,
    private val calibrationStorage: CalibrationStorage,
    private val sessionDao: SessionDao,
    private val scope: CoroutineScope,
    val deviceId: String,
    val deviceName: String,
    private val appVersion: String,
    private val androidVersion: String,
) : MasterServer.Listener {

    enum class Mode { IDLE, TRACKING, CALIBRATION }

    data class State(
        /**
         * The single source of truth for "what is the pipeline doing". Every other flag in this
         * class is a measurement; none of them decide routing any more.
         */
        val lifecycle: TrackingLifecycle.Snapshot? = null,
        val transitions: List<TrackingLifecycle.Transition> = emptyList(),
        val lastDetectionAtMs: Long = 0L,
        val cameraRunning: Boolean = false,
        val cameraError: String? = null,
        val cameraLabel: String = "",
        val serverRunning: Boolean = false,
        val serverError: String? = null,
        val bindAddress: String = "",
        val peerConnected: Boolean = false,
        val peerDeviceId: String? = null,
        val peerName: String? = null,
        val syncSamples: Int = 0,
        val syncOffsetMs: Double = Double.NaN,
        val syncRoundTripMs: Double = Double.NaN,
        val syncUncertaintyMs: Double = Double.NaN,
        val peerStatus: StatusPacket? = null,
        val primaryObservation: HandObservation? = null,
        val secondaryObservation: HandObservation? = null,
        val detections: Long = 0,
        val reconstructions: Long = 0,
        val rejectedPairs: Long = 0,
        val separationMs: Double = Double.NaN,
        val trackingFps: Double = 0.0,
        val latest: ReconstructionPipeline.Output? = null,
        /** Single-device (monocular) mode is on: one camera, no second phone, estimated depth. */
        val singleDeviceMode: Boolean = false,
        /** Where the monocular intrinsics came from, for the status line. */
        val monocularIntrinsics: String = "",
        /** Virtual environment snapshot: scene, interaction state, audio and measured latencies. */
        val environment: EnvironmentBridge.Snapshot? = null,
        val pipelineMessage: String = "",
        val calibrationWarnings: List<String> = emptyList(),
        val calibrationId: String? = null,
        val calibrationGrade: String? = null,
        val calibrationSummaryLine: String = "",
        val recordingState: SessionRecorder.State = SessionRecorder.State.IDLE,
        val recordedFrames: Int = 0,
        val lastRecording: RecordingResult? = null,
        val diagnostics: List<String> = emptyList(),
        val modelDelegate: String = "",
        val openCvReady: Boolean = false,
    ) {
        /** Derived, never stored: IDLE equals "not running", CALIBRATION equals a calibration state. */
        val mode: Mode
            get() {
                val snapshot = lifecycle ?: return Mode.IDLE
                if (!snapshot.running) return Mode.IDLE
                val calibrating = snapshot.state == TrackingLifecycle.TrackingState.CALIBRATION_PREPARATION ||
                    snapshot.state == TrackingLifecycle.TrackingState.CALIBRATION_CAPTURE ||
                    snapshot.state == TrackingLifecycle.TrackingState.CALIBRATION_PROCESSING ||
                    snapshot.state == TrackingLifecycle.TrackingState.CALIBRATION_COMPLETE
                return if (calibrating) Mode.CALIBRATION else Mode.TRACKING
            }

        val stateLabel: String
            get() = lifecycle?.state?.name?.replace('_', ' ')?.lowercase() ?: "idle"

        /** The exact stage that stopped working, or null when the pipeline is healthy. */
        val stalledStage: TrackingLifecycle.RecoveryStage?
            get() {
                val snapshot = lifecycle ?: return null
                if (!snapshot.running) return null
                val failing = snapshot.stage
                val unhealthy = snapshot.state == TrackingLifecycle.TrackingState.ERROR ||
                    snapshot.state == TrackingLifecycle.TrackingState.TRACKING_RECOVERY
                return if (unhealthy && failing != TrackingLifecycle.RecoveryStage.NONE) failing else null
            }

        /** True when the UI is showing data that is older than the staleness budget. */
        val staleThresholdMs: Long get() = 1000L

        val reconstruction: HandReconstruction? get() = latest?.reconstruction
        val filtered: FilteredReconstruction? get() = latest?.filtered
        val joints: List<JointAngle> get() = latest?.joints ?: emptyList()
        val motion: FrameMotion? get() = latest?.motion
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val camera = CameraController(context, lifecycleOwner)
    private val tracker = MediaPipeHandTracker(context)
    private val pipeline = ReconstructionPipeline(deviceId)
    private val recorder = SessionRecorder(context, sessionDao, scope, appVersion)
    private val detector = CheckerboardDetector()
    val calibration = CalibrationCoordinator(calibrationStorage, appVersion)

    private var server: MasterServer? = null
    private var previewView: PreviewView? = null
    private var calibrationFrameCounter = 0L

    private val cameraFps = FpsCounter()
    private val detectionLatency = RollingStat(240)
    private val reconstructionMs = RollingStat(240)
    private val endToEndMs = RollingStat(240)
    private val separationStat = RollingStat(240)

    // ------------------------------------------------------------------ lifecycle ownership

    /**
     * The one and only owner of the pipeline state. Camera bindings, the landmarker, the board
     * detector, the reconstruction pipeline and the peer notifications are all driven from here
     * through [TrackingLifecycle.LifecycleCommand]s, which makes duplicate initialisation and
     * concurrent mode switches structurally impossible rather than "unlikely".
     */
    private val machine = TrackingLifecycle()

    private var watchdog: Job? = null

    /**
     * Virtual environment: camera audio output, the interaction engine and the virtual scene.
     *
     * Created lazily so a device that never opens the scene never pays for an AudioTrack.
     */
    private val audioEngine: AndroidAudioEngine by lazy { AndroidAudioEngine() }
    private val environmentBridge: EnvironmentBridge by lazy {
        EnvironmentBridge(
            audio = audioEngine,
            onCommand = { command -> handleEnvironmentCommand(command) },
            onPianoEvent = { event -> lastNoteAtMs = event.atMs },
        )
    }

    /** Timestamp of the most recent note, shown in the scene UI as proof that audio is running. */
    @Volatile
    var lastNoteAtMs: Long = 0L
        private set

    /** The environment bridge, for the scene screen. */
    fun environment(): EnvironmentBridge = environmentBridge
    private var executingCommands = false
    private var trackerFailureStreak = 0
    private var trackerDrops = 0L
    private var lastSolveSucceeded = false

    /**
     * Stable listener instance. [CameraController] compares it by identity, so passing a fresh lambda
     * on every call would force a rebind on each preview attach — the churn that used to strand the
     * analysis session.
     */
    private val frameListener = object : CameraController.FrameListener {
        override fun onImageAvailable(image: ImageProxy) = handleFrame(image)
    }

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

    private var cachedPreview: PreviewView? = null

    /**
     * A single PreviewView per controller lifetime. Compose destroys and recreates the preview
     * composable whenever the user changes tab; handing Compose the same view back makes that a
     * surface re-attach instead of a camera restart.
     */
    fun cachedPreviewView(context: Context): PreviewView {
        val existing = cachedPreview
        if (existing != null && existing.parent == null) return existing
        return PreviewView(context).also { cachedPreview = it }
    }

    /** Attaches (or re-attaches) the preview surface without touching the analysis session. */
    fun attachPreview(view: PreviewView) {
        previewView = view
        camera.attachPreview(view)
    }

    fun start() {
        if (machine.running) {
            log("start() ignored: the master pipeline is already running")
            return
        }
        applySettings()
        loadActiveCalibration()
        configureTracker()

        OpenCvBootstrap.initialize()
        _state.update { it.copy(openCvReady = OpenCvBootstrap.isInitialized) }

        val port = settings.current.serverPort
        val serverInstance = MasterServer(deviceId, deviceName, appVersion, port).also { it.listener = this }
        val error = serverInstance.start()
        if (error != null) {
            _state.update { it.copy(serverError = error, serverRunning = false) }
            log(error)
        } else {
            server = serverInstance
            _state.update { it.copy(serverRunning = true, serverError = null, bindAddress = "${localAddress()}:$port") }
            log("server listening on ${localAddress()}:$port")
        }

        environmentBridge.start()
        machine.start(nowMs())
        executeLifecycleCommands()
        startWatchdog()
        publishLifecycle()
        log("pipeline started: ${machine.state} (sink ${machine.frameSink})")
    }

    fun stop() {
        watchdog?.cancel()
        watchdog = null
        machine.shutdown(nowMs())
        executeLifecycleCommands()
        server?.stop()
        server = null
        if (recorder.isActive) scope.launch { recorder.stop() }
        environmentBridge.stop()
        previewView = null
        _state.update {
            it.copy(
                cameraRunning = false,
                serverRunning = false,
                peerConnected = false,
                latest = null,
                environment = null,
                primaryObservation = null,
                secondaryObservation = null,
                pipelineMessage = "",
                cameraError = null,
            )
        }
        publishLifecycle()
        log("pipeline stopped: all resources released")
    }

    /** Application moved to the background: the watchdog pauses instead of fighting the system. */
    fun onAppBackground() {
        machine.onSuspend(nowMs())
        publishLifecycle()
        log("background: watchdog paused")
    }

    /** Back in the foreground: re-arm and verify, so a released camera session cannot freeze the hand. */
    fun onAppForeground() {
        machine.onResume(nowMs())
        publishLifecycle()
        log("foreground: verifying the camera pipeline")
    }

    /** The UI's "Recover" button: rebuild the pipeline without restarting the application. */
    fun recoverPipeline() {
        if (!machine.running) {
            start()
            return
        }
        machine.recover(nowMs(), "recovery requested")
        executeLifecycleCommands()
        publishLifecycle()
        log("manual recovery requested")
    }

    private fun configureTracker() {
        tracker.deviceId = deviceId
        tracker.onObservation = { observation, latencyNs, _ -> handlePrimaryObservation(observation, latencyNs) }
        tracker.onNoHand = { _, latencyNs ->
            detectionLatency.add(latencyNs / 1e6)
            // A result without a hand still proves the detector produced a result: liveness counts
            // detector output, not detected hands.
            noteDetectorAlive(nowMs())
        }
        tracker.onError = { message -> onTrackerError(message) }
        _state.update { it.copy(modelDelegate = tracker.delegate) }
    }

    private fun onTrackerError(message: String) {
        log("tracker: $message")
        val fatal = message.startsWith("detectAsync failed") ||
            message.startsWith("MediaPipe error") ||
            message.contains("could not create")
        if (!fatal) return
        trackerFailureStreak++
        if (trackerFailureStreak < TRACKER_FAILURES_BEFORE_RECOVERY) return
        trackerFailureStreak = 0
        machine.onTrackerFailure(nowMs(), message)
        executeLifecycleCommands()
        publishLifecycle()
    }

    private fun startWatchdog() {
        watchdog?.cancel()
        watchdog = scope.launch {
            while (isActive) {
                machine.tick(nowMs())
                executeLifecycleCommands()
                publishLifecycle()
                tickEnvironment()
                // Monitoring cadence, not a correctness delay: the watchdog needs no waiting to
                // decide anything, it only has to look regularly.
                delay(WATCHDOG_INTERVAL_MS)
            }
        }
    }

    /**
     * Executes the queued lifecycle commands exactly once each. Re-entrant calls are folded into the
     * outer loop, so a command that fails and enqueues a recovery cannot recurse indefinitely.
     */
    @Synchronized
    private fun executeLifecycleCommands() {
        if (executingCommands) return
        executingCommands = true
        try {
            var round = 0
            while (round < MAX_COMMAND_ROUNDS) {
                val commands = machine.takeCommands()
                if (commands.isEmpty()) break
                val now = nowMs()
                for (command in commands) {
                    val succeeded = try {
                        executeCommand(command)
                    } catch (t: Throwable) {
                        Log.e(TAG, "lifecycle command $command failed", t)
                        false
                    }
                    machine.onCommandResult(command, succeeded, now, "$command failed")
                }
                round++
            }
        } finally {
            executingCommands = false
        }
    }

    private fun executeCommand(command: TrackingLifecycle.LifecycleCommand): Boolean = when (command) {
        TrackingLifecycle.LifecycleCommand.BIND_CAMERA -> bindCamera()
        TrackingLifecycle.LifecycleCommand.UNBIND_CAMERA -> {
            camera.unbind()
            _state.update { it.copy(cameraRunning = false) }
            true
        }
        TrackingLifecycle.LifecycleCommand.START_TRACKER,
        TrackingLifecycle.LifecycleCommand.RESTART_TRACKER,
        -> startTracker()
        TrackingLifecycle.LifecycleCommand.STOP_TRACKER -> {
            tracker.close()
            true
        }
        TrackingLifecycle.LifecycleCommand.START_CALIBRATION_COLLECTION -> {
            calibrationFrameCounter = 0L
            calibration.startCollecting(settings.current.checkerboardTarget())
            true
        }
        TrackingLifecycle.LifecycleCommand.STOP_CALIBRATION_COLLECTION -> {
            calibration.stopCollecting()
            true
        }
        TrackingLifecycle.LifecycleCommand.NOTIFY_PEER_CAPTURE -> {
            sendCalibrationCommand("capture")
            true
        }
        TrackingLifecycle.LifecycleCommand.NOTIFY_PEER_IDLE -> {
            sendCalibrationCommand("idle")
            true
        }
        TrackingLifecycle.LifecycleCommand.RESET_PIPELINE -> {
            pipeline.reset()
            _state.update { it.copy(latest = null) }
            true
        }
    }

    private fun startTracker(): Boolean {
        tracker.close()
        val started = tracker.start(settings.current.numHands)
        _state.update { it.copy(modelDelegate = if (started) tracker.delegate else "unavailable") }
        if (!started) log("MediaPipe hand landmarker could not be started")
        return started
    }

    /**
     * Binds the camera. Analysis runs even while no preview surface is attached, so starting the
     * master from a non-preview screen no longer leaves the pipeline dead until the user visits the
     * tracking tab.
     */
    private fun bindCamera(): Boolean {
        val configuration = settings.current.primaryConfiguration()
        camera.bind(
            previewView = previewView,
            configuration = configuration,
            listener = frameListener,
            onError = { message ->
                _state.update { it.copy(cameraError = message) }
                log("camera: $message")
                machine.onCameraFailure(nowMs(), message)
                executeLifecycleCommands()
                publishLifecycle()
            },
        )
        _state.update {
            it.copy(
                cameraRunning = true,
                cameraError = null,
                cameraLabel = "${configuration.label} ${camera.cameraId}",
            )
        }
        return true
    }

    private fun sendCalibrationCommand(command: String) {
        server?.sendCalibrationCommand(
            toDeviceId = _state.value.peerDeviceId ?: "",
            command = command,
            targetColumns = settings.current.targetColumns,
            targetRows = settings.current.targetRows,
            squareSizeMm = settings.current.squareSizeMm,
        )
    }

    private fun publishLifecycle(now: Long = nowMs()) {
        val snapshot = machine.snapshot(now)
        val history = machine.history
        _state.update { current ->
            current.copy(
                lifecycle = snapshot,
                // Only replace the list when it actually changed: it is copied into the UI on every
                // watchdog tick and copying 256 entries 10x/s for nothing is pure garbage.
                transitions = if (current.transitions.size == history.size &&
                    current.transitions.lastOrNull() == history.lastOrNull()
                ) {
                    current.transitions
                } else {
                    history
                },
                cameraRunning = snapshot.resources.cameraBound,
            )
        }
    }

    fun applySettings() {
        pipeline.setPairingPolicy(settings.current.pairingPolicy())
        pipeline.setReconstructionPolicy(settings.current.reconstructionPolicy())
        pipeline.setFilterSettings(settings.current.filterSettings())
        applyMonocularSettings()
    }

    /**
     * Single-device mode wiring.
     *
     * Intrinsics come from the calibration loaded on this tablet when there is one, because intrinsics are
     * a property of the camera and a stereo bundle happens to carry them. Without a calibration the mode
     * falls back to approximate intrinsics from an assumed field of view — and says so in the status line,
     * because that assumption goes straight into the depth estimate.
     */
    private fun applyMonocularSettings() {
        val current = settings.current
        val enabled = current.singleDeviceMode
        val bundle = if (enabled) calibrationStorage.active() else null
        val camera = when {
            !enabled -> null
            bundle != null -> bundle.primaryModel
            else -> current.approximateCameraModel(current.targetWidth, current.targetHeight)
        }
        pipeline.setMonocular(enabled, camera, current.monocularPolicy())
        val description = when {
            !enabled -> ""
            camera == null -> ""
            bundle != null -> "calibrated fx=%.0f px, %.0f×%.0f".format(
                camera.intrinsics.fx, camera.intrinsics.imageWidth, camera.intrinsics.imageHeight,
            )
            else -> "approximate fx=%.0f px (%.0f° h-FOV assumed)".format(
                camera.intrinsics.fx, current.approximateHorizontalFovDeg,
            )
        }
        _state.update { it.copy(singleDeviceMode = enabled, monocularIntrinsics = description) }
    }

    fun loadActiveCalibration() {
        val bundle = calibrationStorage.active()
        applyCalibration(bundle)
    }

    fun applyCalibration(bundle: CalibrationBundle?) {
        pipeline.setCalibration(bundle)
        if (bundle == null) {
            _state.update {
                it.copy(
                    calibrationId = null,
                    calibrationGrade = null,
                    calibrationWarnings = emptyList(),
                    calibrationSummaryLine = "no calibration loaded — stereo reconstruction is unavailable",
                )
            }
            return
        }
        val report = CalibrationValidator.validateStereo(bundle)
        val configWarnings = bundle.configurationWarnings(
            primaryCameraId = camera.cameraId.ifBlank { "unknown" },
            primaryWidth = bundle.primary.imageWidth,
            primaryHeight = bundle.primary.imageHeight,
            primaryRotation = bundle.primary.rotationDegrees,
            secondaryCameraId = bundle.secondary.cameraId,
            secondaryWidth = bundle.secondary.imageWidth,
            secondaryHeight = bundle.secondary.imageHeight,
            secondaryRotation = bundle.secondary.rotationDegrees,
        )
        _state.update {
            it.copy(
                calibrationId = bundle.id,
                calibrationGrade = report.grade.label,
                calibrationWarnings = configWarnings + report.issues.filter { issue -> issue.severity != dev.handtrace.core.calibration.IssueSeverity.INFO }.map { issue -> issue.message },
                calibrationSummaryLine = "id ${bundle.id} · baseline %.0f mm · stereo RMS %.2f px · %s"
                    .format(bundle.baselineMm, bundle.extrinsics.rmsReprojectionPx, report.grade.label),
            )
        }
    }

    // ------------------------------------------------------------------ frames

    private fun handleFrame(image: ImageProxy) {
        val now = nowMs()
        // Every frame is a heartbeat for the watchdog, whatever consumes it (or nothing, while the
        // consumer is being switched).
        machine.onFrame(now)
        val (captureNs, source) = FrameTimestamps.captureTimestamp(image)
        cameraFps.tick(SystemClock.elapsedRealtimeNanos())
        _state.update { it.copy(trackingFps = cameraFps.rate) }

        when (machine.frameSink) {
            TrackingLifecycle.FrameSink.TRACKER -> {
                val configuration = camera.configuration ?: settings.current.primaryConfiguration()
                val accepted = tracker.submitFrame(
                    image = image,
                    captureTimestampNs = captureNs,
                    timestampSource = source,
                    rotationDegrees = image.imageInfo.rotationDegrees,
                    isFrontFacing = configuration.lensFacing == androidx.camera.core.CameraSelector.LENS_FACING_FRONT,
                    receivedAtNs = SystemClock.elapsedRealtimeNanos(),
                )
                if (!accepted) {
                    trackerDrops++
                    if (trackerDrops == 1L || trackerDrops % 30 == 0L) {
                        log("hand tracker rejected a frame ($trackerDrops in a row, ready=${tracker.isReady})")
                    }
                    if (trackerDrops >= TRACKER_DROPS_BEFORE_RECOVERY) {
                        trackerDrops = 0
                        // Frames are arriving but the detector will never see them: this is exactly
                        // the "hand is frozen but the camera is fine" case, so recover explicitly
                        // instead of logging forever.
                        machine.onTrackerFailure(now, "the hand tracker rejected every frame")
                        executeLifecycleCommands()
                        publishLifecycle()
                    }
                } else {
                    trackerDrops = 0
                }
            }
            TrackingLifecycle.FrameSink.CHECKERBOARD -> handleCalibrationFrame(image, captureNs)
            // Preparation/processing/recovery handovers drop the frame but keep the liveness clock.
            TrackingLifecycle.FrameSink.NONE -> Unit
        }
    }

    private fun noteDetectorAlive(now: Long) {
        machine.onObservation(now)
        machine.onUiDispatch(now)
        _state.update { it.copy(lastDetectionAtMs = now) }
    }

    private fun handlePrimaryObservation(observation: HandObservation, latencyNs: Long) {
        // A result for a frame that was consumed before a mode switch must not enter the pipeline:
        // pairing pre-calibration data with live phone data is what made the 3D hand jump or stall.
        if (!machine.mayFeedTracker) return
        trackerFailureStreak = 0
        detectionLatency.add(latencyNs / 1e6)
        noteDetectorAlive(nowMs())
        _state.update { it.copy(primaryObservation = observation, detections = it.detections + 1) }
        val nowNs = SystemClock.elapsedRealtimeNanos()
        when (val event = pipeline.onPrimary(observation, nowNs)) {
            is ReconstructionPipeline.Event.Reconstructed -> publish(event.output, nowNs)
            is ReconstructionPipeline.Event.Rejected -> {
                _state.update { it.copy(rejectedPairs = it.rejectedPairs + 1, pipelineMessage = event.reason) }
            }
            is ReconstructionPipeline.Event.Waiting -> {
                if (!pipeline.clockSynchronized) {
                    _state.update { it.copy(pipelineMessage = "waiting for the phone's clock synchronisation") }
                }
            }
            is ReconstructionPipeline.Event.Unavailable -> _state.update { it.copy(pipelineMessage = event.reason) }
        }
    }

    private fun handleCalibrationFrame(image: ImageProxy, captureNs: Long) {
        if (!_state.value.openCvReady) return
        val target = settings.current.checkerboardTarget()
        calibrationFrameCounter++
        val observation = detector.detect(
            image = image,
            target = target,
            deviceId = deviceId,
            frameId = calibrationFrameCounter,
            captureTimestampNs = captureNs,
            rotationDegrees = image.imageInfo.rotationDegrees,
        ) ?: return
        calibration.addPrimaryView(observation, SystemClock.elapsedRealtime())
    }

    fun publish(output: ReconstructionPipeline.Output, nowNs: Long) {
        reconstructionMs.add(output.reconstructionMs)
        separationStat.add(output.reconstruction.separationNs / 1e6)
        // In single-device mode there is no second clock: the only honest end-to-end figure is capture to
        // publish on this device, which is exactly what primary.commonTimelineNs gives.
        val endToEndReferenceNs = output.secondary?.commonTimelineNs ?: output.primary.commonTimelineNs
        endToEndMs.add((nowNs - endToEndReferenceNs) / 1e6)
        recorder.offer(output)
        environmentBridge.onReconstruction(output, nowNs)
        _state.update {
            it.copy(
                latest = output,
                environment = environmentBridge.snapshot(),
                reconstructions = it.reconstructions + 1,
                separationMs = output.reconstruction.separationNs / 1e6,
                pipelineMessage = if (output.reconstruction.validCount == 0)
                    "pair accepted but no landmark survived validation" else "",
                recordedFrames = recorder.currentFrameCount,
                recordingState = recorder.currentState,
            )
        }
        // The renderer has fresh data: this is the last stage the watchdog verifies.
        machine.onUiDispatch(nowMs())
    }

    // ------------------------------------------------------------------ virtual environment

    /**
     * The environment is fed by reconstructions. When none arrive (recovering, error, no calibration) it
     * has to be told, otherwise a press made just before the pipeline stalled would stay down forever.
     */
    private fun tickEnvironment() {
        val snapshot = environmentBridge.snapshot() ?: return
        val age = nowMs() - snapshot.atMs
        if (age > ENVIRONMENT_STALE_MS) {
            environmentBridge.onNoReconstruction(nowMs())
            _state.update { it.copy(environment = environmentBridge.snapshot()) }
        }
    }

    /**
     * Commands pressed on the *virtual* control panel. This is what makes the scene the primary interface:
     * a fingertip in mid-air toggles the overlays, resets the scene and clears the selection.
     */
    private fun handleEnvironmentCommand(command: EnvironmentCommand) {
        when (command) {
            EnvironmentCommand.TOGGLE_LANDMARKS -> settings.update { it.copy(showLandmarks = !it.showLandmarks) }
            EnvironmentCommand.TOGGLE_AXES -> settings.update { it.copy(showSceneAxes = !it.showSceneAxes) }
            EnvironmentCommand.TOGGLE_CONFIDENCE -> settings.update { it.copy(showConfidence = !it.showConfidence) }
            EnvironmentCommand.RESET_SCENE -> {
                environmentBridge.reset()
                log("environment: scene reset from the virtual panel")
            }

            EnvironmentCommand.CLEAR_SELECTION -> environmentBridge.environment.select(null)
        }
        log("environment command: ${command.name}")
    }

    // ------------------------------------------------------------------ calibration mode

    /**
     * Enters calibration. The lifecycle hands the frame stream from the tracker to the board detector
     * and keeps the camera binding, the server and the phone link untouched.
     */
    fun enterCalibrationMode() {
        if (!machine.enterCalibration(nowMs())) {
            log("calibration not started: pipeline is ${machine.state} (${machine.message})")
            publishLifecycle()
            return
        }
        executeLifecycleCommands()
        // Nothing local has to be prepared before board capture can start, so the machine moves
        // straight on; a frame is therefore never routed to a consumer that is not collecting.
        machine.calibrationCaptureReady(nowMs())
        executeLifecycleCommands()
        publishLifecycle()
        log("calibration mode: collecting board views")
    }

    /**
     * Leaves calibration. A session that produced a solved calibration is completed, anything else is
     * cancelled — both return to tracking through the verified recovery path, so the hand is known to
     * be live again before the UI claims it is.
     */
    fun exitCalibrationMode() {
        if (!machine.isCalibrating) {
            publishLifecycle()
            log("not calibrating: nothing to stop")
            return
        }
        if (lastSolveSucceeded) {
            machine.finishCalibration(nowMs(), succeeded = true, detail = "calibration session finished")
            log("calibration finished: restoring live tracking")
        } else {
            machine.cancelCalibration(nowMs(), "stopped by the user")
            log("calibration cancelled: restoring live tracking")
        }
        lastSolveSucceeded = false
        executeLifecycleCommands()
        publishLifecycle()
    }

    fun runIntrinsicCalibration(): String? {
        val staged = machine.beginCalibrationProcessing(nowMs())
        executeLifecycleCommands()
        val error = try {
            calibration.runIntrinsicCalibration(
                primaryDeviceId = deviceId,
                primaryCameraLabel = settings.current.primaryConfiguration().label,
                primaryCameraId = camera.cameraId,
                secondaryDeviceId = _state.value.peerDeviceId ?: "secondary",
                secondaryCameraLabel = "secondary",
                nowMs = System.currentTimeMillis(),
            )
        } catch (t: Throwable) {
            Log.e(TAG, "intrinsic calibration crashed", t)
            "intrinsic calibration crashed: ${t.message}"
        }
        completeCalibrationStep(error, staged)
        return error
    }

    fun runStereoCalibration(): String? {
        val staged = machine.beginCalibrationProcessing(nowMs())
        executeLifecycleCommands()
        val error = try {
            calibration.runStereoCalibration(System.currentTimeMillis())
        } catch (t: Throwable) {
            Log.e(TAG, "stereo calibration crashed", t)
            "stereo calibration crashed: ${t.message}"
        }
        completeCalibrationStep(error, staged)
        if (error == null) {
            calibration.state.value.bundle?.let { applyCalibration(it) }
            log("stereo calibration complete: ${calibration.state.value.bundle?.id}")
        }
        return error
    }

    /**
     * Finishes a solve — successful or not. A failed calibration keeps the captured views and the
     * loaded bundle, and the pipeline always returns to a verified state: back to board capture while
     * the session is open, to live tracking when it ends.
     */
    private fun completeCalibrationStep(error: String?, staged: Boolean) {
        lastSolveSucceeded = error == null
        if (staged) {
            // The calibration session is still open: hand the frame stream back to the board
            // detector so the user can keep collecting views after an intrinsics solve.
            machine.finishCalibrationStep(nowMs(), succeeded = error == null, detail = error ?: "solve complete", returnToCapture = true)
        }
        executeLifecycleCommands()
        publishLifecycle()
        log(
            if (error == null) "calibration solved: capture continues, live tracking resumes when the session ends"
            else "calibration failed ($error): capture continues",
        )
    }

    fun activateCalibration(id: String) {
        calibration.activate(id)?.let { applyCalibration(it) }
    }

    // ------------------------------------------------------------------ recording

    fun startRecording(name: String, description: String): String? {
        val bundle = calibrationStorage.active()
        val report = bundle?.let { CalibrationValidator.validateStereo(it) }
        val model = pipeline.clockModel
        val summary = bundle?.let {
            CalibrationSummary(
                calibrationId = it.id,
                qualityGrade = report?.grade?.label ?: "unknown",
                primaryRmsPx = it.primary.rmsReprojectionPx,
                secondaryRmsPx = it.secondary.rmsReprojectionPx,
                stereoRmsPx = it.extrinsics.rmsReprojectionPx,
                baselineMm = it.baselineMm,
                primaryImageWidth = it.primary.imageWidth,
                primaryImageHeight = it.primary.imageHeight,
                secondaryImageWidth = it.secondary.imageWidth,
                secondaryImageHeight = it.secondary.imageHeight,
                primaryCameraLabel = it.primary.cameraLabel,
                secondaryCameraLabel = it.secondary.cameraLabel,
                targetColumns = it.target.columns,
                targetRows = it.target.rows,
                squareSizeMm = it.target.squareSizeMm,
                calibratedAtEpochMs = it.createdAtEpochMs,
                expectedDepthUncertaintyAt500Mm = report?.expectedDepthUncertaintyAt500Mm ?: Double.NaN,
            )
        }
        val clockSummary = model?.let {
            ClockSyncSummary(
                synchronized = true,
                offsetNs = it.offsetNs,
                roundTripNs = it.medianRoundTripNs,
                uncertaintyNs = it.uncertaintyNs,
                sampleCount = it.sampleCount,
                skewPpm = it.skewPpm,
            )
        }
        val err = recorder.start(
            name = name,
            description = description,
            recordingContext = RecordingContext(
                primaryDeviceId = deviceId,
                secondaryDeviceId = _state.value.peerDeviceId ?: "secondary",
                calibration = summary,
                calibrationId = bundle?.id,
                calibrationGrade = report?.grade?.label,
                clockSync = clockSummary,
                filter = settings.current.filterSettings(),
                policy = settings.current.reconstructionPolicy(),
            ),
        )
        _state.update { it.copy(recordingState = recorder.currentState, recordedFrames = recorder.currentFrameCount) }
        return err
    }

    fun pauseRecording() {
        recorder.pause()
        _state.update { it.copy(recordingState = recorder.currentState) }
    }

    fun resumeRecording() {
        recorder.resume()
        _state.update { it.copy(recordingState = recorder.currentState) }
    }

    fun stopRecording(onComplete: (RecordingResult?) -> Unit = {}) {
        scope.launch {
            val result = recorder.stop()
            _state.update {
                it.copy(
                    recordingState = recorder.currentState,
                    recordedFrames = result?.frameCount ?: it.recordedFrames,
                    lastRecording = result,
                )
            }
            onComplete(result)
        }
    }

    fun resetPipeline() {
        pipeline.reset()
        _state.update { it.copy(latest = null, primaryObservation = null, secondaryObservation = null, reconstructions = 0, rejectedPairs = 0) }
        // Clearing the pipeline while tracking must also re-verify it, otherwise a stalled consumer
        // would keep showing an empty (but frozen) view.
        if (machine.running && !machine.isCalibrating) recoverPipeline()
    }

    // ------------------------------------------------------------------ server callbacks

    override fun onClientConnected(deviceId: String, deviceName: String) {
        _state.update {
            it.copy(peerConnected = true, peerDeviceId = deviceId, peerName = deviceName)
        }
        pipeline.secondaryDeviceId = deviceId
        machine.onPeerLinkChanged(true, nowMs())
        publishLifecycle()
        log("phone connected: $deviceName ($deviceId)")
    }

    override fun onClientDisconnected(deviceId: String, reason: String) {
        _state.update {
            it.copy(peerConnected = false, peerStatus = null, pipelineMessage = "phone disconnected: $reason")
        }
        pipeline.setClockModel(deviceId, null)
        clockSynchronizers.remove(deviceId)
        machine.onPeerLinkChanged(false, nowMs())
        publishLifecycle()
        log("phone disconnected: $reason")
    }

    override fun onObservation(deviceId: String, observation: HandObservation, receivedAtNs: Long) {
        _state.update { it.copy(secondaryObservation = observation) }
        when (val event = pipeline.onSecondary(observation, receivedAtNs)) {
            is ReconstructionPipeline.Event.Reconstructed -> publish(event.output, receivedAtNs)
            is ReconstructionPipeline.Event.Rejected -> _state.update {
                it.copy(rejectedPairs = it.rejectedPairs + 1, pipelineMessage = event.reason)
            }
            is ReconstructionPipeline.Event.Unavailable -> _state.update { it.copy(pipelineMessage = event.reason) }
            is ReconstructionPipeline.Event.Waiting -> Unit
        }
    }

    override fun onCalibrationFrame(deviceId: String, observation: CheckerboardObservation) {
        calibration.addSecondaryView(observation, SystemClock.elapsedRealtime())
    }

    override fun onStatus(deviceId: String, status: StatusPacket) {
        _state.update { it.copy(peerStatus = status) }
    }

    override fun onClockSample(deviceId: String, sample: ClockSample) {
        val synchronizer = clockSynchronizers.getOrPut(deviceId) { dev.handtrace.core.sync.ClockSynchronizer() }
        if (!synchronizer.addSample(sample)) return
        val model = synchronizer.estimate(SystemClock.elapsedRealtimeNanos())
        pipeline.setClockModel(deviceId, model)
        _state.update {
            it.copy(
                syncSamples = synchronizer.sampleCount,
                syncOffsetMs = (model?.offsetNs ?: 0L) / 1e6,
                syncRoundTripMs = (model?.medianRoundTripNs ?: 0L) / 1e6,
                syncUncertaintyMs = (model?.uncertaintyNs ?: 0L) / 1e6,
            )
        }
    }

    override fun onDiagnostic(message: String) {
        log(message)
    }

    private val clockSynchronizers = HashMap<String, dev.handtrace.core.sync.ClockSynchronizer>()

    // ------------------------------------------------------------------ diagnostics

    fun performanceLines(): List<String> = listOf(
        "pipeline: ${machine.state} (sink ${machine.frameSink}, ${machine.recoveryCount} recoveries, stage ${machine.describeStage(machine.stage)})",
        "camera frames: ${camera.frameCount} total, last ${camera.frameAgeMs()} ms ago, binding owned=${machine.cameraBound}",
        "hand tracker: ready=${tracker.isReady}, ${tracker.failureCount} consecutive rejections, ${tracker.captureClockRewinds} capture-clock rewinds repaired",
        "camera: %.1f fps".format(_state.value.trackingFps),
        "hand detection: mean %.1f ms / p95 %.1f ms".format(detectionLatency.snapshot().mean, detectionLatency.snapshot().p95),
        "reconstruction: mean %.2f ms / p95 %.2f ms".format(reconstructionMs.snapshot().mean, reconstructionMs.snapshot().p95),
        "pair separation: mean %.1f ms / p95 %.1f ms".format(separationStat.snapshot().mean, separationStat.snapshot().p95),
        "end-to-end (phone capture to display): mean %.1f ms".format(endToEndMs.snapshot().mean),
        "clock sync: %.1f ms offset, %.1f ms RTT, ±%.1f ms bound, %d samples".format(
            _state.value.syncOffsetMs, _state.value.syncRoundTripMs, _state.value.syncUncertaintyMs, _state.value.syncSamples,
        ),
        "reconstructions: ${_state.value.reconstructions}, rejected pairs: ${_state.value.rejectedPairs}",
        "landmarks valid in the last frame: ${_state.value.reconstruction?.validCount ?: 0}/21",
        "model delegate: ${_state.value.modelDelegate}",
        "recording: ${recorder.currentState} (${recorder.currentFrameCount} frames, ${recorder.droppedFrames} dropped while paused)",
    )

    private fun log(message: String) {
        Log.i(TAG, message)
        _state.update { current ->
            val lines = (current.diagnostics + message).takeLast(MAX_DIAGNOSTICS)
            current.copy(diagnostics = lines)
        }
    }

    private fun localAddress(): String {
        return try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            var best: String? = null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (address in iface.inetAddresses) {
                    if (!address.isLoopbackAddress && address is java.net.Inet4Address) {
                        best = address.hostAddress
                    }
                }
            }
            best ?: "0.0.0.0"
        } catch (t: Throwable) {
            "0.0.0.0"
        }
    }

    companion object {
        private const val TAG = "MasterController"
        private const val MAX_DIAGNOSTICS = 200

        /** A snapshot older than this means the environment is being fed from nothing: release it. */
        private const val ENVIRONMENT_STALE_MS = 400L

        /** Health-check cadence of the lifecycle watchdog. */
        private const val WATCHDOG_INTERVAL_MS = 100L

        /** Bounded command rounds: a failing command can enqueue one repair, not an infinite chain. */
        private const val MAX_COMMAND_ROUNDS = 3

        /** Consecutive tracker errors before the lifecycle rebuilds the landmarker. */
        private const val TRACKER_FAILURES_BEFORE_RECOVERY = 3

        /** Consecutive frames the tracker refused before the lifecycle intervenes (~1 s at 30 fps). */
        private const val TRACKER_DROPS_BEFORE_RECOVERY = 30L
    }
}
