package com.aaronlopes.sidebuttonbulb.tuya

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class TuyaProtocolVersion(val wireString: String) {
    AUTO("auto"),
    V3_3("3.3"),
    V3_4("3.4"),
    V3_5("3.5");

    companion object {
        fun fromString(value: String?): TuyaProtocolVersion {
            return entries.firstOrNull { it.wireString.equals(value?.trim(), ignoreCase = true) }
                ?: AUTO
        }
    }
}

data class TuyaFrame(
    val seqNo: Int,
    val cmd: Int,
    val retCode: Int?,
    val payload: ByteArray,
    val prefix: Int,
    val integrityValid: Boolean
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TuyaFrame) return false
        return seqNo == other.seqNo &&
            cmd == other.cmd &&
            retCode == other.retCode &&
            prefix == other.prefix &&
            integrityValid == other.integrityValid &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = seqNo
        result = 31 * result + cmd
        result = 31 * result + (retCode ?: 0)
        result = 31 * result + payload.contentHashCode()
        result = 31 * result + prefix
        result = 31 * result + integrityValid.hashCode()
        return result
    }
}

object TuyaConstants {
    const val PREFIX_55AA: Int = 0x000055AA
    const val SUFFIX_55AA: Int = 0x0000AA55
    const val PREFIX_6699: Int = 0x00006699
    const val SUFFIX_6699: Int = 0x00009966

    const val HEADER_LEN_55AA: Int = 16
    const val HEADER_LEN_6699: Int = 18
    const val GCM_IV_LEN: Int = 12
    const val GCM_TAG_LEN: Int = 16
    const val HMAC_LEN: Int = 32
    const val MAX_PAYLOAD_LEN: Int = 16384

    const val CMD_SESS_KEY_NEG_START: Int = 0x03
    const val CMD_SESS_KEY_NEG_RESP: Int = 0x04
    const val CMD_SESS_KEY_NEG_FINISH: Int = 0x05
    const val CMD_CONTROL: Int = 0x07
    const val CMD_STATUS: Int = 0x08
    const val CMD_HEART_BEAT: Int = 0x09
    const val CMD_DP_QUERY: Int = 0x0A
    const val CMD_CONTROL_NEW: Int = 0x0D
    const val CMD_DP_QUERY_NEW: Int = 0x10
    const val CMD_UPDATEDPS: Int = 0x12
    const val CMD_UDP_NEW: Int = 0x13
    const val CMD_REQ_DEVINFO: Int = 0x25

    val NO_PROTOCOL_HEADER_CMDS: Set<Int> = setOf(
        CMD_DP_QUERY,
        CMD_DP_QUERY_NEW,
        CMD_UPDATEDPS,
        CMD_HEART_BEAT,
        CMD_SESS_KEY_NEG_START,
        CMD_SESS_KEY_NEG_RESP,
        CMD_SESS_KEY_NEG_FINISH
    )

    val UDP_KEY: ByteArray = TuyaCrypto.md5("yGAdlopoPVldABfn".toByteArray(Charsets.US_ASCII))

    fun versionHeader(version: TuyaProtocolVersion): ByteArray {
        val prefix = when (version) {
            TuyaProtocolVersion.V3_3 -> "3.3"
            TuyaProtocolVersion.V3_4 -> "3.4"
            TuyaProtocolVersion.V3_5 -> "3.5"
            TuyaProtocolVersion.AUTO -> throw IllegalArgumentException("Cannot build header for AUTO")
        }
        return prefix.toByteArray(Charsets.US_ASCII) + ByteArray(12)
    }
}

object TuyaCrypto {
    private val secureRandom = SecureRandom()

    fun randomBytes(length: Int): ByteArray = ByteArray(length).also { secureRandom.nextBytes(it) }

    fun md5(data: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(data)

    fun crc32(data: ByteArray, offset: Int = 0, length: Int = data.size): Int {
        val crc = CRC32()
        crc.update(data, offset, length)
        return crc.value.toInt()
    }

    fun hmacSha256(key: ByteArray, data: ByteArray, offset: Int = 0, length: Int = data.size): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(data, offset, length)
        return mac.doFinal()
    }

    fun aesEcbEncrypt(key: ByteArray, plaintext: ByteArray, pad: Boolean = true): ByteArray {
        val transformation = if (pad) "AES/ECB/PKCS5Padding" else "AES/ECB/NoPadding"
        val cipher = Cipher.getInstance(transformation)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(plaintext)
    }

    fun aesEcbDecrypt(key: ByteArray, ciphertext: ByteArray, unpad: Boolean = true): ByteArray {
        val transformation = if (unpad) "AES/ECB/PKCS5Padding" else "AES/ECB/NoPadding"
        val cipher = Cipher.getInstance(transformation)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(ciphertext)
    }

