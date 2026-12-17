package dev.handtrace.app.recording

import android.content.Context
import android.util.Log
import dev.handtrace.core.filter.FilterSettings
import dev.handtrace.core.model.PairReliability
import dev.handtrace.core.recording.CalibrationSummary
import dev.handtrace.core.recording.ClockSyncSummary
import dev.handtrace.core.recording.DatasetExporter
import dev.handtrace.core.recording.DatasetMapper
import dev.handtrace.core.recording.FilterSummary
import dev.handtrace.core.recording.FrameRecord
import dev.handtrace.core.recording.ReconstructionPolicySummary
import dev.handtrace.core.recording.SessionDataset
import dev.handtrace.core.recording.SessionMetadata
import dev.handtrace.core.reconstruction.ReconstructionPolicy
import dev.handtrace.app.data.SessionDao
import dev.handtrace.app.data.SessionEntity
import dev.handtrace.app.reconstruction.ReconstructionPipeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Everything the recorder needs to describe the measurement conditions of a session. */
data class RecordingContext(
    val primaryDeviceId: String,
    val secondaryDeviceId: String,
    val calibration: CalibrationSummary?,
    val calibrationId: String?,
    val calibrationGrade: String?,
    val clockSync: ClockSyncSummary?,
    val filter: FilterSettings,
    val policy: ReconstructionPolicy,
)

/** Result of finishing a recording. */
data class RecordingResult(
    val sessionId: String,
    val frameCount: Int,
    val validMeasurements: Int,
    val framesWithMeasurements: Int,
    val dataset: SessionDataset,
    val framesFile: File,
)

/**
 * Records reconstructed stereo frames.
 *
 * Frames are appended to a JSONL file as they are produced, so memory stays flat during long
 * sessions and a crash leaves a readable partial recording. Start/pause/resume/stop are explicit
 * state transitions; frames arriving while paused are dropped (and counted), never written.
 */
