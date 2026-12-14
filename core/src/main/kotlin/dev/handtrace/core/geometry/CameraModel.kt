package dev.handtrace.core.geometry

import dev.handtrace.core.math.Mat3
import dev.handtrace.core.math.Vec2
import dev.handtrace.core.math.Vec3
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Pinhole intrinsics. All values are in pixels of the *analysis image* — the upright
 * image that the camera pipeline (and MediaPipe) actually sees, see
 * docs/COORDINATE_SYSTEMS.md. Calibration is performed in exactly this space.
 */
data class CameraIntrinsics(
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    val imageWidth: Int,
    val imageHeight: Int,
    val skew: Double = 0.0,
) {
    init {
        require(fx.isFinite() && fy.isFinite() && cx.isFinite() && cy.isFinite()) { "intrinsics must be finite" }
        require(fx > 1.0 && fy > 1.0) { "focal lengths must be positive and > 1 px" }
        require(imageWidth > 0 && imageHeight > 0) { "image size must be positive" }
    }

    val matrix: Mat3
        get() = Mat3.of(fx, skew, cx, 0.0, fy, cy, 0.0, 0.0, 1.0)

    /** u = fx * x + skew * y + cx, v = fy * y + cy. */
    fun pixelFromNormalized(n: Vec2): Vec2 =
        Vec2(fx * n.x + skew * n.y + cx, fy * n.y + cy)

    /** Inverse of [pixelFromNormalized] (no lens distortion). */
    fun normalizedFromPixel(p: Vec2): Vec2 =
        Vec2((p.x - cx - skew * ((p.y - cy) / fy)) / fx, (p.y - cy) / fy)

    /** Horizontal field of view in degrees (approximate; uses fx and image width). */
    fun horizontalFovDeg(): Double = 2.0 * kotlin.math.atan(imageWidth / (2.0 * fx)) * 180.0 / Math.PI

    fun verticalFovDeg(): Double = 2.0 * kotlin.math.atan(imageHeight / (2.0 * fy)) * 180.0 / Math.PI

    companion object {
        /**
         * Rough starting guess used to sanity-check calibration results: focal length from
         * an assumed horizontal FOV, principal point at the image centre.
         */
        fun guess(imageWidth: Int, imageHeight: Int, horizontalFovDeg: Double = 65.0): CameraIntrinsics {
            val f = imageWidth / (2.0 * kotlin.math.tan(horizontalFovDeg / 2.0 * Math.PI / 180.0))
            return CameraIntrinsics(f, f, imageWidth / 2.0, imageHeight / 2.0, imageWidth, imageHeight)
        }
    }
}

/**
 * Brown-Conrady radial/tangential distortion (the model produced by OpenCV's
 * `calibrateCamera` with 5 coefficients).
 */
data class LensDistortion(
    val k1: Double = 0.0,
    val k2: Double = 0.0,
    val p1: Double = 0.0,
    val p2: Double = 0.0,
    val k3: Double = 0.0,
) {
    val isZero: Boolean
        get() = k1 == 0.0 && k2 == 0.0 && p1 == 0.0 && p2 == 0.0 && k3 == 0.0

    fun toList(): List<Double> = listOf(k1, k2, p1, p2, k3)

    /** Forward model: ideal normalized coordinates -> distorted normalized coordinates. */
    fun distort(n: Vec2): Vec2 {
        val r2 = n.x * n.x + n.y * n.y
        val r4 = r2 * r2
        val r6 = r4 * r2
        val radial = 1.0 + k1 * r2 + k2 * r4 + k3 * r6
        val xd = n.x * radial + 2.0 * p1 * n.x * n.y + p2 * (r2 + 2.0 * n.x * n.x)
        val yd = n.y * radial + p1 * (r2 + 2.0 * n.y * n.y) + 2.0 * p2 * n.x * n.y
        return Vec2(xd, yd)
    }

    /**
     * Inverse model (distorted normalized -> ideal normalized) solved by fixed-point
     * iteration exactly as OpenCV's `undistortPoints` does. Twenty iterations are far
     * more than needed for realistic phone-lens coefficients; the residual is asserted
     * in [dev.handtrace.core.geometry.DistortionModelTest].
     */
    fun undistort(distorted: Vec2, iterations: Int = 20): Vec2 {
        if (isZero) return distorted
        var x = distorted.x
        var y = distorted.y
        var x0 = distorted.x
        var y0 = distorted.y
        repeat(iterations) {
            val r2 = x * x + y * y
            val r4 = r2 * r2
            val r6 = r4 * r2
            val radial = 1.0 + k1 * r2 + k2 * r4 + k3 * r6
            if (abs(radial) < 1e-12) return@repeat
            x0 = (distorted.x - (2.0 * p1 * x * y + p2 * (r2 + 2.0 * x * x))) / radial
            y0 = (distorted.y - (p1 * (r2 + 2.0 * y * y) + 2.0 * p2 * x * y)) / radial
            if (!x0.isFinite() || !y0.isFinite()) return distorted
            x = x0
            y = y0
        }
        return Vec2(x, y)
    }

    fun magnitudeAt(n: Vec2): Double = (distort(n) - n).norm()

    companion object {
        val NONE = LensDistortion()
    }
}

