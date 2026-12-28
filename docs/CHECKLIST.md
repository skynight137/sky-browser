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
- [ ] Emulator e2e: encoded signed link + redirect chain loads;
  httpbin header still stripped on script/fetch.
