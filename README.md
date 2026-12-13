# Herald

See who’s at the door, dim the lights or check a timer without leaving your show. Herald puts Home Assistant cards and controls over the app you’re watching on Android TV or Google TV.

[Explore Herald](https://herald.tbrkr.co/?ref=github) · [See it on TV](docs/EXAMPLES.md) · [Design a Look](https://herald.tbrkr.co/editor.html?ref=github) · [Browse themes](https://herald.tbrkr.co/themes.html)

[![Four Herald overlays on one TV. A package alert, a live porch camera, home energy readings and Quick Controls with a brightness slider.](docs/images/hero-showcase.webp)](docs/EXAMPLES.md)

**New in 0.7.8** · [Try the front door camera in Design Studio](https://herald.tbrkr.co/editor.html?mode=yaml&ref=github). Give the remote a **Leave it** button, preview the result and copy the Home Assistant YAML. You can try it free without installing anything. [See the examples](docs/EXAMPLES.md#try-herald-078) or [copy plain YAML for all ten blueprint workflows](examples/automations.md).

## Get started

1. **Install Herald.** Choose an APK from the [latest release](https://github.com/iwinties/herald/releases/latest). Both editions work with Free and Pro. [Install on your TV](docs/SETUP.md#sideload-the-tv-app) or [use ADB](docs/SETUP.md#install-with-adb).
2. **Try a card.** On your TV, open **Herald → Setup**. Turn on **Show cards over other apps**, choose **Test card**, then **Start receiving**.
3. **Pair Home Assistant.** [Install Herald from Marketplace or HACS](docs/HOME_ASSISTANT.md#install) and add your TV. Check that the fingerprints match before you enter the code. To check the connection, choose [**Configure → Test connection**](docs/HOME_ASSISTANT.md#test-the-tv-connection).

[![Open Herald in Home Assistant Marketplace or HACS](https://my.home-assistant.io/badges/hacs_repository.svg)](https://my.home-assistant.io/redirect/hacs_repository/?owner=iwinties&repository=herald&category=integration) [![Add Herald to Home Assistant](https://my.home-assistant.io/badges/config_flow_start.svg)](https://my.home-assistant.io/redirect/config_flow_start/?domain=herald)

| TV edition | Which APK should I use? |
|---|---|
| **Standard** · `herald-<version>.apk` | Start here for cards, cameras and controls. This edition omits Accessibility, Usage Access and Notification Access. |
| **Remote shortcut** · `herald-<version>-remote-shortcut.apk` | Choose this for remote keys or Home and Back commands (Accessibility), the current app (Usage Access) or media details and artwork (Notification Access). Each permission is optional. |

You can also send alerts from [ntfy](docs/NTFY.md), [MQTT](docs/MQTT.md) or [a shell script](examples/curl.md). Coming from TvOverlay, PiPup or Notifications for Android TV? [Move your notifications to Herald](docs/MIGRATION.md).

## Highlights

- **Answer the door.** Show a live camera over your program. [Use the remote](docs/CAMERAS.md) to run a Home Assistant action, play a reply on a speaker at the door or do both. The [doorbell blueprint](docs/HOME_ASSISTANT.md#blueprints) fits three replies and Dismiss on Free.
- **Use the remote.** Open [Quick Controls](docs/QUICK_CONTROLS.md) to control lights and see live sensors. With Pro, you can also press Red for a movie scene or double-press it to turn on the porch light.
- **Design a card or panel.** Try 24 Looks and 128 popular Google Fonts. [Build a Home Assistant action](docs/CAMERAS.md#generate-the-yaml) with a preview, buttons and ready-to-copy YAML. [Apply your design in Home Assistant](docs/QUICK_CONTROLS.md#design-a-layout-in-your-browser). Editing is free.

## Highlight reel

<details>
<summary>Watch the one-minute demo</summary>

![Herald in action, from a dimmer and doorbell camera to a four-camera wall, dashboard, Metrics card and scrolling ticker.](docs/images/highlights.webp)

[Download the 13-second GIF](docs/images/herald-demo.gif) · [Download the full 720p video](docs/images/highlights.mp4)

</details>

<a id="free-core--optional-herald-pro"></a>

## Free and Herald Pro

Free includes unlimited local notifications, live cameras, animated GIFs and voice announcements on TVs and Cast speakers. [Herald Pro](https://herald.tbrkr.co/?ref=github#pro) costs **$5.99 once for your whole household**. There’s no subscription. Where offered, the $19.99 Supporter purchase includes the same features.

| Feature | Free | Herald Pro adds |
|---|---|---|
| Cameras | Picture-in-picture, framing, quick replies and camera walls | Switch monitor feeds from Home Assistant or [follow motion](docs/HOME_ASSISTANT.md#follow-motion) |
| Card and monitor buttons | Up to 4, including Expand and Dismiss. Run HA actions or play speech. | Up to 6, with separate layouts for individual monitor feeds |
| Quick Controls | Up to 3 entities per TV | Up to 10, a two-column grid, custom panels and live adjustments |
| Remote keys | One shortcut to the HUD or a camera monitor | Up to 16 keys with press, hold and double-press actions, including Home Assistant triggers |
| TV in Home Assistant | A local `media_player` and app list. Remote shortcut can also report the current app and what’s playing. | Open apps and deep links, control playback or change volume |
| Cards and Looks | 10 built-in Looks, custom Looks, Google Fonts and colors with transparency | 14 more Looks, gradients, blur, edge glow, dashboards, web pages and live Metrics cards with up to 6 rows |
| Design Studio | Unlimited previews and YAML copies. Two successful Free design imports per Home Assistant installation, shared across TVs | Unlimited imports on Pro TVs and theme sharing |

Remote keys and the Home and Back commands require the Remote shortcut edition and Accessibility. After each Free import, you can adjust the same design on the same TV for 24 hours. Keep its name and type the same.

To activate a GitHub edition, open **Herald Pro → Activate by phone** on the TV and scan the QR code. Home Assistant can sync the household license to your other paired TVs. Herald verifies the signed license offline.

## Guides

- [Home Assistant features](docs/HOME_ASSISTANT.md#what-the-integration-provides) · [Automations and dashboards](examples/home-assistant.md) · [REST commands](examples/ha-rest-command.yaml) · [Voices and caching](docs/VOICE.md)
- [Local HTTPS API and events](docs/API.md) · [TvOverlay compatibility](docs/COMPAT.md) · [Build from source](CONTRIBUTING.md)
- [What to try in 0.7.8](docs/EXAMPLES.md#try-herald-078) · [0.7.8 changes and upgrade notes](CHANGELOG.md#078) · [Privacy policy](docs/PRIVACY.md) · [Apache License 2.0](LICENSE)

[Ask a question or share your setup](https://github.com/iwinties/herald/discussions) · [Tell us how installation went](https://github.com/iwinties/herald/issues/1) · [Report a bug or request a feature](https://github.com/iwinties/herald/issues/new/choose)
