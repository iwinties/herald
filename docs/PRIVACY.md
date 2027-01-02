# Herald privacy policy

Herald shows cards and plays announcements on your TV. You can use it without an account. Herald has no ads or third-party trackers, and Herald never receives your notifications unless you turn on [Herald Anywhere](#herald-anywhere), and then only sealed. The iOS and Android companion apps contain zero usage analytics. The TV apps and the Home Assistant integration offer an optional **Share anonymous usage statistics** setting that is **off by default**. A formatted web copy of this policy lives at [herald.tbrkr.co/privacy](https://herald.tbrkr.co/privacy). Herald is made by [Tiebreaker Labs LLC](https://tbrkr.co), a small software company in Texas, USA.

## Herald Companion apps (iOS and Android)

Herald Companion talks directly to the TVs you pair over your local network or an optional private route using HTTPS pinned to each TV’s certificate. The companion apps have no accounts, tracking or analytics, and no cloud relay unless you turn on [Herald Anywhere](#herald-anywhere). They contact `herald.tbrkr.co` only to verify a [Google Play](#google-play-purchases) or [App Store](#apple-app-store-purchases) purchase, or to request a signed pass when you turn on Herald Anywhere. The iOS privacy manifest declares purchase history for license and subscription checks, and device ID for optional Herald Anywhere notifications. Shared theme codes are looked up by the paired TV on demand, not by the phone.

- **Local pairings & QR code camera:** Tokens and certificate pins are stored only in device-local iOS Keychain (never synced to iCloud or other-device backups) or Android Keystore (never backed up to cloud). Optional camera permission is used exclusively on-device to scan the pairing QR code displayed on your TV (which holds the TV’s local IPv4 address, port, certificate fingerprint prefix, requested role, and 6-digit code, expiring in two minutes). No camera video is recorded, stored, or uploaded.
- **Headless bootstrap and remote pairing invites:** Optional `--bootstrap` sideload pairing generates a one-time secret locally and sends only its SHA-256 hash, nonce and 10-minute expiry to an unpaired TV; it disables itself permanently once any client pairs. Delegated invites (`POST /v1/clients/invite`) stay as SHA-256 hashes in TV memory for 30–600 seconds with zero cloud relay.
- **Reply choices** stay in the draft until you send. The phone checks each selected TV’s reply limit over the paired connection without sending message content, photos or recipient lists.
- **Private connections and replies:** A saved private address and mobile data preference stay with the pairing (iOS share sheet uses local connections only). Checking the current answer is Free. Herald Complete adds the reply inbox, multi-TV sending and optional on-device saving (off by default, up to 20 answers and short previews per TV in the device-protected pairing store; hidden and paused if Complete ends, and erased when you turn saving off or forget the TV).
- **Messages, photos, timers, and voice notes:** Cards, timers and announcements travel only between your phone and the paired TV, keeping replies out of Home Assistant, MQTT and Studio. The one exception is optional [Herald Anywhere](#herald-anywhere): if you turn it on, text cards and their replies travel sealed through `anywhere.tbrkr.co` while you are away from home (photos, timers, cameras and voice notes never use it). Selected photos are downscaled and EXIF/GPS-stripped on-device before uploading over pinned HTTPS (up to four cached per phone for ten minutes, cleared on restart or phone removal). The microphone runs only while recording a voice note, and the phone deletes its copy once sent or discarded.
- **Cameras and Manager access:** *Household* phones see only camera names chosen by the TV owner, never URLs or video frames. *Manager* phones can edit TV settings, playback and timers; fetched TV secrets (MQTT password, ntfy token, camera URLs, exported Pro tokens) remain masked in screen memory only and clear on exit or backgrounding.
- **Optional phone alert forwarding & call pause:** Off by default. Android uses its standard Notification Listener (never Accessibility) with a default-deny app list and an opt-in call-pause rule on Manager TVs. iOS never reads notifications in the background; it only receives text passed by a Shortcuts automation you configure. Filters run on-device, sign-in codes and passwords are skipped, and no message history is retained. **Title & message** requires Herald Complete for full text (otherwise cut to 10 characters after on-device filtering). On Android, Complete also unlocks optional metadata-stripped alert pictures in memory and alert action buttons (bounded 1 s status checks for the card duration plus 30 s).

### Phone shortcuts and sharing

**Saved TV actions.** Shortcuts stay on this phone. Choose a public label you’re comfortable showing on a locked screen. The system can cache it briefly. Launcher widgets open the app. An action widget or automation can change the TV or start a camera tour while the phone is locked. In TVs, delete the shortcut under Saved TV shortcuts on iOS or Manage saved actions on Android. Remove its widget and any linked automations too.

**Android automation access.** Each approval lets an automation run one action on one TV. An app with a copy of the exported task could run that action from this phone. Revoke it under TVs → Manage automation access before sharing a task. You can revoke all approvals there even if Complete expires.

**iPhone and iPad sharing.** The share sheet gets its own Sender access on each TV you allow. It uses the local network. It can’t read your main pairing, drafts or camera list. Review text, a web link or one photo, choose a TV and tap Send. Everyone watching can see it. Links appear as plain text. To stop sharing, choose Remove sharing access in that TV’s Share sheet settings. If the TV was offline, also remove Herald Share under Pairing & clients on the TV.

## Herald Anywhere

[Herald Anywhere](ANYWHERE.md) is optional and off by default. Nothing leaves your home network unless you turn Herald Anywhere on, and then text cards and replies travel sealed through `anywhere.tbrkr.co`. It is included with the monthly and yearly plan while the plan is active, and works on Android TV, Google TV, Fire TV, Samsung and LG (both in Preview).

Each paired phone and TV create a shared encryption key at home over their existing pinned HTTPS connection. That key stays on that phone and that TV, outside device backups and exports. Messages and answers are sealed with AES-256-GCM and padded to 256-byte steps. Turning Herald Anywhere off and on creates new keys. If someone recorded sealed messages and later got the key from the phone or TV, they could open them.

- **What the server keeps:** a random ID for the TV (its box) and each joined phone (its link), with one-way hashes of their access secrets. Each joined phone’s push target (an Apple push token on iPhone or iPad, or a Firebase Installation ID on Android). Sealed messages waiting for the TV, for at most 24 hours, and one row per message or cancel holding the newest sealed answer until 1 day after the message ends or last changes. A one-way hash of the plan, its paid date, and a sealed renewal ticket that only `herald.tbrkr.co` can open to check with Apple or Google whether the subscription is still active. Daily aggregate counts (TVs online, messages sent, acknowledged, unconfirmed, and push failures by reason).
- **What passes through:** network (IP) addresses while a TV or phone is connected, times, padded sizes, which cancel targets which message ID, and whether a sealed answer needs a push notification. No ID, secret, pass, ticket, push target or sealed text is placed in URLs or server logs.
- **What the server never has:** message text, button labels, replies, card states, TV or phone names, pairing roles, encryption keys, photos, camera feeds or voice notes.
- **Who processes it:** **Cloudflare** hosts `anywhere.tbrkr.co` and `herald.tbrkr.co` (Workers and SQLite Durable Objects). **Apple** (Apple Push Notification service and App Store subscription status checks) or **Google** (Firebase Cloud Messaging and Google Play subscription checks) delivers phone notifications and checks whether a subscription is still active. Apple and Google see that Herald sent a notification, when, the sealed bytes and a generic fallback phrase, never the opened answer. On Android, Firebase starts only when you turn Herald Anywhere on. On the App Store, the app declares Purchase History and Device ID (app functionality, linked to the device, not used for tracking). On Google Play, it declares Device or other IDs (collected, optional, not shared).
- **Deletion:** turning Herald Anywhere off deletes the keys on the TV, and deletes the TV’s box from the service as soon as the TV can reach it. Leaving from a phone or removing a phone on the TV deletes that phone’s link, rows and push target (leaving your last TV removes the phone’s push registration too). If a TV never comes back online, its box is deleted from the service 30 days after the plan ended or after 90 days without the TV. Deleted data ages out of [Cloudflare’s SQLite recovery copies](https://developers.cloudflare.com/durable-objects/api/sqlite-storage-api/) within 30 days more. Those copies are not accessible to Herald and hold only what the server held (IDs, push targets and sealed messages).

## Design Studio and the theme gallery

**TV API.** The [standalone request editor](STANDALONE.md#design-a-tv-request) keeps its drafts in this tab. TV API drafts, exports and original pattern images from that workspace stay out of private Studio examples, even when sharing is enabled in another mode. General usage counts can still apply. The TV API editor does not connect to a TV or broker. Add real camera addresses and credentials only in your own client.

**TV recipes.** [Cinema starter, Quick Controls, Three-camera watch, Remote Studio, Follow motion, Live Looks and I’ll get it](STUDIO_RECIPES.md) build examples in this browser tab. The builders use sample pictures. The website measures page visits. The simulations don’t connect to your home or submit your edits. The compatibility checker uses your selections locally. The gallery builds its sample YAML in this tab and keeps your TV entity name out of requests. Copied or downloaded YAML can include private entity names. Check it before sharing.

**Editing.** Design Studio creates previews, full design codes and QR links in your browser. Reloading closes the draft. If you start a purchase in Studio, the draft stays in this browser until you return from checkout, for up to 24 hours. A later visit to Studio deletes an expired draft. If you choose a language, that choice is saved in this browser only. Anyone with the full link can read the design and labels in its URL fragment. You can paste a full design code into Home Assistant without an online lookup.

**Pattern images.** Studio turns a drawing or crop into a 24 × 24 tile with four shades. Design codes, themes, YAML and the TV use the tile. With [private examples](#private-studio-examples) on, applying an image also shares the original picture with the maintainer, including everything outside the crop. Choose **Keep local** first to prevent this.

**Font previews.** Studio loads its own font samples. It never sends your sample text to a font provider. A full design code or shared theme includes the font names you chose. Previewing a Google Font on the TV can trigger the usual font download from Google.

**Opening a theme.** The gallery fetches listed themes. Entering a short theme code on the website or in Home Assistant sends the code to `herald.tbrkr.co`. When you enter one in a paired phone app, [the TV looks it up](#phones). The service sees your network address.

**Applying a design.** Studio and the gallery never ask for a license key or read your Pro status. When you confirm an import, Home Assistant checks the paired TV locally. The entity choices and actions you assign inside Home Assistant stay there. To track the one free import, it stores local hashes of the target, design and selections, plus the adjustment deadline. Older installations can retain two records so both existing designs keep their adjustment periods. Choosing a built-in Look on your TV needs no gallery access.

**Sharing.** Home Assistant uploads a copy of the design name, visual settings and control labels. Leave out private details. Listing a theme publicly is optional. Anyone with the short code can read the copy until you remove it.

- When you choose to share or remove a theme, Home Assistant sends the signed household license directly to Herald’s service in an HTTPS authorization header. The service verifies the signature and checks ownership using a hash of the signed license ID.
- The gallery doesn’t store the signed license. Normal imports never send it to the gallery.
- To withdraw a theme, use **Configure → Design Studio → Remove a theme** in Home Assistant with the same household license. Copies already saved or imported elsewhere remain.

**HA YAML.** Studio builds Home Assistant examples in your browser using a sample picture. It never connects to your Home Assistant or TV. The text, entities, action targets and framing stay out of design links and shared themes. Clipboard copies and downloaded YAML include your entries. Check those before sharing a file.

### Private Studio examples

When this feature is available, the Look, Quick Controls and HA YAML editors share examples with Herald’s maintainer by default. Choose **Keep local** before editing to stop sharing from this browser. You’ll find it in the pattern dialog and at the bottom of the page. **Share examples** turns it back on. The browser remembers only the off setting. Studio skips examples when offline, embedded or using Do Not Track or Global Privacy Control.

After four seconds without another edit, Studio can send an example even if you never export anything. It can also send one when you copy a design or YAML, or download YAML. Examples help the maintainer reproduce layout issues and see which features people use together.

- The maintainer can see design names, control labels, visual settings and the finished pattern tile. HA YAML examples can include the text, entity IDs, camera names, framing, action targets, button IDs and spoken replies you entered. The maintainer can view the preview and regenerate the YAML. Studio has no access to the rest of your Home Assistant setup.
- Applying a pattern from a picture can save the full-resolution, uncropped image for private review. The maintainer can view and download it. The editor removes the file name and embedded metadata such as GPS coordinates. It keeps the orientation separately so the preview and downloaded picture can display upright. Anything visible in the picture itself remains visible. Canceling or trying a picture without applying it does not send it.
- Font choices in examples are limited to built-in or catalog fonts. Studio replaces other names with `sans` before sending. Individual weights and sizes can appear in examples.
- Leave out passwords, access tokens, camera URLs and other sensitive details. Studio substitutes sample values when it recognizes likely secrets or addresses. This check can miss private information. The service uses a temporary network address hash for rate limiting.
- Private examples and pictures expire from the maintainer’s view after 30 days. The service schedules deletion at expiry. [Cloudflare’s recovery system](https://developers.cloudflare.com/durable-objects/api/sqlite-storage-api/) can retain earlier copies for up to 30 more days after deletion. The reader has no access to those copies. Turning sharing off stops new examples. Earlier examples expire on their own. A picture used in several examples expires on its original schedule. The service can’t erase a copy someone downloaded.

The maintainer can also preview the layouts of active public and unlisted themes. Shared themes follow the removal rules above. The 30-day review window applies to draft and export examples.

### What the site counts

The website keeps daily totals for 180 days without cookies. It counts Studio and gallery visits, edits by design type, built-in Looks customized, Pro features enabled, gradient edits, conversions to Free settings, transfer previews, successful clipboard copies and Pro link clicks. It also counts HA YAML opens, edits, output previews, copies, download clicks and previews of larger or per-camera button layouts. The pricing link can credit Studio for a checkout. A link may carry a fixed campaign label such as `github`.

These counters send no draft text, colors, theme codes, license keys, device IDs or selected entities. The service uses network addresses to limit requests. Browser activity can’t confirm a TV installation or a successful import.

The gallery counts previews, copies and Studio opens for each theme. Public totals cover listed themes only. Gallery statistics include no installation IDs or import receipts.

### Optional import reports

The checkbox in Home Assistant **starts off for every import**. If you select it, Home Assistant can send one result to `herald.tbrkr.co` for this attempt. That includes a validation failure before review.

- The only possible values are `saved`, `restricted` and `failed`. The request includes no design, code, entity, account, license or installation identifier.
- The service sees your network address. It temporarily uses a hash that changes hourly to limit requests.
- Daily totals expire after 180 days. The service keeps these reports separate from browser events and orders.

Home Assistant keeps the last 20 connection failures, recoveries and receiver restarts in memory for each TV. Downloaded diagnostics can include this history, the last reported Android screen state, elapsed times, access status and whether an app or media session was available. This troubleshooting summary leaves out app names and media titles. It stays local unless you share the download.

**LG camera tests.** The TV keeps up to five recent playback attempts in memory. Diagnostics can include picture dimensions, frame counts, delays and when motion slowed down. These measurements contain no camera names, URLs or pictures. Choosing **Use this setting** stores the camera’s registry ID and playback preference in Home Assistant for this TV. You can [forget a saved setting](HOME_ASSISTANT.md#camera-playback-on-lg-webos) at any time.

**Button feedback.** For a button that keeps the card open, the TV can send a random, single-use receipt to paired clients. Home Assistant can send it back to the same TV within 15 seconds to show a confirmation. It identifies one press. The receipt and your action stay off the Herald website. Your Home Assistant event listeners and automation traces can retain event details beyond those 15 seconds.

## Shared doorbell replies

With **One reply across TVs** enabled, Home Assistant keeps the current visit in memory for up to 90 seconds and a pending press for up to 15 seconds. It uses a random value for each delivery. Your other selected TVs can display the answering TV’s Home Assistant area. If it has no area, they show “Another TV”. This coordination runs over your paired local connections. It sends no room names or replies to Herald’s website. If you also choose phones, Home Assistant sends them the title, your message and the replies through its own notification service, and a second notification with who answered. These can appear on a lock screen. The camera picture comes from your Home Assistant. Your TVs show the name of the Home Assistant user who answered. As with other automations, your own Home Assistant traces may contain service inputs. Any speaker, script or cloud service you choose has its own data handling.

## Phones

The optional [Message my TV blueprint](HOME_ASSISTANT.md#message-my-tv) sends a separate Home Assistant card. Its draft, activity and reply can be visible in Home Assistant and history. The selected answer travels through your configured mobile notification service and may appear on a lock screen. The blueprint has no access to private Companion replies.

What the phone apps store and send is described under [Herald Companion apps](#herald-companion-apps-ios-and-android). On the TV:

- **Messages and answers.** The TV holds up to 64 recent card details in memory for up to ten minutes after they close. A restart clears them. Herald does not forward phone answers to Home Assistant, MQTT or Studio.
- **Announcements.** The TV keeps a voice note only until it has played. A configured speech engine may have its own network policy.
- **Photos.** The last four from each phone stay in a private cache for ten minutes. A restart deletes them, and removing the phone deletes them within 30 seconds. A photo works only on cards from the phone that sent it and stays out of settings backups.
- **Pairings.** The TV stores a digest of each phone’s credential with its role. Remove a phone under **Pairing & clients**. Cards and audio it already sent may finish. Anyone who can see the TV can read a pairing QR code, like the digits.
- **Shared cameras.** The TV saves the source URLs, including any embedded credentials, in its private storage, outside ordinary settings exports. Remove a camera under **Pairing & clients → Shared cameras**.

Everyone in the room can see and hear what you send. [Set up Companion](COMPANION.md)

A phone with Household access can send the design code you paste to its selected TV for review. The code contains a Look name and visual settings. It can include a pattern. The phone never needs a TV administrator key or Pro key. On the TV, an unapproved request expires after two minutes or when the receiver restarts. A saved Look appears in TV settings and backups. This TV keeps its standalone free import time and Look ID privately, including after the Look is deleted. Home Assistant tracks its own allowance. Samsung shares the phone and direct API import record. LG keeps separate records. An unused storage slot doesn’t grant an import.

A phone with Household or Manager access can also ask the TV to look up a short theme code. This is optional. The TV contacts `herald.tbrkr.co` only when someone enters a code on the phone. It sends the theme code and the app name `Herald`, with no device ID, TV name, license, phone details or cookies. As with any internet request, the service sees your network address. The TV returns the theme to the phone and doesn’t store it.

### Camera search

When a Manager phone searches for cameras, the TV sends a multicast question on your local network and contacts devices that answer. It also checks servers where your saved cameras already are. Other devices on the network can see that question. The TV contacts private addresses only and never follows a redirect to another one.

A camera user name or password you enter goes from the phone to the TV over the paired HTTPS connection, then to the address you chose. Many cameras only support unencrypted HTTP, so the sign-in to the camera may not be encrypted on your network. Herald prefers a hashed sign-in where the camera offers one. It keeps the password only if you save the stream, and it logs no address, user name or password.

### iPhone alerts over Bluetooth

This feature is off by default and uses no Bluetooth until you turn it on. While it’s on, the TV advertises over Bluetooth, and nearby devices can see its Bluetooth name. An iPhone sends its alerts only after you pair it and allow notifications for the TV in iOS.

The iPhone then sends Herald the app ID, title, subtitle and up to 240 bytes of text for each new alert. Herald checks them in memory on the TV, shows the ones you allowed and discards the rest. It never writes alert text to storage or logs, and never sends it to Home Assistant, MQTT, ntfy, the phone app or Herald’s servers. Paired full-access clients can see that a card appeared, its ID and category, like any other card. Everyone in the room can read a card on the screen.

Herald tries to skip sign-in codes and alerts from password apps. It can’t recognize every code, so allow only the apps you want on a TV. A list of up to 20 recent app IDs, with a count, category and time, stays in memory for Manager phones and clears when you turn the feature off or restart Herald. Your choices, including app IDs, are part of TV settings and backups.

On Android 12 or later, Herald asks for **Nearby devices** when you turn this on. You can revoke it in Android Settings. Remove the pairing in the Bluetooth settings of both devices.

## What others on the network can see

While Herald is receiving, devices on your network can discover the service and port. Even before pairing, anyone who can reach `GET /v1/info` over HTTPS can read the TV’s name, identifier, model, version, pairing availability and public certificate fingerprints. They can also read `busy`, which says whether Herald itself is showing a card, camera, HUD or pairing code or playing a sound, so updates can wait. It never says what is shown, whether the TV is on or whether another app is playing. This request needs no code or token.

Compare the certificate fingerprint on the TV before pairing a client. The native API uses HTTPS. Full-access clients can send cards and announcements, read status and settings, and receive events such as button presses. On every platform, five wrong pairing codes or secrets start a 60-second lockout.

| TV | What Herald can use on the TV | What it never does |
|---|---|---|
| **Android TV and Google TV** | Overlay permission. Optional Accessibility, Usage Access and Notification Access on the Remote shortcut edition or the add-on, as described below. Google Play billing on the Play edition. | No `QUERY_ALL_PACKAGES`, no `REQUEST_INSTALL_PACKAGES`, no screen reading, no notification text. |
| **Amazon Fire TV** | The same as Android TV. Overlay access and Accessibility are granted over local ADB when the TV has no settings screen for them. | No Amazon In-App Purchasing and no Amazon account data. |
| **Samsung Tizen** | Local storage for its identity, settings, client token hashes, caches and the free Look import receipt. Samsung TV control for the app list and launch where the TV allows it. What an app says it is playing (title, artist, series, season and episode) and the volume. Full-access clients can read these, and there is no separate switch. | No Android permissions, no Apple Bluetooth (ANCS) alerts, no contact with Samsung servers. The installer, not the TV, holds your Samsung certificate. |
| **LG webOS** | A local Node.js service with the same stored data. TV control where the TV’s permissions allow it, and remote keys only on rooted TVs. What an app says it is playing (title and artist) and the volume. Full-access clients can read these, and there is no separate switch. Guest mode hides the title and artist. | No Android permissions and no Apple Bluetooth (ANCS) alerts. Developer Mode renewal runs in the installer, not on the TV. |

Samsung and LG TVs keep a small receipt for a free API import (`_look_import`, the Look ID, first save time and a style hash) in their settings, including after the Look is deleted. The 24-hour edit window starts at the first successful save. Local copies of Free Looks use storage without spending an import.

### TV apps and media

Full-access clients can list apps the TV can launch. Herald uses targeted Android `<queries>` intent filters and never requests `QUERY_ALL_PACKAGES`. With Pro, clients can open apps and deep links or send media and volume commands.

The Remote shortcut edition offers three optional permissions. Standard and Google Play omit them.

- **Usage Access** (`GET_USAGE_STATS`) lets Herald read the current app’s package and label while the screen is on and share them with full-access clients.
- **Notification Access** lets Herald use Android’s `MediaSessionManager` to report active `MediaSession` details and compressed artwork to paired clients. The TV app uses this permission only for media sessions. It never reads, stores or sends personal notification text.
- **Watch Next** (`READ_TV_LISTINGS`) is off until you grant it with ADB. Herald then reads the TV’s Watch Next list, at most every 30 seconds while the screen is on, and keeps only rows from the last 24 hours in memory. For the app on screen it shares the title, series, season, episode, length, position and picture address with full-access clients. Nothing goes anywhere else. To turn it off, run `adb shell pm revoke co.tbrkr.herald android.permission.READ_TV_LISTINGS`.

### Servers you choose

Herald sends other data only to paired clients and the Home Assistant, MQTT, ntfy, media and dashboard servers you configure, with the optional Herald Anywhere, Studio, font, update and activation services described here.

- An MQTT broker can receive identifiers, state and events, including remote button events (`remote.key`). You can use MQTT with or without TLS.
- An ntfy server receives the requested topic names and any access token you set. Private addresses can use HTTP.
- Servers for images, audio, video and dashboard cards see the TV’s requests and connection. This includes `web` URLs, on any site you choose, and everything those pages load in the TV’s web engine. Media and web URLs may use unencrypted HTTP.
- The optional TvOverlay input uses plain HTTP and a sender allowlist. Allowed senders can read this TV’s name, ID, Herald version, screen state and [a few display settings](COMPAT.md#status).

Servers may be outside your network. Their operators control access and retention.

If you choose a Google Font (`google:<Family>`) for a clock, card, chip or Look, the TV downloads it once over HTTPS from `fonts.googleapis.com` and `fonts.gstatic.com` and keeps it. Google receives the TV’s address and the requested font under [Google’s privacy policy](https://policies.google.com/privacy). Built-in fonts and fonts already on the TV make no request.

### App updates

On a GitHub edition, opening **About → Update Herald** makes no network request. Choosing **Check for update** sends one HTTPS `GET` request to `https://herald.tbrkr.co/v1/latest` for the latest GitHub release version. It sends no device ID, token or cookies.

Scanning the QR code or opening `herald.tbrkr.co/dl/standard`, `herald.tbrkr.co/dl/remote-shortcut`, or `herald.tbrkr.co/dl/remote-keys` redirects your browser or Downloader to the matching APK on `github.com/iwinties/herald/releases`. Downloader codes `7352769`, `9414112`, and `9247254` resolve through `go.aftvnews.com` (operated by AFTVnews under its privacy policy) before redirecting to those links.

On Android TV and Fire TV, **Configure → TV settings → TV app updates (ADB)** enables daily updates by default for new and existing authorized TVs. Home Assistant checks public release metadata at `api.github.com/repos/iwinties/herald/releases` after setup or restart and daily, including published prereleases. Temporary failures can trigger hourly retries. Clear **Keep Herald updated daily, including prereleases** to stop automatic checks and installs for that TV.

For automatic and manual installs, Home Assistant downloads the signed APK and `.sha256` from `github.com/iwinties/herald/releases`, verifies them and updates the TV over local ADB (classic TCP or Android 11+ Wireless debugging over TLS 1.3). GitHub receives the requesting host’s public IP address and requested release or file. Herald sends no TV identifier, local address, pairing token or ADB key to GitHub. In Wireless debugging mode, the 6-digit pairing code is used once in memory and never stored; Home Assistant saves only the paired TV’s local Wireless debugging identifier (for mDNS matching) and any manual port you enter, and omits them from diagnostics. The per-TV preference, status and next check stay in Home Assistant.

## Herald Pro on the website

1. Choose **Herald Pro → Activate by phone**, **Buy Herald Pro** or **Buy Supporter Edition** on the TV, or **Activate by phone** on a Pro reminder. Herald sends the TV’s random local `device_id` to `https://herald.tbrkr.co` to request a code. It lasts 10 minutes, extended to 15 minutes during checkout. Versions after 0.13.1 also send the type of TV app: Android TV, Fire TV, LG, or one of the two Samsung apps. The website uses it to count codes, checkouts and purchases by type. It stays with the code and its checkout record and does not go to Polar. Versions from 0.15.0 (Samsung 0.6.3, LG 0.5.1) also send the screen the request started from (the Pro page, a reminder or a locked feature) and get the Pro price with the activation code so the TV shows the same price as the website. Versions from 0.15.6 (Samsung 0.6.8, LG 0.5.6) get the Supporter price the same way. The request does not say which button was chosen.
2. While the screen is open, the TV normally checks every 3 seconds until activation, cancellation or expiry. Starting checkout includes the TV code and `device_id` in Polar’s checkout metadata so a verified payment reaches the right TV.
3. The TV saves a signed household license token and confirms completion to the service. It then verifies that token locally, without ongoing network checks, accounts or telemetry.

You can also enter a Polar license key in Home Assistant under **Herald settings → Herald Pro** or a paired TV’s **Configure → Herald Pro**. Home Assistant sends the key once to `https://herald.tbrkr.co` for the same signed offline token. Polar.sh processes payments and handles email-verified license lookup in the Polar Customer Portal.

After your TV confirms activation, you can optionally choose where you first heard about Herald. The website uses your existing saved purchase session to accept one answer or skip per order. There is no text field. For up to 30 days the order can record a fixed referral label from an incoming link, whether checkout used a TV code, whether a TV confirmed activation and your selection. Refunding or revoking the purchase removes these details from the report. The report contains only separate totals. No extra device identifier or tracking cookie is added. Your choice has no effect on payment, activation or license features.

### Optional anonymous usage statistics (TV receivers & Home Assistant, starting 0.11.4)

Starting in Herald 0.11.4 (LG webOS 0.2.4, Samsung Tizen 0.4.2) and matching Home Assistant integration releases, TV receivers and Home Assistant include a **Share anonymous usage statistics** toggle under Privacy/Settings. **It starts off by default** and never prompts repeatedly. Herald Companion for iOS and Android never sends usage statistics.

If you turn this setting on, the TV or Home Assistant occasionally sends a small fixed-vocabulary JSON message over HTTPS to `https://herald.tbrkr.co/v1/usage` with no cookies, no authorization header, and no persistent device or license identifier:

- **Milestones and activity rollups (deduplicated locally):** first setup completed, first real notification displayed (excluding test/demo cards), active once per ISO week, active once per calendar month, retained after 7 days, retained after 30 days, and app version updated.
- **Coarse device and tier categories (attached to setup and monthly rollups):** platform (`android_tv`, `fire_tv`, `webos`, `tizen_elm`, `tizen_nui`, or `home_assistant`), Herald version, edition (`standard`, `remote_shortcut`, `play`, `overlay`, `store`, `tizen_sideload`, or `integration`), Free/Pro tier, coarse OS major version (for example `android_14` or `webos_23`), allowlisted manufacturer or `other` (never exact TV model numbers), pairing mode (`none`, `ha`, `companion`, `both`, or `standalone`), coarse camera capability (`webrtc`, `rtsp`, `mjpeg`, or `none`), and from Home Assistant only, a bucketed TV count (`1`, `2`, `3`, or `4+`).
- **Aggregate monthly feature adoption:** allowlisted feature flags used at least once during the calendar month (such as camera alerts, multi-camera wall, spoken announcements, Quick Controls, remote keys, timers, phone alert forwarding, card replies, custom Looks, Companion pairing, viewing modes, camera tours, MQTT/ntfy, or Bluetooth alerts), counted at most once per installation per month.
- **What is never sent:** no device IDs, license keys, pairing tokens, notification text, camera names or URLs, Home Assistant entity IDs, room names, or per-notification events.
- **Rate limiting and retention:** `herald.tbrkr.co` uses an hourly-rotating SHA-256 hash of the requesting network address to enforce rate limits (discarded after 1 hour) and stores only daily aggregate totals for up to 180 days. Turn the toggle off anytime to stop reporting immediately and clear local feature flags.

### Website data and retention

The site keeps daily totals for visits, referrer domains, fixed referral labels from an incoming link, countries, downloads, App Store and Google Play link clicks and GitHub links on the activation page, update checks, pricing and button visibility, guide views and clicks on setup, download and blueprint import links, activation and checkout steps and purchases (also by type of TV app, by the screen the request started from and by the way of activating), refunds, and opt-in anonymous usage totals described above. Blueprint filters run in your browser. These counts use no cookies and store no IP addresses. All public pages, including activation, Design Studio and the privacy policy, use cookieless Cloudflare Web Analytics to measure page visits and performance. The beacon omits URL query strings and fragments. We do not pass it TV codes, checkout IDs, license keys, designs or survey answers. Herald Companion contains no analytics; optional TV and Home Assistant usage statistics start off by default.

Herald keeps temporary records to complete activation and prevent abuse. The service automatically removes expired records.

| Record | How long it lasts |
|---|---|
| Activation code | 10–15 minutes |
| IP and session request limits | 1 hour |
| Checkout matching and `herald_pro_checkout` recovery cookie | 24 hours |
| Duplicate order checks | 30 days |
| Order revocations | Up to 90 days |
| Optional saved browser session | 90 days |
| Daily site totals and optional anonymous usage totals | Up to 180 days |
| Companion sign-ups and feedback | Until you ask us to remove them |

### Companion updates and feedback

If you sign up for updates on `herald.tbrkr.co/companion`, the site stores your email and platform choice. For feedback, it stores what you send and a reply email if you include one. It also records the UTC date, country code and referral tag if available. The service uses a temporary network address hash for hourly rate limiting. Older submissions may include setup notes, feature votes or requests to join pre-release testing.

We use these submissions to send requested updates, review product feedback and prioritize features. They are never sold or shared with third parties. Request removal anytime through the feedback form or [Herald issues](https://github.com/iwinties/herald/issues).

After a purchase or activation with a Polar key in your browser, an optional `HttpOnly` cookie (`herald_pro_session`) lets you activate more TVs without retyping the key. It points to a revocable server record holding your Polar key or order token.

### Remove a saved license

- **Browser.** Choose **Forget saved license in this browser** on `/activate`. This clears only that browser’s saved session and checkout recovery.
- **Home Assistant.** Choose **Remove stored household license from Home Assistant**. Already activated TVs keep their licenses.
- **TV.** Choose **Herald Pro → Deactivate on this TV** to remove the offline token from that TV alone.

## Google Play purchases

The Google Play edition of the TV app and Herald Companion for Android use this flow. The app contacts `herald.tbrkr.co` when you choose **Buy Herald Pro** or **Restore purchase**, or when it checks an existing Google Play purchase.

The app sends the Google Play purchase token, product ID and package name over HTTPS to `https://herald.tbrkr.co/v1/play/verify`. The TV app sends `herald_pro` and `co.tbrkr.herald`. Herald Companion sends `herald_pro_lifetime`, `herald_pro_monthly` or `herald_pro_yearly` and `co.tbrkr.herald.companion`. The service checks the purchase with Google Play and returns the same signed offline token as a web purchase. Home Assistant can then share Pro with your paired TVs.

To avoid counting an order twice, Herald stores only a SHA-256 hash of the purchase token and the time it first saw it. The hash is kept for 30 days and then deleted automatically. Herald never stores or logs the raw token, Google order ID or Google account details. For [Herald Anywhere](#herald-anywhere), `anywhere.tbrkr.co` holds only a sealed renewal ticket that `herald.tbrkr.co` opens to check with Google whether a monthly or yearly subscription is still active.

Google processes payments under [Google’s privacy policy](https://policies.google.com/privacy). Herald Companion for Android removes the Google Play Billing Library’s diagnostic telemetry service (`TransportBackendDiscovery`). The Google Play edition of the TV app includes the Google Play Billing Library, which sends its own diagnostic telemetry to Google.

## Apple App Store purchases

Only Herald Companion for iPhone and iPad uses this flow. It contacts `herald.tbrkr.co` when you buy or restore Herald Pro, or when it checks an existing App Store purchase.

The app sends the transaction that Apple signed over HTTPS to `https://herald.tbrkr.co/v1/apple/verify`. The service checks Apple’s signature and certificates itself, without contacting Apple, and returns the same signed offline token as a web purchase. For [Herald Anywhere](#herald-anywhere), the service asks Apple whether the subscription is still active (through `/v1/anywhere/pass` and on renewal). The transaction includes the app, product, price, store region, purchase dates and Apple’s transaction numbers. It holds no Apple Account name, email or payment card.

Apple also sends signed purchase events directly to `https://herald.tbrkr.co/v1/apple/notifications`, such as trial starts, renewals, expirations and refunds. Herald keeps daily totals by product, event and store environment for up to 180 days.

To avoid counting an order or event twice, Herald stores only SHA-256 hashes of the transaction and event identifiers and deletes them after 30 days. It never stores or logs the transaction itself, and it creates no user account.

A monthly or yearly license from either store expires seven days after the paid period ends, unless the app gets a new one after a renewal.

Apple processes payments under [the App Store privacy notice](https://www.apple.com/legal/privacy/data/en/app-store/).

## What stays on the TV and how to remove it

The TV stores its identity, settings, paired client names and token hashes. Optional features can also store broker credentials, topic subscriptions, their access token, recent subscription positions and cached media. This lets Herald recognize clients, reconnect and reuse media.

### Free limits and Pro reminders

Herald saves which Free limits apply to this installation in a local file. It contains just the format version and whether the installation is new or original. It stays on this TV across compatible updates. Clearing app data, removing Herald or resetting the TV can erase it. A purchase or settings transfer can’t recover this record.

A separate local file holds the time of first qualifying use, the last qualifying date, a count capped at three days, the last reminder time and month, the next demo and your opt-out. It contains no alert text, camera details or device identifiers. Neither file is uploaded. The website does not learn when a reminder appeared or which sample you tried. If you ask for an activation code from a reminder, that request says it started there.

On Free, an optional demo can appear when you open TV settings after real cards, cameras or controls appeared on three different dates and at least seven days have passed since the first use. It appears at most once per calendar month and at least 30 days apart. **Continue Free** has initial focus. Choose **Don’t remind me** to turn it off until you enable reminders again in settings. Paid TVs skip automatic reminders. There are no sales prompts over alerts, playback, camera views or remote actions. An LG TV cannot tell Herald what is playing. There Herald checks whether another app holds the TV’s main video output. It does not notice an app that plays sound only, or the small preview of the last input on LG’s Home screen.

### Web cards

A web card opens the address you send, from the TV. That site sees your network address, like for any browser, and can store cookies and data in the TV’s web engine. Herald doesn’t share your browser’s sign-ins with it and sends nothing about the page to Herald’s website.

On LG, each site gets its own local port on the TV, so a page finds its saved data again. Herald saves that list with a hash of each site’s address, not the address itself, and keeps cookies only in memory until it restarts. The list is stored with Herald’s settings on the TV.

### Viewing modes, panels and tours

The TV stores selected modes, rules and protected screen areas. A paired publisher you choose can supply playback, source or presence state for up to 300 seconds at a time. Herald uses these signals to decide when to show a message. It does not capture the underlying show or detect subtitles. Guest hides private alerts, camera lists, tours and sensitive controls. Exit Guest explicitly to show them again.

Home Assistant stores panel bindings, display choices and its own tour definitions per TV. The TV receives panel names, IDs and the controls to show. TV tours reference saved camera profiles. Home Assistant tours store camera entity IDs and request fresh playback sources at start. The saved tour contains no frames, camera passwords or temporary playback handles. Manager shortcuts read the selected TV directly. To stop sharing context, unlink its publisher on the TV. Remove saved panels and tours where you created them.

### Remote buttons over ADB

This Home Assistant option starts off. When you turn it on for a TV:

- Home Assistant uses a local ADB key to read the TV’s input device names and button capabilities, discards keyboards inside Home Assistant, and keeps only non-keyboard remote inputs.
- When you detect a button, a 20-second filter on the TV listens on those remote inputs only for supported non-typing buttons (color, Back, Menu, Exit, Info, Audio, channel, volume, media, and similar TV remote buttons) and closes as soon as one is pressed. If one of those remote inputs sends another button instead, the filter returns only a fixed unsupported-button signal when the 20 seconds end, never that button’s name.
- Home Assistant saves the TV address, connection mode, ADB port (or optional Wireless debugging port and local device identifier), and each selected input’s device number, name, capability fingerprint, and chosen buttons. Wireless debugging pairing codes are used once and never saved. While the TV screen is on, a filter on the TV forwards only press and release signals for those buttons.
- Each button creates a Home Assistant button event entity and fires `herald_adb_remote` (TV and entry IDs, button, and gesture), which your automations, logs, and history can retain. Home Assistant diagnostics include connection status, connection mode (`classic` or `wireless`), counts (including the number of keyboard-like inputs skipped, as a plain integer), the last button pressed and the version of the ADB library, without TV addresses, ports, Wireless debugging device IDs, pairing codes or input device names.
- Network debugging grants shell access beyond these buttons; classic TCP ADB can be unencrypted while Wireless debugging uses TLS 1.3, so use only a trusted network. Remove all buttons or turn monitoring off under **Port and monitoring** in TV settings to stop listening and delete saved buttons. Revoke debugging on the TV separately if you no longer need ADB.

### Remote shortcut and Accessibility

Standard and Google Play declare no Android Accessibility service, Usage Access or Notification Access.

The Remote shortcut edition, and the separate [Herald Remote Keys add-on](#herald-remote-keys-add-on) for Standard and Google Play, use Android’s **AccessibilityService API** only if you turn it on for them. The same limits apply to any future build that declares the optional service.

- They detect the physical remote buttons you choose while other apps are open. They can also run Home and Back commands from a paired local client.
- Screen reading is disabled. They request no accessibility events, read no screen content or text and keep no key history.
- The TV processes presses locally. A shortcut that opens the HUD or focuses a camera stays on the TV. A learned key set to send a Home Assistant event (Pro) makes Herald send a `remote.key` event with the key’s ID, name and gesture (press, double press or hold). Herald sends it to every full-access client you paired, such as Home Assistant, and publishes it to your MQTT broker if you set up MQTT.
- This permission starts off. Turn off the feature in Herald or revoke permission anytime in Android Accessibility settings.

#### Herald Remote Keys add-on

Herald Remote Keys (`co.tbrkr.herald.remote`) is a separate app with its own permissions. It comes from [Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald.remote) or as `herald-<version>-remote-keys.apk`.

- It declares no `INTERNET` permission, so it can’t send anything off the TV. It has no Usage Access, Notification Access or overlay permission, and no purchases.
- It talks only to Herald (`co.tbrkr.herald`) on the same TV, through an Android bound service guarded by Herald’s signature permission `co.tbrkr.herald.permission.REMOTE_BRIDGE`. Android grants that permission only to apps signed with Herald’s key. Each app also checks every message: it must come from the other app’s Android user ID with a matching signature.
- It stays idle until you agree to its AccessibilityService API disclosure in the app, even if Accessibility was turned on another way (over ADB, for example). Until then it filters no keys and doesn’t connect to Herald.
- It tells Herald which shortcut or learned key you pressed and the gesture. Herald then acts as described above. When Herald learns or tests a button, it sends Herald that button’s key code and name and the remote’s device name and identifier. It runs Home or Back only when Herald asks for a paired client.
- It stores three settings on the TV: your answer to its AccessibilityService API disclosure, whether it sent you to Accessibility settings (cleared once the service is on) and whether the TV has no Accessibility settings screen. It keeps no record of key presses.
- To stop it, turn it off in Android Accessibility settings or uninstall it. Herald reports the shortcut as off right away.

### Camera diagnostics

Herald separates two layers of camera diagnostics:

- **In-memory support summary (`herald_diag_v1`).** Always kept in memory only (up to 5 recent playback attempts, cleared on receiver restart, never written to disk) and served only to authenticated management clients over `GET /v1/diagnostics` (and included in Home Assistant's **Download diagnostics** and admin-only `herald.collect_diagnostics`). Records strictly allowlisted platform capabilities, stage timings, codec/decoder flags, frame/packet/stall counts, and normalized failure codes. On Samsung it also names the app that opened Herald last by its application ID, such as the TV’s home screen. Optional offline media self-test probes (`POST /v1/diagnostics/probe`) perform zero external network or camera traffic.
- **Verbose performance debug logs (`cam_perf_v1`).** Starts off by default. If enabled, local Android logs record stage names, elapsed times, slot numbers and numeric media counters, and Home Assistant can log preparation and signaling times separately through its camera performance debug logger. A short-lived digest and attempt number can link both sides of a relayed session. Restore the previous log levels to stop collecting new samples.

Neither layer records camera names, Home Assistant entity IDs, card IDs, stream URLs, IP addresses, hostnames, credentials, raw session tokens, signaling SDP content, images, or audio. Home Assistant diagnostics also summarize learned remote keys as counts, revision, and flags only (omitting key IDs, labels, and remote device names). If you call `herald.collect_diagnostics` for a GitHub issue, share only the sanitized `diagnostics` object for the chosen TV after reviewing it (not the outer Home Assistant device ID keys). Each host controls access and retention for saved or exported logs.

<a id="lg-webos-installer-and-receiver-preview"></a>

### Samsung Tizen and LG webOS installers (Preview)

The installers run on your Home Assistant host or your own computer. They communicate with the TV over your local network. For automatic updates they check the official Herald releases on GitHub and verify package checksums before installation.

**[Automatic TV updates](SETUP.md#automatic-tv-updates)** are on by default for eligible new and existing installations. The Samsung installer uses local discovery to match running Herald receivers with saved signing profiles. The LG installer checks saved TVs with verified SSH host keys. The installer checks GitHub daily for compatible packages, including published prereleases. GitHub receives ordinary requests from the installer host. The installer retries unavailable TVs after an hour.

The TV address, installed version, schedule and check result stay on the installer host. Samsung also stores the TV identifier, receiver certificate fingerprint and signing profile name. LG stores a fingerprint of the saved SSH connection. **Turn off** stops updates and clears the schedule. To remember your choice, Samsung retains the TV address and identifier, and LG retains an off setting with the saved TV. The signing profile or saved SSH connection remains available for manual use.

| | Herald Tizen Installer | Herald webOS Installer |
|---|---|---|
| **Stored on the installer host** | Your Samsung certificate profile (`author.p12`, `distributor.p12`, its key and `profile.json`) in folders limited to your user (`0700`, files `0600`), and the TV addresses you add. Download the backup `.zip` to keep a copy. | Per TV: its address, the Developer Mode SSH key (`webos_rsa.key`), pinned SSH host key and Developer Mode session token, in `0700` folders with `0600` files. Rooted mode uses SSH on port 22 by default. If you import or create a dedicated TV key, the installer saves the private key locally. For generated keys, the wizard displays only the public line. Protect the installer and its backups. |
| **Never stored** | Your Samsung sign-in. The OAuth token stays in memory during certificate creation and is cleared right after. | The 6-character Developer Mode passphrase. It decrypts the TV’s key in memory only. |
| **Outside services** | Samsung’s sign-in and certificate service while you create a certificate. Your browser shows Samsung’s page. | `developer.lge.com`, every 24 hours by default while the add-on, container or `serve` runs, to renew the Developer Mode timer. It sends only the session token over HTTPS and follows no redirects. |
| **Web wizard access** | Home Assistant Ingress only, or `127.0.0.1:8799` when standalone. | Home Assistant Ingress only, or `127.0.0.1:8798` when standalone. |
| **Headless pairing** | Optional. Only a one-way hash of the one-time `hb_` secret goes into the signed package. | Optional. Only a one-way hash goes to the TV, which deletes the file at startup. |

On the TV, Herald stores its TLS identity, settings, paired client token hashes, optional media and font caches, and the local [Free-limits and reminder records](#free-limits-and-pro-reminders), and contacts outside servers only when you activate Herald Pro, choose a Google Font, configure MQTT or ntfy, or look up a theme code. To remove stored keys and certificates, uninstall the add-on or delete the installer’s data folder. Keep a certificate backup first if you will update Herald later.

### Stop or erase Herald

- To stop receiving, choose **Setup → Stop receiving**.
- To revoke access, remove a client under **Pairing & clients**.
- To erase settings, credentials and cached files, clear Herald’s app data in Android settings or uninstall it. On Samsung and LG TVs, uninstall Herald with its installer or from the TV’s app list. These actions can also erase the record of your original Free limits. Use an [in-place update](SETUP.md#keeping-your-free-limits) to keep them.
- To stop Herald Anywhere, turn it off in Herald’s settings on the TV (or from a Manager phone at home), or leave from your phone app. See [Herald Anywhere](#herald-anywhere) for how server data is deleted.
- Manage copies on clients, Home Assistant and other servers separately, including retained MQTT messages.

### Who runs Herald and contact

Nicolas Dienstbier founded and runs [Tiebreaker Labs LLC](https://tbrkr.co) in Texas, USA.

Open **Privacy** in Setup or About to find this policy. Email [herald@tbrkr.co](mailto:herald@tbrkr.co) for questions, security reports or deletion requests. [GitHub issues](https://github.com/iwinties/herald/issues) are public. Leave out credentials and private messages.
