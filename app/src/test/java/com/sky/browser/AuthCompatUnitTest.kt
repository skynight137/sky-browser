package com.sky.browser

import com.sky.browser.browser.FingerprintPreset
import com.sky.browser.browser.UserAgentIdentity
import com.sky.browser.privacy.AuthCompat
import com.sky.browser.privacy.FingerprintScriptGenerator
import com.sky.browser.ui.components.DocumentStartConfig
import com.sky.browser.ui.components.documentStartChangeRequiresReload
import com.sky.browser.ui.components.privacySignalHeaders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthCompatUnitTest {

    @Test
    fun authCompatHostsMatchExactAndSubdomainsOnly() {
        assertTrue(AuthCompat.isAuthCompatUrl("https://github.com/signup"))
        assertTrue(AuthCompat.isAuthCompatUrl("https://api.github.com/user"))
        assertTrue(AuthCompat.isAuthCompatUrl("https://accounts.google.com/signin"))
        assertTrue(AuthCompat.isAuthCompatUrl("https://login.microsoftonline.com/common"))
        assertTrue(AuthCompat.isAuthCompatUrl("https://appleid.apple.com/auth"))
        assertTrue(AuthCompat.isAuthCompatUrl("https://client-api.arkoselabs.com/fc"))
        assertTrue(AuthCompat.isAuthCompatUrl("https://geo.captcha-delivery.com/captcha"))
        assertTrue(AuthCompat.isAuthCompatUrl("https://www.github.com/signup"))
        // Lookalikes and parents of exact auth hosts must not match.
        assertFalse(AuthCompat.isAuthCompatUrl("https://github.com.evil.example/signup"))
        assertFalse(AuthCompat.isAuthCompatUrl("https://notgithub.com/signup"))
        assertFalse(AuthCompat.isAuthCompatUrl("https://google.com/search"))
        assertFalse(AuthCompat.isAuthCompatUrl("https://example.com/"))
        assertFalse(AuthCompat.isAuthCompatUrl(null))
        assertFalse(AuthCompat.isAuthCompatUrl("about:blank"))
    }

    @Test
    fun injectionScriptGuardsBeforeAnyGlobalOrOverride() {
        val script = FingerprintScriptGenerator.generateInjectionScript(
            preset = FingerprintPreset.DEFAULT,
            authCompatExceptions = true
        )
        val guardIndex = script.indexOf("captcha-delivery.com")
        val globalIndex = script.indexOf("__sky_fp_key")
        val canvasIndex = script.indexOf("HTMLCanvasElement.prototype.toDataURL =")
        assertTrue("guard present", guardIndex >= 0)
        assertTrue("guard before __sky_fp_key global", guardIndex < globalIndex)
        assertTrue("guard before canvas override", guardIndex < canvasIndex)

        val unguarded = FingerprintScriptGenerator.generateInjectionScript(
            preset = FingerprintPreset.DEFAULT,
            authCompatExceptions = false
        )
        assertFalse(unguarded.contains("captcha-delivery.com"))
    }

    @Test
    fun privacyAndCookieScriptsGuardBeforeGlobals() {
        val privacy = FingerprintScriptGenerator.generatePrivacySignalsScript(true)
        assertTrue(
            privacy.indexOf("github.com") < privacy.indexOf("__sky_gpc_active")
        )
        val cookie = FingerprintScriptGenerator.generateCookieBannerHiderScript(true)
        assertTrue(
            cookie.indexOf("github.com") <
                cookie.indexOf("__sky_cookie_guard_active")
        )
        assertFalse(
            FingerprintScriptGenerator.generatePrivacySignalsScript(false)
                .contains("github.com")
        )
    }

    @Test
    fun bridgeDeletionScriptCoversAllBridgeGlobals() {
        val script = AuthCompat.bridgeDeletionScript()
        for (name in listOf(
            "SkyMediaBridge", "SkyUserScriptBridge", "SkyBlobBridge", "__skyMcp"
        )) {
            assertTrue(name, script.contains(name))
        }
        assertTrue(AuthCompat.ORIGINS.contains("https://github.com"))
        assertTrue(AuthCompat.ORIGINS.contains("https://*.captcha-delivery.com"))
    }

    @Test
    fun presetUaChromeVersionDerivesFromWebView() {
        val defaultUa = "Mozilla/5.0 (Linux; Android 12; Redmi Note 9 Pro) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.8154.107 " +
            "Mobile Safari/537.36"
        for (preset in FingerprintPreset.entries) {
            if (preset == FingerprintPreset.DEFAULT) continue
            val identity = UserAgentIdentity.derive(preset, null, defaultUa)
            assertTrue(
                "${preset.name} UA must carry engine Chrome major: ${identity.userAgent}",
                identity.userAgent.contains("Chrome/159.0.0.0")
            )
            assertEquals("159", identity.chromeMajor)
            assertEquals("159.0.0.0", identity.chromeFullVersion)
            assertFalse(identity.userAgent.contains("Chrome/131"))
        }
        // No engine UA known: template version is the fallback.
        val fallback = UserAgentIdentity.derive(
            FingerprintPreset.ANONYMOUS_STEALTH, null, null
        )
        assertTrue(fallback.userAgent.contains("Chrome/131"))
    }

    @Test
    fun privacySignalHeadersSkipAuthHosts() {
        assertTrue(privacySignalHeaders(true, "https://example.com/").isNotEmpty())
        assertTrue(privacySignalHeaders(true, "https://github.com/signup").isEmpty())
        assertTrue(
            privacySignalHeaders(true, "https://geo.captcha-delivery.com/").isEmpty()
        )
        // Exceptions disabled by the user: headers return.
        assertTrue(
            privacySignalHeaders(true, "https://github.com/signup", false).isNotEmpty()
        )
        assertTrue(privacySignalHeaders(false, "https://example.com/").isEmpty())
    }

    @Test
    fun presetsNeverSpoofTimezone() {
        // Device timezone is presented as-is; a preset timezone that
        // contradicts the network location is a checker tell
        // (PixelScan/BrowserScan timezone mismatch, dev-49).
        for (preset in FingerprintPreset.entries) {
            val script = FingerprintScriptGenerator.generateInjectionScript(
                preset = preset,
                authCompatExceptions = true
            )
            assertFalse(preset.name, script.contains("DateTimeFormat"))
            assertFalse(preset.name, script.contains("getTimezoneOffset"))
            assertFalse(preset.name, script.contains("timeZone"))
        }
    }

    @Test
    fun bridgeHidingScriptCoversAllBridgesNonEnumerable() {
        val script = FingerprintScriptGenerator.generateBridgeHidingScript()
        for (name in listOf(
            "SkyMediaBridge", "SkyUserScriptBridge", "SkyBlobBridge", "__skyMcp"
        )) {
            assertTrue(name, script.contains(name))
        }
        assertTrue(script.contains("enumerable: false"))
    }

    @Test
    fun desktopPresetsNotSelectable() {
        assertFalse(
            FingerprintPreset.selectable.contains(FingerprintPreset.WINDOWS_DESKTOP)
        )
        assertFalse(
            FingerprintPreset.selectable.contains(FingerprintPreset.MAC_DESKTOP)
        )
        assertFalse(
            FingerprintPreset.selectable.contains(FingerprintPreset.LINUX_WORKSTATION)
        )
        assertTrue(FingerprintPreset.selectable.contains(FingerprintPreset.DEFAULT))
    }

    @Test
    fun antiFingerprintOffDropsPrivacyHeaders() {
        assertTrue(
            privacySignalHeaders(
                true, "https://example.com/",
                authCompatExceptions = true,
                antiFingerprintingEnabled = false
            ).isEmpty()
        )
    }

    @Test
    fun antiFingerprintToggleChangeRequiresReload() {
        val base = DocumentStartConfig(
            profileId = "p1",
            isPrivate = false,
            adBlockEnabled = true,
            backgroundPlayEnabled = true,
            sendPrivacySignals = true,
            hideCookieBanners = true,
            preset = FingerprintPreset.DEFAULT,
            customUserAgent = "",
            fingerprintSeed = 42L,
            webRtcProtectionEnabled = true,
            userScriptHash = null,
            isDesktopMode = false,
            whitelistedDomains = emptySet(),
            blockThirdPartyCookies = true
        )
        assertTrue(
            documentStartChangeRequiresReload(
                base,
                base.copy(antiFingerprintingEnabled = false),
                "https://example.com/"
            )
        )
        assertTrue(
            documentStartChangeRequiresReload(
                base,
                base.copy(authCompatExceptionsEnabled = false),
                "https://github.com/signup"
            )
        )
        assertFalse(
            documentStartChangeRequiresReload(base, base, "https://example.com/")
        )
    }

    @Test
    fun requestedWithHeaderStrippedFromReissuedHeaders() {
        val sanitized = com.sky.browser.privacy.RequestedWithHeader.sanitizedHeaders(
            mapOf(
                "X-Requested-With" to "com.sky.browser",
                "x-requested-with" to "com.sky.browser",
                "User-Agent" to "Mozilla/5.0 Chrome/159",
                "Accept" to "text/html",
                "Host" to "github.com",
                "Accept-Encoding" to "gzip, deflate, br"
            )
        )
        assertFalse(sanitized.keys.any { it.equals("X-Requested-With", true) })
        assertEquals("Mozilla/5.0 Chrome/159", sanitized["User-Agent"])
        assertEquals("text/html", sanitized["Accept"])
        assertFalse(sanitized.containsKey("Host"))
        assertFalse(sanitized.containsKey("Accept-Encoding"))
    }

    @Test
    fun reissueOnlySafeAuthCompatRequests() {
        val rwh = com.sky.browser.privacy.RequestedWithHeader
        assertTrue(rwh.shouldReissue("https://github.com/signup", "GET", null, true))
        assertTrue(rwh.shouldReissue("https://geo.captcha-delivery.com/x", "HEAD", null, true))
        // Bodies are not exposed to shouldInterceptRequest.
        assertFalse(rwh.shouldReissue("https://github.com/signup", "POST", null, true))
        // PixelScan checker is in scope alongside auth-compat hosts.
        assertTrue(rwh.shouldReissue("https://pixelscan.net/fingerprint-check", "GET", null, true))
        assertTrue(
            rwh.shouldReissue(
                "https://pixelscan.net/collect", "GET",
                mapOf("Sec-Fetch-Dest" to "empty"), true
            )
        )
        // Media/image/download destinations stay on Chromium.
        assertFalse(
            rwh.shouldReissue(
                "https://example.com/pic.png", "GET",
                mapOf("Sec-Fetch-Dest" to "image"), true
            )
        )
        assertFalse(rwh.shouldReissue("https://example.com/file.zip", "GET", null, true))
        assertFalse(rwh.shouldReissue("https://example.com/movie.mp4", "GET", null, true))
        // Range/media and websocket upgrades stay on Chromium.
        assertFalse(
            rwh.shouldReissue(
                "https://github.com/video", "GET", mapOf("Range" to "bytes=0-"), true
            )
        )
        assertFalse(
            rwh.shouldReissue(
                "https://github.com/ws", "GET", mapOf("Upgrade" to "websocket"), true
            )
        )
        // Auth-compat toggle off: no re-issue even on auth hosts.
        assertFalse(rwh.shouldReissue("https://github.com/signup", "GET", null, false))
        // Narrow scope: general hosts stay on Chromium untouched
        // (meta.com broke dev-65 when every host was re-issued).
        for (u in listOf(
            "https://meta.com/", "https://www.facebook.com/",
            "https://www.instagram.com/", "https://x.com/",
            "https://www.google.com/", "https://example.com/"
        )) {
            assertFalse(rwh.shouldReissue(u, "GET", null, true, isForMainFrame = true))
            assertFalse(
                rwh.shouldReissue(
                    u, "GET", mapOf("Sec-Fetch-Dest" to "empty"), true
                )
            )
        }
    }

    @Test
    fun redirectorSignedNavigationStaysOnChromium() {
        val rwh = com.sky.browser.privacy.RequestedWithHeader
        val meta = "https://l.meta.ai/?u=https%3A%2F%2Fgithub.com%2FBlack00Z%2FBlacks-BlackBox&h=abc123signature"
        // Main-frame signed redirector: never re-issued.
        assertFalse(rwh.shouldReissue(meta, "GET", null, true, isForMainFrame = true))
        assertFalse(
            rwh.shouldReissue(
                meta, "GET", mapOf("Sec-Fetch-Dest" to "document"), true,
                isForMainFrame = true
            )
        )
        // Iframe document navigation to a redirector also stays native.
        assertFalse(
            rwh.shouldReissue(
                "https://l.facebook.com/l.php?u=https%3A%2F%2Fexample.com&h=xyz98765",
                "GET", mapOf("Sec-Fetch-Dest" to "iframe"), true
            )
        )
        // Encoded-target / signed query on any host, main frame.
        assertFalse(
            rwh.shouldReissue(
                "https://example.com/out?u=https%3a%2f%2fexample.org%2fa",
                "GET", null, true, isForMainFrame = true
            )
        )
        assertFalse(
            rwh.shouldReissue(
                "https://cdn.example.com/file?sig=abcdef123456",
                "GET", null, true, isForMainFrame = true
            )
        )
        // Plain navigation and subresource stripping are unaffected.
        assertTrue(
            rwh.shouldReissue(
                "https://github.com/Black00Z/Blacks-BlackBox", "GET", null, true,
                isForMainFrame = true
            )
        )
        assertTrue(
            rwh.shouldReissue(
                "https://pixelscan.net/collect?h=abcdef123456", "GET",
                mapOf("Sec-Fetch-Dest" to "empty"), true
            )
        )
        assertTrue(rwh.isRedirectorOrSignedLink(meta))
        assertFalse(rwh.isRedirectorOrSignedLink("https://example.com/search?q=kotlin"))
    }

    @Test
    fun resolveLocationPreservesEncodedQueryBytes() {
        val rwh = com.sky.browser.privacy.RequestedWithHeader
        val base = "https://l.meta.ai/?u=https%3A%2F%2Fgithub.com%2Fa&h=sig123"
        assertEquals(
            "https://github.com/a?x=%2F%3A&h=sig123",
            rwh.resolveLocation(base, "https://github.com/a?x=%2F%3A&h=sig123")
        )
        assertEquals(
            "https://example.com/next?u=https%3A%2F%2Fx",
            rwh.resolveLocation(base, "//example.com/next?u=https%3A%2F%2Fx")
        )
        assertEquals(
            "https://l.meta.ai/confirm?u=https%3A%2F%2Fgithub.com",
            rwh.resolveLocation(base, "/confirm?u=https%3A%2F%2Fgithub.com")
        )
        assertEquals(
            "https://example.com/a/b?sig=abc%2Bdef",
            rwh.resolveLocation("https://example.com/a/start", "b?sig=abc%2Bdef")
        )
        // Fragments never go over HTTP.
        assertEquals(
            "https://example.com/a",
            rwh.resolveLocation(base, "https://example.com/a#section")
        )
    }

    @Test
    fun hopHeadersNeverForwardCookiesCrossHost() {
        val rwh = com.sky.browser.privacy.RequestedWithHeader
        val original = mapOf(
            "Cookie" to "datr=meta-cookie",
            "Referer" to "https://www.facebook.com/some/page",
            "Authorization" to "Bearer secret",
            "User-Agent" to "Mozilla/5.0 Chrome/159",
            "X-Requested-With" to "com.sky.browser"
        )
        // First hop: Chromium cookie kept, app identifier dropped.
        val first = rwh.hopHeaders(
            original, "https://l.meta.ai/?u=x", "https://l.meta.ai/?u=x", "jar=1"
        )
        assertEquals("datr=meta-cookie", first["Cookie"])
        assertFalse(first.keys.any { it.equals("X-Requested-With", true) })
        // Cross-host redirect: jar cookies for the new host only.
        val cross = rwh.hopHeaders(
            original, "https://l.meta.ai/?u=x", "https://github.com/a", "gh=2"
        )
        assertEquals("gh=2", cross["Cookie"])
        assertFalse(cross.containsKey("Authorization"))
        assertEquals("https://l.meta.ai/", cross["Referer"])
        // No jar cookie on the new host: no Cookie header at all.
        val crossNone = rwh.hopHeaders(
            original, "https://l.meta.ai/?u=x", "https://github.com/a", null
        )
        assertFalse(crossNone.keys.any { it.equals("Cookie", true) })
        // https -> http downgrade drops Referer.
        val down = rwh.hopHeaders(
            original, "https://example.com/a", "http://other.example/b", null
        )
        assertFalse(down.keys.any { it.equals("Referer", true) })
    }

    @Test
    fun responseHeadersDropWireEncodingFields() {
        val rwh = com.sky.browser.privacy.RequestedWithHeader
        val forwarded = rwh.responseHeadersToForward(
            mapOf(
                null to listOf("HTTP/1.1 200 OK"),
                "Content-Type" to listOf("text/html; charset=utf-8"),
                "Content-Encoding" to listOf("gzip"),
                "Content-Length" to listOf("1234"),
                "Set-Cookie" to listOf("a=b; Path=/"),
                "Transfer-Encoding" to listOf("chunked")
            )
        )
        assertEquals("text/html; charset=utf-8", forwarded["Content-Type"])
        assertFalse(forwarded.containsKey("Content-Encoding"))
        assertFalse(forwarded.containsKey("Content-Length"))
        assertFalse(forwarded.containsKey("Set-Cookie"))
        assertFalse(forwarded.containsKey("Transfer-Encoding"))
    }
}
