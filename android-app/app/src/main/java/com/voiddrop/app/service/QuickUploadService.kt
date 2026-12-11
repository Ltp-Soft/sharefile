package com.voiddrop.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.voiddrop.app.R
import com.voiddrop.app.data.VoidPrefs
import com.voiddrop.app.network.R2MultipartUploader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground dataSync Service so files shared from Zalo/Messenger/Files or grabbed
 * from clipboard finish streaming to R2 even after ShareTargetActivity closes.
 */
class QuickUploadService : Service() {
    companion object {
        private const val CHANNEL_ID = "void_upload_channel"
        private const val NOTIF_ID = 1003

        const val EXTRA_TEXT_PAYLOAD = "extra_text_payload"
        const val EXTRA_ANCHOR_X = "anchor_x"
        const val EXTRA_ANCHOR_Y = "anchor_y"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = AtomicInteger(0)
    private lateinit var prefs: VoidPrefs

    override fun onCreate() {
        super.onCreate()
        prefs = VoidPrefs(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat("Đang chuẩn bị đẩy lên Void R2...")
        if (intent == null) {
            stopSelfIfIdle()
            return START_NOT_STICKY
        }

        val dm = resources.displayMetrics
        val anchorX = intent.getFloatExtra(EXTRA_ANCHOR_X, dm.widthPixels / 2f)
        val anchorY = intent.getFloatExtra(EXTRA_ANCHOR_Y, dm.heightPixels / 2f)

        val uris = extractUrisFromClip(intent.clipData)
        val textPayload = intent.getStringExtra(EXTRA_TEXT_PAYLOAD)

        if (uris.isEmpty() && textPayload.isNullOrBlank()) {
            stopSelfIfIdle()
            return START_NOT_STICKY
        }

        activeJobs.incrementAndGet()
        scope.launch {
            RiftSpriteOverlay.play(this@QuickUploadService, anchorX, anchorY, prefs.riftDurationMs())
            var okCount = 0
            var lastErr: String? = null

            for ((index, uri) in uris.withIndex()) {
                updateNotification("Đang đẩy tệp ${index + 1}/${uris.size} lên R2...")
                val res = R2MultipartUploader.uploadUriMultipart(
                    this@QuickUploadService,
                    prefs,
                    uri,
                ) { done, total ->
                    updateNotification("Đang đẩy tệp ${index + 1}/${uris.size} (Part $done/$total)...")
                }
                if (res.isSuccess) okCount++ else lastErr = res.exceptionOrNull()?.message
            }

            if (!textPayload.isNullOrBlank()) {
                val trimmed = textPayload.trim()
                val isUrl = trimmed.startsWith("http://") || trimmed.startsWith("https://")
                val fileName = if (isUrl) {
                    "void-link-${System.currentTimeMillis()}.url"
                } else {
                    "void-note-${System.currentTimeMillis()}.txt"
                }
                val res = R2MultipartUploader.uploadQuickText(prefs, fileName, trimmed)
                if (res.isSuccess) okCount++ else lastErr = res.exceptionOrNull()?.message
            }

            withContext(Dispatchers.Main) {
                val msg = if (okCount > 0) {
                    "VoidDrop: Đã gửi $okCount mục lên PC/Cloud!"
                } else {
                    "VoidDrop lỗi: ${lastErr ?: "Không gửi được"}"
                }
                Toast.makeText(this@QuickUploadService, msg, Toast.LENGTH_SHORT).show()
            }

            if (activeJobs.decrementAndGet() <= 0) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun extractUrisFromClip(clip: ClipData?): List<Uri> {
        if (clip == null) return emptyList()
        val list = ArrayList<Uri>(clip.itemCount)
        for (i in 0 until clip.itemCount) {
            clip.getItemAt(i).uri?.let { list.add(it) }
        }
        return list
    }

    private fun stopSelfIfIdle() {
        if (activeJobs.get() <= 0) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startForegroundCompat(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_void_orb)
            .setContentTitle("VoidDrop Upload")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun createChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "VoidDrop Uploads", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }
}
