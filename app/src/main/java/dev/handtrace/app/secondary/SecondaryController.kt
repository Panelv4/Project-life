package dev.handtrace.app.secondary

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageProxy
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import dev.handtrace.app.camera.CameraController
import dev.handtrace.app.camera.FrameTimestamps
import dev.handtrace.app.calibration.CheckerboardDetector
import dev.handtrace.app.calibration.OpenCvBootstrap
import dev.handtrace.app.core.AppSettings
import dev.handtrace.app.networking.SecondaryClient
import dev.handtrace.app.tracking.MediaPipeHandTracker
import dev.handtrace.core.diagnostics.FpsCounter
import dev.handtrace.core.lifecycle.TrackingLifecycle
import dev.handtrace.core.diagnostics.RollingStat
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.protocol.CalibrationCommandPacket
import dev.handtrace.core.sync.ClockModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * SECONDARY-role orchestration: capture, on-device hand tracking, transmission, plus optional
 * checkerboard detection for calibration. Video is never streamed — only landmark observations
 * (about 1 kB per frame).
 */
class SecondaryController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val settings: AppSettings,
    private val scope: CoroutineScope,
    val deviceId: String,
    val deviceName: String,
    private val appVersion: String,
    private val androidVersion: String,
) : SecondaryClient.Listener {

    data class State(
        val lifecycle: TrackingLifecycle.Snapshot? = null,
        val transitions: List<TrackingLifecycle.Transition> = emptyList(),
        val lastDetectionAtMs: Long = 0L,
        val cameraRunning: Boolean = false,
        val cameraError: String? = null,
        val cameraLabel: String = "",
        val hostConfigured: String = "",
        val connected: Boolean = false,
        val serverName: String = "",
        val synced: Boolean = false,
        val syncSamples: Int = 0,
        val syncOffsetMs: Double = Double.NaN,
        val syncRoundTripMs: Double = Double.NaN,
        val syncUncertaintyMs: Double = Double.NaN,
        val captureFps: Double = 0.0,
        val transmissionFps: Double = 0.0,
        val framesSent: Long = 0,
        val framesDetected: Long = 0,
        val handDetected: Boolean = false,
        val meanConfidence: Double = 0.0,
        val lastObservation: HandObservation? = null,
        val bytesPerSecond: Double = 0.0,
        val boardsDetected: Int = 0,
        val lastDetectionInfo: String = "",
        val diagnostics: List<String> = emptyList(),
        val modelDelegate: String = "",
        val trackingLatencyMs: Double = Double.NaN,
    ) {
        /** Derived from the lifecycle, never set directly. */
        val calibrationMode: Boolean get() = lifecycle?.state?.let { state ->
            state == TrackingLifecycle.TrackingState.CALIBRATION_PREPARATION ||
                state == TrackingLifecycle.TrackingState.CALIBRATION_CAPTURE ||
                state == TrackingLifecycle.TrackingState.CALIBRATION_PROCESSING ||
                state == TrackingLifecycle.TrackingState.CALIBRATION_COMPLETE
        } ?: false

        val stalledStage: TrackingLifecycle.RecoveryStage?
            get() {
                val snapshot = lifecycle ?: return null
                val unhealthy = snapshot.state == TrackingLifecycle.TrackingState.ERROR ||
                    snapshot.state == TrackingLifecycle.TrackingState.TRACKING_RECOVERY
                return if (unhealthy && snapshot.stage != TrackingLifecycle.RecoveryStage.NONE) snapshot.stage else null
            }

        val stateLabel: String
            get() = lifecycle?.state?.name?.replace('_', ' ')?.lowercase() ?: "idle"
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val camera = CameraController(context, lifecycleOwner)
    private val tracker = MediaPipeHandTracker(context)
    private var client: SecondaryClient? = null
    private var previewView: PreviewView? = null
    private val detector = CheckerboardDetector()
    private val captureFps = FpsCounter()
    private val transmissionFps = FpsCounter()
    private val latency = RollingStat(120)
    private var statusJob: Job? = null
    private var watchdog: Job? = null
    private var calibrationFrameId = 0L
    private var lastStatusSentNs = 0L
    private var trackerDrops = 0L
    private var trackerFailureStreak = 0
    private var executingCommands = false

    private val machine = TrackingLifecycle()

    private val frameListener = object : CameraController.FrameListener {
        override fun onImageAvailable(image: ImageProxy) = handleFrame(image)
    }

    // ------------------------------------------------------------------ lifecycle ownership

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

    fun attachPreview(view: PreviewView) {
        previewView = view
        // Re-points the surface only: the analysis session and the landmarker keep running, so
        // leaving and re-entering the capture screen cannot starve the tracker of frames.
        camera.attachPreview(view)
    }

    fun start() {
        if (machine.running) {
            log("start() ignored: the secondary pipeline is already running")
            return
        }
        configureTracker()
        OpenCvBootstrap.initialize()
        machine.start(nowMs())
        executeLifecycleCommands()
        startWatchdog()
        publishLifecycle()
        startStatusLoop()
        val host = settings.current.lastServerHost
        if (host.isNotBlank()) connect(host)
        log("pipeline started: ${machine.state} (sink ${machine.frameSink})")
    }

    fun stop() {
        watchdog?.cancel()
        watchdog = null
        statusJob?.cancel()
        statusJob = null
        machine.shutdown(nowMs())
        executeLifecycleCommands()
        client?.disconnect()
        client = null
        previewView = null
        _state.update {
            it.copy(
                cameraRunning = false,
                connected = false,
                lastObservation = null,
                lastDetectionInfo = "",
            )
        }
        publishLifecycle()
        log("pipeline stopped: all resources released")
    }

    fun onAppBackground() {
        machine.onSuspend(nowMs())
        publishLifecycle()
    }

    fun onAppForeground() {
        machine.onResume(nowMs())
        publishLifecycle()
        log("foreground: verifying the camera pipeline")
    }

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
        tracker.onObservation = { observation, latencyNs, _ -> handleObservation(observation, latencyNs) }
        tracker.onNoHand = { _, latencyNs ->
            latency.add(latencyNs / 1e6)
            noteDetectorAlive(nowMs())
        }
        tracker.onError = { message ->
            log("tracker: $message")
            val fatal = message.startsWith("detectAsync failed") ||
                message.startsWith("MediaPipe error") ||
                message.contains("could not create")
            if (fatal) {
                trackerFailureStreak++
                if (trackerFailureStreak >= TRACKER_FAILURES_BEFORE_RECOVERY) {
                    trackerFailureStreak = 0
                    machine.onTrackerFailure(nowMs(), message)
                    executeLifecycleCommands()
                    publishLifecycle()
                }
            }
        }
        _state.update { it.copy(modelDelegate = tracker.delegate) }
    }

    private fun startWatchdog() {
        watchdog?.cancel()
        watchdog = scope.launch {
            while (isActive) {
                machine.tick(nowMs())
                executeLifecycleCommands()
                publishLifecycle()
                delay(WATCHDOG_INTERVAL_MS)
            }
        }
    }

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
            calibrationFrameId = 0L
            _state.update { it.copy(boardsDetected = 0, lastDetectionInfo = "capturing board views") }
            true
        }
        TrackingLifecycle.LifecycleCommand.STOP_CALIBRATION_COLLECTION -> true
        // The phone has no peer to notify; the commands are accepted and do nothing.
        TrackingLifecycle.LifecycleCommand.NOTIFY_PEER_CAPTURE,
        TrackingLifecycle.LifecycleCommand.NOTIFY_PEER_IDLE,
        -> true
        TrackingLifecycle.LifecycleCommand.RESET_PIPELINE -> {
            _state.update { it.copy(lastObservation = null, handDetected = false) }
            true
        }
    }

    private fun startTracker(): Boolean {
        tracker.close()
        val started = tracker.start(settings.current.numHands)
        _state.update { it.copy(modelDelegate = if (started) tracker.delegate else "unavailable") }
        if (!started) log("hand landmarker could not be started")
        return started
    }

    private fun bindCamera(): Boolean {
        val configuration = settings.current.secondaryConfiguration()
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

    private fun publishLifecycle(now: Long = nowMs()) {
        val snapshot = machine.snapshot(now)
        val history = machine.history
        _state.update { current ->
            current.copy(
                lifecycle = snapshot,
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

    fun connect(host: String) {
        val trimmed = host.trim()
        if (trimmed.isBlank()) {
            log("enter the tablet's IP address")
            return
        }
        settings.update { it.copy(lastServerHost = trimmed) }
        client?.disconnect()
        val newClient = SecondaryClient(
            deviceId = deviceId,
            deviceName = deviceName,
            appVersion = appVersion,
            androidVersion = androidVersion,
            cameraLabel = settings.current.secondaryConfiguration().label,
            imageWidth = settings.current.targetWidth,
            imageHeight = settings.current.targetHeight,
        ).also { it.listener = this }
        client = newClient
        newClient.connect(trimmed, settings.current.serverPort)
        _state.update { it.copy(hostConfigured = trimmed) }
        log("connecting to $trimmed:${settings.current.serverPort}")
    }

    fun disconnect() {
        client?.disconnect()
        _state.update { it.copy(connected = false, synced = false) }
    }

    private fun startStatusLoop() {
        statusJob?.cancel()
        statusJob = scope.launch {
            while (true) {
                delay(1000)
                val client = this@SecondaryController.client ?: continue
                if (!client.isConnected) continue
                val now = SystemClock.elapsedRealtimeNanos()
                val bytes = if (lastStatusSentNs > 0) {
                    (now - lastStatusSentNs) / 1e9
                } else {
                    1.0
                }
                lastStatusSentNs = now
                client.sendStatus(
                    captureFps = captureFps.rate,
                    transmissionFps = transmissionFps.rate,
                    lastFrameId = _state.value.lastObservation?.frameId ?: 0L,
                    handDetected = _state.value.handDetected,
                    meanConfidence = _state.value.meanConfidence,
                    processingLatencyMs = latency.snapshot().mean,
                    bytesPerSecond = _state.value.bytesPerSecond,
                    droppedFrames = 0L,
                    note = if (_state.value.calibrationMode) "calibration" else "",
                )
            }
        }
    }

    // ------------------------------------------------------------------ frames

    private fun handleFrame(image: ImageProxy) {
        val now = nowMs()
        machine.onFrame(now)
        val (captureNs, source) = FrameTimestamps.captureTimestamp(image)
        val nowNs = SystemClock.elapsedRealtimeNanos()
        captureFps.tick(nowNs)
        _state.update { it.copy(captureFps = captureFps.rate) }

        when (machine.frameSink) {
            TrackingLifecycle.FrameSink.CHECKERBOARD -> {
                calibrationFrameId++
                val observation = detector.detect(
                    image = image,
                    target = settings.current.checkerboardTarget(),
                    deviceId = deviceId,
                    frameId = calibrationFrameId,
                    captureTimestampNs = captureNs,
                    rotationDegrees = image.imageInfo.rotationDegrees,
                )
                if (observation != null) {
                    val sent = client?.sendCalibrationFrame(observation) == true
                    _state.update {
                        it.copy(
                            boardsDetected = it.boardsDetected + 1,
                            lastDetectionInfo = if (sent) {
                                "board detected (${observation.cornerCount} corners) and sent"
                            } else {
                                "board detected but not connected"
                            },
                        )
                    }
                    machine.onObservation(now)
                    machine.onUiDispatch(now)
                }
            }
            TrackingLifecycle.FrameSink.TRACKER -> {
                val configuration = camera.configuration ?: settings.current.secondaryConfiguration()
                val accepted = tracker.submitFrame(
                    image = image,
                    captureTimestampNs = captureNs,
                    timestampSource = source,
                    rotationDegrees = image.imageInfo.rotationDegrees,
                    isFrontFacing = configuration.lensFacing == CameraSelector.LENS_FACING_FRONT,
                    receivedAtNs = nowNs,
                )
                if (accepted) {
                    trackerDrops = 0
                } else {
                    trackerDrops++
                    if (trackerDrops == 1L || trackerDrops % 30 == 0L) {
                        log("hand tracker rejected a frame ($trackerDrops in a row, ready=${tracker.isReady})")
                    }
                    if (trackerDrops >= TRACKER_DROPS_BEFORE_RECOVERY) {
                        trackerDrops = 0
                        machine.onTrackerFailure(now, "the hand tracker rejected every frame")
                        executeLifecycleCommands()
                        publishLifecycle()
                    }
                }
            }
            TrackingLifecycle.FrameSink.NONE -> Unit
        }
    }

    private fun noteDetectorAlive(now: Long) {
        machine.onObservation(now)
        machine.onUiDispatch(now)
        _state.update { it.copy(lastDetectionAtMs = now) }
    }

    private fun handleObservation(observation: HandObservation, latencyNs: Long) {
        if (!machine.mayFeedTracker) return
        trackerFailureStreak = 0
        latency.add(latencyNs / 1e6)
        transmissionFps.tick(SystemClock.elapsedRealtimeNanos())
        noteDetectorAlive(nowMs())
        val meanConfidence = if (observation.landmarks.isEmpty()) 0.0 else observation.landmarks.sumOf { it.confidence } / observation.landmarks.size
        val sent = client?.sendObservation(observation) == true
        _state.update {
            it.copy(
                lastObservation = observation,
                handDetected = observation.landmarks.isNotEmpty(),
                meanConfidence = meanConfidence,
                framesDetected = it.framesDetected + 1,
                framesSent = it.framesSent + if (sent) 1 else 0,
                transmissionFps = transmissionFps.rate,
                trackingLatencyMs = latency.snapshot().mean,
                bytesPerSecond = if (sent) observation.landmarks.size * 24.0 * transmissionFps.rate else it.bytesPerSecond,
            )
        }
    }

    // ------------------------------------------------------------------ calibration mode

    /**
     * Tablet-requested calibration toggle. Routed through the lifecycle so the frame stream is handed
     * between the tracker and the board detector exactly once, and so leaving calibration always
     * returns through verified recovery instead of merely clearing a flag.
     */
    fun setCalibrationMode(active: Boolean) {
        if (active) {
            if (!machine.enterCalibration(nowMs())) {
                log("calibration not started: pipeline is ${machine.state}")
                return
            }
            executeLifecycleCommands()
            machine.calibrationCaptureReady(nowMs())
            executeLifecycleCommands()
            log("calibration mode: showing the board to the phone camera")
        } else {
            machine.cancelCalibration(nowMs(), "tablet stopped capturing")
            executeLifecycleCommands()
            log("calibration mode off")
        }
        publishLifecycle()
    }

    // ------------------------------------------------------------------ client callbacks

    override fun onConnected(serverName: String) {
        _state.update { it.copy(connected = true, serverName = serverName) }
        log("connected to $serverName")
    }

    override fun onDisconnected(reason: String, willRetry: Boolean) {
        _state.update { it.copy(connected = false, synced = false) }
        log("disconnected: $reason${if (willRetry) " (retrying)" else ""}")
    }

    override fun onClockModel(model: ClockModel?) {
        _state.update {
            it.copy(
                synced = model != null,
                syncSamples = model?.sampleCount ?: 0,
                syncOffsetMs = (model?.offsetNs ?: 0L) / 1e6,
                syncRoundTripMs = (model?.medianRoundTripNs ?: 0L) / 1e6,
                syncUncertaintyMs = (model?.uncertaintyNs ?: 0L) / 1e6,
            )
        }
    }

    override fun onCalibrationCommand(command: CalibrationCommandPacket) {
        when (command.command) {
            "capture" -> setCalibrationMode(true)
            "idle" -> setCalibrationMode(false)
            else -> log("calibration command: ${command.command}")
        }
    }

    override fun onDiagnostic(message: String) {
        log(message)
    }

    override fun onTransmissionStats(bytesPerSecond: Double, queue: Int) {
        _state.update { it.copy(bytesPerSecond = bytesPerSecond) }
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        _state.update {
            val lines = (it.diagnostics + message).takeLast(MAX_DIAGNOSTICS)
            it.copy(diagnostics = lines)
        }
    }

    companion object {
        private const val TAG = "SecondaryController"
        private const val MAX_DIAGNOSTICS = 120
        private const val WATCHDOG_INTERVAL_MS = 100L
        private const val MAX_COMMAND_ROUNDS = 3
        private const val TRACKER_FAILURES_BEFORE_RECOVERY = 3
        private const val TRACKER_DROPS_BEFORE_RECOVERY = 30L
    }
}
