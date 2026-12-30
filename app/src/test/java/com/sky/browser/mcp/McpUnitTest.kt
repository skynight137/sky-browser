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
                "query_selector", "find_in_page", "download",
                "upload_file", "list_history",
                "list_bookmarks", "add_bookmark",
                "network_log", "console_log",
                "press_key", "hover", "drag", "select_option", "set_checked",
                "get_attribute", "set_attribute", "get_storage", "set_storage",
                "remove_storage", "clear_storage", "reader_mode",
                "translate", "block_domain", "unblock_domain",
                "list_blocked_domains", "set_proxy", "set_user_agent", "clear_data",
                "get_text_content", "inner_html", "wait_for_navigation",
                "wait_for_network_idle", "intercept_request", "emulate_device",
                "set_geolocation", "set_timezone", "get_clipboard",
                "set_clipboard", "dialog_handle", "frame_query",
                "shadow_dom_query", "performance_metrics",
                "accessibility_tree", "save_page",
                "record_video",
                "har_export", "websocket_log", "service_worker",
                "cache_storage", "indexeddb", "permission_state",
                "device_info", "print_to_pdf", "find_elements", "assert",
                "trace", "coverage", "memory_snapshot", "cpu_throttle",
                "network_throttle", "offline_mode", "clear_all_data",
                "export_profile", "import_profile", "export_profile_bundle",
                "import_profile_bundle", "tab_group",
                "reading_list", "share_page", "voice_search", "qr_scan",
                "extract_links", "extract_images", "extract_tables",
                "extract_metadata", "form_fill", "swipe", "zoom",
                "media_control", "download_manage", "tab_duplicate",
                "selection", "http_request", "ssl_info",
                "create_profile", "rename_profile",
                "clone_profile", "userscript_manage", "element_picker",
                "named_session", "screenshot_diff", "ocr_screenshot", "bulk_action",
                "page_snapshot", "download_to_agent",
                "scroll_to_element", "highlight_element", "tab_search",
                "bookmark_search", "cookie_search", "ocr_region",
                "userscript_run_once", "page_text_diff"
            ),
            names
        )
        assertEquals(123, names.size)
    }

    @Test
    fun profileNameValidation() {
        assertEquals("Work", McpBatch6.validProfileName("  Work  "))
        assertNull(McpBatch6.validProfileName(""))
        assertNull(McpBatch6.validProfileName("   "))
        assertNull(McpBatch6.validProfileName(null))
        assertNull(McpBatch6.validProfileName("x".repeat(81)))
        assertNull(McpBatch6.validProfileName("bad\u0007name"))
    }

    @Test
    fun deleteProfileGuards() {
        // Happy path: confirmed, not active/locked/default, not last.
        assertNull(McpBatch6.deleteProfileRefusal(
            confirm = true, profileCount = 3,
            isActive = false, isLocked = false, isDefault = false))
        // Confirm gate first.
        assertTrue(McpBatch6.deleteProfileRefusal(
            confirm = false, profileCount = 3,
            isActive = false, isLocked = false, isDefault = false)!!
            .contains("confirm=true"))
        // Last profile.
        assertTrue(McpBatch6.deleteProfileRefusal(
            confirm = true, profileCount = 1,
            isActive = false, isLocked = false, isDefault = false)!!
            .contains("last"))
        // Active profile.
        assertTrue(McpBatch6.deleteProfileRefusal(
            confirm = true, profileCount = 3,
            isActive = true, isLocked = false, isDefault = false)!!
            .contains("active"))
        // Locked profile.
        assertTrue(McpBatch6.deleteProfileRefusal(
            confirm = true, profileCount = 3,
            isActive = false, isLocked = true, isDefault = false)!!
            .contains("locked"))
        // Protected default.
        assertTrue(McpBatch6.deleteProfileRefusal(
            confirm = true, profileCount = 3,
            isActive = false, isLocked = false, isDefault = true)!!
            .contains("default"))
    }

    @Test
    fun httpRequestHygiene() {
        assertEquals("GET", McpBatch6.validHttpMethod(null))
        assertEquals("POST", McpBatch6.validHttpMethod("post"))
        assertNull(McpBatch6.validHttpMethod("TRACE"))
        assertTrue(McpBatch6.isForbiddenRequestHeader("Cookie"))
        assertTrue(McpBatch6.isForbiddenRequestHeader("host"))
        assertTrue(!McpBatch6.isForbiddenRequestHeader("X-Custom"))
        assertEquals(
            "session=<redacted>",
            McpBatch6.sanitizeResponseHeader(
                "Set-Cookie", "session=secretvalue; Path=/; HttpOnly"))
        assertEquals(
            "text/html",
            McpBatch6.sanitizeResponseHeader("Content-Type", "text/html"))
    }

    @Test
    fun zoomClamp() {
        assertEquals(25, McpBatch6.clampZoomPercent(1))
        assertEquals(100, McpBatch6.clampZoomPercent(100))
        assertEquals(500, McpBatch6.clampZoomPercent(9999))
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

    @Test
    fun batch4FilenameSanitized() {
        assertEquals("a_b.pdf", McpCapture.sanitizeFilename("a b", "sky", ".pdf"))
        assertEquals("x.mp4", McpCapture.sanitizeFilename("../x.mp4", "sky", ".mp4"))
        assertEquals("sky.har", McpCapture.sanitizeFilename("", "sky", ".har"))
        assertTrue(!McpCapture.sanitizeFilename("../../etc/passwd", "sky", ".pdf").contains("/"))
    }

    @Test
    fun harExportHonestUnknownsAndSanitizedHeaders() {
        val entries = listOf(
            McpPageLog.NetworkEntry(
                1_700_000_000_000L, "GET", "https://example.com/a", true, false,
                McpCapture.sanitizeHeaders(
                    mapOf(
                        "Authorization" to "Bearer secret",
                        "Cookie" to "sid=secret",
                        // Referer = page URL with query (e2e batch4 leak):
                        // query/fragment must be stripped, header kept.
                        "Referer" to "https://example.com/?q=secret#frag",
                        "Accept" to "text/html"
                    )
                ),
                status = null
            ),
            McpPageLog.NetworkEntry(
                1_700_000_001_000L, "POST", "https://example.com/api", false, true,
                emptyMap(), status = 403
            )
        )
        val har = McpCapture.buildHar(entries, "https://example.com/?q=secret", "Example")
        val text = har.toString()
        assertTrue(!text.contains("secret"))
        val log = har.getJSONObject("log")
        assertEquals("1.2", log.getString("version"))
        val first = log.getJSONArray("entries").getJSONObject(0)
        // Passthrough status unknown = 0, never estimated.
        assertEquals(0, first.getJSONObject("response").getInt("status"))
        assertEquals(-1, first.getInt("time"))
        val headers = first.getJSONObject("request").getJSONArray("headers")
        assertEquals(2, headers.length())
        val headerMap = (0 until headers.length()).associate {
            headers.getJSONObject(it).getString("name") to
                headers.getJSONObject(it).getString("value")
        }
        assertEquals("text/html", headerMap["accept"])
        assertEquals("https://example.com/", headerMap["referer"])
        val second = log.getJSONArray("entries").getJSONObject(1)
        assertEquals(403, second.getJSONObject("response").getInt("status"))
        assertTrue(log.getString("_skyNote").contains("unknown"))
    }

    @Test
    fun webSocketHookScriptCapsAndStrips() {
        val script = McpCapture.webSocketHookScript()
        assertTrue(script.contains("__skyMcpWsHook"))
        assertTrue(script.contains("message-in"))
        assertTrue(script.contains("message-out"))
        assertTrue(script.contains("slice(0,200)"))
        assertTrue(script.contains("split('?')[0]"))
        // Push resolves the log array dynamically so a reader clear
        // cannot orphan the hook closure (e2e batch4: events after
        // clear=true were lost).
        assertTrue(
            script.contains("var log=window.__skyMcpWs=window.__skyMcpWs||[]") &&
                script.contains("enumerable:false")
        )
    }

    @Test
    fun argbToI420Layout() {
        // 2x2 solid red: Y ~82 (limited range), U ~90, V ~240.
        val red = (0xFF shl 24) or (0xFF shl 16)
        val i420 = McpCapture.argbToI420(intArrayOf(red, red, red, red), 2, 2)
        assertEquals(6, i420.size)
        val y = i420[0].toInt() and 0xFF
        val u = i420[4].toInt() and 0xFF
        val v = i420[5].toInt() and 0xFF
        assertTrue(y in 75..90)
        assertTrue(u in 80..100)
        assertTrue(v in 230..240)
        // Solid white: Y=235, chroma neutral 128.
        val white = -1
        val w = McpCapture.argbToI420(intArrayOf(white, white, white, white), 2, 2)
        assertEquals(235, w[0].toInt() and 0xFF)
        assertEquals(128, w[4].toInt() and 0xFF)
        assertEquals(128, w[5].toInt() and 0xFF)
    }

    @Test
    fun batch5Helpers() {
        // Proxy credentials never exported.
        assertEquals(
            "http://proxy.example:8080",
            McpBatch5.redactProxyUrl("http://user:secret@proxy.example:8080")
        )
        assertNull(McpBatch5.redactProxyUrl(""))
        assertEquals(
            "sky-trace.json",
            McpBatch5.sanitizeFilename("../sky-trace", "sky-trace", ".json")
        )
        // Tab groups prune dead tabs.
        val group = McpBatch5.newGroup("Work", "blue", listOf("a", "dead"))
        val pruned = McpBatch5.pruneGroups(listOf(group), setOf("a"))
        assertEquals(listOf("a"), pruned.single().tabIds)
        // Trace JSON: relative microsecond timestamps, network filtered.
        val trace = McpBatch5.buildTraceJson(
            startedAtMs = 1_000, endedAtMs = 2_000,
            pageEntries = org.json.JSONArray().put(
                JSONObject().put("name", "https://example.com/")
                    .put("entryType", "navigation")
                    .put("originEpochMs", 900)
                    .put("startTimeMs", 200).put("durationMs", 100)
            ),
            network = listOf(
                McpPageLog.NetworkEntry(1_500, "GET", "https://example.com/", true, false),
                McpPageLog.NetworkEntry(500, "GET", "https://old.example/", true, false)
            ),
            console = emptyList()
        )
        val events = trace.getJSONArray("traceEvents")
        assertEquals(2, events.length())
        assertEquals(100_000L, events.getJSONObject(0).getLong("ts"))
        // CPU/offline override scripts carry the factor/state.
        assertTrue(McpOverrides.cpuThrottleScript(4.0).contains("rate=4.0"))
        assertTrue(McpOverrides.offlineScript(true).contains("'offline'"))
        assertTrue(McpOverrides.offlineScript(false).contains("'online'"))
    }

    @Test
    fun clipboardNoteDistinguishesFocusStates() {
        assertTrue(McpTools.clipboardNote(false, true, true).contains("capped"))
        assertTrue(McpTools.clipboardNote(true, false, false).contains("background-read"))
        // Redmi foreground bug: resumed but window unfocused reads empty.
        assertTrue(McpTools.clipboardNote(true, false, true).contains("window focus"))
        assertTrue(McpTools.clipboardNote(true, true, true).contains("MIUI"))
    }

    @Test
    fun qrDecodeRoundTrip() {
        val bitmap = com.sky.browser.ui.components.QrCodeGenerator
            .generateBitmap("https://example.com/sky-qr", targetSizePx = 512)
        assertNotNull(bitmap)
        val decoded = McpBatch5.decodeQr(bitmap!!)
        assertEquals("https://example.com/sky-qr", decoded?.text)
        assertEquals("QR_CODE", decoded?.format)
    }

    @Test
    fun screenshotDiffMath() {
        val white = IntArray(100) { 0xFFFFFFFF.toInt() }
        val same = McpBatch7.diffPixels(white, white.copyOf(), 10, 10)
        assertEquals(0, same.changedPixels)
        assertNull(same.bounds)
        val changed = white.copyOf()
        changed[2 * 10 + 3] = 0xFF000000.toInt()
        changed[5 * 10 + 7] = 0xFF000000.toInt()
        val diff = McpBatch7.diffPixels(white, changed, 10, 10)
        assertEquals(2, diff.changedPixels)
        assertEquals(2.0, diff.changedPercent, 0.001)
        assertEquals(listOf(3, 2, 7, 5), diff.bounds!!.toList())
        // Sub-threshold noise does not count.
        val noisy = white.copyOf()
        noisy[0] = 0xFFF0F0F0.toInt()
        assertEquals(0, McpBatch7.diffPixels(white, noisy, 10, 10).changedPixels)
    }

    @Test
    fun namedSessionJsonRoundTrip() {
        val session = McpBatch7.newSession(
            "  Work  ",
            listOf(
                McpBatch7.SessionTab("https://example.com/", "Example"),
                McpBatch7.SessionTab("https://sky.example/x", "Sky")
            ),
            "https://example.com/"
        )
        assertEquals("Work", session.name)
        val restored = McpBatch7.NamedSession.fromJson(session.toJson())
        assertEquals(session.id, restored?.id)
        assertEquals(2, restored?.tabs?.size)
        assertEquals("https://sky.example/x", restored?.tabs?.get(1)?.url)
        assertTrue(McpBatch7.isRestorableUrl("https://example.com"))
        assertTrue(!McpBatch7.isRestorableUrl("file:///etc/passwd"))
        assertTrue(!McpBatch7.isRestorableUrl("javascript:alert(1)"))
        assertTrue(!McpBatch7.isRestorableUrl(""))
    }

    @Test
    fun portValidation() {
        assertEquals(8931, McpSettings.validPort("8931"))
        assertEquals(1024, McpSettings.validPort(1024))
        assertEquals(65535, McpSettings.validPort(65535))
        assertNull(McpSettings.validPort(1023))
        assertNull(McpSettings.validPort(65536))
        assertNull(McpSettings.validPort("abc"))
        assertNull(McpSettings.validPort(""))
        assertNull(McpSettings.validPort(null))
    }

    @Test
    fun compactAliasesUnlistedButRegistered() {
        // Batch-9 compaction: 125 + 8 new - 10 unlisted = 123 listed.
        // The 10 old names must stay out of tools/list (dispatch
        // aliases are verified e2e; here we pin the registry).
        val names = McpServer.toolNames()
        assertEquals(10, McpBatch9.COMPACT_ALIASES.size)
        for (alias in McpBatch9.COMPACT_ALIASES) {
            assertTrue("$alias must not be listed", alias !in names)
        }
        for (tool in listOf(
            "scroll_to_element", "highlight_element", "tab_search",
            "bookmark_search", "cookie_search", "ocr_region",
            "userscript_run_once", "page_text_diff",
            // canonical compact targets stay listed
            "print_to_pdf", "wait_for", "screenshot", "list_profiles",
            "download_manage", "bulk_action"
        )) {
            assertTrue("$tool must be listed", tool in names)
        }
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun batch9SearchMatching() {
        // Profile: numeric = exact/prefix name, never id hex.
        assertTrue(McpBatch9.profileMatches("1", "1", ""))
        assertTrue(McpBatch9.profileMatches("1", "12 work", ""))
        assertTrue(!McpBatch9.profileMatches("1", "work 1", ""))
        assertTrue(McpBatch9.profileMatches("pers", "Personal", ""))
        assertTrue(McpBatch9.profileMatches("WORK", "x", "Work group"))
        assertTrue(!McpBatch9.profileMatches("", "Personal", ""))
        // Tab/bookmark/cookie substring, case-insensitive.
        assertTrue(McpBatch9.tabMatches("example", "Example Domain", "https://x.test/"))
        assertTrue(McpBatch9.tabMatches("EXAMPLE.COM", "t", "https://example.com/"))
        assertTrue(!McpBatch9.tabMatches("nope", "t", "https://example.com/"))
        assertTrue(McpBatch9.bookmarkMatches("docs", "t", "https://x.test/", "Docs"))
        assertTrue(McpBatch9.cookieMatches("sess", "session_id", "example.com"))
        assertTrue(McpBatch9.cookieMatches("example", "a", "www.example.com"))
        assertTrue(!McpBatch9.cookieMatches("", "a", "example.com"))
    }

    @Test
    fun batch9TextDiff() {
        val diff = McpBatch9.diffLines(
            "alpha\nbeta\nbeta\n\ngamma",
            "beta\nalpha\ndelta\ndelta"
        )
        assertEquals(2, diff.addedCount) // delta x2
        assertEquals(2, diff.removedCount) // beta copy + gamma
        assertEquals(2, diff.unchangedCount) // alpha + one beta
        assertEquals(listOf("delta", "delta"), diff.addedLines)
        assertEquals(listOf("beta", "gamma"), diff.removedLines)
        assertEquals(4, diff.baselineLines)
        assertEquals(4, diff.currentLines)
        // Identical + cap behaviour.
        val same = McpBatch9.diffLines("a\nb", "b\na")
        assertEquals(0, same.addedCount)
        assertEquals(0, same.removedCount)
        val capped = McpBatch9.diffLines("", "x\ny\nz", cap = 2)
        assertEquals(3, capped.addedCount)
        assertEquals(2, capped.addedLines.size)
    }

    @Test
    fun batch9CropAndGrant() {
        assertEquals(
            listOf(10, 20, 100, 50),
            McpBatch9.clampCrop(720, 1024, 10, 20, 100, 50)!!.toList())
        // Partially outside: clamped to the intersection.
        assertEquals(
            listOf(0, 0, 50, 30),
            McpBatch9.clampCrop(720, 1024, -50, -20, 100, 50)!!.toList())
        assertEquals(
            listOf(700, 1000, 20, 24),
            McpBatch9.clampCrop(720, 1024, 700, 1000, 100, 100)!!.toList())
        assertNull(McpBatch9.clampCrop(720, 1024, 800, 0, 10, 10))
        assertNull(McpBatch9.clampCrop(720, 1024, 0, 0, 0, 10))
        assertTrue(McpBatch9.hasCookieGrant(listOf("GM_cookie")))
        assertTrue(McpBatch9.hasCookieGrant(listOf("GM.cookie")))
        assertTrue(!McpBatch9.hasCookieGrant(listOf("GM_setValue")))
        assertTrue(!McpBatch9.hasCookieGrant(listOf("none", "GM_cookie")))
        assertTrue(!McpBatch9.hasCookieGrant(emptyList()))
    }

    @Test
    fun batch9TextBaselines() {
        McpBatch9.clearTextBaselines()
        assertTrue(McpBatch9.putTextBaseline("a", "hello"))
        assertEquals("hello", McpBatch9.textBaseline("a"))
        assertEquals(listOf("a"), McpBatch9.textBaselineLabels())
        assertTrue(McpBatch9.removeTextBaseline("a"))
        assertNull(McpBatch9.textBaseline("a"))
        McpBatch9.clearTextBaselines()
    }
}
