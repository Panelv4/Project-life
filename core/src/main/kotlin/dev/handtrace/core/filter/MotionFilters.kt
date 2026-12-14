package dev.handtrace.core.filter

import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.HandReconstruction
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow

/** Configuration of the One Euro filter (Casiez et al., CHI 2012). */
data class OneEuroConfig(
    /** Baseline cutoff frequency in Hz: lower = smoother but laggier when still. */
    val minCutoffHz: Double = 1.2,
    /** Speed coefficient: higher = less lag during fast motion. */
    val beta: Double = 0.05,
    /** Cutoff used to smooth the derivative estimate. */
    val derivativeCutoffHz: Double = 1.0,
) {
    companion object {
        val DEFAULT = OneEuroConfig()
        val RESPONSIVE = OneEuroConfig(minCutoffHz = 3.0, beta = 0.2)
        val SMOOTH = OneEuroConfig(minCutoffHz = 0.6, beta = 0.02)
    }
}

/** Single-channel One Euro filter. Timestamps are in seconds. */
class OneEuroFilter(private val config: OneEuroConfig = OneEuroConfig.DEFAULT) {
    private var hasLast = false
    private var lastValue = 0.0
    private var lastTime = 0.0
    private var hasLastDerivative = false
    private var lastDerivative = 0.0

    fun reset() {
        hasLast = false
        hasLastDerivative = false
    }

    fun filter(value: Double, timestampSec: Double): Double {
        if (!value.isFinite()) return value
        if (!hasLast || timestampSec <= lastTime) {
            hasLast = true
            lastValue = value
            lastTime = timestampSec
            lastDerivative = 0.0
            hasLastDerivative = true
            return value
        }
        val dt = timestampSec - lastTime
        val derivative = (value - lastValue) / dt
        val smoothedDerivative = if (hasLastDerivative) alpha(config.derivativeCutoffHz, dt) * derivative +
            (1 - alpha(config.derivativeCutoffHz, dt)) * lastDerivative else derivative

        val cutoff = config.minCutoffHz + config.beta * abs(smoothedDerivative)
        val a = alpha(cutoff, dt)
        val filtered = a * value + (1 - a) * lastValue

        hasLast = true
        lastValue = filtered
        lastTime = timestampSec
        lastDerivative = smoothedDerivative
        hasLastDerivative = true
        return filtered
    }

    private fun alpha(cutoffHz: Double, dt: Double): Double {
        if (cutoffHz <= 0.0 || dt <= 0.0) return 1.0
        val tau = 1.0 / (2.0 * PI * cutoffHz)
        return 1.0 / (1.0 + tau / dt)
    }

    companion object {
        fun smoothingFactor(cutoffHz: Double, dtSec: Double): Double {
            if (cutoffHz <= 0.0 || dtSec <= 0.0) return 1.0
            val tau = 1.0 / (2.0 * PI * cutoffHz)
            return 1.0 / (1.0 + tau / dtSec)
        }
    }
}

/** Simple first-order exponential smoothing with a fixed time constant. */
class ExponentialSmoother(private val timeConstantSec: Double = 0.05) {
    private var value: Double? = null
    private var lastTime = 0.0

    fun reset() {
        value = null
    }

    fun filter(input: Double, timestampSec: Double): Double {
        if (!input.isFinite()) return input
        val previous = value
        if (previous == null || timestampSec <= lastTime) {
            value = input
            lastTime = timestampSec
            return input
        }
        val dt = timestampSec - lastTime
        val a = 1.0 - exp(-dt / timeConstantSec.coerceAtLeast(1e-6))
        val out = previous + a * (input - previous)
        value = out
        lastTime = timestampSec
        return out
    }

    companion object {
        fun weight(dtSec: Double, timeConstantSec: Double): Double {
            if (dtSec <= 0.0 || timeConstantSec <= 0.0) return 1.0
            return 1.0 - exp(-dtSec / timeConstantSec)
        }
    }
}

