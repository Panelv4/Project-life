package dev.handtrace.app.calibration

import android.graphics.Bitmap
import android.util.Log
import androidx.camera.core.ImageProxy
import dev.handtrace.core.calibration.CheckerboardObservation
import dev.handtrace.core.calibration.CheckerboardTarget
import dev.handtrace.core.calibration.CornerPx
import dev.handtrace.app.tracking.RgbaFrameConverter
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Size
import org.opencv.core.TermCriteria
import org.opencv.imgproc.Imgproc

/**
 * Checkerboard detection built on OpenCV.
 *
 * Uses the sector-based detector (`findChessboardCornersSB`) when available because it is far more
 * robust than the classic detector on phone cameras with rolling shutter and slight blur; the
 * classic detector plus `cornerSubPix` refinement is used as a fallback. Corner order is OpenCV's
 * row-major order, which matches [CheckerboardTarget.objectPoints].
 */
class CheckerboardDetector {

    private val converter = RgbaFrameConverter()
    private var gray: Mat? = null
    private var bgr: Mat? = null

    var lastError: String? = null
        private set

    var lastDetectionMs: Double = Double.NaN
        private set

    /**
     * Detects the board in [image]. Returns null when the board is not visible. The returned
     * observation is expressed in the analysis-image pixel space (the same space used for hand
     * landmarks and for calibration).
     */
    fun detect(
        image: ImageProxy,
        target: CheckerboardTarget,
        deviceId: String,
        frameId: Long,
        captureTimestampNs: Long,
        rotationDegrees: Int,
    ): CheckerboardObservation? {
        val bitmap = converter.toBitmap(image) ?: return null
        return detect(bitmap, target, deviceId, frameId, captureTimestampNs, rotationDegrees)
    }

    fun detect(
        bitmap: Bitmap,
        target: CheckerboardTarget,
        deviceId: String,
        frameId: Long,
        captureTimestampNs: Long,
        rotationDegrees: Int,
    ): CheckerboardObservation? {
        if (!target.isValid()) {
            lastError = "invalid board configuration ${target.columns}x${target.rows}"
            return null
        }
        val start = System.nanoTime()
        val bgrMat = bgr ?: Mat().also { bgr = it }
        val grayMat = gray ?: Mat().also { gray = it }
        try {
            Utils.bitmapToMat(bitmap, bgrMat)
            if (bgrMat.channels() == 4) {
                Imgproc.cvtColor(bgrMat, grayMat, Imgproc.COLOR_RGBA2GRAY)
            } else {
                Imgproc.cvtColor(bgrMat, grayMat, Imgproc.COLOR_RGB2GRAY)
            }

            val patternSize = Size(target.columns.toDouble(), target.rows.toDouble())
            val corners = MatOfPoint2f()
            var found = runCatching {
                Calib3d.findChessboardCornersSB(
                    grayMat,
                    patternSize,
                    corners,
                    Calib3d.CALIB_CB_EXHAUSTIVE + Calib3d.CALIB_CB_ACCURACY,
                )
            }.getOrDefault(false)

            if (!found) {
                found = runCatching {
                    Calib3d.findChessboardCorners(
                        grayMat,
                        patternSize,
                        corners,
                        Calib3d.CALIB_CB_ADAPTIVE_THRESH + Calib3d.CALIB_CB_NORMALIZE_IMAGE,
                    )
                }.getOrDefault(false)
                if (found) {
                    runCatching {
                        Imgproc.cornerSubPix(
                            grayMat,
                            corners,
                            Size(5.0, 5.0),
                            Size(-1.0, -1.0),
                            TermCriteria(TermCriteria.EPS + TermCriteria.MAX_ITER, 40, 0.01),
                        )
                    }
                }
            }

            if (!found) {
                lastError = "board not detected"
                return null
            }

            val points = corners.toArray()
            if (points.size != target.cornerCount) {
                lastError = "detected ${points.size} corners, expected ${target.cornerCount}"
                return null
            }

            lastError = null
            return CheckerboardObservation(
                deviceId = deviceId,
                frameId = frameId,
                captureTimestampNs = captureTimestampNs,
                imageWidth = bitmap.width,
                imageHeight = bitmap.height,
                rotationDegrees = rotationDegrees,
                corners = points.map { CornerPx(it.x, it.y) },
            )
        } catch (t: Throwable) {
            Log.w(TAG, "checkerboard detection failed", t)
            lastError = "detection error: ${t.message}"
            return null
        } finally {
            lastDetectionMs = (System.nanoTime() - start) / 1_000_000.0
        }
    }

    fun release() {
        gray?.release()
        bgr?.release()
        gray = null
        bgr = null
        converter.release()
    }

    companion object {
        private const val TAG = "CheckerboardDetector"
    }
}

/** Loads the OpenCV native libraries that ship with the AAR. */
object OpenCvBootstrap {
    @Volatile
    private var initialized = false

    var lastError: String? = null
        private set

    /** Attempts the loader entry points used across OpenCV Android releases. */
    fun initialize(): Boolean {
        if (initialized) return true
        val loader = runCatching { Class.forName("org.opencv.android.OpenCVLoader") }.getOrNull()
        if (loader == null) {
            lastError = "org.opencv.android.OpenCVLoader is missing from the APK"
            return false
        }
        val attempts = listOf<() -> Any?>(
            { loader.getMethod("initLocal").invoke(null) },
            { loader.getMethod("initDebug").invoke(null) },
            { loader.getMethod("initDebug", Boolean::class.javaPrimitiveType).invoke(null, true) },
        )
        for (attempt in attempts) {
            val result = runCatching { attempt() }
            if (result.isSuccess) {
                val value = result.getOrNull()
                if (value is Boolean && !value) continue
                initialized = true
                lastError = null
                return true
            }
        }
        // Last resort: load the native library directly.
        val direct = runCatching {
            System.loadLibrary("opencv_java4")
            true
        }.getOrDefault(false)
        initialized = direct
        if (!direct) lastError = "OpenCV native library could not be loaded"
        return direct
    }

    val isInitialized: Boolean get() = initialized
}
