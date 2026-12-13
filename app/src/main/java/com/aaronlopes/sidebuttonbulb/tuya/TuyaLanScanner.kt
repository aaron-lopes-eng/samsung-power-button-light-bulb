package com.aaronlopes.sidebuttonbulb.tuya

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

data class DiscoveredBulb(
    val ip: String,
    val deviceId: String,
    val version: TuyaProtocolVersion,
    val rawVersion: String,
    val productKey: String,
    val source: String = "UDP"
)

/**
 * Discovers Tuya / Elgin smart bulbs on the local LAN using:
 * 1. UDP broadcasts on ports 6666 (v3.1), 6667 (v3.3/3.4/3.5), and 7000 (v3.5 REQ_DEVINFO).
 * 2. Fast parallel TCP port 6668 /24 subnet scan as a fallback (crucial on Android when
 *    Smart Life or Elgin Smart is already holding UDP port 6667 under another app UID).
 */
object TuyaLanScanner {

    suspend fun scan(durationMs: Long = 6500L): List<DiscoveredBulb> = withContext(Dispatchers.IO) {
        val byIp = ConcurrentHashMap<String, DiscoveredBulb>()
        val deadline = System.currentTimeMillis() + durationMs

        coroutineScope {
            val udp6666 = async { listenPort(6666, deadline, byIp) }
            val udp6667 = async { listenPort(6667, deadline, byIp) }
            val udp7000 = async { listenAndProbePort7000(deadline, byIp) }
            val tcp6668 = async { scanSubnetTcp6668(byIp) }

            awaitAll(udp6666, udp6667, udp7000, tcp6668)
        }

        byIp.values.sortedBy { it.ip }
    }

    private suspend fun scanSubnetTcp6668(byIp: ConcurrentHashMap<String, DiscoveredBulb>) = coroutineScope {
        val localIp = findLocalIpv4Address() ?: return@coroutineScope
        val parts = localIp.split(".")
        if (parts.size != 4) return@coroutineScope
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}."
        val myLastOctet = parts[3].toIntOrNull() ?: -1

        val semaphore = Semaphore(128)
        (1..254).map { host ->
            async(Dispatchers.IO) {
                if (host == myLastOctet) return@async
                val ip = "$prefix$host"
                semaphore.withPermit {
                    if (isTcpPortOpen(ip, 6668, timeoutMs = 1600)) {
                        // Only insert TCP candidate if UDP hasn't already filled full metadata
                        byIp.putIfAbsent(
                            ip,
                            DiscoveredBulb(
                                ip = ip,
                                deviceId = "",
                                version = TuyaProtocolVersion.AUTO,
                                rawVersion = "auto",
                                productKey = "",
                                source = "TCP:6668"
                            )
                        )
                    }
                }
            }
        }.awaitAll()
    }

    private fun isTcpPortOpen(ip: String, port: Int, timeoutMs: Int): Boolean {
        return runCatching {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(ip, port), timeoutMs)
            }
            true
        }.getOrDefault(false)
    }

    private fun listenPort(
        port: Int,
        deadlineMs: Long,
        byIp: ConcurrentHashMap<String, DiscoveredBulb>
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
                    if (parsed != null && parsed.ip.isNotBlank()) {
                        // UDP contains richer metadata (deviceId + exact protocol version), so overwrite TCP entry
                        byIp[parsed.ip] = parsed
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
        byIp: ConcurrentHashMap<String, DiscoveredBulb>
    ) {
        val socket = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(7000))
                soTimeout = 400
            }
        }.getOrNull() ?: runCatching {
            // If port 7000 is already bound by Smart Life, still send REQ_DEVINFO from an ephemeral port
            DatagramSocket().apply {
                broadcast = true
                soTimeout = 400
            }
        }.getOrNull() ?: return

        socket.use { sock ->
            sendV35DiscoveryBroadcast(sock)
            var lastProbeMs = System.currentTimeMillis()
            val buf = ByteArray(2048)

            while (System.currentTimeMillis() < deadlineMs) {
                if (System.currentTimeMillis() - lastProbeMs >= 2000L) {
                    sendV35DiscoveryBroadcast(sock)
                    lastProbeMs = System.currentTimeMillis()
                }
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    val raw = packet.data.copyOfRange(0, packet.length)
                    val parsed = parseUdpAnnouncement(raw, packet.address.hostAddress ?: "")
                    if (parsed != null && parsed.ip.isNotBlank()) {
                        byIp[parsed.ip] = parsed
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
            productKey = productKey,
            source = "UDP"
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
                val noRet = runCatching {
                    TuyaFraming.unpack(raw, key = TuyaConstants.UDP_KEY, expectRetCode = false)
                }.getOrNull() ?: return null
                if (!noRet.integrityValid) return null
                val rawBytes = noRet.payload
                val text = if (rawBytes.size > 4 && rawBytes[0] != '{'.code.toByte() && rawBytes[4] == '{'.code.toByte()) {
                    rawBytes.copyOfRange(4, rawBytes.size).toString(Charsets.UTF_8)
                } else {
                    rawBytes.toString(Charsets.UTF_8)
                }.trimEnd('\u0000').trim()
                text.takeIf { it.startsWith("{") }
            }
            TuyaConstants.PREFIX_55AA -> {
                val frame = runCatching {
                    TuyaFraming.unpack(raw, key = null, expectRetCode = true)
                }.getOrNull() ?: return null
                val plainCandidate = frame.payload.toString(Charsets.UTF_8).trimEnd('\u0000').trim()
                if (plainCandidate.startsWith("{")) {
                    plainCandidate
                } else {
                    runCatching {
                        TuyaCrypto.aesEcbDecrypt(TuyaConstants.UDP_KEY, frame.payload, unpad = true)
                            .toString(Charsets.UTF_8)
                            .trimEnd('\u0000')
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
                // Prefer wlan interfaces over cellular/VPN interfaces
                val name = iface.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("tun") || name.startsWith("ccmni")) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        return addr.hostAddress
                    }
                }
            }
            null
        }.getOrNull()
    }
}
