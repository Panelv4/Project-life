package dev.handtrace.app.reconstruction

import dev.handtrace.core.calibration.CalibrationBundle
import dev.handtrace.core.calibration.StereoGeometry
import dev.handtrace.core.filter.FilterSettings
import dev.handtrace.core.filter.FilteredReconstruction
import dev.handtrace.core.filter.HandMotionFilter
import dev.handtrace.core.kinematics.FrameMotion
import dev.handtrace.core.kinematics.JointAngleCalculator
import dev.handtrace.core.kinematics.MotionAnalyzer
import dev.handtrace.core.matching.PairOutcome
import dev.handtrace.core.matching.PairingPolicy
import dev.handtrace.core.matching.StereoPairer
import dev.handtrace.core.geometry.CameraModel
import dev.handtrace.core.model.CorrectedObservation
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.HandReconstruction
import dev.handtrace.core.model.JointAngle
import dev.handtrace.core.reconstruction.MonocularPolicy
import dev.handtrace.core.reconstruction.MonocularReconstructor
import dev.handtrace.core.reconstruction.ReconstructionPolicy
import dev.handtrace.core.reconstruction.StereoReconstructor
import dev.handtrace.core.sync.ClockModel
import dev.handtrace.core.sync.CommonTimeline

/**
 * Application-level glue between the two cameras, the clock model and the reconstruction engine.
 *
 * The class is deliberately free of Android types so the measurement path stays testable; the
 * controllers only feed it observations and read the emitted results. All state transitions are
 * serialised on the instance monitor, because camera callbacks and network callbacks arrive on
 * different threads.
 */
class ReconstructionPipeline(private val primaryDeviceId: String) {

    sealed interface Event {
        data class Reconstructed(val output: Output) : Event
        data class Waiting(val havePrimary: Boolean, val haveSecondary: Boolean) : Event
        data class Rejected(val reason: String, val separationNs: Long) : Event
        data class Unavailable(val reason: String) : Event
    }

    /** Everything produced for one successful stereo pair. */
    data class Output(
        val reconstruction: HandReconstruction,
        val filtered: FilteredReconstruction,
        val joints: List<JointAngle>,
        val motion: FrameMotion,
        val primary: CorrectedObservation,
        /** Null in single-device (monocular) mode: there is no second view to correct onto a timeline. */
        val secondary: CorrectedObservation?,
        val pairReasons: List<String>,
        val reconstructionMs: Double,
    )

    private val timeline = CommonTimeline()
    private val monocular = MonocularReconstructor()

    /**
     * Single-device mode: one camera, no pairing, no clock model. Off by default so the stereo path keeps
     * its old behaviour and its old guarantees.
     */
    var monocularEnabled: Boolean = false
        private set

    /** Camera intrinsics used by the monocular path; null when neither calibration nor a fallback exists. */
    var monocularCamera: CameraModel? = null
        private set
    private var geometry: StereoGeometry? = null
    private var reconstructor: StereoReconstructor? = null
    private var pairer = StereoPairer(PairingPolicy())

    private val jointCalculator = JointAngleCalculator()
    private val motionAnalyzer = MotionAnalyzer()
    private val filter = HandMotionFilter(FilterSettings())

    var pairingPolicy: PairingPolicy = PairingPolicy()
        private set
    var reconstructionPolicy: ReconstructionPolicy = ReconstructionPolicy.BALANCED
        private set
    var filterSettings: FilterSettings = FilterSettings()
        private set

    var calibration: CalibrationBundle? = null
        private set

    var lastSecondaryObservation: HandObservation? = null
        private set

    var pairedCount: Long = 0L
        private set
    var lastSeparationNs: Long = 0L
        private set

    val isCalibrated: Boolean get() = geometry != null
    val clockSynchronized: Boolean get() = timeline.modelFor(secondaryDeviceId) != null
    val clockModel: ClockModel? get() = timeline.modelFor(secondaryDeviceId)

    var secondaryDeviceId: String = "secondary"

    @Synchronized
    fun setCalibration(bundle: CalibrationBundle?) {
        calibration = bundle
        geometry = bundle?.let { StereoGeometry(it) }
        reconstructor = geometry?.let { StereoReconstructor(it, reconstructionPolicy) }
        pairer = StereoPairer(pairingPolicy)
        motionAnalyzer.reset()
        filter.reset()
        pairedCount = 0
    }

    /**
     * Turns the monocular path on or off. [camera] supplies the intrinsics: without them a pixel cannot be
     * turned into a ray, and the mode reports itself unavailable rather than guessing silently.
     */
    @Synchronized
    fun setMonocular(enabled: Boolean, camera: CameraModel?, policy: MonocularPolicy) {
        monocularEnabled = enabled
        monocularCamera = camera
        monocularPolicy = policy
        monocular.reset()
    }

