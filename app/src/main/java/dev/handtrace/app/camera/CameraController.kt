package dev.handtrace.app.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.SystemClock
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
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the CameraX binding for one device — and nothing else does.
 *
 * Three rules are enforced here, because breaking any of them is what made the reconstructed hand
 * freeze permanently in the field:
 *
 *  1. **A binding request never fights another binding request.** Every [bind] takes a generation
 *     number; the provider callback that belongs to an older generation returns without touching the
 *     provider. Two overlapping binds (rapid screen switches, a recovery that races a user action)
 *     can therefore never unbind each other's session.
 *  2. **An analyser is never left attached to a dead executor.** [unbind] clears the analyzer
 *     *before* releasing the session and shuts the executor down gracefully *after* it, so CameraX
 *     can never hand a frame to a rejected task. A rejected task would never close its
 *     `ImageProxy`, and CameraX would then stop delivering frames forever — a silent, permanent
 *     camera stall that no amount of "resume" could fix.
 *  3. **Attaching a preview never restarts the camera.** A preview that comes and goes (switching
 *     tabs) only re-points the surface provider; the analysis session, its executor and the
 *     MediaPipe pipeline keep running untouched.
 *
 * Frame liveness ([lastFrameAtMs], [frameCount]) is measured here, on the analysis thread, before the
 * frame is handed to anyone: it is the ground truth the lifecycle watchdog uses to decide whether the
 * camera itself stopped.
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
    private var analysisUseCase: ImageAnalysis? = null
    private var previewUseCase: Preview? = null
    private var boundConfiguration: CameraConfiguration? = null
    private var boundCameraId: String = "unknown"
    private var previewView: PreviewView? = null

    private var listener: FrameListener? = null
    private var errorSink: ((String) -> Unit)? = null
    private var bindGeneration = 0

    private val frames = AtomicLong(0)
    private var lastFrameElapsedMs: Long = 0L
    private var consecutiveFrameErrors = 0

    var isBound: Boolean = false
        private set

    /** True when the bound session also renders a preview surface. */
    val hasPreviewUseCase: Boolean get() = previewUseCase != null

    /** Camera id string of the bound camera (stable identifier for calibration provenance). */
    val cameraId: String get() = boundCameraId

    val configuration: CameraConfiguration? get() = boundConfiguration

    /** Monotonic time (ms) at which the last analysis frame arrived; 0 when none has arrived yet. */
    val lastFrameAtMs: Long get() = lastFrameElapsedMs

    val frameCount: Long get() = frames.get()

    fun frameAgeMs(nowMs: Long = SystemClock.elapsedRealtime()): Long =
        if (lastFrameElapsedMs == 0L) Long.MAX_VALUE else nowMs - lastFrameElapsedMs

    /**
     * Binds [previewView] (which may be null — analysis does not need a preview surface) with the
     * requested [configuration] and routes analysis frames to [listener].
     *
     * Returns null when the binding was accepted (it completes asynchronously; failures arrive
     * through [onError]) or an error message when the request could not even be issued.
     */
    fun bind(
        previewView: PreviewView?,
        configuration: CameraConfiguration,
        listener: FrameListener,
        onError: (String) -> Unit,
    ): String? {
        if (isBound && boundConfiguration == configuration && this.listener === listener && previewView != null && hasPreviewUseCase) {
            // Same session: only the surface needs re-pointing. This is the tab-switch path.
            attachPreview(previewView)
            return null
        }
        val generation = ++bindGeneration
        // Release the previous session *before* creating the new executor, so a frame can never be
        // dispatched to an executor that is about to disappear.
        releaseResources()

        this.previewView = previewView
        this.listener = listener
        this.errorSink = onError
        boundConfiguration = configuration

        val providerFuture = ProcessCameraProvider.getInstance(context)
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "handtrace-analysis") }
        analysisExecutor = executor
        previewView?.implementationMode = PreviewView.ImplementationMode.COMPATIBLE

        providerFuture.addListener({
            if (generation != bindGeneration) {
                Log.i(TAG, "stale camera binding callback (generation $generation) ignored")
                return@addListener
            }
            try {
                val provider = providerFuture.get()
                cameraProvider = provider
                val selector = CameraSelector.Builder()
                    .requireLensFacing(configuration.lensFacing)
                    .build()
                boundCameraId = describeCameraId(configuration.lensFacing)

                val analysis = configuration.buildImageAnalysis()
                analysis.setAnalyzer(executor) { image -> dispatch(image, generation) }

                val useCases = ArrayList<androidx.camera.core.UseCase>()
                // Read the *current* preview, not the one passed to bind(): a screen can attach its
                // PreviewView while the provider future is still completing, and that preview must be
                // part of this session rather than requiring a second bind.
                val preview = this@CameraController.previewView?.let { view ->
                    Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
                }
                if (preview != null) useCases.add(preview)
                useCases.add(analysis)

                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, selector, *useCases.toTypedArray())
                previewUseCase = preview
                analysisUseCase = analysis
                isBound = true
                lastFrameElapsedMs = 0L
                consecutiveFrameErrors = 0
                Log.i(TAG, "camera bound: ${configuration.label} ($boundCameraId, preview=${preview != null})")
            } catch (t: Throwable) {
                Log.e(TAG, "camera binding failed", t)
                isBound = false
                onError("camera binding failed: ${t.message}")
            }
        }, ContextCompat.getMainExecutor(context))
        return null
    }

    /**
     * Points the preview at a new [PreviewView] without touching the analysis session.
     *
     * Called from Compose whenever the preview composable (re)appears. A binding that was created
     * without a preview (analysis-only) gets exactly one rebind to add the surface; every later
     * attach is a no-op for the session.
     */
    fun attachPreview(view: PreviewView) {
        view.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        previewView = view
        val preview = previewUseCase
        if (preview != null) {
            ContextCompat.getMainExecutor(context).execute {
                runCatching { preview.setSurfaceProvider(view.surfaceProvider) }
                    .onFailure { Log.w(TAG, "could not attach preview surface", it) }
            }
            return
        }
        val listener = listener
        val configuration = boundConfiguration
        if (isBound && listener != null && configuration != null) {
            // Bound without a preview: add one. Generation-guarded, so it cannot race recovery.
            Log.i(TAG, "adding preview surface to an analysis-only session")
            bind(view, configuration, listener, errorSink ?: {})
        }
    }

    private fun dispatch(image: ImageProxy, generation: Int) {
        // Liveness is measured before anything else can fail: the camera did deliver this frame.
        frames.incrementAndGet()
        lastFrameElapsedMs = SystemClock.elapsedRealtime()
        try {
            if (generation != bindGeneration) return
            listener?.onImageAvailable(image)
            consecutiveFrameErrors = 0
        } catch (t: Throwable) {
            consecutiveFrameErrors++
            Log.e(TAG, "frame processing failed (${consecutiveFrameErrors} in a row)", t)
            if (consecutiveFrameErrors == MAX_FRAME_ERRORS) {
                // Report once per streak: the frame loop itself is healthy, the consumer is not.
                errorSink?.invoke("frame processing failed ${consecutiveFrameErrors}x in a row: ${t.message}")
            }
        } finally {
            // Always close: an unclosed frame stalls KEEP_ONLY_LATEST permanently.
            runCatching { image.close() }
        }
    }

    /**
     * Releases the camera session. Safe to call repeatedly and safe to call while a bind is still in
     * flight (the pending callback is invalidated by the generation bump).
     */
    fun unbind() {
        bindGeneration++
        releaseResources()
        Log.i(TAG, "camera unbound")
    }

    private fun releaseResources() {
        // 1. Stop CameraX from handing us frames.
        analysisUseCase?.let { runCatching { it.clearAnalyzer() } }
        analysisUseCase = null
        // 2. Release the session (and its preview surface).
        runCatching { cameraProvider?.unbindAll() }
        previewUseCase?.let { runCatching { it.setSurfaceProvider(null) } }
        previewUseCase = null
        // 3. Only now retire the executor: a frame already running finishes and closes its image.
        analysisExecutor?.let { executor ->
            executor.shutdown()
            analysisExecutor = null
        }
        isBound = false
        boundConfiguration = null
        listener = null
        frames.set(0)
        lastFrameElapsedMs = 0L
        consecutiveFrameErrors = 0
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
        private const val MAX_FRAME_ERRORS = 5
    }
}
