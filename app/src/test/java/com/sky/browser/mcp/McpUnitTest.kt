package com.sky.browser.mcp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Robolectric provides a real org.json implementation (android.jar stubs throw).
@RunWith(RobolectricTestRunner::class)
class McpUnitTest {

    @Test
    fun catalogueHasAllTools() {
        val names = McpServer.toolNames()
        assertEquals(
            listOf(
                "list_tabs", "open_tab", "close_tab", "navigate", "reload", "back", "forward",
                "get_page_text", "get_html", "screenshot", "evaluate_js",
                "list_profiles", "switch_profile", "get_cookies", "set_cookies",
                "activate_tab", "click", "type_text", "scroll", "wait_for",
                "query_selector", "find_in_page", "download", "list_downloads",
                "upload_file", "list_history", "delete_history",
                "list_bookmarks", "add_bookmark", "delete_bookmark",
                "network_log", "console_log",
                "press_key", "hover", "drag", "select_option", "set_checked",
                "get_attribute", "set_attribute", "get_storage", "set_storage",
                "remove_storage", "clear_storage", "pdf_print", "reader_mode",
                "translate", "block_domain", "unblock_domain",
                "list_blocked_domains", "set_proxy", "set_user_agent", "clear_data",
                "get_text_content", "inner_html", "wait_for_navigation",
                "wait_for_network_idle", "intercept_request", "emulate_device",
                "set_geolocation", "set_timezone", "get_clipboard",
                "set_clipboard", "dialog_handle", "frame_query",
                "shadow_dom_query", "performance_metrics",
                "accessibility_tree", "save_page"
            ),
            names
        )
    }

