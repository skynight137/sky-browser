# Sky feature checklist

Shipped behaviour, synced per feature PR (README + docs + Settings text
+ this list move together). Dev prerelease only until Xi calls a
Latest release.

- [x] **Open links in external apps toggle** (Settings → Browser →
  Downloads & External Tools, default ON): ON = tel:/mailto:/market:/
  intent:// and app-scheme links open in their app immediately (the
  historical behaviour). OFF = the link is held in Sky's prompt first
  (Open external app / Open in Sky via the intent fallback / Copy
  link / Stay in Sky); nothing leaves Sky until the user chooses.
  The long-press "Open in external app" action is held the same way.
  Plain http(s) navigation is never held.
- [x] **Force text selection** (per profile + per site, default off):
  Profile → Edit toggle sets the profile default; Privacy Shield
  "Force text selection on this site" writes a per-site override that
  wins in either direction (subdomains covered, longest match wins,
  private-session overrides deleted at session end). Document-start
  script forces `user-select:text !important` and neutralizes
  copy/cut/contextmenu/selectstart blockers (capture stopPropagation,
  inline handlers/styles stripped). Toggling reloads the page when
  the effective state for that site flips.

- [x] **Check Update** (Settings → Updates): default source follows
  the installed build (dev installs track Beta, stable installs track
  Stable); checks only when the app is opened (1-hour throttle) and
  immediately after source/toggle change, never in the background.
  A newer build is announced once per version by system notification
  naming version + channel; the user taps to
  download (sha256-verified) and confirms the normal Android install
  prompt. No background/silent install (Xi, 2026-12-29).

## Fix — redirector/signed links stay on Chromium (after dev-57)

- [x] Main-frame (and iframe) navigation to redirector hosts
  (l.meta.ai, l.facebook.com, t.co, …) or URLs with an encoded-target /
  signature query is never re-issued for X-Requested-With stripping;
  Chromium handles URL, redirect chain and cookies byte-for-byte.
- [x] Re-issue redirect hops: cookies refreshed from the profile jar
  per hop (never forwarded cross-host), Authorization dropped
  cross-host, Referer reduced to origin cross-host / dropped on
  https→http downgrade, Location resolved byte-preserving.
- [x] Re-issue sends `Accept-Encoding: identity`; streamed response
  headers drop Content-Encoding/Content-Length/Transfer-Encoding/
  Set-Cookie (captured to jar per hop instead).
- [x] Emulator e2e: encoded signed link + redirect chain loads;
  httpbin header still stripped on script/fetch.

## Fix — header strip narrowed to auth-compat + PixelScan (after dev-65)

- [x] meta.com failed ("This page isn't available") with all-host
  re-issue; other WebView apps loaded it. Re-issue now only on
  auth-compat hosts (exception enabled) + pixelscan.net; meta.com,
  facebook.com, instagram.com, x.com, google.com and signed
  redirectors stay on Chromium untouched.
- [x] Emulator e2e dev-66 sweep: meta/facebook/instagram/x/google +
  PixelScan load (github.com opens external handler per external-app
  toggle on emulator; signed redirector proven previous batch);
  unit tests pin strip scope to auth-compat + PixelScan only.
## Item 3 — profile bundle export/import with cookies

- [x] DB v12 `visited_hosts` recorded on navigation (history write),
  backfilled from history; cleared with history/profile delete.
- [x] `.skyprofile.zip`: manifest.json + AES-256-GCM payload,
  PBKDF2-HmacSHA256 310k, password min 8 + confirm in UI.
- [x] Cookie hosts from history/bookmarks/tabs/shortcuts +
  visited_hosts; per-profile CookieManager collect/restore.
- [x] Profile Manager export (auth-gated for locked) + Import;
  import always new unlocked profile, downloads/lock excluded.
- [x] MCP `export_profile_bundle`/`import_profile_bundle`
  (114 tools, evaluate_js + cookies opt-ins).
- [x] Emulator round-trip: cookie set → export → import new
  profile → cookie back; wrong password fails cleanly.

## Item 4 — confirm download toggle (default confirm)

- [x] Settings → Downloads & External Tools → Confirm Downloads,
  default ON; prompt shows name/size/source/type/provider.
- [x] Covers http(s) built-in + external provider, data:, blob:,
  context-menu image; Cancel downloads nothing.
- [x] OFF = direct. MCP download + grant-gated GM_download bypass
  (explicit operator/script action, documented).
- [x] Emulator e2e: confirm ON dialog + Cancel/Confirm; OFF direct.