    /**
     * Encrypts with AES-128-GCM and returns ciphertext || 16-byte auth tag.
     */
    fun aesGcmEncrypt(
        key: ByteArray,
        iv: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray? = null
    ): ByteArray {
        require(iv.size == TuyaConstants.GCM_IV_LEN) { "GCM IV must be 12 bytes" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        if (aad != null && aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(plaintext)
    }

    /**
     * Decrypts AES-128-GCM where [ciphertextAndTag] ends with the 16-byte auth tag.
     */
    fun aesGcmDecrypt(
        key: ByteArray,
        iv: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray? = null
    ): ByteArray {
        require(iv.size == TuyaConstants.GCM_IV_LEN) { "GCM IV must be 12 bytes" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        if (aad != null && aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(ciphertextAndTag)
    }

    /**
     * Derives the 16-byte ephemeral session key for Tuya protocol 3.4 or 3.5.
     */
    fun deriveSessionKey(
        version: TuyaProtocolVersion,
        realLocalKey: ByteArray,
        localNonce: ByteArray,
        remoteNonce: ByteArray
    ): ByteArray {
        require(localNonce.size == 16 && remoteNonce.size == 16) {
            "Nonces must be 16 bytes"
        }
        val xorNonce = ByteArray(16) { i -> (localNonce[i].toInt() xor remoteNonce[i].toInt()).toByte() }
        return when (version) {
            TuyaProtocolVersion.V3_4 -> aesEcbEncrypt(realLocalKey, xorNonce, pad = false)
            TuyaProtocolVersion.V3_5 -> {
                val iv = localNonce.copyOfRange(0, TuyaConstants.GCM_IV_LEN)
                aesGcmEncrypt(realLocalKey, iv, xorNonce, aad = null).copyOfRange(0, 16)
            }
            else -> throw IllegalArgumentException("Session key derivation only applies to 3.4/3.5")
        }
    }
}

object TuyaFraming {
    /**
     * Packs a Tuya 0x000055AA frame (used by v3.3 with CRC32 and v3.4 with HMAC-SHA256).
     */
    fun pack55aa(
        seqNo: Int,
        cmd: Int,
        payload: ByteArray,
        hmacKey: ByteArray? = null
    ): ByteArray {
        val tailLen = if (hmacKey != null) TuyaConstants.HMAC_LEN + 4 else 8
        val msgLen = payload.size + tailLen
        val totalLen = TuyaConstants.HEADER_LEN_55AA + msgLen

        val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(TuyaConstants.PREFIX_55AA)
        buf.putInt(seqNo)
        buf.putInt(cmd)
        buf.putInt(msgLen)
        buf.put(payload)

        val arr = buf.array()
        val bodyEnd = TuyaConstants.HEADER_LEN_55AA + payload.size
        if (hmacKey != null) {
            val hmac = TuyaCrypto.hmacSha256(hmacKey, arr, 0, bodyEnd)
            buf.put(hmac)
        } else {
            val crc = TuyaCrypto.crc32(arr, 0, bodyEnd)
            buf.putInt(crc)
        }
        buf.putInt(TuyaConstants.SUFFIX_55AA)
        return arr
    }

    /**
     * Packs a Tuya 0x00006699 frame (used by v3.5 with AES-128-GCM).
     */
    fun pack6699(
        seqNo: Int,
        cmd: Int,
        payload: ByteArray,
        gcmKey: ByteArray,
        iv: ByteArray = TuyaCrypto.randomBytes(TuyaConstants.GCM_IV_LEN),
        retCode: Int? = null
    ): ByteArray {
        val rawPlaintext = if (retCode != null) {
            ByteBuffer.allocate(4 + payload.size).order(ByteOrder.BIG_ENDIAN)
                .putInt(retCode)
                .put(payload)
                .array()
        } else {
            payload
        }

        val lengthField = TuyaConstants.GCM_IV_LEN + rawPlaintext.size + TuyaConstants.GCM_TAG_LEN
        val headerBuf = ByteBuffer.allocate(TuyaConstants.HEADER_LEN_6699).order(ByteOrder.BIG_ENDIAN)
        headerBuf.putInt(TuyaConstants.PREFIX_6699)
        headerBuf.putShort(0) // version/unknown = 0
        headerBuf.putInt(seqNo)
        headerBuf.putInt(cmd)
        headerBuf.putInt(lengthField)
        val header = headerBuf.array()

        // AAD is the 14-byte header slice right after the 4-byte magic prefix.
        val aad = header.copyOfRange(4, TuyaConstants.HEADER_LEN_6699)
        val ciphertextAndTag = TuyaCrypto.aesGcmEncrypt(gcmKey, iv, rawPlaintext, aad)

        val out = ByteBuffer.allocate(
            TuyaConstants.HEADER_LEN_6699 + iv.size + ciphertextAndTag.size + 4
        ).order(ByteOrder.BIG_ENDIAN)
        out.put(header)
        out.put(iv)
        out.put(ciphertextAndTag)
        out.putInt(TuyaConstants.SUFFIX_6699)
        return out.array()
    }

    /**
     * Reads one complete Tuya frame (either 0x000055AA or 0x00006699) from a TCP InputStream.
     */
    fun readFrame(
        input: InputStream,
        key: ByteArray?,
        expectRetCode: Boolean = true
    ): TuyaFrame {
        val dis = DataInputStream(input)
        val prefixBytes = ByteArray(4)
        dis.readFully(prefixBytes)
        val prefix = ByteBuffer.wrap(prefixBytes).order(ByteOrder.BIG_ENDIAN).int

        return when (prefix) {
            TuyaConstants.PREFIX_55AA -> {
                val restHeader = ByteArray(TuyaConstants.HEADER_LEN_55AA - 4)
                dis.readFully(restHeader)
                val headerBuf = ByteBuffer.wrap(restHeader).order(ByteOrder.BIG_ENDIAN)
                headerBuf.int // seqNo
                headerBuf.int // cmd
                val payloadLen = headerBuf.int
                if (payloadLen <= 0 || payloadLen > TuyaConstants.MAX_PAYLOAD_LEN) {
                    throw IOException("Invalid 55AA frame length: $payloadLen")
                }
                val body = ByteArray(payloadLen)
                dis.readFully(body)
                val full = ByteArray(TuyaConstants.HEADER_LEN_55AA + payloadLen)
                System.arraycopy(prefixBytes, 0, full, 0, 4)
                System.arraycopy(restHeader, 0, full, 4, restHeader.size)
                System.arraycopy(body, 0, full, TuyaConstants.HEADER_LEN_55AA, payloadLen)
                unpack(full, key, expectRetCode)
            }
            TuyaConstants.PREFIX_6699 -> {
                val restHeader = ByteArray(TuyaConstants.HEADER_LEN_6699 - 4)
                dis.readFully(restHeader)
                val headerBuf = ByteBuffer.wrap(restHeader).order(ByteOrder.BIG_ENDIAN)
                headerBuf.short // unknown
                headerBuf.int // seqNo
                headerBuf.int // cmd
                val payloadLen = headerBuf.int
                if (payloadLen <= 0 || payloadLen > TuyaConstants.MAX_PAYLOAD_LEN) {
                    throw IOException("Invalid 6699 frame length: $payloadLen")
                }
                val bodyAndSuffix = ByteArray(payloadLen + 4)
                dis.readFully(bodyAndSuffix)
                val full = ByteArray(TuyaConstants.HEADER_LEN_6699 + payloadLen + 4)
                System.arraycopy(prefixBytes, 0, full, 0, 4)
                System.arraycopy(restHeader, 0, full, 4, restHeader.size)
                System.arraycopy(bodyAndSuffix, 0, full, TuyaConstants.HEADER_LEN_6699, bodyAndSuffix.size)
                unpack(full, key, expectRetCode)
            }
            else -> throw IOException(String.format("Unexpected Tuya frame prefix: 0x%08X", prefix))
        }
    }

    /**
     * Unpacks a complete raw Tuya frame (55AA or 6699) into a [TuyaFrame].
     */
    fun unpack(
        data: ByteArray,
        key: ByteArray?,
        expectRetCode: Boolean = true
    ): TuyaFrame {
        if (data.size < 4) throw EOFException("Frame shorter than 4 bytes")
        val prefix = ByteBuffer.wrap(data, 0, 4).order(ByteOrder.BIG_ENDIAN).int

        return when (prefix) {
            TuyaConstants.PREFIX_55AA -> unpack55aa(data, key, expectRetCode)
            TuyaConstants.PREFIX_6699 -> unpack6699(data, key, expectRetCode)
            else -> throw IOException(String.format("Unknown Tuya prefix: 0x%08X", prefix))
        }
    }

    private fun unpack55aa(data: ByteArray, hmacKey: ByteArray?, expectRetCode: Boolean): TuyaFrame {
        if (data.size < TuyaConstants.HEADER_LEN_55AA) {
            throw EOFException("Truncated 55AA header")
        }
        val headerBuf = ByteBuffer.wrap(data, 0, TuyaConstants.HEADER_LEN_55AA).order(ByteOrder.BIG_ENDIAN)
        headerBuf.int // prefix
        val seqNo = headerBuf.int
        val cmd = headerBuf.int
        val msgLen = headerBuf.int

        val totalLen = TuyaConstants.HEADER_LEN_55AA + msgLen
        if (data.size < totalLen) {
            throw EOFException("Truncated 55AA frame: need $totalLen, got ${data.size}")
        }

        val endLen = if (hmacKey != null) TuyaConstants.HMAC_LEN + 4 else 8
        val retCodeLen = if (expectRetCode) 4 else 0
        if (msgLen < retCodeLen + endLen) {
            throw IOException("Invalid 55AA length: $msgLen")
        }

        val retCode = if (expectRetCode) {
            ByteBuffer.wrap(data, TuyaConstants.HEADER_LEN_55AA, 4).order(ByteOrder.BIG_ENDIAN).int
        } else {
            null
        }

        val payloadStart = TuyaConstants.HEADER_LEN_55AA + retCodeLen
        val endStart = totalLen - endLen
        val payload = data.copyOfRange(payloadStart, endStart)

        val suffix = ByteBuffer.wrap(data, totalLen - 4, 4).order(ByteOrder.BIG_ENDIAN).int
        val suffixOk = suffix == TuyaConstants.SUFFIX_55AA
        val integrityOk = if (hmacKey != null) {
            val expectedHmac = TuyaCrypto.hmacSha256(hmacKey, data, 0, endStart)
            val actualHmac = data.copyOfRange(endStart, endStart + TuyaConstants.HMAC_LEN)
            suffixOk && expectedHmac.contentEquals(actualHmac)
        } else {
            val expectedCrc = TuyaCrypto.crc32(data, 0, endStart)
            val actualCrc = ByteBuffer.wrap(data, endStart, 4).order(ByteOrder.BIG_ENDIAN).int
            suffixOk && expectedCrc == actualCrc
        }

        return TuyaFrame(
            seqNo = seqNo,
            cmd = cmd,
            retCode = retCode,
            payload = payload,
            prefix = TuyaConstants.PREFIX_55AA,
            integrityValid = integrityOk
        )
    }

    private fun unpack6699(data: ByteArray, gcmKey: ByteArray?, expectRetCode: Boolean): TuyaFrame {
        requireNotNull(gcmKey) { "GCM key is required to unpack 6699 frames" }
        if (data.size < TuyaConstants.HEADER_LEN_6699) {
            throw EOFException("Truncated 6699 header")
        }
        val headerBuf = ByteBuffer.wrap(data, 0, TuyaConstants.HEADER_LEN_6699).order(ByteOrder.BIG_ENDIAN)
        headerBuf.int // prefix
        headerBuf.short // unknown
        val seqNo = headerBuf.int
        val cmd = headerBuf.int
        val msgLen = headerBuf.int

        val totalLen = TuyaConstants.HEADER_LEN_6699 + msgLen + 4
        if (data.size < totalLen) {
            throw EOFException("Truncated 6699 frame: need $totalLen, got ${data.size}")
        }
        if (msgLen < TuyaConstants.GCM_IV_LEN + TuyaConstants.GCM_TAG_LEN) {
            throw IOException("Invalid 6699 length: $msgLen")
        }

        val suffix = ByteBuffer.wrap(data, totalLen - 4, 4).order(ByteOrder.BIG_ENDIAN).int
        if (suffix != TuyaConstants.SUFFIX_6699) {
            throw IOException(String.format("Invalid 6699 suffix: 0x%08X", suffix))
        }

        val aad = data.copyOfRange(4, TuyaConstants.HEADER_LEN_6699)
        val ivStart = TuyaConstants.HEADER_LEN_6699
        val iv = data.copyOfRange(ivStart, ivStart + TuyaConstants.GCM_IV_LEN)
        val ciphertextAndTag = data.copyOfRange(ivStart + TuyaConstants.GCM_IV_LEN, totalLen - 4)

        val decrypted = try {
            TuyaCrypto.aesGcmDecrypt(gcmKey, iv, ciphertextAndTag, aad)
        } catch (e: Exception) {
            return TuyaFrame(
                seqNo = seqNo,
                cmd = cmd,
                retCode = null,
                payload = ByteArray(0),
                prefix = TuyaConstants.PREFIX_6699,
                integrityValid = false
            )
        }

        var retCode: Int? = null
        var innerPayload = decrypted
        if (expectRetCode && decrypted.size >= 4) {
            retCode = ByteBuffer.wrap(decrypted, 0, 4).order(ByteOrder.BIG_ENDIAN).int
            innerPayload = decrypted.copyOfRange(4, decrypted.size)
        }

        return TuyaFrame(
            seqNo = seqNo,
            cmd = cmd,
            retCode = retCode,
            payload = innerPayload,
            prefix = TuyaConstants.PREFIX_6699,
            integrityValid = true
        )
    }
}
