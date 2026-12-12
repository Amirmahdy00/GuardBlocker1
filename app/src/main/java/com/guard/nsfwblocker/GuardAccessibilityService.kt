package com.guard.nsfwblocker

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class GuardAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: GuardAccessibilityService? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val inferenceExecutor = Executors.newSingleThreadExecutor()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private var api30Future: ScheduledFuture<*>? = null

    private var detector: NsfwDetector? = null
    private val isProcessingFrame = AtomicBoolean(false)
    @Volatile
    private var currentForegroundPkg: String = ""
    @Volatile
    private var lastUiChangeTime = System.currentTimeMillis()
    @Volatile
    private var launcherPackages: Set<String> = emptySet()

    private var lastRedScreenTime = 0L
    private var lastSilentCloseTime = 0L
    private var lastStepBackTime = 0L
    private var lastTamperContentCheckTime = 0L
    private var lastUrlCheckTime = 0L

    private var lastTamperStrikeTime = 0L
    private var tamperStrikeCount = 0

    private val lastSamples = IntArray(64)
    private var hasLastSamples = false
    private var scanPhase = 0

    private val ignoredPackages = setOf(
        "com.guard.nsfwblocker",
        "com.android.systemui"
    )

    private val safeSystemPackages = setOf(
        "com.android.settings",
        "com.android.incallui",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.samsung.android.incallui",
        "com.android.contacts",
        "com.google.android.contacts",
        "com.samsung.android.app.contacts",
        "com.android.calculator2",
        "com.google.android.calculator",
        "com.sec.android.app.popupcalculator",
        "com.miui.calculator",
        "com.android.deskclock",
        "com.google.android.deskclock",
        "com.sec.android.app.clockpackage",
        "com.android.calendar",
        "com.google.android.calendar",
        "com.samsung.android.calendar",
        "com.samsung.android.app.notes",
        "com.samsung.android.messaging",
        "com.google.android.apps.messaging",
        "com.sec.android.app.camera",
        "com.android.camera2"
    )

    private val settingsPackages = setOf(
        "com.android.settings",
        "com.miui.securitycenter",
        "com.samsung.android.lool",
        "com.oplus.appdetail",
        "com.huawei.systemmanager"
    )

    private val installerPackages = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.packageinstaller",
        "com.miui.packageinstaller"
    )

    private val ourAppTokens = listOf("guardblocker", "سپر هوشمند", "com.guard.nsfwblocker")

    private val appInfoHeaderTokens = listOf(
        "app info", "application info", "اطلاعات برنامه", "جزئیات برنامه"
    )

    private val accInstalledHeaderTokens = listOf(
        "installed services", "installed apps", "downloaded services", "downloaded apps",
        "سرویس‌های نصب‌شده", "برنامه‌های نصب‌شده", "برنامه‌های دانلودشده"
    )

    private val accControlTokens = listOf(
        "use service", "استفاده از سرویس", "accessibility shortcut", "میانبر دسترس"
    )

    private val deviceAdminHeaderTokens = listOf(
        "device admin", "device administrators", "سرپرست", "برنامه‌های سرپرست دستگاه", "ادمین دستگاه"
    )

    private val specialAccessHeaderTokens = listOf(
        "special access", "special app access", "دسترسی ویژه", "دسترسی‌های ویژه"
    )

    private val adultUrlOrWordRegex = Regex(
        "\\b(pornhub|xvideos|xnxx|xhamster|redtube|youporn|brazzers|chaturbate|nhentai|rule34|spankbang|eporner|youjizz|tube8|beeg|tnaflix|txxx|bongacams|stripchat|cam4|hentaihaven)\\b|porn\\.com|sex\\.com",
        RegexOption.IGNORE_CASE
    )

    fun getIdleDurationMs(): Long = System.currentTimeMillis() - lastUiChangeTime

    fun resetForegroundTracking() {
        currentForegroundPkg = ""
    }

    fun refreshCaptureState() {
        if (GuardPrefs.checkTimerExpiration(applicationContext)) {
            DeviceOwnerHelper.syncPolicies(applicationContext, force = true)
            LegacyScreenCaptureService.stopService(applicationContext)
            cancelApi30()
            return
        }

        if (!GuardPrefs.isMonitoringEnabled(applicationContext)) {
            LegacyScreenCaptureService.stopService(applicationContext)
            cancelApi30()
            return
        }

        val shouldScan = shouldScanScreen()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            LegacyScreenCaptureService.instance?.setCaptureActive(shouldScan)
        } else {
            if (shouldScan) {
                scheduleNextApi30(400L)
            } else {
                cancelApi30()
            }
        }
    }

    fun shouldScanPackage(pkg: String): Boolean {
        if (!GuardPrefs.isMonitoringEnabled(applicationContext)) return false
        if (pkg.isEmpty() || pkg in ignoredPackages || pkg in launcherPackages) return false

        if (GuardPrefs.isUseCustomAppList(applicationContext)) {
            val selected = GuardPrefs.getSelectedPackages(applicationContext)
            if (pkg in selected) return true
            if (GuardPrefs.isAutoDetectNewApps(applicationContext)) {
                val savedAt = GuardPrefs.getListSavedAtMillis(applicationContext)
                if (AppClassifier.isNewlyInstalledRiskyApp(applicationContext, pkg, savedAt)) {
                    return true
                }
            }
            return false
        }

        if (GuardPrefs.isSmartWhitelist(applicationContext) && pkg in safeSystemPackages) return false
        return true
    }

    fun shouldScanScreen(): Boolean {
        var pkg = currentForegroundPkg
        if (pkg.isEmpty()) {
            pkg = try { rootInActiveWindow?.packageName?.toString() ?: "" } catch (_: Throwable) { "" }
        }
        return shouldScanPackage(pkg)
    }

    fun closeNsfwAppWithoutRedScreen(toastMessage: String) {
        closeAppSilently(toastMessage)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        launcherPackages = try { AppClassifier.getLauncherPackages(packageManager) } catch (_: Throwable) { emptySet() }

        GuardPrefs.checkTimerExpiration(applicationContext)
        DeviceOwnerHelper.syncPolicies(applicationContext, force = true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            inferenceExecutor.execute {
                try {
                    if (detector == null) {
                        detector = NsfwDetector(applicationContext)
                    }
                    GuardPrefs.setEngineStatus(applicationContext, "موتور هوش مصنوعی: آماده ✓")
                } catch (t: Throwable) {
                    GuardPrefs.setEngineStatus(
                        applicationContext,
                        "خطای موتور: ${t.javaClass.simpleName}: ${t.message}"
                    )
                }
            }
            if (shouldScanScreen()) {
                scheduleNextApi30(1500L)
            }
        } else {
            if (!GuardPrefs.isMonitoringEnabled(applicationContext)) {
                LegacyScreenCaptureService.stopService(applicationContext)
            } else {
                LegacyScreenCaptureService.instance?.setCaptureActive(shouldScanScreen())
            }
            scheduler.scheduleWithFixedDelay({
                if (GuardPrefs.checkTimerExpiration(applicationContext)) {
                    DeviceOwnerHelper.syncPolicies(applicationContext, force = true)
                    LegacyScreenCaptureService.stopService(applicationContext)
                }
            }, 5000L, 10000L, TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    private fun cancelApi30() {
        api30Future?.cancel(false)
        api30Future = null
    }

    @Synchronized
    private fun scheduleNextApi30(delayMs: Long) {
        if (instance == null || scheduler.isShutdown) return
        api30Future?.cancel(false)
        api30Future = scheduler.schedule({
            if (GuardPrefs.checkTimerExpiration(applicationContext)) {
                DeviceOwnerHelper.syncPolicies(applicationContext, force = true)
                cancelApi30()
                return@schedule
            }
            captureAndAnalyzeApi30()
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        val now = System.currentTimeMillis()
        lastUiChangeTime = now

        if (GuardPrefs.checkTimerExpiration(applicationContext)) {
            DeviceOwnerHelper.syncPolicies(applicationContext, force = true)
            LegacyScreenCaptureService.stopService(applicationContext)
            cancelApi30()
        }

        val isTransientOverlay = pkg == "com.android.systemui" ||
            pkg.contains("inputmethod", ignoreCase = true) ||
            pkg.contains("keyboard", ignoreCase = true) ||
            pkg.contains("honeyboard", ignoreCase = true)

        var packageSwitched = false
        if (!isTransientOverlay) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || currentForegroundPkg.isEmpty()) {
                if (pkg != currentForegroundPkg) {
                    currentForegroundPkg = pkg
                    packageSwitched = true
                }
            } else if (pkg != currentForegroundPkg && pkg !in ignoredPackages) {
                val activePkg = try { rootInActiveWindow?.packageName?.toString() } catch (_: Throwable) { null }
                val resolved = if (!activePkg.isNullOrEmpty() && activePkg != "com.android.systemui" &&
                    !activePkg.contains("inputmethod", ignoreCase = true)
                ) activePkg else pkg
                if (resolved != currentForegroundPkg) {
                    currentForegroundPkg = resolved
                    packageSwitched = true
                }
            }
        }

        if (packageSwitched) {
            hasLastSamples = false
            scanPhase = 0
            refreshCaptureState()
        }

        val guardActive = GuardPrefs.isLocked(this) || GuardPrefs.isAntiTamperEnabled(this)

        // ۱. محافظ حذف (PackageInstaller)
        if (guardActive && pkg in installerPackages) {
            val isWindowChange = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            if (isWindowChange || now - lastTamperContentCheckTime >= 80L) {
                lastTamperContentCheckTime = now
                val root = rootInActiveWindow ?: return
                val texts = ArrayList<String>(24)
                collectWindowTexts(root, 0, texts, 24)
                if (texts.any { t -> ourAppTokens.any { t.contains(it) } }) {
                    stepBackOneLevel("حذف سپر هوشمند غیرمجاز است 🔒")
                }
            }
            return
        }

        // ۲. محافظ تنظیمات (Settings)
        if (guardActive && pkg in settingsPackages) {
            if (GuardPrefs.isSettingsLocked(this)) {
                val remMs = GuardPrefs.getSettingsLockRemainingMillis(this)
                val mins = remMs / 60000
                val secs = (remMs / 1000) % 60
                showRedBlockedScreen(
                    "تنظیمات به دلیل تلاش مکرر برای دستکاری قفل است ($mins دقیقه و $secs ثانیه).",
                    needsCapture = false
                )
                return
            }

            val isWindowChange = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            if (isWindowChange || now - lastTamperContentCheckTime >= 80L) {
                lastTamperContentCheckTime = now
                handleSmartSettingsGuard(event)
            }
            return
        }

        // ۳. نمایش صفحه قرمز هنگام باز شدن برنامه‌های مسدودشده (فقط وقتی سیستم پایش روشن است و اسکن صفحه غیرفعال است)
        if (!isTransientOverlay &&
            pkg !in ignoredPackages &&
            pkg !in settingsPackages &&
            pkg !in installerPackages &&
            GuardPrefs.isMonitoringEnabled(applicationContext) &&
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
            !LegacyScreenCaptureService.isRunning &&
            shouldScanPackage(pkg)
        ) {
            showRedBlockedScreen(
                "پایش فعال است اما اسکن صفحه هنوز تایید نشده؛ به همین دلیل این برنامه مسدود شده است 🔒",
                needsCapture = true
            )
            return
        }

        // ۴. پیش‌فیلتر فوری آدرس‌ها و عبارات غیراخلاقی (بستن برنامه بدون نمایش صفحه قرمز)
        if (shouldScanPackage(pkg) && pkg !in settingsPackages && pkg !in installerPackages) {
            if (now - lastUrlCheckTime >= 350L) {
                lastUrlCheckTime = now
                val root = rootInActiveWindow
                if (root != null && containsAdultText(root, 0, intArrayOf(0))) {
                    closeAppSilently("عبارت یا آدرس نامناسب شناسایی و برنامه بسته شد.")
                }
            }
        }
    }

    private fun handleSmartSettingsGuard(event: AccessibilityEvent) {
        val now = System.currentTimeMillis()
        if (now - lastStepBackTime < 450L) return

        val className = event.className?.toString()?.lowercase() ?: ""
        val root = rootInActiveWindow ?: return

        val texts = ArrayList<String>(45)
        collectWindowTexts(root, 0, texts, 45)
        if (texts.isEmpty()) return

        val headerTexts = texts.take(4)
        val topTexts = texts.take(12)

        val isAppInfoScreen = headerTexts.any { t -> appInfoHeaderTokens.any { t.contains(it) } }
        val isOurAppInfo = isAppInfoScreen && topTexts.any { t -> ourAppTokens.any { t.contains(it) } }

        val isOurAppAccessibility = topTexts.any { t -> ourAppTokens.any { t.contains(it) } } &&
            (texts.any { t -> accControlTokens.any { t.contains(it) } } || className.contains("accessibility"))

        val isAccInstalledScreen = headerTexts.any { t -> accInstalledHeaderTokens.any { t.contains(it) } }

        val isDeviceAdminScreen = headerTexts.any { t -> deviceAdminHeaderTokens.any { t.contains(it) } } ||
            className.contains("deviceadmin") ||
            (topTexts.any { t -> ourAppTokens.any { t.contains(it) } } &&
                texts.any { t -> t.contains("deactivate") || t.contains("لغو فعال‌سازی") })

        val isSpecialAccessScreen = headerTexts.any { t -> specialAccessHeaderTokens.any { t.contains(it) } }

        val blockedHere = isOurAppInfo ||
            isOurAppAccessibility ||
            isAccInstalledScreen ||
            isDeviceAdminScreen ||
            isSpecialAccessScreen

        if (!blockedHere) return

        if (now - lastTamperStrikeTime > 25_000L) {
            tamperStrikeCount = 1
        } else {
            tamperStrikeCount++
        }
        lastTamperStrikeTime = now

        if (tamperStrikeCount >= 3) {
            tamperStrikeCount = 0
            GuardPrefs.lockSettingsFor5Minutes(applicationContext)
            showRedBlockedScreen(
                "تلاش مکرر برای دستکاری تنظیمات! بخش تنظیمات به مدت ۵ دقیقه قفل شد 🔒",
                needsCapture = false
            )
        } else {
            stepBackOneLevel("این بخش در حالت محافظت مسدود است 🔒")
        }
    }

    private fun collectWindowTexts(
        node: AccessibilityNodeInfo?,
        depth: Int,
        out: MutableList<String>,
        limit: Int
    ) {
        if (node == null || depth > 10 || out.size >= limit) return
        val t = node.text?.toString()?.trim()?.lowercase()
        if (!t.isNullOrEmpty()) out.add(t)
        val d = node.contentDescription?.toString()?.trim()?.lowercase()
        if (!d.isNullOrEmpty() && d != t) out.add(d)

        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= limit) return
            collectWindowTexts(node.getChild(i), depth + 1, out, limit)
        }
    }

    private fun stepBackOneLevel(toastMsg: String) {
        val now = System.currentTimeMillis()
        if (now - lastStepBackTime < 450L) return
        lastStepBackTime = now

        mainHandler.post {
            performGlobalAction(GLOBAL_ACTION_BACK)
            Toast.makeText(applicationContext, toastMsg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun containsAdultText(node: AccessibilityNodeInfo?, depth: Int, visited: IntArray): Boolean {
        if (node == null || depth > 7 || visited[0] > 35) return false
        visited[0]++

        val text = node.text?.toString()
        if (!text.isNullOrBlank() && text.length <= 250 && adultUrlOrWordRegex.containsMatchIn(text)) {
            return true
        }
        val count = node.childCount
        for (i in 0 until count) {
            if (containsAdultText(node.getChild(i), depth + 1, visited)) return true
        }
        return false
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

    private fun captureAndAnalyzeApi30() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

        if (!shouldScanScreen()) {
            cancelApi30()
            return
        }
        if (detector == null) {
            scheduleNextApi30(1500L)
            return
        }
        if (!pm.isInteractive || km.isKeyguardLocked) {
            scheduleNextApi30(10000L)
            return
        }

        if (!isProcessingFrame.compareAndSet(false, true)) {
            scheduleNextApi30(1200L)
            return
        }

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                inferenceExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        var rawHwBitmap: Bitmap? = null
                        var softBitmap: Bitmap? = null
                        var scaledScreen: Bitmap? = null
                        var square224: Bitmap? = null
                        val buffer = screenshot.hardwareBuffer
                        try {
                            rawHwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            if (rawHwBitmap != null) {
                                softBitmap = rawHwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                if (softBitmap != null) {
                                    val w = NsfwDetector.INPUT_SIZE
                                    val ratio = softBitmap.height.toFloat() / softBitmap.width.coerceAtLeast(1)
                                    val h = (w * ratio).toInt().coerceAtLeast(w)
                                    scaledScreen = Bitmap.createScaledBitmap(softBitmap, w, h, true)

                                    if (isBitmapDifferent(scaledScreen)) {
                                        scanPhase = 0
                                    }

                                    if (scanPhase < 3) {
                                        val maxY = (scaledScreen.height - w).coerceAtLeast(0)
                                        val cropY = when (scanPhase) {
                                            0 -> maxY / 2
                                            1 -> (maxY * 0.15f).toInt().coerceIn(0, maxY)
                                            else -> (maxY * 0.85f).toInt().coerceIn(0, maxY)
                                        }
                                        square224 = Bitmap.createBitmap(scaledScreen, 0, cropY, w, w)
                                        val strict = GuardPrefs.isStrictMode(applicationContext)
                                        val res = detector?.classifyCrop224(square224, strict)
                                        if (res != null && res.isNsfw) {
                                            scanPhase = 3
                                            closeAppSilently("محتوای نامناسب شناسایی و برنامه بسته شد.")
                                        } else {
                                            scanPhase = if (maxY == 0) 3 else scanPhase + 1
                                        }
                                    }
                                }
                            }
                        } catch (_: Throwable) {
                        } finally {
                            square224?.recycle()
                            scaledScreen?.recycle()
                            softBitmap?.recycle()
                            rawHwBitmap?.recycle()
                            buffer.close()
                            isProcessingFrame.set(false)
                            if (shouldScanScreen()) {
                                scheduleNextApi30(adaptiveDelay())
                            } else {
                                cancelApi30()
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        isProcessingFrame.set(false)
                        if (shouldScanScreen()) scheduleNextApi30(adaptiveDelay())
                    }
                }
            )
        } catch (_: Throwable) {
            isProcessingFrame.set(false)
            if (shouldScanScreen()) scheduleNextApi30(2000L)
        }
    }

    private fun adaptiveDelay(): Long {
        val idle = getIdleDurationMs()
        return when {
            idle < 4000L -> 1150L
            idle < 15000L -> 2500L
            else -> 5000L
        }
    }

    private fun stopMediaPlayback() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_STOP))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_STOP))

            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .build()
            am.requestAudioFocus(req)
        } catch (_: Throwable) {
        }
    }

    // بستن بی‌سروصدای برنامه هنگام شناسایی محتوای غیراخلاقی (بدون نمایش صفحه قرمز)
    private fun closeAppSilently(toastMessage: String) {
        val now = System.currentTimeMillis()
        if (now - lastSilentCloseTime < 2200L) return
        lastSilentCloseTime = now

        val blockedPkg = currentForegroundPkg

        mainHandler.post {
            stopMediaPlayback()
            performGlobalAction(GLOBAL_ACTION_BACK)

            mainHandler.postDelayed({
                performGlobalAction(GLOBAL_ACTION_HOME)
                if (blockedPkg.isNotEmpty() && blockedPkg != packageName) {
                    try {
                        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                        am.killBackgroundProcesses(blockedPkg)
                    } catch (_: Throwable) {}
                }
                Toast.makeText(applicationContext, toastMessage, Toast.LENGTH_SHORT).show()
            }, 140L)
        }
    }

    // نمایش صفحه قرمز فقط هنگام باز کردن برنامه مسدودشده یا قفل تنظیمات
    private fun showRedBlockedScreen(reason: String, needsCapture: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastRedScreenTime < 900L) return
        lastRedScreenTime = now

        mainHandler.post {
            performGlobalAction(GLOBAL_ACTION_HOME)
            val intent = Intent(this, BlockedActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("reason", reason)
                putExtra(BlockedActivity.EXTRA_NEEDS_CAPTURE, needsCapture)
            }
            startActivity(intent)
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        scheduler.shutdownNow()
        inferenceExecutor.execute { detector?.close() }
        inferenceExecutor.shutdown()
    }
}
