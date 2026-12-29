package com.sky.browser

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
 * Check Update (Xi, 2026-12-29): pref-key migration from the legacy
 * Auto Update / auto-check toggles. Check only; the user downloads
 * and installs manually, nothing installs in the background.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CheckUpdateUnitTest {

    @Test
    fun resolveCheckUpdate_newKeyWins() {
        assertFalse(
            UpdateSettings.resolveCheckUpdate(
                hasNew = true, newValue = false,
                hasLegacyAuto = true, legacyAutoValue = true,
                hasLegacy = true, legacyValue = true
            )
        )
        assertTrue(
            UpdateSettings.resolveCheckUpdate(
                hasNew = true, newValue = true,
                hasLegacyAuto = true, legacyAutoValue = false,
                hasLegacy = true, legacyValue = false
            )
        )
    }

    @Test
    fun resolveCheckUpdate_legacyAutoCarriesOver() {
        assertFalse(
            UpdateSettings.resolveCheckUpdate(
                hasNew = false, newValue = true,
                hasLegacyAuto = true, legacyAutoValue = false,
                hasLegacy = true, legacyValue = true
            )
        )
    }

    @Test
    fun resolveCheckUpdate_legacyCheckCarriesOver() {
        assertFalse(
            UpdateSettings.resolveCheckUpdate(
                hasNew = false, newValue = true,
                hasLegacy = true, legacyValue = false
            )
        )
    }

    @Test
    fun resolveCheckUpdate_defaultsOn() {
        assertTrue(
            UpdateSettings.resolveCheckUpdate(
                hasNew = false, newValue = false,
                hasLegacy = false, legacyValue = false
            )
        )
    }

    @Test
    fun defaultSource_followsInstalledBuild() {
        assertEquals(UpdateSource.BETA, UpdateSource.defaultFor("dev-67"))
        assertEquals(UpdateSource.STABLE, UpdateSource.defaultFor("1.1.39"))
    }
}
