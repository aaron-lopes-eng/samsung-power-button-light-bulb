package com.aaronlopes.sidebuttonbulb.ui

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.aaronlopes.sidebuttonbulb.R
import com.aaronlopes.sidebuttonbulb.data.BulbConfigStore
import com.aaronlopes.sidebuttonbulb.databinding.ActivitySetupGuideBinding

class SetupGuideActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySetupGuideBinding
    private lateinit var store: BulbConfigStore

    private val requestLocalNetwork = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshStatusBadges()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySetupGuideBinding.inflate(layoutInflater)
        setContentView(binding.root)

        store = BulbConfigStore(this)

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.btnGuideDone.setOnClickListener { finish() }

        binding.btnGrantLocalNetwork.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 37) {
                requestLocalNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            }
        }

        binding.btnGuideOpenAssistant.setOnClickListener {
            val intents = listOf(
                Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
                Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
            )
            for (intent in intents) {
                if (intent.resolveActivity(packageManager) != null) {
                    startActivity(intent)
                    break
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatusBadges()
    }

    private fun refreshStatusBadges() {
        val settings = store.load()

        val localNetGranted = Build.VERSION.SDK_INT < 37 || ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_LOCAL_NETWORK
        ) == PackageManager.PERMISSION_GRANTED
        setBadge(binding.badgeLocalNetwork, localNetGranted, "Allowed ✓", "Needed")
        binding.btnGrantLocalNetwork.isVisible = !localNetGranted

        setBadge(binding.badgeBulbIp, settings.ip.isNotBlank(), "Set ✓", "Pending")
        setBadge(binding.badgeLocalKey, settings.localKey.length == 16, "Set ✓", "Pending")

        val assistantActive = isDefaultDigitalAssistant()
        setBadge(binding.badgeAssistant, assistantActive, "Active ✓", "Pending")
    }

    private fun setBadge(
        view: android.widget.TextView,
        done: Boolean,
        doneLabel: String,
        pendingLabel: String
    ) {
        view.text = if (done) doneLabel else pendingLabel
        view.setTextColor(getColor(if (done) R.color.status_ok else R.color.status_warn))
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
}
