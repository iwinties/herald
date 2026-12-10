# Herald

Herald shows notifications, live cameras, Quick Controls, and Home Assistant Lovelace cards over the app you’re watching on Android TV or Google TV. See who rang the doorbell, toggle lights or step your thermostat with the TV remote, or float a Lovelace weather/solar view over live TV.

**[herald.tbrkr.co — Live Showcase, Looks Gallery & Herald Pro](https://herald.tbrkr.co)** · [Explore visual examples](docs/EXAMPLES.md) · [Set up HUD Quick Controls](docs/QUICK_CONTROLS.md) · [Home Assistant recipes](examples/home-assistant.md)

[![Herald running four simultaneous overlays on Android TV: Glass package notification, Cinema PiP Front Porch doorbell feed, Terminal Home Energy Metrics, and Pro Quick Controls panel with brightness slider](docs/images/hero-showcase.webp)](docs/EXAMPLES.md)

## Highlight reel

<details>
<summary>Watch the 1-minute highlight reel on GitHub (or open the 13s shareable GIF)</summary>

![Multi-corner Looks, live Quick Controls dimmers and camera pop, Doorbell PiP fullscreen expand, 4-camera security wall, Home Assistant Lovelace Web and live Metrics cards, multi-camera switching, and scrolling On Air ticker](docs/images/highlights.webp)

[Download 13s shareable GIF (`herald-demo.gif`)](docs/images/herald-demo.gif) · [Download full 720p MP4 reel (`highlights.mp4`)](docs/images/highlights.mp4)

</details>

[Live showcase & Herald Pro (`herald.tbrkr.co`)](https://herald.tbrkr.co) · [Explore the visual examples](docs/EXAMPLES.md) · [Set up HUD Quick Controls](docs/QUICK_CONTROLS.md) · [Use the Home Assistant recipes](examples/home-assistant.md)

### Free core & optional Herald Pro

Everything in Herald’s core is **free and open source (Apache 2.0)**: unlimited local notifications, live cameras and multi-cam walls, Cast & TV voice announcements, TV state in Home Assistant (current app, now playing, artwork), 10 built-in Looks plus custom Looks & Google Fonts, one remote shortcut key, and HUD Quick Controls for up to **3 entities**.

**[Herald Pro](https://herald.tbrkr.co/#pro)** ($5.99 one-time — covers every TV in your home, verified offline with no subscription) unlocks **embedded Home Assistant Lovelace / Web dashboard cards**, **configurable native Metrics cards**, **Quick Controls for up to 10 entities** with a 2-column grid, custom panel dock styling & live dimmer/thermostat stepping, **TV app launch & media/volume controls**, **up to 16 learnable remote keys with Home Assistant triggers**, **monitor feed switching & Follow motion**, **14 extra Pro Looks**, and extra visual effects (backdrop blur, gradients, corner brackets, and edge glow). Activate in seconds by scanning a QR code on one TV — Home Assistant syncs Pro to all other paired TVs automatically.

### Get started

1. **Install the TV app.** Choose **Herald** from the [latest release](https://github.com/iwinties/herald/releases/latest). Choose **Herald with remote shortcut** if you want to open the HUD or recall a camera with the remote while watching another app. [Sideloading and permissions](docs/SETUP.md#sideload-the-tv-app) · [ADB install](docs/SETUP.md#install-with-adb)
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

[herald.tbrkr.co](https://herald.tbrkr.co) · [0.7.5 changes and upgrade notes](CHANGELOG.md#075) · [Build from source](CONTRIBUTING.md) · [Privacy policy](docs/PRIVACY.md) · [Apache License 2.0](LICENSE)
