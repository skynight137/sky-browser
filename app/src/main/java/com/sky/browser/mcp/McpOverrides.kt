package com.sky.browser.mcp

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory per-profile page overrides for MCP batch-3 tools:
 * geolocation, timezone, JS-dialog policy, device emulation state.
 * Never persisted; cleared when the MCP server stops. Geo/timezone are
 * JS-level overrides (WebView has no CDP emulation): stored here and
 * re-injected on every page finish plus applied immediately to the
 * current tab by the tool. Script builders are pure for unit tests.
 */
object McpOverrides {

    data class Geo(val latitude: Double, val longitude: Double, val accuracy: Double)
    data class DialogState(
        val policy: String, // "accept" | "dismiss" | "off"
        val promptText: String? = null,
        val lastType: String? = null,
        val lastDomain: String? = null,
        val lastMessage: String? = null,
        val lastAtMs: Long = 0L
    )
    data class Emulation(
        val width: Int, val height: Int, val deviceScaleFactor: Double,
        val touch: Boolean, val mobile: Boolean, val userAgent: String?
    )

    private val geo = ConcurrentHashMap<String, Geo>()
    private val timezone = ConcurrentHashMap<String, String>()
    private val dialogs = ConcurrentHashMap<String, DialogState>()
    private val emulation = ConcurrentHashMap<String, Emulation>()

    fun setGeo(profileId: String, value: Geo?) {
        if (value == null) geo.remove(profileId) else geo[profileId] = value
    }
    fun geo(profileId: String): Geo? = geo[profileId]

    fun setTimezone(profileId: String, value: String?) {
        if (value == null) timezone.remove(profileId) else timezone[profileId] = value
    }
    fun timezone(profileId: String): String? = timezone[profileId]

    fun setEmulation(profileId: String, value: Emulation?) {
        if (value == null) emulation.remove(profileId) else emulation[profileId] = value
    }
    fun emulation(profileId: String): Emulation? = emulation[profileId]

    fun setDialogPolicy(profileId: String, policy: String, promptText: String?): DialogState {
        val prev = dialogs[profileId]
        val next = DialogState(
            policy = policy, promptText = promptText,
            lastType = prev?.lastType, lastDomain = prev?.lastDomain,
            lastMessage = prev?.lastMessage, lastAtMs = prev?.lastAtMs ?: 0L
        )
        dialogs[profileId] = next
        return next
    }

    fun dialogState(profileId: String): DialogState? = dialogs[profileId]

    /**
     * Decision for a JS dialog, or null to show the existing UI. Only
     * when MCP is enabled, the evaluate_js opt-in is on, and a policy is
     * set. Records the dialog (type, domain, capped message) either way
     * a policy handled it.
     */
    fun dialogDecision(
        profileId: String, type: String, url: String?, message: String?
    ): DialogState? {
        val state = McpSettings.state.value
        if (!state.enabled || !state.allowEvaluateJs) return null
        val current = dialogs[profileId] ?: return null
        if (current.policy != "accept" && current.policy != "dismiss") return null
        val recorded = current.copy(
            lastType = type,
            lastDomain = McpLog.domainOf(url ?: ""),
            lastMessage = message?.take(500),
            lastAtMs = System.currentTimeMillis()
        )
        dialogs[profileId] = recorded
        return recorded
    }

    fun clearAll() {
        geo.clear(); timezone.clear(); dialogs.clear(); emulation.clear()
    }

