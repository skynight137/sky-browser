package com.sky.browser.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * PackageInstaller session status for Auto Update installs. The
 * system delivers success, pending-user-action (silent install not
 * allowed here: fall back to the install prompt), or failure;
 * [UpdateManager.onInstallStatus] handles each honestly.
 */
class UpdateInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == ACTION_INSTALL_STATUS) {
            UpdateManager.onInstallStatus(context, intent)
        }
    }

    companion object {
        const val ACTION_INSTALL_STATUS =
            "com.sky.browser.action.UPDATE_INSTALL_STATUS"
    }
}
