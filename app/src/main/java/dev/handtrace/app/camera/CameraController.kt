package dev.handtrace.app.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Owns the CameraX binding for one device.
 *
 * Lifecycle: [bind] once the preview view exists, [unbind] when leaving a screen. Frames are
 * delivered on a dedicated single-thread executor and the [ImageProxy] is always closed by this
 * class — no frame buffers leak even when the analyser throws.
 */
class CameraController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
) {
    interface FrameListener {
        /** Called on the analysis executor; implement quickly and do not retain the proxy. */
        fun onImageAvailable(image: ImageProxy)
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var analysisExecutor: ExecutorService? = null
    private var boundConfiguration: CameraConfiguration? = null
    private var boundCameraId: String = "unknown"

    var isBound: Boolean = false
        private set

    /** Camera id string of the bound camera (stable identifier for calibration provenance). */
    val cameraId: String get() = boundCameraId

    val configuration: CameraConfiguration? get() = boundConfiguration

    /**
     * Binds [previewView] with the requested [configuration] and routes analysis frames to
     * [listener]. Returns null on success or an error message describing the failure.
     */
    fun bind(
        previewView: PreviewView,
        configuration: CameraConfiguration,
        listener: FrameListener,
        onError: (String) -> Unit,
    ): String? {
        unbind()
        val providerFuture = ProcessCameraProvider.getInstance(context)
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "handtrace-analysis") }
        analysisExecutor = executor

        previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        var error: String? = null
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                val selector = CameraSelector.Builder()
                    .requireLensFacing(configuration.lensFacing)
                    .build()
                boundCameraId = describeCameraId(configuration.lensFacing)

                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = configuration.buildImageAnalysis()
                analysis.setAnalyzer(executor) { image ->
                    try {
                        listener.onImageAvailable(image)
                    } catch (t: Throwable) {
                        Log.e(TAG, "frame processing failed", t)
                        onError("frame processing failed: ${t.message}")
                    } finally {
                        image.close()
                    }
                }

                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                boundConfiguration = configuration
                isBound = true
                Log.i(TAG, "camera bound: ${configuration.label} ($boundCameraId)")
            } catch (t: Throwable) {
                error = "camera binding failed: ${t.message}"
                Log.e(TAG, "camera binding failed", t)
                onError(error!!)
            }
        }, ContextCompat.getMainExecutor(context))
        return error
    }

    fun unbind() {
        try {
            cameraProvider?.unbindAll()
        } catch (t: Throwable) {
            Log.w(TAG, "unbind failed", t)
        }
        isBound = false
        boundConfiguration = null
        analysisExecutor?.shutdown()
        analysisExecutor = null
    }

    /** Lists available cameras so a device-specific configuration can be chosen explicitly. */
    fun availableCameras(): List<CameraDescriptor> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return emptyList()
        return try {
            manager.cameraIdList.mapNotNull { id ->
                val characteristics = manager.getCameraCharacteristics(id)
                val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
                val facingLabel = when (facing) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    else -> "external"
                }
                CameraDescriptor(id = id, facing = facingLabel, lensFacing = facing ?: CameraSelector.LENS_FACING_BACK)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "could not enumerate cameras", t)
            emptyList()
        }
    }

    private fun describeCameraId(lensFacing: Int): String {
        val descriptor = availableCameras().firstOrNull { it.lensFacing == lensFacing }
        return descriptor?.let { "${it.facing}:${it.id}" } ?: "lens:$lensFacing"
    }

    data class CameraDescriptor(val id: String, val facing: String, val lensFacing: Int)

    companion object {
        private const val TAG = "CameraController"
    }
}
