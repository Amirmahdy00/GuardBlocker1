package com.guard.nsfwblocker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        DeviceOwnerHelper.syncPolicies(context, force = true)
    }
}
