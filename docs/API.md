# Herald HTTPS API 2

Pair a client with the commands below. Then [send a card or open a camera monitor with curl](../examples/curl.md). [Try a four-button camera card on Original Free or Pro](../examples/curl.md#try-a-camera-button) · [See what the requests show on TV](EXAMPLES.md#try-herald-078)

Use the TV’s local address and configured port (default 7979). The native API requires HTTPS (TLS 1.2 or 1.3) and keeps the `/v1` prefix. Only the optional TvOverlay-compatible listener uses plain HTTP.

Home Assistant and script clients pair with full access. [Herald Companion](COMPANION.md) offers three phone roles. Sender and Household are narrow. [Manager](COMPANION.md#tv-management-manager-role) also reaches the TV settings routes. The general routes in this guide require full access unless marked public or listed for phones. Send UTF-8 JSON objects for requests and raw bytes for image or clip uploads. Each connection serves one request.

| Platform | Version | `edition` in `GET /v1/info` | Notes |
|---|---|---|---|
| Android TV, Google TV, Fire TV | `0.15.6` | `standard`, `remote_shortcut` or `play` | [Saved Looks](#looks) use this TV’s storage limit. |
| Samsung Tizen 9.0+ and 4.0-8.x | `0.6.8` | `tizen` | Preview. `ancs_v1: false`. `camera_crop_v1: false` on Tizen 4.0-8.x. [Free Look import and storage](#looks). |
| LG webOS overlay receiver | `0.5.6` | `webos` | Preview. No ANCS. Remote keys only on rooted TVs. [Free Look import and storage](#looks). |

Check capability flags in [`GET /v1/status`](#get-v1status) rather than the platform. Every platform uses the same pairing, lockout and error rules.

Pair on a trusted network with Bash, OpenSSL, curl and jq. Keep shell tracing off.

First, read the public identity without credentials. Check both reported digests against the certificate on a second connection. **Compare the fingerprint with the TV before you enter the code.** Save the verified public key pin with the token for future sessions.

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
2. Check Content-Length before authentication or body parsing. The default limit is 65536 bytes (262144 on some webOS routes), except for POST cards (1572864), POST announce and `POST /v1/companion/announce` (3145728), PUT clips (4194304), PUT images (2097152), and `POST /v1/streams/<token>/frame` (524288 on Tizen and webOS). Companion routes with stricter limits stop at 1048576 for [`POST /v1/companion/images`](COMPANION.md#photos), 24576 for `POST /v1/companion/looks` (`POST`/`PUT` on Tizen and webOS), and 1024 for [theme code lookups](COMPANION.md#theme-codes). Overflow returns 413 `body too large`, even for an invalid key.
3. Authorize the client, except on the four public routes below. Missing or unknown credentials return 401 `unauthorized`. Match the Bearer scheme case-insensitively followed by one space. During shutdown authentication can return 503 `service stopped`. A failed save of the last-use time does not fail the request.
4. Resolve the route (404 `unknown path`) and method (405 `method not allowed`), then validate the request as described for that operation. A malformed JSON object returns 400 `bad json`. A short body can return 400 `bad request`. Errors use `{"ok":false,"error":"…"}` except for the separate compatibility listener. Success is HTTP 200. The two listeners share 16 connections.

Card, button, chip and request IDs and image keys match `^[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}$`. Clip keys use the same alphabet with up to 160 characters total. Category IDs match `^[a-z0-9_]{1,32}$`.

## Installation limits

After authentication, `GET /v1/status` reports the effective `allowances_v1`. Each TV decides its own limits. For a new Free TV the object is

```json
{"baseline":"current","status_chips":3,"quick_controls":2,"custom_looks":3,"card_buttons":2,"phone_replies":2,"wall_cells":4,"rotation":false,"timed_pages":false,"preload_all":false,"panels":1}
```

The installation baseline is `current` or `existing`. Paid access lifts the effective counts while `free_card_buttons` remains 2 or 4 respectively and `max_card_buttons` stays 6. `GET /v1/companion` exposes the effective `reply_limit` of 2 or 4. Preserve older TV behavior when these fields are absent. A malformed advertised object requires a fresh status check before editing. A 402 leaves the current configuration and any import receipt intact. The TV receiver never trims a requested action automatically (Home Assistant `0.15.0+` trims over-limit requests client-side when `allowances_v1` is advertised; see [Over a Free limit](HOME_ASSISTANT.md#over-a-free-limit)).

[Compare the limits](MIGRATION.md#keep-your-original-free-limits). `existing` means Original Free. Keeping this TV’s app data through an update preserves that baseline, including features used only by occasional automation requests. Clearing app data or uninstalling can erase it. Restoring Pro reactivates paid features. It cannot transfer a Free baseline or restore deleted settings. Import receipts are independent of available storage.

## Viewing modes and delivery

Use these endpoints when `viewing_v1` is true. TV Pro or Complete enables the profiles and deferred alerts. Normal, withdrawing a signal and unlinking its publisher remain available when paid access ends. [Try the Home Assistant example](HOME_ASSISTANT.md#viewing-modes).

1. Read `GET /v1/viewing`. Compare the saved `selection` to the effective `mode` and `mode_source`. Check `playback` (`playing`, `paused`, `stopped` or `unknown`), `playback_source` (`supplied`, `native` or `unavailable`), `context_active` and `repair_required`. A silent TV or a lost input is never proof of a pause.
2. Send `PUT /v1/viewing` with the current `revision` and `selection`. Choose `normal`, `auto`, `cinema`, `gaming`, `guest` or `night`. For example, if the revision is 3, `{"revision":3,"selection":"cinema"}` keeps all previously saved rules and presets. Re-read after a 409. Confirm before leaving Guest.
3. Optionally replace `rules` with up to 12 ordered `{mode,kind,value}` records. Auto uses the first matching rule after two stable seconds. Target Normal, Cinema, Gaming or Night. A `time` range uses local 24-hour time such as `22:00-06:00`. Other kinds match `app` (when available), `playback`, `source` or `presence`. Guest has to be selected explicitly.
4. To replace `presets`, send all four objects from GET, one each for Cinema, Gaming, Night and Guest. Each has `id`, `safe_bottom` (0–40 percent), `zones` (up to three whole-percent `{x,y,w,h}` rectangles within the screen), `private_categories` (up to 32 distinct known IDs), `stack` (boolean), `allow_audio` (`none`, `urgent` or `all`) and optional `panel_id`. The TV can group routine alerts in Activity or wait for a safe spot. An unavailable spot is reported as `no_safe_slot`.

**Preset audio rules (`allow_audio`) and DND silencing.**
- `GET /v1/viewing` always returns `allow_audio` on every preset: Cinema, Gaming and Night default to `urgent` (non-urgent audio silenced as `quiet`); Guest is locked to `none` (all audio silenced as `privacy`; non-`none` returns 400 `bad viewing`).
- Omitting `allow_audio` in `PUT /v1/viewing` applies defaults; selection-only updates preserve custom values. The on-TV Viewing Editor exposes an `Audio` row (`Silent`, `Urgent only`, `All`) on non-Guest presets.
- `display.dnd` silences non-urgent announcements (`409 dnd`), spoken cards (`skipped: "dnd"`) and card sounds while allowing urgent alerts. Card sound muting follows `allow_audio` independently of visual compacting (Guest and Gaming glance pills stay silent).
- Entering Guest or an `allow_audio: "none"` mode stops all active and queued audio jobs; entering an `allow_audio: "urgent"` mode or enabling `display.dnd` cancels only non-urgent jobs.

### Supplying playback state

One paired publisher can send temporary state over any supported TV platform. Read `publisher` (`none`, `self` or `other`) in the viewing response. To link this client, send `PUT /v1/viewing/publisher` with `{"revision":3,"id":"self"}` using the current revision. A Manager can also use an eligible paired client’s opaque ID, or `none` to unlink. Never take over a different publisher without a deliberate choice.

The linked client sends `POST /v1/viewing/context` with the returned `context_epoch` as `epoch`, an increasing positive integer `seq` above `last_seq`, `ttl_s` (1–300) and at least one of `playback`, `source` or `presence`. Send short keys, never titles, channel names or addresses. Each snapshot replaces all previous fields. An identical retry succeeds without extending freshness. A conflicting sequence or stale epoch returns 409 `stale context`. Read the state again before sending a fresh sample. Send `DELETE /v1/viewing/context` with just `epoch` to withdraw it. The next update needs the new epoch. A fresh supplied playback state takes precedence over native detection.

### Holding a routine card

For `POST /v1/cards`, omit `delivery` to use the active mode. In Cinema an ordinary message may wait for a film to pause or stop. Without a playback signal Cinema uses a quiet, compact fallback. Explicit `delivery: now` bypasses the wait but respects privacy, Do Not Disturb and other display rules.

```json
{"id":"laundry","message":"Wash complete","delivery":"on_pause","wait_s":120}
```

- `on_pause` accepts a real pause. `next_available` also accepts stopped playback. Starting an explicit wait without usable state returns 409 `playback unavailable`. Losing the signal doesn’t release a held card.
- Use text or a still image without speech, buttons, live media, metrics or a web view. High priority, critical, urgent and doorbell alerts take the immediate path. A `wait_s` of 5–900 seconds (default 300) is valid only with explicit deferral. Invalid combinations return 400.
- Only the original sender may update a held item. Updating it cannot extend its original deadline. The visible lifetime begins on display. A wait can end with `wait_expired`, `pro_required`, `privacy` or `owner_removed`. Deleting the card cancels it. Restoring Pro won’t replay old cards.

## Saved Quick Controls panels

Check `panels_v1`. A Free TV can use its current panel. TV Pro or Complete lets a paired controller such as Home Assistant publish and switch up to eight panels. [Home Assistant guide](QUICK_CONTROLS.md#saved-panels)

| Request | How to use it |
|---|---|
| `GET /v1/panels` | Read `revision`, `generation`, `active`, `items`, `publisher` (`none`, `self` or `other`), `pending` and `outcome` (`idle`, `pending`, `confirmed` or `unavailable`). Guest hides the catalog and active ID. |
| `PUT /v1/panels` | Publish `revision`, `active` and `items`, a nonempty list of unique `{id,name}` pairs. The first write links this publisher. Keep the current active ID when editing the catalog. The publisher retains entity bindings and actions. |
| `POST /v1/panels/select` | Send `id` and `revision`. The TV returns the current state. A change adds `requested` and sends the publisher a private `panel.requested` event. Only the requester and publisher can read the pending `request_id`. |
| `PUT /v1/panels/active` | The publisher sends `revision`, `id`, a higher `generation`, `display` and `chips`. Include the matching `request_id` only when fulfilling a pending selection. An identical retry of the current generation is safe. |
| `DELETE /v1/panels/select` or `DELETE /v1/panels` | The publisher sends `revision` to cancel the request or unlink the catalog respectively. |

For example, `{"revision":0,"active":"default","items":[{"id":"default","name":"Everyday"},{"id":"movie","name":"Movie"}]}` publishes names only. To request Movie, use `{"id":"movie","revision":1}` if the current revision is 1. A pending response means the old panel is still active. Poll GET for up to ten seconds. Confirm the requested ID, a newer generation and `outcome: confirmed` before reporting a change. A timeout leaves the previous panel in place.

The activation replaces the publisher’s controls together with their display settings. Each chip needs a unique `qp_<generation>_<key>` ID, `source: quick_controls`, `visibility: on_demand`, `position` and `kind` (`control` or `status`). Control buttons require `keep: true`. Scope per-position display maps to one position. Avoid real entity IDs, URLs and service details. Ignore presses for a retired generation. Unrelated status chips remain. For a stale revision or a conflicting request, read the current state before proceeding.

## Saved camera tours

When `tours_v1` is true, `GET /v1/tours` returns `revision`, `items`, `active` (empty if none), `state` (`idle`, `running`, `paused` or `manual`) and an optional `reason`. Guest hides the list and active ID and reports `privacy`. To replace the TV catalog, send `PUT /v1/tours` with the current revision and the complete list. This example assumes two existing [shared cameras](COMPANION.md#share-a-camera-on-the-tv).

```json
{"revision":0,"items":[{"id":"outside","name":"Outside","feeds":["porch","garden"],"mode":"rotate","interval":15,"preload":"next","start":"minimized"}]}
```

- Use up to eight distinct tour IDs. Each `name` is 1–40 UTF-16 units of plain text. Each `feeds` list holds 1–16 distinct saved camera keys matching `[a-z0-9_-]{1,32}`. Never put a URL, password or stream token here. A missing camera returns 409 `camera missing`.
- Supply `interval` (5–600 seconds), `start` (`expanded` or `minimized`) and `preload`. Use `rotate` with `next`, `all` or `on_demand`, or `wall` with `on_demand` and optional `max` (1–9, default 4). Creation and editing require TV Pro or Complete. You may still delete saved entries after expiry.
- To run a saved tour, send `POST /v1/tours/run` with `{"id":"outside","action":"start"}`. Other actions are `pause`, `resume`, `previous`, `next`, `stop` and `test`. Test opens a silent 12-second preview without advancing the live tour. Refresh the state on 409 `tour inactive`. A purchase or restart never starts a tour.
- [Home Assistant tours](CAMERAS.md#saved-camera-tours) use a separate catalog. On `start` only, the owning controller supplies an ephemeral `monitor` with fresh streams, a matching run ID and a rotating or wall layout. That run stays under its controller. A TV or phone selecting a saved tour uses only `id` and `action`. After expiry a running tour becomes a muted manual view within the installation’s Free limits. Stepping and stopping remain available.

## Camera monitors

Send a single URL or an ordered list to `POST /v1/monitors`. A monitor defaults to one persistent, silent card with small rounded corners and Expand and Dismiss buttons. A repeated ID replaces the monitor and starts at its first source. Separate IDs can be visible together. Manual switching, compatible preload-next and manual pages of up to four feeds stay Free. Original Free, TV Pro and Complete can also rotate, turn pages on a timer, preload all compatible feeds or show up to nine at once. The largest populated page is `min(max, stream count)`. Even an explicit wall `interval` on one page requests automatic paging. The receiver checks the [button limits](#camera-framing-and-button-events) and paid visual settings before replacing an existing monitor. An invalid button list returns 400 `bad monitor`. A per-feed button list on a wall returns 400 `bad streams`. Valid layouts that require Pro return 402 on a Free TV.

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

`streams` takes a URL, a source object or a list of 1–16 of either. Each object has one source from `url`, `whep`, `webrtc`, [`push`](#outbound-push-streams-stream_push_v1), `mjpeg` or `snapshot`. WebRTC, push, MJPEG and snapshots are never preloaded.

- Sources accept `tcp`, `timeout`, `muted`, `decoder`, `buffer_ms`, `cert_sha256` and a timestamped `preview`. Only MJPEG and snapshots accept `headers`. Check receiver support before adding a [backup](#camera-recovery-on-lg-webos).
- Prefer `cert_sha256` to `tls_insecure`. Samsung Tizen and LG webOS accept self-signed HTTPS or RTSPS certificates with `tls_insecure` only for private, link-local, loopback or `.local` hosts (other hosts return `400 bad video`). Android TV and Fire TV ignore `tls_insecure` and require system trust or `cert_sha256` (on `rtsps://`).
- Set `name` and `crop` per source. Pro also supports per-feed `buttons`. Source names override the shared title.
- Card fields `id` (default `monitor`), `category`, `title`, `look`, `icon`, `style` and `wake` are optional. A Pro Look on a TV without Pro [keeps the category appearance](#card-looks-without-pro). All sources must validate before an existing card is replaced.

A monitor shows its feeds in one of three modes.

| Field | Values | Default |
|---|---|---|
| `mode` | `single` shows one feed, `rotate` advances to the next feed on its own, `wall` shows several feeds at once in a grid | `single` |
| `interval` | 5–600 seconds between automatic advances. Not with `single`. | 15 for `rotate`; manual for `wall` |
| `max` | 1–9 feeds per wall page. Wall only. | 4 |
| `buttons` | 1–2 buttons on New Free, 1–4 on Original Free or 1–6 on Pro replacing Expand and Dismiss, with exactly one `dismiss` and at most one `expand`. Event buttons keep the monitor open (unless `keep: false`) and their `card.button` adds `mode` and `stream_index`. | Expand, Dismiss |
| `start` | `minimized` (corner) or `expanded` (full screen). HUD monitors open minimized. | `minimized` |

In 0.7.8, a stream in `single` or `rotate` can supply its own `buttons` array (Pro). Each override needs one Dismiss, just like the shared array. A stream without an override inherits the shared buttons. A `wall` only accepts a shared layout. Use `stream_index` with the event’s card and button IDs to identify the active feed. The TV rejects an unsupported paid layout before replacing the view.

A wall shows up to `max` feeds per page (1–9) in a 1×1, 2×1, 2×2, 3×2 or 3×3 grid. It defaults to the large card size. Press **Left** or **Right** to turn pages or set `interval` for automatic paging. Wall feeds are muted. They accept URL, `whep`, `webrtc`, `mjpeg` and `snapshot` sources. Check for `stream_push_v1` before sending a `push` source.

- **Before the first frame**, the TV can show a timestamped `preview` fetched when the wall arrived, for up to 120 seconds. A returning URL feed can show the frame from when its page closed, marked **Last seen** with the time. Other sources show a recent preview or **Connecting…** until they play.
- **During playback**, each cell saves a small copy of a healthy frame every 5 seconds. WebRTC and WHEP pages send one when they can count frames.
- **If frames stop**, the TV shows **Reconnecting…** over the last healthy frame with its **Last seen** time. This takes 4 seconds for URL feeds or 7 seconds for `whep`, `webrtc`, `mjpeg` and `snapshot`. The attempt ends after 30 seconds.
- **If a feed fails**, the still stays visible. That cell retries after 5, 15 and 30 seconds, then every minute while the monitor stays open. Other cells keep playing.

Walls require `preload: on_demand`. In `rotate` mode, `preload` defaults to `next`. **Left** or **Right** restarts the rotation timer. How many streams play smoothly depends on the TV, codec, resolution, frame rate and foreground video.

```json
{"id":"outside","mode":"wall","max":4,"start":"expanded","streams":["rtsp://porch.example/live","rtsp://garden.example/live","rtsp://drive.example/live"]}
```

`preload` controls which sources each TV opens while the monitor is visible.

| Value | Connections per monitor |
|---|---|
| `on_demand` (default for single and wall) | Opens the selected feed. Leaving a feed closes its player. |
| `next` | Also prepares the next feed in the last browsing direction, wrapping at either end. Initially looks ahead to the right. |
| `all` | Starts the selected feed first, then prepares the other compatible feeds one at a time, up to the TV’s resource limit. |

Samsung sets reserve the video decoder for the selected feed. They can buffer an RTSP stream, a short MP4 clip (up to 8 MiB) or a simple on-demand HLS playlist in memory. Live HLS and sources that exceed the buffer open on selection. The Tizen 4–8 receiver keeps at most one standby. The Tizen 9 receiver keeps up to two.

Standbys are silent. Preloading costs bandwidth and may keep battery cameras awake. Multiple TVs can open separate sessions. Camera session limits, expiring URLs and available TV decoders can still delay a switch. An unavailable standby can be opened on selection. Dismissal, replacement and receiver screen-off release the players. Parking the remote leaves the monitor visible and its preload policy active.

Use **Left** or **Right** to switch feeds and **Down** for actions. Use **Up** from the bottom row for the first row, then **Up** again to browse. **Back** shrinks a full-screen monitor. From an independent corner monitor, **Back** keeps the video visible and returns the remote to the current app. A parked overlay receives no D-pad keys, including **OK**. It stays parked when you post its ID again or when another card ends, until a focus request, a remote key or an arrow in the open HUD returns to it. An expanded monitor always has the remote.

- Send `POST /v1/monitors/focus` with `{}` for the last visible monitor you used, or `POST /v1/monitors/{id}/focus` for one monitor. Both keep the current feed and player. An unknown monitor returns 404. A monitor that can’t take focus returns 409.
- Read `GET /v1/cards/{id}` for an active monitor’s zero-based `stream_index`, `stream_count` and `focused` flag.
- Send `DELETE /v1/cards/{id}` to dismiss it.

#### `POST /v1/monitors/{id}/select`

Switch feeds without the remote. Send only `{"index": n}`, where `n` is the zero-based position in `streams`. Requires `monitor_select_v1` and Herald Pro.

The monitor can be visible, waiting or hidden in the HUD. A hidden monitor uses that feed when it opens. Selecting the current feed keeps its player running. Rotating monitors restart their timer, just as with **Left** or **Right**.

Success returns `ok`, `id`, `category`, `state`, `reason` and `stream_index`.

| Response | Cause |
|---|---|
| 400 `bad index` | Missing, extra, fractional or out-of-range index |
| 402 `Herald Pro required for switching monitor feeds` | Pro is inactive on the TV |
| 404 `unknown monitor` | No monitor with that ID |
| 409 `wall monitor` | This monitor shows a wall |

Every edition supports focus and HUD requests without Android Accessibility, and so do the [shortcut intents](#shortcut-intents) for remote mappers. With the Remote shortcut edition or the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on), enable **Hold Back** to focus the last parked monitor on supported TVs. [Remote shortcut defaults](SETUP.md#focus-a-camera-monitor-with-the-remote)

#### `POST /v1/monitors/{id}/motion`

[Follow motion](HOME_ASSISTANT.md#follow-motion) uses this endpoint. It requires Herald Pro, `monitor_motion_v1` and paired credentials. Send `owner` as a 32-character lowercase hexadecimal fingerprint of the automation and ordered camera list. This prevents accidental collisions. The paired client and TV’s Pro entitlement authorize the request.

| Additional fields | Behavior |
| --- | --- |
| `index` | Select a feed on the matching managed monitor. Return 404 `unknown monitor` when absent. |
| `index`, `streams` | Create a single monitor on the requested feed only if the ID is free. Use 1–16 streams in the same format as a regular monitor. |
| `close: true` | Close a matching managed monitor. Return `closed: false` if already absent. |
| `hold_seconds` alone | Renew the local timeout without switching cameras. Return `renewed: false` if absent. |

Home Assistant computes `owner` from the automation entity ID followed by its ordered camera entity IDs, joined with `|`. It uses the first 32 hex digits of the SHA-256 digest of that UTF-8 string. Keep it stable for the lifetime of the managed view. A new camera order can require dismissing the old monitor first. A renewal never creates a monitor and cannot put a timer on a persistent one.

The zero-based `index` must be an integer in 0–15 and within the stream list. Creation and selection can also include `hold_seconds` (100–3690) for motion-only views. Omit it for a persistent view. Creation uses the existing WebRTC claim and release rules. The route rejects Free callers with 402, invalid fields or bounds with 400, and owner conflicts or creation over an occupied ID with 409 `monitor conflict`.

### Status overlay (HUD)

Set `display.clock_visibility` and `display.chip_visibility` independently through `PUT /v1/settings`. Both accept `always` (default), `with_cards`, or `on_demand`. Enable the clock with `display.clock_enabled`.

When the HUD is open and no card controls the remote, a **Back · Close HUD** hint appears at the bottom using `display.chip_look`. Set `display.hud_close_visibility` to `always` (default), `briefly` (fade after 4 seconds) or `never`. **Back** still closes the HUD. After a `briefly` hint fades, the next key brings it back. On Android TV that key does nothing else while the hidden hint is selected, and the hint stays away while the HUD’s own camera is shown. On Samsung and LG the hint is only a picture that can't be selected, and it stays away when chips or a camera leave no room for it.

The HUD opens on the first Quick Control. Without one, Samsung and LG start on the first chip with a button. Android TV does so too when the armed monitor is shown or the close hint is set to `never`, and otherwise starts on the hint. Arrows move to the nearest chip or camera in that direction and stay put when there is none. A `top` or `bottom` chip row that would touch a corner row or a corner clock moves to the line past it, and beside a camera it slides to the free side, also while the HUD is closed. If there is no chip to select, a camera on screen gets the remote, parked or not. The viewing mode button reads **Mode: Normal**, with **· Auto** when a rule or the default chose the mode.

Set `display.hud_on_card` to control what happens when an interactive card arrives while the HUD is open: `pause` (default) temporarily hides the HUD and restores it (including the HUD monitor's feed and expanded state, and the camera that had the remote) once the card clears; `keep` keeps the HUD open alongside the card and gives the card the remote (Back dismisses an incoming card, or parks an incoming camera in its corner, and returns focus to where it was in the HUD: the chips or a camera); `close` dismisses the HUD immediately. Same-category `stacking: replace` cards never evict an open camera monitor.

Clock display options also include `display.clock_pill` (boolean, wraps the clock in a pill styled with `display.chip_look`), `display.clock_date` (`none`, `short`, `full`), and `display.clock_seconds` (boolean). Status chip bars accept `display.chip_max_visible` (1–10, default `5`) and `display.chip_layout` (`row`, `column`, or `grid`).

A paired client can read `GET /v1/hud` or send `PUT /v1/hud` with exactly `{"open":true}` or `{"open":false}`. For a closed HUD with an armed monitor, the response is `{"ok":true,"open":false,"paused":false,"monitor_state":"hidden"}`. Repeating a request is safe. `open` tracks the visible manual session; `paused` is true when `display.hud_on_card` is `pause` and the HUD is waiting for an incoming interactive card to clear. The monitor state is `none`, `hidden`, `waiting` for admission, or `visible`. Opening works while a corner monitor has the remote, which parks that monitor. An expanded monitor or a card with buttons returns 409 `another card has focus`. An empty HUD (no chips, clock or monitor), sleeping TV or missing overlay permission also returns 409 on open. Closing works even while asleep and cancels a paused HUD.

Send `"visibility":"hud"` in a monitor request to arm one camera monitor per TV. Its default visibility is `independent`. A HUD monitor waits for an open session and a free slot. Back from the corner hides it and releases all streams, including preloaded ones. Opening again reconnects at the selected feed. Named focus can reveal it directly when a slot is available. Reuse the ID to replace expired URLs or change the mode: an open monitor (independent or HUD) stays open, expanded if it was, focused if it was, with the same button selected. Delete it before arming a different ID. Clear, Dismiss, expiry, or stopping the receiver removes the definition. [Shell example](../examples/curl.md#open-a-status-overlay)

### Camera framing and button events

Read `GET /v1/status` before using new camera features. Check `camera_crop_v1` for framing and `monitor_buttons_v1` for per-feed layouts. `max_card_buttons` describes receiver support, including Pro. Prefer `allowances_v1.card_buttons`. On a pre-policy receiver use `free_card_buttons` for Free and assume at most three buttons on older receivers without these fields. Count Expand and Dismiss. [Working curl example](../examples/curl.md#try-a-camera-button)

**Framing.** Use `"crop":{"x":40,"y":55,"zoom":140}` inside `video` or a monitor source. At least one field is required. Whole numbers only. Horizontal and vertical anchors default to 50 and range from 0 to 100. The zoom defaults to 100 and ranges from 100 to 300. The minimized picture fills the frame before zooming. Expanding fits the whole picture. Omit `crop` to preserve the ordinary media fit. [Examples](CAMERAS.md#frame-a-camera)

**Buttons.** Four actions use two rows of two. Five use three above two. Six use three above three. When the receiver accepts a new button layout on the board, its response can include `event_seq`. An announcement waiting for speech (`pending_voice`) or a duplicate request may omit it. Read the status stream and cursor before posting. Use the returned `event_seq` when present, otherwise start from that pre-request cursor. Match a fresh `card.button` to the same stream, card ID and button ID. With monitors, check `mode` and zero-based `stream_index` too. A wall index identifies a page. Discard the old cursor on a restart, reset or gap. [Event delivery](#get-v1events)

The TV handles Expand and Dismiss locally. Only an event button emits `card.button`. For an ordinary card, set `keep: true` to leave it open. Monitor event buttons stay open by default. From 0.8.0 the TV displays a blue arrow for a kept press. A client can [confirm that press](#post-v1buttonsconfirm) to show a green check. Older TVs show a check for the local press.

**Home Assistant only.** [`camera_controls`, `camera_navigation_first`, `first_reply` and `camera_toggle`](HA_ACTIONS.md#camera-buttons-in-home-assistant) belong in Home Assistant service calls. Send ordinary `buttons` to the TV. Home Assistant adds `device_id` and `entry_id` to its `herald_event`. For fresh matched controls it also adds `camera_control: true` and `camera_offered_at` (offer time in epoch seconds). A listener for hand-written `buttons` should match the device, card and button without requiring this marker.

For blueprint replies, Home Assistant checks the offering TV, view, button and applicable feed. A press must be newer than the offer’s sequence and no more than 30 seconds old. Repeated sequences are ignored. A fast TV clock is tolerated when the offer includes `event_seq`. Without it, the timestamp must also be within two seconds of the offer or later and no more than two seconds ahead of Home Assistant.

On New Free, `camera_controls` fits Expand and Dismiss with no replies, or Dismiss and one requested reply. On Original Free it fits up to three shared replies by omitting Expand. From integration `0.15.0`, when a Free TV advertises `allowances_v1`, Home Assistant trims over-limit `camera_controls` and explicit `buttons` to what fits (keeping the first buttons in order, preserving Dismiss on monitors, and omitting per-feed buttons) and reports what was left out; see [Over a Free limit](HOME_ASSISTANT.md#over-a-free-limit). Hard structural ceilings (more than 4 `camera_controls` actions or more than `max_card_buttons` / 6 buttons) and older TVs without `allowances_v1` are still rejected, and the TV enforces its own limits.

### `POST /v1/buttons/confirm`

Requires pairing and `button_receipts_v1: true`. After handling a kept `card.button` event, echo its `receipt` field to the same TV. The JSON body must contain only `{"receipt":"h_0123456789abcdef0123456789abcdef"}`. Replace the example value with the one from the event. The format is `h_` and 32 lowercase hexadecimal digits.

A matching press on a visible card returns `{"ok":true,"applied":true}` once within 15 seconds. A stale, duplicate or unknown receipt returns `{"ok":true,"applied":false}`. Only the latest kept press on each live card qualifies. Removing or replacing the card, changing feeds or turning off the Android screen invalidates it. Malformed receipts return 400 `bad receipt`.

The confirmation changes only the visual feedback. It never executes an action, extends the card or emits another button event. Home Assistant exposes the short-lived value to automations as `button_receipt` and provides [`herald.confirm_button`](HA_ACTIONS.md#confirm-a-button-press). Omit this step on older receivers.

### `POST /v1/buttons/reply`

For [one reply across TVs](HA_ACTIONS.md#one-reply-across-tvs), check `shared_replies_v1`, `button_receipts_v1` and Pro on each selected TV. Use the same explicit `id` and a fresh `reply_session` (`r_` followed by 32 random lowercase hex digits) on every copy of one camera card or independent monitor. Use kept event buttons. A new ring gets a new session even if the card ID stays the same. HUD and motion-managed monitors cannot participate.

The paired client coordinates the visit. Only the first valid press can win. Keep the event’s `reply_session` and single-use `receipt` private. Send exactly four fields per request.

| Destination | `phase` | Other fields |
| --- | --- | --- |
| TV that pressed first | `claim` | `id`, `reply_session`, `receipt` |
| Other selected TVs | `pending` | `id`, `reply_session`, `room` |
| First TV after success | `confirmed` | `id`, `reply_session`, `receipt` |
| Other TVs after success | `confirmed` | `id`, `reply_session`, `room` |

`room` is the first TV’s HA area or “Another TV”, up to 32 UTF-16 units on one line. If someone answered on a phone, `room` is that person’s name. No TV then gets a `claim`, and every TV gets `pending` and `confirmed`. Proceed with the action only when the original TV returns `{"ok":true,"applied":true}` for the claim. Stop on a timeout or `applied: false`. Never retry a claim or repeat the action. Use the shared route for confirmation. The ordinary confirmation route cannot claim a visit. Without confirmation within 15 seconds, the TV shows **Reply unconfirmed**. A result stays for up to 3.5 seconds, subject to the original card timeout. An unanswered visit expires after at most 90 seconds.

### WebRTC sources

Use `video.whep` for an HTTP or HTTPS WHEP endpoint such as go2rtc `/api/webrtc?src=<name>`, Frigate or MediaMTX. The player page uses the endpoint’s origin as its base URL. Its same-origin POST needs no CORS setup. URL credentials (`user:pass@`) become an `Authorization: Basic` header.

The TV sends DELETE to the returned session `Location` only if the scheme, host and port match `video.whep`. It keeps the `Authorization` header if present and follows no redirects. Relative locations resolve against the URL that answered. Cleanup also runs if the player closed while waiting for the POST response (up to 20 seconds).

A wall page can share one WebView to save memory if all tiles use WebRTC or WHEP, there are at least two tiles and they share at most one WHEP origin.

Use `video.webrtc` to broker a session from a paired client. Include a `token` (22–64 characters from `A–Z a–z 0–9 _ -`), `ice_servers` (up to 8 RTCIceServer objects) and an optional `data_channel` name.

When the TV emits `video.offer`, read the offer. Post the camera’s answer and candidates in order, each with the offer’s `attempt`. Early candidates wait on the TV until the answer applies. Home Assistant handles this for `video.camera` entities with WebRTC support.

### MJPEG, snapshot and decoder options

`video.mjpeg` and `video.snapshot` accept an `http` or `https` URL. Optional `user:pass@` credentials become `Authorization: Basic`. Both render as images without a video decoder. MJPEG (`multipart/x-mixed-replace`) uses UI backpressure and wall frame-rate and dimension limits to drop stale frames on slow TVs. The default snapshot interval is one second on Android TV and two seconds on LG webOS.

On Android TV, Herald probes HTTP(S) `video.url` links without a video or playlist extension off the main thread. It uses the MJPEG or snapshot player for `multipart/x-mixed-replace` and `image/*` responses.

**Custom headers.** Use `video.headers` only with `mjpeg` or `snapshot`. Requires `media_headers_v1`.

- Send up to 8 headers and 4096 characters total across names and values. Names take 1–64 RFC token characters and must be unique ignoring case. Values accept up to 2048 printable ASCII or tab characters. CR and LF are forbidden.
- Herald returns 400 `bad video` for `Host`, `Content-Length`, `Transfer-Encoding`, `Connection`, `Keep-Alive`, `Upgrade`, `TE`, `Trailer`, `Proxy-Connection` and `Expect`.
- A custom `Authorization` header overrides URL Basic auth. Cross-origin redirects strip URL Basic auth and all supplied headers. Logs, `/v1/status`, `/v1/cards`, `/v1/cards/{id}` and `/v1/events` omit header values.

**Android TV and Fire TV decoder and buffering.** Both options require TV app 0.7.1 or later.

- `video.decoder` overrides `display.video_decoder`. Both `auto` (default) and `hardware` try hardware first. On errors or stalls they retry software with a new `TextureView`. Choose `software` to skip hardware. ExoPlayer also retries muted after audio sink or codec errors.
- `video.buffer_ms` (`100`–`10000`) sets the ExoPlayer start buffer. Defaults are `250` ms to start and `500` ms to rebuffer.

**LG webOS decoder.** Requires `software` in `video_decoders`. `video.decoder` wins over `display.video_decoder` for that video.

- `hardware` always uses LG’s player, which takes the TV’s main video output. The programme behind can turn black.
- `software` never opens LG’s player. Herald decodes H.264 from `rtsp`, `rtsps`, `webrtc` and `whep` sources itself. Otherwise it shows `video.fallback`, or says that the live view is unavailable without one. The same choice in `display.video_decoder` falls back to `auto` on a TV that cannot decode H.264 itself.
- `auto` (default) lets a card follow the TV’s video outputs. Walls and monitors use LG’s player.
  1. Both outputs are free: LG’s player first, then software video, then the fallback. Without a fallback, LG’s player on the main output if that is still free.
  2. Only the main output is taken: software video, then LG’s player on the second output if `second_output` is `ok`, then the fallback. Without a fallback, LG’s player is the last resort and the programme can turn black.
  3. Both outputs are taken: software video, then the fallback. Without a fallback, LG’s player is the last resort, as in 2.
  4. Only the second output is taken, as LG’s Home screen does: software video, then the fallback. Without a fallback, LG’s player.
  5. The TV does not say who holds its outputs: as in 4.

An output is taken when another app or another Herald camera holds it. In `auto` only one card at a time has LG’s player. When the camera itself stops or cannot be reached, the card goes to its fallback or says that the live view is unavailable, and does not take the main output as a last resort.

LG’s player is asked for the second output only for `rtsp`, HLS and MP4 sources. A card that asks for sound gets LG’s player on the main output when both outputs are free. Shown in software or on the second output, it is silent. On the second output the TV can place the programme in front of the camera. Where the TV says so, the card goes on to its next step after three seconds.

**Session ownership.** A token belongs to the paired client that sent it with a card, monitor or announcement. The same value from another client identifies a separate token. Requests for a token the client never sent return 404. Only the owner receives `video.offer`, `video.closed` and `video.retired` events. MQTT never receives them. Cards and announcements over MQTT or ntfy can’t carry a `webrtc` source.

Each player opening gets a new `attempt`. An answer for an older attempt returns 409 `stale attempt`. When the TV emits `video.retired`, close the camera session and forget the token.

- Refused requests and skipped cards retire their tokens immediately.
- A monitor keeps its tokens until it ends, including replacement under the same ID. An announcement keeps its card’s tokens until the job ends.
- The TV accepts up to 256 tokens across all clients. Further requests return 429 `too many cameras`.

| Route | Request | Success | Errors |
|---|---|---|---|
| `GET /v1/webrtc` | No fields | `ok`, `stream` (receiver run, as in status), `tokens` (this client’s live tokens and the `attempt` with a ready offer, or null) | Shared checks |
| `GET /v1/webrtc/<token>` | No fields | `ok`, `sdp`, `attempt`, `muted` | 404 `unknown token`, 409 `try later` before the offer exists |
| `POST /v1/webrtc/<token>` | `attempt` plus one of `answer` (sdp), `candidate` with `sdpMid` and `sdpMLineIndex`, or `error` (code) | `ok` | 404 `unknown token`, 409 `stale attempt`, 400 `bad webrtc` |

A TV older than this API answers 404 to GET /v1/webrtc; clients skip reconciling with it.

### Outbound push streams (`stream_push_v1`)

Receivers that advertise `"stream_push_v1": true` and `"push"` in `video_transports` on `GET /v1/status` accept JPEG frames pushed outbound from a paired client over the existing pinned HTTPS connection, without requiring the TV to reach the camera or Home Assistant directly.

- Use `"push": {"token": "<token>"}` as the source on a card, announcement or monitor. For a backup, put `push` inside `fallback`. Tokens are 22–64 characters from `A–Z a–z 0–9 _ -`.
- **Client isolation & limits:** Like WebRTC tokens, each push token belongs strictly to the paired client that claimed it (404 `unknown token` from any other client). Cards and announcements arriving over MQTT or ntfy cannot carry `push` tokens. Up to 64 push tokens may be live across all clients; further requests return 429 `too many cameras`.
- **Events:** Only the owning client receives `stream.opened` (`id`, `token`, `attempt`), `stream.closed` (`id`, `token`, `attempt`), and `stream.retired` (`tokens`). Each player attempt increments `attempt`; when a card or monitor ends, unused push tokens retire immediately.

| Route | Request | Success | Errors |
|---|---|---|---|
| `GET /v1/streams` | No fields | `ok`, `stream` (receiver run, as in status), `tokens` (this client’s live push tokens mapped to the active `attempt` or `null`) | Shared checks |
| `POST /v1/streams/<token>/frame` | Raw JPEG body (`4`–`524288` bytes, valid SOI `FF D8` … EOI `FF D9`). Optional query `?attempt=<n>` | `ok`, `attempt`, `size` | 400 `bad frame` (non-JPEG, empty, or malformed `attempt`), 404 `unknown token`, 409 `try later` (no active player sink yet), 409 `stale attempt`, 413 `body too large` (> 512 KiB) |

### Camera recovery on LG webOS

When `video_transports` includes `fallback`, a `url`, `whep` or `webrtc` source can have one backup. Set `video.fallback` to an object with one `mjpeg` or `snapshot` URL, or a [`push` token](#outbound-push-streams-stream_push_v1) on TVs with `stream_push_v1`. The receiver can switch once if video fails to start or stops delivering frames.

For a wall preview, `card.media` reports `kind: image`, `state: shown` or `failed`, and `ms` since acceptance. The zero-based `stream_index` identifies the feed in the original `streams` list, even after a page change. `cell_index` gives its position on the current page. Tile times stay separate from the card’s `still_ms`.

A `card.media` event with `kind: video` and `state: playing` reports the first frame. A nonempty `fallback` means the backup supplied it. Neither event timing nor WebRTC connection state tells you whether another app covered the picture.

For push, wait for `stream.opened` and send its `attempt` on each upload. Stop on `stream.closed` and discard retired tokens even if the backup never opened. After an event gap, check `GET /v1/streams` before resuming.

## Pairing and device identity

From 0.9.0, check for `companion_v1: true` in the public identity before using the [phone endpoints](COMPANION.md#local-api). Include `role` with the exact value `sender`, `household` or `manager` on both pairing calls. The finish response echoes it. A malformed role returns 400. Changing it between steps counts as a wrong code. Omitting the role on both requests retains the original full-access behavior. A Sender or Household token works only under `/v1/companion` and on `DELETE /v1/clients/self`. A Manager token also works on the [management routes](COMPANION.md#tv-management-manager-role), including [camera search](COMPANION.md#camera-discovery-and-probe) and [iPhone alert status](COMPANION.md#iphone-alerts). A request outside that scope returns 403. Companion voice uploads have the same 3 MiB body limit as `POST /v1/announce`.

The TV app generates its UUID at first start. Discovery names can change. Pairing uses a six-digit on-screen code valid for 120 seconds. One code may be active at a time. Canceling it or entering a fifth wrong code starts a 60-second lockout on every platform (Android TV, Fire TV, Samsung Tizen and LG webOS). Restarting the service discards the code. A successful pairing removes it and displays the client name for five seconds.

A network-started code appears in its own non-focusable overlay and binds to the trimmed client name and requested permissions. A code started under **Pairing & clients → Pair an app or script** takes its client name at finish. A TV-started code stays valid until it times out, also after you leave the pairing screen, and shows again when you come back. The code stays out of card history, events, backups and MQTT. Save the token returned at finish on the client. The box stores its SHA-256 digest, name and timestamps. Tokens contain 32 random bytes encoded as unpadded base64url. Up to 16 clients may pair; use the TV to remove a named client.

### `GET /v1/info`

| Request | Success | Route errors in check order |
|---|---|---|
| Public. No fields. | `ok`, `app` (`herald`), `version`, `edition` (`standard`, `remote_shortcut`, `play`, `tizen`, or `webos`), `api` (2), `tls` (true), `cert_sha256` (64 lowercase hex digits, SHA-256 of the DER certificate), `pin_sha256` (44-character standard base64 SHA-256 of its DER SubjectPublicKeyInfo), `id` (UUID), `name`, `model`, `pairing` (allowed), `companion_v1` (phone support), `remote_pairing_v1` (true when headless bootstrap and admin-delegated invite pairing are supported; never reveals whether a secret is currently armed), `busy` (true while Herald shows a card, camera, HUD or pairing code or plays its own sound, so an installer can wait; it never reflects other apps or the screen). | Shared checks. |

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

### `POST /v1/pair/redeem`

Requires `remote_pairing_v1: true` on `GET /v1/info`. Pairs a client headlessly over pinned HTTPS without starting an on-screen six-digit code and without requiring the TV screen to be awake or overlay permission to be granted. Supports two single-use, 256-bit secret formats:

- **First-run installer bootstrap (`hb_<43-char>`):** Provisioned during a privileged sideload install (`herald-tizen-installer install --bootstrap`, `tools/install-adb.sh --start-receiving --bootstrap`, or `herald-webos-installer install --bootstrap`). Only the SHA-256 digest `SHA-256("bootstrap\0" + secret)`, a 32-hex nonce, and a short expiry (≤ 600 seconds) are delivered to the TV; the plaintext secret never touches the TV. Valid **only while zero clients are paired**, grants full (`admin`) access, and records the consumed nonce in `auth.json` (FIFO ring of 16) to prevent replay across restarts.
- **Admin-delegated remote invite (`hi_<43-char>`):** Minted by an already-paired full-access (`admin`) or `manager` client through [`POST /v1/clients/invite`](#post-v1clientsinvite). Stored strictly as a SHA-256 digest `SHA-256("invite\0" + secret)` in TV memory (never written to disk), expires in 30–600 seconds, and binds to the invited role (and optional client name).

| Request | Success | Route errors in check order |
|---|---|---|
| Public (pinned HTTPS). `client` (trimmed 1–64 Unicode code points), `secret` (`^h[bi]_[A-Za-z0-9_-]{43}$`), optional `role` (`admin`, `manager`, `household`, or `sender`). | `ok`, `token`, `id` (device UUID), `method` (`bootstrap` or `invite`), plus `role` when `method` is `invite` and the granted role is not `admin`. | 400 `bad json`, 503 `service stopped`, 400 `bad client`, 400 `bad secret`, 400 `bad role`, 403 `pairing disabled`, 429 `try later` (shared 5-wrong-attempt lockout with interactive pairing), 409 `too many clients`. For `hb_`: 409 `already paired` when at least one client is already paired, 404 `no pairing`, 410 `pairing expired`, 403 `wrong secret`. For `hi_`: 410 `pairing expired` if an invite just expired, 404 `no pairing`, 403 `wrong secret`. Persisting credentials or lockout can return 500 `credential store failed`. |

```bash
read -rs -p 'Pairing secret (hb_... or hi_...): ' secret; printf '\n'
HERALD_TOKEN=$(printf '%s' "$secret" | jq -Rs '{client:"Console",secret:.}' |
  herald -fsS "$box/v1/pair/redeem" --json @- | jq -er .token)
unset secret
```

### `POST /v1/clients/invite`

Requires `remote_pairing_v1: true` and an authenticated full-access (`admin`) or `manager` client. `sender` and `household` tokens return 403 `access denied`. **Non-escalation:** a `manager` client cannot request `role: "admin"` (returns 403 `access denied`). Up to 4 active invites may exist in memory at once; clearing all clients, restarting the receiver, or triggering a 5-attempt lockout clears all pending invites.

| Request | Success | Route errors in check order |
|---|---|---|
| `role` (required: `admin`, `manager`, `household`, or `sender`), optional `client` (trimmed 1–64 Unicode code points binding redemption to that exact name), optional `ttl` (integer 30–600 seconds, default 300). | `ok`, `id` (opaque 8-hex identifier), `invite` (one-time `hi_<43-char>` secret), `role`, `expires_in`, `cert_sha256`, `fingerprint` (grouped hex prefix), plus `client` when bound. | 403 `access denied`, 400 `bad json`, 503 `service stopped`, 400 `bad role`, 400 `bad client`, 400 `bad request` (invalid `ttl`), 403 `pairing disabled`, 429 `try later`, 409 `too many clients`, 409 `too many invites`. |

```bash
herald -sS -H @<(auth) -X POST "$box/v1/clients/invite" \
  --json '{"role":"sender","client":"Phone","ttl":300}'
```

### `GET /v1/clients/invites` and `DELETE /v1/clients/invites`

Requires `remote_pairing_v1: true` and an authenticated `admin` or `manager` client. `GET /v1/clients/invites` lists unexpired invites (`id`, `role`, `created_by`, `expires_in`, and optional `client`) without ever exposing invite secrets or digests. `DELETE /v1/clients/invites` revokes all pending invites (`{"ok":true,"revoked":n}`). `DELETE /v1/clients/invites/{id}` revokes one pending invite by its 8-hex `id` (`{"ok":true}`) or returns 404 `unknown invite`.

```bash
herald -sS -H @<(auth) "$box/v1/clients/invites"
herald -sS -H @<(auth) -X DELETE "$box/v1/clients/invites"
```

### `GET /v1/clients`

| Request | Success | Route errors in check order |
|---|---|---|
| Paired client. | `clients` contains `client`, `created` and `last_used` (epoch seconds). Phone entries also include `role`. `last_used` is exact while Herald runs. It is saved at most once an hour per client, so it can be up to an hour older after a restart. | Shared checks. |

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
| `remote_pairing_v1` | True when the receiver supports headless pairing (`POST /v1/pair/redeem`) and delegated invites (`POST /v1/clients/invite`, `GET`/`DELETE /v1/clients/invites`). |
| `diagnostics_v1` | True when the receiver exposes the privacy-safe diagnostics bundle (`GET /v1/diagnostics`) and offline media self-test probe (`POST /v1/diagnostics/probe`). |
| `chip_actions_v1` | True when the receiver supports chip buttons, focus and tooltip styling, and `outside_until`. |
| `style_v2` | True when the receiver supports extended camera/card/chip style fields (`camera_header`, `live_badge`, `camera_buttons`, `wall_labels`, `media_fit`, `padding`, `image_position`, `max_lines`, `text_align`, `progress_bar`, `chip_size`, `chip_padding`, `chip_gap`) and display options (`clock_pill`, `clock_date`, `clock_seconds`, `chip_max_visible`, `chip_layout`, `hud_close_visibility: never`, `hud_on_card`). |
| `style_v3` | True when the receiver supports visual primitives (`blur`, `surface`, `frame_accent`, `edge_glow`, `layout: edge_glow`), `audio_focus`, `display.dnd`, `hud_open`, `hud_idle_timeout`, per-position chip bar maps (`chip_layouts`, `chip_docks`, `chip_dock_titles`, `chip_dock_clocks`, `chip_dock_colors`, `chip_dock_opacities`, `chip_dock_transitions`), countdown chips, stateful control chips (`variant`: `tile`/`square`/`quick_control`/`icon`/`compact`, `indicator`, `sublabel`, `order`, `meter`, `icon_animation`, `badge`, `tile_size`, `on_color`, `button.step`, `button.confirm`), `metrics` cards, and `web` widget cards. |
| `webview_available` | False when this TV can’t show web pages. Missing on earlier versions of the TV app. |
| `web_cards_v2` | True when `web` cards follow the shared rules in [Web cards](#web-cards). |
| `web_pages` | How many web cards this TV keeps live at once: 0 when it can’t show web pages, 1 on TVs with little memory, otherwise 3. It drops to 1 until Herald restarts when a page stops while others are open. Missing on earlier versions, which keep one. |
| `look_motifs_v1` | True when the receiver draws sculpted Looks: `motif`, its colors, `motif_motion` and `motif_navigation`. |
| `floating_icons_v1` | Supports `camera_buttons: floating` for always-visible corner icons. Use `on_focus` on earlier TVs with `style_v4`. |
| `shared_replies_v1` | Supports [one reply across TVs](#post-v1buttonsreply) with Pro. |
| `button_receipts_v1` | Emits receipts for kept card and monitor presses and supports [confirmation](#post-v1buttonsconfirm). |
| `style_v4` | True when the receiver supports the camera icon button options `camera_icon_buttons` and `camera_icon_opacity`. |
| `style_v5` | True when the receiver accepts `#AARRGGBB` colors (alpha first) on every color field. |
| `focus_hold_v1` | True when the receiver accepts the `focus_while_shown` style key. |
| `monitor_select_v1` | True when the receiver accepts `POST /v1/monitors/{id}/select`. |
| `max_card_buttons` | Largest supported card or monitor layout, currently 6. Use 3 if absent. |
| `free_card_buttons` | Installation limit before Pro, 2 on New Free or 4 on Original Free. Counts Expand and Dismiss. |
| `allowances_v1` | [Effective counts and camera permissions](#installation-limits) for this TV. |
| `viewing_v1`, `panels_v1`, `tours_v1` | Independent support for [viewing modes](#viewing-modes-and-delivery), [saved panels](#saved-quick-controls-panels) and [saved tours](#saved-camera-tours). Check access separately. |
| `viewing_mode`, `viewing_source`, `viewing_selection`, `no_safe_slot` | Effective mode, how it was chosen (`default`, `manual`, `rule` or `guest`), saved user selection (`normal`, `auto`, `cinema`, `gaming`, `guest` or `night`) and the count waiting for safe placement. Note: `viewing.changed` events still carry strictly `mode` and `revision`. |
| `monitor_buttons_v1` | Accepts per-stream monitor layouts (Pro). |
| `camera_crop_v1` | Accepts `video.crop` and `streams[].crop`. `true` on Android TV, Fire TV, Tizen 9.0+ and webOS. `false` on Tizen 4.0-8.x, which shows the full picture. |
| `media_target_v1` | A playback command with `package` only controls a session for that package. |
| `monitor_motion_v1` | Supports managed Follow motion, including owner checks and local expiry. |
| `active_monitors` | Active monitors including hidden or waiting views. Each has `id`, `state`, `mode`, `managed`, `stream_index` and `stream_count`. For walls the positions refer to pages. Authenticated local status includes exact IDs. HA diagnostics replace custom IDs with aliases. |
| `media_headers_v1` | True when the receiver accepts `headers` on `image.url`, `video.mjpeg`, `video.snapshot`, and `video.preview.url`. |
| `animated_gif_v1` | True on Android 9+ (API 28+) receivers that animate GIF image cards; false on Android 8 where the first frame displays as a still. |
| `surface_detail_v1` | Supports [patterns and stripes](STYLES.md#patterns-and-stripes), [card lighting and Pro buttons](STYLES.md#background-light) and the [20 new 0.8.0 Looks](STYLES.md#named-looks). When absent, omit the new fields (including resets), new Looks and Pro button values. |
| `typography_v1` | Accepts [individual typography](STYLES.md#individual-typography) in Look, category, card, monitor and chip styles. Omit all twelve keys when absent. |
| `gradient_stops_v1` | True when the receiver accepts `gradient_stops` in a Look, category, card, monitor or chip style. |
| `focus_ring_v1` | True when the receiver accepts the `focus_ring` style key. |
| `card_width_v1` | True when the receiver accepts an exact card `width`. Omit it when absent. |
| `live_text_v1` | True when cards accept `live_text` and `countdown_until`. |
| `screen_wake_v1` | True when this TV can turn its own screen on for `wake: true` and the media command `wake`. Android and Fire TV need the overlay permission for it. False on Samsung and LG, where Home Assistant wakes the TV. |
| `button_border_v1` | True when the receiver accepts `button_border`, `button_border_color` and `button_focus_border_color`, and `border_color` and `focus_border_color` in one button's `style`. Omit them when absent. |
| `chip_alt_v1` | True when the receiver accepts `alt` and `alt_hint` on a chip `button`. Omit both when absent, or the chip returns 400. |
| `chip_lit_v1` | True when the receiver accepts `lit` on a `quick_control` chip. Omit it when absent, or a saved panel returns 400. |
| `chip_picture_v1` | True when the receiver draws `picture` on a chip. Omit the field when absent, or a saved panel returns 400. |
| `chip_graph_v1` | True when the receiver draws `graph` on a chip. Omit the field when absent, or a saved panel returns 400. |
| `chip_grid_rows_v1` | True when the receiver accepts `display.chip_grid_rows`. Omit it when absent, or a saved panel returns 400. |
| `shortcut_status_v1` | True when the receiver reports `remote_shortcut` whenever this TV has a shortcut provider. |
| `remote_keys_v1` | True when the receiver exposes the [remote keys](#remote-keys) routes: Android Remote shortcut edition, Standard/Play with the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on), Samsung Tizen when supported by the TV, or rooted LG webOS with readable `/dev/input`. False or absent otherwise. |
| `remote_key_labels_v1` | True on Android TV and Fire TV whenever `remote_keys_v1` is: the TV shows [labels](#put-v1remote_keyslabels) for what Home Assistant runs on its Remote keys screen. Absent otherwise. |
| `tv_state_v1` | True on Remote shortcut (`remote_shortcut`) for current app and media tracking. False on Standard and Google Play. |
| `tv_control_v1` | True when the receiver supports TV app listing, app launch, deep links, and media/volume/navigation routes. |
| `pro`, `pro_source`, `pro_deactivated` | Whether Herald Pro is active on this TV, its source (`free`, `license`, or `play`), and whether Pro was explicitly deactivated locally on the TV (tells Home Assistant not to auto-repush a household license). |
| `companion_pro`, `pro_expires_at` | Whether the active license also covers Pro features in the [phone app](COMPANION.md#commands), and when a license with an end date stops, in Unix seconds. `pro_expires_at` is absent for a permanent license. TVs before 0.9 report neither. |
| `edition` | Installed Herald build edition: `standard`, `remote_shortcut`, `play`, `tizen`, or `webos`. Used by Home Assistant to match Android ADB updater packages and skip Android-only controls on non-Android TVs. |
| `hud_open` | True while the TV's status overlay (HUD) is currently open. |
| `video_schemes` | URL schemes a card `video` or monitor source may use: `http`, `https`, `rtsp` and, from 0.6.2, `rtsps`. |
| `video_decoders` | LG webOS: the values `video.decoder` can force, `hardware` and `software`. Missing on earlier versions of the TV app. |
| `soft_h264` | LG webOS: `true` when the TV decoded a test picture itself, `false` when it could not, `null` before Herald’s overlay first opened since the app started. |
| `video_output_check` | LG webOS: `true` when the TV says which app holds its video outputs, `false` when it does not, `null` before the first check. |
| `second_output` | LG webOS: `ok` when LG’s player used the TV’s second output on request, `ignored` when it took the main output instead, `unknown` before a camera has shown it. `ok` does not say that the camera was in front of the programme. Resets when the app starts. |
| `video_transports` | Video source transports supported by this TV: `direct`, `webrtc`, `whep`, `mjpeg`, `snapshot`, `push` (when `stream_push_v1` is true), and `fallback` when it accepts `video.fallback`. |
| `api`, `tls_failures` | API version 2 and number of failed or timed-out native TLS handshakes since service start. |
| `stream`, `event_seq` | Random 16-hex service-start ID and latest event sequence. Use together as a cursor. |
| `screen_changed_s` | Whole seconds since the last Android screen transition observed by Herald. Absent until the TV reports a change. An external display may have separate power. |
| `screen_on`, `overlay_allowed`, `battery_exempt`, `tts_ready` | Screen interactive, permission to draw, exemption from battery optimization and speech engine readiness. |
| `remote_shortcut` | Present when this TV has a shortcut provider, absent otherwise. `provider` is `builtin` (the Remote shortcut edition's own service) or `addon` (the Herald Remote Keys add-on, `co.tbrkr.herald.remote`). With both installed, `builtin` runs the keys and the add-on stays idle. Older TVs omit `provider`; there it means `builtin`. `mode` (`off`, `mute`, `hold_back` or `hold_ok`), `target` (`hud` or `monitor`), `enabled` (Android lists the provider's Accessibility service as on), `bound` (Android has connected it and, for the add-on, its connection to Herald is up), `filtering` (it is asking Android for remote keys right now), `keys` (learned remote keys stored) and `active` (learned keys that run now: all of them with Herald Pro, otherwise the one free HUD or monitor action). Receivers with [pause support](#put-v1remote_keyspause) also report `paused` and `filter_reason`. |
| `outputs`, `audio_busy`, `last_audio` | Available `speaker` and/or `tv`, audio worker busy flag, and latest audio status string (initially `none`, e.g. `said`, `played <key>`, `played voice`, `error voice`). |
| `temp_files`, `clips`, `images`, `chips` | Temporary speech/voice files and counts of cached clips, cached pictures and unexpired chips. |
| `sound_playing`, `quiet_seconds` | Advisory external sound and whole seconds since the latest eligible true sample (initially since startup). |
| `cards_visible`, `cards_queued`, `last_card` | Showing count, queued plus waiting count, and latest card lifecycle summary with id, category and state. |
| `last_camera` | Latest video card since receiver start. Includes card state and end reason, elapsed milliseconds to window display, visible still, first frame and failure when observed, the `failure` reason as in `card.media`, `fallback` when the backup view took over, and preview and playback outcomes. An `rtsp` or `rtsps` card also reports `rtsp_setup` (`complete`, `cleaned`, `profile`, `cached`, `added` or `failed`), `rtsp_setup_ms` when the TV probed the stream for a missing setup, `rtsp_setup_failure` (`timeout`, `closed`, `login` or `other`) when that failed, and `rtsp_audio_dropped` when it dropped an audio track the player cannot use. |
| `last_stop` | null, or the latest unexpected end of the service: `reason` (Android exit reason such as `low memory`, `crash`, `force stopped`, or `stopped unexpectedly` before Android 11), `at` (epoch seconds) and `restart` (`boot`, `update`, `setup`, `shell`, `open`, `watchdog`, `system`). |
| `ntfy` | Worst subscription status: `unauthorized`, `error`, `connecting`, `connected`, or `off` when there are no active subscriptions. |
| `settings_revision`, `mqtt`, `compat` | Current revision, broker status (`off`, `connecting`, `connected`, `error`), compatibility listener (`off`, `listening`, `port in use`). |
| `tv` | TV state and capability summary: `usage_stats_supported`, `usage_stats_allowed`, `notification_listener_supported`, optional `notification_listener_allowed`, `notification_listener_connected`, `app_launch_supported`, `volume_fixed`, optional Android `STREAM_MUSIC` readings (`stream_music_volume`, `stream_music_max` when `> 0`, and `stream_music_muted`), `can_seek`, `volume_set_supported`, `volume_level` (0–100, or null with a fixed volume), `muted`, `navigation_supported`, `app` (`{"package", "label"}` or `null`), and `media` (`{"package", "label", "state", "title", "artist", "album", "duration_ms", "position_ms", "updated_at_ms", "playback_speed", "artwork_hash", "artwork_url"}` or `null`). Samsung TVs with Tizen 9 or later add `series`, `season` and `episode` (whole numbers from 1) to `media` when the app names them. The Remote shortcut edition adds `watch_next` (`package`, `title`, `series`, `season`, `episode`, `duration_ms`, `position_ms`, `artwork_url`; unknown fields are left out) when the app on screen has a Watch Next entry from the last 24 hours and [the grant](ADB.md) is there. It says what was watched, not whether it plays now. |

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
| `card.skipped` | `id`, `reason` = screen_off, dnd, hidden, night, over_playback, privacy, wait_expired, pro_required, owner_removed or no_safe_slot (disabled is reserved) |
| `viewing.changed` | `mode` and `revision`. Read the current viewing state for details. |
| `panel.requested` | `id`, `revision` and `request_id`. Only the linked publisher receives the event. |
| `tour.started`, `tour.changed`, `tour.stopped` | `id`, `state` and optional `reason`. |
| `hud` | `open` (boolean), emitted when the TV HUD opens or closes |
| `chip.button` | `id` (chip), `button` (action ID, `step_up` / `step_down` for remote step presses on chips with `button.step: true`, or `alt_up` / `alt_down` on chips with `button.alt: true`), optional `occurrence` from the publisher |
| `card.button` | `id`, `button` (selected button ID), plus `mode` and `stream_index` for a monitor. Shared camera presses include `reply_session`. Kept presses can include a [single-use `receipt`](#post-v1buttonsconfirm). |
| `remote.key` | `key` (learned key ID), `name`, `gesture` = single_press, multi_press, long_press_start or long_press_end, and `count` (2) on multi_press. Sent only for gestures set to `event`, which needs Herald Pro. |
| `remote_keys.changed` | `revision` of the saved remote key list |
| `remote_shortcut.changed` | `paused` when pause changes on the TV or through the API. Read `/v1/status` for the provider’s current filtering state. |
| `card.media` | `id`, `kind` image or video, `state` shown (image), playing (first video frame) or failed, `ms` since acceptance. Video events also carry an optional integer `diagnostic_seq` correlating the attempt in `GET /v1/diagnostics` without storing card IDs there. Video failure after rendering includes `after_first_frame:true`. A video failure with a known cause includes `failure`: host, connect, timeout, login, not_found, status, format, decode, audio, no_picture, webrtc, relay, certificate (an `rtsps` certificate was refused) or tls (the TLS connection failed). After a switch to `video.fallback`, events include `fallback` with the first source's failure reason (or `unknown`). |
| `video.offer` | `id`, `token`, `attempt`: a `webrtc` source has a WebRTC offer ready at `GET /v1/webrtc/<token>`. Sent only to the client that owns the token. |
| `video.closed` | `id`, `token`, `attempt`: the player for that attempt was released. Close the camera session. A monitor may open the token again. Owner only. |
| `video.retired` | `tokens`: no card or monitor can play these tokens any more. Close their sessions and forget them. Owner only. |
| `announce.started` | `job` |
| `announce.ended` | `job`, `result` = `played`, `error` or `stopped` (Samsung Tizen and LG webOS also include matching `outcome` and `output`), `voice_at` = epoch milliseconds recorded at actual primary audio/speech playback onset (after any intro chime and preparation succeed) or `null` if primary playback never started (queue drain, pre-play cancellation, intro failure or primary startup/preparation failure) |
| `screen`, `sound` | `on` (screen) or `playing` (sound), boolean |
| `settings.changed` | `revision` |
| `client.paired`, `client.removed` | `client` name |
| `tv.app` | `package`, `label`; emitted when the foreground app changes (polled every 2000 ms while the screen is on). |
| `tv.media` | `active` (boolean), `state`, plus now-playing metadata (`package`, `label`, `title`, `artist`, `album`, `duration_ms`, `position_ms`, `updated_at_ms`, `playback_speed`, `artwork_hash`, `artwork_url`) when `active` is `true`, or `active: false, state: "idle"` when all sessions end. Debounced by 500 ms; position-only updates do not emit events. |

## Diagnostics

Receivers advertising `"diagnostics_v1": true` on `GET /v1/status` expose a bounded, memory-only diagnostics snapshot and an offline media self-test probe for support and GitHub issue triage. Both routes require an authenticated management client (`admin` or `manager`; `sender` and `household` receive `403 access denied`) and follow Herald's standard pre-auth check precedence (`400 bad request` → `413 body too large` above `65536` bytes → `401 unauthorized` → `403 access denied` → `405 method not allowed` → body/busy checks).

All fields are strictly allowlisted and stay in process memory only (cleared on receiver restart). Diagnostics never include URLs, IP addresses, hostnames, card IDs, camera names, credentials, tokens, SDPs, file paths, or raw exception messages.

### `GET /v1/diagnostics`

| Request | Success | Route errors in check order |
|---|---|---|
| No body. | `ok`, `schema` (`"herald_diag_v1"`), `uptime_s`, `platform`, `launch_caller` (Samsung only), `media_attempts` (up to 5 recent attempts, FIFO), `last_probe` (object or `null`). UTF-8 JSON is capped at `16384` bytes (trimming optional LG measurements before dropping the oldest attempts). | `401 unauthorized`, `403 access denied`, `405 method not allowed`. |

```bash
herald -sS -H @<(auth) "$box/v1/diagnostics"
```

- **`platform`**: `os` (`android`, `tizen`, `webos`, `host`), normalized numeric `os_version` (`major` or `major.minor`, else `unknown`), `arch` (`arm`, `arm64`, `x86`, `x86_64`, `unknown`), `edition`, `webview_available`, optional `api_level`, `tizen_profile`, `webview_major`, `openssl_dtls_available`, `ui_connected`, allowlisted `codecs` flags (`probed`, `h264`/`h265`/`vp8`/`vp9`/`av1` and `*_hw`/`*_sw`, `mse`/`webrtc`/`rvfc`), and optional `surface_paths`.
- **`launch_caller`** (Samsung only): the application ID the TV named as the caller when Herald was last opened, for example the ID of its home screen or Apps list. A string of at most 128 characters. Only letters, digits, `.`, `-` and `_` are kept, and any other character becomes `?`. It is empty when the TV named no caller. Each launch replaces it. Like the rest of the snapshot it is kept in memory only: Herald does not save it and sends it nowhere else.
- **`media_attempts`**: Up to 5 recent playback attempts ordered ascending by monotonic `seq`. Each entry records `seq`, `age_s`, `mode` (`card`, `monitor`, `wall`, `rotate`), `transport`, `engine`, `outcome` (`in_progress`, `playing`, `ended`, `failed_before_frame`, `failed_after_frame`, `timeout`, `stall`, `fallback`, `cancelled`), `furthest_stage` (monotonic playback milestone), `stages_ms` (up to 24 relative milestone offsets in milliseconds from attempt start), optional `first_frame_ms`, `duration_ms`, `failure_reason`, `fallback_from`, `surface_path`, `software_retry`, `muted_retry`, `codec`, `hw_decoder`, `power_efficient`, `width`, `height`, `fps`, `frames_rendered`, `frames_decoded`, `frames_dropped`, `packets_received`, `packets_lost`, `keyframes`, `freezes`, `stalls`, `jitter_ms`, `decode_avg_ms`, `buffer_avg_ms`, `hls_segments`, and `rtsp_setup`. On LG webOS, `engine` is `webcodecs` when Herald decodes the video itself and `webcodecs_key` when it shows only key frames. `surface_path` is then `canvas`. It is `video_sub` when LG’s player asked for the second output.
- **`media_attempts[].lg_video`** is optional. LG can report software input, decode, draw and drop counts per attempt, queue pressure, first and last picture dimensions, render cost in microseconds, and local timings in milliseconds. These include the first draw, the first overload, the longest gap between draws and the gap from preview to native playback. Delay measures time on the receiver only. A switch to keyframes starts a new attempt with its own counts. Missing fields are unknown. No camera identifier, URL, picture or per-frame history is included.
- **`media_attempts[].keyframes_seq`** is optional. When an LG software player switches to keyframes under load, the full-motion attempt can point to the `seq` of its keyframe attempt in the same receiver session. The optional `recovery_seq` links a keyframe attempt back to software video if the receiver tries to restore motion. Follow a link only when both attempts are present. Other cameras can start between the two attempts, so sequence order alone cannot establish a match.

### `POST /v1/diagnostics/probe`

| Request | Success | Route errors in check order |
|---|---|---|
| Empty body or `{}` (max `65536` bytes). | `ok: true`, `schema: "herald_diag_v1"`, `probe` (`age_s: 0`, `ok`, `elapsed_ms`, optional `failure_reason`, allowlisted `checks`). Cached as `last_probe` for subsequent `GET /v1/diagnostics`. | `413 body too large`, `401 unauthorized`, `403 access denied`, `405 method not allowed`, `400 bad json` (invalid/non-object JSON), `400 bad request` (unexpected keys), `409 busy` (a video card/monitor is currently showing or another probe is already in flight). |

```bash
herald -sS -X POST -H @<(auth) -H 'Content-Type: application/json' -d '{}' "$box/v1/diagnostics/probe"
```

The probe runs strictly offline with zero external network or camera traffic and a bounded wall-clock deadline (`<= 6 s`): capability/H.264 decoder check on Android (capability-only on API < 29), non-visible loopback HLS playlist/segment + OpenSSL DTLS/WebView capability check on Tizen, and offline Chromium codec/local offer check (or headless `ui_connected: false` summary) on LG webOS.

## Cards and cached pictures

### `POST /v1/cards`

| Request | Success | Route errors in check order |
|---|---|---|
| Card object described below. At least one nonblank `title` or `message`, or an `image`, `video`, `metrics` or `web` body. | `ok`, `id`, effective `category`, `state` (showing, queued, waiting, skipped, ended or pending_voice), `reason` (null or lifecycle reason), optional [`event_seq`](#camera-framing-and-button-events) for buttons, optional [`look_replaced`](#card-looks-without-pro). | 400 `bad json`, `bad id`, `bad category`, `empty card`, `bad image`, `bad video`, `bad metrics`, `bad web`, `bad buttons`, `bad priority`, `bad look`, `bad style`, then the spoken-card checks below when applicable. 402 Herald Pro required (for an over-limit button layout, deferred delivery, `metrics`, `web`, individual typography or paid visual effects). Board refusals are 409 `overlay not allowed` or [`playback unavailable`](#holding-a-routine-card), 429 `too many cards`. |

```bash
herald -sS -H @<(auth) -X POST "$box/v1/cards" --json '{"id":"notice","message":"Update ready"}'
```

#### Card Looks without Pro

A card, monitor or announcement card that names a built-in Pro Look still appears when Pro is inactive on the TV, for example after a trial or subscription ends. Herald draws it in its category's Look and adds the ID it left out to the answer: `"look_replaced":"prism"`. The field is absent when the card keeps its Look. The named Look returns when Pro is active again, with no change to your automation. Paid effects in the card's own `style` still return 402. TV apps up to 0.15.5 (LG 0.5.5, Samsung 0.6.7) refuse the whole card with 402.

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
| `wake` | Optional boolean. Turns the screen on when it is off and this card would show. Do Not Disturb, night rules, a hidden category, playback rules and Guest mode still apply, and such a card never turns the TV on. The card answers `waiting`, and shows for its full `duration` once the screen is on. After 15 seconds without a screen it ends as `skipped` with `screen_off`; a card with `duration: 0` keeps waiting. A TV can need several more seconds before it has a picture, so choose a longer `duration`. Ignored with a `delivery` other than `now` and where `screen_wake_v1` is false. |
| `live_text`, `countdown_until` | Optional. With `live_text: true`, `{clock}` in `title` and `message` shows the TV’s time in its own 12 or 24 hour format, and `{remaining}` shows the time left. It counts to `countdown_until` (Unix seconds, 0–4102444800), or to the moment the card closes, and stays at `0:00` afterwards. On a card that stays open without `countdown_until` it is empty. The card keeps its size while the text changes. Speech leaves both out. `countdown_until` without `live_text: true` returns 400 `bad countdown_until`. Needs `live_text_v1`. |
| `image` | Exactly one of `icon` (e.g. `mdi:garage-open`, drawn locally), `key`, `url` (HTTP/S, 2097152 bytes, 5 s; optional `headers` map with the same bounds, forbidden names, and redaction rules as `video.headers`; no redirects, except on Samsung, where headers and credentials stay with the original site; needs `media_headers_v1`) or `data` (base64, 1048576 decoded bytes). Multi-frame GIFs via `url`, `key`, or `data` animate on Android 9+ (API 28+) up to 120 frames and 1920x1080 canvas, downscaled to at most 720 px edge and 518,400 pixels per frame, and pause while hidden or retiring; Android 8 and out-of-bounds GIFs show the first frame as a still, under the same 2 MiB upload/fetch and 1 MiB inline base64 limits. Fetch at acceptance even if waiting. A cache miss, failed fetch or undecodable inline picture leaves the card up and emits image failed. No fetch retry. |
| `video` | Choose one supported source from `url` (RTSP, RTSPS, HTTP/S progressive, HLS or DASH), [`whep` or `webrtc`](#webrtc-sources), [`mjpeg` or `snapshot`](#mjpeg-snapshot-and-decoder-options), or [`push`](#outbound-push-streams-stream_push_v1). No SmoothStreaming. |
| Video options | `tcp` defaults to true. Set it to false to try UDP first. RTSPS always uses TCP. If you omit `muted`, `style.video_sound` controls audio. `timeout` accepts 3–60 seconds. The default is 12 seconds, with a shorter start window for brief LG alerts. `decoder` accepts `auto`, `hardware` or `software`. `buffer_ms` accepts 100–10000. |
| RTSPS | The default port is 322. The certificate must match the host and chain to a trusted authority unless `cert_sha256` pins the camera’s DER certificate by its SHA-256 digest (64 lowercase hex digits). |
| `video.fallback` | Requires `fallback` in `video_transports`. Android TV can switch from `url` to an HTTP(S) `mjpeg` backup before the first frame. [LG webOS](#camera-recovery-on-lg-webos) also supports recovery after a stall. See [JPEG push](#outbound-push-streams-stream_push_v1) for paired clients. |
| `video.preview` | Optional still shown while live video connects. Supply `timestamp` (Unix seconds) and one `key` or HTTP(S) `url` (with optional `headers` alongside `url`, needs `media_headers_v1`). Omit the top-level `image` when using a preview. Use a still no more than 120 seconds old. The TV hides it on the first live frame. Video can start without it. |
| `metrics` | Optional array of 1–6 structured native metric rows rendered without a WebView. Each object requires `label` (1–32 chars) and accepts optional `value` (up to 32 chars), optional `progress` (integer 0–100, draws a bar), and optional `color` (`#RRGGBB`, or `#AARRGGBB` on TV app 0.7.4 or newer, defaults to card accent). |
| `web` | Optional web page (mutually exclusive with `video` and `wall`): required `url` (`http://` or `https://`), optional `height`, `zoom` (50–200 %, default 100) and `interactive` (boolean, default false: touch and pointer input reach the page, while the remote’s arrows stay with the card’s buttons). See [Web cards](#web-cards). |
| `buttons` | Up to two buttons on New Free, four on Original Free or six on Pro. Check [installation limits](#installation-limits) on older TVs. Each has a unique key `id`, string `label` (1–24 UTF-16 units) and `action` (`event` default, `expand`, `dismiss`). Optional `icon` (`mdi:<name>` or `emoji:<1–8 code points>`) draws before the label; with an icon the label may be omitted, which makes a compact icon-only button. `keep: true` on an event button reports `card.button` without ending the card. Optional `style` accepts `background`, `text_color`, `focus_background` and `focus_text_color` as `#RRGGBB`, or `#AARRGGBB` on TV app 0.7.4 or newer. With `button_border_v1` it also accepts `border_color` and `focus_border_color`; a border color alone draws a thin border. Omitted colors inherit from the card. An `expand` action becomes **Minimize** in fullscreen. Selecting it again returns the card to its compact placement and restores the supplied label. |
| `priority` | low, normal (default), high, critical |
| `look` | Optional existing look ID. Omit to keep the category appearance. A Pro Look on a TV without Pro [also keeps the category appearance](#card-looks-without-pro). An unknown ID, null or a non-string returns 400 `bad look`. |
| `announce` | Boolean or speech options. See [Spoken cards](#spoken-cards). |
| `style`, `icon` | Partial style object. Top-level icon takes precedence over style.icon. [Style fields](#style-fields) and [Looks](STYLES.md). |

#### Style fields

Defaults below are the category base before looks and overrides.

Colors are `#RRGGBB`, or `#AARRGGBB` with the alpha first (`00` clear, `FF` solid) to make that color see-through. Alpha needs TV app 0.7.4 or newer. `background`, `backdrop_color` and `chip_tooltip_background` also have their own opacity field. An alpha on one of them sets that field when the style is saved, rounded to 5% (backdrop at most 60%). The opacity fields still work with `#RRGGBB`.

| Field | Values and effect | Default |
|---|---|---|
| placement | top_left, top, top_right, left, center, right, bottom_left, bottom, bottom_right, fullscreen | top_right |
| size | small (24% screen width), medium (32%), large (44%), full (screen width). Fullscreen uses the screen bounds. | medium |
| width | `auto` follows `size`. A whole number from 20 to 100 is a percentage of the screen. `384px` to `1920px` counts on a 1920-pixel-wide screen, so a value looks the same on every TV. Applies to the `card` and `text` layouts, not to full screen. Night, gaming and movie modes that make a card smaller use three quarters of it. Needs `card_width_v1`. | auto |
| text_size | small, medium, large, xlarge. Title/body sizes as % of height are 2.4/1.8, 3.0/2.2, 3.8/2.8 and 4.6/3.4. | medium |
| accent | #RRGGBB accent bar. On side and corner cards the bar faces the screen center. Other placements use the left edge. | Category accent |
| background | #RRGGBB background color. An #AARRGGBB alpha sets `opacity`. | #000000 |
| opacity | Background opacity, 0–100 in steps of 5. At 0 the content remains visible. Built-in card surfaces use 100. Android 12 and later cap pass-through windows at about 80%. On TV-only systems and TVs without a touchscreen, visible cards, strips and pills can receive pointer events inside their bounds without taking remote focus. | 90 |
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
| layout | card, text, strip, pill, edge_glow (only the glow at the edges of the TV, no card) | card |
| blur | none, soft, strong. A frosted sheen. Android 12 and later can also blur the screen behind a centered card. | none |
| surface | flat, tinted (a wash of the accent), gradient (top-to-bottom 3-stop), sweep (left-to-right 3-stop), radial (off-center vignette) | flat |
| background_effect | none, aurora, chase, prism, rain, bokeh, landscape, equalizer, contours, orbit, weave, aurora_glass, ripples, fluted, bloom, liquid, layers. [Background light](STYLES.md#background-light) (Pro) | none |
| effect_color | Main color for the effect. `auto` restores its original hues. Accepts `#RRGGBB` or `#AARRGGBB` in HA and the TV API. | auto |
| effect_highlight_color | Secondary color for the effect. Same values as `effect_color`. | auto |
| effect_motion | still, slow, normal | still |
| effect_strength | 20 to 100 in steps of 10 | 80 |
| effect_x | Horizontal center, integer 0 (left) to 100 (right). -1 uses the original position. | -1 |
| effect_y | Vertical center, integer 0 (top) to 100 (bottom). -1 uses the original position. | -1 |
| effect_scale | Size of any of the 16 effects. Integer 40 to 600 in steps of 10, as a percentage. | 100 |
| pattern | `none`, `dots`, `grid`, `diagonal`, `rings` or `custom` | none |
| pattern_tile | `auto` (Kite) or `pt1:` followed by 288 lowercase hexadecimal digits | auto |
| pattern_spacing | `fine`, `normal` or `wide` | normal |
| pattern_mode | `repeat` tiles the surface. `single` draws one motif. | repeat |
| pattern_x | Motif center from left to right, integer 0 to 100 or -1 for Auto. | -1 |
| pattern_y | Motif center from top to bottom, integer 0 to 100 or -1 for Auto. | -1 |
| pattern_scale | Integer 40 to 600 in steps of 10, as a percentage of the chosen spacing. | 100 |
| pattern_color | `auto` for light or dark ink, #RRGGBB or #AARRGGBB | auto |
| pattern_opacity | Integer from 5 to 35 in steps of 5, as a percentage | 15 |
| stripe | `none`, `left`, `right`, `top` or `bottom` | none |
| stripe_width | `fine`, `normal`, `bold` or `double` | normal |
| stripe_color | `auto` for the accent, #RRGGBB or #AARRGGBB | auto |
| motif | `none` or a sculpted motif (`fanfare`, `porcelain`, `index`, `canopy`, `whisper`, `stereo`, `odeon`, `koi`, `departures`, `aperture`, `bonbon`, `extra_life`, `cutout`, `louver`, `form_club`, `thread`, `sidecar`, `proof`, `lowlight`, `bookmark`, `selvedge`, `mist`, `terrazzo`, `reserve`, `cove`, `sprint`, `cobalt`, `halftone`, `fringe`, `satsuma`, `monument`, `matcha`, `signal_box`, `postcard`, `deep_sea`, `lilac_press`, `speedway`, `rosewater`, `nocturne`, `ink_wash`). Pro. Requires `look_motifs_v1`. | none |
| motif_color, motif_secondary_color, motif_surface_color | `auto` or #RRGGBB (or #AARRGGBB on TV). Customizes sculpted motif primary, secondary and surface tones. Pro. Requires `look_motifs_v1`. | auto |
| motif_motion | `auto`, `still`, or `normal`. Keeps `odeon` still by default and respects system reduced-motion settings. Pro. Requires `look_motifs_v1`. | auto |
| motif_navigation | `default`, `look`, `radial`, or `paged`. Optional per-Look Quick Controls navigation; default navigation, hold-to-adjust and confirmations stay unchanged when not opted in. Pro. Requires `look_motifs_v1`. | default |
| gradient_stops | `auto` or three comma-separated color@percent pairs, e.g. `#103050@0,auto@35,#80501B34@100`. Use `auto`, #RRGGBB or #AARRGGBB with strictly increasing whole percentages 0–100. Requires `gradient_stops_v1`. See [Gradient stops](STYLES.md#gradient-stops). | auto |
| frame_accent | none, brackets (L-shaped corners on the frame) | none |
| edge_glow | none, top, edges (left and right), frame (all four edges). A breathing accent glow at the edges of the TV. | none |
| corner | none, small, medium, large, pill | small |
| border | none, thin, medium, thick. When a request sends `border_color` without `border` and the Look has no border, the card gets a thin one (`button_border_v1`). The same goes for button borders. | none |
| border_color | #RRGGBB | #FFFFFF |
| shadow | none, soft, strong | none |
| glow | none, accent, border | none |
| accent_style | bar, badge, dot, underline, none | bar |
| icon_color | `auto` uses the contextual tint, or choose #RRGGBB for a vector icon, MDI artwork or a cached header icon. Emoji keep their own colors. | auto |
| chip_shape | auto, pill, rounded, rectangle or circle. Applies when a chip uses this look. | auto |
| backdrop_color, backdrop_opacity | Color behind a visible card (#RRGGBB) and opacity (0–60 in steps of 5). An #AARRGGBB alpha sets `backdrop_opacity`. | #000000, 0 |
| title_color, text_color | #RRGGBB for title and body respectively | #FFFFFF |
| font, font_weight | Shared [font and weight](#get-v1fonts). These settings stay Free. | sans, normal |
| title_font, body_font, button_font, chip_font | `inherit` or a valid `font` value. Requires `typography_v1`. | inherit |
| title_font_weight, body_font_weight, button_font_weight, chip_font_weight | `inherit` or a named `font_weight`. An explicit weight overrides bold emphasis and a Google Font weight suffix. | inherit |
| title_text_scale, body_text_scale, button_text_scale, chip_text_scale | Integer percent from 85 to 125 in steps of 5. Scales text only. | 100 |
| title_weight | bold, normal | bold |
| button_style | solid, outline, underline, raised. Pro adds glass, neon, cut, keycap and ticket | solid |
| button_shape | square, rounded, pill | rounded |
| button_spacing | compact, normal, roomy | normal |
| button_background, button_text_color | #RRGGBB fill and label for an unselected action | #303A46, #DCE3EA |
| button_focus_background, button_focus_text_color | #RRGGBB fill and label for the action selected with the remote | #526579, #F3F6F8 |
| button_border | none, thin, medium, thick. A line inside the edge of each action: 2, 4 or 6 pixels on a 1080p screen. With `button_style: outline` it replaces the outline. Needs `button_border_v1`. | none |
| button_border_color, button_focus_border_color | `auto`, #RRGGBB or #AARRGGBB for an unselected and a selected action. Auto uses the text color at 60% and keeps the usual focus ring. Needs `button_border_v1`. | auto |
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
| camera_buttons | `always` shows the bar, `on_focus` overlays controls when focused, `floating` keeps icon-only corner controls visible. A label or explicit bar keeps a bar with `floating`. | always |
| camera_icon_buttons | `bottom_end`, `bottom_start`, `top_end` or `bar`. Corner controls require icons without labels for every button. | bottom_end |
| camera_icon_opacity | Unselected corner button background opacity from 0 to 100. | 65 |
| wall_labels | show, top, hide. Per-cell camera label placement on wall monitors. | show |
| media_fit | fit, crop. Fit inside frame or crop to fill without black bars. | fit |
| chip_size, chip_padding, chip_gap | `small`/`medium`/`large` size and `compact`/`normal`/`roomy` padding/spacing for chips. | medium, normal, normal |

Posting an existing ID replaces its whole spec. A showing card that remains eligible in its category keeps its position, restarts its timer and emits `card.updated`. Otherwise it re-enters admission as a new arrival without an ended event for the old spec. A failure to add the window after admission ends the card as `failed`.

Video uses the card’s `style.size` and retains its source aspect ratio. Expanding reuses the playing stream. Encoded resolution and bitrate come from the source.

Pictures decode within 1920 px on the longest side and 2073600 pixels, then scale to at most 1280 px. The still or icon placeholder remains until the first frame. Video timeout starts with visible playback. Early error, end or timeout shows “Live view unavailable”. After the first frame, error or end restores the still with “Live view ended”. After the first frame, a feed that shows no new frame for 4 seconds (7 seconds for `whep`, `webrtc`, `mjpeg` and `snapshot` sources) hides **Live** and shows “Reconnecting…” until frames return (for `whep` and `webrtc` sources, when the WebView can count frames), over the last healthy frame kept every 5 seconds and labelled **Last seen**. After 30 seconds without a new frame it ends with “Live view ended”. A monitor's feed then tries again after 5, 15 and 30 seconds, then every minute, while the monitor is on screen; a notification's video does not. Sources below one frame every 4 seconds (7 seconds for `whep`/`webrtc`/`mjpeg`/`snapshot`) read as stalled. The card keeps its timer. An image loaded behind active video reports shown when uncovered.

## Web cards

A `web` card shows any `http://` or `https://` page, on your network or a public site. It works the same on Android TV, Fire TV, Samsung and LG. TVs with `web_cards_v2` in their status (`0.11.8`, Samsung `0.4.3`, LG `0.2.8` or later) follow the rules below. Several pages at once, see-through and floating pages, and buttons below the page need a TV app with `web_pages` in its status.

- **Size.** The page is laid out as if the screen were 960 CSS pixels wide, so it looks the same on every TV. `zoom` scales that. `height` is in pixels of a 1080-line screen, 120 to 900 and at most 78 % of the screen. Without it, or at `0`, the card follows the height of the page, up to 72 % of the screen. A page that fills its box, for example with `height: 100vh`, has no height of its own: set `height`.
- **Background.** A page without a background of its own shows the card behind it. If its text is hard to read, set a background in the page or use a Look with a fitting color.
- **Buttons.** On a card without a title, message, sender or metrics the page starts at the top and the buttons are below it.
- **Floating pages.** On such a card, a page with `html, body { background: transparent }` in its CSS floats: the card has no background, border, shadow or accent, and its buttons are below the page. To keep the card, name a `look` in the request, or a style field such as `border`, `opacity` or `background`. An expanded card has its normal look. To float any other page, send `opacity: 0` with `border`, `shadow` and `accent_style` set to `none`.
- **Links and redirects.** While the page first loads it can redirect to another site, as sign-in pages do. Once a page has loaded and stayed for half a second, or 10 seconds after the first page of that site appeared, it stays there. Downloads and pages that never arrive don’t extend those 10 seconds. It never goes from `https` to `http`, or from a public site to an address on your network. TVs judge that by the address as it is written, such as `10.0.0.5` or `nas.local`. LG also refuses a public name that leads to your network or to the TV itself. The name in the card’s own `url` may lead to your network.
- **Sign-ins.** The page opens without your browser’s sign-ins. A Home Assistant dashboard needs a [trusted-network login](https://www.home-assistant.io/docs/authentication/providers/#trusted-networks) for the TV’s address. Never put a password or access token in the URL.
- **Updates.** Posting the same card ID again keeps the page as it is unless `url`, `zoom`, `interactive` or the choice between a set and an automatic height changes.
- **Several pages.** Up to three web cards are live at once, or as many as `web_pages` in the status says. An older one says that it is paused and comes back when a newer one leaves.
- **Problems.** If the page can’t be shown, the card says why: no connection, a certificate the TV doesn’t trust, a page that needs a sign-in, or an error code from the server. If the address is a file to download, the card says that the page didn’t load. A page that is already shown stays when it offers a download or a link to an app. Herald never saves files or opens apps from a page.
- **Differences by TV.** A self-signed `https` certificate is refused, except on LG for an address on your network, including names such as `nas.local` or `nas.lan`. On Samsung a redirect is checked at its final address. On LG before webOS 24, only the server can redirect the page, not a script in it. On every LG TV, cookies last until Herald restarts, and two cards of the same site keep separate page storage, so a site can ask for a sign-in in each. A page there may pass through 20 sites at most.

`webview_available: false` in the status means that this TV has no web engine Herald can use. Show a picture or a `metrics` card there instead.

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
| Speech accepted | Adds `"announce":{"ok":true,"job":"<uuid>"}`. `now` posts immediately; `with_voice` returns `pending_voice` and displays at primary playback onset (after any chime/prep) with a bounded 65 s active-audio hold and 3 s post-speech grace (capped at 6 s remaining in Night mode; silent Night cards keep their 6 s cap). |
| Speech silenced by policy | When Guest (`privacy`), `allow_audio` (`quiet`) or `display.dnd` (`dnd`) silences speech, the card still posts (subject to visual rules) with `"announce":{"ok":true,"skipped":"privacy"|"quiet"|"dnd"}` and muted card sound. |
| Speech refused | For backend or queue refusals (`not cached`, `output not available`, `quiet hours`, `speech engine not ready`, `busy`), the board posts the card silently and includes e.g. `"announce":{"ok":false,"status":409,"error":"quiet hours"}`. A board refusal returns the board's HTTP error instead. Speech attempts suppress the card's own sound, including on fallback. |

Card validation runs first, followed by the speech wrapper, announcement member checks, then derived text. Spoken cards compute a single effective urgency (`announce.urgent` OR an immediate card with `high`/`critical` priority or `doorbell` category) used consistently for viewing/DND silence checks, selective job cancellation and `speaker_at_night`; card sounds (`style.sound`) carry the card’s immediacy too. For valid requests, duplicate lookup precedes live silence and audio checks. With `now`, board admission precedes the audio checks. Policy silence checks run before backend audio checks (and still enforce `429 too many request ids` before mutating board state when a new `request_id` is supplied). Audio refusals, in order, are 404 `not cached`, 409 `output not available` or `quiet hours`, 503 `speech engine not ready`, 429 `too many request ids` or `busy`. A failure saving the request ID (for either an accepted job or a policy-skipped receipt) returns 500 `store failed` before posting or queuing.

**Retrying.** A supplied card ID wins; otherwise `request_id` becomes the card ID. Replaying an accepted spoken `request_id` returns the original card fields with `duplicate: true` and `outcome`. Replaying a silenced `request_id` within 600 s returns the original card fields (no title/message text) and `{"ok":true,"duplicate":true,"skipped":"privacy"|"quiet"|"dnd"}` without reposting or speaking, even if the silence rule cleared (persisted with terminal `state: "stopped"` for clean downgrade). Reusing a `request_id` across `/v1/announce` and spoken cards returns 409 `request id conflict` in both directions. Backend speech refusals leave the ID reusable.

**Pending reservations.** A deferred card waits under its ID until its job consumes the reservation once at primary playback onset. A newer reservation or a successful post of that ID supersedes it. A refused post preserves it. Delete, user dismissal or clear ends or cancels display immediately, and stale audio-hold releases never resurrect a dismissed or superseded card. An audio failure before onset triggers one silent display attempt with the normal lifetime if the reservation is still current (leaving `voice_at` null). A later audio error leaves a displayed card up and releases its audio hold with the 3 s grace period. Stopping the job removes only its own reservation or card. On restart reservations disappear, queued request IDs are released, playing records become interrupted, and terminal skipped receipts stay valid until their 600 s TTL expires. To determine whether audio played, match the job to `announce.ended` and inspect `result` (or `outcome`) and `voice_at`. Pending reservations do not appear in the active-card list. Clearing a reservation cancels the pending display. Use `/v1/stop` to stop audio.

## Chips

### `PUT /v1/chips/<id>`

| Request | Success | Route errors in check order |
|---|---|---|
| Path ID and chip fields below. Upsert the whole chip. | `{"ok":true}` | 400 `bad id`, `bad json`, `bad chip` or `bad look`, 402 Herald Pro required (`variant: quick_control`, `button.step`, `button.alt`, `picture`, `graph`, too many status chips or controls for the installation, Pro Look, individual typography or v3 style override), 409 `too many chips` (more than 12 chips without `source`, or more than 10 with `source: quick_controls`), 500 `store failed`. |

```bash
herald -sS -H @<(auth) -X PUT "$box/v1/chips/status" --json '{"text":"Ready","color":"#FFFFFF"}'
```

### `GET /v1/fonts`

| Request | Reply | Errors |
|---|---|---|
| No fields. | `system` (TV font families for `system:<family>`) and `downloaded` (Google Font files on the TV). | Shared checks |

Use a built-in family (`sans`, `condensed`, `serif`, `mono`, `light`, `thin`), `system:<family>` or `google:<Family>[:<weight>]`. A numeric suffix runs from 100 to 900 in steps of 100. Named weights are `thin`, `extralight`, `light`, `normal`, `medium`, `semibold`, `bold`, `extrabold` and `black`.

### Position effects and patterns

From 0.8.0, check `surface_detail_v1` before sending any of these fields, including explicit resets. Use integer percentages. The receiver validates each axis from 0 to 100 inclusive. `-1` resets one axis to Auto. Omitting a field inherits the previous layer.

Card, monitor, Look and category styles can set `background_effect`, `effect_motion`, `effect_strength`, `effect_color`, `effect_highlight_color`, `effect_x`, `effect_y`, `effect_scale` and `button_style`. Keep these fields out of direct chip and Quick Controls styles. A named Look can still supply their colors and type. For a static light use `effect_motion: still`. Clear inherited light with `background_effect: none`. New non-default lighting values and the five new button finishes require Pro. The existing four button styles are Free. [HA example](EXAMPLES.md#try-moving-light-and-buttons)

For `chase`, `effect_x` and `effect_y` move the glow. `effect_scale` changes the bulb size along the card edge. For `landscape`, the coordinates place the sun. For `prism` they place the meeting point of the facets, and for `equalizer` they place the tall bars.

For example, send this body to `POST /v1/cards` to use [Levitate](STYLES.md#glass-looks) with smaller panes and a violet highlight.

```json
{"id":"movie","title":"Movie night","message":"The lights are dimmed.","look":"levitate","style":{"effect_scale":70,"effect_highlight_color":"#E4A3FF","effect_motion":"slow"}}
```

Use `look` to apply a complete preset, or set only `style.background_effect` to keep the current colors, fonts and button finish. The five pairs are `tidal-glass` → `ripples`, `fluted-glass` → `fluted`, `glass-orchid` → `bloom`, `liquid-pearl` → `liquid` and `levitate` → `layers`. All 16 effects accept `effect_scale`. For `chase` it changes the bulb size along the frame. The automatic center depends on the effect. Explicit X and Y move it to a percentage of the card’s width and height. The rounded edge clips any overflow. Use `100` to restore the original size.

To match Studio’s **Fill the card** on [Glass Orchid](STYLES.md#glass-looks), use `POST /v1/cards` with the following body.

```json
{"id":"ready","title":"Laundry is ready","message":"Time to move the clothes to the dryer.","look":"glass-orchid","announce":false,"style":{"effect_x":50,"effect_y":50,"effect_scale":360,"effect_strength":40}}
```

`pattern_x`, `pattern_y` and `pattern_scale` work independently of the light. `pattern_mode: single` centers one motif by default. In `repeat` mode, Auto starts a tile at the top left. Repeating rings use their original center at 92% across and 8% down. When you specify a position, one motif is centered there. The spacing preset determines its base size. Both scales accept 40 through 600 in steps of 10. Invalid sizes such as `105` or coordinates such as `101` return 400.

To show one Kite motif, send the following card. Omit `pattern_tile` on an unmodified Look or set it to `auto` to override an inherited mask.

```json
{"id":"parcel","title":"Package delivered","message":"Check the front door.","look":"levitate","announce":false,"style":{"background_effect":"none","pattern":"custom","pattern_tile":"auto","pattern_mode":"single","pattern_spacing":"wide","pattern_x":86,"pattern_y":30,"pattern_scale":140,"pattern_color":"#C4FFBD","pattern_opacity":35}}
```

[Two matching Home Assistant actions](EXAMPLES.md#move-the-artwork) · [Visual editing guide](STYLES.md#move-and-resize-light)

Check `surface_detail_v1` before using pattern and stripe fields in a Look, category, card, monitor or chip. Omit a field to inherit it. Explicit `none` hides a pattern or stripe. Non-default color, spacing, opacity, width, position, size and layout still require Pro with the effect hidden. Invalid values return 400. A new paid setting on a Free TV returns 402. Send defaults to clear settings. [Examples and inheritance](STYLES.md#patterns-and-stripes)

For `pattern: custom`, use [Studio](STYLES.md#draw-or-import-a-pattern) to generate `pattern_tile`. A tile contains 24 × 24 ink levels in row order from the top left. Each hex digit packs two levels from 0 (clear) to 3 (full strength), high pair first. Uniform tiles are invalid. Use `auto` to reset the tile. The receiver repeats it at twice the ordinary pattern spacing. Supply the tile value directly. Image files and URLs are invalid.

### Fonts and individual text settings

Check `typography_v1` before sending any [role fields](STYLES.md#individual-typography), including resets. Direct chip styles accept only the `chip_` role. Invalid values return 400. A non-default override requires Pro on the receiving TV and returns 402 on Free. Stored settings may keep unchanged overrides. Omit a key to inherit the previous layer, or explicitly use `inherit` and `100` to return to shared settings.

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

Chips persist across restarts. Delete them explicitly or set an expiry.

| Field | Meaning and limits |
|---|---|
| `text` | 0–40 UTF-16 units. Defaults to empty. Empty text requires a visible icon or `countdown_until`. |
| `sublabel` | Optional second line in `tile`, `square` and `quick_control`. Use 1–40 characters on one line. |
| `icon` | The same built-in, MDI, emoji or cached picture formats as cards. Defaults to `none`. |
| `color` | `#RRGGBB` or `#AARRGGBB`. Defaults to `#FFFFFF`. |
| `priority`, `order` | Normal by default, or high. Set `order` to an integer from 0 to 999 for fixed ascending order. |
| `expires` | Integer seconds from 0 to 604800. The default, 0, means never. |
| `countdown_until` | Unix timestamp in seconds. The TV counts down locally once a second using tabular numerals. |
| `countdown_format` | `auto` (default) shows `MM:SS` or `H:MM:SS`. `short` shows `12m` or `1h 05m`. `mmss` shows `MM:SS`. |
| `kind`, `state` | Choose `status` (default) or `control`. States are `on` and `off`. |
| `source` | `quick_controls` marks a Home Assistant Quick Control. New Free allows 2 controls alongside 3 separate status chips. Original Free allows 3 and 12. Pro allows 10 and 12. The control budget also counts `kind: control`. Check older receivers before using separate budgets. |
| `variant` | `chip` (default), `tile` (horizontal), `square` (two per row), `quick_control` (filled cards with a 3dp white focus ring and staggered two-column grid), `icon` (square or circular button) or `compact` |
| `indicator` | `none`, `toggle`, `action`, `level` or `lock` |
| `icon_animation` | `none` (default), `spin` (active fans rotate at a speed scaled by the `meter` fraction) or `pulse` (heating, cooling or recording) |
| `badge` | A small pill: in the top right corner of `quick_control` and `square` tiles, at the end of `tile`. Use 1–16 characters on one line, such as room temperature. A `quick_control` tile with a badge is always tall. |
| `tile_size` | Height hint for `quick_control` grids. Use `auto` (default), `compact`, `medium` or `tall`. A tile with a `badge` is always tall. |
| `on_color` | Fill for an active `quick_control` card (`#RRGGBB` or `#AARRGGBB`). Text contrast adjusts automatically. |
| `lit` | Set to `false` to give a `quick_control` card that is `on` its resting fill, such as a thermostat that isn’t heating or cooling. The text, slider and button keep the real state. Check `chip_lit_v1`. |
| `picture` | A picture on the tile, from the [image store](#put-v1imageskey). Needs Herald Pro. `key` is required. `fit` is `icon` (default, in place of the icon) or `background` (behind the tile, on full-size `square`, `tile` and `quick_control` cards; smaller ones use it as the icon). `shape` is `circle` (default), `rounded` or `square` and applies to `icon`. A missing image shows the tile's normal icon. Check `chip_picture_v1`. |
| `graph` | A small graph behind the text of a `square`, `tile` or `quick_control` card without a `meter`. Needs Herald Pro. `points` is a list of 2–48 whole numbers from 0 (lowest) to 1000 (highest), oldest first, with `null` for a gap and at least two numbers. Check `chip_graph_v1`. |
| `meter` | Supply `value`. Optional fields are `min`, `max`, `step`, `unit`, `color` and `style` (`bar`, `ticks` or `segmented`). |

**Order and placement.** While the screen is on, high priority comes first, then explicit `order` (ascending), then newest. `display.chip_max_visible` applies to every position (1–10, default 5). Extra chips appear as a count. Use `display.chip_layout` for the default `row`, `column` or `grid` and `display.chip_layouts` for individual positions. Grids use two columns at the sides and two rows at the top or bottom center.

**Docks.** Use `display.chip_docks` (`none`, `scrim` or `panel`), `display.chip_dock_titles` and `display.chip_dock_clocks`. Set colors and opacity with `display.chip_dock_colors` and `display.chip_dock_opacities`. `display.chip_dock_transitions` sets the animation for each edge (`none`, `slide` or `fade`).

**Grid rows.** A two-column grid with only `quick_control` cards is staggered: each column runs on by itself, so a low card is followed at once by the next one. Set `display.chip_grid_rows` for that position to `even` to give cards next to each other the same height. Other grids always have even rows.

**Remote and display.** In a grid, all four arrows move between tiles. Hold **OK** for about 380 ms to adjust a value with the arrows. **OK** or **Back** finishes. A visible high-priority chip pulses when it appears, gains priority or changes text, icon or color while high. At night the row uses 60% opacity. Pixel shift moves it up to 6 px every 120 seconds.

**Chip actions.** Omit the button for a passive chip. To offer an action, add `"button":{"id":"unload","label":"Unloaded"}`. Labels take up to 40 Unicode characters on one line. Buttons carry identifiers only. The publisher handles the action.

- Press **OK** in the HUD to emit `chip.button`. The TV removes the chip unless `button.keep` is true.
- Add `"confirm":true` to require a second press within 3.5 seconds. An optional `"confirm_label"` takes 1–40 characters on one line.
- Set `"step":true` with `"keep":true` to adjust without dismissing. Use `Up` and `Down` in a row or `Left` and `Right` in a column. Each press emits `chip.button` with `button` set to `"step_up"` or `"step_down"`.
- The optional `"step_hint"` (1–24 characters on one line, such as `"Brightness"`) appears beside the arrow symbol and optional `meter` slider. The tooltip animates the slider immediately on each press.
- Check `chip_alt_v1`, then set `"alt":true` with `"keep":true` for a second pair of arrows, such as tracks on a volume tile. Hold `OK` on the chip, or press it if the button ID is `adjust`. Focus stays on the chip: the arrows that step keep stepping and the other two emit `"alt_up"` (`Up` or `Right`) and `"alt_down"` (`Down` or `Left`). Without `step`, all four arrows do. Each press emits one event, with no repeats while the key is held. `OK` or `Back` finishes. The optional `"alt_hint"` (1–24 characters on one line, such as `"Track"`) names the action in the tooltip. Requires Pro.

Use the optional `occurrence` with a button to distinguish successive reminders. Both occurrence and button ID use the API key format (up to 64 characters). For example, compare `load-204` with the current cycle before clearing the reminder on another TV. For a chip whose effective visibility is `on_demand`, `outside_until` also shows it while the TV's clock is before that Unix timestamp in seconds. Its normal expiry still wins. The authenticated status response advertises `chip_actions_v1: true` on receivers supporting these fields.

Chip `style.transition_in` and `style.transition_out` accept card transitions. If omitted, they follow the chip Look. A corner row narrows to stay clear of nearby cards and monitors. Existing chips slide into place as others arrive or leave. Slides travel half a chip and fade. Choose `none` for instant changes.

Chip `visibility` (`always`, `with_cards` or `on_demand`) overrides `display.chip_visibility` for that chip; omit it or send null to follow the TV. An open-door alert can show always while a summary waits for the HUD.

Chip `style` accepts `font`, `font_weight`, `chip_font`, `chip_font_weight`, `chip_text_scale`, `blur`, `surface`, `gradient_stops`, `pattern`, `pattern_tile`, `pattern_spacing`, `pattern_mode`, `pattern_x`, `pattern_y`, `pattern_scale`, `pattern_color`, `pattern_opacity`, `stripe`, `stripe_color`, `stripe_width`, `chip_shape`, `chip_size`, `chip_padding`, `focus_ring`, `icon_color`, `text_color`, `background`, `opacity`, `border`, `border_color`, `transition_in`, `transition_out`, the `motif` keys and the `chip_focus_*` and `chip_tooltip_*` keys. `chip_gap` is read from `display.chip_look`, not per chip. Colors use #RRGGBB, or #AARRGGBB on TV app 0.7.4 or newer. Set `icon_color` to `auto` to use the chip color. A circular icon uses equal width and height. Labeled chips fall back to a pill. Card-style tiles have their own corner defaults. Omit `style` for the existing chip appearance.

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
| Exactly one source plus optional playback fields below. | `ok`, `job` (UUID), optional [`look_replaced`](#card-looks-without-pro) for its card. Repeat returns original job, `duplicate:true` and `outcome`. | 400 `bad json`, `bad source`, `bad output`, `bad key`, `text is empty`, `bad audio`, `bad url`, `bad card`, `bad request id`, 402 Herald Pro required (when optional `card` uses Pro features), 413 `audio too large`. After id lookup (409 `request id conflict` if the ID belongs to a spoken card): 409 `privacy`, `quiet` or `dnd` (viewing-mode or Do Not Disturb audio silence), 404 `not cached`, 409 `output not available`, `quiet hours`, 503 `speech engine not ready`, 429 `too many request ids`, `busy`, 500 `store failed`. Loading unavailable id history can also return `store failed` before admission. |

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
| `chime`, `urgent`, `duck`, `audio_focus` | Chime is boolean or `clip:<key>`, defaults to `audio.chime`. Boolean `urgent` and `duck` default false. Viewing preset `allow_audio`, `display.dnd` and `speaker_at_night` all check `urgent` (`urgent: true` bypasses default `quiet`, `dnd` and `speaker_at_night: urgent`, while Guest `privacy` silences all audio). `audio_focus` accepts `none`, `duck` or `pause` (Android `AudioManager` transient duck/pause, Tizen `AudioStreamPolicy`, webOS Luna `audiofocusmanager`); when omitted, `duck: true` maps to `duck`. Refused focus still permits playback. |
| `request_id` | Optional key shared across retries of one logical announcement. Holds the outcome for 600 s. |
| `card` | Native card object without id. Its sound is suppressed. It appears at primary playback onset after any intro chime, held while audio plays (up to 65 s) and kept for at least its own duration or 3 s after playback ends, whichever is longer (capped at 6 s post-speech in Night mode). Zero stays until cleared or capped. A refused card does not interrupt the audio. Stop clears the job's card; audio failure ends it as failed. |

The queue holds one playing job and five waiting. Chime and voice share a 60 s playback deadline. Job timing is measured from acceptance (unreached stages record zero). `announce.started` signals pickup; playback state is recorded after preparation before focus and speaker wake.

**Cross-platform playback parity.** Android TV/Fire TV, Samsung Tizen (9.0+ and 4.0–8.x) and LG webOS share the same audio queue semantics:
- **Two-phase chime and speech:** Intro chimes finish before primary audio or TTS starts (`voice_at` and card display happen strictly at primary onset, never during the chime or after failed startup). On LG webOS, when no overlay UI is connected and the chime was not explicitly forced, native Luna TTS starts directly without blocking on a UI chime.
- **Voice recordings and container staging:** Inline `audio` (including AAC/M4A voice notes with an `ftyp` header, WAV, MP3, Ogg, FLAC and WebM) is staged with its detected container extension on Tizen and served with HTTP byte-range support (`Accept-Ranges: bytes`, `206 Partial Content`, `416`) on webOS so `<audio>` seeking works for `.m4a` files with trailing `moov` atoms.
- **Audio focus & completion telemetry:** All three platforms hold `audio_focus` across the job and release it cleanly on completion, timeout or `POST /v1/stop`. Tizen and webOS emit `job`, `result`, `outcome`, `output` and onset `voice_at` on every `announce.ended` path (including queue drain and pre-play cancellation); Android emits `job`, `result` and `voice_at`.

Up to 256 unexpired request IDs can be held in the journal. Structural validation precedes duplicate lookup. Known IDs return queued, playing, played, error, stopped or interrupted even if the output has since disappeared (and reusing a spoken-card ID on `/v1/announce` returns 409 `request id conflict`). A fresh ID is saved before enqueueing. After restart an unstarted queued record is released, while a playing record becomes interrupted and terminal skipped spoken-card receipts remain until their 600 s TTL expires. An unreadable history prevents new id-bearing admissions. A failed terminal write keeps the best known outcome in memory and is retried on lookup or write.

## Looks

A look contains visual overrides. The built-in maps and the list of writable visual keys are in [Card styles](STYLES.md). All three routes require pairing. Other methods return 405 `method not allowed`. On upgrade, any stored custom look whose ID collides with a newly added built-in look is automatically renamed to `<id>_custom` (updating categories, `display.chip_look`, ntfy topics, and saved chips).

**Storage.** Built-ins take no slots. New Free has three custom slots, Original Free and Pro have 32. The same storage ceiling applies to edits, copies and lists in `PUT /v1/settings`. Rejected additions leave the active Look and import receipts intact. After paid access ends, extra Looks stay saved for export or deletion. Unavailable Looks render as Classic until access returns.

**Imports.** Home Assistant allows one Free Studio import per HA installation for a Look or panel. Companion has a separate phone import per TV. Each gives a fixed 24-hour adjustment window. Samsung and LG also limit Free HTTP imports through `PUT /v1/looks/<id>` or a settings list to one custom Look. Samsung shares the phone and HTTP receipt. LG tracks them separately. Android and Fire TV allow direct Free edits within storage and style limits. Deleting a Look frees storage without refunding an import. See [the policy and identical retry rules](QUICK_CONTROLS.md#free-import-and-custom-look-policy).

Use the `id` from `GET /v1/looks` for `look` and `display.chip_look` in HTTP requests. The [Home Assistant actions](HA_ACTIONS.md#common-options) can also take a saved name. The integration resolves it to an ID on each TV before sending the request.

### `GET /v1/looks`

| Request | Success |
|---|---|
| No body. | `{"ok":true,"looks":[…]}`. Each row has `id,name,builtin,style`. Order is classic, glass, minimal, banner, alert, pill, paper-note, night-shift, on-air, viewport, terminal, daylight, spotlight, turntable, ember, editorial, chyron, ambient-glow, blueprint, swiss, terracotta, subtitle, vfd, quick-controls, pit-lane, pink-press, lunar-tide, mint-grid, northern-lights, marquee, prism, after-rain, golden-hour, ridgeline, soundcheck, atlas, orbit, weave, aurora-glass, tidal-glass, fluted-glass, glass-orchid, liquid-pearl, levitate, fanfare, porcelain, index, canopy, whisper, stereo, odeon, koi, departures, aperture, bonbon, extra-life, cutout, louver, form-club, thread, sidecar, proof, lowlight, bookmark, selvedge, mist, terrazzo, reserve, cove, sprint, cobalt, halftone, fringe, satsuma, monument, matcha, signal-box, postcard, deep-sea, lilac-press, speedway, rosewater, nocturne, ink-wash, then custom looks sorted by ID. |

```bash
herald -sS -H @<(auth) "$box/v1/looks"
```

### `PUT /v1/looks/<id>`

| Request | Success | Route errors in order |
|---|---|---|
| Create or replace. ID matches `^[a-z0-9_]{1,32}$`. Optional `name` (1–40 Unicode code points, defaults to ID). Required `style` object, possibly empty. | `{"ok":true,"look":{…}}`, with `builtin:false` and the supplied overrides. Replacing an existing look is allowed at capacity. | 400 `bad settings` field `id`, 409 `built-in look`, 400 `bad json` (body), 400 `bad settings` field `look.<unknown key>`, `look.name`, `look.style` or `look.style.<key>`, 402 Herald Pro required (for exceeding a Free storage or import allowance, new individual typography or v3 visual effect overrides), 409 `too many looks` for a 33rd custom look, 500 `settings store failed`. |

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

With the Remote shortcut edition, or Standard or Google Play with the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on), assign actions to a press, hold or double press. Without a shortcut provider, `/v1/status` omits `remote_keys_v1` and `remote_shortcut`, and these routes return 404 `not available`. Samsung and LG TVs without readable remote keys report `remote_keys_v1: false` and answer 501 `not supported on platform`. [Set up remote keys on the TV](SETUP.md#remote-keys)

A learned key is an object:

| Field | Meaning |
|---|---|
| `id` | 1–32 lowercase letters, digits or underscores, unique in the list. It stays the same when the key is renamed. |
| `name` | 1–40 printable characters. |
| `key_code` | Android key code, 1–400. Home (3), Power (26), Sleep (223), Wakeup (224), Assist (219), Voice assist (231) and 0 are refused. |
| `device` | Android input device descriptor of one remote (up to 64 characters), or null for any remote. |
| `device_name` | Remote name for display only (up to 64 characters), or null. |
| `press`, `hold`, `double` | `none`, `hud` (open the HUD), `monitor` (focus the monitor on screen, or open the HUD if there is none) or `event` (send `remote.key`). At least one is not `none`. Missing means `none`. Home Assistant can run a Quick Controls tile or an action for an `event` gesture; the TV still sends `remote.key`. |
| `keep_normal` | True to let the button do its normal job as well. Default false. |

Each `key_code` and `device` pair must be unique. A list holds up to 16 keys. Free runs one key with one `hud` or `monitor` action. Pro is required for `event` actions, additional keys or multiple actions on one key. A TV that loses Pro keeps the list and runs only the first `hud` or `monitor` action.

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

### `PUT /v1/remote_keys/pause`

Send exactly `{"paused":true}` to pause or `{"paused":false}` to resume. This authenticated management request returns `{"ok":true,"paused":true}` or the corresponding false value. Repeating a request has no additional effect. Detect support by checking for a boolean `remote_shortcut.paused` in `/v1/status`. An unavailable provider returns 404, an invalid body returns 400 and an unavailable receiver main thread returns 503.

Pause defaults to off and survives restarts. It stops classic and learned shortcuts, cancels button capture and leaves Home and Back navigation available when connected. The saved mode, target, keys and revision stay intact. While paused, `active` is zero. A hold already reported to Home Assistant receives its end event on pause.

`filter_reason` can be `idle`, `disconnected`, `paused`, `capture`, `shortcut`, `learned_keys`, `shortcut_and_keys` or `finishing_press` (waiting for a release). An older add-on can report `unknown` while filtering. `filtering` is the provider’s last reported key filtering request. It can take a moment to catch up with a pause or resume.

### `GET /v1/remote_keys/labels`

| Request | Success | Route errors in check order |
|---|---|---|
| No fields. | `ok`, `labels` (empty until something sets them). | Shared checks; 404 `not available`. |

### `PUT /v1/remote_keys/labels`

Tells the TV what Home Assistant runs for a key's `event` gestures, so its Remote keys screen can show **Porch light** instead of **Home Assistant**. Labels are display only: they change no key, no revision and nothing a button does, and they emit no event. Android TV and Fire TV only; detect support with `remote_key_labels_v1` in `/v1/status`. The Herald integration keeps them up to date.

| Request | Success | Route errors in check order |
|---|---|---|
| Exactly `{"labels": {"<key id>": {"press": text, "hold": text, "double": text}}}`. Replaces every label; `{"labels":{}}` clears them. Up to 16 keys, each with at least one of the three gestures. A text has 1–60 characters, without line breaks or control characters. An id that isn't in the key list is kept and not shown. | Same as GET after saving. | Shared checks; 404 `not available`; 400 `bad json`; 400 `bad remote key` with `field` `labels` or `labels.<key id>`; 500 `store failed`. |

```bash
herald -sS -H @<(auth) -X PUT "$box/v1/remote_keys/labels" \
  --json '{"labels":{"red":{"press":"Porch light"}}}'
```

### `POST /v1/remote_keys/learn`

| Request | Success | Route errors in check order |
|---|---|---|
| Optional `{"timeout": 1–30}` in seconds, default 20. | `ok`, `key_code`, `key_name`, `device`, `device_name` of the next button pressed. The TV shows "Press a button on the remote to add it" while it waits, and the press itself does nothing else. | Shared checks; 404 `not available`; 400 `bad json`; 400 `bad remote key` with `field` `timeout`; 409 `shortcut off` when the Accessibility service is not connected; 409 `learning` when another learn is waiting; 409 `shortcuts paused` while paused; 408 `no key`. |

```bash
herald -sS -H @<(auth) -X POST "$box/v1/remote_keys/learn" --json '{"timeout":20}'
```

### Shortcut intents

Remote mappers and ADB can open the HUD or focus the parked monitor on every edition, without Accessibility. `co.tbrkr.herald.ShortcutActivity` is exported, needs no permission and reads only the intent action. It ignores extras, does nothing while Herald isn’t receiving and never starts Herald. Herald also offers each action as a static launcher shortcut (**Open HUD**, **Toggle HUD**, **Camera**). [Mapper setup](SETUP.md#open-the-hud-from-a-remote-mapper)

| Intent action | Effect |
|---|---|
| `co.tbrkr.herald.action.OPEN_HUD` | Opens the HUD when it has something to show. An open HUD stays open. |
| `co.tbrkr.herald.action.TOGGLE_HUD` | Opens the HUD, or closes it if it’s open. |
| `co.tbrkr.herald.action.FOCUS_MONITOR` | Focuses the camera monitor on screen. Without one, opens the HUD. |

```bash
adb shell am start -a co.tbrkr.herald.action.OPEN_HUD
```

## TV state and control

- **Free** covers `GET /v1/tv/apps`, `GET /v1/tv/artwork`, the `tv` status object and `tv.app` and `tv.media` events where available.
- **Herald Pro** is required for `POST /v1/tv/launch` and `POST /v1/tv/media`. Without it, these routes return HTTP `402`.
- **Standard** (`edition: standard`) and **Google Play** (`edition: play`) omit `PACKAGE_USAGE_STATS` and `BIND_NOTIFICATION_LISTENER_SERVICE`. They report `tv_state_v1: false` and always return `404 no artwork` for `GET /v1/tv/artwork`. They retain `<queries>` app listing and launch, plus `AudioManager` media and volume commands.
- **LG webOS** without root lists only the TV’s inputs in `GET /v1/tv/apps`. Launch one by its `package`, such as `com.webos.app.hdmi2`, to switch to it.
- **Home and Back** need a shortcut provider: the Remote shortcut edition, or the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on) on Standard or Google Play. `tv.navigation_supported` is true when one is installed, even while its Accessibility service is off.

**Reading availability.** Use `GET /v1/status` to check the edition and the flags under `tv`. A supported feature can still be missing access. `usage_stats_allowed` permits app tracking. The foreground app can be null until the next app switch.

In 0.7.8, `notification_listener_allowed` reports permission when known. Older receivers or Android versions can omit it. Use `notification_listener_connected` for the live connection. True permission with a false connection means Android has not bound the listener. With a disconnected listener and no playback data, an awake TV appears as `on` in Home Assistant. Once connected, no visible media session means `idle`. [Check the settings on TV and in HA](HOME_ASSISTANT.md#check-app-and-playback-access).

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
| `{"package"?: "...", "uri"?: "..."}` (at least one required; both allowed to scope a deep link to a package). `package` is the ID from `GET /v1/tv/apps`, max 160 chars: a package name on Android (`^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$`), or letters, digits, `.`, `_` and `-` on Samsung and LG. URI max 2048 chars (rejects `file`, `content`, `javascript`, `data`, `intent` schemes and whitespace or control chars). Requires Herald Pro. | `ok`, `package`, `component`, `uri`. Android suppresses background activity launches for 5 s after pressing Home (`STOP_APP_SWITCHES` cooldown) even with overlay permission granted. | Shared checks; 405 `method not allowed`; 400 `bad json`; 400 `bad request` (unknown keys or neither field), 400 `bad package`, 400 `bad uri`; 402 `Herald Pro required for TV app launch`; 409 `not available`; 409 `overlay not allowed` (API 29+ when overlay permission is missing); 404 `app not found`. |

```bash
herald -sS -H @<(auth) -X POST "$box/v1/tv/launch" --json '{"package":"com.google.android.youtube.tv"}'
```

### `POST /v1/tv/media`

| Request | Success | Route errors in check order |
|---|---|---|
| `{"command": "...", "package"?: "..."}` with `play`, `pause`, `play_pause`, `stop`, `next`, `previous`, `volume_up`, `volume_down`, `volume_set`, `mute`, `seek`, `wake`, `home` or `back`. `seek` needs `position_ms` (0–86400000) and `volume_set` needs `level` (0–100), both whole numbers. Requires Herald Pro. | `ok`, `command`, `method` (`transport`, `audio_manager`, `activity` or `accessibility`), `confirmed`, and `package` for playback, `volume_fixed` for volume and mute or `volume_level` for `volume_set`. | Shared checks; 405 `method not allowed`; 400 `bad json`, `bad request`, `bad command`, `bad package`, `bad position_ms` or `bad level`; 402 `Herald Pro required for TV media control`; then the errors below. |

- **`package`** names the app to control. It needs a media session Herald can control: the Remote shortcut edition with Notification access. Without `package`, Herald falls back to a global media key, which is all the Standard and Google Play editions have. Volume, Home and Back are device commands.
- **`home` and `back`** need a shortcut provider (`tv.navigation_supported`) with its Accessibility service on: the Remote shortcut edition or the Herald Remote Keys add-on.
- **`confirmed`** is false when only a media key was sent and no player confirmed it, or when `wake` was sent and the screen isn’t on yet. `volume_set` uses the nearest step of the TV and reads it back.

| Status | Error | Cause |
|---|---|---|
| 404 | `not available` | `home` or `back` without a shortcut provider |
| 409 | `shortcut off` | `home` or `back` while the Accessibility service is off |
| 409 | `navigation failed` | Android refused the Home or Back action |
| 409 | `media session unavailable` | No session Herald can control for that `package` |
| 409 | `seek not supported` | The app offers no seeking. Always on LG and on Samsung with Tizen 4 to 8. |
| 409 | `volume not supported` | The TV has a fixed volume |
| 409 | `volume not changed` | The TV kept another volume |
| 409 | `wake not supported` | Always on Samsung and LG |
| 504 | `navigation timeout` | The add-on didn’t answer within 2 seconds |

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
| Partial document. Objects merge by key. Supplied `looks`, `categories`, `ntfy.topics`, `ancs.allow_apps`, `ancs.blocked_apps` and `ancs.app_categories` each replace their whole list or map. Pass `"replace": true` for a full-snapshot restore: all eight per-position display maps (`chip_layouts`, `chip_docks`, `chip_dock_titles`, `chip_dock_clocks`, `chip_dock_colors`, `chip_dock_opacities`, `chip_dock_transitions`, `chip_grid_rows`) start from empty (clearing omitted maps) and colliding custom Look IDs are migrated. | Same as GET after saving. A changed port takes effect after the reply, then discovery registers again. | 400 `bad json`, 400 `bad settings` with a dotted `field` identifying the validation failure, 402 Herald Pro required, 500 `settings store failed`. |

```bash
herald -sS -H @<(auth) -X PUT "$box/v1/settings" --json '{"display":{"max_visible":3}}'
```

### `GET /v1/license`, `POST /v1/license`, `DELETE /v1/license`

| Request | Success | Route errors in check order |
|---|---|---|
| `GET`: no fields. `POST`: `{"token": "HRLD1.<payload>.<sig>"}` offline ECDSA P-256 household license. `DELETE`: removes stored license. | `ok`, `pro` (`true`/`false`), `companion_pro` (`true`/`false`), `source` (`free`, `license`, or `play`), `play_build`, and optional `id`/`issued_at`/`expires_at`. `expires_at` is absent for a permanent license. Raw tokens are never returned here (paired household clients use `GET /v1/license/export`). Emits a `license.changed` event with the same fields on state change. | Shared checks; `POST` returns 400 `bad token` or `invalid license`, 500 `license store failed`. Pro-only API calls on a Free TV return HTTP 402 (`herald.tbrkr.co`). |

When a TV already has Pro, it keeps the better license. A valid token still returns 200, so check `id` in the reply to see which license is active.

- A permanent license stays when the new one has an end date, or when the new one would remove Companion Pro.
- A license with an end date gives way to a permanent one, to one that ends at the same time or later, and to one that adds Companion Pro.
- `DELETE` clears the license, so the next `POST` can install any valid one.

Home Assistant follows the same rule for the household license. It also sends a renewed or permanent license to paired TVs that still have Pro.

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
| Optional `name`, `look`, boolean `announce`, partial `style`. New custom categories use general's base, glass and `announce:false`. Each style key merges individually. Set a key to null to remove its override. | `ok`, `category` (stored row, without `effective`). | 400 `bad json`, 400 `bad settings` (invalid id), 409 `too many categories` for a new 33rd row, 400 `bad settings` (invalid category field), 402 Herald Pro required (for a new Pro Look, individual typography or v3 visual effect), 500 `settings store failed`. |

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

On PUT, omit `schema` or supply a number equal to 2. Values such as 1, 3, 2.5, `"2"` or null give 400 `bad settings` with field `schema`. Omitted groups and lists retain their values. For a replacement list, supply the desired sparse category rows and custom looks (each `{id,name,style}`, name optional). Use omission to leave a style field inherited in a replacement row. Null removes a style key only in a single-category PUT. Duplicate IDs report `looks.N.id` or `categories.N.id`. Built-in look IDs in the replacement list also fail. Limits are 3 custom looks on New Free (32 on Original Free and Pro) and 32 total categories after missing built-ins are reinserted.

Herald validates the candidate look table first. A single PUT can create a look and assign it. Dangling references in submitted or retained rows fail at `categories.N.look` (zero-based candidate row), `display.chip_look` or `ntfy.topics.N.look`. Only the single-look DELETE automatically repairs those references. Validation and storage are atomic. Category `effective` is ignored on input and never stored. The TV's **Reset to default** restores the category's default look and announce setting and removes all its stored style overrides in one edit.

A changed document increments `revision` and emits one settings.changed event. A no-op keeps the revision. Restore may send a GET document back. Revision, built-in flags and password_set are read-only. Missing built-ins return with default styles in a replacement list. Omitting the selected custom compatibility category also restores `general`.

| Group | Fields, defaults and bounds |
|---|---|
| Root | `schema` 2, `looks` (custom only, default `[]`), `revision` integer, `categories` up to 32 unique IDs including built-ins, and groups below. |
| `device` | `name` 1–40 Unicode code points (initially Android device name or model), `port` 1024–65535 (7979). |
| `pairing` | `allowed` true. |
| `display` | Cards, chips and HUD: [every field](#display-fields). |
| `display` clock | `clock_enabled` (false), `clock_placement` (top_right, the same six positions), `clock_font` ([a font](#get-v1fonts), sans), `clock_weight` (normal, thin to black), `clock_size` (small, medium, large, xlarge or huge: 2.2, 3, 4, 7 or 10 % of the screen height), `clock_color` (#RRGGBB or #AARRGGBB, white), `clock_format` (system, 12h or 24h), `clock_pill` (false, a pill styled from `display.chip_look`), `clock_date` (none, short or full), `clock_seconds` (false), `clock_stroke` (none, thin or thick), `clock_shadow` (none, soft or strong; default soft). `status_edge_inset` sets the shared row’s distance from the edge in pixels at 1080p (0–96, default 16). |
| `display` program tint | `tint_color` #RRGGBB (black), `tint_opacity` 0–60 in steps of 5 (0 disables). An #AARRGGBB `tint_color` sets the tint itself instead of `tint_opacity` (rounded to 5%, at most 60%). A visible card with a positive backdrop takes precedence by priority, then newest. |
| `audio` | `volume_tv` 70, `volume_speaker` 50 (both 0–100), `chime` true. `speaker_at_night` urgent (urgent requests only), always or never. |
| `mqtt` | `enabled` false, `host` empty, `port` 1–65535 (1883), `tls` false, `username` empty, `password` write-only (empty or absent keeps it), `base_topic` herald (matches `[A-Za-z0-9_-][A-Za-z0-9_/-]{0,63}`), `discovery` true, `discovery_prefix` homeassistant, `commands` true. |
| `ntfy` | `enabled` false, `server` https://ntfy.sh, `catch_up` 0–600 seconds (120), `topics` up to four unique rows (default `[]`). Each row has `topic`, `label` (empty), `category` (general), `look` (null or an existing ID) and `speak` (false). |
| `ntfy.token` | Write-only, 1–256 characters without whitespace. Null clears, empty or absent keeps it on the same server. Changing the canonical server clears it unless the same PUT supplies a replacement. GET returns `token_set`, ignored on write. |
| `ancs` | Alerts from a paired iPhone over Bluetooth, from 0.9.0. `enabled` false, `mode` allowlist (default) or all_except_blocked, `allow_apps` and `blocked_apps` up to 64 iOS app IDs each (default `[]`, each `[A-Za-z0-9._-]{1,128}`), `app_categories` map of up to 64 app IDs to a category ID (default `{}`), `default_category` general, `skip_otp` true, `quiet_hours` true, `auto_pause_calls` false (pausing needs Pro). A supplied list or `app_categories` map replaces the saved one. Deleting a category moves its apps to `general`. See [iPhone alerts](COMPANION.md#iphone-alerts-over-bluetooth). |
| `compat.tvoverlay` | `enabled` false, `port` 1024–65535 (5001, must differ from device.port), `allowed` empty list of up to 16 numeric IPv4/IPv6 addresses or CIDRs (at least one when enabled), `category` general (must exist). |

### Display fields

Fields marked Pro return 402 on Free when you change them. The `*_layouts`, `*_docks`, `*_dock_*` and `chip_grid_rows` fields are maps from a position (`top_left`, `top`, `top_right`, `bottom_left`, `bottom`, `bottom_right`) to a value. They are empty by default, and `null` clears one position.

| Field | Values (default) | What it does |
|---|---|---|
| `max_visible` | 1–6 (3) | Cards on screen at once |
| `night_start`, `night_end` | HH:MM, local time (22:00, 07:00) | Night hours |
| `sticky_cap` | 60–86400 s (3600), or 0 | When a card without a duration closes. 0 means never. |
| `dnd` | Boolean (false) | Do Not Disturb. Skips cards that aren’t critical as `dnd` and hides routine chips outside the open HUD. Announcements that aren’t urgent return `409 dnd`, spoken cards report `skipped: "dnd"`, and card sounds stay silent. Turning it on also stops audio that isn’t urgent. |
| `focus_while_playing` | Boolean (true) | Lets card buttons take the remote while something else plays |
| `pixel_shift` | Boolean (true) | Moves chips that stay on screen slightly to reduce burn-in |
| `video_decoder` | `auto` (default), `hardware`, `software` | `auto` and `hardware` start with hardware and fall back to software. `software` starts there. |
| `chip_visibility`, `clock_visibility` | `always` (default), `with_cards`, `on_demand` | When chips and the clock show |
| `hud_close_visibility` | `always` (default), `briefly`, `never` | The **Back · Close HUD** hint. `briefly` fades it after 4 seconds. |
| `hud_on_card` | `pause` (default), `keep`, `close` | When a card arrives: hide the HUD until the card closes, show both, or close the HUD |
| `hud_idle_timeout` | 0–600 s (0) | Pro above 0. Closes the HUD after this long without a key press. Pauses while the remote is on a camera or a camera fills the screen. |
| `chip_look` | An existing Look (`glass`) | Look of the chips |
| `chip_placement` | One position (`top_left`) | Where chips go without a position of their own |
| `chip_max_visible` | 1–10 (5) | Chips per bar |
| `chip_layout` | `row` (default), `column`, or Pro `grid`, `look`, `radial`, `paged` | Layout of every bar |
| `chip_layouts` | Map to the same values | Layout of one bar |
| `chip_grid_rows` | Map to `staggered` or `even` | Rows of a two-column grid of `quick_control` cards. Staggered without a value. |
| `chip_docks` | Map to `none`, `scrim`, or Pro `panel` | Backdrop behind the bar |
| `chip_dock_titles` | Map to text, 1–40 characters on one line | Pro. Title above the bar |
| `chip_dock_clocks` | Map to a boolean | Pro to turn on. Clock in the panel’s header |
| `chip_dock_colors` | Map to `#RRGGBB` or `#AARRGGBB` | Pro. Panel color. An alpha value replaces `chip_dock_opacities`. |
| `chip_dock_opacities` | Map to 0–100 in steps of 5 | Pro. Panel opacity |
| `chip_dock_transitions` | Map to `none`, `fade`, or Pro `slide` | How the bar opens and closes |

## TvOverlay-compatible listener

On this listener the numeric peer address is checked before any headers (403 `sender not allowed`), followed by the HTTP head (400 `bad request`), Content-Length (413 `body too large`), path (404 `unknown path`), then method (405 `method not allowed`). Both notify routes allow 1572864 bytes and recheck the sender after reading JSON. Other routes allow 65536. Replies use `success` (boolean) and `message` (string). A successful GET has `result` (object) instead of `message`. See all field mappings in [Compatibility](COMPAT.md).

### `GET /get`

| Request | Success | Route errors in check order |
|---|---|---|
| No body needed. | `{"success":true,"result":{...}}` with `status`, `settings`, `notifications` and `overlay`. [Every field](COMPAT.md#status) | Listener checks only. |

```bash
curl -sS "$compat/get"
```

`GET /get/status`, `/get/settings`, `/get/notifications` and `/get/overlay` return one of those objects as `result`. `GET /notifications` returns the same as `/get/notifications`. `status.id` is the ID from `GET /v1/info`. The reply holds no tokens, paired clients, broker details, cards, chips or camera addresses.

### `POST /notify`

| Request | Success | Route errors in check order |
|---|---|---|
| TvOverlay card fields including id, title, message, source, image, largeIcon, video, corner and duration. Also `appTitle`, `seconds`, `color` and PiPup’s `position` and `media`. | `{"success":true,"message":"Notification received"}` | 400 `bad json`, then peer recheck, then 400 for mapping (`bad id`, `bad json` for `media`, `bad image`, `bad video`, `bad style` for corner, position or duration) or native card validation/admission error. |

```bash
curl -sS -X POST "$compat/notify" --json '{"title":"Update ready","corner":"top_end"}'
```

A `duration` of 1 or 2 with the `id` of a card that is showing, queued or waiting for its voice clears that card. Otherwise the card shows for 3 seconds.

### `POST /notify_fixed`

| Request | Success | Route errors in check order |
|---|---|---|
| `id`, `visible`, `expiration`, `message` or `text`, `iconColor`, `icon`. | `{"success":true,"message":"Notification received"}` for upsert or idempotent delete. | 400 `bad json`, then peer recheck, 400 `bad id`, `bad chip` (visible, expiration or chip fields), `too many chips`, `store failed`. |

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

`POST /set/notifications`, `/set/settings`, `/set/mqtt`, `/set/screen_on`, `/add_notification_layout` and `/delete_notification_layout` answer the same way and change nothing.
