package com.elgin.sidebuttonbulb.tuya

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

data class DiscoveredBulb(
    val ip: String,
    val deviceId: String,
    val version: TuyaProtocolVersion,
    val rawVersion: String,
    val productKey: String
)

/**
 * Listens for Tuya local LAN UDP discovery broadcasts on ports 6666 (v3.1),
 * 6667 (v3.3/v3.4), and 7000 (v3.5) and sends a v3.5 REQ_DEVINFO broadcast.
 */
object TuyaLanScanner {

    suspend fun scan(durationMs: Long = 4500L): List<DiscoveredBulb> = withContext(Dispatchers.IO) {
        val found = ConcurrentHashMap<String, DiscoveredBulb>()
        val deadline = System.currentTimeMillis() + durationMs

        coroutineScope {
            val jobs = listOf(
                async { listenPort(6666, deadline, found) },
                async { listenPort(6667, deadline, found) },
                async { listenAndProbePort7000(deadline, found) }
            )
            jobs.awaitAll()
        }

        found.values.sortedBy { it.ip }
    }

    private fun listenPort(
        port: Int,
        deadlineMs: Long,
        found: ConcurrentHashMap<String, DiscoveredBulb>
    ) {
        val socket = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(port))
                soTimeout = 400
            }
        }.getOrNull() ?: return

        socket.use { sock ->
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() < deadlineMs) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    val raw = packet.data.copyOfRange(0, packet.length)
                    val parsed = parseUdpAnnouncement(raw, packet.address.hostAddress ?: "")
                    if (parsed != null) {
                        found[parsed.deviceId] = parsed
                    }
                } catch (_: SocketTimeoutException) {
                    // Continue until deadline
                } catch (_: Exception) {
                    // Ignore malformed packets from other LAN devices
                }
            }
        }
    }

    private fun listenAndProbePort7000(
        deadlineMs: Long,
        found: ConcurrentHashMap<String, DiscoveredBulb>
    ) {
        val socket = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(7000))
                soTimeout = 400
            }
        }.getOrNull() ?: return

        socket.use { sock ->
            sendV35DiscoveryBroadcast(sock)
            var lastProbeMs = System.currentTimeMillis()
            val buf = ByteArray(2048)

            while (System.currentTimeMillis() < deadlineMs) {
                if (System.currentTimeMillis() - lastProbeMs >= 1800L) {
                    sendV35DiscoveryBroadcast(sock)
                    lastProbeMs = System.currentTimeMillis()
                }
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    val raw = packet.data.copyOfRange(0, packet.length)
                    val parsed = parseUdpAnnouncement(raw, packet.address.hostAddress ?: "")
                    if (parsed != null) {
                        found[parsed.deviceId] = parsed
                    }
                } catch (_: SocketTimeoutException) {
                    // Continue until deadline
                } catch (_: Exception) {
                    // Ignore non-Tuya packets
                }
            }
        }
    }

    private fun sendV35DiscoveryBroadcast(socket: DatagramSocket) {
        val localIp = findLocalIpv4Address() ?: "0.0.0.0"
        val payload = JSONObject()
            .put("from", "app")
            .put("ip", localIp)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val packetBytes = TuyaFraming.pack6699(
            seqNo = 0,
            cmd = TuyaConstants.CMD_REQ_DEVINFO,
            payload = payload,
            gcmKey = TuyaConstants.UDP_KEY
        )

        val targets = linkedSetOf(InetAddress.getByName("255.255.255.255"))
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.interfaceAddresses) {
                    val bcast = addr.broadcast
                    if (bcast is Inet4Address) {
                        targets += bcast
                    }
                }
            }
        }

        for (target in targets) {
            runCatching {
                socket.send(DatagramPacket(packetBytes, packetBytes.size, target, 7000))
            }
        }
    }

    internal fun parseUdpAnnouncement(raw: ByteArray, fallbackIp: String): DiscoveredBulb? {
        val jsonText = decryptUdpPayload(raw) ?: return null
        val json = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val deviceId = json.optString("gwId").ifBlank { json.optString("id") }
        if (deviceId.isBlank()) return null

        val ip = json.optString("ip").ifBlank { fallbackIp }
        val rawVersion = json.optString("version", "3.3")
        val version = TuyaProtocolVersion.fromString(rawVersion)
        val productKey = json.optString("productKey", "")

        return DiscoveredBulb(
            ip = ip,
            deviceId = deviceId,
            version = version,
            rawVersion = rawVersion,
            productKey = productKey
        )
    }

    internal fun decryptUdpPayload(raw: ByteArray): String? {
        if (raw.size < 20) return null
        val prefix = ((raw[0].toInt() and 0xFF) shl 24) or
            ((raw[1].toInt() and 0xFF) shl 16) or
            ((raw[2].toInt() and 0xFF) shl 8) or
            (raw[3].toInt() and 0xFF)

        return when (prefix) {
            TuyaConstants.PREFIX_6699 -> {
                val frame = runCatching {
                    TuyaFraming.unpack(raw, key = TuyaConstants.UDP_KEY, expectRetCode = true)
                }.getOrNull() ?: return null
                if (!frame.integrityValid) return null
                val text = frame.payload.toString(Charsets.UTF_8).trim()
                if (text.startsWith("{")) text else {
                    // Some v3.5 UDP broadcasts omit the 4-byte retcode
                    val noRet = runCatching {
                        TuyaFraming.unpack(raw, key = TuyaConstants.UDP_KEY, expectRetCode = false)
                    }.getOrNull()
                    noRet?.payload?.toString(Charsets.UTF_8)?.trim()?.takeIf { it.startsWith("{") }
                }
            }
            TuyaConstants.PREFIX_55AA -> {
                val frame = runCatching {
                    TuyaFraming.unpack(raw, key = null, expectRetCode = true)
                }.getOrNull() ?: return null
                val plainCandidate = frame.payload.toString(Charsets.UTF_8).trim()
                if (plainCandidate.startsWith("{")) {
                    plainCandidate
                } else {
                    runCatching {
                        TuyaCrypto.aesEcbDecrypt(TuyaConstants.UDP_KEY, frame.payload, unpad = true)
                            .toString(Charsets.UTF_8)
                            .trim()
                    }.getOrNull()?.takeIf { it.startsWith("{") }
                }
            }
            else -> null
        }
    }

    private fun findLocalIpv4Address(): String? {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress
                    }
                }
            }
            null
        }.getOrNull()
    }
}
