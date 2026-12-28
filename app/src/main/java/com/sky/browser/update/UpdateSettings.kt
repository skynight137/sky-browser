package com.sky.browser.update

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Update channel chosen in Settings. */
enum class UpdateSource(val id: String, val label: String) {
    STABLE("stable", "Stable"),
    BETA("beta", "Beta");

    companion object {
        fun fromId(id: String?): UpdateSource =
            entries.firstOrNull { it.id == id } ?: STABLE

        /**
         * Default channel follows the installed build: a dev/beta
         * install (versionName dev-N) tracks Beta, a stable install
         * tracks Stable. Without this a dev user silently checked
         * Stable (older Latest) forever and never self-updated.
         */
        fun defaultFor(installedVersionName: String): UpdateSource =
            if (installedVersionName.startsWith("dev")) BETA else STABLE
    }
}

/**
 * Auto Update preferences (Xi, 2026-12-26; renamed 2026-12-28): source
 * beta/stable plus the Auto Update toggle. Stable tracks the official
 * Latest release (published only when Xi says so, L-017); beta tracks
 * the rolling `dev` prerelease. Auto Update defaults ON and means the
 * full flow: periodic (AlarmManager, see [UpdateReceiver]) plus a
 * throttled on-launch check, then download, sha256 verify, and install
 * of a newer build from the selected source (see [UpdateManager]).
 */
object UpdateSettings {

    private const val PREFS = "auto_update"
    private const val KEY_SOURCE = "source"
    private const val KEY_AUTO_UPDATE = "auto_update"
    // Legacy pre-rename key; migrated to KEY_AUTO_UPDATE on init.
    private const val KEY_LEGACY_TOGGLE = "auto_check"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_LAST_NOTIFIED_CODE = "last_notified_code"
    private const val KEY_PENDING_URL = "pending_url"
    private const val KEY_PENDING_NAME = "pending_name"
    private const val KEY_PENDING_CODE = "pending_code"
    private const val KEY_PENDING_SHA256 = "pending_sha256"

    private val _source = MutableStateFlow(UpdateSource.STABLE)
    val source: StateFlow<UpdateSource> = _source.asStateFlow()

    private val _autoUpdate = MutableStateFlow(true)
    val autoUpdate: StateFlow<Boolean> = _autoUpdate.asStateFlow()

    @Volatile private var prefs: SharedPreferences? = null

    /**
     * Resolve the Auto Update toggle across the pref-key rename: the
     * new `auto_update` key wins when present, otherwise the legacy
     * `auto_check` value carries over, otherwise default ON.
     */
    internal fun resolveAutoUpdate(
        hasNew: Boolean,
        newValue: Boolean,
        hasLegacy: Boolean,
        legacyValue: Boolean
    ): Boolean = when {
        hasNew -> newValue
        hasLegacy -> legacyValue
        else -> true
    }

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        _source.value = p.getString(KEY_SOURCE, null)
            ?.let { UpdateSource.fromId(it) }
            ?: UpdateSource.defaultFor(com.sky.browser.BuildConfig.VERSION_NAME)
        val hasNew = p.contains(KEY_AUTO_UPDATE)
        val hasLegacy = p.contains(KEY_LEGACY_TOGGLE)
        _autoUpdate.value = resolveAutoUpdate(
            hasNew = hasNew,
            newValue = p.getBoolean(KEY_AUTO_UPDATE, true),
            hasLegacy = hasLegacy,
            legacyValue = p.getBoolean(KEY_LEGACY_TOGGLE, true)
        )
        if (hasLegacy) {
            // One-time migration: persist under the new key, drop the old.
            p.edit {
                putBoolean(KEY_AUTO_UPDATE, _autoUpdate.value)
                remove(KEY_LEGACY_TOGGLE)
            }
        }
    }

    private fun requirePrefs(): SharedPreferences =
        prefs ?: error("UpdateSettings.init not called")

    fun setSource(value: UpdateSource) {
        requirePrefs().edit { putString(KEY_SOURCE, value.id) }
        _source.value = value
        // A pending update from the other channel is no longer relevant.
        clearPending()
    }

    fun setAutoUpdate(value: Boolean) {
        requirePrefs().edit {
            putBoolean(KEY_AUTO_UPDATE, value)
            remove(KEY_LEGACY_TOGGLE)
        }
        _autoUpdate.value = value
    }

    fun lastCheckMs(): Long = requirePrefs().getLong(KEY_LAST_CHECK_MS, 0L)

    fun recordCheck(nowMs: Long) {
        requirePrefs().edit { putLong(KEY_LAST_CHECK_MS, nowMs) }
    }

    fun lastNotifiedCode(): Int = requirePrefs().getInt(KEY_LAST_NOTIFIED_CODE, 0)

    fun recordNotified(code: Int) {
        requirePrefs().edit { putInt(KEY_LAST_NOTIFIED_CODE, code) }
    }

    /** The newest update found, kept so the notification tap can act on it. */
    fun savePending(info: UpdateInfo) {
        requirePrefs().edit {
            putString(KEY_PENDING_URL, info.apkUrl)
            putString(KEY_PENDING_NAME, info.versionName)
            putInt(KEY_PENDING_CODE, info.versionCode)
            putString(KEY_PENDING_SHA256, info.sha256)
        }
    }

    fun pending(): UpdateInfo? {
        val p = requirePrefs()
        val url = p.getString(KEY_PENDING_URL, null) ?: return null
        val name = p.getString(KEY_PENDING_NAME, null) ?: return null
        return UpdateInfo(
            versionName = name,
            versionCode = p.getInt(KEY_PENDING_CODE, 0),
            apkUrl = url,
            sha256 = p.getString(KEY_PENDING_SHA256, null),
            source = _source.value
        )
    }

    fun clearPending() {
        requirePrefs().edit {
            remove(KEY_PENDING_URL)
            remove(KEY_PENDING_NAME)
            remove(KEY_PENDING_CODE)
            remove(KEY_PENDING_SHA256)
        }
    }
}
