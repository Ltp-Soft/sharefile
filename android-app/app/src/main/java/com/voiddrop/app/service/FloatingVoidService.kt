package com.voiddrop.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.net.Uri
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
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.voiddrop.app.R
import com.voiddrop.app.data.VoidPrefs
import com.voiddrop.app.ui.ClipboardGrabActivity
import com.voiddrop.app.ui.MainActivity
import com.voiddrop.app.ui.ScreenCaptureConsentActivity
import kotlin.math.abs

/**
 * Persistent edge-docked Floating Dropzone Orb (SYSTEM_ALERT_WINDOW).
 * - Single tap: Opens/closes Arcane Quick Menu on top of any app (Clipboard, Pick File, Snip, Record).
 * - Double tap: Zero-storage instant screen snip (MediaProjection -> WebP in RAM -> R2).
 * - Long press: Toggles zero-storage H.264 live stream screen recording into 5MB R2 chunks.
 * - Drag & Drop: Accepts dragged text/URLs/URIs from split-screen apps directly onto the orb.
 */
class FloatingVoidService : Service() {
    companion object {
        private const val CHANNEL_ID = "void_orb_channel"
        private const val NOTIF_ID = 1001
        const val ACTION_REFRESH_STATE = "com.voiddrop.app.REFRESH_ORB"
        const val ACTION_STOP_ORB = "com.voiddrop.app.STOP_ORB"

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private lateinit var prefs: VoidPrefs

    private var orbView: VoidOrbView? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var menuView: LinearLayout? = null

    private val dimRunnable = Runnable {
        orbView?.animate()?.alpha(0.72f)?.setDuration(350)?.start()
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs = VoidPrefs(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        startForegroundCompat()
        RiftSpriteOverlay.prewarm(this)
        attachOrbIfPermitted()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ORB -> {
                prefs.floatingEnabled = false
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REFRESH_STATE -> {
                orbView?.setRecording(ZeroStorageCaptureService.isRecording)
            }
        }
        if (orbView == null) {
            attachOrbIfPermitted()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        mainHandler.removeCallbacks(dimRunnable)
        dismissQuickMenu()
        orbView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        orbView = null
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
            .setContentTitle("VoidDrop Orb đang chạy nổi")
            .setContentText("Chạm: Menu nhanh · 2xChạm: Chụp Snip · Giữ: Quay R2")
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
                    NotificationManager.IMPORTANCE_LOW,
                )
            )
        }
    }

