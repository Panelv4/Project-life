package dev.handtrace.app.camera

import android.hardware.camera2.CameraCharacteristics
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy

/**
 * Fixed camera configuration. Once a calibration exists the physical configuration (camera,
 * resolution, analysis rotation) must not change; [fingerprint] is stored with the calibration and
 * compared on every session so a silent change is surfaced as a warning.
 */
data class CameraConfiguration(
    val lensFacing: Int = CameraSelector.LENS_FACING_BACK,
    val targetWidth: Int = 1280,
    val targetHeight: Int = 720,
    /**
     * The analysis image is always rotated to the device's natural orientation
     * (Surface.ROTATION_0 relative to it), so landmark coordinates are independent of how the
     * device is being held and stay comparable with a stored calibration.
     */
    val analysisTargetRotation: Int = Surface.ROTATION_0,
) {
    val label: String
        get() = when (lensFacing) {
            CameraSelector.LENS_FACING_FRONT -> "front"
            CameraSelector.LENS_FACING_BACK -> "back"
            else -> "external"
        }

    val requestedSizeLabel: String get() = "${targetWidth}x$targetHeight"

    /**
     * Builds the analysis use case with deterministic, low-latency settings:
     * KEEP_ONLY_LATEST (a dropped frame is always better than a growing queue) and RGBA output so
     * the frames can be handed to MediaPipe without YUV conversion copies.
     */
    fun buildImageAnalysis(): ImageAnalysis = ImageAnalysis.Builder()
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
        .setOutputImageRotationEnabled(true)
        .setTargetRotation(analysisTargetRotation)
        .setResolutionSelector(
            ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        android.util.Size(targetWidth, targetHeight),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                    ),
                )
                .build(),
        )
        .build()

    fun fingerprint(cameraId: String): String = "$cameraId|${targetWidth}x$targetHeight|rot$analysisTargetRotation"

    companion object {
        val DEFAULT_PRIMARY = CameraConfiguration(CameraSelector.LENS_FACING_BACK, 1280, 720)
        val DEFAULT_SECONDARY = CameraConfiguration(CameraSelector.LENS_FACING_BACK, 1280, 720)

        fun fromCharacteristics(characteristics: CameraCharacteristics): String {
            val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
            return "lens:$facing"
        }
    }
}
