package dev.handtrace.core.synthetic

import dev.handtrace.core.calibration.CalibrationBundle
import dev.handtrace.core.calibration.CheckerboardTarget
import dev.handtrace.core.calibration.IntrinsicCalibrationData
import dev.handtrace.core.calibration.StereoExtrinsicsData
import dev.handtrace.core.geometry.CameraIntrinsics
import dev.handtrace.core.geometry.CameraModel
import dev.handtrace.core.geometry.CameraPose
import dev.handtrace.core.geometry.LensDistortion
import dev.handtrace.core.math.Mat3
import dev.handtrace.core.math.Rotation
import dev.handtrace.core.math.Vec2
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.Handedness
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.LandmarkObservation
import dev.handtrace.core.model.TimestampSource
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Synthetic stereo rig and hand used for
 *  - unit/integration tests with *known* ground truth,
 *  - an on-device self-test that checks the whole reconstruction pipeline without a second
 *    physical camera ("Synthetic stereo self-test" in Settings).
 *
 * This is explicitly synthetic data. It validates the mathematics, not the physics of a real
 * camera pair; measured accuracy on real devices must still be established by the physical
 * validation experiments.
 */
object SyntheticStereo {

    data class Rig(
        val primaryCam: CameraModel,
        val secondaryCam: CameraModel,
        val secondaryPose: CameraPose,
        val bundle: CalibrationBundle,
    ) {
        val baselineMm: Double get() = secondaryPose.translation.norm()
    }

    /**
     * Builds a rig from explicit intrinsics and a rotation/translation of the second camera
     * relative to the first (all metric values in millimetres).
     */
    fun rig(
        imageWidth: Int = 1280,
        imageHeight: Int = 720,
        focalPx: Double = 1000.0,
        primaryDistortion: LensDistortion = LensDistortion.NONE,
        secondaryDistortion: LensDistortion = LensDistortion.NONE,
        secondaryRotationVectorDeg: Vec3 = Vec3(0.0, -6.0, 0.0),
        secondaryTranslationMm: Vec3 = Vec3(300.0, 5.0, 10.0),
        devicePrimary: String = "synthetic_tablet",
        deviceSecondary: String = "synthetic_phone",
        calibratedAtMs: Long = 0L,
    ): Rig {
        val k = CameraIntrinsics(
            fx = focalPx,
            fy = focalPx,
            cx = imageWidth / 2.0,
            cy = imageHeight / 2.0,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
        )
        val primary = CameraModel(k, primaryDistortion)
        val secondary = CameraModel(k, secondaryDistortion)
        val rvec = Vec3(
            secondaryRotationVectorDeg.x * PI / 180.0,
            secondaryRotationVectorDeg.y * PI / 180.0,
            secondaryRotationVectorDeg.z * PI / 180.0,
        )
        val rotation = Rotation.fromRodrigues(rvec)
        val pose = CameraPose(rotation, secondaryTranslationMm)
        val target = CheckerboardTarget()
        val primaryIntrinsic = IntrinsicCalibrationData(
            deviceId = devicePrimary,
            cameraLabel = "synthetic primary",
            cameraId = "synthetic:primary",
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            rotationDegrees = 0,
            fx = k.fx, fy = k.fy, cx = k.cx, cy = k.cy,
            k1 = primaryDistortion.k1, k2 = primaryDistortion.k2,
            p1 = primaryDistortion.p1, p2 = primaryDistortion.p2, k3 = primaryDistortion.k3,
            rmsReprojectionPx = 0.0,
            viewCount = 0,
            target = target,
            calibratedAtEpochMs = calibratedAtMs,
        )
        val secondaryIntrinsic = primaryIntrinsic.copy(
            deviceId = deviceSecondary,
            cameraLabel = "synthetic secondary",
            cameraId = "synthetic:secondary",
            k1 = secondaryDistortion.k1, k2 = secondaryDistortion.k2,
            p1 = secondaryDistortion.p1, p2 = secondaryDistortion.p2, k3 = secondaryDistortion.k3,
        )
        val extrinsics = StereoExtrinsicsData(
            rotationRowMajor = rotation.toList(),
            translationMm = secondaryTranslationMm.toList(),
            rmsReprojectionPx = 0.0,
            pairCount = 0,
            baselineMm = secondaryTranslationMm.norm(),
            calibratedAtEpochMs = calibratedAtMs,
        )
        val bundle = CalibrationBundle(
            id = CalibrationBundle.computeId(primaryIntrinsic, secondaryIntrinsic, extrinsics),
            createdAtEpochMs = calibratedAtMs,
            appVersion = "synthetic",
            primaryDeviceId = devicePrimary,
            secondaryDeviceId = deviceSecondary,
            target = target,
            primary = primaryIntrinsic,
            secondary = secondaryIntrinsic,
            extrinsics = extrinsics,
            rectification = null,
            notes = listOf("Synthetic rig — ground truth known exactly."),
        )
        return Rig(primary, secondary, pose, bundle)
    }

