# Herald TV Companion

Use your phone to put a message or photo on the TV, ask for a quick reply, announce dinner or show a saved camera. The phone talks directly to the TV at home or through a private route you set up. You can leave Home Assistant out of the setup.

Download [Herald TV Companion for iPhone and iPad](https://apps.apple.com/app/id6847168187) or [Android on Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald.companion). You can explore **Sample Mode** (preview-only sample TVs) before pairing a real TV. For iOS preview builds, [join TestFlight](https://testflight.apple.com/join/DkeWfEmM). Companion app updates roll out through the App Store and Google Play on each store’s review schedule; each TV advertises its supported shortcuts independently, so older phone or TV builds keep their existing routes working.

| TV | Companion support |
| --- | --- |
| Android TV, Google TV, Fire TV (`0.11.0`; basic pairing from `0.9.0+`) | Phone roles, sending and photo cards from `0.9.0+`. Update the TV to `0.11.0` for `reply_limit` and Manager shortcuts (viewing modes, saved panels and saved TV camera tours). Bluetooth alerts require Android 12+ and BLE advertising (untested on real hardware). |
| [Samsung Tizen](SETUP.md#samsung-tizen) (`0.4.0`, Preview; installer `0.1.2`) | Roles, QR pairing, photo cards, shared cameras, camera search, Look review, theme codes, viewing modes, saved panels (with Home Assistant) and saved TV tours. No iPhone alerts over Bluetooth (`ancs_v1: false`). |
| [LG webOS](SETUP.md#lg-webos) overlay receiver (`0.2.0`, Preview, not yet tested on LG TVs; installer `0.1.6`) | Roles, QR pairing, photo cards, shared cameras, camera search, Look resolution, viewing modes, saved panels (with Home Assistant) and saved TV tours. No iPhone alerts over Bluetooth. |

### TV and mobile access

Pairing, sending to one TV, delivery status and the current reply are Free. TV Pro unlocks TV features like Cinema, saved Quick Controls panels and named camera tours. A paired Manager can use these shortcuts on an eligible TV. **Herald Complete** adds the mobile reply inbox, multi-TV sending and advanced mobile editing. Permissions still apply on each TV. [Compare features on your TVs](MIGRATION.md#keep-your-original-free-limits).

TV Pro purchased before January 1, 2027 (00:00 UTC) includes mobile Complete access. Supporter includes it regardless of date. Pair an eligible TV to use that benefit. Before buying again, check another paired TV or restore through the original purchase channel. Use Google Play for a Play TV purchase and the corresponding phone store for a mobile purchase. After restoring, return to your draft, check the recipients and send it yourself.

## Pair a phone

1. Turn on the receiver and allow Herald to display over other apps. On Android TV and Fire TV, open **Pairing & clients → Connect a phone**. On Samsung Tizen and LG webOS, open Herald from the TV’s apps to check its IP address, port (`7979`) and TLS fingerprint. Leave the TV awake.
2. Connect your phone to the same network. Under **TVs** in Herald Companion, choose the TV by name, or choose **Add TV** and enter its IP address and port. Starting pairing from your phone brings up the 6-digit code and pairing QR code on the TV.
3. Start with **Sender** for messages, replies and speech. Choose **Household** for someone you trust to show shared cameras and send Looks for review. Choose **Manager** only for the TV owner’s phone to manage every TV setting, category, Look, shared camera, integration and paired client from the phone.
4. Compare the four fingerprint groups and permission on both screens. Stop if either differs or the TV says **Full access**. Enter the six digits on your phone within two minutes. If your version of Herald Companion can scan, point this phone at the QR code next to the digits instead. The TV shows only the digits when it has no IPv4 address on Wi-Fi or Ethernet.
5. Send a test message with **On my way** as a reply. Select it with the remote and check the answer on the sending phone.

Use **Pair an app or script** for Home Assistant or an administrator. It creates a full-access code without a QR code and cannot complete a phone pairing. If a code is already visible, wait for it to expire. Five incorrect codes start a 60-second lockout on every TV. If the certificate changes, check the receiver and pair again. On a lost phone, remove its entry under **Pairing & clients** on each TV.

## Send from away and check replies

1. Pair at home. **Sender** is enough for messages and replies. Leave the receiver online.
2. Connect the phone to your private network. For Tailscale on both devices, use the TV’s Tailscale IPv4 address. With a subnet router or a home VPN, use the TV’s reachable private LAN IPv4 address. Allow your phone to reach that TV’s HTTPS port, usually 7979. A VPN used only for internet browsing won’t provide a route home. Never forward this port to the internet.
3. In **TVs**, open the paired TV’s **Private VPN** settings (**Private VPN and replies** on Android). Enter that numeric address and port. Enable **Allow cellular for this address** only if you want to use mobile data. Choose **Test and save**. The phone checks the pinned certificate, TV identity and pairing role. Remove the private address here to stop trying it.
4. Try a question with a reply button while away. Keep the app open. The phone tries the home address first when available. A changed certificate stops the request. If the outcome is uncertain, check the TV before sending again.

The setting covers the whole pairing, including any Manager permissions and configured phone automations. It doesn’t install or configure a VPN. Android checks for an active VPN for the alternate address. iOS uses system routing and cannot confirm which VPN carried a request.

**Send** shows results by TV. Acceptance means the TV took the request. **Shown** means Herald attached the card to the display. Neither proves someone read it. Older receivers may omit display confirmation. Checks pause in the background. Return while the card is still tracked and the TV still holds the result. There’s no background push or offline delivery queue.

**How many answers can I offer?** A new Free TV accepts two. A TV updated in place from the original Free version keeps four. Pro and Complete TVs accept four. The smallest limit on your selected TVs applies to the message. You can remove a choice, change the TVs or restore access and then send. If the TV is already showing a message, checking its reply stays Free.

With Herald Complete multi-TV sending, **Everyone** collects each TV’s answer. **First answer** keeps the first valid choice the phone observes and tries to clear the other active cards from that send. Two people can press before the phone checks, and an unreachable TV may keep its card. The order is the one the phone observes.

Free includes private addresses, delivery status and the reply to your current message. **Reply inbox** requires Herald Complete. It lets you look back at earlier replies and optionally keep up to 20 answers per TV with a short preview and time. **Save replies on this phone** is off by default. If Complete ends, saved replies stay on the phone but remain hidden and saving pauses. You can still turn saving off to delete them. Restoring Complete restores access and resumes saving if it’s still enabled.

Prefer to send through the Home Assistant app? [Set up Message my TV](HOME_ASSISTANT.md#message-my-tv). Those messages use Home Assistant’s own permissions and phone notifications.

## Switch modes, panels and camera tours

**Try it with a phone alone (no Home Assistant).** Open **Sample Mode** first to test sending, replies, viewing modes, panels and camera tours on sample TVs with no changes to a real screen. Then pair a TV running `0.11.0` (Samsung `0.4.0`, LG `0.2.0`): use **Sender** to send a 2-answer question on New Free (4 on Original Free or Pro; checking the current reply stays Free), or pair the owner’s phone as **Manager** to save cameras, build and run TV-saved camera tours and switch **Viewing mode** with TV Pro.

On a **Manager** phone with TV shortcuts, open **TVs** and choose the TV you want to manage. Each TV reports which controls it supports (`viewing_v1`, `panels_v1`, `tours_v1`). If one is missing, check for updates on that TV and in your phone’s app store.

- **Viewing mode** lets you start Cinema, Gaming, Guest or Night, follow the TV’s automatic rules or go back to Normal. Works with a phone alone or alongside Home Assistant. In Guest, the TV hides camera names, tours and panels. Choose **Exit Guest** deliberately to show them again.
- **Quick Controls** switches between panels you saved in Home Assistant (`0.11.0`). Without a linked Home Assistant installation, this shortcut stays unavailable while Viewing mode and TV camera tours still work. The current panel stays active while Home Assistant prepares the change. If the TV doesn’t confirm it within ten seconds, check that Home Assistant is online and refresh before trying again.
- **Camera tours** can run a saved TV tour, pause it, step through the views or stop it. The silent test lasts 12 seconds. Works with a phone alone using cameras saved on that TV; use Home Assistant to control a tour that Home Assistant started.

These shortcuts use **TV Pro** or **Herald Complete** on the selected TV. Advanced editing from the phone requires **Complete**. If TV Pro ends, you can still exit Guest, return to Normal and step through or stop a tour that switched to manual. Restoring access never starts a tour.

## Share a camera on the TV

Under **Pairing & clients → Shared cameras**, choose **Add camera**. Give it a short name, select the stream type and enter the source address. Use a read-only feed you trust. A household phone sees the camera name and can ask the TV to display it. The video plays muted on the TV. The phone receives no stream or password. Use **Replace source** to rotate a URL or **Remove camera** to stop future requests. Dismiss an active view separately.

A full-access script can manage the same list with the [pinned HTTPS helper](API.md). Use an ordinary name, up to 48 characters, and one source of up to 2,048 characters. `url` accepts RTSP, RTSPS or HTTP(S) video. `whep`, `mjpeg` and `snapshot` accept HTTP(S). A source may include credentials, so avoid command history and logs when adapting the example. The list holds up to 16 entries outside settings backups. Keep a separate copy of your source addresses.

```bash
herald -fsS -H @<(auth) -X PUT "$box/v1/companion/cameras/porch" \
  --json '{"name":"Porch","url":"rtsp://nvr.example:8554/porch"}'

# To remove the profile later
herald -fsS -H @<(auth) -X DELETE "$box/v1/companion/cameras/porch"
```

### Find a camera from a Manager phone

A phone with Manager access can search instead of typing an address. Choose the camera search in Herald Companion. The TV looks for ONVIF cameras, go2rtc, Frigate and MediaMTX for a few seconds and lists what answered. Enter the camera’s user name and password if it asks, test the stream and save the one you want. Nothing is added until you save it.

The TV only contacts private addresses on your own network (`10.x`, `172.16` to `172.31` and `192.168`). Cameras on a guest network or another subnet may not answer the search. Enter their address instead.

## iPhone alerts over Bluetooth

The TV can show alerts from an iPhone without an app on that phone. It uses Apple’s Notification Center Service, the same one a smartwatch uses. This is off until you turn it on, and it hasn’t been tested on a real TV and iPhone yet.

1. On the TV, open **Pairing & clients** and turn on **iPhone Bluetooth Alerts (ANCS)**. On Android 12 or later, allow **Nearby devices**.
2. On the iPhone, open **Settings → Bluetooth** and choose the TV. Accept the pairing request there, and on the TV if it shows one. Then allow notifications for the TV when iOS asks.
   The iPhone lists the TV only if the TV runs Android 12 or later. Earlier versions can’t send the advertisement iOS looks for.
3. Choose which apps may appear. With Manager access, Herald Companion lists apps the TV has recently heard from. No app is allowed at first.

Alerts appear as cards from “iPhone” in the category you choose for each app. They are shown, never read aloud. Everyone in the room can see them, so start with apps you’d be happy to share.

- Herald skips texts that look like sign-in codes, and all alerts from password and authenticator apps. No filter catches every code. A Manager phone can change this and every setting below.
- Quiet Hours and Do Not Disturb hold back everything except incoming calls. A call card still follows the TV’s own rules for that category.
- With Pro, an incoming call can pause what’s playing. This is off by default and works without allowing the Phone app.
- Repeats within a minute and bursts from one app are dropped. Alerts that were already on the iPhone when it connected are ignored.

To stop, turn the switch off. To forget the pairing, remove the TV under **Settings → Bluetooth** on the iPhone and the iPhone in the TV’s own Bluetooth settings. A TV without Bluetooth Low Energy advertising can’t use this feature, and Herald says so under the switch.

## What a phone can do

| Access | Allowed on that TV |
| --- | --- |
| Sender (`sender`) | Send and update cards (with optional category, Look or photo), check their answers, clear them, send text or a short voice note with its own output, volume and chime, list available Looks and categories. |
| Household (`household`) | All sender features, showing approved cameras by name, looking up a theme code and requesting a Look review. |
| Manager (`manager`) | Sending, shared cameras and theme lookup plus TV shortcuts, full TV settings, secrets readback (MQTT password, ntfy token), camera URLs, categories, custom Looks/styles, camera search, iPhone alerts, paired client management, remote keys, HUD, status and Pro activation. |

The TV checks premium Looks and its normal display and audio rules. Phone buttons return an answer to the sending phone. They never trigger Home Assistant or MQTT button events. An existing administrator can see card activity and clear cards. Phone answers stay out of the general card detail endpoint. The TV keeps up to 64 recent card results, normally for ten minutes, in memory. A restart or heavy traffic can clear a result earlier.

Sender and Household access does not include general TV settings, playback controls, raw camera URLs, arbitrary web content or the public automation event stream. Remove and re-pair to change permissions. See [privacy](PRIVACY.md#phones) for local storage.

A photo belongs to the phone that sent it. Other phones can’t use it on a card. The TV keeps the last four photos from each phone for ten minutes. They are also deleted when Herald restarts. Removing the phone deletes its photos within 30 seconds. A card already on screen keeps its picture until it closes.

## Send a Studio Look to a TV

1. In [Design Studio](https://herald.tbrkr.co/editor.html), choose a notification Look. Select **Apply or share → Copy design code**. Quick Controls still use Home Assistant to connect entities.
2. On a phone with Household access, open **TVs → Import a Look**. Verify the selected TV and paste the code. Send it for review. No notification interrupts the TV.
3. Within two minutes, open **Pairing & clients → Review phone Look** on the TV. Preview it for free, then go back to save or discard the request. Confirm the name and whether an existing Look will be replaced.
4. Refresh the phone and choose the new Look when sending a message. Saving leaves your default notifications unchanged.

New Free TVs can store **three custom Looks**. TVs updated in place from the original Free version keep space for 32. Copy an included Free Look locally on the TV (**Looks → More options → New Look** on Android TV and Fire TV, **Look Gallery → Edit** on Samsung, or **Gallery → Edit (Red)** on LG) to use a slot without spending an import. Deleting a Look frees space.

Each TV gets **one free phone import**, separate from Home Assistant’s one import per installation for a Look or panel. Adjust the same named Look on the same TV for 24 hours from the first successful save. A preview or failed save uses no import. Deleting the Look won’t reset the window or give you another import. Samsung shares the phone allowance with direct TV API imports. LG counts them separately. TV Pro allows more imports and paid effects. The TV checks again at confirmation. See the [Free import and custom Look policy](QUICK_CONTROLS.md#free-import-and-custom-look-policy).

## Local API

The optional `reply_limit` on authenticated `GET /v1/companion` is the effective maximum number of phone choices for that TV. New Free TVs advertise 2. Updated installations that retain Original Free, and TVs with active Pro or Complete, advertise 4. A missing field on an older TV means 4. Accept only 2 or 4 as JSON integers. For a malformed field, refresh once and, if still unknown, ask to refresh that TV before sending. Keep the full draft. The phone protocol ceiling stays at four even when a TV accepts six automation actions.

Use the smallest limit across selected TVs. Recheck the chosen TVs before sending a reply card, uploading its photo, pausing playback or creating a first-answer group. A known mismatch stops the whole batch. Edit replies or change TVs and send explicitly. A mobile purchase alone cannot raise an unactivated receiver’s allowance. If a TV returns 402 after a successful check, keep each delivery result. Never automatically resend successful messages. Delivery and current-message status remain available to the sending client on Free.

## Connect

Discover `_herald._tcp.` over Bonjour or mDNS, or accept a host and port (default 7979). Discover and pair locally. Keep alternate addresses limited to already paired, pinned TVs. Use HTTPS with TLS 1.2 or newer and bounded Content-Length requests. No redirects, HTTP fallback, cookies, proxies or analytics. Never log request bodies, credentials, media or device identifiers.

1. Fetch `GET /v1/info` without credentials. Compare SHA-256 of the actual TLS leaf certificate DER with cert_sha256 (64 lowercase hex). The JSON also contains ok true, app "herald", api 2, tls true, companion_v1 true, id (UUID string), name and version. Only this bootstrap may use an initially unknown self-signed certificate. Show the user the first 16 hex characters in four uppercase groups. Compare with the TV before submitting its code. Pin the full certificate digest on the handshake before every subsequent request. Require a fresh pairing on identity change.
2. `POST /v1/pair/start` with `{"client":"Herald phone","role":"sender"}` to display a code for 120 seconds. Offer **Sender** by default. **Household** (`household`) adds access to saved camera names, showing those cameras on the TV and submitting a Look for review. **Manager** (`manager`) is an explicit TV-owner choice granting full TV settings, cameras, categories, Looks, integrations and paired-client management. Never send `role: "admin"` from the phone app. Use a nonempty trimmed name up to 64 Unicode code points.
3. `POST /v1/pair/finish` with the same fields plus code as a six-digit string. Preserve leading zeros. Expect `{"ok":true,"id":"<same TV UUID>","token":"<opaque>","role":"sender"}`. Reject any missing or mismatched role or id. The phone can read the code from the [pairing QR code](#pairing-qr-code) instead of asking for it. Never persist the code. Keep the token, destination and pin together in protected device storage excluded from backups. Send Authorization bearer tokens only to that pinned TV. `DELETE /v1/clients/self` revokes this client.
4. All successful requests return HTTP 200 with JSON and ok true. Failures carry ok false and error. Surface 400 invalid input, 401 re-pair, 402 Pro required, 403 permission denied or wrong code, 404 missing resource, 409 conflict, 410 pairing expired, 413 oversized, 429 try later, 502 bad answer from a camera or no answer from the theme gallery, 503 offline, 504 no answer from a camera. Never silently retry pairing, send stale alerts or use a different TV.

## Commands

All routes below require the paired bearer. Do not include optional fields when absent. Use JSON encoded in UTF-8. Fields and types are strict. Each TV is independent.

- `GET /v1/companion` returns `{"ok":true,"id":"<TV UUID>","name":"Living room","role":"household","pro":false,"companion_pro":false,"reply_limit":2,"manager_v1":false,"images_v1":true,"announce_options_v1":true,"outputs":["speaker","tv"],"camera_discovery_v1":false,"ancs_v1":false,"look_resolve_v1":true,"cameras":[{"id":"porch","name":"Porch"}],"looks":[{"id":"glass","name":"Glass"}],"categories":[{"id":"doorbell","name":"Doorbell","look":"classic","builtin":true}]}`. A sender always sees an empty camera list. In Guest, both this list and the Manager camera profile list are empty. `manager_v1` is true only for Manager/Admin pairings, which also receive the independent `viewing_v1`, `panels_v1` and `tours_v1` booleans when supported ([TV shortcuts](#tv-shortcuts-for-a-paired-manager)). `images_v1` is true for every role on receivers that accept [photos](#photos). `announce_options_v1` is true for every role on receivers that accept [announcement audio options](#announcement-audio-options), and `outputs` lists the sound outputs that work right now, from `tv` and `speaker`. It can be empty. `camera_discovery_v1` and `ancs_v1` are true only for Manager/Admin pairings. `look_resolve_v1` is true for Household, Manager and Admin pairings on receivers that look up [theme codes](#theme-codes). `pro` covers the TV. `companion_pro` is true when the TV’s active license also covers Pro features in the phone app. Every license issued before January 1, 2027 (UTC) includes it. `GET /v1/license` and `GET /v1/status` report the same `companion_pro` to Manager phones. Older receivers omit all of these except `pro`.
- `POST /v1/companion/cards` accepts `{"id":"<key>","title":"Dinner","message":"Ready in five","category":"doorbell","look":"glass","duration":20,"buttons":[{"id":"coming","label":"On my way"}]}`. Only id is mandatory if camera is present. Otherwise send a nonblank title (max 80 UTF-16 units), a nonblank message (max 500) or an `image_key`. Optional `image_key` is a key from [`POST /v1/companion/images`](#photos). Optional `category` is an existing TV category id (applying its Look, icon, accent, stacking and default duration when `duration` is omitted). Optional `duration` is 3 through 120 integer seconds. Optional buttons are 1 to 4 distinct event choices with key id and nonblank label up to 24 UTF-16 units. A camera card uses camera set to a saved camera id, no buttons or `image_key`, and requires household or manager access. Optional `look` is the exact available Look id. The TV enforces Pro. No raw URL, HTML or action fields. Card, button, announcement and camera keys match `[a-z0-9_-]{1,32}`. Use a fresh lowercase UUID without hyphens per card or utterance. Repeat the same card key to update it. Success includes id and state. A skipped card did not display.
- `GET /v1/companion/cards/<key>` returns `{"ok":true,"id":"<key>","state":"ended","reason":"button","button":"coming"}`. Nullable reason and button. Optional boolean `shown` records whether the TV attached the card to its display. An absent field means unknown. This is never a read receipt. Match the returned card key to the request. Count an answer only for an ended card with reason `button` and a button ID submitted on that card. A DELETE with `found: false` means the card was already absent. Active states include showing, queued and waiting. Ended and skipped are terminal. Read only the current phone's own cards. Missing or expired results return 404. Keep polling bounded and foreground only. DELETE the same path to clear that card.
- `POST /v1/companion/announce` accepts `{"request_id":"<key>","text":"Dinner is ready"}` or replace text with audio (unwrapped standard base64 of temporary AAC in M4A, up to 2097152 decoded bytes). Text is nonblank up to 500 UTF-16 units. Never attach a URL. Response contains job (string). A job ID confirms queue admission. It does not confirm the TV played the audio. Reuse the request_id only for the same logical retry. Use a new key for the next announcement. No always-on microphone.

### Announcement audio options

Check `announce_options_v1` in `GET /v1/companion`. Every phone role can add these optional fields to `POST /v1/companion/announce`. Leave a field out to use the TV’s own setting.

| Field | Values | Without it |
| --- | --- | --- |
| `output` | `auto`, `tv` or `speaker` | `auto` |
| `chime` | `true` or `false` | The TV’s chime setting |
| `audio_focus` | `none`, `duck` (lower other sound) or `pause` | `none` |
| `volume` | Whole number from 0 to 100 | The TV’s volume for that output |
| `urgent` | `true` or `false` | `false` |

```json
{"request_id":"<key>","text":"Dinner is ready","output":"speaker","chime":true,"audio_focus":"duck","volume":60,"urgent":false}
```

A wrong type, an unknown value or a volume outside 0 to 100 returns 400 with the field’s name, such as `bad volume`. The TV’s setting for speakers at night still applies. `urgent` gets past it when that setting is **Urgent only**. Offer only the outputs listed in `outputs`. Choosing one that isn’t connected returns 409 `output not available`.

### Pairing QR code

The TV shows a QR code beside the six digits when a phone starts pairing. Its text carries the TV’s address and the details in the window:

```text
herald://pair?h=192.0.2.10&p=7979&f=0123456789abcdef&r=sender&c=012345
```

| Field | Value |
| --- | --- |
| `h` | The TV’s IPv4 address on Wi-Fi or Ethernet. Never a name or an IPv6 address. |
| `p` | HTTPS port, 1024 through 65535. |
| `f` | The first 16 lowercase hex digits of `cert_sha256`. |
| `r` | `sender`, `household` or `manager`. Never `admin`. |
| `c` | The six-digit code, with leading zeros. |

The phone that called `pair/start` scans the code, since the TV ties it to that client name and role. Scanning replaces typing the digits and comparing the fingerprint by eye. The app must check both itself:

1. Accept exactly these five fields, once each and in any order. Reject anything else, including other spellings of a value.
2. Check that `f` matches the first 16 hex digits of the certificate on the pinned connection. Stop if it differs. `h` can differ from the address the phone used when the TV has both Wi-Fi and Ethernet, so `f` decides.
3. Check that `r` is the role the user chose. Never raise the role because a code says so.
4. Send `pair/finish` with `c` to the same address and pin as before. Don’t log or keep the scanned text.

The TV leaves out the QR code when it has no usable address, and for full-access pairing. Keep typing the digits available in the app.

### Photos

Check `images_v1` in `GET /v1/companion`. Send the picture as the raw body of `POST /v1/companion/images`, with Content-Length. The TV accepts JPEG, PNG, WebP and GIF up to 1,048,576 bytes. It reads the type from the bytes and ignores Content-Type.

```bash
herald -fsS -H @<(auth) -X POST "$box/v1/companion/images" --data-binary @photo.jpg
```

Success returns `{"ok":true,"image_key":"<key>"}`. Put that key on a card from the same phone:

```json
{"id":"<card key>","title":"Look at this","image_key":"<key>"}
```

A picture alone is enough, without a title or message. It can’t share a card with `camera`.

| Response | Cause |
| --- | --- |
| 400 `empty body` | No bytes. |
| 400 `bad image` | Another file type, or a picture the TV can’t decode. |
| 413 `body too large` | Over 1 MiB. Scale the photo down first. |
| 404 `unknown image`, on the card | The key is too old, was replaced by newer photos, or belongs to another phone. Upload the photo again. |

A key works for ten minutes, for any number of cards. The TV keeps four photos per phone, and a fifth replaces the oldest. A restart or removing the phone deletes them. Upload to each TV separately, right before its card. A card that waits in the queue past that time can appear without its picture. Remove location and other metadata on the phone before uploading.

### Studio review

Check `studio_v1` in `GET /v1/companion` for the selected Household pairing. Older receivers omit the flag. Send the exact Studio JSON object as `POST /v1/companion/looks` (up to 24,576 bytes). The only top-level fields are `v` set to 1, `kind` set to `look`, a plain `name` of 1–40 UTF-16 units and a nonempty `style` object. Use Studio visual fields only. Omit entities, media, actions and image references.

```json
{"v":1,"kind":"look","name":"Dusk","style":{"corner":"large","background":"#23364A"}}
```

Success returns `{"ok":true,"state":"review","expires_in":120,"access":"free","replaces":false}`. Access can be `free`, `adjust`, `pro`, `requires_pro`, `full` or `conflict`. This response only confirms a pending request. Only the TV remote can save. A second paired phone receives 409 while one request is active. Resending from the same phone supersedes its last request. Approval rechecks the exact request, pairing, available storage, tier and adjustment window. Refresh the TV’s list to pick a saved Look.

### Theme codes

Check `look_resolve_v1` in `GET /v1/companion`. Household, Manager and Admin pairings can send a short theme code, and the TV fetches that theme from Herald’s gallery. The phone only contacts the paired TV for this lookup. Nothing is saved or shown on the TV.

```json
{"code":"HT-N7KA-4QPW"}
```

Send it as `POST /v1/companion/looks/resolve` with no other field. Case, spaces and hyphens don’t matter. Success returns the code in its standard form and the Look:

```json
{"ok":true,"code":"HT-N7KA-4QPW","look":{"v":1,"kind":"look","name":"Dusk","style":{"corner":"large","background":"#23364A"}}}
```

Show the name first. To save it, send `look` unchanged to [`POST /v1/companion/looks`](#studio-review) and confirm on the TV. A lookup doesn’t use the free import, and the TV still checks Pro when you confirm.

| Response | Cause |
| --- | --- |
| 400 `bad code` | Not a theme code. The TV asked no one. |
| 400 `not a notification look` | The code belongs to a Quick Controls design, or to a Look this TV can’t read. Update Herald on the TV and try again. |
| 403 `access denied` | The phone has Sender access. |
| 404 `theme not found` | No theme has this code, or its owner removed it. |
| 502 `gallery unavailable` | The TV has no internet access, or the gallery didn’t answer properly. |

The TV makes one HTTPS request per lookup, only when a phone asks, and waits up to 15 seconds. The request contains the code and no device ID, key or cookie. See [privacy](PRIVACY.md#phones).

### TV shortcuts for a paired Manager

The authenticated `GET /v1/companion` response must match the selected TV ID and Manager role. With `manager_v1`, each of `viewing_v1`, `panels_v1` and `tours_v1` independently enables one shortcut. Use literal booleans. A missing capability leaves other features available. Refresh malformed capabilities once and show an update or refresh hint if necessary. Never infer support from an app version or a phone purchase.

Read the TV’s current state again before a change. TV Pro is enough for these shortcuts. The existing Herald Complete limits on advanced mobile editing still apply. Sample Mode uses local data only. Sender and Household keep their existing permissions.

- **Viewing mode.** Read `GET /v1/viewing`, then `PUT /v1/viewing` with only `revision` and `selection`. Use `normal`, `auto`, `cinema`, `gaming`, `guest` or `night`. Leave the TV’s schedules and presets untouched. Guest hides names and camera choices until the user explicitly exits. Returning to Normal remains available when TV Pro expires.
- **Quick Controls.** Read `GET /v1/panels`. Send `POST /v1/panels/select` with `id` and `revision`. The current panel stays active while the linked Home Assistant installation prepares a new one. Poll the same catalog for up to ten seconds, checking the pending request ID and requested panel. Show the new selection only after the TV confirms its ID and a newer generation and revision. If Home Assistant is offline or another request wins, refresh before choosing again.
- **Saved TV tours.** Read `GET /v1/tours`. Send `POST /v1/tours/run` with only the saved `id` and `action`. Start, pause, resume, previous, next, stop and the silent 12-second test use TV camera profiles. A Home Assistant tour stays under its own controller. After expiry you can still step through a manual tour and stop it. The phone keeps no stream handles, camera sources or tour catalog on disk.

A stale choice or HTTP 409 requires a fresh read and another user action. Never replay a write after a timeout. Closing the sheet, changing the pairing, or switching between Sample Mode and a real TV cancels pending work. Activation and restore do not start playback.

### TV Management (Manager role)

Check `manager_v1` in `GET /v1/companion` and `role == "manager"`. Manager phones have full access to TV management routes:
- `GET/PUT /v1/settings`, `GET /v1/status`, `GET /v1/fonts`, `GET/PUT /v1/hud`
- `GET /v1/companion/secrets`: returns `{"ok":true,"mqtt_password":"...","ntfy_token":"..."}` on demand; keep in screen memory only, masked by default, never cache to disk or log.
- `GET /v1/companion/cameras`: returns full camera profiles (`id`, `name`, `kind`, `source`); `PUT`/`DELETE /v1/companion/cameras/<id>` create, update or remove profiles.
- `GET /v1/categories`, `PUT`/`DELETE /v1/categories/<id>`: manage built-in and custom categories.
- `GET /v1/looks`, `PUT`/`DELETE /v1/looks/<id>`: manage custom Looks directly. The TV checks storage, paid effects and the separate [import rules](QUICK_CONTROLS.md#free-import-and-custom-look-policy).
- `GET /v1/companion/clients`: list all paired clients with opaque 16-hex `id`, `client`, `role`, `created`, `last_used`, and `self`; `DELETE /v1/companion/clients/<id>` revokes a client.
- `GET/PUT /v1/remote_keys`, `POST /v1/remote_keys/learn` (when `GET /v1/status` reports `remote_keys_v1`: the Remote shortcut edition, or the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on)), `GET`/`POST /v1/license`, `GET /v1/license/export`. The TV never swaps a permanent license for one that ends, or a renewed license for an older copy. It still answers 200 and reports [the license it kept](API.md#get-v1license-post-v1license-delete-v1license).

### Camera discovery and probe

Check `camera_discovery_v1`. Both routes need Manager or Admin access. Other phones get 403. Neither one saves a camera: send the stream you choose to `PUT /v1/companion/cameras/<id>` under the key that matches its `kind`.

The TV contacts only IPv4 addresses in the private ranges `10/8`, `172.16/12` and `192.168/16`. A name must resolve to those and nothing else. Anything else returns 400 `private LAN host required`. It never follows redirects, and it logs no address or password.

`POST /v1/companion/cameras/discover` accepts `{}` or `{"timeout_ms":3000}` (1000 to 5000). The answer arrives when the time is up:

```json
{"ok":true,
 "devices":[
  {"kind":"onvif","name":"Porch","manufacturer":"Acme","model":"C1","host":"10.0.0.21","port":80,"xaddr":"http://10.0.0.21/onvif/device_service","needs_auth":true},
  {"kind":"bridge","bridge":"go2rtc","name":"go2rtc (10.0.0.5)","host":"10.0.0.5","port":1984,"needs_auth":false}],
 "streams":[
  {"name":"Front Porch","kind":"whep","source":"http://10.0.0.5:1984/api/webrtc?src=front_porch","bridge":"go2rtc","profile":"webrtc"}]}
```

ONVIF cameras answer a WS-Discovery multicast. Bridges rarely announce themselves, so the TV also tries their usual ports on hosts that answer an mDNS question and on hosts of cameras it already has. `streams` lists what an unlocked bridge offers. An empty list is a normal answer. A second search while one runs returns 409 `scan already running`, and a TV without a network returns 503.

`POST /v1/companion/cameras/probe` takes one `mode`:

| `mode` | Fields | Result |
| --- | --- | --- |
| `onvif` | `xaddr`, or `host` with optional `port` (80). Optional `username` (128) and `password` (256). | `streams` with RTSP and snapshot sources. The smallest H.264 stream comes first, because it starts fastest. `profile` is `sub`, `main` or `snapshot`. `resolution` is present when the camera reports it. |
| `bridge` | `bridge` as `go2rtc`, `frigate` or `mediamtx`, `host`, optional `port` (1984, 5000 or 9997), `username` and `password`. | `streams` with WebRTC (`whep`) and snapshot sources, or WebRTC and RTSP for MediaMTX. Frigate lists WebRTC only for cameras its go2rtc offers on port 1984. |
| `test` | `kind` as `url`, `whep`, `mjpeg` or `snapshot`, and `source`. | `reachable` and a short `detail` to show. It checks that the source answers within four seconds. It doesn’t decode video. |

```json
{"mode":"onvif","host":"10.0.0.21","username":"viewer","password":"<password>"}
```

If you send a user name and password, the returned `source` contains them, because the TV needs them to play the stream. Treat the answer like a password: keep it in screen memory, mask it and never log or cache it.

| Response | Cause |
| --- | --- |
| 400 `private LAN host required` | The address is outside your private network. |
| 401 `camera auth failed` | The camera or bridge wants a user name and password, or refused these. The phone is still paired. |
| 502 `camera unreachable` or `bad camera response` | Nothing listens there, or it isn’t the kind of device you chose. |
| 504 `camera did not answer` | It took too long. An ONVIF or bridge probe can take up to 12 seconds, so wait at least 15. |

### iPhone alerts

Check `ancs_v1`. Configure alerts through the `ancs` group in [`PUT /v1/settings`](API.md#put-v1settings). Turning it on from a phone can’t grant Android’s **Nearby devices** permission. Someone has to allow it on the TV when `permission_granted` is false.

`GET /v1/companion/ancs/status` needs Manager or Admin access:

```json
{"ok":true,"supported":true,"permission_granted":true,"enabled":true,"advertising":true,"bluetooth_on":true,
 "bluetooth_name":"Living Room TV",
 "connected_devices":["Kitchen iPhone"],
 "recent_apps":[{"app_id":"com.apple.MobileSMS","category":"general","count":1,"last_seen":1734200000}]}
```

`bluetooth_name` is optional and omitted when off or unavailable; when present, it is the TV’s Android Bluetooth adapter name shown in the iPhone’s **Settings → Bluetooth** list (which can differ from Herald’s TV name until renamed in Android TV Settings → System → About → Device name). `recent_apps` holds up to 20 apps, newest first, including apps you haven’t allowed, so a person can pick from it. `category` is the Herald category the app’s cards use. `last_seen` is in epoch seconds. The list never contains alert text. It stays in memory and clears when alerts are turned off or Herald restarts. `supported` turns false if the TV has no Bluetooth LE or can’t advertise.

From Android 12 the TV advertises a solicitation for Apple’s service `7905F431-B5CE-4E99-A40F-4B1E122D00D0`, so iOS lists it under **Settings → Bluetooth**. Android 11 and earlier have no API for that. There the TV advertises Herald’s own service `575A8955-F024-4A5E-8950-4D60CFFA3320`. An iOS app can connect to it and read characteristic `59275ADB-2FED-4AB8-ABB4-91E385FF4D61`, which makes iOS offer to pair.

## Troubleshooting

- **TV missing**. Check the address and port under **Connect a phone**. A guest Wi-Fi network may block communication between devices.
- **No code**. Check pairing and overlay permission on the TV. A phone needs a network-started code. Up to 16 clients share the limit.
- **No answer**. Dismissal and timeout have no selected button. A 404 on a previously accepted request means its result is unavailable.
- **No sound**. Check the TV’s audio output, voice and volume. Avoid resending automatically if a reply times out.
- **Camera search finds nothing**. Many cameras ship with ONVIF turned off. Turn it on in the camera’s own app, or enter its address. Guest Wi-Fi and separate camera networks block the search.
- **No iPhone alerts**. Check the note under the switch on the TV. On the iPhone, open **Settings → Bluetooth**, choose the info button beside the TV and turn on **Share System Notifications**. Then allow the app in Herald.
- **No cameras**. Check the phone’s permission, add a camera on this TV and refresh its list. An administrator can remove or replace an invalid source.

## Google Home, Apple Home & local camera bridges

See [Google Home, Apple Home, and local cameras](GOOGLE_APPLE_HOME.md) for routing Google Home (Android Notification Listener) and Apple Home (iOS Shortcuts) alerts to Herald TV Categories, plus `go2rtc` WHEP, Scrypted RTSP, MJPEG, and snapshot camera setups.
