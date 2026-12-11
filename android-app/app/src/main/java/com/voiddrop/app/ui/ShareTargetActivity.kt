package com.voiddrop.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.voiddrop.app.data.VoidPrefs
import com.voiddrop.app.network.R2MultipartUploader
import com.voiddrop.app.service.RiftSpriteOverlay
import kotlinx.coroutines.launch

/**
 * Transparent Share Target for ACTION_SEND / ACTION_SEND_MULTIPLE:
 * bypasses local gallery storage and streams shared files/links directly to R2
 * while firing the 32-frame Dimensional Rift & Witch Hand sprite overlay.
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

        val dm = resources.displayMetrics
        RiftSpriteOverlay.play(this, dm.widthPixels / 2f, dm.heightPixels / 2f, prefs.riftDurationMs())

        lifecycleScope.launch {
            var uploadedCount = 0
            var errorMsg: String? = null

            when (intent?.action) {
                Intent.ACTION_SEND -> {
                    @Suppress("DEPRECATION")
                    val streamUri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                    if (streamUri != null) {
                        val res = R2MultipartUploader.uploadUriMultipart(this@ShareTargetActivity, prefs, streamUri)
                        if (res.isSuccess) uploadedCount++ else errorMsg = res.exceptionOrNull()?.message
                    } else if (!sharedText.isNullOrBlank()) {
                        val isUrl = sharedText.trim().startsWith("http")
                        val name = if (isUrl) "shared-link-${System.currentTimeMillis()}.url" else "shared-note-${System.currentTimeMillis()}.txt"
                        val res = R2MultipartUploader.uploadQuickText(prefs, name, sharedText)
                        if (res.isSuccess) uploadedCount++ else errorMsg = res.exceptionOrNull()?.message
                    }
                }
                Intent.ACTION_SEND_MULTIPLE -> {
                    @Suppress("DEPRECATION")
                    val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
                    for (uri in uris) {
                        val res = R2MultipartUploader.uploadUriMultipart(this@ShareTargetActivity, prefs, uri)
                        if (res.isSuccess) uploadedCount++ else errorMsg = res.exceptionOrNull()?.message
                    }
                }
            }

            val toastText = if (uploadedCount > 0) {
                "VoidDrop: Đã đẩy $uploadedCount mục thẳng lên R2!"
            } else {
                "VoidDrop lỗi: ${errorMsg ?: "Không có dữ liệu hợp lệ"}"
            }
            Toast.makeText(this@ShareTargetActivity, toastText, Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
