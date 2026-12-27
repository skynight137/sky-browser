package com.sky.browser.mcp

import android.content.Context
import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Batch-5 MCP state/helpers: trace sessions, persistent tab groups
 * (prefs JSON per profile), profile export redaction, QR decode.
 * Tab groups are MCP-managed metadata (Sky has no native tab-group UI
 * yet): persisted per profile, tab ids pruned when tabs close. Trace
 * sessions are in-memory and cleared when MCP stops.
 */
object McpBatch5 {

    // ---- Trace sessions ----

    data class TraceSession(val tabId: String, val startedAtMs: Long)

    private val traces = ConcurrentHashMap<String, TraceSession>()

    fun traceStart(tabId: String): TraceSession {
        val session = TraceSession(tabId, System.currentTimeMillis())
        traces[tabId] = session
        return session
    }

    fun traceSession(tabId: String): TraceSession? = traces[tabId]

    fun traceStop(tabId: String): TraceSession? = traces.remove(tabId)

    fun clearTraces() = traces.clear()

    /**
     * Chrome Trace Event JSON from page performance entries (already
     * collected by the tool script) + native network/console logs.
     * Timestamps are microseconds relative to trace start. URLs are
     * query-stripped by the collectors; nothing is estimated.
     */
    fun buildTraceJson(
        startedAtMs: Long,
        endedAtMs: Long,
        pageEntries: JSONArray,
        network: List<McpPageLog.NetworkEntry>,
        console: List<McpPageLog.ConsoleEntry>
    ): JSONObject {
        val events = JSONArray()
        fun event(name: String, cat: String, atMs: Long, durMs: Long, args: JSONObject) {
            events.put(
                JSONObject()
                    .put("name", name.take(200))
                    .put("cat", cat)
                    .put("ph", if (durMs > 0) "X" else "i")
                    .put("ts", ((atMs - startedAtMs).coerceAtLeast(0)) * 1000)
                    .put("dur", durMs.coerceAtLeast(0) * 1000)
                    .put("pid", 1).put("tid", 1)
                    .put("args", args)
            )
        }
        for (i in 0 until pageEntries.length()) {
            val e = pageEntries.optJSONObject(i) ?: continue
            // Page entries carry startTime/duration relative to the
            // navigation time origin; the tool also returns the origin
            // epoch so they land on the same clock as native entries.
            val origin = e.optLong("originEpochMs", startedAtMs)
            event(
                e.optString("name", "entry"),
                e.optString("entryType", "page"),
                origin + e.optLong("startTimeMs"),
                e.optLong("durationMs"),
                JSONObject()
                    .put("initiatorType", e.optString("initiatorType"))
                    .put("transferSize", e.optLong("transferSize"))
            )
        }
        network.forEach { n ->
            if (n.atMs in startedAtMs..endedAtMs) {
                event(
                    n.url, "network", n.atMs, 0,
                    JSONObject().put("method", n.method)
                        .put("mainFrame", n.mainFrame)
                        .put("blocked", n.blocked)
                        .put("status", n.status ?: JSONObject.NULL)
                )
            }
        }
        console.forEach { c ->
            if (c.atMs in startedAtMs..endedAtMs) {
                event(
                    "console.${c.level.lowercase()}", "console", c.atMs, 0,
                    JSONObject().put("message", c.message.take(500))
                        .put("sourceDomain", c.sourceDomain ?: JSONObject.NULL)
                        .put("line", c.line)
                )
            }
        }
        return JSONObject()
            .put("traceEvents", events)
            .put("displayTimeUnit", "ms")
            .put(
                "metadata", JSONObject()
                    .put("source", "Sky Browser MCP trace")
                    .put("startedAtMs", startedAtMs)
                    .put("endedAtMs", endedAtMs)
                    .put("eventCount", events.length())
                    .put(
                        "note", "Performance entries + in-memory network/console " +
                            "logs; WebView has no CDP tracing, so no renderer " +
                            "internals. Query strings stripped."
                    )
            )
    }

    // ---- Tab groups (persisted prefs, per profile) ----

