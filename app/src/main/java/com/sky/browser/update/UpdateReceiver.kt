package com.sky.browser.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Periodic Check Update run (6-hour inexact alarm) and boot
 * reschedule. Runs only when Check Update is enabled; a newer build
 * on the chosen source is announced by notification, and the user
 * downloads and installs it manually.
 */
class UpdateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        UpdateSettings.init(context)
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                UpdateManager.scheduleCheckUpdate(context)
            }
            ACTION_CHECK_UPDATE -> {
                if (UpdateSettings.checkUpdate.value) {
                    UpdateManager.checkNow(context, notify = true)
                }
                // setInexactRepeating keeps firing; re-arm anyway so a
                // source/Check Update change is reflected.
                UpdateManager.scheduleCheckUpdate(context)
            }
        }
    }

    companion object {
        const val ACTION_CHECK_UPDATE = "com.sky.browser.action.CHECK_UPDATE"
    }
}
