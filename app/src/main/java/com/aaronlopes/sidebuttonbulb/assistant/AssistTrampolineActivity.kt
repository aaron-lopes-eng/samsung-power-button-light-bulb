package com.aaronlopes.sidebuttonbulb.assistant

import android.app.Activity
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.launch

/**
 * Zero-UI ACTION_ASSIST fallback Activity for launchers, Samsung Modes & Routines,
 * or Good Lock RegiStar triggers. Works over the lock screen without unlocking.
 */
class AssistTrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)

        val appContext = applicationContext
        BulbToggleController.appScope.launch {
            BulbToggleController.toggleConfiguredBulb(appContext, "Assist Intent")
        }

        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
