package com.sky.browser.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Periodic Auto Update run (daily inexact alarm) and boot reschedule.
 * Runs only when Auto Update is enabled; a newer build on the chosen
 * source is downloaded, verified, and installed by [UpdateManager].
 */
class UpdateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        UpdateSettings.init(context)
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                UpdateManager.scheduleAutoUpdate(context)
            }
            ACTION_AUTO_UPDATE -> {
                if (UpdateSettings.autoUpdate.value) {
                    UpdateManager.checkNow(context, notify = true, autoInstall = true)
                }
                // setInexactRepeating keeps firing; re-arm anyway so a
                // source/Auto Update change is reflected.
                UpdateManager.scheduleAutoUpdate(context)
            }
        }
    }

    companion object {
        const val ACTION_AUTO_UPDATE = "com.sky.browser.action.AUTO_UPDATE"
    }
}
