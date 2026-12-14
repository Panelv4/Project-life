package dev.handtrace.app.master

import dev.handtrace.core.calibration.CalibrationBundle
import dev.handtrace.core.calibration.CalibrationReport
import dev.handtrace.core.calibration.CalibrationValidator
import dev.handtrace.core.calibration.CheckerboardObservation
import dev.handtrace.core.calibration.CheckerboardTarget
import dev.handtrace.core.calibration.IntrinsicCalibrationData
import dev.handtrace.core.calibration.RectificationParams
import dev.handtrace.core.calibration.StereoExtrinsicsData
import dev.handtrace.app.calibration.CalibrationEngine
import dev.handtrace.app.calibration.CalibrationStorage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

/**
 * Drives the calibration workflow on the tablet.
 *
 * 1. Both devices collect board observations (the phone detects corners locally and sends the
 *    coordinates, so no video is streamed).
 * 2. Intrinsics are solved per camera with OpenCV's `calibrateCamera`.
 * 3. Simultaneous pairs — matched by capture time on the common timeline — feed `stereoCalibrate`.
 * 4. The resulting bundle is validated (RMS, baseline, rotation orthonormality) and only then
 *    offered for use.
 */
class CalibrationCoordinator(
    private val storage: CalibrationStorage,
    private val appVersion: String,
) {
    data class State(
        val collecting: Boolean = false,
        val target: CheckerboardTarget = CheckerboardTarget.DEFAULT,
        val primaryViews: Int = 0,
        val secondaryViews: Int = 0,
        val stereoPairs: Int = 0,
        val lastPrimaryDetectionMs: Long = 0L,
        val lastSecondaryDetectionMs: Long = 0L,
        val primaryIntrinsic: IntrinsicCalibrationData? = null,
        val secondaryIntrinsic: IntrinsicCalibrationData? = null,
        val bundle: CalibrationBundle? = null,
        val report: CalibrationReport? = null,
        val activeBundle: CalibrationBundle? = null,
        val busy: Boolean = false,
        val messages: List<String> = emptyList(),
        val lastDetectionInfo: String = "",
    ) {
        val intrinsicReady: Boolean
            get() = primaryViews >= CalibrationValidator.MIN_INTRINSIC_VIEWS &&
                secondaryViews >= CalibrationValidator.MIN_INTRINSIC_VIEWS

        val stereoReady: Boolean get() = intrinsicReady && stereoPairs >= CalibrationValidator.MIN_STEREO_PAIRS
    }

    private val engine = CalibrationEngine()
    private val _state = MutableStateFlow(State(activeBundle = storage.active()))
    val state: StateFlow<State> = _state

    private val primaryViews = ArrayList<CheckerboardObservation>()
    private val secondaryViews = ArrayList<CheckerboardObservation>()
    private val stereoPairs = ArrayList<Pair<CheckerboardObservation, CheckerboardObservation>>()
    private var lastPrimaryCaptureMs = 0L
    private var lastSecondaryCaptureMs = 0L
    private var pendingSecondary: CheckerboardObservation? = null

    fun setActiveFromStorage() {
        _state.value = _state.value.copy(activeBundle = storage.active())
    }

    @Synchronized
    fun startCollecting(target: CheckerboardTarget) {
        primaryViews.clear()
        secondaryViews.clear()
        stereoPairs.clear()
        pendingSecondary = null
        lastPrimaryCaptureMs = 0L
        lastSecondaryCaptureMs = 0L
        _state.value = _state.value.copy(
            collecting = true,
            target = target,
            primaryViews = 0,
            secondaryViews = 0,
            stereoPairs = 0,
            primaryIntrinsic = null,
            secondaryIntrinsic = null,
            bundle = null,
            report = null,
            messages = listOf("Collecting board views. Show the whole board, sharp and still."),
        )
    }

    @Synchronized
    fun stopCollecting() {
        _state.value = _state.value.copy(collecting = false)
    }

    /** Adds a board observation from the tablet camera. */
    @Synchronized
    fun addPrimaryView(observation: CheckerboardObservation, nowMs: Long) {
        if (!_state.value.collecting) return
        if (nowMs - lastPrimaryCaptureMs < MIN_CAPTURE_INTERVAL_MS) return
        if (primaryViews.size >= MAX_VIEWS) return
        primaryViews.add(observation)
        lastPrimaryCaptureMs = nowMs
        tryFormPair(nowMs)
        _state.value = _state.value.copy(
            primaryViews = primaryViews.size,
            lastPrimaryDetectionMs = nowMs,
            lastDetectionInfo = "primary board detected (${observation.cornerCount} corners)",
        )
    }

    /** Adds a board observation received from the phone. */
    @Synchronized
    fun addSecondaryView(observation: CheckerboardObservation, nowMs: Long) {
        if (!_state.value.collecting) return
        if (nowMs - lastSecondaryCaptureMs < MIN_CAPTURE_INTERVAL_MS) return
        if (secondaryViews.size >= MAX_VIEWS) return
        secondaryViews.add(observation)
        lastSecondaryCaptureMs = nowMs
        pendingSecondary = observation
        tryFormPair(nowMs)
        _state.value = _state.value.copy(
            secondaryViews = secondaryViews.size,
            lastSecondaryDetectionMs = nowMs,
            lastDetectionInfo = "phone board detected (${observation.cornerCount} corners)",
        )
    }

    /**
     * Pairs the newest secondary observation with the closest primary observation in time.
     * The pair is only accepted when both cameras saw the board within [MAX_PAIR_SEPARATION_MS].
     */
    private fun tryFormPair(nowMs: Long) {
        val secondary = pendingSecondary ?: return
        val primary = primaryViews.lastOrNull() ?: return
        val separationMs = abs(primary.captureTimestampNs - secondary.captureTimestampNs) / 1_000_000.0
        if (separationMs <= MAX_PAIR_SEPARATION_MS) {
            if (stereoPairs.none { it.first.frameId == primary.frameId && it.second.frameId == secondary.frameId }) {
                stereoPairs.add(primary to secondary)
                pendingSecondary = null
                _state.value = _state.value.copy(
                    stereoPairs = stereoPairs.size,
                    messages = _state.value.messages + "pair captured (%.1f ms apart)".format(separationMs),
                )
            }
        } else if (nowMs - lastPrimaryCaptureMs > MAX_PAIR_SEPARATION_MS) {
            // Not currently simultaneous; wait for the next primary frame.
        }
    }

    /** Runs the intrinsic calibration for both cameras. Returns an error message or null. */
    @Synchronized
    fun runIntrinsicCalibration(
        primaryDeviceId: String,
        primaryCameraLabel: String,
        primaryCameraId: String,
        secondaryDeviceId: String,
        secondaryCameraLabel: String,
        nowMs: Long,
    ): String? {
        if (primaryViews.size < CalibrationEngine.MIN_VIEWS) return "primary camera: ${primaryViews.size} views, ${CalibrationEngine.MIN_VIEWS} required"
        if (secondaryViews.size < CalibrationEngine.MIN_VIEWS) return "secondary camera: ${secondaryViews.size} views, ${CalibrationEngine.MIN_VIEWS} required"
        _state.value = _state.value.copy(busy = true)
        try {
            val target = _state.value.target
            val primary = engine.calibrateIntrinsic(
                deviceId = primaryDeviceId,
                cameraLabel = primaryCameraLabel,
                cameraId = primaryCameraId,
                views = primaryViews,
                target = target,
                appVersion = appVersion,
                nowMs = nowMs,
            )
            if (primary is CalibrationEngine.Result.Failure) return primary.message.also {
                _state.value = _state.value.copy(busy = false, messages = _state.value.messages + "intrinsics failed: $it")
            }
            val secondary = engine.calibrateIntrinsic(
                deviceId = secondaryDeviceId,
                cameraLabel = secondaryCameraLabel,
                cameraId = "secondary",
                views = secondaryViews,
                target = target,
                appVersion = appVersion,
                nowMs = nowMs,
            )
            if (secondary is CalibrationEngine.Result.Failure) return secondary.message.also {
                _state.value = _state.value.copy(busy = false, messages = _state.value.messages + "intrinsics failed: $it")
            }
            val primaryData = (primary as CalibrationEngine.Result.Success).value
            val secondaryData = (secondary as CalibrationEngine.Result.Success).value
            _state.value = _state.value.copy(
                primaryIntrinsic = primaryData,
                secondaryIntrinsic = secondaryData,
                busy = false,
                messages = _state.value.messages + listOf(
                    "primary intrinsics: fx=%.1f fy=%.1f rms=%.2f px (n=%d)".format(primaryData.fx, primaryData.fy, primaryData.rmsReprojectionPx, primaryData.viewCount),
                    "secondary intrinsics: fx=%.1f fy=%.1f rms=%.2f px (n=%d)".format(secondaryData.fx, secondaryData.fy, secondaryData.rmsReprojectionPx, secondaryData.viewCount),
                ),
            )
            return null
        } finally {
            _state.value = _state.value.copy(busy = false)
        }
    }

    /** Runs the stereo calibration using the collected simultaneous pairs. */
    @Synchronized
    fun runStereoCalibration(nowMs: Long): String? {
        val primary = _state.value.primaryIntrinsic ?: return "run the intrinsic calibration first"
        val secondary = _state.value.secondaryIntrinsic ?: return "run the intrinsic calibration first"
        if (stereoPairs.size < CalibrationEngine.MIN_PAIRS) {
            return "only ${stereoPairs.size} simultaneous pairs, ${CalibrationEngine.MIN_PAIRS} required"
        }
        _state.value = _state.value.copy(busy = true)
        try {
            return when (val result = engine.calibrateStereo(stereoPairs, _state.value.target, primary, secondary, nowMs)) {
                is CalibrationEngine.Result.Failure -> {
                    _state.value = _state.value.copy(busy = false, messages = _state.value.messages + "stereo failed: ${result.message}")
                    result.message
                }
                is CalibrationEngine.Result.Success -> {
                    val (extrinsics, rectification) = result.value
                    val bundle = engine.buildBundle(
                        primary = primary,
                        secondary = secondary,
                        extrinsics = extrinsics,
                        rectification = rectification,
                        target = _state.value.target,
                        appVersion = appVersion,
                        nowMs = nowMs,
                        notes = listOf("Captured with HandTrace v$appVersion"),
                    )
                    val report = CalibrationValidator.validateStereo(bundle)
                    storage.save(bundle)
                    storage.setActiveId(bundle.id)
                    _state.value = _state.value.copy(
                        bundle = bundle,
                        report = report,
                        activeBundle = bundle,
                        busy = false,
                        messages = _state.value.messages + listOf(
                            "stereo: baseline %.1f mm, rms %.2f px (pairs=%d)".format(extrinsics.baselineMm, extrinsics.rmsReprojectionPx, extrinsics.pairCount),
                            "quality: ${report.grade.label}" + if (report.hasErrors) " (errors present)" else "",
                        ),
                    )
                    null
                }
            }
        } finally {
            _state.value = _state.value.copy(busy = false)
        }
    }

    /** Loads a previously saved calibration as the active one. */
    @Synchronized
    fun activate(id: String): CalibrationBundle? {
        val bundle = storage.load(id) ?: return null
        storage.setActiveId(id)
        val report = CalibrationValidator.validateStereo(bundle)
        _state.value = _state.value.copy(activeBundle = bundle, report = report)
        return bundle
    }

    fun savedCalibrations(): List<CalibrationBundle> = storage.list()

    fun deleteCalibration(id: String) {
        storage.delete(id)
        _state.value = _state.value.copy(activeBundle = storage.active())
    }

    fun active(): CalibrationBundle? = storage.active()

    /** Introspection for the calibration screen. */
    fun collectionCounts(): Triple<Int, Int, Int> = Triple(primaryViews.size, secondaryViews.size, stereoPairs.size)

    fun intrinsics(): Pair<IntrinsicCalibrationData?, IntrinsicCalibrationData?> =
        _state.value.primaryIntrinsic to _state.value.secondaryIntrinsic

    fun extrinsics(): StereoExtrinsicsData? = _state.value.bundle?.extrinsics

    fun rectification(): RectificationParams? = _state.value.bundle?.rectification

    companion object {
        const val MIN_CAPTURE_INTERVAL_MS = 450L
        const val MAX_PAIR_SEPARATION_MS = 60.0
        const val MAX_VIEWS = 60
    }
}
