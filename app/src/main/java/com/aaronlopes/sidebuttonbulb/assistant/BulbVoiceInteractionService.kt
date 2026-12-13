package com.aaronlopes.sidebuttonbulb.assistant

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.launch

/**
 * Registers this app as a full Android Digital Assistant so Samsung Galaxy's
 * Side Button long-press routes directly here, including over the lock screen.
 */
class BulbVoiceInteractionService : VoiceInteractionService()

class BulbVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return BulbVoiceInteractionSession(this)
    }
}

class BulbVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {

    override fun onCreate() {
        super.onCreate()
        window?.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            win.setDimAmount(0f)
            win.setWindowAnimations(0)
            win.addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            )
        }
    }

    override fun onCreateContentView(): View {
        return View(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = WindowManager.LayoutParams(0, 0)
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        // Hide the invisible window immediately so zero UI ever flashes on the lock screen,
        // then wait for the local TCP toggle to finish before calling finish() so Android 17
        // keeps our network priority active while the screen is off/locked.
        hide()
        BulbToggleController.appScope.launch {
            try {
                BulbToggleController.toggleConfiguredBulb(context, "Side Button")
            } finally {
                runCatching { finish() }
            }
        }
    }
}

/**
 * Minimal RecognitionService stub required by Android's VoiceInteractionServiceInfo
 * validation on some Android/OEM builds.
 */
class NoOpRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        listener?.endOfSpeech()
    }

    override fun onCancel(listener: Callback?) = Unit

    override fun onStopListening(listener: Callback?) = Unit
}