    data class TabGroup(
        val id: String,
        val name: String,
        val color: String,
        val tabIds: List<String>,
        val createdAtMs: Long
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("name", name).put("color", color)
            .put("tabIds", JSONArray(tabIds))
            .put("createdAtMs", createdAtMs)

        companion object {
            fun fromJson(json: JSONObject): TabGroup? {
                val id = json.optString("id").ifBlank { return null }
                val tabs = json.optJSONArray("tabIds") ?: JSONArray()
                return TabGroup(
                    id = id,
                    name = json.optString("name", "Group"),
                    color = json.optString("color", "blue"),
                    tabIds = (0 until tabs.length()).map { tabs.optString(it) }
                        .filter { it.isNotBlank() },
                    createdAtMs = json.optLong("createdAtMs")
                )
            }
        }
    }

    private const val GROUP_PREFS = "sky_mcp_tab_groups"
    const val MAX_GROUPS_PER_PROFILE = 50

    fun loadGroups(context: Context, profileId: String): List<TabGroup> {
        val raw = context.applicationContext
            .getSharedPreferences(GROUP_PREFS, Context.MODE_PRIVATE)
            .getString(profileId, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(TabGroup::fromJson) }
    }

    fun saveGroups(context: Context, profileId: String, groups: List<TabGroup>) {
        val arr = JSONArray()
        groups.take(MAX_GROUPS_PER_PROFILE).forEach { arr.put(it.toJson()) }
        context.applicationContext
            .getSharedPreferences(GROUP_PREFS, Context.MODE_PRIVATE)
            .edit().putString(profileId, arr.toString()).apply()
    }

    fun newGroup(name: String, color: String, tabIds: List<String>): TabGroup = TabGroup(
        id = "group_" + UUID.randomUUID().toString(),
        name = name.trim().ifBlank { "Group" }.take(80),
        color = color.trim().lowercase().ifBlank { "blue" }.take(24),
        tabIds = tabIds.distinct(),
        createdAtMs = System.currentTimeMillis()
    )

    /** Drop tab ids that no longer exist; pure for unit tests. */
    fun pruneGroups(groups: List<TabGroup>, liveTabIds: Set<String>): List<TabGroup> =
        groups.map { it.copy(tabIds = it.tabIds.filter { id -> id in liveTabIds }) }

    // ---- Profile export redaction ----

    /**
     * Proxy URL with credentials removed: scheme://host:port only.
     * Export files are meant to be shared/moved; a proxy password must
     * never ride along. Returns null for blank/invalid.
     */
    fun redactProxyUrl(raw: String): String? {
        val parsed = com.sky.browser.privacy.ProfileProxyManager.parseProxyUrl(raw.trim())
            ?: return null
        return "${parsed.scheme}://${parsed.host}:${parsed.port}"
    }

    /** Sanitize an export/trace filename: basename, safe chars, suffix. */
    fun sanitizeFilename(raw: String?, fallback: String, suffix: String): String {
        val base = (raw ?: "").substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_', ' ')
            .take(80)
            .ifBlank { fallback }
        return if (base.lowercase().endsWith(suffix)) base else "$base$suffix"
    }

    // ---- QR decode (ZXing core, Apache-2.0, F-Droid safe) ----

    data class QrResult(val text: String, val format: String)

    /** Decode a QR/barcode from a bitmap; null when none found. */
    fun decodeQr(bitmap: Bitmap): QrResult? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val source = RGBLuminanceSource(width, height, pixels)
        val binary = BinaryBitmap(HybridBinarizer(source))
        val hints = mapOf(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.POSSIBLE_FORMATS to listOf(
                BarcodeFormat.QR_CODE, BarcodeFormat.AZTEC,
                BarcodeFormat.DATA_MATRIX, BarcodeFormat.PDF_417
            )
        )
        val result = runCatching { MultiFormatReader().decode(binary, hints) }.getOrNull()
            ?: runCatching {
                // Inverted (light-on-dark) codes: retry inverted source.
                val inverted = BinaryBitmap(HybridBinarizer(source.invert()))
                MultiFormatReader().decode(inverted, hints)
            }.getOrNull()
            ?: return null
        return QrResult(result.text ?: "", result.barcodeFormat?.name ?: "QR_CODE")
    }
}
