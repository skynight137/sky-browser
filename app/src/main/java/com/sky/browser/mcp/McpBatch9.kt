package com.sky.browser.mcp

import java.util.concurrent.ConcurrentHashMap

/**
 * Batch-9 MCP helpers: pure search matching + line diff (unit-tested),
 * page-text baselines (in-memory, cleared on MCP stop like the
 * screenshot-diff baselines), and the compact-alias registry.
 *
 * Compact surface: the names in [COMPACT_ALIASES] are removed from
 * tools/list but MUST keep dispatching (breaking avoidance for agents
 * already calling them). Canonical replacements live in docs/MCP.md.
 */
object McpBatch9 {

    /** Unlisted dispatch aliases kept after the batch-9 compaction. */
    val COMPACT_ALIASES: List<String> = listOf(
        "pdf_print", "wait_for_selector", "screenshot_element",
        "screenshot_full_page", "screenshot_grid", "profile_search",
        "list_downloads", "delete_history", "delete_bookmark",
        "delete_profile"
    )

    // ---- Search matching (pure) ----

    /** Case-insensitive substring match against any field. */
    fun matchesQuery(query: String, vararg fields: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isBlank()) return false
        return fields.any { it.lowercase().contains(q) }
    }

    /**
     * Profile search semantics (profile_search / list_profiles query):
     * a purely numeric query is an exact/prefix name match, never a
     * profile-id hex substring; otherwise name/group substring.
     */
    fun profileMatches(query: String, name: String, group: String): Boolean {
        val q = query.trim()
        if (q.isBlank()) return false
        return if (q.all { it.isDigit() }) {
            name == q || name.startsWith(q)
        } else {
            matchesQuery(q, name, group)
        }
    }

    /** Tab search: title or URL substring, case-insensitive. */
    fun tabMatches(query: String, title: String, url: String): Boolean =
        matchesQuery(query, title, url)

    /** Bookmark search: title, URL, or folder substring. */
    fun bookmarkMatches(
        query: String, title: String, url: String, folder: String
    ): Boolean = matchesQuery(query, title, url, folder)

    /** Cookie search: cookie name or host/domain substring. */
    fun cookieMatches(query: String, name: String, domain: String): Boolean =
        matchesQuery(query, name, domain)

    /** True when a userscript declared @grant GM_cookie / GM.cookie. */
    fun hasCookieGrant(grants: List<String>): Boolean {
        if (grants.any { it.equals("none", ignoreCase = true) }) return false
        return grants.any {
            it.equals("GM_cookie", ignoreCase = true) ||
                it.equals("GM.cookie", ignoreCase = true)
        }
    }

    // ---- Page text diff (pure) ----

    data class TextDiff(
        val addedCount: Int,
        val removedCount: Int,
        val addedLines: List<String>,
        val removedLines: List<String>,
        val unchangedCount: Int,
        val baselineLines: Int,
        val currentLines: Int,
        val truncated: Boolean
    )

    const val MAX_DIFF_LINES = 20_000

    /**
     * Line diff as a multiset difference: a line present N times in the
     * baseline and M times now contributes |N-M| added/removed copies.
     * Order-insensitive by design (page text reflows); duplicate lines
     * are counted, not collapsed. Blank lines are ignored. Returned
     * line lists are capped at [cap] each; counts are always exact
     * over the (line-capped) inputs.
     */
    fun diffLines(baseline: String, current: String, cap: Int = 100): TextDiff {
        fun linesOf(text: String): List<String> =
            text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val baseAll = linesOf(baseline)
        val curAll = linesOf(current)
        val truncated = baseAll.size > MAX_DIFF_LINES ||
            curAll.size > MAX_DIFF_LINES
        val base = baseAll.take(MAX_DIFF_LINES)
        val cur = curAll.take(MAX_DIFF_LINES)
        val baseCounts = base.groupingBy { it }.eachCount()
        val curCounts = cur.groupingBy { it }.eachCount()
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        var unchanged = 0
        // Preserve first-seen order for stable, readable output.
        val seen = LinkedHashSet<String>()
        seen.addAll(base); seen.addAll(cur)
        for (line in seen) {
            val b = baseCounts[line] ?: 0
            val c = curCounts[line] ?: 0
            unchanged += minOf(b, c)
            repeat((c - b).coerceAtLeast(0)) { added += line }
            repeat((b - c).coerceAtLeast(0)) { removed += line }
        }
        val lineCap = cap.coerceIn(0, 1000)
        return TextDiff(
            addedCount = added.size,
            removedCount = removed.size,
            addedLines = added.take(lineCap),
            removedLines = removed.take(lineCap),
            unchangedCount = unchanged,
            baselineLines = base.size,
            currentLines = cur.size,
            truncated = truncated
        )
    }

    // ---- OCR region crop (pure) ----

    /**
     * Clamp a requested crop rect (image px) to the bitmap bounds.
     * Returns [x, y, width, height] of the intersection, or null when
     * the request has no positive size or does not overlap the image.
     */
    fun clampCrop(
        imageWidth: Int, imageHeight: Int,
        x: Int, y: Int, width: Int, height: Int
    ): IntArray? {
        if (width <= 0 || height <= 0 || imageWidth <= 0 || imageHeight <= 0) {
            return null
        }
        val x0 = x.coerceIn(0, imageWidth)
        val y0 = y.coerceIn(0, imageHeight)
        val x1 = (x.toLong() + width).coerceIn(0, imageWidth.toLong()).toInt()
        val y1 = (y.toLong() + height).coerceIn(0, imageHeight.toLong()).toInt()
        if (x1 <= x0 || y1 <= y0) return null
        return intArrayOf(x0, y0, x1 - x0, y1 - y0)
    }

    // ---- Page text baselines (in-memory, cleared on MCP stop) ----

    private val textBaselines = ConcurrentHashMap<String, String>()
    const val MAX_TEXT_BASELINES = 8
    const val MAX_TEXT_BASELINE_CHARS = 200_000

    fun putTextBaseline(label: String, text: String): Boolean {
        if (!textBaselines.containsKey(label) &&
            textBaselines.size >= MAX_TEXT_BASELINES
        ) return false
        textBaselines[label] = text.take(MAX_TEXT_BASELINE_CHARS)
        return true
    }

    fun textBaseline(label: String): String? = textBaselines[label]

    fun textBaselineLabels(): List<String> = textBaselines.keys.sorted()

    fun removeTextBaseline(label: String): Boolean =
        textBaselines.remove(label) != null

    fun clearTextBaselines() {
        textBaselines.clear()
    }
}
