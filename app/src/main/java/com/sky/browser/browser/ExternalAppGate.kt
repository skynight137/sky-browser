package com.sky.browser.browser

/**
 * Pure decision logic for the "Open links in external apps" toggle.
 *
 * ON (default) keeps the historical behaviour: a non-web link/intent
 * (tel:, mailto:, market:, intent://, app schemes, ...) leaves Sky for
 * the matching app immediately. OFF holds the link inside Sky: nothing
 * is launched until the user picks an action in Sky's own prompt
 * (open externally anyway / open fallback in Sky / copy / stay).
 *
 * Web URLs (http/https) and Sky-internal schemes are never external:
 * they stay in the WebView either way. An explicit "Open in external
 * app" context-menu action on an http(s) link IS external and is held
 * by the same prompt when the toggle is off.
 */
object ExternalAppGate {

    private val INTERNAL_SCHEMES = setOf(
        "http", "https", "about", "data", "blob", "file", "javascript", "sky"
    )

    /** Lowercase scheme of [url], or null when it has none. */
    fun schemeOf(url: String): String? {
        val trimmed = url.trim()
        val colon = trimmed.indexOf(':')
        if (colon <= 0) return null
        val scheme = trimmed.substring(0, colon)
        if (!scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) {
            return null
        }
        if (!scheme.first().isLetter()) return null
        return scheme.lowercase()
    }

    /** True when navigating to [url] would hand off to another app. */
    fun isExternalUrl(url: String): Boolean {
        val scheme = schemeOf(url) ?: return false
        return scheme !in INTERNAL_SCHEMES
    }

    /**
     * True when this external open must be held in Sky's prompt instead
     * of launching immediately. [explicitExternalAction] is the context
     * menu's "Open in external app" on a web link.
     */
    fun shouldPrompt(
        openExternalAppEnabled: Boolean,
        url: String,
        explicitExternalAction: Boolean = false
    ): Boolean {
        if (openExternalAppEnabled) return false
        return explicitExternalAction || isExternalUrl(url)
    }

    /** Short human label for the prompt, e.g. "tel: link". */
    fun labelFor(url: String): String = when (val scheme = schemeOf(url)) {
        null -> "external link"
        "intent" -> "app intent link"
        "tel" -> "phone link"
        "mailto" -> "email link"
        "sms", "smsto" -> "SMS link"
        "geo" -> "map link"
        "market" -> "app store link"
        else -> "$scheme: link"
    }
}
