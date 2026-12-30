package com.sky.browser.mcp

import androidx.core.graphics.withScale
import androidx.core.graphics.withTranslation
import androidx.core.graphics.get
import android.annotation.SuppressLint
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.sky.browser.browser.BrowserViewModel
import com.sky.browser.privacy.WebViewProfileManager
import com.sky.browser.userscripts.UserScriptCookies
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.core.net.toUri
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

class McpToolException(message: String) : Exception(message)

/**
 * MCP tool implementations. Runs on server threads; every WebView/ViewModel
 * touch is marshalled to the main thread. Security gates (profile scope,
 * private tabs, evaluate_js / cookies opt-ins) are enforced here, not in
 * the transport, so no caller path can skip them.
 */
object McpTools {

    private const val MAIN_TIMEOUT_MS = 10_000L
    private const val JS_TIMEOUT_MS = 15_000L
    private const val WEBVIEW_WAIT_MS = 15_000L
    private const val NAVIGATE_WAIT_MS = 15_000L
    private const val MAX_TEXT_CHARS = 200_000
    private const val MAX_HTML_CHARS = 500_000
    private const val MAX_SCREENSHOT_BYTES = 1_500_000

    // ---- Tool catalogue (tools/list) ----

    private fun tool(name: String, description: String, props: JSONObject, required: List<String> = emptyList()): JSONObject {
        val schema = JSONObject()
            .put("type", "object")
            .put("properties", props)
        if (required.isNotEmpty()) schema.put("required", JSONArray(required))
        return JSONObject()
            .put("name", name)
            .put("description", description)
            .put("inputSchema", schema)
    }

    private fun prop(type: String, description: String) =
        JSONObject().put("type", type).put("description", description)

    fun catalogue(): JSONArray {
        val tabId = prop("string", "Tab id from list_tabs. Omit for the active tab.")
        return JSONArray()
            .put(tool("list_tabs", "List open tabs in MCP-scoped profiles (private tabs excluded unless opted in).", JSONObject()))
            .put(tool("open_tab", "Open a new tab in the current profile and make it active.",
                JSONObject().put("url", prop("string", "URL to open (blank = new tab page)."))))
            .put(tool("close_tab", "Close a tab by id.",
                JSONObject().put("tabId", prop("string", "Tab id from list_tabs.")), listOf("tabId")))
            .put(tool("navigate", "Navigate a tab to a URL (or search query).",
                JSONObject().put("url", prop("string", "URL or search query.")).put("tabId", tabId), listOf("url")))
            .put(tool("reload", "Reload a tab.", JSONObject().put("tabId", tabId)))
            .put(tool("back", "Go back in a tab.", JSONObject().put("tabId", tabId)))
            .put(tool("forward", "Go forward in a tab.", JSONObject().put("tabId", tabId)))
            .put(tool("get_page_text", "Extract visible text (document.body.innerText) from a tab.",
                JSONObject().put("tabId", tabId).put("maxChars", prop("integer", "Cap, default 200000."))))
            .put(tool("get_html", "Get outerHTML of a tab's document.",
                JSONObject().put("tabId", tabId).put("maxChars", prop("integer", "Cap, default 500000."))))
            .put(tool("screenshot", "PNG screenshot of a tab (downscaled, base64). mode=viewport (default) | element (selector, cropped after scrollIntoView) | full_page (capturePicture/scroll-stitch, height capped) | grid (coordinate overlay, step px; click CSS = grid/cssScale). Activates the tab first. Background capture is Experimental.",
                JSONObject().put("mode", prop("string", "'viewport' (default), 'element', 'full_page', or 'grid'."))
                    .put("selector", prop("string", "CSS selector for mode=element."))
                    .put("step", prop("integer", "Grid step image px for mode=grid, default 100, 25..500."))
                    .put("tabId", tabId)))
            .put(tool("evaluate_js", "Evaluate JavaScript in a tab and return the JSON-serialised result. Requires the evaluate_js opt-in in Settings.",
                JSONObject().put("script", prop("string", "JS expression or async function body returning a value."))
                    .put("tabId", tabId), listOf("script")))
            .put(tool("list_profiles", "List browser profiles and which are in MCP scope. Optional query filters by name/group (numeric query = exact/prefix name match, never profile-id hex).",
                JSONObject().put("query", prop("string", "Name/group search text; omit to list all."))
                    .put("limit", prop("integer", "Max profiles when query given, default 50, cap 100."))))
            .put(tool("switch_profile", "Switch the active profile (must be in MCP scope; device-auth locked profiles are refused).",
                JSONObject().put("profileId", prop("string", "Profile id from list_profiles.")), listOf("profileId")))
            .put(tool("get_cookies", "Get cookies for a URL from a profile's native jar, including HttpOnly name=value pairs. Android does not expose attributes (domain/path/secure/HttpOnly/SameSite/expiry are null). Requires the cookies opt-in.",
                JSONObject().put("url", prop("string", "URL; omit for the active tab's URL."))
                    .put("profileId", prop("string", "Profile id; omit for current profile."))))
            .put(tool("set_cookies", "Set cookies in a profile's native jar. Requires the cookies opt-in.",
                JSONObject().put("url", prop("string", "URL the cookies belong to."))
                    .put("profileId", prop("string", "Profile id; omit for current profile."))
                    .put("cookies", JSONObject().put("type", "array").put("description",
                        "Array of {name, value, domain?, path?, secure?, httpOnly?, sameSite?, expirationDate? (epoch seconds)}.")),
                listOf("url", "cookies")))
            .put(tool("activate_tab", "Make a tab the active tab.",
                JSONObject().put("tabId", prop("string", "Tab id from list_tabs.")), listOf("tabId")))
            .put(tool("click", "Click an element by CSS selector, visible text, or x/y point. Requires the evaluate_js opt-in (interaction power class).",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("text", prop("string", "Visible text to match (contains, case-insensitive)."))
                    .put("x", prop("integer", "Viewport x (with y).")).put("y", prop("integer", "Viewport y (with x)."))
                    .put("tabId", tabId)))
            .put(tool("type_text", "Type/fill text into an input, textarea, or contentEditable by CSS selector. Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("text", prop("string", "Text to enter."))
                    .put("submit", prop("boolean", "Submit the form / press Enter after typing."))
                    .put("clear", prop("boolean", "Clear existing value first (default true)."))
                    .put("tabId", tabId), listOf("selector", "text")))
            .put(tool("scroll", "Scroll a tab by dx/dy pixels, to a selector, or to top/bottom.",
                JSONObject().put("dx", prop("integer", "Horizontal pixels.")).put("dy", prop("integer", "Vertical pixels."))
                    .put("selector", prop("string", "Scroll element into view."))
                    .put("to", prop("string", "'top' or 'bottom'.")).put("tabId", tabId)))
            .put(tool("wait_for", "Wait until a condition holds (timeoutMs cap 30000): selector (+ optional state visible|hidden|attached|detached), visible text, and/or URL substring. Without state, selector means present in DOM.",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("state", prop("string", "With selector: visible, hidden, attached, or detached."))
                    .put("text", prop("string", "Visible text (contains)."))
                    .put("url", prop("string", "URL substring (contains)."))
                    .put("timeoutMs", prop("integer", "Default 10000.")).put("tabId", tabId)))
            .put(tool("query_selector", "Query DOM elements by CSS selector: tag, text, href, value, rect, visibility.",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("limit", prop("integer", "Max elements, default 20, cap 50."))
                    .put("tabId", tabId), listOf("selector")))
            .put(tool("find_in_page", "Find text in the page: occurrence count and context snippets.",
                JSONObject().put("query", prop("string", "Text to find.")).put("tabId", tabId), listOf("query")))
            .put(tool("download", "Download an http(s) URL through the browser download manager (current profile).",
                JSONObject().put("url", prop("string", "http(s) URL.")).put("tabId", tabId), listOf("url")))
            .put(tool("upload_file", "Set a file input's file from base64 content (cap ~3MB). Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector of input[type=file]."))
                    .put("name", prop("string", "File name (alias: filename)."))
                    .put("filename", prop("string", "Alias of name."))
                    .put("mimeType", prop("string", "MIME type, default application/octet-stream."))
                    .put("base64", prop("string", "Base64 file content (alias: contentBase64)."))
                    .put("contentBase64", prop("string", "Alias of base64."))
                    .put("tabId", tabId), listOf("selector")))
            .put(tool("list_history", "List/search history for the current profile (loaded window).",
                JSONObject().put("query", prop("string", "Filter substring."))
                    .put("limit", prop("integer", "Default 50, cap 200."))))
            .put(tool("list_bookmarks", "List/search bookmarks for the current profile.",
                JSONObject().put("query", prop("string", "Filter substring."))
                    .put("limit", prop("integer", "Default 50, cap 200."))))
            .put(tool("add_bookmark", "Add a bookmark (http(s) URL) to the current profile.",
                JSONObject().put("url", prop("string", "http(s) URL."))
                    .put("title", prop("string", "Title; defaults to URL.")), listOf("url")))
            .put(tool("network_log", "Recent network requests for a tab (in-memory, query strings stripped, recorded while MCP enabled).",
                JSONObject().put("limit", prop("integer", "Default 50, cap 200."))
                    .put("clear", prop("boolean", "Clear after reading.")).put("tabId", tabId)))
            .put(tool("console_log", "Recent page console messages for a tab (in-memory, recorded while MCP enabled).",
                JSONObject().put("limit", prop("integer", "Default 50, cap 200."))
                    .put("clear", prop("boolean", "Clear after reading.")).put("tabId", tabId)))
            .put(tool("press_key", "Press a key (Enter, Tab, Escape, ArrowDown, ...) on the focused element or a selector. Requires the evaluate_js opt-in.",
                JSONObject().put("key", prop("string", "Key name, e.g. Enter, Tab, Escape, ArrowDown, a."))
                    .put("selector", prop("string", "Focus this element first.")).put("tabId", tabId), listOf("key")))
            .put(tool("hover", "Hover an element by CSS selector (mouseenter/mouseover/mousemove). Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector.")).put("tabId", tabId), listOf("selector")))
            .put(tool("drag", "Drag from one selector/point to another selector/point (HTML5 drag events + mouse events). Requires the evaluate_js opt-in.",
                JSONObject().put("fromSelector", prop("string", "Source CSS selector."))
                    .put("toSelector", prop("string", "Target CSS selector."))
                    .put("fromX", prop("integer", "Source x.")).put("fromY", prop("integer", "Source y."))
                    .put("toX", prop("integer", "Target x.")).put("toY", prop("integer", "Target y."))
                    .put("tabId", tabId)))
            .put(tool("select_option", "Select a dropdown option by value, visible text, or index. Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector of <select>."))
                    .put("value", prop("string", "Option value."))
                    .put("text", prop("string", "Option visible text (contains)."))
                    .put("index", prop("integer", "Option index.")).put("tabId", tabId), listOf("selector")))
            .put(tool("set_checked", "Check or uncheck a checkbox/radio by CSS selector. Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("checked", prop("boolean", "Desired state, default true.")).put("tabId", tabId), listOf("selector")))
            .put(tool("get_attribute", "Get an element attribute (and all attributes when name omitted).",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("name", prop("string", "Attribute name.")).put("tabId", tabId), listOf("selector")))
            .put(tool("set_attribute", "Set or remove (value null/omitted with remove=true) an element attribute. Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("name", prop("string", "Attribute name."))
                    .put("value", prop("string", "New value."))
                    .put("remove", prop("boolean", "Remove the attribute.")).put("tabId", tabId), listOf("selector", "name")))
            .put(tool("get_storage", "Read local/session storage: one key, or all keys (values capped). Requires the cookies opt-in (session data).",
                JSONObject().put("area", prop("string", "'local' (default) or 'session'."))
                    .put("key", prop("string", "Key; omit for all.")).put("tabId", tabId)))
            .put(tool("set_storage", "Write a local/session storage key. Requires the cookies opt-in.",
                JSONObject().put("area", prop("string", "'local' (default) or 'session'."))
                    .put("key", prop("string", "Key.")).put("value", prop("string", "Value."))
                    .put("tabId", tabId), listOf("key", "value")))
            .put(tool("remove_storage", "Remove a local/session storage key. Requires the cookies opt-in.",
                JSONObject().put("area", prop("string", "'local' (default) or 'session'."))
                    .put("key", prop("string", "Key.")).put("tabId", tabId), listOf("key")))
            .put(tool("clear_storage", "Clear all local/session storage for the tab origin. Requires the cookies opt-in.",
                JSONObject().put("area", prop("string", "'local', 'session', or 'both' (default)."))
                    .put("tabId", tabId)))
            .put(tool("reader_mode", "Extract reader-mode article text (title, byline, text, word count) without opening the reader UI.",
                JSONObject().put("maxChars", prop("integer", "Cap, default 50000.")).put("tabId", tabId)))
            .put(tool("translate", "Translate the tab page via Google Translate proxy (page URL is sent to Google). targetLang (alias targetLanguage) e.g. 'id', 'en'.",
                JSONObject().put("targetLang", prop("string", "Target language code (alias: targetLanguage)."))
                    .put("targetLanguage", prop("string", "Alias of targetLang."))
                    .put("sourceLang", prop("string", "Source language (alias: sourceLanguage), default auto."))
                    .put("sourceLanguage", prop("string", "Alias of sourceLang."))
                    .put("tabId", tabId)))
            .put(tool("block_domain", "Block a domain (and subdomains) for the current profile: all requests refused.",
                JSONObject().put("domain", prop("string", "Domain, e.g. example.com.")), listOf("domain")))
            .put(tool("unblock_domain", "Remove a domain block for the current profile.",
                JSONObject().put("domain", prop("string", "Domain.")), listOf("domain")))
            .put(tool("list_blocked_domains", "List blocked domains for the current profile.", JSONObject()))
            .put(tool("set_proxy", "Set/clear the current profile proxy (http/https/socks5 URL; blank or type=direct = direct). Credentials are never echoed back.",
                JSONObject().put("proxyUrl", prop("string", "Proxy URL (alias: url), blank to clear."))
                    .put("url", prop("string", "Alias of proxyUrl."))
                    .put("type", prop("string", "'direct'/'none'/'off' clears; otherwise proxyUrl applies."))))
            .put(tool("set_user_agent", "Set/clear the current profile custom user agent (blank = profile default). WebViews recreate.",
                JSONObject().put("userAgent", prop("string", "User agent string, blank to clear.")), listOf("userAgent")))
            .put(tool("clear_data", "Clear cookies + site storage for one domain in the current profile.",
                JSONObject().put("domain", prop("string", "Domain, e.g. example.com.")), listOf("domain")))
            .put(tool("get_text_content", "Element textContent by CSS selector (capped), with match count.",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("maxChars", prop("integer", "Cap, default 50000, max 200000."))
                    .put("tabId", tabId), listOf("selector")))
            .put(tool("inner_html", "Element innerHTML by CSS selector (capped, truncated flag).",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("maxChars", prop("integer", "Cap, default/max 200000."))
                    .put("tabId", tabId), listOf("selector")))
            .put(tool("wait_for_navigation", "Wait until tab URL/title contains the given text and document is interactive/complete (timeoutMs cap 30000).",
                JSONObject().put("urlContains", prop("string", "URL substring."))
                    .put("titleContains", prop("string", "Title substring."))
                    .put("timeoutMs", prop("integer", "Default 10000.")).put("tabId", tabId)))
            .put(tool("wait_for_network_idle", "Wait until no new network request for idleMs (in-memory log, recorded while MCP enabled).",
                JSONObject().put("idleMs", prop("integer", "Default 500."))
                    .put("timeoutMs", prop("integer", "Default 10000, cap 30000."))
                    .put("tabId", tabId)))
            .put(tool("intercept_request", "Add/remove/list/clear in-memory request intercept rules for the current profile (block or mock response; pattern = substring or * wildcard on full URL; never persisted, cleared on MCP stop). Requires the evaluate_js opt-in.",
                JSONObject().put("action", prop("string", "'add' (default), 'remove', 'list', or 'clear'."))
                    .put("pattern", prop("string", "URL substring or * wildcard pattern."))
                    .put("mode", prop("string", "'block' (default) or 'mock'."))
                    .put("status", prop("integer", "Mock HTTP status, default 200."))
                    .put("body", prop("string", "Mock body, cap 100000 chars."))
                    .put("contentType", prop("string", "Mock content type, default text/plain."))))
            .put(tool("emulate_device", "Approximate device emulation: exact innerWidth via viewport meta width + initial-scale=deviceCssWidth/width, polled with correction (exactWidth in result) + WebView settings + optional userAgent. No true CDP in WebView: devicePixelRatio/height/touch stay real. Re-injected on navigation until clear=true. Requires the evaluate_js opt-in.",
                JSONObject().put("width", prop("integer", "Viewport width CSS px."))
                    .put("height", prop("integer", "Requested height CSS px (observed height follows the WebView)."))
                    .put("deviceScaleFactor", prop("number", "Default 1."))
                    .put("touch", prop("boolean", "Requested touch (approximated, noted in result)."))
                    .put("mobile", prop("boolean", "Mobile viewport behaviour."))
                    .put("userAgent", prop("string", "Optional UA, applied like set_user_agent."))
                    .put("clear", prop("boolean", "Reset emulation.")).put("tabId", tabId)))
            .put(tool("set_geolocation", "Override navigator.geolocation (JS-level, re-injected on navigation, in-memory). clear=true restores. Requires the evaluate_js opt-in.",
                JSONObject().put("latitude", prop("number", "-90..90."))
                    .put("longitude", prop("number", "-180..180."))
                    .put("accuracy", prop("number", "Metres, default 10."))
                    .put("clear", prop("boolean", "Remove override.")).put("tabId", tabId)))
            .put(tool("set_timezone", "Override Intl.DateTimeFormat timeZone + Date.getTimezoneOffset (JS-level approximation, re-injected on navigation, in-memory). timezoneId (alias timezone). clear=true restores. Requires the evaluate_js opt-in.",
                JSONObject().put("timezoneId", prop("string", "IANA zone, e.g. Asia/Jakarta (alias: timezone)."))
                    .put("timezone", prop("string", "Alias of timezoneId."))
                    .put("clear", prop("boolean", "Remove override.")).put("tabId", tabId)))
            .put(tool("get_clipboard", "Read the Android clipboard. Android 10+ requires window focus for reads (resumed is not enough); blocked/empty reads return diagnostics (windowFocused, hasPrimaryClip, mimeTypes, lastSetByMcp) and an honest note, never fabricated. Requires the evaluate_js opt-in.",
                JSONObject()))
            .put(tool("set_clipboard", "Write text to the Android clipboard (cap 100000 chars) with readback verification when reads are permitted. Requires the evaluate_js opt-in.",
                JSONObject().put("text", prop("string", "Text to copy.")), listOf("text")))
            .put(tool("dialog_handle", "Auto-handle JS alert/confirm/prompt with policy accept|dismiss|off (promptText answers prompts); action=status returns policy + last handled dialog. No policy = normal UI. Requires the evaluate_js opt-in.",
                JSONObject().put("policy", prop("string", "'accept', 'dismiss', or 'off'."))
                    .put("promptText", prop("string", "Answer for prompt() on accept."))
                    .put("action", prop("string", "'status' to read policy/last dialog."))))
            .put(tool("frame_query", "Query inside a same-origin iframe: elements by selector, frame text, or text search. Cross-origin frames return a clear error result. frameSelector (aliases iframeSelector/frame/iframe) or frameIndex.",
                JSONObject().put("frameSelector", prop("string", "CSS selector of the iframe/frame (aliases: iframeSelector, frame, iframe)."))
                    .put("iframeSelector", prop("string", "Alias of frameSelector."))
                    .put("frame", prop("string", "Alias of frameSelector."))
                    .put("iframe", prop("string", "Alias of frameSelector."))
                    .put("frameIndex", prop("integer", "Index into iframe/frame elements, alternative to frameSelector."))
                    .put("selector", prop("string", "CSS selector inside the frame (alias: innerSelector)."))
                    .put("innerSelector", prop("string", "Alias of selector."))
                    .put("text", prop("string", "Text to search inside the frame (alias: query)."))
                    .put("query", prop("string", "Alias of text."))
                    .put("tabId", tabId)))
            .put(tool("shadow_dom_query", "Query light DOM + open shadow roots recursively by CSS selector (closed roots are unreachable).",
                JSONObject().put("selector", prop("string", "CSS selector to match."))
                    .put("hostSelector", prop("string", "Restrict search to these hosts."))
                    .put("limit", prop("integer", "Max elements, default 20, cap 50."))
                    .put("tabId", tabId), listOf("selector")))
            .put(tool("performance_metrics", "Navigation/resource timing summary (TTFB, DOMContentLoaded, load, resource count/sizes, JS heap if available).",
                JSONObject().put("tabId", tabId)))
            .put(tool("accessibility_tree", "Flat accessibility tree (depth, role, accessible name), capped.",
                JSONObject().put("maxNodes", prop("integer", "Default 200, cap 1000."))
                    .put("tabId", tabId)))
            .put(tool("save_page", "Save the tab as a single-file WebView web archive (.mhtml) to the app Downloads dir; returns filename/path/sizeBytes.",
                JSONObject().put("filename", prop("string", "File name (sanitized, .mhtml appended)."))
                    .put("tabId", tabId)))
            .put(tool("record_video", "Record the tab viewport to an MP4 file (H.264, no audio) in the app Downloads dir by capturing frames; returns path/size/frames. Falls back to a JPEG frame sequence dir if the encoder is unavailable (format field says which). Background capture is Experimental.",
                JSONObject().put("durationMs", prop("integer", "Default 3000, cap 10000."))
                    .put("fps", prop("integer", "Default 5, cap 10."))
                    .put("filename", prop("string", "File name (sanitized, .mp4 appended)."))
                    .put("tabId", tabId)))
            .put(tool("har_export", "Export the tab's in-memory network log as HAR 1.2 (query strings stripped, credential headers dropped; passthrough status/timings unknown = 0/-1, never estimated). saveToFile=true writes a .har file instead of inline JSON.",
                JSONObject().put("limit", prop("integer", "Default 200, cap 200."))
                    .put("saveToFile", prop("boolean", "Write .har to app Downloads dir."))
                    .put("filename", prop("string", "File name for saveToFile."))
                    .put("clear", prop("boolean", "Clear the network log after export."))
                    .put("tabId", tabId)))
            .put(tool("websocket_log", "WebSocket events for the tab (open/message-in/message-out/close/error, payload previews capped 200 chars, binary = size only; hook installed on navigation while MCP enabled, reload for sockets created before). Requires the cookies opt-in (payloads are session data).",
                JSONObject().put("limit", prop("integer", "Default 50, cap 200."))
                    .put("clear", prop("boolean", "Clear after reading."))
                    .put("tabId", tabId)))
            .put(tool("service_worker", "Service worker registrations for the tab origin: action=status (default), update, or unregister (mutations require the evaluate_js opt-in).",
                JSONObject().put("action", prop("string", "'status', 'update', or 'unregister'."))
                    .put("scope", prop("string", "Limit update/unregister to this scope."))
                    .put("tabId", tabId)))
            .put(tool("cache_storage", "Cache Storage for the tab origin: action=list (default, names+counts), keys (entry URLs, query stripped), or delete (one cache or all; delete also needs evaluate_js opt-in). Requires the cookies opt-in (session data).",
                JSONObject().put("action", prop("string", "'list', 'keys', or 'delete'."))
                    .put("cacheName", prop("string", "Cache name for keys/delete; omit delete = all."))
                    .put("limit", prop("integer", "Max keys, default 100, cap 500."))
                    .put("tabId", tabId)))
            .put(tool("indexeddb", "IndexedDB for the tab origin: action=list (default, databases), stores (db: store names+counts), records (db+store, capped values), or delete_db (also needs evaluate_js opt-in). Requires the cookies opt-in (session data).",
                JSONObject().put("action", prop("string", "'list', 'stores', 'records', or 'delete_db'."))
                    .put("db", prop("string", "Database name (alias: database)."))
                    .put("database", prop("string", "Alias of db."))
                    .put("store", prop("string", "Object store name for records."))
                    .put("limit", prop("integer", "Max records, default 20, cap 100."))
                    .put("tabId", tabId)))
            .put(tool("permission_state", "Permission states: web permissions (navigator.permissions) plus Android app permissions (camera/microphone/location/notifications).",
                JSONObject().put("names", JSONObject().put("type", "array")
                        .put("description", "Web permission names to query; omit for the default set."))
                    .put("tabId", tabId)))
            .put(tool("device_info", "Battery (level/charging/status/health) + connection (type/metered/validated/bandwidth, navigator.connection) + device/screen/navigator info. No serial/IMEI/Android ID.",
                JSONObject().put("tabId", tabId)))
            .put(tool("print_to_pdf", "Print the tab to PDF. mode=file (default): render a PDF file in the app Downloads dir from the page capture (raster pages, text not selectable); returns filename/path/sizeBytes/pageCount. mode=dialog: open the system print dialog (Save as PDF there; needs Sky foreground). Background rendering is Experimental.",
                JSONObject().put("mode", prop("string", "'file' (default) or 'dialog'."))
                    .put("filename", prop("string", "File name for mode=file (sanitized, .pdf appended)."))
                    .put("pageSize", prop("string", "'A4' (default) or 'Letter'."))
                    .put("landscape", prop("boolean", "Landscape orientation."))
                    .put("tabId", tabId)))
            .put(tool("find_elements", "Find elements by visible text, ARIA/implicit role, and/or accessible label (aria-label/labelledby/label/placeholder/alt/title), optionally within a CSS selector scope.",
                JSONObject().put("text", prop("string", "Visible text contains (case-insensitive)."))
                    .put("role", prop("string", "Role, e.g. button, link, heading, textbox."))
                    .put("label", prop("string", "Accessible label contains (case-insensitive)."))
                    .put("selector", prop("string", "CSS selector scope/filter."))
                    .put("exact", prop("boolean", "Exact text/label match."))
                    .put("limit", prop("integer", "Max elements, default 20, cap 50."))
                    .put("tabId", tabId)))
            .put(tool("assert", "Assert page state: type=text (body/title contains expected), visible (selector visible), or url (contains/equals expected). Polls until timeoutMs; returns passed + actual, failure is a result not an error.",
                JSONObject().put("type", prop("string", "'text', 'visible', or 'url'."))
                    .put("expected", prop("string", "Expected text/URL substring (alias: text for type=text)."))
                    .put("text", prop("string", "Alias of expected for type=text."))
                    .put("selector", prop("string", "CSS selector for type=visible."))
                    .put("exact", prop("boolean", "Exact match instead of contains."))
                    .put("timeoutMs", prop("integer", "Poll timeout, default 5000, cap 30000."))
                    .put("tabId", tabId), listOf("type")))
            .put(tool("trace", "Performance trace: action=start|stop|status. Stop exports Chrome Trace Event JSON (performance entries + network log) to a file; WebView has no CDP tracing, no renderer internals.",
                JSONObject().put("action", prop("string", "'start', 'stop', or 'status' (default)."))
                    .put("filename", prop("string", "Trace file name (sanitized, .json appended)."))
                    .put("saveToFile", prop("boolean", "Write trace file, default true."))
                    .put("inline", prop("boolean", "Also return trace JSON inline."))
                    .put("tabId", tabId)))
            .put(tool("coverage", "CSS rule coverage (selector matches current DOM) + JS script inventory. JS line coverage needs V8/CDP, unavailable in WebView; never estimated.",
                JSONObject().put("tabId", tabId)))
            .put(tool("memory_snapshot", "Memory summary: page JS heap (if available), DOM counts, process PSS/Java heap, system memory. No CDP heap snapshot in WebView.",
                JSONObject().put("tabId", tabId)))
            .put(tool("cpu_throttle", "Slow page timers/rAF by rate 1..20 (JS-level approximation, re-injected on navigation, in-memory). action=status|clear. Requires the evaluate_js opt-in.",
                JSONObject().put("rate", prop("number", "Throttle factor 1..20."))
                    .put("action", prop("string", "'status' or 'clear'."))
                    .put("clear", prop("boolean", "Restore normal timers."))
                    .put("tabId", tabId)))
            .put(tool("network_throttle", "Add per-request latency (latencyMs 0..5000 or preset gprs|slow-3g|fast-3g|4g), enforced at request start, in-memory. Passthrough bandwidth cannot be shaped. action=status|clear. Requires the evaluate_js opt-in.",
                JSONObject().put("latencyMs", prop("integer", "Added latency per request, ms."))
                    .put("preset", prop("string", "'gprs', 'slow-3g', 'fast-3g', or '4g'."))
                    .put("downloadKbps", prop("integer", "Accepted but NOT enforced (reported honestly)."))
                    .put("uploadKbps", prop("integer", "Accepted but NOT enforced (reported honestly)."))
                    .put("action", prop("string", "'status' or 'clear'."))
                    .put("clear", prop("boolean", "Remove latency."))
                    .put("tabId", tabId)))
            .put(tool("offline_mode", "Offline mode for the tab profile: http(s) requests fail locally with 503, navigator.onLine=false. enabled=true|false, or action=status|on|off. In-memory. Requires the evaluate_js opt-in.",
                JSONObject().put("enabled", prop("boolean", "Turn offline mode on/off."))
                    .put("action", prop("string", "'status', 'on', or 'off'."))
                    .put("tabId", tabId)))
            .put(tool("clear_all_data", "Permanently clear ALL current-profile data: history, bookmarks, downloads, cookies, site storage, cache, shortcuts, blocked domains, tab groups. confirm=true required. Requires the evaluate_js opt-in.",
                JSONObject().put("confirm", prop("boolean", "Must be true."))
                    .put("includeTabs", prop("boolean", "Also close non-active tabs, default false."))))
            .put(tool("export_profile", "Export current profile (settings, bookmarks, history, tabs, shortcuts, blocked domains) to a JSON file. Cookies, fingerprint seed, lock and proxy credentials are never exported. Requires the evaluate_js opt-in.",
                JSONObject().put("filename", prop("string", "Export file name (sanitized, .json appended)."))
                    .put("saveToFile", prop("boolean", "Write file, default true."))
                    .put("inline", prop("boolean", "Also return export JSON inline (cap 1MB)."))))
            .put(tool("import_profile", "Import a sky-profile-export JSON (data object/string, or filename in app Downloads) as a NEW profile; current profile untouched. Requires the evaluate_js opt-in.",
                JSONObject().put("data", prop("object", "Export JSON object (or JSON string)."))
                    .put("filename", prop("string", "Export file name in app Downloads."))))
            .put(tool("export_profile_bundle", "Export CURRENT profile as password-encrypted .skyprofile.zip bundle INCLUDING cookies (settings, bookmarks, history, tabs, shortcuts, site exceptions, visited hosts) to app Downloads. Requires evaluate_js AND cookies opt-ins.",
                JSONObject().put("password", prop("string", "Bundle password, min 8 characters."))
                    .put("filename", prop("string", "Bundle file name (sanitized, .skyprofile.zip)."))))
            .put(tool("import_profile_bundle", "Import a .skyprofile.zip bundle or .skyprofiles.zip multi-profile archive from app Downloads, restoring cookies; optional profileNames/profileIndices select entries, overwrite=true replaces same-name profiles (else new). Requires evaluate_js AND cookies opt-ins.",
                JSONObject().put("password", prop("string", "Bundle password."))
                    .put("filename", prop("string", "Bundle file name in app Downloads."))))
            .put(tool("tab_group", "Tab groups (MCP-managed, persisted per profile): action=list|create|add|remove|rename|delete|activate. Requires the evaluate_js opt-in.",
                JSONObject().put("action", prop("string", "Group action, default list."))
                    .put("groupId", prop("string", "Group id from list."))
                    .put("name", prop("string", "Group name (create, or find by name)."))
                    .put("newName", prop("string", "New name for rename."))
                    .put("color", prop("string", "Group color label."))
                    .put("tabId", prop("string", "One tab id."))
                    .put("tabIds", prop("array", "Tab ids."))))
            .put(tool("reading_list", "Reading list (bookmarks folder 'Reading List'): action=list|add|remove|open. Add defaults to the active tab. Mutations require the evaluate_js opt-in.",
                JSONObject().put("action", prop("string", "Default list."))
                    .put("url", prop("string", "URL to add/remove/open."))
                    .put("title", prop("string", "Title for add."))
                    .put("id", prop("integer", "Reading list item id."))))
            .put(tool("share_page", "Open the system share chooser for the tab page (or given url/text); the user picks the target. Requires the evaluate_js opt-in.",
                JSONObject().put("url", prop("string", "URL to share, default tab URL."))
                    .put("title", prop("string", "Share subject."))
                    .put("text", prop("string", "Share text, default URL."))
                    .put("tabId", tabId)))
            .put(tool("voice_search", "Voice search via the system speech recognizer (foreground, user speaks): action=start|status. Transcript navigates as a search unless navigate=false. Requires the evaluate_js opt-in.",
                JSONObject().put("action", prop("string", "'start' (default) or 'status'."))
                    .put("language", prop("string", "Recognizer language tag, e.g. id-ID."))
                    .put("prompt", prop("string", "Recognizer prompt text."))
                    .put("navigate", prop("boolean", "Navigate to transcript search, default true."))
                    .put("timeoutMs", prop("integer", "Wait for speech, default 60000, cap 120000."))))
            .put(tool("qr_scan", "Decode QR/barcode locally (ZXing): source=page (current tab capture), image (imageBase64), camera (system camera photo, foreground), or status. Requires the evaluate_js opt-in.",
                JSONObject().put("source", prop("string", "'page' (default), 'image', 'camera', or 'status'."))
                    .put("imageBase64", prop("string", "Base64 image for source=image."))
                    .put("timeoutMs", prop("integer", "Camera wait, default 120000, cap 300000."))
                    .put("tabId", tabId)))
            .put(tool("extract_links", "Extract links from a tab: href, text, rel, target, sameHost flag. Optional contains filter and unique dedupe.",
                JSONObject().put("limit", prop("integer", "Max links, default 100, cap 500."))
                    .put("contains", prop("string", "Only links whose href/text contains this (case-insensitive)."))
                    .put("unique", prop("boolean", "Dedupe by href, default false."))
                    .put("tabId", tabId)))
            .put(tool("extract_images", "Extract images from a tab: src, alt, natural/display size, loading, complete flag.",
                JSONObject().put("limit", prop("integer", "Max images, default 100, cap 500."))
                    .put("tabId", tabId)))
            .put(tool("extract_tables", "Extract HTML tables from a tab as headers + rows (cell text capped).",
                JSONObject().put("limit", prop("integer", "Max tables, default 10, cap 50."))
                    .put("maxRows", prop("integer", "Max rows per table, default 50, cap 200."))
                    .put("tabId", tabId)))
            .put(tool("extract_metadata", "Extract page metadata: title, description, OpenGraph/Twitter cards, canonical, lang, charset, viewport, icons, JSON-LD types.",
                JSONObject().put("tabId", tabId)))
            .put(tool("form_fill", "Fill a form by field map (name/id/selector -> value) in one call: inputs, textareas, selects, checkboxes, radios. Optional submit. Password fields are never filled or echoed. Requires the evaluate_js opt-in.",
                JSONObject().put("fields", prop("object", "Map of field name/id/CSS selector to string/boolean value."))
                    .put("formSelector", prop("string", "CSS selector scoping the form (default: whole document)."))
                    .put("submit", prop("boolean", "Submit the form after filling."))
                    .put("tabId", tabId), listOf("fields")))
            .put(tool("swipe", "Swipe gesture on a tab: direction up|down|left|right or explicit from/to points, via synthetic touch events + scroll fallback. Requires the evaluate_js opt-in.",
                JSONObject().put("direction", prop("string", "'up', 'down', 'left', or 'right'."))
                    .put("fromX", prop("integer", "Start x (with fromY/toX/toY)."))
                    .put("fromY", prop("integer", "Start y."))
                    .put("toX", prop("integer", "End x."))
                    .put("toY", prop("integer", "End y."))
                    .put("distance", prop("integer", "Swipe distance px for direction mode, default 400."))
                    .put("selector", prop("string", "Swipe within this element instead of the page."))
                    .put("tabId", tabId)))
            .put(tool("zoom", "Page zoom: action=set (percent 25..500, WebView text zoom), in, out, reset, or status. Requires the evaluate_js opt-in for changes.",
                JSONObject().put("action", prop("string", "'set', 'in', 'out', 'reset', or 'status' (default)."))
                    .put("percent", prop("integer", "Zoom percent for action=set (100 = normal)."))
                    .put("tabId", tabId)))
            .put(tool("media_control", "Control page media (video/audio): action=status|play|pause|seek|mute|unmute|volume|rate, optional selector/index. Play may be blocked by autoplay policy in background; reported honestly. Requires the evaluate_js opt-in except status.",
                JSONObject().put("action", prop("string", "Default status."))
                    .put("selector", prop("string", "CSS selector for the media element."))
                    .put("index", prop("integer", "Media element index when no selector, default 0."))
                    .put("seekSeconds", prop("number", "Absolute seek position for action=seek."))
                    .put("volume", prop("number", "0..1 for action=volume."))
                    .put("rate", prop("number", "Playback rate 0.25..4 for action=rate."))
                    .put("tabId", tabId)))
            .put(tool("download_manage", "Manage current-profile downloads: action=list|status|cancel|delete|clear_completed|pause|resume. Pause/resume are not supported by Android DownloadManager and report honestly. Mutations require the evaluate_js opt-in.",
                JSONObject().put("action", prop("string", "Default list."))
                    .put("id", prop("integer", "Download id from download_manage action=list."))
                    .put("limit", prop("integer", "Max items for list, default 50, cap 100."))))
            .put(tool("tab_duplicate", "Duplicate a tab (same profile, same URL) into a new active tab. Requires the evaluate_js opt-in.",
                JSONObject().put("tabId", tabId)))
            .put(tool("selection", "Text selection: action=get (selected text + anchor, read-only), select (CSS selector), select_all, or clear. Mutations require the evaluate_js opt-in.",
                JSONObject().put("action", prop("string", "Default get."))
                    .put("selector", prop("string", "CSS selector for action=select."))
                    .put("tabId", tabId)))
            .put(tool("http_request", "HTTP(S) request from the device (not through the WebView): method, headers, body; returns status, sanitized headers (Set-Cookie names only), body capped. Cookies are never attached or accepted. Requires the evaluate_js opt-in.",
                JSONObject().put("url", prop("string", "http(s) URL."))
                    .put("method", prop("string", "GET (default), POST, PUT, PATCH, DELETE, HEAD, OPTIONS."))
                    .put("headers", prop("object", "Request headers map (Host/Cookie/Content-Length refused)."))
                    .put("body", prop("string", "Request body, cap 100000 chars."))
                    .put("timeoutMs", prop("integer", "Default 15000, cap 60000."))
                    .put("followRedirects", prop("boolean", "Default true.")), listOf("url")))
            .put(tool("ssl_info", "TLS info for a tab's main frame: scheme, secure context, and the WebView certificate (issuer, subject, validity) when https. WebView exposes only the main-frame cert; no chain/cipher details.",
                JSONObject().put("tabId", tabId)))
            .put(tool("create_profile", "Create a new browser profile (name validated, fresh fingerprint seed, no lock). Optional switch=true to activate it. Requires the evaluate_js opt-in.",
                JSONObject().put("name", prop("string", "Display name, 1..80 chars."))
                    .put("iconName", prop("string", "Icon name, default person."))
                    .put("colorHex", prop("string", "Color hex, default #3B82F6."))
                    .put("switch", prop("boolean", "Switch to the new profile, default false.")), listOf("name")))
            .put(tool("rename_profile", "Rename a profile (name validated). Locked profiles are refused. Requires the evaluate_js opt-in.",
                JSONObject().put("profileId", prop("string", "Profile id from list_profiles."))
                    .put("name", prop("string", "New display name, 1..80 chars.")), listOf("profileId", "name")))
            .put(tool("clone_profile", "Clone a profile into a new one: settings, bookmarks, history, tabs, shortcuts, blocked domains. Cookies, fingerprint seed, lock and proxy credentials are never cloned (same redaction as export). Requires the evaluate_js opt-in.",
                JSONObject().put("profileId", prop("string", "Source profile id; omit for current profile."))
                    .put("name", prop("string", "Clone name; default '<source> copy'."))
                    .put("switch", prop("boolean", "Switch to the clone, default false."))))
            .put(tool("userscript_manage", "Manage user scripts: action=list|install|toggle|delete. Scripts are global across profiles (app behaviour); current profile must be in MCP scope. Install from code or https url; @grant powers stay grant-gated in the engine. Requires the evaluate_js opt-in.",
                JSONObject().put("action", prop("string", "Default list."))
                    .put("code", prop("string", "Script source for install (cap 500000 chars)."))
                    .put("url", prop("string", "https URL to fetch script source from for install."))
                    .put("id", prop("integer", "Script id from list (toggle/delete)."))
                    .put("name", prop("string", "Script name (toggle/delete alternative to id)."))
                    .put("enabled", prop("boolean", "Desired state for toggle; omit to flip."))
                    .put("confirm", prop("boolean", "Must be true for delete."))))
            .put(tool("element_picker", "Visual element picker: action=start arms tap-to-pick on the tab (user taps, element highlighted, click swallowed), status returns the picked selector/bounds/tag/text/href, cancel disarms, pick with x/y resolves elementFromPoint immediately. multi=true keeps picking: highlights stay, in-page Done/Cancel bar + summary, tap again toggles off, status returns elements[]; action=done finishes multi. Requires the evaluate_js opt-in.",
                JSONObject().put("action", prop("string", "'start', 'status' (default), 'done', 'cancel', or 'pick'."))
                    .put("multi", prop("boolean", "Start: multi-pick mode, default false (single)."))
                    .put("x", prop("integer", "Viewport x for pick."))
                    .put("y", prop("integer", "Viewport y for pick."))
                    .put("tabId", tabId)))
            .put(tool("named_session", "Named tab sessions per profile: action=save (current http(s) tabs under name, overwrite same name), list, restore (open saved tabs; replace=true closes current normal tabs first), delete. Mutations require the evaluate_js opt-in.",
                JSONObject().put("action", prop("string", "Default list."))
                    .put("name", prop("string", "Session name (save/restore/delete)."))
                    .put("sessionId", prop("string", "Session id from list (restore/delete)."))
                    .put("replace", prop("boolean", "Restore: close current normal tabs first."))))
            .put(tool("screenshot_diff", "Screenshot diff: action=capture stores an in-memory baseline under label, compare diffs the tab (or imageBase64) against it returning changedPercent + changed bounds, list/delete manage baselines. Baselines cleared on MCP stop.",
                JSONObject().put("action", prop("string", "'capture', 'compare', 'list', or 'delete'."))
                    .put("label", prop("string", "Baseline label, default 'default'."))
                    .put("imageBase64", prop("string", "Compare this image instead of capturing the tab."))
                    .put("threshold", prop("integer", "Per-channel noise threshold, default 16."))
                    .put("tabId", tabId)))
            .put(tool("ocr_screenshot", "OCR the tab capture (or imageBase64) on-device (ML Kit unbundled Latin via Play services; unavailable in the F-Droid build, reported honestly). Returns recognized text.",
                JSONObject().put("imageBase64", prop("string", "OCR this image instead of capturing the tab."))
                    .put("maxChars", prop("integer", "Cap, default 50000."))
                    .put("tabId", tabId)))
            .put(tool("bulk_action", "Bulk actions with array parameters, scoped to the current profile: action=close_tabs (tabIds), close_other_tabs (keepTabId), move_tabs_to_profile (tabIds+targetProfileId), delete_bookmarks/move_bookmarks (ids, folderName), delete_history (ids|domains|fromMs/toMs), delete_downloads/retry_downloads (ids), block_domains/unblock_domains (domains), userscripts_enable/disable/delete (ids), delete_profiles (profileIds, confirm=true, guards current/default/last), export_profiles (profileIds+password, ONE encrypted .skyprofiles.zip archive in Downloads INCLUDING cookies), clear_site_data (domains: cookies+site storage). Destructive actions require confirm=true. Requires the evaluate_js opt-in.",
                JSONObject().put("action", prop("string", "Bulk action name."))
                    .put("tabIds", JSONObject().put("type","array").put("description","Tab ids."))
                    .put("keepTabId", prop("string", "Tab to keep for close_other_tabs (default active)."))
                    .put("targetProfileId", prop("string", "Destination profile for move_tabs_to_profile."))
                    .put("ids", JSONObject().put("type","array").put("description","Numeric ids (bookmarks/history/downloads/userscripts)."))
                    .put("domains", JSONObject().put("type","array").put("description","Domain names."))
                    .put("folderName", prop("string", "Destination folder for move_bookmarks."))
                    .put("fromMs", prop("integer", "History range start epoch ms."))
                    .put("toMs", prop("integer", "History range end epoch ms."))
                    .put("profileIds", JSONObject().put("type","array").put("description","Profiles to export (default current)."))
                    .put("confirm", prop("boolean", "Must be true for destructive actions.")),
                listOf("action")))

            .put(tool("page_snapshot", "One-call page snapshot: url, title, visible text (capped), links, buttons, inputs and forms summary. Read-only.",
                JSONObject().put("maxChars", prop("integer", "Text cap, default 20000, max 100000."))
                    .put("limit", prop("integer", "Max links/buttons/inputs each, default 50, cap 100."))
                    .put("tabId", tabId)))
            .put(tool("download_to_agent", "Send a completed current-profile download to the agent as base64 (id from download_manage action=list). Cap maxBytes default 5MB, hard cap 10MB; larger files are refused with size, never truncated silently.",
                JSONObject().put("id", prop("integer", "Download id from download_manage action=list."))
                    .put("maxBytes", prop("integer", "Size cap bytes, default 5242880, max 10485760.")), listOf("id")))
            .put(tool("scroll_to_element", "Scroll an element into view by CSS selector (block start|center|end|nearest, behavior auto|smooth); returns bounds + visible. Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("block", prop("string", "'start', 'center' (default), 'end', or 'nearest'."))
                    .put("behavior", prop("string", "'auto' (default) or 'smooth'."))
                    .put("tabId", tabId), listOf("selector")))
            .put(tool("highlight_element", "Highlight an element in the page for the user: temporary outline + label overlay (auto-clears after durationMs, default 5000, cap 30000). action=clear removes it now. Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector (action=highlight, default)."))
                    .put("action", prop("string", "'highlight' (default) or 'clear'."))
                    .put("label", prop("string", "Overlay label text; default the selector."))
                    .put("durationMs", prop("integer", "Auto-clear after ms, default 5000, cap 30000; 0 = stay until clear."))
                    .put("tabId", tabId)))
            .put(tool("tab_search", "Search tabs by title/URL substring across MCP-scoped profiles (locked profiles skipped, private tabs excluded unless opted in).",
                JSONObject().put("query", prop("string", "Title/URL search text."))
                    .put("limit", prop("integer", "Default 50, cap 100.")), listOf("query")))
            .put(tool("bookmark_search", "Search bookmarks by title/URL/folder substring in the current profile (scope + lock gated, private mode excluded).",
                JSONObject().put("query", prop("string", "Title/URL/folder search text."))
                    .put("limit", prop("integer", "Default 50, cap 200.")), listOf("query")))
            .put(tool("cookie_search", "Search cookies by name/domain substring across known hosts of a profile (history/bookmarks/tabs/visited hosts). Query is required — never dumps the whole jar. Values follow get_cookies rules; attributes are null (Android exposes name=value only). Requires the cookies opt-in.",
                JSONObject().put("query", prop("string", "Cookie name or domain substring."))
                    .put("profileId", prop("string", "Profile id; omit for current profile."))
                    .put("limit", prop("integer", "Max matches, default 50, cap 200.")), listOf("query")))
            .put(tool("ocr_region", "OCR a cropped region of the tab screenshot (x/y/width/height in screenshot image px, capture maxWidth 1440) on-device; same unavailable guidance as ocr_screenshot when the model/build cannot OCR.",
                JSONObject().put("x", prop("integer", "Crop left, image px."))
                    .put("y", prop("integer", "Crop top, image px."))
                    .put("width", prop("integer", "Crop width, image px."))
                    .put("height", prop("integer", "Crop height, image px."))
                    .put("maxChars", prop("integer", "Text cap, default 50000."))
                    .put("tabId", tabId), listOf("x", "y", "width", "height")))
            .put(tool("userscript_run_once", "Run userscript code ONCE in the tab without installing it (not persisted, code never echoed/logged). GM_info/GM_log/GM_addStyle provided; GM_cookie only when the code declares @grant GM_cookie AND the cookies opt-in is on (list for the current site; set/delete need an installed script). Requires the evaluate_js opt-in.",
                JSONObject().put("code", prop("string", "Script source, cap 500000 chars."))
                    .put("tabId", tabId), listOf("code")))
            .put(tool("page_text_diff", "Page text diff: action=capture stores in-memory visible text under label, compare diffs current text against it (added/removed line counts + capped lines), list/delete manage baselines. Baselines cleared on MCP stop.",
                JSONObject().put("action", prop("string", "'capture', 'compare', 'list', or 'delete'."))
                    .put("label", prop("string", "Baseline label, default 'default'."))
                    .put("limit", prop("integer", "Max added/removed lines returned each, default 100, cap 1000."))
                    .put("tabId", tabId)))

    }

    // ---- Execution ----

    /** Returns the MCP result object ({content:[...], isError?}). */
    fun call(name: String, args: JSONObject): JSONObject {
        // Track MCP activity in the McpService notification + MCP log so
        // use is visible/diagnosable while Sky is backgrounded. Recorded:
        // tool, result, duration, page domain + title, failure reason.
        // Never recorded/shown: full URLs, scripts, cookies, arguments.
        val startedAt = System.currentTimeMillis()
        fun record(ok: Boolean, error: String?) {
            val (domain, title) = pageContext(name, args)
            val cleanError = McpLog.sanitizeError(error)
            McpSettings.log(
                McpLogEntry(
                    atMs = startedAt, tool = name, ok = ok,
                    durationMs = System.currentTimeMillis() - startedAt,
                    domain = domain, title = title, error = cleanError,
                    foreground = McpRegistry.activityResumed
                )
            )
            McpService.reportToolCall(name, ok, cleanError, domain, title)
        }
        return try {
            val result = dispatch(name, args)
            record(ok = true, error = null)
            result
        } catch (e: McpToolException) {
            record(ok = false, error = e.message)
            errorResult(e.message ?: "refused")
        } catch (e: Throwable) {
            record(ok = false, error = e.message)
            errorResult("Error: ${e.message}")
        }
    }

    /**
     * Domain + title of the page a call touched, for the log/notification.
     * Cookie tools name their own URL, so their domain comes from the
     * argument (host only); everything else uses the active tab. Private
     * tabs contribute nothing.
     */
    private fun pageContext(name: String, args: JSONObject): Pair<String?, String?> {
        if (name == "get_cookies" || name == "set_cookies") {
            McpLog.domainOf(args.optString("url"))?.let { return it to null }
        }
        val vm = McpRegistry.viewModel() ?: return McpLog.domainOf(args.optString("url")) to null
        val tab = vm.currentTabs.value.firstOrNull { it.id == vm.activeTabId.value }
            ?: return McpLog.domainOf(args.optString("url")) to null
        if (tab.isPrivate) return null to null
        val domain = McpLog.domainOf(tab.url) ?: McpLog.domainOf(args.optString("url"))
        return domain to McpLog.cleanTitle(tab.title)
    }

    private fun textResult(text: String): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
        .put("isError", false)

    private fun jsonResult(json: JSONObject): JSONObject = textResult(json.toString())

    private fun errorResult(message: String): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message)))
        .put("isError", true)

    private fun dispatch(name: String, args: JSONObject): JSONObject = when (name) {
        "list_tabs" -> listTabs()
        "open_tab" -> openTab(args)
        "close_tab" -> closeTab(args)
        "navigate" -> navigate(args)
        "reload", "back", "forward" -> tabAction(name, args)
        "get_page_text" -> pageText(args)
        "get_html" -> pageHtml(args)
        "screenshot" -> screenshotMode(args)
        "evaluate_js" -> evaluateJs(args)
        "list_profiles" -> listProfiles(args)
        "switch_profile" -> switchProfile(args)
        "get_cookies" -> getCookies(args)
        "set_cookies" -> setCookies(args)
        "activate_tab" -> activateTab(args)
        "click" -> click(args)
        "type_text" -> typeText(args)
        "scroll" -> scroll(args)
        "wait_for" -> waitFor(args)
        "query_selector" -> querySelector(args)
        "find_in_page" -> findInPage(args)
        "download" -> download(args)
        "list_downloads" -> listDownloads()
        "upload_file" -> uploadFile(args)
        "list_history" -> listHistory(args)
        "delete_history" -> deleteHistory(args)
        "list_bookmarks" -> listBookmarks(args)
        "add_bookmark" -> addBookmark(args)
        "delete_bookmark" -> deleteBookmark(args)
        "network_log" -> pageLog(args, network = true)
        "console_log" -> pageLog(args, network = false)
        "press_key" -> pressKey(args)
        "hover" -> hover(args)
        "drag" -> drag(args)
        "select_option" -> selectOption(args)
        "set_checked" -> setChecked(args)
        "get_attribute" -> getAttribute(args)
        "set_attribute" -> setAttribute(args)
        "get_storage" -> storage(args, "get")
        "set_storage" -> storage(args, "set")
        "remove_storage" -> storage(args, "remove")
        "clear_storage" -> storage(args, "clear")
        "pdf_print" -> pdfPrint(args)
        "reader_mode" -> readerMode(args)
        "translate" -> translate(args)
        "block_domain" -> setDomainBlocked(args, true)
        "unblock_domain" -> setDomainBlocked(args, false)
        "list_blocked_domains" -> listBlockedDomains()
        "set_proxy" -> setProxy(args)
        "set_user_agent" -> setUserAgent(args)
        "clear_data" -> clearData(args)
        "get_text_content" -> getTextContent(args)
        "inner_html" -> innerHtml(args)
        "wait_for_navigation" -> waitForNavigation(args)
        "wait_for_network_idle" -> waitForNetworkIdle(args)
        "intercept_request" -> interceptRequest(args)
        "emulate_device" -> emulateDevice(args)
        "set_geolocation" -> setGeolocation(args)
        "set_timezone" -> setTimezone(args)
        "get_clipboard" -> getClipboard()
        "set_clipboard" -> setClipboard(args)
        "dialog_handle" -> dialogHandle(args)
        "frame_query" -> frameQuery(args)
        "shadow_dom_query" -> shadowDomQuery(args)
        "performance_metrics" -> performanceMetrics(args)
        "accessibility_tree" -> accessibilityTree(args)
        "save_page" -> savePage(args)
        "screenshot_element" -> screenshotElement(args)
        "screenshot_full_page" -> screenshotFullPage(args)
        "record_video" -> recordVideo(args)
        "har_export" -> harExport(args)
        "websocket_log" -> websocketLog(args)
        "service_worker" -> serviceWorker(args)
        "cache_storage" -> cacheStorage(args)
        "indexeddb" -> indexedDb(args)
        "permission_state" -> permissionState(args)
        "device_info" -> deviceInfo(args)
        "print_to_pdf" -> printToPdfMode(args)
        "find_elements" -> findElements(args)
        "assert" -> assertTool(args)
        "trace" -> traceTool(args)
        "coverage" -> coverageTool(args)
        "memory_snapshot" -> memorySnapshot(args)
        "cpu_throttle" -> cpuThrottle(args)
        "network_throttle" -> networkThrottle(args)
        "offline_mode" -> offlineMode(args)
        "clear_all_data" -> clearAllData(args)
        "export_profile" -> exportProfile(args)
        "import_profile" -> importProfile(args)
        "export_profile_bundle" -> exportProfileBundle(args)
        "import_profile_bundle" -> importProfileBundle(args)
        "tab_group" -> tabGroup(args)
        "reading_list" -> readingList(args)
        "share_page" -> sharePage(args)
        "voice_search" -> voiceSearch(args)
        "qr_scan" -> qrScan(args)
        "extract_links" -> extractLinks(args)
        "extract_images" -> extractImages(args)
        "extract_tables" -> extractTables(args)
        "extract_metadata" -> extractMetadata(args)
        "form_fill" -> formFill(args)
        "swipe" -> swipe(args)
        "zoom" -> zoom(args)
        "media_control" -> mediaControl(args)
        "download_manage" -> downloadManage(args)
        "tab_duplicate" -> tabDuplicate(args)
        "selection" -> selection(args)
        "http_request" -> httpRequest(args)
        "ssl_info" -> sslInfo(args)
        "create_profile" -> createProfile(args)
        "delete_profile" -> deleteProfile(args)
        "rename_profile" -> renameProfile(args)
        "clone_profile" -> cloneProfile(args)
        "userscript_manage" -> userscriptManage(args)
        "element_picker" -> elementPicker(args)
        "named_session" -> namedSession(args)
        "screenshot_diff" -> screenshotDiff(args)
        "ocr_screenshot" -> ocrScreenshot(args)
        "bulk_action" -> bulkAction(args)
        "page_snapshot" -> pageSnapshot(args)
        "wait_for_selector" -> waitForSelector(args)
        "screenshot_grid" -> screenshotGrid(args)
        "download_to_agent" -> downloadToAgent(args)
        // Batch 9
        "scroll_to_element" -> scrollToElement(args)
        "highlight_element" -> highlightElement(args)
        "tab_search" -> tabSearch(args)
        "bookmark_search" -> bookmarkSearch(args)
        "cookie_search" -> cookieSearch(args)
        "ocr_region" -> ocrRegion(args)
        "userscript_run_once" -> userscriptRunOnce(args)
        "page_text_diff" -> pageTextDiff(args)
        // Compact aliases (batch 9): unlisted in tools/list, dispatch
        // kept so existing agent prompts keep working. Canonical:
        // pdf_print=print_to_pdf mode=dialog, wait_for_selector=
        // wait_for selector+state, screenshot_element/full_page/grid=
        // screenshot mode=element/full_page/grid, profile_search=
        // list_profiles query, list_downloads=download_manage
        // action=list, delete_*=bulk_action.
        "profile_search" -> profileSearch(args)
        else -> throw McpToolException("Unknown tool: $name")
    }

    // ---- Helpers ----

    private fun viewModel(): BrowserViewModel =
        McpRegistry.viewModel() ?: throw McpToolException("Browser UI is not open; open Sky first.")

    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var value: T? = null
        var failure: Throwable? = null
        Handler(Looper.getMainLooper()).post {
            try { value = block() } catch (t: Throwable) { failure = t }
            latch.countDown()
        }
        if (!latch.await(MAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw McpToolException("Timed out waiting for the browser UI thread.")
        }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    /** Resolves target tab id (arg or active) and enforces scope/private gates. */
    private fun resolveTabId(args: JSONObject): String {
        val vm = viewModel()
        val tabId = args.optString("tabId").ifBlank { vm.activeTabId.value }
        if (tabId.isBlank()) throw McpToolException("No active tab.")
        val tab = vm.currentTabs.value.firstOrNull { it.id == tabId }
            ?: vm.normalTabs.value.firstOrNull { it.id == tabId }
            ?: throw McpToolException("Tab not found (or not in the current profile): $tabId")
        if (tab.isPrivate && !McpSettings.state.value.allowPrivateTabs) {
            throw McpToolException("Private tabs are excluded from MCP (opt in under Settings > MCP server).")
        }
        if (!tab.isPrivate && !McpSettings.profileInScope(tab.profileId)) {
            throw McpToolException("Profile ${tab.profileId} is not in MCP scope.")
        }
        return tabId
    }

    /**
     * Waits for a tab's WebView to be composed/registered, activating the
     * tab first if it has none. While the app is backgrounded composition
     * still runs for tab-host state, but a just-opened or just-switched
     * tab needs a beat to register; failing instantly with "not loaded"
     * made every background open_tab unreadable. Returns null on timeout
     * (caller decides between a clear error and a deferred result).
     */
    private fun awaitWebView(tabId: String, timeoutMs: Long = WEBVIEW_WAIT_MS): android.webkit.WebView? {
        McpRegistry.tab(tabId)?.webView()?.let { return it }
        val vm = viewModel()
        onMain { if (vm.activeTabId.value != tabId) vm.selectTab(tabId, autoDismiss = false) }
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastPoke = System.currentTimeMillis()
        while (System.currentTimeMillis() < deadline) {
            McpRegistry.tab(tabId)?.webView()?.let { return it }
            // New background tab (Redmi): composition can be deferred
            // while stopped; re-selecting periodically re-triggers the
            // tab-host state emission instead of waiting passively.
            if (System.currentTimeMillis() - lastPoke > 2_000) {
                lastPoke = System.currentTimeMillis()
                runCatching { onMain { vm.selectTab(tabId, autoDismiss = false) } }
            }
            Thread.sleep(100)
        }
        return McpRegistry.tab(tabId)?.webView()
    }

    private fun backgroundNote(): String =
        if (McpRegistry.activityResumed) ""
        else " Sky is in the background; bring it to the foreground and retry."

    private fun runJs(tabId: String, script: String): String {
        val webView = awaitWebView(tabId)
            ?: throw McpToolException(
                "Tab WebView is not loaded yet; navigate or activate it first." + backgroundNote()
            )
        // Auth/bot-check compatibility hosts hide every JS bridge
        // (including __skyMcp) from page scripts, so the bridge result
        // channel cannot work there. Fall back to the evaluateJavascript
        // value callback: synchronous results only, async scripts get an
        // honest error instead of a 15s timeout.
        val pageUrl = onMain { webView.url }
        if (com.sky.browser.privacy.AuthCompat.isAuthCompatUrl(pageUrl)) {
            return runJsViaCallback(webView, script)
        }
        val requestId = McpJsBridge.newRequest()
        val wrapped = """
            (function(){
              var done = function(v){
                try { ${McpJsBridge.NAME}.result(${JSONObject.quote(requestId)},
                  typeof v === 'string' ? v : JSON.stringify(v === undefined ? null : v)); } catch(e) {}
              };
              try {
                var r = (function(){ return ($script); })();
                if (r && typeof r.then === 'function') {
                  r.then(done, function(e){ done(JSON.stringify({__mcpError: String(e)})); });
                } else { done(r); }
              } catch(e) { done(JSON.stringify({__mcpError: String(e)})); }
            })();
        """.trimIndent()
        onMain {
            // Backgrounded page: un-pause WebView + timers so JS runs now,
            // not when Sky returns to foreground.
            runCatching { webView.onResume() }
            runCatching { webView.resumeTimers() }
            webView.evaluateJavascript(wrapped, null)
        }
        val payload = McpJsBridge.await(requestId, JS_TIMEOUT_MS)
            ?: throw McpToolException(
                "JavaScript evaluation timed out." +
                    if (McpRegistry.activityResumed) ""
                    else " Sky is in the background and page timers may be paused; " +
                        "bring it to the foreground and retry."
            )
        val parsed = runCatching { JSONObject(payload) }.getOrNull()
        parsed?.optString("__mcpError")?.takeIf { it.isNotBlank() }?.let {
            throw McpToolException("JavaScript error: $it")
        }
        return payload
    }

    private fun runJsViaCallback(webView: android.webkit.WebView, script: String): String {
        val wrapped = """
            (function(){
              try {
                var r = (function(){ return ($script); })();
                if (r && typeof r.then === 'function') {
                  return JSON.stringify({__mcpError:
                    'async JavaScript is unavailable on auth-compatibility hosts (JS bridges hidden)'});
                }
                return typeof r === 'string' ? r
                  : JSON.stringify(r === undefined ? null : r);
              } catch(e) {
                return JSON.stringify({__mcpError: String(e)});
              }
            })();
        """.trimIndent()
        val latch = CountDownLatch(1)
        var raw: String? = null
        onMain {
            runCatching { webView.onResume() }
            runCatching { webView.resumeTimers() }
            webView.evaluateJavascript(wrapped) { value ->
                raw = value
                latch.countDown()
            }
        }
        if (!latch.await(JS_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw McpToolException(
                "JavaScript evaluation timed out." +
                    if (McpRegistry.activityResumed) ""
                    else " Sky is in the background and page timers may be paused; " +
                        "bring it to the foreground and retry."
            )
        }
        // evaluateJavascript JSON-encodes the return value.
        val payload = raw?.let {
            runCatching { org.json.JSONArray("[$it]").optString(0) }.getOrNull()
        } ?: throw McpToolException("JavaScript evaluation returned no result.")
        val parsed = runCatching { JSONObject(payload) }.getOrNull()
        parsed?.optString("__mcpError")?.takeIf { it.isNotBlank() }?.let {
            throw McpToolException("JavaScript error: $it")
        }
        return payload
    }

    // ---- Tools ----

    private fun listTabs(): JSONObject {
        val vm = viewModel()
        val allowPrivate = McpSettings.state.value.allowPrivateTabs
        val tabs = JSONArray()
        for (tab in vm.currentTabs.value) {
            if (tab.isPrivate && !allowPrivate) continue
            if (!tab.isPrivate && !McpSettings.profileInScope(tab.profileId)) continue
            val active = vm.activeTabState.value?.takeIf { it.id == tab.id }
            tabs.put(JSONObject()
                .put("tabId", tab.id)
                .put("profileId", tab.profileId)
                .put("url", active?.url ?: tab.url)
                .put("title", active?.title ?: tab.title)
                .put("active", tab.id == vm.activeTabId.value)
                .put("private", tab.isPrivate)
                .put("loaded", McpRegistry.tab(tab.id) != null)
                .put("loading", active?.isLoading ?: false))
        }
        return jsonResult(JSONObject()
            .put("currentProfileId", vm.currentProfileId.value)
            .put("privateMode", vm.isPrivateMode.value)
            .put("browserForeground", McpRegistry.activityResumed)
            .put("tabs", tabs))
    }

    /**
     * MCP navigation is http(s) or a search query only. Explicit other
     * schemes (file:, data:, javascript:, intent:, about:, content:) are
     * refused: a token holder must not reach local files or script URLs
     * through navigate/open_tab. Bare hosts and phrases pass through to
     * the omnibox parser.
     */
    private fun requireNavigableUrl(url: String) {
        val match = Regex("^([A-Za-z][A-Za-z0-9+.-]*):").find(url.trim())
        val scheme = match?.groupValues?.get(1)?.lowercase()
        // host:port (example.com:8080/path, localhost:8931) is not a scheme.
        val afterColon = match?.let { url.trim().substring(it.value.length) } ?: ""
        val looksLikeHostPort = scheme != null && afterColon.firstOrNull()?.isDigit() == true
        if (scheme != null && !looksLikeHostPort && scheme != "http" && scheme != "https") {
            throw McpToolException("Refused URL scheme '$scheme:' — MCP navigation is http(s) or a search query only.")
        }
    }

    private fun openTab(args: JSONObject): JSONObject {
        val vm = viewModel()
        if (vm.isPrivateMode.value && !McpSettings.state.value.allowPrivateTabs) {
            throw McpToolException("Browser is in private mode; private tabs are excluded from MCP.")
        }
        val profileId = vm.currentProfileId.value
        if (!McpSettings.profileInScope(profileId)) {
            throw McpToolException("Current profile $profileId is not in MCP scope.")
        }
        val url = args.optString("url")
        if (url.isNotBlank()) requireNavigableUrl(url)
        val tabId = onMain { vm.mcpOpenTab(url, profileId) }
        // Wait for the new tab's WebView to compose/register so an
        // immediate get_page_text works, foreground or background. On
        // timeout the tab still exists and loads when Sky is foregrounded;
        // say so instead of pretending it is ready.
        val loaded = awaitWebView(tabId) != null
        val result = JSONObject()
            .put("tabId", tabId).put("profileId", profileId).put("url", url)
            .put("loaded", loaded)
            .put("browserForeground", McpRegistry.activityResumed)
        if (!loaded) {
            result.put(
                "note",
                "Tab created but its WebView has not loaded yet." + backgroundNote()
            )
        }
        return jsonResult(result)
    }

    private fun closeTab(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val vm = viewModel()
        onMain { vm.closeTab(tabId) }
        return textResult("Closed tab $tabId")
    }

    private fun navigate(args: JSONObject): JSONObject {
        val url = args.optString("url").ifBlank { throw McpToolException("url is required") }
        requireNavigableUrl(url)
        val tabId = resolveTabId(args)
        val vm = viewModel()
        // Background navigate (Redmi bug): LoadUrl SharedFlow collector
        // is Compose LaunchedEffect, paused backgrounded, event lost,
        // tab never loads, screenshot "WebView is not loaded". Load
        // the registered WebView directly instead.
        val wv = awaitWebView(tabId, 15_000)
        val parsed = onMain { vm.mcpNavigate(tabId, url, directLoad = wv != null) }
        if (wv != null && parsed.isNotBlank()) {
            onMain {
                runCatching { wv.onResume() }
                runCatching { wv.resumeTimers() }
                wv.loadUrl(parsed)
            }
        }
        // Honest loaded: poll until the new document commits (readyState
        // leaves the previous page). Returning loaded=true on WebView
        // existence alone raced DOM tools against the previous/partial
        // document on Redmi background (query_selector h1 count 0,
        // wait_for timeout on a page get_page_text could already read).
        var readyState = ""
        var committed = false
        if (wv != null && parsed.isNotBlank()) {
            val deadline = System.currentTimeMillis() + NAVIGATE_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                val state = runCatching {
                    jsJson(tabId, "(function(){return {readyState:document.readyState,url:location.href};})()")
                }.getOrNull()
                if (state != null) {
                    readyState = state.optString("readyState")
                    val here = state.optString("url")
                    val targetHost = runCatching { java.net.URI(parsed).host }.getOrNull()
                    val hereHost = runCatching { java.net.URI(here).host }.getOrNull()
                    if (here.isNotBlank() && here != "about:blank" &&
                        (targetHost == null || hereHost == targetHost) &&
                        (readyState == "interactive" || readyState == "complete")
                    ) { committed = true; break }
                }
                Thread.sleep(250)
            }
        }
        return jsonResult(
            JSONObject().put("tabId", tabId).put("url", parsed.ifBlank { url })
                .put("loaded", committed)
                .put("readyState", readyState)
                .put("browserForeground", McpRegistry.activityResumed)
        )
    }

    private fun tabAction(action: String, args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val vm = viewModel()
        awaitWebView(tabId)
        onMain { vm.mcpTabAction(tabId, action) }
        return textResult("$action tab $tabId")
    }

    private fun pageText(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val cap = args.optInt("maxChars", MAX_TEXT_CHARS).coerceIn(1_000, MAX_TEXT_CHARS)
        // innerText is layout-dependent and drops content when the
        // WebView is backgrounded/not laid out; textContent is not.
        val raw = runJs(tabId, "((document.body ? (document.body.innerText || document.body.textContent || '') : '')).slice(0, $cap)")
        val text = runCatching { JSONObject("{\"v\":$raw}").optString("v") }.getOrDefault(raw)
        return textResult(text)
    }

    private fun pageHtml(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val cap = args.optInt("maxChars", MAX_HTML_CHARS).coerceIn(1_000, MAX_HTML_CHARS)
        val raw = runJs(tabId, "document.documentElement.outerHTML.slice(0, $cap)")
        val html = runCatching { JSONObject("{\"v\":$raw}").optString("v") }.getOrDefault(raw)
        return textResult(html)
    }

    /** True when sampled pixels are (near-)uniform white/transparent. */
    private fun isBlank(bitmap: Bitmap): Boolean {
        val stepX = (bitmap.width / 16).coerceAtLeast(1)
        val stepY = (bitmap.height / 16).coerceAtLeast(1)
        var x = stepX / 2
        while (x < bitmap.width) {
            var y = stepY / 2
            while (y < bitmap.height) {
                val px = bitmap[x, y]
                val a = android.graphics.Color.alpha(px)
                if (a > 8) {
                    val r = android.graphics.Color.red(px)
                    val g = android.graphics.Color.green(px)
                    val b = android.graphics.Color.blue(px)
                    if (r < 248 || g < 248 || b < 248) return false
                }
                y += stepY
            }
            x += stepX
        }
        return true
    }

    // TODO(foreground-experimental, Xi 2026-12-26, dev-7 Redmi):
    // Keep run Foreground is Experimental. When the app is fully
    // backgrounded on a real device, the tab WebView is killed / not
    // loaded ("Tab WebView is not loaded") despite the KeepFG service
    // and its render loop, so MCP screenshot always fails in the
    // background there. Other MCP tools keep working backgrounded,
    // and screenshot works foreground/PiP (browserForeground=true)
    // and on the emulator. Future work: keep/revive the WebView
    // itself while backgrounded (not just the render cache), prove
    // it on the Redmi with browserForeground=false, then drop the
    // Experimental badge. Do not claim background screenshot fixed
    // from emulator/foreground evidence.
    // Runs on an MCP server (worker) thread; every WebView touch below is
    // marshalled through onMain. AGP 9.5 lint infers a main-thread
    // requirement from the onMain lambda and flags the polling loop.
    @SuppressLint("ThreadConstraint")
    private fun screenshot(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        // Wait for the page to finish loading before capturing: a
        // screenshot taken mid-load is blank even with Keep run
        // Foreground rendering. Bounded wait, then capture anyway.
        run {
            val deadline = System.currentTimeMillis() + 6_000
            while (System.currentTimeMillis() < deadline) {
                val progress = runCatching {
                    onMain { McpRegistry.tab(tabId)?.webView()?.progress ?: 100 }
                }.getOrDefault(100)
                if (progress >= 100) break
                Thread.sleep(250)
            }
            Thread.sleep(400) // render settle after load finish
        }
        // Keep run Foreground (independent feature): its loop keeps a fresh
        // render of the active tab (static pages included); return that
        // same render instead of drawing a cold backgrounded WebView.
        run {
            // Fresh cached render wins regardless of toggle state now:
            // it is the last valid background frame.
            val cached = com.sky.browser.foreground.PageRender.cached(tabId)
            if (cached != null) {
                val out = ByteArrayOutputStream()
                cached.compress(Bitmap.CompressFormat.PNG, 100, out)
                val png = out.toByteArray()
                if (png.size <= MAX_SCREENSHOT_BYTES) {
                    return JSONObject()
                        .put("content", JSONArray().put(JSONObject()
                            .put("type", "image")
                            .put("data", Base64.encodeToString(png, Base64.NO_WRAP))
                            .put("mimeType", "image/png")))
                        .put("isError", false)
                }
            }
        }
        val webView = awaitWebView(tabId, 15_000)
            ?: throw McpToolException("Tab WebView is not loaded." + backgroundNote())
        // Let Compose lay the tab out before drawing it; in the
        // background layout can take longer than a fixed sleep.
        val layoutDeadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < layoutDeadline) {
            val laidOut = onMain { webView.width > 0 && webView.height > 0 }
            if (laidOut) break
            Thread.sleep(100)
        }
        // A hardware-accelerated WebView with no window (app
        // backgrounded) composites nothing into a software canvas:
        // draw() yields a blank white PNG even though the page is
        // alive. Force a software layer and a fresh frame first.
        val prevLayer = onMain {
            runCatching { webView.onResume() }
            runCatching { webView.resumeTimers() }
            val prev = webView.layerType
            if (prev != android.view.View.LAYER_TYPE_SOFTWARE) {
                webView.setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
            }
            webView.invalidate()
            prev
        }
        Thread.sleep(700)
        val png = try {
            onMain {
            runCatching { webView.onResume() }
            runCatching { webView.resumeTimers() }
            var width = webView.width
            var height = webView.height
            if (width <= 0 || height <= 0) {
                // A tab composed while backgrounded never got a window
                // layout pass. Measure/layout it offscreen at display
                // size so it can still be drawn; foreground layout will
                // redo this properly when Sky returns.
                val metrics = webView.resources.displayMetrics
                val w = metrics.widthPixels.coerceAtLeast(1)
                val h = metrics.heightPixels.coerceAtLeast(1)
                webView.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
                )
                webView.layout(0, 0, w, h)
                width = webView.width
                height = webView.height
            }
            if (width <= 0 || height <= 0) {
                throw McpToolException(
                    "Tab is not laid out (width=$width height=$height)." + backgroundNote()
                )
            }
            if (width > 8192 || height > 8192) {
                throw McpToolException("Tab is too large to screenshot (width=$width height=$height).")
            }
            var scale = minOf(1f, 720f / width)
            var bytes: ByteArray
            do {
                val bitmap = createBitmap(
                    (width * scale).toInt().coerceAtLeast(1),
                    (height * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888
                )
                val canvas = Canvas(bitmap)
                canvas.scale(scale, scale)
                webView.draw(canvas)
                if (isBlank(bitmap)) {
                    // Software draw still blank: fall back to the
                    // legacy picture capture, which records the
                    // display list without needing a window.
                    @Suppress("DEPRECATION")
                    val picture = runCatching { webView.capturePicture() }.getOrNull()
                    if (picture != null && picture.width > 0 && picture.height > 0) {
                        canvas.drawColor(android.graphics.Color.WHITE)
                        canvas.withScale(
                            width.toFloat() / picture.width,
                            height.toFloat() / picture.height
                        ) { picture.draw(canvas) }
                    }
                }
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                bitmap.recycle()
                bytes = out.toByteArray()
                scale *= 0.7f
            } while (bytes.size > MAX_SCREENSHOT_BYTES && scale > 0.05f)
            bytes
            }
        } catch (e: McpToolException) {
            throw e
        } catch (t: Throwable) {
            // Drawing a backgrounded/destroyed WebView must surface as a
            // tool error, never take the app down with it.
            throw McpToolException("Screenshot failed: ${t.message}" + backgroundNote())
        }
        if (!com.sky.browser.foreground.KeepRunForegroundSettings.enabled.value) {
            runCatching { onMain { webView.setLayerType(prevLayer, null); webView.invalidate() } }
        }
        if (png.size > MAX_SCREENSHOT_BYTES) throw McpToolException("Screenshot exceeds size cap.")
        return JSONObject()
            .put("content", JSONArray().put(JSONObject()
                .put("type", "image")
                .put("data", Base64.encodeToString(png, Base64.NO_WRAP))
                .put("mimeType", "image/png")))
            .put("isError", false)
    }

    private fun evaluateJs(args: JSONObject): JSONObject {
        if (!McpSettings.state.value.allowEvaluateJs) {
            throw McpToolException("evaluate_js is disabled. Enable it under Settings > MCP server (separate opt-in).")
        }
        val script = args.optString("script").ifBlank { throw McpToolException("script is required") }
        if (script.length > 100_000) throw McpToolException("script exceeds 100000 chars.")
        val tabId = resolveTabId(args)
        return textResult(runJs(tabId, script))
    }

    private fun listProfiles(args: JSONObject): JSONObject {
        val vm = viewModel()
        val query = args.optString("query").trim()
        val limit = args.optInt("limit", 50).coerceIn(1, 100)
        val all = vm.profiles.value
        // Compact canonical for profile_search: same numeric
        // exact/prefix semantics via McpBatch9.profileMatches.
        val matched = if (query.isBlank()) all else all.filter {
            McpBatch9.profileMatches(query, it.displayName, it.groupName)
        }
        val profiles = JSONArray()
        for (profile in matched.take(if (query.isBlank()) Int.MAX_VALUE else limit)) {
            profiles.put(JSONObject()
                .put("profileId", profile.id)
                .put("name", profile.displayName)
                .put("group", profile.groupName)
                .put("pinned", profile.pinned)
                .put("current", profile.id == vm.currentProfileId.value)
                .put("isDefault", profile.id ==
                    WebViewProfileManager.DEFAULT_PROFILE_ID)
                .put("inScope", McpSettings.profileInScope(profile.id))
                .put("locked", vm.mcpProfileLocked(profile.id)))
        }
        val result = JSONObject()
            .put("currentProfileId", vm.currentProfileId.value)
            .put("profiles", profiles)
        if (query.isNotBlank()) {
            result.put("query", query).put("count", matched.size)
        }
        return jsonResult(result)
    }

    private fun switchProfile(args: JSONObject): JSONObject {
        val profileId = args.optString("profileId").ifBlank { throw McpToolException("profileId is required") }
        val vm = viewModel()
        if (vm.profiles.value.none { it.id == profileId }) {
            throw McpToolException("Profile not found: $profileId")
        }
        if (!McpSettings.profileInScope(profileId)) {
            throw McpToolException("Profile $profileId is not in MCP scope.")
        }
        if (vm.mcpProfileLocked(profileId)) {
            throw McpToolException("Profile $profileId is device-auth locked; unlock it in the app first. MCP never bypasses the lock.")
        }
        onMain { vm.switchProfile(profileId) }
        Thread.sleep(300)
        return jsonResult(JSONObject()
            .put("currentProfileId", vm.currentProfileId.value)
            .put("activeTabId", vm.activeTabId.value)
            .put("browserForeground", McpRegistry.activityResumed))
    }

    private fun cookieProfileId(args: JSONObject): String {
        val vm = viewModel()
        val profileId = args.optString("profileId").ifBlank { vm.currentProfileId.value }
        if (profileId == "private_session") {
            if (!McpSettings.state.value.allowPrivateTabs) {
                throw McpToolException("Private profile cookies are excluded from MCP.")
            }
            return profileId
        }
        // Must be a real profile: an unknown id would otherwise pass the
        // default all-profiles scope and create a fresh cookie jar.
        if (vm.profiles.value.none { it.id == profileId }) {
            throw McpToolException("Profile not found: $profileId")
        }
        if (!McpSettings.profileInScope(profileId)) {
            throw McpToolException("Profile $profileId is not in MCP scope.")
        }
        // Same lock gate as switch_profile: cookie tools must not read or
        // write a device-auth locked profile's session jar.
        if (vm.mcpProfileLocked(profileId)) {
            throw McpToolException("Profile $profileId is device-auth locked; unlock it in the app first. MCP never bypasses the lock.")
        }
        return profileId
    }

    /** Cookie tools operate on http(s) URLs only; returns the URL host. */
    private fun requireCookieUrl(url: String): String {
        val uri = runCatching { url.toUri() }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        val host = uri?.host?.lowercase()
        if ((scheme != "http" && scheme != "https") || host.isNullOrBlank()) {
            throw McpToolException("Cookie url must be an http(s) URL with a host: $url")
        }
        return host
    }

    private fun requireCookiesOptIn() {
        if (!McpSettings.state.value.allowCookies) {
            throw McpToolException("Cookie tools are disabled. Enable them under Settings > MCP server (separate opt-in).")
        }
    }

    private fun getCookies(args: JSONObject): JSONObject {
        requireCookiesOptIn()
        val profileId = cookieProfileId(args)
        val vm = viewModel()
        val url = args.optString("url").ifBlank {
            vm.activeTabState.value?.url?.takeIf { it.isNotBlank() }
                ?: throw McpToolException("url is required (no active tab URL).")
        }
        requireCookieUrl(url)
        val cookies = onMain {
            val manager = WebViewProfileManager.cookieManagerForCreating(appContext(), profileId)
            manager.flush()
            var header = manager.getCookie(url)
            if (header.isNullOrBlank()) {
                val origin = runCatching {
                    val u = url.toUri()
                    "${u.scheme}://${u.host}/"
                }.getOrNull()
                if (origin != null && origin != url) header = manager.getCookie(origin)
            }
            UserScriptCookies.parseCookieHeader(header)
        }
        val array = JSONArray()
        for (cookie in cookies) {
            array.put(JSONObject()
                .put("name", cookie.name)
                .put("value", cookie.value)
                // Android CookieManager exposes name=value only (HttpOnly
                // included). Attributes are null, never fabricated.
                .put("domain", JSONObject.NULL)
                .put("path", JSONObject.NULL)
                .put("secure", JSONObject.NULL)
                .put("httpOnly", JSONObject.NULL)
                .put("sameSite", JSONObject.NULL)
                .put("expirationDate", JSONObject.NULL)
                .put("session", JSONObject.NULL))
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("url", url).put("cookies", array))
    }

    private fun setCookies(args: JSONObject): JSONObject {
        requireCookiesOptIn()
        val profileId = cookieProfileId(args)
        val url = args.optString("url").ifBlank { throw McpToolException("url is required") }
        val urlHost = requireCookieUrl(url)
        val cookies = args.optJSONArray("cookies") ?: throw McpToolException("cookies array is required")
        if (cookies.length() > 200) throw McpToolException("At most 200 cookies per call.")
        val setStrings = (0 until cookies.length()).map { i ->
            val c = cookies.optJSONObject(i) ?: throw McpToolException("cookies[$i] is not an object")
            // Domain attribute must cover the URL host (same rule as the
            // cookie-editor import): no planting cookies for foreign sites.
            val domainAttr = c.optString("domain").takeIf { it.isNotBlank() }
            if (domainAttr != null) {
                val d = domainAttr.trim().lowercase().removePrefix(".")
                if (urlHost != d && !urlHost.endsWith(".$d")) {
                    throw McpToolException("cookies[$i]: domain $domainAttr does not cover $urlHost")
                }
            }
            try {
                UserScriptCookies.buildSetCookie(
                    name = c.optString("name"),
                    value = c.optString("value"),
                    domain = c.optString("domain").takeIf { it.isNotBlank() },
                    path = c.optString("path").takeIf { it.isNotBlank() },
                    secure = c.optBoolean("secure", false),
                    httpOnly = c.optBoolean("httpOnly", false),
                    sameSite = c.optString("sameSite").takeIf { it.isNotBlank() },
                    expirationDateSeconds = if (c.has("expirationDate") && !c.isNull("expirationDate"))
                        c.optLong("expirationDate") else null
                )
            } catch (e: IllegalArgumentException) {
                throw McpToolException("cookies[$i]: ${e.message}")
            }
        }
        onMain {
            val manager = WebViewProfileManager.cookieManagerForCreating(appContext(), profileId)
            setStrings.forEach { manager.setCookie(url, it) }
            manager.flush()
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("url", url).put("set", setStrings.size))
    }

    // ---- Interaction / data tools (Xi: lengkapi MCP tools) ----
    // Interaction tools (click/type_text/upload_file) can submit forms
    // and mutate pages: same power class as evaluate_js, same opt-in.
    // Read tools follow get_page_text. Data tools are current-profile
    // only, scope + lock gated, private mode excluded.

    private fun requireInteractionOptIn(tool: String) {
        if (!McpSettings.state.value.allowEvaluateJs) {
            throw McpToolException(
                "$tool is disabled. It shares the evaluate_js opt-in " +
                    "(Settings > MCP server) because it can mutate/submit pages."
            )
        }
    }

    private fun jsJson(tabId: String, script: String): JSONObject {
        val raw = runJs(tabId, script)
        return runCatching { JSONObject(raw) }.getOrElse {
            throw McpToolException("Unexpected page result: ${raw.take(200)}")
        }
    }

    private fun activateTab(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val vm = viewModel()
        onMain { vm.selectTab(tabId, autoDismiss = false) }
        val loaded = awaitWebView(tabId) != null
        return jsonResult(JSONObject()
            .put("tabId", tabId).put("activeTabId", vm.activeTabId.value)
            .put("loaded", loaded)
            .put("browserForeground", McpRegistry.activityResumed))
    }

    private fun click(args: JSONObject): JSONObject {
        requireInteractionOptIn("click")
        val tabId = resolveTabId(args)
        val selector = args.optString("selector")
        val text = args.optString("text")
        val hasPoint = args.has("x") && args.has("y")
        if (selector.isBlank() && text.isBlank() && !hasPoint) {
            throw McpToolException("selector, text, or x+y is required")
        }
        val find = when {
            selector.isNotBlank() ->
                "document.querySelector(${JSONObject.quote(selector)})"
            text.isNotBlank() -> """
                (function(){var t=${JSONObject.quote(text.lowercase())};
                var els=document.querySelectorAll('a,button,[role=button],input[type=submit],input[type=button]');
                for(var i=0;i<els.length;i++){var s=(els[i].innerText||els[i].value||'').trim().toLowerCase();
                if(s.indexOf(t)>=0)return els[i];}return null;})()
            """.trimIndent()
            else -> "document.elementFromPoint(${args.optInt("x")},${args.optInt("y")})"
        }
        val result = jsJson(tabId, """
            (function(){var el=$find;
            if(!el)return {clicked:false,error:'element not found'};
            el.scrollIntoView({block:'center'});
            var info={clicked:true,tag:el.tagName.toLowerCase(),
              text:(el.innerText||el.value||'').trim().slice(0,200),
              href:el.href||null};
            el.click();return info;})()
        """.trimIndent())
        if (!result.optBoolean("clicked")) {
            throw McpToolException("Click failed: ${result.optString("error", "element not found")}")
        }
        return jsonResult(result)
    }

    private fun typeText(args: JSONObject): JSONObject {
        requireInteractionOptIn("type_text")
        val tabId = resolveTabId(args)
        val selector = args.optString("selector").ifBlank { throw McpToolException("selector is required") }
        if (!args.has("text")) throw McpToolException("text is required")
        val text = args.optString("text")
        if (text.length > 100_000) throw McpToolException("text exceeds 100000 chars.")
        val submit = args.optBoolean("submit", false)
        val clear = args.optBoolean("clear", true)
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {typed:false,error:'element not found'};
            el.scrollIntoView({block:'center'});el.focus();
            var v=${JSONObject.quote(text)};
            if(el.isContentEditable){if($clear)el.innerText='';document.execCommand('insertText',false,v);}
            else{var proto=el.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;
              var setter=Object.getOwnPropertyDescriptor(proto,'value');
              var next=$clear?v:(el.value||'')+v;
              if(setter&&setter.set)setter.set.call(el,next);else el.value=next;
              el.dispatchEvent(new Event('input',{bubbles:true}));
              el.dispatchEvent(new Event('change',{bubbles:true}));}
            var submitted=false;
            if($submit){var form=el.form||el.closest('form');
              if(form){if(form.requestSubmit)form.requestSubmit();else form.submit();submitted=true;}
              else{el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',bubbles:true}));submitted=true;}}
            return {typed:true,tag:el.tagName.toLowerCase(),
              value:(el.value!==undefined?el.value:el.innerText||'').slice(0,200),submitted:submitted};})()
        """.trimIndent())
        if (!result.optBoolean("typed")) {
            throw McpToolException("Type failed: ${result.optString("error", "element not found")}")
        }
        return jsonResult(result)
    }

    private fun scroll(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val selector = args.optString("selector")
        val to = args.optString("to").lowercase()
        val script = when {
            selector.isNotBlank() -> """
                (function(){var el=document.querySelector(${JSONObject.quote(selector)});
                if(!el)return {scrolled:false,error:'element not found'};
                el.scrollIntoView({block:'center'});
                return {scrolled:true,x:window.scrollX,y:window.scrollY};})()
            """.trimIndent()
            to == "top" -> "(function(){window.scrollTo(0,0);return {scrolled:true,x:window.scrollX,y:window.scrollY};})()"
            to == "bottom" -> "(function(){window.scrollTo(0,document.body.scrollHeight);return {scrolled:true,x:window.scrollX,y:window.scrollY};})()"
            else -> "(function(){window.scrollBy(${args.optInt("dx")},${args.optInt("dy")});" +
                "return {scrolled:true,x:window.scrollX,y:window.scrollY};})()"
        }
        val result = jsJson(tabId, script)
        if (!result.optBoolean("scrolled")) {
            throw McpToolException("Scroll failed: ${result.optString("error", "element not found")}")
        }
        return jsonResult(result)
    }

    private fun waitFor(args: JSONObject): JSONObject {
        // Compact canonical for wait_for_selector: selector+state.
        if (args.optString("state").isNotBlank()) {
            return waitForSelector(args)
        }
        val tabId = resolveTabId(args)
        val selector = args.optString("selector")
        val text = args.optString("text")
        val url = args.optString("url")
        if (selector.isBlank() && text.isBlank() && url.isBlank()) {
            throw McpToolException("selector, text, and/or url is required")
        }
        val timeoutMs = args.optLong("timeoutMs", 10_000).coerceIn(500, 30_000)
        val checks = mutableListOf<String>()
        if (selector.isNotBlank()) {
            checks += "!!document.querySelector(${JSONObject.quote(selector)})"
        }
        if (text.isNotBlank()) {
            // Title counts as page text: example.com carries
            // "Example Domain" only in <title> now (no h1/body text),
            // and waiting for the page name is the natural call.
            checks += "(((document.title||'').indexOf(${JSONObject.quote(text)})>=0)" +
                "||((document.body?(document.body.innerText||''):'').indexOf(${JSONObject.quote(text)})>=0)" +
                "||((document.body?(document.body.textContent||''):'').indexOf(${JSONObject.quote(text)})>=0))"
        }
        if (url.isNotBlank()) {
            checks += "(location.href.indexOf(${JSONObject.quote(url)})>=0)"
        }
        val script = "(function(){return {found:${checks.joinToString("&&")},url:location.href,title:document.title,readyState:document.readyState,bodyChildTags:document.body?Array.from(document.body.children).slice(0,20).map(function(c){return c.tagName.toLowerCase();}):[]};})()"
        val started = System.currentTimeMillis()
        while (true) {
            val result = jsJson(tabId, script)
            val elapsed = System.currentTimeMillis() - started
            if (result.optBoolean("found")) {
                return jsonResult(result.put("elapsedMs", elapsed))
            }
            if (elapsed >= timeoutMs) {
                throw McpToolException("wait_for timed out after ${timeoutMs}ms (selector/text/url not present). url=${result.optString("url")} title=${result.optString("title")} readyState=${result.optString("readyState")} bodyChildTags=${result.optJSONArray("bodyChildTags")}")
            }
            Thread.sleep(250)
        }
    }

    private fun querySelector(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val selector = args.optString("selector").ifBlank { throw McpToolException("selector is required") }
        val limit = args.optInt("limit", 20).coerceIn(1, 50)
        val script = """
            (function(){var els=document.querySelectorAll(${JSONObject.quote(selector)});
            var out=[];
            for(var i=0;i<els.length&&i<$limit;i++){var el=els[i];var r=el.getBoundingClientRect();
              out.push({tag:el.tagName.toLowerCase(),id:el.id||null,
                className:(el.className&&el.className.baseVal!==undefined?el.className.baseVal:String(el.className||'')).slice(0,100),
                text:(el.innerText||el.textContent||'').trim().slice(0,200),
                href:el.href||null,
                value:(el.value!==undefined&&el.type!=='password')?String(el.value).slice(0,200):null,
                type:el.type||null,
                rect:{x:Math.round(r.x),y:Math.round(r.y),width:Math.round(r.width),height:Math.round(r.height)},
                visible:r.width>0&&r.height>0&&getComputedStyle(el).visibility!=='hidden'});}
            return {count:els.length,elements:out,url:location.href,readyState:document.readyState,title:document.title,bodyChildTags:document.body?Array.from(document.body.children).slice(0,20).map(function(c){return c.tagName.toLowerCase();}):[],htmlLength:document.documentElement?document.documentElement.outerHTML.length:0};})()
        """.trimIndent()
        val result = jsJson(tabId, script)
        // Background loads can commit late; a zero count while the
        // document is still loading is not an answer yet.
        var current = result
        val deadline = System.currentTimeMillis() + 5_000
        while (current.optInt("count") == 0 &&
            current.optString("readyState") != "complete" &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(250)
            current = jsJson(tabId, script)
        }
        return jsonResult(current)
    }

    private fun findInPage(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val query = args.optString("query").ifBlank { throw McpToolException("query is required") }
        val result = jsJson(tabId, """
            (function(){var q=${JSONObject.quote(query)};
            var text=document.body?(document.body.innerText||document.body.textContent||''):'';
            var lower=text.toLowerCase(),needle=q.toLowerCase(),count=0,contexts=[],idx=0;
            while(true){idx=lower.indexOf(needle,idx);if(idx<0)break;count++;
              if(contexts.length<5)contexts.push(text.slice(Math.max(0,idx-60),idx+q.length+60).replace(/\s+/g,' '));
              idx+=Math.max(1,needle.length);}
            return {query:q,count:count,contexts:contexts};})()
        """.trimIndent())
        return jsonResult(result)
    }

    /** Current-profile data gate: scope, lock, no private mode. */
    private fun dataProfileId(): String {
        val vm = viewModel()
        if (vm.isPrivateMode.value) {
            throw McpToolException("Private mode: history/bookmarks/downloads are excluded from MCP.")
        }
        val profileId = vm.currentProfileId.value
        if (!McpSettings.profileInScope(profileId)) {
            throw McpToolException("Current profile $profileId is not in MCP scope.")
        }
        if (vm.mcpProfileLocked(profileId)) {
            throw McpToolException("Profile $profileId is device-auth locked; unlock it in the app first.")
        }
        return profileId
    }

    private fun download(args: JSONObject): JSONObject {
        val url = args.optString("url").ifBlank { throw McpToolException("url is required") }
        val host = requireCookieUrl(url) // http(s) + host only, same gate
        val profileId = dataProfileId()
        val tabId = if (args.optString("tabId").isNotBlank()) resolveTabId(args)
            else viewModel().activeTabId.value
        val vm = viewModel()
        onMain {
            vm.handleDownloadRequest(
                url = url, userAgent = "", contentDisposition = "",
                mimetype = "", contentLength = -1,
                originatingTabId = tabId.ifBlank { null },
                originatingProfileId = profileId, isPrivateOrigin = false,
                // Explicit operator action: no confirm-download prompt.
                requireConfirmation = false
            )
        }
        return jsonResult(JSONObject()
            .put("queued", true).put("domain", host).put("profileId", profileId)
            .put("note", "Track progress with download_manage action=list."))
    }

    private fun listDownloads(): JSONObject {
        val profileId = dataProfileId()
        val vm = viewModel()
        val items = JSONArray()
        // Direct repository read: WhileSubscribed StateFlow is stale
        // when UI unsubscribed (background), MCP must not report empty.
        for (item in runBlocking { vm.repository.getDownloads(profileId).first() }.take(100)) {
            items.put(JSONObject()
                .put("id", item.id).put("filename", item.filename)
                .put("url", item.url).put("mimeType", item.mimeType)
                .put("status", item.status).put("fileSizeBytes", item.fileSizeBytes)
                .put("createdAt", item.createdAt))
        }
        return jsonResult(JSONObject().put("profileId", profileId).put("downloads", items))
    }

    private fun uploadFile(args: JSONObject): JSONObject {
        requireInteractionOptIn("upload_file")
        val tabId = resolveTabId(args)
        val selector = args.optString("selector").ifBlank { throw McpToolException("selector is required") }
        val name = args.optString("name").ifBlank { args.optString("filename") }
            .ifBlank { args.optString("fileName") }
            .ifBlank { throw McpToolException("name (or filename) is required") }
        val base64 = args.optString("base64").ifBlank { args.optString("contentBase64") }
            .ifBlank { args.optString("data") }
            .ifBlank { throw McpToolException("base64 (or contentBase64) is required") }
        if (base64.length > 4_000_000) throw McpToolException("base64 exceeds ~3MB file cap.")
        val mime = args.optString("mimeType").ifBlank { "application/octet-stream" }
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {uploaded:false,error:'element not found'};
            if(el.type!=='file')return {uploaded:false,error:'element is not input[type=file]'};
            var bin=atob(${JSONObject.quote(base64)});
            var bytes=new Uint8Array(bin.length);
            for(var i=0;i<bin.length;i++)bytes[i]=bin.charCodeAt(i);
            var file=new File([bytes],${JSONObject.quote(name)},{type:${JSONObject.quote(mime)}});
            var dt=new DataTransfer();dt.items.add(file);el.files=dt.files;
            el.dispatchEvent(new Event('input',{bubbles:true}));
            el.dispatchEvent(new Event('change',{bubbles:true}));
            return {uploaded:true,name:file.name,size:file.size,type:file.type};})()
        """.trimIndent())
        if (!result.optBoolean("uploaded")) {
            throw McpToolException("Upload failed: ${result.optString("error", "element not found")}")
        }
        return jsonResult(result)
    }

    private fun listHistory(args: JSONObject): JSONObject {
        val profileId = dataProfileId()
        val query = args.optString("query").lowercase()
        val limit = args.optInt("limit", 50).coerceIn(1, 200)
        val vm = viewModel()
        val items = JSONArray()
        var matched = 0
        for (item in runBlocking { vm.repository.getHistory(profileId).first() }) {
            if (query.isNotBlank() &&
                !item.url.lowercase().contains(query) &&
                !item.title.lowercase().contains(query)
            ) continue
            matched++
            if (items.length() < limit) {
                items.put(JSONObject()
                    .put("id", item.id).put("url", item.url)
                    .put("title", item.title).put("visitedAt", item.visitedAt))
            }
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("matched", matched)
            .put("note", "Loaded history window for the current profile.")
            .put("history", items))
    }

    private fun deleteHistory(args: JSONObject): JSONObject {
        val profileId = dataProfileId()
        val vm = viewModel()
        if (args.optBoolean("all", false)) {
            runBlocking { vm.repository.clearHistoryForProfile(profileId) }
            return textResult("Cleared all history for the current profile.")
        }
        val url = args.optString("url").trim()
        if (url.isNotBlank()) {
            val matches = runBlocking {
                vm.repository.getHistory(profileId).first()
                    .filter { it.url == url || it.url.trimEnd('/') == url.trimEnd('/') }
            }
            if (matches.isEmpty()) {
                throw McpToolException("No history entries for URL in current profile")
            }
            runBlocking { matches.forEach { vm.repository.deleteHistoryItem(it.id) } }
            return jsonResult(JSONObject().put("profileId", profileId)
                .put("deleted", matches.size).put("domain", McpLog.domainOf(url)))
        }
        if (!args.has("id")) throw McpToolException("id, url, or all=true is required")
        val id = args.optLong("id")
        val exists = runBlocking {
            vm.repository.getHistory(profileId).first().any { it.id == id }
        }
        if (!exists) {
            throw McpToolException("History entry not found in current profile: $id")
        }
        runBlocking { vm.repository.deleteHistoryItem(id) }
        return textResult("Deleted history entry $id")
    }

    private fun listBookmarks(args: JSONObject): JSONObject {
        val profileId = dataProfileId()
        val query = args.optString("query").lowercase()
        val limit = args.optInt("limit", 50).coerceIn(1, 200)
        val vm = viewModel()
        val items = JSONArray()
        var matched = 0
        for (item in runBlocking { vm.repository.getBookmarks(profileId).first() }) {
            if (query.isNotBlank() &&
                !item.url.lowercase().contains(query) &&
                !item.title.lowercase().contains(query)
            ) continue
            matched++
            if (items.length() < limit) {
                items.put(JSONObject()
                    .put("id", item.id).put("url", item.url)
                    .put("title", item.title).put("folderName", item.folderName)
                    .put("createdAt", item.createdAt))
            }
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("matched", matched)
            .put("bookmarks", items))
    }

    private fun addBookmark(args: JSONObject): JSONObject {
        val profileId = dataProfileId()
        val url = args.optString("url").ifBlank { throw McpToolException("url is required") }
        requireCookieUrl(url)
        val title = args.optString("title")
        val vm = viewModel()
        // Await the write and read back: fire-and-forget launch +
        // stale WhileSubscribed list made add->list report matched 0
        // on Redmi background. added=true must mean persisted.
        val bookmark = runBlocking {
            vm.repository.addBookmark(profileId, title.ifBlank { url }, url)
            vm.repository.getBookmarks(profileId).first()
                .firstOrNull { it.url == url }
        } ?: throw McpToolException("Bookmark was not persisted for $url")
        return jsonResult(JSONObject()
            .put("added", true).put("id", bookmark.id)
            .put("profileId", profileId).put("url", bookmark.url)
            .put("title", bookmark.title))
    }

    private fun deleteBookmark(args: JSONObject): JSONObject {
        val profileId = dataProfileId()
        if (!args.has("id")) throw McpToolException("id is required")
        val id = args.optLong("id")
        val vm = viewModel()
        val bookmark = runBlocking {
            vm.repository.getBookmarks(profileId).first().firstOrNull { it.id == id }
        } ?: throw McpToolException("Bookmark not found in current profile: $id")
        runBlocking { vm.repository.deleteBookmark(bookmark) }
        return textResult("Deleted bookmark $id")
    }

    private fun pageLog(args: JSONObject, network: Boolean): JSONObject {
        val tabId = resolveTabId(args)
        val limit = args.optInt("limit", 50).coerceIn(1, 200)
        val entries = if (network) McpPageLog.networkJson(tabId, limit)
            else McpPageLog.consoleJson(tabId, limit)
        if (args.optBoolean("clear", false)) McpPageLog.clear(tabId)
        return jsonResult(JSONObject()
            .put("tabId", tabId)
            .put(if (network) "requests" else "messages", entries)
            .put("note", "In-memory only, recorded while MCP enabled; private tabs excluded."))
    }

    // ---- Batch 2 tools (Xi gas all) ----
    // Same gates: interaction/config mutation = evaluate_js opt-in,
    // storage = cookies opt-in (session data), profile config =
    // dataProfileId scope+lock gate. MCP log via call() wrapper.

    private fun selectorArg(args: JSONObject): String =
        args.optString("selector").ifBlank { throw McpToolException("selector is required") }

    private fun pressKey(args: JSONObject): JSONObject {
        requireInteractionOptIn("press_key")
        val tabId = resolveTabId(args)
        val key = args.optString("key").ifBlank { throw McpToolException("key is required") }
        if (key.length > 32) throw McpToolException("key too long")
        val selector = args.optString("selector")
        val result = jsJson(tabId, """
            (function(){var el=${if (selector.isNotBlank()) "document.querySelector(${JSONObject.quote(selector)})" else "document.activeElement||document.body"};
            if(!el)return {pressed:false,error:'element not found'};
            el.scrollIntoView({block:'center'});if(el.focus)el.focus();
            var k=${JSONObject.quote(key)};
            var opts={key:k,code:k,bubbles:true,cancelable:true};
            el.dispatchEvent(new KeyboardEvent('keydown',opts));
            el.dispatchEvent(new KeyboardEvent('keypress',opts));
            if(k.length===1&&(el.tagName==='INPUT'||el.tagName==='TEXTAREA')&&!el.readOnly){
              document.execCommand('insertText',false,k);}
            if(k==='Enter'){var form=el.form||(el.closest?el.closest('form'):null);
              if(form&&(el.tagName==='INPUT')){if(form.requestSubmit)form.requestSubmit();else form.submit();}}
            el.dispatchEvent(new KeyboardEvent('keyup',opts));
            return {pressed:true,key:k,tag:el.tagName?el.tagName.toLowerCase():null};})()
        """.trimIndent())
        if (!result.optBoolean("pressed")) throw McpToolException("Press failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun hover(args: JSONObject): JSONObject {
        requireInteractionOptIn("hover")
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {hovered:false,error:'element not found'};
            el.scrollIntoView({block:'center'});var r=el.getBoundingClientRect();
            var opts={bubbles:true,clientX:r.x+r.width/2,clientY:r.y+r.height/2};
            ['mouseenter','mouseover','mousemove'].forEach(function(t){
              el.dispatchEvent(new MouseEvent(t,opts));});
            return {hovered:true,tag:el.tagName.toLowerCase(),
              text:(el.innerText||'').trim().slice(0,200)};})()
        """.trimIndent())
        if (!result.optBoolean("hovered")) throw McpToolException("Hover failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun drag(args: JSONObject): JSONObject {
        requireInteractionOptIn("drag")
        val tabId = resolveTabId(args)
        val fromSel = args.optString("fromSelector")
        val toSel = args.optString("toSelector")
        val hasFromPoint = args.has("fromX") && args.has("fromY")
        val hasToPoint = args.has("toX") && args.has("toY")
        if ((fromSel.isBlank() && !hasFromPoint) || (toSel.isBlank() && !hasToPoint)) {
            throw McpToolException("fromSelector/fromX+fromY and toSelector/toX+toY are required")
        }
        val fromFind = if (fromSel.isNotBlank())
            "document.querySelector(${JSONObject.quote(fromSel)})"
        else "document.elementFromPoint(${args.optInt("fromX")},${args.optInt("fromY")})"
        val toFind = if (toSel.isNotBlank())
            "document.querySelector(${JSONObject.quote(toSel)})"
        else "document.elementFromPoint(${args.optInt("toX")},${args.optInt("toY")})"
        val result = jsJson(tabId, """
            (function(){var src=$fromFind;var dst=$toFind;
            if(!src)return {dragged:false,error:'source not found'};
            if(!dst)return {dragged:false,error:'target not found'};
            src.scrollIntoView({block:'center'});
            var sr=src.getBoundingClientRect(),dr=dst.getBoundingClientRect();
            var sx=sr.x+sr.width/2,sy=sr.y+sr.height/2,dx=dr.x+dr.width/2,dy=dr.y+dr.height/2;
            function mouse(el,t,x,y){el.dispatchEvent(new MouseEvent(t,
              {bubbles:true,cancelable:true,clientX:x,clientY:y,button:0}));}
            var dt=null;try{dt=new DataTransfer();}catch(e){}
            function dnd(el,t){var ev=new DragEvent(t,{bubbles:true,cancelable:true,
              clientX:dx,clientY:dy});if(dt){try{Object.defineProperty(ev,'dataTransfer',
              {value:dt});}catch(e){}}el.dispatchEvent(ev);}
            mouse(src,'mousedown',sx,sy);
            dnd(src,'dragstart');
            for(var i=1;i<=5;i++){var x=sx+(dx-sx)*i/5,y=sy+(dy-sy)*i/5;
              mouse(document.elementFromPoint(x,y)||dst,'mousemove',x,y);dnd(dst,'dragover');}
            dnd(dst,'drop');dnd(src,'dragend');
            mouse(dst,'mouseup',dx,dy);
            return {dragged:true,from:src.tagName.toLowerCase(),
              to:dst.tagName.toLowerCase()};})()
        """.trimIndent())
        if (!result.optBoolean("dragged")) throw McpToolException("Drag failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun selectOption(args: JSONObject): JSONObject {
        requireInteractionOptIn("select_option")
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val value = if (args.has("value")) args.optString("value") else null
        val text = args.optString("text")
        val index = if (args.has("index")) args.optInt("index") else -1
        if (value == null && text.isBlank() && index < 0) {
            throw McpToolException("value, text, or index is required")
        }
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {selected:false,error:'element not found'};
            if(el.tagName!=='SELECT')return {selected:false,error:'element is not <select>'};
            var want=${if (value != null) JSONObject.quote(value) else "null"};
            var wantText=${JSONObject.quote(text.lowercase())};
            var wantIndex=$index;var found=-1;
            for(var i=0;i<el.options.length;i++){var o=el.options[i];
              if(want!==null&&o.value===want){found=i;break;}
              if(wantText&&(o.text||'').trim().toLowerCase().indexOf(wantText)>=0){found=i;break;}}
            if(found<0&&wantIndex>=0&&wantIndex<el.options.length)found=wantIndex;
            if(found<0)return {selected:false,error:'option not found',
              options:Array.from(el.options).slice(0,50).map(function(o){
                return {value:o.value,text:(o.text||'').trim().slice(0,100)};})};
            el.selectedIndex=found;
            el.dispatchEvent(new Event('input',{bubbles:true}));
            el.dispatchEvent(new Event('change',{bubbles:true}));
            return {selected:true,index:found,value:el.value,
              text:(el.options[found].text||'').trim().slice(0,200)};})()
        """.trimIndent())
        if (!result.optBoolean("selected")) {
            throw McpToolException("Select failed: ${result.optString("error")} ${result.optJSONArray("options") ?: ""}")
        }
        return jsonResult(result)
    }

    private fun setChecked(args: JSONObject): JSONObject {
        requireInteractionOptIn("set_checked")
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val checked = args.optBoolean("checked", true)
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {done:false,error:'element not found'};
            if(el.type!=='checkbox'&&el.type!=='radio')
              return {done:false,error:'element is not checkbox/radio'};
            el.scrollIntoView({block:'center'});
            if(el.checked!==$checked)el.click();
            if(el.checked!==$checked){el.checked=$checked;
              el.dispatchEvent(new Event('input',{bubbles:true}));
              el.dispatchEvent(new Event('change',{bubbles:true}));}
            return {done:true,checked:el.checked,type:el.type,
              name:el.name||null,value:el.value||null};})()
        """.trimIndent())
        if (!result.optBoolean("done")) throw McpToolException("Set checked failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun getAttribute(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val name = args.optString("name")
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {found:false,error:'element not found'};
            var name=${JSONObject.quote(name)};
            if(name)return {found:true,tag:el.tagName.toLowerCase(),name:name,
              value:el.getAttribute(name)};
            var attrs={};for(var i=0;i<el.attributes.length;i++){
              attrs[el.attributes[i].name]=String(el.attributes[i].value).slice(0,500);}
            return {found:true,tag:el.tagName.toLowerCase(),attributes:attrs};})()
        """.trimIndent())
        if (!result.optBoolean("found")) throw McpToolException("Get attribute failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun setAttribute(args: JSONObject): JSONObject {
        requireInteractionOptIn("set_attribute")
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val name = args.optString("name").ifBlank { throw McpToolException("name is required") }
        if (!name.matches(Regex("[A-Za-z][A-Za-z0-9_.:-]*"))) {
            throw McpToolException("Invalid attribute name: $name")
        }
        val remove = args.optBoolean("remove", false)
        val value = args.optString("value")
        if (!remove && !args.has("value")) throw McpToolException("value or remove=true is required")
        if (value.length > 100_000) throw McpToolException("value exceeds 100000 chars.")
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {done:false,error:'element not found'};
            if($remove)el.removeAttribute(${JSONObject.quote(name)});
            else el.setAttribute(${JSONObject.quote(name)},${JSONObject.quote(value)});
            return {done:true,tag:el.tagName.toLowerCase(),
              name:${JSONObject.quote(name)},
              value:el.getAttribute(${JSONObject.quote(name)})};})()
        """.trimIndent())
        if (!result.optBoolean("done")) throw McpToolException("Set attribute failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun storage(args: JSONObject, op: String): JSONObject {
        requireCookiesOptIn()
        val tabId = resolveTabId(args)
        val area = args.optString("area", if (op == "clear") "both" else "local").lowercase()
        if (area !in setOf("local", "session", "both")) {
            throw McpToolException("area must be local, session, or both")
        }
        if (op != "clear" && area == "both") {
            throw McpToolException("area both is only valid for clear_storage")
        }
        val key = args.optString("key")
        if (op in setOf("set", "remove") && key.isBlank()) {
            throw McpToolException("key is required")
        }
        val value = args.optString("value")
        if (value.length > 100_000) throw McpToolException("value exceeds 100000 chars.")
        val store = if (area == "session") "window.sessionStorage" else "window.localStorage"
        val script = when (op) {
            "get" -> if (key.isNotBlank()) """
                (function(){try{var v=$store.getItem(${JSONObject.quote(key)});
                return {ok:true,area:${JSONObject.quote(area)},key:${JSONObject.quote(key)},
                  value:v===null?null:String(v).slice(0,100000),exists:v!==null};}
                catch(e){return {ok:false,error:String(e)};}})()
            """.trimIndent() else """
                (function(){try{var out={};var s=$store;
                for(var i=0;i<s.length&&i<200;i++){var k=s.key(i);
                  out[k]=String(s.getItem(k)).slice(0,2000);}
                return {ok:true,area:${JSONObject.quote(area)},count:s.length,entries:out};}
                catch(e){return {ok:false,error:String(e)};}})()
            """.trimIndent()
            "set" -> """
                (function(){try{$store.setItem(${JSONObject.quote(key)},${JSONObject.quote(value)});
                return {ok:true,area:${JSONObject.quote(area)},key:${JSONObject.quote(key)},
                  length:$store.length};}
                catch(e){return {ok:false,error:String(e)};}})()
            """.trimIndent()
            "remove" -> """
                (function(){try{var existed=$store.getItem(${JSONObject.quote(key)})!==null;
                $store.removeItem(${JSONObject.quote(key)});
                return {ok:true,area:${JSONObject.quote(area)},key:${JSONObject.quote(key)},
                  existed:existed};}
                catch(e){return {ok:false,error:String(e)};}})()
            """.trimIndent()
            else -> """
                (function(){try{var cleared={};
                if(${JSONObject.quote(area)}!=='session'){cleared.local=window.localStorage.length;
                  window.localStorage.clear();}
                if(${JSONObject.quote(area)}!=='local'){cleared.session=window.sessionStorage.length;
                  window.sessionStorage.clear();}
                return {ok:true,area:${JSONObject.quote(area)},cleared:cleared};}
                catch(e){return {ok:false,error:String(e)};}})()
            """.trimIndent()
        }
        val result = jsJson(tabId, script)
        if (!result.optBoolean("ok")) throw McpToolException("Storage $op failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun pdfPrint(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val webView = awaitWebView(tabId)
            ?: throw McpToolException("Tab WebView is not loaded yet." + backgroundNote())
        val vm = viewModel()
        val title = vm.currentTabs.value.firstOrNull { it.id == tabId }?.title ?: "Sky_Page"
        val jobName = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(60).ifBlank { "Sky_Page" }
        onMain {
            var ctx: android.content.Context? = webView.context
            var activity: android.app.Activity? = null
            while (ctx != null) {
                if (ctx is android.app.Activity) { activity = ctx; break }
                ctx = (ctx as? android.content.ContextWrapper)?.baseContext
            }
            val printManager = (activity ?: webView.context)
                .getSystemService(android.content.Context.PRINT_SERVICE)
                as? android.print.PrintManager
                ?: throw McpToolException("Print service unavailable on this device")
            printManager.print(
                jobName, webView.createPrintDocumentAdapter(jobName),
                android.print.PrintAttributes.Builder().build()
            )
        }
        return jsonResult(JSONObject()
            .put("printDialogOpened", true).put("jobName", jobName)
            .put("browserForeground", McpRegistry.activityResumed)
            .put("note", "Choose Save as PDF in the system print dialog." +
                if (McpRegistry.activityResumed) "" else " Sky is backgrounded; dialog appears when foregrounded."))
    }

    private fun readerMode(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val cap = args.optInt("maxChars", 50_000).coerceIn(1_000, 200_000)
        val result = jsJson(tabId, """
            (function(){try{
            var title=(document.querySelector('h1')||{}).innerText||document.title||'';
            var byline=(document.querySelector('.byline,.author,[rel="author"],[itemprop="author"]')||{}).innerText||'';
            var candidates=Array.from(document.querySelectorAll(
              'article,main,[role="main"],.post-content,.article-body,.entry-content'));
            var article=null,best=0;
            candidates.forEach(function(c){var len=(c.innerText||'').trim().length;
              if(len>best){best=len;article=c;}});
            var paragraphs=Array.from(document.querySelectorAll('p'))
              .map(function(p){return p.innerText.trim();})
              .filter(function(t){return t.length>25;});
            var pText=paragraphs.join('\n\n');
            var text=article?article.innerText:'';
            if(pText.length>text.trim().length)text=pText;
            if(!text||text.length<50)text=document.body?document.body.innerText:'';
            text=text.trim().slice(0,$cap);
            var words=text.split(/\s+/).filter(function(w){return w;}).length;
            return {title:title.trim(),byline:byline.trim(),text:text,
              wordCount:words,readingTimeMinutes:Math.max(1,Math.round(words/200)),
              url:location.href};
            }catch(e){return {title:document.title,byline:'',text:'',
              wordCount:0,readingTimeMinutes:1,url:location.href,error:String(e)};}})()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun translate(args: JSONObject): JSONObject {
        requireInteractionOptIn("translate")
        val tabId = resolveTabId(args)
        val target = args.optString("targetLang").ifBlank { args.optString("targetLanguage") }
            .ifBlank { args.optString("language") }.ifBlank { args.optString("lang") }
            .ifBlank { throw McpToolException("targetLang (or targetLanguage) is required") }
        val source = args.optString("sourceLang").ifBlank { args.optString("sourceLanguage") }
            .ifBlank { "auto" }
        val langRe = Regex("[A-Za-z]{2,3}(-[A-Za-z]{2,4})?")
        if (!target.matches(langRe) || (source != "auto" && !source.matches(langRe))) {
            throw McpToolException("Invalid language code (use e.g. id, en, zh-CN)")
        }
        val vm = viewModel()
        val currentUrl = vm.currentTabs.value.firstOrNull { it.id == tabId }?.url.orEmpty()
        requireCookieUrl(currentUrl)
        val translated = "https://translate.google.com/translate?sl=$source&tl=$target&u=" +
            java.net.URLEncoder.encode(currentUrl, "UTF-8")
        val wv = awaitWebView(tabId, 15_000)
        val parsed = onMain { vm.mcpNavigate(tabId, translated, directLoad = wv != null) }
        if (wv != null && parsed.isNotBlank()) {
            onMain {
                runCatching { wv.onResume() }
                runCatching { wv.resumeTimers() }
                wv.loadUrl(parsed)
            }
        }
        return jsonResult(JSONObject()
            .put("tabId", tabId).put("targetLang", target).put("sourceLang", source)
            .put("domain", McpLog.domainOf(currentUrl))
            .put("loaded", wv != null)
            .put("browserForeground", McpRegistry.activityResumed)
            .put("note", "Page URL sent to Google Translate."))
    }

    private fun domainArg(args: JSONObject): String {
        val raw = args.optString("domain").ifBlank { throw McpToolException("domain is required") }
        return com.sky.browser.privacy.BlockedDomains.normalize(raw)
            ?: throw McpToolException("Invalid domain: $raw")
    }

    private fun setDomainBlocked(args: JSONObject, blocked: Boolean): JSONObject {
        val profileId = dataProfileId()
        val domain = domainArg(args)
        val domains = com.sky.browser.privacy.BlockedDomains.setBlocked(profileId, domain, blocked)
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("domain", domain)
            .put("blocked", blocked)
            .put("blockedDomains", JSONArray(domains.sorted())))
    }

    private fun listBlockedDomains(): JSONObject {
        val profileId = dataProfileId()
        return jsonResult(JSONObject()
            .put("profileId", profileId)
            .put("blockedDomains", JSONArray(
                com.sky.browser.privacy.BlockedDomains.list(profileId).sorted())))
    }

    private fun currentProfile(): com.sky.browser.data.model.BrowserProfile {
        val profileId = dataProfileId()
        return viewModel().profiles.value.firstOrNull { it.id == profileId }
            ?: throw McpToolException("Current profile not found: $profileId")
    }

    private fun setProxy(args: JSONObject): JSONObject {
        requireInteractionOptIn("set_proxy")
        val type = args.optString("type").trim().lowercase()
        val direct = type in setOf("direct", "none", "off", "clear")
        if (!direct && !args.has("proxyUrl") && !args.has("url")) {
            throw McpToolException("proxyUrl is required (blank or type=direct = direct)")
        }
        val proxyUrl = if (direct) "" else
            args.optString("proxyUrl").ifBlank { args.optString("url") }.trim()
        if (proxyUrl.isNotBlank() &&
            com.sky.browser.privacy.ProfileProxyManager.parseProxyUrl(proxyUrl) == null
        ) {
            // Never echo the raw value: it may carry credentials.
            throw McpToolException("Invalid proxy URL (use http/https/socks5://host:port).")
        }
        val profile = currentProfile()
        val vm = viewModel()
        onMain { vm.updateProfile(profile.copy(proxyUrl = proxyUrl)) }
        val parsed = com.sky.browser.privacy.ProfileProxyManager.parseProxyUrl(proxyUrl)
        return jsonResult(JSONObject()
            .put("profileId", profile.id)
            .put("proxy", if (parsed == null) JSONObject.NULL else
                "${parsed.scheme}://${parsed.host}:${parsed.port}")
            .put("direct", parsed == null)
            .put("note", "Applied to current profile; WebViews recreate."))
    }

    private fun setUserAgent(args: JSONObject): JSONObject {
        requireInteractionOptIn("set_user_agent")
        if (!args.has("userAgent")) throw McpToolException("userAgent is required (blank = default)")
        val ua = com.sky.browser.browser.sanitizeUserAgent(args.optString("userAgent"))
        val profile = currentProfile()
        val vm = viewModel()
        onMain { vm.updateProfile(profile.copy(customUserAgent = ua)) }
        // Recreate is composition-driven: backgrounded, no recomposition
        // runs, so navigator.userAgent kept the old value (Redmi live).
        // Apply directly to every registered WebView of the profile and
        // read the setting back as proof. Blank restores preset/default.
        val presetUa = com.sky.browser.browser.UserAgentIdentity.derive(
            com.sky.browser.browser.FingerprintPreset.fromString(profile.fingerprintPreset),
            null,
            android.webkit.WebSettings.getDefaultUserAgent(viewModel().getApplication())
        ).userAgent
        var applied = 0
        var effective: String? = null
        onMain {
            for (tab in McpRegistry.tabsForProfile(profile.id)) {
                val wv = tab.webView() ?: continue
                val desired = when {
                    ua.isNotBlank() -> ua
                    presetUa.isNotBlank() -> presetUa
                    else -> android.webkit.WebSettings.getDefaultUserAgent(wv.context)
                        .replace("; wv", "").replace("; wv;", ";")
                        .replace("Version/4.0 ", "")
                }
                runCatching {
                    wv.settings.userAgentString = desired
                    applied++
                    effective = wv.settings.userAgentString
                }
            }
        }
        return jsonResult(JSONObject()
            .put("profileId", profile.id)
            .put("userAgent", ua.ifBlank { JSONObject.NULL })
            .put("custom", ua.isNotBlank())
            .put("appliedWebViews", applied)
            .put("effectiveUserAgent", effective ?: JSONObject.NULL)
            .put("note", "Applied directly to live WebViews; reload/navigate to observe navigator.userAgent."))
    }

    private fun clearData(args: JSONObject): JSONObject {
        requireInteractionOptIn("clear_data")
        val profileId = dataProfileId()
        val domain = domainArg(args)
        val vm = viewModel()
        var cookiesRemoved = 0
        onMain {
            val manager = WebViewProfileManager.cookieManagerForCreating(appContext(), profileId)
            for (scheme in listOf("https", "http")) {
                for (host in listOf(domain, "www.$domain")) {
                    val url = "$scheme://$host/"
                    val header = manager.getCookie(url) ?: continue
                    for (cookie in UserScriptCookies.parseCookieHeader(header)) {
                        manager.setCookie(url,
                            "${cookie.name}=; Max-Age=0; Path=/; Domain=$domain")
                        manager.setCookie(url,
                            "${cookie.name}=; Max-Age=0; Path=/")
                        cookiesRemoved++
                    }
                }
            }
            manager.flush()
            // Site storage (localStorage/IndexedDB) for both origins.
            runCatching {
                val storage = android.webkit.WebStorage.getInstance()
                storage.deleteOrigin("https://$domain")
                storage.deleteOrigin("http://$domain")
                storage.deleteOrigin("https://www.$domain")
                storage.deleteOrigin("http://www.$domain")
            }
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("domain", domain)
            .put("cookiesRemoved", cookiesRemoved)
            .put("siteStorageCleared", true)
            .put("note", "Reload tabs on this domain to see the effect."))
    }

    // ---- Batch 3 tools ----

    private fun getTextContent(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val cap = args.optInt("maxChars", 50_000).coerceIn(100, MAX_TEXT_CHARS)
        val result = jsJson(tabId, """
            (function(){var els=document.querySelectorAll(${JSONObject.quote(selector)});
            var texts=[];for(var i=0;i<els.length&&i<20;i++)
              texts.push((els[i].textContent||'').slice(0,2000));
            var text=els.length?(els[0].textContent||''):'';
            return {found:els.length>0,count:els.length,
              text:text.slice(0,$cap),truncated:text.length>$cap,texts:texts};})()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun innerHtml(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val cap = args.optInt("maxChars", 200_000).coerceIn(100, 200_000)
        val result = jsJson(tabId, """
            (function(){var els=document.querySelectorAll(${JSONObject.quote(selector)});
            var html=els.length?(els[0].innerHTML||''):'';
            return {found:els.length>0,count:els.length,html:html.slice(0,$cap),
              totalLength:html.length,truncated:html.length>$cap};})()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun waitForNavigation(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val urlContains = args.optString("urlContains")
        val titleContains = args.optString("titleContains")
        val timeoutMs = args.optLong("timeoutMs", 10_000).coerceIn(500, 30_000)
        val started = System.currentTimeMillis()
        var last = JSONObject()
        while (true) {
            last = jsJson(tabId,
                "(function(){return {url:location.href,title:document.title," +
                    "readyState:document.readyState};})()")
            val urlOk = urlContains.isBlank() ||
                last.optString("url").lowercase().contains(urlContains.lowercase())
            val titleOk = titleContains.isBlank() ||
                last.optString("title").lowercase().contains(titleContains.lowercase())
            val ready = last.optString("readyState")
            val elapsed = System.currentTimeMillis() - started
            if (urlOk && titleOk && (ready == "interactive" || ready == "complete")) {
                return jsonResult(last.put("matched", true).put("elapsedMs", elapsed))
            }
            if (elapsed >= timeoutMs) {
                throw McpToolException(
                    "wait_for_navigation timed out after ${timeoutMs}ms. " +
                        "url=${last.optString("url")} title=${last.optString("title")} " +
                        "readyState=$ready"
                )
            }
            Thread.sleep(250)
        }
    }

    private fun waitForNetworkIdle(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val idleMs = args.optLong("idleMs", 500).coerceIn(100, 10_000)
        val timeoutMs = args.optLong("timeoutMs", 10_000).coerceIn(500, 30_000)
        val started = System.currentTimeMillis()
        val startCount = McpPageLog.networkCount(tabId)
        while (true) {
            val now = System.currentTimeMillis()
            val lastAt = McpPageLog.lastNetworkAt(tabId)
            // No request ever recorded: idle only after idleMs of silence
            // from the call, so a just-started navigation is not "idle".
            val quietFor = if (lastAt == null) now - started else now - lastAt
            val elapsed = now - started
            if (quietFor >= idleMs) {
                return jsonResult(JSONObject()
                    .put("idle", true).put("elapsedMs", elapsed)
                    .put("idleMs", idleMs)
                    .put("requestsSeen", (McpPageLog.networkCount(tabId) - startCount).coerceAtLeast(0))
                    .put("lastRequestAgoMs", lastAt?.let { now - it } ?: JSONObject.NULL))
            }
            if (elapsed >= timeoutMs) {
                return jsonResult(JSONObject()
                    .put("idle", false).put("elapsedMs", elapsed)
                    .put("idleMs", idleMs)
                    .put("requestsSeen", (McpPageLog.networkCount(tabId) - startCount).coerceAtLeast(0))
                    .put("note", "Network still active at timeout; requests are " +
                        "recorded only while MCP is enabled (per-tab log cap 200)."))
            }
            Thread.sleep(100)
        }
    }

    private fun interceptRequest(args: JSONObject): JSONObject {
        requireInteractionOptIn("intercept_request")
        val profileId = dataProfileId()
        val action = args.optString("action").ifBlank { "add" }.lowercase()
        when (action) {
            "list" -> Unit
            "clear" -> McpIntercept.clear(profileId)
            "remove" -> {
                val pattern = args.optString("pattern")
                    .ifBlank { throw McpToolException("pattern is required for remove") }
                McpIntercept.remove(profileId, pattern)
            }
            "add" -> {
                val pattern = args.optString("pattern")
                    .ifBlank { throw McpToolException("pattern is required for add") }
                if (pattern.length > McpIntercept.MAX_PATTERN_CHARS) {
                    throw McpToolException("pattern exceeds ${McpIntercept.MAX_PATTERN_CHARS} chars.")
                }
                val mode = args.optString("mode").ifBlank { "block" }.lowercase()
                if (mode != "block" && mode != "mock") {
                    throw McpToolException("mode must be 'block' or 'mock'")
                }
                val status = args.optInt("status", if (mode == "mock") 200 else 403)
                if (status !in 100..599) throw McpToolException("status must be 100..599")
                val body = args.optString("body")
                if (body.length > McpIntercept.MAX_BODY_CHARS) {
                    throw McpToolException("body exceeds ${McpIntercept.MAX_BODY_CHARS} chars.")
                }
                val contentType = args.optString("contentType")
                    .ifBlank { "text/plain" }.take(100)
                if (!Regex("^[\\w.+-]+/[\\w.+-]+(;.*)?$").matches(contentType)) {
                    throw McpToolException("Invalid contentType: $contentType")
                }
                try {
                    McpIntercept.add(profileId, McpIntercept.Rule(
                        pattern, mode, status, body, contentType))
                } catch (e: IllegalArgumentException) {
                    throw McpToolException(e.message ?: "intercept rule refused")
                }
            }
            else -> throw McpToolException("action must be add|remove|list|clear")
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("action", action)
            .put("rules", McpIntercept.listJson(profileId))
            .put("note", "In-memory only; cleared on MCP stop. Mock bodies are not echoed."))
    }

    private fun emulateDevice(args: JSONObject): JSONObject {
        requireInteractionOptIn("emulate_device")
        val profileId = dataProfileId()
        val tabId = resolveTabId(args)
        val webView = awaitWebView(tabId)
            ?: throw McpToolException("Tab WebView is not loaded yet." + backgroundNote())
        if (args.optBoolean("clear", false)) {
            McpOverrides.setEmulation(profileId, null)
            onMain {
                runCatching {
                    webView.settings.useWideViewPort = true
                    webView.settings.loadWithOverviewMode = true
                }
            }
            val observed = runCatching {
                jsJson(tabId, McpOverrides.clearEmulationScript())
            }.getOrNull()
            return jsonResult(JSONObject()
                .put("cleared", true)
                .put("observed", observed ?: JSONObject.NULL)
                .put("note", "Viewport meta restored; user agent (if set) stays " +
                    "until set_user_agent blank. Reload for full reset."))
        }
        val width = args.optInt("width", 0)
        val height = args.optInt("height", 0)
        if (width !in 200..2560 || height !in 200..3840) {
            throw McpToolException("width (200..2560) and height (200..3840) are required")
        }
        val dsf = args.optDouble("deviceScaleFactor", 1.0).coerceIn(0.5, 4.0)
        val touch = args.optBoolean("touch", false)
        val mobile = args.optBoolean("mobile", true)
        val ua = args.optString("userAgent")
        McpOverrides.setEmulation(profileId,
            McpOverrides.Emulation(width, height, dsf, touch, mobile, ua.ifBlank { null }))
        onMain {
            runCatching {
                webView.settings.useWideViewPort = true
                // Overview mode zooms out to fit and fights the exact
                // emulated width; restored on clear.
                webView.settings.loadWithOverviewMode = false
                webView.settings.textZoom = 100
            }
        }
        var uaApplied: JSONObject? = null
        if (ua.isNotBlank()) {
            val uaResult = setUserAgent(JSONObject().put("userAgent", ua))
            uaApplied = runCatching {
                JSONObject(uaResult.getJSONArray("content").getJSONObject(0).getString("text"))
            }.getOrNull()
        }
        // Meta changes relayout asynchronously and screen.width can
        // differ from the layout device width (desktop mode, split
        // screen): poll innerWidth and correct the scale by the
        // observed ratio until exact (bounded).
        var scale = 0.0
        var observed = jsJson(tabId, McpOverrides.emulationScript(width, scale, mobile))
        var attempts = 0
        while (observed.optInt("innerWidth", -1) != width && attempts < 6) {
            attempts++
            Thread.sleep(300)
            val inner = observed.optInt("innerWidth", -1)
            val usedScale = observed.optDouble("scale", 0.0)
            scale = if (inner > 0 && usedScale > 0) {
                // innerWidth = deviceCss / scale => scale *= inner/width.
                // Only correct once layout had a chance to settle:
                // first re-read, then adjust if still off.
                if (attempts >= 2) usedScale * inner.toDouble() / width else usedScale
            } else 0.0
            observed = jsJson(tabId, McpOverrides.emulationScript(width, scale, mobile))
        }
        val exactWidth = observed.optInt("innerWidth", -1) == width
        return jsonResult(JSONObject()
            .put("width", width).put("height", height)
            .put("deviceScaleFactor", dsf).put("touch", touch).put("mobile", mobile)
            .put("exactWidth", exactWidth)
            .put("observed", observed)
            .put("userAgentApplied", uaApplied ?: JSONObject.NULL)
            .put("note", "Approximation: WebView has no CDP device emulation. " +
                "innerWidth is driven exact via meta viewport width + " +
                "initial-scale=deviceCssWidth/width (exactWidth reports the " +
                "polled result); devicePixelRatio stays the real device " +
                "value, observed innerHeight follows the real WebView " +
                "height and touch/pointer type is not changed. Emulation " +
                "is re-injected on navigation/reload until clear=true."))
    }

    private fun setGeolocation(args: JSONObject): JSONObject {
        requireInteractionOptIn("set_geolocation")
        val profileId = dataProfileId()
        val tabId = resolveTabId(args)
        if (args.optBoolean("clear", false)) {
            McpOverrides.setGeo(profileId, null)
            val applied = runCatching {
                jsJson(tabId, McpOverrides.clearGeolocationScript()); true
            }.getOrDefault(false)
            return jsonResult(JSONObject().put("cleared", true)
                .put("appliedImmediately", applied))
        }
        if (!args.has("latitude") || !args.has("longitude")) {
            throw McpToolException("latitude and longitude are required (or clear=true)")
        }
        val lat = args.optDouble("latitude", Double.NaN)
        val lon = args.optDouble("longitude", Double.NaN)
        val accuracy = args.optDouble("accuracy", 10.0)
        if (lat.isNaN() || lat !in -90.0..90.0) throw McpToolException("latitude must be -90..90")
        if (lon.isNaN() || lon !in -180.0..180.0) throw McpToolException("longitude must be -180..180")
        if (accuracy.isNaN() || accuracy !in 0.0..10_000.0) {
            throw McpToolException("accuracy must be 0..10000")
        }
        McpOverrides.setGeo(profileId, McpOverrides.Geo(lat, lon, accuracy))
        val applied = runCatching {
            jsJson(tabId, McpOverrides.geolocationScript(lat, lon, accuracy)); true
        }.getOrDefault(false)
        return jsonResult(JSONObject()
            .put("latitude", lat).put("longitude", lon).put("accuracy", accuracy)
            .put("appliedImmediately", applied)
            .put("note", "JS-level override, re-injected on navigation, in-memory " +
                "(cleared on MCP stop). Native WebView geolocation prompts are unaffected."))
    }

    private fun setTimezone(args: JSONObject): JSONObject {
        requireInteractionOptIn("set_timezone")
        val profileId = dataProfileId()
        val tabId = resolveTabId(args)
        if (args.optBoolean("clear", false)) {
            McpOverrides.setTimezone(profileId, null)
            val observed = runCatching {
                jsJson(tabId, McpOverrides.clearTimezoneScript())
            }.getOrNull()
            return jsonResult(JSONObject().put("cleared", true)
                .put("observed", observed ?: JSONObject.NULL))
        }
        val timezoneId = args.optString("timezoneId").trim()
            .ifBlank { args.optString("timezone").trim() }
            .ifBlank { args.optString("tz").trim() }
            .ifBlank { throw McpToolException("timezoneId (alias timezone) is required (or clear=true)") }
        // java.util.TimeZone (minSdk 24; java.time needs API 26): an
        // unknown id falls back to GMT, so require an exact id match
        // (GMT/UTC themselves are valid ids and match).
        if (timezoneId.length > 64 ||
            java.util.TimeZone.getTimeZone(timezoneId).id != timezoneId
        ) {
            throw McpToolException("Invalid IANA timezoneId: $timezoneId")
        }
        McpOverrides.setTimezone(profileId, timezoneId)
        val observed = runCatching {
            jsJson(tabId, McpOverrides.timezoneScript(timezoneId))
        }.getOrNull()
        return jsonResult(JSONObject()
            .put("timezoneId", timezoneId)
            .put("appliedImmediately", observed != null)
            .put("observed", observed ?: JSONObject.NULL)
            .put("note", "JS-level approximation: Intl.DateTimeFormat defaults " +
                "and Date.getTimezoneOffset follow the zone; Date.toString() " +
                "text is not rewritten. Re-injected on navigation, in-memory."))
    }

    /**
     * Honest explanation for a clipboard read. Android 10+ requires
     * window focus for reads; a resumed-but-unfocused activity reads
     * empty, and some OEM builds (MIUI) add a per-app clipboard-read
     * permission that also returns empty even when focused.
     */
    internal fun clipboardNote(empty: Boolean, windowFocused: Boolean, resumed: Boolean): String =
        when {
            !empty -> "Clipboard text (capped)."
            !resumed -> "Empty clipboard, or Android 10+ background-read " +
                "restriction while Sky is not foreground. Never fabricated."
            !windowFocused -> "Sky is resumed but its window does not hold " +
                "input focus; Android 10+ blocks clipboard reads without " +
                "window focus. Tap the page and retry. Never fabricated."
            else -> "Clipboard read returned empty with window focus held: " +
                "clipboard is empty, or an OEM per-app clipboard-read " +
                "permission (e.g. MIUI App info > Permissions > Clipboard) " +
                "is denying reads. Never fabricated."
        }

    private fun clipboardManager(): android.content.ClipboardManager {
        // Prefer the Activity context: clipboard read access is tied to
        // the focused window, and some OEM builds (MIUI) only honour
        // reads issued for the foreground window's context.
        val context: android.content.Context = McpRegistry.activity()
            ?: viewModel().getApplication<android.app.Application>()
        return onMain {
            context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
        }
    }

    /** One clipboard read attempt; null text = blocked or empty. */
    private fun readClipboardOnce(
        manager: android.content.ClipboardManager
    ): Triple<String?, Boolean, List<String>> = onMain {
        runCatching {
            val clip = manager.primaryClip
            val context: android.content.Context = McpRegistry.activity()
                ?: viewModel().getApplication<android.app.Application>()
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.let { item ->
                item.text?.toString() ?: item.htmlText
                    ?: runCatching { item.coerceToText(context)?.toString() }.getOrNull()
            }
            val mimes = clip?.description?.let { desc ->
                (0 until desc.mimeTypeCount).map { desc.getMimeType(it) }
            } ?: emptyList()
            Triple(text, manager.hasPrimaryClip(), mimes)
        }.getOrDefault(Triple(null, false, emptyList()))
    }

    private fun getClipboard(): JSONObject {
        requireInteractionOptIn("get_clipboard")
        val manager = clipboardManager()
        var (text, hasClip, mimes) = readClipboardOnce(manager)
        // Resumed but empty: window focus may still be settling after
        // the user brings Sky forward; retry briefly before reporting.
        var attempts = 1
        while (text.isNullOrEmpty() && McpRegistry.activityResumed && attempts < 4) {
            Thread.sleep(400)
            val retry = readClipboardOnce(manager)
            text = retry.first; hasClip = retry.second; mimes = retry.third
            attempts++
        }
        val value = text ?: ""
        val focused = McpRegistry.windowFocused
        val result = JSONObject()
            .put("text", value.take(100_000))
            .put("truncated", value.length > 100_000)
            .put("empty", value.isEmpty())
            .put("browserForeground", McpRegistry.activityResumed)
            .put("windowFocused", focused)
            .put("hasPrimaryClip", hasClip)
            .put("mimeTypes", org.json.JSONArray(mimes))
            .put("attempts", attempts)
            .put("note", clipboardNote(value.isEmpty(), focused, McpRegistry.activityResumed))
        if (McpRegistry.lastClipboardSetChars >= 0) {
            result.put("lastSetByMcp", JSONObject()
                .put("chars", McpRegistry.lastClipboardSetChars)
                .put("atMs", McpRegistry.lastClipboardSetAtMs))
        }
        return jsonResult(result)
    }

    private fun setClipboard(args: JSONObject): JSONObject {
        requireInteractionOptIn("set_clipboard")
        if (!args.has("text")) throw McpToolException("text is required")
        val text = args.optString("text")
        if (text.length > 100_000) throw McpToolException("text exceeds 100000 chars.")
        val manager = clipboardManager()
        onMain {
            manager.setPrimaryClip(android.content.ClipData.newPlainText("Sky MCP", text))
        }
        McpRegistry.recordClipboardSet(text.length)
        // Readback proves the write landed when reads are permitted;
        // a blocked readback is reported, never claimed as verified.
        val (readback, hasClip, _) = readClipboardOnce(manager)
        return jsonResult(JSONObject()
            .put("set", true)
            .put("chars", text.length)
            .put("verified", readback == text)
            .put("readbackEmpty", readback.isNullOrEmpty())
            .put("hasPrimaryClip", hasClip)
            .put("windowFocused", McpRegistry.windowFocused)
            .put("browserForeground", McpRegistry.activityResumed))
    }

    private fun dialogHandle(args: JSONObject): JSONObject {
        requireInteractionOptIn("dialog_handle")
        val profileId = dataProfileId()
        val policy = args.optString("policy").trim().lowercase()
        val action = args.optString("action").trim().lowercase()
        if (policy.isNotBlank()) {
            if (policy !in setOf("accept", "dismiss", "off")) {
                throw McpToolException("policy must be accept|dismiss|off")
            }
            val promptText = if (args.has("promptText")) {
                args.optString("promptText").take(1_000)
            } else null
            McpOverrides.setDialogPolicy(profileId, policy, promptText)
        } else if (action != "status") {
            throw McpToolException("policy (accept|dismiss|off) or action=status is required")
        }
        val state = McpOverrides.dialogState(profileId)
        val last = if (state?.lastType == null) JSONObject.NULL else JSONObject()
            .put("type", state.lastType)
            .put("domain", state.lastDomain ?: JSONObject.NULL)
            .put("message", state.lastMessage ?: JSONObject.NULL)
            .put("atMs", state.lastAtMs)
        return jsonResult(JSONObject()
            .put("profileId", profileId)
            .put("policy", state?.policy ?: "off")
            .put("promptTextSet", state?.promptText != null)
            .put("lastDialog", last)
            .put("note", "Policy is in-memory (cleared on MCP stop); " +
                "off/no policy = normal dialog UI."))
    }

    private fun frameQuery(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val frameSelector = args.optString("frameSelector")
            .ifBlank { args.optString("iframeSelector") }
            .ifBlank { args.optString("frame") }
            .ifBlank { args.optString("iframe") }
        val frameIndex = if (args.has("frameIndex")) args.optInt("frameIndex", -1) else -1
        if (frameSelector.isBlank() && frameIndex < 0) {
            throw McpToolException(
                "frameSelector (aliases iframeSelector/frame/iframe) or frameIndex is required")
        }
        val selector = args.optString("selector")
            .ifBlank { args.optString("innerSelector") }
        val text = args.optString("text")
            .ifBlank { args.optString("query") }
        val result = jsJson(tabId, """
            (function(){var frame=${JSONObject.quote(frameSelector)}
              ?document.querySelector(${JSONObject.quote(frameSelector)})
              :document.querySelectorAll('iframe,frame')[$frameIndex];
            if(!frame)return {found:false,error:'frame not found'};
            var src=(frame.src||'').split('?')[0].split('#')[0];
            var doc=null;try{doc=frame.contentDocument;}catch(e){}
            if(!doc)return {found:true,crossOrigin:true,src:src,
              error:'cross-origin frame: contentDocument is not accessible'};
            var sel=${JSONObject.quote(selector)},q=${JSONObject.quote(text)};
            if(sel){
              var els=doc.querySelectorAll(sel),out=[];
              for(var i=0;i<els.length&&i<20;i++){var el=els[i];
                var r=el.getBoundingClientRect();
                out.push({tag:el.tagName.toLowerCase(),id:el.id||null,
                  text:(el.innerText||el.textContent||'').trim().slice(0,200),
                  href:el.href||null,
                  rect:{x:Math.round(r.x),y:Math.round(r.y),
                    width:Math.round(r.width),height:Math.round(r.height)}});}
              return {found:true,crossOrigin:false,src:src,
                url:doc.location.href.split('?')[0],count:els.length,elements:out};
            }
            var bodyText=doc.body?(doc.body.innerText||doc.body.textContent||''):'';
            if(q){
              var lower=bodyText.toLowerCase(),needle=q.toLowerCase(),count=0,idx=0;
              while(true){idx=lower.indexOf(needle,idx);if(idx<0)break;count++;
                idx+=Math.max(1,needle.length);}
              return {found:true,crossOrigin:false,src:src,query:q,count:count};
            }
            return {found:true,crossOrigin:false,src:src,
              title:doc.title,text:bodyText.slice(0,50000),
              truncated:bodyText.length>50000};
            })()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun shadowDomQuery(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val hostSelector = args.optString("hostSelector")
        val limit = args.optInt("limit", 20).coerceIn(1, 50)
        val result = jsJson(tabId, """
            (function(){var sel=${JSONObject.quote(selector)};
            var hostSel=${JSONObject.quote(hostSelector)};
            var seen=new Set(),out=[],roots=0,total=0;
            function collect(root){
              var els;try{els=root.querySelectorAll(sel);}catch(e){return;}
              for(var i=0;i<els.length;i++){var el=els[i];
                if(seen.has(el))continue;seen.add(el);total++;
                if(out.length<$limit)out.push({tag:el.tagName.toLowerCase(),
                  id:el.id||null,
                  className:String(el.className||'').slice(0,100),
                  text:(el.textContent||'').trim().slice(0,200),
                  inShadowRoot:root!==document});}
            }
            function walk(root){
              collect(root);
              var all;try{all=root.querySelectorAll('*');}catch(e){return;}
              for(var i=0;i<all.length;i++){
                if(all[i].shadowRoot){roots++;walk(all[i].shadowRoot);}
              }
            }
            if(hostSel){
              var hosts=document.querySelectorAll(hostSel);
              for(var i=0;i<hosts.length;i++){
                collect(hosts[i]);
                if(hosts[i].shadowRoot){roots++;walk(hosts[i].shadowRoot);}
              }
              if(!hosts.length)return {count:0,elements:[],hostsFound:0,
                shadowRootsSearched:0,note:'hostSelector matched nothing'};
              return {count:total,elements:out,hostsFound:hosts.length,
                shadowRootsSearched:roots,
                note:'Closed shadow roots are unreachable and not searched.'};
            }
            walk(document);
            return {count:total,elements:out,shadowRootsSearched:roots,
              note:'Closed shadow roots are unreachable and not searched.'};
            })()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun performanceMetrics(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val result = jsJson(tabId, """
            (function(){var nav=performance.getEntriesByType('navigation')[0]||null;
            var res=performance.getEntriesByType('resource');
            var transfer=0,decoded=0,slowest=null;
            res.forEach(function(r){transfer+=r.transferSize||0;
              decoded+=r.decodedBodySize||0;
              if(!slowest||r.duration>slowest.duration)
                slowest={name:(r.name||'').split('?')[0].slice(0,200),
                  durationMs:Math.round(r.duration),initiatorType:r.initiatorType||null};});
            var paint={};performance.getEntriesByType('paint').forEach(function(p){
              paint[p.name]=Math.round(p.startTime);});
            var mem=null;
            if(performance.memory)mem={usedJSHeapSize:performance.memory.usedJSHeapSize,
              totalJSHeapSize:performance.memory.totalJSHeapSize,
              jsHeapSizeLimit:performance.memory.jsHeapSizeLimit};
            return {
              url:location.href.split('?')[0],
              navigation:nav?{type:nav.type,redirectCount:nav.redirectCount,
                ttfbMs:Math.round(nav.responseStart),
                domInteractiveMs:Math.round(nav.domInteractive),
                domContentLoadedMs:Math.round(nav.domContentLoadedEventEnd),
                loadMs:Math.round(nav.loadEventEnd),
                durationMs:Math.round(nav.duration),
                transferSize:nav.transferSize||0}:null,
              paint:paint,
              resources:{count:res.length,transferBytes:transfer,
                decodedBytes:decoded,slowest:slowest},
              memory:mem,
              note:mem?'':'performance.memory unavailable in this WebView; memory is null, not estimated.'
            };})()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun accessibilityTree(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val maxNodes = args.optInt("maxNodes", 200).coerceIn(1, 1_000)
        val result = jsJson(tabId, """
            (function(){var max=$maxNodes,out=[],truncated=false;
            var implicit={A:'link',BUTTON:'button',IMG:'img',NAV:'navigation',
              MAIN:'main',HEADER:'banner',FOOTER:'contentinfo',FORM:'form',
              TABLE:'table',UL:'list',OL:'list',LI:'listitem',SELECT:'combobox',
              TEXTAREA:'textbox',H1:'heading',H2:'heading',H3:'heading',
              H4:'heading',H5:'heading',H6:'heading',P:'paragraph',
              ARTICLE:'article',SECTION:'region',ASIDE:'complementary',
              DIALOG:'dialog',IFRAME:'iframe',VIDEO:'video',AUDIO:'audio'};
            function roleOf(el){
              var r=el.getAttribute&&el.getAttribute('role');
              if(r)return r;
              if(el.tagName==='INPUT'){
                var t=(el.type||'text').toLowerCase();
                if(t==='checkbox')return 'checkbox';
                if(t==='radio')return 'radio';
                if(t==='submit'||t==='button'||t==='reset')return 'button';
                if(t==='range')return 'slider';
                if(t==='hidden')return null;
                return 'textbox';}
              return implicit[el.tagName]||null;
            }
            function nameOf(el){
              var n=el.getAttribute&&el.getAttribute('aria-label');
              if(n)return n.trim();
              var lb=el.getAttribute&&el.getAttribute('aria-labelledby');
              if(lb){var parts=lb.split(/\s+/).map(function(id){
                var t=document.getElementById(id);
                return t?(t.textContent||'').trim():'';}).filter(Boolean);
                if(parts.length)return parts.join(' ');}
              if(el.tagName==='IMG'&&el.alt)return el.alt.trim();
              if(el.placeholder)return String(el.placeholder).trim();
              if(el.value&&['submit','button','reset'].indexOf((el.type||'').toLowerCase())>=0)
                return String(el.value).trim();
              var text=(el.innerText||el.textContent||'').trim().replace(/\s+/g,' ');
              return text.slice(0,120);
            }
            function walk(el,depth){
              if(out.length>=max){truncated=true;return;}
              var tag=el.tagName;
              if(tag==='SCRIPT'||tag==='STYLE'||tag==='NOSCRIPT'||tag==='TEMPLATE')return;
              var style=null;try{style=getComputedStyle(el);}catch(e){}
              if(style&&(style.display==='none'||style.visibility==='hidden'))return;
              if(el.getAttribute&&el.getAttribute('aria-hidden')==='true')return;
              var role=roleOf(el),name=nameOf(el);
              if(role||name)out.push({depth:depth,tag:tag.toLowerCase(),
                role:role,name:name.slice(0,200),
                level:/^H[1-6]$/.test(tag)?+tag[1]:null});
              for(var i=0;i<el.children.length;i++){
                if(out.length>=max){truncated=true;break;}
                walk(el.children[i],depth+1);}
            }
            if(document.body)walk(document.body,0);
            return {nodes:out,nodeCount:out.length,truncated:truncated,
              note:'Basic implicit-role mapping; not a full AX tree (no ' +
                'computed states/relations, shadow DOM not walked).'};
            })()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun savePage(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val webView = awaitWebView(tabId)
            ?: throw McpToolException("Tab WebView is not loaded yet." + backgroundNote())
        val filename = McpOverrides.sanitizeArchiveFilename(args.optString("filename"))
        val dir = onMain {
            webView.context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
                ?: webView.context.filesDir
        }
        if (!dir.exists()) dir.mkdirs()
        val file = java.io.File(dir, filename)
        val latch = CountDownLatch(1)
        var savedPath: String? = null
        onMain {
            webView.saveWebArchive(file.absolutePath, false) { path ->
                savedPath = path
                latch.countDown()
            }
        }
        if (!latch.await(15, TimeUnit.SECONDS)) {
            throw McpToolException("save_page timed out waiting for the web archive.")
        }
        val outFile = savedPath?.let { java.io.File(it) } ?: file
        if (!outFile.exists() || outFile.length() == 0L) {
            throw McpToolException("save_page produced no archive (page may not be loaded).")
        }
        return jsonResult(JSONObject()
            .put("filename", outFile.name)
            .put("path", outFile.absolutePath)
            .put("sizeBytes", outFile.length())
            .put("note", "Single-file WebView web archive (MHTML-ish) in the " +
                "app-specific Downloads dir; not a full WARC/zip capture."))
    }

    // ---- Batch 4 tools ----
    // Same gates: capture/export/read = screenshot class (no opt-in,
    // profile scope + private gates via resolveTabId); session-data
    // reads (websocket payloads, Cache Storage, IndexedDB) share the
    // cookies opt-in like storage; mutations (service_worker
    // update/unregister, cache delete, indexeddb delete_db) also need
    // the evaluate_js opt-in. MCP log via call() wrapper. Background
    // capture stays Experimental (see screenshot TODO): results carry
    // browserForeground so a blank background frame is never sold as
    // foreground proof.

    private fun downloadsDir(webView: android.webkit.WebView): java.io.File {
        val dir = onMain {
            webView.context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
                ?: webView.context.filesDir
        }
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun imageResult(png: ByteArray, meta: JSONObject): JSONObject = JSONObject()
        .put(
            "content", JSONArray()
                .put(
                    JSONObject().put("type", "image")
                        .put("data", Base64.encodeToString(png, Base64.NO_WRAP))
                        .put("mimeType", "image/png")
                )
                .put(JSONObject().put("type", "text").put("text", meta.toString()))
        )
        .put("isError", false)

    /** PNG-encode, downscaling copies until under the byte cap. */
    private fun encodePng(bitmap: Bitmap, maxBytes: Int = MAX_SCREENSHOT_BYTES): ByteArray {
        var current = bitmap
        var owned = false
        while (true) {
            val out = ByteArrayOutputStream()
            current.compress(Bitmap.CompressFormat.PNG, 100, out)
            val bytes = out.toByteArray()
            if (bytes.size <= maxBytes || current.width <= 64) {
                if (owned) current.recycle()
                return bytes
            }
            val scaled = Bitmap.createScaledBitmap(
                current,
                (current.width * 0.8f).toInt().coerceAtLeast(1),
                (current.height * 0.8f).toInt().coerceAtLeast(1),
                true
            )
            if (owned) current.recycle()
            current = scaled
            owned = true
        }
    }

    /**
     * Force a measure/layout pass at the current (or display) size,
     * preserving scroll. Main thread only. An attached but
     * backgrounded WebView gets no vsync/window traversal, so
     * invalidate() alone never regenerates the display list and a
     * cold draw/capturePicture is blank (e2e batch4: tab opened
     * while backgrounded captured blank until first foreground).
     * Same mechanism PageRender.render uses for KeepFG/screenshot.
     */
    private fun forceLayout(webView: android.webkit.WebView) {
        var width = webView.width
        var height = webView.height
        if (width <= 0 || height <= 0) {
            val metrics = webView.resources.displayMetrics
            width = metrics.widthPixels.coerceAtLeast(1)
            height = metrics.heightPixels.coerceAtLeast(1)
        }
        if (width <= 0 || height <= 0 || width > 8192 || height > 8192) return
        val scrollX = webView.scrollX
        val scrollY = webView.scrollY
        webView.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(
                width, android.view.View.MeasureSpec.EXACTLY
            ),
            android.view.View.MeasureSpec.makeMeasureSpec(
                height, android.view.View.MeasureSpec.EXACTLY
            )
        )
        webView.layout(0, 0, width, height)
        com.sky.browser.foreground.PageRender.restoreScroll(
            webView, scrollX, scrollY
        )
        webView.invalidate()
    }

    /**
     * Fresh viewport capture as a Bitmap (caller recycles), sharing
     * screenshot's background defences: software layer, offscreen
     * measure/layout when never laid out, capturePicture fallback
     * offset by scroll when the draw is blank. May still be blank in
     * the background on a real device (Experimental); callers check
     * isBlank and report honestly instead of returning white pixels
     * as success where that matters.
     */
    @SuppressLint("ThreadConstraint")
    private fun captureBitmap(
        tabId: String,
        maxWidth: Int = 720,
        settleMs: Long = 500,
        restoreLayer: Boolean = true
    ): Bitmap {
        val webView = awaitWebView(tabId, 15_000)
            ?: throw McpToolException("Tab WebView is not loaded." + backgroundNote())
        val layoutDeadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < layoutDeadline) {
            if (onMain { webView.width > 0 && webView.height > 0 }) break
            Thread.sleep(100)
        }
        val prevLayer = onMain {
            runCatching { webView.onResume() }
            runCatching { webView.resumeTimers() }
            val prev = webView.layerType
            if (prev != android.view.View.LAYER_TYPE_SOFTWARE) {
                webView.setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
            }
            webView.invalidate()
            prev
        }
        if (settleMs > 0) Thread.sleep(settleMs)
        try {
            return onMain {
                runCatching { webView.onResume() }
                runCatching { webView.resumeTimers() }
                forceLayout(webView)
                val width = webView.width
                val height = webView.height
                if (width <= 0 || height <= 0 || width > 8192 || height > 8192) {
                    throw McpToolException(
                        "Tab is not laid out (width=$width height=$height)." + backgroundNote()
                    )
                }
                val scale = minOf(1f, maxWidth.toFloat() / width)
                val bitmap = createBitmap(
                    (width * scale).toInt().coerceAtLeast(1),
                    (height * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888
                )
                val canvas = Canvas(bitmap)
                canvas.drawColor(android.graphics.Color.WHITE)
                canvas.scale(scale, scale)
                webView.draw(canvas)
                if (isBlank(bitmap)) {
                    @Suppress("DEPRECATION")
                    val picture = runCatching { webView.capturePicture() }.getOrNull()
                    if (picture != null && picture.width > 0 && picture.height > 0) {
                        canvas.drawColor(android.graphics.Color.WHITE)
                        canvas.withTranslation(
                            -webView.scrollX.toFloat(), -webView.scrollY.toFloat()
                        ) { picture.draw(canvas) }
                    }
                }
                if (isBlank(bitmap)) {
                    // Last resort, same proven path as screenshot:
                    // PageRender (KeepFG loop render / fresh cache).
                    // Copy: the cache owns its bitmap, callers recycle.
                    val rendered = runCatching {
                        com.sky.browser.foreground.PageRender.render(
                            webView, tabId, maxWidth
                        )
                    }.getOrNull() ?: com.sky.browser.foreground.PageRender
                        .cached(tabId)
                    if (rendered != null && !rendered.isRecycled &&
                        !isBlank(rendered)
                    ) {
                        val copy = rendered.copy(
                            Bitmap.Config.ARGB_8888, false
                        )
                        if (copy != null) {
                            bitmap.recycle()
                            return@onMain copy
                        }
                    }
                }
                bitmap
            }
        } catch (e: McpToolException) {
            throw e
        } catch (t: Throwable) {
            throw McpToolException("Capture failed: ${t.message}" + backgroundNote())
        } finally {
            if (restoreLayer &&
                !com.sky.browser.foreground.KeepRunForegroundSettings.enabled.value
            ) {
                runCatching { onMain { webView.setLayerType(prevLayer, null); webView.invalidate() } }
            }
        }
    }

    private fun restoreCaptureLayer(tabId: String) {
        if (com.sky.browser.foreground.KeepRunForegroundSettings.enabled.value) return
        val webView = McpRegistry.tab(tabId)?.webView() ?: return
        runCatching {
            onMain {
                webView.setLayerType(android.view.View.LAYER_TYPE_NONE, null)
                webView.invalidate()
            }
        }
    }

    @SuppressLint("ThreadConstraint")
    private fun screenshotElement(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val probe = """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {found:false,error:'element not found'};
            el.scrollIntoView({block:'center',inline:'center'});
            var r=el.getBoundingClientRect();
            return {found:true,tag:el.tagName.toLowerCase(),
              text:(el.innerText||el.textContent||'').trim().slice(0,200),
              rect:{x:r.x,y:r.y,width:r.width,height:r.height},
              innerWidth:window.innerWidth,innerHeight:window.innerHeight};})()
        """.trimIndent()
        val first = jsJson(tabId, probe)
        if (!first.optBoolean("found")) {
            throw McpToolException("screenshot_element failed: ${first.optString("error")}")
        }
        Thread.sleep(400) // scroll + render settle
        val bitmap = captureBitmap(tabId)
        try {
            // Re-probe after capture: scroll may have settled elsewhere.
            val info = jsJson(tabId, probe.replace(
                "el.scrollIntoView({block:'center',inline:'center'});", ""
            ))
            val rect = info.optJSONObject("rect")
                ?: throw McpToolException("screenshot_element: element rect unavailable")
            val innerW = info.optDouble("innerWidth", 0.0)
            val innerH = info.optDouble("innerHeight", 0.0)
            if (innerW <= 0 || innerH <= 0) {
                throw McpToolException("screenshot_element: viewport size unavailable")
            }
            val sx = bitmap.width / innerW
            val sy = bitmap.height / innerH
            val x0 = (rect.optDouble("x") * sx).toInt()
            val y0 = (rect.optDouble("y") * sy).toInt()
            val x1 = ((rect.optDouble("x") + rect.optDouble("width")) * sx).toInt()
            val y1 = ((rect.optDouble("y") + rect.optDouble("height")) * sy).toInt()
            val cx0 = x0.coerceIn(0, bitmap.width - 1)
            val cy0 = y0.coerceIn(0, bitmap.height - 1)
            val cx1 = x1.coerceIn(cx0 + 1, bitmap.width)
            val cy1 = y1.coerceIn(cy0 + 1, bitmap.height)
            if (rect.optDouble("width") <= 0 || rect.optDouble("height") <= 0 ||
                x1 <= 0 || y1 <= 0 || x0 >= bitmap.width || y0 >= bitmap.height
            ) {
                throw McpToolException(
                    "screenshot_element: element has no visible area in the viewport " +
                        "(rect=${rect})." + backgroundNote()
                )
            }
            val crop = Bitmap.createBitmap(bitmap, cx0, cy0, cx1 - cx0, cy1 - cy0)
            try {
                val png = encodePng(crop)
                return imageResult(
                    png, JSONObject()
                        .put("selector", selector)
                        .put("tag", info.optString("tag"))
                        .put("text", info.optString("text"))
                        .put("rect", rect)
                        .put("clipped", cx0 != x0 || cy0 != y0 || cx1 != x1 || cy1 != y1)
                        .put("blank", isBlank(crop))
                        .put("browserForeground", McpRegistry.activityResumed)
                        .put(
                            "note", "Cropped from the viewport capture after " +
                                "scrollIntoView; clipped=true means the element " +
                                "extends past the viewport. Background capture " +
                                "is Experimental (blank=true is reported, not hidden)."
                        )
                )
            } finally {
                crop.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    @SuppressLint("ThreadConstraint")
    private fun screenshotFullPage(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val dims = jsJson(
            tabId, """
            (function(){var d=document.documentElement,b=document.body;
            return {scrollWidth:Math.max(d?d.scrollWidth:0,b?b.scrollWidth:0),
              scrollHeight:Math.max(d?d.scrollHeight:0,b?b.scrollHeight:0),
              innerWidth:window.innerWidth,innerHeight:window.innerHeight,
              scrollX:window.scrollX,scrollY:window.scrollY};})()
            """.trimIndent()
        )
        val scrollHeight = dims.optInt("scrollHeight", 0)
        val innerHeight = dims.optInt("innerHeight", 0).coerceAtLeast(1)
        val origScrollY = dims.optInt("scrollY", 0)
        val maxOutHeight = 10_000
        var method = "capturePicture"
        var truncated = false
        var full: Bitmap? = null
        // Fast path: capturePicture records the whole page display list.
        run {
            val webView = awaitWebView(tabId, 15_000)
                ?: throw McpToolException("Tab WebView is not loaded." + backgroundNote())
            val picture = onMain {
                runCatching { webView.onResume() }
                runCatching { webView.resumeTimers() }
                runCatching { forceLayout(webView) }
                @Suppress("DEPRECATION")
                runCatching { webView.capturePicture() }.getOrNull()
            }
            if (picture != null && picture.width > 0 &&
                picture.height > webView.height.coerceAtLeast(1) * 1.15
            ) {
                val scale = minOf(
                    720f / picture.width,
                    maxOutHeight.toFloat() / picture.height,
                    1f
                )
                val bmp = createBitmap(
                    (picture.width * scale).toInt().coerceAtLeast(1),
                    (picture.height * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888
                )
                val canvas = Canvas(bmp)
                canvas.drawColor(android.graphics.Color.WHITE)
                canvas.scale(scale, scale)
                picture.draw(canvas)
                if (isBlank(bmp)) bmp.recycle() else full = bmp
            }
        }
        if (full == null) {
            // Scroll-stitch fallback: capture viewport frames stepping
            // down the page, place each at its real scroll offset.
            method = "scroll-stitch"
            val stepCss = (innerHeight * 0.9).toInt().coerceAtLeast(1)
            val maxFrames = 20
            val frames = mutableListOf<Pair<Int, Bitmap>>() // scrollY css -> bitmap
            try {
                var targetY = 0
                while (frames.size < maxFrames) {
                    val pos = jsJson(
                        tabId,
                        "(function(){window.scrollTo(0,$targetY);" +
                            "return {scrollY:window.scrollY," +
                            "scrollHeight:document.documentElement.scrollHeight};})()"
                    )
                    Thread.sleep(300)
                    val frame = captureBitmap(
                        tabId, settleMs = 250, restoreLayer = false
                    )
                    frames += pos.optInt("scrollY", targetY) to frame
                    val maxScroll = (scrollHeight - innerHeight).coerceAtLeast(0)
                    if (targetY >= maxScroll) break
                    targetY = minOf(targetY + stepCss, maxScroll)
                    if (frames.size >= maxFrames) truncated = true
                }
                val first = frames.first().second
                val pxPerCss = first.height.toFloat() / innerHeight
                val coveredCss = frames.maxOf { it.first } + innerHeight
                if (coveredCss < scrollHeight) truncated = true
                val outHeight = minOf(
                    (coveredCss * pxPerCss).toInt().coerceAtLeast(first.height),
                    maxOutHeight
                )
                if ((coveredCss * pxPerCss).toInt() > maxOutHeight) truncated = true
                val stitched = createBitmap(first.width, outHeight, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(stitched)
                canvas.drawColor(android.graphics.Color.WHITE)
                for ((scrollY, frame) in frames) {
                    canvas.drawBitmap(frame, 0f, scrollY * pxPerCss, null)
                }
                full = stitched
            } finally {
                frames.forEach { runCatching { it.second.recycle() } }
                restoreCaptureLayer(tabId)
                runCatching {
                    jsJson(tabId, "(function(){window.scrollTo(0,$origScrollY);return {};})()")
                }
            }
        }
        val bitmap = full ?: throw McpToolException(
            "screenshot_full_page produced no frame." + backgroundNote()
        )
        try {
            val png = encodePng(bitmap)
            return imageResult(
                png, JSONObject()
                    .put("method", method)
                    .put("scrollHeightCss", scrollHeight)
                    .put("innerHeightCss", innerHeight)
                    .put("widthPx", bitmap.width).put("heightPx", bitmap.height)
                    .put("truncated", truncated)
                    .put("blank", isBlank(bitmap))
                    .put("browserForeground", McpRegistry.activityResumed)
                    .put(
                        "note", "Full-page capture capped at ${maxOutHeight}px tall; " +
                            "scroll-stitch repeats sticky/fixed elements per frame. " +
                            "Background capture is Experimental."
                    )
            )
        } finally {
            bitmap.recycle()
        }
    }

    @SuppressLint("ThreadConstraint")
    private fun recordVideo(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val durationMs = args.optLong("durationMs", 3_000).coerceIn(500, 10_000)
        val fps = args.optInt("fps", 5).coerceIn(1, 10)
        val frameCount = ((durationMs * fps) / 1_000).toInt().coerceIn(2, 100)
        val webView = awaitWebView(tabId, 15_000)
            ?: throw McpToolException("Tab WebView is not loaded." + backgroundNote())
        val started = System.currentTimeMillis()
        val frames = mutableListOf<Bitmap>()
        try {
            for (i in 0 until frameCount) {
                val frameStart = System.currentTimeMillis()
                frames += captureBitmap(
                    tabId, maxWidth = 480, settleMs = 0, restoreLayer = false
                )
                val elapsed = System.currentTimeMillis() - frameStart
                val pace = 1_000L / fps - elapsed
                if (pace > 0 && i < frameCount - 1) Thread.sleep(pace)
            }
        } finally {
            restoreCaptureLayer(tabId)
        }
        val captureElapsed = System.currentTimeMillis() - started
        val dir = downloadsDir(webView)
        val filename = McpCapture.sanitizeFilename(
            args.optString("filename").ifBlank { "sky-video-${System.currentTimeMillis()}" },
            "sky-video", ".mp4"
        )
        val mp4 = java.io.File(dir, filename)
        val blankFrames = frames.count { isBlank(it) }
        try {
            encodeMp4(frames, fps, mp4)
            if (!mp4.exists() || mp4.length() == 0L) {
                throw IllegalStateException("encoder produced no file")
            }
            return jsonResult(
                JSONObject()
                    .put("format", "mp4")
                    .put("filename", mp4.name).put("path", mp4.absolutePath)
                    .put("sizeBytes", mp4.length())
                    .put("frames", frames.size).put("fps", fps)
                    .put("durationMs", frames.size * 1_000L / fps)
                    .put("captureElapsedMs", captureElapsed)
                    .put("widthPx", frames.first().width)
                    .put("heightPx", frames.first().height)
                    .put("blankFrames", blankFrames)
                    .put("browserForeground", McpRegistry.activityResumed)
                    .put(
                        "note", "H.264 MP4 of viewport frames, no audio. " +
                            "Background capture is Experimental; blankFrames " +
                            "counts blank frames honestly."
                    )
            )
        } catch (t: Throwable) {
            // Encoder unavailable/failed: a JPEG frame sequence that
            // actually exists beats a claimed MP4 that does not.
            runCatching { if (mp4.exists()) mp4.delete() }
            val seqDir = java.io.File(
                dir, filename.removeSuffix(".mp4") + "-frames"
            )
            seqDir.mkdirs()
            frames.forEachIndexed { i, frame ->
                java.io.File(seqDir, "frame-%03d.jpg".format(i)).outputStream().use { out ->
                    frame.compress(Bitmap.CompressFormat.JPEG, 85, out)
                }
            }
            return jsonResult(
                JSONObject()
                    .put("format", "frames")
                    .put("path", seqDir.absolutePath)
                    .put("frames", frames.size).put("fps", fps)
                    .put("durationMs", frames.size * 1_000L / fps)
                    .put("captureElapsedMs", captureElapsed)
                    .put("blankFrames", blankFrames)
                    .put("browserForeground", McpRegistry.activityResumed)
                    .put(
                        "note", "MP4 encoder failed (${t.message}); wrote a JPEG " +
                            "frame sequence instead. Background capture is Experimental."
                    )
            )
        } finally {
            frames.forEach { runCatching { it.recycle() } }
        }
    }

    /** H.264 MP4 via MediaCodec byte-buffer input + MediaMuxer. */
    private fun encodeMp4(frames: List<Bitmap>, fps: Int, outFile: java.io.File) {
        val width = frames.first().width and 1.inv()
        val height = frames.first().height and 1.inv()
        if (width < 16 || height < 16) throw IllegalStateException("frame too small")
        val format = android.media.MediaFormat.createVideoFormat(
            android.media.MediaFormat.MIMETYPE_VIDEO_AVC, width, height
        ).apply {
            setInteger(
                android.media.MediaFormat.KEY_COLOR_FORMAT,
                android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            setInteger(android.media.MediaFormat.KEY_BIT_RATE, width * height * fps / 4)
            setInteger(android.media.MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(android.media.MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = android.media.MediaCodec.createEncoderByType(
            android.media.MediaFormat.MIMETYPE_VIDEO_AVC
        )
        var muxer: android.media.MediaMuxer? = null
        try {
            codec.configure(format, null, null, android.media.MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = android.media.MediaMuxer(
                outFile.absolutePath,
                android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            var trackIndex = -1
            var muxerStarted = false
            val bufferInfo = android.media.MediaCodec.BufferInfo()
            fun drain(endOfStream: Boolean) {
                while (true) {
                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                    when {
                        outIndex == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            trackIndex = muxer!!.addTrack(codec.outputFormat)
                            muxer!!.start()
                            muxerStarted = true
                        }
                        outIndex >= 0 -> {
                            val buf = codec.getOutputBuffer(outIndex)
                            if (buf != null && bufferInfo.size > 0 && muxerStarted &&
                                bufferInfo.flags and
                                android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                            ) {
                                buf.position(bufferInfo.offset)
                                buf.limit(bufferInfo.offset + bufferInfo.size)
                                muxer!!.writeSampleData(trackIndex, buf, bufferInfo)
                            }
                            val eos = bufferInfo.flags and
                                android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            codec.releaseOutputBuffer(outIndex, false)
                            if (eos) return
                        }
                        else -> {
                            if (!endOfStream) return
                            // EOS drain: keep waiting briefly for the
                            // final buffers, bounded by caller timeouts.
                            if (outIndex == android.media.MediaCodec.INFO_TRY_AGAIN_LATER) {
                                Thread.sleep(10)
                            }
                        }
                    }
                }
            }
            val pixels = IntArray(width * height)
            frames.forEachIndexed { i, frame ->
                val scaled = if (frame.width == width && frame.height == height) frame
                else Bitmap.createScaledBitmap(frame, width, height, true)
                scaled.getPixels(pixels, 0, width, 0, 0, width, height)
                if (scaled !== frame) scaled.recycle()
                val i420 = McpCapture.argbToI420(pixels, width, height)
                val inIndex = codec.dequeueInputBuffer(10_000)
                if (inIndex < 0) throw IllegalStateException("encoder input starved")
                val image = codec.getInputImage(inIndex)
                if (image != null) {
                    // Honour plane strides/pixelStride (planar or
                    // semi-planar flexible layouts both work).
                    val planes = image.planes
                    fun copyPlane(
                        plane: android.media.Image.Plane,
                        src: ByteArray, srcOffset: Int,
                        planeWidth: Int, planeHeight: Int
                    ) {
                        val buf = plane.buffer
                        val rowStride = plane.rowStride
                        val pixelStride = plane.pixelStride
                        for (row in 0 until planeHeight) {
                            var pos = row * rowStride
                            for (col in 0 until planeWidth) {
                                if (pos < buf.capacity()) {
                                    buf.put(pos, src[srcOffset + row * planeWidth + col])
                                }
                                pos += pixelStride
                            }
                        }
                    }
                    copyPlane(planes[0], i420, 0, width, height)
                    copyPlane(planes[1], i420, width * height, width / 2, height / 2)
                    copyPlane(
                        planes[2], i420,
                        width * height + width * height / 4, width / 2, height / 2
                    )
                } else {
                    val buf = codec.getInputBuffer(inIndex)
                        ?: throw IllegalStateException("no encoder input buffer")
                    buf.clear()
                    buf.put(i420)
                }
                codec.queueInputBuffer(
                    inIndex, 0, i420.size,
                    i * 1_000_000L / fps, 0
                )
                drain(endOfStream = false)
            }
            val eosIndex = codec.dequeueInputBuffer(10_000)
            if (eosIndex >= 0) {
                codec.queueInputBuffer(
                    eosIndex, 0, 0,
                    frames.size * 1_000_000L / fps,
                    android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
            // Bounded EOS drain so a stuck encoder cannot hang the tool.
            val deadline = System.currentTimeMillis() + 10_000
            var eosSeen = false
            while (!eosSeen && System.currentTimeMillis() < deadline) {
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 100_000)
                if (outIndex == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                } else if (outIndex >= 0) {
                    val buf = codec.getOutputBuffer(outIndex)
                    if (buf != null && bufferInfo.size > 0 && muxerStarted &&
                        bufferInfo.flags and
                        android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                    ) {
                        buf.position(bufferInfo.offset)
                        buf.limit(bufferInfo.offset + bufferInfo.size)
                        muxer.writeSampleData(trackIndex, buf, bufferInfo)
                    }
                    eosSeen = bufferInfo.flags and
                        android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(outIndex, false)
                }
            }
            if (!muxerStarted) throw IllegalStateException("encoder never produced output")
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }

    private fun harExport(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val limit = args.optInt("limit", 200).coerceIn(1, 200)
        val entries = McpPageLog.networkEntries(tabId, limit)
        // Enrich with PerformanceResourceTiming where the
        // query-stripped URL matches (duration/sizes only).
        val timings = mutableMapOf<String, JSONObject>()
        runCatching {
            val res = jsJson(
                tabId, """
                (function(){var out={};
                performance.getEntriesByType('resource').forEach(function(r){
                  var u=(r.name||'').split('?')[0].split('#')[0];
                  out[u]={durationMs:Math.round(r.duration),
                    transferBytes:r.transferSize||0,
                    decodedBytes:r.decodedBodySize||0};});
                return {timings:out};})()
                """.trimIndent()
            )
            val obj = res.optJSONObject("timings")
            if (obj != null) {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    obj.optJSONObject(k)?.let { timings[k] = it }
                }
            }
        }
        val vm = viewModel()
        val tab = vm.currentTabs.value.firstOrNull { it.id == tabId }
        val har = McpCapture.buildHar(
            entries, tab?.url ?: "", tab?.title ?: "", timings
        )
        if (args.optBoolean("clear", false)) McpPageLog.clear(tabId)
        if (!args.optBoolean("saveToFile", false)) {
            return textResult(har.toString())
        }
        val webView = awaitWebView(tabId)
            ?: throw McpToolException("Tab WebView is not loaded yet." + backgroundNote())
        val filename = McpCapture.sanitizeFilename(
            args.optString("filename").ifBlank { "sky-${System.currentTimeMillis()}" },
            "sky", ".har"
        )
        val file = java.io.File(downloadsDir(webView), filename)
        file.writeText(har.toString())
        return jsonResult(
            JSONObject()
                .put("filename", file.name).put("path", file.absolutePath)
                .put("sizeBytes", file.length()).put("entries", entries.size)
                .put(
                    "note", "HAR 1.2; passthrough status/timings unknown " +
                        "(0/-1), query strings stripped, credential headers dropped."
                )
        )
    }

    private fun websocketLog(args: JSONObject): JSONObject {
        requireCookiesOptIn()
        val tabId = resolveTabId(args)
        val limit = args.optInt("limit", 50).coerceIn(1, 200)
        McpCapture.wsCaptureArmed = true
        // Install the hook for the current page too (armed navigation
        // hook covers later loads); pre-existing sockets stay uncaptured.
        val hook = runCatching { jsJson(tabId, McpCapture.webSocketHookScript()) }
            .getOrNull()
        val clear = args.optBoolean("clear", false)
        val result = jsJson(
            tabId, """
            (function(){var log=window.__skyMcpWs||[];
            var events=log.slice(-$limit);
            var total=log.length;
            if($clear&&window.__skyMcpWs)window.__skyMcpWs.length=0;
            return {events:events,total:total,url:location.href.split('?')[0]};})()
            """.trimIndent()
        )
        return jsonResult(
            result
                .put("hookInstalled", hook?.optBoolean("hooked") ?: false)
                .put(
                    "note", "Hook armed by this call and installed on later " +
                        "navigations while MCP enabled " +
                        "(and by this call for the current page); sockets " +
                        "created before installation are not captured — " +
                        "reload the page for full capture. Payload previews " +
                        "capped at 200 chars; binary frames are size-only."
                )
        )
    }

    private fun serviceWorker(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val action = args.optString("action").ifBlank { "status" }.lowercase()
        if (action !in setOf("status", "update", "unregister")) {
            throw McpToolException("action must be status|update|unregister")
        }
        if (action != "status") requireInteractionOptIn("service_worker")
        val scope = args.optString("scope")
        val result = jsJson(
            tabId, """
            (async function(){
              if(!('serviceWorker' in navigator))
                return {supported:false,registrations:[]};
              var action=${JSONObject.quote(action)};
              var wantScope=${JSONObject.quote(scope)};
              function strip(u){return String(u||'').split('?')[0].split('#')[0];}
              function describe(reg){
                function w(x){return x?{scriptURL:strip(x.scriptURL),
                  state:x.state}:null;}
                return {scope:reg.scope,updateViaCache:reg.updateViaCache||null,
                  active:w(reg.active),waiting:w(reg.waiting),
                  installing:w(reg.installing)};
              }
              var regs=await navigator.serviceWorker.getRegistrations();
              var acted=[];
              if(action!=='status'){
                for(var i=0;i<regs.length;i++){
                  if(wantScope&&regs[i].scope!==wantScope)continue;
                  try{
                    if(action==='update'){await regs[i].update();
                      acted.push({scope:regs[i].scope,updated:true});}
                    else{var ok=await regs[i].unregister();
                      acted.push({scope:regs[i].scope,unregistered:ok});}
                  }catch(e){acted.push({scope:regs[i].scope,error:String(e)});}
                }
                regs=await navigator.serviceWorker.getRegistrations();
              }
              return {supported:true,action:action,
                controller:!!navigator.serviceWorker.controller,
                registrations:regs.map(describe),acted:acted,
                url:location.href.split('?')[0]};
            })()
            """.trimIndent()
        )
        return jsonResult(result)
    }

    private fun cacheStorage(args: JSONObject): JSONObject {
        requireCookiesOptIn()
        val tabId = resolveTabId(args)
        val action = args.optString("action").ifBlank { "list" }.lowercase()
        if (action !in setOf("list", "keys", "delete")) {
            throw McpToolException("action must be list|keys|delete")
        }
        if (action == "delete") requireInteractionOptIn("cache_storage")
        val cacheName = args.optString("cacheName")
        if (action == "keys" && cacheName.isBlank()) {
            throw McpToolException("cacheName is required for keys")
        }
        val limit = args.optInt("limit", 100).coerceIn(1, 500)
        val result = jsJson(
            tabId, """
            (async function(){
              if(!('caches' in window))return {supported:false,caches:[]};
              var action=${JSONObject.quote(action)};
              var name=${JSONObject.quote(cacheName)};
              function strip(u){return String(u||'').split('?')[0].split('#')[0];}
              if(action==='delete'){
                var names=name?[name]:await caches.keys();
                var deleted=[];
                for(var i=0;i<names.length;i++){
                  deleted.push({cacheName:names[i],
                    deleted:await caches.delete(names[i])});}
                return {supported:true,action:action,deleted:deleted,
                  remaining:await caches.keys()};
              }
              if(action==='keys'){
                if(!(await caches.has(name)))
                  return {supported:true,action:action,cacheName:name,
                    found:false,keys:[]};
                var cache=await caches.open(name);
                var reqs=await cache.keys();
                return {supported:true,action:action,cacheName:name,found:true,
                  count:reqs.length,
                  keys:reqs.slice(0,$limit).map(function(r){
                    return {url:strip(r.url),method:r.method};})};
              }
              var all=await caches.keys(),out=[];
              for(var j=0;j<all.length;j++){
                var c=await caches.open(all[j]);
                var ks=await c.keys();
                out.push({cacheName:all[j],entries:ks.length,
                  sample:ks.slice(0,5).map(function(r){return strip(r.url);})});
              }
              return {supported:true,action:action,caches:out,
                url:location.href.split('?')[0]};
            })()
            """.trimIndent()
        )
        return jsonResult(result)
    }

    private fun indexedDb(args: JSONObject): JSONObject {
        requireCookiesOptIn()
        val tabId = resolveTabId(args)
        val action = args.optString("action").ifBlank { "list" }.lowercase()
        if (action !in setOf("list", "stores", "records", "delete_db")) {
            throw McpToolException("action must be list|stores|records|delete_db")
        }
        if (action == "delete_db") requireInteractionOptIn("indexeddb")
        val db = args.optString("db").ifBlank { args.optString("database") }
        val store = args.optString("store")
        if (action != "list" && db.isBlank()) {
            throw McpToolException("db is required for $action")
        }
        if (action == "records" && store.isBlank()) {
            throw McpToolException("store is required for records")
        }
        val limit = args.optInt("limit", 20).coerceIn(1, 100)
        val result = jsJson(
            tabId, """
            (async function(){
              if(!('indexedDB' in window))return {supported:false,databases:[]};
              var action=${JSONObject.quote(action)};
              var dbName=${JSONObject.quote(db)};
              var storeName=${JSONObject.quote(store)};
              if(!indexedDB.databases)
                return {supported:true,databasesApi:false,
                  error:'indexedDB.databases() unavailable in this WebView; ' +
                    'refusing to open by name (that would create the database)'};
              var dbs=await indexedDB.databases();
              if(action==='list'){
                return {supported:true,action:action,
                  databases:dbs.map(function(d){
                    return {name:d.name,version:d.version};}),
                  url:location.href.split('?')[0]};
              }
              var exists=dbs.some(function(d){return d.name===dbName;});
              if(action==='delete_db'){
                if(!exists)return {supported:true,action:action,db:dbName,
                  deleted:false,note:'database does not exist'};
                return await new Promise(function(resolve){
                  var req=indexedDB.deleteDatabase(dbName);
                  req.onsuccess=function(){resolve({supported:true,
                    action:action,db:dbName,deleted:true});};
                  req.onerror=function(){resolve({supported:true,
                    action:action,db:dbName,deleted:false,
                    error:String(req.error)});};
                  req.onblocked=function(){resolve({supported:true,
                    action:action,db:dbName,deleted:false,blocked:true,
                    note:'open connections block deletion'});};
                });
              }
              if(!exists)return {supported:true,action:action,db:dbName,
                found:false,error:'database does not exist'};
              var database=await new Promise(function(resolve,reject){
                var req=indexedDB.open(dbName);
                req.onsuccess=function(){resolve(req.result);};
                req.onerror=function(){reject(req.error);};
              });
              try{
                var storeNames=Array.from(database.objectStoreNames);
                if(action==='stores'){
                  var stores=[];
                  for(var i=0;i<storeNames.length;i++){
                    var count=await new Promise(function(resolve){
                      var tx=database.transaction(storeNames[i],'readonly');
                      var req=tx.objectStore(storeNames[i]).count();
                      req.onsuccess=function(){resolve(req.result);};
                      req.onerror=function(){resolve(-1);};
                    });
                    stores.push({store:storeNames[i],count:count});
                  }
                  return {supported:true,action:action,db:dbName,
                    version:database.version,stores:stores};
                }
                if(storeNames.indexOf(storeName)<0)
                  return {supported:true,action:action,db:dbName,found:false,
                    error:'object store does not exist',stores:storeNames};
                var data=await new Promise(function(resolve,reject){
                  var tx=database.transaction(storeName,'readonly');
                  var os=tx.objectStore(storeName);
                  var valuesReq=os.getAll(null,$limit);
                  var keysReq=os.getAllKeys(null,$limit);
                  var countReq=os.count();
                  var done=0,out={};
                  function step(){if(++done===3)resolve(out);}
                  valuesReq.onsuccess=function(){out.values=valuesReq.result;step();};
                  keysReq.onsuccess=function(){out.keys=keysReq.result;step();};
                  countReq.onsuccess=function(){out.count=countReq.result;step();};
                  tx.onerror=function(){reject(tx.error);};
                });
                function ser(v){
                  try{
                    if(v===undefined)return {type:'undefined'};
                    if(v===null)return {type:'null',value:null};
                    if(typeof v==='object'){
                      var s=JSON.stringify(v);
                      return {type:Array.isArray(v)?'array':'object',
                        value:s===undefined?String(v):s.slice(0,2000),
                        truncated:!!s&&s.length>2000};
                    }
                    return {type:typeof v,value:String(v).slice(0,2000)};
                  }catch(e){return {type:typeof v,value:String(v).slice(0,200)};}
                }
                var records=[];
                for(var j=0;j<data.values.length;j++){
                  records.push({key:ser(data.keys[j]),value:ser(data.values[j])});
                }
                return {supported:true,action:action,db:dbName,store:storeName,
                  count:data.count,records:records};
              }finally{database.close();}
            })()
            """.trimIndent()
        )
        return jsonResult(result)
    }

    private fun permissionState(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val names = mutableListOf<String>()
        args.optJSONArray("names")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotBlank() }?.let { names += it }
            }
        }
        if (names.isEmpty()) {
            names += listOf(
                "geolocation", "notifications", "camera", "microphone",
                "clipboard-read", "clipboard-write", "persistent-storage",
                "midi", "push", "background-sync", "accelerometer",
                "gyroscope", "magnetometer", "ambient-light-sensor"
            )
        }
        if (names.size > 30 || names.any { !it.matches(Regex("[a-z0-9-]{1,40}")) }) {
            throw McpToolException("names must be at most 30 permission names")
        }
        val namesJson = JSONArray(names).toString()
        val web = jsJson(
            tabId, """
            (async function(){
              var names=$namesJson,out={};
              for(var i=0;i<names.length;i++){
                var n=names[i];
                if(!navigator.permissions||!navigator.permissions.query){
                  out[n]='unsupported';continue;}
                try{
                  var st=await navigator.permissions.query({name:n});
                  out[n]=st.state;
                }catch(e){out[n]='unsupported';}
              }
              return {web:out,
                notification:('Notification' in window)?Notification.permission:null,
                url:location.href.split('?')[0]};
            })()
            """.trimIndent()
        )
        val webView = awaitWebView(tabId)
        val androidPerms = JSONObject()
        if (webView != null) {
            val ctx = onMain { webView.context }
            val wanted = linkedMapOf(
                "camera" to android.Manifest.permission.CAMERA,
                "microphone" to android.Manifest.permission.RECORD_AUDIO,
                "locationFine" to android.Manifest.permission.ACCESS_FINE_LOCATION,
                "locationCoarse" to android.Manifest.permission.ACCESS_COARSE_LOCATION,
                "notifications" to android.Manifest.permission.POST_NOTIFICATIONS
            )
            for ((label, permission) in wanted) {
                val granted = runCatching {
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        ctx, permission
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                }.getOrNull()
                androidPerms.put(label, granted ?: JSONObject.NULL)
            }
        }
        return jsonResult(
            web.put("androidAppPermissions", androidPerms)
                .put(
                    "note", "Web states are granted|denied|prompt|unsupported " +
                        "per navigator.permissions; androidAppPermissions are " +
                        "Sky's own runtime grants."
                )
        )
    }

    private fun deviceInfo(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val webView = awaitWebView(tabId)
        val result = JSONObject()
        // Native battery + connection (no identifiers).
        if (webView != null) {
            val ctx = onMain { webView.context.applicationContext }
            val batteryIntent = runCatching {
                ctx.registerReceiver(
                    null,
                    android.content.IntentFilter(
                        android.content.Intent.ACTION_BATTERY_CHANGED
                    )
                )
            }.getOrNull()
            if (batteryIntent != null) {
                val level = batteryIntent.getIntExtra(
                    android.os.BatteryManager.EXTRA_LEVEL, -1
                )
                val scale = batteryIntent.getIntExtra(
                    android.os.BatteryManager.EXTRA_SCALE, -1
                )
                val status = batteryIntent.getIntExtra(
                    android.os.BatteryManager.EXTRA_STATUS, -1
                )
                val health = batteryIntent.getIntExtra(
                    android.os.BatteryManager.EXTRA_HEALTH, -1
                )
                result.put(
                    "battery", JSONObject()
                        .put(
                            "levelPercent",
                            if (level >= 0 && scale > 0) level * 100 / scale
                            else JSONObject.NULL
                        )
                        .put(
                            "charging",
                            status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                                status == android.os.BatteryManager.BATTERY_STATUS_FULL
                        )
                        .put(
                            "status", when (status) {
                                android.os.BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
                                android.os.BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
                                android.os.BatteryManager.BATTERY_STATUS_FULL -> "full"
                                android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
                                else -> "unknown"
                            }
                        )
                        .put(
                            "health", when (health) {
                                android.os.BatteryManager.BATTERY_HEALTH_GOOD -> "good"
                                android.os.BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
                                android.os.BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
                                android.os.BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
                                android.os.BatteryManager.BATTERY_HEALTH_COLD -> "cold"
                                else -> "unknown"
                            }
                        )
                        .put(
                            "temperatureC",
                            batteryIntent.getIntExtra(
                                android.os.BatteryManager.EXTRA_TEMPERATURE, -1
                            ).takeIf { it >= 0 }?.div(10.0) ?: JSONObject.NULL
                        )
                        .put(
                            "voltageMv",
                            batteryIntent.getIntExtra(
                                android.os.BatteryManager.EXTRA_VOLTAGE, -1
                            ).takeIf { it >= 0 } ?: JSONObject.NULL
                        )
                        .put(
                            "plugged", when (
                                batteryIntent.getIntExtra(
                                    android.os.BatteryManager.EXTRA_PLUGGED, 0
                                )
                            ) {
                                android.os.BatteryManager.BATTERY_PLUGGED_AC -> "ac"
                                android.os.BatteryManager.BATTERY_PLUGGED_USB -> "usb"
                                android.os.BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                                else -> "none"
                            }
                        )
                )
            }
            val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager
            val network = cm?.activeNetwork
            val caps = network?.let { cm.getNetworkCapabilities(it) }
            result.put(
                "connection", if (caps == null) JSONObject()
                    .put("online", false).put("type", JSONObject.NULL)
                else JSONObject()
                    .put("online", true)
                    .put(
                        "type", when {
                            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                            else -> "other"
                        }
                    )
                    .put(
                        "vpn",
                        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                    )
                    .put(
                        "metered",
                        !caps.hasCapability(
                            android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                        )
                    )
                    .put(
                        "validated",
                        caps.hasCapability(
                            android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
                        )
                    )
                    .put("downstreamKbps", caps.linkDownstreamBandwidthKbps)
                    .put("upstreamKbps", caps.linkUpstreamBandwidthKbps)
            )
            result.put(
                "device", JSONObject()
                    .put("manufacturer", android.os.Build.MANUFACTURER)
                    .put("model", android.os.Build.MODEL)
                    .put("androidVersion", android.os.Build.VERSION.RELEASE)
                    .put("sdkInt", android.os.Build.VERSION.SDK_INT)
            )
        }
        val web = runCatching {
            jsJson(
                tabId, """
                (function(){
                  var c=navigator.connection||null;
                  var b=null;
                  return {userAgent:navigator.userAgent,
                    platform:navigator.platform||null,
                    language:navigator.language||null,
                    languages:navigator.languages||null,
                    hardwareConcurrency:navigator.hardwareConcurrency||null,
                    deviceMemory:navigator.deviceMemory||null,
                    maxTouchPoints:navigator.maxTouchPoints||0,
                    online:navigator.onLine,
                    screen:{width:window.screen.width,height:window.screen.height,
                      availWidth:window.screen.availWidth,
                      availHeight:window.screen.availHeight,
                      colorDepth:window.screen.colorDepth},
                    viewport:{innerWidth:window.innerWidth,
                      innerHeight:window.innerHeight,
                      devicePixelRatio:window.devicePixelRatio},
                    navigatorConnection:c?{effectiveType:c.effectiveType||null,
                      downlinkMbps:c.downlink||null,rttMs:c.rtt||null,
                      saveData:!!c.saveData,type:c.type||null}:null};
                })()
                """.trimIndent()
            )
        }.getOrNull()
        result.put("web", web ?: JSONObject.NULL)
            .put("browserForeground", McpRegistry.activityResumed)
            .put(
                "note", "Battery/connection from Android APIs; web section " +
                    "from navigator (null when the tab WebView is not loaded). " +
                    "No serial/IMEI/Android ID is exposed."
            )
        return jsonResult(result)
    }

    @SuppressLint("ThreadConstraint")
    private fun printToPdf(args: JSONObject): JSONObject {
        // PrintDocumentAdapter.Layout/WriteResultCallback constructors
        // are package-private: an app cannot drive the WebView print
        // adapter to a file directly (compile-verified). So this
        // renders the page (capturePicture whole-page display list,
        // scroll-stitch fallback) into an android.graphics.pdf
        // .PdfDocument: a real PDF file, raster pages (text is not
        // selectable — stated in the result, never hidden).
        val tabId = resolveTabId(args)
        val webView = awaitWebView(tabId, 15_000)
            ?: throw McpToolException("Tab WebView is not loaded yet." + backgroundNote())
        val pageSize = args.optString("pageSize").ifBlank { "A4" }.uppercase()
        if (pageSize !in setOf("A4", "LETTER")) {
            throw McpToolException("pageSize must be A4 or Letter")
        }
        val landscape = args.optBoolean("landscape", false)
        // PDF points at 72dpi.
        var pageWidth = if (pageSize == "LETTER") 612 else 595
        var pageHeight = if (pageSize == "LETTER") 792 else 842
        if (landscape) {
            val tmp = pageWidth; pageWidth = pageHeight; pageHeight = tmp
        }
        val vm = viewModel()
        val title = vm.currentTabs.value.firstOrNull { it.id == tabId }?.title
            ?: "Sky_Page"
        val jobName = title.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .take(60).ifBlank { "Sky_Page" }
        val filename = McpCapture.sanitizeFilename(
            args.optString("filename").ifBlank { jobName }, "sky-page", ".pdf"
        )
        val file = java.io.File(downloadsDir(webView), filename)
        val dims = jsJson(
            tabId, """
            (function(){var d=document.documentElement,b=document.body;
            return {scrollHeight:Math.max(d?d.scrollHeight:0,b?b.scrollHeight:0),
              innerHeight:window.innerHeight,scrollY:window.scrollY};})()
            """.trimIndent()
        )
        val scrollHeight = dims.optInt("scrollHeight", 0)
        val innerHeight = dims.optInt("innerHeight", 0).coerceAtLeast(1)
        val origScrollY = dims.optInt("scrollY", 0)
        var method = "capturePicture"
        var truncated = false
        var source: Bitmap? = null
        run {
            val picture = onMain {
                runCatching { webView.onResume() }
                runCatching { webView.resumeTimers() }
                runCatching { forceLayout(webView) }
                @Suppress("DEPRECATION")
                runCatching { webView.capturePicture() }.getOrNull()
            }
            if (picture != null && picture.width > 0 && picture.height > 0) {
                val scale = minOf(1080f / picture.width, 1f)
                val bmp = createBitmap(
                    (picture.width * scale).toInt().coerceAtLeast(1),
                    (picture.height * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888
                )
                val canvas = Canvas(bmp)
                canvas.drawColor(android.graphics.Color.WHITE)
                canvas.scale(scale, scale)
                picture.draw(canvas)
                if (isBlank(bmp)) bmp.recycle() else source = bmp
            }
        }
        if (source == null) {
            method = "scroll-stitch"
            val stepCss = (innerHeight * 0.9).toInt().coerceAtLeast(1)
            val frames = mutableListOf<Pair<Int, Bitmap>>()
            try {
                var targetY = 0
                while (frames.size < 20) {
                    val pos = jsJson(
                        tabId,
                        "(function(){window.scrollTo(0,$targetY);" +
                            "return {scrollY:window.scrollY};})()"
                    )
                    Thread.sleep(300)
                    frames += pos.optInt("scrollY", targetY) to captureBitmap(
                        tabId, maxWidth = 1080, settleMs = 250,
                        restoreLayer = false
                    )
                    val maxScroll = (scrollHeight - innerHeight).coerceAtLeast(0)
                    if (targetY >= maxScroll) break
                    targetY = minOf(targetY + stepCss, maxScroll)
                }
                val first = frames.first().second
                val pxPerCss = first.height.toFloat() / innerHeight
                val coveredCss = frames.maxOf { it.first } + innerHeight
                if (coveredCss < scrollHeight) truncated = true
                val outHeight = (coveredCss * pxPerCss).toInt()
                    .coerceIn(first.height, 20_000)
                if ((coveredCss * pxPerCss).toInt() > 20_000) truncated = true
                val stitched = createBitmap(
                    first.width, outHeight, Bitmap.Config.ARGB_8888
                )
                val canvas = Canvas(stitched)
                canvas.drawColor(android.graphics.Color.WHITE)
                for ((scrollY, frame) in frames) {
                    canvas.drawBitmap(frame, 0f, scrollY * pxPerCss, null)
                }
                source = stitched
            } finally {
                frames.forEach { runCatching { it.second.recycle() } }
                restoreCaptureLayer(tabId)
                runCatching {
                    jsJson(tabId, "(function(){window.scrollTo(0,$origScrollY);return {};})()")
                }
            }
        }
        val bitmap = source ?: throw McpToolException(
            "print_to_pdf produced no page frame." + backgroundNote()
        )
        try {
            if (isBlank(bitmap)) {
                throw McpToolException(
                    "print_to_pdf page rendered blank." + backgroundNote()
                )
            }
            val scale = pageWidth.toFloat() / bitmap.width
            val scaledHeight = bitmap.height * scale
            var pageCount = kotlin.math.ceil(scaledHeight / pageHeight)
                .toInt().coerceAtLeast(1)
            if (pageCount > 100) {
                pageCount = 100
                truncated = true
            }
            val document = android.graphics.pdf.PdfDocument()
            try {
                for (pageIndex in 0 until pageCount) {
                    val pageInfo = android.graphics.pdf.PdfDocument.PageInfo
                        .Builder(pageWidth, pageHeight, pageIndex + 1).create()
                    val page = document.startPage(pageInfo)
                    page.canvas.drawColor(android.graphics.Color.WHITE)
                    page.canvas.save()
                    page.canvas.translate(0f, -pageIndex * pageHeight.toFloat())
                    page.canvas.scale(scale, scale)
                    page.canvas.drawBitmap(bitmap, 0f, 0f, null)
                    page.canvas.restore()
                    document.finishPage(page)
                }
                file.outputStream().use { out -> document.writeTo(out) }
            } finally {
                document.close()
            }
            val header = runCatching {
                file.inputStream().use { input ->
                    val buf = ByteArray(4)
                    val read = input.read(buf)
                    if (read == 4) String(buf, Charsets.US_ASCII) else ""
                }
            }.getOrDefault("")
            if (!file.exists() || file.length() == 0L || header != "%PDF") {
                throw McpToolException(
                    "print_to_pdf produced no valid PDF (size=${file.length()})."
                )
            }
            return jsonResult(
                JSONObject()
                    .put("filename", file.name).put("path", file.absolutePath)
                    .put("sizeBytes", file.length())
                    .put("pageCount", pageCount)
                    .put("pageSize", pageSize).put("landscape", landscape)
                    .put("method", method).put("truncated", truncated)
                    .put("browserForeground", McpRegistry.activityResumed)
                    .put(
                        "note", "PDF file rendered from the page capture " +
                            "(no print dialog); pages are raster images, " +
                            "text is not selectable. Background rendering " +
                            "is Experimental."
                    )
            )
        } finally {
            bitmap.recycle()
        }
    }

    /** Shared implicit-role / accessible-name JS for find_elements. */
    private fun roleNameJs(): String = """
        var implicit={A:'link',BUTTON:'button',IMG:'img',NAV:'navigation',
          MAIN:'main',HEADER:'banner',FOOTER:'contentinfo',FORM:'form',
          TABLE:'table',UL:'list',OL:'list',LI:'listitem',SELECT:'combobox',
          TEXTAREA:'textbox',H1:'heading',H2:'heading',H3:'heading',
          H4:'heading',H5:'heading',H6:'heading',P:'paragraph',
          ARTICLE:'article',SECTION:'region',ASIDE:'complementary',
          DIALOG:'dialog',IFRAME:'iframe',VIDEO:'video',AUDIO:'audio'};
        function roleOf(el){
          var r=el.getAttribute&&el.getAttribute('role');
          if(r)return r.toLowerCase();
          if(el.tagName==='INPUT'){
            var t=(el.type||'text').toLowerCase();
            if(t==='checkbox')return 'checkbox';
            if(t==='radio')return 'radio';
            if(t==='submit'||t==='button'||t==='reset')return 'button';
            if(t==='range')return 'slider';
            if(t==='hidden')return null;
            return 'textbox';}
          return implicit[el.tagName]||null;
        }
        function labelOf(el){
          var n=el.getAttribute&&el.getAttribute('aria-label');
          if(n&&n.trim())return n.trim();
          var lb=el.getAttribute&&el.getAttribute('aria-labelledby');
          if(lb){var parts=lb.split(/\s+/).map(function(id){
            var t=document.getElementById(id);
            return t?(t.textContent||'').trim():'';}).filter(Boolean);
            if(parts.length)return parts.join(' ');}
          if(el.id){
            var lab=document.querySelector('label[for="'+CSS.escape(el.id)+'"]');
            if(lab&&(lab.textContent||'').trim())
              return lab.textContent.trim();}
          var wrap=el.closest?el.closest('label'):null;
          if(wrap&&(wrap.textContent||'').trim())
            return wrap.textContent.trim();
          if(el.tagName==='IMG'&&el.alt)return el.alt.trim();
          if(el.placeholder)return String(el.placeholder).trim();
          if(el.title)return String(el.title).trim();
          return '';
        }
        function nameOf(el){
          var label=labelOf(el);
          if(label)return label;
          if(el.value&&['submit','button','reset'].indexOf(
              (el.type||'').toLowerCase())>=0)
            return String(el.value).trim();
          return (el.innerText||el.textContent||'').trim()
            .replace(/\s+/g,' ').slice(0,200);
        }
    """.trimIndent()

    private fun findElements(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val text = args.optString("text")
        val role = args.optString("role").lowercase()
        val label = args.optString("label")
        val selector = args.optString("selector")
        if (text.isBlank() && role.isBlank() && label.isBlank() &&
            selector.isBlank()
        ) {
            throw McpToolException("text, role, label, or selector is required")
        }
        val exact = args.optBoolean("exact", false)
        val limit = args.optInt("limit", 20).coerceIn(1, 50)
        val result = jsJson(
            tabId, """
            (function(){
            ${roleNameJs()}
            var wantText=${JSONObject.quote(text.lowercase())};
            var wantRole=${JSONObject.quote(role)};
            var wantLabel=${JSONObject.quote(label.lowercase())};
            var sel=${JSONObject.quote(selector)};
            var exact=$exact;
            function matches(haystack,needle){
              if(!needle)return true;
              var h=(haystack||'').trim().toLowerCase();
              return exact?h===needle:h.indexOf(needle)>=0;
            }
            var pool;
            if(sel){
              var scoped=document.querySelectorAll(sel);
              pool=[];
              scoped.forEach(function(root){
                pool.push(root);
                root.querySelectorAll('*').forEach(function(el){
                  pool.push(el);});
              });
            }else{
              pool=Array.from(document.querySelectorAll('*'));
            }
            var out=[],total=0,scanned=0;
            for(var i=0;i<pool.length&&scanned<5000;i++){
              var el=pool[i];scanned++;
              if(['SCRIPT','STYLE','NOSCRIPT','TEMPLATE']
                  .indexOf(el.tagName)>=0)continue;
              var elRole=roleOf(el);
              if(wantRole&&elRole!==wantRole)continue;
              var elLabel=labelOf(el);
              if(!matches(elLabel,wantLabel))continue;
              var elText=(el.innerText||el.textContent||'').trim()
                .replace(/\s+/g,' ');
              if(wantText&&!matches(elText,wantText)&&
                  !matches(nameOf(el),wantText))continue;
              // Text search prefers leaf-ish matches: skip ancestors
              // whose whole text merely contains a child's match when
              // the element has element children with the same text.
              // (E2E batch4: html/body/fixture div matched before the
              // actual button.)
              if(wantText&&el.children&&el.children.length){
                var childMatch=false;
                for(var ci=0;ci<el.children.length;ci++){
                  var ct=(el.children[ci].innerText||
                    el.children[ci].textContent||'').trim()
                    .replace(/\s+/g,' ');
                  if(matches(ct,wantText)){childMatch=true;break;}
                }
                if(childMatch)continue;
              }
              total++;
              if(out.length<$limit){
                var r=el.getBoundingClientRect();
                var style=null;try{style=getComputedStyle(el);}catch(e){}
                out.push({tag:el.tagName.toLowerCase(),
                  id:el.id||null,role:elRole,
                  label:elLabel.slice(0,200)||null,
                  name:nameOf(el).slice(0,200),
                  text:elText.slice(0,200),
                  href:el.href||null,
                  rect:{x:Math.round(r.x),y:Math.round(r.y),
                    width:Math.round(r.width),height:Math.round(r.height)},
                  visible:r.width>0&&r.height>0&&
                    (!style||(style.display!=='none'&&
                      style.visibility!=='hidden'))});
              }
            }
            return {count:total,elements:out,scanned:scanned,
              truncatedScan:pool.length>5000,
              url:location.href.split('?')[0]};
            })()
            """.trimIndent()
        )
        return jsonResult(result)
    }

    private fun assertTool(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val type = args.optString("type").lowercase()
        if (type !in setOf("text", "visible", "url")) {
            throw McpToolException("type must be text|visible|url")
        }
        val expected = args.optString("expected")
            .ifBlank { args.optString("text") }
        val selector = args.optString("selector")
        if (type != "visible" && expected.isBlank()) {
            throw McpToolException("expected is required for type=$type")
        }
        if (type == "visible" && selector.isBlank()) {
            throw McpToolException("selector is required for type=visible")
        }
        val exact = args.optBoolean("exact", false)
        val timeoutMs = args.optLong("timeoutMs", 5_000).coerceIn(0, 30_000)
        val script = when (type) {
            "text" -> """
                (function(){var want=${JSONObject.quote(expected)};
                var body=document.body?(document.body.innerText||
                  document.body.textContent||''):'';
                var title=document.title||'';
                var passed=$exact
                  ?(body.trim()===want||title.trim()===want)
                  :(body.toLowerCase().indexOf(want.toLowerCase())>=0||
                    title.toLowerCase().indexOf(want.toLowerCase())>=0);
                return {passed:passed,actual:title,
                  bodyPreview:body.trim().slice(0,300),
                  url:location.href};})()
            """.trimIndent()
            "visible" -> """
                (function(){var el=document.querySelector(
                  ${JSONObject.quote(selector)});
                if(!el)return {passed:false,actual:'element not found',
                  url:location.href};
                var r=el.getBoundingClientRect();
                var style=getComputedStyle(el);
                var visible=r.width>0&&r.height>0&&
                  style.display!=='none'&&style.visibility!=='hidden'&&
                  parseFloat(style.opacity||'1')>0;
                return {passed:visible,
                  actual:visible?'visible':'hidden',
                  rect:{x:Math.round(r.x),y:Math.round(r.y),
                    width:Math.round(r.width),height:Math.round(r.height)},
                  display:style.display,visibility:style.visibility,
                  text:(el.innerText||el.textContent||'').trim().slice(0,200),
                  url:location.href};})()
            """.trimIndent()
            else -> """
                (function(){var want=${JSONObject.quote(expected)};
                var url=location.href;
                var passed=$exact?url===want
                  :url.toLowerCase().indexOf(want.toLowerCase())>=0;
                return {passed:passed,actual:url,url:url};})()
            """.trimIndent()
        }
        val started = System.currentTimeMillis()
        var last = JSONObject()
        while (true) {
            last = jsJson(tabId, script)
            val elapsed = System.currentTimeMillis() - started
            if (last.optBoolean("passed") || elapsed >= timeoutMs) {
                return jsonResult(
                    last.put("type", type)
                        .put("expected", if (type == "visible") selector else expected)
                        .put("exact", exact)
                        .put("elapsedMs", elapsed)
                        .put(
                            "note", "passed=false is an assertion result, " +
                                "not a tool error."
                        )
                )
            }
            Thread.sleep(250)
        }
    }

    // ---- Batch 5 tools ----
    // Gates: trace/coverage/memory = read (resolveTabId scope/private);
    // throttle/offline/clear_all_data/profile import/export/tab_group/
    // reading_list mutations/share/voice/qr = evaluate_js opt-in
    // (config/data mutation or leaving the browser). Honest WebView
    // limits are stated in results/docs: no CDP tracing/coverage/CPU
    // throttling, passthrough bandwidth cannot be shaped.

    private fun tabProfileId(tabId: String): String {
        val vm = viewModel()
        return vm.currentTabs.value.firstOrNull { it.id == tabId }?.profileId
            ?: vm.normalTabs.value.firstOrNull { it.id == tabId }?.profileId
            ?: McpRegistry.tab(tabId)?.profileId
            ?: throw McpToolException("Tab not found: $tabId")
    }

    private fun appContext(): android.content.Context =
        McpRegistry.activity()?.applicationContext
            ?: McpRegistry.tabIds().firstNotNullOfOrNull {
                McpRegistry.tab(it)?.webView()?.context?.applicationContext
            }
            ?: throw McpToolException("Browser UI is not open; open Sky first.")

    private fun traceTool(args: JSONObject): JSONObject {
        val action = args.optString("action", "status").lowercase()
        val tabId = resolveTabId(args)
        return when (action) {
            "start" -> {
                val session = McpBatch5.traceStart(tabId)
                jsonResult(JSONObject().put("tabId", tabId).put("tracing", true)
                    .put("startedAtMs", session.startedAtMs)
                    .put("note", "Stop with action=stop to export Chrome Trace Event JSON."))
            }
            "status" -> {
                val session = McpBatch5.traceSession(tabId)
                jsonResult(JSONObject().put("tabId", tabId)
                    .put("tracing", session != null)
                    .put("startedAtMs", session?.startedAtMs ?: JSONObject.NULL)
                    .put("elapsedMs", session?.let {
                        System.currentTimeMillis() - it.startedAtMs
                    } ?: JSONObject.NULL))
            }
            "stop" -> {
                val session = McpBatch5.traceStop(tabId)
                    ?: throw McpToolException("No trace running for this tab; action=start first.")
                val endedAt = System.currentTimeMillis()
                val page = runCatching {
                    jsJson(tabId, """
                        (function(){var out=[];
                        try{performance.getEntries().slice(-500).forEach(function(e){
                          out.push({name:(e.name||e.entryType||'').split('?')[0].slice(0,300),
                            entryType:e.entryType||'',
                            originEpochMs:Math.round(performance.timeOrigin),
                            startTimeMs:Math.round(e.startTime||0),
                            durationMs:Math.round(e.duration||0),
                            initiatorType:e.initiatorType||'',
                            transferSize:e.transferSize||0});});}catch(err){}
                        return {entries:out};})()
                    """.trimIndent())
                }.getOrNull()
                val trace = McpBatch5.buildTraceJson(
                    session.startedAtMs, endedAt,
                    page?.optJSONArray("entries") ?: JSONArray(),
                    McpPageLog.networkEntries(tabId, 200),
                    // Console entries: reuse JSON form, rebuild minimal list.
                    emptyList()
                )
                val result = JSONObject().put("tabId", tabId).put("tracing", false)
                    .put("startedAtMs", session.startedAtMs)
                    .put("endedAtMs", endedAt)
                    .put("durationMs", endedAt - session.startedAtMs)
                    .put("eventCount", trace.getJSONArray("traceEvents").length())
                if (args.optBoolean("saveToFile", true)) {
                    val webView = awaitWebView(tabId)
                        ?: throw McpToolException("Tab WebView is not loaded." + backgroundNote())
                    val filename = McpBatch5.sanitizeFilename(
                        args.optString("filename"), "sky-trace", ".json"
                    )
                    val file = java.io.File(downloadsDir(webView), filename)
                    file.writeText(trace.toString())
                    result.put("filename", file.name).put("path", file.absolutePath)
                        .put("sizeBytes", file.length())
                }
                if (args.optBoolean("inline", false)) result.put("trace", trace)
                result.put("note", "Chrome Trace Event JSON (performance entries + " +
                    "network log). WebView has no CDP tracing; no renderer internals.")
                jsonResult(result)
            }
            else -> throw McpToolException("action must be start|stop|status")
        }
    }

    private fun coverageTool(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val result = jsJson(tabId, """
            (function(){
              var sheets=[],totalRules=0,usedRules=0,unused=[],inaccessible=0;
              function selectorUsed(sel){
                var clean=sel.replace(/::?[a-zA-Z-]+(\([^)]*\))?/g,'').trim();
                if(!clean)return true;
                return clean.split(',').some(function(part){
                  try{return !!document.querySelector(part.trim());}
                  catch(e){return true;}
                });
              }
              function walkRules(rules,sheet){
                for(var i=0;i<rules.length;i++){
                  var rule=rules[i];
                  // CSSStyleRule also exposes cssRules (nesting) in
                  // Chromium: selector rules must count first, or every
                  // style rule recurses into its empty nested list and
                  // coverage reports 0 rules (emulator e2e batch5).
                  if(!rule.selectorText&&rule.cssRules&&rule.cssRules.length){
                    walkRules(rule.cssRules,sheet);continue;}
                  if(!rule.selectorText)continue;
                  totalRules++;sheet.rules++;
                  if(selectorUsed(rule.selectorText)){usedRules++;sheet.used++;}
                  else if(unused.length<50)unused.push(rule.selectorText.slice(0,200));
                }
              }
              for(var i=0;i<document.styleSheets.length;i++){
                var sh=document.styleSheets[i];
                var sheet={href:(sh.href||'inline').split('?')[0].slice(0,300),
                  rules:0,used:0};
                try{walkRules(sh.cssRules,sheet);}
                catch(e){inaccessible++;sheet.inaccessible=true;}
                sheets.push(sheet);
              }
              var scripts=[],inlineBytes=0;
              document.querySelectorAll('script').forEach(function(s){
                if(s.src)scripts.push({src:s.src.split('?')[0].slice(0,300),
                  inline:false});
                else{inlineBytes+=(s.textContent||'').length;
                  scripts.push({src:null,inline:true,
                    bytes:(s.textContent||'').length});}
              });
              var res=performance.getEntriesByType('resource')
                .filter(function(r){return r.initiatorType==='script'||
                  r.initiatorType==='css'||r.initiatorType==='link';})
                .map(function(r){return {name:(r.name||'').split('?')[0].slice(0,300),
                  initiatorType:r.initiatorType,
                  transferSize:r.transferSize||0,
                  decodedBodySize:r.decodedBodySize||0};});
              return {url:location.href.split('?')[0],
                css:{styleSheets:sheets,totalRules:totalRules,usedRules:usedRules,
                  unusedRules:totalRules-usedRules,
                  usedPercent:totalRules?Math.round(1000*usedRules/totalRules)/10:null,
                  inaccessibleSheets:inaccessible,unusedSelectorsSample:unused},
                js:{scripts:scripts.slice(0,100),scriptCount:scripts.length,
                  inlineBytes:inlineBytes,resources:res.slice(0,100),
                  coverageAvailable:false},
                note:'CSS coverage = selector matches current DOM (dynamic/' +
                  'pseudo states approximated). JS line coverage needs V8/CDP, ' +
                  'unavailable in WebView; script inventory only, not estimated.'};
            })()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun memorySnapshot(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val page = jsJson(tabId, """
            (function(){var mem=null;
              if(performance.memory)mem={usedJSHeapSize:performance.memory.usedJSHeapSize,
                totalJSHeapSize:performance.memory.totalJSHeapSize,
                jsHeapSizeLimit:performance.memory.jsHeapSizeLimit};
              return {url:location.href.split('?')[0],jsHeap:mem,
                domNodes:document.getElementsByTagName('*').length,
                images:document.images.length,
                scripts:document.scripts.length,
                styleSheets:document.styleSheets.length};})()
        """.trimIndent())
        val context = appContext()
        val debugInfo = android.os.Debug.MemoryInfo()
        android.os.Debug.getMemoryInfo(debugInfo)
        val runtime = Runtime.getRuntime()
        val activityManager = context.getSystemService(
            android.content.Context.ACTIVITY_SERVICE
        ) as? android.app.ActivityManager
        val systemInfo = android.app.ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(systemInfo)
        return jsonResult(JSONObject()
            .put("tabId", tabId).put("page", page)
            .put("process", JSONObject()
                .put("totalPssKb", debugInfo.totalPss)
                .put("dalvikPssKb", debugInfo.dalvikPss)
                .put("nativePssKb", debugInfo.nativePss)
                .put("otherPssKb", debugInfo.otherPss)
                .put("javaHeapUsedBytes", runtime.totalMemory() - runtime.freeMemory())
                .put("javaHeapMaxBytes", runtime.maxMemory()))
            .put("system", JSONObject()
                .put("availableBytes", systemInfo.availMem)
                .put("totalBytes", systemInfo.totalMem)
                .put("lowMemory", systemInfo.lowMemory)
                .put("thresholdBytes", systemInfo.threshold))
            .put("note", "Summary snapshot only; WebView has no CDP heap " +
                "snapshot. jsHeap is null when performance.memory is unavailable."))
    }

    private fun cpuThrottle(args: JSONObject): JSONObject {
        requireInteractionOptIn("cpu_throttle")
        val tabId = resolveTabId(args)
        val profileId = tabProfileId(tabId)
        val action = args.optString("action").lowercase()
        if (action == "status") {
            return jsonResult(JSONObject().put("profileId", profileId)
                .put("cpuRate", McpOverrides.cpuRate(profileId)))
        }
        val clear = action == "clear" || args.optBoolean("clear", false)
        val rate = if (clear) 1.0 else args.optDouble("rate", 0.0)
        if (!clear && (rate < 1.0 || rate > 20.0)) {
            throw McpToolException("rate must be 1..20 (or clear=true)")
        }
        McpOverrides.setCpuRate(profileId, if (clear) null else rate)
        val applied = runCatching {
            jsJson(tabId, if (clear) McpOverrides.clearCpuThrottleScript()
                else McpOverrides.cpuThrottleScript(rate))
        }.getOrNull()
        return jsonResult(JSONObject().put("profileId", profileId)
            .put("cpuRate", McpOverrides.cpuRate(profileId))
            .put("appliedToTab", applied != null)
            .put("note", "JS timer/rAF throttle approximation, re-injected on " +
                "navigation, in-memory (cleared on MCP stop). Synchronous JS " +
                "speed unchanged; WebView has no CDP CPU throttling."))
    }

    private fun networkThrottle(args: JSONObject): JSONObject {
        requireInteractionOptIn("network_throttle")
        val tabId = resolveTabId(args)
        val profileId = tabProfileId(tabId)
        val action = args.optString("action").lowercase()
        if (action == "status") {
            return jsonResult(JSONObject().put("profileId", profileId)
                .put("latencyMs", McpOverrides.networkLatencyMs(profileId)))
        }
        val clear = action == "clear" || args.optBoolean("clear", false)
        val presetLatency = when (args.optString("preset").lowercase()) {
            "slow-3g", "slow3g" -> 400L
            "fast-3g", "fast3g" -> 150L
            "4g" -> 50L
            "gprs" -> 800L
            "" -> null
            else -> throw McpToolException("preset must be gprs|slow-3g|fast-3g|4g")
        }
        val latency = if (clear) 0L else
            if (args.has("latencyMs")) args.optLong("latencyMs")
            else presetLatency ?: throw McpToolException(
                "latencyMs or preset is required (or clear=true)"
            )
        if (latency < 0 || latency > 5_000) {
            throw McpToolException("latencyMs must be 0..5000")
        }
        McpOverrides.setNetworkLatency(profileId, if (clear) null else latency)
        val result = JSONObject().put("profileId", profileId)
            .put("latencyMs", McpOverrides.networkLatencyMs(profileId))
            .put("note", "Latency enforced at request start in " +
                "shouldInterceptRequest, in-memory (cleared on MCP stop). " +
                "Passthrough bandwidth cannot be shaped in WebView.")
        if (args.has("downloadKbps") || args.has("uploadKbps")) {
            result.put("bandwidthApplied", false)
                .put("bandwidthNote", "downloadKbps/uploadKbps are not " +
                    "enforced for passthrough requests; latency only.")
        }
        return jsonResult(result)
    }

    private fun offlineMode(args: JSONObject): JSONObject {
        requireInteractionOptIn("offline_mode")
        val tabId = resolveTabId(args)
        val profileId = tabProfileId(tabId)
        val action = args.optString("action").lowercase()
        if (action == "status" || (!args.has("enabled") && action.isBlank())) {
            return jsonResult(JSONObject().put("profileId", profileId)
                .put("offline", McpOverrides.isOffline(profileId)))
        }
        val enabled = when (action) {
            "on", "enable" -> true
            "off", "disable", "clear" -> false
            else -> args.optBoolean("enabled", false)
        }
        McpOverrides.setOffline(profileId, enabled)
        val applied = runCatching {
            jsJson(tabId, McpOverrides.offlineScript(enabled))
        }.getOrNull()
        return jsonResult(JSONObject().put("profileId", profileId)
            .put("offline", McpOverrides.isOffline(profileId))
            .put("navigatorOnLine", applied?.optBoolean("onLine") ?: JSONObject.NULL)
            .put("note", "http(s) requests fail locally with 503 (mock " +
                "intercept still serves). In-memory, cleared on MCP stop. " +
                "Service-worker fetches may bypass shouldInterceptRequest."))
    }

    private fun clearAllData(args: JSONObject): JSONObject {
        requireInteractionOptIn("clear_all_data")
        val profileId = dataProfileId()
        if (!args.optBoolean("confirm", false)) {
            throw McpToolException(
                "confirm=true is required: clear_all_data permanently deletes " +
                    "current-profile history, bookmarks, downloads, cookies, " +
                    "site storage, cache, shortcuts, blocked domains and tab groups."
            )
        }
        val vm = viewModel()
        val repo = vm.repository
        val counts = runBlocking {
            val history = repo.getHistory(profileId).first()
            val bookmarks = repo.getBookmarks(profileId).first()
            val downloads = repo.getDownloads(profileId).first()
            val shortcuts = repo.getCustomShortcuts(profileId).first()
            repo.clearHistoryForProfile(profileId)
            bookmarks.forEach { repo.deleteBookmark(it) }
            repo.deleteDownloadsForProfile(profileId)
            shortcuts.forEach { repo.deleteCustomShortcut(it.id) }
            repo.clearExceptionsForProfile(profileId)
            JSONObject()
                .put("history", history.size)
                .put("bookmarks", bookmarks.size)
                .put("downloads", downloads.size)
                .put("shortcuts", shortcuts.size)
        }
        val blocked = com.sky.browser.privacy.BlockedDomains.list(profileId)
        blocked.forEach {
            com.sky.browser.privacy.BlockedDomains.setBlocked(profileId, it, false)
        }
        counts.put("blockedDomains", blocked.size)
        val groups = McpBatch5.loadGroups(appContext(), profileId)
        McpBatch5.saveGroups(appContext(), profileId, emptyList())
        counts.put("tabGroups", groups.size)
        // Cookies + site storage + cache for the profile jar.
        val cookieLatch = CountDownLatch(1)
        onMain {
            runCatching {
                WebViewProfileManager.cookieManagerForCreating(appContext(), profileId)
                    .removeAllCookies { cookieLatch.countDown() }
            }.onFailure { cookieLatch.countDown() }
            runCatching { android.webkit.WebStorage.getInstance().deleteAllData() }
            McpRegistry.tabsForProfile(profileId).forEach { tab ->
                runCatching { tab.webView()?.clearCache(true) }
            }
        }
        cookieLatch.await(5, TimeUnit.SECONDS)
        onMain {
            runCatching { WebViewProfileManager.cookieManagerForCreating(appContext(), profileId).flush() }
        }
        var tabsClosed = 0
        if (args.optBoolean("includeTabs", false)) {
            val tabs = vm.normalTabs.value.filter { it.profileId == profileId }
            val activeId = vm.activeTabId.value
            tabs.filter { it.id != activeId }.forEach { tab ->
                onMain { vm.closeTab(tab.id) }
                tabsClosed++
            }
        }
        counts.put("tabsClosed", tabsClosed)
        return jsonResult(JSONObject().put("profileId", profileId)
            .put("cleared", counts)
            .put("note", "Current profile only. Cookies/site storage use the " +
                "profile jar (shared jar on old WebView versions). Tabs kept " +
                "unless includeTabs=true (active tab always kept)."))
    }

    private fun profileExportJson(profileId: String): JSONObject {
        val vm = viewModel()
        val profile = vm.profiles.value.firstOrNull { it.id == profileId }
            ?: throw McpToolException("Profile not found: $profileId")
        val repo = vm.repository
        val bookmarks = runBlocking { repo.getBookmarks(profileId).first() }
        val history = runBlocking { repo.getHistory(profileId).first() }
        val tabs = vm.normalTabs.value.filter { it.profileId == profileId }
        val shortcuts = runBlocking { repo.getCustomShortcuts(profileId).first() }
        return JSONObject()
            .put("format", "sky-profile-export")
            .put("version", 1)
            .put("exportedAtMs", System.currentTimeMillis())
            .put("profile", JSONObject()
                .put("displayName", profile.displayName)
                .put("iconName", profile.iconName)
                .put("colorHex", profile.colorHex)
                .put("fingerprintPreset", profile.fingerprintPreset)
                .put("customUserAgent", profile.customUserAgent)
                .put("adBlockEnabled", profile.adBlockEnabled)
                .put("blockThirdPartyCookies", profile.blockThirdPartyCookies)
                .put("backgroundPlayEnabled", profile.backgroundPlayEnabled)
                .put("webRtcProtectionEnabled", profile.webRtcProtectionEnabled)
                .put("antiFingerprintingEnabled", profile.antiFingerprintingEnabled)
                .put("authCompatExceptionsEnabled", profile.authCompatExceptionsEnabled)
                .put("hardwareNoiseEnabled", profile.hardwareNoiseEnabled)
                .put("forceTextSelectionEnabled", profile.forceTextSelectionEnabled)
                .put("proxyUrl", McpBatch5.redactProxyUrl(profile.proxyUrl)
                    ?: JSONObject.NULL))
            .put("bookmarks", JSONArray().also { arr ->
                bookmarks.take(1000).forEach { b ->
                    arr.put(JSONObject().put("title", b.title).put("url", b.url)
                        .put("folderName", b.folderName).put("createdAt", b.createdAt))
                }
            })
            .put("history", JSONArray().also { arr ->
                history.take(1000).forEach { h ->
                    arr.put(JSONObject().put("title", h.title).put("url", h.url)
                        .put("visitedAt", h.visitedAt))
                }
            })
            .put("tabs", JSONArray().also { arr ->
                tabs.take(200).forEach { t ->
                    arr.put(JSONObject().put("title", t.title).put("url", t.url)
                        .put("isDesktopMode", t.isDesktopMode))
                }
            })
            .put("shortcuts", JSONArray().also { arr ->
                shortcuts.take(200).forEach { s ->
                    arr.put(JSONObject().put("title", s.title).put("url", s.url))
                }
            })
            .put("blockedDomains", JSONArray(
                com.sky.browser.privacy.BlockedDomains.list(profileId).sorted()
            ))
            .put("cookiesIncluded", false)
            .put("note", "Cookies, fingerprint seed, device-auth lock and " +
                "proxy credentials are never exported.")
    }

    private fun exportProfile(args: JSONObject): JSONObject {
        requireInteractionOptIn("export_profile")
        val profileId = dataProfileId()
        val export = profileExportJson(profileId)
        val result = JSONObject().put("profileId", profileId)
            .put("bookmarks", export.getJSONArray("bookmarks").length())
            .put("history", export.getJSONArray("history").length())
            .put("tabs", export.getJSONArray("tabs").length())
            .put("shortcuts", export.getJSONArray("shortcuts").length())
            .put("cookiesIncluded", false)
        if (args.optBoolean("saveToFile", true)) {
            val tabId = resolveTabId(JSONObject())
            val webView = awaitWebView(tabId)
                ?: throw McpToolException("Tab WebView is not loaded." + backgroundNote())
            val filename = McpBatch5.sanitizeFilename(
                args.optString("filename"), "sky-profile-export", ".json"
            )
            val file = java.io.File(downloadsDir(webView), filename)
            file.writeText(export.toString(2))
            result.put("filename", file.name).put("path", file.absolutePath)
                .put("sizeBytes", file.length())
        }
        if (args.optBoolean("inline", false)) {
            if (export.toString().length > 1_000_000) {
                throw McpToolException("Export too large for inline; use saveToFile.")
            }
            result.put("export", export)
        }
        return jsonResult(result)
    }

    private fun importProfile(args: JSONObject): JSONObject {
        requireInteractionOptIn("import_profile")
        dataProfileId() // scope/lock/private gate; import creates a NEW profile
        val raw: JSONObject = when {
            args.optJSONObject("data") != null -> args.getJSONObject("data")
            args.optString("data").isNotBlank() -> runCatching {
                JSONObject(args.optString("data"))
            }.getOrElse { throw McpToolException("data is not valid JSON") }
            args.optString("filename").isNotBlank() -> {
                val tabId = resolveTabId(JSONObject())
                val webView = awaitWebView(tabId)
                    ?: throw McpToolException("Tab WebView is not loaded." + backgroundNote())
                val name = McpBatch5.sanitizeFilename(
                    args.optString("filename"), "sky-profile-export", ".json"
                )
                val file = java.io.File(downloadsDir(webView), name)
                if (!file.exists()) throw McpToolException("Import file not found: $name")
                if (file.length() > 5_000_000) {
                    throw McpToolException("Import file too large (cap 5MB).")
                }
                runCatching { JSONObject(file.readText()) }
                    .getOrElse { throw McpToolException("Import file is not valid JSON") }
            }
            else -> throw McpToolException("data (object/JSON string) or filename is required")
        }
        if (raw.optString("format") != "sky-profile-export") {
            throw McpToolException("Not a sky-profile-export file (format field mismatch).")
        }
        val p = raw.optJSONObject("profile") ?: JSONObject()
        val vm = viewModel()
        val repo = vm.repository
        fun httpUrl(url: String): Boolean =
            url.startsWith("https://") || url.startsWith("http://")
        val created = runBlocking {
            repo.createProfile(
                displayName = p.optString("displayName", "Imported").take(80)
                    .ifBlank { "Imported" },
                iconName = p.optString("iconName", "person"),
                colorHex = p.optString("colorHex", "#3B82F6"),
                fingerprintPreset = p.optString("fingerprintPreset", "DEFAULT"),
                customUserAgent = p.optString("customUserAgent"),
                adBlockEnabled = p.optBoolean("adBlockEnabled", true),
                blockThirdPartyCookies = p.optBoolean("blockThirdPartyCookies", true),
                backgroundPlayEnabled = p.optBoolean("backgroundPlayEnabled", true),
                webRtcProtectionEnabled = p.optBoolean("webRtcProtectionEnabled", true),
                antiFingerprintingEnabled = p.optBoolean("antiFingerprintingEnabled", true),
                authCompatExceptionsEnabled = p.optBoolean("authCompatExceptionsEnabled", true),
                hardwareNoiseEnabled = p.optBoolean("hardwareNoiseEnabled", false),
                forceTextSelectionEnabled = p.optBoolean("forceTextSelectionEnabled", false),
                proxyUrl = p.optString("proxyUrl"),
                requireDeviceAuth = false
            )
        }
        var bookmarksAdded = 0
        var historyAdded = 0
        var tabsAdded = 0
        var shortcutsAdded = 0
        var skipped = 0
        runBlocking {
            val bookmarkArr = raw.optJSONArray("bookmarks") ?: JSONArray()
            val toImport = mutableListOf<com.sky.browser.data.model.Bookmark>()
            for (i in 0 until minOf(bookmarkArr.length(), 1000)) {
                val b = bookmarkArr.optJSONObject(i) ?: continue
                val url = b.optString("url")
                if (!httpUrl(url)) { skipped++; continue }
                toImport += com.sky.browser.data.model.Bookmark(
                    profileId = created.id,
                    folderName = b.optString("folderName", "Mobile Bookmarks")
                        .ifBlank { "Mobile Bookmarks" },
                    title = b.optString("title", url).ifBlank { url },
                    url = url
                )
            }
            bookmarksAdded = repo.importBookmarks(toImport)
            val historyArr = raw.optJSONArray("history") ?: JSONArray()
            for (i in 0 until minOf(historyArr.length(), 1000)) {
                val h = historyArr.optJSONObject(i) ?: continue
                val url = h.optString("url")
                if (!httpUrl(url)) { skipped++; continue }
                repo.recordHistory(created.id, h.optString("title", url), url, false)
                historyAdded++
            }
            val tabArr = raw.optJSONArray("tabs") ?: JSONArray()
            for (i in 0 until minOf(tabArr.length(), 200)) {
                val t = tabArr.optJSONObject(i) ?: continue
                val url = t.optString("url")
                if (url.isNotBlank() && !httpUrl(url)) { skipped++; continue }
                repo.saveTab(com.sky.browser.data.model.BrowserTab(
                    id = java.util.UUID.randomUUID().toString(),
                    profileId = created.id,
                    url = url,
                    title = t.optString("title", "New Tab").ifBlank { "New Tab" },
                    isDesktopMode = t.optBoolean("isDesktopMode", false)
                ))
                tabsAdded++
            }
            val shortcutArr = raw.optJSONArray("shortcuts") ?: JSONArray()
            for (i in 0 until minOf(shortcutArr.length(), 200)) {
                val s = shortcutArr.optJSONObject(i) ?: continue
                val url = s.optString("url")
                if (!httpUrl(url)) { skipped++; continue }
                repo.saveCustomShortcut(created.id, s.optString("title", url), url)
                shortcutsAdded++
            }
        }
        val blockedArr = raw.optJSONArray("blockedDomains") ?: JSONArray()
        var blockedAdded = 0
        for (i in 0 until minOf(blockedArr.length(), 200)) {
            val domain = com.sky.browser.privacy.BlockedDomains
                .normalize(blockedArr.optString(i)) ?: continue
            com.sky.browser.privacy.BlockedDomains.setBlocked(created.id, domain, true)
            blockedAdded++
        }
        return jsonResult(JSONObject()
            .put("profileId", created.id)
            .put("displayName", created.displayName)
            .put("bookmarksAdded", bookmarksAdded)
            .put("historyAdded", historyAdded)
            .put("tabsAdded", tabsAdded)
            .put("shortcutsAdded", shortcutsAdded)
            .put("blockedDomainsAdded", blockedAdded)
            .put("skipped", skipped)
            .put("note", "Imported as a NEW profile; current profile untouched. " +
                "Cookies/lock/proxy credentials are not imported."))
    }

    private fun exportProfileBundle(args: JSONObject): JSONObject {
        requireInteractionOptIn("export_profile_bundle")
        requireCookiesOptIn()
        val password = args.optString("password")
        if (password.length < com.sky.browser.data.ProfileBundle.MIN_PASSWORD_LENGTH) {
            throw McpToolException("password must be at least 8 characters")
        }
        val profileId = dataProfileId() // scope/lock/private gate, current profile only
        val tabId = resolveTabId(JSONObject())
        val webView = awaitWebView(tabId)
            ?: throw McpToolException("Tab WebView is not loaded." + backgroundNote())
        val bytes = runBlocking {
            viewModel().exportProfileBundleBytes(profileId, password.toCharArray())
        }
        val filename = McpBatch5.sanitizeFilename(
            args.optString("filename"), "sky-profile", ".skyprofile.zip"
        )
        val file = java.io.File(downloadsDir(webView), filename)
        file.writeBytes(bytes)
        return jsonResult(JSONObject()
            .put("profileId", profileId)
            .put("filename", file.name)
            .put("path", file.absolutePath)
            .put("sizeBytes", file.length())
            .put("cookiesIncluded", true)
            .put("note", "Password-encrypted Sky bundle (AES-256-GCM, PBKDF2). " +
                "Cookies are name=value per host; Android does not expose " +
                "domain/path/expiry/HttpOnly/SameSite attributes."))
    }

    private fun importProfileBundle(args: JSONObject): JSONObject {
        requireInteractionOptIn("import_profile_bundle")
        requireCookiesOptIn()
        val password = args.optString("password")
        if (password.isEmpty()) throw McpToolException("password is required")
        dataProfileId() // scope/lock/private gate; import creates a NEW profile
        val tabId = resolveTabId(JSONObject())
        val webView = awaitWebView(tabId)
            ?: throw McpToolException("Tab WebView is not loaded." + backgroundNote())
        val requested = args.optString("filename")
        val filename = McpBatch5.sanitizeFilename(
            requested, "sky-profile",
            if (requested.endsWith(".skyprofiles.zip")) ".skyprofiles.zip"
            else ".skyprofile.zip"
        )
        val file = java.io.File(downloadsDir(webView), filename)
        if (!file.exists()) throw McpToolException("Bundle file not found: $filename")
        if (file.length() > 25_000_000) {
            throw McpToolException("Bundle file too large (cap 25MB).")
        }
        val bytes = file.readBytes()
        val results = try {
            runBlocking {
                val vm = viewModel()
                val entries = vm.peekImportEntries(bytes, password.toCharArray())
                val names = args.optJSONArray("profileNames")?.let { arr ->
                    (0 until arr.length()).map { arr.optString(it) }.toSet()
                }
                val indexArgs = args.optJSONArray("profileIndices")?.let { arr ->
                    (0 until arr.length()).map { arr.optInt(it) }.toSet()
                }
                val indices = entries.filter { entry ->
                    (names == null || entry.displayName in names) &&
                        (indexArgs == null || entry.index in indexArgs)
                }.map { it.index }.toSet()
                if (indices.isEmpty()) {
                    throw McpToolException("No archive profiles selected")
                }
                vm.importArchiveEntries(
                    bytes, password.toCharArray(), indices,
                    overwrite = args.optBoolean("overwrite", false)
                )
            }
        } catch (e: com.sky.browser.data.ProfileBundle.BundleException) {
            throw McpToolException(e.message ?: "Bundle import failed")
        }
        val first = results.first()
        return jsonResult(JSONObject()
            .put("profileId", first.profileId)
            .put("displayName", first.displayName)
            .put("profilesImported", results.size)
            .put("imported", JSONArray().apply {
                results.forEach { r ->
                    put(JSONObject().put("profileId", r.profileId)
                        .put("displayName", r.displayName)
                        .put("bookmarksAdded", r.bookmarks)
                        .put("historyAdded", r.history)
                        .put("tabsAdded", r.tabs)
                        .put("shortcutsAdded", r.shortcuts)
                        .put("cookiesRestored", r.cookiesRestored))
                }
            })
            .put("bookmarksAdded", results.sumOf { it.bookmarks })
            .put("historyAdded", results.sumOf { it.history })
            .put("tabsAdded", results.sumOf { it.tabs })
            .put("shortcutsAdded", results.sumOf { it.shortcuts })
            .put("cookiesRestored", results.sumOf { it.cookiesRestored })
            .put("note", "Cookies restored host-only Path=/ with synthesized " +
                "1-year expiry; attributes not exposed by Android were not " +
                "restored. Profiles start unlocked."))
    }

    private fun tabGroup(args: JSONObject): JSONObject {
        requireInteractionOptIn("tab_group")
        val profileId = dataProfileId()
        val vm = viewModel()
        val context = appContext()
        val liveTabs = vm.normalTabs.value.filter { it.profileId == profileId }
        val liveIds = liveTabs.map { it.id }.toSet()
        var groups = McpBatch5.pruneGroups(
            McpBatch5.loadGroups(context, profileId), liveIds
        )
        val action = args.optString("action", "list").lowercase()
        fun groupsJson(): JSONArray = JSONArray().also { arr ->
            groups.forEach { g ->
                arr.put(g.toJson().put("tabs", JSONArray().also { tabs ->
                    g.tabIds.forEach { id ->
                        liveTabs.firstOrNull { it.id == id }?.let { tab ->
                            tabs.put(JSONObject().put("tabId", tab.id)
                                .put("title", tab.title)
                                .put("domain", McpLog.domainOf(tab.url)
                                    ?: JSONObject.NULL))
                        }
                    }
                }))
            }
        }
        fun findGroup(): McpBatch5.TabGroup {
            val id = args.optString("groupId").ifBlank { args.optString("id") }
            val name = args.optString("name")
            return groups.firstOrNull { it.id == id }
                ?: groups.firstOrNull { name.isNotBlank() && it.name == name }
                ?: throw McpToolException("Tab group not found (groupId or name).")
        }
        fun requestedTabIds(): List<String> {
            val ids = mutableListOf<String>()
            args.optJSONArray("tabIds")?.let { arr ->
                for (i in 0 until arr.length()) ids += arr.optString(i)
            }
            args.optString("tabId").takeIf { it.isNotBlank() }?.let { ids += it }
            val valid = ids.filter { it in liveIds }.distinct()
            if (valid.size != ids.distinct().size) {
                throw McpToolException("tabIds must be open tabs in the current profile.")
            }
            return valid
        }
        when (action) {
            "list" -> Unit
            "create" -> {
                if (groups.size >= McpBatch5.MAX_GROUPS_PER_PROFILE) {
                    throw McpToolException("At most ${McpBatch5.MAX_GROUPS_PER_PROFILE} groups per profile.")
                }
                val group = McpBatch5.newGroup(
                    args.optString("name", "Group"),
                    args.optString("color", "blue"),
                    requestedTabIds()
                )
                groups = groups + group
            }
            "add" -> {
                val group = findGroup()
                val add = requestedTabIds()
                if (add.isEmpty()) throw McpToolException("tabId/tabIds is required")
                groups = groups.map {
                    if (it.id == group.id) it.copy(tabIds = (it.tabIds + add).distinct())
                    else it.copy(tabIds = it.tabIds - add.toSet())
                }
            }
            "remove" -> {
                val group = findGroup()
                val remove = requestedTabIds().toSet()
                if (remove.isEmpty()) throw McpToolException("tabId/tabIds is required")
                groups = groups.map {
                    if (it.id == group.id) it.copy(tabIds = it.tabIds - remove) else it
                }
            }
            "rename" -> {
                val group = findGroup()
                val newName = args.optString("newName")
                    .ifBlank { args.optString("renameTo") }
                if (newName.isBlank()) throw McpToolException("newName is required")
                groups = groups.map {
                    if (it.id == group.id) it.copy(name = newName.take(80)) else it
                }
            }
            "delete" -> {
                val group = findGroup()
                groups = groups.filterNot { it.id == group.id }
            }
            "activate" -> {
                val group = findGroup()
                val first = group.tabIds.firstOrNull()
                    ?: throw McpToolException("Tab group is empty.")
                onMain { vm.selectTab(first, autoDismiss = false) }
                McpBatch5.saveGroups(context, profileId, groups)
                return jsonResult(JSONObject().put("profileId", profileId)
                    .put("action", action).put("activeTabId", first)
                    .put("groups", groupsJson()))
            }
            else -> throw McpToolException(
                "action must be list|create|add|remove|rename|delete|activate"
            )
        }
        McpBatch5.saveGroups(context, profileId, groups)
        return jsonResult(JSONObject().put("profileId", profileId)
            .put("action", action).put("groups", groupsJson())
            .put("note", "Groups are MCP-managed metadata persisted per " +
                "profile (no native tab-group UI yet); dead tab ids pruned."))
    }

    private fun readingList(args: JSONObject): JSONObject {
        val profileId = dataProfileId()
        val vm = viewModel()
        val repo = vm.repository
        val action = args.optString("action", "list").lowercase()
        fun items() = runBlocking {
            repo.getBookmarks(profileId).first()
                .filter { it.folderName == "Reading List" }
        }
        return when (action) {
            "list" -> {
                val list = items()
                jsonResult(JSONObject().put("profileId", profileId)
                    .put("matched", list.size)
                    .put("items", JSONArray().also { arr ->
                        list.take(200).forEach { b ->
                            arr.put(JSONObject().put("id", b.id)
                                .put("title", b.title).put("url", b.url)
                                .put("createdAt", b.createdAt))
                        }
                    }))
            }
            "add" -> {
                requireInteractionOptIn("reading_list")
                val tab = vm.currentTabs.value
                    .firstOrNull { it.id == vm.activeTabId.value }
                val url = args.optString("url").ifBlank { tab?.url ?: "" }
                if (url.isBlank()) throw McpToolException("url is required (no active tab URL)")
                requireCookieUrl(url)
                val title = args.optString("title")
                    .ifBlank { tab?.takeIf { it.url == url }?.title ?: url }
                val bookmark = runBlocking {
                    repo.addBookmark(profileId, title, url, "Reading List")
                    val existing = repo.getBookmarks(profileId).first()
                        .firstOrNull { it.url == url }
                    // addBookmark dedupes across folders; move an existing
                    // bookmark into Reading List instead of duplicating.
                    if (existing != null && existing.folderName != "Reading List") {
                        repo.updateBookmark(existing.copy(folderName = "Reading List"))
                        repo.getBookmarks(profileId).first()
                            .firstOrNull { it.id == existing.id }
                    } else existing
                } ?: throw McpToolException("Reading list item was not persisted.")
                jsonResult(JSONObject().put("added", true).put("id", bookmark.id)
                    .put("profileId", profileId).put("url", bookmark.url)
                    .put("title", bookmark.title).put("folderName", bookmark.folderName))
            }
            "remove" -> {
                requireInteractionOptIn("reading_list")
                val id = args.optLong("id", -1)
                val url = args.optString("url")
                val item = items().firstOrNull {
                    (id > 0 && it.id == id) || (url.isNotBlank() && it.url == url)
                } ?: throw McpToolException("Reading list item not found (id or url).")
                runBlocking { repo.deleteBookmark(item) }
                jsonResult(JSONObject().put("removed", true).put("id", item.id))
            }
            "open" -> {
                requireInteractionOptIn("reading_list")
                val id = args.optLong("id", -1)
                val url = args.optString("url")
                val item = items().firstOrNull {
                    (id > 0 && it.id == id) || (url.isNotBlank() && it.url == url)
                } ?: throw McpToolException("Reading list item not found (id or url).")
                val opened = openTab(JSONObject().put("url", item.url))
                val text = opened.getJSONArray("content").getJSONObject(0).getString("text")
                jsonResult(JSONObject(text).put("readingListId", item.id))
            }
            else -> throw McpToolException("action must be list|add|remove|open")
        }
    }

    private fun sharePage(args: JSONObject): JSONObject {
        requireInteractionOptIn("share_page")
        if (!McpRegistry.activityResumed) {
            // Background activity launch is deferred/blocked by Android:
            // startActivity returns but no chooser appears (emulator
            // e2e batch5: top stayed launcher). Refuse honestly.
            throw McpToolException(
                "share_page needs Sky in the foreground for the system " +
                    "share chooser; bring it to the foreground and retry."
            )
        }
        val tabId = resolveTabId(args)
        val vm = viewModel()
        val tab = vm.currentTabs.value.firstOrNull { it.id == tabId }
        val url = args.optString("url").ifBlank { tab?.url ?: "" }
        if (url.isBlank() || url == "about:blank") {
            throw McpToolException("url is required (tab has no shareable URL)")
        }
        requireCookieUrl(url)
        val title = args.optString("title").ifBlank { tab?.title ?: "" }
        val text = args.optString("text").ifBlank { url }
        val context = appContext()
        onMain {
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/plain"
                if (title.isNotBlank()) {
                    putExtra(android.content.Intent.EXTRA_SUBJECT, title)
                }
                putExtra(android.content.Intent.EXTRA_TEXT, text)
            }
            val chooser = android.content.Intent.createChooser(intent, "Share page")
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        }
        return jsonResult(JSONObject().put("chooserOpened", true)
            .put("domain", McpLog.domainOf(url))
            .put("browserForeground", McpRegistry.activityResumed)
            .put("note", "System share chooser opened; the user picks the target app."))
    }

    private fun voiceSearch(args: JSONObject): JSONObject {
        requireInteractionOptIn("voice_search")
        val action = args.optString("action", "start").lowercase()
        val context = appContext()
        val available = android.speech.SpeechRecognizer
            .isRecognitionAvailable(context)
        val micGranted = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (action == "status") {
            return jsonResult(JSONObject()
                .put("recognitionAvailable", available)
                .put("microphoneGranted", micGranted)
                .put("browserForeground", McpRegistry.activityResumed)
                .put("note", "start opens the system speech recognizer; " +
                    "Sky must be foreground and the user speaks."))
        }
        if (action != "start") throw McpToolException("action must be start|status")
        if (!available) {
            throw McpToolException(
                "Speech recognition is not available on this device " +
                    "(no recognition service)."
            )
        }
        if (!McpRegistry.activityResumed) {
            throw McpToolException(
                "voice_search needs Sky in the foreground for the system " +
                    "recognizer UI; bring it to the foreground and retry."
            )
        }
        val activity = McpRegistry.activity() as? com.sky.browser.MainActivity
            ?: throw McpToolException("Browser UI is not open; open Sky first.")
        if (McpRegistry.voiceCallback != null) {
            throw McpToolException("A voice_search is already in progress.")
        }
        // Mic permission first (system dialog), then recognizer UI.
        val permissionLatch = CountDownLatch(1)
        var granted = micGranted
        onMain {
            activity.requestWebPermissions(
                listOf(android.Manifest.permission.RECORD_AUDIO)
            ) { result ->
                granted = result.isNotEmpty()
                permissionLatch.countDown()
            }
        }
        if (!permissionLatch.await(30, TimeUnit.SECONDS) || !granted) {
            throw McpToolException("Microphone permission was not granted.")
        }
        val latch = CountDownLatch(1)
        var transcript: String? = null
        var error: String? = null
        McpRegistry.voiceCallback = { text, err ->
            transcript = text; error = err; latch.countDown()
        }
        val launched = onMain {
            activity.launchVoiceSearch(
                args.optString("language").ifBlank { null },
                args.optString("prompt").ifBlank { null }
            )
        }
        if (!launched) {
            McpRegistry.voiceCallback = null
            throw McpToolException("Could not launch the system speech recognizer.")
        }
        val timeoutMs = args.optLong("timeoutMs", 60_000).coerceIn(5_000, 120_000)
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            McpRegistry.voiceCallback = null
            throw McpToolException("voice_search timed out waiting for speech.")
        }
        val query = transcript?.trim().orEmpty()
        if (query.isBlank()) {
            throw McpToolException("Voice search failed: ${error ?: "no transcript"}")
        }
        val result = JSONObject().put("transcript", query)
        if (args.optBoolean("navigate", true)) {
            val nav = navigate(JSONObject().put("url", query))
            val text = nav.getJSONArray("content").getJSONObject(0).getString("text")
            result.put("navigation", JSONObject(text))
        }
        return jsonResult(result)
    }

    private fun qrScan(args: JSONObject): JSONObject {
        requireInteractionOptIn("qr_scan")
        val source = args.optString("source", "page").lowercase()
        val context = appContext()
        fun decoded(bitmap: Bitmap, origin: String): JSONObject {
            val result = McpBatch5.decodeQr(bitmap)
            return JSONObject().put("found", result != null)
                .put("source", origin)
                .put("text", result?.text ?: JSONObject.NULL)
                .put("format", result?.format ?: JSONObject.NULL)
                .put("note", if (result == null) {
                    "No QR/barcode found in the image."
                } else {
                    "Decoded locally with ZXing; nothing uploaded."
                })
        }
        return when (source) {
            "status" -> jsonResult(JSONObject()
                .put("cameraGranted", androidx.core.content.ContextCompat
                    .checkSelfPermission(context, android.Manifest.permission.CAMERA) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED)
                .put("browserForeground", McpRegistry.activityResumed)
                .put("sources", JSONArray(listOf("page", "image", "camera", "status")))
                .put("note", "page = decode from current tab capture; " +
                    "image = imageBase64; camera = system camera photo " +
                    "(foreground, user captures)."))
            "image" -> {
                val b64 = args.optString("imageBase64")
                    .ifBlank { args.optString("data") }
                if (b64.isBlank()) throw McpToolException("imageBase64 is required")
                if (b64.length > 8_000_000) {
                    throw McpToolException("imageBase64 too large (cap ~6MB image).")
                }
                val bytes = runCatching {
                    Base64.decode(b64.substringAfter("base64,", b64), Base64.DEFAULT)
                }.getOrElse { throw McpToolException("imageBase64 is not valid base64") }
                val bitmap = android.graphics.BitmapFactory
                    .decodeByteArray(bytes, 0, bytes.size)
                    ?: throw McpToolException("imageBase64 is not a decodable image")
                jsonResult(decoded(bitmap, "image"))
            }
            "page" -> {
                val tabId = resolveTabId(args)
                val bitmap = captureBitmap(tabId, maxWidth = 1440)
                try {
                    jsonResult(decoded(bitmap, "page")
                        .put("browserForeground", McpRegistry.activityResumed)
                        .put("blank", isBlank(bitmap)))
                } finally {
                    bitmap.recycle()
                }
            }
            "camera" -> {
                if (!McpRegistry.activityResumed) {
                    throw McpToolException(
                        "qr_scan camera needs Sky in the foreground; " +
                            "bring it to the foreground and retry."
                    )
                }
                val activity = McpRegistry.activity() as? com.sky.browser.MainActivity
                    ?: throw McpToolException("Browser UI is not open; open Sky first.")
                if (McpRegistry.qrCallback != null) {
                    throw McpToolException("A qr_scan camera capture is already in progress.")
                }
                val permissionLatch = CountDownLatch(1)
                var granted = androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.CAMERA
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                onMain {
                    activity.requestWebPermissions(
                        listOf(android.Manifest.permission.CAMERA)
                    ) { result ->
                        granted = result.isNotEmpty()
                        permissionLatch.countDown()
                    }
                }
                if (!permissionLatch.await(30, TimeUnit.SECONDS) || !granted) {
                    throw McpToolException("Camera permission was not granted.")
                }
                val latch = CountDownLatch(1)
                var bitmap: Bitmap? = null
                var error: String? = null
                McpRegistry.qrCallback = { bmp, err ->
                    bitmap = bmp; error = err; latch.countDown()
                }
                val launched = onMain { activity.launchQrCamera() }
                if (!launched) {
                    McpRegistry.qrCallback = null
                    throw McpToolException("Could not launch the system camera.")
                }
                val timeoutMs = args.optLong("timeoutMs", 120_000)
                    .coerceIn(5_000, 300_000)
                if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                    McpRegistry.qrCallback = null
                    throw McpToolException("qr_scan camera timed out waiting for a photo.")
                }
                val captured = bitmap
                    ?: throw McpToolException("QR camera failed: ${error ?: "no photo"}")
                // Downscale huge photos for decode speed/memory.
                val scaled = if (maxOf(captured.width, captured.height) > 2048) {
                    val scale = 2048f / maxOf(captured.width, captured.height)
                    Bitmap.createScaledBitmap(
                        captured,
                        (captured.width * scale).toInt().coerceAtLeast(1),
                        (captured.height * scale).toInt().coerceAtLeast(1),
                        true
                    )
                } else captured
                jsonResult(decoded(scaled, "camera"))
            }
            else -> throw McpToolException("source must be page|image|camera|status")
        }
    }


    // ---- Batch 6 tools ----

    private fun extractLinks(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val limit = args.optInt("limit", 100).coerceIn(1, 500)
        val contains = args.optString("contains").lowercase()
        val unique = args.optBoolean("unique", false)
        val result = jsJson(tabId, """
            (function(){var needle=${JSONObject.quote(contains)};
            var seen={},out=[],total=0;
            var els=document.querySelectorAll('a[href]');
            for(var i=0;i<els.length;i++){var el=els[i];
              var href=el.href||'';if(!href)continue;
              var text=(el.innerText||el.textContent||'').trim().replace(/\s+/g,' ').slice(0,200);
              if(needle&&(href.toLowerCase().indexOf(needle)<0&&
                  text.toLowerCase().indexOf(needle)<0))continue;
              total++;
              if($unique){if(seen[href])continue;seen[href]=1;}
              if(out.length<$limit)out.push({href:href,text:text,
                rel:el.rel||null,target:el.target||null,
                sameHost:el.hostname===location.hostname});}
            return {count:total,returned:out.length,links:out,
              url:location.href};})()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun extractImages(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val limit = args.optInt("limit", 100).coerceIn(1, 500)
        val result = jsJson(tabId, """
            (function(){var els=document.querySelectorAll('img');var out=[];
            for(var i=0;i<els.length&&out.length<$limit;i++){var el=els[i];
              var r=el.getBoundingClientRect();
              out.push({src:el.currentSrc||el.src||null,
                alt:(el.alt||'').slice(0,200),
                naturalWidth:el.naturalWidth||0,
                naturalHeight:el.naturalHeight||0,
                displayWidth:Math.round(r.width),
                displayHeight:Math.round(r.height),
                loading:el.loading||null,complete:!!el.complete});}
            return {count:els.length,returned:out.length,images:out,
              url:location.href};})()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun extractTables(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val limit = args.optInt("limit", 10).coerceIn(1, 50)
        val maxRows = args.optInt("maxRows", 50).coerceIn(1, 200)
        val result = jsJson(tabId, """
            (function(){var tables=document.querySelectorAll('table');
            var out=[];
            function cells(row){var cs=row.querySelectorAll('th,td');var vals=[];
              for(var j=0;j<cs.length&&j<50;j++)
                vals.push((cs[j].innerText||cs[j].textContent||'')
                  .trim().replace(/\s+/g,' ').slice(0,500));
              return vals;}
            for(var i=0;i<tables.length&&out.length<$limit;i++){
              var t=tables[i];var rows=t.querySelectorAll('tr');
              var headers=[];var bodyRows=[];var start=0;
              if(rows.length&&rows[0].querySelector('th')){
                headers=cells(rows[0]);start=1;}
              for(var r=start;r<rows.length&&bodyRows.length<$maxRows;r++)
                bodyRows.push(cells(rows[r]));
              var cap=t.querySelector('caption');
              out.push({index:i,
                caption:cap?(cap.innerText||'').trim().slice(0,200):null,
                headers:headers,rowCount:Math.max(0,rows.length-start),
                rows:bodyRows});}
            return {count:tables.length,returned:out.length,tables:out,
              url:location.href};})()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun extractMetadata(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val result = jsJson(tabId, """
            (function(){function meta(sel){var el=document.querySelector(sel);
              return el?(el.getAttribute('content')||null):null;}
            function group(prefix,attr){var out={};
              var els=document.querySelectorAll('meta['+attr+'^="'+prefix+'"]');
              for(var i=0;i<els.length;i++){
                var k=els[i].getAttribute(attr);
                if(k)out[k]=(els[i].getAttribute('content')||'').slice(0,500);}
              return out;}
            var canon=document.querySelector('link[rel="canonical"]');
            var icons=[];var iconEls=document.querySelectorAll(
              'link[rel~="icon"],link[rel="apple-touch-icon"]');
            for(var i=0;i<iconEls.length&&i<10;i++)
              icons.push({href:iconEls[i].href,rel:iconEls[i].rel,
                sizes:iconEls[i].getAttribute('sizes')});
            var ldTypes=[];var lds=document.querySelectorAll(
              'script[type="application/ld+json"]');
            for(var j=0;j<lds.length&&j<20;j++){try{
              var parsed=JSON.parse(lds[j].textContent||'{}');
              var items=Array.isArray(parsed)?parsed:[parsed];
              items.forEach(function(it){if(it&&it['@type'])
                ldTypes.push(String(it['@type']));});
            }catch(e){}}
            return {url:location.href,title:document.title,
              description:meta('meta[name="description"]'),
              keywords:meta('meta[name="keywords"]'),
              author:meta('meta[name="author"]'),
              robots:meta('meta[name="robots"]'),
              canonical:canon?canon.href:null,
              lang:document.documentElement.lang||null,
              charset:document.characterSet||null,
              viewport:meta('meta[name="viewport"]'),
              themeColor:meta('meta[name="theme-color"]'),
              openGraph:group('og:','property'),
              twitter:group('twitter:','name'),
              icons:icons,jsonLdTypes:ldTypes};})()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun formFill(args: JSONObject): JSONObject {
        requireInteractionOptIn("form_fill")
        val tabId = resolveTabId(args)
        val fields = args.optJSONObject("fields")
            ?: throw McpToolException("fields object is required")
        if (fields.length() == 0) throw McpToolException("fields must not be empty")
        if (fields.length() > 100) throw McpToolException("fields cap is 100")
        if (fields.toString().length > 100_000) {
            throw McpToolException("fields exceeds 100000 chars.")
        }
        val formSelector = args.optString("formSelector")
        val submit = args.optBoolean("submit", false)
        val result = jsJson(tabId, """
            (function(){var fields=${fields};
            var scope=${if (formSelector.isBlank()) "document"
                else "document.querySelector(${JSONObject.quote(formSelector)})"};
            if(!scope)return {filled:0,error:'form not found'};
            function find(key){
              var el=null;
              try{el=scope.querySelector(key);}catch(e){}
              if(el)return el;
              el=scope.querySelector('[name="'+key.replace(/"/g,'')+'"]');
              if(el)return el;
              return document.getElementById(key);}
            function setValue(el,v){
              var proto=el.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype
                :HTMLInputElement.prototype;
              var setter=Object.getOwnPropertyDescriptor(proto,'value');
              if(setter&&setter.set)setter.set.call(el,v);else el.value=v;
              el.dispatchEvent(new Event('input',{bubbles:true}));
              el.dispatchEvent(new Event('change',{bubbles:true}));}
            var results={};var filled=0;
            Object.keys(fields).forEach(function(key){
              var v=fields[key];var el=find(key);
              if(!el){results[key]={ok:false,error:'not found'};return;}
              var type=(el.type||'').toLowerCase();
              if(type==='password'){
                results[key]={ok:false,error:'password fields are never filled'};
                return;}
              if(type==='checkbox'||type==='radio'){
                var target=el;
                if(type==='radio'&&typeof v==='string'){
                  // Radio group: select the member whose value matches,
                  // not merely the first element with that name.
                  var group=scope.querySelectorAll(
                    'input[type="radio"][name="'+
                    (el.name||key).replace(/"/g,'')+'"]');
                  target=null;
                  for(var gi=0;gi<group.length;gi++){
                    if(group[gi].value===v){target=group[gi];break;}}
                  if(!target){results[key]={ok:false,
                    error:'no radio option matches value'};return;}
                }
                target.checked=type==='radio'?true:!!v;
                target.dispatchEvent(new Event('input',{bubbles:true}));
                target.dispatchEvent(new Event('change',{bubbles:true}));
                results[key]={ok:true,checked:target.checked,
                  value:target.value};filled++;return;}
              if(el.tagName==='SELECT'){
                var want=String(v);var matched=false;
                for(var i=0;i<el.options.length;i++){
                  if(el.options[i].value===want||
                     el.options[i].text.trim()===want){
                    el.selectedIndex=i;matched=true;break;}}
                if(!matched){results[key]={ok:false,
                  error:'no option matches value'};return;}
                el.dispatchEvent(new Event('input',{bubbles:true}));
                el.dispatchEvent(new Event('change',{bubbles:true}));
                results[key]={ok:true,value:el.value};filled++;return;}
              if(el.isContentEditable){
                el.focus();el.innerText=String(v);
                el.dispatchEvent(new Event('input',{bubbles:true}));
                results[key]={ok:true};filled++;return;}
              setValue(el,String(v));
              results[key]={ok:true,
                value:String(el.value||'').slice(0,100)};filled++;});
            var form=scope.tagName==='FORM'?scope
              :(scope.querySelector?scope.querySelector('form'):null);
            return {filled:filled,results:results,submitted:false,
              formFound:!!form};})()
        """.trimIndent())
        if (result.has("error")) {
            throw McpToolException("form_fill failed: ${result.optString("error")}")
        }
        if (submit && result.optBoolean("formFound")) {
            // Submit in a separate JS call after the fill result is
            // delivered: submitting inside the fill script navigates
            // mid-evaluation and the bridge result dies with
            // "Illegal invocation" on the unloading page.
            val formExpr = if (formSelector.isBlank()) {
                "document.querySelector('form')"
            } else {
                "document.querySelector(${JSONObject.quote(formSelector)})"
            }
            runCatching {
                runJs(tabId, """
                    (function(){var form=$formExpr;
                    if(!form)return false;
                    if(form.tagName!=='FORM')
                      form=form.querySelector('form');
                    if(!form)return false;
                    try{if(form.requestSubmit)form.requestSubmit();
                      else form.submit();}
                    catch(e){try{form.submit();}catch(e2){}}
                    return true;})()
                """.trimIndent())
            }
            result.put("submitted", true)
        }
        return jsonResult(result)
    }

    private fun swipe(args: JSONObject): JSONObject {
        requireInteractionOptIn("swipe")
        val tabId = resolveTabId(args)
        val direction = args.optString("direction").lowercase()
        val hasPoints = args.has("fromX") && args.has("fromY") &&
            args.has("toX") && args.has("toY")
        if (direction.isBlank() && !hasPoints) {
            throw McpToolException("direction or fromX/fromY/toX/toY is required")
        }
        if (direction.isNotBlank() &&
            direction !in setOf("up", "down", "left", "right")
        ) {
            throw McpToolException("direction must be up|down|left|right")
        }
        val distance = args.optInt("distance", 400).coerceIn(10, 5000)
        val selector = args.optString("selector")
        val result = jsJson(tabId, """
            (function(){var w=window.innerWidth,h=window.innerHeight;
            var fx,fy,tx,ty;
            ${if (hasPoints) """
            fx=${args.optInt("fromX")};fy=${args.optInt("fromY")};
            tx=${args.optInt("toX")};ty=${args.optInt("toY")};
            """ else """
            fx=Math.round(w/2);fy=Math.round(h/2);tx=fx;ty=fy;
            var d=$distance;
            if(${JSONObject.quote(direction)}==='up')ty=Math.max(0,fy-d);
            if(${JSONObject.quote(direction)}==='down')ty=Math.min(h,fy+d);
            if(${JSONObject.quote(direction)}==='left')tx=Math.max(0,fx-d);
            if(${JSONObject.quote(direction)}==='right')tx=Math.min(w,fx+d);
            """}
            var target=${if (selector.isBlank())
                "document.elementFromPoint(fx,fy)||document.body"
                else "document.querySelector(${JSONObject.quote(selector)})"};
            if(!target)return {swiped:false,error:'target not found'};
            function touch(type,x,y){
              var t=new Touch({identifier:1,target:target,
                clientX:x,clientY:y,pageX:x+window.scrollX,
                pageY:y+window.scrollY});
              target.dispatchEvent(new TouchEvent(type,{
                bubbles:true,cancelable:true,touches:type==='touchend'?[]:[t],
                targetTouches:type==='touchend'?[]:[t],
                changedTouches:[t]}));}
            var before={x:window.scrollX,y:window.scrollY};
            try{
              touch('touchstart',fx,fy);
              var steps=5;
              for(var i=1;i<=steps;i++)
                touch('touchmove',fx+(tx-fx)*i/steps,fy+(ty-fy)*i/steps);
              touch('touchend',tx,ty);
            }catch(e){return {swiped:false,error:String(e)};}
            // Synthetic touches do not scroll natively in WebView;
            // apply the equivalent scroll so the gesture has effect.
            var dx=fx-tx,dy=fy-ty;
            // Walk up from the touch target to a genuinely scrollable
            // ancestor; elementFromPoint usually lands on a plain
            // child whose scrollBy is a no-op. Page scroll is the
            // fallback so a page swipe always has effect.
            var scroller=null;var node=target;
            while(node&&node!==document.body&&
                  node!==document.documentElement){
              var oy=getComputedStyle(node).overflowY;
              var ox=getComputedStyle(node).overflowX;
              if(((oy==='auto'||oy==='scroll')&&
                   node.scrollHeight>node.clientHeight)||
                 ((ox==='auto'||ox==='scroll')&&
                   node.scrollWidth>node.clientWidth)){
                scroller=node;break;}
              node=node.parentElement;}
            if(scroller)scroller.scrollBy(dx,dy);
            else window.scrollBy(dx,dy);
            return {swiped:true,from:{x:fx,y:fy},to:{x:tx,y:ty},
              scrollBefore:before,
              scrollAfter:{x:window.scrollX,y:window.scrollY},
              note:'Synthetic touch events + equivalent scroll; '+
                'native fling physics are not reproduced.'};})()
        """.trimIndent())
        if (!result.optBoolean("swiped")) {
            throw McpToolException("Swipe failed: ${result.optString("error", "unknown")}")
        }
        return jsonResult(result)
    }

    private fun zoom(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val action = args.optString("action").ifBlank { "status" }.lowercase()
        val webView = awaitWebView(tabId)
            ?: throw McpToolException("Tab WebView is not loaded." + backgroundNote())
        if (action != "status") requireInteractionOptIn("zoom")
        val current = onMain { webView.settings.textZoom }
        val target = when (action) {
            "status" -> current
            "set" -> McpBatch6.clampZoomPercent(
                if (args.has("percent")) args.optInt("percent")
                else throw McpToolException("percent is required for action=set")
            )
            "in" -> McpBatch6.clampZoomPercent(current + 25)
            "out" -> McpBatch6.clampZoomPercent(current - 25)
            "reset" -> 100
            else -> throw McpToolException("action must be set|in|out|reset|status")
        }
        if (action != "status") onMain { webView.settings.textZoom = target }
        val observed = runCatching {
            jsJson(tabId, "(function(){return {innerWidth:window.innerWidth," +
                "devicePixelRatio:window.devicePixelRatio};})()")
        }.getOrNull()
        return jsonResult(JSONObject()
            .put("tabId", tabId).put("action", action)
            .put("textZoomPercent", onMain { webView.settings.textZoom })
            .put("observed", observed ?: JSONObject.NULL)
            .put("note", "WebView text zoom; layout viewport width is " +
                "unchanged (use emulate_device for viewport width)."))
    }

    private fun mediaControl(args: JSONObject): JSONObject {
        val action = args.optString("action").ifBlank { "status" }.lowercase()
        if (action != "status") requireInteractionOptIn("media_control")
        val tabId = resolveTabId(args)
        val selector = args.optString("selector")
        val index = args.optInt("index", 0).coerceIn(0, 100)
        val seek = args.optDouble("seekSeconds", -1.0)
        val volume = args.optDouble("volume", -1.0)
        val rate = args.optDouble("rate", -1.0)
        if (action == "seek" && seek < 0) {
            throw McpToolException("seekSeconds is required for action=seek")
        }
        if (action == "volume" && (volume < 0 || volume > 1)) {
            throw McpToolException("volume must be 0..1")
        }
        if (action == "rate" && (rate < 0.25 || rate > 4)) {
            throw McpToolException("rate must be 0.25..4")
        }
        val result = jsJson(tabId, """
            (function(){var els=document.querySelectorAll('video,audio');
            var el=${if (selector.isNotBlank())
                "document.querySelector(${JSONObject.quote(selector)})"
                else "els[$index]||null"};
            function state(e){return {tag:e.tagName.toLowerCase(),
              src:(e.currentSrc||e.src||'').slice(0,300),
              paused:e.paused,ended:e.ended,
              currentTime:Math.round(e.currentTime*1000)/1000,
              duration:isFinite(e.duration)?
                Math.round(e.duration*1000)/1000:null,
              muted:e.muted,volume:e.volume,
              playbackRate:e.playbackRate,readyState:e.readyState};}
            var all=[];for(var i=0;i<els.length&&i<20;i++)all.push(state(els[i]));
            if(!el)return {found:false,count:els.length,media:all};
            var action=${JSONObject.quote(action)};
            var playPromise=null;
            if(action==='play'){playPromise=el.play();}
            else if(action==='pause'){el.pause();}
            else if(action==='seek'){el.currentTime=$seek;}
            else if(action==='mute'){el.muted=true;}
            else if(action==='unmute'){el.muted=false;}
            else if(action==='volume'){el.volume=$volume;}
            else if(action==='rate'){el.playbackRate=$rate;}
            else if(action!=='status'){
              return {found:true,error:'unknown action',media:all};}
            var finish=function(extra){
              var out={found:true,count:els.length,action:action,
                state:state(el),media:all};
              if(extra)out.playError=extra;
              return out;};
            if(playPromise&&playPromise.then){
              return playPromise.then(function(){return finish(null);},
                function(e){return finish(String(e&&e.name||e));});}
            return finish(null);})()
        """.trimIndent())
        if (result.has("error")) {
            throw McpToolException("media_control: ${result.optString("error")}")
        }
        return jsonResult(result.put("browserForeground", McpRegistry.activityResumed))
    }

    private fun downloadManage(args: JSONObject): JSONObject {
        val action = args.optString("action").ifBlank { "list" }.lowercase()
        val profileId = dataProfileId()
        val vm = viewModel()
        fun itemJson(item: com.sky.browser.data.model.DownloadItem) = JSONObject()
            .put("id", item.id).put("filename", item.filename)
            .put("url", item.url).put("mimeType", item.mimeType)
            .put("status", item.status).put("fileSizeBytes", item.fileSizeBytes)
            .put("createdAt", item.createdAt)
        fun downloads() = runBlocking {
            vm.repository.getDownloads(profileId).first()
        }
        return when (action) {
            "list" -> {
                val limit = args.optInt("limit", 50).coerceIn(1, 100)
                val items = JSONArray()
                downloads().take(limit).forEach { items.put(itemJson(it)) }
                jsonResult(JSONObject().put("profileId", profileId)
                    .put("downloads", items))
            }
            "status", "cancel", "delete", "pause", "resume" -> {
                if (!args.has("id")) throw McpToolException("id is required")
                val id = args.optLong("id")
                val item = downloads().firstOrNull { it.id == id }
                    ?: throw McpToolException(
                        "Download not found in current profile: $id")
                when (action) {
                    "status" -> jsonResult(itemJson(item)
                        .put("profileId", profileId))
                    "pause", "resume" -> jsonResult(itemJson(item)
                        .put("supported", false)
                        .put("note", "Pause/resume are not supported: Android " +
                            "DownloadManager has no public pause API. " +
                            "Cancel + re-download is the available path."))
                    else -> {
                        requireInteractionOptIn("download_manage")
                        // cancel and delete both remove the record and the
                        // owned file (same as the app UI); cancel is the
                        // in-progress wording, delete the completed one.
                        runBlocking { vm.repository.deleteDownloadItem(id) }
                        val gone = downloads().none { it.id == id }
                        jsonResult(JSONObject().put("profileId", profileId)
                            .put("id", id).put("action", action)
                            .put("removed", gone)
                            .put("wasStatus", item.status))
                    }
                }
            }
            "clear_completed" -> {
                requireInteractionOptIn("download_manage")
                val completed = downloads().filter {
                    it.status.equals("COMPLETED", ignoreCase = true)
                }
                runBlocking {
                    completed.forEach { vm.repository.deleteDownloadItem(it.id) }
                }
                jsonResult(JSONObject().put("profileId", profileId)
                    .put("action", action).put("removed", completed.size))
            }
            else -> throw McpToolException(
                "action must be list|status|cancel|delete|clear_completed|pause|resume")
        }
    }

    private fun tabDuplicate(args: JSONObject): JSONObject {
        requireInteractionOptIn("tab_duplicate")
        val sourceTabId = resolveTabId(args)
        val vm = viewModel()
        val source = vm.currentTabs.value.firstOrNull { it.id == sourceTabId }
            ?: vm.normalTabs.value.firstOrNull { it.id == sourceTabId }
            ?: throw McpToolException("Tab not found: $sourceTabId")
        if (source.isPrivate && !McpSettings.state.value.allowPrivateTabs) {
            throw McpToolException("Private tabs are excluded from MCP.")
        }
        val profileId = source.profileId
        if (!source.isPrivate && !McpSettings.profileInScope(profileId)) {
            throw McpToolException("Profile $profileId is not in MCP scope.")
        }
        val liveUrl = runCatching {
            jsJson(sourceTabId, "(function(){return {url:location.href};})()")
                .optString("url")
        }.getOrNull()?.takeIf { it.isNotBlank() && it != "about:blank" }
        val url = liveUrl ?: source.url
        val newTabId = onMain { vm.mcpOpenTab(url, profileId) }
        val loaded = awaitWebView(newTabId) != null
        return jsonResult(JSONObject()
            .put("sourceTabId", sourceTabId).put("tabId", newTabId)
            .put("profileId", profileId).put("url", url)
            .put("loaded", loaded)
            .put("browserForeground", McpRegistry.activityResumed)
            .put("note", "Duplicate opens the same URL in a new tab; " +
                "scroll/form state is not copied."))
    }

    private fun selection(args: JSONObject): JSONObject {
        val action = args.optString("action").ifBlank { "get" }.lowercase()
        if (action != "get") requireInteractionOptIn("selection")
        val tabId = resolveTabId(args)
        val selector = args.optString("selector")
        if (action == "select" && selector.isBlank()) {
            throw McpToolException("selector is required for action=select")
        }
        val result = jsJson(tabId, """
            (function(){var action=${JSONObject.quote(action)};
            var sel=window.getSelection();
            if(action==='clear'){sel.removeAllRanges();}
            else if(action==='select_all'){
              sel.selectAllChildren(document.body);}
            else if(action==='select'){
              var el=document.querySelector(${JSONObject.quote(selector)});
              if(!el)return {error:'element not found'};
              var range=document.createRange();
              range.selectNodeContents(el);
              sel.removeAllRanges();sel.addRange(range);}
            else if(action!=='get'){return {error:'unknown action'};}
            var text=sel?sel.toString():'';
            var anchor=null;
            if(sel&&sel.anchorNode){
              var node=sel.anchorNode.nodeType===1?sel.anchorNode
                :sel.anchorNode.parentElement;
              if(node)anchor={tag:node.tagName.toLowerCase(),
                id:node.id||null};}
            return {action:action,text:text.slice(0,50000),
              length:text.length,truncated:text.length>50000,
              collapsed:sel?sel.isCollapsed:true,anchor:anchor};})()
        """.trimIndent())
        if (result.has("error")) {
            throw McpToolException("selection: ${result.optString("error")}")
        }
        return jsonResult(result)
    }

    private fun httpRequest(args: JSONObject): JSONObject {
        requireInteractionOptIn("http_request")
        dataProfileId() // scope/lock/private gate; request itself is cookieless
        val url = args.optString("url").ifBlank {
            throw McpToolException("url is required")
        }
        val host = requireCookieUrl(url)
        val method = McpBatch6.validHttpMethod(args.optString("method"))
            ?: throw McpToolException(
                "method must be GET|POST|PUT|PATCH|DELETE|HEAD|OPTIONS")
        val body = if (args.has("body") && !args.isNull("body")) {
            args.optString("body")
        } else null
        if (body != null && body.length > McpBatch6.MAX_HTTP_BODY_CHARS) {
            throw McpToolException(
                "body exceeds ${McpBatch6.MAX_HTTP_BODY_CHARS} chars.")
        }
        if (body != null && (method == "GET" || method == "HEAD")) {
            throw McpToolException("$method requests cannot carry a body.")
        }
        val timeoutMs = args.optInt("timeoutMs", 15_000).coerceIn(1_000, 60_000)
        val headers = args.optJSONObject("headers") ?: JSONObject()
        val started = System.currentTimeMillis()
        val connection = (java.net.URL(url).openConnection()
            as java.net.HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = args.optBoolean("followRedirects", true)
            setRequestProperty("User-Agent", "SkyBrowser-MCP/1.0")
            val names = headers.keys()
            while (names.hasNext()) {
                val name = names.next()
                if (McpBatch6.isForbiddenRequestHeader(name)) {
                    throw McpToolException(
                        "Header $name is not allowed (cookies are never " +
                            "attached; Host/Content-Length are managed).")
                }
                setRequestProperty(name, headers.optString(name).take(1000))
            }
            if (body != null) {
                doOutput = true
                if (getRequestProperty("Content-Type") == null) {
                    setRequestProperty("Content-Type", "application/json")
                }
            }
        }
        try {
            if (body != null) {
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream
                else connection.inputStream
            val responseBody = stream?.use {
                it.readBytes()
            } ?: ByteArray(0)
            val text = String(responseBody, Charsets.UTF_8)
            val responseHeaders = JSONObject()
            for ((name, values) in connection.headerFields) {
                if (name == null || values.isNullOrEmpty()) continue
                responseHeaders.put(name, JSONArray(values.map { value ->
                    McpBatch6.sanitizeResponseHeader(name, value)
                }))
            }
            return jsonResult(JSONObject()
                .put("url", url).put("domain", host).put("method", method)
                .put("status", status)
                .put("statusText", connection.responseMessage ?: JSONObject.NULL)
                .put("finalUrl", connection.url.toString())
                .put("headers", responseHeaders)
                .put("body", text.take(McpBatch6.MAX_HTTP_RESPONSE_CHARS))
                .put("bodyBytes", responseBody.size)
                .put("truncated",
                    text.length > McpBatch6.MAX_HTTP_RESPONSE_CHARS)
                .put("durationMs", System.currentTimeMillis() - started)
                .put("note", "Direct device request, not through the " +
                    "WebView: no profile cookies, proxy, or fingerprint " +
                    "are applied. Set-Cookie values are redacted."))
        } catch (e: McpToolException) {
            throw e
        } catch (e: Exception) {
            throw McpToolException(
                "http_request failed for $host: ${e.message}")
        } finally {
            connection.disconnect()
        }
    }

    private fun sslInfo(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val webView = awaitWebView(tabId)
            ?: throw McpToolException("Tab WebView is not loaded." + backgroundNote())
        val page = runCatching {
            jsJson(tabId, "(function(){return {url:location.href," +
                "protocol:location.protocol,host:location.hostname," +
                "secureContext:window.isSecureContext};})()")
        }.getOrNull()
        val url = page?.optString("url")?.takeIf { it.isNotBlank() }
            ?: onMain { webView.url } ?: ""
        val isHttps = url.startsWith("https://", ignoreCase = true)
        val cert = if (isHttps) onMain { webView.certificate } else null
        val result = JSONObject()
            .put("tabId", tabId).put("url", url)
            .put("protocol", page?.optString("protocol") ?: JSONObject.NULL)
            .put("host", page?.optString("host") ?: JSONObject.NULL)
            .put("secureContext", page?.optBoolean("secureContext") ?: false)
            .put("https", isHttps)
            .put("browserForeground", McpRegistry.activityResumed)
        if (!isHttps) {
            result.put("certificate", JSONObject.NULL)
                .put("note", "Not an https page; no TLS certificate.")
        } else if (cert == null) {
            result.put("certificate", JSONObject.NULL)
                .put("note", "WebView has no certificate for this tab yet " +
                    "(page may not have finished loading).")
        } else {
            fun dname(d: android.net.http.SslCertificate.DName?) =
                if (d == null) JSONObject.NULL else JSONObject()
                    .put("cName", d.cName ?: JSONObject.NULL)
                    .put("oName", d.oName ?: JSONObject.NULL)
                    .put("uName", d.uName ?: JSONObject.NULL)
            val now = System.currentTimeMillis()
            val notBefore = cert.validNotBeforeDate?.time
            val notAfter = cert.validNotAfterDate?.time
            result.put("certificate", JSONObject()
                .put("issuedTo", dname(cert.issuedTo))
                .put("issuedBy", dname(cert.issuedBy))
                .put("validNotBeforeMs", notBefore ?: JSONObject.NULL)
                .put("validNotAfterMs", notAfter ?: JSONObject.NULL)
                .put("currentlyValid",
                    notBefore != null && notAfter != null &&
                        now in notBefore..notAfter))
                .put("note", "Main-frame certificate as exposed by " +
                    "WebView; chain, cipher suite, and TLS version are " +
                    "not available from WebView.")
        }
        return jsonResult(result)
    }

    // ---- Batch 6 profile tools ----

    /** Target-profile gate: exists, in scope; returns the profile. */
    private fun targetProfile(profileId: String):
        com.sky.browser.data.model.BrowserProfile {
        val vm = viewModel()
        val profile = vm.profiles.value.firstOrNull { it.id == profileId }
            ?: throw McpToolException("Profile not found: $profileId")
        if (!McpSettings.profileInScope(profileId)) {
            throw McpToolException("Profile $profileId is not in MCP scope.")
        }
        return profile
    }

    private fun maybeSwitchProfile(profileId: String, result: JSONObject) {
        val switched = runCatching {
            switchProfile(JSONObject().put("profileId", profileId))
            viewModel().currentProfileId.value == profileId
        }.getOrDefault(false)
        result.put("switched", switched)
        if (!switched) {
            result.put("switchNote", "Profile created but not switched " +
                "(it may be outside the MCP profile scope allowlist).")
        }
    }

    private fun createProfile(args: JSONObject): JSONObject {
        requireInteractionOptIn("create_profile")
        dataProfileId() // scope/lock/private gate on the current profile
        val name = McpBatch6.validProfileName(args.optString("name"))
            ?: throw McpToolException(
                "name is required (1..${McpBatch6.MAX_PROFILE_NAME} chars, " +
                    "no control characters).")
        val vm = viewModel()
        val created = runBlocking {
            vm.repository.createProfile(
                displayName = name,
                iconName = args.optString("iconName").ifBlank { "person" }
                    .take(40),
                colorHex = args.optString("colorHex").ifBlank { "#3B82F6" }
                    .take(16)
            )
        }
        val result = JSONObject()
            .put("profileId", created.id)
            .put("displayName", created.displayName)
            .put("currentProfileId", vm.currentProfileId.value)
            .put("note", "Fresh fingerprint seed; no device-auth lock. " +
                "Cookies/storage start empty.")
        if (args.optBoolean("switch", false)) {
            maybeSwitchProfile(created.id, result)
            result.put("currentProfileId", vm.currentProfileId.value)
        }
        return jsonResult(result)
    }

    private fun deleteProfile(args: JSONObject): JSONObject {
        requireInteractionOptIn("delete_profile")
        dataProfileId() // scope/lock/private gate on the current profile
        val profileId = args.optString("profileId").ifBlank {
            throw McpToolException("profileId is required")
        }
        val profile = targetProfile(profileId)
        val vm = viewModel()
        val refusal = McpBatch6.deleteProfileRefusal(
            confirm = args.optBoolean("confirm", false),
            profileCount = vm.profiles.value.size,
            isActive = profileId == vm.currentProfileId.value,
            isLocked = vm.mcpProfileLocked(profileId),
            isDefault = profileId ==
                WebViewProfileManager.DEFAULT_PROFILE_ID
        )
        if (refusal != null) throw McpToolException(refusal)
        runBlocking { vm.repository.deleteProfile(profileId) }
        // WebView-side profile storage (cookies/cache) + MCP metadata.
        runCatching {
            WebViewProfileManager.deleteProfile(appContext(), profileId)
        }
        runCatching {
            com.sky.browser.privacy.BlockedDomains
                .list(profileId).toList().forEach { domain ->
                    com.sky.browser.privacy.BlockedDomains
                        .setBlocked(profileId, domain, false)
                }
            McpBatch5.saveGroups(appContext(), profileId, emptyList())
        }
        // profiles StateFlow can lag the repository write while the
        // UI is unsubscribed (background); poll briefly so deleted /
        // remainingProfiles report the real end state.
        var gone = vm.profiles.value.none { it.id == profileId }
        var waited = 0
        while (!gone && waited < 3000) {
            Thread.sleep(150); waited += 150
            gone = vm.profiles.value.none { it.id == profileId }
        }
        return jsonResult(JSONObject()
            .put("deleted", gone)
            .put("profileId", profileId)
            .put("displayName", profile.displayName)
            .put("remainingProfiles", vm.profiles.value.size)
            .put("note", "Profile data, tabs, bookmarks, history, " +
                "downloads and WebView storage deleted."))
    }

    private fun renameProfile(args: JSONObject): JSONObject {
        requireInteractionOptIn("rename_profile")
        dataProfileId()
        val profileId = args.optString("profileId").ifBlank {
            throw McpToolException("profileId is required")
        }
        val profile = targetProfile(profileId)
        val vm = viewModel()
        if (vm.mcpProfileLocked(profileId)) {
            throw McpToolException(
                "Profile $profileId is device-auth locked; unlock it in " +
                    "the app first. MCP never bypasses the lock.")
        }
        val name = McpBatch6.validProfileName(args.optString("name"))
            ?: throw McpToolException(
                "name is required (1..${McpBatch6.MAX_PROFILE_NAME} chars, " +
                    "no control characters).")
        runBlocking {
            vm.repository.updateProfileFields(profileId) {
                it.copy(displayName = name)
            }
        }
        var renamed = vm.profiles.value.firstOrNull { it.id == profileId }
        var waited = 0
        while (renamed?.displayName != name && waited < 3000) {
            Thread.sleep(150); waited += 150
            renamed = vm.profiles.value.firstOrNull { it.id == profileId }
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId)
            .put("previousName", profile.displayName)
            .put("displayName", renamed?.displayName ?: name))
    }

    private fun cloneProfile(args: JSONObject): JSONObject {
        requireInteractionOptIn("clone_profile")
        val currentId = dataProfileId()
        val sourceId = args.optString("profileId").ifBlank { currentId }
        val source = targetProfile(sourceId)
        val vm = viewModel()
        if (vm.mcpProfileLocked(sourceId)) {
            throw McpToolException(
                "Profile $sourceId is device-auth locked; unlock it in " +
                    "the app first. MCP never bypasses the lock.")
        }
        val cloneName = McpBatch6.validProfileName(
            args.optString("name").ifBlank { "${source.displayName} copy" }
        ) ?: throw McpToolException(
            "name must be 1..${McpBatch6.MAX_PROFILE_NAME} chars, " +
                "no control characters.")
        // Clone rides the export/import path so redaction is identical:
        // no cookies, fingerprint seed, lock, or proxy credentials.
        val export = profileExportJson(sourceId)
        export.getJSONObject("profile").put("displayName", cloneName)
        val imported = importProfile(JSONObject().put("data", export))
        val text = imported.getJSONArray("content").getJSONObject(0)
            .optString("text")
        val result = runCatching { JSONObject(text) }.getOrElse {
            throw McpToolException("Clone failed: ${text.take(200)}")
        }
        result.put("clonedFrom", sourceId)
            .put("cookiesCloned", false)
            .put("note", "Cloned via export/import redaction: cookies, " +
                "fingerprint seed, device-auth lock and proxy " +
                "credentials are never cloned; the clone gets a fresh " +
                "fingerprint seed and starts with empty cookies/storage.")
        if (args.optBoolean("switch", false)) {
            maybeSwitchProfile(result.optString("profileId"), result)
            result.put("currentProfileId", vm.currentProfileId.value)
        }
        return jsonResult(result)
    }

    // ---- Batch 7 (Xi: userscript manage, element picker, named
    // sessions, screenshot diff, OCR — agent hands, app-related only) ----

    // ---- Bulk action (Xi batch): one tool, array parameters ----
    // Every action is scoped to the current profile (dataProfileId gate)
    // except export_profiles/move_tabs_to_profile targets, which must
    // also be in MCP scope + unlocked. Destructive actions need
    // confirm=true. Requires the evaluate_js opt-in (mutation class).

    private fun bulkAction(args: JSONObject): JSONObject {
        requireInteractionOptIn("bulk_action")
        val action = args.optString("action").lowercase()
            .ifBlank { throw McpToolException("action is required") }
        val profileId = dataProfileId()
        val vm = viewModel()
        fun strArray(key: String): List<String> {
            val arr = args.optJSONArray(key) ?: return emptyList()
            return (0 until minOf(arr.length(), 500))
                .map { arr.optString(it).trim() }.filter { it.isNotBlank() }
                .distinct()
        }
        fun longArray(key: String): List<Long> {
            val arr = args.optJSONArray(key) ?: return emptyList()
            return (0 until minOf(arr.length(), 500))
                .map { arr.optLong(it) }.filter { it > 0 }.distinct()
        }
        fun requireConfirm() {
            if (!args.optBoolean("confirm", false)) {
                throw McpToolException("bulk_action $action requires confirm=true.")
            }
        }
        fun scopedProfile(id: String) {
            if (!McpSettings.profileInScope(id)) {
                throw McpToolException("Profile $id is not in MCP scope.")
            }
            if (vm.mcpProfileLocked(id)) {
                throw McpToolException(
                    "Profile $id is device-auth locked; unlock it in the app first.")
            }
            if (vm.profiles.value.none { it.id == id }) {
                throw McpToolException("Profile not found: $id")
            }
        }
        fun result(done: Int, extra: JSONObject = JSONObject()): JSONObject =
            jsonResult(JSONObject().put("action", action)
                .put("profileId", profileId).put("done", done).also {
                    extra.keys().forEach { k -> it.put(k, extra.get(k)) }
                })
        return when (action) {
            "close_tabs", "close_other_tabs", "move_tabs_to_profile" -> {
                val tabs = vm.normalTabs.value.filter { it.profileId == profileId }
                val keepId = args.optString("keepTabId")
                    .ifBlank { vm.activeTabId.value }
                val targets = when (action) {
                    "close_other_tabs" -> tabs.filter { it.id != keepId }
                    else -> {
                        val ids = strArray("tabIds").toSet()
                        if (ids.isEmpty()) {
                            throw McpToolException("tabIds array is required")
                        }
                        tabs.filter { it.id in ids }
                    }
                }
                if (action == "move_tabs_to_profile") {
                    val targetId = args.optString("targetProfileId")
                        .ifBlank { throw McpToolException("targetProfileId is required") }
                    if (targetId == profileId) {
                        throw McpToolException("targetProfileId is the current profile")
                    }
                    scopedProfile(targetId)
                    // Move = open same URLs in target profile, close here.
                    // Scroll/form state is not copied (same as tab_duplicate).
                    val opened = targets.map { tab ->
                        onMain { vm.mcpOpenTab(tab.url, targetId) }
                    }
                    onMain { targets.forEach { vm.closeTab(it.id) } }
                    result(targets.size, JSONObject()
                        .put("targetProfileId", targetId)
                        .put("openedTabIds", JSONArray(opened))
                        .put("note", "URLs reopened in target profile; " +
                            "scroll/form state is not copied."))
                } else {
                    requireConfirm()
                    onMain { targets.forEach { vm.closeTab(it.id) } }
                    result(targets.size, JSONObject()
                        .put("closedTabIds", JSONArray(targets.map { it.id })))
                }
            }
            "delete_bookmarks", "move_bookmarks" -> {
                val ids = longArray("ids").toSet()
                if (ids.isEmpty()) throw McpToolException("ids array is required")
                val items = runBlocking {
                    vm.repository.getBookmarks(profileId).first()
                        .filter { it.id in ids }
                }
                if (action == "delete_bookmarks") {
                    requireConfirm()
                    runBlocking { items.forEach { vm.repository.deleteBookmark(it) } }
                    result(items.size)
                } else {
                    val folder = args.optString("folderName").trim()
                        .ifBlank { throw McpToolException("folderName is required") }
                        .take(80)
                    runBlocking {
                        items.forEach {
                            vm.repository.updateBookmark(it.copy(folderName = folder))
                        }
                    }
                    result(items.size, JSONObject().put("folderName", folder))
                }
            }
            "delete_history" -> {
                requireConfirm()
                val ids = longArray("ids").toSet()
                val domains = strArray("domains").mapNotNull {
                    com.sky.browser.privacy.BlockedDomains.normalize(it)
                }.toSet()
                val fromMs = if (args.has("fromMs")) args.optLong("fromMs") else null
                val toMs = if (args.has("toMs")) args.optLong("toMs") else null
                if (ids.isEmpty() && domains.isEmpty() && fromMs == null && toMs == null) {
                    throw McpToolException(
                        "ids, domains, or fromMs/toMs range is required")
                }
                val items = runBlocking {
                    vm.repository.getHistory(profileId).first().filter { h ->
                        (ids.isNotEmpty() && h.id in ids) ||
                            (domains.isNotEmpty() &&
                                McpLog.domainOf(h.url)?.removePrefix("www.") in domains) ||
                            ((fromMs != null || toMs != null) &&
                                (fromMs == null || h.visitedAt >= fromMs) &&
                                (toMs == null || h.visitedAt <= toMs))
                    }
                }
                runBlocking { items.forEach { vm.repository.deleteHistoryItem(it.id) } }
                result(items.size)
            }
            "delete_downloads", "retry_downloads" -> {
                val ids = longArray("ids").toSet()
                if (ids.isEmpty()) throw McpToolException("ids array is required")
                val items = runBlocking {
                    vm.repository.getDownloads(profileId).first()
                        .filter { it.id in ids }
                }
                if (action == "delete_downloads") {
                    requireConfirm()
                    runBlocking {
                        items.forEach { vm.repository.deleteDownloadItem(it.id) }
                    }
                    result(items.size)
                } else {
                    var queued = 0
                    for (item in items) {
                        if (!item.url.startsWith("http")) continue
                        onMain {
                            vm.handleDownloadRequest(
                                url = item.url, userAgent = "",
                                contentDisposition = "", mimetype = item.mimeType,
                                contentLength = -1, originatingTabId = null,
                                originatingProfileId = profileId,
                                isPrivateOrigin = false,
                                requireConfirmation = false
                            )
                        }
                        queued++
                    }
                    result(queued, JSONObject().put("note",
                        "Re-queued through the download manager; " +
                            "track with list_downloads."))
                }
            }
            "block_domains", "unblock_domains" -> {
                val domains = strArray("domains").mapNotNull {
                    com.sky.browser.privacy.BlockedDomains.normalize(it)
                }
                if (domains.isEmpty()) {
                    throw McpToolException("domains array is required")
                }
                val blocked = action == "block_domains"
                var list: Set<String> = emptySet()
                for (domain in domains) {
                    list = com.sky.browser.privacy.BlockedDomains
                        .setBlocked(profileId, domain, blocked)
                }
                result(domains.size, JSONObject()
                    .put("blocked", blocked)
                    .put("blockedDomains", JSONArray(list.sorted())))
            }
            "userscripts_enable", "userscripts_disable", "userscripts_delete" -> {
                val ids = longArray("ids").toSet()
                if (ids.isEmpty()) throw McpToolException("ids array is required")
                val manager = com.sky.browser.userscripts.UserScriptManager
                val scripts = manager.scripts.value.filter { it.id in ids }
                when (action) {
                    "userscripts_delete" -> {
                        requireConfirm()
                        runBlocking { scripts.forEach { manager.delete(it) } }
                    }
                    else -> runBlocking {
                        scripts.forEach {
                            manager.setEnabled(it, action == "userscripts_enable")
                        }
                    }
                }
                result(scripts.size, JSONObject()
                    .put("names", JSONArray(scripts.map { it.name })))
            }
            "delete_profiles" -> {
                requireConfirm()
                val ids = strArray("profileIds")
                if (ids.isEmpty()) {
                    throw McpToolException("profileIds array is required")
                }
                ids.forEach { scopedProfile(it) }
                val r = runBlocking { viewModel().bulkDeleteProfiles(ids) }
                result(r.deleted.size, JSONObject()
                    .put("deleted", JSONArray(r.deleted))
                    .put("skipped", JSONArray(r.skipped))
                    .put("note", "Current/default/locked/last-remaining " +
                        "profiles are skipped; deleted data is erased."))
            }
            "export_profiles" -> {
                requireCookiesOptIn()
                val password = args.optString("password")
                if (password.length < com.sky.browser.data.ProfileBundle.MIN_PASSWORD_LENGTH) {
                    throw McpToolException("password must be at least 8 characters")
                }
                val ids = strArray("profileIds")
                    .ifEmpty { listOf(profileId) }
                ids.forEach { scopedProfile(it) }
                val tabId = resolveTabId(JSONObject())
                val webView = awaitWebView(tabId)
                    ?: throw McpToolException("Tab WebView is not loaded." + backgroundNote())
                val archive = runBlocking {
                    viewModel().exportProfilesArchiveBytes(ids, password.toCharArray())
                }
                val filename = McpBatch5.sanitizeFilename(
                    args.optString("filename"),
                    "sky-profiles-${archive.exported}", ".skyprofiles.zip"
                )
                val file = java.io.File(downloadsDir(webView), filename)
                file.writeBytes(archive.bytes)
                result(archive.exported, JSONObject()
                    .put("filename", file.name).put("path", file.absolutePath)
                    .put("sizeBytes", file.length())
                    .put("profilesExported", archive.exported)
                    .put("skippedLocked", archive.skippedLocked)
                    .put("cookiesIncluded", true)
                    .put("note", "ONE password-encrypted archive incl. cookies " +
                        "for every exported profile."))
            }
            "clear_site_data" -> {
                requireConfirm()
                val domains = strArray("domains").mapNotNull {
                    com.sky.browser.privacy.BlockedDomains.normalize(it)
                }
                if (domains.isEmpty()) {
                    throw McpToolException("domains array is required")
                }
                var cookiesRemoved = 0
                onMain {
                    val manager = WebViewProfileManager.cookieManagerForCreating(appContext(), profileId)
                    val storage = android.webkit.WebStorage.getInstance()
                    for (domain in domains) {
                        for (scheme in listOf("https", "http")) {
                            for (host in listOf(domain, "www.$domain")) {
                                val url = "$scheme://$host/"
                                val header = manager.getCookie(url) ?: continue
                                for (cookie in UserScriptCookies
                                    .parseCookieHeader(header)) {
                                    manager.setCookie(url,
                                        "${cookie.name}=; Max-Age=0; Path=/; Domain=$domain")
                                    manager.setCookie(url,
                                        "${cookie.name}=; Max-Age=0; Path=/")
                                    cookiesRemoved++
                                }
                            }
                        }
                        runCatching {
                            storage.deleteOrigin("https://$domain")
                            storage.deleteOrigin("http://$domain")
                            storage.deleteOrigin("https://www.$domain")
                            storage.deleteOrigin("http://www.$domain")
                        }
                    }
                    manager.flush()
                }
                result(domains.size, JSONObject()
                    .put("cookiesRemoved", cookiesRemoved)
                    .put("siteStorageCleared", true))
            }
            else -> throw McpToolException(
                "action must be close_tabs|close_other_tabs|" +
                    "move_tabs_to_profile|delete_bookmarks|move_bookmarks|" +
                    "delete_history|delete_downloads|retry_downloads|" +
                    "block_domains|unblock_domains|userscripts_enable|" +
                    "userscripts_disable|userscripts_delete|export_profiles|" +
                    "clear_site_data")
        }
    }

    private fun userscriptManage(args: JSONObject): JSONObject {
        requireInteractionOptIn("userscript_manage")
        // Scripts are global across profiles in the app; still require
        // the current profile in scope + unlocked (data-tool gate).
        dataProfileId()
        val manager = com.sky.browser.userscripts.UserScriptManager
        val action = args.optString("action", "list").lowercase()
        fun scriptJson(entity: com.sky.browser.data.model.UserScriptEntity): JSONObject {
            val meta = com.sky.browser.userscripts.UserScriptMetadataParser
                .parse(entity.code, entity.name)
            return JSONObject()
                .put("id", entity.id).put("name", entity.name)
                .put("enabled", entity.enabled)
                .put("version", meta.version)
                .put("description", meta.description.take(300))
                .put("matches", JSONArray(meta.matches.take(50)))
                .put("grants", JSONArray(meta.grants.take(50)))
                .put("sourceDomain", McpLog.domainOf(entity.sourceUrl) ?: JSONObject.NULL)
                .put("codeChars", entity.code.length)
                .put("updatedAt", entity.updatedAt)
        }
        fun findScript(): com.sky.browser.data.model.UserScriptEntity {
            val id = if (args.has("id")) args.optLong("id") else -1L
            val name = args.optString("name")
            return manager.scripts.value.firstOrNull { it.id == id }
                ?: manager.scripts.value.firstOrNull {
                    name.isNotBlank() && it.name == name
                }
                ?: throw McpToolException("User script not found (id or name).")
        }
        return when (action) {
            "list" -> jsonResult(JSONObject()
                .put("masterEnabled", manager.masterEnabled.value)
                .put("count", manager.scripts.value.size)
                .put("scripts", JSONArray().also { arr ->
                    manager.scripts.value.forEach { arr.put(scriptJson(it)) }
                })
                .put("note", "Scripts are global across profiles; code is " +
                    "never echoed, @grant powers stay grant-gated."))
            "install" -> {
                val url = args.optString("url")
                var code = args.optString("code")
                if (code.isBlank() && url.isNotBlank()) {
                    requireCookieUrl(url)
                    code = runBlocking { manager.fetchScriptText(url) }
                }
                if (code.isBlank()) {
                    throw McpToolException("code or url is required for install")
                }
                if (code.length > 500_000) {
                    throw McpToolException("Script exceeds 500000 chars.")
                }
                val id = runBlocking { manager.install(code, url) }
                if (id < 0) throw McpToolException("Install failed (store unavailable).")
                // Room flow updates async; report from the parsed metadata.
                val meta = com.sky.browser.userscripts.UserScriptMetadataParser.parse(code)
                jsonResult(JSONObject().put("installed", true).put("id", id)
                    .put("name", meta.name).put("version", meta.version)
                    .put("matches", JSONArray(meta.matches.take(50)))
                    .put("grants", JSONArray(meta.grants.take(50)))
                    .put("enabled", true))
            }
            "toggle" -> {
                val script = findScript()
                val enabled = if (args.has("enabled")) {
                    args.optBoolean("enabled")
                } else !script.enabled
                runBlocking { manager.setEnabled(script, enabled) }
                jsonResult(JSONObject().put("id", script.id)
                    .put("name", script.name).put("enabled", enabled))
            }
            "delete" -> {
                if (!args.optBoolean("confirm", false)) {
                    throw McpToolException(
                        "userscript_manage delete requires confirm=true.")
                }
                val script = findScript()
                runBlocking { manager.delete(script) }
                jsonResult(JSONObject().put("deleted", true)
                    .put("id", script.id).put("name", script.name))
            }
            else -> throw McpToolException(
                "action must be list|install|toggle|delete")
        }
    }

    /**
     * Selector/bounds probe shared by picker pick + tap capture.
     * Selector: #id when present, else a unique-class or nth-of-type
     * path from body (capped depth), verified unique in-page.
     */
    private val pickerDescribeJs = """
        function __skyDescribe(el){
          if(!el||el.nodeType!==1)return null;
          function esc(s){return String(s).replace(/([ !"#$%&'()*+,.\/:;<=>?@\[\\\]^`{|}~])/g,'\\$1');}
          function unique(sel){try{return document.querySelectorAll(sel).length===1;}catch(e){return false;}}
          var selector=null;
          if(el.id&&unique('#'+esc(el.id)))selector='#'+esc(el.id);
          if(!selector&&el.classList&&el.classList.length){
            var cls='.'+Array.prototype.map.call(el.classList,esc).join('.');
            var cand=el.tagName.toLowerCase()+cls;
            if(unique(cand))selector=cand;
          }
          if(!selector){
            var parts=[];var node=el;
            while(node&&node.nodeType===1&&node!==document.body&&parts.length<8){
              var part=node.tagName.toLowerCase();
              var parent=node.parentElement;
              if(parent){
                var sibs=Array.prototype.filter.call(parent.children,
                  function(c){return c.tagName===node.tagName;});
                if(sibs.length>1)part+=':nth-of-type('+(sibs.indexOf(node)+1)+')';
              }
              parts.unshift(part);node=parent;
              var joined=parts.join(' > ');
              if(unique(joined)){selector=joined;break;}
            }
            if(!selector)selector=parts.join(' > ');
          }
          var r=el.getBoundingClientRect();
          return {selector:selector,tag:el.tagName.toLowerCase(),
            text:(el.innerText||el.value||el.getAttribute('aria-label')||'')
              .trim().slice(0,200),
            href:el.href||null,
            bounds:{x:r.x,y:r.y,width:r.width,height:r.height},
            innerWidth:window.innerWidth,innerHeight:window.innerHeight};
        }
    """.trimIndent()

    private fun elementPicker(args: JSONObject): JSONObject {
        requireInteractionOptIn("element_picker")
        val tabId = resolveTabId(args)
        val action = args.optString("action", "status").lowercase()
        return when (action) {
            "pick" -> {
                if (!args.has("x") || !args.has("y")) {
                    throw McpToolException("pick requires x and y")
                }
                val info = jsJson(tabId, """
                    (function(){$pickerDescribeJs
                    var el=document.elementFromPoint(${args.optInt("x")},${args.optInt("y")});
                    var d=__skyDescribe(el);
                    return d?Object.assign({picked:true},d)
                      :{picked:false,error:'no element at point'};})()
                """.trimIndent())
                jsonResult(info.put("tabId", tabId))
            }
            "start" -> {
                val multi = args.optBoolean("multi", false)
                val info = jsJson(tabId, """
                    (function(){$pickerDescribeJs
                    if(window.__skyPicker&&window.__skyPicker.cleanup)
                      window.__skyPicker.cleanup();
                    var multi=${if (multi) "true" else "false"};
                    var state={picked:null,pickedList:[],multi:multi,done:false,
                      cleanup:null};
                    var box=document.createElement('div');
                    box.style.cssText='position:fixed;z-index:2147483646;'+
                      'pointer-events:none;border:2px solid #7c5cff;'+
                      'background:rgba(124,92,255,0.15);display:none';
                    var root=document.body||document.documentElement;
                    root.appendChild(box);
                    var marks=[];
                    var bar=null,label=null,summary=null;
                    function place(el,b){
                      var r=el.getBoundingClientRect();
                      b.style.left=r.x+'px';b.style.top=r.y+'px';
                      b.style.width=r.width+'px';b.style.height=r.height+'px';
                    }
                    function refresh(){
                      marks.forEach(function(m){place(m.el,m.box);});
                      if(label)label.textContent='Element picker: '+
                        state.pickedList.length+' selected';
                      if(summary)summary.textContent=state.pickedList.map(
                        function(d,i){return (i+1)+'. '+d.selector;}).join('  ');
                    }
                    function finish(){
                      state.done=true;
                      state.picked=state.pickedList.length?
                        state.pickedList[state.pickedList.length-1]:null;
                      cleanup(true);
                    }
                    if(multi){
                      bar=document.createElement('div');
                      bar.style.cssText='position:fixed;left:12px;right:12px;'+
                        'bottom:12px;z-index:2147483647;background:#1b1533;'+
                        'color:#fff;border:2px solid #7c5cff;border-radius:12px;'+
                        'padding:10px 12px;font:14px sans-serif';
                      label=document.createElement('div');
                      summary=document.createElement('div');
                      summary.style.cssText='font-size:11px;opacity:.85;'+
                        'margin:4px 0 8px;word-break:break-all';
                      var doneBtn=document.createElement('button');
                      doneBtn.textContent='Done';
                      doneBtn.style.cssText='margin-right:8px;padding:8px 18px;'+
                        'border:0;border-radius:8px;background:#7c5cff;color:#fff';
                      doneBtn.addEventListener('click',function(e){
                        e.preventDefault();e.stopPropagation();finish();},true);
                      var cancelBtn=document.createElement('button');
                      cancelBtn.textContent='Cancel';
                      cancelBtn.style.cssText='padding:8px 18px;border:0;'+
                        'border-radius:8px;background:#444;color:#fff';
                      cancelBtn.addEventListener('click',function(e){
                        e.preventDefault();e.stopPropagation();
                        state.pickedList=[];state.picked=null;state.done=true;
                        state.cancelled=true;cleanup(true);},true);
                      bar.appendChild(label);bar.appendChild(summary);
                      bar.appendChild(doneBtn);bar.appendChild(cancelBtn);
                      root.appendChild(bar);
                    }
                    function onMove(e){
                      if(bar&&bar.contains(e.target)){box.style.display='none';return;}
                      var el=document.elementFromPoint(e.clientX,e.clientY);
                      if(!el||el===box||(bar&&bar.contains(el)))return;
                      box.style.display='block';place(el,box);
                    }
                    function onClick(e){
                      if(bar&&bar.contains(e.target))return;
                      e.preventDefault();e.stopPropagation();
                      var el=document.elementFromPoint(e.clientX,e.clientY);
                      var d=__skyDescribe(el);
                      if(!d)return;
                      if(!multi){state.picked=d;state.pickedList=[d];
                        state.done=true;cleanup(true);return;}
                      var idx=-1;
                      state.pickedList.forEach(function(p,i){
                        if(p.selector===d.selector)idx=i;});
                      if(idx>=0){
                        state.pickedList.splice(idx,1);
                        var m=marks.splice(idx,1)[0];
                        if(m&&m.box.parentNode)m.box.parentNode.removeChild(m.box);
                      }else{
                        state.pickedList.push(d);
                        var b=document.createElement('div');
                        b.style.cssText='position:fixed;z-index:2147483646;'+
                          'pointer-events:none;border:3px solid #00c853;'+
                          'background:rgba(0,200,83,0.18)';
                        root.appendChild(b);marks.push({el:el,box:b});
                      }
                      refresh();
                    }
                    function onScroll(){refresh();}
                    function cleanup(keepResult){
                      document.removeEventListener('click',onClick,true);
                      document.removeEventListener('pointermove',onMove,true);
                      window.removeEventListener('scroll',onScroll,true);
                      if(box.parentNode)box.parentNode.removeChild(box);
                      marks.forEach(function(m){
                        if(m.box.parentNode)m.box.parentNode.removeChild(m.box);});
                      marks=[];
                      if(bar&&bar.parentNode)bar.parentNode.removeChild(bar);
                      if(!keepResult)window.__skyPicker=null;
                    }
                    state.cleanup=cleanup;state.finish=finish;
                    document.addEventListener('click',onClick,true);
                    document.addEventListener('pointermove',onMove,true);
                    window.addEventListener('scroll',onScroll,true);
                    window.__skyPicker=state;refresh();
                    return {picking:true,multi:multi,count:0};})()
                """.trimIndent())
                jsonResult(info.put("tabId", tabId).put("note",
                    if (multi) "Tap elements in Sky (tap again toggles off), " +
                        "then Done on the in-page bar; poll action=status " +
                        "for elements[]. Clicks are swallowed."
                    else "Tap an element in Sky; poll action=status for " +
                        "the result. The tap click is swallowed, page is " +
                        "not navigated."))
            }
            "done" -> {
                val info = jsJson(tabId, """
                    (function(){var s=window.__skyPicker;
                    if(!s)return {picking:false,picked:null,count:0,elements:[]};
                    if(s.finish)s.finish();
                    return {picking:false,multi:!!s.multi,done:true,
                      count:(s.pickedList||[]).length,
                      elements:s.pickedList||[],
                      picked:(s.pickedList||[]).length>0};})()
                """.trimIndent())
                jsonResult(info.put("tabId", tabId))
            }
            "status" -> {
                val info = jsJson(tabId, """
                    (function(){var s=window.__skyPicker;
                    if(!s)return {picking:false,picked:null,count:0,elements:[]};
                    var list=s.pickedList||(s.picked?[s.picked]:[]);
                    if(s.multi)return {picking:!s.done,multi:true,
                      done:!!s.done,cancelled:!!s.cancelled,
                      picked:list.length>0,count:list.length,elements:list};
                    if(s.picked)return Object.assign({picking:false,multi:false,
                      done:true,count:1,elements:list},s.picked,{picked:true});
                    return {picking:true,multi:false,picked:null,count:0,
                      elements:[]};})()
                """.trimIndent())
                jsonResult(info.put("tabId", tabId))
            }
            "cancel" -> {
                jsJson(tabId, """
                    (function(){var s=window.__skyPicker;
                    if(s&&s.cleanup)s.cleanup();
                    window.__skyPicker=null;return {picking:false};})()
                """.trimIndent())
                jsonResult(JSONObject().put("tabId", tabId)
                    .put("picking", false).put("cancelled", true))
            }
            else -> throw McpToolException(
                "action must be start|status|done|cancel|pick")
        }
    }

    private fun namedSession(args: JSONObject): JSONObject {
        val profileId = dataProfileId()
        val vm = viewModel()
        val context = appContext()
        var sessions = McpBatch7.loadSessions(context, profileId)
        val action = args.optString("action", "list").lowercase()
        fun sessionsJson(): JSONArray = JSONArray().also { arr ->
            sessions.forEach { s ->
                arr.put(JSONObject().put("sessionId", s.id)
                    .put("name", s.name).put("tabCount", s.tabs.size)
                    .put("createdAtMs", s.createdAtMs)
                    .put("tabs", JSONArray().also { tabs ->
                        s.tabs.forEach { t ->
                            tabs.put(JSONObject().put("title", t.title)
                                .put("domain", McpLog.domainOf(t.url)
                                    ?: JSONObject.NULL))
                        }
                    }))
            }
        }
        fun findSession(): McpBatch7.NamedSession {
            val id = args.optString("sessionId").ifBlank { args.optString("id") }
            val name = args.optString("name")
            return sessions.firstOrNull { it.id == id }
                ?: sessions.firstOrNull { name.isNotBlank() && it.name == name }
                ?: throw McpToolException("Session not found (sessionId or name).")
        }
        return when (action) {
            "list" -> jsonResult(JSONObject().put("profileId", profileId)
                .put("sessions", sessionsJson()))
            "save" -> {
                requireInteractionOptIn("named_session")
                val name = args.optString("name").trim()
                if (name.isBlank()) throw McpToolException("name is required")
                val tabs = vm.normalTabs.value
                    .filter { it.profileId == profileId && !it.isPrivate }
                    .filter { McpBatch7.isRestorableUrl(it.url) }
                    .map { McpBatch7.SessionTab(it.url, it.title) }
                if (tabs.isEmpty()) {
                    throw McpToolException("No http(s) tabs to save in this profile.")
                }
                val activeUrl = vm.activeTabState.value?.url ?: ""
                val session = McpBatch7.newSession(name, tabs, activeUrl)
                val replaced = sessions.any { it.name == session.name }
                sessions = sessions.filterNot { it.name == session.name } + session
                if (sessions.size > McpBatch7.MAX_SESSIONS_PER_PROFILE) {
                    throw McpToolException(
                        "At most ${McpBatch7.MAX_SESSIONS_PER_PROFILE} sessions per profile.")
                }
                McpBatch7.saveSessions(context, profileId, sessions)
                jsonResult(JSONObject().put("profileId", profileId)
                    .put("saved", true).put("replaced", replaced)
                    .put("sessionId", session.id).put("name", session.name)
                    .put("tabCount", session.tabs.size))
            }
            "restore" -> {
                requireInteractionOptIn("named_session")
                val session = findSession()
                val replace = args.optBoolean("replace", false)
                if (replace) {
                    val current = vm.normalTabs.value
                        .filter { it.profileId == profileId && !it.isPrivate }
                    onMain { current.forEach { vm.closeTab(it.id) } }
                }
                val opened = mutableListOf<String>()
                for (tab in session.tabs) {
                    if (!McpBatch7.isRestorableUrl(tab.url)) continue
                    opened += onMain { vm.mcpOpenTab(tab.url, profileId) }
                }
                jsonResult(JSONObject().put("profileId", profileId)
                    .put("restored", true).put("name", session.name)
                    .put("openedTabs", JSONArray(opened))
                    .put("openedCount", opened.size)
                    .put("replace", replace))
            }
            "delete" -> {
                requireInteractionOptIn("named_session")
                val session = findSession()
                sessions = sessions.filterNot { it.id == session.id }
                McpBatch7.saveSessions(context, profileId, sessions)
                jsonResult(JSONObject().put("profileId", profileId)
                    .put("deleted", true).put("name", session.name))
            }
            else -> throw McpToolException(
                "action must be save|list|restore|delete")
        }
    }

    /** Decode a base64 image arg, capped; caller recycles. */
    private fun decodeImageArg(base64: String): Bitmap {
        if (base64.length > 8_000_000) {
            throw McpToolException("imageBase64 exceeds size cap.")
        }
        val bytes = runCatching { Base64.decode(base64, Base64.DEFAULT) }
            .getOrElse { throw McpToolException("imageBase64 is not valid base64.") }
        return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw McpToolException("imageBase64 is not a decodable image.")
    }

    /** Downscale to a common diff width, preserving aspect. */
    private fun scaledForDiff(bitmap: Bitmap, targetWidth: Int): Bitmap {
        if (bitmap.width == targetWidth) {
            return bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap
        }
        val targetHeight = (bitmap.height.toLong() * targetWidth / bitmap.width)
            .toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
    }

    private fun screenshotDiff(args: JSONObject): JSONObject {
        val action = args.optString("action", "compare").lowercase()
        val label = args.optString("label", "default").trim()
            .ifBlank { "default" }.take(80)
        return when (action) {
            "list" -> jsonResult(JSONObject()
                .put("labels", JSONArray(McpBatch7.baselineLabels())))
            "delete" -> jsonResult(JSONObject().put("label", label)
                .put("deleted", McpBatch7.removeBaseline(label)))
            "capture" -> {
                val tabId = resolveTabId(args)
                val bitmap = captureBitmap(tabId, settleMs = 1200)
                val stored = scaledForDiff(bitmap, 360)
                bitmap.recycle()
                if (!McpBatch7.putBaseline(label, stored)) {
                    stored.recycle()
                    throw McpToolException(
                        "At most ${McpBatch7.MAX_BASELINES} baselines; delete one first.")
                }
                jsonResult(JSONObject().put("label", label)
                    .put("captured", true)
                    .put("width", stored.width).put("height", stored.height)
                    .put("note", "Baseline is in-memory, cleared on MCP stop."))
            }
            "compare" -> {
                val baseline = McpBatch7.baseline(label)
                    ?: throw McpToolException(
                        "No baseline '$label'; action=capture first.")
                val currentRaw = if (args.optString("imageBase64").isNotBlank()) {
                    decodeImageArg(args.optString("imageBase64"))
                } else {
                    captureBitmap(resolveTabId(args), settleMs = 1200)
                }
                val current = scaledForDiff(currentRaw, baseline.width)
                currentRaw.recycle()
                try {
                    // Height mismatch (scroll/layout change): compare the
                    // overlapping height and report both heights honestly.
                    val height = minOf(baseline.height, current.height)
                    val a = IntArray(baseline.width * height)
                    val b = IntArray(baseline.width * height)
                    baseline.getPixels(a, 0, baseline.width, 0, 0, baseline.width, height)
                    current.getPixels(b, 0, baseline.width, 0, 0, baseline.width, height)
                    val threshold = args.optInt("threshold", 16).coerceIn(0, 255)
                    val diff = McpBatch7.diffPixels(
                        a, b, baseline.width, height, threshold)
                    val result = JSONObject().put("label", label)
                        .put("width", diff.width)
                        .put("comparedHeight", height)
                        .put("baselineHeight", baseline.height)
                        .put("currentHeight", current.height)
                        .put("changedPixels", diff.changedPixels)
                        .put("totalPixels", diff.totalPixels)
                        .put("changedPercent",
                            Math.round(diff.changedPercent * 100) / 100.0)
                        .put("identical", diff.changedPixels == 0 &&
                            baseline.height == current.height)
                    diff.bounds?.let { bounds ->
                        result.put("bounds", JSONObject()
                            .put("left", bounds[0]).put("top", bounds[1])
                            .put("right", bounds[2]).put("bottom", bounds[3]))
                    } ?: result.put("bounds", JSONObject.NULL)
                    jsonResult(result)
                } finally {
                    current.recycle()
                }
            }
            else -> throw McpToolException(
                "action must be capture|compare|list|delete")
        }
    }

    private fun ocrScreenshot(args: JSONObject): JSONObject {
        val bitmap = if (args.optString("imageBase64").isNotBlank()) {
            decodeImageArg(args.optString("imageBase64"))
        } else {
            captureBitmap(resolveTabId(args), maxWidth = 1440)
        }
        try {
            val text = McpOcr.recognize(bitmap)
                ?: return jsonResult(JSONObject()
                    .put("available", false)
                    .put("engine", McpOcr.engineName())
                    .put("text", "")
                    .put("steps", McpOcr.unavailableSteps())
                    .put("note", McpOcr.unavailableSteps()))
            val cap = args.optInt("maxChars", 50_000).coerceIn(1, 200_000)
            return jsonResult(JSONObject()
                .put("available", true)
                .put("engine", McpOcr.engineName())
                .put("width", bitmap.width).put("height", bitmap.height)
                .put("text", text.take(cap))
                .put("truncated", text.length > cap)
                .put("chars", text.length))
        } finally {
            bitmap.recycle()
        }
    }

    private fun pageSnapshot(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val cap = args.optInt("maxChars", 20_000).coerceIn(1, 100_000)
        val limit = args.optInt("limit", 50).coerceIn(1, 100)
        val result = jsJson(tabId, """
            (function(){var lim=$limit;
            function vis(el){var r=el.getBoundingClientRect();return r.width>0&&r.height>0;}
            function rect(el){var r=el.getBoundingClientRect();return {x:Math.round(r.x),y:Math.round(r.y),width:Math.round(r.width),height:Math.round(r.height)};}
            var links=[],seen={};
            document.querySelectorAll('a[href]').forEach(function(a){if(links.length>=lim)return;var h=a.href;if(seen[h])return;seen[h]=1;
              links.push({text:(a.innerText||a.textContent||'').trim().slice(0,120),href:h,rect:rect(a),visible:vis(a)});});
            var buttons=[];
            document.querySelectorAll('button,[role=button],input[type=submit],input[type=button]').forEach(function(b){if(buttons.length>=lim)return;
              buttons.push({text:(b.innerText||b.value||b.getAttribute('aria-label')||'').trim().slice(0,120),tag:b.tagName.toLowerCase(),type:b.type||null,disabled:!!b.disabled,rect:rect(b),visible:vis(b)});});
            var inputs=[];
            document.querySelectorAll('input,textarea,select').forEach(function(i){if(inputs.length>=lim)return;
              inputs.push({tag:i.tagName.toLowerCase(),type:i.type||null,name:i.name||null,id:i.id||null,
                placeholder:i.placeholder||null,label:(i.getAttribute('aria-label')||'').slice(0,120)||null,
                value:i.type==='password'?null:String(i.value||'').slice(0,120),rect:rect(i),visible:vis(i)});});
            var forms=[];
            document.querySelectorAll('form').forEach(function(f){if(forms.length>=20)return;
              forms.push({action:f.action||null,method:(f.method||'get').toLowerCase(),fields:f.querySelectorAll('input,textarea,select').length});});
            var text=document.body?(document.body.innerText||''):'';
            return {url:location.href,title:document.title,readyState:document.readyState,
              innerWidth:window.innerWidth,innerHeight:window.innerHeight,
              text:text.slice(0,$cap),textChars:text.length,textTruncated:text.length>$cap,
              links:links,buttons:buttons,inputs:inputs,forms:forms};})()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun waitForSelector(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val selector = args.optString("selector").ifBlank { throw McpToolException("selector is required") }
        val state = args.optString("state", "visible").lowercase()
        if (state !in listOf("visible", "hidden", "attached", "detached")) {
            throw McpToolException("state must be visible|hidden|attached|detached")
        }
        val timeoutMs = args.optLong("timeoutMs", 10_000).coerceIn(500, 30_000)
        val script = """(function(){var els=document.querySelectorAll(${JSONObject.quote(selector)});
            var visible=0;els.forEach(function(el){var r=el.getBoundingClientRect();
              if(r.width>0&&r.height>0&&getComputedStyle(el).visibility!=='hidden'&&getComputedStyle(el).display!=='none')visible++;});
            return {count:els.length,visibleCount:visible,url:location.href,title:document.title,readyState:document.readyState};})()"""
        val started = System.currentTimeMillis()
        while (true) {
            val result = jsJson(tabId, script)
            val count = result.optInt("count"); val visible = result.optInt("visibleCount")
            val met = when (state) {
                "visible" -> visible > 0
                "hidden" -> visible == 0
                "attached" -> count > 0
                else -> count == 0
            }
            val elapsed = System.currentTimeMillis() - started
            if (met) return jsonResult(result.put("state", state).put("elapsedMs", elapsed))
            if (elapsed >= timeoutMs) {
                throw McpToolException("wait_for_selector timed out after ${timeoutMs}ms (state=$state count=$count visible=$visible). url=${result.optString("url")} readyState=${result.optString("readyState")}")
            }
            Thread.sleep(250)
        }
    }

    @SuppressLint("ThreadConstraint")
    private fun screenshotGrid(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val step = args.optInt("step", 100).coerceIn(25, 500)
        val innerWidth = runCatching {
            jsJson(tabId, "(function(){return {innerWidth:window.innerWidth,innerHeight:window.innerHeight};})()")
        }.getOrNull()
        val bitmap = captureBitmap(tabId, maxWidth = 4096)
        try {
            val canvas = Canvas(bitmap)
            val line = android.graphics.Paint().apply {
                color = android.graphics.Color.argb(160, 255, 0, 128); strokeWidth = 2f
            }
            val label = android.graphics.Paint().apply {
                color = android.graphics.Color.argb(230, 255, 0, 128)
                textSize = 28f; isFakeBoldText = true
            }
            var x = 0
            while (x < bitmap.width) {
                canvas.drawLine(x.toFloat(), 0f, x.toFloat(), bitmap.height.toFloat(), line)
                canvas.drawText(x.toString(), x + 4f, 32f, label)
                x += step
            }
            var y = 0
            while (y < bitmap.height) {
                canvas.drawLine(0f, y.toFloat(), bitmap.width.toFloat(), y.toFloat(), line)
                canvas.drawText(y.toString(), 4f, y + 32f, label)
                y += step
            }
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            val png = out.toByteArray()
            if (png.size > MAX_SCREENSHOT_BYTES) {
                throw McpToolException("Grid screenshot exceeds ${MAX_SCREENSHOT_BYTES} bytes (${png.size}); use screenshot instead.")
            }
            val iw = innerWidth?.optInt("innerWidth", 0) ?: 0
            val cssScale = if (iw > 0) bitmap.width.toDouble() / iw else 1.0
            return JSONObject()
                .put("content", JSONArray()
                    .put(JSONObject().put("type", "text").put("text", JSONObject()
                        .put("width", bitmap.width).put("height", bitmap.height)
                        .put("step", step).put("innerWidth", iw)
                        .put("cssScale", cssScale)
                        .put("note", "Grid labels are image px. Click CSS coordinates = grid / cssScale.")
                        .toString()))
                    .put(JSONObject().put("type", "image")
                        .put("data", Base64.encodeToString(png, Base64.NO_WRAP))
                        .put("mimeType", "image/png")))
                .put("isError", false)
        } finally {
            bitmap.recycle()
        }
    }

    private fun downloadToAgent(args: JSONObject): JSONObject {
        val profileId = dataProfileId()
        val id = args.optLong("id", -1)
        if (id < 0) throw McpToolException("id is required (from download_manage action=list)")
        val maxBytes = args.optLong("maxBytes", 5_242_880).coerceIn(1, 10_485_760)
        val vm = viewModel()
        val item = runBlocking { vm.repository.getDownloads(profileId).first() }
            .firstOrNull { it.id == id }
            ?: throw McpToolException("Download not found in current profile: $id")
        if (item.status != "COMPLETED") {
            throw McpToolException("Download $id is ${item.status}, not COMPLETED.")
        }
        val uriText = item.fileUri?.takeIf { it.isNotBlank() }
            ?: throw McpToolException("Download $id has no file URI recorded.")
        val bytes = runCatching {
            val uri = uriText.toUri()
            if (uri.scheme == "file") {
                java.io.File(uri.path ?: throw McpToolException("Bad file URI")).readBytes()
            } else {
                appContext().contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw McpToolException("Could not open download file.")
            }
        }.getOrElse { throw McpToolException("Could not read download file: ${it.message}") }
        if (bytes.size > maxBytes) {
            throw McpToolException("Download is ${bytes.size} bytes, exceeds maxBytes=$maxBytes (hard cap 10485760). Refused, not truncated.")
        }
        val sha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
        return jsonResult(JSONObject()
            .put("id", item.id).put("filename", item.filename)
            .put("mimeType", item.mimeType).put("sizeBytes", bytes.size)
            .put("sha256", sha)
            .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP)))
    }

    private fun profileSearch(args: JSONObject): JSONObject {
        val query = args.optString("query").trim()
        if (query.isBlank()) throw McpToolException("query is required")
        val limit = args.optInt("limit", 50).coerceIn(1, 100)
        val vm = viewModel()
        val matched = vm.profiles.value.filter { profile ->
            McpBatch9.profileMatches(query, profile.displayName, profile.groupName)
        }
        val items = JSONArray()
        for (profile in matched.take(limit)) {
            items.put(JSONObject()
                .put("profileId", profile.id)
                .put("name", profile.displayName)
                .put("group", profile.groupName)
                .put("pinned", profile.pinned)
                .put("current", profile.id == vm.currentProfileId.value)
                .put("inScope", McpSettings.profileInScope(profile.id))
                .put("locked", vm.mcpProfileLocked(profile.id)))
        }
        return jsonResult(JSONObject()
            .put("query", query).put("count", matched.size).put("profiles", items))
    }


    // ---- Batch 9 tools + compact canonical modes ----
    // Gates: scroll/highlight/userscript_run_once share the
    // evaluate_js (interaction) opt-in; cookie_search shares the
    // cookies opt-in; search tools follow their list siblings'
    // scope/lock/private rules. Compact aliases above keep dispatching
    // unlisted; canonical modes route to the same handlers.

    private fun screenshotMode(args: JSONObject): JSONObject =
        when (val mode = args.optString("mode").trim().lowercase()) {
            "", "viewport" -> screenshot(args)
            "element" -> screenshotElement(args)
            "full_page" -> screenshotFullPage(args)
            "grid" -> screenshotGrid(args)
            else -> throw McpToolException(
                "mode must be viewport|element|full_page|grid (got '$mode')")
        }

    private fun printToPdfMode(args: JSONObject): JSONObject =
        when (val mode = args.optString("mode").trim().lowercase()) {
            "", "file" -> printToPdf(args)
            "dialog" -> pdfPrint(args)
            else -> throw McpToolException(
                "mode must be file|dialog (got '$mode')")
        }

    private fun scrollToElement(args: JSONObject): JSONObject {
        requireInteractionOptIn("scroll_to_element")
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val block = args.optString("block").trim().lowercase()
            .ifBlank { "center" }
        if (block !in setOf("start", "center", "end", "nearest")) {
            throw McpToolException("block must be start|center|end|nearest")
        }
        val behavior = args.optString("behavior").trim().lowercase()
            .ifBlank { "auto" }
        if (behavior !in setOf("auto", "smooth")) {
            throw McpToolException("behavior must be auto|smooth")
        }
        fun probe(scroll: Boolean): JSONObject = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {found:false,error:'element not found'};
            ${if (scroll) "el.scrollIntoView({block:${JSONObject.quote(block)},behavior:${JSONObject.quote(behavior)},inline:'nearest'});" else ""}
            var r=el.getBoundingClientRect();var cs=getComputedStyle(el);
            var visible=r.width>0&&r.height>0&&cs.visibility!=='hidden'&&
              cs.display!=='none'&&r.bottom>0&&r.right>0&&
              r.top<window.innerHeight&&r.left<window.innerWidth;
            return {found:true,tag:el.tagName.toLowerCase(),
              text:(el.innerText||el.textContent||'').trim().slice(0,200),
              bounds:{x:Math.round(r.x),y:Math.round(r.y),
                width:Math.round(r.width),height:Math.round(r.height)},
              visible:visible,scrollX:window.scrollX,scrollY:window.scrollY,
              innerWidth:window.innerWidth,innerHeight:window.innerHeight};})()
        """.trimIndent())
        var result = probe(scroll = true)
        if (!result.optBoolean("found")) {
            throw McpToolException(
                "scroll_to_element failed: ${result.optString("error")}")
        }
        if (behavior == "smooth") {
            Thread.sleep(500) // let the smooth scroll settle, then re-probe
            result = probe(scroll = false)
        }
        return jsonResult(result.put("tabId", tabId)
            .put("selector", selector).put("block", block)
            .put("behavior", behavior)
            .put("browserForeground", McpRegistry.activityResumed))
    }

    private fun highlightElement(args: JSONObject): JSONObject {
        requireInteractionOptIn("highlight_element")
        val tabId = resolveTabId(args)
        val action = args.optString("action").trim().lowercase()
            .ifBlank { "highlight" }
        if (action == "clear") {
            val result = jsJson(tabId, """
                (function(){var old=document.getElementById('__skyMcpHighlight');
                if(old){old.remove();return {cleared:true};}
                return {cleared:false};})()
            """.trimIndent())
            return jsonResult(result.put("tabId", tabId).put("action", "clear"))
        }
        if (action != "highlight") {
            throw McpToolException("action must be highlight|clear")
        }
        val selector = selectorArg(args)
        val label = args.optString("label").trim().ifBlank { selector }
            .take(120)
        val durationMs = if (args.has("durationMs")) {
            args.optLong("durationMs", 5_000).coerceIn(0, 30_000)
        } else 5_000L
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {highlighted:false,error:'element not found'};
            var old=document.getElementById('__skyMcpHighlight');
            if(old)old.remove();
            el.scrollIntoView({block:'center',inline:'nearest'});
            var r=el.getBoundingClientRect();
            var box=document.createElement('div');
            box.id='__skyMcpHighlight';
            box.style.cssText='position:absolute;z-index:2147483647;'+
              'pointer-events:none;border:3px solid #ff2d78;'+
              'background:rgba(255,45,120,0.12);border-radius:4px;'+
              'box-sizing:border-box';
            box.style.left=(r.x+window.scrollX-3)+'px';
            box.style.top=(r.y+window.scrollY-3)+'px';
            box.style.width=(r.width+6)+'px';
            box.style.height=(r.height+6)+'px';
            var tag=document.createElement('div');
            tag.textContent=${JSONObject.quote(label)};
            tag.style.cssText='position:absolute;left:-3px;top:-26px;'+
              'background:#ff2d78;color:#fff;font:12px sans-serif;'+
              'padding:2px 8px;border-radius:4px;white-space:nowrap;'+
              'max-width:80vw;overflow:hidden;text-overflow:ellipsis';
            box.appendChild(tag);
            (document.body||document.documentElement).appendChild(box);
            var dur=$durationMs;
            if(dur>0)setTimeout(function(){box.remove();},dur);
            var cs=getComputedStyle(el);
            var visible=r.width>0&&r.height>0&&cs.visibility!=='hidden'&&
              cs.display!=='none';
            return {highlighted:true,tag:el.tagName.toLowerCase(),
              text:(el.innerText||el.textContent||'').trim().slice(0,200),
              bounds:{x:Math.round(r.x),y:Math.round(r.y),
                width:Math.round(r.width),height:Math.round(r.height)},
              visible:visible};})()
        """.trimIndent())
        if (!result.optBoolean("highlighted")) {
            throw McpToolException(
                "highlight_element failed: ${result.optString("error")}")
        }
        return jsonResult(result.put("tabId", tabId)
            .put("selector", selector).put("label", label)
            .put("durationMs", durationMs)
            .put("browserForeground", McpRegistry.activityResumed)
            .put("note", "Outline + label overlay in the page; visible " +
                "to the user while Sky is foreground. Auto-clears after " +
                "durationMs (0 = until action=clear)."))
    }

    private fun tabSearch(args: JSONObject): JSONObject {
        val query = args.optString("query").trim()
        if (query.isBlank()) throw McpToolException("query is required")
        val limit = args.optInt("limit", 50).coerceIn(1, 100)
        val vm = viewModel()
        val allowPrivate = McpSettings.state.value.allowPrivateTabs
        val items = JSONArray()
        var matched = 0
        var skippedLocked = 0
        for (profile in vm.profiles.value) {
            if (!McpSettings.profileInScope(profile.id)) continue
            if (vm.mcpProfileLocked(profile.id)) { skippedLocked++; continue }
            val tabs = if (profile.id == vm.currentProfileId.value) {
                vm.currentTabs.value
            } else {
                runBlocking {
                    vm.repository.getTabsForProfile(profile.id).first()
                }
            }
            for (tab in tabs) {
                if (tab.isPrivate && !allowPrivate) continue
                val active = vm.activeTabState.value
                    ?.takeIf { it.id == tab.id }
                val title = active?.title ?: tab.title
                val url = active?.url ?: tab.url
                if (!McpBatch9.tabMatches(query, title, url)) continue
                matched++
                if (items.length() < limit) {
                    items.put(JSONObject()
                        .put("tabId", tab.id)
                        .put("profileId", tab.profileId)
                        .put("profileName", profile.displayName)
                        .put("url", url).put("title", title)
                        .put("active", tab.id == vm.activeTabId.value)
                        .put("private", tab.isPrivate)
                        .put("loaded", McpRegistry.tab(tab.id) != null))
                }
            }
        }
        return jsonResult(JSONObject()
            .put("query", query).put("matched", matched)
            .put("skippedLockedProfiles", skippedLocked)
            .put("browserForeground", McpRegistry.activityResumed)
            .put("tabs", items)
            .put("note", "Tabs across MCP-scoped profiles; locked " +
                "profiles skipped, private tabs excluded unless opted in."))
    }

    private fun bookmarkSearch(args: JSONObject): JSONObject {
        val profileId = dataProfileId()
        val query = args.optString("query").trim()
        if (query.isBlank()) throw McpToolException("query is required")
        val limit = args.optInt("limit", 50).coerceIn(1, 200)
        val vm = viewModel()
        val items = JSONArray()
        var matched = 0
        for (item in runBlocking { vm.repository.getBookmarks(profileId).first() }) {
            if (!McpBatch9.bookmarkMatches(
                    query, item.title, item.url, item.folderName)) continue
            matched++
            if (items.length() < limit) {
                items.put(JSONObject()
                    .put("id", item.id).put("url", item.url)
                    .put("title", item.title)
                    .put("folderName", item.folderName)
                    .put("createdAt", item.createdAt))
            }
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("query", query)
            .put("matched", matched).put("bookmarks", items))
    }

    private fun cookieSearch(args: JSONObject): JSONObject {
        requireCookiesOptIn()
        val query = args.optString("query").trim()
        if (query.isBlank()) {
            throw McpToolException(
                "query is required (cookie_search never dumps the whole jar)")
        }
        val profileId = cookieProfileId(args)
        val limit = args.optInt("limit", 50).coerceIn(1, 200)
        val vm = viewModel()
        // Android CookieManager has no enumerate-all API: candidate
        // hosts come from the profile's visited hosts + history +
        // bookmarks + tabs (same host source as profile bundles).
        val hosts = LinkedHashSet<String>()
        // Preserve the exact host (www. included): host-only cookies
        // for www.example.com are invisible at example.com.
        fun hostOf(url: String): String? = runCatching {
            java.net.URI(url.trim()).host?.lowercase()
        }.getOrNull()?.ifBlank { null }
        runBlocking {
            vm.repository.getVisitedHosts(profileId)
                .forEach { hosts += it.host.lowercase() }
            vm.repository.getHistory(profileId).first()
                .forEach { hostOf(it.url)?.let(hosts::add) }
            vm.repository.getBookmarks(profileId).first()
                .forEach { hostOf(it.url)?.let(hosts::add) }
            vm.repository.getTabsForProfile(profileId).first()
                .forEach { hostOf(it.url)?.let(hosts::add) }
        }
        // Domain-matching hosts first, then the rest (name matches
        // require scanning every known host).
        val ordered = hosts.sortedByDescending {
            it.contains(query.lowercase())
        }
        val scanCap = 300
        val scanned = ordered.take(scanCap)
        val entries = onMain {
            val manager = WebViewProfileManager
                .cookieManagerForCreating(appContext(), profileId)
            manager.flush()
            com.sky.browser.data.ProfileBundle
                .collectCookies(manager, scanned.toSet())
        }
        val items = JSONArray()
        var matched = 0
        val seen = HashSet<String>()
        for (entry in entries) {
            if (!seen.add(entry.host + "\n" + entry.name)) continue
            if (!McpBatch9.cookieMatches(query, entry.name, entry.host)) {
                continue
            }
            matched++
            if (items.length() < limit) {
                items.put(JSONObject()
                    .put("name", entry.name)
                    .put("value", entry.value)
                    // domain = queried host; the cookie's Domain
                    // attribute itself is not exposed by Android.
                    .put("domain", entry.host)
                    .put("path", JSONObject.NULL)
                    .put("secure", entry.secure)
                    .put("httpOnly", JSONObject.NULL)
                    .put("sameSite", JSONObject.NULL)
                    .put("expirationDate", JSONObject.NULL)
                    .put("session", JSONObject.NULL))
            }
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("query", query)
            .put("matched", matched)
            .put("scannedHosts", scanned.size)
            .put("knownHosts", hosts.size)
            .put("hostsTruncated", hosts.size > scanCap)
            .put("cookies", items)
            .put("note", "Searched known hosts only (visited/history/" +
                "bookmarks/tabs); Android exposes cookie name=value " +
                "per host, attributes are null except domain=queried " +
                "host and secure=inferred https-only visibility."))
    }

    private fun ocrRegion(args: JSONObject): JSONObject {
        for (field in listOf("x", "y", "width", "height")) {
            if (!args.has(field)) {
                throw McpToolException("$field is required (image px)")
            }
        }
        val tabId = resolveTabId(args)
        val bitmap = captureBitmap(tabId, maxWidth = 1440)
        try {
            val cropRect = McpBatch9.clampCrop(
                bitmap.width, bitmap.height,
                args.optInt("x"), args.optInt("y"),
                args.optInt("width"), args.optInt("height")
            ) ?: throw McpToolException(
                "Region x=${args.optInt("x")} y=${args.optInt("y")} " +
                    "width=${args.optInt("width")} " +
                    "height=${args.optInt("height")} does not overlap " +
                    "the ${bitmap.width}x${bitmap.height} screenshot " +
                    "(coordinates are screenshot image px).")
            val crop = Bitmap.createBitmap(
                bitmap, cropRect[0], cropRect[1], cropRect[2], cropRect[3])
            try {
                val region = JSONObject()
                    .put("x", cropRect[0]).put("y", cropRect[1])
                    .put("width", cropRect[2]).put("height", cropRect[3])
                val text = McpOcr.recognize(crop)
                    ?: return jsonResult(JSONObject()
                        .put("available", false)
                        .put("engine", McpOcr.engineName())
                        .put("text", "")
                        .put("region", region)
                        .put("imageWidth", bitmap.width)
                        .put("imageHeight", bitmap.height)
                        .put("browserForeground",
                            McpRegistry.activityResumed)
                        .put("steps", McpOcr.unavailableSteps())
                        .put("note", McpOcr.unavailableSteps()))
                val cap = args.optInt("maxChars", 50_000)
                    .coerceIn(1, 200_000)
                return jsonResult(JSONObject()
                    .put("available", true)
                    .put("engine", McpOcr.engineName())
                    .put("region", region)
                    .put("imageWidth", bitmap.width)
                    .put("imageHeight", bitmap.height)
                    .put("browserForeground", McpRegistry.activityResumed)
                    .put("text", text.take(cap))
                    .put("truncated", text.length > cap)
                    .put("chars", text.length))
            } finally {
                crop.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun userscriptRunOnce(args: JSONObject): JSONObject {
        requireInteractionOptIn("userscript_run_once")
        val code = args.optString("code")
        if (code.isBlank()) throw McpToolException("code is required")
        if (code.length > 500_000) {
            throw McpToolException("Script exceeds 500000 chars.")
        }
        val tabId = resolveTabId(args)
        val vm = viewModel()
        val tab = vm.currentTabs.value.firstOrNull { it.id == tabId }
            ?: vm.normalTabs.value.firstOrNull { it.id == tabId }
        val meta = com.sky.browser.userscripts.UserScriptMetadataParser
            .parse(code)
        // Grant gate: GM_cookie exists only when the code declares
        // @grant GM_cookie AND the MCP cookies opt-in is on AND the
        // tab profile is in scope/unlocked/non-private. The snapshot
        // is the current site's cookies only (same-host rule as the
        // installed-script GM_cookie backend).
        val cookieGrantDeclared = McpBatch9.hasCookieGrant(meta.grants)
        val cookiesOptIn = McpSettings.state.value.allowCookies
        var cookieSnapshot = JSONArray()
        var cookieHost: String? = null
        if (cookieGrantDeclared && cookiesOptIn && tab != null &&
            !tab.isPrivate &&
            McpSettings.profileInScope(tab.profileId) &&
            !vm.mcpProfileLocked(tab.profileId)
        ) {
            val url = vm.activeTabState.value?.takeIf { it.id == tabId }
                ?.url ?: tab.url
            cookieHost = runCatching { requireCookieUrl(url) }.getOrNull()
            if (cookieHost != null) {
                val cookies = onMain {
                    val manager = WebViewProfileManager
                        .cookieManagerForCreating(appContext(), tab.profileId)
                    manager.flush()
                    UserScriptCookies.parseCookieHeader(
                        manager.getCookie(url))
                }
                cookieSnapshot = JSONArray().also { arr ->
                    cookies.forEach { cookie ->
                        arr.put(JSONObject()
                            .put("name", cookie.name)
                            .put("value", cookie.value)
                            .put("domain", cookieHost))
                    }
                }
            }
        }
        val cookieAvailable = cookieHost != null
        // Code is embedded in the page evaluation only; it is never
        // echoed in the result and never written to the MCP log
        // (call() records tool/result/domain/title only).
        val script = """
            (function(){
              var __cookieAvailable = $cookieAvailable;
              var __cookies = $cookieSnapshot;
              var GM_info = {script:{name:${JSONObject.quote(meta.name)},
                version:${JSONObject.quote(meta.version)},
                grant:${JSONArray(meta.grants)}},
                scriptHandler:'Sky Browser (run once)',version:'1.0'};
              function GM_log(){try{console.log.apply(console,arguments);}catch(e){}}
              function GM_addStyle(css){
                var el=document.createElement('style');
                el.textContent=css;
                (document.head||document.documentElement).appendChild(el);
                return el;}
              function GM_cookie(action,details,callback){
                if(!__cookieAvailable){
                  var e='GM_cookie requires @grant GM_cookie and the '+
                    'MCP cookies opt-in (current site only)';
                  if(callback){callback(null,e);return;}
                  throw new Error(e);}
                if(action==='list'){
                  var name=details&&details.name;
                  var out=__cookies.filter(function(c){
                    return !name||c.name===name;});
                  if(callback)callback(out);
                  return out;}
                var e2='GM_cookie '+action+' is not supported in '+
                  'userscript_run_once; install via userscript_manage';
                if(callback){callback(null,e2);return;}
                throw new Error(e2);}
              var GM={info:GM_info,log:GM_log,addStyle:GM_addStyle,
                cookie:function(details){
                  return new Promise(function(resolve,reject){
                    GM_cookie('list',details||{},function(cookies,error){
                      if(error)reject(new Error(error));
                      else resolve(cookies);});});}};
              var unsafeWindow=window;
              return (function(){
            $code
              })();
            })()
        """.trimIndent()
        val payload = try {
            runJs(tabId, script)
        } catch (e: McpToolException) {
            // Never let a page error echo script source back.
            throw McpToolException(
                "userscript_run_once failed: " +
                    (e.message ?: "error").take(300))
        }
        val resultValue: Any = runCatching { JSONObject(payload) }
            .getOrElse {
                runCatching { JSONArray(payload) }.getOrElse {
                    payload.take(50_000)
                }
            }
        return jsonResult(JSONObject()
            .put("ran", true)
            .put("name", meta.name)
            .put("version", meta.version)
            .put("grants", JSONArray(meta.grants.take(50)))
            .put("cookieGrantDeclared", cookieGrantDeclared)
            .put("cookiesOptIn", cookiesOptIn)
            .put("gmCookieAvailable", cookieAvailable)
            .put("codeChars", code.length)
            .put("result", resultValue)
            .put("note", "Ran once in the tab, not installed/persisted; " +
                "code is never echoed or logged. GM_cookie list is " +
                "current-site only and needs @grant GM_cookie plus " +
                "the cookies opt-in; set/delete need an installed " +
                "script via userscript_manage."))
    }

    private fun pageTextDiff(args: JSONObject): JSONObject {
        val action = args.optString("action", "compare").lowercase()
        val label = args.optString("label", "default").trim()
            .ifBlank { "default" }.take(80)
        fun currentText(tabId: String): String {
            val raw = runJs(tabId,
                "((document.body ? (document.body.innerText || " +
                    "document.body.textContent || '') : '')" +
                    ").slice(0, ${McpBatch9.MAX_TEXT_BASELINE_CHARS})")
            return runCatching {
                JSONObject("{\"v\":$raw}").optString("v")
            }.getOrDefault(raw)
        }
        return when (action) {
            "list" -> jsonResult(JSONObject()
                .put("labels", JSONArray(McpBatch9.textBaselineLabels())))
            "delete" -> jsonResult(JSONObject().put("label", label)
                .put("deleted", McpBatch9.removeTextBaseline(label)))
            "capture" -> {
                val tabId = resolveTabId(args)
                val text = currentText(tabId)
                if (!McpBatch9.putTextBaseline(label, text)) {
                    throw McpToolException(
                        "At most ${McpBatch9.MAX_TEXT_BASELINES} " +
                            "baselines; delete one first.")
                }
                jsonResult(JSONObject().put("label", label)
                    .put("captured", true)
                    .put("chars", text.length)
                    .put("lines", text.lines().count { it.isNotBlank() })
                    .put("note", "Baseline is in-memory, cleared on " +
                        "MCP stop."))
            }
            "compare" -> {
                val baseline = McpBatch9.textBaseline(label)
                    ?: throw McpToolException(
                        "No baseline '$label'; action=capture first.")
                val tabId = resolveTabId(args)
                val diff = McpBatch9.diffLines(
                    baseline, currentText(tabId),
                    cap = args.optInt("limit", 100).coerceIn(0, 1000))
                jsonResult(JSONObject().put("label", label)
                    .put("identical", diff.addedCount == 0 &&
                        diff.removedCount == 0)
                    .put("addedCount", diff.addedCount)
                    .put("removedCount", diff.removedCount)
                    .put("unchangedCount", diff.unchangedCount)
                    .put("baselineLines", diff.baselineLines)
                    .put("currentLines", diff.currentLines)
                    .put("addedLines", JSONArray(diff.addedLines))
                    .put("removedLines", JSONArray(diff.removedLines))
                    .put("linesTruncated",
                        diff.addedLines.size < diff.addedCount ||
                            diff.removedLines.size < diff.removedCount)
                    .put("inputTruncated", diff.truncated)
                    .put("note", "Line multiset diff (order-insensitive, " +
                        "duplicates counted, blank lines ignored)."))
            }
            else -> throw McpToolException(
                "action must be capture|compare|list|delete")
        }
    }


}
