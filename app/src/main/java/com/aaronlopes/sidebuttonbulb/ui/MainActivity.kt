package com.aaronlopes.sidebuttonbulb.ui

import android.Manifest
import android.app.role.RoleManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.aaronlopes.sidebuttonbulb.R
import com.aaronlopes.sidebuttonbulb.assistant.BulbToggleController
import com.aaronlopes.sidebuttonbulb.data.AppSettings
import com.aaronlopes.sidebuttonbulb.data.BulbConfigStore
import com.aaronlopes.sidebuttonbulb.databinding.ActivityMainBinding
import com.aaronlopes.sidebuttonbulb.tuya.CloudDevice
import com.aaronlopes.sidebuttonbulb.tuya.DiscoveredBulb
import com.aaronlopes.sidebuttonbulb.tuya.TuyaCloudKeyFetcher
import com.aaronlopes.sidebuttonbulb.tuya.TuyaLanScanner
import com.aaronlopes.sidebuttonbulb.tuya.TuyaLocalClient
import com.aaronlopes.sidebuttonbulb.tuya.TuyaProtocolVersion
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: BulbConfigStore
    private lateinit var tuyaClient: TuyaLocalClient
    private var pendingLanAction: (() -> Unit)? = null
    private var qrPollingJob: Job? = null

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
        tuyaClient = BulbToggleController.createWifiBoundClient(this)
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
        refreshBatteryStatus()
        refreshLastStatusText()
    }

    override fun onDestroy() {
        qrPollingJob?.cancel()
        super.onDestroy()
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
        binding.btnOpenGuide.setOnClickListener {
            startActivity(Intent(this, SetupGuideActivity::class.java))
        }

        binding.btnOpenAssistantSettings.setOnClickListener {
            openDefaultAssistantSettings()
        }

        binding.btnBatterySettings.setOnClickListener {
            openBatteryOptimizationSettings()
        }

        binding.btnScanLan.setOnClickListener {
            withLocalNetworkPermission { scanLanForBulbs() }
        }

        binding.btnFetchLocalKey.setOnClickListener {
            showUserCodePrompt()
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

    // ---- In-app Tuya Smart / Smart Life QR Local Key Fetcher ----

    private fun showUserCodePrompt() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }

        val hintText = TextView(this).apply {
            text = "Open Tuya Smart / Smart Life → Me → ⚙ → Account and Security → User Code:"
            textSize = 13f
        }
        val input = EditText(this).apply {
            hint = "User Code"
            setText(store.getTuyaUserCode())
            setSingleLine(true)
        }
        container.addView(hintText)
        container.addView(input)

        MaterialAlertDialogBuilder(this)
            .setTitle("Fetch Local Key via QR Login")
            .setView(container)
            .setPositiveButton("Generate QR") { _, _ ->
                val userCode = input.text?.toString().orEmpty().trim()
                if (userCode.isBlank()) {
                    showSnack("Please enter your User Code")
                } else {
                    store.saveTuyaUserCode(userCode)
                    startQrLoginFlow(userCode)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startQrLoginFlow(userCode: String) {
        setBusy(true, "Requesting QR login token from Tuya...")
        lifecycleScope.launch {
            val qrTokenResult = runCatching {
                withContext(Dispatchers.IO) { TuyaCloudKeyFetcher.requestQrToken(userCode) }
            }
            setBusy(false, null)

            qrTokenResult.onFailure { err ->
                binding.textStatusOutput.text = "QR login error: ${err.message ?: err.javaClass.simpleName}"
            }.onSuccess { qrToken ->
                showQrLoginDialog(userCode, qrToken)
            }
        }
    }

    private fun showQrLoginDialog(userCode: String, qrToken: String) {
        val qrContent = TuyaCloudKeyFetcher.buildQrContent(qrToken)
        val bitmap = generateQrBitmap(qrContent, sizePx = 640)
        val savedQrUri = saveQrBitmapToGallery(bitmap)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad / 2)
        }

        val qrView = ImageView(this).apply {
            setImageBitmap(bitmap)
            adjustViewBounds = true
            val size = (230 * resources.displayMetrics.density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size)
        }

        val tuyaApp = findInstalledTuyaApp()
        val appLabel = tuyaApp?.second ?: "Tuya Smart / Smart Life"
        val instructions = TextView(this).apply {
            val savedNote = if (savedQrUri != null) "QR saved to Gallery (Pictures/SideButtonBulb).\n\n" else ""
            text = "${savedNote}1. Open $appLabel → tap + → Scan → Album (top right) and pick the QR image.\n" +
                "2. Tap \"Confirm login\" and switch back here — your Local Key will fill automatically."
            textSize = 13f
            setPadding(0, pad / 2, 0, pad / 2)
        }

        val statusLabel = TextView(this).apply {
            text = "Waiting for confirmation..."
            textSize = 12f
            alpha = 0.75f
        }

        container.addView(qrView)
        container.addView(instructions)
        container.addView(statusLabel)

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("Confirm Login in $appLabel")
            .setView(container)
            .setNegativeButton("Cancel") { _, _ ->
                qrPollingJob?.cancel()
                deleteTemporaryQrFromGallery(savedQrUri)
            }

        if (tuyaApp != null) {
            builder.setPositiveButton("Open ${tuyaApp.second}", null)
        }

        val dialog: AlertDialog = builder.create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener {
            qrPollingJob?.cancel()
            deleteTemporaryQrFromGallery(savedQrUri)
        }
        dialog.show()

        if (tuyaApp != null) {
            // Keep dialog open when jumping to Tuya Smart / Smart Life so polling continues cleanly
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val launch = packageManager.getLaunchIntentForPackage(tuyaApp.first)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launch)
                }
            }
        }

        qrPollingJob?.cancel()
        qrPollingJob = lifecycleScope.launch {
            val deadlineMs = System.currentTimeMillis() + 180_000L
            while (isActive && System.currentTimeMillis() < deadlineMs) {
                delay(2000L)
                val poll = runCatching {
                    withContext(Dispatchers.IO) { TuyaCloudKeyFetcher.pollLogin(qrToken, userCode) }
                }.getOrNull()

                if (poll != null) {
                    statusLabel.text = "Confirmed! Fetching devices & local keys..."
                    val devicesResult = runCatching {
                        withContext(Dispatchers.IO) { TuyaCloudKeyFetcher.fetchDevices(poll) }
                    }
                    dialog.dismiss()
                    devicesResult.onFailure { err ->
                        binding.textStatusOutput.text =
                            "Logged in, but failed to fetch devices: ${err.message ?: err.javaClass.simpleName}"
                    }.onSuccess { devices ->
                        handleFetchedCloudDevices(devices)
                    }
                    return@launch
                }
            }
            if (isActive && dialog.isShowing) {
                statusLabel.text = "QR code expired. Cancel and tap Get Key (QR) again."
            }
        }
    }

    private fun handleFetchedCloudDevices(devices: List<CloudDevice>) {
        val withKey = devices.filter { it.localKey.length == 16 }
        if (withKey.isEmpty()) {
            binding.textStatusOutput.text =
                "Login succeeded, but no devices with a 16-character Local Key were found in your account."
            return
        }

        val currentDeviceId = binding.inputDeviceId.text?.toString().orEmpty().trim()
        val exactMatch = if (currentDeviceId.isNotBlank()) {
            withKey.firstOrNull { it.id.equals(currentDeviceId, ignoreCase = true) }
        } else {
            null
        }

        when {
            exactMatch != null -> applyCloudDevice(exactMatch)
            withKey.size == 1 -> applyCloudDevice(withKey.first())
            else -> showCloudDevicePicker(withKey)
        }
    }

    private fun showCloudDevicePicker(devices: List<CloudDevice>) {
        var selectedIndex = 0
        val labels = devices.map { d ->
            val state = if (d.online) "online" else "offline"
            val cat = if (d.category.isNotBlank()) " [${d.category}]" else ""
            "${d.name}$cat ($state)"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("Select Device (${devices.size})")
            .setSingleChoiceItems(labels, 0) { _, which ->
                selectedIndex = which
            }
            .setPositiveButton("Use Local Key") { _, _ ->
                applyCloudDevice(devices[selectedIndex])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyCloudDevice(device: CloudDevice) {
        binding.inputDeviceId.setText(device.id)
        binding.inputLocalKey.setText(device.localKey)
        binding.layoutLocalKey.error = null

        val ipFilled = binding.inputIp.text?.toString().orEmpty().trim().isNotBlank()
        if (ipFilled) {
            store.save(readSettingsFromForm())
            binding.textStatusOutput.text =
                "Fetched & saved Local Key for \"${device.name}\" (${device.id}). Tap Toggle Now to test!"
        } else {
            binding.textStatusOutput.text =
                "Fetched Local Key for \"${device.name}\" (${device.id}). Now tap Scan Wi-Fi to fill its LAN IP."
        }
        showSnack("Local Key filled for ${device.name}!")
    }

    private fun findInstalledTuyaApp(): Pair<String, String>? {
        val candidates = listOf(
            "com.tuya.smart" to "Tuya Smart",
            "com.tuya.smartlife" to "Smart Life"
        )
        return candidates.firstOrNull { (pkg, _) ->
            packageManager.getLaunchIntentForPackage(pkg) != null
        }
    }

    private fun generateQrBitmap(content: String, sizePx: Int): Bitmap {
        val hints = mapOf(EncodeHintType.MARGIN to 2)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val rowOffset = y * sizePx
            for (x in 0 until sizePx) {
                pixels[rowOffset + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        }
    }

    private fun saveQrBitmapToGallery(bitmap: Bitmap): Uri? {
        return runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "tuya_qr_${System.currentTimeMillis()}.png")
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/SideButtonBulb")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null
            contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            uri
        }.getOrNull()
    }

    private fun deleteTemporaryQrFromGallery(uri: Uri?) {
        if (uri != null) {
            runCatching { contentResolver.delete(uri, null, null) }
        }
    }

    // ---- Android 17 Local Network Permission & LAN Scanner ----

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
            "Found ${chosen.ip} ($verLabel, ${chosen.source}$idPart) — fields auto-filled! Tap Get Key (QR) or paste your Local Key, then tap Toggle Now."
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
        binding.btnFetchLocalKey.isEnabled = !busy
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

    private fun refreshBatteryStatus() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val unrestricted = pm?.isIgnoringBatteryOptimizations(packageName) == true
        if (unrestricted) {
            binding.textBatteryBadge.text = "Background Battery: Unrestricted ✓"
            binding.textBatteryBadge.setTextColor(getColor(R.color.status_ok))
        } else {
            binding.textBatteryBadge.text =
                "Background Battery: Restricted — set Battery → Unrestricted for reliable idle lock-screen triggers"
            binding.textBatteryBadge.setTextColor(getColor(R.color.status_warn))
        }
    }

    private fun openBatteryOptimizationSettings() {
        val appDetails = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)
        )
        if (appDetails.resolveActivity(packageManager) != null) {
            startActivity(appDetails)
            showSnack("Tap Battery → Unrestricted")
            return
        }
        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        if (fallback.resolveActivity(packageManager) != null) {
            startActivity(fallback)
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
