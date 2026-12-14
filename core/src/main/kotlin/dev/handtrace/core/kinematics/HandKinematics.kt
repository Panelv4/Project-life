package dev.handtrace.core.kinematics

import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.Finger
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.HandReconstruction
import dev.handtrace.core.model.JointAngle
import dev.handtrace.core.model.JointAngleKind
import dev.handtrace.core.model.LandmarkValidity
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Finger joint angles from reconstructed 3D landmarks.
 *
 * For each joint vertex `b` with neighbouring landmarks `a` and `c` the angle is
 * `arccos((u . v) / (|u| |v|))` where `u = a - b` and `v = c - b`. Degenerate bones (zero
 * length) and non-finite inputs produce an *unavailable* angle (NaN) rather than a fabricated
 * zero, and the landmark validity that caused the gap is reported alongside it.
 */
class JointAngleCalculator(private val kind: JointAngleKind = JointAngleKind.FLEXION) {

    fun compute(
        reconstruction: HandReconstruction,
        kind: JointAngleKind = this.kind,
    ): List<JointAngle> {
        val points = reconstruction.validPoints
        return computeFromPoints(points, kind) { index -> reconstruction.state(index) }
    }

    /**
     * Computes angles from an arbitrary point cloud (used for filtered clouds, calibration
     * checks and the synthetic self-test). [stateOf] supplies the validity of a landmark.
     */
    fun computeFromPoints(
        points: Map<Int, Vec3>,
        kind: JointAngleKind = this.kind,
        stateOf: (Int) -> LandmarkValidity = { if (points.containsKey(it)) LandmarkValidity.VALID else LandmarkValidity.TEMPORARILY_MISSING },
    ): List<JointAngle> {
        val out = ArrayList<JointAngle>(15)
        for (finger in Finger.entries) {
            val chain = finger.chain
            for (j in 1 until chain.size - 1) {
                val previous = chain[j - 1]
                val vertex = chain[j]
                val next = chain[j + 1]
                val jointName = finger.jointNames[j - 1]
                val pPrev = points[previous]
                val pVertex = points[vertex]
                val pNext = points[next]
                if (pPrev == null || pVertex == null || pNext == null) {
                    val missing = listOf(previous, vertex, next).firstOrNull { !points.containsKey(it) } ?: vertex
                    out.add(
                        JointAngle(
                            finger = finger,
                            joint = jointName,
                            vertexIndex = vertex,
                            valueDeg = Double.NaN,
                            kind = kind,
                            validity = stateOf(missing).let {
                                if (it == LandmarkValidity.VALID) LandmarkValidity.TEMPORARILY_MISSING else it
                            },
                        ),
                    )
                    continue
                }
                val u = pPrev - pVertex
                val v = pNext - pVertex
                val angleRad = Vec3.angleBetween(u, v)
                if (!angleRad.isFinite()) {
                    out.add(
                        JointAngle(
                            finger = finger,
                            joint = jointName,
                            vertexIndex = vertex,
                            valueDeg = Double.NaN,
                            kind = kind,
                            validity = LandmarkValidity.INVALID_GEOMETRY,
                        ),
                    )
                    continue
                }
                val vectorDeg = angleRad * 180.0 / PI
                val value = if (kind == JointAngleKind.FLEXION) 180.0 - vectorDeg else vectorDeg
                out.add(
                    JointAngle(
                        finger = finger,
                        joint = jointName,
                        vertexIndex = vertex,
                        valueDeg = value,
                        kind = kind,
                        validity = LandmarkValidity.VALID,
                    ),
                )
            }
        }
        return out
    }

    /** Mean flexion per finger over the available joints; NaN when a finger has no data. */
    fun fingerFlexion(points: Map<Int, Vec3>): Map<Finger, Double> {
        val angles = computeFromPoints(points)
        return Finger.entries.associateWith { finger ->
            val values = angles.filter { it.finger == finger && it.available }.map { it.valueDeg }
            if (values.isEmpty()) Double.NaN else values.average()
        }
    }
}

/** Per-frame motion quantities derived from consecutive reconstructions. */
data class FrameMotion(
    val timestampNs: Long,
    /** Landmark velocity in mm/s (world/stereo frame) — only for landmarks measured in both frames. */
    val velocities: Map<Int, Vec3> = emptyMap(),
    val speeds: Map<Int, Double> = emptyMap(),
    /** Angular velocity per "finger.joint" key, deg/s. */
    val jointAngularVelocities: Map<String, Double> = emptyMap(),
    val wristSpeedMmPerSec: Double = Double.NaN,
    val meanFingertipSpeedMmPerSec: Double = Double.NaN,
    val fingertips: Map<Int, Vec3> = emptyMap(),
    /** Roll / pitch / yaw of the hand frame relative to the stereo frame, degrees. */
    val wristOrientationDeg: Vec3? = null,
    /** Distance wrist -> middle fingertip, mm. */
    val handSpanMm: Double = Double.NaN,
    /** Distance index MCP -> pinky MCP, mm. */
    val palmWidthMm: Double = Double.NaN,
) {
    val hasMotion: Boolean get() = velocities.isNotEmpty()
}

