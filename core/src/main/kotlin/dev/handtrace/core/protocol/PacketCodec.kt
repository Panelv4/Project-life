package dev.handtrace.core.protocol

import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.model.LandmarkObservation
import dev.handtrace.core.model.TimestampSource
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy

/** Result of decoding one wire message. */
sealed interface DecodeResult {
    data class Ok(val packet: Packet, val bytes: Int) : DecodeResult
    data class Rejected(val reason: String, val bytes: Int = 0) : DecodeResult
}

/**
 * JSON codec for the HandTrace wire protocol.
 *
 * Decoding never throws: malformed JSON, unknown message types, wrong schema versions and
 * impossible field values all produce [DecodeResult.Rejected] with a human-readable reason so the
 * UI can show real network diagnostics instead of crashing.
 */
class PacketCodec(
    val json: Json = defaultJson,
) {
    fun encode(packet: Packet): String = json.encodeToString(Packet.serializer(), packet)

    fun decode(text: String): DecodeResult {
        val bytes = text.length
        if (bytes == 0) return DecodeResult.Rejected("empty message")
        if (bytes > MAX_MESSAGE_BYTES) return DecodeResult.Rejected("message too large ($bytes chars)")

        val packet = try {
            json.decodeFromString(Packet.serializer(), text)
        } catch (e: SerializationException) {
            return DecodeResult.Rejected("malformed packet: ${e.message?.take(160)}", bytes)
        } catch (e: IllegalArgumentException) {
            return DecodeResult.Rejected("invalid packet: ${e.message?.take(160)}", bytes)
        }

        if (packet.schemaVersion != PROTOCOL_VERSION) {
            return DecodeResult.Rejected(
                "unsupported schema_version ${packet.schemaVersion} (this build speaks $PROTOCOL_VERSION)",
                bytes,
            )
        }
        if (packet.sequence <= 0L) return DecodeResult.Rejected("missing sequence number", bytes)
        if (packet.deviceId.isBlank()) return DecodeResult.Rejected("missing device_id", bytes)
        if (packet.sentAtNs <= 0L) return DecodeResult.Rejected("missing sent_at_ns", bytes)

        val validation = validatePacket(packet)
        if (validation != null) return DecodeResult.Rejected(validation, bytes)

        return DecodeResult.Ok(packet, bytes)
    }

    /** Semantic validation beyond the JSON schema. Returns an error string or null when valid. */
    fun validatePacket(packet: Packet): String? = when (packet) {
        is ObservationPacket -> validateObservation(packet)
        is TimeSyncResponsePacket -> when {
            packet.t1ServerNs < packet.t0ClientNs - MAX_CLOCK_MISMATCH_NS ->
                "time-sync response timestamps are inconsistent"
            else -> null
        }
        is TimeSyncReportPacket -> when {
            packet.t3ClientNs < packet.t0ClientNs -> "time-sync report: t3 before t0"
            else -> null
        }
        is HelloPacket -> when {
            packet.role != DeviceRole.MASTER && packet.role != DeviceRole.SECONDARY -> "unknown role '${packet.role}'"
            packet.imageWidth <= 0 || packet.imageHeight <= 0 -> "invalid image size"
            else -> null
        }
        is CalibrationFramePacket -> when {
            packet.observation.corners.isEmpty() -> "calibration frame contains no corners"
            packet.observation.imageWidth <= 0 || packet.observation.imageHeight <= 0 -> "invalid calibration image size"
            packet.observation.corners.any { !it.x.isFinite() || !it.y.isFinite() } -> "non-finite corner coordinates"
            else -> null
        }
        is StatusPacket -> when {
            packet.captureFps < 0 || packet.meanConfidence < -0.001 -> "negative status values"
            else -> null
        }
        else -> null
    }

    private fun validateObservation(packet: ObservationPacket): String? {
        if (packet.landmarks.isEmpty()) return null // legitimate: detector saw no hand
        if (packet.landmarks.size > 21) return "observation contains more than 21 landmarks"
        if (packet.imageWidth <= 0 || packet.imageHeight <= 0) return "invalid image size"
        if (packet.captureTimestampNs <= 0L) return "missing capture timestamp"
        val seen = HashSet<Int>(packet.landmarks.size)
        for (l in packet.landmarks) {
            if (l.id !in 0..20) return "landmark id ${l.id} out of range"
            if (!seen.add(l.id)) return "duplicate landmark id ${l.id}"
            if (!l.x.isFinite() || !l.y.isFinite()) return "non-finite coordinates for landmark ${l.id}"
            if (l.x < -0.5 || l.x > 1.5 || l.y < -0.5 || l.y > 1.5) {
                return "landmark ${l.id} coordinates outside the plausible image range (${l.x}, ${l.y})"
            }
            if (!l.confidence.isFinite() || l.confidence < 0.0 || l.confidence > 1.0) {
                return "landmark ${l.id} confidence out of range (${l.confidence})"
            }
        }
        return null
    }

    companion object {
        const val MAX_MESSAGE_BYTES = 262_144
        const val MAX_CLOCK_MISMATCH_NS = 3_600_000_000_000L // 1 hour, sanity bound only

        @OptIn(ExperimentalSerializationApi::class)
        val defaultJson: Json = Json {
            classDiscriminator = "type"
            // The documented wire schema is snake_case; the Kotlin properties stay idiomatic.
            namingStrategy = JsonNamingStrategy.SnakeCase
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
            allowSpecialFloatingPointValues = false
            isLenient = false
        }

        fun observationToPacket(
            observation: HandObservation,
            sequence: Long,
            sentAtNs: Long,
        ): ObservationPacket = ObservationPacket(
            sequence = sequence,
            deviceId = observation.deviceId,
            sentAtNs = sentAtNs,
            frameId = observation.frameId,
            captureTimestampNs = observation.captureTimestampNs,
            timestampSource = observation.timestampSource.name,
            imageWidth = observation.imageWidth,
            imageHeight = observation.imageHeight,
            rotationDegrees = observation.rotationDegrees,
            handedness = observation.handedness.name,
            handednessScore = observation.handednessScore,
            detectedHandCount = observation.detectedHandCount,
            processingLatencyNs = observation.processingLatencyNs,
            landmarks = observation.landmarks.map {
                LandmarkPacket(
                    id = it.index,
                    x = it.xNorm,
                    y = it.yNorm,
                    confidence = it.confidence,
                    presence = it.presence.takeIf { v -> v.isFinite() },
                    visibility = it.visibility.takeIf { v -> v.isFinite() },
                    monocularDepth = it.monocularDepth.takeIf { v -> v.isFinite() },
                )
            },
        )

        fun packetToObservation(packet: ObservationPacket): HandObservation = HandObservation(
            deviceId = packet.deviceId,
            frameId = packet.frameId,
            captureTimestampNs = packet.captureTimestampNs,
            timestampSource = runCatching { TimestampSource.valueOf(packet.timestampSource) }
                .getOrDefault(TimestampSource.UNKNOWN),
            imageWidth = packet.imageWidth,
            imageHeight = packet.imageHeight,
            rotationDegrees = packet.rotationDegrees,
            handedness = packet.handednessEnum(),
            handednessScore = packet.handednessScore,
            detectedHandCount = packet.detectedHandCount,
            processingLatencyNs = packet.processingLatencyNs,
            landmarks = packet.landmarks.map {
                LandmarkObservation(
                    index = it.id,
                    xNorm = it.x,
                    yNorm = it.y,
                    confidence = it.confidence,
                    presence = it.presence ?: Double.NaN,
                    visibility = it.visibility ?: Double.NaN,
                    monocularDepth = it.monocularDepth ?: Double.NaN,
                )
            },
        )
    }
}

