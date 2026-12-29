package com.sky.browser

import com.sky.browser.data.ProfileBundle
import com.sky.browser.data.model.BrowserProfile
import com.sky.browser.data.model.Bookmark
import com.sky.browser.data.model.HistoryItem
import com.sky.browser.data.model.VisitedHost
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ProfileBundleUnitTest {

    @Test
    fun encryptDecryptRoundTripAndWrongPasswordFails() {
        val plain = """{"format":"sky-profile-bundle","secret":"cookie-value"}"""
            .toByteArray(Charsets.UTF_8)
        val bundle = ProfileBundle.encryptBundle(plain, "correct horse".toCharArray())
        // Zip container, payload not plaintext.
        assertEquals('P', bundle[0].toInt().toChar())
        assertEquals('K', bundle[1].toInt().toChar())
        assertFalse(bundle.toString(Charsets.ISO_8859_1).contains("cookie-value"))
        val restored = ProfileBundle.decryptBundle(bundle, "correct horse".toCharArray())
        assertEquals(plain.toString(Charsets.UTF_8), restored.toString(Charsets.UTF_8))
        try {
            ProfileBundle.decryptBundle(bundle, "wrong password".toCharArray())
            fail("wrong password must fail")
        } catch (e: ProfileBundle.BundleException) {
            assertTrue(e.message!!.contains("Wrong bundle password"))
        }
    }

    @Test
    fun shortPasswordRejected() {
        try {
            ProfileBundle.encryptBundle("{}".toByteArray(), "short".toCharArray())
            fail("short password must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("at least 8"))
        }
    }

    @Test
    fun hostCollectionAndCookieParsing() {
        assertEquals("example.com", ProfileBundle.hostOf("https://Example.COM/a?b=c"))
        assertEquals("172.17.0.1", ProfileBundle.hostOf("http://172.17.0.1:8899/x"))
        assertNull(ProfileBundle.hostOf("about:blank"))
        assertNull(ProfileBundle.hostOf("data:text/html,hi"))
        val hosts = ProfileBundle.collectHosts(
            listOf("https://a.example/x", "https://b.example/y", "about:blank"),
            listOf("C.Example", "a.example")
        )
        assertEquals(setOf("a.example", "b.example", "c.example"), hosts)
        assertEquals(
            listOf("session" to "abc=def", "theme" to "dark"),
            ProfileBundle.parseCookieHeader("session=abc=def; theme=dark; broken")
        )
        assertTrue(ProfileBundle.parseCookieHeader(null).isEmpty())
        assertTrue(ProfileBundle.parseCookieHeader("").isEmpty())
    }

    @Test
    fun mergeCookieHeadersSecureHeuristic() {
        val merged = ProfileBundle.mergeCookieHeaders(
            host = "example.com",
            httpsHeader = "plain=1; secure_only=2",
            httpHeader = "plain=1"
        )
        val byName = merged.associateBy { it.name }
        assertEquals(2, merged.size)
        assertFalse(byName.getValue("plain").secure)
        assertTrue(byName.getValue("secure_only").secure)
        assertTrue(
            ProfileBundle.mergeCookieHeaders("example.com", null, null).isEmpty()
        )
    }

    @Test
    fun buildAndParseProfileJsonRoundTrip() {
        val profile = BrowserProfile(
            id = "profile_src", displayName = "Work", iconName = "work",
            colorHex = "#FF0000", fingerprintSeed = 42L,
            proxyUrl = "socks5://127.0.0.1:1080",
            requireDeviceAuth = true, forceTextSelectionEnabled = true
        )
        val json = ProfileBundle.buildProfileJson(
            profile = profile,
            bookmarks = listOf(
                Bookmark(profileId = "profile_src", title = "Ex", url = "https://example.com")
            ),
            history = listOf(
                HistoryItem(profileId = "profile_src", url = "https://example.com/a", title = "A")
            ),
            tabs = emptyList(),
            shortcuts = emptyList(),
            siteExceptions = emptyList(),
            forceTextSelectionOverrides = emptyList(),
            visitedHosts = listOf(VisitedHost("profile_src", "example.com", visitCount = 5)),
            cookies = listOf(
                ProfileBundle.CookieEntry("example.com", true, "session", "s3cr3t")
            )
        )
        // Lock is never exported; seed + proxy travel inside the encryption.
        val exportedProfile = json.getJSONObject("profile")
        assertFalse(exportedProfile.has("requireDeviceAuth"))
        assertEquals(42L, exportedProfile.getLong("fingerprintSeed"))
        assertEquals("socks5://127.0.0.1:1080", exportedProfile.getString("proxyUrl"))

        val parsed = ProfileBundle.parseProfileJson(
            JSONObject(json.toString()), "profile_new"
        )
        assertEquals("Work", parsed.profile.getString("displayName"))
        assertEquals(1, parsed.bookmarks.size)
        assertEquals("profile_new", parsed.bookmarks[0].profileId)
        assertEquals(1, parsed.history.size)
        assertEquals(listOf("example.com"), parsed.visitedHosts.map { it.host })
        assertEquals(1, parsed.cookies.size)
        assertEquals("session", parsed.cookies[0].name)
        assertEquals("s3cr3t", parsed.cookies[0].value)
        assertTrue(parsed.cookies[0].secure)
    }

    @Test
    fun parseRejectsForeignFormat() {
        try {
            ProfileBundle.parseProfileJson(
                JSONObject("""{"format":"other","profile":{}}"""), "profile_new"
            )
            fail("foreign format must be rejected")
        } catch (e: ProfileBundle.BundleException) {
            assertTrue(e.message!!.contains("Not a Sky profile bundle"))
        }
    }

    @Test
    fun archiveRoundTripTwoProfilesWithCookies() {
        fun profileJson(name: String, cookie: String) = JSONObject()
            .put("format", ProfileBundle.FORMAT)
            .put("profile", JSONObject().put("displayName", name))
            .put("cookies", org.json.JSONArray().put(
                JSONObject().put("host", "example.com")
                    .put("name", "session").put("value", cookie)
            ))
        val archive = ProfileBundle.buildArchiveJson(
            listOf(profileJson("Alpha", "a-secret"), profileJson("Beta", "b-secret"))
        )
        val bytes = ProfileBundle.encryptArchive(archive, "archive-pass".toCharArray())
        assertTrue(ProfileBundle.isArchive(bytes))
        assertFalse(bytes.toString(Charsets.ISO_8859_1).contains("a-secret"))
        val restored = ProfileBundle.decryptArchive(bytes, "archive-pass".toCharArray())
        assertTrue(restored.optBoolean("cookiesIncluded"))
        val profiles = restored.getJSONArray("profiles")
        assertEquals(2, profiles.length())
        assertEquals("Alpha", profiles.getJSONObject(0)
            .getJSONObject("profile").getString("displayName"))
        assertEquals("b-secret", profiles.getJSONObject(1)
            .getJSONArray("cookies").getJSONObject(0).getString("value"))
        try {
            ProfileBundle.decryptArchive(bytes, "wrong password".toCharArray())
            fail("wrong password must fail")
        } catch (e: ProfileBundle.BundleException) {
            assertTrue(e.message!!.contains("Wrong bundle password"))
        }
    }
}
