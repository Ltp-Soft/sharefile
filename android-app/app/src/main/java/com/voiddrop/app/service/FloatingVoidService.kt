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
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.view.Display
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
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.voiddrop.app.R
import com.voiddrop.app.data.VoidPrefs
import com.voiddrop.app.ui.ClipboardGrabActivity
import com.voiddrop.app.ui.MainActivity
import com.voiddrop.app.ui.ScreenCaptureConsentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Persistent edge-docked Floating Dropzone Orb (SYSTEM_ALERT_WINDOW).
 * Uses a visual WindowContext (API 30+) so Windows/Overlays attach reliably across Android 11–15.
 *
 * Interactions:
 * - Drag & drop to screen edges: Docks orb cleanly.
 * - Drag & drop into center of a chat app (Zalo/Messenger): Opens Quick Menu at drop position
 *   with 60s Rift Auto-Catch (monitors granted SAF Download/Zalo folder and beams newly saved
 *   chat attachments straight to PC), Clipboard Push, File Picker, Snip, and Live Record.
 * - Single tap: Toggles Quick Menu.
 * - Double tap: Zero-storage instant screen snip.
 * - Long press: Toggles zero-storage H.264 live stream screen recording.
 * - System DragEvent drop: Accepts dragged text/URLs/URIs from split-screen apps.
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

        @Volatile
        var autoCatchActive: Boolean = false
            private set

        @Volatile
        var lastError: String? = null
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var overlayContext: Context
    private lateinit var windowManager: WindowManager
    private lateinit var prefs: VoidPrefs

    private var orbView: VoidOrbView? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var menuView: LinearLayout? = null
    private var autoCatchJob: Job? = null

    private val dimRunnable = Runnable {
        orbView?.animate()?.alpha(0.76f)?.setDuration(350)?.start()
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        lastError = null
        prefs = VoidPrefs(this)
        overlayContext = runCatching { createOverlayContext() }.getOrDefault(this)
        windowManager = overlayContext.getSystemService(WindowManager::class.java)
            ?: (getSystemService(Context.WINDOW_SERVICE) as WindowManager)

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
                orbView?.setStates(ZeroStorageCaptureService.isRecording, autoCatchActive)
            }
        }
        if (orbView == null) {
            attachOrbIfPermitted()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        autoCatchActive = false
        autoCatchJob?.cancel()
        mainHandler.removeCallbacks(dimRunnable)
        dismissQuickMenu()
        orbView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        orbView = null
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createOverlayContext(): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val dm = getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                return createWindowContext(
                    display,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    null,
                )
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dm = getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                return createDisplayContext(display).createWindowContext(
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    null,
                )
            }
        }
        return this
    }

    private fun startForegroundCompat() {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_void_orb)
            .setContentTitle("VoidDrop Orb đang nổi")
            .setContentText("Chạm hoặc kéo vào khung chat để gửi file lên PC")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (err: Throwable) {
            lastError = "FGS fallback: ${err.message}"
            runCatching { startForeground(NOTIF_ID, notif) }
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
            val metrics = runCatching { windowManager.currentWindowMetrics }.getOrNull()
            if (metrics != null) {
                val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                val w = (metrics.bounds.width() - insets.left - insets.right).coerceAtLeast(320)
                val h = (metrics.bounds.height() - insets.top - insets.bottom).coerceAtLeast(480)
                return Pair(w, h)
            }
        }
        val dm = overlayContext.resources.displayMetrics
        return Pair(dm.widthPixels.coerceAtLeast(320), dm.heightPixels.coerceAtLeast(480))
    }

    private fun attachOrbIfPermitted() {
        if (!Settings.canDrawOverlays(this)) {
            lastError = "Chưa cấp quyền Hiển thị trên các ứng dụng khác"
            return
        }
        if (orbView != null) return

        val dm = overlayContext.resources.displayMetrics
        val (screenW, screenH) = screenBounds()
        val sizePx = (58f * dm.density).toInt()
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

        val view = VoidOrbView(overlayContext).apply {
            setStates(ZeroStorageCaptureService.isRecording, autoCatchActive)
            setOnDragListener { _, event -> handleDragEvent(event) }
        }

        val gestureDetector = GestureDetector(
            overlayContext,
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
                        val center = params.x + sizePx / 2f
                        val droppedInCenterChat = center > curW * 0.22f && center < curW * 0.78f
                        if (droppedInCenterChat) {
                            // Dropped directly over a chat conversation -> open Quick Menu right here
                            openQuickMenu()
                        }
                        params.x = if (center < curW / 2f) marginPx else curW - sizePx - marginPx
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
            lastError = null
            scheduleDim()
        } catch (err: Throwable) {
            lastError = "${err.javaClass.simpleName}: ${err.message}"
            Toast.makeText(
                this,
                "Lỗi gắn bong bóng nổi: ${err.message}",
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
        } else {
            openQuickMenu()
        }
    }

    private fun openQuickMenu() {
        if (menuView != null) return
        val op = orbParams ?: return
        val dm = overlayContext.resources.displayMetrics
        val (screenW, screenH) = screenBounds()
        val pad = (10f * dm.density).toInt()
        val menuW = (235f * dm.density).toInt()

        val container = LinearLayout(overlayContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F00D0D1A"))
                cornerRadius = 16f * dm.density
                setStroke((1.5f * dm.density).toInt(), Color.parseColor("#A855F7"))
            }
        }

        fun addMenuItem(label: String, accentHex: String, onClick: () -> Unit) {
            val tv = TextView(overlayContext).apply {
                text = label
                textSize = 13f
                setTextColor(Color.parseColor(accentHex))
                setPadding(
                    (10f * dm.density).toInt(),
                    (9f * dm.density).toInt(),
                    (10f * dm.density).toInt(),
                    (9f * dm.density).toInt(),
                )
                setOnClickListener {
                    dismissQuickMenu()
                    onClick()
                }
            }
            container.addView(tv)
        }

        val (cx, cy) = orbCenter()
        addMenuItem(
            if (autoCatchActive) "⏹ Dừng Bắt File Zalo/Chat" else "⚡ Bắt File Zalo/Chat (60s)",
            if (autoCatchActive) "#6EE7B7" else "#A7F3D0",
        ) {
            toggleAutoCatch(cx, cy)
        }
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
        addMenuItem("📸 Chụp Đoạn Chat (0-Storage)", "#C4B5FD") {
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
            (op.x + (orbView?.width ?: 110) + (8f * dm.density).toInt()).coerceAtMost(
                (screenW - menuW - 8).coerceAtLeast(8)
            )
        }
        val menuY = op.y.coerceIn(16, (screenH - (280f * dm.density).toInt()).coerceAtLeast(16))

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

    private fun toggleAutoCatch(anchorX: Float, anchorY: Float) {
        if (prefs.jwt.isNullOrBlank()) {
            Toast.makeText(this, "Hãy đăng nhập VoidDrop trước", Toast.LENGTH_SHORT).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        if (autoCatchActive) {
            autoCatchJob?.cancel()
            autoCatchActive = false
            orbView?.setStates(ZeroStorageCaptureService.isRecording, false)
            Toast.makeText(this, "Đã dừng chế độ Bắt File Zalo/Chat", Toast.LENGTH_SHORT).show()
            return
        }

        val treeUriStr = prefs.watchFolderUri
        if (treeUriStr.isNullOrBlank()) {
            Toast.makeText(
                this,
                "Hãy chọn thư mục Zalo/Download 1 lần để Orb tự bắt file!",
                Toast.LENGTH_LONG,
            ).show()
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(MainActivity.EXTRA_PICK_WATCH_FOLDER, true)
                }
            )
            return
        }

        val treeUri = Uri.parse(treeUriStr)
        autoCatchActive = true
        orbView?.setStates(ZeroStorageCaptureService.isRecording, true)
        Toast.makeText(
            this,
            "Orb đang canh 60s! Bấm Lưu/Tải file trong Zalo để tự đẩy sang PC.",
            Toast.LENGTH_LONG,
        ).show()

        autoCatchJob?.cancel()
        autoCatchJob = serviceScope.launch {
            val seen = snapshotFolder(treeUri).toMutableMap()
            val deadline = System.currentTimeMillis() + 60_000L

            while (isActive && autoCatchActive && System.currentTimeMillis() < deadline) {
                delay(1500L)
                val current = snapshotFolder(treeUri)
                val newlySaved = mutableListOf<Uri>()
                for ((uri, mod) in current) {
                    val prevMod = seen[uri]
                    if (prevMod == null || mod > prevMod) {
                        seen[uri] = mod
                        newlySaved.add(uri)
                    }
                }
                if (newlySaved.isNotEmpty()) {
                    delay(500L) // allow chat app to finish flushing file
                    val svcIntent = Intent(this@FloatingVoidService, QuickUploadService::class.java).apply {
                        putExtra(QuickUploadService.EXTRA_ANCHOR_X, anchorX)
                        putExtra(QuickUploadService.EXTRA_ANCHOR_Y, anchorY)
                        val clip = ClipData.newUri(contentResolver, "VoidAutoCatch", newlySaved[0])
                        for (i in 1 until newlySaved.size) {
                            clip.addItem(ClipData.Item(newlySaved[i]))
                        }
                        clipData = clip
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    withContext(Dispatchers.Main) {
                        ContextCompat.startForegroundService(this@FloatingVoidService, svcIntent)
                    }
                }
            }

            withContext(Dispatchers.Main) {
                autoCatchActive = false
                orbView?.setStates(ZeroStorageCaptureService.isRecording, false)
            }
        }
    }

    private fun snapshotFolder(treeUri: Uri): Map<Uri, Long> {
        val result = LinkedHashMap<Uri, Long>()
        val root = runCatching { DocumentFile.fromTreeUri(this, treeUri) }.getOrNull() ?: return result
        fun walk(dir: DocumentFile, depth: Int) {
            if (depth > 2) return
            for (child in runCatching { dir.listFiles() }.getOrDefault(emptyArray())) {
                if (child.isDirectory) {
                    walk(child, depth + 1)
                } else if (child.isFile && child.length() > 0L) {
                    val name = child.name?.lowercase().orEmpty()
                    if (!name.endsWith(".tmp") && !name.endsWith(".part") && !name.endsWith(".crdownload")) {
                        result[child.uri] = child.lastModified()
                    }
                }
            }
        }
        walk(root, 0)
        return result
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
            ContextCompat.startForegroundService(this, intent)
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
            orbView?.setStates(false, autoCatchActive)
            return
        }

        if (ZeroStorageCaptureService.hasProjectionConsent()) {
            val recIntent = Intent(this, ZeroStorageCaptureService::class.java).apply {
                action = ZeroStorageCaptureService.ACTION_START_RECORD
                putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_X, cx)
                putExtra(ZeroStorageCaptureService.EXTRA_ANCHOR_Y, cy)
            }
            ContextCompat.startForegroundService(this, recIntent)
            orbView?.setStates(true, autoCatchActive)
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
                    ContextCompat.startForegroundService(this, svcIntent)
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
        private var catching = false
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5.5f
        }

        fun setStates(isRecording: Boolean, isAutoCatch: Boolean) {
            recording = isRecording
            catching = isAutoCatch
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
                    when {
                        recording -> Color.parseColor("#FB7185")
                        catching -> Color.parseColor("#34D399")
                        else -> Color.parseColor("#D8B4FE")
                    },
                    when {
                        recording -> Color.parseColor("#881337")
                        catching -> Color.parseColor("#065F46")
                        else -> Color.parseColor("#CC5B21B6")
                    },
                    Color.parseColor("#B8090612"),
                ),
                floatArrayOf(0f, 0.58f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(cx, cy, radius, corePaint)

            ringPaint.color = when {
                recording -> Color.parseColor("#F43F5E")
                catching -> Color.parseColor("#10B981")
                else -> Color.parseColor("#22D3EE")
            }
            canvas.drawCircle(cx, cy, radius - 2f, ringPaint)
        }
    }
}
