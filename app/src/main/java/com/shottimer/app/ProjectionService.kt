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
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlin.math.abs

class ProjectionService : Service() {

    class MeterSample(val seq: Long, val pixels: IntArray)

    companion object {
        const val ACTION_START = "com.shottimer.app.START_CAPTURE"
        const val ACTION_STOP = "com.shottimer.app.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private const val CHANNEL_ID = "shot_timer_capture"
        private const val NOTIF_ID = 1001
        private const val GRID_W = 32
        private const val GRID_H = 12

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var meterRoi: Rect? = null

        @Volatile
        private var latestSample: MeterSample? = null

        @Volatile
        private var sampleSeq: Long = 0L

        fun setMeterRoi(rect: Rect?) {
            meterRoi = rect?.let { Rect(it) }
            if (rect == null) {
                latestSample = null
            }
        }

        fun latestMeterSample(): MeterSample? = latestSample

        /**
         * Returns fraction (0..1) of sampled pixels in the meter box that changed significantly
         * relative to baseline AND became non-neutral (colored, near-black, or near-white),
         * ignoring subtle gray concrete movement from camera panning.
         */
        fun measureMeterChange(baseline: MeterSample, after: MeterSample): Float {
            if (after.seq == baseline.seq) return 0f
            val a = baseline.pixels
            val b = after.pixels
            val count = minOf(a.size, b.size)
            if (count == 0) return 0f

            var hits = 0
            for (i in 0 until count) {
                val c1 = a[i]
                val c2 = b[i]

                val r1 = (c1 ushr 16) and 0xFF
                val g1 = (c1 ushr 8) and 0xFF
                val b1 = c1 and 0xFF

                val r2 = (c2 ushr 16) and 0xFF
                val g2 = (c2 ushr 8) and 0xFF
                val b2 = c2 and 0xFF

                val diff = abs(r2 - r1) + abs(g2 - g1) + abs(b2 - b1)
                val maxC = maxOf(r2, g2, b2)
                val minC = minOf(r2, g2, b2)
                val sat = maxC - minC
                val lum = (r2 + g2 + b2) / 3

                if (diff >= 45 && (sat >= 35 || lum < 75 || lum > 225)) {
                    hits++
                }
            }
            return hits.toFloat() / count.toFloat()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var captureW = 0
    private var captureH = 0
    private var captureDpi = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCaptureAndSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Android 14+ requires startForeground() with mediaProjection type BEFORE getMediaProjection()
        startForegroundNotification()
        startProjection(resultCode, data)

        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isRunning) return
        mainHandler.postDelayed({ ensureDisplaySize() }, 120L)
    }

    override fun onDestroy() {
        releaseProjection()
        super.onDestroy()
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ShotTimer Screen Detection",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("ShotTimer Auto Mode Active")
            .setContentText("Watching the shot meter box for automatic timing.")
            .setSmallIcon(android.R.drawable.ic_menu_view)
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

    private fun startProjection(resultCode: Int, data: Intent) {
        releaseProjection()

        val thread = HandlerThread("ShotTimerCapture").also { it.start() }
        captureThread = thread
        captureHandler = Handler(thread.looper)

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (_: Exception) {
            stopCaptureAndSelf()
            return
        }

        if (projection == null) {
            stopCaptureAndSelf()
            return
        }

        // Android 14+ requires registering a callback BEFORE createVirtualDisplay()
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopCaptureAndSelf() }
            }
        }, mainHandler)

        mediaProjection = projection

        val (w, h, dpi) = getScreenMetrics()
        captureW = w
        captureH = h
        captureDpi = dpi

        val reader = createImageReader(w, h)
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "ShotTimerDisplay",
            w,
            h,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            captureHandler
        )

        isRunning = true
        mainHandler.post { ShotTimerService.instance?.onProjectionStateChanged() }
    }

    private fun ensureDisplaySize() {
        val vd = virtualDisplay ?: return
        val (w, h, dpi) = getScreenMetrics()
        if (w <= 0 || h <= 0) return
        if (w == captureW && h == captureH) return

        val oldReader = imageReader
        val newReader = createImageReader(w, h)

        captureW = w
        captureH = h
        captureDpi = dpi
        latestSample = null

        imageReader = newReader
        vd.resize(w, h, dpi)
        vd.surface = newReader.surface
        oldReader?.close()

        ShotTimerService.instance?.refreshMeterRoi()
    }

    private fun createImageReader(w: Int, h: Int): ImageReader {
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ ir ->
            val image = try {
                ir.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            try {
                val roi = meterRoi
                if (roi != null && roi.width() >= 4 && roi.height() >= 4 &&
                    image.width == captureW && image.height == captureH
                ) {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val bufLimit = buffer.limit()

                    val out = IntArray(GRID_W * GRID_H)
                    var idx = 0
                    val maxX = image.width - 1
                    val maxY = image.height - 1

                    for (gy in 0 until GRID_H) {
                        val y = (roi.top + (roi.height() * (gy + 0.5f) / GRID_H).toInt())
                            .coerceIn(0, maxY)
                        val rowOffset = y * rowStride
                        for (gx in 0 until GRID_W) {
                            val x = (roi.left + (roi.width() * (gx + 0.5f) / GRID_W).toInt())
                                .coerceIn(0, maxX)
                            val offset = rowOffset + x * pixelStride
                            if (offset + 2 < bufLimit) {
                                val r = buffer.get(offset).toInt() and 0xFF
                                val g = buffer.get(offset + 1).toInt() and 0xFF
                                val b = buffer.get(offset + 2).toInt() and 0xFF
                                out[idx] = (r shl 16) or (g shl 8) or b
                            }
                            idx++
                        }
                    }

                    sampleSeq++
                    latestSample = MeterSample(sampleSeq, out)
                }
            } catch (_: Exception) {
            } finally {
                image.close()
            }
        }, captureHandler)
        return reader
    }

    private fun getScreenMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dpi = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            Triple(bounds.width(), bounds.height(), dpi)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        }
    }

    private fun stopCaptureAndSelf() {
        releaseProjection()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun releaseProjection() {
        val wasRunning = isRunning
        isRunning = false
        latestSample = null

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

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        try {
            captureThread?.quitSafely()
        } catch (_: Exception) {
        }
        captureThread = null
        captureHandler = null

        if (wasRunning) {
            mainHandler.post { ShotTimerService.instance?.onProjectionStateChanged() }
        }
    }
}
