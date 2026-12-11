package com.voiddrop.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.view.DragEvent
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.voiddrop.app.R
import com.voiddrop.app.data.VoidPrefs
import com.voiddrop.app.network.R2MultipartUploader
import com.voiddrop.app.ui.MainActivity
import com.voiddrop.app.ui.ScreenCaptureConsentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Persistent edge-docked Floating Dropzone Orb (SYSTEM_ALERT_WINDOW).
 * - Single tap: Pushes current clipboard text/URL to Void R2 + plays 32-frame Rift sprite.
 * - Double tap: Zero-storage instant screen snip (MediaProjection -> WebP in RAM -> R2).
 * - Long press: Toggles zero-storage H.264 live stream screen recording into 5MB R2 chunks.
 * - Drag & Drop: Accepts dragged text/URLs/URIs from split-screen apps directly onto the orb.
 */
class FloatingVoidService : Service() {
    companion object {
        private const val CHANNEL_ID = "void_orb_channel"
        private const val NOTIF_ID = 1001
        const val ACTION_REFRESH_STATE = "com.voiddrop.app.REFRESH_ORB"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: VoidPrefs
    private var orbView: VoidOrbView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private val dimRunnable = Runnable {
        orbView?.animate()?.alpha(0.42f)?.setDuration(350)?.start()
    }

    override fun onCreate() {
        super.onCreate()
        prefs = VoidPrefs(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        startForegroundCompat()
        RiftSpriteOverlay.prewarm(this)
        attachOrbIfPermitted()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REFRESH_STATE) {
            orbView?.setRecording(ZeroStorageCaptureService.isRecording)
        }
        if (orbView == null) {
            attachOrbIfPermitted()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(dimRunnable)
        orbView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        orbView = null
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat() {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_void_orb)
            .setContentTitle("VoidDrop Orb Active")
            .setContentText("Tap: Clipboard · 2xTap: Snip · Hold: Live R2 Record")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "VoidDrop Floating Orb",
                    NotificationManager.IMPORTANCE_MIN,
                )
            )
        }
    }

    private fun attachOrbIfPermitted() {
        if (!Settings.canDrawOverlays(this) || orbView != null) return

        val dm = resources.displayMetrics
        val sizePx = (58f * dm.density).toInt()
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dm.widthPixels - sizePx - (12f * dm.density).toInt()
            y = (dm.heightPixels * 0.35f).toInt()
        }

        val view = VoidOrbView(this).apply {
            setRecording(ZeroStorageCaptureService.isRecording)
            setOnDragListener { _, event -> handleDragEvent(event) }
        }

        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    onOrbSingleTap()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    onOrbDoubleTap()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    onOrbLongPress()
                }
            }
        )

        var startX = 0
        var startY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var dragging = false

        view.setOnTouchListener { v, event ->
            wakeOrb()
            gestureDetector.onTouchEvent(event)
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) {
                        dragging = true
                        params.x = startX + dx
                        params.y = (startY + dy).coerceIn(0, dm.heightPixels - sizePx)
                        runCatching { windowManager.updateViewLayout(v, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        val center = params.x + sizePx / 2
                        val margin = (8f * dm.density).toInt()
                        params.x = if (center < dm.widthPixels / 2) margin else dm.widthPixels - sizePx - margin
                        runCatching { windowManager.updateViewLayout(v, params) }
                    }
                    scheduleDim()
                    true
                }
                else -> false
            }
        }

        runCatching {
            windowManager.addView(view, params)
            orbView = view
            layoutParams = params
            scheduleDim()
        }
    }

    private fun wakeOrb() {
        mainHandler.removeCallbacks(dimRunnable)
        orbView?.animate()?.alpha(1f)?.setDuration(120)?.start()
    }

    private fun scheduleDim() {
        mainHandler.removeCallbacks(dimRunnable)
        mainHandler.postDelayed(dimRunnable, 4000L)
    }

    private fun orbCenter(): Pair<Float, Float> {
        val p = layoutParams ?: return Pair(540f, 960f)
        val size = orbView?.width?.toFloat() ?: 120f
        return Pair(p.x + size / 2f, p.y + size / 2f)
    }

    private fun vibratePulse() {
        val vib = getSystemService(Vibrator::class.java) ?: return
        vib.vibrate(VibrationEffect.createOneShot(35L, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun onOrbSingleTap() {
        if (prefs.jwt.isNullOrBlank()) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        val cm = getSystemService(ClipboardManager::class.java)
        val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (clipText.isNullOrBlank()) {
            Toast.makeText(this, "Void Orb: Clipboard trống (2xTap để chụp màn hình)", Toast.LENGTH_SHORT).show()
            return
        }

        vibratePulse()
        val (cx, cy) = orbCenter()
        RiftSpriteOverlay.play(this, cx, cy, prefs.riftDurationMs())

        serviceScope.launch {
            val isUrl = clipText.startsWith("http://") || clipText.startsWith("https://")
            val name = if (isUrl) "clip-${System.currentTimeMillis()}.url" else "clip-${System.currentTimeMillis()}.txt"
            val res = R2MultipartUploader.uploadQuickText(prefs, name, clipText)
            val msg = if (res.isSuccess) "Đã đẩy Clipboard vào Void!" else "Lỗi gửi: ${res.exceptionOrNull()?.message}"
            Toast.makeText(this@FloatingVoidService, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun onOrbDoubleTap() {
        if (prefs.jwt.isNullOrBlank()) {
            Toast.makeText(this, "Hãy đăng nhập VoidDrop trước", Toast.LENGTH_SHORT).show()
            return
        }
        vibratePulse()
        val (cx, cy) = orbCenter()
        if (ZeroStorageCaptureService.hasProjectionConsent()) {
            val intent = Intent(this, ZeroStorageCaptureService::class.java).apply {
                action = ZeroStorageCaptureService.ACTION_SNIP
                putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_X, cx)
                putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_Y, cy)
            }
            startForegroundService(intent)
        } else {
            val consent = Intent(this, ScreenCaptureConsentActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(ScreenCaptureConsentActivity.EXTRA_MODE, ZeroStorageCaptureService.ACTION_SNIP)
                putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_X, cx)
                putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_Y, cy)
            }
            startActivity(consent)
        }
    }

    private fun onOrbLongPress() {
        if (prefs.jwt.isNullOrBlank()) return
        vibratePulse()
        val (cx, cy) = orbCenter()
        if (ZeroStorageCaptureService.isRecording) {
            val stopIntent = Intent(this, ZeroStorageCaptureService::class.java).apply {
                action = ZeroStorageCaptureService.ACTION_STOP_RECORD
                putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_X, cx)
                putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_Y, cy)
            }
            startService(stopIntent)
            orbView?.setRecording(false)
            return
        }

        if (ZeroStorageCaptureService.hasProjectionConsent()) {
            val recIntent = Intent(this, ZeroStorageCaptureService::class.java).apply {
                action = ZeroStorageCaptureService.ACTION_START_RECORD
                putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_X, cx)
                putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_Y, cy)
            }
            startForegroundService(recIntent)
            orbView?.setRecording(true)
        } else {
            val consent = Intent(this, ScreenCaptureConsentActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(ScreenCaptureConsentActivity.EXTRA_MODE, ZeroStorageCaptureService.ACTION_START_RECORD)
                putExtra(ScreenCaptureConsentActivity.EXTRA_ANCHOR_X, cx)
                putExtra(ScreenCaptureConsentActivity.EXTRA_ANCHOR_Y, cy)
            }
            startActivity(consent)
        }
    }

    private fun handleDragEvent(event: DragEvent): Boolean {
        when (event.action) {
            DragEvent.ACTION_DRAG_STARTED -> return true
            DragEvent.ACTION_DRAG_ENTERED -> {
                wakeOrb()
                orbView?.scaleX = 1.25f
                orbView?.scaleY = 1.25f
                return true
            }
            DragEvent.ACTION_DRAG_EXITED -> {
                orbView?.scaleX = 1.0f
                orbView?.scaleY = 1.0f
                return true
            }
            DragEvent.ACTION_DROP -> {
                orbView?.scaleX = 1.0f
                orbView?.scaleY = 1.0f
                val clip: ClipData = event.clipData ?: return false
                val (cx, cy) = orbCenter()
                RiftSpriteOverlay.play(this, cx, cy, prefs.riftDurationMs())
                serviceScope.launch {
                    for (i in 0 until clip.itemCount) {
                        val item = clip.getItemAt(i)
                        val uri = item.uri
                        val text = item.text?.toString()
                        if (uri != null) {
                            R2MultipartUploader.uploadUriMultipart(this@FloatingVoidService, prefs, uri)
                        } else if (!text.isNullOrBlank()) {
                            R2MultipartUploader.uploadQuickText(
                                prefs,
                                "drop-${System.currentTimeMillis()}.txt",
                                text,
                            )
                        }
                    }
                    Toast.makeText(this@FloatingVoidService, "Void Drop hoàn tất!", Toast.LENGTH_SHORT).show()
                }
                scheduleDim()
                return true
            }
            DragEvent.ACTION_DRAG_ENDED -> {
                orbView?.scaleX = 1.0f
                orbView?.scaleY = 1.0f
                scheduleDim()
                return true
            }
        }
        return false
    }

    private class VoidOrbView(context: Context) : View(context) {
        private var recording = false
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }

        fun setRecording(active: Boolean) {
            recording = active
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val radius = (minOf(width, height) / 2f) - 6f

            corePaint.shader = RadialGradient(
                cx,
                cy,
                radius,
                intArrayOf(
                    if (recording) Color.parseColor("#FB7185") else Color.parseColor("#C084FC"),
                    if (recording) Color.parseColor("#881337") else Color.parseColor("#4C1D95"),
                    Color.parseColor("#090612"),
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(cx, cy, radius, corePaint)

            ringPaint.color = if (recording) Color.parseColor("#F43F5E") else Color.parseColor("#22D3EE")
            canvas.drawCircle(cx, cy, radius - 2f, ringPaint)
        }
    }
}
