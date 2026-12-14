package dev.handtrace.core.sync

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * One four-timestamp exchange between a client (phone) and the server (tablet).
 *
 * ```
 * client --t0--> server(t1)  ...  server(t2) --reply--> client(t3)
 * ```
 * All values are nanoseconds on the respective device's monotonic clock. HandTrace never
 * assumes the two clocks share an origin.
 */
data class ClockSample(
    val t0ClientNs: Long,
    val t1ServerNs: Long,
    val t2ServerNs: Long,
    val t3ClientNs: Long,
    val localSequence: Long = 0L,
) {
    init {
        require(t3ClientNs >= t0ClientNs) { "client receive time precedes send time" }
        require(t2ServerNs >= t1ServerNs) { "server reply precedes receive" }
    }

    /** Server processing time. */
    val serverProcessingNs: Long get() = t2ServerNs - t1ServerNs

    /** Round-trip time excluding the server's own processing delay. */
    val roundTripNs: Long get() = (t3ClientNs - t0ClientNs) - serverProcessingNs

    /**
     * Estimated offset such that `server_time ~= client_time + offset`.
     * The symmetric-delay assumption is the classic NTP estimate; its error is bounded by
     * half the round-trip time, which is exactly what [ClockModel.uncertaintyNs] reports.
     */
    val offsetNs: Long get() = ((t1ServerNs - t0ClientNs) + (t2ServerNs - t3ClientNs)) / 2

    /** Client-clock midpoint of the exchange; the instant the offset applies to. */
    val midpointClientNs: Long get() = (t0ClientNs + t3ClientNs) / 2
}

/**
 * Estimated clock relationship for one remote device, valid for a bounded time window.
 *
 * `serverNs = clientNs + offsetAt(clientNs)`, where the offset is allowed to drift linearly
 * (clock skew) — refreshed samples keep the model current.
 */
data class ClockModel(
    /** Offset at [referenceClientNs], nanoseconds. */
    val offsetNs: Long,
    /** Absolute skew, parts per million (dimensionless). */
    val skewPpm: Double,
    val referenceClientNs: Long,
    /** Round-trip time of the best (lowest-RTT) sample used. */
    val minRoundTripNs: Long,
    /** Median RTT of the accepted samples. */
    val medianRoundTripNs: Long,
    /** Symmetric worst-case bound on the offset error: maxRtt / 2 (+ drift since last sample). */
    val uncertaintyNs: Long,
    val sampleCount: Int,
    val lastSampleServerNs: Long,
    val lastSampleClientNs: Long,
) {
    private fun offsetAt(clientNs: Long): Double =
        offsetNs + skewPpm * 1e-6 * (clientNs - referenceClientNs).toDouble()

    fun serverFromClient(clientNs: Long): Long = Math.round(clientNs + offsetAt(clientNs))

    fun clientFromServer(serverNs: Long): Long {
        // Two-pass inversion of a linear map; adequate because skew is ~1e-4.
        var client = serverNs - offsetNs
        repeat(2) {
            client = (serverNs - offsetAt(client)).toLong()
        }
        return client
    }

    /** True when the model is older than the allowed staleness for the given frame time. */
    fun isStale(nowClientNs: Long, maxAgeNs: Long): Boolean = abs(nowClientNs - lastSampleClientNs) > maxAgeNs
}

/**
 * Estimates and tracks the offset between the two devices' monotonic clocks.
 *
 * Filtering strategy (deliberately simple and auditable):
 *  1. keep the most recent [maxSamples] exchanges;
 *  2. discard samples whose RTT is more than [outlierRttFactor] x the minimum RTT plus
 *     [outlierRttSlackNs] (these are the samples most distorted by queuing delay);
 *  3. fit `offset = a + b * (t - t_ref)` by weighted least squares with weights 1/(rtt + 1 ms),
 *     which yields both the current offset and the skew;
 *  4. report the uncertainty as the worst half-RTT of the accepted samples plus the drift
 *     accumulated since the newest sample. Uncertainty is never invented as a constant.
 */
