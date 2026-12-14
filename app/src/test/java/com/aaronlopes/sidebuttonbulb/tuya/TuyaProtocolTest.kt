package com.aaronlopes.sidebuttonbulb.tuya

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class TuyaProtocolTest {

    private val testKeyStr = "0123456789abcdef"
    private val testKey = testKeyStr.toByteArray(Charsets.ISO_8859_1)

    @Test
    fun packAndUnpack55aaCrc32Roundtrip() {
        val payload = "{\"dps\":{\"20\":true}}".toByteArray(Charsets.UTF_8)
        val packed = TuyaFraming.pack55aa(seqNo = 7, cmd = TuyaConstants.CMD_CONTROL, payload = payload, hmacKey = null)
        val unpacked = TuyaFraming.unpack(packed, key = null, expectRetCode = false)

        assertEquals(7, unpacked.seqNo)
        assertEquals(TuyaConstants.CMD_CONTROL, unpacked.cmd)
        assertTrue(unpacked.integrityValid)
        assertEquals(payload.toString(Charsets.UTF_8), unpacked.payload.toString(Charsets.UTF_8))

        // Flip a byte in payload -> CRC32 must fail
        val tampered = packed.copyOf()
        tampered[TuyaConstants.HEADER_LEN_55AA] = (tampered[TuyaConstants.HEADER_LEN_55AA].toInt() xor 0xFF).toByte()
        assertFalse(TuyaFraming.unpack(tampered, key = null, expectRetCode = false).integrityValid)
    }

    @Test
    fun packAndUnpack55aaHmacRoundtrip() {
        val payload = "encrypted-payload".toByteArray(Charsets.UTF_8)
        val packed = TuyaFraming.pack55aa(seqNo = 12, cmd = TuyaConstants.CMD_CONTROL_NEW, payload = payload, hmacKey = testKey)
        val unpacked = TuyaFraming.unpack(packed, key = testKey, expectRetCode = false)

        assertEquals(12, unpacked.seqNo)
        assertEquals(TuyaConstants.CMD_CONTROL_NEW, unpacked.cmd)
        assertTrue(unpacked.integrityValid)
        assertTrue(payload.contentEquals(unpacked.payload))

        // Wrong HMAC key must fail integrity check
        val wrongKey = "fedcba9876543210".toByteArray(Charsets.ISO_8859_1)
        assertFalse(TuyaFraming.unpack(packed, key = wrongKey, expectRetCode = false).integrityValid)
    }

    @Test
    fun packAndUnpack6699GcmRoundtripAndAadProtection() {
        val payload = "{\"dps\":{\"20\":false}}".toByteArray(Charsets.UTF_8)
        val packed = TuyaFraming.pack6699(
            seqNo = 42,
            cmd = TuyaConstants.CMD_DP_QUERY_NEW,
            payload = payload,
            gcmKey = testKey,
            retCode = 0
        )
        val unpacked = TuyaFraming.unpack(packed, key = testKey, expectRetCode = true)

        assertEquals(42, unpacked.seqNo)
        assertEquals(TuyaConstants.CMD_DP_QUERY_NEW, unpacked.cmd)
        assertEquals(0, unpacked.retCode)
        assertTrue(unpacked.integrityValid)
        assertEquals(payload.toString(Charsets.UTF_8), unpacked.payload.toString(Charsets.UTF_8))

        // Tamper with seqNo in header (covered by AAD) -> GCM authentication must fail
        val tamperedHeader = packed.copyOf()
        tamperedHeader[9] = (tamperedHeader[9].toInt() xor 0x01).toByte()
        assertFalse(TuyaFraming.unpack(tamperedHeader, key = testKey, expectRetCode = true).integrityValid)
    }

    @Test
    fun udpAnnouncementDecryptionSupports31_33_and_35() {
        val sampleJson = """{"ip":"192.168.1.77","gwId":"eb1234567890abcdef","version":"3.5","productKey":"elgin123"}"""

        // v3.1 plaintext inside 55AA (with 4-byte retcode 0)
        val plainWithRet = ByteBuffer.allocate(4 + sampleJson.length).order(ByteOrder.BIG_ENDIAN)
            .putInt(0)
            .put(sampleJson.toByteArray(Charsets.UTF_8))
            .array()
        val pkt31 = TuyaFraming.pack55aa(0, TuyaConstants.CMD_UDP_NEW, plainWithRet, hmacKey = null)
        val parsed31 = TuyaLanScanner.parseUdpAnnouncement(pkt31, "192.168.1.99")
        assertNotNull(parsed31)
        assertEquals("192.168.1.77", parsed31!!.ip)
        assertEquals("eb1234567890abcdef", parsed31.deviceId)

        // v3.3 AES-ECB encrypted with UDP_KEY inside 55AA
        val enc33 = TuyaCrypto.aesEcbEncrypt(TuyaConstants.UDP_KEY, sampleJson.toByteArray(Charsets.UTF_8), pad = true)
        val encWithRet = ByteBuffer.allocate(4 + enc33.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(0)
            .put(enc33)
            .array()
        val pkt33 = TuyaFraming.pack55aa(0, TuyaConstants.CMD_UDP_NEW, encWithRet, hmacKey = null)
        val parsed33 = TuyaLanScanner.parseUdpAnnouncement(pkt33, "192.168.1.99")
        assertNotNull(parsed33)
        assertEquals("eb1234567890abcdef", parsed33!!.deviceId)

        // v3.5 AES-GCM inside 6699 with UDP_KEY
        val pkt35 = TuyaFraming.pack6699(
            seqNo = 0,
            cmd = TuyaConstants.CMD_REQ_DEVINFO,
            payload = sampleJson.toByteArray(Charsets.UTF_8),
            gcmKey = TuyaConstants.UDP_KEY,
            retCode = 0
        )
        val parsed35 = TuyaLanScanner.parseUdpAnnouncement(pkt35, "192.168.1.99")
        assertNotNull(parsed35)
        assertEquals(TuyaProtocolVersion.V3_5, parsed35!!.version)
        assertEquals("192.168.1.77", parsed35.ip)
    }

    @Test
    fun endToEndToggleProtocol33() {
        val bulbState = AtomicBoolean(false)
        withMockBulbServer(TuyaProtocolVersion.V3_3, bulbState, dpId = "20") { port ->
            val client = TuyaLocalClient(connectTimeoutMs = 2000, readTimeoutMs = 2000)
            val cfg = TuyaDeviceConfig(
                ip = "127.0.0.1",
                deviceId = "eb_mock_33",
                localKey = testKeyStr,
                version = TuyaProtocolVersion.V3_3,
                port = port
            )
            val r1 = client.toggle(cfg)
            assertFalse(r1.previousState)
            assertTrue(r1.newState)
            assertEquals("20", r1.dpId)
            assertTrue(bulbState.get())

            val r2 = client.toggle(cfg)
            assertTrue(r2.previousState)
            assertFalse(r2.newState)
            assertFalse(bulbState.get())
        }
    }

    @Test
    fun endToEndToggleProtocol34WithSessionNegotiation() {
        val bulbState = AtomicBoolean(true)
        withMockBulbServer(TuyaProtocolVersion.V3_4, bulbState, dpId = "20") { port ->
            val client = TuyaLocalClient(connectTimeoutMs = 2000, readTimeoutMs = 2000)
            val cfg = TuyaDeviceConfig(
                ip = "127.0.0.1",
                deviceId = "eb_mock_34",
                localKey = testKeyStr,
                version = TuyaProtocolVersion.V3_4,
                port = port
            )
            val r1 = client.toggle(cfg)
            assertTrue(r1.previousState)
            assertFalse(r1.newState)
            assertEquals(TuyaProtocolVersion.V3_4, r1.protocolVersion)
            assertFalse(bulbState.get())
        }
    }

    @Test
    fun endToEndToggleProtocol35AndAutoDetection() {
        val bulbState = AtomicBoolean(false)
        withMockBulbServer(TuyaProtocolVersion.V3_5, bulbState, dpId = "20") { port ->
            val client = TuyaLocalClient(connectTimeoutMs = 2000, readTimeoutMs = 2000)
            val cfg = TuyaDeviceConfig(
                ip = "127.0.0.1",
                deviceId = "eb_mock_35",
                localKey = testKeyStr,
                version = TuyaProtocolVersion.AUTO,
                port = port
            )
            val r1 = client.toggle(cfg)
            assertFalse(r1.previousState)
            assertTrue(r1.newState)
            assertEquals(TuyaProtocolVersion.V3_5, r1.protocolVersion)
            assertEquals("20", r1.dpId)
            assertTrue(bulbState.get())
        }
    }

    @Test
    fun wrongLocalKeyFailsCleanlyOnProtocol35() {
        val bulbState = AtomicBoolean(false)
        withMockBulbServer(TuyaProtocolVersion.V3_5, bulbState, dpId = "20") { port ->
            val client = TuyaLocalClient(connectTimeoutMs = 1500, readTimeoutMs = 1500, maxAttempts = 1)
            val cfg = TuyaDeviceConfig(
                ip = "127.0.0.1",
                deviceId = "eb_mock_35",
                localKey = "wrongkeywrongkey",
                version = TuyaProtocolVersion.V3_5,
                port = port
            )
            try {
                client.toggle(cfg)
                fail("Expected TuyaProtocolException for wrong local key")
            } catch (e: TuyaProtocolException) {
                assertTrue(e.message!!.contains("3.5"))
            }
        }
    }

    @Test
    fun retryRecoversWhenFirstConnectionDrops() {
        val bulbState = AtomicBoolean(false)
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        val running = AtomicBoolean(true)
        var acceptedCount = 0

        val future = executor.submit {
            while (running.get()) {
                val clientSock = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                acceptedCount++
                if (acceptedCount == 1) {
                    // Simulate a sleeping bulb dropping the very first connection
                    runCatching { clientSock.close() }
                } else {
                    clientSock.use { sock ->
                        handleMockConnection(sock, TuyaProtocolVersion.V3_5, bulbState, "20")
                    }
                }
            }
        }

        try {
            val client = TuyaLocalClient(
                connectTimeoutMs = 1500,
                readTimeoutMs = 1500,
                maxAttempts = 2,
                retryDelayMs = 50L
            )
            val cfg = TuyaDeviceConfig(
                ip = "127.0.0.1",
                deviceId = "eb_mock_retry",
                localKey = testKeyStr,
                version = TuyaProtocolVersion.V3_5,
                port = server.localPort
            )
            val result = client.toggle(cfg)
            assertTrue(result.newState)
            assertTrue(bulbState.get())
            assertEquals(2, acceptedCount)
        } finally {
            running.set(false)
            runCatching { server.close() }
            future.cancel(true)
            executor.shutdownNow()
        }
    }

    private fun withMockBulbServer(
        version: TuyaProtocolVersion,
        state: AtomicBoolean,
        dpId: String,
        block: (port: Int) -> Unit
    ) {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        val running = AtomicBoolean(true)

        val future = executor.submit {
            while (running.get()) {
                val clientSock = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                clientSock.use { sock ->
                    handleMockConnection(sock, version, state, dpId)
                }
            }
        }

        try {
            block(server.localPort)
        } finally {
            running.set(false)
            runCatching { server.close() }
            future.cancel(true)
            executor.shutdownNow()
        }
    }

    private fun handleMockConnection(
        sock: java.net.Socket,
        version: TuyaProtocolVersion,
        state: AtomicBoolean,
        dpId: String
    ) {
        val input = sock.getInputStream()
        val output = sock.getOutputStream()
        var sessionKey = testKey

        try {
            if (version == TuyaProtocolVersion.V3_4 || version == TuyaProtocolVersion.V3_5) {
                // Step 1: client sends localNonce
                val step1 = TuyaFraming.readFrame(input, key = testKey, expectRetCode = false)
                if (!step1.integrityValid || step1.cmd != TuyaConstants.CMD_SESS_KEY_NEG_START) return
                val localNonce = if (version == TuyaProtocolVersion.V3_4) {
                    TuyaCrypto.aesEcbDecrypt(testKey, step1.payload, unpad = true)
                } else {
                    step1.payload
                }

                // Step 2: server replies with remoteNonce(16) || HMAC(testKey, localNonce)(32)
                val remoteNonce = "0123456789ABCDEF".toByteArray(Charsets.ISO_8859_1)
                val respPlain = remoteNonce + TuyaCrypto.hmacSha256(testKey, localNonce)
                val respBytes = if (version == TuyaProtocolVersion.V3_4) {
                    val enc = TuyaCrypto.aesEcbEncrypt(testKey, respPlain, pad = true)
                    pack55aaServer(step1.seqNo, TuyaConstants.CMD_SESS_KEY_NEG_RESP, 0, enc, hmacKey = testKey)
                } else {
                    TuyaFraming.pack6699(step1.seqNo, TuyaConstants.CMD_SESS_KEY_NEG_RESP, respPlain, gcmKey = testKey, retCode = 0)
                }
                output.write(respBytes)
                output.flush()

                // Step 3: client sends HMAC(testKey, remoteNonce)
                val step3 = TuyaFraming.readFrame(input, key = testKey, expectRetCode = false)
                if (!step3.integrityValid || step3.cmd != TuyaConstants.CMD_SESS_KEY_NEG_FINISH) return
                val clientFinish = if (version == TuyaProtocolVersion.V3_4) {
                    TuyaCrypto.aesEcbDecrypt(testKey, step3.payload, unpad = true)
                } else {
                    step3.payload
                }
                val expectedFinish = TuyaCrypto.hmacSha256(testKey, remoteNonce)
                if (!clientFinish.contentEquals(expectedFinish)) return

                sessionKey = TuyaCrypto.deriveSessionKey(version, testKey, localNonce, remoteNonce)
            }

            // Serve DP_QUERY and CONTROL commands on the session
            while (true) {
                val frameKey = if (version == TuyaProtocolVersion.V3_3) null else sessionKey
                val req = TuyaFraming.readFrame(input, key = frameKey, expectRetCode = false)
                if (!req.integrityValid) return

                when (req.cmd) {
                    TuyaConstants.CMD_DP_QUERY, TuyaConstants.CMD_DP_QUERY_NEW -> {
                        val json = JSONObject().put("dps", JSONObject().put(dpId, state.get())).toString()
                        val reply = encodeServerPayload(version, req.seqNo, req.cmd, json.toByteArray(Charsets.UTF_8), sessionKey)
                        output.write(reply)
                        output.flush()
                    }
                    TuyaConstants.CMD_CONTROL, TuyaConstants.CMD_CONTROL_NEW -> {
                        val plain = decodeClientCommand(version, req.payload, sessionKey)
                        val obj = JSONObject(plain)
                        val dps = obj.optJSONObject("dps") ?: obj.getJSONObject("data").getJSONObject("dps")
                        state.set(dps.getBoolean(dpId))
                        val ack = encodeServerPayload(version, req.seqNo, req.cmd, ByteArray(0), sessionKey)
                        output.write(ack)
                        output.flush()
                    }
                }
            }
        } catch (_: Exception) {
            // Client closed connection
        }
    }

    private fun decodeClientCommand(version: TuyaProtocolVersion, payload: ByteArray, key: ByteArray): String {
        val headerLen = 15
        val raw = when (version) {
            TuyaProtocolVersion.V3_3 -> {
                val enc = payload.copyOfRange(headerLen, payload.size)
                TuyaCrypto.aesEcbDecrypt(key, enc, unpad = true)
            }
            TuyaProtocolVersion.V3_4 -> {
                val dec = TuyaCrypto.aesEcbDecrypt(key, payload, unpad = true)
                dec.copyOfRange(headerLen, dec.size)
            }
            TuyaProtocolVersion.V3_5 -> payload.copyOfRange(headerLen, payload.size)
            TuyaProtocolVersion.AUTO -> payload
        }
        return raw.toString(Charsets.UTF_8)
    }

    private fun encodeServerPayload(
        version: TuyaProtocolVersion,
        seqNo: Int,
        cmd: Int,
        plain: ByteArray,
        key: ByteArray
    ): ByteArray {
        return when (version) {
            TuyaProtocolVersion.V3_3 -> {
                val body = if (plain.isEmpty()) ByteArray(0) else TuyaCrypto.aesEcbEncrypt(key, plain, pad = true)
                pack55aaServer(seqNo, cmd, 0, body, hmacKey = null)
            }
            TuyaProtocolVersion.V3_4 -> {
                val body = if (plain.isEmpty()) ByteArray(0) else TuyaCrypto.aesEcbEncrypt(key, plain, pad = true)
                pack55aaServer(seqNo, cmd, 0, body, hmacKey = key)
            }
            TuyaProtocolVersion.V3_5 -> {
                TuyaFraming.pack6699(seqNo, cmd, plain, gcmKey = key, retCode = 0)
            }
            TuyaProtocolVersion.AUTO -> throw IllegalStateException()
        }
    }

    private fun pack55aaServer(
        seqNo: Int,
        cmd: Int,
        retCode: Int,
        payload: ByteArray,
        hmacKey: ByteArray?
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        baos.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(retCode).array())
        baos.write(payload)
        return TuyaFraming.pack55aa(seqNo, cmd, baos.toByteArray(), hmacKey)
    }
}
