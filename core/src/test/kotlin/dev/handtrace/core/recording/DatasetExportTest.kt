package dev.handtrace.core.recording

import dev.handtrace.core.calibration.StereoGeometry
import dev.handtrace.core.kinematics.JointAngleCalculator
import dev.handtrace.core.kinematics.MotionAnalyzer
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.matching.PairOutcome
import dev.handtrace.core.model.CorrectedObservation
import dev.handtrace.core.model.HandLandmarks
import dev.handtrace.core.model.PairReliability
import dev.handtrace.core.reconstruction.StereoReconstructor
import dev.handtrace.core.synthetic.SyntheticStereo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class DatasetExportTest {

    private fun buildDataset(frames: Int = 3): SessionDataset {
        val rig = SyntheticStereo.rig(secondaryTranslationMm = Vec3(300.0, 0.0, 0.0), secondaryRotationVectorDeg = Vec3(0.0, -5.0, 0.0))
        val reconstructor = StereoReconstructor(StereoGeometry(rig.bundle))
        val analyzer = MotionAnalyzer()
        val calculator = JointAngleCalculator()
        val records = ArrayList<FrameRecord>()
        for (i in 0 until frames) {
            val hand = SyntheticStereo.handPoints(distanceMm = 500.0 + i * 10.0)
            val timestamp = 1_000_000_000L + i * 33_000_000L
            val (primary, secondary) = SyntheticStereo.observations(
                rig,
                hand,
                primaryTimestampNs = timestamp,
                secondaryTimestampNs = timestamp + 2_000_000L,
                primaryFrameId = i.toLong(),
                secondaryFrameId = (i + 100).toLong(),
            )
            val pair = PairOutcome.Paired(
                primary = CorrectedObservation(primary, timestamp, 1_000_000L),
                secondary = CorrectedObservation(secondary, timestamp + 2_000_000L, 1_000_000L),
                separationNs = 2_000_000L,
                reliability = PairReliability.GOOD,
                reasons = emptyList(),
                combinedUncertaintyNs = 2_000_000L,
            )
            val reconstruction = reconstructor.reconstruct(pair)
            val joints = calculator.compute(reconstruction)
            val motion = analyzer.update(reconstruction, joints)
            records.add(
                DatasetMapper.frameRecord(
                    frameIndex = i.toLong(),
                    reconstruction = reconstruction,
                    joints = joints,
                    velocities = motion.velocities,
                    secordaryCommonNs = timestamp + 2_000_000L,
                    filteredPoints = reconstruction.validPoints,
                    wristSpeedMmPerSec = motion.wristSpeedMmPerSec,
                    meanFingertipSpeed = motion.meanFingertipSpeedMmPerSec,
                    wristOrientationDeg = motion.wristOrientationDeg,
                    handSpanMm = motion.handSpanMm,
                    palmWidthMm = motion.palmWidthMm,
                    angularVelocities = motion.jointAngularVelocities,
                ),
            )
        }
        val metadata = SessionMetadata(
            sessionId = "session-1",
            name = "Calibration check",
            description = "Synthetic validation session with commas, \"quotes\" and newlines\nfor CSV escaping.",
            appVersion = "0.1.0",
            createdAtEpochMs = 1_700_000_000_000L,
            startedAtEpochMs = 1_700_000_000_000L,
            stoppedAtEpochMs = 1_700_000_010_000L,
            primaryDeviceId = "tablet",
            secondaryDeviceId = "phone",
            calibration = CalibrationSummary(
                calibrationId = rig.bundle.id,
                qualityGrade = "GOOD",
                primaryRmsPx = 0.4,
                secondaryRmsPx = 0.5,
                stereoRmsPx = 0.7,
                baselineMm = rig.baselineMm,
                primaryImageWidth = 1280,
                primaryImageHeight = 720,
                secondaryImageWidth = 1280,
                secondaryImageHeight = 720,
                primaryCameraLabel = "back",
                secondaryCameraLabel = "back",
                targetColumns = 9,
                targetRows = 6,
                squareSizeMm = 25.0,
                calibratedAtEpochMs = 1_700_000_000_000L,
                expectedDepthUncertaintyAt500Mm = 2.0,
            ),
            calibrationId = rig.bundle.id,
            clockSync = ClockSyncSummary(true, 5_000_000L, 3_000_000L, 1_500_000L, 12, 12.5),
            filter = FilterSummary("ONE_EURO", 1.2, 0.05, 1.0, 0.05),
            reconstructionPolicy = ReconstructionPolicySummary(0.4, 0.5, 12.0, 2.0, true, 10.0, 20_000_000L),
            frameCount = records.size.toLong(),
            framesWithMeasurements = records.count { it.validLandmarkCount > 0 }.toLong(),
            totalLandmarkMeasurements = records.sumOf { it.validLandmarkCount }.toLong(),
        )
        return SessionDataset(metadata, records)
    }

    @Test
    fun jsonRoundTripPreservesRawAndProcessedData() {
        val dataset = buildDataset()
        val json = DatasetExporter.toJson(dataset)
        assertTrue(json.contains("\"schema_version\": 1"))
        assertTrue(json.contains("stereo_world_primary_camera_optical_frame"))
        assertTrue(json.contains("calibration_id"))

        val restored = DatasetExporter.fromJson(json)
        assertNotNull(restored)
        assertEquals(dataset.frames.size, restored!!.frames.size)
        val originalFirst = dataset.frames.first()
        val restoredFirst = restored.frames.first()
        assertEquals(originalFirst.landmarks.size, restoredFirst.landmarks.size)
        // Raw 2D observations survive the round trip.
        assertEquals(21, restoredFirst.primary!!.landmarks.size)
        assertEquals(21, restoredFirst.secondary!!.landmarks.size)
        assertEquals(originalFirst.primary!!.captureTimestampNs, restoredFirst.primary!!.captureTimestampNs)
        assertEquals(originalFirst.joints.size, restoredFirst.joints.size)
    }

    @Test
    fun landmarksCsvHasOneRowPerFrameAndLandmark() {
        val dataset = buildDataset(frames = 2)
        val csv = DatasetExporter.landmarksCsv(dataset)
        val lines = csv.trim().split("\n")
        assertEquals(1 + 2 * 21, lines.size)
        assertTrue(lines[0].startsWith("frame_index,timestamp_ns,landmark_id"))
        // Every landmark row for frame 0 must exist, including missing ones.
        val frameZeroRows = lines.drop(1).filter { it.startsWith("0,") }
        assertEquals(21, frameZeroRows.size)
        assertTrue(frameZeroRows.any { it.contains("wrist") })
    }

    @Test
    fun missingLandmarksAppearAsExplicitRows() {
        val dataset = buildDataset(frames = 1)
        val frame = dataset.frames.first()
        val modified = dataset.copy(
            frames = listOf(
                frame.copy(
                    landmarks = frame.landmarks.map {
                        if (it.id == HandLandmarks.INDEX_TIP) it.copy(state = "OCCLUDED", xMm = null, yMm = null, zMm = null) else it
                    },
                ),
            ),
        )
        val csv = DatasetExporter.landmarksCsv(modified)
        val occludedRow = csv.trim().split("\n").first { it.contains("index_tip") }
        assertTrue(occludedRow.contains("OCCLUDED"))
        // No coordinates are written for a non-measurement.
        val columns = occludedRow.split(",")
        assertEquals("", columns[5])
        assertEquals("", columns[6])
        assertEquals("", columns[7])
    }

    @Test
    fun framesCsvCountsStatesAndResiduals() {
        val dataset = buildDataset(frames = 3)
        val csv = DatasetExporter.framesCsv(dataset)
        val lines = csv.trim().split("\n")
        assertEquals(1 + 3, lines.size)
        assertTrue(lines[0].contains("valid_landmarks"))
        assertTrue(lines[0].contains("separation_ns"))
        assertTrue(lines[1].split(",")[6].toInt() == 21)
    }

    @Test
    fun jointsCsvHasRowsForEveryJoint() {
        val dataset = buildDataset(frames = 2)
        val csv = DatasetExporter.jointsCsv(dataset)
        val lines = csv.trim().split("\n")
        assertEquals(1 + 2 * 15, lines.size)
        assertTrue(lines[0].contains("angular_velocity_deg_s"))
        assertTrue(lines.drop(1).any { it.contains("index,pip") })
    }

    @Test
    fun writesAllFilesToDisk() {
        val dataset = buildDataset(frames = 2)
        val dir = createTempDirectory("handtrace-export").toFile()
        val files = DatasetExporter.writeAll(dir, dataset, baseName = "my session/../x")
        assertEquals(4, files.size)
        for (file in files) {
            assertTrue("${file.name} missing", file.exists())
            assertTrue("${file.name} empty", file.length() > 0)
        }
        assertTrue(files.all { it.parentFile == dir })
        // Names are sanitised.
        assertTrue(files[0].name.startsWith("my_session"))
        val reloaded = DatasetExporter.fromJson(files[0].readText())
        assertNotNull(reloaded)
        assertEquals(dataset.frames.size, reloaded!!.frames.size)
        dir.deleteRecursively()
    }

    @Test
    fun csvEscapesSpecialCharacters() {
        assertEquals("\"a,b\"", escapeCheck("a,b"))
        assertEquals("\"he said \"\"hi\"\"\"", escapeCheck("he said \"hi\""))
        assertNull(DatasetExporter.fromJson("not json at all"))
    }

    private fun escapeCheck(value: String): String {
        // Re-use the exporter's escaping via a CSV row built from a note field.
        val dataset = buildDataset(frames = 1)
        val frame = dataset.frames.first()
        val modified = dataset.copy(
            frames = listOf(
                frame.copy(
                    landmarks = listOf(
                        frame.landmarks.first().copy(note = value),
                    ),
                ),
            ),
        )
        val csv = DatasetExporter.landmarksCsv(modified)
        val line = csv.trim().split("\n").last()
        val firstQuote = line.indexOf('"')
        return line.substring(firstQuote)
    }

    @Test
    fun emptyDatasetStillExports() {
        val dataset = buildDataset(frames = 0)
        val json = DatasetExporter.toJson(dataset)
        assertTrue(json.contains("\"frames\": []"))
        assertEquals(1, DatasetExporter.framesCsv(dataset).trim().split("\n").size)
        assertEquals(1, DatasetExporter.landmarksCsv(dataset).trim().split("\n").size)
    }

    @Test
    fun exporterSanitisesFileNames() {
        assertEquals("session", DatasetExporter.sanitise("   "))
        assertEquals("a_b_c", DatasetExporter.sanitise("a b/c"))
        assertEquals("x", DatasetExporter.sanitise("x"))
    }
}
