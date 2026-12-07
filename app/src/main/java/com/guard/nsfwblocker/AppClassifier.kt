package com.guard.nsfwblocker

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import java.util.concurrent.ConcurrentHashMap

object AppClassifier {

    private val riskCache = ConcurrentHashMap<String, Boolean>()

    private val riskyKeywords = listOf(
        "telegram", "gram", "insta", "whatsapp", "rubika", "eitaa", "soroush", "bale",
        "shad", "tiktok", "musically", "twitter", "reddit", "snapchat", "discord",
        "youtube", "twitch", "pinterest", "tumblr", "vkontakte", "browser", "chrome",
        "firefox", "opera", "brave", "duckduckgo", "kiwi", "ucmobile", "yandex",
        "vivaldi", "emmx", "sbrowser", "torproject", "dailymotion", "vimeo",
        "aparat", "namasha", "tamasha", "tinder", "bumble", "badoo", "onlyfans",
        "gallery", "video", "player", "mxtech", "vlc"
    )

    private val safeKeywords = listOf(
        "bank", "mellat", "melli", "tejarat", "saderat", "sepah", "parsian",
        "pasargad", "blubank", "calculator", "deskclock", "clockpackage",
        "calendar", "contacts", "dialer", "incallui", "camera", "inputmethod",
        "keyboard", "gboard", "swiftkey", "snapp", "tapsi", "divar", "digikala"
    )

    fun getBrowserPackages(pm: PackageManager): Set<String> {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.example.com"))
        val resolved = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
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
                ApplicationInfo.CATEGORY_IMAGE,
                ApplicationInfo.CATEGORY_NEWS -> return true
            }
        }
        return false
    }

    fun isPackageRiskyCached(context: Context, packageName: String): Boolean {
        riskCache[packageName]?.let { return it }
        val risky = try {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            val browsers = getBrowserPackages(pm)
            isRiskyPackage(context, info, browsers)
        } catch (_: Throwable) {
            false
        }
        riskCache[packageName] = risky
        return risky
    }
}
