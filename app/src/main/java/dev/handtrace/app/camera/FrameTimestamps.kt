package dev.handtrace.app.camera

import android.os.SystemClock
import androidx.camera.core.ImageProxy
import dev.handtrace.core.model.TimestampSource

/**
 * Resolves the capture timestamp of an analysis frame.
 *
 * `ImageInfo.getTimestamp()` (the sensor timestamp in nanoseconds) is queried reflectively because
 * its availability depends on the CameraX version and the device HAL. When it is unavailable the
 * monotonic time at which the analyser received the frame is used **and labelled as such** — that
 * value never reaches the reconstruction as if it were a sensor capture time.
 */
object FrameTimestamps {

    private val timestampAccessor: java.lang.reflect.Method? by lazy {
        runCatching {
            Class.forName("androidx.camera.core.ImageInfo")
                .methods
                .firstOrNull { it.name == "getTimestamp" && it.parameterCount == 0 }
        }.getOrNull()
    }

    fun captureTimestamp(image: ImageProxy): Pair<Long, TimestampSource> {
        val received = SystemClock.elapsedRealtimeNanos()
        val accessor = timestampAccessor ?: return received to TimestampSource.FRAME_RECEIPT_MONOTONIC
        val hardware = runCatching {
            (accessor.invoke(image.imageInfo) as? Number)?.toLong()
        }.getOrNull()
        return if (hardware != null && hardware > 0L) {
            hardware to TimestampSource.SENSOR_HARDWARE
        } else {
            received to TimestampSource.FRAME_RECEIPT_MONOTONIC
        }
    }

    fun nowNanos(): Long = SystemClock.elapsedRealtimeNanos()
}
