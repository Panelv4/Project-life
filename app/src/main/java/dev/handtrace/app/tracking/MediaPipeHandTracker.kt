package dev.handtrace.app.tracking

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import dev.handtrace.core.model.Handedness
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.LandmarkObservation
import dev.handtrace.core.model.TimestampSource
import java.nio.ByteBuffer

/**
 * MediaPipe Hand Landmarker integration.
 *
 * Notes on the platform API:
 *  - LIVE_STREAM mode is used so detection runs continuously without blocking the camera thread;
 *  - results are matched back to the originating frame through the MediaPipe timestamp (in ms),
 *    which is derived from the camera capture timestamp — never from the wall clock;
 *  - the landmarker reports optional `visibility`/`presence` scores depending on the platform
 *    version, so the accessors are resolved defensively (see [MediaPipeCompat]) and missing values
 *    are recorded as NaN instead of a fabricated 1.0.
 */
class MediaPipeHandTracker(private val context: Context) {

    /** Metadata that must travel with an in-flight frame so the result can be interpreted. */
    private data class FrameContext(
        val frameId: Long,
        val captureTimestampNs: Long,
        val timestampSource: TimestampSource,
        val receivedAtNs: Long,
        val imageWidth: Int,
        val imageHeight: Int,
        val rotationDegrees: Int,
        val isFrontFacing: Boolean,
    )

