# Sky MCP server

Embedded [Model Context Protocol](https://modelcontextprotocol.io) server so an
MCP client (Claude Code, etc.) can drive Sky over LAN/Tailscale.

## Enable

Settings → **MCP SERVER** → toggle on. Default **OFF**; off = no listener.
While running, a persistent notification shows with a Stop action.

- Endpoint: `http://<device-ip>:8931/mcp` (Streamable HTTP, JSON-RPC 2.0).
  The port is user-settable in Settings (1024–65535, default 8931);
  applying a new port restarts the server, and a bind conflict stops it
  with a clear toast instead of silently keeping the old port.
- Auth: `Authorization: Bearer <pairing token>` on every request. The token is
  generated in Settings (copy button, QR, regenerate). Settings never shows it (not even masked); the token leaves only
  via Copy token / Copy client config / QR pairing. Stored AES-256-GCM
  encrypted under an AndroidKeyStore key.
- Remote access: use Tailscale (or same LAN). **Never port-forward to the
  public internet.**

## Client config

```bash
claude mcp add --transport http sky http://<device-ip>:8931/mcp \
  --header "Authorization: Bearer <TOKEN>"
```

Or `mcp.json`:

```json
{
  "mcpServers": {
    "sky": {
      "type": "http",
      "url": "http://<device-ip>:8931/mcp",
      "headers": { "Authorization": "Bearer <TOKEN>" }
    }
  }
}
```

Settings has a **Copy client config** button that fills in the real endpoint
and token.

## Tools

123 tools: `list_tabs`, `open_tab`, `close_tab`, `navigate`, `reload`,
`back`, `forward`, `get_page_text`, `get_html`, `screenshot`, `evaluate_js`,
`list_profiles`, `switch_profile`, `get_cookies`, `set_cookies`,
`activate_tab`, `click`, `type_text`, `scroll`, `wait_for`,
`query_selector`, `find_in_page`, `download`, `upload_file`, `list_history`,
`list_bookmarks`, `add_bookmark`, `network_log`, `console_log`, `press_key`,
`hover`, `drag`, `select_option`, `set_checked`, `get_attribute`,
`set_attribute`, `get_storage`, `set_storage`, `remove_storage`,
`clear_storage`, `reader_mode`, `translate`, `block_domain`,
`unblock_domain`, `list_blocked_domains`, `set_proxy`, `set_user_agent`,
`clear_data`, `get_text_content`, `inner_html`, `wait_for_navigation`,
`wait_for_network_idle`, `intercept_request`, `emulate_device`,
`set_geolocation`, `set_timezone`, `get_clipboard`, `set_clipboard`,
`dialog_handle`, `frame_query`, `shadow_dom_query`, `performance_metrics`,
`accessibility_tree`, `save_page`, `record_video`, `har_export`,
`websocket_log`, `service_worker`, `cache_storage`, `indexeddb`,
`permission_state`, `device_info`, `print_to_pdf`, `find_elements`,
`assert`, `trace`, `coverage`, `memory_snapshot`, `cpu_throttle`,
`network_throttle`, `offline_mode`, `clear_all_data`, `export_profile`,
`import_profile`, `export_profile_bundle`, `import_profile_bundle`,
`tab_group`, `reading_list`, `share_page`, `voice_search`, `qr_scan`,
`extract_links`, `extract_images`, `extract_tables`, `extract_metadata`,
`form_fill`, `swipe`, `zoom`, `media_control`, `download_manage`,
`tab_duplicate`, `selection`, `http_request`, `ssl_info`, `create_profile`,
`rename_profile`, `clone_profile`, `userscript_manage`, `element_picker`,
`named_session`, `screenshot_diff`, `ocr_screenshot`, `bulk_action`,
`page_snapshot`, `download_to_agent`, `scroll_to_element`,
`highlight_element`, `tab_search`, `bookmark_search`, `cookie_search`,
`ocr_region`, `userscript_run_once`, `page_text_diff`.

Interaction/config tools (`click`, `type_text`, `upload_file`, `press_key`,
`hover`, `drag`, `select_option`, `set_checked`, `set_attribute`,
`translate`, `set_proxy`, `set_user_agent`, `clear_data`,
`intercept_request`, `emulate_device`, `set_geolocation`, `set_timezone`,
`get_clipboard`, `set_clipboard`, `dialog_handle`, `cpu_throttle`, `network_throttle`, `offline_mode`,
`clear_all_data`, `export_profile`, `import_profile`,
`export_profile_bundle`, `import_profile_bundle` (both also need the
cookies opt-in), `tab_group`,
`reading_list` mutations, `share_page`, `voice_search`, `qr_scan`,
`form_fill`, `swipe`, `zoom` changes, `media_control` actions,
`download_manage` mutations, `tab_duplicate`, `selection` mutations,
`http_request`, `create_profile`, `rename_profile`,
`clone_profile`, `userscript_manage`, `element_picker`,
`named_session` mutations, `scroll_to_element`,
`highlight_element`, `userscript_run_once`) can mutate
pages/profile, so they share the `evaluate_js` opt-in. Storage tools and `cookie_search` share
the cookies opt-in (session data). `block_domain` refuses every request to
the domain/subdomains for the current profile. `translate` sends the page
URL to Google Translate. `set_proxy` never echoes credentials back; `type:"direct"` (or blank `proxyUrl`) clears it. Parameter aliases accepted: `translate` `targetLanguage`/`sourceLanguage`, `upload_file` `filename`/`contentBase64`, `set_proxy` `url`. `set_user_agent` applies directly to live WebViews (background-safe) and returns `appliedWebViews` + `effectiveUserAgent` readback. History/bookmark/download
tools are current-profile only (scope + lock gated, private mode excluded).
`network_log`/`console_log` are in-memory per tab, recorded only while MCP
is enabled, never for private tabs; network URLs have query strings stripped.

Batch-3 notes (honest limits): `intercept_request` rules are in-memory per
profile (pattern = substring or `*` wildcard on the full URL, mock bodies
capped at 100k chars and never echoed by `list`), enforced in
`shouldInterceptRequest`, and cleared when the MCP server stops — nothing
is persisted. `emulate_device` is an approximation: WebView has no CDP
device emulation, so exact `innerWidth` is driven through the meta
viewport (`width` + `initial-scale=deviceCssWidth/width`, polled with
scale correction; `exactWidth` in the result) plus WebView settings and
an optional user agent, re-injected on navigation until `clear=true`;
`devicePixelRatio`, observed height and touch/pointer type stay real.
Parameter aliases: `set_timezone` accepts `timezone` for `timezoneId`;
`frame_query` accepts `iframeSelector`/`frame`/`iframe`/`frameIndex`
for `frameSelector`, `innerSelector` for `selector`, `query` for `text`.
`set_geolocation`/`set_timezone` are JS-level overrides re-injected on
every navigation (timezone covers `Intl.DateTimeFormat` defaults and
`Date.getTimezoneOffset`; `Date.toString()` text is not rewritten).
`get_clipboard` may return empty while Sky is backgrounded (Android 10+
background-read restriction) or resumed without window focus (reads
require input focus, not just a resumed activity; some OEM builds such
as MIUI add a per-app clipboard-read permission). Blocked/empty reads
return diagnostics (`windowFocused`, `hasPrimaryClip`, `mimeTypes`,
`lastSetByMcp`) with an honest note, never fabricated; `set_clipboard`
reports readback `verified` when reads are permitted. `dialog_handle` policy auto-answers alert/confirm/prompt
(in-memory, last dialog recorded as type/domain/capped message);
`off`/no policy leaves the normal UI. `frame_query` is same-origin only;
cross-origin frames return a clear error result. `shadow_dom_query`
searches light DOM + open shadow roots; closed roots are unreachable.
`accessibility_tree` is a basic implicit-role/name walk, not a full AX
tree. `save_page` writes a single-file WebView web archive (`.mhtml`,
MHTML-ish) to the app-specific Downloads dir and returns path/size.
`wait_for_network_idle` uses the in-memory network log (recorded only
while MCP is enabled).

Batch-4 notes (honest limits): `screenshot` `mode=element` crops the viewport
capture after `scrollIntoView` (`clipped=true` when the element extends
past the viewport); `mode=full_page` uses `capturePicture` when it
records more than the viewport, else scroll-stitch (sticky/fixed elements
repeat per frame), capped at 10000px tall with a `truncated` flag. Both
report `blank` + `browserForeground` — background capture is Experimental,
same as `screenshot`. `record_video` captures viewport frames (durationMs
cap 10000, fps cap 10) and encodes H.264 MP4 (no audio) to the app
Downloads dir; if the encoder is unavailable it writes a JPEG frame
sequence instead and says so in `format`. `har_export` builds HAR 1.2 from
the in-memory network log (inline, or `saveToFile=true` for a `.har`
file): query strings stripped, credential headers (Authorization/Cookie/
etc.) dropped at record time, and passthrough response status/timings are
unknown (0/-1) because WebView's `shouldInterceptRequest` never sees the
response — blocked/mocked requests carry their real status, and
duration/sizes are filled only when a PerformanceResourceTiming entry
matches by query-stripped URL. `websocket_log` wraps `window.WebSocket`
(hook installed on navigation while MCP is enabled and by the tool for
the current page; sockets created before installation need a reload),
payload previews capped at 200 chars, binary frames size-only; it shares
the cookies opt-in because payloads are session data, as do
`cache_storage` and `indexeddb` (list/keys/records; delete/delete_db also
need the evaluate_js opt-in). `service_worker` reports registrations and
can `update`/`unregister` (evaluate_js opt-in). `permission_state` merges
`navigator.permissions` states with Sky's Android runtime grants.
`device_info` merges Android battery/connection APIs with navigator/screen
info and exposes no serial/IMEI/Android ID. `print_to_pdf` renders a PDF
file (A4/Letter, landscape flag) with `mode=file` (default);
`mode=dialog` opens the system print dialog instead. Android's `PrintDocumentAdapter` callbacks are
package-private, so an app cannot drive the WebView print adapter to a
file; pages are raster renders of the page capture (text not selectable,
stated in the result) and the file is verified (`%PDF` header, non-empty)
before success is reported. `find_elements`
matches visible text, implicit/explicit role, and accessible label
(aria-label/labelledby/associated label/placeholder/alt/title).
`assert` polls `text`/`visible`/`url` until `timeoutMs` and returns
`passed` + actual — a failed assertion is a result, not a tool error.

Batch-5 notes (honest limits): `trace` (`start`/`stop`/`status`) exports
Chrome Trace Event JSON built from Performance entries + the in-memory
network log — WebView has no CDP tracing, so there are no renderer
internals. `coverage` is CSS selector-match coverage against the current
DOM plus a JS script inventory; JS line coverage needs V8/CDP and is
reported unavailable, never estimated. `memory_snapshot` is a summary
(page JS heap when `performance.memory` exists, DOM counts, process
PSS/Java heap, system memory), not a heap dump. `cpu_throttle` slows
page timers/rAF by the rate factor (re-injected on navigation,
in-memory); synchronous JS speed is unchanged. `network_throttle`
enforces per-request latency at request start in
`shouldInterceptRequest`; passthrough bandwidth cannot be shaped in
WebView and `downloadKbps`/`uploadKbps` are reported not enforced.
`offline_mode` fails http(s) requests locally with 503 and sets
`navigator.onLine=false` (mock intercept still serves; service-worker
fetches may bypass). Throttle/offline state is in-memory per profile
and cleared when MCP stops. `clear_all_data` needs `confirm=true` and
clears only the current profile (history, bookmarks, downloads,
cookies, site storage, cache, shortcuts, blocked domains, tab groups;
tabs only with `includeTabs=true`, active tab kept).
`export_profile`/`import_profile` move settings/bookmarks/history/
tabs/shortcuts/blocked domains as JSON; cookies, fingerprint seed,
device-auth lock and proxy credentials are never exported, and import
always creates a new profile. `import_profile_bundle` also accepts a
`.skyprofiles.zip` multi-profile archive: `profileNames`/`profileIndices`
select entries, `overwrite=true` replaces same-name profiles (else new);
the app UI shows the same picker after the password. `export_profile_bundle`/
`import_profile_bundle` move the same data **plus cookies** (and site
exceptions, force-selection overrides, visited hosts, fingerprint
seed, proxy) as a password-encrypted `.skyprofile.zip` in app
Downloads (AES-256-GCM + PBKDF2-HmacSHA256, Sky format — not
WinZip-AES); both require the `evaluate_js` **and** cookies opt-ins,
export is current-profile only, import always creates a new unlocked
profile. Cookie hosts come from history/bookmarks/tabs/shortcuts plus
the per-profile `visited_hosts` table recorded on navigation.
Android exposes only cookie name=value per host, so restored cookies
are host-only `Path=/` with a synthesized 1-year expiry;
domain/path/HttpOnly/SameSite attributes cannot be restored. `tab_group` groups are MCP-managed
metadata persisted per profile (no native tab-group UI yet; dead tab
ids pruned). `reading_list` is the bookmarks folder `Reading List`
(list/add/remove/open; add defaults to the active tab). `share_page`
opens the system share chooser (Sky foreground required; background
activity launch is blocked by Android) — the user picks the target.
`voice_search` opens the system speech recognizer (Sky foreground,
microphone permission, user speaks) and navigates to the transcript
search unless `navigate=false`; `status` reports recognizer/permission
availability honestly. `qr_scan` decodes QR/barcodes locally with
ZXing from the current tab capture (`page`, background capture stays
Experimental), a base64 image (`image`), or a system-camera photo
(`camera`, foreground, user captures); `status` reports camera
permission. Nothing is uploaded for decoding.

Batch-6 notes (honest limits): `extract_links`/`extract_images`/
`extract_tables`/`extract_metadata`/`selection` get/`ssl_info` are
read-only page tools. `form_fill` fills by name/id/selector map in one
call and never fills or echoes password fields. `swipe` dispatches
synthetic touch events plus the equivalent scroll (native fling physics
are not reproduced). `zoom` is WebView text zoom (percent 25..500); the
layout viewport width does not change. `media_control` play can be
refused by autoplay policy, especially backgrounded — the refusal is
reported as `playError`, never faked. `download` bypasses the Confirm Downloads prompt (explicit operator
action; page-initiated downloads confirm by default, Settings →
Downloads). `download_manage` pause/resume
report `supported:false` (Android DownloadManager has no public pause
API); cancel/delete remove the record and owned file, same as the app
UI. `tab_duplicate` opens the same URL in a new tab; scroll/form state
is not copied. `http_request` runs directly from the device, not
through the WebView: no profile cookies/proxy/fingerprint are applied,
`Cookie`/`Host`/`Content-Length` request headers are refused, and
`Set-Cookie` response values are redacted to names only. `ssl_info`
reports the main-frame certificate WebView exposes (issuer, subject,
validity); chain, cipher suite and TLS version are unavailable.
Profile tools: `create_profile`/`rename_profile`/`clone_profile`
validate names (1..80 chars, no control characters; duplicates allowed,
ids are identity). Deleting a profile (`bulk_action` `delete_profiles`, or the
unlisted alias in the compact table below) requires `confirm=true`
and refuses
the active profile, a device-auth locked profile, the protected
default profile, and the last remaining profile. `clone_profile` rides
the export/import redaction: cookies, fingerprint seed, lock and proxy
credentials are never cloned; the clone gets a fresh seed and empty
cookies/storage. Export/import carries the per-profile toggles
(`antiFingerprintingEnabled`, `authCompatExceptionsEnabled`,
`hardwareNoiseEnabled`, `forceTextSelectionEnabled`). A newly created/cloned profile outside an explicit MCP
scope allowlist is reported `switched:false` instead of bypassing scope.

Cookie fidelity: `get_cookies` reads the profile's native CookieManager, so it
includes HttpOnly `name=value` pairs page JS cannot see. Android does not
expose attributes — domain/path/secure/HttpOnly/SameSite/expiry come back
`null`, never guessed. `set_cookies` accepts attributes.

Batch-7 notes (honest limits): `userscript_manage` list/install/toggle/delete
rides the app store; scripts are global across profiles, code is never
echoed back, install is capped at 500k chars, delete needs `confirm=true`,
and @grant powers stay grant-gated in the engine. `element_picker` start
arms tap-to-pick in the tab (highlight box, tap click swallowed so the page
does not navigate), status polls the picked selector/bounds/tag/text/href,
pick resolves x/y immediately; `multi=true` keeps picking (green highlights
stay, tap again toggles off, in-page Done/Cancel bar with selected-count +
selector summary, `action=done` also finishes) and status returns
`elements[]` (selector/tag/text/href/bounds per element); selectors are
verified unique in-page
(#id, unique class, else nth-of-type path). `named_session` saves the
current profile's http(s) tabs under a name (persisted per profile,
same-name overwrite), restore opens them additively or with `replace=true`
closing current normal tabs first; scroll/form state is not saved.
`screenshot_diff` baselines are in-memory captures downscaled to 360px wide
(max 8 labels, cleared on MCP stop); compare reports changedPercent plus
the changed-area bounds at that scale, height mismatches compare the
overlap and report both heights. `ocr_screenshot` is on-device ML Kit
unbundled Latin recognition in the release build (model delivered by
Play services, downloaded once from Settings > MCP server > OCR MODEL
status card with Download button + progress/error; `ocr_screenshot`
unavailable replies carry those exact steps; the bundled variant added +43MB APK
and was rejected); the F-Droid build ships a
stub and reports `available:false` honestly (ML Kit is proprietary).
Background capture limits match `screenshot` (Experimental).

## Security gates

- **Token holder = session holder.** Anyone with the token controls scoped
  profiles. Treat it like a password; regenerate if leaked.
- `evaluate_js` (plus interaction tools) and cookie tools are **separate
  opt-ins**, off by default.
- **Per-profile scope**: unchecked profiles are invisible to MCP.
- Private tabs/profile excluded unless explicitly opted in.
- Device-auth locked profiles stay locked; MCP never bypasses the lock
  (including cookie tools against a locked profile's jar).
- Navigation is http(s) or a search query only — `file:`, `data:`,
  `javascript:`, `intent:` and other explicit schemes are refused.
- `set_cookies` Domain attributes must cover the URL host; cookie tools
  take http(s) URLs and real, in-scope profile ids only.
- Non-loopback `Origin` headers are rejected (DNS-rebinding defence), and
  every method except `initialize`/`ping` needs the issued
  `Mcp-Session-Id`.
- Rate limit (240 req/min/IP), request/response size caps, audit log in
  Settings (latest calls, capped at 200).

## Background behaviour

Tools keep working while Sky is backgrounded (the foreground-service
notification stays up). Tab-host state keeps composing down to the
activity CREATED state, so a tab opened by `open_tab` in the background
still gets its WebView and can be read immediately; `open_tab` waits for
that registration and reports `loaded` plus `browserForeground`.
`list_tabs` reports `browserForeground` and a per-tab `loaded` flag.
Read tools activate and wait for an unloaded tab instead of failing
instantly. While MCP is on, keep-alive holds every tab's WebView
un-paused (faked window visibility, JS timers resumed, partial wake
lock) regardless of the background-play setting, and each tool call
re-wakes its tab before evaluating JS, navigating, or drawing a
screenshot — so async `evaluate_js` runs in the background instead of
waiting for foreground. If the activity has been destroyed entirely,
tools return a clear "Browser UI is not open" error — relaunch Sky
and retry.

Honest Android limits: the foreground service (persistent notification
with a Stop action) keeps the process and WebViews alive while MCP is
on, but it is a `dataSync` service — Android 15+ caps that type at
~6 hours per day, after which the system stops it and the toggle must
be flipped again. Doze/battery optimisation can defer network and
throttle page timers in the background (async JS still runs, slower);
exempting Sky from battery optimisation makes background driving
reliable. If the user force-stops Sky or swipes it away and the
activity is destroyed, tools return "Browser UI is not open" until Sky
is relaunched. Screenshot of a background-created tab uses an
offscreen measure/layout pass, so it renders at display size without
the window.

### Keep run Foreground (separate feature, not an MCP option)

Keep run Foreground is its own Settings feature (Settings > **Keep run
Foreground**, default off), independent of MCP: on, Sky keeps running
in the background and the active page is rendered offscreen every
2 seconds into its own foreground-service notification (big picture +
title/URL + Stop), with MCP on or off. When it is on, the MCP
`screenshot` tool reuses that fresh render, which also fixes
blank-white screenshots of static pages. Costs battery; heavy/WebGL/
video pages may render blank; dataSync ~6h/day cap, Doze, and
force-stop limits apply. Separate from device Picture-in-Picture /
split-screen.


### bulk_action

Array-parameter bulk operations scoped to the current profile
(target profiles must also be in MCP scope and unlocked):
`close_tabs` (`tabIds`), `close_other_tabs` (`keepTabId`, default
active), `move_tabs_to_profile` (`tabIds` + `targetProfileId`; URLs
reopen in the target, scroll/form state is not copied),
`delete_bookmarks` / `move_bookmarks` (`ids`, `folderName`),
`delete_history` (`ids` and/or `domains` and/or `fromMs`/`toMs`
range), `delete_downloads` / `retry_downloads` (`ids`; retry
re-queues through the download manager), `block_domains` /
`unblock_domains` (`domains`), `userscripts_enable` /
`userscripts_disable` / `userscripts_delete` (`ids`),
`delete_profiles` (`profileIds`; current/default/locked/last-remaining
skipped + reported, data erased), `export_profiles` (`profileIds` +
`password`, default current; ONE password-encrypted
`.skyprofiles.zip` archive in Downloads holding every selected
profile's bundle **including cookies** — no settings-only JSON path),
`clear_site_data`
(`domains`; cookies + site storage). Destructive actions require
`confirm=true`. The same bulk operations exist in the app UI via
long-press selection mode with an action bar (tabs, bookmarks,
history, downloads, blocked domains, user scripts, profiles,
site data).


## MCP profile scope picker

Settings > MCP server > MCP PROFILE SCOPE (last block, below OCR and
the MCP log, so a long profile list never buries the main controls):
search/filter profiles by
name, group, or id; select all / none / invert / only the active
profile; the selected count is always shown and pinned profiles sort
first. Unchecked profiles are invisible to MCP; device-auth locked
profiles stay locked even when checked.


## Batch 8

- `page_snapshot`: one-call url/title/text/links/buttons/inputs/forms.
- Selector-state waiting, grid screenshots, and profile search from
  batch 8 now live on the canonical tools below (compact surface).
- `download_to_agent`: completed download as base64, default cap 5MB,
  hard cap 10MB, refused (never truncated) above cap, sha256 included.

## Batch 9 + compact surface (123 tools)

125 + 8 new − 10 unlisted = **123 listed tools**. New in batch 9:

- `scroll_to_element`: selector + `block`/`behavior`, returns
  bounds/visible. Interaction opt-in.
- `highlight_element`: temporary outline + label overlay visible to
  the user in the page, auto-clear (`durationMs`) or `action=clear`.
  Interaction opt-in.
- `tab_search`: title/URL substring across MCP-scoped profiles
  (locked profiles skipped, private tabs excluded unless opted in).
- `bookmark_search`: title/URL/folder substring, current profile
  (same gate as `list_bookmarks`).
- `cookie_search`: cookie name/domain substring over the profile's
  known hosts (visited hosts/history/bookmarks/tabs; Android has no
  enumerate-all cookie API). `query` is required — the whole jar is
  never dumped. Cookies opt-in; values follow `get_cookies` rules,
  attributes null except `domain` = queried host.
- `ocr_region`: crop (`x`/`y`/`width`/`height`, screenshot image px,
  capture maxWidth 1440) then on-device OCR; unavailable replies
  carry the same exact steps as `ocr_screenshot`.
- `userscript_run_once`: run code once without installing (never
  persisted, code never echoed/logged). `GM_info`/`GM_log`/
  `GM_addStyle` provided; `GM_cookie` (list, current site only) only
  when the code declares `@grant GM_cookie` **and** the cookies
  opt-in is on — set/delete need an installed script. Interaction
  opt-in.
- `page_text_diff`: `capture`/`compare`/`list`/`delete` visible-text
  baselines by label (in-memory, cleared on MCP stop); compare is a
  line multiset diff with added/removed counts + capped lines.

Compacted: these names are **removed from `tools/list`** but keep
working as unlisted dispatch aliases (breaking avoidance for agents
already calling them). Prefer the canonical form in new prompts.

| Unlisted alias | Canonical |
|---|---|
| `pdf_print` | `print_to_pdf` `mode=dialog` (`mode=file` default) |
| `wait_for_selector` | `wait_for` with `selector` + `state` |
| `screenshot_element` | `screenshot` `mode=element` (+ `selector`) |
| `screenshot_full_page` | `screenshot` `mode=full_page` |
| `screenshot_grid` | `screenshot` `mode=grid` (+ `step`) |
| `profile_search` | `list_profiles` with `query` (numeric = exact/prefix) |
| `list_downloads` | `download_manage` `action=list` |
| `delete_history` | `bulk_action` `action=delete_history` |
| `delete_bookmark` | `bulk_action` `action=delete_bookmarks` |
| `delete_profile` | `bulk_action` `action=delete_profiles` |
