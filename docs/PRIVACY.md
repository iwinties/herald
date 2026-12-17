# Herald privacy policy

Herald shows cards and plays announcements on your TV. You can use it without an account. The TV app and the iOS and Android companion apps have no ads or usage analytics. Herald’s website never receives your notifications. A formatted web copy of this policy lives at [herald.tbrkr.co/privacy](https://herald.tbrkr.co/privacy).

## Herald Companion apps (iOS and Android)

Herald Companion talks directly to the TVs you pair over your local network or an optional private route using HTTPS pinned to each TV’s certificate. The companion apps have no accounts, no cloud relay, and no tracking or analytics (Apple App Privacy: **Data Not Collected**). They contact `herald.tbrkr.co` only to verify a [Google Play](#google-play-purchases) or [App Store](#apple-app-store-purchases) purchase of Herald Pro. Shared theme codes are looked up by the paired TV on demand, not by the phone.

- **Local pairings & QR code camera:** Tokens and certificate pins are stored only in device-local iOS Keychain (never synced to iCloud or other-device backups) or Android Keystore (never backed up to cloud). Optional camera permission is used exclusively on-device to scan the pairing QR code displayed on your TV (which holds the TV’s local IPv4 address, port, certificate fingerprint prefix, requested role, and 6-digit code, expiring in two minutes). No camera video is recorded, stored, or uploaded.
- **Private connections and replies** — A saved private address and mobile data preference stay with the pairing. Any paired action can use that route. Your network or VPN provider may see connection metadata. A display receipt means the card reached the display. Only a reply button records a choice. By default the phone holds results in memory. The reply inbox and optional saving require Herald Pro. If Pro ends, saving pauses and the phone hides earlier replies. You can still erase them by turning saving off. With saving enabled, up to 20 answers per TV with a short preview and receipt time stay in the device-protected pairing store. Clear them in the TV’s settings on the phone, switch saving off or forget the TV.
- **Messages, photos, timers, and voice notes:** Cards, live countdown timers, and announcements travel only between your phone and the paired TV. Remote replies return privately to the sending phone and stay out of Home Assistant, MQTT, and Studio. Photos selected from your library or Android Share Sheet are downscaled and EXIF/GPS-stripped on-device before uploading directly to your TV over pinned HTTPS; the TV keeps up to four photos per phone in private cache for ten minutes, isolates them to the uploading phone, and deletes them on restart or phone removal. The microphone is on only while recording a voice note, and the clip is deleted from the phone once sent or discarded.
- **Cameras and Manager access:** *Household* phones see only camera names chosen by the TV owner, never URLs or video frames. If you explicitly pair a phone as *Manager*, it can manage TV settings, remote/app playback, and timer chips; fetched TV secrets (MQTT password, ntfy token, camera source URLs, and exported Pro tokens) remain masked in screen memory only, are never written to phone disk or logs, and are cleared when leaving the screen or backgrounding the app.
- **Optional phone alert forwarding & call pause:** Off by default. Android uses Android’s standard Notification Listener (never Accessibility) with a default-deny app list, plus an opt-in incoming-call rule that can pause a Manager-paired TV locally when your phone rings. iOS never reads notifications in the background; it only receives text passed by an iOS Shortcuts automation you configure. Filters run strictly on-device, sign-in codes and passwords are skipped automatically, and no message history is retained.

## Design Studio and the theme gallery

**TV API.** The [standalone request editor](STANDALONE.md#design-a-tv-request) keeps its drafts in this tab. TV API drafts, exports and original pattern images from that workspace stay out of private Studio examples, even when sharing is enabled in another mode. General usage counts can still apply. The TV API editor does not connect to a TV or broker. Add real camera addresses and credentials only in your own client.

**TV recipes.** [Remote Studio, Follow motion, Live Looks and I’ll get it](STUDIO_RECIPES.md) build examples in this browser tab. The page uses sample pictures. It doesn’t connect to your home, send usage events or submit edits to the Studio example service. Copied or downloaded YAML can include private entity names. Check it before sharing.

**Editing.** Design Studio creates previews, full design codes and QR links in your browser. Reloading closes the draft. Anyone with the full link can read the design and labels in its URL fragment. You can paste a full design code into Home Assistant without an online lookup.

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

**Button feedback.** For a button that keeps the card open, the TV can send a random, single-use receipt to paired clients. Home Assistant can send it back to the same TV within 15 seconds to show a confirmation. It identifies one press. The receipt and your action stay off the Herald website. Your Home Assistant event listeners and automation traces can retain event details beyond those 15 seconds.

## Shared doorbell replies

With **One reply across TVs** enabled, Home Assistant keeps the current visit in memory for up to 90 seconds and a pending press for up to 15 seconds. It uses a random value for each delivery. Your other selected TVs can display the answering TV’s Home Assistant area. If it has no area, they show “Another TV”. This coordination runs over your paired local connections. It sends no room names or replies to Herald’s website. As with other automations, your own Home Assistant traces may contain service inputs. Any speaker, script or cloud service you choose has its own data handling.

## Phones

The optional [Message my TV blueprint](HOME_ASSISTANT.md#message-my-tv) sends a separate Home Assistant card. Its draft, activity and reply can be visible in Home Assistant and history. The selected answer travels through your configured mobile notification service and may appear on a lock screen. The blueprint has no access to private Companion replies.

The 0.9 companion preview sends messages, photos, answers and announcements directly between the phone and the paired TV over pinned HTTPS. Everyone watching or listening can see or hear what you send. A configured speech engine may have its own network policy. The TV temporarily queues a voice note for playback. A job record uses a scoped request ID and outcome. The TV holds up to 64 recent card details in memory for up to ten minutes after closure. Restarting clears them. Herald does not forward phone answers to Home Assistant, MQTT or Studio.

The TV keeps the last four photos from each phone in its private cache for ten minutes. It also deletes them when Herald restarts and within 30 seconds after you remove the phone. A photo works only on cards from the phone that sent it. Everyone watching can see it while the card is up. Photos stay out of settings backups.

The pairing QR code holds the TV’s local address, port, certificate fingerprint, requested access and six-digit code. It expires with the code after two minutes. Anyone who can see the TV can read it, like the digits.

The TV stores a role-bound credential digest. Phones can see available Look names. A household phone can also see shared camera names and ask the TV to open one. The TV saves the source URLs, including any embedded credentials, in its private app storage, outside ordinary settings exports. Remove a camera under **Pairing & clients → Shared cameras**. Remove a phone under **Pairing & clients** to stop new requests. Already accepted cards and audio may finish. [Set up Companion](COMPANION.md).

A phone with Household access can send the design code you paste to its selected TV for review. The code contains a Look name and visual settings. It can include a pattern. The phone never needs a TV administrator key or Pro key. On the TV, an unapproved request expires after two minutes or when the receiver restarts. A saved Look appears in TV settings and backups. This TV keeps its standalone free import time and Look ID privately, including after the Look is deleted. Home Assistant tracks its own allowance.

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

While Herald is receiving, devices on your network can discover the service and port. Even before pairing, anyone who can reach `GET /v1/info` over HTTPS can read the TV’s name, identifier, model, version, pairing availability and public certificate fingerprints. This request needs no code or token.

Compare the certificate fingerprint on the TV before pairing a client. The native API uses HTTPS. Full-access clients can send cards and announcements, read status and settings, and receive events such as button presses.

### TV apps and media

Full-access clients can list apps the TV can launch. Herald uses targeted Android `<queries>` intent filters and never requests `QUERY_ALL_PACKAGES`. With Pro, clients can open apps and deep links or send media and volume commands.

The Remote shortcut edition offers two optional permissions. Standard and Google Play omit both.

- **Usage Access** (`GET_USAGE_STATS`) lets Herald read the current app’s package and label while the screen is on and share them with full-access clients.
- **Notification Access** lets Herald use Android’s `MediaSessionManager` to report active `MediaSession` details and compressed artwork to paired clients. The TV app uses this permission only for media sessions. It never reads, stores or sends personal notification text.

### Servers you choose

Herald sends other data only to paired clients and the Home Assistant, MQTT, ntfy, media and dashboard servers you configure, with the optional Studio, font, update and activation services described here.

- An MQTT broker can receive identifiers, state and events, including remote button events (`remote.key`). You can use MQTT with or without TLS.
- An ntfy server receives the requested topic names and any access token you set. Private addresses can use HTTP.
- Servers for images, audio, video and dashboard cards see the TV’s requests and connection. This includes `web` URLs and resources a page loads in Android WebView. Media and web URLs may use unencrypted HTTP.
- The optional TvOverlay input uses plain HTTP and a sender allowlist. Allowed senders can read this TV’s name, ID, Herald version, screen state and [a few display settings](COMPAT.md#status).

Servers may be outside your network. Their operators control access and retention.

If you choose a Google Font (`google:<Family>`) for a clock, card, chip or Look, the TV downloads it once over HTTPS from `fonts.googleapis.com` and `fonts.gstatic.com` and keeps it. Google receives the TV’s address and the requested font under [Google’s privacy policy](https://policies.google.com/privacy). Built-in fonts and fonts already on the TV make no request.

### App updates

On a GitHub edition, opening **About → Update Herald** makes no network request. Choosing **Check for update** sends one HTTPS `GET` request to `https://herald.tbrkr.co/v1/latest` for the latest GitHub release version. It sends no device ID, token or cookies.

Scanning the QR code or opening `herald.tbrkr.co/dl/standard`, `herald.tbrkr.co/dl/remote-shortcut`, or `herald.tbrkr.co/dl/remote-keys` redirects your browser or Downloader to the matching APK on `github.com/iwinties/herald/releases`. Downloader codes `7352769`, `9414112`, and `9247254` resolve through `go.aftvnews.com` (operated by AFTVnews under its privacy policy) before redirecting to those links.

If you enable **Configure → TV settings → TV app updates (ADB)** and choose **Install** on `update.<tv>_herald_app`, Home Assistant downloads the signed APK and `.sha256` file from `github.com/iwinties/herald/releases`. It verifies the APK and sends it to the TV over your local network.

## Herald Pro on the website

1. Choose **Herald Pro → Activate by phone** on the TV. Herald sends the TV’s random local `device_id` to `https://herald.tbrkr.co` to request a code. It lasts 10 minutes, extended to 15 minutes during checkout.
2. While the screen is open, the TV normally checks every 3 seconds until activation, cancellation or expiry. Starting checkout includes the TV code and `device_id` in Polar’s checkout metadata so a verified payment reaches the right TV.
3. The TV saves a signed household license token and confirms completion to the service. It then verifies that token locally, without ongoing network checks, accounts or telemetry.

You can also enter a Polar license key in Home Assistant under **Herald settings → Herald Pro** or a paired TV’s **Configure → Herald Pro**. Home Assistant sends the key once to `https://herald.tbrkr.co` for the same signed offline token. Polar.sh processes payments and handles email-verified license lookup in the Polar Customer Portal.

After your TV confirms activation, you can optionally choose where you first heard about Herald. The website uses your existing saved purchase session to accept one answer or skip per order. There is no text field. For up to 30 days the order can record a fixed referral label from an incoming link, whether checkout used a TV code, whether a TV confirmed activation and your selection. Refunding or revoking the purchase removes these details from the report. The report contains only separate totals. No extra device identifier or tracking cookie is added. Your choice has no effect on payment, activation or license features.

### Website data and retention

The site keeps daily totals for visits, referrer domains, countries, downloads, App Store and beta link clicks, update checks, pricing and button visibility, guide links, activation and checkout steps, purchases and refunds. These counts use no cookies and store no IP addresses. All public pages, including activation, Design Studio and the privacy policy, use cookieless Cloudflare Web Analytics to measure page visits and performance. The beacon omits URL query strings and fragments. We do not pass it TV codes, checkout IDs, license keys, designs or survey answers. Herald TV and Herald Companion contain no analytics.

Herald keeps temporary records to complete activation and prevent abuse. The service automatically removes expired records.

| Record | How long it lasts |
|---|---|
| Activation code | 10–15 minutes |
| IP and session request limits | 1 hour |
| Checkout matching and `herald_pro_checkout` recovery cookie | 24 hours |
| Duplicate order checks | 30 days |
| Order revocations | Up to 90 days |
| Optional saved browser session | 90 days |
| Daily site totals | Up to 180 days |

### Companion updates and feedback

If you choose to submit the optional updates or feedback form on `herald.tbrkr.co/companion`, the site stores only what you enter (your email address for release notes and beta invitations, chosen platform, optional setup notes or feature votes, and any feedback or optional reply email you submit) along with a UTC date and coarse country code. The service uses a temporary network address hash for hourly rate limiting.

We use these submissions to send requested release updates and beta invitations, review product feedback and prioritize features. They are never sold or shared with third parties. Request removal anytime through the feedback form or [Herald issues](https://github.com/iwinties/herald/issues).

After a purchase or activation with a Polar key in your browser, an optional `HttpOnly` cookie (`herald_pro_session`) lets you activate more TVs without retyping the key. It points to a revocable server record holding your Polar key or order token.

### Remove a saved license

- **Browser.** Choose **Forget saved license in this browser** on `/activate`. This clears only that browser’s saved session and checkout recovery.
- **Home Assistant.** Choose **Remove stored household license from Home Assistant**. Already activated TVs keep their licenses.
- **TV.** Choose **Herald Pro → Deactivate on this TV** to remove the offline token from that TV alone.

## Google Play purchases

The Google Play edition of the TV app and Herald Companion for Android use this flow. The app contacts `herald.tbrkr.co` when you choose **Buy Herald Pro** or **Restore purchase**, or when it checks an existing Google Play purchase.

The app sends the Google Play purchase token, product ID and package name over HTTPS to `https://herald.tbrkr.co/v1/play/verify`. The TV app sends `herald_pro` and `co.tbrkr.herald`. Herald Companion sends `herald_pro_lifetime`, `herald_pro_monthly` or `herald_pro_yearly` and `co.tbrkr.herald.companion`. The service checks the purchase with Google Play and returns the same signed offline token as a web purchase. Home Assistant can then share Pro with your paired TVs.

To avoid counting an order twice, Herald stores only a SHA-256 hash of the purchase token and the time it first saw it. The hash is kept for 30 days and then deleted automatically. Herald never stores or logs the raw token, Google order ID or Google account details.

Google processes payments under [Google’s privacy policy](https://policies.google.com/privacy). Herald Companion for Android removes the Google Play Billing Library’s diagnostic telemetry service (`TransportBackendDiscovery`). The Google Play edition of the TV app includes the Google Play Billing Library, which sends its own diagnostic telemetry to Google.

## Apple App Store purchases

Only Herald Companion for iPhone and iPad uses this flow. It contacts `herald.tbrkr.co` when you buy or restore Herald Pro, or when it checks an existing App Store purchase.

The app sends the transaction that Apple signed over HTTPS to `https://herald.tbrkr.co/v1/apple/verify`. The service checks Apple’s signature and certificates itself, without contacting Apple, and returns the same signed offline token as a web purchase. The transaction includes the app, product, price, store region, purchase dates and Apple’s transaction numbers. It holds no Apple Account name, email or payment card.

To avoid counting an order twice, Herald stores only a SHA-256 hash of the original transaction ID and deletes it after 30 days. It never stores or logs the transaction itself, and it creates no user account.

A monthly or yearly license from either store expires seven days after the paid period ends, unless the app gets a new one after a renewal.

Apple processes payments under [the App Store privacy notice](https://www.apple.com/legal/privacy/data/en/app-store/).

## What stays on the TV and how to remove it

The TV stores its identity, settings, paired client names and token hashes. Optional features can also store broker credentials, topic subscriptions, their access token, recent subscription positions and cached media. This lets Herald recognize clients, reconnect and reuse media.

### Remote buttons over ADB

When you enable this separate Home Assistant option, Home Assistant uses a local ADB key to check the TV’s input device names and button capabilities. It saves the TV address, ADB port, selected input number, a fingerprint of its name and capabilities, and selected button names. A filter on the TV forwards press and release signals for those buttons only. Home Assistant events include the TV and entry identifiers, button and gesture. Your automations, logs and history can retain those events.

Network debugging grants shell access beyond these buttons. Traditional TCP ADB traffic can be unencrypted. Use only a trusted network. Turn off **Remote buttons (ADB)** in TV settings to stop listening and remove the selection. That leaves the shared ADB key and TV authorization in place for other uses. You can revoke debugging access on the TV.

### Remote shortcut and Accessibility

Standard and Google Play declare no Android Accessibility service, Usage Access or Notification Access.

The Remote shortcut edition, and the separate [Herald Remote Keys add-on](#herald-remote-keys-add-on) for Standard and Google Play, use Android’s **AccessibilityService API** only if you turn it on for them. The same limits apply to any future build that declares the optional service.

- They detect the physical remote buttons you choose while other apps are open. They can also run Home and Back commands from a paired local client.
- Screen reading is disabled. They request no accessibility events, read no screen content or text and keep no key history.
- The TV processes presses locally. A shortcut that opens the HUD or focuses a camera stays on the TV. A learned key set to send a Home Assistant event (Pro) makes Herald send a `remote.key` event with the key’s ID, name and gesture (press, double press or hold). Herald sends it to every full-access client you paired, such as Home Assistant, and publishes it to your MQTT broker if you set up MQTT.
- This permission starts off. Turn off the feature in Herald or revoke permission anytime in Android Accessibility settings.

#### Herald Remote Keys add-on

Herald Remote Keys (`co.tbrkr.herald.remote`, `herald-<version>-remote-keys.apk`) is a separate app with its own permissions.

- It declares no `INTERNET` permission, so it can’t send anything off the TV. It has no Usage Access, Notification Access or overlay permission, and no purchases.
- It talks only to Herald (`co.tbrkr.herald`) on the same TV, through an Android bound service guarded by Herald’s signature permission `co.tbrkr.herald.permission.REMOTE_BRIDGE`. Android grants that permission only to apps signed with Herald’s key. Each app also checks every message: it must come from the other app’s Android user ID with a matching signature.
- It stays idle until you agree to its AccessibilityService API disclosure in the app, even if Accessibility was turned on another way (over ADB, for example). Until then it filters no keys and doesn’t connect to Herald.
- It tells Herald which shortcut or learned key you pressed and the gesture. Herald then acts as described above. When Herald learns or tests a button, it sends Herald that button’s key code and name and the remote’s device name and identifier. It runs Home or Back only when Herald asks for a paired client.
- It stores three settings on the TV: your answer to its AccessibilityService API disclosure, whether it sent you to Accessibility settings (cleared once the service is on) and whether the TV has no Accessibility settings screen. It keeps no record of key presses.
- To stop it, turn it off in Android Accessibility settings or uninstall it. Herald reports the shortcut as off right away.

### Camera diagnostics

Camera performance sampling starts off. If enabled, local Android logs record stage names, elapsed times, slot numbers and numeric media counters. Home Assistant can log preparation and signaling times separately through its camera performance debug logger. A short-lived digest and attempt number can link both sides of a relayed session.

These records exclude camera names, URLs, credentials, raw session tokens, signaling content, images and audio. Herald uses each host’s existing logs and keeps no separate copy. Restore the previous log levels to stop collecting new samples. Each host controls access and retention for saved or exported logs.

### Stop or erase Herald

- To stop receiving, choose **Setup → Stop receiving**.
- To revoke access, remove a client under **Pairing & clients**.
- To erase settings, credentials and cached files, clear Herald’s app data in Android settings or uninstall it.
- Manage copies on clients, Home Assistant and other servers separately, including retained MQTT messages.

Open **Privacy** in Setup or About to find this policy. For questions, contact the maintainer through [Herald issues](https://github.com/iwinties/herald/issues). Issues are public. Leave out private messages and credentials.
