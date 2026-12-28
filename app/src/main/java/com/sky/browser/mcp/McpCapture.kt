package com.sky.browser.mcp

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure helpers for MCP batch-4 capture/export tools: filename
 * sanitising, HAR 1.2 building from the in-memory network log,
 * WebSocket hook script, and RGB->I420 conversion for the MP4
 * encoder. No Android types here so unit tests cover them directly.
 */
object McpCapture {

    /**
     * WebSocket capture is armed only after the websocket_log tool is
     * first used. Auto-installing the hook on every navigation while
     * MCP is enabled left enumerable __skyMcpWs globals on every page
     * — an automation tell checkers flag. Cleared when MCP stops.
     */
    @Volatile
    var wsCaptureArmed: Boolean = false

    /** Basename only, safe chars, forced [extension] (with dot). */
    fun sanitizeFilename(raw: String?, defaultBase: String, extension: String): String {
        val base = (raw ?: "").substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_', ' ')
            .take(80)
            .ifBlank { defaultBase }
        return if (base.lowercase().endsWith(extension)) base else "$base$extension"
    }

    fun isoTime(atMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(atMs))
    }

    private val sensitiveHeaders = setOf(
        "authorization", "cookie", "proxy-authorization", "set-cookie",
        "x-api-key", "x-auth-token"
    )

    /**
     * Request headers safe to keep in the in-memory log / HAR export:
     * credential-bearing headers are dropped entirely (never redacted
     * copies), count and value length capped.
     */
    fun sanitizeHeaders(headers: Map<String, String>?): Map<String, String> {
        if (headers.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((name, value) in headers) {
            if (out.size >= 20) break
            val key = name.trim().lowercase()
            if (key.isEmpty() || key in sensitiveHeaders) continue
            // Referer carries the page URL, query included (tokens live
            // there): strip query/fragment like every recorded URL.
            // E2E batch4: HAR leaked the page query via Referer verbatim.
            out[key] = if (key == "referer") {
                value.substringBefore('?').substringBefore('#').take(200)
            } else {
                value.take(200)
            }
        }
        return out
    }

    /**
     * HAR 1.2 document from recorded network entries. Honest limits,
     * also stated in `_skyNote`: WebView's shouldInterceptRequest sees
     * requests only, so passthrough response status/headers/body and
     * timings are unknown (status 0, timings -1) unless the request was
     * blocked/mocked by Sky (known status) or a PerformanceResourceTiming
     * entry matched by query-stripped URL (duration/sizes then filled).
     * URLs never carry query/fragment (stripped at record time).
     */
    fun buildHar(
        entries: List<McpPageLog.NetworkEntry>,
        pageUrl: String,
        pageTitle: String,
        resourceTimings: Map<String, JSONObject> = emptyMap()
    ): JSONObject {
        val harEntries = JSONArray()
        for (entry in entries) {
            val timing = resourceTimings[entry.url]
            val durationMs = timing?.optDouble("durationMs", -1.0) ?: -1.0
            val requestHeaders = JSONArray()
            for ((name, value) in entry.requestHeaders) {
                requestHeaders.put(JSONObject().put("name", name).put("value", value))
            }
            val status = entry.status ?: 0
            harEntries.put(
                JSONObject()
                    .put("startedDateTime", isoTime(entry.atMs))
                    .put("time", if (durationMs >= 0) durationMs else -1)
                    .put(
                        "request", JSONObject()
                            .put("method", entry.method)
                            .put("url", entry.url)
                            .put("httpVersion", "")
                            .put("headers", requestHeaders)
                            .put("queryString", JSONArray())
                            .put("cookies", JSONArray())
                            .put("headersSize", -1)
                            .put("bodySize", -1)
                    )
                    .put(
                        "response", JSONObject()
                            .put("status", status)
                            .put(
                                "statusText", when {
                                    entry.status == null -> ""
                                    entry.blocked -> "Blocked/mocked by Sky"
                                    else -> ""
                                }
                            )
                            .put("httpVersion", "")
                            .put("headers", JSONArray())
                            .put("cookies", JSONArray())
                            .put(
                                "content", JSONObject()
                                    .put("size", timing?.optLong("decodedBytes", -1) ?: -1)
                                    .put("mimeType", "")
                            )
                            .put("redirectURL", "")
                            .put("headersSize", -1)
                            .put("bodySize", timing?.optLong("transferBytes", -1) ?: -1)
                    )
                    .put("cache", JSONObject())
                    .put(
                        "timings", JSONObject()
                            .put("blocked", -1).put("dns", -1).put("connect", -1)
                            .put("send", -1).put("wait", -1).put("receive", -1)
                            .put("ssl", -1)
                    )
                    .put("_skyMainFrame", entry.mainFrame)
                    .put("_skyBlocked", entry.blocked)
                    .put("_skyStatusKnown", entry.status != null)
            )
        }
        val firstAt = entries.firstOrNull()?.atMs ?: System.currentTimeMillis()
        return JSONObject()
            .put(
                "log", JSONObject()
                    .put("version", "1.2")
                    .put(
                        "creator", JSONObject()
                            .put("name", "Sky Browser MCP har_export")
                            .put("version", "1")
                    )
                    .put(
                        "pages", JSONArray().put(
                            JSONObject()
                                .put("startedDateTime", isoTime(firstAt))
                                .put("id", "page_1")
                                .put("title", pageTitle.take(200))
                                .put("pageTimings", JSONObject().put("onContentLoad", -1).put("onLoad", -1))
                                .put("_skyUrl", McpPageLog.stripQuery(pageUrl))
                        )
                    )
                    .put("entries", harEntries)
                    .put(
                        "_skyNote",
                        "Requests recorded in-memory while MCP enabled; URLs have " +
                            "query/fragment stripped and credential headers dropped. " +
                            "WebView exposes no response for passthrough requests: " +
                            "status 0 / timings -1 mean unknown, never estimated. " +
                            "Blocked/mocked requests carry their real status; " +
                            "duration/sizes come from PerformanceResourceTiming " +
                            "when a query-stripped URL matched."
                    )
            )
    }

    /**
     * Page hook wrapping window.WebSocket so websocket_log can read
     * open/message/close/error events. Installed on page finish while
     * MCP is enabled (and by the tool itself for the current page);
     * sockets created before installation are not captured — reload
     * the page for full capture. Payload previews are capped text;
     * binary frames record size/type only. URLs are query-stripped.
     */
    fun webSocketHookScript(): String = """
        (function(){
          if(window.__skyMcpWsHook)return {hooked:true,existing:true,
            count:(window.__skyMcpWs||[]).length};
          try{Object.defineProperty(window,'__skyMcpWsHook',{value:true,
            writable:true,configurable:true,enumerable:false});}
          catch(e){window.__skyMcpWsHook=true;}
          if(!window.__skyMcpWs){
            try{Object.defineProperty(window,'__skyMcpWs',{value:[],
              writable:true,configurable:true,enumerable:false});}
            catch(e){window.__skyMcpWs=[];}
          }
          function strip(u){return String(u||'').split('?')[0].split('#')[0].slice(0,500);}
          function preview(d){
            if(typeof d==='string')return {kind:'text',chars:d.length,
              preview:d.slice(0,200)};
            if(d&&typeof d.size==='number')return {kind:'blob',bytes:d.size,
              type:d.type||null};
            if(d&&typeof d.byteLength==='number')return {kind:'binary',
              bytes:d.byteLength};
            return {kind:typeof d};
          }
          function push(ev){
            // Resolve the array dynamically: a reader clearing by
            // replacing window.__skyMcpWs must not orphan this closure
            // onto the old array (e2e batch4: events after clear lost).
            var log=window.__skyMcpWs=window.__skyMcpWs||[];
            ev.atMs=Date.now();log.push(ev);
            while(log.length>200)log.shift();
          }
          var Orig=window.WebSocket;
          if(!Orig)return {hooked:false,error:'WebSocket unavailable'};
          function Wrapped(url,protocols){
            var ws=protocols!==undefined?new Orig(url,protocols):new Orig(url);
            var u=strip(url);
            push({type:'open-attempt',url:u});
            ws.addEventListener('open',function(){
              push({type:'open',url:u,protocol:ws.protocol||null});});
            ws.addEventListener('message',function(e){
              var p=preview(e.data);p.type='message-in';p.url=u;push(p);});
            ws.addEventListener('close',function(e){
              push({type:'close',url:u,code:e.code,
                reason:String(e.reason||'').slice(0,200),wasClean:!!e.wasClean});});
            ws.addEventListener('error',function(){
              push({type:'error',url:u});});
            var origSend=ws.send.bind(ws);
            ws.send=function(data){
              var p=preview(data);p.type='message-out';p.url=u;push(p);
              return origSend(data);
            };
            return ws;
          }
          Wrapped.prototype=Orig.prototype;
          Wrapped.CONNECTING=Orig.CONNECTING;Wrapped.OPEN=Orig.OPEN;
          Wrapped.CLOSING=Orig.CLOSING;Wrapped.CLOSED=Orig.CLOSED;
          try{window.WebSocket=Wrapped;}catch(e){
            return {hooked:false,error:String(e)};}
          return {hooked:true,existing:false,count:window.__skyMcpWs.length};
        })()
    """.trimIndent()

    /**
     * ARGB pixels (row-major, [width]x[height], both even) to I420
     * (Y plane, then U, then V at quarter resolution), BT.601 limited
     * range — the layout MediaCodec COLOR_FormatYUV420Flexible accepts
     * as planar input on Android encoders.
     */
    fun argbToI420(pixels: IntArray, width: Int, height: Int): ByteArray {
        require(width % 2 == 0 && height % 2 == 0) { "width/height must be even" }
        require(pixels.size >= width * height) { "pixel array too small" }
        val ySize = width * height
        val uvWidth = width / 2
        val uvHeight = height / 2
        val out = ByteArray(ySize + 2 * uvWidth * uvHeight)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val px = pixels[y * width + x]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val yv = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                out[y * width + x] = yv.coerceIn(16, 235).toByte()
                if (x % 2 == 0 && y % 2 == 0) {
                    val uvIndex = (y / 2) * uvWidth + (x / 2)
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    out[ySize + uvIndex] = u.coerceIn(16, 240).toByte()
                    out[ySize + uvWidth * uvHeight + uvIndex] =
                        v.coerceIn(16, 240).toByte()
                }
            }
        }
        return out
    }
}
