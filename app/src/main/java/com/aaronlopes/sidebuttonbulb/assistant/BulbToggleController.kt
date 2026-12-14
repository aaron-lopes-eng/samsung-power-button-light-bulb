package com.aaronlopes.sidebuttonbulb.assistant

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import com.aaronlopes.sidebuttonbulb.data.BulbConfigStore
import com.aaronlopes.sidebuttonbulb.tuya.ToggleResult
import com.aaronlopes.sidebuttonbulb.tuya.TuyaLocalClient
import com.aaronlopes.sidebuttonbulb.tuya.TuyaProtocolVersion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

object BulbToggleController {
    private const val TAG = "BulbToggleController"
    private const val WAKE_LOCK_TIMEOUT_MS = 9_500L
    private const val OPERATION_TIMEOUT_MS = 9_000L

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = AtomicBoolean(false)

    fun createWifiBoundClient(context: Context): TuyaLocalClient {
        val appContext = context.applicationContext
        return TuyaLocalClient(
            connectTimeoutMs = 2500,
            readTimeoutMs = 2500,
            maxAttempts = 2,
            retryDelayMs = 250L,
            socketFactory = { createWifiSocket(appContext) }
        )
    }

    suspend fun toggleConfiguredBulb(context: Context, triggerSource: String): Result<ToggleResult> {
        val appContext = context.applicationContext
        if (!inFlight.compareAndSet(false, true)) {
            return Result.failure(IllegalStateException("Toggle already in progress"))
        }

        val store = BulbConfigStore(appContext)
        val settings = store.load()
        if (settings.hapticsEnabled) {
            vibrateAck(appContext)
        }

        if (!settings.isConfigured()) {
            inFlight.set(false)
            val msg = "Bulb not configured yet (open Side Button Bulb to set IP & Local Key)"
            store.recordLastStatus(formatTimestamped("$triggerSource: $msg"))
            if (settings.hapticsEnabled) vibrateError(appContext)
            return Result.failure(IllegalStateException(msg))
        }

        val wakeLock = acquireShortWakeLock(appContext)
        val wifiLock = acquireLowLatencyWifiLock(appContext)
        val client = createWifiBoundClient(appContext)

        return try {
            withTimeout(OPERATION_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    val result = try {
                        // First try cached working version if AUTO was chosen, for fastest toggle.
                        client.toggle(settings.toTuyaConfig(preferCachedVersion = true))
                    } catch (firstError: Exception) {
                        if (settings.protocolVersion == TuyaProtocolVersion.AUTO &&
                            settings.lastWorkingVersion != null
                        ) {
                            // Cached version failed (e.g. firmware update): retry full AUTO scan.
                            client.toggle(settings.toTuyaConfig(preferCachedVersion = false))
                        } else {
                            throw firstError
                        }
                    }

                    store.recordLastWorkingVersion(result.protocolVersion)
                    val stateLabel = "${if (result.previousState) "ON" else "OFF"} → ${if (result.newState) "ON" else "OFF"}"
                    val summary = "$triggerSource: $stateLabel in ${result.elapsedMs} ms (v${result.protocolVersion.wireString}, DP ${result.dpId})"
                    store.recordLastStatus(formatTimestamped(summary))
                    Log.i(TAG, summary)
                    Result.success(result)
                }
            }
        } catch (e: Exception) {
            val summary = "$triggerSource failed: ${e.message ?: e.javaClass.simpleName}"
            store.recordLastStatus(formatTimestamped(summary))
            Log.e(TAG, summary, e)
            if (settings.hapticsEnabled) {
                vibrateError(appContext)
            }
            Result.failure(e)
        } finally {
            runCatching {
                if (wifiLock?.isHeld == true) wifiLock.release()
            }
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock.release()
            }
            inFlight.set(false)
        }
    }

    private fun createWifiSocket(context: Context): Socket {
        val wifiNetwork = findActiveWifiNetwork(context)
        if (wifiNetwork != null) {
            runCatching {
                return wifiNetwork.socketFactory.createSocket()
            }
        }
        return Socket()
    }

    private fun findActiveWifiNetwork(context: Context): Network? {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val active = cm.activeNetwork
            if (active != null &&
                cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            ) {
                return active
            }
            @Suppress("DEPRECATION")
            cm.allNetworks.firstOrNull { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }.getOrNull()
    }

    private fun acquireShortWakeLock(context: Context): PowerManager.WakeLock? {
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SideButtonBulb::ToggleWakeLock").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.getOrNull()
    }

    private fun acquireLowLatencyWifiLock(context: Context): WifiManager.WifiLock? {
        return runCatching {
            val wm = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "SideButtonBulb::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
    }

    private fun vibrateAck(context: Context) {
        runCatching {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vm.defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        }
    }

    private fun vibrateError(context: Context) {
        runCatching {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vm.defaultVibrator.vibrate(
                VibrationEffect.createWaveform(longArrayOf(0L, 40L, 70L, 40L), -1)
            )
        }
    }

    private fun formatTimestamped(message: String): String {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        return "[$time] $message"
    }
}
