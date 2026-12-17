package dev.handtrace.core.reconstruction

import dev.handtrace.core.math.Mat3
import dev.handtrace.core.model.HandFrame
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.StereoLandmark

/**
 * Builds the hand coordinate frame from reconstructed landmark points.
 *
 * Shared by the stereo and the monocular reconstructor so that a frame means the same thing whichever
 * path produced it: origin at the wrist, x towards the little finger, y towards the fingertips,
 * z = x × y (palm normal, right-handed). See docs/COORDINATE_SYSTEMS.md.
 *
 * Requires the wrist, index MCP and pinky MCP; returns null when any of them has no metric point.
 */
internal fun buildHandFrameFromPoints(landmarks: List<StereoLandmark>): HandFrame? {
    val points = landmarks.filter { it.isMetric }.associate { it.index to it.point!! }
    val wrist = points[HandLandmarks.WRIST] ?: return null
    val indexMcp = points[HandLandmarks.INDEX_MCP] ?: return null
    val pinkyMcp = points[HandLandmarks.PINKY_MCP] ?: return null
    val middleMcp = points[HandLandmarks.MIDDLE_MCP]

    val xRaw = pinkyMcp - indexMcp
    if (xRaw.norm() < 1e-6) return null
    val xAxis = xRaw.normalized()

    val forwardSource = middleMcp ?: ((indexMcp + pinkyMcp) * 0.5)
    val yRaw = forwardSource - wrist
    val zRaw = xAxis.cross(yRaw)
    if (zRaw.norm() < 1e-9) return null
    val zAxis = zRaw.normalized()
    val yAxis = zAxis.cross(xAxis).normalized()

    return HandFrame(
        originMm = wrist,
        xAxis = xAxis,
        yAxis = yAxis,
        zAxis = zAxis,
        rotation = Mat3.columns(xAxis, yAxis, zAxis),
        supportPoints = 3 + (if (middleMcp != null) 1 else 0),
    )
}
