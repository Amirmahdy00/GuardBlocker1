package com.guard.nsfwblocker

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LegacyScreenCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "guard_capture_channel"
        private const val NOTIF_ID = 101

        @Volatile
        var isRunning: Boolean = false
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var detector: NsfwDetector? = null

    private val inferenceExecutor = Executors.newSingleThreadExecutor()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val isProcessing = AtomicBoolean(false)

    private var capWidth = 224
    private var capHeight = 398
    private var startedScheduler = false
    private var suspectFrames = 0
    private var lastInferTime = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification())
        inferenceExecutor.execute {
            if (detector == null) {
                detector = NsfwDetector(applicationContext)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)

        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        setupMediaProjection(resultCode, data)
        return START_STICKY
    }

    private fun setupMediaProjection(resultCode: Int, data: Intent) {
        cleanupProjection()

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        capWidth = NsfwDetector.INPUT_SIZE
        val ratio = metrics.heightPixels.toFloat() / metrics.widthPixels.coerceAtLeast(1)
        capHeight = (capWidth * ratio).toInt().coerceAtLeast(NsfwDetector.INPUT_SIZE)

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpm.getMediaProjection(resultCode, data)
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, null)

        imageReader = ImageReader.newInstance(capWidth, capHeight, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "GuardLegacyCapture",
            capWidth,
            capHeight,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            null
        )

        if (!startedScheduler) {
            startedScheduler = true
            scheduleNext(2000L)
        }
    }

    private fun scheduleNext(delayMs: Long) {
        if (!isRunning || scheduler.isShutdown) return
        scheduler.schedule({ captureFrame() }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun captureFrame() {
        val accService = GuardAccessibilityService.instance
        if (accService != null && !accService.shouldScanScreen()) {
            suspectFrames = 0
            scheduleNext(2500L)
            return
        }
        if (detector == null || imageReader == null) {
            scheduleNext(2000L)
            return
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!pm.isInteractive || km.isKeyguardLocked) {
            suspectFrames = 0
            scheduleNext(4000L)
            return
        }

        if (!isProcessing.compareAndSet(false, true)) {
            scheduleNext(1500L)
            return
        }

        inferenceExecutor.execute {
            var nextDelay = 2500L
            var image: Image? = null
            var fullBitmap: Bitmap? = null
            var croppedBitmap: Bitmap? = null
            var scaledBitmap: Bitmap? = null
            try {
                image = imageReader?.acquireLatestImage()
                if (image != null) {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * capWidth
                    val bitmapWidth = capWidth + rowPadding / pixelStride

                    fullBitmap = Bitmap.createBitmap(bitmapWidth, capHeight, Bitmap.Config.ARGB_8888)
                    fullBitmap.copyPixelsFromBuffer(buffer)

                    croppedBitmap = if (bitmapWidth != capWidth) {
                        Bitmap.createBitmap(fullBitmap, 0, 0, capWidth, capHeight)
                    } else {
                        fullBitmap
                    }

                    scaledBitmap = Bitmap.createScaledBitmap(
                        croppedBitmap,
                        NsfwDetector.INPUT_SIZE,
                        NsfwDetector.INPUT_SIZE,
                        true
                    )

                    val strict = GuardPrefs.isStrictMode(applicationContext)
                    val now = System.currentTimeMillis()
                    val force = suspectFrames > 0 || (now - lastInferTime > 8000L)
                    val res = detector?.classify(scaledBitmap, strict, force)

                    if (res != null && !res.wasSkipped) {
                        lastInferTime = now
                        if (res.isHighConfidence) {
                            suspectFrames = 0
                            accService?.triggerBlockFromExternal("محتوای بزرگسال شناسایی و برنامه بسته شد.")
                        } else if (res.isNsfw) {
                            suspectFrames++
                            if (suspectFrames >= 2) {
                                suspectFrames = 0
                                accService?.triggerBlockFromExternal("محتوای بزرگسال شناسایی و برنامه بسته شد.")
                            } else {
                                nextDelay = 350L
                            }
                        } else {
                            suspectFrames = 0
                        }
                    } else {
                        val idleMs = accService?.getIdleDurationMs() ?: 0L
                        nextDelay = when {
                            idleMs < 4000L -> 1500L
                            idleMs < 15000L -> 3500L
                            else -> 7000L
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                scaledBitmap?.recycle()
                if (croppedBitmap != null && croppedBitmap !== fullBitmap) {
                    croppedBitmap.recycle()
                }
                fullBitmap?.recycle()
                image?.close()
                isProcessing.set(false)
                scheduleNext(nextDelay)
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "سرویس محافظ سپر هوشمند",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("سپر هوشمند فعال است")
            .setContentText("محافظت آفلاین کم‌مصرف در حال اجراست")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .build()
    }

    private fun cleanupProjection() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        scheduler.shutdownNow()
        cleanupProjection()
        inferenceExecutor.execute { detector?.close() }
        inferenceExecutor.shutdown()
    }
}
