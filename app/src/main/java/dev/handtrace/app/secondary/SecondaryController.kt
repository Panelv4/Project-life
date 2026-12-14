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
        val calibrationMode: Boolean = false,
        val boardsDetected: Int = 0,
        val lastDetectionInfo: String = "",
        val diagnostics: List<String> = emptyList(),
        val modelDelegate: String = "",
        val trackingLatencyMs: Double = Double.NaN,
    )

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
    private var calibrationFrameId = 0L
    private var lastStatusSentNs = 0L

    // ------------------------------------------------------------------ lifecycle

    fun attachPreview(view: PreviewView) {
        previewView = view
        if (_state.value.cameraRunning) bindCamera()
    }

    fun start() {
        tracker.deviceId = deviceId
        tracker.onObservation = { observation, latencyNs, _ -> handleObservation(observation, latencyNs) }
        tracker.onError = { message -> log("tracker: $message") }
        val started = tracker.start(settings.current.numHands)
        _state.update { it.copy(modelDelegate = if (started) tracker.delegate else "unavailable") }
        if (!started) log("hand landmarker could not be started")
        OpenCvBootstrap.initialize()
        bindCamera()
        startStatusLoop()
        val host = settings.current.lastServerHost
        if (host.isNotBlank()) connect(host)
    }

    fun stop() {
        statusJob?.cancel()
        statusJob = null
        camera.unbind()
        client?.disconnect()
        client = null
        tracker.close()
        _state.update { it.copy(cameraRunning = false, connected = false) }
    }

    private fun bindCamera() {
        val view = previewView ?: return
        camera.bind(
            previewView = view,
            configuration = settings.current.secondaryConfiguration(),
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
                cameraLabel = "${settings.current.secondaryConfiguration().label} ${camera.cameraId}",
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
        val (captureNs, source) = FrameTimestamps.captureTimestamp(image)
        val nowNs = SystemClock.elapsedRealtimeNanos()
        captureFps.tick(nowNs)
        _state.update { it.copy(captureFps = captureFps.rate) }

        if (_state.value.calibrationMode) {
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
            }
            return
        }

        val config = camera.configuration ?: settings.current.secondaryConfiguration()
        tracker.submitFrame(
            image = image,
            captureTimestampNs = captureNs,
            timestampSource = source,
            rotationDegrees = image.imageInfo.rotationDegrees,
            isFrontFacing = config.lensFacing == CameraSelector.LENS_FACING_FRONT,
            receivedAtNs = nowNs,
        )
    }

    private fun handleObservation(observation: HandObservation, latencyNs: Long) {
        latency.add(latencyNs / 1e6)
        transmissionFps.tick(SystemClock.elapsedRealtimeNanos())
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

    fun setCalibrationMode(active: Boolean) {
        _state.update { it.copy(calibrationMode = active, boardsDetected = 0) }
        log(if (active) "calibration mode: showing the board to the phone camera" else "calibration mode off")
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
    }
}
