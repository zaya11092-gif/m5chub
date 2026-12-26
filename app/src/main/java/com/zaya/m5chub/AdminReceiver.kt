package com.zaya.m5chub

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.WorkManager
import androidx.work.PeriodicWorkRequestBuilder
import java.util.concurrent.TimeUnit

/**
 * Empty device admin receiver. Existing as a Device Owner lets the app install
 * its own updates SILENTLY (no confirmation dialog) via PackageInstaller —
 * the only Android-sanctioned way to do this for a non-system app.
 *
 * Provisioning (one-time, via adb):
 *   adb shell dpm set-device-owner com.zaya.m5chub/.AdminReceiver
 */
class AdminReceiver : android.app.admin.DeviceAdminReceiver() {
    companion object {
        fun isDeviceOwner(context: Context): Boolean =
            context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
                ?.isDeviceOwnerApp(context.packageName) == true

        /** Work schedule: device owners get fast retries; others keep the same loop. */
        fun reschedule(context: Context) {
            val wm = WorkManager.getInstance(context)
            val minutes = if (isDeviceOwner(context)) 15L else 30L
            wm.enqueueUniquePeriodicWork(
                "m5chub-update-retry",
                ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<UpdateWorker>(minutes, TimeUnit.MINUTES).build())
            wm.enqueueUniquePeriodicWork(
                "m5chub-update-check",
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<UpdateWorker>(1, TimeUnit.DAYS).build())
        }
    }
}