    /**
     * Anatomically plausible right-hand landmark cloud in millimetres, in the primary camera
     * optical frame, centred [distanceMm] in front of the camera.
     */
    fun handPoints(
        distanceMm: Double = 500.0,
        lateralMm: Double = 0.0,
        verticalMm: Double = 0.0,
        scale: Double = 1.0,
        curlDeg: Double = 0.0,
    ): Map<Int, Vec3> {
        val points = HashMap<Int, Vec3>(HandLandmarks.COUNT)
        val origin = Vec3(lateralMm, verticalMm, distanceMm)
        fun put(index: Int, x: Double, y: Double, z: Double) {
            points[index] = origin + Vec3(x * scale, y * scale, z * scale)
        }

        // Palm: wrist at the origin, MCP row 90 mm "up" (-y) and spread along x.
        put(HandLandmarks.WRIST, 0.0, 0.0, 0.0)
        val mcpSpread = listOf(-32.0, -11.0, 11.0, 30.0)
        val fingerLengths = listOf(78.0, 86.0, 80.0, 66.0)
        val indices = listOf(
            HandLandmarks.INDEX_MCP to HandLandmarks.INDEX_PIP,
            HandLandmarks.MIDDLE_MCP to HandLandmarks.MIDDLE_PIP,
            HandLandmarks.RING_MCP to HandLandmarks.RING_PIP,
            HandLandmarks.PINKY_MCP to HandLandmarks.PINKY_PIP,
        )
        val pipIndices = listOf(HandLandmarks.INDEX_DIP, HandLandmarks.MIDDLE_DIP, HandLandmarks.RING_DIP, HandLandmarks.PINKY_DIP)
        val tipIndices = listOf(HandLandmarks.INDEX_TIP, HandLandmarks.MIDDLE_TIP, HandLandmarks.RING_TIP, HandLandmarks.PINKY_TIP)

        for (f in 0 until 4) {
            val (mcp, pip) = indices[f]
            val x = mcpSpread[f]
            val baseY = -90.0
            put(mcp, x, baseY, 0.0)

            // Finger direction: up (-y) with flexion curling toward +z (palm side).
            val length = fingerLengths[f]
            val bend = curlDeg * PI / 180.0
            val seg1 = length * 0.45
            val seg2 = length * 0.30
            val seg3 = length * 0.25
            var y = baseY
            var z = 0.0
            var angle = 0.0
            // proximal phalanx
            y -= seg1 * cos(angle)
            z += seg1 * sin(angle)
            put(pip, x, y, z)
            // middle phalanx
            angle += bend
            y -= seg2 * cos(angle)
            z += seg2 * sin(angle)
            put(pipIndices[f], x, y, z)
            // distal phalanx
            angle += bend
            y -= seg3 * cos(angle)
            z += seg3 * sin(angle)
            put(tipIndices[f], x, y, z)
        }

        // Thumb: from the wrist toward -x with its own chain.
        put(HandLandmarks.THUMB_CMC, -24.0, -18.0, 4.0)
        put(HandLandmarks.THUMB_MCP, -42.0, -32.0, 10.0)
        put(HandLandmarks.THUMB_IP, -56.0, -48.0, 16.0)
        put(HandLandmarks.THUMB_TIP, -64.0, -62.0, 20.0)
        return points
    }

