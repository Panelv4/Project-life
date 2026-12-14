package dev.handtrace.core.protocol

import dev.handtrace.core.calibration.CheckerboardObservation
import dev.handtrace.core.model.Handedness
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Versioned wire protocol between the tablet (server) and the phone (client).
 *
 * Design rules:
 *  - every message carries [Packet.schemaVersion]; a receiver rejects unknown versions;
 *  - every message carries a strictly increasing per-sender [Packet.sequence] plus the sender's
 *    monotonic [Packet.sentAtNs] so obsolete or reordered messages can be dropped;
 *  - observations carry the *capture* timestamp of the originating device, never the arrival time;
 *  - payloads are explicit data classes (no free-form blobs) so both ends validate the same fields.
 *
 * See docs/PROTOCOL.md for the full schema and examples.
 */
@Serializable
sealed class Packet {
    abstract val schemaVersion: Int
    abstract val sequence: Long
    abstract val deviceId: String
    abstract val sentAtNs: Long
}

@Serializable
@SerialName("hello")
data class HelloPacket(
    override val schemaVersion: Int = PROTOCOL_VERSION,
    override val sequence: Long,
    override val deviceId: String,
    override val sentAtNs: Long,
    val deviceName: String,
    val role: String,
    val appVersion: String,
    val androidVersion: String,
    val cameraLabel: String,
    val imageWidth: Int,
    val imageHeight: Int,
    val capabilities: List<String> = emptyList(),
) : Packet()

@Serializable
@SerialName("hello_ack")
data class HelloAckPacket(
    override val schemaVersion: Int = PROTOCOL_VERSION,
    override val sequence: Long,
    override val deviceId: String,
    override val sentAtNs: Long,
    val accepted: Boolean,
    val serverDeviceName: String,
    val appVersion: String,
    /** Server monotonic clock at send time — the first raw ingredient of clock synchronisation. */
    val serverTimeNs: Long,
    val rejectionReason: String? = null,
    val requiredSchemaVersion: Int = PROTOCOL_VERSION,
) : Packet()

/** One landmark observation as transmitted. Coordinates are normalized to the analysis image. */
@Serializable
data class LandmarkPacket(
    val id: Int,
    val x: Double,
    val y: Double,
    val confidence: Double,
    val presence: Double? = null,
    val visibility: Double? = null,
    /** MediaPipe relative depth; diagnostics only, never a metric coordinate. */
    val monocularDepth: Double? = null,
)

@Serializable
@SerialName("observation")
data class ObservationPacket(
    override val schemaVersion: Int = PROTOCOL_VERSION,
    override val sequence: Long,
    override val deviceId: String,
    override val sentAtNs: Long,
    val frameId: Long,
    /** Capture timestamp on the *sender's* monotonic clock (nanoseconds). */
    val captureTimestampNs: Long,
    /** "SENSOR_HARDWARE" | "FRAME_RECEIPT_MONOTONIC" | "UNKNOWN". */
    val timestampSource: String,
    val imageWidth: Int,
    val imageHeight: Int,
    val rotationDegrees: Int,
    val handedness: String,
    val handednessScore: Double,
    val landmarks: List<LandmarkPacket>,
    val detectedHandCount: Int = 1,
    val processingLatencyNs: Long = 0L,
) : Packet() {
    fun handednessEnum(): Handedness = Handedness.parse(handedness)
}

@Serializable
@SerialName("time_sync_request")
data class TimeSyncRequestPacket(
    override val schemaVersion: Int = PROTOCOL_VERSION,
    override val sequence: Long,
    override val deviceId: String,
    override val sentAtNs: Long,
    /** Client send timestamp t0 (client monotonic clock). */
    val t0ClientNs: Long,
    val clientRound: Long,
) : Packet()

