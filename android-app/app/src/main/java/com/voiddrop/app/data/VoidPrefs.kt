package com.voiddrop.app.data

import android.content.Context
import android.os.Build
import java.util.UUID

class VoidPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("void_drop_prefs", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString("server_url", "https://void.ltp-soft.com") ?: "https://void.ltp-soft.com"
        set(value) = prefs.edit().putString("server_url", value.trim().trimEnd('/')).apply()

    var jwt: String?
        get() = prefs.getString("jwt", null)
        set(value) = prefs.edit().putString("jwt", value).apply()

    var deviceId: String
        get() {
            val existing = prefs.getString("device_id", null)
            if (!existing.isNullOrBlank()) return existing
            val generated = "android-${UUID.randomUUID().toString().take(8)}"
            prefs.edit().putString("device_id", generated).apply()
            return generated
        }
        set(value) = prefs.edit().putString("device_id", value.trim()).apply()

    var deviceName: String
        get() = prefs.getString("device_name", Build.MODEL ?: "Android-Void") ?: "Android-Void"
        set(value) = prefs.edit().putString("device_name", value.trim()).apply()

    var floatingEnabled: Boolean
        get() = prefs.getBoolean("floating_enabled", true)
        set(value) = prefs.edit().putBoolean("floating_enabled", value).apply()

    var interceptZalo: Boolean
        get() = prefs.getBoolean("intercept_zalo", true)
        set(value) = prefs.edit().putBoolean("intercept_zalo", value).apply()

    var interceptMessenger: Boolean
        get() = prefs.getBoolean("intercept_messenger", true)
        set(value) = prefs.edit().putBoolean("intercept_messenger", value).apply()

    var interceptTelegram: Boolean
        get() = prefs.getBoolean("intercept_telegram", true)
        set(value) = prefs.edit().putBoolean("intercept_telegram", value).apply()

    var fastRiftAnimation: Boolean
        get() = prefs.getBoolean("fast_rift_animation", false)
        set(value) = prefs.edit().putBoolean("fast_rift_animation", value).apply()

    var watchFolderUri: String?
        get() = prefs.getString("watch_folder_uri", null)
        set(value) = prefs.edit().putString("watch_folder_uri", value).apply()

    fun isPackageMonitored(pkg: String): Boolean = when (pkg) {
        "com.zing.zalo" -> interceptZalo
        "com.facebook.orca" -> interceptMessenger
        "org.telegram.messenger" -> interceptTelegram
        else -> false
    }

    fun riftDurationMs(): Long = if (fastRiftAnimation) 600L else 1100L
}
