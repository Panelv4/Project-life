package dev.handtrace.core.validation

import dev.handtrace.core.diagnostics.Stats
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.recording.FrameRecord
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Analyses behind the physical validation experiments (A–G) described in docs/VALIDATION.md.
 *
 * Everything here is computed from *recorded* data. The functions never invent samples: when a
 * landmark was not reconstructed the frame is simply absent from that statistic, and the reports
 * always carry the number of samples they were computed from so a result cannot be mistaken for
 * more evidence than it is.
 */
object ValidationStudies {

    // ---------------------------------------------------------------- A. static stability

    data class LandmarkStability(
        val landmarkId: Int,
        val samples: Int,
        val meanMm: Vec3?,
        val stdMm: Vec3?,
        val totalStdMm: Double,
        val rangeMm: Double,
    )

    data class StabilityReport(
        val frames: Int,
        val perLandmark: List<LandmarkStability>,
        val meanStdMm: Double,
        val maxStdMm: Double,
        val worstLandmarkId: Int?,
        val meanValidLandmarksPerFrame: Double,
    ) {
        fun summary(): String = when {
            frames == 0 -> "no frames"
            else -> "A. static stability: %d frames, mean landmark σ = %.2f mm, worst %.2f mm (%s), %.1f/21 landmarks valid per frame"
                .format(
                    frames, meanStdMm, maxStdMm,
                    worstLandmarkId?.let { HandLandmarks.name(it) } ?: "-",
                    meanValidLandmarksPerFrame,
                )
        }
    }

    fun staticStability(frames: List<FrameRecord>, landmarkIds: List<Int> = (0 until HandLandmarks.COUNT).toList()): StabilityReport {
        val perLandmark = ArrayList<LandmarkStability>()
        for (id in landmarkIds) {
            val points = frames.mapNotNull { frame ->
                frame.landmarks.firstOrNull { it.id == id && it.isValid }?.let { Vec3(it.xMm!!, it.yMm!!, it.zMm!!) }
            }
            if (points.size < 2) {
                perLandmark.add(LandmarkStability(id, points.size, points.firstOrNull(), null, Double.NaN, Double.NaN))
                continue
            }
            val mean = Vec3(
                points.sumOf { it.x } / points.size,
                points.sumOf { it.y } / points.size,
                points.sumOf { it.z } / points.size,
            )
            val std = Vec3(
                Stats.stdDev(points.map { it.x }),
                Stats.stdDev(points.map { it.y }),
                Stats.stdDev(points.map { it.z }),
            )
            val totalStd = sqrt(std.x * std.x + std.y * std.y + std.z * std.z)
            val range = points.maxOf { it.distanceTo(mean) }
            perLandmark.add(LandmarkStability(id, points.size, mean, std, totalStd, range))
        }
        val withData = perLandmark.filter { it.totalStdMm.isFinite() }
        val meanValid = if (frames.isEmpty()) 0.0 else frames.map { it.validLandmarkCount }.average()
        return StabilityReport(
            frames = frames.size,
            perLandmark = perLandmark,
            meanStdMm = if (withData.isEmpty()) Double.NaN else withData.map { it.totalStdMm }.average(),
            maxStdMm = if (withData.isEmpty()) Double.NaN else withData.maxOf { it.totalStdMm },
            worstLandmarkId = withData.maxByOrNull { it.totalStdMm }?.landmarkId,
            meanValidLandmarksPerFrame = meanValid,
        )
    }

    // ---------------------------------------------------------------- B. known distance / position

    data class DistanceCheck(
        val referenceMm: Double,
        val reconstructedMm: Double,
        val errorMm: Double,
        val relativeErrorPercent: Double,
    )

    data class KnownPositionReport(
        val checks: List<DistanceCheck>,
        val meanAbsoluteErrorMm: Double,
        val rmsErrorMm: Double,
        val meanRelativeErrorPercent: Double,
        val samples: Int,
    ) {
        fun summary(): String = if (samples == 0) {
            "B. no reference measurements recorded"
        } else {
            "B. known distance: %d checks, mean |error| = %.2f mm, RMS = %.2f mm, mean relative error = %.1f %%"
                .format(samples, meanAbsoluteErrorMm, rmsErrorMm, meanRelativeErrorPercent)
        }
    }

