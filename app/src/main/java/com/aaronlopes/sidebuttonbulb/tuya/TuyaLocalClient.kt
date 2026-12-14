package com.aaronlopes.sidebuttonbulb.tuya

import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

data class TuyaDeviceConfig(
    val ip: String,
    val deviceId: String,
    val localKey: String,
    val version: TuyaProtocolVersion = TuyaProtocolVersion.AUTO,
    val switchDpId: String = "",
    val port: Int = 6668
)

data class ToggleResult(
    val previousState: Boolean,
    val newState: Boolean,
    val dpId: String,
    val protocolVersion: TuyaProtocolVersion,
    val elapsedMs: Long
)

data class StatusResult(
    val dps: Map<String, Any>,
    val detectedSwitchDpId: String?,
    val isOn: Boolean?,
    val protocolVersion: TuyaProtocolVersion,
    val elapsedMs: Long
)

class TuyaProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Pure-Kotlin local LAN client for Tuya / Elgin smart bulbs supporting
 * protocol versions 3.3, 3.4, and 3.5 over TCP port 6668.
 */
class TuyaLocalClient(
    private val connectTimeoutMs: Int = 2500,
    private val readTimeoutMs: Int = 2500,
    private val maxAttempts: Int = 2,
    private val retryDelayMs: Long = 250L,
    private val socketFactory: () -> Socket = { Socket() }
) {
    fun toggle(config: TuyaDeviceConfig): ToggleResult {
        validateConfig(config)
        val startMs = System.currentTimeMillis()
        return executeWithVersionFallback(config) { version ->
            withRetry { attempt ->
                openSession(config, version, attempt).use { session ->
                    val dps = session.queryDps()
                    val (dpId, currentState) = resolveSwitchState(dps, config.switchDpId)
                    val targetState = !currentState
                    session.setDp(dpId, targetState)
                    ToggleResult(
                        previousState = currentState,
                        newState = targetState,
                        dpId = dpId,
                        protocolVersion = version,
                        elapsedMs = System.currentTimeMillis() - startMs
                    )
                }
            }
        }
    }

    fun setPower(config: TuyaDeviceConfig, on: Boolean): ToggleResult {
        validateConfig(config)
        val startMs = System.currentTimeMillis()
        return executeWithVersionFallback(config) { version ->
            withRetry { attempt ->
                openSession(config, version, attempt).use { session ->
                    val dpId = if (config.switchDpId.isNotBlank()) {
                        config.switchDpId.trim()
                    } else {
                        val dps = session.queryDps()
                        resolveSwitchState(dps, "").first
                    }
                    session.setDp(dpId, on)
                    ToggleResult(
                        previousState = !on,
                        newState = on,
                        dpId = dpId,
                        protocolVersion = version,
                        elapsedMs = System.currentTimeMillis() - startMs
                    )
                }
            }
        }
    }

    fun queryStatus(config: TuyaDeviceConfig): StatusResult {
        validateConfig(config)
        val startMs = System.currentTimeMillis()
        return executeWithVersionFallback(config) { version ->
            withRetry { attempt ->
                openSession(config, version, attempt).use { session ->
                    val dps = session.queryDps()
                    val preferred = resolveSwitchStateOrNull(dps, config.switchDpId)
                    StatusResult(
                        dps = dps,
                        detectedSwitchDpId = preferred?.first,
                        isOn = preferred?.second,
                        protocolVersion = version,
                        elapsedMs = System.currentTimeMillis() - startMs
                    )
                }
            }
        }
    }

    private fun <T> withRetry(block: (attempt: Int) -> T): T {
        val attempts = maxAttempts.coerceAtLeast(1)
        var lastError: Exception? = null
        for (attempt in 1..attempts) {
            try {
                return block(attempt)
            } catch (e: Exception) {
                lastError = e
                // Do not retry authentication/key mismatch errors
                if (e is TuyaProtocolException &&
                    e.message?.contains("Local key mismatch", ignoreCase = true) == true
                ) {
                    throw e
                }
                if (attempt < attempts && retryDelayMs > 0L) {
                    runCatching { Thread.sleep(retryDelayMs) }
                }
            }
        }
        throw lastError!!
    }

    private fun validateConfig(config: TuyaDeviceConfig) {
        if (config.ip.isBlank()) throw TuyaProtocolException("Bulb IP address is empty")
        if (config.localKey.length != 16) {
            throw TuyaProtocolException(
                "Local key must be exactly 16 characters (currently ${config.localKey.length})"
            )
        }
        if (config.version == TuyaProtocolVersion.V3_3 && config.deviceId.isBlank()) {
            throw TuyaProtocolException("Device ID is required for Tuya protocol 3.3")
        }
    }

    private fun <T> executeWithVersionFallback(
        config: TuyaDeviceConfig,
        block: (TuyaProtocolVersion) -> T
    ): T {
        val versions = if (config.version == TuyaProtocolVersion.AUTO) {
            listOf(TuyaProtocolVersion.V3_5, TuyaProtocolVersion.V3_4, TuyaProtocolVersion.V3_3)
        } else {
            listOf(config.version)
        }

        val errors = mutableListOf<String>()
        for (version in versions) {
            try {
                return block(version)
            } catch (e: Exception) {
                errors += "v${version.wireString}: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        throw TuyaProtocolException("Bulb request failed (${errors.joinToString("; ")})")
    }

    private fun openSession(
        config: TuyaDeviceConfig,
        version: TuyaProtocolVersion,
        attempt: Int
    ): TuyaTcpSession {
        val socket = socketFactory()
        val effectiveConnectTimeout = if (attempt > 1) connectTimeoutMs + 1000 else connectTimeoutMs
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = readTimeoutMs
            socket.connect(InetSocketAddress(config.ip.trim(), config.port), effectiveConnectTimeout)
            val session = TuyaTcpSession(socket, config, version)
            if (version == TuyaProtocolVersion.V3_4 || version == TuyaProtocolVersion.V3_5) {
                session.negotiateSessionKey()
            }
            return session
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    internal fun resolveSwitchState(
        dps: Map<String, Any>,
        configuredDpId: String
    ): Pair<String, Boolean> {
        return resolveSwitchStateOrNull(dps, configuredDpId)
            ?: throw TuyaProtocolException(
                "No boolean power DP found in bulb response: $dps"
            )
    }

    private fun resolveSwitchStateOrNull(
        dps: Map<String, Any>,
        configuredDpId: String
    ): Pair<String, Boolean>? {
        val explicit = configuredDpId.trim()
        if (explicit.isNotEmpty()) {
            val value = dps[explicit] as? Boolean
                ?: throw TuyaProtocolException(
                    "Configured DP '$explicit' is not a boolean in response: $dps"
                )
            return explicit to value
        }
        // Modern Elgin / Tuya Wi-Fi+BLE smart bulbs use DP "20" (switch_led);
        // older Tuya bulbs and smart plugs use DP "1".
        for (candidate in listOf("20", "1")) {
            val value = dps[candidate]
            if (value is Boolean) return candidate to value
        }
        val firstBool = dps.entries.firstOrNull { it.value is Boolean }
        return firstBool?.let { it.key to (it.value as Boolean) }
    }
}

private class TuyaTcpSession(
    private val socket: Socket,
    private val config: TuyaDeviceConfig,
    private val version: TuyaProtocolVersion
) : AutoCloseable {
    private val realLocalKey: ByteArray = config.localKey.toByteArray(Charsets.ISO_8859_1)
    private var activeKey: ByteArray = realLocalKey
    private var seqNo: Int = 1

    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()

    fun negotiateSessionKey() {
        val localNonce = TuyaCrypto.randomBytes(16)
        activeKey = realLocalKey

        // Step 1: SESS_KEY_NEG_START (0x03) with 16-byte random client nonce
        sendRawCommand(TuyaConstants.CMD_SESS_KEY_NEG_START, localNonce)

        // Step 2: SESS_KEY_NEG_RESP (0x04) containing remoteNonce(16) || HMAC(realLocalKey, localNonce)(32)
        val respFrame = readNextFrame(expectRetCode = true)
        if (!respFrame.integrityValid) {
            throw TuyaProtocolException("Session negotiation frame failed integrity check")
        }
        if (respFrame.cmd != TuyaConstants.CMD_SESS_KEY_NEG_RESP) {
            throw TuyaProtocolException("Expected SESS_KEY_NEG_RESP (4), got ${respFrame.cmd}")
        }

        val step2Plain = when (version) {
            TuyaProtocolVersion.V3_4 -> TuyaCrypto.aesEcbDecrypt(realLocalKey, respFrame.payload, unpad = true)
            TuyaProtocolVersion.V3_5 -> respFrame.payload
            else -> throw IllegalStateException("Unexpected version $version in session negotiation")
        }
        if (step2Plain.size < 48) {
            throw TuyaProtocolException("Session negotiation response too short (${step2Plain.size} bytes)")
        }

        val remoteNonce = step2Plain.copyOfRange(0, 16)
        val remoteHmac = step2Plain.copyOfRange(16, 48)
        val expectedHmac = TuyaCrypto.hmacSha256(realLocalKey, localNonce)
        if (!expectedHmac.contentEquals(remoteHmac)) {
            throw TuyaProtocolException("Local key mismatch (session handshake HMAC verification failed)")
        }

        // Step 3: SESS_KEY_NEG_FINISH (0x05) with HMAC(realLocalKey, remoteNonce)
        val finishHmac = TuyaCrypto.hmacSha256(realLocalKey, remoteNonce)
        sendRawCommand(TuyaConstants.CMD_SESS_KEY_NEG_FINISH, finishHmac)

        // Finalize ephemeral session key
        activeKey = TuyaCrypto.deriveSessionKey(version, realLocalKey, localNonce, remoteNonce)
    }

    fun queryDps(): Map<String, Any> {
        val nowSec = System.currentTimeMillis() / 1000L
        return when (version) {
            TuyaProtocolVersion.V3_3 -> {
                val json = JSONObject()
                    .put("gwId", config.deviceId)
                    .put("devId", config.deviceId)
                    .put("uid", config.deviceId)
                    .put("t", nowSec.toString())
                    .toString()
                sendRawCommand(TuyaConstants.CMD_DP_QUERY, json.toByteArray(Charsets.UTF_8))
                val response = readJsonResponse()
                if (response.optString("__raw_error__").contains("data unvalid", ignoreCase = true)) {
                    // Fallback for "device22" v3.3 firmware that rejects standard DP_QUERY
                    val fallbackDps = JSONObject()
                    if (config.switchDpId.isNotBlank()) {
                        fallbackDps.put(config.switchDpId.trim(), JSONObject.NULL)
                    } else {
                        fallbackDps.put("20", JSONObject.NULL)
                        fallbackDps.put("1", JSONObject.NULL)
                    }
                    val fallbackJson = JSONObject()
                        .put("devId", config.deviceId)
                        .put("uid", config.deviceId)
                        .put("t", nowSec.toString())
                        .put("dps", fallbackDps)
                        .toString()
                    sendRawCommand(TuyaConstants.CMD_CONTROL_NEW, fallbackJson.toByteArray(Charsets.UTF_8))
                    extractDpsMap(readJsonResponse())
                } else {
                    extractDpsMap(response)
                }
            }
            TuyaProtocolVersion.V3_4, TuyaProtocolVersion.V3_5 -> {
                sendRawCommand(TuyaConstants.CMD_DP_QUERY_NEW, "{}".toByteArray(Charsets.UTF_8))
                extractDpsMap(readJsonResponse())
            }
            TuyaProtocolVersion.AUTO -> throw IllegalStateException("AUTO must be resolved before session")
        }
    }

    fun setDp(dpId: String, value: Boolean) {
        val nowSec = System.currentTimeMillis() / 1000L
        when (version) {
            TuyaProtocolVersion.V3_3 -> {
                val json = JSONObject()
                    .put("devId", config.deviceId)
                    .put("uid", config.deviceId)
                    .put("t", nowSec.toString())
                    .put("dps", JSONObject().put(dpId, value))
                    .toString()
                sendRawCommand(TuyaConstants.CMD_CONTROL, json.toByteArray(Charsets.UTF_8))
            }
            TuyaProtocolVersion.V3_4, TuyaProtocolVersion.V3_5 -> {
                val json = JSONObject()
                    .put("protocol", 5)
                    .put("t", nowSec)
                    .put("data", JSONObject().put("dps", JSONObject().put(dpId, value)))
                    .toString()
                sendRawCommand(TuyaConstants.CMD_CONTROL_NEW, json.toByteArray(Charsets.UTF_8))
            }
            TuyaProtocolVersion.AUTO -> throw IllegalStateException("AUTO must be resolved before session")
        }

        // Wait briefly for the bulb's ACK frame so we know the command was received before closing TCP.
        val ack = readNextFrame(expectRetCode = true)
        if (!ack.integrityValid) {
            throw TuyaProtocolException("Bulb returned invalid ACK frame integrity")
        }
        if (ack.retCode != null && ack.retCode != 0) {
            throw TuyaProtocolException("Bulb rejected control command (retCode=${ack.retCode})")
        }
    }

    private fun sendRawCommand(cmd: Int, rawPayload: ByteArray) {
        val currentSeq = seqNo++
        val includeVersionHeader = cmd !in TuyaConstants.NO_PROTOCOL_HEADER_CMDS
        val frameBytes = when (version) {
            TuyaProtocolVersion.V3_3 -> {
                val encrypted = TuyaCrypto.aesEcbEncrypt(activeKey, rawPayload, pad = true)
                val finalPayload = if (includeVersionHeader) {
                    TuyaConstants.versionHeader(version) + encrypted
                } else {
                    encrypted
                }
                TuyaFraming.pack55aa(currentSeq, cmd, finalPayload, hmacKey = null)
            }
            TuyaProtocolVersion.V3_4 -> {
                val plainWithHeader = if (includeVersionHeader) {
                    TuyaConstants.versionHeader(version) + rawPayload
                } else {
                    rawPayload
                }
                val encrypted = TuyaCrypto.aesEcbEncrypt(activeKey, plainWithHeader, pad = true)
                TuyaFraming.pack55aa(currentSeq, cmd, encrypted, hmacKey = activeKey)
            }
            TuyaProtocolVersion.V3_5 -> {
                val plainWithHeader = if (includeVersionHeader) {
                    TuyaConstants.versionHeader(version) + rawPayload
                } else {
                    rawPayload
                }
                TuyaFraming.pack6699(currentSeq, cmd, plainWithHeader, gcmKey = activeKey)
            }
            TuyaProtocolVersion.AUTO -> throw IllegalStateException("AUTO must be resolved")
        }

        output.write(frameBytes)
        output.flush()
    }

    private fun readNextFrame(expectRetCode: Boolean): TuyaFrame {
        val keyForUnpack = when (version) {
            TuyaProtocolVersion.V3_3 -> null
            TuyaProtocolVersion.V3_4, TuyaProtocolVersion.V3_5 -> activeKey
            TuyaProtocolVersion.AUTO -> null
        }
        return TuyaFraming.readFrame(input, keyForUnpack, expectRetCode)
    }

    private fun readJsonResponse(): JSONObject {
        repeat(4) {
            val frame = readNextFrame(expectRetCode = true)
            if (!frame.integrityValid) {
                throw TuyaProtocolException("Corrupt response frame (integrity check failed)")
            }
            if (frame.payload.isEmpty()) {
                return@repeat
            }
            val decoded = decodePayloadToText(frame.payload)
            if (decoded.isBlank()) {
                return@repeat
            }
            if (!decoded.trimStart().startsWith("{")) {
                return JSONObject().put("__raw_error__", decoded)
            }
            return JSONObject(decoded)
        }
        throw TuyaProtocolException("Bulb did not return a JSON status payload")
    }

    private fun decodePayloadToText(payload: ByteArray): String {
        val versionHeader = TuyaConstants.versionHeader(version)
        val versionPrefix = version.wireString.toByteArray(Charsets.US_ASCII)

        val decryptedBytes = when (version) {
            TuyaProtocolVersion.V3_3 -> {
                val stripped = if (startsWithBytes(payload, versionPrefix) && payload.size >= versionHeader.size) {
                    payload.copyOfRange(versionHeader.size, payload.size)
                } else {
                    payload
                }
                TuyaCrypto.aesEcbDecrypt(activeKey, stripped, unpad = true)
            }
            TuyaProtocolVersion.V3_4 -> {
                val decrypted = TuyaCrypto.aesEcbDecrypt(activeKey, payload, unpad = true)
                if (startsWithBytes(decrypted, versionPrefix) && decrypted.size >= versionHeader.size) {
                    decrypted.copyOfRange(versionHeader.size, decrypted.size)
                } else {
                    decrypted
                }
            }
            TuyaProtocolVersion.V3_5 -> {
                if (startsWithBytes(payload, versionPrefix) && payload.size >= versionHeader.size) {
                    payload.copyOfRange(versionHeader.size, payload.size)
                } else {
                    payload
                }
            }
            TuyaProtocolVersion.AUTO -> payload
        }
        return decryptedBytes.toString(Charsets.UTF_8)
    }

    private fun extractDpsMap(json: JSONObject): Map<String, Any> {
        val dpsObj = when {
            json.has("dps") -> json.optJSONObject("dps")
            json.has("data") -> json.optJSONObject("data")?.optJSONObject("dps")
            else -> null
        } ?: throw TuyaProtocolException("No 'dps' object in bulb response: $json")

        val result = linkedMapOf<String, Any>()
        val keys = dpsObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = dpsObj.opt(k)
            if (v != null && v !== JSONObject.NULL) {
                result[k] = v
            }
        }
        return result
    }

    private fun startsWithBytes(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) {
            if (data[i] != prefix[i]) return false
        }
        return true
    }

    override fun close() {
        runCatching { socket.close() }
    }
}