@Serializable
@SerialName("time_sync_response")
data class TimeSyncResponsePacket(
    override val schemaVersion: Int = PROTOCOL_VERSION,
    override val sequence: Long,
    override val deviceId: String,
    override val sentAtNs: Long,
    val t0ClientNs: Long,
    /** Server receive timestamp t1. */
    val t1ServerNs: Long,
    /** Server send timestamp t2. */
    val t2ServerNs: Long,
    val clientRound: Long,
) : Packet()

/** Sent by the client after the response so the server can also estimate the offset. */
@Serializable
@SerialName("time_sync_report")
data class TimeSyncReportPacket(
    override val schemaVersion: Int = PROTOCOL_VERSION,
    override val sequence: Long,
    override val deviceId: String,
    override val sentAtNs: Long,
    val t0ClientNs: Long,
    val t1ServerNs: Long,
    val t2ServerNs: Long,
    /** Client receive timestamp t3. */
    val t3ClientNs: Long,
    val clientRound: Long,
) : Packet()

@Serializable
@SerialName("status")
data class StatusPacket(
    override val schemaVersion: Int = PROTOCOL_VERSION,
    override val sequence: Long,
    override val deviceId: String,
    override val sentAtNs: Long,
    val captureFps: Double,
    val transmissionFps: Double,
    val lastFrameId: Long,
    val handDetected: Boolean,
    val meanConfidence: Double,
    val processingLatencyMs: Double,
    val bytesPerSecond: Double,
    val droppedFrames: Long = 0L,
    val note: String = "",
) : Packet()

/** Client -> server: detected checkerboard corners for calibration. */
@Serializable
@SerialName("calibration_frame")
data class CalibrationFramePacket(
    override val schemaVersion: Int = PROTOCOL_VERSION,
    override val sequence: Long,
    override val deviceId: String,
    override val sentAtNs: Long,
    val observation: CheckerboardObservation,
) : Packet()

/** Server -> client control channel for the calibration workflow. */
@Serializable
@SerialName("calibration_command")
data class CalibrationCommandPacket(
    override val schemaVersion: Int = PROTOCOL_VERSION,
    override val sequence: Long,
    override val deviceId: String,
    override val sentAtNs: Long,
    /** "capture_intrinsics" | "capture_stereo" | "idle" | "reset". */
    val command: String,
    val targetColumns: Int,
    val targetRows: Int,
    val squareSizeMm: Double,
) : Packet()

@Serializable
@SerialName("ack")
data class AckPacket(
    override val schemaVersion: Int = PROTOCOL_VERSION,
    override val sequence: Long,
    override val deviceId: String,
    override val sentAtNs: Long,
    val inReplyToSequence: Long,
    val ok: Boolean,
    val message: String = "",
) : Packet()

@Serializable
@SerialName("ping")
data class PingPacket(
    override val schemaVersion: Int = PROTOCOL_VERSION,
    override val sequence: Long,
    override val deviceId: String,
    override val sentAtNs: Long,
) : Packet()

@Serializable
@SerialName("pong")
data class PongPacket(
    override val schemaVersion: Int = PROTOCOL_VERSION,
    override val sequence: Long,
    override val deviceId: String,
    override val sentAtNs: Long,
    val inReplyToSequence: Long,
    val echoedSentAtNs: Long,
) : Packet()

const val PROTOCOL_VERSION = 1

object DeviceRole {
    const val MASTER = "MASTER"
    const val SECONDARY = "SECONDARY"
}

object MessageType {
    const val HELLO = "hello"
    const val HELLO_ACK = "hello_ack"
    const val OBSERVATION = "observation"
    const val TIME_SYNC_REQUEST = "time_sync_request"
    const val TIME_SYNC_RESPONSE = "time_sync_response"
    const val TIME_SYNC_REPORT = "time_sync_report"
    const val STATUS = "status"
    const val CALIBRATION_FRAME = "calibration_frame"
    const val CALIBRATION_COMMAND = "calibration_command"
    const val ACK = "ack"
    const val PING = "ping"
    const val PONG = "pong"
}