    /** Projects ground-truth points into both cameras; returns ideal (undistorted) pixel positions. */
    fun projectIdeal(rig: Rig, points: Map<Int, Vec3>): Pair<Map<Int, Vec2>, Map<Int, Vec2>> {
        val k1 = rig.primaryCam.intrinsics.matrix
        val k2 = rig.secondaryCam.intrinsics.matrix
        val primary = HashMap<Int, Vec2>()
        val secondary = HashMap<Int, Vec2>()
        for ((index, p) in points) {
            val n1 = Vec3(p.x / p.z, p.y / p.z, 1.0)
            val u1 = k1 * n1
            primary[index] = Vec2(u1.x / u1.z, u1.y / u1.z)
            val cam2 = rig.secondaryPose.rotation.times(p) + rig.secondaryPose.translation
            val n2 = Vec3(cam2.x / cam2.z, cam2.y / cam2.z, 1.0)
            val u2 = k2 * n2
            secondary[index] = Vec2(u2.x / u2.z, u2.y / u2.z)
        }
        return primary to secondary
    }

    /**
     * Builds the two camera observations for a synthetic hand, with optional Gaussian pixel noise
     * and optional lens distortion (applied to the *measured*, i.e. distorted, coordinates).
     */
    fun observations(
        rig: Rig,
        points: Map<Int, Vec3>,
        primaryTimestampNs: Long = 1_000_000_000L,
        secondaryTimestampNs: Long = 1_000_000_000L,
        primaryFrameId: Long = 1L,
        secondaryFrameId: Long = 1L,
        noisePx: Double = 0.0,
        confidence: Double = 0.95,
        random: Random = Random(7),
        primaryDeviceId: String = "synthetic_tablet",
        secondaryDeviceId: String = "synthetic_phone",
        timestampSource: TimestampSource = TimestampSource.SENSOR_HARDWARE,
        handedness: Handedness = Handedness.RIGHT,
    ): Pair<HandObservation, HandObservation> {
        val (idealPrimary, idealSecondary) = projectIdeal(rig, points)
        val w = rig.primaryCam.intrinsics.imageWidth
        val h = rig.primaryCam.intrinsics.imageHeight
        val w2 = rig.secondaryCam.intrinsics.imageWidth
        val h2 = rig.secondaryCam.intrinsics.imageHeight

        fun build(
            ideal: Map<Int, Vec2>,
            cam: CameraModel,
            width: Int,
            height: Int,
            device: String,
            frameId: Long,
            timestampNs: Long,
        ): HandObservation {
            val landmarks = (0 until HandLandmarks.COUNT).mapNotNull { index ->
                val p = ideal[index] ?: return@mapNotNull null
                val noisy = if (noisePx > 0.0) {
                    Vec2(
                        p.x + gaussian(random) * noisePx,
                        p.y + gaussian(random) * noisePx,
                    )
                } else {
                    p
                }
                val normalizedIdeal = cam.intrinsics.normalizedFromPixel(noisy)
                val distorted = cam.distortion.distort(normalizedIdeal)
                val distortedPixel = cam.intrinsics.pixelFromNormalized(distorted)
                LandmarkObservation(
                    index = index,
                    xNorm = distortedPixel.x / width,
                    yNorm = distortedPixel.y / height,
                    confidence = confidence,
                    presence = confidence,
                    visibility = confidence,
                    monocularDepth = Double.NaN,
                )
            }
            return HandObservation(
                deviceId = device,
                frameId = frameId,
                captureTimestampNs = timestampNs,
                timestampSource = timestampSource,
                imageWidth = width,
                imageHeight = height,
                rotationDegrees = 0,
                handedness = handedness,
                handednessScore = 0.95,
                landmarks = landmarks,
                detectedHandCount = 1,
            )
        }

        val primary = build(idealPrimary, rig.primaryCam, w, h, primaryDeviceId, primaryFrameId, primaryTimestampNs)
        val secondary = build(idealSecondary, rig.secondaryCam, w2, h2, secondaryDeviceId, secondaryFrameId, secondaryTimestampNs)
        return primary to secondary
    }

    private fun gaussian(random: Random): Double {
        // Box-Muller
        var u1 = random.nextDouble()
        if (u1 < 1e-12) u1 = 1e-12
        val u2 = random.nextDouble()
        return kotlin.math.sqrt(-2.0 * kotlin.math.ln(u1)) * cos(2.0 * PI * u2)
    }
}