/**
 * Constant-velocity Kalman filter for one 3D landmark (6 states: position + velocity).
 * Process noise [accelNoiseMmPerSec2] and measurement noise [positionNoiseMm] are exposed so
 * the behaviour can be reasoned about instead of tuned by feel.
 */
class ConstantVelocityKalman3D(
    private val positionNoiseMm: Double = 4.0,
    private val accelNoiseMmPerSec2: Double = 600.0,
) {
    private val x = DoubleArray(6)
    private val p = Array(6) { DoubleArray(6) }
    private var initialized = false
    private var lastTimeSec = 0.0

    fun reset() {
        initialized = false
        for (i in 0 until 6) {
            x[i] = 0.0
            for (j in 0 until 6) p[i][j] = 0.0
        }
    }

    val velocity: Vec3 get() = Vec3(x[3], x[4], x[5])
    val position: Vec3 get() = Vec3(x[0], x[1], x[2])

    fun update(measurement: Vec3, timestampSec: Double): Vec3 {
        if (!initialized || timestampSec <= lastTimeSec) {
            x[0] = measurement.x
            x[1] = measurement.y
            x[2] = measurement.z
            x[3] = 0.0
            x[4] = 0.0
            x[5] = 0.0
            for (i in 0 until 6) for (j in 0 until 6) p[i][j] = 0.0
            p[0][0] = positionNoiseMm * positionNoiseMm
            p[1][1] = positionNoiseMm * positionNoiseMm
            p[2][2] = positionNoiseMm * positionNoiseMm
            p[3][3] = 1e6
            p[4][4] = 1e6
            p[5][5] = 1e6
            initialized = true
            lastTimeSec = timestampSec
            return measurement
        }

        val dt = timestampSec - lastTimeSec
        // Predict
        for (axis in 0 until 3) {
            x[axis] += x[axis + 3] * dt
        }
        val q = accelNoiseMmPerSec2 * accelNoiseMmPerSec2
        for (axis in 0 until 3) {
            val i = axis
            val j = axis + 3
            // F P F^T for a constant-velocity model
            val pii = p[i][i] + dt * (p[i][j] + p[j][i]) + dt * dt * p[j][j]
            val pij = p[i][j] + dt * p[j][j]
            val pjj = p[j][j]
            p[i][i] = pii + q * dt.pow(4) / 4.0
            p[i][j] = pij + q * dt.pow(3) / 2.0
            p[j][i] = p[i][j]
            p[j][j] = pjj + q * dt.pow(2)
        }

        // Update (measurement of position only)
        val r = positionNoiseMm * positionNoiseMm
        for (axis in 0 until 3) {
            val s = p[axis][axis] + r
            if (s <= 0.0) continue
            val k0 = p[axis][axis] / s
            val k1 = p[axis + 3][axis] / s
            val innovation = measurement.component(axis) - x[axis]
            x[axis] += k0 * innovation
            x[axis + 3] += k1 * innovation
            // P <- (I - K H) P
            for (col in 0 until 6) {
                val p0 = p[axis][col]
                val p1 = p[axis + 3][col]
                p[axis][col] = p0 - k0 * p0
                p[axis + 3][col] = p1 - k1 * p0
            }
        }
        lastTimeSec = timestampSec
        return Vec3(x[0], x[1], x[2])
    }
}

private fun Vec3.component(i: Int): Double = when (i) {
    0 -> x
    1 -> y
    2 -> z
    else -> throw IndexOutOfBoundsException("axis $i")
}

enum class FilterMode(val label: String) {
    NONE("none"),
    ONE_EURO("one_euro"),
    EXPONENTIAL("exponential"),
    KALMAN("kalman_cv"),
    ;

    companion object {
        fun parse(raw: String?): FilterMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: ONE_EURO
    }
}