/**
 * Stateful motion derivation: velocities, fingertip positions, joint angular velocities,
 * wrist orientation and simple hand-size sanity metrics.
 *
 * Velocities are only produced when both frames measured the same landmark, so a reacquired
 * landmark never shows a huge spurious velocity after a gap.
 */
class MotionAnalyzer(private val maxGapNs: Long = 400_000_000L) {

    private var previousPoints: Map<Int, Vec3> = emptyMap()
    private var previousTimestampNs: Long = 0L
    private var previousAngles: Map<String, Double> = emptyMap()
    private var hasPrevious = false

    fun reset() {
        previousPoints = emptyMap()
        previousAngles = emptyMap()
        hasPrevious = false
        previousTimestampNs = 0L
    }

    fun update(
        reconstruction: HandReconstruction,
        joints: List<JointAngle>,
        timestampNs: Long = reconstruction.primaryTimelineNs,
    ): FrameMotion {
        val points = reconstruction.validPoints
        val fingertips = HashMap<Int, Vec3>()
        for (tipIndex in HandLandmarks.TIPS) {
            val tip = points[tipIndex] ?: continue
            fingertips[tipIndex] = tip
        }

        val span = computeSpan(points)
        val palmWidth = points[HandLandmarks.INDEX_MCP]?.let { a ->
            points[HandLandmarks.PINKY_MCP]?.let { b -> a.distanceTo(b) }
        } ?: Double.NaN

        val wristOrientation = reconstruction.handFrame?.let { frame ->
            orientationDeg(frame.xAxis, frame.yAxis, frame.zAxis)
        }

        var wristSpeed = Double.NaN
        var meanTipSpeed = Double.NaN
        val velocities = HashMap<Int, Vec3>()
        val speeds = HashMap<Int, Double>()
        val angularVelocities = HashMap<String, Double>()

        val dtNs = timestampNs - previousTimestampNs
        val dt = dtNs / 1_000_000_000.0
        val usableDt = hasPrevious && dtNs > 0 && dtNs <= maxGapNs && dt > 1e-4

        if (usableDt) {
            for ((index, point) in points) {
                val previous = previousPoints[index] ?: continue
                val v = (point - previous) / dt
                velocities[index] = v
                speeds[index] = v.norm()
            }
            wristSpeed = speeds[HandLandmarks.WRIST] ?: Double.NaN
            val tipSpeeds = HandLandmarks.TIPS.toList().mapNotNull { speeds[it] }
            if (tipSpeeds.isNotEmpty()) meanTipSpeed = tipSpeeds.average()

            for (angle in joints) {
                if (!angle.available) continue
                val key = key(angle)
                val previousAngle = previousAngles[key] ?: continue
                angularVelocities[key] = (angle.valueDeg - previousAngle) / dt
            }
        }

        previousPoints = points
        previousTimestampNs = timestampNs
        previousAngles = joints.filter { it.available }.associate { key(it) to it.valueDeg }
        hasPrevious = true

        return FrameMotion(
            timestampNs = timestampNs,
            velocities = velocities,
            speeds = speeds,
            jointAngularVelocities = angularVelocities,
            wristSpeedMmPerSec = wristSpeed,
            meanFingertipSpeedMmPerSec = meanTipSpeed,
            fingertips = fingertips,
            wristOrientationDeg = wristOrientation,
            handSpanMm = span,
            palmWidthMm = palmWidth,
        )
    }

    private fun computeSpan(points: Map<Int, Vec3>): Double {
        val wrist = points[HandLandmarks.WRIST] ?: return Double.NaN
        val middleTip = points[HandLandmarks.MIDDLE_TIP] ?: return Double.NaN
        return wrist.distanceTo(middleTip)
    }

    companion object {
        fun key(angle: JointAngle): String = "${angle.finger.displayName}.${angle.joint}"

        /**
         * Roll / pitch / yaw of the hand frame expressed in the stereo frame (degrees).
         * Uses the intrinsic Z-Y-X convention (yaw about stereo Z, pitch about Y, roll about X).
         */
        fun orientationDeg(xAxis: Vec3, yAxis: Vec3, zAxis: Vec3): Vec3 {
            // Rotation matrix columns are the hand axes in stereo coordinates.
            val r00 = xAxis.x
            val r10 = xAxis.y
            val r20 = xAxis.z
            val r21 = yAxis.z
            val r22 = zAxis.z
            val pitch = atan2(-r20, sqrt(r00 * r00 + r10 * r10))
            val roll = atan2(r21, r22)
            val yaw = atan2(r10, r00)
            return Vec3(roll * 180.0 / PI, pitch * 180.0 / PI, yaw * 180.0 / PI)
        }
    }
}
