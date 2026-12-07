package com.guard.nsfwblocker

import android.content.Context
import android.os.SystemClock

object GuardPrefs {
    private const val PREF_NAME = "guard_prefs"
    private const val KEY_LOCK_UNTIL = "lock_until"
    private const val KEY_LAST_WALL = "last_wall"
    private const val KEY_LAST_ELAPSED = "last_elapsed"
    private const val KEY_STRICT_MODE = "strict_mode"
    private const val KEY_ANTI_TAMPER = "anti_tamper"
    private const val KEY_SMART_WHITELIST = "smart_whitelist"
    private const val KEY_ENGINE_STATUS = "engine_status"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun isLocked(context: Context): Boolean {
        val p = prefs(context)
        var until = p.getLong(KEY_LOCK_UNTIL, 0L)
        if (until == 0L) return false

        val wallNow = System.currentTimeMillis()
        val elapsedNow = SystemClock.elapsedRealtime()
        val lastWall = p.getLong(KEY_LAST_WALL, wallNow)
        val lastElapsed = p.getLong(KEY_LAST_ELAPSED, elapsedNow)

        // ضدتقلب جلو بردن ساعت سیستم حتی بدون Device Owner
        if (elapsedNow >= lastElapsed) {
            val deltaMono = elapsedNow - lastElapsed
            val deltaWall = wallNow - lastWall
            if (deltaWall > deltaMono + 120_000L) {
                until += (deltaWall - deltaMono)
                p.edit().putLong(KEY_LOCK_UNTIL, until).apply()
            }
        }

        p.edit()
            .putLong(KEY_LAST_WALL, wallNow)
            .putLong(KEY_LAST_ELAPSED, elapsedNow)
            .apply()

        return wallNow < until
    }

    fun getLockRemainingMillis(context: Context): Long {
        if (!isLocked(context)) return 0L
        val until = prefs(context).getLong(KEY_LOCK_UNTIL, 0L)
        return (until - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    @Synchronized
    fun lockForDuration(context: Context, durationMillis: Long) {
        val wallNow = System.currentTimeMillis()
        val elapsedNow = SystemClock.elapsedRealtime()
        val newUntil = wallNow + durationMillis
        val currentUntil = prefs(context).getLong(KEY_LOCK_UNTIL, 0L)
        if (newUntil > currentUntil) {
            prefs(context).edit()
                .putLong(KEY_LOCK_UNTIL, newUntil)
                .putLong(KEY_LAST_WALL, wallNow)
                .putLong(KEY_LAST_ELAPSED, elapsedNow)
                .putBoolean(KEY_ANTI_TAMPER, true)
                .apply()
        }
    }

    fun isStrictMode(context: Context): Boolean =
        prefs(context).getBoolean(KEY_STRICT_MODE, false)

    fun setStrictMode(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_STRICT_MODE, enabled).apply()
    }

    fun isSmartWhitelist(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SMART_WHITELIST, true)

    fun setSmartWhitelist(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SMART_WHITELIST, enabled).apply()
    }

    fun getEngineStatus(context: Context): String =
        prefs(context).getString(KEY_ENGINE_STATUS, "موتور هوش مصنوعی: در انتظار راه‌اندازی")
            ?: "موتور هوش مصنوعی: در انتظار راه‌اندازی"

    fun setEngineStatus(context: Context, status: String) {
        prefs(context).edit().putString(KEY_ENGINE_STATUS, status).apply()
    }

    fun isAntiTamperEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ANTI_TAMPER, false)

    fun setAntiTamperEnabled(context: Context, enabled: Boolean) {
        if (isLocked(context) && !enabled) return
        prefs(context).edit().putBoolean(KEY_ANTI_TAMPER, enabled).apply()
    }
}
