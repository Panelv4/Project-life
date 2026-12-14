package dev.handtrace.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandTopologyTest {

    @Test
    fun landmarkIndicesMatchMediaPipe() {
        assertEquals(0, HandLandmarks.WRIST)
        assertEquals(4, HandLandmarks.THUMB_TIP)
        assertEquals(5, HandLandmarks.INDEX_MCP)
        assertEquals(8, HandLandmarks.INDEX_TIP)
        assertEquals(9, HandLandmarks.MIDDLE_MCP)
        assertEquals(12, HandLandmarks.MIDDLE_TIP)
        assertEquals(13, HandLandmarks.RING_MCP)
        assertEquals(16, HandLandmarks.RING_TIP)
        assertEquals(17, HandLandmarks.PINKY_MCP)
        assertEquals(20, HandLandmarks.PINKY_TIP)
        assertEquals(21, HandLandmarks.COUNT)
    }

    @Test
    fun boneListCoversEveryLandmark() {
        val referenced = HandLandmarks.BONES.flatMap { listOf(it.first, it.second) }.toSet()
        assertEquals(21, referenced.size)
        assertTrue(HandLandmarks.BONES.all { (a, b) -> a in 0..20 && b in 0..20 && a != b })
        assertEquals(23, HandLandmarks.BONES.size)
    }

    @Test
    fun fingersCoverEveryNonWristLandmarkExactlyOnce() {
        val covered = Finger.entries.flatMap { it.chain.toList() }
        // The wrist belongs to all five chains; every other landmark belongs to exactly one.
        val nonWrist = covered.filter { it != HandLandmarks.WRIST }
        assertEquals(20, nonWrist.size)
        assertEquals(20, nonWrist.toSet().size)
        assertEquals(5, covered.size - 20)
    }

    @Test
    fun jointTripletsProduceFifteenJoints() {
        val triplets = Finger.entries.flatMap { it.jointTriplets() }
        assertEquals(15, triplets.size)
        assertEquals(3, Finger.THUMB.jointTriplets().size)
        assertEquals("mcp", Finger.INDEX.jointTriplets()[0].first)
        assertEquals(HandLandmarks.INDEX_MCP, Finger.INDEX.jointTriplets()[0].second)
        assertEquals(HandLandmarks.INDEX_PIP, Finger.INDEX.jointTriplets()[0].third)
    }

    @Test
    fun landmarkNamesAreUnique() {
        val names = (0 until 21).map { HandLandmarks.name(it) }
        assertEquals(21, names.toSet().size)
        assertEquals("wrist", names[0])
        assertEquals("landmark_99", HandLandmarks.name(99))
    }

    @Test
    fun fingerLookupByLandmark() {
        assertEquals(Finger.THUMB, Finger.ofLandmark(HandLandmarks.THUMB_IP))
        assertEquals(Finger.PINKY, Finger.ofLandmark(HandLandmarks.PINKY_TIP))
        assertEquals(null, Finger.ofLandmark(HandLandmarks.WRIST))
        assertNotNull(Finger.entries.firstOrNull { it.tip == HandLandmarks.MIDDLE_TIP })
    }

    @Test
    fun observationHelpersExposePixelsAndCompleteness() {
        val landmarks = (0 until 21).map { LandmarkObservation(it, 0.1 + it * 0.01, 0.2, 0.9) }
        val observation = HandObservation(
            deviceId = "d",
            frameId = 1,
            captureTimestampNs = 1,
            timestampSource = TimestampSource.SENSOR_HARDWARE,
            imageWidth = 1000,
            imageHeight = 500,
            rotationDegrees = 0,
            handedness = Handedness.RIGHT,
            handednessScore = 0.9,
            landmarks = landmarks,
        )
        assertTrue(observation.isComplete)
        val pixel = observation.pixel(0)!!
        assertEquals(100.0, pixel.x, 1e-9)
        assertEquals(100.0, pixel.y, 1e-9)
        assertTrue(observation.isInsideImage(0))

        val incomplete = observation.copy(landmarks = landmarks.dropLast(1))
        assertTrue(!incomplete.isComplete)
        assertEquals(null, incomplete.pixel(20))
    }

    @Test
    fun handednessParsingIsCaseInsensitive() {
        assertEquals(Handedness.LEFT, Handedness.parse("left"))
        assertEquals(Handedness.RIGHT, Handedness.parse("Right"))
        assertEquals(Handedness.UNKNOWN, Handedness.parse(null))
        assertEquals(Handedness.UNKNOWN, Handedness.parse("neither"))
    }

    @Test
    fun validityStatesAreExplicitAboutMetricMeaning() {
        assertTrue(LandmarkValidity.VALID.isMetric)
        for (state in LandmarkValidity.entries.filter { it != LandmarkValidity.VALID }) {
            assertTrue("$state must not be metric", !state.isMetric)
        }
    }
}