    var monocularPolicy: MonocularPolicy = MonocularPolicy()
        private set

    @Synchronized
    fun setPairingPolicy(policy: PairingPolicy) {
        pairingPolicy = policy
        pairer = StereoPairer(policy)
    }

    @Synchronized
    fun setReconstructionPolicy(policy: ReconstructionPolicy) {
        reconstructionPolicy = policy
        reconstructor = geometry?.let { StereoReconstructor(it, policy) }
    }

    @Synchronized
    fun setFilterSettings(settings: FilterSettings) {
        filterSettings = settings
        filter.updateSettings(settings)
    }

    @Synchronized
    fun setClockModel(deviceId: String, model: ClockModel?) {
        timeline.updateModel(deviceId, model)
    }

    @Synchronized
    fun clearClockModels() {
        timeline.clear()
    }

    @Synchronized
    fun reset() {
        monocular.reset()
        pairer.reset()
        motionAnalyzer.reset()
        filter.reset()
        mirrorSecondary = null
        pairedCount = 0
    }

    /** Latest secondary observation regardless of pairing, for the 2D overlay. */
    var mirrorSecondary: HandObservation? = null

    @Synchronized
    fun onPrimary(observation: HandObservation, nowNs: Long): Event {
        val corrected = CorrectedObservation(
            observation = observation,
            commonTimelineNs = observation.captureTimestampNs,
            timingUncertaintyNs = 0L,
        )
        if (monocularEnabled) return submitMonocular(corrected, nowNs)
        return submit(corrected, isPrimary = true, nowNs = nowNs)
    }

    @Synchronized
    fun onSecondary(observation: HandObservation, nowNs: Long): Event {
        mirrorSecondary = observation
        lastSecondaryObservation = observation
        val corrected = timeline.toLocal(observation.deviceId, observation.captureTimestampNs)
            ?: return Event.Unavailable("clock not synchronised with ${observation.deviceId} (waiting for time-sync samples)")
        return submit(
            CorrectedObservation(
                observation = observation,
                commonTimelineNs = corrected.localTimestampNs,
                timingUncertaintyNs = corrected.uncertaintyNs,
            ),
            isPrimary = false,
            nowNs = nowNs,
        )
    }

    /**
     * One camera, one clock, no pairing. Shares the filter, kinematics and motion stages with the stereo
     * path on purpose: the only thing that differs is where the millimetres came from, and that difference
     * is carried by `reconstruction.mode` rather than by a parallel downstream pipeline.
     */
    private fun submitMonocular(corrected: CorrectedObservation, nowNs: Long): Event {
        val camera = monocularCamera
            ?: return Event.Unavailable(
                "single-device mode needs camera intrinsics — run calibration once on this device or " +
                    "enable the approximate intrinsics fallback in Settings",
            )
        val startNanos = System.nanoTime()
        val reconstruction = monocular.reconstruct(corrected.observation, camera, nowNs / 1_000_000L)
        val filtered = filter.filter(reconstruction)
        val joints = jointCalculator.compute(reconstruction)
        val motion = motionAnalyzer.update(reconstruction, joints)
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0
        return Event.Reconstructed(
            Output(
                reconstruction = reconstruction,
                filtered = filtered,
                joints = joints,
                motion = motion,
                primary = corrected,
                secondary = null,
                pairReasons = reconstruction.notes,
                reconstructionMs = elapsedMs,
            ),
        )
    }

    private fun submit(corrected: CorrectedObservation, isPrimary: Boolean, nowNs: Long): Event {
        val activeReconstructor = reconstructor
            ?: return Event.Unavailable("no stereo calibration loaded — run calibration first")

        val outcome = if (isPrimary) {
            pairer.submitPrimary(corrected, nowNs)
        } else {
            pairer.submitSecondary(corrected, nowNs)
        }

        return when (outcome) {
            is PairOutcome.Waiting -> Event.Waiting(outcome.havePrimary, outcome.haveSecondary)
            is PairOutcome.Rejected -> Event.Rejected(outcome.reason, outcome.separationNs)
            is PairOutcome.Paired -> {
                val startNanos = System.nanoTime()
                val reconstruction = activeReconstructor.reconstruct(outcome)
                val filtered = filter.filter(reconstruction)
                val joints = jointCalculator.compute(reconstruction)
                val motion = motionAnalyzer.update(reconstruction, joints)
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0
                pairedCount++
                lastSeparationNs = outcome.separationNs
                Event.Reconstructed(
                    Output(
                        reconstruction = reconstruction,
                        filtered = filtered,
                        joints = joints,
                        motion = motion,
                        primary = outcome.primary,
                        secondary = outcome.secondary,
                        pairReasons = outcome.reasons,
                        reconstructionMs = elapsedMs,
                    ),
                )
            }
        }
    }
}