    /** Compares reconstructed landmark separations against ruler-measured reference distances. */
    fun knownDistances(measuredPairs: List<Triple<Int, Int, Double>>, frames: List<FrameRecord>): KnownPositionReport {
        val checks = ArrayList<DistanceCheck>()
        for ((a, b, reference) in measuredPairs) {
            val distances = frames.mapNotNull { frame ->
                val pa = frame.landmarks.firstOrNull { it.id == a && it.isValid } ?: return@mapNotNull null
                val pb = frame.landmarks.firstOrNull { it.id == b && it.isValid } ?: return@mapNotNull null
                Vec3(pa.xMm!!, pa.yMm!!, pa.zMm!!).distanceTo(Vec3(pb.xMm!!, pb.yMm!!, pb.zMm!!))
            }
            if (distances.isEmpty()) continue
            val reconstructed = distances.average()
            val error = reconstructed - reference
            checks.add(
                DistanceCheck(
                    referenceMm = reference,
                    reconstructedMm = reconstructed,
                    errorMm = error,
                    relativeErrorPercent = if (abs(reference) < 1e-9) Double.NaN else 100.0 * error / reference,
                ),
            )
        }
        return KnownPositionReport(
            checks = checks,
            meanAbsoluteErrorMm = if (checks.isEmpty()) Double.NaN else checks.map { abs(it.errorMm) }.average(),
            rmsErrorMm = Stats.rms(checks.map { it.errorMm }),
            meanRelativeErrorPercent = if (checks.isEmpty()) Double.NaN
            else checks.mapNotNull { it.relativeErrorPercent.takeIf { v -> v.isFinite() } }.average(),
            samples = checks.size,
        )
    }

    // ---------------------------------------------------------------- C. articulation

    data class AngleRange(val joint: String, val minDeg: Double, val maxDeg: Double, val samples: Int) {
        val rangeDeg: Double get() = maxDeg - minDeg
    }

    data class ArticulationReport(val joints: List<AngleRange>, val frames: Int) {
        fun summary(): String = if (joints.isEmpty()) {
            "C. articulation: no angle data"
        } else {
            "C. articulation: " + joints.joinToString("; ") {
                "%s %.0f-%.0f° (range %.0f°, n=%d)".format(it.joint, it.minDeg, it.maxDeg, it.rangeDeg, it.samples)
            }
        }
    }

    fun articulation(frames: List<FrameRecord>): ArticulationReport {
        val buckets = LinkedHashMap<String, MutableList<Double>>()
        for (frame in frames) {
            for (joint in frame.joints) {
                if (!joint.available) continue
                val value = joint.angleDeg ?: continue
                if (!value.isFinite()) continue
                buckets.getOrPut("${joint.finger}.${joint.joint}") { ArrayList() }.add(value)
            }
        }
        val ranges = buckets.map { (key, values) ->
            AngleRange(key, values.minOrNull() ?: Double.NaN, values.maxOrNull() ?: Double.NaN, values.size)
        }
        return ArticulationReport(ranges, frames.size)
    }

    // ---------------------------------------------------------------- D. rotation / rigidity

    data class RigidityStat(val pair: String, val meanMm: Double, val stdMm: Double, val coefficientOfVariation: Double)

    data class RotationReport(
        val rigidity: List<RigidityStat>,
        val meanCoefficientOfVariation: Double,
        val orientationSamples: Int,
        val maxPairDistanceErrorMm: Double,
    ) {
        fun summary(): String = if (rigidity.isEmpty()) {
            "D. rotation: no data"
        } else {
            "D. hand rotation: mean rigidity CV = %.3f %%, worst pair error = %.2f mm over %d frames"
                .format(meanCoefficientOfVariation * 100.0, maxPairDistanceErrorMm, orientationSamples)
        }
    }

