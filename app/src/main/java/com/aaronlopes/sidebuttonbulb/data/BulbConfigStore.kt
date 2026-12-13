package com.aaronlopes.sidebuttonbulb.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.aaronlopes.sidebuttonbulb.tuya.TuyaDeviceConfig
import com.aaronlopes.sidebuttonbulb.tuya.TuyaProtocolVersion
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AppSettings(
    val ip: String = "",
    val deviceId: String = "",
    val localKey: String = "",
    val protocolVersion: TuyaProtocolVersion = TuyaProtocolVersion.AUTO,
    val lastWorkingVersion: TuyaProtocolVersion? = null,
    val switchDpId: String = "",
    val hapticsEnabled: Boolean = true,
    val lastStatusSummary: String = ""
) {
    fun isConfigured(): Boolean = ip.isNotBlank() && localKey.length == 16

    fun toTuyaConfig(preferCachedVersion: Boolean = true): TuyaDeviceConfig {
        val effectiveVersion = if (protocolVersion == TuyaProtocolVersion.AUTO && preferCachedVersion) {
            lastWorkingVersion ?: TuyaProtocolVersion.AUTO
        } else {
            protocolVersion
        }
        return TuyaDeviceConfig(
            ip = ip.trim(),
            deviceId = deviceId.trim(),
            localKey = localKey.trim(),
            version = effectiveVersion,
            switchDpId = switchDpId.trim()
        )
    }
}

class BulbConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): AppSettings {
        val encryptedKey = prefs.getString(KEY_LOCAL_KEY_ENC, null)
        val localKey = if (encryptedKey != null) {
            KeystoreCipher.decrypt(encryptedKey) ?: ""
        } else {
            prefs.getString(KEY_LOCAL_KEY_FALLBACK, "") ?: ""
        }

        val lastWorkingRaw = prefs.getString(KEY_LAST_WORKING_VERSION, null)
        val lastWorking = lastWorkingRaw?.let {
            TuyaProtocolVersion.fromString(it).takeIf { v -> v != TuyaProtocolVersion.AUTO }
        }

        return AppSettings(
            ip = prefs.getString(KEY_IP, "") ?: "",
            deviceId = prefs.getString(KEY_DEVICE_ID, "") ?: "",
            localKey = localKey,
            protocolVersion = TuyaProtocolVersion.fromString(prefs.getString(KEY_VERSION, "auto")),
            lastWorkingVersion = lastWorking,
            switchDpId = prefs.getString(KEY_SWITCH_DP_ID, "") ?: "",
            hapticsEnabled = prefs.getBoolean(KEY_HAPTICS, true),
            lastStatusSummary = prefs.getString(KEY_LAST_STATUS, "") ?: ""
        )
    }

    fun save(settings: AppSettings) {
        val editor = prefs.edit()
            .putString(KEY_IP, settings.ip.trim())
            .putString(KEY_DEVICE_ID, settings.deviceId.trim())
            .putString(KEY_VERSION, settings.protocolVersion.wireString)
            .putString(KEY_SWITCH_DP_ID, settings.switchDpId.trim())
            .putBoolean(KEY_HAPTICS, settings.hapticsEnabled)

        val trimmedKey = settings.localKey.trim()
        if (trimmedKey.isEmpty()) {
            editor.remove(KEY_LOCAL_KEY_ENC).remove(KEY_LOCAL_KEY_FALLBACK)
        } else {
            val encrypted = KeystoreCipher.encrypt(trimmedKey)
            if (encrypted != null) {
                editor.putString(KEY_LOCAL_KEY_ENC, encrypted).remove(KEY_LOCAL_KEY_FALLBACK)
            } else {
                editor.putString(KEY_LOCAL_KEY_FALLBACK, trimmedKey).remove(KEY_LOCAL_KEY_ENC)
            }
        }

        // Clear cached version whenever the user explicitly updates settings
        editor.remove(KEY_LAST_WORKING_VERSION)
        editor.apply()
    }

    fun recordLastWorkingVersion(version: TuyaProtocolVersion) {
        if (version != TuyaProtocolVersion.AUTO) {
            prefs.edit().putString(KEY_LAST_WORKING_VERSION, version.wireString).apply()
        }
    }

    fun recordLastStatus(summary: String) {
        prefs.edit().putString(KEY_LAST_STATUS, summary).apply()
    }

    fun getTuyaUserCode(): String = prefs.getString(KEY_TUYA_USER_CODE, "") ?: ""

    fun saveTuyaUserCode(userCode: String) {
        prefs.edit().putString(KEY_TUYA_USER_CODE, userCode.trim()).apply()
    }

    companion object {
        private const val PREFS_NAME = "side_button_bulb_prefs"
        private const val KEY_IP = "bulb_ip"
        private const val KEY_DEVICE_ID = "bulb_device_id"
        private const val KEY_LOCAL_KEY_ENC = "bulb_local_key_enc"
        private const val KEY_LOCAL_KEY_FALLBACK = "bulb_local_key_fallback"
        private const val KEY_VERSION = "bulb_protocol_version"
        private const val KEY_LAST_WORKING_VERSION = "bulb_last_working_version"
        private const val KEY_SWITCH_DP_ID = "bulb_switch_dp_id"
        private const val KEY_HAPTICS = "haptics_enabled"
        private const val KEY_LAST_STATUS = "last_status_summary"
        private const val KEY_TUYA_USER_CODE = "tuya_user_code"
    }
}

private object KeystoreCipher {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "side_button_bulb_local_key_v1"

    fun encrypt(plaintext: String): String? {
        return runCatching {
            val key = getOrCreateKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(1 + iv.size + ciphertext.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
            Base64.encodeToString(combined, Base64.NO_WRAP)
        }.getOrNull()
    }

    fun decrypt(encoded: String): String? {
        return runCatching {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size < 2) return null
            val ivLen = combined[0].toInt() and 0xFF
            if (combined.size <= 1 + ivLen) return null
            val iv = combined.copyOfRange(1, 1 + ivLen)
            val ciphertext = combined.copyOfRange(1 + ivLen, combined.size)
            val key = getOrCreateKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
        }.getOrNull()
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}
