package dev.handtrace.app.core

import android.content.Context
import androidx.camera.core.CameraSelector
import dev.handtrace.core.calibration.CheckerboardTarget
import dev.handtrace.core.geometry.CameraIntrinsics
import dev.handtrace.core.geometry.CameraModel
import dev.handtrace.core.filter.FilterMode
import dev.handtrace.core.filter.FilterSettings
import dev.handtrace.core.filter.OneEuroConfig
import dev.handtrace.core.geometry.TriangulationThresholds
import dev.handtrace.core.matching.PairingPolicy
import dev.handtrace.core.reconstruction.MonocularPolicy
import dev.handtrace.core.reconstruction.ReconstructionPolicy
import dev.handtrace.app.camera.CameraConfiguration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * User-visible configuration, persisted in SharedPreferences and exposed as a StateFlow.
 *
 * Every parameter that influences a measurement is stored here *and* written into the dataset
 * metadata, so exported data can always be interpreted after the fact.
 */
class AppSettings(context: Context) {

    private val prefs = context.getSharedPreferences("handtrace_settings", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<Settings> = _settings

    val current: Settings get() = _settings.value

    fun update(transform: (Settings) -> Settings) {
        val updated = transform(_settings.value)
        _settings.value = updated
        save(updated)
    }

    data class Settings(
        val serverPort: Int = 45870,
        val lastServerHost: String = "",
        val deviceName: String = "",
        val primaryCameraLensFacing: Int = CameraSelector.LENS_FACING_BACK,
        val secondaryCameraLensFacing: Int = CameraSelector.LENS_FACING_BACK,
        val targetWidth: Int = 1280,
        val targetHeight: Int = 720,
        val targetColumns: Int = 9,
        val targetRows: Int = 6,
        val squareSizeMm: Double = 25.0,
        val minConfidence: Double = 0.4,
        val minMetricConfidence: Double = 0.5,
        val maxReprojectionPx: Double = 12.0,
        val minRayAngleDeg: Double = 2.0,
        val useEpipolarGate: Boolean = true,
        val maxEpipolarPx: Double = 10.0,
        val maxSeparationMs: Double = 20.0,
        val warnSeparationMs: Double = 10.0,
        val requireHandednessMatch: Boolean = true,
        val filterMode: FilterMode = FilterMode.ONE_EURO,
        val oneEuroMinCutoff: Double = 1.2,
        val oneEuroBeta: Double = 0.05,
        val oneEuroDerivativeCutoff: Double = 1.0,
        val exponentialTimeConstantSec: Double = 0.05,
        /**
         * Single-device mode: one tablet, no second phone, no stereo calibration. Depth comes from a
         * hand-size prior, so every coordinate this mode produces is an estimate (see
         * `docs/INTERACTION.md` §11).
         */
        val singleDeviceMode: Boolean = false,
        /** Palm width the monocular balance assumes, millimetres (index MCP to pinky MCP). */
        val monocularPalmWidthMm: Double = 85.0,
        /** Palm length the monocular balance assumes, millimetres (wrist to middle MCP). */
        val monocularPalmLengthMm: Double = 95.0,
        /** Horizontal field of view assumed when no calibration provides intrinsics. */
        val approximateHorizontalFovDeg: Double = 65.0,
        val showMonocularReference: Boolean = false,
        /** Draw the reconstructed skeleton in the 3D view. */
        val showLandmarks: Boolean = true,
        /** Draw the world coordinate axes in the 3D view. */
        val showSceneAxes: Boolean = true,
        /** Colour joints by landmark confidence (off = one colour for every measurement). */
        val showConfidence: Boolean = true,
        val numHands: Int = 1,
    ) {
        fun primaryConfiguration(): CameraConfiguration = CameraConfiguration(
            lensFacing = primaryCameraLensFacing,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
        )

        fun secondaryConfiguration(): CameraConfiguration = CameraConfiguration(
            lensFacing = secondaryCameraLensFacing,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
        )

        fun checkerboardTarget(): CheckerboardTarget = CheckerboardTarget(
            columns = targetColumns,
            rows = targetRows,
            squareSizeMm = squareSizeMm,
        )

        fun reconstructionPolicy(): ReconstructionPolicy = ReconstructionPolicy(
            minConfidence = minConfidence,
            minMetricConfidence = minMetricConfidence,
            thresholds = TriangulationThresholds(
                minRayAngleDeg = minRayAngleDeg,
                maxReprojectionPx = maxReprojectionPx,
            ),
            useEpipolarGate = useEpipolarGate,
            maxEpipolarPx = maxEpipolarPx,
        )

        fun pairingPolicy(): PairingPolicy = PairingPolicy(
            maxSeparationNs = (maxSeparationMs * 1_000_000.0).toLong(),
            warnSeparationNs = (warnSeparationMs * 1_000_000.0).toLong(),
            requireHandednessMatch = requireHandednessMatch,
        )

        fun monocularPolicy(): MonocularPolicy = MonocularPolicy(
            palmWidthMm = monocularPalmWidthMm,
            palmLengthMm = monocularPalmLengthMm,
        )

        /**
         * Pinhole intrinsics for the monocular path when no calibration exists on this device.
         *
         * Guessing a field of view is a real approximation and it is labelled as one everywhere it is used:
         * it is only ever fed to a reconstruction that is already labelled MONOCULAR.
         */
        fun approximateCameraModel(imageWidth: Int, imageHeight: Int): CameraModel {
            val fx = imageWidth / (2.0 * kotlin.math.tan(Math.toRadians(approximateHorizontalFovDeg) / 2.0))
            return CameraModel(
                CameraIntrinsics(
                    fx = fx,
                    fy = fx,
                    cx = imageWidth / 2.0,
                    cy = imageHeight / 2.0,
                    imageWidth = imageWidth,
                    imageHeight = imageHeight,
                ),
            )
        }

        fun filterSettings(): FilterSettings = FilterSettings(
            mode = filterMode,
            oneEuro = OneEuroConfig(
                minCutoffHz = oneEuroMinCutoff,
                beta = oneEuroBeta,
                derivativeCutoffHz = oneEuroDerivativeCutoff,
            ),
            exponentialTimeConstantSec = exponentialTimeConstantSec,
        )
    }

    private fun load(): Settings {
        val defaults = Settings()
        return Settings(
            serverPort = prefs.getInt("serverPort", defaults.serverPort),
            lastServerHost = prefs.getString("lastServerHost", defaults.lastServerHost) ?: "",
            deviceName = prefs.getString("deviceName", defaults.deviceName) ?: "",
            primaryCameraLensFacing = prefs.getInt("primaryCameraLensFacing", defaults.primaryCameraLensFacing),
            secondaryCameraLensFacing = prefs.getInt("secondaryCameraLensFacing", defaults.secondaryCameraLensFacing),
            targetWidth = prefs.getInt("targetWidth", defaults.targetWidth),
            targetHeight = prefs.getInt("targetHeight", defaults.targetHeight),
            targetColumns = prefs.getInt("targetColumns", defaults.targetColumns),
            targetRows = prefs.getInt("targetRows", defaults.targetRows),
            squareSizeMm = prefs.getFloat("squareSizeMm", defaults.squareSizeMm.toFloat()).toDouble(),
            minConfidence = prefs.getFloat("minConfidence", defaults.minConfidence.toFloat()).toDouble(),
            minMetricConfidence = prefs.getFloat("minMetricConfidence", defaults.minMetricConfidence.toFloat()).toDouble(),
            maxReprojectionPx = prefs.getFloat("maxReprojectionPx", defaults.maxReprojectionPx.toFloat()).toDouble(),
            minRayAngleDeg = prefs.getFloat("minRayAngleDeg", defaults.minRayAngleDeg.toFloat()).toDouble(),
            useEpipolarGate = prefs.getBoolean("useEpipolarGate", defaults.useEpipolarGate),
            maxEpipolarPx = prefs.getFloat("maxEpipolarPx", defaults.maxEpipolarPx.toFloat()).toDouble(),
            maxSeparationMs = prefs.getFloat("maxSeparationMs", defaults.maxSeparationMs.toFloat()).toDouble(),
            warnSeparationMs = prefs.getFloat("warnSeparationMs", defaults.warnSeparationMs.toFloat()).toDouble(),
            requireHandednessMatch = prefs.getBoolean("requireHandednessMatch", defaults.requireHandednessMatch),
            filterMode = FilterMode.parse(prefs.getString("filterMode", defaults.filterMode.name)),
            oneEuroMinCutoff = prefs.getFloat("oneEuroMinCutoff", defaults.oneEuroMinCutoff.toFloat()).toDouble(),
            oneEuroBeta = prefs.getFloat("oneEuroBeta", defaults.oneEuroBeta.toFloat()).toDouble(),
            oneEuroDerivativeCutoff = prefs.getFloat("oneEuroDerivativeCutoff", defaults.oneEuroDerivativeCutoff.toFloat()).toDouble(),
            exponentialTimeConstantSec = prefs.getFloat("exponentialTimeConstantSec", defaults.exponentialTimeConstantSec.toFloat()).toDouble(),
            singleDeviceMode = prefs.getBoolean("singleDeviceMode", defaults.singleDeviceMode),
            monocularPalmWidthMm = prefs.getFloat("monocularPalmWidthMm", defaults.monocularPalmWidthMm.toFloat()).toDouble(),
            monocularPalmLengthMm = prefs.getFloat("monocularPalmLengthMm", defaults.monocularPalmLengthMm.toFloat()).toDouble(),
            approximateHorizontalFovDeg = prefs.getFloat("approximateHorizontalFovDeg", defaults.approximateHorizontalFovDeg.toFloat()).toDouble(),
            showMonocularReference = prefs.getBoolean("showMonocularReference", defaults.showMonocularReference),
            showLandmarks = prefs.getBoolean("showLandmarks", defaults.showLandmarks),
            showSceneAxes = prefs.getBoolean("showSceneAxes", defaults.showSceneAxes),
            showConfidence = prefs.getBoolean("showConfidence", defaults.showConfidence),
            numHands = prefs.getInt("numHands", defaults.numHands),
        )
    }

    private fun save(settings: Settings) {
        prefs.edit().apply {
            putInt("serverPort", settings.serverPort)
            putString("lastServerHost", settings.lastServerHost)
            putString("deviceName", settings.deviceName)
            putInt("primaryCameraLensFacing", settings.primaryCameraLensFacing)
            putInt("secondaryCameraLensFacing", settings.secondaryCameraLensFacing)
            putInt("targetWidth", settings.targetWidth)
            putInt("targetHeight", settings.targetHeight)
            putInt("targetColumns", settings.targetColumns)
            putInt("targetRows", settings.targetRows)
            putFloat("squareSizeMm", settings.squareSizeMm.toFloat())
            putFloat("minConfidence", settings.minConfidence.toFloat())
            putFloat("minMetricConfidence", settings.minMetricConfidence.toFloat())
            putFloat("maxReprojectionPx", settings.maxReprojectionPx.toFloat())
            putFloat("minRayAngleDeg", settings.minRayAngleDeg.toFloat())
            putBoolean("useEpipolarGate", settings.useEpipolarGate)
            putFloat("maxEpipolarPx", settings.maxEpipolarPx.toFloat())
            putFloat("maxSeparationMs", settings.maxSeparationMs.toFloat())
            putFloat("warnSeparationMs", settings.warnSeparationMs.toFloat())
            putBoolean("requireHandednessMatch", settings.requireHandednessMatch)
            putString("filterMode", settings.filterMode.name)
            putFloat("oneEuroMinCutoff", settings.oneEuroMinCutoff.toFloat())
            putFloat("oneEuroBeta", settings.oneEuroBeta.toFloat())
            putFloat("oneEuroDerivativeCutoff", settings.oneEuroDerivativeCutoff.toFloat())
            putFloat("exponentialTimeConstantSec", settings.exponentialTimeConstantSec.toFloat())
            putBoolean("singleDeviceMode", settings.singleDeviceMode)
            putFloat("monocularPalmWidthMm", settings.monocularPalmWidthMm.toFloat())
            putFloat("monocularPalmLengthMm", settings.monocularPalmLengthMm.toFloat())
            putFloat("approximateHorizontalFovDeg", settings.approximateHorizontalFovDeg.toFloat())
            putBoolean("showMonocularReference", settings.showMonocularReference)
            putBoolean("showLandmarks", settings.showLandmarks)
            putBoolean("showSceneAxes", settings.showSceneAxes)
            putBoolean("showConfidence", settings.showConfidence)
            putInt("numHands", settings.numHands)
            apply()
        }
    }
}
