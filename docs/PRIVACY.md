# Herald privacy policy

Herald shows cards and plays announcements on your TV. You can use it without an account. The TV app has no ads or usage analytics. Herald’s website never receives your notifications.

## Design Studio and the theme gallery

**TV recipes.** [Remote Studio, Follow motion, Live Looks and I’ll get it](STUDIO_RECIPES.md) build examples in this browser tab. The page uses sample pictures. It doesn’t connect to your home, send usage events or submit edits to the Studio example service. Copied or downloaded YAML can include private entity names. Check it before sharing.

**Editing.** Design Studio creates previews, full design codes and QR links in your browser. Reloading closes the draft. Anyone with the full link can read the design and labels in its URL fragment. You can paste a full design code into Home Assistant without an online lookup.

**Pattern images.** Studio turns a drawing or crop into a 24 × 24 tile with four shades. Design codes, themes, YAML and the TV use the tile. With [private examples](#private-studio-examples) on, applying an image also shares the original picture with the maintainer, including everything outside the crop. Choose **Keep local** first to prevent this.

**Font previews.** Studio loads its own font samples. It never sends your sample text to a font provider. A full design code or shared theme includes the font names you chose. Previewing a Google Font on the TV can trigger the usual font download from Google.

**Opening a theme.** The gallery fetches listed themes. Entering a short theme code on the website or in Home Assistant sends the code to `herald.tbrkr.co`. The service sees your network address.

**Applying a design.** Studio and the gallery never ask for a license key or read your Pro status. When you confirm an import, Home Assistant checks the paired TV locally. The entity choices and actions you assign inside Home Assistant stay there. To track the one free import, it stores local hashes of the target, design and selections, plus the adjustment deadline. Older installations can retain two records so both existing designs keep their adjustment periods. Choosing a built-in Look on your TV needs no gallery access.

**Sharing.** Home Assistant uploads a copy of the design name, visual settings and control labels. Leave out private details. Listing a theme publicly is optional. Anyone with the short code can read the copy until you remove it.

- When you choose to share or remove a theme, Home Assistant sends the signed household license directly to Herald’s service in an HTTPS authorization header. The service verifies the signature and checks ownership using a hash of the signed license ID.
- The gallery doesn’t store the signed license. Normal imports never send it to the gallery.
- To withdraw a theme, use **Configure → Design Studio → Remove a theme** in Home Assistant with the same household license. Copies already saved or imported elsewhere remain.

**HA YAML.** Studio builds Home Assistant examples in your browser using a sample picture. It never connects to your Home Assistant or TV. The text, entities, action targets and framing stay out of design links and shared themes. Clipboard copies and downloaded YAML include your entries. Check those before sharing a file.

### Private Studio examples

When this feature is available, Studio shares examples with Herald’s maintainer by default. Choose **Keep local** before editing to stop sharing from this browser. You’ll find it above the editor, in the pattern dialog and at the bottom of the page. **Share examples** turns it back on. The browser remembers only the off setting. Studio skips examples when offline, embedded or using Do Not Track or Global Privacy Control.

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

## What others on the network can see

While Herald is receiving, devices on your network can discover the service and port. Even before pairing, anyone who can reach `GET /v1/info` over HTTPS can read the TV’s name, identifier, model, version, pairing availability and public certificate fingerprints. This request needs no code or token.

Compare the certificate fingerprint on the TV before pairing a client. The native API uses HTTPS. Paired clients can send cards and announcements, read status and settings, and receive events such as button presses.

### TV apps and media

Paired clients can list apps the TV can launch. Herald uses targeted Android `<queries>` intent filters and never requests `QUERY_ALL_PACKAGES`. With Pro, clients can open apps and deep links or send media and volume commands.

The Remote shortcut edition offers two optional permissions. Standard and Google Play omit both.

- **Usage Access** (`GET_USAGE_STATS`) lets Herald read the current app’s package and label while the screen is on and share them with paired clients.
- **Notification Access** lets Herald use Android’s `MediaSessionManager` to report active `MediaSession` details and compressed artwork to paired clients. The TV app uses this permission only for media sessions. It never reads, stores or sends personal notification text.

### Servers you choose

Herald sends other data only to paired clients and the Home Assistant, MQTT, ntfy, media and dashboard servers you configure, with the optional Studio, font, update and activation services described here.

- An MQTT broker can receive identifiers, state and events. You can use MQTT with or without TLS.
- An ntfy server receives the requested topic names and any access token you set. Private addresses can use HTTP.
- Servers for images, audio, video and dashboard cards see the TV’s requests and connection. This includes `web` URLs and resources a page loads in Android WebView. Media and web URLs may use unencrypted HTTP.
- The optional TvOverlay input uses plain HTTP and a sender allowlist.

Servers may be outside your network. Their operators control access and retention.

If you choose a Google Font (`google:<Family>`) for a clock, card, chip or Look, the TV downloads it once over HTTPS from `fonts.googleapis.com` and `fonts.gstatic.com` and keeps it. Google receives the TV’s address and the requested font under [Google’s privacy policy](https://policies.google.com/privacy). Built-in fonts and fonts already on the TV make no request.

### App updates

On a GitHub edition, opening **About → Update Herald** makes no network request. Choosing **Check for update** sends one HTTPS `GET` request to `https://herald.tbrkr.co/v1/latest` for the latest GitHub release version. It sends no device ID, token or cookies.

Scanning the QR code or opening `herald.tbrkr.co/dl/standard` or `herald.tbrkr.co/dl/remote-shortcut` redirects your browser or Downloader to the matching APK on `github.com/iwinties/herald/releases`.

If you enable **Configure → TV settings → TV app updates (ADB)** and choose **Install** on `update.<tv>_herald_app`, Home Assistant downloads the signed APK and `.sha256` file from `github.com/iwinties/herald/releases`. It verifies the APK and sends it to the TV over your local network.

## Herald Pro on the website

1. Choose **Herald Pro → Activate by phone** on the TV. Herald sends the TV’s random local `device_id` to `https://herald.tbrkr.co` to request a code. It lasts 10 minutes, extended to 15 minutes during checkout.
2. While the screen is open, the TV normally checks every 3 seconds until activation, cancellation or expiry. Starting checkout includes the TV code and `device_id` in Polar’s checkout metadata so a verified payment reaches the right TV.
3. The TV saves a signed household license token and confirms completion to the service. It then verifies that token locally, without ongoing network checks, accounts or telemetry.

You can also enter a Polar license key in Home Assistant under **Herald settings → Herald Pro** or a paired TV’s **Configure → Herald Pro**. Home Assistant sends the key once to `https://herald.tbrkr.co` for the same signed offline token. Polar.sh processes payments and handles email-verified license lookup in the Polar Customer Portal.

### Website data and retention

The site keeps daily totals for visits, referrer domains, countries, downloads, update checks, activation and checkout steps, purchases and refunds. These counts use no cookies and store no IP addresses. The homepage may also use Cloudflare Web Analytics. It never runs on `/activate` or in the TV app.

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

After a purchase or activation with a Polar key in your browser, an optional `HttpOnly` cookie (`herald_pro_session`) lets you activate more TVs without retyping the key. It points to a revocable server record holding your Polar key or order token.

### Remove a saved license

- **Browser.** Choose **Forget saved license in this browser** on `/activate`. This clears only that browser’s saved session and checkout recovery.
- **Home Assistant.** Choose **Remove stored household license from Home Assistant**. Already activated TVs keep their licenses.
- **TV.** Choose **Herald Pro → Deactivate on this TV** to remove the offline token from that TV alone.

## Google Play purchases

Only the Google Play edition uses this flow. It contacts `herald.tbrkr.co` when you choose **Buy Herald Pro** or **Restore purchase**, or when it checks an existing Google Play purchase.

The TV sends the Google Play purchase token, product ID (`herald_pro`) and package name (`co.tbrkr.herald`) over HTTPS to `https://herald.tbrkr.co/v1/play/verify`. The service checks the purchase with Google Play and returns the same signed offline token as a web purchase. Home Assistant can then share Pro with your paired TVs.

To avoid counting an order twice, Herald stores only a SHA-256 hash of the purchase token and the time it first saw it. It never stores or logs the raw token, Google order ID or Google account details.

Google processes payments under [Google’s privacy policy](https://policies.google.com/privacy). The Google Play Billing Library in this edition sends its own diagnostic telemetry to Google.

## What stays on the TV and how to remove it

The TV stores its identity, settings, paired client names and token hashes. Optional features can also store broker credentials, topic subscriptions, their access token, recent subscription positions and cached media. This lets Herald recognize clients, reconnect and reuse media.

### Remote shortcut and Accessibility

Standard and Google Play declare no Android Accessibility service, Usage Access or Notification Access.

The Remote shortcut edition uses Android’s **AccessibilityService API** only if you enable Remote shortcut or Remote keys. The same limits apply to any future build that declares the optional service.

- Herald detects the physical remote buttons you choose while other apps are open. It can also run Home and Back commands from a paired local client.
- Screen reading is disabled. Herald requests no accessibility events, reads no screen content or text and keeps no key history.
- The TV processes presses locally. Only configured button events go to the local Home Assistant server you paired.
- This permission starts off. Turn off the feature in Herald or revoke permission anytime in Android Accessibility settings.

### Camera diagnostics

Camera performance sampling starts off. If enabled, local Android logs record stage names, elapsed times, slot numbers and numeric media counters. Home Assistant can log preparation and signaling times separately through its camera performance debug logger. A short-lived digest and attempt number can link both sides of a relayed session.

These records exclude camera names, URLs, credentials, raw session tokens, signaling content, images and audio. Herald uses each host’s existing logs and keeps no separate copy. Restore the previous log levels to stop collecting new samples. Each host controls access and retention for saved or exported logs.

### Stop or erase Herald

- To stop receiving, choose **Setup → Stop receiving**.
- To revoke access, remove a client under **Pairing & clients**.
- To erase settings, credentials and cached files, clear Herald’s app data in Android settings or uninstall it.
- Manage copies on clients, Home Assistant and other servers separately, including retained MQTT messages.

Open **Privacy** in Setup or About to find this policy. For questions, contact the maintainer through [Herald issues](https://github.com/iwinties/herald/issues). Issues are public. Leave out private messages and credentials.
