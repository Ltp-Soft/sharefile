package com.voiddrop.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.voiddrop.app.service.ZeroStorageCaptureService

class ScreenCaptureConsentActivity : ComponentActivity() {
    companion object {
        const val EXTRA_MODE = "capture_mode"
    }

    private var requestedMode: String = ZeroStorageCaptureService.ACTION_SNIP
    private var anchorX: Float = 0f
    private var anchorY: Float = 0f

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == Activity.RESULT_OK && res.data != null) {
                ZeroStorageCaptureService.setProjectionConsent(res.resultCode, res.data)
                val svcIntent = Intent(this, ZeroStorageCaptureService::class.java).apply {
                    action = requestedMode
                    putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_X, anchorX)
                    putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_Y, anchorY)
                }
                startForegroundService(svcIntent)
            } else {
                Toast.makeText(this, "Đã hủy quyền quay/chụp màn hình", Toast.LENGTH_SHORT).show()
            }
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedMode = intent.getStringExtra(EXTRA_MODE) ?: ZeroStorageCaptureService.ACTION_SNIP
        val dm = resources.displayMetrics
        anchorX = intent.getFloatExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_X, dm.widthPixels / 2f)
        anchorY = intent.getFloatExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_Y, dm.heightPixels / 2f)

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }
}