    private fun screenBounds(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val w = (metrics.bounds.width() - insets.left - insets.right).coerceAtLeast(320)
            val h = (metrics.bounds.height() - insets.top - insets.bottom).coerceAtLeast(480)
            return Pair(w, h)
        }
        val dm = resources.displayMetrics
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    private fun attachOrbIfPermitted() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Chưa có quyền Hiển thị trên ứng dụng khác!", Toast.LENGTH_LONG).show()
            return
        }
        if (orbView != null) return

        val dm = resources.displayMetrics
        val (screenW, screenH) = screenBounds()
        val sizePx = (56f * dm.density).toInt()
        val marginPx = (10f * dm.density).toInt()

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - sizePx - marginPx
            y = (screenH * 0.34f).toInt()
        }

        val view = VoidOrbView(this).apply {
            setRecording(ZeroStorageCaptureService.isRecording)
            setOnDragListener { _, event -> handleDragEvent(event) }
        }

        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    toggleQuickMenu()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    dismissQuickMenu()
                    onOrbDoubleTap()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    dismissQuickMenu()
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
                        dismissQuickMenu()
                        val (curW, curH) = screenBounds()
                        params.x = (startX + dx).coerceIn(0, (curW - sizePx).coerceAtLeast(0))
                        params.y = (startY + dy).coerceIn(0, (curH - sizePx).coerceAtLeast(0))
                        runCatching { windowManager.updateViewLayout(v, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        val (curW, _) = screenBounds()
                        val center = params.x + sizePx / 2
                        params.x = if (center < curW / 2) marginPx else curW - sizePx - marginPx
                        runCatching { windowManager.updateViewLayout(v, params) }
                    }
                    scheduleDim()
                    true
                }
                else -> false
            }
        }

        try {
            windowManager.addView(view, params)
            orbView = view
            orbParams = params
            scheduleDim()
        } catch (err: Throwable) {
            Toast.makeText(
                this,
                "Không thể hiển thị bong bóng nổi: ${err.message}",
                Toast.LENGTH_LONG,
            ).show()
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
        val p = orbParams ?: return Pair(540f, 960f)
        val size = orbView?.width?.toFloat() ?: 120f
        return Pair(p.x + size / 2f, p.y + size / 2f)
    }

    private fun vibratePulse() {
        val vib = getSystemService(Vibrator::class.java) ?: return
        vib.vibrate(VibrationEffect.createOneShot(35L, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun toggleQuickMenu() {
        vibratePulse()
        if (menuView != null) {
            dismissQuickMenu()
            return
        }
        val op = orbParams ?: return
        val dm = resources.displayMetrics
        val (screenW, screenH) = screenBounds()
        val pad = (10f * dm.density).toInt()
        val menuW = (205f * dm.density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EC0D0D18"))
                cornerRadius = 16f * dm.density
                setStroke((1.5f * dm.density).toInt(), Color.parseColor("#8B5CF6"))
            }
        }

        fun addMenuItem(label: String, accentHex: String, onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(Color.parseColor(accentHex))
                setPadding((10f * dm.density).toInt(), (9f * dm.density).toInt(), (10f * dm.density).toInt(), (9f * dm.density).toInt())
                setOnClickListener {
                    dismissQuickMenu()
                    onClick()
                }
            }
            container.addView(tv)
        }

        val (cx, cy) = orbCenter()
        addMenuItem("📋 Đẩy Clipboard lên PC", "#E2E8F0") {
            startActivity(
                Intent(this, ClipboardGrabActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(QuickUploadService.EXTRA_ANCHOR_X, cx)
                    putExtra(QuickUploadService.EXTRA_ANCHOR_Y, cy)
                }
            )
        }
        addMenuItem("📂 Chọn File gửi lên PC", "#22D3EE") {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(MainActivity.EXTRA_OPEN_PICKER, true)
                }
            )
        }
        addMenuItem("📸 Chụp Snip (0-Storage)", "#C4B5FD") {
            onOrbDoubleTap()
        }
        addMenuItem(
            if (ZeroStorageCaptureService.isRecording) "⏹ Dừng Quay & Lưu R2" else "🎥 Quay Màn Hình Live",
            if (ZeroStorageCaptureService.isRecording) "#FDA4AF" else "#FDE68A",
        ) {
            onOrbLongPress()
        }
        addMenuItem("✕ Đóng Menu", "#94A3B8") {
            dismissQuickMenu()
        }

        val onRightHalf = op.x > screenW / 2
        val menuX = if (onRightHalf) {
            (op.x - menuW - (8f * dm.density).toInt()).coerceAtLeast(8)
        } else {
            (op.x + (orbView?.width ?: 110) + (8f * dm.density).toInt()).coerceAtMost(screenW - menuW - 8)
        }
        val menuY = op.y.coerceIn(16, (screenH - (230f * dm.density).toInt()).coerceAtLeast(16))

        val menuParams = WindowManager.LayoutParams(
            menuW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = menuX
            y = menuY
        }

        runCatching {
            windowManager.addView(container, menuParams)
            menuView = container
        }
    }

    private fun dismissQuickMenu() {
        menuView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        menuView = null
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
                putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_X, cx)
                putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_Y, cy)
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
                val uris = mutableListOf<Uri>()
                val texts = mutableListOf<String>()
                for (i in 0 until clip.itemCount) {
                    val item = clip.getItemAt(i)
                    val uri = item.uri
                    val text = item.text?.toString()
                    if (uri != null) uris.add(uri) else if (!text.isNullOrBlank()) texts.add(text)
                }
                if (uris.isNotEmpty() || texts.isNotEmpty()) {
                    val svcIntent = Intent(this, QuickUploadService::class.java).apply {
                        putExtra(QuickUploadService.EXTRA_ANCHOR_X, cx)
                        putExtra(QuickUploadService.EXTRA_ANCHOR_Y, cy)
                        if (uris.isNotEmpty()) {
                            val outClip = ClipData.newUri(contentResolver, "VoidDrop", uris[0])
                            for (idx in 1 until uris.size) {
                                outClip.addItem(ClipData.Item(uris[idx]))
                            }
                            clipData = outClip
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        if (texts.isNotEmpty()) {
                            putExtra(QuickUploadService.EXTRA_TEXT_PAYLOAD, texts.joinToString("\n"))
                        }
                    }
                    startForegroundService(svcIntent)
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
