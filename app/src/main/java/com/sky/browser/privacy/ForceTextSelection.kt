package com.sky.browser.privacy

/**
 * Force text selection: per-profile default with per-site overrides.
 *
 * Effective state for a host = the longest matching site override
 * (same-or-subdomain, www-insensitive), else the profile default.
 * The document-start script re-checks the same rule against
 * location.hostname, so one installed generation covers every site
 * and a site override that disables selection wins even when the
 * profile default is on (document-start origins cannot exclude a
 * single host).
 *
 * When effective, the script:
 * - forces `-webkit-user-select:text !important; user-select:text
 *   !important` (plus touch-callout) on every element;
 * - neutralizes copy/cut/contextmenu/selectstart blockers: capture
 *   listeners on window stop the event reaching page handlers
 *   (without preventDefault, so the native action still runs),
 *   inline on* handlers/attributes are cleared, and inline
 *   user-select styles / unselectable attributes are stripped as
 *   they appear.
 */
object ForceTextSelection {

    fun effective(
        profileDefault: Boolean,
        siteOverrides: Map<String, Boolean>,
        host: String?
    ): Boolean {
        val normalizedHost = HostMatching.normalizeHost(host).removePrefix("www.")
        if (normalizedHost.isBlank()) return profileDefault
        var bestDomain: String? = null
        var bestValue: Boolean? = null
        for ((domain, enabled) in siteOverrides) {
            val normalizedDomain =
                HostMatching.normalizeHost(domain).removePrefix("www.")
            if (normalizedDomain.isBlank()) continue
            if (normalizedHost == normalizedDomain ||
                normalizedHost.endsWith(".$normalizedDomain")
            ) {
                if (bestDomain == null ||
                    normalizedDomain.length > bestDomain.length
                ) {
                    bestDomain = normalizedDomain
                    bestValue = enabled
                }
            }
        }
        return bestValue ?: profileDefault
    }

    /** True when any page in this profile could be affected. */
    fun anyEnabled(
        profileDefault: Boolean,
        siteOverrides: Map<String, Boolean>
    ): Boolean = profileDefault || siteOverrides.values.any { it }

    fun script(
        profileDefault: Boolean,
        siteOverrides: Map<String, Boolean>
    ): String {
        fun jsMap(map: Map<String, Boolean>): String =
            map.entries.sortedBy { it.key }.joinToString(",", "{", "}") { (k, v) ->
                "\"${k.replace("\\", "\\\\").replace("\"", "\\\"")}\":$v"
            }
        return """
(function(){
  try {
    if (window.__skyForceSelection) return;
    var profileDefault = $profileDefault;
    var overrides = ${jsMap(siteOverrides)};
    function norm(h){ return String(h||'').toLowerCase().replace(/^www\./,''); }
    var host = norm(location.hostname);
    var best = null, bestLen = -1;
    for (var d in overrides) {
      var nd = norm(d);
      if (host === nd || host.endsWith('.' + nd)) {
        if (nd.length > bestLen) { bestLen = nd.length; best = overrides[d]; }
      }
    }
    var enabled = (best === null) ? profileDefault : best;
    if (!enabled) return;
    window.__skyForceSelection = true;
    var css = '*,*::before,*::after{-webkit-user-select:text !important;' +
      'user-select:text !important;-webkit-touch-callout:default !important;}';
    function addStyle(){
      try {
        if (document.getElementById('__sky-force-selection')) return;
        var s = document.createElement('style');
        s.id = '__sky-force-selection';
        s.textContent = css;
        (document.head || document.documentElement).appendChild(s);
      } catch(e) {}
    }
    addStyle();
    document.addEventListener('DOMContentLoaded', addStyle);
    // Neutralize blocker handlers: capture on window runs before any
    // page listener; stopPropagation keeps the event from page code
    // while the native copy/cut/menu/selection still happens.
    ['copy','cut','contextmenu','selectstart'].forEach(function(type){
      window.addEventListener(type, function(e){ e.stopPropagation(); }, true);
    });
    function clean(root){
      try {
        var els = root.querySelectorAll ? root.querySelectorAll('*') : [];
        for (var i = 0; i < els.length; i++) {
          var el = els[i];
          if (el.removeAttribute) {
            el.removeAttribute('unselectable');
            el.removeAttribute('oncopy');
            el.removeAttribute('oncut');
            el.removeAttribute('oncontextmenu');
            el.removeAttribute('onselectstart');
          }
          if (el.style && el.style.userSelect) el.style.userSelect = '';
          if (el.style && el.style.webkitUserSelect) el.style.webkitUserSelect = '';
        }
        if (document.body) {
          document.body.removeAttribute('unselectable');
          document.body.oncopy = null;
          document.body.oncut = null;
          document.body.oncontextmenu = null;
          document.body.onselectstart = null;
        }
        document.oncopy = null;
        document.oncut = null;
        document.oncontextmenu = null;
        document.onselectstart = null;
      } catch(e) {}
    }
    function start(){
      addStyle();
      clean(document);
      try {
        var pending = false;
        new MutationObserver(function(){
          if (pending) return;
          pending = true;
          setTimeout(function(){ pending = false; addStyle(); clean(document); }, 250);
        }).observe(document.documentElement, {
          subtree: true, childList: true,
          attributes: true, attributeFilter: ['style','unselectable']
        });
      } catch(e) {}
    }
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', start);
    } else {
      start();
    }
  } catch(e) {}
})();
""".trimIndent()
    }
}
