package com.sky.browser.privacy

/**
 * Auth / bot-check compatibility exceptions.
 *
 * Signup and login flows (GitHub + DataDome, Google, Microsoft, Apple,
 * Arkose/FunCaptcha, DataDome captcha delivery) fingerprint the page
 * aggressively: non-native canvas/WebGL/audio functions, overridden
 * navigator properties, privacy-signal globals, and enumerable JS bridge
 * objects (`Sky*Bridge`, `__sky*`) are read as automation signals and the
 * flow is hard-blocked ("unusual activity from your device or network")
 * even though the same network in a stock browser passes.
 *
 * On these hosts Sky therefore presents a clean surface: no fingerprint
 * injection, no privacy-signal overrides or headers, no cookie-banner
 * guard, no user scripts, no MCP websocket hook, and no JS bridges.
 * Everywhere else the profile's protections stay exactly as configured.
 * The per-profile `authCompatExceptionsEnabled` setting (default ON)
 * turns the whole exception list off for users who prefer protection
 * over signup compatibility.
 */
object AuthCompat {

    /** Domains whose host (or any subdomain) gets the clean surface. */
    val DOMAINS: Set<String> = setOf(
        "github.com",
        "accounts.google.com",
        "login.microsoftonline.com",
        "appleid.apple.com",
        // Arkose / FunCaptcha challenge frames.
        "arkoselabs.com",
        "funcaptcha.com",
        // DataDome challenge delivery (geo.captcha-delivery.com etc.).
        "captcha-delivery.com",
        "datadome.co"
    )

    fun isAuthCompatHost(host: String?): Boolean =
        HostMatching.hostMatchesAny(host, DOMAINS)

    fun isAuthCompatUrl(url: String?): Boolean =
        HostMatching.urlHostMatchesAny(url, DOMAINS)

    /**
     * Document-start origins for the bridge-deletion script. Origin
     * matching cannot express "everywhere except", so the fingerprint /
     * privacy / cookie scripts carry an in-script hostname guard instead;
     * this list is only for scripts that must run exclusively on
     * exception hosts.
     */
    val ORIGINS: Set<String> = DOMAINS.flatMap { domain ->
        listOf("https://$domain", "https://*.$domain")
    }.toSet()

    /**
     * JS boolean expression, true on an exception host. Injected at the
     * very top of a script so it returns before installing any override
     * or `__sky*` global — the page then sees only native functions.
     */
    fun jsHostCheck(): String {
        val list = DOMAINS.joinToString(",") { "'$it'" }
        return "(function(){try{var h=(location.hostname||'').toLowerCase()" +
            ".replace(/\\.$/,'').replace(/^www\\./,'');" +
            "var ds=[$list];" +
            "for(var i=0;i<ds.length;i++){if(h===ds[i]||h.endsWith('.'+ds[i]))return true;}" +
            "}catch(e){}return false;})()"
    }

    /** Early-return guard statement for the top of an injected script. */
    fun jsEarlyReturnGuard(): String = "if(${jsHostCheck()})return;"

    /**
     * Document-start script for exception origins only: deletes any JS
     * bridge globals a previous page generation may have injected, so
     * bot scripts cannot enumerate `Sky*Bridge` / `__skyMcp`. Native
     * `removeJavascriptInterface` (synced on navigation) is the primary
     * mechanism; this covers initial-load and redirect paths where the
     * removal lands after the interface was already injected.
     */
    fun bridgeDeletionScript(): String = """
        (function(){
          var names=['SkyMediaBridge','SkyUserScriptBridge','SkyBlobBridge','__skyMcp'];
          for(var i=0;i<names.length;i++){
            try{delete window[names[i]];}catch(e){}
            try{
              if(window[names[i]]!==undefined){
                Object.defineProperty(window,names[i],{
                  value:undefined,configurable:true,writable:true,enumerable:false
                });
              }
            }catch(e){}
          }
        })();
    """.trimIndent()
}
