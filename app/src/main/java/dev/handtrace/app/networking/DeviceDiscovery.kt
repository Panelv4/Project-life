package dev.handtrace.app.networking

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * LAN discovery over UDP broadcast — a convenience so the phone can find the tablet without the
 * user typing an IP address. Manual IP entry always remains available (and is the documented
 * fallback when a network blocks broadcast traffic).
 */
class DeviceDiscovery {

    data class DiscoveredServer(val host: String, val port: Int, val name: String)

    private var beaconThread: Thread? = null
    private var listeningSocket: DatagramSocket? = null

    @Volatile
    private var beaconRunning = false

    /** Runs on the tablet: answers discovery probes with the server's address. */
    fun startBeacon(serverName: String, serverPort: Int, log: (String) -> Unit = {}): Boolean {
        stopBeacon()
        return try {
            val socket = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(DISCOVERY_PORT))
            }
            listeningSocket = socket
            beaconRunning = true
            beaconThread = Thread({
                val buffer = ByteArray(256)
                while (beaconRunning) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.soTimeout = 1000
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length).trim()
                        if (text.startsWith(PROBE_PREFIX)) {
                            val reply = "$REPLY_PREFIX|$serverPort|$serverName"
                            val data = reply.toByteArray()
                            socket.send(DatagramPacket(data, data.size, packet.address, packet.port))
                        }
                    } catch (timeout: SocketTimeoutException) {
                        // normal: keep waiting
                    } catch (t: Throwable) {
                        if (beaconRunning) Log.w(TAG, "beacon error", t)
                    }
                }
            }, "handtrace-beacon").apply { isDaemon = true; start() }
            log("discovery beacon active on UDP $DISCOVERY_PORT")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "could not start discovery beacon", t)
            log("discovery beacon unavailable: ${t.message}")
            false
        }
    }

    fun stopBeacon() {
        beaconRunning = false
        beaconThread?.interrupt()
        beaconThread = null
        runCatching { listeningSocket?.close() }
        listeningSocket = null
    }

    /** Runs on the phone: broadcasts a probe and collects answers for [timeoutMs]. */
    fun discover(timeoutMs: Long = 2500L): List<DiscoveredServer> {
        val found = LinkedHashMap<String, DiscoveredServer>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply { broadcast = true; soTimeout = 400 }
            val probe = "$PROBE_PREFIX|android".toByteArray()
            val broadcastAddress = InetAddress.getByName("255.255.255.255")
            val deadline = System.currentTimeMillis() + timeoutMs
            var attempts = 0
            while (System.currentTimeMillis() < deadline) {
                attempts++
                runCatching {
                    socket.send(DatagramPacket(probe, probe.size, broadcastAddress, DISCOVERY_PORT))
                }
                val receiveUntil = System.currentTimeMillis() + 350
                while (System.currentTimeMillis() < receiveUntil) {
                    val buffer = ByteArray(256)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length).trim()
                        val parts = text.split("|")
                        if (parts.size >= 3 && parts[0] == REPLY_PREFIX) {
                            val host = packet.address.hostAddress ?: continue
                            found[host] = DiscoveredServer(host, parts[1].toIntOrNull() ?: MasterServer.DEFAULT_PORT, parts[2])
                        }
                    } catch (timeout: SocketTimeoutException) {
                        break
                    }
                }
                if (found.isNotEmpty() && attempts > 0) break
            }
        } catch (t: Throwable) {
            Log.w(TAG, "discovery failed", t)
        } finally {
            runCatching { socket?.close() }
        }
        return found.values.toList()
    }

    companion object {
        private const val TAG = "DeviceDiscovery"
        const val DISCOVERY_PORT = 45871
        const val PROBE_PREFIX = "HANDTRACE_DISCOVER_V1"
        const val REPLY_PREFIX = "HANDTRACE_SERVER_V1"
    }
}
