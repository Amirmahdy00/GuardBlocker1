package com.guard.nsfwblocker

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent

class GuardDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        DeviceOwnerHelper.syncPolicies(context, force = true)
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        return "حذف محافظ سپر هوشمند غیرمجاز است."
    }
}
