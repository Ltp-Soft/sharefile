package com.voiddrop.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.voiddrop.app.data.VoidPrefs
import com.voiddrop.app.service.QuickUploadService

/**
 * Transparent 1-frame Activity launched from the Floating Orb so we obtain window focus
 * to read ClipboardManager.primaryClip on Android 10–15.
 */
class ClipboardGrabActivity : ComponentActivity() {
    private var handled = false
    private var anchorX = 540f
    private var anchorY = 960f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dm = resources.displayMetrics
        anchorX = intent.getFloatExtra(QuickUploadService.EXTRA_ANCHOR_X, dm.widthPixels / 2f)
        anchorY = intent.getFloatExtra(QuickUploadService.EXTRA_ANCHOR_Y, dm.heightPixels / 2f)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true

        val prefs = VoidPrefs(this)
        if (prefs.jwt.isNullOrBlank()) {
            Toast.makeText(this, "Hãy đăng nhập VoidDrop trước", Toast.LENGTH_SHORT).show()
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }

        val cm = getSystemService(ClipboardManager::class.java)
        val clip = cm?.primaryClip
        if (clip == null || clip.itemCount == 0) {
            Toast.makeText(this, "Clipboard đang trống", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val uris = mutableListOf<Uri>()
        val texts = mutableListOf<String>()
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            val u = item.uri
            if (u != null) {
                uris.add(u)
            } else {
                val txt = item.coerceToText(this)?.toString()?.trim()
                if (!txt.isNullOrBlank()) texts.add(txt)
            }
        }

        if (uris.isEmpty() && texts.isEmpty()) {
            Toast.makeText(this, "Không tìm thấy nội dung trong Clipboard", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val svcIntent = Intent(this, QuickUploadService::class.java).apply {
            putExtra(QuickUploadService.EXTRA_ANCHOR_X, anchorX)
            putExtra(QuickUploadService.EXTRA_ANCHOR_Y, anchorY)
            if (uris.isNotEmpty()) {
                val clipData = ClipData.newUri(contentResolver, "VoidClipboard", uris[0])
                for (idx in 1 until uris.size) {
                    clipData.addItem(ClipData.Item(uris[idx]))
                }
                this.clipData = clipData
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (texts.isNotEmpty()) {
                putExtra(QuickUploadService.EXTRA_TEXT_PAYLOAD, texts.joinToString("\n"))
            }
        }
        startForegroundService(svcIntent)
        finish()
    }
}
