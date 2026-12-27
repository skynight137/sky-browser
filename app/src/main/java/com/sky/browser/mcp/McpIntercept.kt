package com.sky.browser.mcp

import android.webkit.WebResourceResponse
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory request intercept rules for the MCP intercept_request tool.
 * Per profile, never persisted, cleared when the MCP server stops.
 * Enforced in WebViewContainer.shouldInterceptRequest (background thread):
 * rules are immutable snapshots in a ConcurrentHashMap, matching is pure.
 * Mock bodies are never echoed back by list (length only) and never logged.
 */
object McpIntercept {

    const val MAX_RULES_PER_PROFILE = 50
    const val MAX_PATTERN_CHARS = 500
    const val MAX_BODY_CHARS = 100_000

    data class Rule(
        val pattern: String,
        val mode: String, // "block" | "mock"
        val status: Int = 200,
        val body: String = "",
        val contentType: String = "text/plain"
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("pattern", pattern).put("mode", mode).put("status", status)
            .put("contentType", contentType).put("bodyChars", body.length)
    }

    private val rules = ConcurrentHashMap<String, List<Rule>>()

    /**
     * Pattern match against the full URL: no '*' = substring; with '*',
     * each '*' is a wildcard and the literal parts must appear in order
     * (wildcard host/path and "*api/users*" patterns both work).
     */
    fun matches(pattern: String, url: String): Boolean {
        if (pattern.isEmpty()) return false
        if (!pattern.contains('*')) return url.contains(pattern)
        val regex = pattern.split('*').joinToString(".*") { Regex.escape(it) }
        return Regex(regex, RegexOption.DOT_MATCHES_ALL).containsMatchIn(url)
    }

    fun add(profileId: String, rule: Rule): List<Rule> {
        val current = rules[profileId].orEmpty()
        // Re-adding the same pattern+mode replaces it instead of stacking.
        val next = current.filterNot { it.pattern == rule.pattern && it.mode == rule.mode } + rule
        require(next.size <= MAX_RULES_PER_PROFILE) {
            "At most $MAX_RULES_PER_PROFILE intercept rules per profile."
        }
        rules[profileId] = next
        return next
    }

    fun remove(profileId: String, pattern: String): List<Rule> {
        val next = rules[profileId].orEmpty().filterNot { it.pattern == pattern }
        if (next.isEmpty()) rules.remove(profileId) else rules[profileId] = next
        return next
    }

    fun list(profileId: String): List<Rule> = rules[profileId].orEmpty()

    fun clear(profileId: String) { rules.remove(profileId) }

    fun clearAll() { rules.clear() }

    fun listJson(profileId: String): JSONArray =
        JSONArray().also { arr -> list(profileId).forEach { arr.put(it.toJson()) } }

    /**
     * Response for a request, or null to let it proceed. Inert unless MCP
     * is enabled and the evaluate_js opt-in (which gates adding rules) is
     * still on, so revoking the opt-in or stopping MCP disables rules.
     */
    fun responseFor(profileId: String, url: String): WebResourceResponse? {
        val state = McpSettings.state.value
        if (!state.enabled || !state.allowEvaluateJs) return null
        val rule = list(profileId).firstOrNull { matches(it.pattern, url) } ?: return null
        if (rule.mode == "block") {
            return WebResourceResponse(
                "text/plain", "UTF-8", 403, "Forbidden",
                mapOf("Cache-Control" to "no-store"),
                ByteArrayInputStream(ByteArray(0))
            )
        }
        val mime = rule.contentType.substringBefore(';').trim()
            .ifBlank { "text/plain" }
        val charset = rule.contentType.substringAfter("charset=", "")
            .substringBefore(';').trim().ifBlank { "UTF-8" }
        return WebResourceResponse(
            mime, charset, rule.status, reasonPhrase(rule.status),
            mapOf("Cache-Control" to "no-store", "Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(rule.body.toByteArray(Charsets.UTF_8))
        )
    }

    internal fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"; 201 -> "Created"; 204 -> "No Content"
        301 -> "Moved Permanently"; 302 -> "Found"; 304 -> "Not Modified"
        400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
        404 -> "Not Found"; 500 -> "Internal Server Error"
        502 -> "Bad Gateway"; 503 -> "Service Unavailable"
        else -> "Mock"
    }
}
