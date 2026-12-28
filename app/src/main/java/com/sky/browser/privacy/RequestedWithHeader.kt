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
 *    requests on every host are re-issued without the header, preserving the other
 *    request headers and the profile's cookies, and capturing
 *    Set-Cookie back into the profile jar.
 *
 * Honest limits: POST/PUT bodies are not exposed to
 * shouldInterceptRequest, so non-GET/HEAD requests cannot be re-issued
 * and still carry the header when layer 1 is a no-op; websockets and
 * range/media requests are never intercepted. Re-issued requests use
 * the platform HTTP stack, not Chromium's, so they are deliberately
 * scoped to document/script/fetch destinations; media, image, font
 * and download traffic stays on Chromium.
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
     * Only safe, bodyless requests are re-issued, on every host: layer 1
     * proved a no-op on current WebView builds (header still present on
     * httpbin, dev-52 emulator), and bot checkers run on arbitrary hosts
     * (PixelScan automated-behavior), not only auth-compat ones.
     * Media/image/font/download destinations stay on Chromium so
     * streaming, range requests and the download listener keep working;
     * document/script/style/fetch/worker traffic — what bot scripts
     * actually read — is stripped.
     */
    fun shouldReissue(
        url: String?,
        method: String?,
        headers: Map<String, String>?,
        authCompatExceptionsEnabled: Boolean
    ): Boolean {
        val m = method?.uppercase() ?: "GET"
        if (m != "GET" && m != "HEAD") return false
        val u = url ?: return false
        if (!u.startsWith("https://") && !u.startsWith("http://")) return false
        val byLower = headers.orEmpty().mapKeys { it.key.lowercase() }
        // Range/media and websocket upgrades must stay on Chromium.
        if ("range" in byLower || "upgrade" in byLower) return false
        val dest = byLower["sec-fetch-dest"]?.lowercase()
        if (dest != null && dest !in REISSUE_DESTINATIONS) return false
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
        var currentUrl = request.url.toString()
        val method = (request.method ?: "GET").uppercase()
        repeat(MAX_REDIRECTS + 1) { hop ->
            val connection = URL(currentUrl).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.requestMethod = method
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            sanitizedHeaders(request.requestHeaders).forEach { (name, value) ->
                connection.setRequestProperty(name, value)
            }
            if (connection.getRequestProperty("Cookie") == null) {
                cookieManager.getCookie(currentUrl)?.let {
                    connection.setRequestProperty("Cookie", it)
                }
            }
            val status = connection.responseCode
            captureCookies(connection, currentUrl, cookieManager)
            val location = connection.getHeaderField("Location")
            if (status in REDIRECT_STATUSES && location != null && hop < MAX_REDIRECTS) {
                connection.disconnect()
                currentUrl = URL(URL(currentUrl), location).toString()
                return@repeat
            }
            val contentType = connection.contentType ?: "application/octet-stream"
            val mime = contentType.substringBefore(';').trim()
                .ifBlank { "application/octet-stream" }
            val encoding = contentType.substringAfter("charset=", "")
                .substringBefore(';').trim().ifBlank { null }
            val responseHeaders = connection.headerFields
                .filterKeys { it != null }
                .mapValues { (_, values) -> values.joinToString(", ") }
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
