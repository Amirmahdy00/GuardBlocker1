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
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class LegacyScreenCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.guard.nsfwblocker.STOP_CAPTURE"
        private const val CHANNEL_ID = "guard_capture_channel"
        private const val NOTIF_ID = 101

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var instance: LegacyScreenCaptureService? = null

        fun stopService(context: Context) {
            instance?.stopCompletely()
            try {
                context.stopService(Intent(context, LegacyScreenCaptureService::class.java))
            } catch (_: Throwable) {}
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var detector: NsfwDetector? = null

    private val inferenceExecutor = Executors.newSingleThreadExecutor()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val isProcessing = AtomicBoolean(false)
    private var pendingFuture: ScheduledFuture<*>? = null
    private var expirationFuture: ScheduledFuture<*>? = null

    private var capWidth = 224
    private var capHeight = 448
    @Volatile
    private var captureActive = true
    private var lastTriggerTime = 0L

    private var cachedScreenBitmap: Bitmap? = null
    private val lastSamples = IntArray(64)
    private var hasLastSamples = false
    private var scanPhase = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        instance = this
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification())
        inferenceExecutor.execute {
            try {
                if (detector == null) {
                    detector = NsfwDetector(applicationContext)
                }
                GuardPrefs.setEngineStatus(applicationContext, "موتور اندروید ۱۰: آماده ✓")
            } catch (t: Throwable) {
                GuardPrefs.setEngineStatus(applicationContext, "خطای موتور: ${t.javaClass.simpleName}")
            }
        }
        // بررسی دوره‌ای اتمام زمان پایش برای توقف فوری و آزادسازی MediaProjection
        expirationFuture = scheduler.scheduleWithFixedDelay({
            checkExpirationAndMonitoring()
        }, 3000L, 4000L, TimeUnit.MILLISECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCompletely()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)

        if (resultCode != Activity.RESULT_OK || data == null) {
            stopCompletely()
            return START_NOT_STICKY
        }

        setupMediaProjection(resultCode, data)
        return START_STICKY
    }

    private fun checkExpirationAndMonitoring(): Boolean {
        val expired = GuardPrefs.checkTimerExpiration(applicationContext)
        if (expired) {
            DeviceOwnerHelper.syncPolicies(applicationContext, force = true)
        }
        if (expired || !GuardPrefs.isMonitoringEnabled(applicationContext)) {
            stopCompletely()
            return true
        }
        return false
    }

    @Synchronized
    fun stopCompletely() {
        if (!isRunning && mediaProjection == null) return
        isRunning = false
        captureActive = false
        pendingFuture?.cancel(false)
        pendingFuture = null
        expirationFuture?.cancel(false)
        expirationFuture = null

        cleanupProjection()
        cachedScreenBitmap?.recycle()
        cachedScreenBitmap = null

        mainHandler.post {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Throwable) {}
            stopSelf()
        }
    }

    @Synchronized
    fun setCaptureActive(active: Boolean) {
        if (checkExpirationAndMonitoring()) return

        val effectiveActive = active && GuardPrefs.isMonitoringEnabled(applicationContext)
        if (captureActive == effectiveActive && (effectiveActive && pendingFuture != null)) return
        captureActive = effectiveActive
        if (!effectiveActive) {
            pendingFuture?.cancel(false)
            pendingFuture = null
            try { virtualDisplay?.setSurface(null) } catch (_: Throwable) {}
            scanPhase = 0
            hasLastSamples = false
            cachedScreenBitmap?.recycle()
            cachedScreenBitmap = null
        } else {
            try { virtualDisplay?.setSurface(imageReader?.surface) } catch (_: Throwable) {}
            scanPhase = 0
            hasLastSamples = false
            scheduleNext(350L)
        }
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
                stopCompletely()
            }
        }, null)

        imageReader = ImageReader.newInstance(capWidth, capHeight, PixelFormat.RGBA_8888, 2)
        val initialScan = GuardPrefs.isMonitoringEnabled(applicationContext) &&
            (GuardAccessibilityService.instance?.shouldScanScreen() ?: true)
        captureActive = initialScan

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "GuardLegacyCapture",
            capWidth,
            capHeight,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            if (initialScan) imageReader?.surface else null,
            null,
            null
        )

        if (initialScan) {
            scheduleNext(1200L)
        }
    }

    @Synchronized
    private fun scheduleNext(delayMs: Long) {
        if (!isRunning || scheduler.isShutdown || !captureActive) return
        pendingFuture?.cancel(false)
        pendingFuture = scheduler.schedule({ captureFrame() }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun isBitmapDifferent(bmp: Bitmap): Boolean {
        val current = IntArray(64)
        var idx = 0
        val stepX = (bmp.width / 8).coerceAtLeast(1)
        val stepY = (bmp.height / 8).coerceAtLeast(1)
        for (r in 0 until 8) {
            val y = (r * stepY + stepY / 2).coerceAtMost(bmp.height - 1)
            for (c in 0 until 8) {
                val x = (c * stepX + stepX / 2).coerceAtMost(bmp.width - 1)
                current[idx++] = bmp.getPixel(x, y)
            }
        }
        if (!hasLastSamples) {
            System.arraycopy(current, 0, lastSamples, 0, 64)
            hasLastSamples = true
            return true
        }
        var diff = 0
        for (i in 0 until 64) {
            val p1 = lastSamples[i]
            val p2 = current[i]
            val d = abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF)) +
                abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF)) +
                abs((p1 and 0xFF) - (p2 and 0xFF))
            if (d > 22) {
                diff++
                if (diff > 2) {
                    System.arraycopy(current, 0, lastSamples, 0, 64)
                    return true
                }
            }
        }
        return false
    }

    private fun captureFrame() {
        if (checkExpirationAndMonitoring()) return

        val accService = GuardAccessibilityService.instance
        if (accService != null && !accService.shouldScanScreen()) {
            setCaptureActive(false)
            return
        }
        if (detector == null || imageReader == null) {
            scheduleNext(1200L)
            return
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!pm.isInteractive || km.isKeyguardLocked) {
            scheduleNext(8000L)
            return
        }

        if (!isProcessing.compareAndSet(false, true)) {
            scheduleNext(1000L)
            return
        }

        inferenceExecutor.execute {
            var nextDelay = 1400L
            var image: Image? = null
            var fullBitmap: Bitmap? = null
            var croppedScreen: Bitmap? = null
            var square224: Bitmap? = null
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

                    croppedScreen = if (bitmapWidth != capWidth) {
                        val sub = Bitmap.createBitmap(fullBitmap, 0, 0, capWidth, capHeight)
                        fullBitmap.recycle()
                        fullBitmap = null
                        sub
                    } else {
                        val copy = fullBitmap
                        fullBitmap = null
                        copy
                    }

                    if (isBitmapDifferent(croppedScreen)) {
                        cachedScreenBitmap?.recycle()
                        cachedScreenBitmap = croppedScreen
                        croppedScreen = null
                        scanPhase = 0
                    } else {
                        croppedScreen.recycle()
                        croppedScreen = null
                    }
                }

                val target = cachedScreenBitmap
                if (target != null && scanPhase < 3 && captureActive) {
                    val maxY = (target.height - NsfwDetector.INPUT_SIZE).coerceAtLeast(0)
                    val cropY = when (scanPhase) {
                        0 -> maxY / 2
                        1 -> (maxY * 0.15f).toInt().coerceIn(0, maxY)
                        else -> (maxY * 0.85f).toInt().coerceIn(0, maxY)
                    }

                    square224 = Bitmap.createBitmap(
                        target,
                        0,
                        cropY,
                        NsfwDetector.INPUT_SIZE,
                        NsfwDetector.INPUT_SIZE
                    )

                    val strict = GuardPrefs.isStrictMode(applicationContext)
                    val res = detector?.classifyCrop224(square224, strict)

                    if (res != null && res.isNsfw) {
                        scanPhase = 3
                        closeNsfwAppSilently()
                    } else {
                        scanPhase = if (maxY == 0) 3 else scanPhase + 1
                    }

                    nextDelay = if (scanPhase < 3) 450L else 1400L
                } else {
                    val idleMs = accService?.getIdleDurationMs() ?: 0L
                    nextDelay = if (idleMs < 5000L) 1400L else 3500L
                }
            } catch (_: Throwable) {
            } finally {
                square224?.recycle()
                croppedScreen?.recycle()
                fullBitmap?.recycle()
                image?.close()
                isProcessing.set(false)
                scheduleNext(nextDelay)
            }
        }
    }

    private fun closeNsfwAppSilently() {
        val now = System.currentTimeMillis()
        if (now - lastTriggerTime < 2200L) return
        lastTriggerTime = now

        val acc = GuardAccessibilityService.instance
        if (acc != null) {
            acc.closeNsfwAppWithoutRedScreen("محتوای نامناسب شناسایی و برنامه بسته شد.")
        } else {
            mainHandler.post {
                try {
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
                    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
                    val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                                .build()
                        )
                        .build()
                    am.requestAudioFocus(req)
                } catch (_: Throwable) {}

                val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                startActivity(homeIntent)
                Toast.makeText(applicationContext, "محتوای نامناسب مسدود شد", Toast.LENGTH_SHORT).show()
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
        pendingFuture?.cancel(false)
        pendingFuture = null
        try { virtualDisplay?.setSurface(null) } catch (_: Throwable) {}
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null
        try { mediaProjection?.stop() } catch (_: Throwable) {}
        mediaProjection = null
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        instance = null
        expirationFuture?.cancel(false)
        scheduler.shutdownNow()
        cleanupProjection()
        cachedScreenBitmap?.recycle()
        cachedScreenBitmap = null
        inferenceExecutor.execute { detector?.close() }
        inferenceExecutor.shutdown()
    }
}
