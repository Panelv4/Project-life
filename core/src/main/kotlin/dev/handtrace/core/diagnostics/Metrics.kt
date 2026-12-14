package dev.handtrace.core.diagnostics

import kotlin.math.max
import kotlin.math.sqrt

/** Rolling window statistics used by the diagnostics panels and the performance report. */
class RollingStat(val capacity: Int = 240) {
    private val values = DoubleArray(capacity)
    private var count = 0
    private var next = 0

    val size: Int get() = count

    fun add(value: Double) {
        if (!value.isFinite()) return
        values[next] = value
        next = (next + 1) % capacity
        if (count < capacity) count++
    }

    fun snapshot(): Snapshot {
        if (count == 0) return Snapshot.EMPTY
        // The statistics below are order independent, so only the occupied slots matter: when the
        // buffer has wrapped every slot is valid, otherwise slots [0, count) are.
        val copy = DoubleArray(count) { values[it] }
        copy.sort()
        val mean = copy.sum() / copy.size
        val variance = copy.sumOf { (it - mean) * (it - mean) } / copy.size
        return Snapshot(
            count = copy.size,
            mean = mean,
            min = copy.first(),
            max = copy.last(),
            stdDev = sqrt(variance),
            p50 = percentileSorted(copy, 0.50),
            p95 = percentileSorted(copy, 0.95),
            last = copy.last(),
        )
    }

    fun reset() {
        count = 0
        next = 0
    }

    data class Snapshot(
        val count: Int,
        val mean: Double,
        val min: Double,
        val max: Double,
        val stdDev: Double,
        val p50: Double,
        val p95: Double,
        val last: Double,
    ) {
        companion object {
            val EMPTY = Snapshot(0, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN)
        }
    }

    companion object {
        fun percentileSorted(sorted: DoubleArray, p: Double): Double {
            if (sorted.isEmpty()) return Double.NaN
            if (sorted.size == 1) return sorted[0]
            val rank = p * (sorted.size - 1)
            val low = kotlin.math.floor(rank).toInt()
            val high = kotlin.math.ceil(rank).toInt()
            if (low == high) return sorted[low]
            val weight = rank - low
            return sorted[low] * (1 - weight) + sorted[high] * weight
        }
    }
}

/** Frames-per-second estimate over a sliding time window. */
class FpsCounter(private val windowNs: Long = 1_000_000_000L) {
    private val timestamps = ArrayDeque<Long>()

    /** Most recent rate estimate in frames per second (0 until two frames have been seen). */
    var rate: Double = 0.0
        private set

    fun tick(timestampNs: Long): Double {
        timestamps.addLast(timestampNs)
        while (timestamps.isNotEmpty() && timestampNs - timestamps.first() > windowNs) {
            timestamps.removeFirst()
        }
        rate = if (timestamps.size < 2) {
            0.0
        } else {
            val span = timestamps.last() - timestamps.first()
            if (span <= 0) 0.0 else (timestamps.size - 1) * 1_000_000_000.0 / span
        }
        return rate
    }

    fun reset() {
        timestamps.clear()
        rate = 0.0
    }
}

/** Simple counter with a bits-per-second estimate for the network panel. */
class RateCounter {
    private var total = 0L
    private var windowStartNs = 0L
    private var windowBytes = 0L
    var ratePerSecond: Double = 0.0
        private set

    fun offer(bytes: Int, nowNs: Long) {
        total += bytes
        windowBytes += bytes
        if (windowStartNs == 0L) windowStartNs = nowNs
        val elapsed = nowNs - windowStartNs
        if (elapsed >= 1_000_000_000L) {
            ratePerSecond = windowBytes * 1_000_000_000.0 / elapsed
            windowBytes = 0
            windowStartNs = nowNs
        }
    }

    val totalBytes: Long get() = total

    fun reset() {
        total = 0
        windowBytes = 0
        windowStartNs = 0
        ratePerSecond = 0.0
    }
}

/**
 * Everything the performance screen shows. Values are measured on the device that runs the
 * screen; nothing here is estimated from theory.
 */
data class PerformanceSnapshot(
    val captureFps: Double = Double.NaN,
    val trackingFps: Double = Double.NaN,
    val cameraToLandmarkMs: RollingStat.Snapshot = RollingStat.Snapshot.EMPTY,
    val networkTransmitMs: RollingStat.Snapshot = RollingStat.Snapshot.EMPTY,
    val reconstructionMs: RollingStat.Snapshot = RollingStat.Snapshot.EMPTY,
    val endToEndMs: RollingStat.Snapshot = RollingStat.Snapshot.EMPTY,
    val separationMs: RollingStat.Snapshot = RollingStat.Snapshot.EMPTY,
    val droppedFrames: Long = 0,
    val invalidTriangulationRate: Double = Double.NaN,
    val memoryUsedMb: Double = Double.NaN,
) {
    fun toLines(): List<String> = listOf(
        "capture: %.1f fps".format(captureFps),
        "tracking: %.1f fps".format(trackingFps),
        "detect: mean %.1f ms / p95 %.1f ms".format(cameraToLandmarkMs.mean, cameraToLandmarkMs.p95),
        "reconstruct: mean %.2f ms / p95 %.2f ms".format(reconstructionMs.mean, reconstructionMs.p95),
        "network tx: mean %.1f ms".format(networkTransmitMs.mean),
        "end-to-end: mean %.1f ms / p95 %.1f ms".format(endToEndMs.mean, endToEndMs.p95),
        "pair separation: mean %.1f ms / p95 %.1f ms".format(separationMs.mean, separationMs.p95),
        "dropped frames: $droppedFrames",
        "invalid triangulation rate: %.1f %%".format(invalidTriangulationRate * 100.0),
        "memory: %.1f MB".format(memoryUsedMb),
    )
}

/** Accumulates invalid/valid triangulation counts into a ratio. */
class RatioCounter {
    var numerator: Long = 0L
        private set
    var denominator: Long = 0L
        private set

    fun record(valid: Boolean) {
        denominator++
        if (!valid) numerator++
    }

    val ratio: Double get() = if (denominator == 0L) Double.NaN else numerator.toDouble() / denominator

    fun reset() {
        numerator = 0
        denominator = 0
    }
}

/** Statistics helper shared by the validation studies. */
object Stats {
    fun mean(values: Collection<Double>): Double =
        if (values.isEmpty()) Double.NaN else values.sum() / values.size

    fun stdDev(values: Collection<Double>): Double {
        if (values.size < 2) return Double.NaN
        val m = mean(values)
        val variance = values.sumOf { (it - m) * (it - m) } / (values.size - 1)
        return sqrt(max(0.0, variance))
    }

    fun rms(values: Collection<Double>): Double =
        if (values.isEmpty()) Double.NaN else sqrt(values.sumOf { it * it } / values.size)

    fun percentile(values: Collection<Double>, p: Double): Double {
        if (values.isEmpty()) return Double.NaN
        val sorted = values.sorted().toDoubleArray()
        return RollingStat.percentileSorted(sorted, p)
    }

    fun median(values: Collection<Double>): Double = percentile(values, 0.5)
}
