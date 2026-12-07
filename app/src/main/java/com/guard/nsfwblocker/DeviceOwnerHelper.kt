package com.guard.nsfwblocker

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.UserManager

object DeviceOwnerHelper {

    private var lastAppliedLockState: Boolean? = null

    fun isDeviceOwner(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        return dpm.isDeviceOwnerApp(context.packageName)
    }

    fun getAdbCommand(context: Context): String {
        return "adb shell dpm set-device-owner ${context.packageName}/${GuardDeviceAdminReceiver::class.java.name}"
    }

    fun syncPolicies(context: Context, force: Boolean = false) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(context.packageName)) return

        val shouldLock = GuardPrefs.isLocked(context) || GuardPrefs.isAntiTamperEnabled(context)
        if (!force && lastAppliedLockState == shouldLock) return
        lastAppliedLockState = shouldLock

        val admin = ComponentName(context, GuardDeviceAdminReceiver::class.java)

        try {
            dpm.setUninstallBlocked(admin, context.packageName, shouldLock)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val blockedPkgs = if (shouldLock) listOf(context.packageName) else emptyList()
                dpm.setUserControlDisabledPackages(admin, blockedPkgs)
            }

            if (shouldLock) {
                dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
                dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
                dpm.addUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
            } else {
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
            }
        } catch (_: Throwable) {
        }
    }
}
