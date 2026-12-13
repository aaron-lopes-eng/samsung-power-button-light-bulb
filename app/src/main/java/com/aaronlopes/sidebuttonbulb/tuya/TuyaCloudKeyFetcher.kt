package com.aaronlopes.sidebuttonbulb.tuya

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class CloudSession(
    val accessToken: String,
    val refreshToken: String,
    val uid: String,
    val endpoint: String,
    val expireTimeMs: Long
)

data class CloudDevice(
    val id: String,
    val name: String,
    val localKey: String,
    val category: String,
    val online: Boolean
)

class TuyaCloudException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Pure-Kotlin implementation of Tuya's official device-sharing QR login flow
 * (same protocol used by Home Assistant's tuya-device-sharing-sdk).
 *
 * Requires zero Tuya IoT developer account or cloud project: the user enters their
 * Tuya Smart / Smart Life User Code, scans the generated QR code in the app, and
 * this client retrieves the device list including each device's 16-char local_key.
 */
object TuyaCloudKeyFetcher {
    const val CLIENT_ID = "HA_3y9q4ak7g4ephrvke"
    const val SCHEMA = "haauthorize"
    private const val LOGIN_HOST = "https://apigw.iotbing.com"
    private const val NONCE_CHARS = "ABCDEFGHJKMNPQRSTWXYZabcdefhijkmnprstwxyz2345678"
    private val secureRandom = SecureRandom()

    fun buildQrContent(qrToken: String): String = "tuyaSmart--qrLogin?token=$qrToken"

    fun requestQrToken(userCode: String): String {
        val cleanCode = userCode.trim()
        if (cleanCode.isEmpty()) throw TuyaCloudException("Enter your Tuya Smart / Smart Life User Code")

        val url = "$LOGIN_HOST/v1.0/m/life/home-assistant/qrcode/tokens" +
            "?clientid=${urlEncode(CLIENT_ID)}" +
            "&usercode=${urlEncode(cleanCode)}" +
            "&schema=${urlEncode(SCHEMA)}"

        val json = executeHttp("POST", url, headers = emptyMap(), body = null)
        if (!json.optBoolean("success", false)) {
            val code = json.optString("code", "?")
            val msg = json.optString("msg", "Failed to start QR login")
            throw TuyaCloudException("QR login error [$code]: $msg")
        }
        val qrToken = json.optJSONObject("result")?.optString("qrcode").orEmpty()
        if (qrToken.isBlank()) {
            throw TuyaCloudException("Tuya did not return a QR token")
        }
        return qrToken
    }

    /**
     * Polls Tuya once to see if the user has confirmed the QR login in Tuya Smart / Smart Life.
     * Returns null while still waiting, or a [CloudSession] once confirmed.
     */
    fun pollLogin(qrToken: String, userCode: String): CloudSession? {
        val url = "$LOGIN_HOST/v1.0/m/life/home-assistant/qrcode/tokens/${urlEncode(qrToken)}" +
            "?clientid=${urlEncode(CLIENT_ID)}" +
            "&usercode=${urlEncode(userCode.trim())}"

        val json = executeHttp("GET", url, headers = emptyMap(), body = null)
        if (!json.optBoolean("success", false)) {
            return null
        }

        val result = json.optJSONObject("result")
            ?: throw TuyaCloudException("Login succeeded without result payload")
        val endpoint = result.optString("endpoint").ifBlank { result.optString("end_point") }
        val accessToken = result.optString("access_token")
        val refreshToken = result.optString("refresh_token")
        val uid = result.optString("uid")
        val serverTime = json.optLong("t", System.currentTimeMillis())
        val expireSec = result.optLong("expire_time", 7200L)

        if (endpoint.isBlank() || accessToken.isBlank() || refreshToken.isBlank()) {
            throw TuyaCloudException("Incomplete login session returned by Tuya")
        }

        return CloudSession(
            accessToken = accessToken,
            refreshToken = refreshToken,
            uid = uid,
            endpoint = endpoint.trimEnd('/'),
            expireTimeMs = serverTime + expireSec * 1000L
        )
    }

    fun fetchDevices(session: CloudSession): List<CloudDevice> {
        val homesAny = signedGet(session, "/v1.0/m/life/users/homes", params = null)
        val homes = homesAny as? JSONArray ?: JSONArray()

        val devices = linkedMapOf<String, CloudDevice>()
        for (i in 0 until homes.length()) {
            val homeObj = homes.optJSONObject(i) ?: continue
            val ownerId = homeObj.opt("ownerId")?.toString().orEmpty()
            if (ownerId.isBlank()) continue

            val homeDevicesAny = signedGet(
                session,
                "/v1.0/m/life/ha/home/devices",
                params = mapOf("homeId" to ownerId)
            )
            val arr = homeDevicesAny as? JSONArray ?: continue
            for (j in 0 until arr.length()) {
                val item = arr.optJSONObject(j) ?: continue
                val id = item.optString("id")
                val localKey = item.optString("local_key")
                if (id.isBlank()) continue
                devices[id] = CloudDevice(
                    id = id,
                    name = item.optString("name", id),
                    localKey = localKey,
                    category = item.optString("category", ""),
                    online = item.optBoolean("online", false)
                )
            }
        }

        return devices.values.toList()
    }

    private fun signedGet(
        session: CloudSession,
        path: String,
        params: Map<String, String>?
    ): Any? {
        val rid = UUID.randomUUID().toString()
        val sid = ""
        val hashKey = computeHashKey(rid, session.refreshToken)
        val secret = generateSecret(rid, sid, hashKey)

        var queryEncdata = ""
        var fullUrl = session.endpoint + path
        if (!params.isNullOrEmpty()) {
            val jsonObj = JSONObject()
            for ((k, v) in params) {
                jsonObj.put(k, v)
            }
            queryEncdata = encryptParam(jsonObj.toString(), secret)
            fullUrl += "?encdata=${urlEncode(queryEncdata)}"
        }

        val nowMs = System.currentTimeMillis().toString()
        val headers = linkedMapOf(
            "X-appKey" to CLIENT_ID,
            "X-requestId" to rid,
            "X-sid" to sid,
            "X-time" to nowMs
        )
        if (session.accessToken.isNotEmpty()) {
            headers["X-token"] = session.accessToken
        }
        headers["X-sign"] = computeSign(hashKey, queryEncdata, "", headers)

        val response = executeHttp("GET", fullUrl, headers = headers, body = null)
        if (!response.optBoolean("success", false)) {
            val code = response.optString("code", "?")
            val msg = response.optString("msg", "Tuya API request failed")
            throw TuyaCloudException("Tuya API error [$code]: $msg")
        }

        val encResult = response.optString("result")
        if (encResult.isNullOrEmpty()) return null
        val decrypted = decryptResult(encResult, secret).trim()
        return when {
            decrypted.startsWith("[") -> JSONArray(decrypted)
            decrypted.startsWith("{") -> JSONObject(decrypted)
            else -> decrypted
        }
    }

    internal fun computeHashKey(rid: String, refreshToken: String): String {
        val digest = MessageDigest.getInstance("MD5")
            .digest((rid + refreshToken).toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    internal fun generateSecret(rid: String, sid: String, hashKey: String): String {
        var message = hashKey
        if (sid.isNotEmpty()) {
            val mod = 16
            val len = minOf(sid.length, mod)
            val sb = StringBuilder(len)
            for (i in 0 until len) {
                val idx = sid[i].code % mod
                sb.append(sid[idx])
            }
            message = "${message}_$sb"
        }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(rid.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val hex = mac.doFinal(message.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return hex.substring(0, 16)
    }

    /**
     * Encrypts request query/body JSON using Tuya's CustomerApi format:
     * Base64(12-byte ASCII nonce) + Base64(AES-128-GCM ciphertext || 16-byte tag)
     */
    internal fun encryptParam(rawJson: String, secret: String, fixedNonce: String? = null): String {
        val nonceStr = fixedNonce ?: buildString(12) {
            repeat(12) {
                append(NONCE_CHARS[secureRandom.nextInt(NONCE_CHARS.length)])
            }
        }
        val nonceBytes = nonceStr.toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "AES"),
            GCMParameterSpec(128, nonceBytes)
        )
        val ciphertextAndTag = cipher.doFinal(rawJson.toByteArray(Charsets.UTF_8))
        val encoder = Base64.getEncoder()
        return encoder.encodeToString(nonceBytes) + encoder.encodeToString(ciphertextAndTag)
    }

    /**
     * Decrypts Tuya CustomerApi response `result`:
     * Base64(12-byte nonce || AES-128-GCM ciphertext || 16-byte tag)
     */
    internal fun decryptResult(cipherBase64: String, secret: String): String {
        val raw = Base64.getDecoder().decode(cipherBase64)
        if (raw.size <= 12) throw TuyaCloudException("Encrypted Tuya response too short")
        val nonce = raw.copyOfRange(0, 12)
        val ciphertextAndTag = raw.copyOfRange(12, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "AES"),
            GCMParameterSpec(128, nonce)
        )
        return cipher.doFinal(ciphertextAndTag).toString(Charsets.UTF_8)
    }

    internal fun computeSign(
        hashKey: String,
        queryEncdata: String,
        bodyEncdata: String,
        headers: Map<String, String>
    ): String {
        val orderedKeys = listOf("X-appKey", "X-requestId", "X-sid", "X-time", "X-token")
        val headerPart = orderedKeys
            .mapNotNull { key ->
                val value = headers[key]
                if (!value.isNullOrEmpty()) "$key=$value" else null
            }
            .joinToString("||")

        val signStr = headerPart + queryEncdata + bodyEncdata
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hashKey.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(signStr.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun executeHttp(
        method: String,
        urlString: String,
        headers: Map<String, String>,
        body: String?
    ): JSONObject {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 12_000
            readTimeout = 12_000
            doInput = true
            setRequestProperty("Accept", "application/json")
            for ((k, v) in headers) {
                setRequestProperty(k, v)
            }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            } else if (method == "POST") {
                doOutput = true
                setFixedLengthStreamingMode(0)
            }
        }

        return try {
            if (body != null) {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw TuyaCloudException("HTTP $code from Tuya: ${text.take(200)}")
            }
            JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")
}