    @Test
    fun initializeNegotiatesProtocolAndIssuesSession() {
        val (status, body, session) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","clientInfo":{"name":"test"}}}""",
            null
        ) { _, _ -> JSONObject() }
        assertEquals(200, status)
        assertNotNull(session)
        val result = JSONObject(body!!).getJSONObject("result")
        assertEquals("2025-03-26", result.getString("protocolVersion"))
        assertEquals("sky-browser", result.getJSONObject("serverInfo").getString("name"))
    }

    @Test
    fun initializeFallsBackForUnknownProtocol() {
        val (_, body, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"1999-01-01"}}""",
            null
        ) { _, _ -> JSONObject() }
        assertEquals(
            "2025-06-18",
            JSONObject(body!!).getJSONObject("result").getString("protocolVersion")
        )
    }

    @Test
    fun notificationGets202NoBody() {
        val (status, body, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""", "sess"
        ) { _, _ -> JSONObject() }
        assertEquals(202, status)
        assertNull(body)
    }

    private fun newSession(): String {
        val (_, _, session) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""",
            null
        ) { _, _ -> JSONObject() }
        return session!!
    }

    @Test
    fun toolsRequireIssuedSession() {
        val (noSessionStatus, _, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":3,"method":"tools/list"}""", null
        ) { _, _ -> JSONObject() }
        assertEquals(404, noSessionStatus)

        val (forgedStatus, _, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":4,"method":"tools/list"}""", "forged-session"
        ) { _, _ -> JSONObject() }
        assertEquals(404, forgedStatus)

        val (okStatus, _, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":5,"method":"tools/list"}""", newSession()
        ) { _, _ -> JSONObject() }
        assertEquals(200, okStatus)
    }

    @Test
    fun toolsCallRoutesNameAndArguments() {
        var seenName: String? = null
        var seenUrl: String? = null
        val (_, body, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"navigate","arguments":{"url":"https://example.com"}}}""",
            newSession()
        ) { name, args ->
            seenName = name
            seenUrl = args.optString("url")
            JSONObject().put("content", org.json.JSONArray()).put("isError", false)
        }
        assertEquals("navigate", seenName)
        assertEquals("https://example.com", seenUrl)
        assertEquals(7, JSONObject(body!!).getInt("id"))
    }

    @Test
    fun unknownMethodAndParseError() {
        val (_, body, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":2,"method":"nope"}""", newSession()
        ) { _, _ -> JSONObject() }
        assertEquals(-32601, JSONObject(body!!).getJSONObject("error").getInt("code"))

        val (status, parseBody, _) = McpServer.dispatch("not json", null) { _, _ -> JSONObject() }
        assertEquals(400, status)
        assertTrue(parseBody!!.contains("-32700"))
    }

    @Test
    fun logWritesAreCoalescedOffCallerThread() {
        // Hammer: 50 log calls must not synchronously emit state/prefs
        // per call; one debounced flush lands them newest-first.
        val marker = "coalesce-probe-${System.nanoTime()}"
        repeat(50) {
            McpSettings.log(McpLogEntry(System.currentTimeMillis(), "$marker-$it", true, 1))
        }
        assertTrue(
            "log must not flush synchronously on caller thread",
            McpSettings.state.value.log.none { it.tool.contains(marker) }
        )
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline &&
            McpSettings.state.value.log.count { it.tool.contains(marker) } < 50
        ) Thread.sleep(50)
        val landed = McpSettings.state.value.log.filter { it.tool.contains(marker) }
        assertEquals(50, landed.size)
        assertTrue(landed.first().tool.endsWith("$marker-49"))
        assertTrue(landed.last().tool.endsWith("$marker-0"))
    }

    @Test
    fun logKeepsDomainOnlyAndSanitizesErrors() {
        assertEquals("google.com", McpLog.domainOf("https://www.google.com/search?q=secret#x"))
        assertEquals("example.com", McpLog.domainOf("https://user:pw@example.com:8443/a?b=c"))
        assertNull(McpLog.domainOf("about:blank"))
        assertNull(McpLog.domainOf(""))
        val err = McpLog.sanitizeError("failed https://www.google.com/search?q=token123 badly")
        assertEquals("failed google.com badly", err)
        assertEquals("A B", McpLog.cleanTitle("  A\n  B  "))
    }

    @Test
    fun logEntryJsonRoundTripHasNoUrlFields() {
        val entry = McpLogEntry(123L, "screenshot", false, 42, "google.com", "Google",
            "Tab WebView is not loaded", foreground = false)
        val json = McpLog.entriesToJson(listOf(entry)).toString()
        assertTrue(!json.contains("http"))
        val back = McpLog.entriesFromJson(json).single()
        assertEquals(entry, back)
        assertTrue(entry.toLine().contains("screenshot FAIL 42ms bg google.com"))
    }

    @Test
    fun pageLogStripsQueryAndCaps() {
        assertEquals(
            "https://example.com/a",
            McpPageLog.stripQuery("https://example.com/a?token=secret#frag")
        )
        McpPageLog.clear("tab-test")
        // Recording is gated on MCP enabled; disabled by default in tests,
        // so buffers stay empty and never leak page activity.
        McpPageLog.recordNetwork("tab-test", "GET", "https://example.com/?q=1", true, false)
        McpPageLog.recordConsole("tab-test", "ERROR", "boom", "https://example.com/x", 3)
        assertEquals(0, McpPageLog.networkJson("tab-test", 10).length())
        assertEquals(0, McpPageLog.consoleJson("tab-test", 10).length())
    }

    @Test
    fun registryLatestComposedInstanceWinsAndStaleUnregisterIsIgnored() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val stale = android.webkit.WebView(context)
        val live = android.webkit.WebView(context)
        McpRegistry.registerTab("tab-registry", "default_personal", false, stale)
        // AndroidView update re-registers the actually-composed instance.
        McpRegistry.registerTab("tab-registry", "default_personal", false, live)
        assertTrue(McpRegistry.tab("tab-registry")?.webView() === live)
        // Old instance onRelease must not evict the live registration.
        McpRegistry.unregisterTab("tab-registry", stale)
        assertTrue(McpRegistry.tab("tab-registry")?.webView() === live)
        McpRegistry.unregisterTab("tab-registry", live)
        assertNull(McpRegistry.tab("tab-registry"))
    }

    @Test
    fun registryTracksActivityResumedForBackgroundErrors() {
        McpRegistry.setActivityResumed(false)
        assertEquals(false, McpRegistry.activityResumed)
        McpRegistry.setActivityResumed(true)
        assertEquals(true, McpRegistry.activityResumed)
        McpRegistry.setActivityResumed(false)
    }

    @Test
    fun interceptPatternMatching() {
        assertTrue(McpIntercept.matches("api/users", "https://x.com/api/users?page=1"))
        assertTrue(!McpIntercept.matches("api/users", "https://x.com/api/groups"))
        assertTrue(McpIntercept.matches("*.example.com/*", "https://a.example.com/x/y"))
        assertTrue(McpIntercept.matches("*api*users*", "https://x.com/api/v1/users"))
        assertTrue(!McpIntercept.matches("*.example.com/*", "https://example.org/x"))
        assertTrue(!McpIntercept.matches("", "https://example.com/"))
        // Regex metacharacters in literal parts are not regex.
        assertTrue(!McpIntercept.matches("a+b", "https://x.com/aab"))
        assertTrue(McpIntercept.matches("a+b", "https://x.com/a+b"))
    }

    @Test
    fun interceptRulesPerProfileAndListHidesBody() {
        McpIntercept.clearAll()
        McpIntercept.add("p1", McpIntercept.Rule("api", "mock", 201, "{\"secret\":1}", "application/json"))
        McpIntercept.add("p1", McpIntercept.Rule("api", "mock", 202, "{}", "application/json"))
        McpIntercept.add("p2", McpIntercept.Rule("ads", "block"))
        assertEquals(1, McpIntercept.list("p1").size) // same pattern+mode replaces
        assertEquals(202, McpIntercept.list("p1")[0].status)
        val json = McpIntercept.listJson("p1").toString()
        assertTrue(!json.contains("secret"))
        assertTrue(json.contains("bodyChars"))
        McpIntercept.remove("p1", "api")
        assertEquals(0, McpIntercept.list("p1").size)
        assertEquals(1, McpIntercept.list("p2").size)
        McpIntercept.clearAll()
        assertEquals(0, McpIntercept.list("p2").size)
        // Inert while MCP disabled (default in tests).
        McpIntercept.add("p1", McpIntercept.Rule("api", "block"))
        assertNull(McpIntercept.responseFor("p1", "https://x.com/api"))
        McpIntercept.clearAll()
    }

    @Test
    fun overrideScriptBuilders() {
        val geo = McpOverrides.geolocationScript(-6.2, 106.8, 25.0)
        assertTrue(geo.contains("latitude:-6.2"))
        assertTrue(geo.contains("getCurrentPosition"))
        assertTrue(geo.contains("watchPosition"))
        val tz = McpOverrides.timezoneScript("Asia/Jakarta")
        assertTrue(tz.contains("Asia\\/Jakarta"))
        assertTrue(tz.contains("getTimezoneOffset"))
        assertTrue(tz.contains("resolvedOptions"))
        assertTrue(McpOverrides.clearTimezoneScript().contains("__skyMcpTzOrig"))
        assertTrue(McpOverrides.clearGeolocationScript().contains("__skyMcpGeoOrig"))
        val emu = McpOverrides.emulationScript(390, 0.0, true)
        assertTrue(emu.contains("width=390"))
        // Exact width: scale computed as deviceCssWidth/width in-page,
        // not 1/deviceScaleFactor (gave 360/720 for width 390 live).
        assertTrue(emu.contains("window.screen.width"))
        assertTrue(emu.contains("/390"))
        assertTrue(emu.contains("initial-scale="))
        assertTrue(McpOverrides.emulationScript(390, 0.923, true).contains("var scale=0.923"))
    }

    @Test
    fun archiveFilenameSanitized() {
        assertEquals("page.mhtml", McpOverrides.sanitizeArchiveFilename("page"))
        assertEquals("page.mhtml", McpOverrides.sanitizeArchiveFilename("../page.mhtml"))
        assertEquals("a_b_c.mhtml", McpOverrides.sanitizeArchiveFilename("a b:c"))
        assertEquals("sky-page.mhtml", McpOverrides.sanitizeArchiveFilename(""))
        assertEquals("sky-page.mhtml", McpOverrides.sanitizeArchiveFilename(null))
        assertTrue(!McpOverrides.sanitizeArchiveFilename("../../etc/passwd").contains("/"))
    }

    @Test
    fun dialogDecisionInertWhenMcpDisabled() {
        McpOverrides.clearAll()
        McpOverrides.setDialogPolicy("p1", "accept", "hello")
        // MCP disabled by default in tests: existing UI must win.
        assertNull(McpOverrides.dialogDecision("p1", "confirm", "https://example.com/", "sure?"))
        assertEquals("accept", McpOverrides.dialogState("p1")?.policy)
        McpOverrides.clearAll()
        assertNull(McpOverrides.dialogState("p1"))
    }
}
