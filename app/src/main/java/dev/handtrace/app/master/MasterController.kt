package dev.handtrace.app.master

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import dev.handtrace.app.camera.CameraController
import dev.handtrace.app.camera.FrameTimestamps
import dev.handtrace.app.calibration.CalibrationStorage
import dev.handtrace.app.calibration.CheckerboardDetector
import dev.handtrace.app.calibration.OpenCvBootstrap
import dev.handtrace.app.core.AppSettings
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
import dev.handtrace.core.diagnostics.RollingStat
import dev.handtrace.core.filter.FilteredReconstruction
import dev.handtrace.core.kinematics.FrameMotion
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.HandReconstruction
import dev.handtrace.core.model.JointAngle
import dev.handtrace.core.protocol.StatusPacket
import dev.handtrace.core.recording.CalibrationSummary
import dev.handtrace.core.recording.ClockSyncSummary
import dev.handtrace.core.sync.ClockSample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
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
        val mode: Mode = Mode.IDLE,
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

    // ------------------------------------------------------------------ lifecycle

    fun attachPreview(view: PreviewView) {
        previewView = view
        if (_state.value.mode != Mode.IDLE) {
            bindCamera()
        }
    }

    fun start() {
        if (_state.value.mode != Mode.IDLE) return
        applySettings()
        loadActiveCalibration()
        tracker.deviceId = deviceId
        tracker.onObservation = { observation, latencyNs, _ -> handlePrimaryObservation(observation, latencyNs) }
        tracker.onError = { message -> log("tracker: $message") }
        tracker.onNoHand = { _, latencyNs -> detectionLatency.add(latencyNs / 1e6) }
        _state.update { it.copy(modelDelegate = "") }
        val started = tracker.start(settings.current.numHands)
        _state.update { it.copy(modelDelegate = if (started) tracker.delegate else "unavailable") }
        if (!started) log("MediaPipe hand landmarker could not be started")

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
            _state.update {
                it.copy(
                    serverRunning = true,
                    serverError = null,
                    bindAddress = "${localAddress()}:$port",
                    mode = Mode.TRACKING,
                )
            }
            log("server listening on ${localAddress()}:$port")
        }
        bindCamera()
        _state.update { it.copy(mode = Mode.TRACKING) }
    }

    fun stop() {
        camera.unbind()
        server?.stop()
        server = null
        tracker.close()
        if (recorder.isActive) scope.launch { recorder.stop() }
        _state.update { it.copy(mode = Mode.IDLE, cameraRunning = false, serverRunning = false, peerConnected = false) }
    }

    private fun bindCamera() {
        val view = previewView ?: return
        camera.bind(
            previewView = view,
            configuration = settings.current.primaryConfiguration(),
            listener = object : CameraController.FrameListener {
                override fun onImageAvailable(image: ImageProxy) = handleFrame(image)
            },
            onError = { message ->
                _state.update { it.copy(cameraError = message) }
                log("camera: $message")
            },
        )
        _state.update {
            it.copy(
                cameraRunning = true,
                cameraLabel = "${settings.current.primaryConfiguration().label} ${camera.cameraId}",
            )
        }
    }

    fun applySettings() {
        pipeline.setPairingPolicy(settings.current.pairingPolicy())
        pipeline.setReconstructionPolicy(settings.current.reconstructionPolicy())
        pipeline.setFilterSettings(settings.current.filterSettings())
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
        val (captureNs, source) = FrameTimestamps.captureTimestamp(image)
        val nowNs = SystemClock.elapsedRealtimeNanos()
        cameraFps.tick(nowNs)
        _state.update { it.copy(trackingFps = cameraFps.rate) }

        when (_state.value.mode) {
            Mode.CALIBRATION -> handleCalibrationFrame(image, captureNs)
            Mode.TRACKING, Mode.IDLE -> {
                val config = camera.configuration ?: settings.current.primaryConfiguration()
                val accepted = tracker.submitFrame(
                    image = image,
                    captureTimestampNs = captureNs,
                    timestampSource = source,
                    rotationDegrees = image.imageInfo.rotationDegrees,
                    isFrontFacing = config.lensFacing == androidx.camera.core.CameraSelector.LENS_FACING_FRONT,
                    receivedAtNs = nowNs,
                )
                if (!accepted) log("frame dropped: landmarker not ready")
            }
        }
    }

    private fun handlePrimaryObservation(observation: HandObservation, latencyNs: Long) {
        detectionLatency.add(latencyNs / 1e6)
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
        endToEndMs.add((nowNs - output.secondary.commonTimelineNs) / 1e6)
        recorder.offer(output)
        _state.update {
            it.copy(
                latest = output,
                reconstructions = it.reconstructions + 1,
                separationMs = output.reconstruction.separationNs / 1e6,
                pipelineMessage = if (output.reconstruction.validCount == 0)
                    "pair accepted but no landmark survived validation" else "",
                recordedFrames = recorder.currentFrameCount,
                recordingState = recorder.currentState,
            )
        }
    }

    // ------------------------------------------------------------------ calibration mode

    fun enterCalibrationMode() {
        _state.update { it.copy(mode = Mode.CALIBRATION) }
        calibration.startCollecting(settings.current.checkerboardTarget())
        server?.sendCalibrationCommand(
            toDeviceId = _state.value.peerDeviceId ?: "",
            command = "capture",
            targetColumns = settings.current.targetColumns,
            targetRows = settings.current.targetRows,
            squareSizeMm = settings.current.squareSizeMm,
        )
        log("calibration mode: collecting board views")
    }

    fun exitCalibrationMode() {
        _state.update { it.copy(mode = Mode.TRACKING) }
        calibration.stopCollecting()
        server?.sendCalibrationCommand(
            toDeviceId = _state.value.peerDeviceId ?: "",
            command = "idle",
            targetColumns = settings.current.targetColumns,
            targetRows = settings.current.targetRows,
            squareSizeMm = settings.current.squareSizeMm,
        )
    }

    fun runIntrinsicCalibration(): String? = calibration.runIntrinsicCalibration(
        primaryDeviceId = deviceId,
        primaryCameraLabel = settings.current.primaryConfiguration().label,
        primaryCameraId = camera.cameraId,
        secondaryDeviceId = _state.value.peerDeviceId ?: "secondary",
        secondaryCameraLabel = "secondary",
        nowMs = System.currentTimeMillis(),
    )

    fun runStereoCalibration(): String? {
        val error = calibration.runStereoCalibration(System.currentTimeMillis())
        if (error == null) {
            calibration.state.value.bundle?.let { applyCalibration(it) }
            log("stereo calibration complete: ${calibration.state.value.bundle?.id}")
        }
        return error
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
        _state.update { it.copy(latest = null, reconstructions = 0, rejectedPairs = 0) }
    }

    // ------------------------------------------------------------------ server callbacks

    override fun onClientConnected(deviceId: String, deviceName: String) {
        _state.update {
            it.copy(peerConnected = true, peerDeviceId = deviceId, peerName = deviceName)
        }
        pipeline.secondaryDeviceId = deviceId
        log("phone connected: $deviceName ($deviceId)")
    }

    override fun onClientDisconnected(deviceId: String, reason: String) {
        _state.update {
            it.copy(peerConnected = false, peerStatus = null, pipelineMessage = "phone disconnected: $reason")
        }
        pipeline.setClockModel(deviceId, null)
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
    }
}
