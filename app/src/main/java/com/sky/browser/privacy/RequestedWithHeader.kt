package com.sky.browser.privacy

import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Strips WebView's `X-Requested-With: com.sky.browser` app-identifier
 * header, which stock Chrome never sends and bot-check vendors
 * (DataDome on github.com/signup, verified live dev-51) can read as a
 * WebView/automation signal even when the JS surface is clean.
 *
 * Two layers:
 * 1. [suppress] uses the AndroidX allowlist API with an empty allowlist
 *    (plus the service-worker equivalent) so Chromium itself stops
 *    adding the header on every origin, where the installed WebView
 *    still honours that API.
 * 2. [reissueWithoutHeader] is the fallback for WebView builds where
 *    the header is sent anyway: safe GET/HEAD document/script/fetch
 *    requests are re-issued without the header ONLY on auth-compat
 *    hosts (when that exception is enabled) and pixelscan.net, the
 *    checker the strip was proven against. Every other host stays on
 *    Chromium untouched: re-issuing all hosts through the platform
 *    stack broke cookie/header/redirect-sensitive sites (l.meta.ai
 *    signed links dev-54, meta.com "This page isn't available"
 *    dev-65) that load fine in other WebView apps.
 *
 * Honest limits: POST/PUT bodies are not exposed to
 * shouldInterceptRequest, so non-GET/HEAD requests cannot be re-issued
 * and still carry the header when layer 1 is a no-op; websockets and
 * range/media requests are never intercepted. Re-issued requests use
 * the platform HTTP stack, not Chromium's, so they are deliberately
 * scoped to document/script/fetch destinations; media, image, font
 * and download traffic stays on Chromium.
 *
 * Redirector / signed navigation links (l.meta.ai/?u=<encoded>&h=<sig>,
 * l.facebook.com, t.co, …) are NEVER re-issued: the platform stack's
 * TLS/header fingerprint, redirect handling and cookie forwarding
 * differ from Chromium's, and Meta's signed-link check rejected the
 * re-issued request ("Sorry, something went wrong", dev-54) while the
 * same link worked in stock browsers. Those navigations fall through
 * to Chromium untouched — URL, redirect chain and cookies byte-for-byte
 * as Chromium would send them. Subresource script/fetch stripping on
 * the destination page is unaffected.
 */
object RequestedWithHeader {

    const val HEADER = "X-Requested-With"

    private val DROP_ON_REISSUE = setOf(
        HEADER.lowercase(),
        "host",
        "content-length",
        "connection",
        // The platform stack cannot decode brotli; let the server send
        // identity/gzip it can handle instead of forwarding Chromium's
        // Accept-Encoding verbatim.
        "accept-encoding"
    )

    /** Layer 1: ask Chromium not to add the header at all. */
    fun suppress(webView: WebView) {
        runCatching {
            // String form: the constant is RestrictedApi in webkit 1.12.
            if (WebViewFeature.isFeatureSupported("REQUESTED_WITH_HEADER_ALLOW_LIST")) {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(
                    webView.settings, emptySet()
                )
            }
        }
    }

    /**
     * Only safe, bodyless requests are re-issued, and only where the
     * strip is the point: auth-compat hosts (github.com signup +
     * DataDome, Google/Microsoft/Apple login, Arkose/DataDome — with
     * the auth-compat exception enabled) and pixelscan.net. Layer 1
     * proved a no-op on current WebView builds (header still present
     * on httpbin, dev-52 emulator), but re-issuing every host through
     * the platform HTTP stack changed TLS/header fingerprint, cookie
     * forwarding and redirect handling enough to break meta.com and
     * signed redirectors that other WebView apps load fine. General
     * browsing therefore stays on Chromium byte-for-byte; the header
     * may still be sent there — honest scope, compatibility first.
     * Media/image/font/download destinations stay on Chromium so
     * streaming, range requests and the download listener keep working.
     */
    fun shouldReissue(
        url: String?,
        method: String?,
        headers: Map<String, String>?,
        authCompatExceptionsEnabled: Boolean,
        isForMainFrame: Boolean = false
    ): Boolean {
        val m = method?.uppercase() ?: "GET"
        if (m != "GET" && m != "HEAD") return false
        val u = url ?: return false
        if (!u.startsWith("https://") && !u.startsWith("http://")) return false
        // Narrow scope (see doc): auth-compat hosts with the exception
        // enabled, plus the PixelScan checker. All other hosts —
        // meta.com, facebook.com, instagram.com, x.com, google.com,
        // signed redirectors — stay on Chromium untouched.
        val host = hostOf(u) ?: return false
        val inScope = (authCompatExceptionsEnabled &&
            AuthCompat.isAuthCompatHost(host)) ||
            host == "pixelscan.net" || host.endsWith(".pixelscan.net")
        if (!inScope) return false
        val byLower = headers.orEmpty().mapKeys { it.key.lowercase() }
        // Range/media and websocket upgrades must stay on Chromium.
        if ("range" in byLower || "upgrade" in byLower) return false
        val dest = byLower["sec-fetch-dest"]?.lowercase()
        if (dest != null && dest !in REISSUE_DESTINATIONS) return false
        // Navigation to a redirector / signed link stays on Chromium
        // (see class doc): main-frame always, iframe/frame documents too.
        val isNavigation = isForMainFrame ||
            dest == "document" || dest == "iframe" || dest == "frame"
        if (isNavigation && isRedirectorOrSignedLink(u)) return false
        val path = u.substringBefore('?').lowercase()
        if (DOWNLOAD_EXTENSIONS.any { path.endsWith(it) }) return false
        return true
    }

