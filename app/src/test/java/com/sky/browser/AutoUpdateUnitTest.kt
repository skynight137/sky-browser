package com.sky.browser

import com.sky.browser.update.UpdateManager
import com.sky.browser.update.UpdateSettings
import com.sky.browser.update.UpdateSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Auto Update (Xi, 2026-12-28): pref-key migration from the legacy
 * toggle and the install decision (silent Android 12+, prompt
 * fallback, permission ask, unverified manual-only).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutoUpdateUnitTest {

    @Test
    fun resolveAutoUpdate_newKeyWins() {
        assertFalse(
            UpdateSettings.resolveAutoUpdate(
                hasNew = true, newValue = false,
                hasLegacy = true, legacyValue = true
            )
        )
        assertTrue(
            UpdateSettings.resolveAutoUpdate(
                hasNew = true, newValue = true,
                hasLegacy = true, legacyValue = false
            )
        )
    }

    @Test
    fun resolveAutoUpdate_legacyCarriesOver() {
        assertFalse(
            UpdateSettings.resolveAutoUpdate(
                hasNew = false, newValue = true,
                hasLegacy = true, legacyValue = false
            )
        )
        assertTrue(
            UpdateSettings.resolveAutoUpdate(
                hasNew = false, newValue = false,
                hasLegacy = true, legacyValue = true
            )
        )
    }

    @Test
    fun resolveAutoUpdate_defaultsOn() {
        assertTrue(
            UpdateSettings.resolveAutoUpdate(
                hasNew = false, newValue = false,
                hasLegacy = false, legacyValue = false
            )
        )
    }

    @Test
    fun decision_android12Plus_installsSilent() {
        assertEquals(
            UpdateManager.AutoInstallDecision.INSTALL_SILENT,
            UpdateManager.autoInstallDecision(
                sdkInt = 31, canInstall = true, hasSha256 = true
            )
        )
        assertEquals(
            UpdateManager.AutoInstallDecision.INSTALL_SILENT,
            UpdateManager.autoInstallDecision(
                sdkInt = 36, canInstall = true, hasSha256 = true
            )
        )
    }

    @Test
    fun decision_preAndroid12_promptFallback() {
        assertEquals(
            UpdateManager.AutoInstallDecision.PROMPT_FALLBACK,
            UpdateManager.autoInstallDecision(
                sdkInt = 30, canInstall = true, hasSha256 = true
            )
        )
        assertEquals(
            UpdateManager.AutoInstallDecision.PROMPT_FALLBACK,
            UpdateManager.autoInstallDecision(
                sdkInt = 24, canInstall = true, hasSha256 = true
            )
        )
    }

    @Test
    fun decision_noInstallPermission_asksNeverSilent() {
        assertEquals(
            UpdateManager.AutoInstallDecision.NEED_INSTALL_PERMISSION,
            UpdateManager.autoInstallDecision(
                sdkInt = 36, canInstall = false, hasSha256 = true
            )
        )
    }

    @Test
    fun decision_noSha256_manualOnly() {
        assertEquals(
            UpdateManager.AutoInstallDecision.MANUAL_UNVERIFIED,
            UpdateManager.autoInstallDecision(
                sdkInt = 36, canInstall = true, hasSha256 = false
            )
        )
        // Unverified wins over missing permission: manual path covers both.
        assertEquals(
            UpdateManager.AutoInstallDecision.MANUAL_UNVERIFIED,
            UpdateManager.autoInstallDecision(
                sdkInt = 36, canInstall = false, hasSha256 = false
            )
        )
    }

    @Test
    fun defaultSource_followsInstalledBuild() {
        assertEquals(UpdateSource.BETA, UpdateSource.defaultFor("dev-67"))
        assertEquals(UpdateSource.STABLE, UpdateSource.defaultFor("1.1.39"))
    }
}