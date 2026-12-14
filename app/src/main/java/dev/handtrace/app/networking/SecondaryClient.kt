package dev.handtrace.app.networking

import android.os.SystemClock
import android.util.Log
import dev.handtrace.core.calibration.CheckerboardObservation
import dev.handtrace.core.model.TimestampSource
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
import dev.handtrace.core.protocol.PongPacket
import dev.handtrace.core.protocol.SequenceGuard
import dev.handtrace.core.protocol.StatusPacket
import dev.handtrace.core.protocol.TimeSyncReportPacket
import dev.handtrace.core.protocol.TimeSyncRequestPacket
import dev.handtrace.core.protocol.TimeSyncResponsePacket
import dev.handtrace.core.sync.ClockModel
import dev.handtrace.core.sync.ClockSample
import dev.handtrace.core.sync.ClockSynchronizer
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * WebSocket client run by the phone (SECONDARY).
 *
 * Handles the handshake, the periodic four-timestamp clock-sync exchange, transmission of hand
 * observations and calibration frames, and automatic reconnection with exponential backoff while
 * the socket stays down. Every outbound observation carries the *capture* timestamp of the frame.
 */
class SecondaryClient(
    private val deviceId: String,
    private val deviceName: String,
    private val appVersion: String,
    private val androidVersion: String,
    private val cameraLabel: String,
    private val imageWidth: Int,
    private val imageHeight: Int,
) {
    interface Listener {
        fun onConnected(serverName: String)
        fun onDisconnected(reason: String, willRetry: Boolean)
        fun onClockModel(model: ClockModel?)
        fun onCalibrationCommand(command: CalibrationCommandPacket)
        fun onDiagnostic(message: String)
        fun onTransmissionStats(bytesPerSecond: Double, queue: Int)
    }

    var listener: Listener? = null

    private val codec = PacketCodec()
    private val synchronizer = ClockSynchronizer()
    private val guard = SequenceGuard()
    private var socket: WebSocketClient? = null
    private var scheduler: ScheduledExecutorService? = null
    private var sequence = 0L
    private var syncRound = 0L
    private var pendingSyncSendNs = 0L
    private var host: String = ""
    private var port: Int = MasterServer.DEFAULT_PORT
    private var shouldReconnect = false
    private var reconnectAttempt = 0
    private var lastBytes = 0L

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var serverName: String = ""
        private set

    var currentModel: ClockModel? = null
        private set

    val syncSamples: Int get() = synchronizer.sampleCount

    fun connect(host: String, port: Int = MasterServer.DEFAULT_PORT) {
        this.host = host.trim()
        this.port = port
        shouldReconnect = true
        reconnectAttempt = 0
        openSocket()
        startScheduler()
    }

    fun disconnect() {
        shouldReconnect = false
        scheduler?.shutdownNow()
        scheduler = null
        runCatching { socket?.close() }
        socket = null
        isConnected = false
        synchronizer.clear()
        currentModel = null
    }

    private fun startScheduler() {
        scheduler?.shutdownNow()
        val executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "handtrace-sync") }
        scheduler = executor
        executor.scheduleAtFixedRate({
            if (isConnected) sendTimeSyncRequest()
        }, 500, SYNC_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    private fun openSocket() {
        val uri = try {
            URI("ws://$host:$port")
        } catch (t: Throwable) {
            listener?.onDiagnostic("invalid address: $host")
            return
        }
        val client = object : WebSocketClient(uri) {
            override fun onOpen(handshake: ServerHandshake?) {
                isConnected = true
                reconnectAttempt = 0
                listener?.onDiagnostic("connected to ws://$host:$port")
                sendHello()
                sendTimeSyncRequest()
            }

            override fun onMessage(message: String?) {
                if (message == null) return
                when (val decoded = codec.decode(message)) {
                    is DecodeResult.Rejected -> listener?.onDiagnostic("rejected: ${decoded.reason}")
                    is DecodeResult.Ok -> handle(decoded.packet)
                }
            }

            override fun onClose(code: Int, reason: String?, remote: Boolean) {
                isConnected = false
                listener?.onDisconnected(reason ?: "closed ($code)", shouldReconnect)
                scheduleReconnect()
            }

            override fun onError(ex: Exception?) {
                isConnected = false
                listener?.onDiagnostic("socket error: ${ex?.message}")
            }
        }
        socket = client
        try {
            client.connect()
        } catch (t: Throwable) {
            listener?.onDiagnostic("connect failed: ${t.message}")
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        if (!shouldReconnect) return
        val executor = scheduler ?: return
        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(6)
        val delay = (500L * (1 shl (reconnectAttempt - 1))).coerceAtMost(8_000L)
        executor.schedule({
            if (shouldReconnect && !isConnected) {
                listener?.onDiagnostic("reconnecting in ${delay}ms (attempt $reconnectAttempt)")
                runCatching { socket?.close() }
                openSocket()
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun handle(packet: Packet) {
        if (!guard.accept(packet)) {
            listener?.onDiagnostic("dropped obsolete packet #${packet.sequence}")
            return
        }
        when (packet) {
            is HelloAckPacket -> {
                if (!packet.accepted) {
                    listener?.onDiagnostic("server refused the connection: ${packet.rejectionReason}")
                    shouldReconnect = false
                    return
                }
                serverName = packet.serverDeviceName
                listener?.onConnected(packet.serverDeviceName)
            }

            is TimeSyncResponsePacket -> {
                val t3 = SystemClock.elapsedRealtimeNanos()
                if (packet.t0ClientNs != pendingSyncSendNs) {
                    listener?.onDiagnostic("time-sync response does not match the outstanding request")
                }
                val sample = runCatching {
                    ClockSample(
                        t0ClientNs = packet.t0ClientNs,
                        t1ServerNs = packet.t1ServerNs,
                        t2ServerNs = packet.t2ServerNs,
                        t3ClientNs = t3,
                    )
                }.getOrNull()
                if (sample != null && synchronizer.addSample(sample)) {
                    val model = synchronizer.estimate(SystemClock.elapsedRealtimeNanos())
                    currentModel = model
                    listener?.onClockModel(model)
                    // Share the completed exchange so the tablet can estimate the offset too.
                    send(
                        TimeSyncReportPacket(
                            sequence = nextSequence(),
                            deviceId = deviceId,
                            sentAtNs = SystemClock.elapsedRealtimeNanos(),
                            t0ClientNs = sample.t0ClientNs,
                            t1ServerNs = sample.t1ServerNs,
                            t2ServerNs = sample.t2ServerNs,
                            t3ClientNs = sample.t3ClientNs,
                            clientRound = packet.clientRound,
                        ),
                    )
                }
            }

            is CalibrationCommandPacket -> listener?.onCalibrationCommand(packet)

            is PongPacket -> {
                val now = SystemClock.elapsedRealtimeNanos()
                val rtt = now - packet.echoedSentAtNs
                listener?.onTransmissionStats(0.0, 0)
                listener?.onDiagnostic("ping rtt ${rtt / 1_000_000.0} ms")
            }

            else -> Unit
        }
    }

    private fun sendHello() {
        send(
            HelloPacket(
                sequence = nextSequence(),
                deviceId = deviceId,
                sentAtNs = SystemClock.elapsedRealtimeNanos(),
                deviceName = deviceName,
                role = DeviceRole.SECONDARY,
                appVersion = appVersion,
                androidVersion = androidVersion,
                cameraLabel = cameraLabel,
                imageWidth = imageWidth,
                imageHeight = imageHeight,
                capabilities = listOf("hand_landmarker", "checkerboard", "time_sync_v1"),
            ),
        )
    }

    private fun sendTimeSyncRequest() {
        if (!isConnected) return
        syncRound++
        val t0 = SystemClock.elapsedRealtimeNanos()
        pendingSyncSendNs = t0
        send(
            TimeSyncRequestPacket(
                sequence = nextSequence(),
                deviceId = deviceId,
                sentAtNs = t0,
                t0ClientNs = t0,
                clientRound = syncRound,
            ),
        )
    }

    fun sendObservation(observation: dev.handtrace.core.model.HandObservation): Boolean {
        if (!isConnected) return false
        val packet = PacketCodec.observationToPacket(
            observation = observation,
            sequence = nextSequence(),
            sentAtNs = SystemClock.elapsedRealtimeNanos(),
        )
        return send(packet)
    }

    fun sendStatus(
        captureFps: Double,
        transmissionFps: Double,
        lastFrameId: Long,
        handDetected: Boolean,
        meanConfidence: Double,
        processingLatencyMs: Double,
        bytesPerSecond: Double,
        droppedFrames: Long,
        note: String = "",
    ): Boolean {
        if (!isConnected) return false
        return send(
            StatusPacket(
                sequence = nextSequence(),
                deviceId = deviceId,
                sentAtNs = SystemClock.elapsedRealtimeNanos(),
                captureFps = captureFps,
                transmissionFps = transmissionFps,
                lastFrameId = lastFrameId,
                handDetected = handDetected,
                meanConfidence = meanConfidence,
                processingLatencyMs = processingLatencyMs,
                bytesPerSecond = bytesPerSecond,
                droppedFrames = droppedFrames,
                note = note,
            ),
        )
    }

    fun sendCalibrationFrame(observation: CheckerboardObservation): Boolean {
        if (!isConnected) return false
        return send(
            CalibrationFramePacket(
                sequence = nextSequence(),
                deviceId = deviceId,
                sentAtNs = SystemClock.elapsedRealtimeNanos(),
                observation = observation,
            ),
        )
    }

    private fun send(packet: Packet): Boolean {
        val socket = this.socket ?: return false
        val encoded = runCatching { codec.encode(packet) }.getOrNull() ?: return false
        return try {
            socket.send(encoded)
            lastBytes += encoded.length
            true
        } catch (t: Throwable) {
            Log.w(TAG, "send failed", t)
            false
        }
    }

    private fun nextSequence(): Long = ++sequence

    /** Converts a local capture timestamp into the tablet timeline once sync is established. */
    fun toServerTime(localNs: Long): Pair<Long, Long>? {
        val model = currentModel ?: return null
        return model.serverFromClient(localNs) to model.uncertaintyNs
    }

    fun timestampSourceLabel(source: TimestampSource): String = source.name

    companion object {
        private const val TAG = "SecondaryClient"
        private const val SYNC_INTERVAL_MS = 1_000L
        const val PROTOCOL = PROTOCOL_VERSION
    }
}
