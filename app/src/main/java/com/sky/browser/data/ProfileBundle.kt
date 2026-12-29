package com.sky.browser.data

import android.webkit.CookieManager
import com.sky.browser.data.model.BrowserProfile
import com.sky.browser.data.model.BrowserTab
import com.sky.browser.data.model.Bookmark
import com.sky.browser.data.model.CustomShortcut
import com.sky.browser.data.model.HistoryItem
import com.sky.browser.data.model.SiteException
import com.sky.browser.data.model.SiteForceTextSelection
import com.sky.browser.data.model.VisitedHost
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * Password-encrypted profile bundle (`.skyprofile.zip`).
 *
 * The zip holds a plaintext `manifest.json` (format + KDF parameters)
 * and `profile.json.enc`: the profile JSON encrypted with AES-256-GCM,
 * key derived from the user password with PBKDF2-HmacSHA256. This is a
 * Sky bundle format — it is NOT WinZip-AES compatible, generic zip
 * tools cannot open the payload.
 *
 * Cookies: Android's CookieManager only exposes `name=value` pairs per
 * URL (HttpOnly included, attributes never). Export therefore queries
 * every known host (history + bookmarks + tabs + visited_hosts) over
 * https and http. Import restores host-only cookies with `Path=/` and
 * a synthesized one-year expiry; domain/path/expiry/HttpOnly/SameSite
 * attributes are not exposed by Android and cannot be restored.
 * Parent-domain cookies are duplicated per exported host.
 */
object ProfileBundle {
    const val FORMAT = "sky-profile-bundle"
    const val ARCHIVE_FORMAT = "sky-profiles-archive"
    const val VERSION = 1
    const val MIN_PASSWORD_LENGTH = 8
    private const val KDF_ITERATIONS = 310_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val COOKIE_MAX_AGE_SECONDS = 31_536_000L // 1 year

    class BundleException(message: String) : Exception(message)

    data class CookieEntry(
        val host: String,
        val secure: Boolean,
        val name: String,
        val value: String
    )

    data class ParsedBundle(
        val profile: JSONObject,
        val bookmarks: List<Bookmark>,
        val history: List<HistoryItem>,
        val tabs: List<BrowserTab>,
        val shortcuts: List<CustomShortcut>,
        val siteExceptions: List<SiteException>,
        val forceTextSelectionOverrides: List<SiteForceTextSelection>,
        val visitedHosts: List<VisitedHost>,
        val cookies: List<CookieEntry>
    )

    /** Lowercase host of an http/https URL, or null for anything else. */
    fun hostOf(url: String): String? {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        return uri.host?.lowercase()?.takeIf { it.isNotBlank() }
    }

    /** Every host that may hold cookies for this profile. */
    fun collectHosts(urls: Iterable<String>, visitedHosts: Iterable<String>): Set<String> {
        val hosts = linkedSetOf<String>()
        urls.forEach { url -> hostOf(url)?.let(hosts::add) }
        visitedHosts.forEach { host ->
            host.trim().lowercase().takeIf { it.isNotBlank() }?.let(hosts::add)
        }
        return hosts
    }

    /** Parses a CookieManager `name=value; name2=value2` header. */
    fun parseCookieHeader(header: String?): List<Pair<String, String>> {
        if (header.isNullOrBlank()) return emptyList()
        return header.split(';').mapNotNull { part ->
            val trimmed = part.trim()
            val eq = trimmed.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val name = trimmed.substring(0, eq).trim()
            val value = trimmed.substring(eq + 1).trim()
            if (name.isBlank()) null else name to value
        }
    }

    /**
     * Reads cookies for [hosts] from one profile's CookieManager.
     * Must be called on the UI thread (WebKit requirement).
     */
    fun collectCookies(cookieManager: CookieManager, hosts: Set<String>): List<CookieEntry> {
        val entries = mutableListOf<CookieEntry>()
        for (host in hosts) {
            val httpsHeader = runCatching {
                cookieManager.getCookie("https://$host/")
            }.getOrNull()
            val httpHeader = runCatching {
                cookieManager.getCookie("http://$host/")
            }.getOrNull()
            entries += mergeCookieHeaders(host, httpsHeader, httpHeader)
        }
        return entries
    }

    /**
     * Merges https/http cookie headers for one host. Android does not
     * expose the Secure attribute, and getCookie(https) also returns
     * non-Secure cookies — marking those secure would make them
     * invisible to http sites after restore (emulator round-trip
     * dev-63). A cookie visible over http is restored non-secure; one
     * visible only over https is restored Secure.
     */
    fun mergeCookieHeaders(
        host: String,
        httpsHeader: String?,
        httpHeader: String?
    ): List<CookieEntry> {
        val http = parseCookieHeader(httpHeader).toMap()
        val https = parseCookieHeader(httpsHeader).toMap()
        val names = (https.keys + http.keys)
        return names.map { name ->
            if (name in http) {
                CookieEntry(host, secure = false, name, http.getValue(name))
            } else {
                CookieEntry(host, secure = true, name, https.getValue(name))
            }
        }
    }

