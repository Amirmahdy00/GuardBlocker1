package com.guard.nsfwblocker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        DeviceOwnerHelper.syncPolicies(context, force = true)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
            GuardPrefs.isMonitoringEnabled(context) &&
            !LegacyScreenCaptureService.isRunning
        ) {
            showRestartCaptureNotification(context)
        }
    }

    private fun showRestartCaptureNotification(context: Context) {
        val channelId = "guard_boot_channel"
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "یادآوری راه‌اندازی پس از ریستارت",
                NotificationManager.IMPORTANCE_HIGH
            )
            nm.createNotificationChannel(ch)
        }

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_AUTO_CAPTURE, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val pi = PendingIntent.getActivity(
            context,
            202,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("سپر هوشمند: نیاز به تایید اسکن صفحه")
            .setContentText("پس از ریستارت، برای باز شدن برنامه‌های تحت پایش اسکن صفحه را تایید کنید.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        nm.notify(202, notif)
    }
}
