package com.voiddrop.app.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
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
import java.io.ByteArrayOutputStream

/**
 * Zero-Storage MediaProjection Service:
 * 1. ACTION_SNIP: Captures one screen frame into RAM Bitmap -> WebP bytes -> uploads directly to R2 -> recycles Bitmap immediately (0 bytes on disk).
 * 2. ACTION_START_RECORD / ACTION_STOP_RECORD: Streams H.264 MediaCodec NAL units through a 5MB memory buffer directly into R2 Multipart Upload.
 */
class ZeroStorageCaptureService : Service() {
    companion object {
        private const val CHANNEL_ID = "void_capture_channel"
        private const val NOTIF_ID = 1002
        private const val STREAM_PART_LIMIT = 5 * 1024 * 1024 // 5MB memory ring buffer

        const val ACTION_SNIP = "com.voiddrop.app.ACTION_SNIP"
        const val ACTION_START_RECORD = "com.voiddrop.app.ACTION_START_RECORD"
        const val ACTION_STOP_RECORD = "com.voiddrop.app.ACTION_STOP_RECORD"
        const val EXTRA_ANCHOR_X = "anchor_x"
        const val EXTRA_ANCHOR_Y = "anchor_y"

        @Volatile
        var isRecording: Boolean = false
            private set

        @Volatile
        private var savedResultCode: Int = Activity.RESULT_CANCELED

        @Volatile
        private var savedResultData: Intent? = null

        fun setProjectionConsent(resultCode: Int, data: Intent?) {
            savedResultCode = resultCode
            savedResultData = data
        }

        fun hasProjectionConsent(): Boolean =
            savedResultCode == Activity.RESULT_OK && savedResultData != null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var prefs: VoidPrefs
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var activeProjection: MediaProjection? = null
    private var activeVirtualDisplay: VirtualDisplay? = null
    private var activeCodec: MediaCodec? = null
    private var liveSession: R2MultipartUploader.LiveMultipartStreamSession? = null

    override fun onCreate() {
        super.onCreate()
        prefs = VoidPrefs(this)
        createChannel()
        captureThread = HandlerThread("VoidCaptureThread").apply { start() }
        captureHandler = Handler(captureThread!!.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundMediaProjection()
        val anchorX = intent?.getFloatExtra(EXTRA_ANCHOR_X, resources.displayMetrics.widthPixels / 2f)
            ?: (resources.displayMetrics.widthPixels / 2f)
        val anchorY = intent?.getFloatExtra(EXTRA_ANCHOR_Y, resources.displayMetrics.heightPixels / 2f)
            ?: (resources.displayMetrics.heightPixels / 2f)

        when (intent?.action) {
            ACTION_SNIP -> performZeroStorageSnip(anchorX, anchorY)
            ACTION_START_RECORD -> startLiveStreamRecord(anchorX, anchorY)
            ACTION_STOP_RECORD -> stopLiveStreamRecord(anchorX, anchorY)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cleanupRecordingResources()
        captureThread?.quitSafely()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundMediaProjection() {
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_void_orb)
            .setContentTitle("VoidDrop Zero-Storage Capture")
            .setContentText(if (isRecording) "Streaming screen directly to R2..." else "Capturing instant screen snip...")
            .setOngoing(true)
            .setSilent(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun createChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "VoidDrop Screen Capture", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun acquireProjection(): MediaProjection? {
        val data = savedResultData ?: return null
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        return runCatching { mgr.getMediaProjection(savedResultCode, data) }.getOrNull()
    }

    private fun performZeroStorageSnip(anchorX: Float, anchorY: Float) {
        val projection = acquireProjection() ?: run {
            stopSelf()
            return
        }
        val dm = resources.displayMetrics
        val width = dm.widthPixels
        val height = dm.heightPixels
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val vDisplay = projection.createVirtualDisplay(
            "VoidSnip",
            width,
            height,
            dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            captureHandler,
        )

        var handled = false
        reader.setOnImageAvailableListener({ imgReader ->
            if (handled) return@setOnImageAvailableListener
            val image = imgReader.acquireLatestImage() ?: return@setOnImageAvailableListener
            handled = true

            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width

            val rawBmp = Bitmap.createBitmap(
                width + rowPadding / pixelStride,
                height,
                Bitmap.Config.ARGB_8888,
            )
            rawBmp.copyPixelsFromBuffer(buffer)
            image.close()

            val cropped = Bitmap.createBitmap(rawBmp, 0, 0, width, height)
            rawBmp.recycle()

            val baos = ByteArrayOutputStream()
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            cropped.compress(format, 88, baos)
            cropped.recycle() // Zero bytes left in memory or storage

            val bytes = baos.toByteArray()
            vDisplay.release()
            reader.close()
            projection.stop()

            scope.launch {
                RiftSpriteOverlay.play(this@ZeroStorageCaptureService, anchorX, anchorY, prefs.riftDurationMs())
                val fileName = "void-snip-${System.currentTimeMillis()}.webp"
                val res = R2MultipartUploader.uploadQuickBytes(prefs, bytes, fileName, "image/webp")
                withContext(Dispatchers.Main) {
                    val msg = if (res.isSuccess) "Đã chụp & đẩy Snip lên R2!" else "Lỗi Snip: ${res.exceptionOrNull()?.message}"
                    Toast.makeText(this@ZeroStorageCaptureService, msg, Toast.LENGTH_SHORT).show()
                }
                stopSelf()
            }
        }, captureHandler)
    }

    private fun startLiveStreamRecord(anchorX: Float, anchorY: Float) {
        if (isRecording) return
        val projection = acquireProjection() ?: run {
            stopSelf()
            return
        }
        val dm = resources.displayMetrics
        val recW = (dm.widthPixels / 2) and 1.inv() // Even dimensions for H.264 encoder
        val recH = (dm.heightPixels / 2) and 1.inv()

        isRecording = true
        activeProjection = projection
        startService(Intent(this, FloatingVoidService::class.java).setAction(FloatingVoidService.ACTION_REFRESH_STATE))

        scope.launch {
            runCatching {
                val fileName = "void-stream-${System.currentTimeMillis()}.h264"
                val session = R2MultipartUploader.LiveMultipartStreamSession.start(
                    prefs = prefs,
                    fileName = fileName,
                    mimeType = "video/h264",
                )
                liveSession = session

                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, recW, recH).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, 3_000_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }

                val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val inputSurface = codec.createInputSurface()
                codec.start()
                activeCodec = codec

                activeVirtualDisplay = projection.createVirtualDisplay(
                    "VoidLiveRecord",
                    recW,
                    recH,
                    dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    inputSurface,
                    null,
                    captureHandler,
                )

                val ringBuffer = ByteArrayOutputStream(STREAM_PART_LIMIT)
                val info = MediaCodec.BufferInfo()
                var csdBytes: ByteArray? = null

                while (isRecording) {
                    val outIndex = codec.dequeueOutputBuffer(info, 25_000L)
                    if (outIndex >= 0) {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && info.size > 0) {
                            val chunk = ByteArray(info.size)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            outBuf.get(chunk)

                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                csdBytes = chunk
                            } else {
                                if ((info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 && csdBytes != null) {
                                    ringBuffer.write(csdBytes)
                                }
                                ringBuffer.write(chunk)
                                if (ringBuffer.size() >= STREAM_PART_LIMIT) {
                                    val partBytes = ringBuffer.toByteArray()
                                    ringBuffer.reset()
                                    session.uploadNextChunk(partBytes)
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                }

                // Flush remaining memory buffer on stop
                val tail = ringBuffer.toByteArray()
                if (tail.isNotEmpty()) {
                    session.uploadNextChunk(tail)
                }
                session.finish()
                withContext(Dispatchers.Main) {
                    RiftSpriteOverlay.play(this@ZeroStorageCaptureService, anchorX, anchorY, prefs.riftDurationMs())
                    Toast.makeText(this@ZeroStorageCaptureService, "Đã hoàn tất stream quay màn hình lên R2!", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                liveSession?.abort()
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@ZeroStorageCaptureService, "Lỗi stream: ${err.message}", Toast.LENGTH_SHORT).show()
                }
            }
            cleanupRecordingResources()
            stopSelf()
        }
    }

    private fun stopLiveStreamRecord(anchorX: Float, anchorY: Float) {
        isRecording = false
        startService(Intent(this, FloatingVoidService::class.java).setAction(FloatingVoidService.ACTION_REFRESH_STATE))
        RiftSpriteOverlay.play(this, anchorX, anchorY, prefs.riftDurationMs())
    }

    private fun cleanupRecordingResources() {
        isRecording = false
        runCatching { activeVirtualDisplay?.release() }
        activeVirtualDisplay = null
        runCatching {
            activeCodec?.stop()
            activeCodec?.release()
        }
        activeCodec = null
        runCatching { activeProjection?.stop() }
        activeProjection = null
        liveSession = null
    }
}
