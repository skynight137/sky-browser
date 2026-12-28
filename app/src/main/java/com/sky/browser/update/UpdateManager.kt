package com.sky.browser.update

import androidx.core.net.toUri
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Process
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.sky.browser.BuildConfig
import com.sky.browser.MainActivity
import com.sky.browser.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Auto Update engine (Xi, 2026-12-28): with Auto Update ON, a newer
 * build on the chosen source (stable = official Latest, beta = dev
 * prerelease) is checked for every 6 hours + on launch (1h throttle), then downloaded,
 * sha256-verified, and installed automatically. On Android 12+ the
 * install runs through a [PackageInstaller] session with
 * [PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED] (plus the
 * `UPDATE_PACKAGES_WITHOUT_USER_ACTION` permission), so a self-update
 * needs no prompt when the system allows it; when it does not, the
 * status receiver falls back to the system install prompt. If Sky may
 * not install packages yet, or the build carries no sha256 to verify,
 * nothing installs silently: the user is notified and the manual
 * Download & install path stays available. F-Droid builds: no-op.
 */
object UpdateManager {

    const val EXTRA_UPDATE_ACTION = "sky_update_action"

    private const val CHANNEL_ID = "sky_updates"
    private const val NOTIFICATION_ID = 8932
    private const val NOTIFICATION_ID_SUCCESS = 8933
    private const val NOTIFICATION_ID_PROMPT = 8934
    private const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
    private const val LAUNCH_CHECK_THROTTLE_MS = 60L * 60 * 1000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Single-flight guard for the download/install pipeline. */
    private val installInFlight = AtomicBoolean(false)

    sealed interface Status {
        data object Idle : Status
        data object Checking : Status
        data class UpToDate(val source: UpdateSource) : Status
        data class Available(val info: UpdateInfo) : Status
        data class Downloading(val percent: Int) : Status
        data object Installing : Status
        data class Failed(val message: String) : Status
    }

    /** How an automatically found update may proceed. */
    internal enum class AutoInstallDecision {
        /** Android 12+ PackageInstaller session, no user action. */
        INSTALL_SILENT,

        /** Pre-Android-12: download, then the system install prompt. */
        PROMPT_FALLBACK,

        /** Sky may not install packages yet; ask, never claim silent. */
        NEED_INSTALL_PERMISSION,

        /** No sha256 metadata to verify; manual install only. */
        MANUAL_UNVERIFIED
    }

    internal fun autoInstallDecision(
        sdkInt: Int,
        canInstall: Boolean,
        hasSha256: Boolean
    ): AutoInstallDecision = when {
        !hasSha256 -> AutoInstallDecision.MANUAL_UNVERIFIED
        !canInstall -> AutoInstallDecision.NEED_INSTALL_PERMISSION
        sdkInt >= Build.VERSION_CODES.S -> AutoInstallDecision.INSTALL_SILENT
        else -> AutoInstallDecision.PROMPT_FALLBACK
    }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** Init settings, restore any pending update, arm Auto Update. */
    fun init(context: Context) {
        if (BuildConfig.FDROID) return
        UpdateSettings.init(context)
        UpdateSettings.pending()?.let { pending ->
            val alreadyInstalled =
                (pending.versionCode > 0 &&
                    pending.versionCode <= BuildConfig.VERSION_CODE) ||
                    pending.versionName == BuildConfig.VERSION_NAME
            if (alreadyInstalled) {
                // Self-update landed (or a downgrade is no longer on
                // offer); the pending record is stale.
                UpdateSettings.clearPending()
            } else {
                _status.value = Status.Available(pending)
                // Resume an interrupted Auto Update: a pending newer
                // build installs on next launch without a manual tap.
                if (UpdateSettings.autoUpdate.value) {
                    startAutoInstall(context.applicationContext, pending)
                }
            }
        }
        scheduleAutoUpdate(context)
    }

