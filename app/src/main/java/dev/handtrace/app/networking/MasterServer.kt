package dev.handtrace.app.networking

import android.util.Log
import dev.handtrace.core.calibration.CheckerboardObservation
import dev.handtrace.core.model.HandObservation
import dev.handtrace.core.protocol.AckPacket
import dev.handtrace.core.protocol.CalibrationCommandPacket
import dev.handtrace.core.protocol.CalibrationFramePacket
import dev.handtrace.core.protocol.DecodeResult
import dev.handtrace.core.protocol.DeviceRole
import dev.handtrace.core.protocol.HelloAckPacket
import dev.handtrace.core.protocol.HelloPacket
import dev.handtrace.core.protocol.ObservationPacket
import dev.handtrace.core.protocol.Packet
import dev.handtrace.core.protocol.PacketCodec
import dev.handtrace.core.protocol.PROTOCOL_VERSION
import dev.handtrace.core.protocol.PingPacket
import dev.handtrace.core.protocol.PongPacket
import dev.handtrace.core.protocol.SequenceGuard
import dev.handtrace.core.protocol.StatusPacket
import dev.handtrace.core.protocol.TimeSyncReportPacket
import dev.handtrace.core.protocol.TimeSyncRequestPacket
import dev.handtrace.core.protocol.TimeSyncResponsePacket
import dev.handtrace.core.sync.ClockSample
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * WebSocket server hosted by the tablet (MASTER).
 *
 * Responsibilities: accept one phone (SECONDARY), run the handshake, answer clock-sync exchanges,
 * validate every message and hand decoded observations to the reconstruction pipeline. All network
 * work happens on the WebSocket library's own threads; callbacks are expected to be thread-safe.
 */
