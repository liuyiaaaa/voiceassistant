package com.example.voiceassistant

import android.content.Context
import android.content.Intent

class BootReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Prefs.autostart(context)) {
            VoiceService.start(context)
        }
    }
}
