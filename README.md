# Herald

See the doorbell camera while your show keeps playing. Send a question from your phone and get an answer from the TV remote. Herald puts alerts and controls over other apps on Android TV, Google TV and compatible Fire TV devices, with previews for Samsung Tizen and LG webOS TVs.

**[Install on your TV](https://herald.tbrkr.co/?ref=github#install)** · [Watch the 90-second demo](https://youtu.be/QezYU7b5qIc) · [See real examples](docs/EXAMPLES.md)

[![Four Herald overlays on one TV (showing Herald Pro features): a package alert, a live porch camera, home energy readings and Quick Controls with a brightness slider.](docs/images/hero-showcase.webp)](docs/EXAMPLES.md)

## Get started

| Platform | Status | Version | Install |
|---|---|---|---|
| **Android TV / Google TV** (Android 8+) | Stable | `0.11.1` | [Downloader, APK or ADB](docs/SETUP.md#android-tv-and-fire-tv) |
| **Amazon Fire TV** (Fire OS 7 and 8) | Stable | `0.11.1` | [Fire TV steps](docs/SETUP.md#amazon-fire-tv) |
| **Samsung Tizen 9.0+** | Preview | `0.4.0` | [Home Assistant add-on, desktop app or Docker (installer `0.1.2`)](docs/SETUP.md#samsung-tizen) |
| **Samsung Tizen 4.0-8.x** (2018 and newer) | Preview | `0.4.0` | [Same `0.1.2` installer, `tizen40` package](docs/SETUP.md#samsung-tizen) |
| **LG webOS** (Overlay & Store Preview) | Preview, not yet tested on LG TVs | `0.2.1` | [Home Assistant add-on, Docker or rooted TV (installer `0.1.7`)](docs/SETUP.md#lg-webos) |

**Android TV or Google TV** (Android 8 or later) · Install **Downloader by AFTVnews** from Google Play on the TV. Enter **`7352769`** for Standard and choose **Install**. If asked, allow Downloader to install apps. You can turn that permission off after installation.

You can also [download the APK](https://herald.tbrkr.co/dl/standard) or [install with ADB](docs/SETUP.md#install-with-adb).

1. Open **Herald → Setup**. Allow **Show cards over other apps**.
2. Choose **Test card**. When the card appears, choose **Start receiving**.
3. Pick a sender below. The TV and sender need to be on the same local network.

**Fire TV** · [Follow the Fire TV steps](https://herald.tbrkr.co/fire-tv-notifications?ref=github) or [watch the walkthrough](https://youtu.be/048NN7V6bC0). Fire OS 7 and 8 need a separate permission step. Fire OS 6 and earlier and Vega OS cannot run Herald.

**Samsung Tizen and LG webOS (Preview)** · Install Herald with a free installer. In Home Assistant, [add the Herald add-on repository](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald) in one click, then install **Herald Tizen Installer** or **Herald webOS Installer**. Without Home Assistant, use the [Tizen desktop app or Docker](docs/SETUP.md#samsung-tizen) or the [webOS CLI or Docker](docs/SETUP.md#lg-webos).

**Android TV and Fire TV updates** · With **TV app updates (ADB)** enabled in Home Assistant, sideloaded Standard and Remote shortcut editions [update daily by default](docs/SETUP.md#automatic-tv-updates). This includes existing connections and published prereleases. You can switch individual TVs to manual updates. Always update in place so existing TVs [keep their original Free limits](docs/MIGRATION.md#keep-your-original-free-limits).

**Samsung and LG updates** · Current installers (**Samsung `0.1.2`**, **LG `0.1.7`**) warn before any removal or reinstall that could erase original Free limits, settings and pairings. Daily updates (default on since installer `0.1.1` / `0.1.2`) [update eligible TVs automatically](docs/SETUP.md#automatic-tv-updates), including existing installations and published prereleases. Leave the installer running, or turn updates off for individual TVs.

**Store timing** · GitHub APKs (`0.11.1`), the Home Assistant integration (`0.11.1`) and sideloaded Smart TV packages (`0.4.0` Samsung, `0.2.1` LG) publish together here. Google Play TV updates and Herald TV Companion updates on the App Store and Google Play roll out on each store’s own review schedule. The Herald Remote Keys add-on ships on GitHub releases. Samsung Tizen and LG webOS are sideloaded previews; LG Store Preview is card-only and is not yet listed in the LG Content Store.

[Deutsch](https://herald.tbrkr.co/de?ref=github) · [Français](https://herald.tbrkr.co/fr?ref=github) · [Русский](https://herald.tbrkr.co/ru?ref=github) · [Italiano](https://herald.tbrkr.co/it?ref=github) · [Español](https://herald.tbrkr.co/es?ref=github)

### Send from Home Assistant

1. [Install the matching integration](docs/HOME_ASSISTANT.md#install) from Marketplace (2026.11 or later) or HACS (2026.10). Restart Home Assistant.
2. Open **Settings → Devices & services** and [add your TV](docs/HOME_ASSISTANT.md#add-a-box). Compare the fingerprint on both screens. Enter the six-digit code only if they match.
3. For that TV, open **Configure → Design Studio → Starter YAML**. [Send the sample laundry card](docs/HOME_ASSISTANT.md#starter-yaml) from **Developer tools → Actions → YAML mode**. Your TV is already selected.

[![Open Herald in Home Assistant Marketplace or HACS](https://my.home-assistant.io/badges/hacs_repository.svg)](https://my.home-assistant.io/redirect/hacs_repository/?owner=iwinties&repository=herald&category=integration) [![Add Herald to Home Assistant](https://my.home-assistant.io/badges/config_flow_start.svg)](https://my.home-assistant.io/redirect/config_flow_start/?domain=herald)

### Send from your phone

Install Herald TV Companion on [iPhone or iPad](https://apps.apple.com/app/id6847168187) or [Android on Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald.companion). You can explore **Sample Mode** before pairing a TV. When ready, open **Pairing & clients → Connect a phone** on Android TV or Fire TV (or open Herald on Samsung or LG to check the TV’s IP and port), [pair as Sender](docs/COMPANION.md#pair-a-phone) and try “Dinner’s ready” with **On my way** (up to 2 choices on a new Free TV, 4 on Original Free or Pro). Checking the current reply is Free, and the phone app is free for one TV. On Fire TV, [allow overlays first](docs/SETUP.md#first-run-setup-and-overlay-permission) with Home Assistant or a computer.

### Try what’s new in 0.11

[LG webOS startup, remote and camera improvements in 0.11.1](CHANGELOG.md#0111)

- **Preview in your browser first (no TV needed):** Try [Cinema starter](https://herald.tbrkr.co/recipes#cinema), [two-control Quick Controls](https://herald.tbrkr.co/recipes#controls) and [Three-camera watch](https://herald.tbrkr.co/recipes#watch). These are local, preview-only demos with sample data; check for **Viewing mode**, **Saved panels** and **Camera tours** on your updated TV (`0.11.1` / Samsung `0.4.0` / LG `0.2.1`) and integration before setting up automations.
- **With a phone alone (no Home Assistant):** Pair a phone as **Sender** to send a card and check its current reply for free, or pair the TV owner’s phone as **Manager** to save cameras, switch **Viewing mode** (Cinema, Gaming, Night, Guest, Auto or Normal) and start a saved TV camera tour with TV Pro. Exiting Guest and returning to Normal stay Free. [Phone shortcuts guide](docs/COMPANION.md#switch-modes-panels-and-camera-tours)
- **With Home Assistant (`0.11.1`):** Update the integration to `0.11.1` and restart. Explicitly target one TV to link playback and send a pause-waiting reminder in [Viewing modes](docs/HOME_ASSISTANT.md#viewing-modes), save and link a Movie panel under **Configure → Saved panels** ([guide](docs/QUICK_CONTROLS.md#saved-panels)), or create and run a tour under **Configure → Camera tours** ([guide](docs/CAMERAS.md#saved-camera-tours)).

<details>
<summary>Which APK do I need for remote shortcuts?</summary>

Keep your current edition when updating. In Downloader, use **`9414112`** for Remote shortcut or **`9247254`** for the Remote Keys add-on.

| TV edition | Which APK should I use? |
|---|---|
| **Standard** · `herald-<version>.apk` | Start here for cards, cameras and controls. This edition omits Accessibility, Usage Access and Notification Access. |
| **Remote shortcut** · `herald-<version>-remote-shortcut.apk` | Choose this for remote keys or Home and Back commands (Accessibility), the current app (Usage Access) or media details and artwork (Notification Access). Each permission is optional. |
| **Herald Remote Keys add-on** · `herald-<version>-remote-keys.apk` | Add remote keys and Home and Back commands to **Standard** or an existing **Google Play** installation. This separate app holds the Accessibility permission, has no internet access and talks only to Herald on the TV. You don’t need it with Remote shortcut. [Set up the add-on](docs/SETUP.md#herald-remote-keys-add-on) |

[Installation and permissions](docs/SETUP.md#sideload-the-tv-app) · [Two-minute setup video](https://youtu.be/w-hY7ra9Dtk)

</details>

## Highlights

- **Someone at the door?** [Show a live camera](https://herald.tbrkr.co/doorbell-camera-on-tv?ref=github) and choose a reply with the remote. Or [show the porch while someone is there](docs/CAMERAS.md#show-the-porch-while-someone-is-there) with Frigate.
- **Movie starting?** [Dim a light](docs/QUICK_CONTROLS.md) from Quick Controls. With Pro, assign a remote button to a whole movie scene.
- **Laundry still running?** [Keep a countdown on screen](docs/HOME_ASSISTANT.md#blueprints) while you watch.

[Try the TV recipes](https://herald.tbrkr.co/recipes.html) · [Design a Look](https://herald.tbrkr.co/editor.html?ref=github) · [Browse themes](https://herald.tbrkr.co/themes.html)

**[Studio privacy](docs/PRIVACY.md#private-studio-examples)** · When private review is available, Studio automatically saves valid drafts and exports for the maintainer for up to 30 days. These can include Home Assistant entity IDs, actions, messages, spoken replies and original pattern images. Choose **Keep local** before editing to keep your drafts on this device.

## Highlight reel

<details>
<summary>Watch the one-minute demo</summary>

![Herald in action (includes Herald Pro features), from a dimmer and doorbell camera to a four-camera wall, dashboard, Metrics card and scrolling ticker.](docs/images/highlights.webp)

[Download the 13-second GIF](docs/images/herald-demo.gif) · [Download the full 720p video](docs/images/highlights.mp4)

</details>

<a id="free-core--optional-herald-pro"></a>

## Free and Herald Pro

**Free** includes unlimited local notifications, live cameras, animated GIFs and announcements on TVs and Cast speakers. Check the [limits on your TV](docs/MIGRATION.md#keep-your-original-free-limits). If you used Herald before these limits changed, updating in place keeps the original Free limits on that TV.

**Try movie night.** In [Cinema starter](https://herald.tbrkr.co/recipes#cinema), let a laundry reminder wait for a pause while the doorbell appears silently above the subtitles. Then [switch to movie controls](https://herald.tbrkr.co/recipes#controls) or [try a three-camera tour](https://herald.tbrkr.co/recipes#watch). These local, preview-only demos use sample data and never change a real TV. Check for **Viewing mode**, **Saved panels** and **Camera tours** on your TV (`0.11.1`, Samsung `0.4.0` or LG `0.2.1`) and in the integration before setting up the automations.

**[Herald Pro](https://herald.tbrkr.co/?ref=github#pro)** costs **$5.99 once for your whole household**. Try **Herald Pro → Preview Pro Looks** or **Try a sample room** on the TV. If you installed the APK, choose **Activate by phone** and scan the QR code. On the Google Play edition (when installed from Google Play), choose **Buy Herald Pro**. Home Assistant can share the license with your other paired TVs. Herald checks it offline.

**Using the phone app?** Buy Herald Pro before January 1, 2027 (00:00 UTC) and you keep **Herald Complete** on mobile. Pair an eligible TV to unlock the reply inbox, multi-TV sending and advanced phone editing. Checking your current reply stays Free. You can use [Manager shortcuts](docs/COMPANION.md#switch-modes-panels-and-camera-tours) with TV Pro. **Supporter Edition** ($19.99 once, where offered) always includes both and helps fund development. [Check your access](https://herald.tbrkr.co/support?ref=github).

<details>
<summary>Compare Free and Pro features</summary>

| Feature | New Free TV | Herald Pro adds |
|---|---|---|
| [Cameras](docs/CAMERAS.md) | Picture-in-picture, manual switching among 16 sources, preload-next where supported and up to 4 simultaneous wall feeds | [Saved tours](docs/CAMERAS.md#saved-camera-tours), automatic rotation and paging, preload-all on compatible feeds, up to 9 wall feeds and [Follow motion](docs/HOME_ASSISTANT.md#follow-motion) |
| Card and monitor buttons | 2 total, including Expand and Dismiss. Companion can offer 2 answers. | Up to 6 actions or 4 Companion answers, plus separate layouts for individual feeds |
| Status chips | 3 in addition to Quick Controls | Up to 12 |
| [Quick Controls](docs/QUICK_CONTROLS.md) | 2 active controls on one panel | Up to 10 controls, 8 saved panels, grid layout and live adjustments |
| [Viewing modes](docs/HOME_ASSISTANT.md#viewing-modes) | Ordinary alerts, Quiet Hours and Do Not Disturb | Cinema, Gaming, Guest and Night, protected screen areas, grouped alerts and delivery at a pause |
| Remote keys | One shortcut to Quick Controls or a camera monitor | Up to 16 keys with press, hold and double-press actions, including Home Assistant triggers |
| TV in Home Assistant | A local `media_player` and app list. Remote shortcut can also report the current app and what’s playing. | Open apps and deep links, control playback or change volume |
| [Try all 74 Looks](https://herald.tbrkr.co/#looks) | 10 built-in Looks, 3 saved custom Looks, Google Fonts and colors with transparency | 32 custom slots and 64 more Looks including [30 sculpted Looks](docs/STYLES.md#sculpted-looks), [16 background effects and five button finishes](docs/STYLES.md#background-light), [patterns and stripes](docs/STYLES.md#patterns-and-stripes), [drawn or imported tiles](docs/STYLES.md#draw-or-import-a-pattern), gradients, blur, edge glow, dashboards, web pages and live Metrics cards with up to 6 rows |
| [Typography](docs/STYLES.md#individual-typography) | Shared font, weight and size, the Google Fonts picker and tooltip settings | Separate fonts, weights and sizes for titles, messages, button labels and chip text |
| Design Studio | Unlimited previews and YAML copies. One Home Assistant import per installation for a Look or panel, plus one phone import per TV | Unlimited imports on Pro TVs and theme sharing |

Remote keys and the Home and Back commands need Android Accessibility, either in the Remote shortcut edition or in the [Herald Remote Keys add-on](docs/SETUP.md#herald-remote-keys-add-on) next to Standard or Google Play. Every edition can [open the HUD or focus a camera from a remote mapper](docs/SETUP.md#open-the-hud-from-a-remote-mapper) without Accessibility.

TVs that already ran Herald before `0.11.0` (Samsung `0.4.0`, LG `0.2.0`) keep their [original Free limits](docs/MIGRATION.md#keep-your-original-free-limits) across in-place updates (12 status chips, 3 Quick Controls, 32 custom Look slots, 4 card or monitor buttons, 4 phone answers, 9 wall feeds, automatic rotation, timed paging and preload-all). Viewing modes, 8 saved panels and 8 saved camera tours require TV Pro on every TV.

Your first successful import of a Free design includes 24 hours of adjustments on the same TV. Keep its name and type the same. Samsung shares the phone and direct API allowance. LG counts them separately. Deleting a Look frees space and keeps the import record. [Free import and custom Look policy](docs/QUICK_CONTROLS.md#free-import-and-custom-look-policy).

</details>

## Guides

- [Try six editable Quick Controls panels](docs/QUICK_CONTROLS.md#try-a-sculpted-panel) · [Watch the setup videos](https://herald.tbrkr.co/videos)
- **Home Assistant** · [Features](docs/HOME_ASSISTANT.md#what-the-integration-provides) · [Automations and dashboards](examples/home-assistant.md) · [REST commands](examples/ha-rest-command.yaml) · [Voices and caching](docs/VOICE.md)
- **Other setups** · [Use Herald on its own](docs/STANDALONE.md) · [Google Home and Apple Home](docs/GOOGLE_APPLE_HOME.md) · [ntfy](docs/NTFY.md) · [Switch from TvOverlay, PiPup or Notifications for Android TV](docs/MIGRATION.md)
- **MQTT** · [Topics and replies](docs/MQTT.md) · [Recipes for Homey, openHAB, ioBroker, Node-RED, Jeedom and Hubitat](docs/WITHOUT_HOME_ASSISTANT.md). These follow the hubs’ documentation and haven’t been tested on real hubs.
- **Build your own** · [Make a request in Studio](https://herald.tbrkr.co/editor.html?mode=direct&ref=github) · [Shell examples](examples/curl.md) · [Local HTTPS API](docs/API.md) · [Companion protocol](docs/COMPANION.md) · [TvOverlay compatibility](docs/COMPAT.md) · [Build from source](CONTRIBUTING.md)
- [0.11.0 changes and upgrade notes](CHANGELOG.md#0110) · [Companion apps](https://herald.tbrkr.co/companion?ref=github) · [Privacy policy](docs/PRIVACY.md) · [Apache License 2.0](LICENSE)

[Ask a question or share your setup](https://github.com/iwinties/herald/discussions) · [Tell us how installation went](https://github.com/iwinties/herald/issues/1) · [Report a bug or request a feature](https://github.com/iwinties/herald/issues/new/choose)