class MasterServer(
    private val deviceId: String,
    private val deviceName: String,
    private val appVersion: String,
    private val port: Int = DEFAULT_PORT,
) {
    interface Listener {
        fun onClientConnected(deviceId: String, deviceName: String)
        fun onClientDisconnected(deviceId: String, reason: String)
        fun onObservation(deviceId: String, observation: HandObservation, receivedAtNs: Long)
        fun onCalibrationFrame(deviceId: String, observation: CheckerboardObservation)
        fun onStatus(deviceId: String, status: StatusPacket)
        fun onClockSample(deviceId: String, sample: ClockSample)
        fun onDiagnostic(message: String)
    }

    private class Connection(
        val socket: WebSocket,
        val remoteAddress: String,
    ) {
        var deviceId: String? = null
        var deviceName: String = ""
        val guard = SequenceGuard()
        var observationsReceived = 0L
        var messagesRejected = 0L
    }

    private var server: ServerImpl? = null
    private val connections = ConcurrentHashMap<WebSocket, Connection>()
    private var sequenceCounter = 0L
    private val codec = PacketCodec()

    var listener: Listener? = null

    var isRunning: Boolean = false
        private set

    val boundPort: Int get() = port

    fun start(): String? {
        if (isRunning) return null
        return try {
            val impl = ServerImpl(InetSocketAddress(port))
            impl.start()
            server = impl
            isRunning = true
            listener?.onDiagnostic("server listening on port $port")
            null
        } catch (t: Throwable) {
            Log.e(TAG, "server start failed", t)
            "could not start the server on port $port: ${t.message}"
        }
    }

    fun stop() {
        val impl = server ?: return
        isRunning = false
        runCatching { impl.stop(1000) }
        server = null
        connections.clear()
    }

    fun connectedDeviceId(): String? = connections.values.firstOrNull { it.deviceId != null }?.deviceId

    fun connectedPeerName(): String? = connections.values.firstOrNull()?.deviceName?.ifBlank { null }

    fun isClientConnected(): Boolean = connections.values.any { it.deviceId != null }

    fun send(packet: Packet, toDeviceId: String? = null): Boolean {
        val encoded = runCatching { codec.encode(packet) }.getOrNull() ?: return false
        var sent = false
        for ((socket, connection) in connections) {
            if (toDeviceId != null && connection.deviceId != toDeviceId) continue
            if (connection.deviceId == null) continue
            runCatching { socket.send(encoded) }.onSuccess { sent = true }
        }
        return sent
    }

    fun sendTimeSyncPong(toDeviceId: String, request: PingPacket): Boolean =
        send(PongPacket(sequence = nextSequence(), deviceId = deviceId, sentAtNs = now(), inReplyToSequence = request.sequence, echoedSentAtNs = request.sentAtNs), toDeviceId)

    fun sendCalibrationCommand(
        toDeviceId: String,
        command: String,
        targetColumns: Int,
        targetRows: Int,
        squareSizeMm: Double,
    ): Boolean = send(
        CalibrationCommandPacket(
            sequence = nextSequence(),
            deviceId = deviceId,
            sentAtNs = now(),
            command = command,
            targetColumns = targetColumns,
            targetRows = targetRows,
            squareSizeMm = squareSizeMm,
        ),
        toDeviceId,
    )

    private fun nextSequence(): Long = ++sequenceCounter

    private fun now(): Long = android.os.SystemClock.elapsedRealtimeNanos()

    private inner class ServerImpl(address: InetSocketAddress) : WebSocketServer(address) {

        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            connections[conn] = Connection(conn, conn.remoteSocketAddress?.address?.hostAddress ?: "unknown")
            listener?.onDiagnostic("client connected from ${conn.remoteSocketAddress?.address?.hostAddress}")
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            val removed: Connection? = connections.remove(conn)
            val id: String? = removed?.deviceId
            if (id != null) {
                listener?.onClientDisconnected(id, reason.ifBlank { "closed ($code)" })
            } else {
                listener?.onDiagnostic("unidentified client disconnected: $reason")
            }
        }

        override fun onMessage(conn: WebSocket, message: String) {
            val active: Connection? = connections.get(conn)
            if (active == null) {
                listener?.onDiagnostic("message from an unknown connection was dropped")
                return
            }
            val decoded: DecodeResult = codec.decode(message)
            if (decoded is DecodeResult.Rejected) {
                active.messagesRejected += 1
                listener?.onDiagnostic("rejected message: ${decoded.reason}")
            } else if (decoded is DecodeResult.Ok) {
                handle(conn, active, decoded.packet)
            }
        }

        override fun onError(conn: WebSocket?, ex: Exception) {
            Log.w(TAG, "socket error", ex)
            listener?.onDiagnostic("socket error: ${ex.message}")
        }

        override fun onStart() {
            Log.i(TAG, "server started on port $port")
        }
    }

    private fun handle(socket: WebSocket, connection: Connection, packet: Packet) {
        if (!connection.guard.accept(packet)) {
            connection.messagesRejected++
            // A peer that restarted resets its counter; allow a fresh start after three rejections
            // in a row from an otherwise valid device.
            if (connection.messagesRejected % 25L == 0L) connection.guard.resetDevice(packet.deviceId)
            return
        }

        when (packet) {
            is HelloPacket -> {
                if (packet.role != DeviceRole.SECONDARY) {
                    sendAck(socket, packet, ok = false, message = "this device is the MASTER; connect as SECONDARY")
                    return
                }
                connection.deviceId = packet.deviceId
                connection.deviceName = packet.deviceName
                val ack = HelloAckPacket(
                    sequence = nextSequence(),
                    deviceId = deviceId,
                    sentAtNs = now(),
                    accepted = true,
                    serverDeviceName = deviceName,
                    appVersion = appVersion,
                    serverTimeNs = now(),
                    requiredSchemaVersion = PROTOCOL_VERSION,
                )
                runCatching { socket.send(codec.encode(ack)) }
                listener?.onClientConnected(packet.deviceId, packet.deviceName)
            }

            is TimeSyncRequestPacket -> {
                val t1 = now()
                val response = TimeSyncResponsePacket(
                    sequence = nextSequence(),
                    deviceId = deviceId,
                    sentAtNs = now(),
                    t0ClientNs = packet.t0ClientNs,
                    t1ServerNs = t1,
                    t2ServerNs = now(),
                    clientRound = packet.clientRound,
                )
                runCatching { socket.send(codec.encode(response)) }
            }

            is TimeSyncReportPacket -> {
                val sample = runCatching {
                    ClockSample(
                        t0ClientNs = packet.t0ClientNs,
                        t1ServerNs = packet.t1ServerNs,
                        t2ServerNs = packet.t2ServerNs,
                        t3ClientNs = packet.t3ClientNs,
                    )
                }.getOrNull()
                if (sample != null) listener?.onClockSample(packet.deviceId, sample)
            }

            is ObservationPacket -> {
                val observation = PacketCodec.packetToObservation(packet)
                connection.observationsReceived++
                listener?.onObservation(packet.deviceId, observation, now())
            }

            is StatusPacket -> listener?.onStatus(packet.deviceId, packet)

            is CalibrationFramePacket -> listener?.onCalibrationFrame(packet.deviceId, packet.observation)

            is PingPacket -> sendTimeSyncPong(packet.deviceId, packet)

            is PongPacket -> Unit

            is AckPacket -> listener?.onDiagnostic("peer ack: ${packet.message}")

            is HelloAckPacket, is TimeSyncResponsePacket, is CalibrationCommandPacket -> Unit
        }
    }

    private fun sendAck(socket: WebSocket, forPacket: Packet, ok: Boolean, message: String) {
        val ack = AckPacket(
            sequence = nextSequence(),
            deviceId = deviceId,
            sentAtNs = now(),
            inReplyToSequence = forPacket.sequence,
            ok = ok,
            message = message,
        )
        runCatching { socket.send(codec.encode(ack)) }
    }

    companion object {
        private const val TAG = "MasterServer"
        const val DEFAULT_PORT = 45870
    }
}