/**
 * Rejects obsolete or replayed messages: per device the sequence number must strictly increase,
 * and messages whose send time is older than the newest accepted send time are dropped.
 */
class SequenceGuard(private val maxCatchUp: Int = 512) {

    private class State(var lastSequence: Long = Long.MIN_VALUE, var lastSentAtNs: Long = Long.MIN_VALUE, var rejected: Long = 0)

    private val states = HashMap<String, State>()

    var rejectedCount: Long = 0L
        private set

    fun accept(packet: Packet): Boolean {
        val state = states.getOrPut(packet.deviceId) { State() }
        if (packet.sequence <= state.lastSequence) {
            state.rejected++
            rejectedCount++
            return false
        }
        if (packet.sentAtNs < state.lastSentAtNs) {
            state.rejected++
            rejectedCount++
            return false
        }
        // A huge forward jump usually means the peer restarted and reset its counter.
        state.lastSequence = packet.sequence
        state.lastSentAtNs = packet.sentAtNs
        return true
    }

    fun hasSeen(deviceId: String): Boolean = states.containsKey(deviceId)

    fun lastSequenceFor(deviceId: String): Long = states[deviceId]?.lastSequence ?: Long.MIN_VALUE

    fun reset() {
        states.clear()
        rejectedCount = 0
    }

    /** Allows a peer that restarted its sequence counter to be accepted again. */
    fun resetDevice(deviceId: String) {
        states.remove(deviceId)
    }
}