    var onObservation: ((HandObservation, detectLatencyNs: Long, inferenceMs: Double) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onNoHand: ((frameId: Long, latencyNs: Long) -> Unit)? = null

    private var landmarker: HandLandmarker? = null
    private var frameCounter = 0L
    private val pending = java.util.LinkedHashMap<Long, FrameContext>()
    private var converter = RgbaFrameConverter()
    private var delegateInUse: String = "unknown"

    /**
     * Timestamp handed to MediaPipe for the previous frame. MediaPipe rejects — permanently, for the
     * lifetime of the graph — any timestamp that is not strictly increasing, and a rejected graph
     * simply stops producing results while frames keep being consumed. That is exactly how a
     * reconstructed hand freezes until the app is restarted.
     *
     * Capture timestamps can go backwards in practice: `FrameTimestamps` falls back to frame-receipt
     * time when the HAL does not expose a sensor timestamp, a rebind can produce a sensor timestamp
     * taken before the last receipt timestamp, and a front/back camera switch restarts the sensor's
     * time base. [submittedTimestampMs] therefore guarantees monotonicity by construction, while the
     * *observation* keeps the true capture timestamp.
     */
    private var lastSubmittedMs: Long = Long.MIN_VALUE
    private var clockRewinds: Long = 0L
    private var lastResultAtMs: Long = 0L
    private var consecutiveFailures = 0

    val isReady: Boolean get() = landmarker != null
    val delegate: String get() = delegateInUse

    /** Monotonic time of the last detector result (hand or no hand); 0 before the first result. */
    val lastResultAtMsValue: Long get() = lastResultAtMs

    /** How many times the capture clock went backwards (diagnostic; each one is repaired). */
    val captureClockRewinds: Long get() = clockRewinds

    val failureCount: Int get() = consecutiveFailures

    /** Creates the landmarker, trying the GPU delegate first and falling back to CPU. */
    fun start(numHands: Int = 1, modelAssetPath: String = "hand_landmarker.task"): Boolean {
        close()
        for (candidate in listOf(Delegate.GPU, Delegate.CPU)) {
            val created = runCatching { buildLandmarker(candidate, numHands, modelAssetPath) }
            if (created.isSuccess) {
                landmarker = created.getOrNull()
                delegateInUse = candidate.name
                Log.i(TAG, "hand landmarker ready on ${candidate.name}")
                return true
            } else {
                Log.w(TAG, "delegate ${candidate.name} failed", created.exceptionOrNull())
            }
        }
        onError?.invoke("could not create the MediaPipe hand landmarker (model asset missing or unsupported)")
        return false
    }

    private fun buildLandmarker(delegate: Delegate, numHands: Int, modelAssetPath: String): HandLandmarker {
        val baseOptions = BaseOptions.builder()
            .setModelAssetPath(modelAssetPath)
            .setDelegate(delegate)
            .build()
        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumHands(numHands)
            .setMinHandDetectionConfidence(0.5f)
            .setMinHandPresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .setResultListener { result, _ -> handleResult(result) }
            .setErrorListener { error -> onError?.invoke("MediaPipe error: ${error.message}") }
            .build()
        return HandLandmarker.createFromOptions(context, options)
    }

    fun close() {
        runCatching { landmarker?.close() }
        landmarker = null
        pending.clear()
        converter = RgbaFrameConverter()
        lastSubmittedMs = Long.MIN_VALUE
        lastResultAtMs = 0L
        consecutiveFailures = 0
    }

    /**
     * Consumes one camera frame. The [ImageProxy] is converted (copy-free where the row stride
     * allows) and forwarded to MediaPipe; the caller closes the proxy.
     */
    fun submitFrame(
        image: ImageProxy,
        captureTimestampNs: Long,
        timestampSource: TimestampSource,
        rotationDegrees: Int,
        isFrontFacing: Boolean,
        receivedAtNs: Long,
    ): Boolean {
        val landmarker = this.landmarker ?: return false
        val bitmap = converter.toBitmap(image) ?: return false
        val frameId = ++frameCounter
        val timestampMs = submittedTimestampMs(captureTimestampNs)

        synchronized(pending) {
            pending[timestampMs] = FrameContext(
                frameId = frameId,
                captureTimestampNs = captureTimestampNs,
                timestampSource = timestampSource,
                receivedAtNs = receivedAtNs,
                imageWidth = image.width,
                imageHeight = image.height,
                rotationDegrees = rotationDegrees,
                isFrontFacing = isFrontFacing,
            )
            while (pending.size > MAX_PENDING) {
                val oldest = pending.keys.first()
                pending.remove(oldest)
            }
        }

        val mpImage = BitmapImageBuilder(bitmap).build()
        return try {
            landmarker.detectAsync(mpImage, timestampMs)
            consecutiveFailures = 0
            true
        } catch (t: Throwable) {
            consecutiveFailures++
            Log.e(TAG, "detectAsync failed (${consecutiveFailures} in a row)", t)
            // One failure is transient; a streak means the graph is wedged (a stale timestamp, a
            // dead delegate) and only a fresh landmarker recovers it. Report it so the lifecycle can
            // rebuild the tracker instead of silently dropping every frame from now on.
            if (consecutiveFailures == 1 || consecutiveFailures >= MAX_FAILURES_BEFORE_RESTART) {
                onError?.invoke("detectAsync failed ${consecutiveFailures}x: ${t.message}")
            }
            false
        }
    }

    /**
     * Returns a strictly increasing timestamp for MediaPipe while leaving the frame's real capture
     * timestamp untouched in [FrameContext].
     */
    private fun submittedTimestampMs(captureTimestampNs: Long): Long {
        val raw = captureTimestampNs / 1_000_000L
        return synchronized(pending) {
            val next = when {
                raw > lastSubmittedMs -> raw
                // Rewind: keep the graph happy with a +1 ms step and count the event.
                else -> {
                    clockRewinds++
                    lastSubmittedMs + 1L
                }
            }
            lastSubmittedMs = next
            next
        }
    }

    private fun handleResult(result: HandLandmarkerResult) {
        val timestampMs = MediaPipeCompat.resultTimestampMs(result)
        val context = synchronized(pending) {
            if (timestampMs != null) {
                pending.remove(timestampMs)
            } else {
                val key = pending.keys.firstOrNull()
                if (key != null) pending.remove(key) else null
            }
        } ?: return

        val now = android.os.SystemClock.elapsedRealtimeNanos()
        lastResultAtMs = android.os.SystemClock.elapsedRealtime()
        consecutiveFailures = 0
        val latency = now - context.captureTimestampNs
        val hands = result.landmarks()
        if (hands.isEmpty()) {
            onNoHand?.invoke(context.frameId, latency)
            return
        }

        val handLandmarks = hands[0]
        val handednessCategories = MediaPipeCompat.handedness(result).firstOrNull()
        val category = handednessCategories?.firstOrNull()
        val rawLabel = MediaPipeCompat.categoryName(category)
        val handednessScore = MediaPipeCompat.categoryScore(category)
        // MediaPipe assumes a mirrored (selfie) image for front cameras; correct the label when
        // the frame we feed it is not mirrored.
        val label = if (context.isFrontFacing) flip(rawLabel) else rawLabel

        val observations = handLandmarks.mapIndexed { index, landmark ->
            val x = landmark.x().toDouble()
            val y = landmark.y().toDouble()
            val z = landmark.z().toDouble()
            val visibility = MediaPipeCompat.optionalScore(landmark, "visibility")
            val presence = MediaPipeCompat.optionalScore(landmark, "presence")
            val confidence = when {
                presence.isFinite() && visibility.isFinite() -> minOf(presence, visibility)
                presence.isFinite() -> presence
                visibility.isFinite() -> visibility
                // MediaPipe's hand landmarker often reports neither: fall back to the detection
                // score so downstream gating has a meaningful (if conservative) number.
                else -> handednessScore
            }
            LandmarkObservation(
                index = index,
                xNorm = x,
                yNorm = y,
                confidence = confidence.toDouble().coerceIn(0.0, 1.0),
                presence = presence,
                visibility = visibility,
                monocularDepth = z,
            )
        }

        val observation = HandObservation(
            deviceId = deviceId,
            frameId = context.frameId,
            captureTimestampNs = context.captureTimestampNs,
            timestampSource = context.timestampSource,
            imageWidth = context.imageWidth,
            imageHeight = context.imageHeight,
            rotationDegrees = context.rotationDegrees,
            handedness = Handedness.parse(label),
            handednessScore = handednessScore.toDouble(),
            landmarks = observations,
            detectedHandCount = hands.size,
            processingLatencyNs = latency,
        )
        if (observations.size != HandLandmarks.COUNT) {
            onError?.invoke("unexpected landmark count ${observations.size}")
        }
        onObservation?.invoke(observation, latency, 0.0)
    }

    private fun flip(label: String?): String? = when (label?.uppercase()) {
        "LEFT" -> "RIGHT"
        "RIGHT" -> "LEFT"
        else -> label
    }

    var deviceId: String = "unassigned"

    companion object {
        private const val TAG = "MediaPipeHandTracker"
        private const val MAX_PENDING = 12
        private const val MAX_FAILURES_BEFORE_RESTART = 5
    }
}

/**
 * Converts CameraX RGBA_8888 [ImageProxy] frames into [Bitmap]s.
 *
 * When the row stride equals `width * 4` (the common case) a single reusable bitmap is filled
 * directly from the buffer — no per-frame allocation. If the device adds row padding, the rows are
 * gathered into an int array with the correct stride before being written to the bitmap, so
 * correctness never depends on the buffer layout and no framework-specific API is required.
 */
class RgbaFrameConverter {
    private var reusable: Bitmap? = null
    private var pixelScratch: IntArray? = null