/**
 * A physical camera: intrinsics + distortion. Pixel coordinates used by HandTrace are
 * always "distorted" measurements as they come out of the sensor; reconstruction first
 * maps them to ideal pixels via [undistortPixel].
 */
data class CameraModel(
    val intrinsics: CameraIntrinsics,
    val distortion: LensDistortion = LensDistortion.NONE,
) {
    fun normalizedFromDistortedPixel(pixel: Vec2): Vec2 =
        distortion.undistort(intrinsics.normalizedFromPixel(pixel))

    /** Ideal (undistorted) pixel coordinates, i.e. what a perfect pinhole camera would see. */
    fun undistortPixel(pixel: Vec2): Vec2 =
        intrinsics.pixelFromNormalized(normalizedFromDistortedPixel(pixel))

    fun isInsideImage(pixel: Vec2, margin: Double = 0.0): Boolean =
        pixel.x >= -margin && pixel.y >= -margin &&
            pixel.x <= intrinsics.imageWidth + margin && pixel.y <= intrinsics.imageHeight + margin

    /** RMS distortion displacement over the image, in pixels — a calibration quality hint. */
    fun meanDistortionPixels(samples: Int = 9): Double {
        if (distortion.isZero) return 0.0
        var acc = 0.0
        var n = 0
        for (i in 1..samples) {
            for (j in 1..samples) {
                val px = intrinsics.imageWidth * i / (samples + 1.0)
                val py = intrinsics.imageHeight * j / (samples + 1.0)
                val ideal = intrinsics.normalizedFromPixel(Vec2(px, py))
                val d = distortion.distort(ideal) - ideal
                acc += VectorMath.norm(d)
                n++
            }
        }
        return if (n == 0) 0.0 else acc / n * intrinsics.fx
    }
}

/** Camera extrinsics mapping world -> camera coordinates: X_cam = R * X_world + t. */
data class CameraPose(val rotation: Mat3, val translation: Vec3) {
    /** Camera centre in world coordinates: C = -R^T t. */
    val center: Vec3
        get() = rotation.transpose().times(translation) * -1.0

    fun toCameraFrame(worldPoint: Vec3): Vec3 = rotation.times(worldPoint) + translation

    fun toWorldFrame(cameraPoint: Vec3): Vec3 = rotation.transpose().times(cameraPoint - translation)

    /** Depth (z coordinate in camera frame) of a world point. */
    fun depthOf(worldPoint: Vec3): Double = toCameraFrame(worldPoint).z

    fun inverse(): CameraPose {
        val rt = rotation.transpose()
        return CameraPose(rt, rt.times(translation) * -1.0)
    }

    fun compose(second: CameraPose): CameraPose =
        CameraPose(second.rotation * rotation, second.rotation.times(translation) + second.translation)

    companion object {
        val IDENTITY = CameraPose(Mat3.identity(), Vec3.ZERO)
    }
}

/** Small helpers to keep vector math readable without widening the public API. */
internal object VectorMath {
    fun norm(v: Vec2): Double = sqrt(v.x * v.x + v.y * v.y)
}
