package com.shottimer.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.shottimer.app.action.START_CAPTURE"
        const val ACTION_STOP = "com.shottimer.app.action.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private const val CHANNEL_ID = "shot_timer_capture"
        private const val NOTIF_ID = 4201
        private const val CHECK_INTERVAL_MS = 60L

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCaptureService::class.java))
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private lateinit var projectionManager: MediaProjectionManager

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var captureWidth = 0
    private var captureHeight = 0
    private var captureDpi = 0
    private var isTearingDown = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!isTearingDown) {
                stopSelf()
            }
        }
    }

    private val checkRunnable = object : Runnable {
        override fun run() {
            if (!isRunning || isTearingDown) return
            ensureVirtualDisplayMatchesScreen()
            inspectLatestFrame()
            mainHandler.postDelayed(this, CHECK_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        startCaptureForeground()
        teardownProjection()

        val projection = try {
            projectionManager.getMediaProjection(resultCode, resultData)
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (projection == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Android 14+ (targetSdk 35) requires registering callback BEFORE createVirtualDisplay
        projection.registerCallback(projectionCallback, mainHandler)
        mediaProjection = projection
        isRunning = true

        ensureVirtualDisplayMatchesScreen()
        ShotTimerService.instance?.onCaptureStateChanged(true)

        mainHandler.removeCallbacks(checkRunnable)
        mainHandler.post(checkRunnable)

        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isRunning && !isTearingDown) {
            ensureVirtualDisplayMatchesScreen()
        }
    }

    override fun onDestroy() {
        isTearingDown = true
        isRunning = false
        mainHandler.removeCallbacks(checkRunnable)
        teardownProjection()
        ShotTimerService.instance?.onCaptureStateChanged(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startCaptureForeground() {
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("ShotTimer Auto-Detect")
            .setContentText("Watching the shoot button area")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ShotTimer Auto-Detect",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun getScreenSize(): Triple<Int, Int, Int> {
        val dpi = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            Triple(bounds.width(), bounds.height(), dpi)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            Triple(metrics.widthPixels, metrics.heightPixels, dpi)
        }
    }

    private fun ensureVirtualDisplayMatchesScreen() {
        val projection = mediaProjection ?: return
        val (w, h, dpi) = getScreenSize()
        if (w <= 0 || h <= 0) return
        if (virtualDisplay != null && w == captureWidth && h == captureHeight) return

        captureWidth = w
        captureHeight = h
        captureDpi = dpi

        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val oldReader = imageReader
        imageReader = newReader

        val vd = virtualDisplay
        if (vd == null) {
            virtualDisplay = projection.createVirtualDisplay(
                "ShotTimerCapture",
                w,
                h,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface,
                null,
                mainHandler
            )
        } else {
            vd.resize(w, h, dpi)
            vd.surface = newReader.surface
        }

        try {
            oldReader?.close()
        } catch (_: Exception) {
        }
    }

    private fun inspectLatestFrame() {
        val reader = imageReader ?: return
        var image: Image? = null
        try {
            image = reader.acquireLatestImage() ?: return
            // Skip mismatched transient frames while rotating
            if (image.width != captureWidth || image.height != captureHeight) return

            val service = ShotTimerService.instance ?: return
            val target = service.getTargetCircleForDetection() ?: return
            val isTiro = matchesTiroButton(image, target.cx, target.cy, target.radius)
            service.onShootButtonDetected(isTiro)
        } catch (_: Exception) {
        } finally {
            try {
                image?.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Matches the game's TIRO button:
     * 1) Bright white outer ring (at ~78% of target radius)
     * 2) Warm orange basketball center (at ~30% of target radius, angled off the seams)
     */
    private fun matchesTiroButton(
        image: Image,
        cx: Float,
        cy: Float,
        radius: Float
    ): Boolean {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val imgW = image.width
        val imgH = image.height

        var whiteHits = 0
        val ringR = radius * 0.78f
        for (i in 0 until 8) {
            val angle = Math.toRadians(i * 45.0)
            val px = (cx + cos(angle) * ringR).roundToInt()
            val py = (cy + sin(angle) * ringR).roundToInt()
            if (isWhitePixel(buffer, px, py, imgW, imgH, rowStride, pixelStride)) {
                whiteHits++
            }
        }
        if (whiteHits < 6) return false

        var orangeHits = 0
        val innerR = radius * 0.30f
        for (i in 0 until 12) {
            val angle = Math.toRadians(i * 30.0 + 15.0)
            val px = (cx + cos(angle) * innerR).roundToInt()
            val py = (cy + sin(angle) * innerR).roundToInt()
            if (isOrangePixel(buffer, px, py, imgW, imgH, rowStride, pixelStride)) {
                orangeHits++
            }
        }
        return orangeHits >= 6
    }

    private fun isWhitePixel(
        buffer: ByteBuffer,
        x: Int,
        y: Int,
        imgW: Int,
        imgH: Int,
        rowStride: Int,
        pixelStride: Int
    ): Boolean {
        if (x < 0 || y < 0 || x >= imgW || y >= imgH) return false
        val offset = y * rowStride + x * pixelStride
        if (offset < 0 || offset + 2 >= buffer.capacity()) return false

        val r = buffer.get(offset).toInt() and 0xFF
        val g = buffer.get(offset + 1).toInt() and 0xFF
        val b = buffer.get(offset + 2).toInt() and 0xFF
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        return r >= 205 && g >= 205 && b >= 205 && (maxC - minC) <= 35
    }

    private fun isOrangePixel(
        buffer: ByteBuffer,
        x: Int,
        y: Int,
        imgW: Int,
        imgH: Int,
        rowStride: Int,
        pixelStride: Int
    ): Boolean {
        if (x < 0 || y < 0 || x >= imgW || y >= imgH) return false
        val offset = y * rowStride + x * pixelStride
        if (offset < 0 || offset + 2 >= buffer.capacity()) return false

        val r = buffer.get(offset).toInt() and 0xFF
        val g = buffer.get(offset + 1).toInt() and 0xFF
        val b = buffer.get(offset + 2).toInt() and 0xFF
        return r >= 165 && g in 45..165 && b <= 85 && (r - g) >= 45 && (r - b) >= 100
    }

    private fun teardownProjection() {
        val prevTearing = isTearingDown
        isTearingDown = true
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        mediaProjection?.let { proj ->
            try {
                proj.unregisterCallback(projectionCallback)
            } catch (_: Exception) {
            }
            try {
                proj.stop()
            } catch (_: Exception) {
            }
        }
        mediaProjection = null
        captureWidth = 0
        captureHeight = 0
        isTearingDown = prevTearing
    }
}
