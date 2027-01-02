# Herald TV Companion

Send a message, share a photo or show a camera on your TV. Your phone connects directly to Herald at home, with optional [Herald Anywhere](ANYWHERE.md) when you are away. Home Assistant is optional.

[Get the iPhone or iPad app](https://apps.apple.com/app/id6847168187) · [Get the Android phone app](https://play.google.com/store/apps/details?id=co.tbrkr.herald.companion)

On Android TV or Google TV, install [Herald for TV](https://play.google.com/store/apps/details?id=co.tbrkr.herald). [Set up another TV](SETUP.md) or try **Sample Mode** without a TV. When pairing, connect your phone and TV to the same network.

## Pair a phone

1. Open Herald on the TV. On Android TV, Google TV or [Fire TV](SETUP.md#first-run-setup-and-overlay-permission), allow overlays and open **Pairing & clients → Connect a phone**. On [Samsung Tizen](SETUP.md#samsung-tizen) or [LG webOS](SETUP.md#lg-webos) (both in Preview), leave Herald open.
2. On your phone, open **TVs** and select the TV. If it’s missing, choose **Add TV** and enter the TV’s IP address and port (usually `7979`).
3. Choose **Sender** for messages, replies and announcements. **Household** also lets you show shared cameras and send Looks for review. Reserve **Manager** for the owner’s phone. It can change TV settings and manage paired devices.
4. Check that the four fingerprint groups and the role match on both screens. Stop if they differ or the TV says **Full access**. Scan the QR code if offered or enter the six digits within two minutes.
5. Send “Dinner’s ready” with **On my way** as a reply. Select it with your remote and check the answer on your phone.

<details>
<summary>Code missing, expired or rejected?</summary>

Start pairing on your phone. **Pair an app or script** creates a full-access code for Home Assistant or scripts. Wait for any existing code to expire. The TV may show only digits if it has no IPv4 address. After five incorrect attempts, wait one minute before trying again.

If the TV has a new address, open it under **TVs** and choose **Change address**. The app saves the address only if the same TV answers there. If the certificate changes, check the TV and pair again. If you lose your phone, remove it from **Pairing & clients** on each TV.

</details>

<details>
<summary>Which TV versions work with Companion?</summary>

Basic pairing on Android TV, Google TV and Fire TV needs Herald `0.9.0` or later. For the latest controls, use `0.15.6` on those devices, `0.6.8` on Samsung Tizen (Preview) or the `0.5.6` Overlay package on LG webOS (Preview).

All three versions support photos, voice notes and shared cameras. Bluetooth alerts from an iPhone require Android 12 or later with Bluetooth LE advertising.

</details>

### TV and mobile access

- **Free** covers one TV, delivery status and the current reply.
- **TV Pro** lets a Manager switch viewing modes, saved Quick Controls panels and camera tours on the TV.
- **Herald Complete** adds the reply inbox, multi-TV sending, [fuller phone alerts](#forward-phone-alerts) and advanced mobile editing. One plan covers everyone at home: every phone you pair with a TV that has your plan gets Herald Complete. Your role still controls what you can do on each TV.
- **[Herald Anywhere](ANYWHERE.md)** is optional and included with the monthly and yearly plan while the plan is active (not with Lifetime, Supporter or TV Pro). It lets phones paired to a covered Android TV, Google TV or Fire TV send sealed text messages and get replies while away, without a VPN.

TV Pro purchases before January 1, 2027 (00:00 UTC) include Complete. Otherwise, get it as a subscription or a one-time Lifetime purchase in the phone app. Pair the eligible TV or restore the purchase through the store where you bought it. Check your recipients before sending a saved draft.

[Send from away](#send-from-away-and-check-replies) · [Herald Anywhere](ANYWHERE.md) · [TV shortcuts](#switch-modes-panels-and-camera-tours) · [Share a camera](#share-a-camera-on-the-tv) · [Phone alerts](#forward-phone-alerts) · [Phone permissions](#what-a-phone-can-do) · [Troubleshooting](#troubleshooting) · [API](#local-api)

## Send from away and check replies

### Option 1: Private VPN (Free)

1. Pair at home. **Sender** is enough for messages and replies. Leave the receiver online.
2. Connect the phone to your private network. For Tailscale on both devices, use the TV’s Tailscale IPv4 address. With a subnet router or a home VPN, use the TV’s reachable private LAN IPv4 address. Allow your phone to reach that TV’s HTTPS port, usually 7979. A VPN used only for internet browsing won’t provide a route home. Never forward this port to the internet.
3. In **TVs**, open the paired TV’s **Private VPN** settings (**Details & connection** on Android, under **Private VPN address**). Enter that numeric address and port. Enable **Allow cellular for this address** only if you want to use mobile data. Choose **Test and save**. The phone checks the pinned certificate, TV identity and pairing role. Remove the private address here to stop trying it.
4. Try a question with a reply button while away. Keep the app open. The phone tries the home address first when available. A changed certificate stops the request. If the outcome is uncertain, check the TV before sending again.

This address applies to the whole pairing, including Manager controls and phone automations. Herald does not install a VPN (Android requires an active VPN for the alternate address; iOS uses system routing).

Without Herald Anywhere, **Send** tracks delivery while the app is open (**Shown** means the TV put the card on the screen, not that someone saw it; checks pause in the background, with no push or offline queue).

### Option 2: Herald Anywhere

**[Herald Anywhere](ANYWHERE.md)** is an optional service for sending text cards and getting replies while away, with no VPN and no account. Nothing leaves your home network unless you turn it on, and then messages and replies travel sealed so our server cannot read them. It is included with the monthly and yearly plan while the plan is active, and works on Android TV, Google TV, Fire TV, Samsung and LG (both in Preview).

Turn it on once at home with your existing pairing: a phone with an active monthly or yearly plan hands over a pass, a **Manager** enables Herald Anywhere for that TV, and each paired phone turns it on for itself. At home, your phone still talks straight to the TV. Away from home, replies arrive as notifications even when the app is closed.

- **Waiting** means the TV has the message and it is not on the screen yet (for example, the screen is off or a viewing mode is holding cards back).
- **Shown** means the TV put the card on the screen, not that someone saw it.
- **Expired** means the waiting time ran out before the card was put on the screen.
- **Not confirmed** means the TV never confirmed the message. That does not guarantee the card was not shown, so check before sending again.

**Limits:**

- **Message:** text cards only (up to 2 KB before sealing, 4 KB sealed). Photos, cameras, voice notes, announcements and TV controls stay at home or over your private VPN.
- **Waiting:** up to 20 messages per TV and 10 per phone on the server, and up to 20 cards waiting on the TV for its screen. Waiting time is 4 hours by default, up to 24 hours.
- **Answers:** the newest answer per message is kept until 1 day after the message ends or last changes.
- **Sending and devices:** up to 30 messages an hour and 200 a day per phone, 500 a day per TV; up to 5 TVs per plan and 8 phones per TV.

[Full Herald Anywhere guide](ANYWHERE.md) · [Privacy details](PRIVACY.md#herald-anywhere)

**How many answers can I offer?** New Free TVs accept two; TVs updated in place from Original Free, or with Pro or Complete, accept four. Multi-TV sends use the smallest limit among selected TVs (**Everyone** collects each TV’s answer; **First answer** keeps the first reply observed and clears the rest).

Free includes private addresses, delivery status and the current reply. **Reply inbox** (Herald Complete) optionally keeps up to 20 answers per TV on-device (off by default; hidden and paused if Complete ends, and erased when you turn saving off or forget the TV).

Prefer to send through the Home Assistant app? [Set up Message my TV](HOME_ASSISTANT.md#message-my-tv). Those messages use Home Assistant’s own permissions and phone notifications.

## Use the phone as a remote

Pair as **Manager**, open the TV under **TVs** and choose **Remote & Apps**. You see what is playing and the TV’s apps for free. The buttons for play, pause, volume and opening an app need Pro on the TV and Herald Complete on the phone. [What works on each TV](API.md#tv-state-and-control)

**Start TV timer** (Herald Complete) shows a countdown in the corner of the TV.

## Switch modes, panels and camera tours

Pair as **Manager** with **TV Pro** on the TV you want to control. In **TVs**, open **Manage TV** on Android or **Manage TV settings** on iPhone and iPad. If you see **TV shortcuts** next to the TV, it opens the same controls in one tap. The in-app picker works with TV Pro alone.

Use Herald 0.11.0 or later on Android TV or Fire TV, 0.4.0 on Samsung or 0.2.0 on LG. Each TV reports support for modes (`viewing_v1`), panels (`panels_v1`) and tours (`tours_v1`) separately. If an option is missing, update both apps and refresh the TV.

- **Viewing mode** works without Home Assistant. Choose Cinema, Gaming, Night, Guest, Normal or the TV’s automatic rules. To leave Guest, confirm **Exit Guest and return to Normal** in the app. An automation can’t take the TV out of Guest.
- **Quick Controls** changes which panel appears on the TV. Pick a [saved panel](QUICK_CONTROLS.md#saved-panels) directly to leave the mode alone. Panels need the Herald integration for Home Assistant 0.11.0 or later. Use Home Assistant for individual lights and switches.
- **Camera tours** also work without Home Assistant. Start, pause, resume, step back or forward, stop or try a silent 12-second test. Choose a tour saved on the TV. Manage tours started by Home Assistant there.

The previous panel stays active until Home Assistant responds. If a choice changed, or you don’t get confirmation within ten seconds, refresh before trying again. If TV Pro ends, you can still exit Guest, return to Normal and step through or stop a manual tour. Restoring access never starts a tour.

### Movie Night

Save a **Movie** panel in Home Assistant under **Configure → Saved panels** for this TV. Under **Link viewing modes**, assign it to **Cinema**. Now choose Cinema in Herald. Home Assistant brings up Movie automatically. Without Home Assistant, you can still use Cinema on its own.

### Save a TV action

Requires Companion 1.1.0 or later. With **Herald Complete** on your phone, tap **Save shortcut** beside Cinema and pick a public label like “Movie Night” (or keep the generic title). Saving makes no change on the TV. Save up to 24 shortcuts per phone, each bound to one TV and action.

- **Widgets** on iOS 17+ and Android 8+ can use a saved shortcut. Add the TV action widget and choose Movie Night.
- **iPhone and iPad** have three new Shortcuts actions. Try **Set Viewing Mode**, **Select TV Panel** or **Control Camera Tour**. Choose the matching TV and saved action. Name the shortcut to use it with Siri or assign it to the Action button. On iOS 18+, add **Run TV action** to Control Center. **Open TV shortcuts** opens setup.
- **Android** has an experimental plug-in for Tasker and compatible apps. Pick **Herald TV action** and approve a saved shortcut, fixed message, announcement or saved camera. Messages and announcements need Sender or higher. Cameras need Household or Manager. Real Tasker compatibility is still unverified.

Every new action widget, Siri action, Control Center action and Android automation needs **Complete**. The TV still checks its own access and your role. Existing Siri actions and launcher widgets keep their current access.

After the first unlock, an approved action can run unattended, including a camera tour. The system may open Herald, ask you to unlock or decline the request. On iOS versions before 27, action widgets and controls open Herald to run. Blocked actions never run later. If a response is lost, check the TV before trying again. If you re-pair or replace the target, set up the shortcut again.

### Share from iPhone or iPad

In **TVs**, open your TV and choose **Share sheet → Allow sharing to this TV**. Herald creates a separate Sender called **Herald Share**. If the TV shows a code, enter it in Herald.

In Photos, Safari or another app, choose **Share → Herald**. Review your text, web link or single photo, pick one TV and tap **Send**. Text and links are Free. Links appear as plain text. Photos need Complete and a TV that supports them. [Manage sharing and automation access](PRIVACY.md#phone-shortcuts-and-sharing).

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

## Forward phone alerts

Herald Companion can send alerts from chosen apps to one TV. Forwarding is off until you set it up. On Android, open **TVs → Phone alert forwarding**, allow Notification Access and add a rule for each app. On iPhone, a Shortcuts automation passes an alert to **Forward a Phone Notification**. [Google Home and Apple Home examples](GOOGLE_APPLE_HOME.md)

Each rule has a privacy mode:

- **Preset only** sends your own title and message, never the alert’s words. Use it on shared screens.
- **Title only** sends the alert’s title.
- **Title & message** also sends the message. With Herald Complete the TV shows all of it, and on Android a chat alert brings its latest messages with senders’ names. Without Complete the TV shows the title and the first 10 characters of the message.

With Herald Complete, an Android rule has two more switches. Both start off.

- **Include the alert’s picture** shows a doorbell or camera snapshot with **Title & message**. A TV that can’t show photos gets the text alone.
- **Show the alert’s buttons** offers up to three of the alert’s own buttons, such as **Mark as read**, on Android 12 or later. A new Free TV shows two. Press one with the remote and the phone presses it on the alert once. Buttons that need typing, unlocking the phone or a call are left out.

The phone checks every alert against your filters before it sends anything and skips sign-in codes. Everyone in the room can read what the TV shows. [What the phone sends](PRIVACY.md)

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
| Manager (`manager`) | Sending, shared cameras and theme lookup plus TV shortcuts, full TV settings, reading back the MQTT password and ntfy token (Android TV and Fire TV), camera URLs, categories, custom Looks/styles, camera search, iPhone alerts, paired client management, remote keys, HUD, status and Pro activation. |

The TV checks premium Looks and its normal display and audio rules. Phone buttons return an answer to the sending phone. They never trigger Home Assistant or MQTT button events. An existing administrator can see card activity and clear cards. Phone answers stay out of the general card detail endpoint. The TV keeps up to 64 recent card results, normally for ten minutes, in memory. A restart or heavy traffic can clear a result earlier.

Sender and Household access does not include general TV settings, playback controls, raw camera URLs, arbitrary web content or the public automation event stream. To change what a phone may do, pair it again with another role. The new pairing replaces the old one on the TV. See [privacy](PRIVACY.md#phones) for local storage.

A photo belongs to the phone that sent it. Other phones can’t use it on a card. The TV keeps the last four photos from each phone for ten minutes. They are also deleted when Herald restarts. Removing the phone deletes its photos within 30 seconds. A card already on screen keeps its picture until it closes.

## Send a Studio Look to a TV

1. In [Design Studio](https://herald.tbrkr.co/editor), choose a notification Look. Select **Apply or share → Copy design code**. Quick Controls still use Home Assistant to connect entities.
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

- `GET /v1/companion` describes the TV and what this phone may do:

  ```json
  {"ok":true,"id":"<TV UUID>","name":"Living room","role":"household","pro":false,"companion_pro":false,
   "reply_limit":2,"manager_v1":false,"images_v1":true,"announce_options_v1":true,"outputs":["speaker","tv"],
   "camera_discovery_v1":false,"ancs_v1":false,"look_resolve_v1":true,
   "cameras":[{"id":"porch","name":"Porch"}],"looks":[{"id":"glass","name":"Glass"}],
   "categories":[{"id":"doorbell","name":"Doorbell","look":"classic","builtin":true}]}
  ```

  | Field | Can be true for | Meaning |
  | --- | --- | --- |
  | `pro` | Every role | TV Pro is active on this TV |
  | `companion_pro` | Every role | The TV’s license also covers Pro in the phone app. Every license issued before January 1, 2027 (UTC) includes it. `GET /v1/license` and `GET /v1/status` report the same to Manager phones |
  | `images_v1` | Every role | The TV accepts [photos](#photos) |
  | `announce_options_v1` | Every role | The TV accepts [announcement audio options](#announcement-audio-options). `outputs` lists the sound outputs that work right now, from `tv` and `speaker`, and can be empty |
  | `look_resolve_v1` | Household, Manager, Admin | The TV looks up [theme codes](#theme-codes) |
  | `manager_v1`, `camera_discovery_v1`, `ancs_v1` | Manager, Admin | TV management, [camera search](#camera-discovery-and-probe) and [iPhone alerts](#iphone-alerts). These roles also get `viewing_v1`, `panels_v1` and `tours_v1` ([TV shortcuts](#tv-shortcuts-for-a-paired-manager)) |

  A Sender always gets an empty camera list, and in Guest it is empty for everyone. Older receivers omit every flag except `pro`.
- `POST /v1/companion/cards` accepts `{"id":"<key>","title":"Dinner","message":"Ready in five","category":"doorbell","look":"glass","duration":20,"buttons":[{"id":"coming","label":"On my way"}]}`. Only id is mandatory if camera is present. Otherwise send a nonblank title (max 80 UTF-16 units), a nonblank message (max 500) or an `image_key`. Optional `image_key` is a key from [`POST /v1/companion/images`](#photos); when `image_key` is present, optional boolean `expandable` defaults to `true` (see [Photos](#photos)). Optional `category` is an existing TV category id (applying its Look, icon, accent, stacking and default duration when `duration` is omitted). Optional `duration` is 3 through 120 integer seconds. Optional buttons are 1 to 4 distinct event choices with key id and nonblank label up to 24 UTF-16 units. A camera card uses camera set to a saved camera id, no buttons or `image_key`, and requires household or manager access. Optional `look` is the exact available Look id. The TV enforces Pro. No raw URL, HTML or action fields. Card, button, announcement and camera keys match `[a-z0-9_-]{1,32}`. Use a fresh lowercase UUID without hyphens per card or utterance. Repeat the same card key to update it. Success includes id and state. A skipped card did not display.
- `GET /v1/companion/cards/<key>` returns `{"ok":true,"id":"<key>","state":"ended","reason":"button","button":"coming"}`. Nullable reason and button. Optional boolean `shown` records whether the TV attached the card to its display. An absent field means unknown. This is never a read receipt. Match the returned card key to the request. Count an answer only for an ended card with reason `button` and a button ID submitted on that card. A DELETE with `found: false` means the card was already absent. Active states include showing, queued and waiting. Ended and skipped are terminal. Read only the current phone's own cards. Missing or expired results return 404. Keep polling bounded and foreground only. DELETE the same path to clear that card.
- `POST /v1/companion/announce` accepts `{"request_id":"<key>","text":"Dinner is ready"}` or `audio` (unwrapped base64 AAC/M4A with an `ftyp` header, up to 2,097,152 decoded bytes; supported uniformly across Android/Fire TV, Tizen 9.0/4.0 and webOS). Text is nonblank up to 500 UTF-16 units; never attach a URL. Response includes `job` (queue admission, not playback confirmation). Reuse `request_id` only when retrying the same utterance.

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

Invalid values return 400 (`bad <field>`). Viewing-mode `allow_audio`, Do Not Disturb (`dnd`) and `speaker_at_night` all apply: silenced non-urgent calls return 409 (`quiet`, `dnd`, or `quiet hours`), `urgent: true` bypasses default Cinema/Gaming/Night `quiet`, `dnd` and `speaker_at_night: urgent`, and Guest mode blocks all audio with 409 `privacy`. Choosing an unavailable output returns 409 `output not available`.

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

**Expand to fullscreen (`expandable`).** When `image_key` is present, optional boolean `expandable` defaults to `true` (pass `false` to disable; invalid type or missing `image_key` returns 400 `bad expandable`).
- **Buttons:** With 0 user buttons, the TV attaches **Expand** (`mdi:fullscreen`) and **Dismiss**. With 1–4 reply buttons, it appends **Expand** at the end using the first free ID from `expand`, `_herald_expand`, `_herald_expand_1`..`_4`.
- **Free reply count & Cinema:** Free-tier limits count only `"event"` reply buttons (so 2 replies + auto-Expand pass on New Free). Passive photo cards (only local Expand/Dismiss) stay holdable during Cinema playback.
- **Fullscreen & Back-to-minimize:** **Expand** opens fullscreen (`1920×1080`, black backdrop, uncropped aspect-preserving fit, bottom caption scrim) even over active viewing-mode safe zones; switching to another viewing mode clears that override. On an expanded compact Companion photo, the first **Back** minimizes and the second dismisses (other cards keep existing Back dismissal).
- **Natural aspect rendering across all TVs:** Android/Fire TV, Tizen 9.0, Tizen 4.0 and webOS size compact photos proportionally up to half screen height (`540 px` at 1080p), omit placeholder headers on photo-only cards, and (on webOS) normalize strip Looks (**Banner**, **On Air**) so photos expand cleanly.

| Response | Cause |
| --- | --- |
| 400 `empty body` | No bytes. |
| 400 `bad image` | Another file type, or a picture the TV can’t decode. |
| 400 `bad expandable` | `expandable` is not a boolean, or was sent without `image_key` (including on a camera card). |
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
- `GET /v1/companion/secrets`: returns `{"ok":true,"mqtt_password":"...","ntfy_token":"..."}` on demand; keep in screen memory only, masked by default, never cache to disk or log. Samsung and LG TVs never return the values. They answer `mqtt_password_set` and `ntfy_token_set`, and a phone can only replace or clear them.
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
