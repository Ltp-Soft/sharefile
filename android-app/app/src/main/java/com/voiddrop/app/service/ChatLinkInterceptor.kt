package com.voiddrop.app.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.voiddrop.app.data.VoidPrefs
import com.voiddrop.app.network.R2MultipartUploader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Monitors notifications from Zalo, Messenger, and Telegram; extracts URLs or
 * tracking codes and silently pushes them as `.url` / `.txt` notes to Void R2/DB.
 */
class ChatLinkInterceptor : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val urlRegex = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
    private val recentKeys = LinkedHashMap<String, Long>(64, 0.75f, true)

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val pkg = sbn.packageName ?: return
        val prefs = VoidPrefs(this)
        if (prefs.jwt.isNullOrBlank() || !prefs.isPackageMonitored(pkg)) return

        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val combined = "$title\n$bigText\n$text".trim()
        if (combined.isBlank()) return

        val urls = urlRegex.findAll(combined).map { it.value.trimEnd('.', ',', ')', ']') }.distinct().toList()
        if (urls.isEmpty()) return

        val appLabel = when (pkg) {
            "com.zing.zalo" -> "zalo"
            "com.facebook.orca" -> "messenger"
            "org.telegram.messenger" -> "telegram"
            else -> "chat"
        }

        val now = System.currentTimeMillis()
        urls.forEach { url ->
            val dedupKey = "$pkg::$url"
            val lastSeen = synchronized(recentKeys) { recentKeys[dedupKey] }
            if (lastSeen != null && now - lastSeen < 60_000L) return@forEach

            synchronized(recentKeys) {
                recentKeys[dedupKey] = now
                if (recentKeys.size > 100) {
                    val first = recentKeys.keys.firstOrNull()
                    if (first != null) recentKeys.remove(first)
                }
            }

            scope.launch {
                val fileName = "$appLabel-link-${System.currentTimeMillis()}.url"
                val content = buildString {
                    appendLine(url)
                    if (title.isNotBlank()) appendLine("# From: $title ($appLabel)")
                }
                R2MultipartUploader.uploadQuickText(prefs, fileName, content)
            }
        }
    }
}
