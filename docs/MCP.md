# Sky MCP server

Embedded [Model Context Protocol](https://modelcontextprotocol.io) server so an
MCP client (Claude Code, etc.) can drive Sky over LAN/Tailscale.

## Enable

Settings → **MCP SERVER** → toggle on. Default **OFF**; off = no listener.
While running, a persistent notification shows with a Stop action.

- Endpoint: `http://<device-ip>:8931/mcp` (Streamable HTTP, JSON-RPC 2.0)
- Auth: `Authorization: Bearer <pairing token>` on every request. The token is
  generated in Settings (copy button, QR, regenerate). Stored AES-256-GCM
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

81 tools: `list_tabs`, `open_tab`, `close_tab`, `navigate`, `reload`, `back`,
`forward`, `get_page_text`, `get_html`, `screenshot` (PNG, downscaled,
size-capped), `evaluate_js`, `list_profiles`, `switch_profile`,
`get_cookies`, `set_cookies`, `activate_tab`, `click`, `type_text`, `scroll`,
`wait_for`, `query_selector`, `find_in_page`, `download`, `list_downloads`,
`upload_file`, `list_history`, `delete_history`, `list_bookmarks`,
`add_bookmark`, `delete_bookmark`, `network_log`, `console_log`,
`press_key`, `hover`, `drag`, `select_option`, `set_checked`,
`get_attribute`, `set_attribute`, `get_storage`, `set_storage`,
`remove_storage`, `clear_storage`, `pdf_print`, `reader_mode`, `translate`,
`block_domain`, `unblock_domain`, `list_blocked_domains`, `set_proxy`,
`set_user_agent`, `clear_data`, `get_text_content`, `inner_html`,
`wait_for_navigation`, `wait_for_network_idle`, `intercept_request`,
`emulate_device`, `set_geolocation`, `set_timezone`, `get_clipboard`,
`set_clipboard`, `dialog_handle`, `frame_query`, `shadow_dom_query`,
`performance_metrics`, `accessibility_tree`, `save_page`, `screenshot_element`,
`screenshot_full_page`, `record_video`, `har_export`, `websocket_log`,
`service_worker`, `cache_storage`, `indexeddb`, `permission_state`,
`device_info`, `print_to_pdf`, `find_elements`, `assert`.

Interaction/config tools (`click`, `type_text`, `upload_file`, `press_key`,
`hover`, `drag`, `select_option`, `set_checked`, `set_attribute`,
`translate`, `set_proxy`, `set_user_agent`, `clear_data`,
`intercept_request`, `emulate_device`, `set_geolocation`, `set_timezone`,
`get_clipboard`, `set_clipboard`, `dialog_handle`) can mutate
pages/profile, so they share the `evaluate_js` opt-in. Storage tools share
the cookies opt-in (session data). `block_domain` refuses every request to
the domain/subdomains for the current profile. `translate` sends the page
URL to Google Translate. `set_proxy` never echoes credentials back; `type:"direct"` (or blank `proxyUrl`) clears it. Parameter aliases accepted: `translate` `targetLanguage`/`sourceLanguage`, `upload_file` `filename`/`contentBase64`, `set_proxy` `url`. `delete_history` accepts `id`, exact `url` (all matches), or `all:true`. `set_user_agent` applies directly to live WebViews (background-safe) and returns `appliedWebViews` + `effectiveUserAgent` readback. History/bookmark/download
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
background-read restriction) — reported as empty with a note, never
fabricated. `dialog_handle` policy auto-answers alert/confirm/prompt
(in-memory, last dialog recorded as type/domain/capped message);
`off`/no policy leaves the normal UI. `frame_query` is same-origin only;
cross-origin frames return a clear error result. `shadow_dom_query`
searches light DOM + open shadow roots; closed roots are unreachable.
`accessibility_tree` is a basic implicit-role/name walk, not a full AX
tree. `save_page` writes a single-file WebView web archive (`.mhtml`,
MHTML-ish) to the app-specific Downloads dir and returns path/size.
`wait_for_network_idle` uses the in-memory network log (recorded only
while MCP is enabled).

Batch-4 notes (honest limits): `screenshot_element` crops the viewport
capture after `scrollIntoView` (`clipped=true` when the element extends
past the viewport); `screenshot_full_page` uses `capturePicture` when it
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
file (A4/Letter, landscape flag) — not the print dialog (`pdf_print`
remains the dialog). Android's `PrintDocumentAdapter` callbacks are
package-private, so an app cannot drive the WebView print adapter to a
file; pages are raster renders of the page capture (text not selectable,
stated in the result) and the file is verified (`%PDF` header, non-empty)
before success is reported. `find_elements`
matches visible text, implicit/explicit role, and accessible label
(aria-label/labelledby/associated label/placeholder/alt/title).
`assert` polls `text`/`visible`/`url` until `timeoutMs` and returns
`passed` + actual — a failed assertion is a result, not a tool error.

Cookie fidelity: `get_cookies` reads the profile's native CookieManager, so it
includes HttpOnly `name=value` pairs page JS cannot see. Android does not
expose attributes — domain/path/secure/HttpOnly/SameSite/expiry come back
`null`, never guessed. `set_cookies` accepts attributes.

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
