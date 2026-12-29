package com.sky.browser.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Legacy alarm/boot receiver: Check Update no longer runs in the
 * background (Xi, 2026-12-29). Any legacy alarm is cancelled here;
 * checks and notifications happen only when the app is opened.
 */
class UpdateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        UpdateSettings.init(context)
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                UpdateManager.scheduleCheckUpdate(context)
            }
            ACTION_CHECK_UPDATE -> {
                // Legacy periodic alarm from an older build: cancel it,
                // never check or notify from the background.
                UpdateManager.scheduleCheckUpdate(context)
            }
        }
    }

    companion object {
        const val ACTION_CHECK_UPDATE = "com.sky.browser.action.CHECK_UPDATE"
    }
}
