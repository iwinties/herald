# Herald HTTPS API 2

For a first integration, pair using the commands below, then [send a card or open a camera monitor with curl](../examples/curl.md). To compare what the requests display, see the [visual examples](EXAMPLES.md).

Use the box's LAN address and configured port (default 7979). The native listener requires HTTPS (TLS 1.2 or 1.3). Routes keep the /v1 prefix. Only the optional TvOverlay-compatible listener uses plain HTTP. All paired clients have the same access. JSON bodies are UTF-8 objects. Image and clip uploads take raw bytes. Each connection serves one request.

Pair on a trusted network. Use Bash, OpenSSL, curl and jq. At first pairing, fetch the public identity without credentials and verify both reported digests against the certificate served on a second connection. Compare the displayed fingerprint with the TV before entering the code. Keep the verified public key pin alongside the token for future sessions. Keep shell tracing off.

```bash
set -eo pipefail
address=192.0.2.10:7979
box="https://$address"
compat=http://192.0.2.10:5001
info=$(curl -q --noproxy '*' --insecure -fsS "$box/v1/info")
peer=$(openssl s_client -connect "$address" </dev/null 2>/dev/null)
cert=$(openssl x509 -outform DER <<<"$peer" | sha256sum | cut -d' ' -f1)
pin=$(openssl x509 -pubkey -noout <<<"$peer" | openssl pkey -pubin -outform DER |
  openssl dgst -sha256 -binary | base64)
if ! jq -e --arg cert "$cert" --arg pin "$pin" \
    '.cert_sha256 == $cert and .pin_sha256 == $pin' <<<"$info" >/dev/null; then
  echo 'certificate mismatch' >&2
  exit 1
fi
upper=${cert^^}
printf 'Fingerprint %.4s %.4s %.4s %.4s\n' "$upper" "${upper:4}" "${upper:8}" "${upper:12}"
```

Use the verified pin for every subsequent native request. The helper reads the authorization header through a file descriptor.

```bash
herald() {
  local rc
  curl -q --noproxy '*' --insecure --pinnedpubkey "sha256//${pin:?verified pin required}" "$@" || {
    rc=$?
    if [[ $rc == 90 ]]; then echo 'certificate mismatch' >&2; fi
    return "$rc"
  }
}
auth() { printf 'Authorization: Bearer %s\n' "$HERALD_TOKEN"; }
```

## Shared checks, in order

1. Read the request line and headers (8192 bytes total). Malformed requests, duplicate Authorization headers and unsupported transfer framing return 400 `bad request`. Use Content-Length for uploads.
2. Check Content-Length before authentication or body parsing. The limit is 65536 bytes except for POST cards (1572864), POST announce (3145728), PUT clips (4194304) and PUT images (2097152). Overflow returns 413 `body too large`, even for an invalid key.
3. Authorize the client, except on the three public routes below. Missing or unknown credentials return 401 `unauthorized`. Match the Bearer scheme case-insensitively followed by one space. During shutdown authentication can return 503 `service stopped`. If refreshing the last-use timestamp fails it returns 500 `credential store failed`.
4. Resolve the route (404 `unknown path`) and method (405 `method not allowed`), then validate the request as described for that operation. A malformed JSON object returns 400 `bad json`. A short body can return 400 `bad request`. Errors use `{"ok":false,"error":"…"}` except for the separate compatibility listener. Success is HTTP 200. The two listeners share 16 connections.

Card, button, chip and request IDs and image keys match `^[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}$`. Clip keys use the same alphabet with up to 160 characters total. Category IDs match `^[a-z0-9_]{1,32}$`.

## Camera monitors

Send a single URL or an ordered list to `POST /v1/monitors`. A monitor defaults to one persistent, silent card with small rounded corners and Expand and Dismiss buttons. A repeated ID replaces the monitor and starts at its first source. Separate IDs can be visible together. Live monitors are free; adding a Pro Look or Style v3 visual override on a Free TV returns HTTP 402.

```json
{"streams":"rtsp://camera.example/live"}
```

```json
{
  "id":"outside",
  "preload":"next",
  "streams":[
    {"name":"Porch","url":"rtsp://porch.example/live","tcp":true},
    {"name":"Garden","url":"https://garden.example/live.m3u8","timeout":25}
  ],
  "style":{"placement":"bottom_right","transition_stream":"slide"}
}
```

`streams` accepts one URL, one source object, or a list of 1–16 of either. Source objects use the video fields `url`, `whep`, `webrtc`, `mjpeg` or `snapshot` (exactly one source), `tcp`, `timeout`, `muted`, `decoder`, `buffer_ms`, `cert_sha256`, optional `headers` (on `mjpeg` and `snapshot` sources) and timestamped `preview`, plus an optional display `name`. WebRTC, MJPEG and snapshot sources are never preloaded. Card fields `id` (default `monitor`), `category`, `title`, `look`, `icon` and `style` are optional. Source names take precedence over the shared title. All sources must validate before an existing card is replaced.

A monitor shows its feeds in one of three modes.

| Field | Values | Default |
|---|---|---|
| `mode` | `single` shows one feed, `rotate` advances to the next feed on its own, `wall` shows several feeds at once in a grid | `single` |
| `interval` | 5–600 seconds between automatic advances. Not with `single`. | 15 for `rotate`; manual for `wall` |
| `max` | 1–9 feeds per wall page. Wall only. | 4 |
| `buttons` | 1–3 card buttons replacing Expand and Dismiss, with exactly one `dismiss` and at most one `expand`. Event buttons keep the monitor open (unless `keep: false`) and their `card.button` adds `mode` and `stream_index`. | Expand, Dismiss |
| `start` | `minimized` (corner) or `expanded` (full screen). HUD monitors open minimized. | `minimized` |

A wall shows up to `max` feeds in a grid (1×1, 2×1, 2×2, 3×2 or 3×3) and defaults to the large card size. With more feeds than `max`, Left and Right page through them, and an `interval` pages automatically. Wall feeds are always muted and may be URL, `whep`, `webrtc`, `mjpeg` or `snapshot` sources. Until a feed's first live frame its cell shows a still: the source's timestamped `preview` (fetched when the wall arrives and shown for up to 120 seconds) or, for a URL feed whose page has been on screen, the frame it showed when the page left, labelled **Last seen** with its time. A `whep`, `webrtc`, `mjpeg` or `snapshot` cell has no last frame until it plays, so it shows its preview while that is recent and Connecting… otherwise. While a feed plays, the cell keeps a small copy of a healthy frame every 5 seconds (a `whep` or `webrtc` page sends one when it can count frames). A feed that stops delivering frames shows Reconnecting… after 4 seconds (7 seconds for `whep`, `webrtc`, `mjpeg` and `snapshot` sources) over that frame, labelled **Last seen** with its time, so a frozen or half-decoded picture is never left on screen; after 30 seconds the attempt ends. A failed feed keeps its still and tries again after 5, 15 and 30 seconds, then every minute, while the monitor stays open; the others keep playing. A rotating monitor restarts its timer when you press Left or Right. `preload` must be `on_demand` for a wall and defaults to `next` for `rotate`. The 1–9 setting controls the page size, and practical playback capacity depends on the TV, codec, resolution, frame rate and foreground video.

```json
{"id":"outside","mode":"wall","max":4,"start":"expanded","streams":["rtsp://porch.example/live","rtsp://garden.example/live","rtsp://drive.example/live"]}
```

`preload` controls which sources each TV opens while the monitor is visible.

| Value | Connections per monitor |
|---|---|
| `on_demand` (default) | Opens the selected feed. Leaving a feed closes its player. |
| `next` | Also prepares the next feed in the last browsing direction, wrapping at either end. Initially looks ahead to the right. |
| `all` | Tries to keep every feed running. Starts the selected feed first, then prepares the others one at a time. |

Standbys are silent. Preloading costs bandwidth and may keep battery cameras awake. Multiple TVs can open separate sessions. Camera session limits, expiring URLs and available TV decoders can still delay a switch. An unavailable standby can be opened on selection. Dismissal, replacement and receiver screen-off release the players. Parking the remote leaves the monitor visible and its preload policy active.

Left and Right cycle through the feeds. Down selects the action row and Up returns to browsing. Back minimizes an expanded monitor. From an independent corner monitor, Back releases the remote to the TV program while the video remains visible. While parked the overlay receives no D-pad keys. Left, Right and OK belong to the underlying app. Send `POST /v1/monitors/focus` with `{}` to focus the last-used visible monitor, or `POST /v1/monitors/{id}/focus` for a particular monitor. This preserves the selected feed and its player. Focus returns 404 for an unknown monitor or 409 when the monitor cannot take focus. Use `GET /v1/cards/{id}` for the zero-based `stream_index`, `stream_count` and `focused` flag on active monitors. Use `DELETE /v1/cards/{id}` to dismiss.

#### `POST /v1/monitors/{id}/select`

Switches a monitor to one of its feeds without the remote. The body is `{"index": n}` with the zero-based position of the feed in `streams` and nothing else. It works on a monitor that is on screen, waiting, or hidden in the HUD (a hidden monitor opens at that feed later). Selecting the feed already shown leaves its player running. A rotating monitor restarts its timer, the same as Left and Right. The answer is the card's `ok`, `id`, `category`, `state` and `reason` plus `stream_index`. Errors: 400 `bad index` for a missing, extra, fractional or out-of-range index, 404 `unknown monitor` when no monitor has that ID, and 409 `wall monitor` for a wall. Needs `monitor_select_v1` and Herald Pro; without Pro the TV answers 402 `Herald Pro required for switching monitor feeds`.