    private val REISSUE_DESTINATIONS = setOf(
        "document", "iframe", "frame", "script", "style", "empty",
        "worker", "sharedworker", "serviceworker", "manifest", "json"
    )

    private val DOWNLOAD_EXTENSIONS = listOf(
        ".zip", ".apk", ".tar", ".gz", ".tgz", ".rar", ".7z", ".dmg",
        ".iso", ".bin", ".exe", ".msi", ".mp4", ".webm", ".mp3", ".ogg",
        ".wav", ".m4a", ".flac", ".mov", ".mkv"
    )


    private val REDIRECTOR_HOSTS = setOf(
        "l.meta.ai", "l.facebook.com", "lm.facebook.com", "l.instagram.com",
        "l.messenger.com", "out.reddit.com", "t.co", "lnkd.in",
        "l.wl.co", "away.vk.com", "exit.sc", "href.li", "l.skype.com",
        "redirect.pinterest.com", "outlook.office.com", "safelinks.protection.outlook.com"
    )

    private val SIGNED_QUERY_PARAMS = setOf(
        "h", "sig", "signature", "sign", "token", "auth", "authkey",
        "expires", "expiry", "x-amz-signature", "x-goog-signature",
        "hash", "checksum", "key-pair-id", "policy", "s"
    )

    /**
     * True for link-redirector hosts and URLs whose query carries a
     * percent-encoded target URL or a signature-looking parameter.
     * Checked on the raw query — values are never decoded/re-encoded,
     * so the check itself cannot alter a signed URL.
     */
    fun isRedirectorOrSignedLink(url: String): Boolean {
        val host = hostOf(url) ?: return false
        if (host in REDIRECTOR_HOSTS) return true
        val query = url.substringAfter('?', "").substringBefore('#')
        if (query.isEmpty()) return false
        val lowerQuery = query.lowercase()
        // Encoded target URL: u=https%3A%2F%2F… (any parameter name).
        if ("%3a%2f%2f" in lowerQuery) return true
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val name = pair.substring(0, eq).lowercase()
            val value = pair.substring(eq + 1)
            if (name in SIGNED_QUERY_PARAMS && value.length >= 8) return true
        }
        return false
    }

    /** Lowercase host of an absolute http(s) URL, raw-string parsed. */
    fun hostOf(url: String): String? {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return null
        val authority = url.substring(schemeEnd + 3)
            .substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfter('@')
        val host = authority.substringBefore(':').lowercase()
        return host.takeIf { it.isNotBlank() }
    }

    private fun originOf(url: String): String? {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return null
        val rest = url.substring(schemeEnd + 3)
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isBlank()) return null
        return url.substring(0, schemeEnd + 3) + authority
    }

    /**
     * Resolves a redirect Location against [base] with pure string
     * operations, preserving the encoded path/query byte-for-byte.
     * java.net.URL(URL, spec) normalizes (dot segments, re-encoding),
     * which can invalidate signed redirect targets. Fragments are
     * dropped: they are never sent over HTTP.
     */
    fun resolveLocation(base: String, location: String): String {
        val loc = location.trim().substringBefore('#')
        if (loc.isEmpty()) return base.substringBefore('#')
        if (loc.startsWith("http://", ignoreCase = true) ||
            loc.startsWith("https://", ignoreCase = true)
        ) return loc
        val origin = originOf(base) ?: return loc
        if (loc.startsWith("//")) {
            return base.substringBefore("://") + ":" + loc
        }
        if (loc.startsWith("/")) return origin + loc
        if (loc.startsWith("?")) {
            return base.substringBefore('?').substringBefore('#') + loc
        }
        val basePath = base.substringBefore('?').substringBefore('#')
        val dir = basePath.substringBeforeLast('/', "")
        return if (dir.length > origin.length) "$dir/$loc" else "$origin/$loc"
    }

    /**
     * Headers for one re-issue hop. First hop forwards Chromium's
     * headers (minus the app identifier), adding jar cookies only when
     * Chromium did not already attach a Cookie header. On redirects,
     * cookies always come fresh from the profile jar for the hop URL —
     * the original Cookie header is never forwarded to another host —
     * Authorization is dropped cross-host, and Referer is reduced to
     * the origin cross-host (dropped entirely on https→http downgrade),
     * matching Chromium's strict-origin-when-cross-origin policy.
     */
    fun hopHeaders(
        originalHeaders: Map<String, String>?,
        originalUrl: String,
        hopUrl: String,
        jarCookie: String?
    ): Map<String, String> {
        val headers = sanitizedHeaders(originalHeaders).toMutableMap()
        fun remove(name: String) {
            headers.keys.firstOrNull { it.equals(name, ignoreCase = true) }
                ?.let { headers.remove(it) }
        }
        fun has(name: String) = headers.keys.any { it.equals(name, ignoreCase = true) }
        if (hopUrl == originalUrl) {
            if (!has("Cookie") && !jarCookie.isNullOrBlank()) {
                headers["Cookie"] = jarCookie
            }
            return headers
        }
        remove("Cookie")
        if (!jarCookie.isNullOrBlank()) headers["Cookie"] = jarCookie
        val sameHost = hostOf(originalUrl) != null &&
            hostOf(originalUrl) == hostOf(hopUrl)
        if (!sameHost) {
            remove("Authorization")
            val hadReferer = has("Referer")
            remove("Referer")
            val downgrade = originalUrl.startsWith("https://", ignoreCase = true) &&
                hopUrl.startsWith("http://", ignoreCase = true)
            if (hadReferer && !downgrade) {
                originOf(originalUrl)?.let { headers["Referer"] = "$it/" }
            }
        }
        return headers
    }

    /** Response headers safe to hand back with a streamed body. */
    fun responseHeadersToForward(
        headerFields: Map<String?, List<String>>
    ): Map<String, String> = headerFields
        .filterKeys { key ->
            key != null && key.lowercase() !in DROP_FROM_RESPONSE
        }
        .mapKeys { it.key!! }
        .mapValues { (_, values) -> values.joinToString(", ") }

    private val DROP_FROM_RESPONSE = setOf(
        // Body is streamed (and platform-decoded when gzip was used):
        // length/encoding of the wire form no longer describe it, and
        // a mismatch makes Chromium fail the document decode.
        "content-length", "content-encoding", "transfer-encoding",
        "connection", "keep-alive",
        // Already captured into the profile jar per hop with the
        // correct URL; forwarding would re-set them under the
        // original request URL.
        "set-cookie"
    )

    /** Request headers minus the app identifier and hop-by-hop fields. */
    fun sanitizedHeaders(headers: Map<String, String>?): Map<String, String> =
        headers.orEmpty().filterKeys { it.lowercase() !in DROP_ON_REISSUE }

    /**
     * Layer 2: re-issue a GET/HEAD request without the
     * header. Returns null on any failure so the caller falls back to
     * the normal Chromium request instead of breaking the page.
     */
    fun reissueWithoutHeader(
        request: WebResourceRequest,
        cookieManager: CookieManager
    ): WebResourceResponse? = runCatching {
        val originalUrl = request.url.toString()
        var currentUrl = originalUrl
        val method = (request.method ?: "GET").uppercase()
        repeat(MAX_REDIRECTS + 1) { hop ->
            val connection = URL(currentUrl).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.requestMethod = method
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            hopHeaders(
                request.requestHeaders, originalUrl, currentUrl,
                runCatching { cookieManager.getCookie(currentUrl) }.getOrNull()
            ).forEach { (name, value) ->
                connection.setRequestProperty(name, value)
            }
            // Identity only: the platform stack cannot decode brotli,
            // and a transparently gunzipped body with forwarded
            // Content-Encoding/Content-Length breaks Chromium's decode.
            connection.setRequestProperty("Accept-Encoding", "identity")
            val status = connection.responseCode
            captureCookies(connection, currentUrl, cookieManager)
            val location = connection.getHeaderField("Location")
            if (status in REDIRECT_STATUSES && location != null && hop < MAX_REDIRECTS) {
                connection.disconnect()
                currentUrl = resolveLocation(currentUrl, location)
                return@repeat
            }
            val contentType = connection.contentType ?: "application/octet-stream"
            val mime = contentType.substringBefore(';').trim()
                .ifBlank { "application/octet-stream" }
            val encoding = contentType.substringAfter("charset=", "")
                .substringBefore(';').trim().ifBlank { null }
            val responseHeaders = responseHeadersToForward(connection.headerFields)
            val body = when {
                method == "HEAD" -> ByteArrayInputStream(ByteArray(0))
                status >= 400 -> connection.errorStream
                    ?: ByteArrayInputStream(ByteArray(0))
                else -> connection.inputStream
            }
            return@runCatching WebResourceResponse(
                mime, encoding, status,
                connection.responseMessage?.takeIf { it.isNotBlank() } ?: "OK",
                responseHeaders, body
            )
        }
        null
    }.getOrNull()

    private fun captureCookies(
        connection: HttpURLConnection,
        url: String,
        cookieManager: CookieManager
    ) {
        val setCookies = connection.headerFields.entries
            .firstOrNull { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
            ?.value.orEmpty()
        if (setCookies.isEmpty()) return
        setCookies.forEach { cookieManager.setCookie(url, it) }
        cookieManager.flush()
    }

    private const val MAX_REDIRECTS = 5
    private const val TIMEOUT_MS = 15_000
    private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
}
