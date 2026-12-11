package com.voiddrop.app.ui

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.voiddrop.app.data.VoidPrefs
import com.voiddrop.app.service.QuickUploadService

/**
 * Transparent Share Target & Open-With Handler (ACTION_SEND, ACTION_SEND_MULTIPLE, ACTION_VIEW).
 * Collects URIs from EXTRA_STREAM, intent.data, and intent.clipData (used by Zalo, Messenger, Files)
 * and streams them in QuickUploadService without copying to local gallery storage.
 */
class ShareTargetActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = VoidPrefs(this)
        if (prefs.jwt.isNullOrBlank()) {
            Toast.makeText(this, "Vui lòng đăng nhập VoidDrop trước khi chia sẻ", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }

        val uris = LinkedHashSet<Uri>()
        intent?.data?.let { uris.add(it) }

        @Suppress("DEPRECATION")
        intent?.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }

        @Suppress("DEPRECATION")
        intent?.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }

        intent?.clipData?.let { cd ->
            for (i in 0 until cd.itemCount) {
                cd.getItemAt(i).uri?.let { uris.add(it) }
            }
        }

        val sharedText = intent?.getStringExtra(Intent.EXTRA_TEXT)?.trim()

        if (uris.isEmpty() && sharedText.isNullOrBlank()) {
            Toast.makeText(this, "VoidDrop: Không tìm thấy file hoặc liên kết để gửi", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val dm = resources.displayMetrics
        val uriList = uris.toList()
        val svcIntent = Intent(this, QuickUploadService::class.java).apply {
            putExtra(QuickUploadService.EXTRA_ANCHOR_X, dm.widthPixels / 2f)
            putExtra(QuickUploadService.EXTRA_ANCHOR_Y, dm.heightPixels / 2f)
            if (uriList.isNotEmpty()) {
                val clip = ClipData.newUri(contentResolver, "VoidShare", uriList[0])
                for (i in 1 until uriList.size) {
                    clip.addItem(ClipData.Item(uriList[i]))
                }
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (!sharedText.isNullOrBlank()) {
                putExtra(QuickUploadService.EXTRA_TEXT_PAYLOAD, sharedText)
            }
        }

        startForegroundService(svcIntent)
        finish()
    }
}