Both editions support the focus and HUD endpoints without Android Accessibility. In the remote-shortcut edition, users can also enable Hold Back to focus the last parked monitor on supported TVs. [Remote shortcut defaults](SETUP.md#focus-a-camera-monitor-with-the-remote)

### Status overlay (HUD)

Set `display.clock_visibility` and `display.chip_visibility` independently through `PUT /v1/settings`. Both accept `always` (default), `with_cards`, or `on_demand`. Enable the clock with `display.clock_enabled`.

While the HUD is open and no card has the remote, a **Close HUD · Back** hint styled from `display.chip_look` holds the remote at the bottom of the screen. Set `display.hud_close_visibility` to `briefly` to fade it 4 seconds after it appears, or `never` to keep it hidden (default `always`). Back still closes the HUD. Another key only shows a faded `briefly` hint again, so it never acts while hidden.

Set `display.hud_on_card` to control what happens when an interactive card arrives while the HUD is open: `pause` (default) temporarily hides the HUD and restores it (including the HUD monitor's feed and expanded state) once the card clears; `keep` keeps the HUD open alongside the card (pressing Back dismisses the incoming card first and returns focus to the HUD); `close` dismisses the HUD immediately. Same-category `stacking: replace` cards never evict an open camera monitor.

Clock display options also include `display.clock_pill` (boolean, wraps the clock in a pill styled with `display.chip_look`), `display.clock_date` (`none`, `short`, `full`), and `display.clock_seconds` (boolean). Status chip bars accept `display.chip_max_visible` (1–10, default `5`) and `display.chip_layout` (`row`, `column`, or `grid`).

A paired client can read `GET /v1/hud` or send `PUT /v1/hud` with exactly `{"open":true}` or `{"open":false}`. For a closed HUD with an armed monitor, the response is `{"ok":true,"open":false,"paused":false,"monitor_state":"hidden"}`. Repeating a request is safe. `open` tracks the visible manual session; `paused` is true when `display.hud_on_card` is `pause` and the HUD is waiting for an incoming interactive card to clear. The monitor state is `none`, `hidden`, `waiting` for admission, or `visible`. An empty HUD, sleeping TV, missing overlay permission or unavailable focus returns 409 on open. Closing works even while asleep and cancels a paused HUD.

Send `"visibility":"hud"` in a monitor request to arm one camera monitor per TV. Its default visibility is `independent`. A HUD monitor waits for an open session and a free slot. Back from the corner hides it and releases all streams, including preloaded ones. Opening again reconnects at the selected feed. Named focus can reveal it directly when a slot is available. Reuse the ID to replace expired URLs or change the mode: an open monitor (independent or HUD) stays open, expanded if it was, focused if it was, with the same button selected. Delete it before arming a different ID. Clear, Dismiss, expiry, or stopping the receiver removes the definition. [Shell example](../examples/curl.md#open-a-status-overlay)

### WebRTC sources

`video.whep` is an http(s) WHEP endpoint (go2rtc `/api/webrtc?src=<name>`, Frigate, MediaMTX). The TV loads the player page with the endpoint's origin as its base URL (same-origin POST, so no CORS configuration is required) and splits any `user:pass@` credentials in the URL into an `Authorization: Basic` header. When the server returns a session `Location` on the same scheme, host and port as `video.whep`, the TV sends DELETE to it (with the same `Authorization` header when present, without following redirects) when the player closes, also when the player closed while the POST was still waiting for its answer (up to 20 seconds). A relative `Location` is resolved against the URL that answered. All-WebRTC/WHEP camera wall pages with two or more tiles sharing at most one WHEP origin render inside a single shared WebView to save TV memory. `video.webrtc` lets a paired client broker a camera session: `token` (22–64 characters of `A–Z a–z 0–9 _ -`), `ice_servers` (up to 8 RTCIceServer objects) and an optional `data_channel` name. When the player is ready the TV emits `video.offer`. The client reads the offer and posts the camera's answer and candidates in order, each with the offer's `attempt`. Home Assistant's integration does this for `video.camera` entities that support WebRTC. Candidates that arrive before the answer wait on the TV until the answer is applied.

### MJPEG, snapshot and decoder options

`video.mjpeg` and `video.snapshot` take an `http` or `https` URL (optional `user:pass@` sent as `Authorization: Basic`) and render frames into a zero-video-decoder `ImageView` (MJPEG `multipart/x-mixed-replace` streams apply UI backpressure and wall fps/dimension caps to drop stale frames on slow TVs; `snapshot` polls once per second). Optional `video.headers` (only next to `mjpeg` or `snapshot`; needs `media_headers_v1`) sends up to 8 custom HTTP headers (names 1 to 64 RFC token characters, no case-insensitive duplicates; values up to 2048 printable ASCII or tab characters with no CR/LF; total name plus value length up to 4096 characters). Forbidden hop-by-hop and framing names (`Host`, `Content-Length`, `Transfer-Encoding`, `Connection`, `Keep-Alive`, `Upgrade`, `TE`, `Trailer`, `Proxy-Connection`, `Expect`) are rejected with 400 `bad video`. A custom `Authorization` header overrides URL `user:pass@` Basic auth. Cross-origin redirects strip both URL Basic auth and all caller headers, and header values are never logged or returned by `/v1/status`, `/v1/cards`, `/v1/cards/{id}`, or `/v1/events`. Plain `http(s)` URLs in `video.url` without a video/playlist file extension are probed off the main thread and handed straight to the MJPEG/snapshot player when the server responds with `multipart/x-mixed-replace` or `image/*`. Optional `video.decoder` (`auto`, `hardware`, `software`) overrides the TV's `display.video_decoder` setting: `auto` (default) and `hardware` try hardware decoding first and automatically fall back to software decoding with a fresh `TextureView` on decode errors or stalls, while `software` skips hardware decoding up front (ExoPlayer also retries muted on audio sink/codec errors). Optional `video.buffer_ms` (`100`–`10000`) tunes ExoPlayer's start buffer (default `250` ms start / `500` ms rebuffer). Both `video.decoder` and `video.buffer_ms` require TV app 0.7.1+.

A token belongs to the paired client whose card, monitor or announcement request carried it. Each client's tokens are separate: the same value from another client is that client's own token, and the signaling routes answer 404 for a token the asking client did not send. The `video.offer`, `video.closed` and `video.retired` events go only to that client, never to MQTT. Cards and announcements sent over MQTT or ntfy cannot carry a `webrtc` source. Each time a player opens for the token it gets a new `attempt`, so an answer meant for an earlier attempt gets 409 `stale attempt`. When no card or monitor can play the token any more, the TV emits `video.retired`; close its camera session and forget the token. That includes a request the TV refuses or a card it skips, so their tokens retire at once. A monitor keeps its sources' tokens until the monitor ends, also when it is replaced under the same ID; an announcement keeps its card's tokens until its job ends. A TV holds up to 256 tokens across all clients and answers 429 `too many cameras` beyond that.

| Route | Request | Success | Errors |
|---|---|---|---|
| `GET /v1/webrtc` | — | `ok`, `stream` (the receiver run, as in status), `tokens`: each live token this client owns, with the `attempt` whose offer is ready or null | — |
| `GET /v1/webrtc/<token>` | — | `ok`, `sdp`, `attempt`, `muted` | 404 `unknown token`, 409 `try later` before the offer exists |
| `POST /v1/webrtc/<token>` | `attempt` plus one of `answer` (sdp), `candidate` with `sdpMid` and `sdpMLineIndex`, or `error` (code) | `ok` | 404 `unknown token`, 409 `stale attempt`, 400 `bad webrtc` |

A TV older than this API answers 404 to GET /v1/webrtc; clients skip reconciling with it.

## Pairing and device identity

The box generates its UUID at first start. Discovery names can change. Pairing uses a six-digit on-screen code valid for 120 seconds. One code may be active at a time. Cancelling it or entering a fifth wrong code starts a 60-second lockout. Restarting the service discards the code. A successful pairing removes it and displays the client name for five seconds.

A network-started code appears in its own non-focusable overlay and binds to the trimmed client name. A code started under **Pairing & clients → Pair an app or script** takes its client name at finish. A TV-started code stays valid until it times out, also after you leave the pairing screen, and shows again when you come back. The code stays out of card history, events, backups and MQTT. Save the token returned at finish on the client. The box stores its SHA-256 digest, name and timestamps. Tokens contain 32 random bytes encoded as unpadded base64url. Up to 16 clients may pair; use the TV to remove a named client.

### `GET /v1/info`

| Request | Success | Route errors in check order |
|---|---|---|
| Public. No fields. | `ok`, `app` (`herald`), `version`, `edition` (`standard`, `remote_shortcut`, or `play`), `api` (2), `tls` (true), `cert_sha256` (64 lowercase hex digits, SHA-256 of the DER certificate), `pin_sha256` (44-character standard base64 SHA-256 of its DER SubjectPublicKeyInfo), `id` (UUID), `name`, `model`, `pairing` (allowed). | Shared checks. |

```bash
herald -sS "$box/v1/info"
```

### `POST /v1/pair/start`

| Request | Success | Route errors in check order |
|---|---|---|
| Public. `client` is a trimmed string of 1–64 Unicode code points. | `{"ok":true,"expires_in":120}` | 400 `bad json`, 400 `bad client`, 503 `service stopped`, 403 `pairing disabled`, 409 `too many clients`, `pairing in progress`, `screen off`, `overlay not allowed`, 429 `try later`. Window creation can also return 409 `overlay not allowed`. A code started on the TV (**Pairing & clients → Pair an app or script**) answers `pairing in progress` first, so a client can finish pairing with that code while overlay permission is missing, for example on Fire TV. |

```bash
herald -sS -X POST "$box/v1/pair/start" --json '{"client":"Console"}'
```

### `POST /v1/pair/finish`

| Request | Success | Route errors in check order |
|---|---|---|
| Public. `client` as above, `code` as a six-character string (keep leading zeros). | `ok`, `token`, `id` (device UUID). | 400 `bad json`, 503 `service stopped`, 400 `bad client`, 410 `pairing expired` on first finish after expiry, 404 `no pairing` if absent, 409 `too many clients`, 403 `wrong code` for mismatched code or client. Persisting credentials or lockout can return 500 `credential store failed`. |

```bash
read -rs -p 'Code shown on TV: ' code; printf '\n'
HERALD_TOKEN=$(printf '%s' "$code" | jq -Rs '{client:"Console",code:.}' |
  herald -fsS "$box/v1/pair/finish" --json @- | jq -er .token)
unset code
```

### `GET /v1/clients`

| Request | Success | Route errors in check order |
|---|---|---|
| Paired client. | `clients` contains `client`, `created` and `last_used` (epoch seconds). Last use is persisted at most once per 60 seconds. | Shared checks. |

```bash
herald -sS -H @<(auth) "$box/v1/clients"
```

### `DELETE /v1/clients/self`

| Request | Success | Route errors in check order |
|---|---|---|
| Revoke the credential used for this request. | `{"ok":true}` | 500 `credential store failed`. |

```bash
herald -sS -H @<(auth) -X DELETE "$box/v1/clients/self"
```

### `GET /v1/status`

| Request | Success | Route errors in check order |
|---|---|---|
| No fields. | `ok`, `version`, `api`, `id`, `name` plus the fields below. | 500 `store failed` if pruning expired chips fails. |

```bash
herald -sS -H @<(auth) "$box/v1/status"
```

| Status field | Meaning |
|---|---|
| `id`, `name` | Stable Herald receiver UUID and configured TV name. Use these locally to match a paired receiver. |
| `chip_actions_v1` | True when the receiver supports chip buttons, focus and tooltip styling, and `outside_until`. |
| `style_v2` | True when the receiver supports extended camera/card/chip style fields (`camera_header`, `live_badge`, `camera_buttons`, `wall_labels`, `media_fit`, `padding`, `image_position`, `max_lines`, `text_align`, `progress_bar`, `chip_size`, `chip_padding`, `chip_gap`) and display options (`clock_pill`, `clock_date`, `clock_seconds`, `chip_max_visible`, `chip_layout`, `hud_close_visibility: never`, `hud_on_card`). |
| `style_v3` | True when the receiver supports visual primitives (`blur`, `surface`, `frame_accent`, `edge_glow`, `layout: edge_glow`), `audio_focus`, `display.dnd`, `hud_open`, `hud_idle_timeout`, per-position chip bar maps (`chip_layouts`, `chip_docks`, `chip_dock_titles`, `chip_dock_clocks`, `chip_dock_colors`, `chip_dock_opacities`, `chip_dock_transitions`), countdown chips, stateful control chips (`variant`: `tile`/`square`/`quick_control`/`icon`/`compact`, `indicator`, `sublabel`, `order`, `meter`, `icon_animation`, `badge`, `tile_size`, `on_color`, `button.step`, `button.confirm`), `metrics` cards, and `web` widget cards. |
| `style_v4` | True when the receiver supports the camera icon button options `camera_icon_buttons` and `camera_icon_opacity`. |
| `style_v5` | True when the receiver accepts `#AARRGGBB` colors (alpha first) on every color field. |
| `focus_hold_v1` | True when the receiver accepts the `focus_while_shown` style key. |
| `monitor_select_v1` | True when the receiver accepts `POST /v1/monitors/{id}/select`. |
| `media_headers_v1` | True when the receiver accepts `headers` on `image.url`, `video.mjpeg`, `video.snapshot`, and `video.preview.url`. |
| `animated_gif_v1` | True on Android 9+ (API 28+) receivers that animate GIF image cards; false on Android 8 where the first frame displays as a still. |
| `gradient_stops_v1` | True when the receiver accepts `gradient_stops` in a Look, category, card, monitor or chip style. |
| `focus_ring_v1` | True when the receiver accepts the `focus_ring` style key. |
| `shortcut_status_v1` | True when the receiver reports `remote_shortcut` on the remote-shortcut edition. |
| `remote_keys_v1` | Remote-shortcut edition only. True when the receiver has the [remote keys](#remote-keys) routes. |
| `tv_state_v1` | True on the remote-shortcut edition (`remote_shortcut`) where foreground app and now-playing tracking are available; false on the standard and Google Play editions. |
| `tv_control_v1` | True when the receiver supports TV app listing, app launch, deep links, and media/volume/navigation routes. |
| `pro`, `pro_source`, `pro_deactivated` | Whether Herald Pro is active on this TV, its source (`free`, `license`, or `play`), and whether Pro was explicitly deactivated locally on the TV (tells Home Assistant not to auto-repush a household license). |
| `edition` | Installed Herald build edition: `standard`, `remote_shortcut`, or `play`. Used by Home Assistant's opt-in LAN ADB updater to download the exact matching APK edition and skip Play builds. |
| `hud_open` | True while the TV's status overlay (HUD) is currently open. |
| `video_schemes` | URL schemes a card `video` or monitor source may use: `http`, `https`, `rtsp` and, from 0.6.2, `rtsps`. |
| `video_transports` | Video source transports supported by this TV: `direct`, `webrtc`, `whep`, `mjpeg`, `snapshot`, and `fallback` when it accepts `video.fallback`. |
| `api`, `tls_failures` | API version 2 and number of failed or timed-out native TLS handshakes since service start. |
| `stream`, `event_seq` | Random 16-hex service-start ID and latest event sequence. Use together as a cursor. |
| `screen_on`, `overlay_allowed`, `battery_exempt`, `tts_ready` | Screen interactive, permission to draw, exemption from battery optimization and speech engine readiness. |
| `remote_shortcut` | Remote-shortcut edition only. `mode` (`off`, `mute`, `hold_back` or `hold_ok`), `target` (`hud` or `monitor`), `enabled` (Android lists Herald's Accessibility service as on), `bound` (Android has connected it), `filtering` (it is asking Android for remote keys right now), `keys` (learned remote keys stored) and `active` (learned keys that run now: all of them with Herald Pro, otherwise the one free HUD or monitor action). |
| `outputs`, `audio_busy`, `last_audio` | Available `speaker` and/or `tv`, audio worker busy flag, and latest audio status string (initially `none`, e.g. `said`, `played <key>`, `played voice`, `error voice`). |
| `temp_files`, `clips`, `images`, `chips` | Temporary speech/voice files and counts of cached clips, cached pictures and unexpired chips. |
| `sound_playing`, `quiet_seconds` | Advisory external sound and whole seconds since the latest eligible true sample (initially since startup). |
| `cards_visible`, `cards_queued`, `last_card` | Showing count, queued plus waiting count, and latest card lifecycle summary with id, category and state. |
| `last_camera` | Latest video card since receiver start. Includes card state and end reason, elapsed milliseconds to window display, visible still, first frame and failure when observed, the `failure` reason as in `card.media`, `fallback` when the backup view took over, and preview and playback outcomes. An `rtsp` or `rtsps` card also reports `rtsp_setup` (`complete`, `cleaned`, `profile`, `cached`, `added` or `failed`), `rtsp_setup_ms` when the TV probed the stream for a missing setup, `rtsp_setup_failure` (`timeout`, `closed`, `login` or `other`) when that failed, and `rtsp_audio_dropped` when it dropped an audio track the player cannot use. |
| `last_stop` | null, or the latest unexpected end of the service: `reason` (Android exit reason such as `low memory`, `crash`, `force stopped`, or `stopped unexpectedly` before Android 11), `at` (epoch seconds) and `restart` (`boot`, `update`, `setup`, `shell`, `open`, `watchdog`, `system`). |
| `ntfy` | Worst subscription status: `unauthorized`, `error`, `connecting`, `connected`, or `off` when there are no active subscriptions. |
| `settings_revision`, `mqtt`, `compat` | Current revision, broker status (`off`, `connecting`, `connected`, `error`), compatibility listener (`off`, `listening`, `port in use`). |
| `tv` | TV state and capability summary: `usage_stats_supported`, `usage_stats_allowed`, `notification_listener_supported`, `notification_listener_connected`, `app_launch_supported`, `volume_fixed`, `navigation_supported`, `app` (`{"package", "label"}` or `null`), and `media` (`{"package", "label", "state", "title", "artist", "album", "duration_ms", "position_ms", "updated_at_ms", "playback_speed", "artwork_hash", "artwork_url"}` or `null`). |

Lifecycle and media events for the latest video card can also carry its `camera` summary. Times start at card acceptance. A reused window has `reused_window: true`. The first frame time survives expiry or a later playback failure.

Herald samples Android media activity every two seconds. Two consecutive eligible true samples set `sound_playing`; three false samples clear it. A platform read failure is skipped. Samples during Herald's own playback and the second following its last sound are ignored and preserve the pending streak. Audio jobs own the signal after preparation, card sounds share the worker, and each unmuted video counts from its first audio position advance. Use this signal for card eligibility and button focus.

### `GET /v1/events`

| Request | Success | Route errors in check order |
|---|---|---|
| `after` is a nonnegative decimal sequence, `wait` an integer 0–30 seconds. Both default to 0. | `ok`, `stream`, `events`, `seq`, `gap`, `reset`. | 400 `bad query` for invalid fields, values or overflow, 429 `too many waiters` (four simultaneous waiters). |

```bash
herald -sS -H @<(auth) "$box/v1/events?after=0&wait=25"
```

Each stream starts at sequence 1 and retains 256 events. Each event contains `seq`, `time` (epoch milliseconds), `type` and the fields below. Start at status.event_seq for new events only. Advance to the reply's `seq`. An `after` ahead of the current sequence gives an immediate empty batch with `reset:true`. A cursor older than the oldest retained event minus one gives `gap:true`. Refresh status on gap, reset or stream change.

| Type | Additional fields |
|---|---|
| `card.shown` | `id`, `category`, `ms` from acceptance to window addition |
| `card.updated` | `id` |
| `card.ended` | `id`, `reason` = expired, cleared, replaced, dismissed, button, capped, stopped or failed |
| `card.skipped` | `id`, `reason` = screen_off, dnd, hidden, night or over_playback (disabled is reserved) |
| `hud` | `open` (boolean), emitted when the TV HUD opens or closes |
| `chip.button` | `id` (chip), `button` (action ID, or `step_up` / `step_down` for remote step presses on chips with `button.step: true`), optional `occurrence` from the publisher |
| `card.button` | `id`, `button` (selected button ID); a monitor's also `mode` and `stream_index` |
| `remote.key` | `key` (learned key ID), `name`, `gesture` = single_press, multi_press, long_press_start or long_press_end, and `count` (2) on multi_press. Sent only for gestures set to `event`, which needs Herald Pro. |
| `remote_keys.changed` | `revision` of the saved remote key list |
| `card.media` | `id`, `kind` image or video, `state` shown (image), playing (first video frame) or failed, `ms` since acceptance. Video failure after rendering includes `after_first_frame:true`. A video failure with a known cause includes `failure`: host, connect, timeout, login, not_found, status, format, decode, audio, no_picture, webrtc, relay, certificate (an `rtsps` certificate was refused) or tls (the TLS connection failed). After a switch to `video.fallback`, events include `fallback` with the first source's failure reason (or `unknown`). |
| `video.offer` | `id`, `token`, `attempt`: a `webrtc` source has a WebRTC offer ready at `GET /v1/webrtc/<token>`. Sent only to the client that owns the token. |
| `video.closed` | `id`, `token`, `attempt`: the player for that attempt was released. Close the camera session. A monitor may open the token again. Owner only. |
| `video.retired` | `tokens`: no card or monitor can play these tokens any more. Close their sessions and forget them. Owner only. |
| `announce.started` | `job` |
| `announce.ended` | `job`, `result` = played, error or stopped, `voice_at` = epoch milliseconds when voice playback started or null if it never started |
| `screen`, `sound` | `on` (screen) or `playing` (sound), boolean |
| `settings.changed` | `revision` |
| `client.paired`, `client.removed` | `client` name |
| `tv.app` | `package`, `label`; emitted when the foreground app changes (polled every 2000 ms while the screen is on). |
| `tv.media` | `active` (boolean), `state`, plus now-playing metadata (`package`, `label`, `title`, `artist`, `album`, `duration_ms`, `position_ms`, `updated_at_ms`, `playback_speed`, `artwork_hash`, `artwork_url`) when `active` is `true`, or `active: false, state: "idle"` when all sessions end. Debounced by 500 ms; position-only updates do not emit events. |

## Cards and cached pictures

### `POST /v1/cards`

| Request | Success | Route errors in check order |
|---|---|---|
| Card object described below. At least one nonblank `title` or `message`, or an `image`, `video`, `metrics` or `web` body. | `ok`, `id`, effective `category`, `state` (showing, queued, waiting, skipped, ended or pending_voice), `reason` (null or lifecycle reason). | 400 `bad json`, `bad id`, `bad category`, `empty card`, `bad image`, `bad video`, `bad metrics`, `bad web`, `bad buttons`, `bad priority`, `bad look`, `bad style`, then the spoken-card checks below when applicable. 402 Herald Pro required (for `metrics`, `web`, Pro Looks, or v3 visual effects). Board refusals are 409 `overlay not allowed`, 429 `too many cards`. |

```bash
herald -sS -H @<(auth) -X POST "$box/v1/cards" --json '{"id":"notice","message":"Update ready"}'
```

### `GET /v1/cards`

| Request | Success | Route errors in check order |
|---|---|---|
| No fields. | `cards` array of active cards with `id`, `category`, `state`, `priority`, `remaining_s` (null while queued, waiting or showing without an expiry timer). | Shared checks. |

```bash
herald -sS -H @<(auth) "$box/v1/cards"
```

### `GET /v1/cards/<id>`

| Request | Success | Route errors in check order |
|---|---|---|
| Path ID. | `ok`, `id`, `category`, `state`, `reason`, `button` (null until selected). Includes `ended` and `skipped` history for 600 seconds, up to 64 recent records. | 404 `unknown card`. |

```bash
herald -sS -H @<(auth) "$box/v1/cards/notice"
```

### `DELETE /v1/cards/<id>`

| Request | Success | Route errors in check order |
|---|---|---|
| Path ID. Safe to repeat. | `ok`, `found` is true if an active card or pending reservation was removed. | Shared checks. |

```bash
herald -sS -H @<(auth) -X DELETE "$box/v1/cards/notice"
```

### `POST /v1/cards/clear`

| Request | Success | Route errors in check order |
|---|---|---|
| Select `category` or `all:true`. Clears matching active cards (including queued and waiting) and pending reservations. | `ok`, `cleared` counts distinct IDs across both. | 400 `bad json` for missing, invalid or conflicting selector. |

```bash
herald -sS -H @<(auth) -X POST "$box/v1/cards/clear" --json '{"category":"general"}'
```

### `GET /v1/images/<key>`

| Request | Success | Route errors in check order |
|---|---|---|
| Path image key. | `ok`, `size` in bytes. Metadata only. | 400 `bad key`, 404 `not cached`. |

```bash
herald -sS -H @<(auth) "$box/v1/images/badge"
```

### `PUT /v1/images/<key>`

| Request | Success | Route errors in check order |
|---|---|---|
| Raw bitmap file, up to 2097152 bytes. The 64-key cache evicts the least recently used picture. | `ok`, `size` in bytes. | 413 `body too large` before 400 `bad key`, `empty body`, `bad image`, then 500 `store failed`. |

```bash
herald -sS -H @<(auth) -X PUT "$box/v1/images/badge" --data-binary @badge.png
```

| Card field | Values and behavior |
|---|---|
| `id`, `category` | ID defaults to random 16 hex. Category defaults to `general`; unknown valid category IDs also resolve to `general`. |
| `title`, `message`, `from` | Strings truncated without splitting a surrogate pair at 120, 1000 and 40 UTF-16 code units. Sender displays as “From …”. |
| `image` | Exactly one of `icon` (e.g. `mdi:garage-open`, drawn locally), `key`, `url` (HTTP/S, 2097152 bytes, 5 s; optional `headers` map with the same bounds, forbidden names, and redaction rules as `video.headers`, redirects disabled, needs `media_headers_v1`) or `data` (base64, 1048576 decoded bytes). Multi-frame GIFs via `url`, `key`, or `data` animate on Android 9+ (API 28+) up to 120 frames and 1920x1080 canvas, downscaled to at most 720 px edge and 518,400 pixels per frame, and pause while hidden or retiring; Android 8 and out-of-bounds GIFs show the first frame as a still, under the same 2 MiB upload/fetch and 1 MiB inline base64 limits. Fetch at acceptance even if waiting. A cache miss, failed fetch or undecodable inline picture leaves the card up and emits image failed. No fetch retry. |
| `video` | Exactly one source: `url` (RTSP, RTSPS, HTTP/S progressive, HLS or DASH), `whep`, `webrtc` (see [WebRTC sources](#webrtc-sources)), `mjpeg` or `snapshot` (see [MJPEG, snapshot and decoder options](#mjpeg-snapshot-and-decoder-options)). Optional booleans `tcp` (force RTP over TCP, default true. Set false to try UDP first; RTSPS always carries RTP inside its TLS connection), `muted` (defaults according to style.video_sound), `timeout` (integer 3–60 seconds, default 12), `decoder` (`auto`, `hardware`, `software`), and `buffer_ms` (`100`–`10000`). An `rtsps` URL uses port 322 when it names none. Its certificate must chain to the TV's trusted authorities and name the URL's host, unless `cert_sha256` (64 lowercase hex digits, SHA-256 of the camera's DER certificate) names the one certificate to accept. Optional `fallback` (only next to `url`, on TVs that list `fallback` in `video_transports`) is an object with one `mjpeg` URL (`http` or `https`): when the `url` source fails before its first frame, the card switches once to it and shows **Backup view** in a corner of the picture. No SmoothStreaming. |
| `video.preview` | Optional still shown while live video connects. Supply `timestamp` (Unix seconds) and one `key` or HTTP(S) `url` (with optional `headers` alongside `url`, needs `media_headers_v1`). Omit the top-level `image` when using a preview. The TV labels the still with its local snapshot time and hides it on the first live frame. A missing or expired still leaves video running. Stills expire after 120 seconds. |
| `metrics` | Optional array of 1–6 structured native metric rows rendered without a WebView. Each object requires `label` (1–32 chars) and accepts optional `value` (up to 32 chars), optional `progress` (integer 0–100, draws a bar), and optional `color` (`#RRGGBB`, or `#AARRGGBB` on TV app 0.7.4 or newer, defaults to card accent). |
| `web` | Optional sandboxed WebView widget object (mutually exclusive with `video` and `wall`): required `url` (`http://` or `https://`), optional `height` (`0` default to auto-fit rendered content height, or explicit 120–900 px at 1080p), `zoom` (50–200 %, default 100), and `interactive` (boolean, default false, enables touch/pointer input on the WebView while remote D-pad keys stay with Herald overlay buttons). At most one live WebView card is held in memory at a time; an older web card freezes to a snapshot when another arrives or as it animates out. Navigation is restricted to the initial `http`/`https` origin. The TV WebView is unauthenticated, so Home Assistant dashboards need trusted-network login bypass or an unauthenticated URL. |
| `buttons` | Up to three objects with unique key `id`, string `label` (1–24 UTF-16 units) and `action` (`event` default, `expand`, `dismiss`). Optional `icon` (`mdi:<name>` or `emoji:<1–8 code points>`) draws before the label; with an icon the label may be omitted, which makes a compact icon-only button. `keep: true` on an event button reports `card.button` without ending the card. Optional `style` accepts `background`, `text_color`, `focus_background` and `focus_text_color` as `#RRGGBB`, or `#AARRGGBB` on TV app 0.7.4 or newer. Omitted colors inherit from the card. An `expand` action becomes **Minimize** in fullscreen. Selecting it again returns the card to its compact placement and restores the supplied label. |
| `priority` | low, normal (default), high, critical |
| `look` | Optional existing look ID. Omit to keep the category appearance. An unknown ID, null or a non-string returns 400 `bad look`. |
| `announce` | Boolean or speech options. See [Spoken cards](#spoken-cards). |
| `style`, `icon` | Partial style object. Top-level icon takes precedence over style.icon. [Style fields, defaults and admission](STYLES.md). |

**Style object fields**

Defaults below are the category base before looks and overrides.

Colors are `#RRGGBB`, or `#AARRGGBB` with the alpha first (`00` clear, `FF` solid) to make that color see-through. Alpha needs TV app 0.7.4 or newer. `background`, `backdrop_color` and `chip_tooltip_background` also have their own opacity field. An alpha on one of them sets that field when the style is saved, rounded to 5% (backdrop at most 60%). The opacity fields still work with `#RRGGBB`.

| Field | Values and effect | Default |
|---|---|---|
| placement | top_left, top, top_right, left, center, right, bottom_left, bottom, bottom_right, fullscreen | top_right |
| size | small (24% screen width), medium (32%), large (44%), full (screen width). Fullscreen uses the screen bounds. | medium |
| text_size | small, medium, large, xlarge. Title/body sizes as % of height are 2.4/1.8, 3.0/2.2, 3.8/2.8 and 4.6/3.4. | medium |
| accent | #RRGGBB accent bar. On side and corner cards the bar faces the screen center. Other placements use the left edge. | Category accent |
| background | #RRGGBB background color. An #AARRGGBB alpha sets `opacity`. | #000000 |
| opacity | Background opacity, 0–100 in steps of 5. At 0 the content remains visible. | 90 |
| icon | none, info, bell, door, camera, alarm, warning, home, media, megaphone, person, package, tv, timer, check, `mdi:<name>` (offline Material Design Icon), `emoji:<text>` (1–8 Unicode code points, no whitespace, space characters or ISO controls), `image:<key>` (cached image key). A missing picture draws no icon. | Category icon |
| duration | Integer seconds 3–3600, or 0 for a sticky card | Category duration |
| sticky_cap | For a sticky card, inherit the TV cap, set 60–86400 seconds, or set 0 to remove its expiry timer. Dismissal, replacement and explicit clear still apply. | inherit |
| stacking | replace, queue, stack | Category stacking. In a corner a monitor keeps the slot nearest the edge; later cards stack beyond it. |
| sound | none, chime, clip:<key>. Plays through the announcement queue when the card appears, subject to night rules. Speak-and-show suppresses this sound. | none |
| sound_volume | Integer 0–100 | 60 |
| video_sound | on, off. An explicit video.muted boolean overrides it. | off |
| audio_focus | none, duck (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`), pause (`AUDIOFOCUS_GAIN_TRANSIENT`). Applies to card chimes, spoken cards (unless overridden by `announce.audio_focus` / `announce.duck`), and unmuted camera video. | none |
| focus_while_shown | true, false. Keeps the `audio_focus` request for as long as the card is on screen and releases it when the card ends. Most players pause (`pause`) or duck (`duck`) until then. Needs `focus_hold_v1`. | false |
| show_here | true, false | true |
| over_playback | show, skip | show |
| night | normal, dim, hide | normal |
| focus | auto, never | auto |
| transition_in, transition_out | none, fade, slide_auto, slide_left, slide_right, slide_top, slide_bottom, grow, shrink. Append `_fade` to any slide, grow or shrink. | slide_auto in, fade out |
| transition_expand, transition_minimize | morph, morph_fade, fade, none | morph |
| transition_stream | slide, fade, none. Switches camera title and picture inside a multi-camera monitor. | slide |
| attention_animation | none, pulse, double_pulse, glow, nudge | none |
| text_animation | none, ticker (scrolls overflowing text only) | none |
| ticker_speed | slow, normal, fast (1.2, 1.8 and 2.7 em per second at the displayed text size) | normal |
| edge_margin | Whole percent of the screen on each anchored axis, 0–10. Full-width cards fill the horizontal axis. | 3 |
| animation | Legacy entrance alias: slide, fade, none. Explicit transition_in wins within the same style. | slide |
| layout | card, text, strip, pill, edge_glow | card |
| blur | none, soft, strong | none |
| surface | flat, tinted, gradient (top-to-bottom 3-stop), sweep (left-to-right 3-stop), radial (off-center vignette) | flat |
| gradient_stops | `auto` or three comma-separated color@percent pairs, e.g. `#103050@0,auto@35,#80501B34@100`. Use `auto`, #RRGGBB or #AARRGGBB with strictly increasing whole percentages 0–100. Requires `gradient_stops_v1`. See [Gradient stops](STYLES.md#gradient-stops). | auto |
| frame_accent | none, brackets | none |
| edge_glow | none, top, edges, frame | none |
| corner | none, small, medium, large, pill | small |
| border | none, thin, medium, thick | none |
| border_color | #RRGGBB | #FFFFFF |
| shadow | none, soft, strong | none |
| glow | none, accent, border | none |
| accent_style | bar, badge, dot, underline, none | bar |
| icon_color | `auto` uses the contextual tint, or choose #RRGGBB for a vector icon, MDI artwork or a cached header icon. Emoji keep their own colors. | auto |
| chip_shape | auto, pill, rounded, rectangle or circle. Applies when a chip uses this look. | auto |
| backdrop_color, backdrop_opacity | Color behind a visible card (#RRGGBB) and opacity (0–60 in steps of 5). An #AARRGGBB alpha sets `backdrop_opacity`. | #000000, 0 |
| title_color, text_color | #RRGGBB for title and body respectively | #FFFFFF |
| title_weight | bold, normal | bold |
| button_style | solid, outline, underline, raised | solid |
| button_shape | square, rounded, pill | rounded |
| button_spacing | compact, normal, roomy | normal |
| button_background, button_text_color | #RRGGBB fill and label for an unselected action | #303A46, #DCE3EA |
| button_focus_background, button_focus_text_color | #RRGGBB fill and label for the action selected with the remote | #526579, #F3F6F8 |
| focus_ring | `normal`, `strong`, `large`. Thicker double-contrast focus outline and subtle scale lift on card buttons, chip buttons, Quick Controls tiles, and the Close HUD button. Needs `focus_ring_v1`. | normal |
| label | none, category (uppercase category name) | none |
| padding | compact, normal, roomy. Inner spacing around card text and headers. | normal |
| image_position | bottom, left, right. Still image placement on non-camera image cards. | bottom |
| max_lines | Integer 0–10 (0 unlimited). Caps message lines with ellipsis. | 0 |
| text_align | start, center. Horizontal alignment of card copy. | start |
| progress_bar | none, bottom. Accent countdown bar along the bottom of timed cards. | none |
| camera_header | bar, overlay, brief, none. Top bar presentation on camera cards and monitors. | bar |
| live_badge | show, dot, dot_live, hide. Live indicator style on streaming video cards. | show |
| live_badge_color | `auto` or `#RRGGBB`. Custom color for the Live badge/dot. | auto |
| camera_buttons | always, on_focus. Keeps camera buttons visible below the video or reveals them with a slide/fade transition over the video only while focused. | always |
| wall_labels | show, top, hide. Per-cell camera label placement on wall monitors. | show |
| media_fit | fit, crop. Fit inside frame or crop to fill without black bars. | fit |
| chip_size, chip_padding, chip_gap | `small`/`medium`/`large` size and `compact`/`normal`/`roomy` padding/spacing for chips. | medium, normal, normal |

Posting an existing ID replaces its whole spec. A showing card that remains eligible in its category keeps its position, restarts its timer and emits `card.updated`. Otherwise it re-enters admission as a new arrival without an ended event for the old spec. A failure to add the window after admission ends the card as `failed`.

Video uses the card’s `style.size` and retains its source aspect ratio. Expanding reuses the playing stream. Encoded resolution and bitrate come from the source.

Pictures decode within 1920 px on the longest side and 2073600 pixels, then scale to at most 1280 px. The still or icon placeholder remains until the first frame. Video timeout starts with visible playback. Early error, end or timeout shows “Live view unavailable”. After the first frame, error or end restores the still with “Live view ended”. After the first frame, a feed that shows no new frame for 4 seconds (7 seconds for `whep`, `webrtc`, `mjpeg` and `snapshot` sources) hides **Live** and shows “Reconnecting…” until frames return (for `whep` and `webrtc` sources, when the WebView can count frames), over the last healthy frame kept every 5 seconds and labelled **Last seen**. After 30 seconds without a new frame it ends with “Live view ended”. A monitor's feed then tries again after 5, 15 and 30 seconds, then every minute, while the monitor is on screen; a notification's video does not. Sources below one frame every 4 seconds (7 seconds for `whep`/`webrtc`/`mjpeg`/`snapshot`) read as stalled. The card keeps its timer. An image loaded behind active video reports shown when uncovered.

## Spoken cards

The entire card envelope, including inline base64 audio, is limited to **1,572,864 bytes** on HTTP, MQTT and the compatibility card path. Upload reusable audio to the clip cache and send its key when the encoded card would exceed the limit.

| Request `announce` | Behavior |
|---|---|
| Omitted | Use the category's `announce`. All built-ins start at false. |
| `false` | Post an ordinary card, even in a speaking category. Its configured card sound still applies. |
| `true` | Speak the card with default playback settings. |
| Object, including `{}` | Speak. Supply at most one of `text`, `clip`, `audio`. The playback fields `chime`, `volume`, `output`, `urgent`, `duck` and `request_id` follow the announcement table. `timing` is `with_voice` (default) or `now`. |
| Other value (including `null`), unknown option or invalid timing | 400 `bad announce`. |

For derived speech, cut the title to 120 and the message to 1000 UTF-16 units, then trim characters through U+0020 at either end of each. Use the one nonempty part, or join both with a space after a final period, exclamation mark or question mark, and with a period and space otherwise. Trim explicit `text` the same way and use it in place of both parts. Cut the result to 500 UTF-16 units. Every cut preserves surrogate pairs. A media-only card needs an explicit speech source. Missing derived speech or blank explicit text returns 400 `text is empty`.

Quoted inputs below use JSON string notation to make whitespace visible.

| Title | Message | Spoken text |
|---|---|---|
| `Garage door open` | `Open for 20 minutes after dark.` | `Garage door open. Open for 20 minutes after dark.` |
| `Open!` | `Check now` | `Open! Check now` |
| `"  Front door  "` | `"\tunlocked \n"` | `Front door. unlocked` |
| (empty) | `Only message` | `Only message` |
| `Only title` | `"   "` | `Only title` |
| 121 × `a` | `Rest` | 120 × `a` + `. Rest` |
| U+00A0 + `Hi` + U+00A0 | (empty) | U+00A0 + `Hi` + U+00A0 (both U+00A0 kept) |
| (empty) | 499 × `b` + `😀` | 499 × `b` |
| `T` | 1001 × `c` | `T. ` + 497 × `c` |

```bash
herald -sS -H @<(auth) "$box/v1/cards" --json \
  '{"title":"Update ready","message":"Press OK","announce":{"request_id":"notice-voice-1","chime":false}}'
```

| Admission | HTTP 200 card reply and display |
|---|---|
| Ordinary card | `ok,id,category,state,reason`. No `announce` member. |
| Speech accepted | Adds `"announce":{"ok":true,"job":"<uuid>"}`. With `now`, the board posts immediately and returns that decision. With `with_voice`, the original state is `pending_voice` and reason is null. Display is attempted at voice start, after any chime. A timed card with known voice length gets at least that length plus three seconds. |
| Speech refused | The board posts the card silently. Its reply includes e.g. `"announce":{"ok":false,"status":409,"error":"quiet hours"}`. A board refusal returns the board's HTTP error instead. Speech attempts suppress the card's own sound, including on fallback. |

Card validation runs first, followed by the speech wrapper, announcement member checks, then derived text. For valid requests, duplicate lookup precedes live checks. With `now`, board admission precedes the audio checks. Audio refusals, in order, are 404 `not cached`, 409 `output not available` or `quiet hours`, 503 `speech engine not ready`, 429 `too many request ids` or `busy`. A failure saving the request ID returns 500 `store failed` before posting or queuing.

**Retrying.** A supplied card ID wins. Otherwise a spoken card with a request ID uses it as the card ID. A repeat of an accepted spoken request returns the original card fields and `announce` with the original job, `duplicate:true` and the current `outcome`. It creates no second job or display. A request ID previously used by plain `/v1/announce` returns 409 `request id conflict` on a spoken card. The reverse order yields an ordinary announcement duplicate. A speech refusal leaves the ID available for a retry.

**Pending reservations.** A deferred card waits under its ID until its job consumes the reservation once. A newer reservation or a successful post of that ID supersedes it. A refused post preserves it. Delete or clear can cancel display before voice starts. An audio failure before display triggers one silent display attempt with the normal lifetime if the reservation is still current. A later audio error leaves a displayed card up. Stopping the job removes only its own reservation or card. On restart reservations disappear, queued request IDs are released and playing records become interrupted. To determine whether audio played, match the job to `announce.ended` and inspect `result` and `voice_at`. Pending reservations do not appear in the active-card list. Clearing a reservation cancels the pending display. Use `/v1/stop` to stop audio.

## Chips

### `PUT /v1/chips/<id>`

| Request | Success | Route errors in check order |
|---|---|---|
| Path ID and chip fields below. Upsert the whole chip. | `{"ok":true}` | 400 `bad id`, `bad json`, `bad chip` or `bad look`, 402 Herald Pro required (`variant: quick_control`, `button.step`, >3 `kind: control` chips, >3 `source: quick_controls` chips, Pro Look, or v3 style override), 409 `too many chips` (more than 12 chips without `source`, or more than 10 with `source: quick_controls`), 500 `store failed`. |

```bash
herald -sS -H @<(auth) -X PUT "$box/v1/chips/status" --json '{"text":"Ready","color":"#FFFFFF"}'
```

### `GET /v1/fonts`

| Request | Reply | Errors |
|---|---|---|
| No fields. | `system` (font families this TV declares, for `system:<family>`) and `downloaded` (Google Font files kept on the TV). | — |

Cards, notifications, chips and looks take `font` and `font_weight` in `style` with the same values as `clock_font` and `clock_weight`; built-in looks pick matching typefaces where appropriate (such as `mono` on `terminal`/`blueprint`/`vfd`, `serif` on `terracotta`/`editorial`, `condensed` on `swiss`/`chyron`, and `light` on `ember`) and otherwise inherit `sans`, `normal`.

### `GET /v1/chips`

| Request | Success | Route errors in check order |
|---|---|---|
| No fields. | `chips` array with optional sparse `style`, optional `visibility`, optional `countdown_until`, `countdown_format`, `state`, `kind`, and `id`, `text`, `icon`, `color`, `priority`, `look`, `position`, `expires_at` (epoch seconds or null). | 500 `store failed` if expiry cleanup fails. |

```bash
herald -sS -H @<(auth) "$box/v1/chips"
```

### `PUT /v1/chips`

| Request | Success | Route errors in check order |
|---|---|---|
| `chips` array with an `id` and fields in each row. Replaces the entire set atomically. | `{"ok":true}` | 400 `bad json`, `bad chip` (includes invalid or duplicate IDs), `bad look`, 402 Herald Pro required, 409 `too many chips` (as for one chip), 500 `store failed`. |

```bash
herald -sS -H @<(auth) -X PUT "$box/v1/chips" --json '{"chips":[{"id":"status","text":"Ready"}]}'
```

### `DELETE /v1/chips/<id>`

| Request | Success | Route errors in check order |
|---|---|---|
| Path ID. Safe to repeat. | `ok`, `found` boolean. | 400 `bad id`, 500 `store failed`. |

```bash
herald -sS -H @<(auth) -X DELETE "$box/v1/chips/status"
```

A chip has `text` (0–40 UTF-16 units, default empty), optional `sublabel` (1–40 single-line characters shown as a secondary line in `tile`, `square`, and `quick_control` modes), `icon` (same built-in, MDI, emoji and cached picture forms as cards, default `none`), `color` (#RRGGBB or #AARRGGBB, default #FFFFFF), `priority` (normal by default, or high), optional `order` (integer 0–999 for fixed ascending ordering), and integer `expires` (0–604800 seconds, default 0 = never). Empty text requires a visible icon or `countdown_until`. Optional `countdown_until` (Unix timestamp in seconds) ticks a local 1 Hz countdown with tabular numerals using `countdown_format` (`auto` default `MM:SS` / `H:MM:SS`, `short` `12m` / `1h 05m`, or `mmss` `MM:SS`). Optional `kind` (`status` default, or `control`), `source` (`quick_controls` marks a chip the Home Assistant integration manages as a Quick Control: up to 10 such chips with Herald Pro or 3 without, beside up to 12 other chips; TV app 0.7.4 or newer, older apps ignore it), `state` (`on` or `off`), `variant` (`chip` default, `tile` horizontal Control Center card, `square` 2-up Control Center grid card, `quick_control` solid-fill adaptive Quick Controls card with 3dp white focus ring and 2-column staggered masonry layout, `icon` square/circle icon-only dock button, or `compact`), `indicator` (`none`, `toggle`, `action`, `level`, `lock`), `icon_animation` (`none` default, `spin` continuous rotation scaled by `meter` fraction for active fans, or `pulse` gentle breathing for active heating/cooling/recording), `badge` (1–16 single-line characters drawn as a top-right corner pill on `quick_control` cards, e.g. ambient room temperature), `tile_size` (`auto` default, `compact`, `medium`, or `tall` card height hint for `quick_control` staggered grids), `on_color` (`#RRGGBB` or `#AARRGGBB` ON-state fill color for `quick_control` cards with automatic high-contrast foreground ink), and `meter` (`value`, optional `min`/`max`/`step`/`unit`/`color`/`style`: `bar`, `ticks`, or `segmented`) render rich quick-control tiles and live stepping sliders in the HUD. Deletes are explicit. Chips persist across restarts. While the screen is on, high priority then explicit `order` (ascending) then newest appear first. Each position shows up to `display.chip_max_visible` chips (1–10, default 5; global across all positions) plus a count of any others there, in a horizontal `row`, vertical `column`, or placement-aware 2D `grid` (2 columns on left/right edges, 2 rows on centered top/bottom edges; `display.chip_layout`, overridden per position via `display.chip_layouts`) with an optional backdrop dock (`display.chip_docks`: `none`, `scrim`, or `panel`), optional panel header (`display.chip_dock_titles` and `display.chip_dock_clocks`), custom panel surface (`display.chip_dock_colors` and `display.chip_dock_opacities`), and edge-aware panel transitions (`display.chip_dock_transitions`: `none`, `slide`, or `fade`). In 2D `grid` bars, all four D-pad arrows navigate between tiles and holding OK (~380 ms) enters Adjust Mode for arrow-key stepping (OK or Back exits Adjust Mode). A visible high-priority chip pulses on appearance, promotion, or a text, icon or color change while high. At night the row uses 60% opacity. Pixel shift moves it up to 6 px every 120 seconds.

An actionable chip adds `"button":{"id":"unload","label":"Unloaded"}`. In the HUD, select the chip and press OK to emit `chip.button`. The TV removes the chip on the press unless `button.keep` is true. It accepts a single-line label of up to 40 Unicode characters. Adding `"confirm":true` (and optional `"confirm_label"`, 1–40 single-line characters) requires a second OK press within 3.5 seconds before emitting `chip.button`. Adding `"step":true` (requires `"keep":true`) lets the perpendicular remote arrow keys (`Up`/`Down` on a horizontal row, `Left`/`Right` on a vertical column) emit `chip.button` with `button` set to `"step_up"` or `"step_down"` without dismissing the chip; optional `"step_hint"` (1–24 single-line characters, e.g. `"Brightness"`) displays beside the directional keycap and optional `meter` slider in the focus tooltip (which animates optimistically in-place on each arrow press). Buttons carry identifiers only. The publisher handles the action. A passive chip omits the button.

Use the optional `occurrence` with a button to distinguish successive reminders. Both occurrence and button ID use the API key format (up to 64 characters). For example, compare `load-204` with the current cycle before clearing the reminder on another TV. For a chip whose effective visibility is `on_demand`, `outside_until` also shows it while the TV's clock is before that Unix timestamp in seconds. Its normal expiry still wins. The authenticated status response advertises `chip_actions_v1: true` on receivers supporting these fields.

Chip `style.transition_in` and `style.transition_out` take the card transition names; a chip uses its look's otherwise. A corner row stops short of a card in its band (for example a corner monitor), so chips narrow instead of running under it. When chips change, chips that stay slide to their new places, new chips arrive and removed chips leave with those transitions (slides travel half a chip and fade). `none` switches instantly.

Chip `visibility` (`always`, `with_cards` or `on_demand`) overrides `display.chip_visibility` for that chip; omit it or send null to follow the TV. An open-door alert can show always while a summary waits for the HUD.

Chip `style` accepts `blur`, `surface`, `gradient_stops`, `chip_shape`, `chip_size`, `chip_padding`, `focus_ring`, `icon_color`, `text_color`, `background`, `opacity`, `border` and `border_color` (`chip_gap` is read from `display.chip_look`, not per chip). Colors use #RRGGBB, or #AARRGGBB on TV app 0.7.4 or newer. Set `icon_color` to `auto` to use the chip color. A circular icon uses equal width and height. Labeled chips fall back to a pill. Card-style tiles have their own corner defaults. Omit `style` for the existing chip appearance.

A missing or null `look` inherits `display.chip_look`. A missing or null `position` inherits `display.chip_placement`. Valid positions are top_left, top, top_right, bottom_left, bottom and bottom_right. An unknown look string gives 400 `bad look`. A non-string look or invalid position gives 400 `bad chip`. Deleting a chip's named look preserves the stored name, ID and expiry. The chip draws with the display look until its named look exists again.

### Collection response examples

These examples show one entry per collection.

**GET /v1/clients**
```json
{"ok": true, "clients": [{"client": "Home Assistant", "created": 10, "last_used": 20}]}
```

**GET /v1/cards**
```json
{"ok": true, "cards": [{"id": "notice", "category": "general", "state": "showing", "priority": "normal", "remaining_s": 10}]}
```

**GET /v1/chips**
```json
{"ok": true, "chips": [{"id": "status", "text": "Ready", "icon": "none", "color": "#FFFFFF", "priority": "normal", "look": null, "position": null, "expires_at": null}]}
```

## Audio

### `GET /v1/clips/<key>`

| Request | Success | Route errors in check order |
|---|---|---|
| Path clip key. | `ok`, `size` in bytes. Metadata only. | 400 `bad key`, 404 `not cached`. |

```bash
herald -sS -H @<(auth) "$box/v1/clips/tone"
```

### `PUT /v1/clips/<key>`

| Request | Success | Route errors in check order |
|---|---|---|
| Raw audio file, 1–4194304 bytes. Up to 200 cached clips. | `ok`, `size` in bytes. | 413 `body too large` before 400 `bad key`, `empty body`, then 500 `store failed`. |

```bash
herald -sS -H @<(auth) -X PUT "$box/v1/clips/tone" --data-binary @tone.wav
```

### `POST /v1/announce`

| Request | Success | Route errors in check order |
|---|---|---|
| Exactly one source plus optional playback fields below. | `ok`, `job` (UUID). Repeat returns original job, `duplicate:true` and `outcome`. | 400 `bad json`, `bad source`, `bad output`, `bad key`, `text is empty`, `bad audio`, `bad url`, `bad card`, `bad request id`, 402 Herald Pro required (when optional `card` uses Pro features), 413 `audio too large`. After id lookup: 404 `not cached`, 409 `output not available`, `quiet hours`, 503 `speech engine not ready`, 429 `too many request ids`, `busy`, 500 `store failed`. Loading unavailable id history can also return `store failed` before admission. |

```bash
herald -sS -H @<(auth) -X POST "$box/v1/announce" --json '{"text":"Update ready","request_id":"update-1"}'
```

### `POST /v1/stop`

| Request | Success | Route errors in check order |
|---|---|---|
| No fields. Stop current playback, drain waiting jobs, clear their cards. | `{"ok":true}` | Shared checks. |

```bash
herald -sS -H @<(auth) -X POST "$box/v1/stop"
```

| Announcement field | Meaning |
|---|---|
| `text`, `clip`, `audio`, `url` | Choose one. Local TTS trims text and truncates to 500 UTF-16 units. A clip must be cached. Inline audio is nonempty base64, whitespace ignored, up to 2097152 decoded bytes. The box fetches an HTTP/S URL once, up to 4194304 bytes within 10 s. Inline and fetched audio are temporary. |
| `output`, `volume` | `auto` (HDMI TV first, then box speaker), `tv` or `speaker`. Integer volume clamps to 0–100. Default comes from the resolved output. Choosing a specific speaker or TV output requires Android 9 or newer; Android 8 uses the system default audio output. |
| `chime`, `urgent`, `duck`, `audio_focus` | Chime is boolean or `clip:<key>`, defaults to audio.chime. Boolean `urgent` and `duck` default false. Night restrictions apply to the box speaker. `audio_focus` accepts `none`, `duck` (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`), or `pause` (`AUDIOFOCUS_GAIN_TRANSIENT`); when omitted, `duck: true` maps to `duck`. Refused focus still permits playback. |
| `request_id` | Optional key shared across retries of one logical announcement. Holds the outcome for 600 s. |
| `card` | Native card object without id. Its sound is suppressed. It appears at voice start after the chime, for at least its own duration or known audio length + 3 s, whichever is longer. Zero stays until cleared or capped. A refused card does not interrupt the audio. Stop clears the job's card; audio failure ends it as failed. |

The queue holds one playing job and five waiting. Chime and voice share a 60 s playback deadline. Job timing is measured from acceptance (unreached stages record zero). `announce.started` signals pickup; playback state is recorded after preparation before focus and speaker wake.

Up to 256 unexpired request IDs can be held in the journal. Structural validation precedes duplicate lookup. Known IDs return queued, playing, played, error, stopped or interrupted even if the output has since disappeared. A fresh ID is saved before enqueueing. After restart an unstarted queued record is released, while a playing record becomes interrupted. An unreadable history prevents new id-bearing admissions. A failed terminal write keeps the best known outcome in memory and is retried on lookup or write.

## Looks

A look contains visual overrides. The built-in maps and the list of writable visual keys are in [Card styles](STYLES.md). All three routes require pairing. Other methods return 405 `method not allowed`. On upgrade, any stored custom look whose ID collides with a newly added built-in look is automatically renamed to `<id>_custom` (updating categories, `display.chip_look`, ntfy topics, and saved chips).

### `GET /v1/looks`

| Request | Success |
|---|---|
| No body. | `{"ok":true,"looks":[…]}`. Each row has `id,name,builtin,style`. Order is classic, glass, minimal, banner, alert, pill, paper-note, night-shift, on-air, viewport, terminal, daylight, spotlight, turntable, ember, editorial, chyron, ambient-glow, blueprint, swiss, terracotta, subtitle, vfd, then custom looks sorted by ID. |

```bash
herald -sS -H @<(auth) "$box/v1/looks"
```

### `PUT /v1/looks/<id>`

| Request | Success | Route errors in order |
|---|---|---|
| Create or replace. ID matches `^[a-z0-9_]{1,32}$`. Optional `name` (1–40 Unicode code points, defaults to ID). Required `style` object, possibly empty. | `{"ok":true,"look":{…}}`, with `builtin:false` and the supplied overrides. Replacing an existing look is allowed at capacity. | 400 `bad settings` field `id`, 409 `built-in look`, 400 `bad json` (body), 400 `bad settings` field `look.<unknown key>`, `look.name`, `look.style` or `look.style.<key>`, 402 Herald Pro required (for new v3 visual effect overrides), 409 `too many looks` for a 33rd custom look, 500 `settings store failed`. |

```bash
herald -sS -H @<(auth) -X PUT "$box/v1/looks/notice" --json '{"name":"Notice","style":{"border":"thin"}}'
```

### `DELETE /v1/looks/<id>`

| Request | Success | Route errors in order |
|---|---|---|
| Custom look ID. | `{"ok":true}`. Categories using it and a matching `display.chip_look` switch to glass in the same revision. | 400 `bad settings` field `id`, 409 `built-in look`, 404 `unknown look`, 500 `settings store failed`. |

```bash
herald -sS -H @<(auth) -X DELETE "$box/v1/looks/notice"
```

## Remote keys

The remote-shortcut edition can learn buttons on a remote and run an action on a press, a hold or a double press. Other editions answer 404 `not available` on these routes. Setup on the TV is in [Remote keys](SETUP.md#remote-keys).

A learned key is an object:

| Field | Meaning |
|---|---|
| `id` | 1–32 lowercase letters, digits or underscores, unique in the list. It stays the same when the key is renamed. |
| `name` | 1–40 printable characters. |
| `key_code` | Android key code, 1–400. Home (3), Power (26), Sleep (223), Wakeup (224), Assist (219), Voice assist (231) and 0 are refused. |
| `device` | Android input device descriptor of one remote (up to 64 characters), or null for any remote. |
| `device_name` | Remote name for display only (up to 64 characters), or null. |
| `press`, `hold`, `double` | `none`, `hud` (open the HUD), `monitor` (focus the parked monitor) or `event` (send `remote.key`). At least one is not `none`. Missing means `none`. |
| `keep_normal` | True to let the button do its normal job as well. Default false. |

No two keys share a `key_code` and `device`. A list holds up to 16 keys. Herald Free runs one key with one `hud` or `monitor` action. Herald Pro is needed for `event` actions, a second key, or a second action on one key. A TV that loses Pro keeps its list but runs only the first `hud` or `monitor` action.

### `GET /v1/remote_keys`

| Request | Success | Route errors in check order |
|---|---|---|
| No fields. | `ok`, `revision`, `keys`, `learning` (a learn is waiting), `pro_required` (the list needs Herald Pro). | Shared checks; 404 `not available`. |

### `PUT /v1/remote_keys`

| Request | Success | Route errors in check order |
|---|---|---|
| Exactly `{"revision": n, "keys": [...]}`, with the revision from GET. Replaces the whole list. | Same as GET after saving. Emits `remote_keys.changed`. Saving a `hud` or `monitor` key on Herald Free turns the classic shortcut mode off, so there is one free shortcut. | Shared checks; 404 `not available`; 400 `bad json`; 400 `bad remote key` with a `field` such as `keys[0].key_code` or `revision`; 409 `revision changed`; 402 Herald Pro required, except when a TV that lost Pro saves a list no longer than the one it has; 500 `store failed`. |

```bash
herald -sS -H @<(auth) -X PUT "$box/v1/remote_keys" \
  --json '{"revision":0,"keys":[{"id":"red","name":"Red","key_code":183,"press":"hud"}]}'
```

### `POST /v1/remote_keys/learn`

| Request | Success | Route errors in check order |
|---|---|---|
| Optional `{"timeout": 1–30}` in seconds, default 20. | `ok`, `key_code`, `key_name`, `device`, `device_name` of the next button pressed. The TV shows "Press a button on the remote to add it" while it waits, and the press itself does nothing else. | Shared checks; 404 `not available`; 400 `bad json`; 400 `bad remote key` with `field` `timeout`; 409 `shortcut off` when the Accessibility service is not connected; 409 `learning` when another learn is waiting; 408 `no key`. |

```bash
herald -sS -H @<(auth) -X POST "$box/v1/remote_keys/learn" --json '{"timeout":20}'
```

## TV state and control

TV state routes (`GET /v1/tv/apps`, `GET /v1/tv/artwork`, and the `tv` status object / `tv.app` / `tv.media` events) are Free. TV control routes (`POST /v1/tv/launch` and `POST /v1/tv/media`) require Herald Pro and answer HTTP `402` without it. Standard (`edition: standard`) and Google Play (`edition: play`) builds omit `PACKAGE_USAGE_STATS` and `BIND_NOTIFICATION_LISTENER_SERVICE`, report `tv_state_v1: false`, always answer `404 no artwork` on `GET /v1/tv/artwork`, and keep `<queries>` app listing/launch and `AudioManager` media/volume commands.

### `GET /v1/tv/apps`

| Request | Success | Route errors in check order |
|---|---|---|
| No fields. Free. | `ok`, `apps`: list of up to 200 launchable apps (`package`, `label`, `leanback`) discovered via manifest `<queries>` (never `QUERY_ALL_PACKAGES`), sorted by lowercase label then package, excluding `co.tbrkr.herald`. | Shared checks; 405 `method not allowed`. |

```bash
herald -sS -H @<(auth) "$box/v1/tv/apps"
```

### `GET /v1/tv/artwork`

| Request | Success | Route errors in check order |
|---|---|---|
| No fields. Free. | HTTP 200 binary `image/jpeg` (`Cache-Control: no-store`, at most 512x512 px and 128 KiB) for the active media session's current `artwork_hash`. | Shared checks; 405 `method not allowed`; 404 `no artwork` when no artwork is cached or on the standard and Google Play editions. |

```bash
herald -sS -H @<(auth) "$box/v1/tv/artwork" -o artwork.jpg
```

### `POST /v1/tv/launch`

| Request | Success | Route errors in check order |
|---|---|---|
| `{"package"?: "...", "uri"?: "..."}` (at least one required; both allowed to scope a deep link to a package). Package max 160 chars (`^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$`); URI max 2048 chars (rejects `file`, `content`, `javascript`, `data`, `intent` schemes and whitespace or control chars). Requires Herald Pro. | `ok`, `package`, `component`, `uri`. Android suppresses background activity launches for 5 s after pressing Home (`STOP_APP_SWITCHES` cooldown) even with overlay permission granted. | Shared checks; 405 `method not allowed`; 400 `bad json`; 400 `bad request` (unknown keys or neither field), 400 `bad package`, 400 `bad uri`; 402 `Herald Pro required for TV app launch`; 409 `not available`; 409 `overlay not allowed` (API 29+ when overlay permission is missing); 404 `app not found`. |

```bash
herald -sS -H @<(auth) -X POST "$box/v1/tv/launch" --json '{"package":"com.google.android.youtube.tv"}'
```

### `POST /v1/tv/media`

| Request | Success | Route errors in check order |
|---|---|---|
| `{"command": "...", "package"?: "..."}` where `command` is one of `play`, `pause`, `play_pause`, `stop`, `next`, `previous`, `volume_up`, `volume_down`, `mute`, `home`, `back`. Requires Herald Pro. | `ok`, `command`, `method` (`transport`, `audio_manager`, or `accessibility`), plus `package` for playback commands or `volume_fixed` for volume/mute commands. Playback commands prefer `MediaController.TransportControls` when the notification listener is connected and fall back to `AudioManager.dispatchMediaKeyEvent` (the standard and Google Play editions use `AudioManager` directly). `home` and `back` require the `remote_shortcut` edition with the Accessibility service bound. | Shared checks; 405 `method not allowed`; 400 `bad json`; 400 `bad request`, 400 `bad command`, 400 `bad package`; 402 `Herald Pro required for TV media control`; 404 `not available` (`home`/`back` on non-`remote_shortcut` editions); 409 `shortcut off` (`home`/`back` while unbound). |

```bash
herald -sS -H @<(auth) -X POST "$box/v1/tv/media" --json '{"command":"play_pause"}'
```

## Settings and categories

The schema 2 `ntfy` group configures topic subscriptions. Read `ntfy` in `GET /v1/status` for the current combined connection state. A stored schema 2 document without the group loads its defaults. See [ntfy setup and message mapping](NTFY.md).

### `GET /v1/settings`

| Request | Success | Route errors in check order |
|---|---|---|
| No fields. | `ok` plus the schema 2 document described below. `mqtt.password_set` and `ntfy.token_set` report whether their respective credentials exist. | Shared checks. |

```bash
herald -sS -H @<(auth) "$box/v1/settings"
```

### `PUT /v1/settings`

| Request | Success | Route errors in check order |
|---|---|---|
| Partial document. Objects merge by key. Supplied `looks`, `categories` and `ntfy.topics` each replace their whole list. Pass `"replace": true` for a full-snapshot restore: all seven per-position display maps (`chip_layouts`, `chip_docks`, `chip_dock_titles`, `chip_dock_clocks`, `chip_dock_colors`, `chip_dock_opacities`, `chip_dock_transitions`) start from empty (clearing omitted maps) and colliding custom Look IDs are migrated. | Same as GET after saving. A changed port takes effect after the reply, then discovery registers again. | 400 `bad json`, 400 `bad settings` with a dotted `field` identifying the validation failure, 402 Herald Pro required, 500 `settings store failed`. |

```bash
herald -sS -H @<(auth) -X PUT "$box/v1/settings" --json '{"display":{"max_visible":3}}'
```

### `GET /v1/license`, `POST /v1/license`, `DELETE /v1/license`

| Request | Success | Route errors in check order |
|---|---|---|
| `GET`: no fields. `POST`: `{"token": "HRLD1.<payload>.<sig>"}` offline ECDSA P-256 household license. `DELETE`: removes stored license. | `ok`, `pro` (`true`/`false`), `source` (`free`, `license`, or `play`), `play_build`, and optional `id`/`issued_at`. Raw tokens are never returned here (paired household clients use `GET /v1/license/export`). Emits a `license.changed` event on state change. | Shared checks; `POST` returns 400 `bad token` or `invalid license`, 500 `license store failed`. Pro-only API calls on a Free TV return HTTP 402 (`herald.tbrkr.co`). |

### `GET /v1/categories`

| Request | Success | Route errors in check order |
|---|---|---|
| No fields. | `categories` array of `{id,name,builtin,look,announce,style,effective}`. `style` contains sparse overrides. `effective` contains all resolved style fields with no request overrides. | Shared checks. |

```bash
herald -sS -H @<(auth) "$box/v1/categories"
```

For example, inspect the saved overrides beside the current result on a fresh installation:

```bash
herald -sS -H @<(auth) "$box/v1/categories" |
  jq '.categories[] | select(.id == "general") | {look, announce, style, corner: .effective.corner}'
# {"look":"glass","announce":false,"style":{},"corner":"large"}
```

### `PUT /v1/categories/<id>`

| Request | Success | Route errors in check order |
|---|---|---|
| Optional `name`, `look`, boolean `announce`, partial `style`. New custom categories use general's base, glass and `announce:false`. Each style key merges individually. Set a key to null to remove its override. | `ok`, `category` (stored row, without `effective`). | 400 `bad json`, 400 `bad settings` (invalid id), 409 `too many categories` for a new 33rd row, 400 `bad settings` (invalid category field), 402 Herald Pro required (for newly set Pro Look or v3 visual effect), 500 `settings store failed`. |

```bash
herald -sS -H @<(auth) -X PUT "$box/v1/categories/updates" --json '{"name":"Updates","style":{"duration":20}}'
```

### `DELETE /v1/categories/<id>`

| Request | Success | Route errors in check order |
|---|---|---|
| Remove a custom category. If selected for compatibility, falls back to general in the same revision. | `{"ok":true}` | 400 `bad settings` (invalid id), 409 `built-in category`, 404 `unknown category`, 500 `settings store failed`. |

```bash
herald -sS -H @<(auth) -X DELETE "$box/v1/categories/updates"
```

A stored document with a missing or unsupported schema (including schema 1) is discarded on load. Herald uses defaults at revision 0, with no write or event until a change is saved. A valid stored schema 2 document loads at its saved revision. Invalid fields in a stored schema 2 document fail validation.

On PUT, omit `schema` or supply a number equal to 2. Values such as 1, 3, 2.5, `"2"` or null give 400 `bad settings` with field `schema`. Omitted groups and lists retain their values. For a replacement list, supply the desired sparse category rows and custom looks (each `{id,name,style}`, name optional). Use omission to leave a style field inherited in a replacement row. Null removes a style key only in a single-category PUT. Duplicate IDs report `looks.N.id` or `categories.N.id`. Built-in look IDs in the replacement list also fail. Limits are 32 custom looks and 32 total categories after missing built-ins are reinserted.

Herald validates the candidate look table first. A single PUT can create a look and assign it. Dangling references in submitted or retained rows fail at `categories.N.look` (zero-based candidate row), `display.chip_look` or `ntfy.topics.N.look`. Only the single-look DELETE automatically repairs those references. Validation and storage are atomic. Category `effective` is ignored on input and never stored. The TV's **Reset to default** restores the category's default look and announce setting and removes all its stored style overrides in one edit.

A changed document increments `revision` and emits one settings.changed event. A no-op keeps the revision. Restore may send a GET document back. Revision, built-in flags and password_set are read-only. Missing built-ins return with default styles in a replacement list. Omitting the selected custom compatibility category also restores `general`.

| Group | Fields, defaults and bounds |
|---|---|
| Root | `schema` 2, `looks` (custom only, default `[]`), `revision` integer, `categories` up to 32 unique IDs including built-ins, and groups below. |
| `device` | `name` 1–40 Unicode code points (initially Android device name or model), `port` 1024–65535 (7979). |
| `pairing` | `allowed` true. |
| `display` | `max_visible` 1–6 (3), `night_start` and `night_end` HH:MM local (22:00, 07:00), `chip_visibility` and `clock_visibility` always (default), with_cards or on_demand, `hud_close_visibility` always (default), briefly or never, `hud_on_card` pause (default), keep or close, `hud_idle_timeout` 0–600 s (0 = disabled; closes the HUD after idle seconds, reset on any remote key and paused while a camera monitor is open in the HUD), `chip_look` must name an existing look (default `glass`), `chip_placement` top_left (default), top, top_right, bottom_left, bottom or bottom_right, `chip_max_visible` 1–10 (5; global cap per bar), `chip_layout` row (default), column or grid, `chip_layouts` map of position (`top_left`..`bottom_right`) to `row`, `column` or `grid` overriding `chip_layout` for that bar (set a position to `null` to clear; default `{}`), `chip_docks` map of position to `none`, `scrim`, or `panel` adding an optional container backdrop behind that bar (set a position to `null` to clear; default `{}`), `chip_dock_titles` map of position to header title string (1–40 single-line chars, `null` clears; default `{}`), `chip_dock_clocks` map of position to boolean enabling an embedded header clock (`null` clears; default `{}`), `chip_dock_colors` map of position to `#RRGGBB` panel fill color, or `#AARRGGBB` whose alpha sets that panel's opacity in place of `chip_dock_opacities` (`null` clears; default `{}`), `chip_dock_opacities` map of position to integer `0–100` in multiples of 5 (`null` clears; default `{}`), `chip_dock_transitions` map of position to `none`, `slide`, or `fade` whole-bar entrance/exit animation (`null` clears; default `{}`), `dnd` false (skips non-critical cards as `dnd` and hides routine chips outside the open HUD), `pixel_shift` true, `sticky_cap` 60–86400 s (3600 by default), or 0 for no expiry timer, `focus_while_playing` true, `video_decoder` auto (default), hardware (both hardware-first with software fallback on failure/stall) or software (software-first). |
| `display` clock | `clock_enabled` false, `clock_placement` same six positions (top_right), `clock_font` sans (default), condensed, serif, mono, light, thin, `system:<family>` (a family the TV's fonts.xml declares; `GET /v1/fonts` lists them) or `google:<Family>[:<weight>]` (any Google Font; the TV downloads its TrueType file once over HTTPS from Google Fonts and keeps it, drawing the default sans until it arrives), `clock_weight` thin, extralight, light, normal, medium, semibold, bold, extrabold or black, `clock_size` small, medium, large, xlarge or huge (2.2 %, 3 %, 4 %, 7 % or 10 % of the screen height), `clock_color` #RRGGBB or #AARRGGBB (white), `clock_format` system, 12h or 24h, `clock_pill` false (draws a pill behind the clock styled from `display.chip_look`), `clock_date` none (default), short or full, `clock_seconds` false. Clock size is independent of chips. Text effects use `clock_stroke` none (default), thin or thick and `clock_shadow` none, soft (default) or strong. `status_edge_inset` sets the shared row’s distance from the edge in pixels at 1080p (0–96, default 16), scaled with screen height. |
| `display` program tint | `tint_color` #RRGGBB (black), `tint_opacity` 0–60 in steps of 5 (0 disables). An #AARRGGBB `tint_color` sets the tint itself instead of `tint_opacity` (rounded to 5%, at most 60%). A visible card with a positive backdrop takes precedence by priority, then newest. |
| `audio` | `volume_tv` 70, `volume_speaker` 50 (both 0–100), `chime` true. `speaker_at_night` urgent (urgent requests only), always or never. |
| `mqtt` | `enabled` false, `host` empty, `port` 1–65535 (1883), `tls` false, `username` empty, `password` write-only (empty or absent keeps it), `base_topic` herald (matches `[A-Za-z0-9_-][A-Za-z0-9_/-]{0,63}`), `discovery` true, `discovery_prefix` homeassistant, `commands` true. |
| `ntfy` | `enabled` false, `server` https://ntfy.sh, `catch_up` 0–600 seconds (120), `topics` up to four unique rows (default `[]`). Each row has `topic`, `label` (empty), `category` (general), `look` (null or an existing ID) and `speak` (false). |
| `ntfy.token` | Write-only, 1–256 characters without whitespace. Null clears, empty or absent keeps it on the same server. Changing the canonical server clears it unless the same PUT supplies a replacement. GET returns `token_set`, ignored on write. |
| `compat.tvoverlay` | `enabled` false, `port` 1024–65535 (5001, must differ from device.port), `allowed` empty list of up to 16 numeric IPv4/IPv6 addresses or CIDRs (at least one when enabled), `category` general (must exist). |

## TvOverlay-compatible listener

On this listener the numeric peer address is checked before any headers (403 `sender not allowed`), followed by the HTTP head (400 `bad request`), Content-Length (413 `body too large`), path (404 `unknown path`), then method (405 `method not allowed`). Both notify routes allow 1572864 bytes and recheck the sender after reading JSON. Other routes allow 65536. Every reply uses `success` (boolean) and `message` (string). See all field mappings in [Compatibility](COMPAT.md).

### `POST /notify`

| Request | Success | Route errors in check order |
|---|---|---|
| TvOverlay card fields including id, title, message, source, image, largeIcon, video, corner and duration. | `{"success":true,"message":"Notification received"}` | 400 `bad json`, then peer recheck, then 400 for mapping (`bad image`, `bad style` for corner) or native card validation/admission error. |

```bash
curl -sS -X POST "$compat/notify" --json '{"title":"Update ready","corner":"top_end"}'
```

### `POST /notify_fixed`

| Request | Success | Route errors in check order |
|---|---|---|
| `id`, `visible`, `expiration`, `message`, `iconColor`, `icon`. | `{"success":true,"message":"Notification received"}` for upsert or idempotent delete. | 400 `bad json`, then peer recheck, 400 `bad id`, `bad chip` (visible, expiration or chip fields), `too many chips`, `store failed`. |

```bash
curl -sS -X POST "$compat/notify_fixed" --json '{"id":"status","message":"Ready"}'
```

### `POST /set/overlay`

| Request | Success | Route errors in check order |
|---|---|---|
| Any bounded payload. Contents ignored. | `{"success":true,"message":"ignored by Herald"}` | Listener checks only. |

```bash
curl -sS -X POST "$compat/set/overlay" --json '{}'
```

### `POST /set/notifications`

| Request | Success | Route errors in check order |
|---|---|---|
| Any bounded payload. Contents ignored. | `{"success":true,"message":"ignored by Herald"}` | Listener checks only. |

```bash
curl -sS -X POST "$compat/set/notifications" --json '{}'
```

### `POST /set/settings`

| Request | Success | Route errors in check order |
|---|---|---|
| Any bounded payload. Contents ignored. | `{"success":true,"message":"ignored by Herald"}` | Listener checks only. |

```bash
curl -sS -X POST "$compat/set/settings" --json '{}'
```

### `POST /set/mqtt`

| Request | Success | Route errors in check order |
|---|---|---|
| Any bounded payload. Contents ignored. | `{"success":true,"message":"ignored by Herald"}` | Listener checks only. |

```bash
curl -sS -X POST "$compat/set/mqtt" --json '{}'
```
