package dev.handtrace.core.scene

import dev.handtrace.core.math.Quaternion
import dev.handtrace.core.math.Transform
import dev.handtrace.core.math.Vec3
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Conversion between the stereo world (the primary camera's optical frame) and the virtual
 * environment frame.
 *
 * The stereo world, as produced by `StereoReconstructor`, is expressed in the primary camera's optical
 * frame: **X right, Y down, Z forward**, millimetres. A virtual environment has to be built in a frame a
 * human can reason about, so the environment frame is:
 *
 *  * **X** to the camera's right,
 *  * **Y** up (screen-up),
 *  * **Z** away from the camera, into the room,
 *  * origin at the primary camera's optical centre, units of millimetres.
 *
 * The mapping is the sign flip `(x, y, z) → (x, −y, z)`. It is its own inverse, and it preserves
 * lengths and angles, so no measured geometry is distorted by placing it in the environment. Every
 * coordinate that crosses the boundary between "tracking" and "virtual world" passes through this
 * object, which is what keeps both camera observations and the virtual scene in one consistent space.
 */
object EnvironmentFrame {

    /** Camera optical point → environment point. */
    fun fromCamera(point: Vec3): Vec3 = Vec3(point.x, -point.y, point.z)

    /** Environment point → camera optical point (the mapping is an involution). */
    fun toCamera(point: Vec3): Vec3 = Vec3(point.x, -point.y, point.z)

    /** Camera optical direction → environment direction. */
    fun directionFromCamera(direction: Vec3): Vec3 = Vec3(direction.x, -direction.y, direction.z)

    /** Environment direction → camera optical direction. */
    fun directionToCamera(direction: Vec3): Vec3 = Vec3(direction.x, -direction.y, direction.z)

    /** Rotation that turns a camera-optical basis into an environment basis (mirror about X). */
    fun orientationFromCamera(orientation: Quaternion): Quaternion {
        // Mirroring a rotation R gives M R M with M = diag(1, -1, 1); expressed as a quaternion this is
        // (w, -x, y, -z), which is still a proper rotation because M is applied on both sides.
        val n = orientation.normalized()
        return Quaternion(n.w, -n.x, n.y, -n.z).normalized()
    }
}

/** Colour in the core (no Android dependency); components are linear 0..1 per channel. */
data class Rgb(val r: Float, val g: Float, val b: Float) {
    val argb: Int
        get() = (0xFF shl 24) or
            ((r.coerceIn(0f, 1f) * 255).toInt() shl 16) or
            ((g.coerceIn(0f, 1f) * 255).toInt() shl 8) or
            (b.coerceIn(0f, 1f) * 255).toInt()

    fun mix(other: Rgb, t: Double): Rgb {
        val k = t.coerceIn(0.0, 1.0).toFloat()
        return Rgb(r + (other.r - r) * k, g + (other.g - g) * k, b + (other.b - b) * k)
    }

    companion object {
        val WHITE = Rgb(1f, 1f, 1f)
        val BLACK = Rgb(0f, 0f, 0f)
        val TEAL = Rgb(0.224f, 0.882f, 0.69f)
        val BLUE = Rgb(0.478f, 0.635f, 1f)
        val AMBER = Rgb(0.949f, 0.663f, 0.231f)
        val RED = Rgb(0.909f, 0.416f, 0.416f)
        val GREY = Rgb(0.45f, 0.48f, 0.55f)
        val VIOLET = Rgb(0.62f, 0.5f, 0.95f)

        fun of(argb: Int): Rgb = Rgb(
            ((argb shr 16) and 0xFF) / 255f,
            ((argb shr 8) and 0xFF) / 255f,
            (argb and 0xFF) / 255f,
        )
    }
}

/**
 * Result of probing one point against an object's surface, in **world millimetres**.
 *
 * [signedDistanceMm] is positive outside the surface (in front of a pad, outside a box/sphere) and
 * negative when the point has penetrated the surface. Depth is therefore `-signedDistanceMm`, which is
 * what the press engine uses to distinguish "resting on the surface" from "pushing into it".
 */
data class SurfaceProbe(
    val signedDistanceMm: Double,
    val normalWorld: Vec3,
    val surfacePointWorld: Vec3,
    /** Distance from the face boundary (positive inside the face, negative past the edge), mm. */
    val footprintMarginMm: Double,
) {
    val depthMm: Double get() = -signedDistanceMm

    val insideFootprint: Boolean get() = footprintMarginMm >= 0.0

    /** True when the point is within [padMm] of the surface *and* over the face of the object. */
    fun withinPad(padMm: Double): Boolean = insideFootprint && signedDistanceMm <= padMm
}

/** Local-space probe (design units, i.e. millimetres at unit scale). */
data class LocalProbe(
    val signedDistance: Double,
    val normalLocal: Vec3,
    val surfacePointLocal: Vec3,
    val footprintMargin: Double,
)

/**
 * Collision geometry, in local design units (millimetres at scale 1).
 *
 * Three shapes cover every virtual object in the environment: flat pads/keys/buttons ([Plane]), solid
 * volumes ([Box]) and markers/handles ([Sphere]). Probing is analytic — no meshes, no broad-phase — so
 * it costs a handful of floating-point operations per fingertip and cannot be the bottleneck.
 */
sealed interface SurfaceGeometry {

    /** Radius of the geometry's local bounding sphere, used for cheap rejection. */
    val localExtentMm: Double

    fun probe(localPoint: Vec3): LocalProbe

    /**
     * A rectangle lying in the local XY plane, centred at the origin, front face towards +Z.
     * Virtual piano keys, buttons and touch pads are all planes.
     */
    data class Plane(val widthMm: Double, val heightMm: Double) : SurfaceGeometry {
        init {
            require(widthMm > 0.0 && heightMm > 0.0) { "plane must have positive dimensions" }
        }

        override val localExtentMm: Double get() = sqrt((widthMm / 2) * (widthMm / 2) + (heightMm / 2) * (heightMm / 2))

        override fun probe(localPoint: Vec3): LocalProbe {
            val halfW = widthMm / 2
            val halfH = heightMm / 2
            // A pad is one-sided. Anything well behind the face (a hand on the far side of a keyboard, for
            // example) is not near the pad at all, so it must not read as a 100 mm-deep "press".
            if (localPoint.z < -BEHIND_LIMIT_MM) {
                return LocalProbe(
                    signedDistance = -localPoint.z,
                    normalLocal = Vec3.UNIT_Z,
                    surfacePointLocal = Vec3(localPoint.x, localPoint.y, 0.0),
                    footprintMargin = -1.0,
                )
            }
            val clampedX = localPoint.x.coerceIn(-halfW, halfW)
            val clampedY = localPoint.y.coerceIn(-halfH, halfH)
            return LocalProbe(
                signedDistance = localPoint.z,
                normalLocal = Vec3.UNIT_Z,
                surfacePointLocal = Vec3(clampedX, clampedY, 0.0),
                footprintMargin = minOf(halfW - abs(localPoint.x), halfH - abs(localPoint.y)),
            )
        }

        companion object {
            /** Penetrations deeper than this are read as "on the other side", not as a press. */
            const val BEHIND_LIMIT_MM = 40.0
        }
    }

    /** Axis-aligned box centred at the origin. */
    data class Box(val sizeMm: Vec3) : SurfaceGeometry {
        init {
            require(sizeMm.x > 0.0 && sizeMm.y > 0.0 && sizeMm.z > 0.0) { "box must have positive dimensions" }
        }

        override val localExtentMm: Double
            get() {
                val h = half()
                return sqrt(h.x * h.x + h.y * h.y + h.z * h.z)
            }

        private fun half() = Vec3(sizeMm.x / 2, sizeMm.y / 2, sizeMm.z / 2)

        override fun probe(localPoint: Vec3): LocalProbe {
            val h = half()
            val clamped = Vec3(
                localPoint.x.coerceIn(-h.x, h.x),
                localPoint.y.coerceIn(-h.y, h.y),
                localPoint.z.coerceIn(-h.z, h.z),
            )
            val distSq = (localPoint - clamped).squaredNorm()
            val inside = distSq < 1e-12
            val signed = if (inside) {
                // Penetration: negative distance to the nearest face.
                -minOf(h.x - abs(localPoint.x), h.y - abs(localPoint.y), h.z - abs(localPoint.z))
            } else {
                sqrt(distSq)
            }
            val normal = if (inside) {
                val dx = h.x - abs(localPoint.x)
                val dy = h.y - abs(localPoint.y)
                val dz = h.z - abs(localPoint.z)
                when {
                    dx <= dy && dx <= dz -> Vec3(if (localPoint.x >= 0) 1.0 else -1.0, 0.0, 0.0)
                    dy <= dz -> Vec3(0.0, if (localPoint.y >= 0) 1.0 else -1.0, 0.0)
                    else -> Vec3(0.0, 0.0, if (localPoint.z >= 0) 1.0 else -1.0)
                }
            } else {
                (localPoint - clamped).normalized()
            }
            return LocalProbe(
                signedDistance = signed,
                normalLocal = normal,
                surfacePointLocal = clamped,
                footprintMargin = minOf(h.x - abs(localPoint.x), h.y - abs(localPoint.y), h.z - abs(localPoint.z)),
            )
        }
    }

    /** Sphere centred at the origin (handles, markers). */
    data class Sphere(val radiusMm: Double) : SurfaceGeometry {
        init {
            require(radiusMm > 0.0) { "sphere must have a positive radius" }
        }

        override val localExtentMm: Double get() = radiusMm

        override fun probe(localPoint: Vec3): LocalProbe {
            val distance = localPoint.norm()
            val normal = if (distance > 1e-9) localPoint / distance else Vec3.UNIT_Z
            return LocalProbe(
                signedDistance = distance - radiusMm,
                normalLocal = normal,
                surfacePointLocal = normal * radiusMm,
                footprintMargin = radiusMm - distance,
            )
        }
    }
}

/** What an object can do; the interaction and manipulation engines act only on these flags. */
enum class ObjectCapability {
    /** Reacts to fingertip presses (keys, buttons, pads). */
    PRESSABLE,

    /** Can be grabbed, moved, rotated and resized. */
    GRABBABLE,

    /** Can be selected by the hand for manipulation. */
    SELECTABLE,
}

/** Kinds are descriptive metadata for the UI/renderer; behaviour comes from [ObjectCapability]. */
enum class ObjectKind { PAD, KEY, BUTTON, BLOCK, SPHERE, HANDLE, DECOR }

/**
 * One virtual object in the environment: a transform (position, orientation, uniform scale), collision
 * geometry, an appearance and the capabilities the engines are allowed to exercise.
 *
 * Scale is deliberately **uniform** (one factor for all axes). Non-uniform scale would make surface
 * normals and penetration depths ambiguous under rotation, and every manipulation gesture that resizes
 * an object would then have to special-case shear. Uniform scaling keeps the geometry exact.
 */
data class SceneObject(
    val id: String,
    val label: String,
    val kind: ObjectKind,
    val geometry: SurfaceGeometry,
    val transform: Transform = Transform.IDENTITY,
    val color: Rgb = Rgb.TEAL,
    val pressedColor: Rgb = Rgb.AMBER,
    val capabilities: Set<ObjectCapability> = setOf(ObjectCapability.PRESSABLE),
    val visible: Boolean = true,
    val locked: Boolean = false,
    val metadata: Map<String, String> = emptyMap(),
) {
    init {
        require(id.isNotBlank()) { "object id must not be blank" }
    }

    /** Uniform scale factor (all three axes are kept equal, see the class comment). */
    val scaleFactor: Double
        get() {
            val s = transform.scale
            return (abs(s.x) + abs(s.y) + abs(s.z)) / 3.0
        }

    val isPressable: Boolean get() = ObjectCapability.PRESSABLE in capabilities
    val isGrabbable: Boolean get() = ObjectCapability.GRABBABLE in capabilities
    val isSelectable: Boolean get() = ObjectCapability.SELECTABLE in capabilities

    /** World-space bounding radius (mm) of the scaled geometry. */
    val boundingRadiusMm: Double get() = geometry.localExtentMm * scaleFactor

    fun withTransform(newTransform: Transform): SceneObject = copy(
        transform = newTransform.copy(
            scale = Vec3(
                newTransform.scale.x.coerceAtLeast(MIN_SCALE),
                newTransform.scale.y.coerceAtLeast(MIN_SCALE),
                newTransform.scale.z.coerceAtLeast(MIN_SCALE),
            ),
            orientation = newTransform.orientation.normalized(),
        ),
    )

    fun translatedBy(delta: Vec3): SceneObject = withTransform(transform.translateBy(delta))

    fun rotatedBy(delta: Quaternion, pivot: Vec3 = transform.position): SceneObject =
        withTransform(transform.rotateBy(delta, pivot))

    fun scaledBy(factor: Double): SceneObject {
        val clamped = factor.coerceIn(0.05, 20.0)
        return withTransform(transform.withScale(transform.scale * clamped))
    }

    /** Probe a world point against this object's surface. */
    fun probe(worldPoint: Vec3): SurfaceProbe {
        val local = transform.toLocal(worldPoint)
        val localProbe = geometry.probe(local)
        val scale = scaleFactor
        return SurfaceProbe(
            signedDistanceMm = localProbe.signedDistance * scale,
            normalWorld = transform.orientation.rotate(localProbe.normalLocal).normalized(),
            surfacePointWorld = transform.toWorld(localProbe.surfacePointLocal),
            footprintMarginMm = localProbe.footprintMargin * scale,
        )
    }

    /** Signed distance from [worldPoint] to the surface (negative inside), mm. */
    fun distanceTo(worldPoint: Vec3): Double = probe(worldPoint).signedDistanceMm

    /** Cheap centre distance used to reject objects before probing. */
    fun centreDistanceTo(worldPoint: Vec3): Double = transform.position.distanceTo(worldPoint)

    companion object {
        const val MIN_SCALE = 0.05

        /** Convenience: a pressable flat pad facing the camera. */
        fun pad(
            id: String,
            label: String,
            widthMm: Double,
            heightMm: Double,
            position: Vec3,
            color: Rgb = Rgb.TEAL,
            kind: ObjectKind = ObjectKind.PAD,
            orientation: Quaternion = Quaternion.IDENTITY,
            capabilities: Set<ObjectCapability> = setOf(ObjectCapability.PRESSABLE, ObjectCapability.SELECTABLE),
            metadata: Map<String, String> = emptyMap(),
        ): SceneObject = SceneObject(
            id = id,
            label = label,
            kind = kind,
            geometry = SurfaceGeometry.Plane(widthMm, heightMm),
            transform = Transform(position = position, orientation = orientation),
            color = color,
            capabilities = capabilities,
            metadata = metadata,
        )

        /** Convenience: a grabbable solid box. */
        fun block(
            id: String,
            label: String,
            sizeMm: Vec3,
            position: Vec3,
            color: Rgb = Rgb.BLUE,
            orientation: Quaternion = Quaternion.IDENTITY,
        ): SceneObject = SceneObject(
            id = id,
            label = label,
            kind = ObjectKind.BLOCK,
            geometry = SurfaceGeometry.Box(sizeMm),
            transform = Transform(position = position, orientation = orientation),
            color = color,
            capabilities = setOf(ObjectCapability.GRABBABLE, ObjectCapability.SELECTABLE),
        )

        fun sphere(
            id: String,
            label: String,
            radiusMm: Double,
            position: Vec3,
            color: Rgb = Rgb.AMBER,
        ): SceneObject = SceneObject(
            id = id,
            label = label,
            kind = ObjectKind.SPHERE,
            geometry = SurfaceGeometry.Sphere(radiusMm),
            transform = Transform(position = position),
            color = color,
            capabilities = setOf(ObjectCapability.GRABBABLE, ObjectCapability.SELECTABLE),
        )
    }
}

/**
 * The object registry: the only place virtual objects live.
 *
 * Adding a new kind of virtual instrument or tool means registering objects here (and optionally an
 * event listener); the tracking, collision and interaction engines never change. Objects keep their
 * identity and transform for the lifetime of the scene, which is what makes "scene persistence" and
 * manipulation across many frames meaningful.
 */
class Scene {

    private val objects = LinkedHashMap<String, SceneObject>()

    /** Bumped on every structural or transform change, so renderers can skip redundant work. */
    var revision: Long = 0L
        private set

    val size: Int get() = objects.size

    fun register(obj: SceneObject): SceneObject {
        objects[obj.id] = obj
        revision++
        return obj
    }

    fun registerAll(vararg objs: SceneObject) {
        objs.forEach { register(it) }
    }

    fun registerAll(objs: Collection<SceneObject>) {
        objs.forEach { register(it) }
    }

    fun remove(id: String): SceneObject? {
        val removed = objects.remove(id)
        if (removed != null) revision++
        return removed
    }

    fun get(id: String): SceneObject? = objects[id]

    fun contains(id: String): Boolean = objects.containsKey(id)

    fun all(): List<SceneObject> = objects.values.toList()

    fun visible(): List<SceneObject> = objects.values.filter { it.visible }

    fun pressable(): List<SceneObject> = objects.values.filter { it.isPressable && it.visible }

    fun grabbable(): List<SceneObject> = objects.values.filter { it.isGrabbable && it.visible && !it.locked }

    fun withCapability(capability: ObjectCapability): List<SceneObject> =
        objects.values.filter { capability in it.capabilities && it.visible }

    fun byKind(kind: ObjectKind): List<SceneObject> = objects.values.filter { it.kind == kind }

    /** Replaces an object's state (transform, colour, visibility). Unknown ids are ignored. */
    fun update(id: String, update: (SceneObject) -> SceneObject): SceneObject? {
        val current = objects[id] ?: return null
        val next = update(current)
        objects[id] = next
        revision++
        return next
    }

    fun clear() {
        objects.clear()
        revision++
    }

    /**
     * Every object whose surface is within [maxDistanceMm] of [point], nearest first.
     * Objects are rejected by bounding radius first, then probed exactly.
     */
    fun near(point: Vec3, maxDistanceMm: Double, predicate: (SceneObject) -> Boolean = { true }): List<Pair<SceneObject, SurfaceProbe>> {
        val hits = ArrayList<Pair<SceneObject, SurfaceProbe>>()
        for (obj in objects.values) {
            if (!obj.visible || !predicate(obj)) continue
            if (obj.centreDistanceTo(point) - obj.boundingRadiusMm > maxDistanceMm) continue
            val probe = obj.probe(point)
            if (probe.signedDistanceMm <= maxDistanceMm) hits.add(obj to probe)
        }
        hits.sortBy { it.second.signedDistanceMm }
        return hits
    }

    /** Nearest object (by surface distance) within [maxDistanceMm], or null. */
    fun nearest(point: Vec3, maxDistanceMm: Double, predicate: (SceneObject) -> Boolean = { true }): Pair<SceneObject, SurfaceProbe>? =
        near(point, maxDistanceMm, predicate).firstOrNull()
}