    /**
     * Writes [cookies] into one profile's CookieManager as host-only
     * cookies. Must be called on the UI thread. Returns how many were set.
     */
    fun restoreCookies(cookieManager: CookieManager, cookies: List<CookieEntry>): Int {
        var restored = 0
        for (cookie in cookies) {
            if (cookie.host.isBlank() || cookie.name.isBlank()) continue
            val scheme = if (cookie.secure) "https" else "http"
            val value = buildString {
                append(cookie.name).append('=').append(cookie.value)
                append("; Path=/; Max-Age=").append(COOKIE_MAX_AGE_SECONDS)
                if (cookie.secure) append("; Secure")
            }
            runCatching {
                cookieManager.setCookie("$scheme://${cookie.host}/", value)
                restored++
            }
        }
        runCatching { cookieManager.flush() }
        return restored
    }

    fun buildProfileJson(
        profile: BrowserProfile,
        bookmarks: List<Bookmark>,
        history: List<HistoryItem>,
        tabs: List<BrowserTab>,
        shortcuts: List<CustomShortcut>,
        siteExceptions: List<SiteException>,
        forceTextSelectionOverrides: List<SiteForceTextSelection>,
        visitedHosts: List<VisitedHost>,
        cookies: List<CookieEntry>
    ): JSONObject {
        val profileJson = JSONObject().apply {
            put("displayName", profile.displayName)
            put("iconName", profile.iconName)
            put("colorHex", profile.colorHex)
            put("fingerprintPreset", profile.fingerprintPreset)
            put("customUserAgent", profile.customUserAgent)
            put("adBlockEnabled", profile.adBlockEnabled)
            put("blockThirdPartyCookies", profile.blockThirdPartyCookies)
            put("backgroundPlayEnabled", profile.backgroundPlayEnabled)
            // The bundle is password-encrypted and explicitly exported, so
            // the fingerprint seed and proxy travel with the profile.
            // requireDeviceAuth is deliberately NOT exported: an imported
            // profile starts unlocked and the user re-enables the lock.
            put("fingerprintSeed", profile.fingerprintSeed)
            put("webRtcProtectionEnabled", profile.webRtcProtectionEnabled)
            put("proxyUrl", profile.proxyUrl)
            put("antiFingerprintingEnabled", profile.antiFingerprintingEnabled)
            put("authCompatExceptionsEnabled", profile.authCompatExceptionsEnabled)
            put("hardwareNoiseEnabled", profile.hardwareNoiseEnabled)
            put("forceTextSelectionEnabled", profile.forceTextSelectionEnabled)
        }
        return JSONObject().apply {
            put("format", FORMAT)
            put("version", VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("profile", profileJson)
            put("bookmarks", JSONArray().apply {
                bookmarks.forEach { b ->
                    put(JSONObject().apply {
                        put("folderName", b.folderName); put("title", b.title)
                        put("url", b.url); put("createdAt", b.createdAt)
                    })
                }
            })
            put("history", JSONArray().apply {
                history.forEach { h ->
                    put(JSONObject().apply {
                        put("title", h.title); put("url", h.url); put("visitedAt", h.visitedAt)
                    })
                }
            })
            put("tabs", JSONArray().apply {
                tabs.filter { !it.isPrivate }.forEach { t ->
                    put(JSONObject().apply {
                        put("url", t.url); put("title", t.title)
                        put("isDesktopMode", t.isDesktopMode)
                        put("lastAccessedAt", t.lastAccessedAt)
                    })
                }
            })
            put("shortcuts", JSONArray().apply {
                shortcuts.forEach { s ->
                    put(JSONObject().apply {
                        put("title", s.title); put("url", s.url)
                        put("position", s.position); put("createdAt", s.createdAt)
                    })
                }
            })
            put("siteAdBlockExceptions", JSONArray().apply {
                siteExceptions.forEach { e ->
                    put(JSONObject().apply {
                        put("domain", e.domain)
                        put("isAdBlockDisabled", e.isAdBlockDisabled)
                        put("addedAt", e.addedAt)
                    })
                }
            })
            put("siteForceTextSelection", JSONArray().apply {
                forceTextSelectionOverrides.forEach { o ->
                    put(JSONObject().apply {
                        put("domain", o.domain); put("enabled", o.enabled)
                        put("addedAt", o.addedAt)
                    })
                }
            })
            put("visitedHosts", JSONArray().apply {
                visitedHosts.forEach { v ->
                    put(JSONObject().apply {
                        put("host", v.host); put("lastVisitedAt", v.lastVisitedAt)
                        put("visitCount", v.visitCount)
                    })
                }
            })
            put("cookies", JSONArray().apply {
                cookies.forEach { c ->
                    put(JSONObject().apply {
                        put("host", c.host); put("secure", c.secure)
                        put("name", c.name); put("value", c.value)
                    })
                }
            })
        }
    }

    /** Parses decrypted profile JSON into rows bound to [newProfileId]. */
    fun parseProfileJson(root: JSONObject, newProfileId: String): ParsedBundle {
        if (root.optString("format") != FORMAT) {
            throw BundleException("Not a Sky profile bundle")
        }
        val version = root.optInt("version", 0)
        if (version > VERSION) {
            throw BundleException("Bundle version $version is newer than this Sky supports ($VERSION)")
        }
        val profile = root.optJSONObject("profile")
            ?: throw BundleException("Bundle has no profile section")
        fun array(name: String): JSONArray = root.optJSONArray(name) ?: JSONArray()
        val bookmarks = (0 until array("bookmarks").length()).mapNotNull { i ->
            val o = array("bookmarks").optJSONObject(i) ?: return@mapNotNull null
            val url = o.optString("url"); if (url.isBlank()) return@mapNotNull null
            Bookmark(
                profileId = newProfileId,
                folderName = o.optString("folderName", "Mobile Bookmarks"),
                title = o.optString("title", url), url = url,
                createdAt = o.optLong("createdAt", System.currentTimeMillis())
            )
        }
        val history = (0 until array("history").length()).mapNotNull { i ->
            val o = array("history").optJSONObject(i) ?: return@mapNotNull null
            val url = o.optString("url"); if (url.isBlank()) return@mapNotNull null
            HistoryItem(
                profileId = newProfileId, url = url,
                title = o.optString("title", url),
                visitedAt = o.optLong("visitedAt", System.currentTimeMillis())
            )
        }
        val tabs = (0 until array("tabs").length()).mapNotNull { i ->
            val o = array("tabs").optJSONObject(i) ?: return@mapNotNull null
            BrowserTab(
                id = "tab_" + java.util.UUID.randomUUID().toString(),
                profileId = newProfileId,
                url = o.optString("url"),
                title = o.optString("title", "New Tab"),
                lastAccessedAt = o.optLong("lastAccessedAt", System.currentTimeMillis()),
                isPrivate = false,
                isDesktopMode = o.optBoolean("isDesktopMode", false)
            )
        }
        val shortcuts = (0 until array("shortcuts").length()).mapNotNull { i ->
            val o = array("shortcuts").optJSONObject(i) ?: return@mapNotNull null
            val url = o.optString("url"); if (url.isBlank()) return@mapNotNull null
            CustomShortcut(
                id = "sc_" + java.util.UUID.randomUUID().toString(),
                profileId = newProfileId,
                title = o.optString("title", url), url = url,
                position = o.optInt("position", i),
                createdAt = o.optLong("createdAt", System.currentTimeMillis())
            )
        }
        val exceptions = (0 until array("siteAdBlockExceptions").length()).mapNotNull { i ->
            val o = array("siteAdBlockExceptions").optJSONObject(i) ?: return@mapNotNull null
            val domain = o.optString("domain"); if (domain.isBlank()) return@mapNotNull null
            SiteException(
                profileId = newProfileId, domain = domain,
                isAdBlockDisabled = o.optBoolean("isAdBlockDisabled", true),
                addedAt = o.optLong("addedAt", System.currentTimeMillis())
            )
        }
        val overrides = (0 until array("siteForceTextSelection").length()).mapNotNull { i ->
            val o = array("siteForceTextSelection").optJSONObject(i) ?: return@mapNotNull null
            val domain = o.optString("domain"); if (domain.isBlank()) return@mapNotNull null
            SiteForceTextSelection(
                profileId = newProfileId, domain = domain,
                enabled = o.optBoolean("enabled", true),
                addedAt = o.optLong("addedAt", System.currentTimeMillis())
            )
        }
        val visited = (0 until array("visitedHosts").length()).mapNotNull { i ->
            val o = array("visitedHosts").optJSONObject(i) ?: return@mapNotNull null
            val host = o.optString("host").lowercase(); if (host.isBlank()) return@mapNotNull null
            VisitedHost(
                profileId = newProfileId, host = host,
                lastVisitedAt = o.optLong("lastVisitedAt", System.currentTimeMillis()),
                visitCount = o.optInt("visitCount", 1)
            )
        }
        val cookies = (0 until array("cookies").length()).mapNotNull { i ->
            val o = array("cookies").optJSONObject(i) ?: return@mapNotNull null
            val host = o.optString("host").lowercase()
            val name = o.optString("name")
            if (host.isBlank() || name.isBlank()) return@mapNotNull null
            CookieEntry(host, o.optBoolean("secure", true), name, o.optString("value"))
        }
        return ParsedBundle(
            profile, bookmarks, history, tabs, shortcuts,
            exceptions, overrides, visited, cookies
        )
    }

    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        val keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(keyBytes, "AES")
    }

