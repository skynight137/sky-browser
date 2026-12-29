package com.sky.browser.update

import androidx.core.net.toUri
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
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
 * Check Update engine (Xi, 2026-12-29): with Check Update ON, Sky
 * checks the chosen source (stable = official Latest, beta = dev
 * prerelease) only when the app is opened (1h throttle) and notifies
 * once per new version, naming version and channel. No background
 * periodic check, so notifications never arrive out of nowhere.
 * Nothing
 * downloads or installs in the background: the user taps the
 * notification (or Settings > Download & install), the APK downloads
 * with sha256 verification, and the normal Android install prompt
 * opens for the user to confirm. F-Droid builds: no-op.
 */
object UpdateManager {

    const val EXTRA_UPDATE_ACTION = "sky_update_action"

    private const val CHANNEL_ID = "sky_updates"
    private const val NOTIFICATION_ID = 8932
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
        data class Failed(val message: String) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** Init settings, restore any pending update, arm Check Update. */
    fun init(context: Context) {
        if (BuildConfig.FDROID) return
        UpdateSettings.init(context)
        UpdateSettings.pending()?.let { pending ->
            val alreadyInstalled =
                (pending.versionCode > 0 &&
                    pending.versionCode <= BuildConfig.VERSION_CODE) ||
                    pending.versionName == BuildConfig.VERSION_NAME
            if (alreadyInstalled) {
                // Update landed (or a downgrade is no longer on
                // offer); the pending record is stale.
                UpdateSettings.clearPending()
            } else {
                _status.value = Status.Available(pending)
            }
        }
        scheduleCheckUpdate(context)
    }

    /**
     * Check the chosen source now. A newer build is saved as pending
     * and, when [notify], announced with a notification naming the
     * version and channel; tapping it starts the manual download.
     */
    fun checkNow(context: Context, notify: Boolean) {
        if (BuildConfig.FDROID) return
        val app = context.applicationContext
        UpdateSettings.init(app)
        if (_status.value is Status.Checking ||
            _status.value is Status.Downloading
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
                    if (notify) notifyUpdateAvailableOnce(app, candidate)
                }
                else -> {
                    UpdateSettings.clearPending()
                    _status.value = Status.UpToDate(source)
                }
            }
        }
    }

    /** Throttled Check Update run on app launch, only when it is on. */
    fun checkUpdateOnLaunch(context: Context) {
        if (BuildConfig.FDROID) return
        UpdateSettings.init(context)
        if (!UpdateSettings.checkUpdate.value) return
        val sinceLast = System.currentTimeMillis() - UpdateSettings.lastCheckMs()
        if (sinceLast >= LAUNCH_CHECK_THROTTLE_MS) {
            checkNow(context, notify = true)
        }
    }

    /** Check right away after the toggle/source changes (Check Update ON). */
    fun checkAfterSettingsChange(context: Context) {
        if (BuildConfig.FDROID) return
        UpdateSettings.init(context)
        scheduleCheckUpdate(context)
        if (UpdateSettings.checkUpdate.value) {
            checkNow(context, notify = true)
        }
    }

    /**
     * No background periodic check (Xi, 2026-12-29): notifications
     * only trigger when the app is opened. This cancels any legacy
     * alarm armed by the old Auto Update build.
     */
    fun scheduleCheckUpdate(context: Context) {
        val app = context.applicationContext
        val alarm = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        // Same PendingIntent identity the old build armed; cancelling
        // by identity removes the legacy repeating alarm. E2e on
        // dev-71 showed FLAG_NO_CREATE left it armed.
        val legacy = PendingIntent.getBroadcast(
            app, 0,
            Intent(app, UpdateReceiver::class.java)
                .setAction("com.sky.browser.action.AUTO_UPDATE"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarm.cancel(legacy)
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
        downloadAndInstallInternal(app, info)
    }

    private fun canInstallPackages(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    private fun downloadAndInstallInternal(app: Context, info: UpdateInfo) {
        if (!installInFlight.compareAndSet(false, true)) return
        if (!canInstallPackages(app)) {
            installInFlight.set(false)
            _status.value = Status.Failed(
                "Allow Sky to install updates, then tap Download & install again"
            )
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                "package:${app.packageName}".toUri()
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { app.startActivity(settingsIntent) }
            return
        }
        _status.value = Status.Downloading(0)
        scope.launch {
            val apk = runCatching { download(app, info) }.getOrNull()
            if (apk == null) {
                installInFlight.set(false)
                _status.value = Status.Failed("Download failed")
                return@launch
            }
            if (info.sha256 != null && sha256Hex(apk) != info.sha256.lowercase()) {
                apk.delete()
                installInFlight.set(false)
                _status.value = Status.Failed("Downloaded APK failed sha256 check")
                return@launch
            }
            installInFlight.set(false)
            _status.value = Status.Available(info)
            withContext(Dispatchers.Main) { launchInstallPrompt(app, apk) }
        }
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
        val channelLabel = info.source.label.lowercase()
        val posted = postNotification(
            context, NOTIFICATION_ID,
            "Sky Browser update available",
            "${info.versionName} ($channelLabel) is ready. Tap to download & install.",
            mainActivityPendingIntent(context, updateAction = true)
        )
        // Only mark notified when it actually posted: without the
        // notification permission the next app open must retry, not
        // silently swallow this version forever (e2e dev-71).
        if (posted) UpdateSettings.recordNotified(info.versionCode)
    }

    private fun postNotification(
        context: Context,
        id: Int,
        title: String,
        text: String,
        tap: PendingIntent
    ): Boolean {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return false
        if (!androidx.core.app.NotificationManagerCompat.from(context)
                .areNotificationsEnabled()
        ) return false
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
        return runCatching { manager.notify(id, notification) }.isSuccess
    }
}
