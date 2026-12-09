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

    private var lastTriggerTime = 0L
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

    // فقط برنامه‌های کاملاً امن (فایل‌منیجر و فروشگاه حذف شدند)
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

    private val protectedSettingsPackages = setOf(
        "com.android.settings",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.miui.securitycenter",
        "com.miui.packageinstaller",
        "com.samsung.android.lool",
        "com.samsung.android.packageinstaller",
        "com.oplus.appdetail",
        "com.huawei.systemmanager"
    )

    private val ourAppTokens = listOf("guardblocker", "سپر هوشمند", "com.guard.nsfwblocker")

    private val appDetailActionTokens = listOf(
        "uninstall", "حذف نصب", "force stop", "توقف اجباری",
        "app info", "اطلاعات برنامه", "clear data", "پاک کردن داده‌ها",
        "disable", "غیرفعال", "restricted settings", "تنظیمات محدودشده",
        "پاک کردن حافظه"
    )

    private val accSubpageTitleTokens = listOf(
        "accessibility", "دسترس‌پذیری", "دسترسی‌پذیری",
        "installed services", "installed apps", "سرویس‌های نصب‌شده", "برنامه‌های نصب‌شده",
        "downloaded apps", "برنامه‌های دانلودشده"
    )

    private val accServiceControlTokens = listOf(
        "use service", "استفاده از سرویس", "accessibility shortcut", "میانبر"
    )

    private val deviceAdminTokens = listOf(
        "device admin", "device administrators", "سرپرست دستگاه",
        "برنامه‌های سرپرست دستگاه", "ادمین دستگاه",
        "deactivate", "لغو فعال‌سازی", "غیرفعال کردن"
    )

    private val specialAccessTitleTokens = listOf(
        "special access", "special app access", "دسترسی ویژه", "دسترسی‌های ویژه"
    )

    private val dangerousSubpageTitleTokens = listOf(
        "developer options", "گزینه‌های برنامه‌نویس",
        "factory data reset", "بازنشانی به تنظیمات کارخانه"
    )

    private val adultUrlOrWordRegex = Regex(
        "\\b(pornhub|xvideos|xnxx|xhamster|redtube|youporn|brazzers|chaturbate|nhentai|rule34|spankbang|eporner|youjizz|tube8|beeg|tnaflix|txxx|bongacams|stripchat|cam4|hentaihaven)\\b|porn\\.com|sex\\.com",
        RegexOption.IGNORE_CASE
    )

    fun getIdleDurationMs(): Long = System.currentTimeMillis() - lastUiChangeTime

    fun refreshCaptureState() {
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

    fun shouldScanScreen(): Boolean {
        if (!GuardPrefs.isMonitoringEnabled(applicationContext)) return false

        var pkg = currentForegroundPkg
        if (pkg.isEmpty()) {
            pkg = try { rootInActiveWindow?.packageName?.toString() ?: "" } catch (_: Throwable) { "" }
        }
        if (pkg.isEmpty()) return false
        if (pkg in ignoredPackages || pkg in launcherPackages) return false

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

    fun triggerBlockFromExternal(reason: String) {
        blockAndRedirect(reason)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        launcherPackages = try { AppClassifier.getLauncherPackages(packageManager) } catch (_: Throwable) { emptySet() }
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
            LegacyScreenCaptureService.instance?.setCaptureActive(shouldScanScreen())
            scheduler.scheduleWithFixedDelay(
                { DeviceOwnerHelper.syncPolicies(applicationContext) },
                5000L,
                15000L,
                TimeUnit.MILLISECONDS
            )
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
            DeviceOwnerHelper.syncPolicies(applicationContext)
            captureAndAnalyzeApi30()
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        val now = System.currentTimeMillis()
        lastUiChangeTime = now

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
                if (!activePkg.isNullOrEmpty() && activePkg != "com.android.systemui" &&
                    !activePkg.contains("inputmethod", ignoreCase = true) && activePkg != currentForegroundPkg
                ) {
                    currentForegroundPkg = activePkg
                    packageSwitched = true
                }
            }
        }

        if (packageSwitched) {
            hasLastSamples = false
            scanPhase = 0
            refreshCaptureState()
        }

        // ۱. بررسی هوشمند ضدتغییر و قفل ۵ دقیقه‌ای تنظیمات
        val guardActive = GuardPrefs.isLocked(this) || GuardPrefs.isAntiTamperEnabled(this)
        if (guardActive && pkg in protectedSettingsPackages) {
            // قفل ۵ دقیقه‌ای فعال است؟ فوراً کل تنظیمات را ببند
            if (GuardPrefs.isSettingsLocked(this)) {
                val remMs = GuardPrefs.getSettingsLockRemainingMillis(this)
                val mins = remMs / 60000
                val secs = (remMs / 1000) % 60
                blockAndRedirect("تنظیمات به دلیل تلاش برای دستکاری قفل است ($mins دقیقه و $secs ثانیه باقی‌مانده).")
                return
            }

            val isWindowChange = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            if (isWindowChange || now - lastTamperContentCheckTime >= 80L) {
                lastTamperContentCheckTime = now
                handleSmartSettingsGuard(event)
            }
            return
        }

        // ۲. پیش‌فیلتر فوری آدرس‌ها و عبارات غیراخلاقی
        if (shouldScanScreen() && pkg !in protectedSettingsPackages) {
            if (now - lastUrlCheckTime >= 350L) {
                lastUrlCheckTime = now
                val root = rootInActiveWindow
                if (root != null && containsAdultText(root, 0, intArrayOf(0))) {
                    blockAndRedirect("عبارت یا آدرس اینترنتی نامناسب مسدود شد.")
                }
            }
        }
    }

    private fun handleSmartSettingsGuard(event: AccessibilityEvent) {
        val className = event.className?.toString()?.lowercase() ?: ""
        val root = rootInActiveWindow ?: return

        val texts = ArrayList<String>(48)
        collectWindowTexts(root, 0, texts)
        if (texts.isEmpty()) return

        // ۵ متن اول معمولاً عنوان بالای صفحه (Header / Toolbar) هستند
        val headerTexts = texts.take(5)

        val hasOurApp = texts.any { t -> ourAppTokens.any { t.contains(it) } }
        val hasAppDetailAction = texts.any { t -> appDetailActionTokens.any { t.contains(it) } }
        val hasAccControl = texts.any { t -> accServiceControlTokens.any { t.contains(it) } }
        val isAccHeader = headerTexts.any { t -> accSubpageTitleTokens.any { t.contains(it) } } ||
            className.contains("accessibility")
        val isDeviceAdminScreen = headerTexts.any { t -> deviceAdminTokens.any { t.contains(it) } } ||
            className.contains("deviceadmin") ||
            (hasOurApp && texts.any { t -> deviceAdminTokens.any { t.contains(it) } })
        val isSpecialAccessScreen = headerTexts.any { t -> specialAccessTitleTokens.any { t.contains(it) } }
        val isDangerousSubpage = headerTexts.any { t -> dangerousSubpageTitleTokens.any { t.contains(it) } }

        // الف) کاربر دقیقاً وارد جزئیات / حذف / دسترس‌پذیری / ادمین خود سپر هوشمند شده است
        val isTargetingOurApp = hasOurApp && (hasAppDetailAction || hasAccControl || isAccHeader || isDeviceAdminScreen)

        // ب) کاربر وارد صفحه داخلی دسترسی‌های ویژه، سرویس‌های نصب‌شده، ادمین دستگاه یا تنظیمات توسعه‌دهنده شده است
        val isProtectedSubpage = isSpecialAccessScreen || isDeviceAdminScreen || isDangerousSubpage ||
            headerTexts.any { t ->
                t.contains("installed services") || t.contains("سرویس‌های نصب‌شده") ||
                    t.contains("downloaded apps") || t.contains("برنامه‌های دانلودشده")
            }

        if (!isTargetingOurApp && !isProtectedSubpage) {
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastTamperStrikeTime > 60_000L) {
            tamperStrikeCount = 1
        } else if (now - lastStepBackTime > 350L) {
            tamperStrikeCount++
        }
        lastTamperStrikeTime = now

        // اگر مستقیم وارد صفحه کنترل/حذف خود برنامه شده یا ۲ بار در ۶۰ ثانیه تکرار کند -> قفل ۵ دقیقه‌ای تنظیمات
        if (isTargetingOurApp || tamperStrikeCount >= 2) {
            tamperStrikeCount = 0
            GuardPrefs.lockSettingsFor5Minutes(applicationContext)
            mainHandler.post {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            blockAndRedirect("تلاش برای تغییر یا حذف سپر هوشمند! تنظیمات به مدت ۵ دقیقه قفل شد 🔒")
        } else {
            // فقط از صفحه دسترسی ویژه یک قدم برگرد بیرون (کل تنظیمات بسته نشود)
            stepBackOneLevel("این بخش در حالت محافظت مسدود است 🔒 (تکرار = قفل ۵ دقیقه‌ای)")
        }
    }

    private fun collectWindowTexts(node: AccessibilityNodeInfo?, depth: Int, out: MutableList<String>) {
        if (node == null || depth > 10 || out.size >= 50) return
        val t = node.text?.toString()?.trim()?.lowercase()
        if (!t.isNullOrEmpty()) out.add(t)
        val d = node.contentDescription?.toString()?.trim()?.lowercase()
        if (!d.isNullOrEmpty() && d != t) out.add(d)

        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= 50) return
            collectWindowTexts(node.getChild(i), depth + 1, out)
        }
    }

    private fun stepBackOneLevel(toastMsg: String) {
        val now = System.currentTimeMillis()
        if (now - lastStepBackTime < 350L) return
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
                                            blockAndRedirect("محتوای بزرگسال شناسایی و برنامه بسته شد.")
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

    private fun blockAndRedirect(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastTriggerTime < 2200L) return
        lastTriggerTime = now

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
                val intent = Intent(this, BlockedActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra("reason", reason)
                }
                startActivity(intent)
            }, 140L)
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