    fun toBitmap(image: ImageProxy): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (pixelStride != 4) return null

        val bitmap = reusable?.takeIf { it.width == width && it.height == height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { reusable = it }

        return try {
            val buffer: ByteBuffer = plane.buffer
            buffer.rewind()
            if (rowStride == width * 4 && buffer.capacity() >= width * height * 4) {
                bitmap.copyPixelsFromBuffer(buffer)
            } else {
                val pixels = pixelScratch?.takeIf { it.size >= width * height } ?: IntArray(width * height).also { pixelScratch = it }
                val strideInts = rowStride / 4
                val ints = buffer.asIntBuffer()
                for (row in 0 until height) {
                    val start = row * strideInts
                    if (start + width > ints.capacity()) break
                    ints.position(start)
                    ints.get(pixels, row * width, width)
                }
                bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            }
            bitmap
        } catch (t: Throwable) {
            android.util.Log.e("RgbaFrameConverter", "conversion failed", t)
            null
        }
    }

    fun release() {
        reusable?.recycle()
        reusable = null
        pixelScratch = null
    }
}

/** Defensive access to MediaPipe fields whose Java accessors changed between releases. */
internal object MediaPipeCompat {

    private val handednessMethod: java.lang.reflect.Method? by lazy {
        val methods = HandLandmarkerResult::class.java.methods
        methods.firstOrNull { it.name == "handedness" && it.parameterCount == 0 }
            ?: methods.firstOrNull { it.name == "handednesses" && it.parameterCount == 0 }
    }

    private val timestampMethod: java.lang.reflect.Method? by lazy {
        HandLandmarkerResult::class.java.methods.firstOrNull {
            it.name == "timestampMs" && it.parameterCount == 0
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun handedness(result: HandLandmarkerResult): List<List<com.google.mediapipe.tasks.components.containers.Category>> {
        val method = handednessMethod ?: return emptyList()
        return runCatching { method.invoke(result) as? List<List<com.google.mediapipe.tasks.components.containers.Category>> }
            .getOrNull() ?: emptyList()
    }

    fun resultTimestampMs(result: HandLandmarkerResult): Long? {
        val method = timestampMethod ?: return null
        return runCatching { (method.invoke(result) as? Number)?.toLong() }.getOrNull()
    }

    fun categoryName(category: com.google.mediapipe.tasks.components.containers.Category?): String? =
        runCatching { category?.categoryName() }.getOrNull()

    fun categoryScore(category: com.google.mediapipe.tasks.components.containers.Category?): Float =
        runCatching { category?.score() ?: 0f }.getOrDefault(0f)

    fun optionalScore(landmark: com.google.mediapipe.tasks.components.containers.NormalizedLandmark, field: String): Double {
        val method = runCatching {
            landmark.javaClass.methods.firstOrNull { it.name == field && it.parameterCount == 0 }
        }.getOrNull() ?: return Double.NaN
        val value = runCatching { method.invoke(landmark) }.getOrNull() ?: return Double.NaN
        return when (value) {
            is Number -> value.toDouble()
            is java.util.Optional<*> -> (value.orElse(null) as? Number)?.toDouble() ?: Double.NaN
            else -> Double.NaN
        }
    }
}