    /** Combined re-injection script for onPageFinished, or null if none. */
    fun injectionScript(profileId: String): String? {
        val state = McpSettings.state.value
        if (!state.enabled || !state.allowEvaluateJs) return null
        val parts = mutableListOf<String>()
        geo[profileId]?.let { parts += geolocationScript(it.latitude, it.longitude, it.accuracy) }
        timezone[profileId]?.let { parts += timezoneScript(it) }
        emulation[profileId]?.let { parts += emulationScript(it.width, 0.0, it.mobile) }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    fun geolocationScript(latitude: Double, longitude: Double, accuracy: Double): String = """
        (function(){
          var pos={coords:{latitude:$latitude,longitude:$longitude,accuracy:$accuracy,
            altitude:null,altitudeAccuracy:null,heading:null,speed:null},
            timestamp:Date.now()};
          try{
            if(!window.__skyMcpGeoOrig && navigator.geolocation){
              window.__skyMcpGeoOrig={
                getCurrentPosition:navigator.geolocation.getCurrentPosition,
                watchPosition:navigator.geolocation.watchPosition,
                clearWatch:navigator.geolocation.clearWatch};
            }
            var geo={
              getCurrentPosition:function(ok,err,opts){
                if(ok)setTimeout(function(){pos.timestamp=Date.now();ok(pos);},0);},
              watchPosition:function(ok,err,opts){
                if(ok)setTimeout(function(){pos.timestamp=Date.now();ok(pos);},0);
                return 1;},
              clearWatch:function(id){}
            };
            try{Object.defineProperty(navigator,'geolocation',{value:geo,configurable:true});}
            catch(e){navigator.geolocation=geo;}
          }catch(e){}
          return {latitude:$latitude,longitude:$longitude,accuracy:$accuracy};
        })()
    """.trimIndent()

    fun clearGeolocationScript(): String = """
        (function(){
          try{
            if(window.__skyMcpGeoOrig){
              try{Object.defineProperty(navigator,'geolocation',
                {value:window.__skyMcpGeoOrig,configurable:true});}
              catch(e){navigator.geolocation=window.__skyMcpGeoOrig;}
              delete window.__skyMcpGeoOrig;
            }
          }catch(e){}
          return {cleared:true};
        })()
    """.trimIndent()

    /**
     * Timezone override: Intl.DateTimeFormat defaults to the zone and
     * Date.getTimezoneOffset is computed for the zone via Intl parts.
     * Honest limits: Date.toString()/toLocaleString without explicit
     * options and other Intl constructors (NumberFormat etc. take no
     * timeZone) are not rewritten; a reload re-injects this.
     */
    fun timezoneScript(timezoneId: String): String {
        val tz = JSONObject.quote(timezoneId)
        return """
        (function(){
          var tz=$tz;
          try{
            if(!window.__skyMcpTzOrig){
              window.__skyMcpTzOrig={DateTimeFormat:Intl.DateTimeFormat,
                getTimezoneOffset:Date.prototype.getTimezoneOffset};
            }
            var Orig=window.__skyMcpTzOrig.DateTimeFormat;
            var Wrapped=function(locales,options){
              var opts=Object.assign({},options||{});
              if(!opts.timeZone)opts.timeZone=tz;
              return new Orig(locales,opts);
            };
            Wrapped.prototype=Orig.prototype;
            Wrapped.supportedLocalesOf=Orig.supportedLocalesOf;
            Intl.DateTimeFormat=Wrapped;
            Date.prototype.getTimezoneOffset=function(){
              try{
                var parts=new Orig('en-US',{timeZone:tz,year:'numeric',month:'2-digit',
                  day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit',
                  hourCycle:'h23'}).formatToParts(this);
                var p={};parts.forEach(function(x){p[x.type]=x.value;});
                var asUtc=Date.UTC(+p.year,+p.month-1,+p.day,+p.hour%24,+p.minute,+p.second);
                return Math.round((this.getTime()-asUtc)/60000);
              }catch(e){return window.__skyMcpTzOrig.getTimezoneOffset.call(this);}
            };
          }catch(e){}
          return {timezone:tz,
            resolved:new Intl.DateTimeFormat().resolvedOptions().timeZone,
            offsetMinutes:new Date().getTimezoneOffset()};
        })()
        """.trimIndent()
    }

    fun clearTimezoneScript(): String = """
        (function(){
          try{
            if(window.__skyMcpTzOrig){
              Intl.DateTimeFormat=window.__skyMcpTzOrig.DateTimeFormat;
              Date.prototype.getTimezoneOffset=window.__skyMcpTzOrig.getTimezoneOffset;
              delete window.__skyMcpTzOrig;
            }
          }catch(e){}
          return {cleared:true,
            resolved:new Intl.DateTimeFormat().resolvedOptions().timeZone};
        })()
    """.trimIndent()

    /**
     * Viewport-meta emulation script (approximation; no true CDP in
     * WebView). Exact innerWidth: layout width is
     * max(metaWidth, deviceCssWidth / initialScale), so initialScale
     * must be deviceCssWidth / width — the old 1/deviceScaleFactor
     * gave innerWidth 360 for width=390 at DSF 1 and 720 at DSF 2 on
     * a 360-CSS-px device. [scale] <= 0 computes it in-page from
     * screen.width (device CSS width, unaffected by viewport meta);
     * the tool passes an explicit corrected scale when polling shows
     * the observed innerWidth is still off. deviceScaleFactor cannot
     * change devicePixelRatio in WebView and is reported, not faked.
     */
    fun emulationScript(width: Int, scale: Double, mobile: Boolean): String = """
        (function(){
          var scale=$scale;
          try{
            if(!(scale>0))scale=(window.screen.width||window.innerWidth)/$width;
            var meta=document.querySelector('meta[name=viewport]');
            if(!meta){meta=document.createElement('meta');meta.name='viewport';
              (document.head||document.documentElement).appendChild(meta);}
            if(window.__skyMcpViewportOrig===undefined)
              window.__skyMcpViewportOrig=meta.getAttribute('content');
            meta.setAttribute('content','width=$width, initial-scale='+scale+
              ', minimum-scale='+scale+', maximum-scale='+scale+
              ', user-scalable=no');
          }catch(e){}
          return {innerWidth:window.innerWidth,innerHeight:window.innerHeight,
            devicePixelRatio:window.devicePixelRatio,screenWidth:window.screen.width,
            scale:scale,mobile:$mobile};
        })()
    """.trimIndent()

    fun clearEmulationScript(): String = """
        (function(){
          try{
            var meta=document.querySelector('meta[name=viewport]');
            if(meta){
              if(window.__skyMcpViewportOrig)meta.setAttribute('content',window.__skyMcpViewportOrig);
              else if(window.__skyMcpViewportOrig===null)meta.remove();
              else meta.removeAttribute('content');
            }
            delete window.__skyMcpViewportOrig;
          }catch(e){}
          return {cleared:true,innerWidth:window.innerWidth};
        })()
    """.trimIndent()

    /** Sanitize a save_page filename: basename only, safe chars, .mhtml. */
    fun sanitizeArchiveFilename(raw: String?): String {
        val base = (raw ?: "").substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_', ' ')
            .take(80)
            .ifBlank { "sky-page" }
        return if (base.lowercase().endsWith(".mhtml")) base else "$base.mhtml"
    }
}
