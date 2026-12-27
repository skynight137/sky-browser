package com.sky.browser.mcp

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory per-tab network/console capture for the MCP network_log and
 * console_log tools. Recorded only while the MCP server is enabled and
 * never for private tabs; nothing is persisted. URLs are stored without
 * query/fragment (tokens live there), console messages are capped.
 */
object McpPageLog {

    private const val CAP_PER_TAB = 200
    private const val MAX_MESSAGE_CHARS = 500

    data class NetworkEntry(
        val atMs: Long, val method: String, val url: String,
        val mainFrame: Boolean, val blocked: Boolean,
        // Sanitised request headers (credential headers dropped) and
        // the response status when Sky itself produced it (blocked /
        // mocked). Passthrough status is unknown to WebView: null,
        // never estimated. Both feed har_export.
        val requestHeaders: Map<String, String> = emptyMap(),
        val status: Int? = null
    ) {
        fun toJson() = JSONObject()
            .put("atMs", atMs).put("method", method).put("url", url)
            .put("mainFrame", mainFrame).put("blocked", blocked)
            .put("status", status ?: JSONObject.NULL)
    }

    data class ConsoleEntry(
        val atMs: Long, val level: String, val message: String,
        val sourceDomain: String?, val line: Int
    ) {
        fun toJson() = JSONObject()
            .put("atMs", atMs).put("level", level).put("message", message)
            .put("sourceDomain", sourceDomain ?: JSONObject.NULL).put("line", line)
    }

    private val network = ConcurrentHashMap<String, ArrayDeque<NetworkEntry>>()
    private val console = ConcurrentHashMap<String, ArrayDeque<ConsoleEntry>>()

    private fun <T> push(map: ConcurrentHashMap<String, ArrayDeque<T>>, tabId: String, entry: T) {
        val deque = map.getOrPut(tabId) { ArrayDeque() }
        synchronized(deque) {
            deque.addLast(entry)
            while (deque.size > CAP_PER_TAB) deque.removeFirst()
        }
    }

    fun recordNetwork(
        tabId: String, method: String, url: String, mainFrame: Boolean,
        blocked: Boolean, requestHeaders: Map<String, String>? = null,
        status: Int? = null
    ) {
        if (!McpSettings.state.value.enabled) return
        push(network, tabId, NetworkEntry(
            System.currentTimeMillis(), method, stripQuery(url), mainFrame,
            blocked, McpCapture.sanitizeHeaders(requestHeaders), status
        ))
    }

    fun recordConsole(tabId: String, level: String, message: String, source: String?, line: Int) {
        if (!McpSettings.state.value.enabled) return
        push(console, tabId, ConsoleEntry(
            System.currentTimeMillis(), level,
            message.take(MAX_MESSAGE_CHARS), McpLog.domainOf(source ?: ""), line
        ))
    }

    /** Raw entries for har_export (headers/status included). */
    fun networkEntries(tabId: String, limit: Int): List<NetworkEntry> {
        val deque = network[tabId] ?: return emptyList()
        return synchronized(deque) { deque.toList() }.takeLast(limit)
    }

    fun networkJson(tabId: String, limit: Int): JSONArray {
        val deque = network[tabId] ?: return JSONArray()
        val items = synchronized(deque) { deque.toList() }.takeLast(limit)
        return JSONArray().also { arr -> items.forEach { arr.put(it.toJson()) } }
    }

    fun consoleJson(tabId: String, limit: Int): JSONArray {
        val deque = console[tabId] ?: return JSONArray()
        val items = synchronized(deque) { deque.toList() }.takeLast(limit)
        return JSONArray().also { arr -> items.forEach { arr.put(it.toJson()) } }
    }

    /** Last network request time for a tab (wait_for_network_idle). */
    fun lastNetworkAt(tabId: String): Long? {
        val deque = network[tabId] ?: return null
        return synchronized(deque) { deque.lastOrNull()?.atMs }
    }

    fun networkCount(tabId: String): Int {
        val deque = network[tabId] ?: return 0
        return synchronized(deque) { deque.size }
    }

    fun clear(tabId: String) {
        network.remove(tabId)
        console.remove(tabId)
    }

    internal fun stripQuery(url: String): String =
        url.substringBefore('?').substringBefore('#').take(500)
}