data class FilterSettings(
    val mode: FilterMode = FilterMode.ONE_EURO,
    val oneEuro: OneEuroConfig = OneEuroConfig.DEFAULT,
    val exponentialTimeConstantSec: Double = 0.05,
    val kalmanPositionNoiseMm: Double = 4.0,
    val kalmanAccelNoiseMmPerSec2: Double = 600.0,
)

/** Filtered counterpart of a reconstruction: separate values, raw measurements untouched. */
data class FilteredReconstruction(
    val timestampNs: Long,
    val points: Map<Int, Vec3>,
    /** Landmarks that were valid in the raw reconstruction but deliberately not smoothed yet. */
    val unsmoothed: Set<Int> = emptySet(),
    val mode: FilterMode = FilterMode.ONE_EURO,
) {
    fun point(index: Int): Vec3? = points[index]
    val size: Int get() = points.size

    companion object {
        val EMPTY = FilteredReconstruction(timestampNs = 0L, points = emptyMap(), mode = FilterMode.NONE)
    }
}

/**
 * Applies a configurable filter to the *valid* metric landmarks of each reconstruction.
 *
 * Raw values are never overwritten: the filtered cloud is a separate product, and the filter
 * state is reset for a landmark as soon as it stops being measured so that a gap is never
 * bridged with invented motion.
 */
class HandMotionFilter(private var settings: FilterSettings = FilterSettings()) {

    private val oneEuro = Array(HandLandmarks.COUNT) { Array(3) { OneEuroFilter(settings.oneEuro) } }
    private val exponential = Array(HandLandmarks.COUNT) { Array(3) { ExponentialSmoother(settings.exponentialTimeConstantSec) } }
    private val kalman = Array(HandLandmarks.COUNT) {
        ConstantVelocityKalman3D(settings.kalmanPositionNoiseMm, settings.kalmanAccelNoiseMmPerSec2)
    }
    private val present = BooleanArray(HandLandmarks.COUNT)

    fun updateSettings(newSettings: FilterSettings) {
        settings = newSettings
        reset()
    }

    val currentSettings: FilterSettings get() = settings

    fun reset() {
        for (i in 0 until HandLandmarks.COUNT) {
            for (axis in 0 until 3) {
                oneEuro[i][axis].reset()
                exponential[i][axis].reset()
            }
            kalman[i].reset()
            present[i] = false
        }
    }

    fun filter(reconstruction: HandReconstruction): FilteredReconstruction {
        val timestampSec = reconstruction.primaryTimelineNs / 1_000_000_000.0
        val out = HashMap<Int, Vec3>()
        val unsmoothed = HashSet<Int>()

        for (index in 0 until HandLandmarks.COUNT) {
            val point = reconstruction.point(index)
            if (point == null) {
                if (present[index]) {
                    // Gap: drop the filter state so the next sample starts fresh.
                    for (axis in 0 until 3) {
                        oneEuro[index][axis].reset()
                        exponential[index][axis].reset()
                    }
                    kalman[index].reset()
                    present[index] = false
                }
                continue
            }
            present[index] = true
            val filtered = when (settings.mode) {
                FilterMode.NONE -> point
                FilterMode.ONE_EURO -> Vec3(
                    oneEuro[index][0].filter(point.x, timestampSec),
                    oneEuro[index][1].filter(point.y, timestampSec),
                    oneEuro[index][2].filter(point.z, timestampSec),
                )
                FilterMode.EXPONENTIAL -> Vec3(
                    exponential[index][0].filter(point.x, timestampSec),
                    exponential[index][1].filter(point.y, timestampSec),
                    exponential[index][2].filter(point.z, timestampSec),
                )
                FilterMode.KALMAN -> kalman[index].update(point, timestampSec)
            }
            if (filtered.isFinite()) out[index] = filtered else unsmoothed.add(index)
        }

        return FilteredReconstruction(
            timestampNs = reconstruction.primaryTimelineNs,
            points = out,
            unsmoothed = unsmoothed,
            mode = settings.mode,
        )
    }
}
