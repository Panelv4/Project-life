package dev.handtrace.app.visualization

import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.LandmarkValidity
import dev.handtrace.core.recording.FilteredPointRecord
import dev.handtrace.core.recording.FrameRecord
import dev.handtrace.core.recording.Landmark3DRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackMapperTest {

    private fun frame(
        validLandmarks: Int = 21,
        filteredPoints: Int = 2,
        reliability: String = "GOOD",
    ): FrameRecord {
        val landmarks = (0 until HandLandmarks.COUNT).map { index ->
            val valid = index < validLandmarks
            Landmark3DRecord(
                id = index,
                name = HandLandmarks.name(index),
                state = if (valid) "valid" else "occluded",
                xMm = if (valid) index * 1.0 else null,
                yMm = if (valid) index * 2.0 else null,
                zMm = if (valid) 500.0 else null,
                confidence = if (valid) 0.9 else 0.0,
            )
        }
        val filtered = (0 until filteredPoints).map { index ->
            FilteredPointRecord(id = index, xMm = 1.0, yMm = 2.0, zMm = 3.0)
        }
        return FrameRecord(
            frameIndex = 7L,
            timestampNs = 1_000_000_000L,
            secondaryTimestampNs = 1_002_000_000L,
            separationNs = 2_000_000L,
            syncUncertaintyNs = 1_000_000L,
            reliability = reliability,
            landmarks = landmarks,
            filtered = filtered,
            validLandmarkCount = validLandmarks,
        )
    }

    @Test
    fun rawModeDrawsOnlyMeasuredLandmarks() {
        val render = PlaybackMapper.toRenderFrame(frame(validLandmarks = 18), filtered = false)
        assertEquals(18, render.points.size)
        assertFalse("missing landmark must not be drawn", render.points.containsKey(18))
        assertEquals(LandmarkValidity.OCCLUDED, render.states[18])
        assertEquals(LandmarkValidity.VALID, render.states[0])
        assertEquals(500.0, render.points.getValue(0).z, 1e-9)
    }

    @Test
    fun filteredModeUsesRecordedFilteredTrajectory() {
        val render = PlaybackMapper.toRenderFrame(frame(filteredPoints = 5), filtered = true)
        assertEquals(5, render.points.size)
        // Filtered coordinates are what was recorded, never a re-computation.
        assertEquals(3.0, render.points.getValue(4).z, 1e-9)
    }

    @Test
    fun unknownStateFallsBackToMissingInsteadOfValid() {
        assertEquals(LandmarkValidity.TEMPORARILY_MISSING, PlaybackMapper.parseState("something_new"))
        assertEquals(LandmarkValidity.INVALID_GEOMETRY, PlaybackMapper.parseState("INVALID_GEOMETRY"))
        assertEquals(LandmarkValidity.LOW_CONFIDENCE, PlaybackMapper.parseState("low_confidence"))
    }

    @Test
    fun describeMentionsSeparationAndReliability() {
        val text = PlaybackMapper.describe(frame(reliability = "WARNING"))
        assertTrue(text, text.contains("frame 7"))
        assertTrue(text, text.contains("2.00 ms"))
        assertTrue(text, text.contains("WARNING"))
    }
}
