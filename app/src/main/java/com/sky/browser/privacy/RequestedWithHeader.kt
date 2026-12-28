package com.sky.browser.privacy

import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.webkit.ServiceWorkerControllerCompat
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
 *    the header is sent anyway: safe GET/HEAD requests to auth-compat
 *    hosts are re-issued without the header, preserving the other
 *    request headers and the profile's cookies, and capturing
 *    Set-Cookie back into the profile jar.
 *
 * Honest limits: POST/PUT bodies are not exposed to
 * shouldInterceptRequest, so non-GET/HEAD requests cannot be re-issued
 * and still carry the header when layer 1 is a no-op; websockets and
 * range/media requests are never intercepted. Re-issued requests use
 * the platform HTTP stack, not Chromium's, so they are deliberately
 * scoped to auth-compat hosts instead of all traffic.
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
            if (WebViewFeature.isFeatureSupported(
                    WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST
                )
            ) {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(
                    webView.settings, emptySet()
                )
            }
        }
        runCatching {
            if (WebViewFeature.isFeatureSupported(
                    WebViewFeature.REQUESTED_WITH_HEADER_CONTROL
                )
            ) {
                ServiceWorkerControllerCompat.getInstance()
                    .serviceWorkerWebSettings
                    .setRequestedWithHeaderMode(
                        WebSettingsCompat.REQUESTED_WITH_HEADER_MODE_NO_HEADER
                    )
            }
        }
    }

    /** Only safe, bodyless requests to auth-compat hosts are re-issued. */
    fun shouldReissue(
        url: String?,
        method: String?,
        headers: Map<String, String>?,
        authCompatExceptionsEnabled: Boolean
    ): Boolean {
        if (!authCompatExceptionsEnabled) return false
        val m = method?.uppercase() ?: "GET"
        if (m != "GET" && m != "HEAD") return false
        val u = url ?: return false
        if (!u.startsWith("https://") && !u.startsWith("http://")) return false
        if (!AuthCompat.isAuthCompatUrl(u)) return false
        val keys = headers?.keys?.map { it.lowercase() }?.toSet().orEmpty()
        // Range/media and websocket upgrades must stay on Chromium.
        if ("range" in keys || "upgrade" in keys) return false
        return true
    }

    /** Request headers minus the app identifier and hop-by-hop fields. */
    fun sanitizedHeaders(headers: Map<String, String>?): Map<String, String> =
        headers.orEmpty().filterKeys { it.lowercase() !in DROP_ON_REISSUE }

    /**
     * Layer 2: re-issue a GET/HEAD auth-compat request without the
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
                // Only follow redirects that stay on auth-compat hosts;
                // leaving the exception surface hands back to Chromium.
                if (!AuthCompat.isAuthCompatUrl(currentUrl)) return@runCatching null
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
