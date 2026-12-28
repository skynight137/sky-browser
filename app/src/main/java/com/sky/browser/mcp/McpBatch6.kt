package com.sky.browser.mcp

/**
 * Batch-6 pure helpers: profile name validation, delete-profile guard
 * decision, http_request caps/header hygiene, zoom clamping. Kept pure
 * so unit tests can pin the guard behaviour without a device.
 */
object McpBatch6 {

    const val MAX_PROFILE_NAME = 80
    const val MAX_HTTP_BODY_CHARS = 100_000
    const val MAX_HTTP_RESPONSE_CHARS = 200_000

    /**
     * Validates a profile display name for create/rename/clone.
     * Returns the trimmed name, or null when invalid (blank, too long,
     * control characters). Duplicate names are allowed (the app allows
     * them; ids are the identity), so uniqueness is not enforced.
     */
    fun validProfileName(raw: String?): String? {
        val name = raw?.trim() ?: return null
        if (name.isEmpty() || name.length > MAX_PROFILE_NAME) return null
        if (name.any { it.isISOControl() }) return null
        return name
    }

    /**
     * Delete-profile guard. Returns a refusal reason, or null when the
     * delete may proceed. Order matters: confirm gate first, then the
     * structural guards (last profile, active profile, locked profile,
     * protected default profile).
     */
    fun deleteProfileRefusal(
        confirm: Boolean,
        profileCount: Int,
        isActive: Boolean,
        isLocked: Boolean,
        isDefault: Boolean
    ): String? = when {
        !confirm ->
            "delete_profile requires confirm=true. This permanently deletes " +
                "the profile and all its data."
        profileCount <= 1 ->
            "Refusing to delete the last remaining profile."
        isActive ->
            "Refusing to delete the active profile; switch to another " +
                "profile first."
        isLocked ->
            "Profile is device-auth locked; unlock it in the app first. " +
                "MCP never bypasses the lock."
        isDefault ->
            "Refusing to delete the protected default profile."
        else -> null
    }

    /** Zoom factor clamp for the zoom tool (WebView textZoom percent). */
    fun clampZoomPercent(percent: Int): Int = percent.coerceIn(25, 500)

    private val HTTP_METHODS = setOf(
        "GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"
    )

    /** Normalizes an http_request method; null when unsupported. */
    fun validHttpMethod(raw: String?): String? {
        val method = raw?.trim()?.uppercase().ifNullOrBlank { "GET" }
        return method.takeIf { it in HTTP_METHODS }
    }

    private fun String?.ifNullOrBlank(default: () -> String): String =
        if (this.isNullOrBlank()) default() else this

    /**
     * Response header hygiene for http_request: Set-Cookie values are
     * session material, so only the cookie names are reported, never
     * the values. Everything else passes through capped.
     */
    fun sanitizeResponseHeader(name: String, value: String): String =
        if (name.equals("set-cookie", ignoreCase = true)) {
            val cookieName = value.substringBefore('=').trim().take(100)
            "$cookieName=<redacted>"
        } else {
            value.take(500)
        }

    /** Request headers a caller may not set (hop-by-hop / spoofing). */
    fun isForbiddenRequestHeader(name: String): Boolean =
        name.lowercase() in setOf(
            "host", "content-length", "connection", "transfer-encoding",
            "cookie"
        )
}
