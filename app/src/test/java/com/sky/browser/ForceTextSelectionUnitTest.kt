package com.sky.browser

import com.sky.browser.privacy.ForceTextSelection
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForceTextSelectionUnitTest {

    @Test
    fun profileDefaultAppliesWithoutOverrides() {
        assertTrue(ForceTextSelection.effective(true, emptyMap(), "example.com"))
        assertFalse(ForceTextSelection.effective(false, emptyMap(), "example.com"))
        assertTrue(ForceTextSelection.effective(true, emptyMap(), null))
    }

    @Test
    fun siteOverrideWinsInBothDirections() {
        assertTrue(
            ForceTextSelection.effective(
                false, mapOf("example.com" to true), "example.com"
            )
        )
        assertFalse(
            ForceTextSelection.effective(
                true, mapOf("example.com" to false), "example.com"
            )
        )
    }

    @Test
    fun overrideCoversSubdomainsAndWww() {
        val overrides = mapOf("example.com" to true)
        assertTrue(ForceTextSelection.effective(false, overrides, "m.example.com"))
        assertTrue(ForceTextSelection.effective(false, overrides, "www.example.com"))
        assertFalse(ForceTextSelection.effective(false, overrides, "notexample.com"))
        assertFalse(ForceTextSelection.effective(false, overrides, "example.org"))
    }

    @Test
    fun longestMatchingOverrideWins() {
        val overrides = mapOf("example.com" to true, "m.example.com" to false)
        assertFalse(ForceTextSelection.effective(false, overrides, "m.example.com"))
        assertTrue(ForceTextSelection.effective(false, overrides, "www.example.com"))
    }

    @Test
    fun scriptForcesSelectionAndNeutralizesBlockers() {
        val script = ForceTextSelection.script(
            false, mapOf("example.com" to true)
        )
        assertTrue(script.contains("user-select:text !important"))
        assertTrue(script.contains("-webkit-user-select:text !important"))
        for (event in listOf("copy", "cut", "contextmenu", "selectstart")) {
            assertTrue(event, script.contains("'$event'"))
        }
        assertTrue(script.contains("stopPropagation"))
        assertTrue(script.contains("\"example.com\":true"))
        assertFalse(ForceTextSelection.anyEnabled(false, mapOf("a.com" to false)))
        assertTrue(ForceTextSelection.anyEnabled(false, mapOf("a.com" to true)))
        assertTrue(ForceTextSelection.anyEnabled(true, emptyMap()))
    }
}
