# Herald

Herald puts Home Assistant on Android TV and Google TV, right over whatever you are watching. Map unused buttons on your TV remote to trigger Home Assistant scenes, pop up doorbell cameras with quick spoken replies, track and control the TV locally, or float Lovelace and sensor cards on screen.

**[herald.tbrkr.co (Live Showcase, Looks Gallery & Herald Pro)](https://herald.tbrkr.co/?ref=github)** · [Visual examples](docs/EXAMPLES.md) · [HUD Quick Controls](docs/QUICK_CONTROLS.md) · [Home Assistant recipes](examples/home-assistant.md)

[![Herald running four simultaneous overlays on Android TV: Glass package notification, Cinema PiP Front Porch doorbell feed, Terminal Home Energy Metrics, and Pro Quick Controls panel with brightness slider](docs/images/hero-showcase.webp)](docs/EXAMPLES.md)

### Highlights

- **[Design Studio](https://herald.tbrkr.co/editor.html?ref=github) and [theme gallery](https://herald.tbrkr.co/themes.html).** Customize a notification or Quick Controls panel in your browser. Try the included Looks, compare fonts, and drag gradient stops. [Apply through Home Assistant](docs/QUICK_CONTROLS.md#design-a-layout-in-your-browser). Editing is free. Two imports of Free designs are included per HA installation, each with a 24-hour adjustment window. Pro on the TV unlocks custom gradients, unlimited imports and sharing by theme code.

- **Programmable remote trigger keys & Quick Controls.** Teach Herald spare color or app buttons on your TV remote with separate press, hold, and double-press actions. Tap Red for a Movie Night scene, double-press to toggle the porch light, or hold Back to open Quick Controls and slide dimmers or thermostats from the couch.
- **Doorbell cameras, camera walls & Follow motion.** Show live UniFi, Frigate, Ring, RTSP, or MJPEG feeds over any app. Turn on doorbell answer mode to pause playback and send quick spoken replies to a door speaker, or let a Pro camera monitor switch automatically to whichever camera sees motion.
- **Local TV state & control in Home Assistant.** Every paired TV exposes `media_player.<tv>` for free, while foreground app tracking and now-playing artwork come from the remote-shortcut edition (`herald-<version>-remote-shortcut.apk`). Herald Pro adds app launch, deep links, and media or volume commands, backed by built-in Home Assistant repairs for camera failures and ADB restarts.
- **Lovelace cards, native Metrics & 24 Looks.** Float any Home Assistant dashboard or a 6-row live sensor card over video. Includes 10 free Looks, 14 Pro Looks, custom Google Fonts, `#AARRGGBB` alpha colors, and animated GIFs.
- **Local-only & drop-in migration.** Listed in the HACS default catalog, and also works over MQTT, ntfy, or local HTTPS. Moving from TvOverlay, PiPup, or Notifications for Android TV? See the [migration guide](docs/MIGRATION.md) and built-in TvOverlay compatibility listener.

## Highlight reel

<details>
<summary>Watch the 1-minute highlight reel on GitHub (or open the 13s shareable GIF)</summary>

![Multi-corner Looks, live Quick Controls dimmers and camera pop, Doorbell PiP fullscreen expand, 4-camera security wall, Home Assistant Lovelace Web and live Metrics cards, multi-camera switching, and scrolling On Air ticker](docs/images/highlights.webp)

[Download 13s shareable GIF (`herald-demo.gif`)](docs/images/herald-demo.gif) · [Download full 720p MP4 reel (`highlights.mp4`)](docs/images/highlights.mp4)

</details>

[Live showcase & Herald Pro (`herald.tbrkr.co`)](https://herald.tbrkr.co/?ref=github) · [Visual examples](docs/EXAMPLES.md) · [HUD Quick Controls](docs/QUICK_CONTROLS.md) · [Home Assistant recipes](examples/home-assistant.md)

### Free core & optional Herald Pro

- **Free core (Apache 2.0):** unlimited local notifications, animated GIFs, live doorbell PiP with answer mode and quick replies, multi-camera walls, Cast and TV voice announcements, local TV `media_player` in Home Assistant (plus current app and now-playing artwork on the remote-shortcut edition), 10 built-in Looks plus custom Looks and Google Fonts, 1 remote key for the HUD or a camera monitor, and HUD Quick Controls for up to **3 entities**.
- **[Herald Pro](https://herald.tbrkr.co/?ref=github#pro) ($5.99 one-time, covers every TV in your home, verified offline with no subscription):** **up to 16 learnable remote keys with Home Assistant triggers** (press, hold, double press), **TV app launch, deep links, and media/volume controls**, **monitor feed switching and Follow motion**, **embedded Lovelace and web dashboard cards**, **configurable 6-row native Metrics cards**, **Quick Controls for up to 10 entities** (2-column grid, custom room docks, live dimmer/thermostat stepping), and **14 extra Pro Looks** with blur, gradients, corner brackets, and edge glow. Scan a QR code on one TV to activate; Home Assistant syncs Pro to your other paired TVs automatically.

### Get started

1. **Install the TV app.** Choose **Herald** (`herald-<version>.apk`) from the [latest release](https://github.com/iwinties/herald/releases/latest) for most TVs; it omits Accessibility, Usage Access, and Notification Access for cleaner sideloading. Choose **Herald with remote shortcut** (`herald-<version>-remote-shortcut.apk`) if you want learnable remote trigger keys, a physical remote shortcut for the HUD or a camera, `home`/`back` media commands, or local TV foreground-app and now-playing tracking. [Sideloading and permissions](docs/SETUP.md#sideload-the-tv-app) · [ADB install](docs/SETUP.md#install-with-adb)
2. **Start receiving.** In **Herald → Setup**, allow cards over other apps, try **Test card**, then select **Start receiving**.
3. **Connect a sender.** For Home Assistant, [install the integration and pair your TV](docs/HOME_ASSISTANT.md#install). To send a message from your phone, [subscribe the TV to an ntfy topic](docs/NTFY.md). For your own scripts, start with the [first curl requests](examples/curl.md). When pairing, compare the fingerprint on the TV before entering the code.

   [![Open Herald in your Home Assistant Marketplace](https://my.home-assistant.io/badges/hacs_repository.svg)](https://my.home-assistant.io/redirect/hacs_repository/?owner=iwinties&repository=herald&category=integration) [![Add the Herald integration to Home Assistant](https://my.home-assistant.io/badges/config_flow_start.svg)](https://my.home-assistant.io/redirect/config_flow_start/?domain=herald)

   Then start from a ready-made [blueprint](docs/HOME_ASSISTANT.md#blueprints): a doorbell or motion camera with quick replies, phone notifications, Now Playing or timers, and with Herald Pro a motion-following camera monitor, a live sensor card, or a dashboard you can open from the remote.

| Connect with | Guide |
|---|---|
| Local HTTPS clients | [Routes, bounds and event stream](docs/API.md) |
| ntfy subscribers | [Topics, credentials and per-topic speech](docs/NTFY.md) |
| MQTT clients or HA MQTT discovery | [Topics and broker setup](docs/MQTT.md) |
| Home Assistant, including Cast speakers | [Install and pair](docs/HOME_ASSISTANT.md#install) · [Integration features](docs/HOME_ASSISTANT.md#what-the-integration-provides) · [HUD Quick Controls](docs/QUICK_CONTROLS.md) · [Dashboard and automation examples](examples/home-assistant.md) · [REST commands](examples/ha-rest-command.yaml) |
| Box voice, Piper and other Home Assistant voices | [Voice setup and caching](docs/VOICE.md) |
| Moving from TvOverlay, PiPup or Notifications for Android TV | [Migration guide](docs/MIGRATION.md) · [TvOverlay compatibility listener](docs/COMPAT.md) |

Questions, setups and ideas go in [Discussions](https://github.com/iwinties/herald/discussions). Tried Herald? [Tell us which TV you used and how far you got](https://github.com/iwinties/herald/issues/1). You can also [report a bug or request a feature](https://github.com/iwinties/herald/issues/new/choose).

[herald.tbrkr.co](https://herald.tbrkr.co/?ref=github) · [0.7.7 changes and upgrade notes](CHANGELOG.md#077) · [Build from source](CONTRIBUTING.md) · [Privacy policy](docs/PRIVACY.md) · [Apache License 2.0](LICENSE)