class ClockSynchronizer(
    val maxSamples: Int = 64,
    val minSamplesForModel: Int = 4,
    val outlierRttFactor: Double = 3.0,
    val outlierRttSlackNs: Long = 2_000_000L,
    val maxSampleAgeNs: Long = 120_000_000_000L,
) {
    private val samples = ArrayDeque<ClockSample>()

    val sampleCount: Int get() = samples.size

    fun clear() = samples.clear()

    fun samplesSnapshot(): List<ClockSample> = samples.toList()

    /** Adds a sample; returns false when the sample is obviously unusable. */
    fun addSample(sample: ClockSample): Boolean {
        // A server that claims to have replied before it received the request is not merely slow,
        // it is corrupt (or the timestamps were mangled): such an exchange cannot constrain the
        // offset at all, so it is refused instead of widening the uncertainty bound.
        if (sample.t2ServerNs < sample.t1ServerNs) return false
        if (sample.roundTripNs < 0) return false
        if (sample.roundTripNs > 2_000_000_000L) return false
        samples.addLast(sample)
        while (samples.size > maxSamples) samples.removeFirst()
        return true
    }

    fun estimate(nowClientNs: Long): ClockModel? {
        if (samples.isEmpty()) return null
        // Drop old samples (device clocks may be adjusted, network conditions change).
        val newest = samples.maxOf { it.midpointClientNs }
        val fresh = samples.filter { newest - it.midpointClientNs <= maxSampleAgeNs }
        if (fresh.size < minSamplesForModel) {
            return singleSampleFallback(fresh)
        }

        val minRtt = fresh.minOf { it.roundTripNs }
        val rttCeiling = max((minRtt * outlierRttFactor).toLong(), minRtt + outlierRttSlackNs)
        val accepted = fresh.filter { it.roundTripNs <= rttCeiling }.ifEmpty { fresh }

        val reference = accepted.minOf { it.midpointClientNs }
        // Weighted linear fit of offset vs time.
        var sw = 0.0
        var swx = 0.0
        var swy = 0.0
        var swxx = 0.0
        var swxy = 0.0
        for (s in accepted) {
            val w = 1.0 / (s.roundTripNs + 1_000_000.0)
            val x = (s.midpointClientNs - reference).toDouble()
            val y = s.offsetNs.toDouble()
            sw += w
            swx += w * x
            swy += w * y
            swxx += w * x * x
            swxy += w * x * y
        }
        val denom = sw * swxx - swx * swx
        var slope = 0.0
        if (abs(denom) > 1e-9 && accepted.size >= minSamplesForModel) {
            slope = (sw * swxy - swx * swy) / denom
            // Reject absurd skew estimates (real devices are < 200 ppm apart).
            if (!slope.isFinite() || abs(slope) > 1e-3) slope = 0.0
        }
        val intercept = if (sw > 0) (swy - slope * swx) / sw else 0.0

        val lastSample = accepted.maxByOrNull { it.midpointClientNs }!!
        val maxRtt = accepted.maxOf { it.roundTripNs }
        val driftSinceSample = abs(slope * (nowClientNs - lastSample.midpointClientNs).toDouble())
        val uncertainty = maxRtt / 2.0 + driftSinceSample

        return ClockModel(
            offsetNs = Math.round(intercept),
            skewPpm = slope * 1e6,
            referenceClientNs = reference,
            minRoundTripNs = minRtt,
            medianRoundTripNs = median(accepted.map { it.roundTripNs }),
            uncertaintyNs = uncertainty.toLong(),
            sampleCount = accepted.size,
            lastSampleServerNs = lastSample.t2ServerNs,
            lastSampleClientNs = lastSample.midpointClientNs,
        )
    }

    private fun singleSampleFallback(fresh: List<ClockSample>): ClockModel? {
        val sample = fresh.minByOrNull { it.roundTripNs } ?: return null
        return ClockModel(
            offsetNs = sample.offsetNs,
            skewPpm = 0.0,
            referenceClientNs = sample.midpointClientNs,
            minRoundTripNs = sample.roundTripNs,
            medianRoundTripNs = sample.roundTripNs,
            uncertaintyNs = sample.roundTripNs / 2,
            sampleCount = fresh.size,
            lastSampleServerNs = sample.t2ServerNs,
            lastSampleClientNs = sample.midpointClientNs,
        )
    }

    private fun median(values: List<Long>): Long {
        if (values.isEmpty()) return 0L
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) / 2 else sorted[mid]
    }
}

/**
 * The tablet-side timeline service: converts a remote device's capture timestamp into the
 * tablet's monotonic timeline and reports the uncertainty of that conversion.
 */
class CommonTimeline {
    private val models = HashMap<String, ClockModel>()

    fun updateModel(deviceId: String, model: ClockModel?) {
        if (model == null) models.remove(deviceId) else models[deviceId] = model
    }

    fun modelFor(deviceId: String): ClockModel? = models[deviceId]

    fun isSynchronized(deviceId: String): Boolean = models[deviceId] != null

    /** Converts a remote capture timestamp to the local (tablet) timeline. */
    fun toLocal(deviceId: String, remoteTimestampNs: Long): CorrectedTime? {
        val model = models[deviceId] ?: return null
        return CorrectedTime(
            localTimestampNs = model.serverFromClient(remoteTimestampNs),
            uncertaintyNs = model.uncertaintyNs,
            sampleCount = model.sampleCount,
        )
    }

    fun clear() = models.clear()
}

data class CorrectedTime(
    val localTimestampNs: Long,
    /** Worst-case bound of the mapping error, nanoseconds. */
    val uncertaintyNs: Long,
    val sampleCount: Int,
)