    /** Palm-landmark separations are rigid: their variation bounds the reconstruction's self-consistency. */
    fun rotationConsistency(frames: List<FrameRecord>): RotationReport {
        val pairs = listOf(
            HandLandmarks.WRIST to HandLandmarks.INDEX_MCP,
            HandLandmarks.WRIST to HandLandmarks.PINKY_MCP,
            HandLandmarks.INDEX_MCP to HandLandmarks.PINKY_MCP,
            HandLandmarks.INDEX_MCP to HandLandmarks.MIDDLE_MCP,
            HandLandmarks.MIDDLE_MCP to HandLandmarks.RING_MCP,
        )
        val stats = ArrayList<RigidityStat>()
        var worstError = 0.0
        for ((a, b) in pairs) {
            val distances = frames.mapNotNull { frame ->
                val pa = frame.landmarks.firstOrNull { it.id == a && it.isValid } ?: return@mapNotNull null
                val pb = frame.landmarks.firstOrNull { it.id == b && it.isValid } ?: return@mapNotNull null
                Vec3(pa.xMm!!, pa.yMm!!, pa.zMm!!).distanceTo(Vec3(pb.xMm!!, pb.yMm!!, pb.zMm!!))
            }
            if (distances.size < 2) continue
            val mean = distances.average()
            val std = Stats.stdDev(distances)
            val cv = if (mean > 1e-6) std / mean else Double.NaN
            worstError = maxOf(worstError, distances.maxOf { abs(it - mean) })
            stats.add(RigidityStat("${HandLandmarks.name(a)}-${HandLandmarks.name(b)}", mean, std, cv))
        }
        val withCv = stats.mapNotNull { it.coefficientOfVariation.takeIf { v -> v.isFinite() } }
        return RotationReport(
            rigidity = stats,
            meanCoefficientOfVariation = if (withCv.isEmpty()) Double.NaN else withCv.average(),
            orientationSamples = frames.count { it.wristOrientationDeg != null },
            maxPairDistanceErrorMm = worstError,
        )
    }

    // ---------------------------------------------------------------- E. repeatability

    data class RepeatabilityReport(
        val repetitions: Int,
        val normalizedSamples: Int,
        val meanDeviationMm: Double,
        val maxDeviationMm: Double,
        val perRepetitionRmsMm: List<Double>,
        val meanTrajectoryLengthMm: Double,
    ) {
        fun summary(): String = if (repetitions < 2) {
            "E. repeatability: at least two repeated movements are required (have $repetitions)"
        } else {
            "E. repeatability: %d repetitions, mean deviation from the mean trajectory = %.2f mm, max = %.2f mm"
                .format(repetitions, meanDeviationMm, maxDeviationMm)
        }
    }

    /**
     * Compares repeated executions of the same movement. Trajectories are resampled to the same
     * number of points by arc-length-normalised index so different speeds do not dominate.
     */
    fun repeatability(runs: List<List<Vec3>>, resample: Int = 40): RepeatabilityReport {
        val usable = runs.filter { it.size >= 3 }
        if (usable.size < 2) {
            return RepeatabilityReport(usable.size, 0, Double.NaN, Double.NaN, emptyList(), Double.NaN)
        }
        val resampled = usable.map { resampleTrajectory(it, resample) }
        val mean = (0 until resample).map { i ->
            Vec3(
                resampled.sumOf { it[i].x } / resampled.size,
                resampled.sumOf { it[i].y } / resampled.size,
                resampled.sumOf { it[i].z } / resampled.size,
            )
        }
        var deviations = ArrayList<Double>()
        val perRunRms = ArrayList<Double>()
        for (run in resampled) {
            val deviationsForRun = run.indices.map { run[it].distanceTo(mean[it]) }
            deviations.addAll(deviationsForRun)
            perRunRms.add(sqrt(deviationsForRun.sumOf { it * it } / deviationsForRun.size))
        }
        val lengths = usable.map { traj -> traj.zipWithNext { a, b -> a.distanceTo(b) }.sum() }
        return RepeatabilityReport(
            repetitions = usable.size,
            normalizedSamples = resample,
            meanDeviationMm = deviations.average(),
            maxDeviationMm = deviations.maxOrNull() ?: Double.NaN,
            perRepetitionRmsMm = perRunRms,
            meanTrajectoryLengthMm = lengths.average(),
        )
    }