    /**
     * Check the chosen source now. Manual checks from Settings report
     * through [status] and wait for the Download & install tap.
     * Periodic/on-launch checks pass [autoInstall] (Auto Update ON):
     * a newer build then downloads, verifies, and installs by itself,
     * notifying only when it cannot (permission missing, unverified
     * build, or a failure). [notify] alone posts the older
     * "update available, tap to install" notification.
     */
    fun checkNow(context: Context, notify: Boolean, autoInstall: Boolean = false) {
        if (BuildConfig.FDROID) return
        val app = context.applicationContext
        UpdateSettings.init(app)
        if (_status.value is Status.Checking ||
            _status.value is Status.Downloading ||
            _status.value is Status.Installing
        ) return
        _status.value = Status.Checking
        scope.launch {
            val source = UpdateSettings.source.value
            val candidate = runCatching { UpdateChecker.fetchLatest(source) }.getOrNull()
            UpdateSettings.recordCheck(System.currentTimeMillis())
            when {
                candidate == null -> {
                    _status.value = Status.Failed("Could not check for updates")
                }
                UpdateChecker.isNewer(
                    candidate, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME
                ) -> {
                    UpdateSettings.savePending(candidate)
                    _status.value = Status.Available(candidate)
                    when {
                        autoInstall && UpdateSettings.autoUpdate.value ->
                            startAutoInstall(app, candidate)
                        notify -> notifyUpdateAvailableOnce(app, candidate)
                    }
                }
                else -> {
                    UpdateSettings.clearPending()
                    _status.value = Status.UpToDate(source)
                }
            }
        }
    }

    /** Throttled Auto Update run on app launch, only when it is on. */
    fun autoUpdateOnLaunch(context: Context) {
        if (BuildConfig.FDROID) return
        UpdateSettings.init(context)
        if (!UpdateSettings.autoUpdate.value) return
        val sinceLast = System.currentTimeMillis() - UpdateSettings.lastCheckMs()
        if (sinceLast >= LAUNCH_CHECK_THROTTLE_MS) {
            checkNow(context, notify = true, autoInstall = true)
        }
    }

    /** Check right away after the toggle/source changes (Auto Update ON). */
    fun checkAfterSettingsChange(context: Context) {
        if (BuildConfig.FDROID) return
        UpdateSettings.init(context)
        scheduleAutoUpdate(context)
        if (UpdateSettings.autoUpdate.value) {
            checkNow(context, notify = true, autoInstall = true)
        }
    }

