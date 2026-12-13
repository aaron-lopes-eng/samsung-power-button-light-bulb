package com.elgin.sidebuttonbulb.ui

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.elgin.sidebuttonbulb.R
import com.elgin.sidebuttonbulb.assistant.BulbToggleController
import com.elgin.sidebuttonbulb.data.AppSettings
import com.elgin.sidebuttonbulb.data.BulbConfigStore
import com.elgin.sidebuttonbulb.databinding.ActivityMainBinding
import com.elgin.sidebuttonbulb.tuya.DiscoveredBulb
import com.elgin.sidebuttonbulb.tuya.TuyaLanScanner
import com.elgin.sidebuttonbulb.tuya.TuyaLocalClient
import com.elgin.sidebuttonbulb.tuya.TuyaProtocolVersion
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: BulbConfigStore
    private val tuyaClient = TuyaLocalClient(connectTimeoutMs = 3000, readTimeoutMs = 3000)
    private var pendingLanAction: (() -> Unit)? = null

    private val requestLocalNetworkPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingLanAction
        pendingLanAction = null
        if (granted) {
            action?.invoke()
        } else {
            binding.textStatusOutput.text =
                "Local Network permission denied. Android 17 blocks local Wi-Fi (192.168.x.x) scanning and bulb control until Local Network access is allowed in App Settings."
            showSnack("Allow Local Network permission to scan and control your bulb")
        }
    }

    private val protocolOptions = listOf(
        "Auto (3.5 → 3.4 → 3.3)" to TuyaProtocolVersion.AUTO,
        "3.5 (AES-GCM)" to TuyaProtocolVersion.V3_5,
        "3.4 (Session HMAC)" to TuyaProtocolVersion.V3_4,
        "3.3 (Legacy ECB)" to TuyaProtocolVersion.V3_3
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        store = BulbConfigStore(this)
        setupProtocolDropdown()
        loadSettingsIntoForm()
        bindActions()

        if (!hasLocalNetworkPermission()) {
            requestLocalNetworkPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAssistantStatus()
        refreshLastStatusText()
    }

    private fun setupProtocolDropdown() {
        val labels = protocolOptions.map { it.first }
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        binding.inputProtocol.setAdapter(adapter)
    }

    private fun loadSettingsIntoForm() {
        val settings = store.load()
        binding.inputIp.setText(settings.ip)
        binding.inputDeviceId.setText(settings.deviceId)
        binding.inputLocalKey.setText(settings.localKey)
        binding.inputSwitchDp.setText(settings.switchDpId)
        binding.switchHaptics.isChecked = settings.hapticsEnabled

        val selectedLabel = protocolOptions.firstOrNull { it.second == settings.protocolVersion }?.first
            ?: protocolOptions.first().first
        binding.inputProtocol.setText(selectedLabel, false)
        refreshLastStatusText()
    }

    private fun readSettingsFromForm(): AppSettings {
        val protocolText = binding.inputProtocol.text?.toString().orEmpty()
        val version = protocolOptions.firstOrNull { it.first == protocolText }?.second
            ?: TuyaProtocolVersion.AUTO

        return AppSettings(
            ip = binding.inputIp.text?.toString().orEmpty().trim(),
            deviceId = binding.inputDeviceId.text?.toString().orEmpty().trim(),
            localKey = binding.inputLocalKey.text?.toString().orEmpty().trim(),
            protocolVersion = version,
            switchDpId = binding.inputSwitchDp.text?.toString().orEmpty().trim(),
            hapticsEnabled = binding.switchHaptics.isChecked
        )
    }

    private fun bindActions() {
        binding.btnOpenAssistantSettings.setOnClickListener {
            openDefaultAssistantSettings()
        }

        binding.btnScanLan.setOnClickListener {
            withLocalNetworkPermission { scanLanForBulbs() }
        }

        binding.btnSave.setOnClickListener {
            val saved = saveForm()
            if (saved != null) {
                showSnack("Saved bulb settings")
            }
        }

        binding.btnTestToggle.setOnClickListener {
            withLocalNetworkPermission {
                if (saveForm() == null) return@withLocalNetworkPermission
                runTestAction("Toggling bulb...") {
                    BulbToggleController.toggleConfiguredBulb(applicationContext, "Manual Test")
                        .map { res ->
                            val from = if (res.previousState) "ON" else "OFF"
                            val to = if (res.newState) "ON" else "OFF"
                            "Toggled $from → $to in ${res.elapsedMs} ms (v${res.protocolVersion.wireString}, DP ${res.dpId})"
                        }
                        .getOrThrow()
                }
            }
        }

        binding.btnTestOn.setOnClickListener {
            withLocalNetworkPermission {
                val settings = saveForm() ?: return@withLocalNetworkPermission
                runTestAction("Turning ON...") {
                    val res = tuyaClient.setPower(settings.toTuyaConfig(preferCachedVersion = false), true)
                    store.recordLastWorkingVersion(res.protocolVersion)
                    "Turned ON in ${res.elapsedMs} ms (v${res.protocolVersion.wireString}, DP ${res.dpId})"
                }
            }
        }

        binding.btnTestOff.setOnClickListener {
            withLocalNetworkPermission {
                val settings = saveForm() ?: return@withLocalNetworkPermission
                runTestAction("Turning OFF...") {
                    val res = tuyaClient.setPower(settings.toTuyaConfig(preferCachedVersion = false), false)
                    store.recordLastWorkingVersion(res.protocolVersion)
                    "Turned OFF in ${res.elapsedMs} ms (v${res.protocolVersion.wireString}, DP ${res.dpId})"
                }
            }
        }

        binding.btnReadStatus.setOnClickListener {
            withLocalNetworkPermission {
                val settings = saveForm() ?: return@withLocalNetworkPermission
                runTestAction("Reading bulb status...") {
                    val status = tuyaClient.queryStatus(settings.toTuyaConfig(preferCachedVersion = false))
                    store.recordLastWorkingVersion(status.protocolVersion)
                    val powerLabel = when (status.isOn) {
                        true -> "ON"
                        false -> "OFF"
                        null -> "Unknown"
                    }
                    "Power: $powerLabel (DP ${status.detectedSwitchDpId ?: "?"}) • v${status.protocolVersion.wireString} • ${status.elapsedMs} ms\nAll DPs: ${status.dps}"
                }
            }
        }
    }

    private fun hasLocalNetworkPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 37) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_LOCAL_NETWORK
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun withLocalNetworkPermission(action: () -> Unit) {
        if (hasLocalNetworkPermission()) {
            action()
        } else {
            pendingLanAction = action
            requestLocalNetworkPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }

    private fun saveForm(): AppSettings? {
        val settings = readSettingsFromForm()
        if (settings.ip.isBlank()) {
            binding.layoutIp.error = "Enter your bulb's LAN IP (or tap Scan Wi-Fi)"
            return null
        } else {
            binding.layoutIp.error = null
        }

        if (settings.localKey.length != 16) {
            binding.layoutLocalKey.error = "Tuya localKey must be exactly 16 characters"
            return null
        } else {
            binding.layoutLocalKey.error = null
        }

        store.save(settings)
        return settings
    }

    private fun runTestAction(busyLabel: String, action: suspend () -> String) {
        setBusy(true, busyLabel)
        lifecycleScope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) { action() }
            }
            setBusy(false, null)
            outcome.onSuccess { message ->
                binding.textStatusOutput.text = message
                store.recordLastStatus(message)
            }.onFailure { err ->
                val msg = "Error: ${err.message ?: err.javaClass.simpleName}"
                binding.textStatusOutput.text = msg
                store.recordLastStatus(msg)
            }
        }
    }

    private fun scanLanForBulbs() {
        setBusy(true, "Scanning Wi-Fi (UDP 6666/6667/7000 + TCP 6668)...")
        lifecycleScope.launch {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val multicastLock = runCatching {
                wifiManager?.createMulticastLock("SideButtonBulbScan")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.getOrNull()

            val bulbs = try {
                TuyaLanScanner.scan(durationMs = 6500L)
            } finally {
                runCatching {
                    if (multicastLock?.isHeld == true) multicastLock.release()
                }
            }

            setBusy(false, null)
            when {
                bulbs.isEmpty() -> {
                    binding.textStatusOutput.text =
                        "No Tuya/Elgin bulbs discovered on Wi-Fi. Make sure your phone and bulb are on the same LAN (not guest Wi-Fi / VPN), or enter the bulb IP manually."
                }
                bulbs.size == 1 -> {
                    applyDiscoveredBulb(bulbs.first())
                }
                else -> {
                    showDiscoveredBulbsDialog(bulbs)
                }
            }
        }
    }

    private fun applyDiscoveredBulb(chosen: DiscoveredBulb) {
        binding.inputIp.setText(chosen.ip)
        binding.layoutIp.error = null
        if (chosen.deviceId.isNotBlank()) {
            binding.inputDeviceId.setText(chosen.deviceId)
        }
        val protoLabel = protocolOptions.firstOrNull { it.second == chosen.version }?.first
            ?: protocolOptions.first().first
        binding.inputProtocol.setText(protoLabel, false)

        val verLabel = if (chosen.rawVersion == "auto") "Auto" else "v${chosen.rawVersion}"
        val idPart = if (chosen.deviceId.isNotBlank()) ", ID ${chosen.deviceId}" else ""
        binding.textStatusOutput.text =
            "Found ${chosen.ip} ($verLabel, ${chosen.source}$idPart) — fields auto-filled! Paste your 16-char Local Key and tap Toggle Now."
        showSnack("Auto-filled bulb ${chosen.ip} ($verLabel)")
    }

    private fun showDiscoveredBulbsDialog(bulbs: List<DiscoveredBulb>) {
        var selectedIndex = 0
        val labels = bulbs.map { b ->
            val verLabel = if (b.rawVersion == "auto") "Auto" else "v${b.rawVersion}"
            val idSuffix = if (b.deviceId.isNotBlank()) " • ${b.deviceId.take(10)}…" else ""
            "${b.ip} ($verLabel, ${b.source}$idSuffix)"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("Select Tuya / Elgin Device (${bulbs.size})")
            .setSingleChoiceItems(labels, 0) { _, which ->
                selectedIndex = which
            }
            .setPositiveButton("Use Selected") { _, _ ->
                applyDiscoveredBulb(bulbs[selectedIndex])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun setBusy(busy: Boolean, label: String?) {
        binding.progressBar.isVisible = busy
        binding.btnScanLan.isEnabled = !busy
        binding.btnTestToggle.isEnabled = !busy
        binding.btnTestOn.isEnabled = !busy
        binding.btnTestOff.isEnabled = !busy
        binding.btnReadStatus.isEnabled = !busy
        if (label != null) {
            binding.textStatusOutput.text = label
        }
    }

    private fun refreshAssistantStatus() {
        val isDefault = isDefaultDigitalAssistant()
        if (isDefault) {
            binding.textAssistantBadge.text = getString(R.string.assistant_status_active)
            binding.textAssistantBadge.setTextColor(getColor(R.color.status_ok))
        } else {
            binding.textAssistantBadge.text = getString(R.string.assistant_status_inactive)
            binding.textAssistantBadge.setTextColor(getColor(R.color.status_warn))
        }
    }

    private fun refreshLastStatusText() {
        val last = store.load().lastStatusSummary
        if (last.isNotBlank()) {
            binding.textStatusOutput.text = last
        }
    }

    private fun isDefaultDigitalAssistant(): Boolean {
        val roleHeld = runCatching {
            val rm = getSystemService(RoleManager::class.java)
            rm?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
        }.getOrDefault(false)
        if (roleHeld) return true

        val assistantSetting = runCatching {
            Settings.Secure.getString(contentResolver, "assistant")
        }.getOrNull()
        return assistantSetting?.contains(packageName) == true
    }

    private fun openDefaultAssistantSettings() {
        val intents = listOf(
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        )
        for (intent in intents) {
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
                return
            }
        }
        showSnack("Open Settings → Apps → Choose default apps → Digital assistant app")
    }

    private fun showSnack(message: String) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_SHORT).show()
    }
}
