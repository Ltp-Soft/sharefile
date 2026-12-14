package com.voiddrop.app.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 60FPS 32-Frame 2D Game Sprite Sheet Animation Player ("Dimensional Rift & Witch Hand").
 * Loads `assets/witch_rift_spritesheet.png` (8 columns x 4 rows), keys out the solid
 * black background + Frame 31 bottom-right 4-point star watermark, and renders over
 * a fullscreen hardware-accelerated WindowManager overlay aligned with the orb/drop target.
 */
object RiftSpriteOverlay {
    private const val COLS = 8
    private const val ROWS = 4
    private const val TOTAL_FRAMES = 32

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var cachedAlphaSheet: Bitmap? = null

    fun prewarm(context: Context) {
        if (cachedAlphaSheet != null) return
        val appContext = context.applicationContext
        scope.launch {
            loadAndProcessSpriteSheet(appContext)
        }
    }

    fun play(
        context: Context,
        anchorX: Float? = null,
        anchorY: Float? = null,
        durationMs: Long = 1100L,
    ) {
        val appContext = context.applicationContext
        if (!Settings.canDrawOverlays(appContext)) return

        scope.launch {
            val sheet = loadAndProcessSpriteSheet(appContext) ?: return@launch
            withContext(Dispatchers.Main) {
                showOverlayView(appContext, sheet, anchorX, anchorY, durationMs)
            }
        }
    }

    private fun loadAndProcessSpriteSheet(context: Context): Bitmap? {
        cachedAlphaSheet?.let { if (!it.isRecycled) return it }
        return synchronized(this) {
            cachedAlphaSheet?.let { if (!it.isRecycled) return it }
            runCatching {
                val opts = BitmapFactory.Options().apply {
                    inScaled = false
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val raw = context.assets.open("witch_rift_spritesheet.png").use { input ->
                    BitmapFactory.decodeStream(input, null, opts)
                } ?: return null

                val width = raw.width
                val height = raw.height
                val pixels = IntArray(width * height)
                raw.getPixels(pixels, 0, width, 0, 0, width, height)
                raw.recycle()

                val cellW = width / COLS
                val cellH = height / ROWS
                // Mask out bottom-right 4-point star watermark in Frame 31 (col=7, row=3)
                val wmX0 = 7 * cellW + (cellW * 0.45f).roundToInt()
                val wmY0 = 3 * cellH + (cellH * 0.45f).roundToInt()

                for (y in 0 until height) {
                    val rowOffset = y * width
                    for (x in 0 until width) {
                        val idx = rowOffset + x
                        if (x >= wmX0 && y >= wmY0) {
                            pixels[idx] = 0x00000000
                            continue
                        }
                        val c = pixels[idx]
                        val r = (c ushr 16) and 0xFF
                        val g = (c ushr 8) and 0xFF
                        val b = c and 0xFF
                        val maxRgb = max(r, max(g, b))
                        if (maxRgb < 12) {
                            pixels[idx] = 0x00000000
                        } else if (maxRgb < 35) {
                            val alpha = (((maxRgb - 12) / 23f) * 255f).roundToInt().coerceIn(0, 255)
                            pixels[idx] = (alpha shl 24) or (c and 0x00FFFFFF)
                        }
                    }
                }

                Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).also {
                    cachedAlphaSheet = it
                }
            }.getOrNull()
        }
    }

    private fun createOverlayContext(context: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val dm = context.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                return context.createWindowContext(
                    display,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    null,
                )
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dm = context.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                return context.createDisplayContext(display).createWindowContext(
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    null,
                )
            }
        }
        return context
    }

    private fun showOverlayView(
        context: Context,
        sheet: Bitmap,
        anchorX: Float?,
        anchorY: Float?,
        durationMs: Long,
    ) {
        val overlayCtx = runCatching { createOverlayContext(context) }.getOrDefault(context)
        val wm = overlayCtx.getSystemService(WindowManager::class.java)
            ?: (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
        val dm = overlayCtx.resources.displayMetrics
        val screenW = dm.widthPixels.toFloat()
        val screenH = dm.heightPixels.toFloat()

        val targetX = anchorX ?: (screenW / 2f)
        val targetY = anchorY ?: (screenH / 2f)

        val cellW = sheet.width / COLS
        val cellH = sheet.height / ROWS
        val destW = (320f * dm.density).coerceIn(280f * dm.density, 340f * dm.density)
        val destH = destW * (cellH.toFloat() / cellW.toFloat())

        // Align folder contact point (~76% X, ~58% Y in frame) over Floating Bubble or screen center
        val left = (targetX - destW * 0.76f).coerceIn(0f, max(0f, screenW - destW))
        val top = (targetY - destH * 0.58f).coerceIn(0f, max(0f, screenH - destH))
        val destRect = RectF(left, top, left + destW, top + destH)

        val spriteView = RiftCanvasView(overlayCtx, sheet, cellW, cellH, destRect).apply {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        runCatching { wm.addView(spriteView, params) }.onFailure { return }

        ValueAnimator.ofInt(0, TOTAL_FRAMES - 1).apply {
            duration = durationMs
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                spriteView.setFrameIndex(anim.animatedValue as Int)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    mainHandler.post {
                        runCatching { wm.removeViewImmediate(spriteView) }
                    }
                }
            })
            start()
        }
    }

    private class RiftCanvasView(
        context: Context,
        private val sheet: Bitmap,
        private val cellW: Int,
        private val cellH: Int,
        private val destRect: RectF,
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val srcRect = Rect(0, 0, cellW, cellH)
        private var frameIndex = 0

        fun setFrameIndex(index: Int) {
            if (frameIndex != index) {
                frameIndex = index.coerceIn(0, TOTAL_FRAMES - 1)
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (sheet.isRecycled) return
            val col = frameIndex % COLS
            val row = frameIndex / COLS
            srcRect.set(
                col * cellW,
                row * cellH,
                (col + 1) * cellW,
                (row + 1) * cellH,
            )
            canvas.drawBitmap(sheet, srcRect, destRect, paint)
        }
    }
}
