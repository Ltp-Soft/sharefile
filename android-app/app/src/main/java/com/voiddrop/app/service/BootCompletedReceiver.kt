package com.voiddrop.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.voiddrop.app.data.VoidPrefs

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = VoidPrefs(context)
        if (prefs.floatingEnabled && Settings.canDrawOverlays(context)) {
            context.startForegroundService(Intent(context, FloatingVoidService::class.java))
        }
    }
}