    fun resampleTrajectory(trajectory: List<Vec3>, samples: Int): List<Vec3> {
        if (trajectory.isEmpty() || samples <= 0) return emptyList()
        if (trajectory.size == 1) return List(samples) { trajectory[0] }
        val cumulative = DoubleArray(trajectory.size)
        for (i in 1 until trajectory.size) {
            cumulative[i] = cumulative[i - 1] + trajectory[i].distanceTo(trajectory[i - 1])
        }
        val total = cumulative.last()
        if (total < 1e-9) {
            // No motion: replicate the average position.
            val mean = Vec3(
                trajectory.sumOf { it.x } / trajectory.size,
                trajectory.sumOf { it.y } / trajectory.size,
                trajectory.sumOf { it.z } / trajectory.size,
            )
            return List(samples) { mean }
        }
        val out = ArrayList<Vec3>(samples)
        for (s in 0 until samples) {
            val target = total * s / (samples - 1.0)
            var i = 1
            while (i < cumulative.size && cumulative[i] < target) i++
            val hi = minOf(i, cumulative.size - 1)
            val lo = maxOf(0, hi - 1)
            val span = cumulative[hi] - cumulative[lo]
            val t = if (span < 1e-12) 0.0 else (target - cumulative[lo]) / span
            out.add(trajectory[lo] + (trajectory[hi] - trajectory[lo]) * t)
        }
        return out
    }

    /** Extracts the trajectory of one landmark from recorded frames (gaps dropped, not interpolated). */
    fun trajectory(frames: List<FrameRecord>, landmarkId: Int): List<Vec3> = frames.mapNotNull { frame ->
        frame.landmarks.firstOrNull { it.id == landmarkId && it.isValid }?.let { Vec3(it.xMm!!, it.yMm!!, it.zMm!!) }
    }

    // ---------------------------------------------------------------- F. occlusion

    data class OcclusionReport(
        val annotatedFrames: Int,
        val expectedOccludedLandmarks: Int,
        val correctlyNonMetric: Int,
        val incorrectlyMetric: Int,
        /** Fraction of annotated-occluded landmarks that were correctly *not* reported as measurements. */
        val detectionRate: Double,
        val falseMeasurementRate: Double,
    ) {
        fun summary(): String = if (annotatedFrames == 0) {
            "F. occlusion: no annotations recorded"
        } else {
            "F. occlusion: %d annotated frames, %d annotated occlusions, %.1f %% correctly withheld, %d falsely reported as measurements"
                .format(annotatedFrames, expectedOccludedLandmarks, detectionRate * 100, incorrectlyMetric)
        }
    }

    /**
     * @param occludedByFrame map of frameIndex -> landmark ids that the operator knows were hidden
     *        from at least one camera during that frame.
     */
    fun occlusion(frames: List<FrameRecord>, occludedByFrame: Map<Long, Set<Int>>): OcclusionReport {
        if (occludedByFrame.isEmpty()) {
            return OcclusionReport(0, 0, 0, 0, Double.NaN, Double.NaN)
        }
        var annotatedFrames = 0
        var expected = 0
        var correct = 0
        var wrong = 0
        for (frame in frames) {
            val annotated = occludedByFrame[frame.frameIndex] ?: continue
            if (annotated.isEmpty()) continue
            annotatedFrames++
            for (id in annotated) {
                expected++
                val record = frame.landmarks.firstOrNull { it.id == id } ?: continue
                if (record.isValid) wrong++ else correct++
            }
        }
        val total = correct + wrong
        return OcclusionReport(
            annotatedFrames = annotatedFrames,
            expectedOccludedLandmarks = expected,
            correctlyNonMetric = correct,
            incorrectlyMetric = wrong,
            detectionRate = if (total == 0) Double.NaN else correct.toDouble() / total,
            falseMeasurementRate = if (total == 0) Double.NaN else wrong.toDouble() / total,
        )
    }