    fun encryptBundle(plainJson: ByteArray, password: CharArray): ByteArray =
        encryptPayload(plainJson, password, FORMAT, "profile.json.enc")

    /** One password-encrypted archive holding many profile bundles. */
    fun buildArchiveJson(profiles: List<JSONObject>): JSONObject = JSONObject().apply {
        put("format", ARCHIVE_FORMAT)
        put("version", VERSION)
        put("exportedAt", System.currentTimeMillis())
        put("cookiesIncluded", true)
        put("profiles", JSONArray().apply { profiles.forEach { put(it) } })
    }

    fun encryptArchive(archiveJson: JSONObject, password: CharArray): ByteArray =
        encryptPayload(
            archiveJson.toString().toByteArray(Charsets.UTF_8),
            password, ARCHIVE_FORMAT, "profiles.json.enc"
        )

    fun decryptArchive(bytes: ByteArray, password: CharArray): JSONObject {
        val root = JSONObject(
            decryptPayload(bytes, password, ARCHIVE_FORMAT, "profiles.json.enc")
                .toString(Charsets.UTF_8)
        )
        if (root.optString("format") != ARCHIVE_FORMAT) {
            throw BundleException("Not a Sky profiles archive")
        }
        return root
    }

    /** True when [bytes] is a multi-profile archive (manifest peek). */
    fun isArchive(bytes: ByteArray): Boolean = runCatching {
        var format: String? = null
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == "manifest.json") {
                    format = JSONObject(zip.readBytes().toString(Charsets.UTF_8))
                        .optString("format")
                }
                entry = zip.nextEntry
            }
        }
        format == ARCHIVE_FORMAT
    }.getOrDefault(false)

    private fun encryptPayload(
        plainJson: ByteArray, password: CharArray, format: String, payloadName: String
    ): ByteArray {
        require(password.size >= MIN_PASSWORD_LENGTH) {
            "Bundle password must be at least $MIN_PASSWORD_LENGTH characters"
        }
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            deriveKey(password, salt, KDF_ITERATIONS),
            GCMParameterSpec(GCM_TAG_BITS, iv)
        )
        cipher.updateAAD(format.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(plainJson)
        val manifest = JSONObject().apply {
            put("format", format)
            put("version", VERSION)
            put("kdf", "PBKDF2WithHmacSHA256")
            put("iterations", KDF_ITERATIONS)
            put("salt", android.util.Base64.encodeToString(salt, android.util.Base64.NO_WRAP))
            put("iv", android.util.Base64.encodeToString(iv, android.util.Base64.NO_WRAP))
            put("cipher", "AES-256-GCM")
            put("payload", payloadName)
        }
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(payloadName))
            zip.write(encrypted)
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    fun decryptBundle(bundleBytes: ByteArray, password: CharArray): ByteArray =
        decryptPayload(bundleBytes, password, FORMAT, "profile.json.enc")

    private fun decryptPayload(
        bundleBytes: ByteArray, password: CharArray, format: String, payloadName: String
    ): ByteArray {
        var manifestJson: String? = null
        var payload: ByteArray? = null
        try {
            ZipInputStream(ByteArrayInputStream(bundleBytes)).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val bytes = zip.readBytes()
                    when (entry.name) {
                        "manifest.json" -> manifestJson = bytes.toString(Charsets.UTF_8)
                        payloadName -> payload = bytes
                    }
                    entry = zip.nextEntry
                }
            }
        } catch (e: Exception) {
            throw BundleException("Not a readable Sky profile bundle zip")
        }
        val manifest = manifestJson?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: throw BundleException("Bundle manifest missing — not a Sky profile bundle")
        if (manifest.optString("format") != format) {
            throw BundleException("Not a Sky profile bundle")
        }
        val encrypted = payload ?: throw BundleException("Bundle payload missing")
        val salt = runCatching {
            android.util.Base64.decode(manifest.optString("salt"), android.util.Base64.NO_WRAP)
        }.getOrNull() ?: throw BundleException("Bundle manifest is corrupt")
        val iv = runCatching {
            android.util.Base64.decode(manifest.optString("iv"), android.util.Base64.NO_WRAP)
        }.getOrNull() ?: throw BundleException("Bundle manifest is corrupt")
        val iterations = manifest.optInt("iterations", KDF_ITERATIONS)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                deriveKey(password, salt, iterations),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            cipher.updateAAD(format.toByteArray(Charsets.UTF_8))
            cipher.doFinal(encrypted)
        } catch (e: Exception) {
            throw BundleException("Wrong bundle password or corrupt bundle")
        }
    }
}
