package com.sky.browser.mcp

import android.content.Context
import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Batch-7 MCP state/helpers: named tab sessions (prefs JSON per
 * profile, like tab groups), screenshot-diff baselines (in-memory,
 * cleared on MCP stop), and the pure pixel-diff math.
 */
object McpBatch7 {

    // ---- Named sessions (persisted prefs, per profile) ----

    data class SessionTab(val url: String, val title: String)

    data class NamedSession(
        val id: String,
        val name: String,
        val tabs: List<SessionTab>,
        val activeUrl: String,
        val createdAtMs: Long
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("name", name)
            .put("tabs", JSONArray().also { arr ->
                tabs.forEach {
                    arr.put(JSONObject().put("url", it.url).put("title", it.title))
                }
            })
            .put("activeUrl", activeUrl)
            .put("createdAtMs", createdAtMs)

        companion object {
            fun fromJson(json: JSONObject): NamedSession? {
                val id = json.optString("id").ifBlank { return null }
                val tabsJson = json.optJSONArray("tabs") ?: JSONArray()
                val tabs = (0 until tabsJson.length()).mapNotNull { i ->
                    val t = tabsJson.optJSONObject(i) ?: return@mapNotNull null
                    val url = t.optString("url")
                    if (url.isBlank()) null
                    else SessionTab(url, t.optString("title", url))
                }
                return NamedSession(
                    id = id,
                    name = json.optString("name", "Session"),
                    tabs = tabs,
                    activeUrl = json.optString("activeUrl"),
                    createdAtMs = json.optLong("createdAtMs")
                )
            }
        }
    }

    private const val SESSION_PREFS = "sky_mcp_named_sessions"
    const val MAX_SESSIONS_PER_PROFILE = 50
    const val MAX_TABS_PER_SESSION = 100

    fun loadSessions(context: Context, profileId: String): List<NamedSession> {
        val raw = context.applicationContext
            .getSharedPreferences(SESSION_PREFS, Context.MODE_PRIVATE)
            .getString(profileId, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length())
            .mapNotNull { arr.optJSONObject(it)?.let(NamedSession::fromJson) }
    }

    fun saveSessions(context: Context, profileId: String, sessions: List<NamedSession>) {
        val arr = JSONArray()
        sessions.take(MAX_SESSIONS_PER_PROFILE).forEach { arr.put(it.toJson()) }
        context.applicationContext
            .getSharedPreferences(SESSION_PREFS, Context.MODE_PRIVATE)
            .edit().putString(profileId, arr.toString()).apply()
    }

    fun newSession(name: String, tabs: List<SessionTab>, activeUrl: String): NamedSession =
        NamedSession(
            id = "session_" + UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "Session" }.take(80),
            tabs = tabs.take(MAX_TABS_PER_SESSION),
            activeUrl = activeUrl,
            createdAtMs = System.currentTimeMillis()
        )

    /** Only http(s) tabs are saved/restored; pure for unit tests. */
    fun isRestorableUrl(url: String): Boolean {
        val scheme = url.trim().substringBefore(':', "").lowercase()
        return scheme == "http" || scheme == "https"
    }

    // ---- Screenshot diff ----

    data class DiffResult(
        val width: Int,
        val height: Int,
        val changedPixels: Int,
        val totalPixels: Int,
        val changedPercent: Double,
        val bounds: IntArray? // left, top, right, bottom inclusive; null = identical
    )

    /**
     * Pure pixel diff over ARGB arrays of equal size. A pixel counts as
     * changed when any channel differs by more than [threshold]
     * (anti-aliasing/render noise guard). Bounds are in the compared
     * bitmap's coordinate space.
     */
    fun diffPixels(
        a: IntArray, b: IntArray, width: Int, height: Int, threshold: Int = 16
    ): DiffResult {
        require(a.size == width * height && b.size == width * height) {
            "pixel arrays must be width*height"
        }
        var changed = 0
        var left = width; var top = height; var right = -1; var bottom = -1
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val pa = a[row + x]; val pb = b[row + x]
                if (pa == pb) continue
                val dr = abs(((pa shr 16) and 0xFF) - ((pb shr 16) and 0xFF))
                val dg = abs(((pa shr 8) and 0xFF) - ((pb shr 8) and 0xFF))
                val db = abs((pa and 0xFF) - (pb and 0xFF))
                if (maxOf(dr, dg, db) <= threshold) continue
                changed++
                if (x < left) left = x
                if (x > right) right = x
                if (y < top) top = y
                if (y > bottom) bottom = y
            }
        }
        val total = width * height
        return DiffResult(
            width = width, height = height,
            changedPixels = changed, totalPixels = total,
            changedPercent = if (total == 0) 0.0 else changed * 100.0 / total,
            bounds = if (changed == 0) null else intArrayOf(left, top, right, bottom)
        )
    }

    /** Baselines keyed by label; in-memory only, cleared on MCP stop. */
    private val baselines = ConcurrentHashMap<String, Bitmap>()
    const val MAX_BASELINES = 8

    fun putBaseline(label: String, bitmap: Bitmap): Boolean {
        if (!baselines.containsKey(label) && baselines.size >= MAX_BASELINES) return false
        baselines.put(label, bitmap)?.recycle()
        return true
    }

    fun baseline(label: String): Bitmap? = baselines[label]?.takeIf { !it.isRecycled }

    fun baselineLabels(): List<String> = baselines.keys.sorted()

    fun removeBaseline(label: String): Boolean =
        baselines.remove(label)?.also { it.recycle() } != null

    fun clearBaselines() {
        baselines.values.forEach { runCatching { it.recycle() } }
        baselines.clear()
    }
}

/**
 * On-device OCR backend. The ML Kit implementation lives in the
 * release/debug source sets (proprietary, bundled Latin model);
 * the fdroid build type gets a stub that reports unavailable so the
 * F-Droid variant stays free-software clean.
 */
object McpOcr {
    /** Recognized text, or null when OCR is unavailable in this build. */
    fun recognize(bitmap: Bitmap): String? = McpOcrImpl.recognize(bitmap)
    fun engineName(): String = McpOcrImpl.engineName()

    enum class ModelState { AVAILABLE, NOT_DOWNLOADED, UNAVAILABLE_BUILD, ERROR }

    data class ModelStatus(val state: ModelState, val detail: String)

    /** Exact user steps when OCR cannot run yet (Xi: no silent unavailable). */
    fun unavailableSteps(): String =
        "OCR model is not ready. Fix: open Sky Settings > MCP server > " +
            "OCR MODEL, tap 'Download OCR model' (needs Play services + " +
            "internet, one-time), wait until status shows 'Model available', " +
            "then retry ocr_screenshot. In the F-Droid build OCR is not " +
            "included at all; use the regular Sky build."

    fun modelStatus(
        context: android.content.Context,
        onResult: (ModelStatus) -> Unit
    ) = McpOcrImpl.modelStatus(context, onResult)

    /** Downloads the model; onProgress receives human status lines. */
    fun downloadModel(
        context: android.content.Context,
        onProgress: (String) -> Unit,
        onResult: (ModelStatus) -> Unit
    ) = McpOcrImpl.downloadModel(context, onProgress, onResult)
}
