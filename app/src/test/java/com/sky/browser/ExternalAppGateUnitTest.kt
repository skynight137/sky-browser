package com.sky.browser

import com.sky.browser.browser.ExternalAppGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalAppGateUnitTest {

    @Test
    fun externalSchemesAreExternal() {
        for (url in listOf(
            "tel:+62123", "mailto:a@b.c", "sms:123", "geo:0,0?q=x",
            "market://details?id=x", "intent://scan#Intent;scheme=zxing;end",
            "whatsapp://send?text=x", "bitcoin:abc"
        )) {
            assertTrue(url, ExternalAppGate.isExternalUrl(url))
        }
    }

    @Test
    fun webAndInternalSchemesStayInSky() {
        for (url in listOf(
            "https://example.com", "http://example.com", "about:blank",
            "data:text/html,hi", "blob:https://example.com/id",
            "file:///data/offline/page.mht", "javascript:void(0)", "sky://home"
        )) {
            assertFalse(url, ExternalAppGate.isExternalUrl(url))
        }
    }

    @Test
    fun malformedUrlsHaveNoScheme() {
        assertNull(ExternalAppGate.schemeOf("example.com/path"))
        assertNull(ExternalAppGate.schemeOf(""))
        assertNull(ExternalAppGate.schemeOf("://x"))
        assertFalse(ExternalAppGate.isExternalUrl("example.com"))
        assertEquals("tel", ExternalAppGate.schemeOf("TEL:+1"))
    }

    @Test
    fun enabledNeverPrompts() {
        assertFalse(ExternalAppGate.shouldPrompt(true, "tel:+1"))
        assertFalse(
            ExternalAppGate.shouldPrompt(
                true, "https://example.com", explicitExternalAction = true
            )
        )
    }

    @Test
    fun disabledHoldsExternalAndExplicitWebOpens() {
        assertTrue(ExternalAppGate.shouldPrompt(false, "tel:+1"))
        assertTrue(ExternalAppGate.shouldPrompt(false, "intent://x#Intent;end"))
        // Plain web navigation is never held.
        assertFalse(ExternalAppGate.shouldPrompt(false, "https://example.com"))
        // Context-menu "Open in external app" on a web link is held.
        assertTrue(
            ExternalAppGate.shouldPrompt(
                false, "https://example.com", explicitExternalAction = true
            )
        )
    }

    @Test
    fun labelsAreHuman() {
        assertEquals("phone link", ExternalAppGate.labelFor("tel:+1"))
        assertEquals("app intent link", ExternalAppGate.labelFor("intent://x"))
        assertEquals("whatsapp: link", ExternalAppGate.labelFor("whatsapp://x"))
    }
}
