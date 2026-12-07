package com.guard.nsfwblocker

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class GuardAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: GuardAccessibilityService? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val inferenceExecutor = Executors.newSingleThreadExecutor()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()

    private var detector: NsfwDetector? = null
    private val isProcessingFrame = AtomicBoolean(false)
    @Volatile
    private var currentForegroundPkg: String = ""
    @Volatile
    private var lastUiChangeTime = System.currentTimeMillis()
    @Volatile
    private var pkgChangedFlag = false

    private var lastTriggerTime = 0L
    private var lastTamperCheckTime = 0L
    private var lastUrlCheckTime = 0L
    private var lastInferTime = 0L
    private var suspectFrames = 0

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
        "com.android.contacts",
        "com.google.android.contacts",
        "com.android.calculator2",
        "com.google.android.calculator",
        "com.sec.android.app.popupcalculator",
        "com.miui.calculator",
        "com.android.deskclock",
        "com.google.android.deskclock",
        "com.sec.android.app.clockpackage",
        "com.android.calendar",
        "com.google.android.calendar"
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

    private val tamperKeywords = listOf(
        "guardblocker",
        "سپر هوشمند",
        "device admin",
        "device administrators",
        "ادمین دستگاه",
        "سرپرست دستگاه",
        "uninstall",
        "حذف نصب",
        "force stop",
        "توقف اجباری",
        "accessibility",
        "دسترس‌پذیری",
        "دسترسی‌پذیری",
        "developer options",
        "گزینه‌های برنامه‌نویس",
        "usb debugging",
        "اشکال‌زدایی usb",
        "factory data reset",
        "بازنشانی به تنظیمات کارخانه"
    )

    private val adultUrlOrWordRegex = Regex(
        "\\b(pornhub|xvideos|xnxx|xhamster|redtube|youporn|brazzers|chaturbate|nhentai|rule34|spankbang|eporner|youjizz|tube8|beeg|tnaflix|txxx|bongacams|stripchat|cam4|hentaihaven)\\b|porn\\.com|sex\\.com",
        RegexOption.IGNORE_CASE
    )

    fun getIdleDurationMs(): Long = System.currentTimeMillis() - lastUiChangeTime

    fun shouldScanScreen(): Boolean {
        val useWhitelist = GuardPrefs.isSmartWhitelist(applicationContext)
        try {
            val activeWindows = windows
            if (!activeWindows.isNullOrEmpty()) {
                for (win in activeWindows) {
                    if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        val pkg = win.root?.packageName?.toString() ?: continue
                        if (pkg !in ignoredPackages && (!useWhitelist || pkg !in safeSystemPackages)) {
                            return true
                        }
                    }
                }
                return false
            }
        } catch (_: Throwable) {
        }
        val pkg = currentForegroundPkg
        return pkg.isNotEmpty() && pkg !in ignoredPackages && (!useWhitelist || pkg !in safeSystemPackages)
    }

    fun triggerBlockFromExternal(reason: String) {
        blockAndRedirect(reason)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        DeviceOwnerHelper.syncPolicies(applicationContext, force = true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            inferenceExecutor.execute {
                if (detector == null) {
                    detector = NsfwDetector(applicationContext)
                }
            }
            scheduleNextApi30(2000L)
        } else {
            scheduler.scheduleWithFixedDelay(
                { DeviceOwnerHelper.syncPolicies(applicationContext) },
                3000L,
                5000L,
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun scheduleNextApi30(delayMs: Long) {
        if (instance == null || scheduler.isShutdown) return
        scheduler.schedule({
            DeviceOwnerHelper.syncPolicies(applicationContext)
            captureAndAnalyzeApi30()
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        val now = System.currentTimeMillis()
        lastUiChangeTime = now

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != currentForegroundPkg) {
            currentForegroundPkg = pkg
            pkgChangedFlag = true
            suspectFrames = 0
            detector?.resetFrameCache()
        }

        // ۱. محافظ ضدحذف و ضدتغییر تنظیمات
        val guardActive = GuardPrefs.isLocked(this) || GuardPrefs.isAntiTamperEnabled(this)
        if (guardActive && pkg in protectedSettingsPackages) {
            if (now - lastTamperCheckTime >= 250L) {
                lastTamperCheckTime = now
                val root = rootInActiveWindow
                if (root != null && containsKeyword(root, 0, 12)) {
                    blockAndRedirect("تلاش برای تغییر تنظیمات یا حذف سپر هوشمند مسدود شد.")
                    return
                }
            }
        }

        // ۲. پیش‌فیلتر فوری کلمات و دامنه‌های بزرگسال قبل از لود تصویر
        if (pkg !in ignoredPackages && pkg !in protectedSettingsPackages) {
            if (now - lastUrlCheckTime >= 350L) {
                lastUrlCheckTime = now
                val root = rootInActiveWindow
                if (root != null && containsAdultText(root, 0, intArrayOf(0))) {
                    blockAndRedirect("عبارت یا آدرس اینترنتی نامناسب مسدود شد.")
                }
            }
        }
    }

    private fun containsKeyword(node: AccessibilityNodeInfo?, depth: Int, maxDepth: Int): Boolean {
        if (node == null || depth > maxDepth) return false
        val text = node.text?.toString()?.lowercase()
        val desc = node.contentDescription?.toString()?.lowercase()

        for (kw in tamperKeywords) {
            if ((text != null && text.contains(kw)) || (desc != null && desc.contains(kw))) {
                return true
            }
        }
        val count = node.childCount
        for (i in 0 until count) {
            if (containsKeyword(node.getChild(i), depth + 1, maxDepth)) return true
        }
        return false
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

    private fun captureAndAnalyzeApi30() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

        if (detector == null || !pm.isInteractive || km.isKeyguardLocked || !shouldScanScreen()) {
            suspectFrames = 0
            scheduleNextApi30(3000L)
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
                        var nextDelay = adaptiveDelay()
                        var rawHwBitmap: Bitmap? = null
                        var softBitmap: Bitmap? = null
                        var scaledBitmap: Bitmap? = null
                        val buffer = screenshot.hardwareBuffer
                        try {
                            rawHwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            if (rawHwBitmap != null) {
                                softBitmap = rawHwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                if (softBitmap != null) {
                                    scaledBitmap = Bitmap.createScaledBitmap(
                                        softBitmap,
                                        NsfwDetector.INPUT_SIZE,
                                        NsfwDetector.INPUT_SIZE,
                                        true
                                    )
                                    val strict = GuardPrefs.isStrictMode(applicationContext)
                                    val now = System.currentTimeMillis()
                                    val force = pkgChangedFlag || suspectFrames > 0 || (now - lastInferTime > 8000L)
                                    pkgChangedFlag = false

                                    val res = detector?.classify(scaledBitmap, strict, force)
                                    if (res != null && !res.wasSkipped) {
                                        lastInferTime = now
                                        if (res.isHighConfidence) {
                                            suspectFrames = 0
                                            blockAndRedirect("محتوای بزرگسال شناسایی و برنامه بسته شد.")
                                        } else if (res.isNsfw) {
                                            suspectFrames++
                                            if (suspectFrames >= 2) {
                                                suspectFrames = 0
                                                blockAndRedirect("محتوای بزرگسال شناسایی و برنامه بسته شد.")
                                            } else {
                                                nextDelay = 350L
                                            }
                                        } else {
                                            suspectFrames = 0
                                        }
                                    }
                                }
                            }
                        } catch (_: Throwable) {
                        } finally {
                            scaledBitmap?.recycle()
                            softBitmap?.recycle()
                            rawHwBitmap?.recycle()
                            buffer.close()
                            isProcessingFrame.set(false)
                            scheduleNextApi30(nextDelay)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        isProcessingFrame.set(false)
                        scheduleNextApi30(adaptiveDelay())
                    }
                }
            )
        } catch (_: Throwable) {
            isProcessingFrame.set(false)
            scheduleNextApi30(2500L)
        }
    }

    private fun adaptiveDelay(): Long {
        val idle = getIdleDurationMs()
        return when {
            idle < 4000L -> 1200L
            idle < 15000L -> 3500L
            else -> 8000L
        }
    }

    private fun blockAndRedirect(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastTriggerTime < 2000L) return
        lastTriggerTime = now

        mainHandler.post {
            performGlobalAction(GLOBAL_ACTION_HOME)
            val intent = Intent(this, BlockedActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("reason", reason)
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
