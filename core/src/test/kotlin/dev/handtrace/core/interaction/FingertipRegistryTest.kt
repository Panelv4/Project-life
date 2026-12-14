package dev.handtrace.core.interaction

import dev.handtrace.core.math.Quaternion
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.Finger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fingertip identity, smoothing and loss handling. */
class FingertipRegistryTest {

    private val id = FingertipId(0, Finger.INDEX)

    @Test
    fun `identity is anatomical and stable across loss`() {
        val registry = FingertipRegistry()
        var now = 0L
        registry.update(mapOf(id to Vec3(0.0, 0.0, 500.0)), now)
        assertTrue(registry.isVisible(id))
        now += 500
        val lost = registry.update(emptyMap(), now)
        assertFalse(lost.first { it.id == id }.visible)
        now += 100
        val recovered = registry.update(mapOf(id to Vec3(30.0, 0.0, 470.0)), now)
        val sample = recovered.first { it.id == id }
        assertTrue(sample.visible)
        assertEquals(id, sample.id)
        assertEquals(1, registry.lostCount)
        assertEquals(1, registry.visibleSamples().size)
    }

    @Test
    fun `sub millimetre jitter is damped instead of followed`() {
        val registry = FingertipRegistry()
        var now = 0L
        val base = Vec3(0.0, 0.0, 500.0)
        registry.update(mapOf(id to base), now)
        var maxDeviation = 0.0
        repeat(60) { i ->
            now += 16
            val jitter = Vec3(if (i % 2 == 0) 1.4 else -1.4, 0.0, 0.0)
            val sample = registry.update(mapOf(id to base + jitter), now).first { it.id == id }
            maxDeviation = maxOf(maxDeviation, (sample.position - base).norm())
        }
        assertTrue("smoothed jitter stays well under the raw 1.4 mm, was $maxDeviation", maxDeviation < 0.8)
    }

    @Test
    fun `real motion is followed closely`() {
        val registry = FingertipRegistry()
        var now = 0L
        var position = Vec3(0.0, 0.0, 600.0)
        registry.update(mapOf(id to position), now)
        repeat(20) {
            now += 16
            position -= Vec3(0.0, 0.0, 8.0) // 500 mm/s
            registry.update(mapOf(id to position), now)
        }
        val sample = registry.get(id)!!
        assertEquals(position.z, sample.position.z, 3.0)
        assertTrue("velocity is reported", sample.velocityMmPerSec > 300.0)
    }

    @Test
    fun `impossible teleports are rejected as glitches`() {
        val registry = FingertipRegistry()
        var now = 0L
        val start = Vec3(0.0, 0.0, 500.0)
        registry.update(mapOf(id to start), now)
        now += 16
        registry.update(mapOf(id to Vec3(0.0, 0.0, 900.0)), now) // 25 000 mm/s
        assertEquals(1, registry.glitchCount)
        assertEquals(start.z, registry.get(id)!!.position.z, 1e-6)
    }

    @Test
    fun `a recovered fingertip is adopted immediately rather than interpolated`() {
        val registry = FingertipRegistry()
        var now = 0L
        registry.update(mapOf(id to Vec3(0.0, 0.0, 500.0)), now)
        now += 400
        registry.update(emptyMap(), now) // lost
        now += 100
        val far = Vec3(120.0, 0.0, 500.0)
        registry.update(mapOf(id to far), now)
        // The jump is larger than the reacquire threshold: history is dropped, no interpolated glide.
        assertEquals(far.x, registry.get(id)!!.position.x, 1e-6)
    }

    @Test
    fun `hand pose needs only the landmarks that exist`() {
        val pose = HandPose.of(
            palmCentre = Vec3(0.0, 0.0, 500.0),
            xAxis = Vec3(1.0, 0.0, 0.0),
            yAxis = Vec3(0.0, 1.0, 0.0),
            zAxis = Vec3(0.0, 0.0, 1.0),
            thumbTip = Vec3(0.0, 0.0, 480.0),
            indexTip = Vec3(20.0, 0.0, 480.0),
            middleTip = null,
            pinkyTip = null,
        )
        assertEquals(Quaternion.IDENTITY.w, pose.orientation.w, 1e-9)
        assertEquals(20.0, pose.pinchDistanceMm!!, 1e-9)
        assertTrue(pose.pinchClosed)
        assertEquals(null, pose.fingerSpreadMm)
    }
}