    /** 6-hour inexact alarm; receiver reschedules itself and after boot. */
    fun scheduleAutoUpdate(context: Context) {
        if (BuildConfig.FDROID) return
        UpdateSettings.init(context)
        val app = context.applicationContext
        val alarm = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending = PendingIntent.getBroadcast(
            app,
            0,
            Intent(app, UpdateReceiver::class.java)
                .setAction(UpdateReceiver.ACTION_AUTO_UPDATE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (!UpdateSettings.autoUpdate.value) {
            alarm.cancel(pending)
            return
        }
        alarm.setInexactRepeating(
            AlarmManager.RTC,
            System.currentTimeMillis() + CHECK_INTERVAL_MS,
            CHECK_INTERVAL_MS,
            pending
        )
    }

    /**
     * Manual path (Settings button / notification tap): download the
     * pending APK, verify sha256 when metadata provided it, then open
     * the system install prompt. If Sky may not install packages yet,
     * send the user to that system setting first.
     */
    fun downloadAndInstall(context: Context) {
        if (BuildConfig.FDROID) return
        val app = context.applicationContext
        UpdateSettings.init(app)
        val info = UpdateSettings.pending() ?: run {
            _status.value = Status.Failed("No update pending")
            return
        }
        downloadAndInstallInternal(app, info, auto = false, silent = false)
    }

    /** Auto Update found [info]: install it, or say honestly why not. */
    private fun startAutoInstall(app: Context, info: UpdateInfo) {
        when (
            autoInstallDecision(
                sdkInt = Build.VERSION.SDK_INT,
                canInstall = canInstallPackages(app),
                hasSha256 = info.sha256 != null
            )
        ) {
            AutoInstallDecision.MANUAL_UNVERIFIED -> {
                // No sha256 in the release metadata: never auto-install
                // an unverified APK. Notify; manual tap still works.
                _status.value = Status.Available(info)
                notifyUpdateAvailableOnce(app, info)
            }
            AutoInstallDecision.NEED_INSTALL_PERMISSION -> {
                _status.value = Status.Failed(
                    "Auto Update needs permission to install updates"
                )
                notifyInstallPermissionOnce(app, info)
            }
            AutoInstallDecision.INSTALL_SILENT ->
                downloadAndInstallInternal(app, info, auto = true, silent = true)
            AutoInstallDecision.PROMPT_FALLBACK ->
                downloadAndInstallInternal(app, info, auto = true, silent = false)
        }
    }

    private fun canInstallPackages(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    private fun downloadAndInstallInternal(
        app: Context,
        info: UpdateInfo,
        auto: Boolean,
        silent: Boolean
    ) {
        if (!installInFlight.compareAndSet(false, true)) return
        if (!canInstallPackages(app)) {
            installInFlight.set(false)
            _status.value = Status.Failed(
                "Allow Sky to install updates, then tap Download & install again"
            )
            if (auto) {
                notifyInstallPermissionOnce(app, info)
            } else {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${app.packageName}".toUri()
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { app.startActivity(settingsIntent) }
            }
            return
        }
        _status.value = Status.Downloading(0)
        scope.launch {
            val apk = runCatching { download(app, info) }.getOrNull()
            if (apk == null) {
                installInFlight.set(false)
                _status.value = Status.Failed("Download failed")
                if (auto) notifyInstallFailed(app, info, "Download failed")
                return@launch
            }
            if (info.sha256 != null && sha256Hex(apk) != info.sha256.lowercase()) {
                apk.delete()
                installInFlight.set(false)
                _status.value = Status.Failed("Downloaded APK failed sha256 check")
                if (auto) {
                    notifyInstallFailed(app, info, "Downloaded APK failed sha256 check")
                }
                return@launch
            }
            when {
                auto && silent -> {
                    _status.value = Status.Installing
                    val committed = runCatching { installSilently(app, apk) }
                        .getOrDefault(false)
                    if (!committed) {
                        // Session could not even start; keep the pending
                        // update for the manual path and say so.
                        installInFlight.set(false)
                        _status.value = Status.Failed("Update install failed to start")
                        notifyInstallFailed(app, info, "Update install failed to start")
                    }
                    // Committed: UpdateInstallReceiver reports the result
                    // (success / prompt fallback / failure) and releases
                    // installInFlight. A self-update may kill this
                    // process first; the new build clears the pending
                    // record in init().
                }
                auto -> {
                    // Pre-Android-12: no silent install; prompt when the
                    // app is in front, otherwise notify for a tap.
                    installInFlight.set(false)
                    _status.value = Status.Available(info)
                    if (isForeground(app)) {
                        withContext(Dispatchers.Main) { launchInstallPrompt(app, apk) }
                    } else {
                        notifyUpdateAvailableOnce(app, info)
                    }
                }
                else -> {
                    installInFlight.set(false)
                    _status.value = Status.Available(info)
                    withContext(Dispatchers.Main) { launchInstallPrompt(app, apk) }
                }
            }
        }
    }

    /**
     * Commit [apk] as a PackageInstaller session that asks for no user
     * action (Android 12+). The system still decides: if a silent
     * self-update is not allowed here, the status receiver gets
     * [PackageInstaller.STATUS_PENDING_USER_ACTION] and falls back to
     * the install prompt. Returns false when the session cannot start.
     */
    private fun installSilently(context: Context, apk: File): Boolean {
        val installer = context.packageManager.packageInstaller
        // Drop stale sessions of ours from an earlier interrupted run.
        runCatching {
            installer.mySessions
                .filter { it.appPackageName == context.packageName }
                .forEach { runCatching { installer.abandonSession(it.sessionId) } }
        }
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        ).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(
                    PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                )
            }
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("sky-update.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val statusIntent = Intent(context, UpdateInstallReceiver::class.java)
                .setAction(UpdateInstallReceiver.ACTION_INSTALL_STATUS)
            // FLAG_MUTABLE: the system fills in the status extras.
            val pending = PendingIntent.getBroadcast(
                context, sessionId, statusIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            session.commit(pending.intentSender)
        }
        return true
    }

    /**
     * PackageInstaller session result, delivered to
     * [UpdateInstallReceiver]: success clears the pending update,
     * pending-user-action falls back to the system install prompt
     * (launched directly in foreground, notification tap otherwise),
     * failure keeps the pending update for a manual retry.
     */
    fun onInstallStatus(context: Context, intent: Intent) {
        if (BuildConfig.FDROID) return
        val app = context.applicationContext
        UpdateSettings.init(app)
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE
        )
        val pending = UpdateSettings.pending()
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                installInFlight.set(false)
                val version = pending?.versionName ?: BuildConfig.VERSION_NAME
                UpdateSettings.clearPending()
                _status.value = Status.UpToDate(UpdateSettings.source.value)
                postNotification(
                    app, NOTIFICATION_ID_SUCCESS,
                    "Sky Browser updated",
                    "Now running $version.",
                    mainActivityPendingIntent(app, updateAction = false)
                )
            }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Silent install was not allowed; the session waits for
                // the user. Keep installInFlight until the final result.
                if (pending != null) _status.value = Status.Available(pending)
                val prompt = extractPromptIntent(intent)
                if (prompt == null) {
                    installInFlight.set(false)
                    _status.value = Status.Failed("Update install needs your confirmation")
                    if (pending != null) {
                        notifyInstallFailed(
                            app, pending, "Update install needs your confirmation"
                        )
                    }
                } else if (isForeground(app)) {
                    runCatching {
                        app.startActivity(
                            prompt.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }.onFailure { notifyInstallPrompt(app, prompt) }
                } else {
                    notifyInstallPrompt(app, prompt)
                }
            }
            else -> {
                installInFlight.set(false)
                val detail = intent.getStringExtra(
                    PackageInstaller.EXTRA_STATUS_MESSAGE
                )?.takeIf { it.isNotBlank() }
                val message = if (detail != null) {
                    "Update install failed: $detail"
                } else {
                    "Update install failed"
                }
                _status.value = Status.Failed(message)
                if (pending != null) notifyInstallFailed(app, pending, message)
            }
        }
    }

    private fun extractPromptIntent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }

    private fun isForeground(context: Context): Boolean {
        val manager =
            context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return false
        return manager.runningAppProcesses?.any {
            it.pid == Process.myPid() &&
                it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } == true
    }

    private fun download(context: Context, info: UpdateInfo): File? {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "Sky-Browser-${info.versionName}.apk")
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "SkyBrowser")
            }
            if (connection.responseCode !in 200..299) return null
            val total = connection.contentLengthLong
            var read = 0L
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        read += count
                        if (total > 0) {
                            _status.value =
                                Status.Downloading((read * 100 / total).toInt())
                        }
                    }
                }
            }
            if (target.length() > 0) target else null
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun launchInstallPrompt(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", apk
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { _status.value = Status.Failed("Could not open install prompt") }
    }

    private fun mainActivityPendingIntent(
        context: Context,
        updateAction: Boolean
    ): PendingIntent {
        val tapIntent = Intent(context, MainActivity::class.java).apply {
            if (updateAction) putExtra(EXTRA_UPDATE_ACTION, true)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context, NOTIFICATION_ID, tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun notifyUpdateAvailableOnce(context: Context, info: UpdateInfo) {
        if (UpdateSettings.lastNotifiedCode() == info.versionCode) return
        UpdateSettings.recordNotified(info.versionCode)
        val channelLabel = info.source.label.lowercase()
        postNotification(
            context, NOTIFICATION_ID,
            "Sky Browser update available",
            "${info.versionName} ($channelLabel) is ready. Tap to download & install.",
            mainActivityPendingIntent(context, updateAction = true)
        )
    }

    private fun notifyInstallPermissionOnce(context: Context, info: UpdateInfo) {
        if (UpdateSettings.lastNotifiedCode() == info.versionCode) return
        UpdateSettings.recordNotified(info.versionCode)
        val settingsIntent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            "package:${context.packageName}".toUri()
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(
            context, NOTIFICATION_ID, settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        postNotification(
            context, NOTIFICATION_ID,
            "Auto Update needs install permission",
            "Sky ${info.versionName} is ready, but Sky may not install " +
                "updates yet. Tap to allow it, then Auto Update can finish.",
            pending
        )
    }

    private fun notifyInstallFailed(context: Context, info: UpdateInfo, message: String) {
        postNotification(
            context, NOTIFICATION_ID,
            "Sky Browser update failed",
            "$message (${info.versionName}). Tap to try Download & install.",
            mainActivityPendingIntent(context, updateAction = true)
        )
    }

    private fun notifyInstallPrompt(context: Context, prompt: Intent) {
        val pending = PendingIntent.getActivity(
            context, NOTIFICATION_ID_PROMPT,
            prompt.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        postNotification(
            context, NOTIFICATION_ID_PROMPT,
            "Finish Sky Browser update",
            "Tap to confirm the install.",
            pending
        )
    }

    private fun postNotification(
        context: Context,
        id: Int,
        title: String,
        text: String,
        tap: PendingIntent
    ) {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Sky updates", NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = "New Sky Browser versions" }
            )
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(id, notification) }
    }
}
