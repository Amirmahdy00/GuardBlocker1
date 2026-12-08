package com.guard.nsfwblocker

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import java.util.concurrent.ConcurrentHashMap

object AppClassifier {

    private val newRiskCache = ConcurrentHashMap<String, Boolean>()

    private val riskyKeywords = listOf(
        "telegram", "instagram", "whatsapp", "rubika", "eitaa", "soroush", "bale",
        "shad", "tiktok", "musically", "twitter", "reddit", "snapchat", "discord",
        "youtube", "twitch", "pinterest", "tumblr", "vkontakte", "browser", "chrome",
        "firefox", "opera", "brave", "duckduckgo", "kiwi", "ucmobile", "yandex",
        "vivaldi", "emmx", "sbrowser", "torproject", "dailymotion", "vimeo",
        "aparat", "namasha", "tamasha", "tinder", "bumble", "badoo", "onlyfans",
        "plus.messenger", "telegraph"
    )

    private val safeKeywords = listOf(
        "bank", "mellat", "melli", "tejarat", "saderat", "sepah", "parsian",
        "pasargad", "blubank", "calculator", "deskclock", "clockpackage",
        "calendar", "contacts", "dialer", "incallui", "camera", "inputmethod",
        "keyboard", "gboard", "swiftkey", "honeyboard", "snapp", "tapsi",
        "divar", "digikala", "launcher", "myfiles", "documentsui", "notes"
    )

    fun getBrowserPackages(pm: PackageManager): Set<String> {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.example.com"))
        val resolved = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        return resolved.mapNotNull { it.activityInfo?.packageName }.toSet()
    }

    fun getLauncherPackages(pm: PackageManager): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
        }
        val resolved = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        return resolved.mapNotNull { it.activityInfo?.packageName }.toSet()
    }

    fun isRiskyPackage(
        context: Context,
        appInfo: ApplicationInfo,
        browserPkgs: Set<String>
    ): Boolean {
        val pkg = appInfo.packageName.lowercase()
        if (pkg == context.packageName.lowercase() || pkg == "com.android.systemui") return false
        if (safeKeywords.any { pkg.contains(it) }) return false
        if (appInfo.packageName in browserPkgs) return true
        if (riskyKeywords.any { pkg.contains(it) }) return true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            when (appInfo.category) {
                ApplicationInfo.CATEGORY_SOCIAL,
                ApplicationInfo.CATEGORY_VIDEO,
                ApplicationInfo.CATEGORY_NEWS -> return true
            }
        }
        return false
    }

    fun isNewlyInstalledRiskyApp(context: Context, packageName: String, listSavedAt: Long): Boolean {
        if (listSavedAt <= 0L) return false
        newRiskCache[packageName]?.let { return it }

        val result = try {
            val pm = context.packageManager
            val pkgInfo = pm.getPackageInfo(packageName, 0)
            // فقط اگر واقعاً بعد از ذخیره لیست نصب شده باشد بررسی می‌شود
            if (pkgInfo.firstInstallTime <= listSavedAt) {
                false
            } else {
                val appInfo = pkgInfo.applicationInfo ?: pm.getApplicationInfo(packageName, 0)
                val browsers = getBrowserPackages(pm)
                isRiskyPackage(context, appInfo, browsers)
            }
        } catch (_: Throwable) {
            false
        }
        newRiskCache[packageName] = result
        return result
    }

    fun clearCache() {
        newRiskCache.clear()
    }
}
