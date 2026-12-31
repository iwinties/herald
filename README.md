# Herald

See who’s at the door without pausing your show. Send “Dinner’s ready” from your phone and get a reply from the TV remote. Herald works over your home network, with or without Home Assistant.

**[Install on your TV](https://herald.tbrkr.co/?ref=github#install)** · [Watch the 90-second demo](https://youtu.be/QezYU7b5qIc) · [See real examples](docs/EXAMPLES.md)

[![Four Herald overlays on one TV (showing Herald Pro features): a package alert, a live porch camera, home energy readings and Quick Controls with a brightness slider.](docs/images/hero-showcase.webp)](docs/EXAMPLES.md)

**[Unreleased](CHANGELOG.md#unreleased)** · [Ten new Pro Looks](docs/STYLES.md#illustrated-looks) pair illustrated cards with matching Quick Controls. Try a **Matcha** tea-leaf panel for your lights or a **Speedway** card for a garage alert.

## Get started

Choose the device you watch on. If you use a streaming stick, install Herald on the stick.

| TV | What you need | Setup |
|---|---|---|
| Android TV or Google TV | Android 8 or later | [Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald) · [Setup](docs/SETUP.md#android-tv-and-fire-tv) |
| Fire TV | Fire OS 7 or 8 | [Install and allow overlays](docs/SETUP.md#amazon-fire-tv) · [Video](https://youtu.be/048NN7V6bC0) |
| Samsung Tizen (Preview) | Tizen 4.0 or later and a free Samsung account | [Set up Samsung](docs/SETUP.md#samsung-tizen) |
| LG webOS (Preview) | webOS TV 22 or later and Developer Mode or Homebrew | [Set up LG](docs/SETUP.md#lg-webos) |

**Android TV or Google TV**

1. Install [Herald from Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald) on your TV. If you use Downloader, enter **7352769** for Standard. [Other install options](docs/SETUP.md#sideload-the-tv-app)
2. Open **Herald → Setup** and allow **Show cards over other apps**.
3. Choose **Test card**, then **Start receiving**.

**Fire TV**

Use the [Fire TV instructions](docs/SETUP.md#amazon-fire-tv) to install Herald and grant overlay permission with Home Assistant or a computer.

**Samsung or LG**

[Add the installer repository to Home Assistant](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald) and choose **Herald Tizen Installer** or **Herald webOS Installer**. Both also work from a computer.

Already installed? Update through Google Play if you installed Herald there. For other editions, [update in place](docs/SETUP.md#updating-herald) to keep your settings, pairings and [original Free limits](docs/MIGRATION.md#keep-your-original-free-limits). [Manage daily updates](docs/SETUP.md#automatic-tv-updates).

[Deutsch](https://herald.tbrkr.co/de?ref=github) · [Français](https://herald.tbrkr.co/fr?ref=github) · [Русский](https://herald.tbrkr.co/ru?ref=github) · [Italiano](https://herald.tbrkr.co/it?ref=github) · [Español](https://herald.tbrkr.co/es?ref=github) · [Nederlands](https://herald.tbrkr.co/nl?ref=github) · [Slovenščina](https://herald.tbrkr.co/sl?ref=github)

### Send from your phone

Get [Herald TV Companion for iPhone or iPad](https://apps.apple.com/app/id6847168187) or [Android phones](https://play.google.com/store/apps/details?id=co.tbrkr.herald.companion). On the same network as your TV, choose **TVs → Add TV** and [pair as Sender](docs/COMPANION.md#pair-a-phone).

Try “Dinner’s ready” with **On my way** as a reply. Select it with the TV remote and check your phone. Sending to one TV and seeing the current reply are free.

### Send from Home Assistant

1. [Install Herald](docs/HOME_ASSISTANT.md#install) from Marketplace (2026.11+) or HACS (2026.10). Restart Home Assistant.
2. [Add your TV](docs/HOME_ASSISTANT.md#add-a-box) in **Settings → Devices & services**. Check that the fingerprints match before entering the code.
3. [Send a test message](docs/HOME_ASSISTANT.md#send-your-first-message) in **Developer tools → Actions**.

[![Open Herald in Home Assistant Marketplace or HACS](https://my.home-assistant.io/badges/hacs_repository.svg)](https://my.home-assistant.io/redirect/hacs_repository/?owner=iwinties&repository=herald&category=integration) [![Add Herald to Home Assistant](https://my.home-assistant.io/badges/config_flow_start.svg)](https://my.home-assistant.io/redirect/config_flow_start/?domain=herald)

### What’s new in 0.15.4

Google Nest WebRTC cameras now connect reliably across Android TV / Fire TV (`0.15.4`), Samsung (`0.6.7`), LG (`0.5.4`, including software video mode) and Home Assistant (`0.15.4`, `#25`); Samsung Tizen `0.6.7` hardens early startup on Tizen 5.0–8.x TVs and Samsung installer `0.1.8` adds privacy-safe launch and port `7979` diagnostics, alongside everything from 0.15.2: ten new built-in illustrated Pro Looks (`Postcard`, `Deep Sea`, `Nocturne`, `Monument`, `Matcha`, `Signal Box`, `Lilac Press`, `Speedway`, `Rosewater`, `Ink Wash`) with matching Quick Controls layouts across Android TV / Fire TV, Samsung, LG and Design Studio, clearer card contrast over video, Google TV replacement-remote detection (`#24`), LG installer `0.1.11`, and [Herald Anywhere](docs/ANYWHERE.md) with Companion `1.2.0`. [0.15.4 notes](CHANGELOG.md#0154)

Since 0.15.1, Android TV and Fire TV expose **Sound** (`None` / `Chime` / custom clip), **Sound volume** and **Video sound** right inside **Categories**, and the TvOverlay listener accepts `ha-tvoverlay_ui`'s empty `POST /notify {}` connection check and numeric-string chip expirations. [0.15.1 notes](CHANGELOG.md#0151)

Since 0.14.1, on LG, a camera no longer turns the programme behind it black: Herald decodes the video itself on webOS 23 and later. In Home Assistant, a TV that turns off can no longer freeze it through remote buttons over ADB. [0.14.1 notes](CHANGELOG.md#0141)

Since 0.14.0, on Android TV and Fire TV with Remote shortcut, what you open with **Hold Back** no longer closes again right away on a slow TV. [0.14.0 notes](CHANGELOG.md#0140)

Since 0.13.1, live view from an `rtsp://` camera on LG no longer stops a few seconds after the picture appears. [0.13.1 notes](CHANGELOG.md#0131)

Since 0.13.0, Quick Controls tiles can show album art, photos, camera snapshots and small graphs, and you edit each tile in a form. A learned remote key can press a tile or run a Home Assistant action without an automation. Cards can show up to three web pages at once. Herald now speaks Slovenian. [0.13.0 notes](CHANGELOG.md#0130)

<details>
<summary>Which Android APK do I need for remote shortcuts?</summary>

Keep your current edition when updating. Downloader codes: **`7352769`** (Standard), **`9414112`** (Remote shortcut), **`9247254`** (Remote Keys add-on).

| TV edition | Best for |
|---|---|
| **Standard** · `herald-<version>.apk` | Cards, cameras, speech and controls without Accessibility, Usage Access or Notification Access. |
| **Remote shortcut** · `herald-<version>-remote-shortcut.apk` | Standard plus optional remote keys (Accessibility), current app (Usage Access) and now-playing metadata (Notification Access). |
| **Herald Remote Keys add-on** · [Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald.remote) or `herald-<version>-remote-keys.apk` | Adds remote keys and Home/Back to **Standard** or **Google Play** via a separate offline Accessibility app. Fire TV uses the APK. Not needed with Remote shortcut. [Setup](docs/SETUP.md#herald-remote-keys-add-on) |

[Installation and permissions](docs/SETUP.md#sideload-the-tv-app) · [Two-minute setup video](https://youtu.be/w-hY7ra9Dtk)

</details>

## Highlights

- **Someone at the door?** [Show a live camera](https://herald.tbrkr.co/doorbell-camera-on-tv?ref=github) and reply with the remote (or from [your phone](docs/CAMERAS.md#ring-your-phones-too) with Pro), [move the camera to another TV](docs/CAMERAS.md#move-a-camera-to-another-tv) with Pro, or [auto-show the porch with Frigate](docs/CAMERAS.md#show-the-porch-while-someone-is-there). [LG playback settings](docs/HOME_ASSISTANT.md#camera-playback-on-lg-webos)
- **Movie starting?** [Dim a light](docs/QUICK_CONTROLS.md) from Quick Controls, [toggle any card](examples/home-assistant.md#toggle-an-image-or-info-card) with one press, or pause routine alerts in [Viewing modes](docs/HOME_ASSISTANT.md#viewing-modes).
- **Laundry running?** [Keep a countdown chip on screen](docs/HOME_ASSISTANT.md#blueprints) while you watch.

[Try TV recipes](https://herald.tbrkr.co/recipes) · [Design a Look](https://herald.tbrkr.co/editor?ref=github) · [Browse themes](https://herald.tbrkr.co/themes)

[Studio privacy](docs/PRIVACY.md#private-studio-examples) · When private review is enabled, Studio saves valid drafts/exports for up to 30 days for maintainer review. Choose **Keep local** before editing to keep drafts on-device.

<a id="highlight-reel"></a>

<details>
<summary>Watch the one-minute highlight reel</summary>

![Herald in action (includes Herald Pro features), from a dimmer and doorbell camera to a four-camera wall, dashboard, Metrics card and scrolling ticker.](docs/images/highlights.webp)

[Download 13-second GIF](docs/images/herald-demo.gif) · [Download 720p video](docs/images/highlights.mp4)

</details>

<a id="free-core--optional-herald-pro"></a>

## Free and Herald Pro

**Free** includes unlimited local alerts, live cameras, animated GIFs and announcements on TVs and Cast speakers.

**[Herald Pro](https://herald.tbrkr.co/?ref=github#pro)** costs **$5.99 once for your household**. Try [Cinema](https://herald.tbrkr.co/recipes#cinema), [Quick Controls](https://herald.tbrkr.co/recipes#controls) or a [camera tour](https://herald.tbrkr.co/recipes#watch) with sample data.

**Herald Complete** adds a reply inbox, multi-TV sending and advanced editing on mobile. TV Pro purchases before January 1, 2027 (00:00 UTC) include Complete. Supporter Edition ($19.99 once, where offered) always includes both. [Check your access](https://herald.tbrkr.co/support?ref=github).

<details>
<summary>Compare Free and Pro features</summary>

| Feature | New Free TV | Herald Pro adds |
|---|---|---|
| [Cameras](docs/CAMERAS.md) | PiP, manual switching (16 sources), preload-next and 4 simultaneous wall feeds | [Saved tours](docs/CAMERAS.md#saved-camera-tours), rotation/paging, preload-all, up to 9 wall feeds and [Follow motion](docs/HOME_ASSISTANT.md#follow-motion) |
| Card & monitor buttons | 2 total, including Expand and Dismiss | Up to 6 actions or 4 Companion replies, per-feed layouts |
| Status chips | 3 in addition to Quick Controls | Up to 12 |
| [Quick Controls](docs/QUICK_CONTROLS.md) | 2 active controls on one panel | Up to 10 controls, 8 saved panels, grid layout, [pictures and graphs](docs/QUICK_CONTROLS.md#pictures-and-graphs-pro), and vacuum, valve, timer, automation, humidifier, water heater and person tiles |
| [Viewing modes](docs/HOME_ASSISTANT.md#viewing-modes) | Ordinary alerts, Quiet Hours and DND | Cinema, Gaming, Guest, Night, safe zones, grouped alerts and pause delivery |
| Remote keys | 1 shortcut to HUD or monitor | Up to 16 keys (press, hold, double press) that run Quick Controls tiles, Home Assistant and Herald actions or automations |
| TV in Home Assistant | Local `media_player`, app list, per-TV audio entities | App launch, deep links, playback and volume control, [pinned web pages](docs/HOME_ASSISTANT.md#pinned-web-pages) |
| [All 84 Looks](https://herald.tbrkr.co/#looks) | 10 built-in Looks, 3 saved custom Looks, Google Fonts | 32 custom slots, 74 Pro Looks ([40 sculpted](docs/STYLES.md#sculpted-looks), effects, patterns, stripes, blur, dashboards, Metrics) |
| [Typography](docs/STYLES.md#individual-typography) | Shared font, weight and size | Per-role title, message, button and chip typography |
| Design Studio | Unlimited previews/YAML; 1 HA import + 1 phone import per TV (24 h edit window) | Unlimited imports and theme sharing |

Companion allows two replies on a new Free TV. Expanding a phone photo doesn’t use a reply slot. [Check the limits on an older installation](docs/MIGRATION.md#keep-your-original-free-limits) or [see how Free imports work](docs/QUICK_CONTROLS.md#free-import-and-custom-look-policy).

</details>

## Guides

| I want to… | Start here |
|---|---|
| Set up a TV | [Install or update](docs/SETUP.md) · [Pair a phone](docs/COMPANION.md) · [Herald Anywhere](docs/ANYWHERE.md) · [Move from another app](docs/MIGRATION.md) · [Watch a guide](https://herald.tbrkr.co/videos) |
| Automate with Home Assistant | [Integration settings](docs/HOME_ASSISTANT.md#what-the-integration-provides) · [Automations](examples/home-assistant.md) · [Actions](docs/HA_ACTIONS.md) · [REST commands](examples/ha-rest-command.yaml) |
| Customize my TV | [Quick Controls](docs/QUICK_CONTROLS.md) · [Announcements and voices](docs/VOICE.md) · [Design Studio](https://herald.tbrkr.co/editor?mode=direct&ref=github) |
| Use another service | [Standalone](docs/STANDALONE.md) · [Google & Apple Home](docs/GOOGLE_APPLE_HOME.md) · [ntfy](docs/NTFY.md) · [MQTT](docs/MQTT.md) · [Other hubs](docs/WITHOUT_HOME_ASSISTANT.md) |
| Write a script | [Shell examples](examples/curl.md) · [HTTPS API](docs/API.md) · [Companion protocol](docs/COMPANION.md#local-api) · [TvOverlay compatibility](docs/COMPAT.md) |

[Changelog](CHANGELOG.md) · [Companion apps](https://herald.tbrkr.co/companion?ref=github) · [Privacy](docs/PRIVACY.md) · [Contributing](CONTRIBUTING.md) · [Apache 2.0](LICENSE)

[Discussions](https://github.com/iwinties/herald/discussions) · [Installation feedback](https://github.com/iwinties/herald/issues/1) · [Report a bug or request a feature](https://github.com/iwinties/herald/issues/new/choose)
