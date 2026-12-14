package dev.handtrace.core.protocol

import dev.handtrace.core.model.Handedness
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.LandmarkObservation
import dev.handtrace.core.model.TimestampSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PacketCodecTest {

    private val codec = PacketCodec()

    private fun sampleObservationPacket(): ObservationPacket {
        val observation = dev.handtrace.core.model.HandObservation(
            deviceId = "secondary_phone",
            frameId = 1024,
            captureTimestampNs = 1_234_567_890L,
            timestampSource = TimestampSource.SENSOR_HARDWARE,
            imageWidth = 1280,
            imageHeight = 720,
            rotationDegrees = 0,
            handedness = Handedness.RIGHT,
            handednessScore = 0.98,
            landmarks = (0 until 21).map {
                LandmarkObservation(
                    index = it,
                    xNorm = 0.5 + it * 0.01,
                    yNorm = 0.6 - it * 0.005,
                    confidence = 0.95,
                    presence = 0.9,
                    visibility = 0.88,
                    monocularDepth = -0.02 * it,
                )
            },
        )
        return PacketCodec.observationToPacket(observation, sequence = 42, sentAtNs = 2_000_000_000L)
    }

    @Test
    fun observationRoundTripPreservesEveryLandmark() {
        val packet = sampleObservationPacket()
        val encoded = codec.encode(packet)
        val decoded = codec.decode(encoded)
        assertTrue(decoded is DecodeResult.Ok)
        val read = (decoded as DecodeResult.Ok).packet as ObservationPacket
        assertEquals(PROTOCOL_VERSION, read.schemaVersion)
        assertEquals(21, read.landmarks.size)
        assertEquals(1_234_567_890L, read.captureTimestampNs)
        assertEquals("SENSOR_HARDWARE", read.timestampSource)
        assertEquals(Handedness.RIGHT, read.handednessEnum())

        val observation = PacketCodec.packetToObservation(read)
        assertEquals(21, observation.landmarkCount)
        assertTrue(observation.isComplete)
        assertEquals(1280, observation.imageWidth)
        assertEquals(0.95, observation.landmark(7)!!.confidence, 1e-6)
        val pixel = observation.pixel(4)!!
        assertEquals(0.5 + 4 * 0.01, pixel.x / 1280.0, 1e-9)
    }

    @Test
    fun encodedJsonContainsDocumentedFields() {
        val encoded = codec.encode(sampleObservationPacket())
        assertTrue(encoded.contains("\"schema_version\""))
        assertTrue(encoded.contains("\"device_id\""))
        assertTrue(encoded.contains("\"capture_timestamp_ns\""))
        assertTrue(encoded.contains("\"landmarks\""))
        assertTrue(encoded.contains("\"type\":\"observation\""))
    }

    @Test
    fun malformedJsonIsRejectedWithoutThrowing() {
        val result = codec.decode("{ this is not json ")
        assertTrue(result is DecodeResult.Rejected)
        assertTrue((result as DecodeResult.Rejected).reason.contains("malformed"))
    }

    @Test
    fun unknownTypeIsRejected() {
        val result = codec.decode("""{"type":"alien","schema_version":1,"sequence":1,"device_id":"x","sent_at_ns":1}""")
        assertTrue(result is DecodeResult.Rejected)
    }

    @Test
    fun wrongSchemaVersionIsRejected() {
        val encoded = codec.encode(sampleObservationPacket()).replace("\"schema_version\":1", "\"schema_version\":99")
        val result = codec.decode(encoded)
        assertTrue(result is DecodeResult.Rejected)
        assertTrue((result as DecodeResult.Rejected).reason.contains("schema_version"))
    }

    @Test
    fun outOfRangeCoordinatesAreRejected() {
        val packet = sampleObservationPacket().copy(
            landmarks = listOf(LandmarkPacket(id = 0, x = 4.2, y = 0.5, confidence = 0.9)),
        )
        val result = codec.decode(codec.encode(packet))
        assertTrue(result is DecodeResult.Rejected)
        assertTrue((result as DecodeResult.Rejected).reason.contains("plausible image range"))
    }

    @Test
    fun duplicateLandmarkIdsAreRejected() {
        val packet = sampleObservationPacket().copy(
            landmarks = listOf(
                LandmarkPacket(id = 3, x = 0.4, y = 0.4, confidence = 0.9),
                LandmarkPacket(id = 3, x = 0.5, y = 0.5, confidence = 0.9),
            ),
        )
        val result = codec.decode(codec.encode(packet))
        assertTrue(result is DecodeResult.Rejected)
        assertTrue((result as DecodeResult.Rejected).reason.contains("duplicate"))
    }

    @Test
    fun confidenceOutsideUnitIntervalIsRejected() {
        val packet = sampleObservationPacket().copy(
            landmarks = listOf(LandmarkPacket(id = 0, x = 0.4, y = 0.4, confidence = 1.8)),
        )
        assertTrue(codec.decode(codec.encode(packet)) is DecodeResult.Rejected)
    }

    @Test
    fun missingSequenceIsRejected() {
        val packet = sampleObservationPacket().copy(sequence = 0)
        assertTrue(codec.decode(codec.encode(packet)) is DecodeResult.Rejected)
    }

    @Test
    fun helloHandshakeRoundTrip() {
        val hello = HelloPacket(
            sequence = 1,
            deviceId = "phone-1",
            sentAtNs = 1_000,
            deviceName = "Pixel 7",
            role = DeviceRole.SECONDARY,
            appVersion = "0.1.0",
            androidVersion = "14",
            cameraLabel = "back (0)",
            imageWidth = 1280,
            imageHeight = 720,
            capabilities = listOf("hand_landmarker", "checkerboard"),
        )
        val decoded = codec.decode(codec.encode(hello))
        assertTrue(decoded is DecodeResult.Ok)
        assertEquals(hello, (decoded as DecodeResult.Ok).packet)
    }

    @Test
    fun invalidRoleIsRejected() {
        val hello = HelloPacket(
            sequence = 1,
            deviceId = "x",
            sentAtNs = 1,
            deviceName = "n",
            role = "SPY",
            appVersion = "0.1.0",
            androidVersion = "14",
            cameraLabel = "back",
            imageWidth = 100,
            imageHeight = 100,
        )
        assertTrue(codec.decode(codec.encode(hello)) is DecodeResult.Rejected)
    }

    @Test
    fun timeSyncPacketsRoundTrip() {
        val request = TimeSyncRequestPacket(sequence = 5, deviceId = "phone", sentAtNs = 900, t0ClientNs = 900, clientRound = 3)
        val response = TimeSyncResponsePacket(
            sequence = 6, deviceId = "tablet", sentAtNs = 1_100,
            t0ClientNs = 900, t1ServerNs = 1_000, t2ServerNs = 1_050, clientRound = 3,
        )
        val report = TimeSyncReportPacket(
            sequence = 7, deviceId = "phone", sentAtNs = 1_200,
            t0ClientNs = 900, t1ServerNs = 1_000, t2ServerNs = 1_050, t3ClientNs = 1_150, clientRound = 3,
        )
        for (packet in listOf(request, response, report)) {
            val decoded = codec.decode(codec.encode(packet))
            assertTrue("${packet::class.simpleName} failed to decode", decoded is DecodeResult.Ok)
        }
        val bad = report.copy(t3ClientNs = 800)
        assertTrue(codec.decode(codec.encode(bad)) is DecodeResult.Rejected)
    }

    @Test
    fun sequenceGuardRejectsObsoleteMessages() {
        val guard = SequenceGuard()
        val first = sampleObservationPacket().copy(sequence = 10, sentAtNs = 5_000)
        val second = sampleObservationPacket().copy(sequence = 11, sentAtNs = 5_100)
        assertTrue(guard.accept(first))
        assertTrue(guard.accept(second))
        // Replayed / obsolete message
        assertFalse(guard.accept(first))
        // Older send time even with a larger sequence (clock jump backwards)
        assertFalse(guard.accept(sampleObservationPacket().copy(sequence = 12, sentAtNs = 4_000)))
        assertEquals(2L, guard.rejectedCount)
        assertEquals(11L, guard.lastSequenceFor("secondary_phone"))
        guard.resetDevice("secondary_phone")
        assertTrue(guard.accept(sampleObservationPacket().copy(sequence = 1, sentAtNs = 100)))
    }

    @Test
    fun statusAndCalibrationPacketsRoundTrip() {
        val status = StatusPacket(
            sequence = 1, deviceId = "phone", sentAtNs = 1_000,
            captureFps = 29.5, transmissionFps = 29.0, lastFrameId = 88,
            handDetected = true, meanConfidence = 0.87, processingLatencyMs = 12.5,
            bytesPerSecond = 24_000.0, droppedFrames = 3, note = "ok",
        )
        assertTrue(codec.decode(codec.encode(status)) is DecodeResult.Ok)

        val calibration = CalibrationFramePacket(
            sequence = 2, deviceId = "phone", sentAtNs = 2_000,
            observation = dev.handtrace.core.calibration.CheckerboardObservation(
                deviceId = "phone",
                frameId = 12,
                captureTimestampNs = 1_900,
                imageWidth = 1280,
                imageHeight = 720,
                rotationDegrees = 0,
                corners = (0 until 54).map { dev.handtrace.core.calibration.CornerPx(100.0 + it, 200.0 - it) },
            ),
        )
        val decoded = codec.decode(codec.encode(calibration))
        assertTrue(decoded is DecodeResult.Ok)
        val read = (decoded as DecodeResult.Ok).packet as CalibrationFramePacket
        assertEquals(54, read.observation.cornerCount)

        val emptyCorners = calibration.copy(
            observation = calibration.observation.copy(corners = emptyList()),
        )
        assertTrue(codec.decode(codec.encode(emptyCorners)) is DecodeResult.Rejected)
    }

    @Test
    fun observationWithoutLandmarksIsAllowed() {
        // The detector legitimately reports "no hand"; that must not be treated as corruption.
        val packet = sampleObservationPacket().copy(landmarks = emptyList())
        val decoded = codec.decode(codec.encode(packet))
        assertTrue(decoded is DecodeResult.Ok)
        val observation = PacketCodec.packetToObservation((decoded as DecodeResult.Ok).packet as ObservationPacket)
        assertEquals(0, observation.landmarkCount)
        assertNull(observation.pixel(HandLandmarks.WRIST))
    }
}