    // ---------------------------------------------------------------- G. synchronisation impact

    data class SeparationBin(
        val lowerMs: Double,
        val upperMs: Double,
        val frames: Int,
        val reliableFraction: Double,
        val meanReprojectionPx: Double,
        val meanValidLandmarks: Double,
        val invalidGeometryFraction: Double,
    )

    data class SyncReport(val bins: List<SeparationBin>, val frames: Int) {
        fun summary(): String = if (bins.none { it.frames > 0 }) {
            "G. synchronisation: no frames"
        } else {
            "G. synchronisation: " + bins.filter { it.frames > 0 }.joinToString("; ") {
                "%.0f-%.0f ms: %d frames, %.0f%% reliable, %.2f px mean residual".format(
                    it.lowerMs, it.upperMs, it.frames, it.reliableFraction * 100, it.meanReprojectionPx,
                )
            }
        }
    }

    fun separationImpact(frames: List<FrameRecord>, binWidthMs: Double = 2.0): SyncReport {
        if (frames.isEmpty()) return SyncReport(emptyList(), 0)
        val grouped = LinkedHashMap<Int, MutableList<FrameRecord>>()
        for (frame in frames) {
            val ms = frame.separationNs / 1_000_000.0
            val bin = (ms / binWidthMs).toInt()
            grouped.getOrPut(bin) { ArrayList() }.add(frame)
        }
        // Report every bin from zero to the largest observed separation: empty bins are the
        // honest statement "no frames were recorded in this regime".
        val maxBin = grouped.keys.maxOrNull() ?: 0
        val bins = (0..maxBin).map { binIndex ->
            val list = grouped[binIndex] ?: emptyList()
            if (list.isEmpty()) {
                return@map SeparationBin(
                    lowerMs = binIndex * binWidthMs,
                    upperMs = (binIndex + 1) * binWidthMs,
                    frames = 0,
                    reliableFraction = Double.NaN,
                    meanReprojectionPx = Double.NaN,
                    meanValidLandmarks = Double.NaN,
                    invalidGeometryFraction = Double.NaN,
                )
            }
            val residuals = list.mapNotNull { frame ->
                val valid = frame.landmarks.filter { it.isValid }
                if (valid.isEmpty()) null else valid.mapNotNull { l ->
                    val a = l.reprojectionPx1
                    val b = l.reprojectionPx2
                    if (a != null && b != null) (a + b) / 2.0 else null
                }.let { if (it.isEmpty()) null else it.average() }
            }
            val invalidGeometry = list.sumOf { frame -> frame.landmarks.count { it.state == "INVALID_GEOMETRY" } }
            val totalLandmarks = list.sumOf { frame -> frame.landmarks.size }
            SeparationBin(
                lowerMs = binIndex * binWidthMs,
                upperMs = (binIndex + 1) * binWidthMs,
                frames = list.size,
                reliableFraction = list.count { it.reliability == "GOOD" || it.reliability == "WARNING" }.toDouble() / list.size,
                meanReprojectionPx = if (residuals.isEmpty()) Double.NaN else residuals.average(),
                meanValidLandmarks = list.map { it.validLandmarkCount }.average(),
                invalidGeometryFraction = if (totalLandmarks == 0) Double.NaN else invalidGeometry.toDouble() / totalLandmarks,
            )
        }
        return SyncReport(bins, frames.size)
    }

    /** Runs every experiment that the supplied recording actually supports. */
    fun fullReport(
        frames: List<FrameRecord>,
        referencePairs: List<Triple<Int, Int, Double>> = emptyList(),
        occludedByFrame: Map<Long, Set<Int>> = emptyMap(),
        repeatedRuns: List<List<Vec3>> = emptyList(),
    ): List<String> = listOf(
        staticStability(frames).summary(),
        knownDistances(referencePairs, frames).summary(),
        articulation(frames).summary(),
        rotationConsistency(frames).summary(),
        repeatability(repeatedRuns).summary(),
        occlusion(frames, occludedByFrame).summary(),
        separationImpact(frames).summary(),
    )
}