class SessionRecorder(
    private val context: Context,
    private val dao: SessionDao,
    private val scope: CoroutineScope,
    private val appVersion: String,
) {
    enum class State { IDLE, RECORDING, PAUSED }

    private var state = State.IDLE
    private var sessionId: String = ""
    private var name: String = ""
    private var description: String = ""
    private var startedAtMs = 0L
    private var createdAtMs = 0L
    private var framesFile: File? = null
    private var writer: java.io.BufferedWriter? = null
    private var frameCount = 0
    private var validMeasurements = 0
    private var framesWithMeasurements = 0
    private var droppedWhilePaused = 0
    private var contextInfo: RecordingContext? = null

    val currentState: State get() = state
    val currentFrameCount: Int get() = frameCount
    val currentSessionId: String? get() = if (state == State.IDLE) null else sessionId
    val currentName: String get() = name
    val droppedFrames: Int get() = droppedWhilePaused

    val isRecording: Boolean get() = state == State.RECORDING
    val isPaused: Boolean get() = state == State.PAUSED
    val isActive: Boolean get() = state != State.IDLE

    fun start(
        name: String,
        description: String,
        recordingContext: RecordingContext,
    ): String? {
        if (state != State.IDLE) return "a session is already being recorded"
        val directory = File(context.filesDir, "sessions").apply { mkdirs() }
        val id = "session-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}-${UUID.randomUUID().toString().take(4)}"
        val file = File(directory, "$id.jsonl")
        return try {
            writer = file.bufferedWriter()
            sessionId = id
            this.name = name.ifBlank { id }
            this.description = description
            framesFile = file
            frameCount = 0
            validMeasurements = 0
            framesWithMeasurements = 0
            droppedWhilePaused = 0
            createdAtMs = System.currentTimeMillis()
            startedAtMs = createdAtMs
            contextInfo = recordingContext
            state = State.RECORDING
            null
        } catch (t: Throwable) {
            Log.e(TAG, "could not start recording", t)
            state = State.IDLE
            "could not start recording: ${t.message}"
        }
    }

    fun pause(): Boolean {
        if (state != State.RECORDING) return false
        state = State.PAUSED
        return true
    }

    fun resume(): Boolean {
        if (state != State.PAUSED) return false
        state = State.RECORDING
        return true
    }

    /** Feeds one reconstructed frame; ignored when not actively recording. */
    fun offer(output: ReconstructionPipeline.Output) {
        if (state != State.RECORDING) {
            if (state == State.PAUSED) droppedWhilePaused++
            return
        }
        val sink = writer ?: return
        val frame = DatasetMapper.frameRecord(
            frameIndex = frameCount.toLong(),
            reconstruction = output.reconstruction,
            joints = output.joints,
            velocities = output.motion.velocities,
            secordaryCommonNs = output.secondary?.commonTimelineNs ?: 0L,
            filteredPoints = output.filtered.points,
            wristSpeedMmPerSec = output.motion.wristSpeedMmPerSec,
            meanFingertipSpeed = output.motion.meanFingertipSpeedMmPerSec,
            wristOrientationDeg = output.motion.wristOrientationDeg,
            handSpanMm = output.motion.handSpanMm,
            palmWidthMm = output.motion.palmWidthMm,
            angularVelocities = output.motion.jointAngularVelocities,
            performance = dev.handtrace.core.recording.PerformanceRecord(
                reconstructionMs = output.reconstructionMs,
                endToEndMs = (
                    (
                        android.os.SystemClock.elapsedRealtimeNanos() -
                            (output.reconstruction.secondaryTimelineNs.takeIf { it > 0L }
                                ?: output.reconstruction.primaryTimelineNs)
                        ) / 1_000_000.0
                    ).coerceAtLeast(0.0),
            ),
            notes = output.pairReasons,
        )
        runCatching {
            sink.write(DatasetExporter.frameToJsonLine(frame))
            sink.newLine()
        }.onFailure {
            Log.e(TAG, "could not write frame", it)
        }
        frameCount++
        if (frame.validLandmarkCount > 0) {
            validMeasurements += frame.validLandmarkCount
            framesWithMeasurements++
        }
    }

    /** Stops the recording, persists metadata and returns the assembled dataset. */
    suspend fun stop(): RecordingResult? = withContext(Dispatchers.IO) {
        if (state == State.IDLE) return@withContext null
        val stoppedAtMs = System.currentTimeMillis()
        state = State.IDLE
        runCatching { writer?.flush(); writer?.close() }
        writer = null

        val file = framesFile ?: return@withContext null
        val frames = readFrames(file)
        val info = contextInfo
        val metadata = SessionMetadata(
            sessionId = sessionId,
            name = name,
            description = description,
            appVersion = appVersion,
            createdAtEpochMs = createdAtMs,
            startedAtEpochMs = startedAtMs,
            stoppedAtEpochMs = stoppedAtMs,
            primaryDeviceId = info?.primaryDeviceId ?: "primary",
            secondaryDeviceId = info?.secondaryDeviceId ?: "secondary",
            calibration = info?.calibration,
            calibrationId = info?.calibrationId,
            clockSync = info?.clockSync,
            filter = info?.filter?.let {
                FilterSummary(
                    mode = it.mode.name,
                    minCutoffHz = it.oneEuro.minCutoffHz,
                    beta = it.oneEuro.beta,
                    derivativeCutoffHz = it.oneEuro.derivativeCutoffHz,
                    exponentialTimeConstantSec = it.exponentialTimeConstantSec,
                )
            },
            reconstructionPolicy = info?.policy?.let {
                ReconstructionPolicySummary(
                    minConfidence = it.minConfidence,
                    minMetricConfidence = it.minMetricConfidence,
                    maxReprojectionPx = it.thresholds.maxReprojectionPx,
                    minRayAngleDeg = it.thresholds.minRayAngleDeg,
                    useEpipolarGate = it.useEpipolarGate,
                    maxEpipolarPx = it.maxEpipolarPx,
                    pairMaxSeparationNs = 20_000_000L,
                )
            },
            frameCount = frames.size.toLong(),
            framesWithMeasurements = frames.count { it.validLandmarkCount > 0 }.toLong(),
            totalLandmarkMeasurements = frames.sumOf { it.validLandmarkCount.toLong() },
            droppedForTiming = frames.count { DatasetMapper.reliabilityOf(it) == PairReliability.UNRELIABLE }.toLong(),
            notes = buildList {
                add("Frames are stored verbatim; filtered values and joint angles are derived products.")
                if (droppedWhilePaused > 0) add("$droppedWhilePaused frames arrived while the recording was paused and were discarded.")
            },
        )

        val dataset = SessionDataset(metadata, frames)
        val entity = SessionEntity(
            id = sessionId,
            name = name,
            description = description,
            createdAtMs = createdAtMs,
            startedAtMs = startedAtMs,
            stoppedAtMs = stoppedAtMs,
            frameCount = frames.size,
            validMeasurements = frames.sumOf { it.validLandmarkCount },
            framesWithMeasurements = metadata.framesWithMeasurements.toInt(),
            calibrationId = info?.calibrationId,
            calibrationGrade = info?.calibrationGrade,
            framesPath = file.absolutePath,
            metadataJson = DatasetExporter.metadataToJson(metadata),
            notes = metadata.notes.joinToString(" | "),
        )
        dao.upsert(entity)

        // Persist the canonical JSON export next to the raw frames immediately, so a dataset
        // always exists even if the user never taps "export".
        runCatching {
            DatasetExporter.writeAll(exportDirectory(), dataset, baseName = name.ifBlank { sessionId })
        }

        RecordingResult(
            sessionId = sessionId,
            frameCount = frames.size,
            validMeasurements = frames.sumOf { it.validLandmarkCount },
            framesWithMeasurements = metadata.framesWithMeasurements.toInt(),
            dataset = dataset,
            framesFile = file,
        )
    }

    private fun readFrames(file: File): List<FrameRecord> {
        if (!file.exists()) return emptyList()
        return file.useLines { lines ->
            lines.mapNotNull { DatasetExporter.frameFromJsonLine(it) }.toList()
        }
    }

    fun exportDirectory(): File = File(context.getExternalFilesDir(null) ?: context.filesDir, "handtrace-exports").apply { mkdirs() }

    companion object {
        private const val TAG = "SessionRecorder"
    }
}
