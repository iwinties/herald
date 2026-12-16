# Herald

See who’s at the door, dim the lights or check a timer without leaving your show. Herald puts Home Assistant cards and controls over the app you’re watching on Android TV, Google TV, or [Amazon Fire TV](docs/SETUP.md#amazon-fire-tv) (Fire OS 7 and 8; Vega OS is not supported).

[Explore Herald](https://herald.tbrkr.co/?ref=github) · [See it on TV](docs/EXAMPLES.md) · [Design a Look](https://herald.tbrkr.co/editor.html?ref=github) · [Browse themes](https://herald.tbrkr.co/themes.html)

[![Four Herald overlays on one TV. A package alert, a live porch camera, home energy readings and Quick Controls with a brightness slider.](docs/images/hero-showcase.webp)](docs/EXAMPLES.md)

**New in 0.9.3** · Preview five animated **Herald Pro Looks** (`Aurora Glass`, `Glass Orchid`, `Northern Lights`, `Marquee`, and `Levitate`) live on your TV before activating, unlock every paired TV directly from Home Assistant (`Configure → Herald Pro`) with a 1-click copyable offline `HRLD1` household license, check [camera-brand stream recommendations](docs/EXAMPLES.md#camera-brand-quickstart), and try the [AI doorbell summary and 30-minute snooze](examples/automations.md#ai-doorbell-summary-and-30-minute-snooze) Home Assistant recipe. Builds on 0.9.2’s official **[Amazon Fire TV (Fire OS 7 and 8)](docs/SETUP.md#amazon-fire-tv)** support and 0.9.1’s standalone **[Herald Remote Keys add-on](docs/SETUP.md#herald-remote-keys-add-on)** (`co.tbrkr.herald.remote`).

**Companion apps for iPhone and Android are in beta** · Pair a phone with the TV by QR code to send cards, photos, voice notes and cameras, and get the TV remote’s reply back on the phone. No Home Assistant needed. Free to join at [herald.tbrkr.co/beta](https://herald.tbrkr.co/beta), and feedback from different TVs helps most.

**New here?** Watch the [2-minute setup](https://youtu.be/w-hY7ra9Dtk), the [Fire TV setup](https://youtu.be/048NN7V6bC0), or the [90-second demo](https://youtu.be/QezYU7b5qIc). On the TV, the Downloader codes **`7352769`** (**Standard**), **`9414112`** (**Remote shortcut**), and **`9247254`** (**Remote Keys add-on**) fetch the latest APK.

**Earlier highlight (0.8.0)** · [Try Glass Orchid in Design Studio](https://herald.tbrkr.co/editor.html?ref=github#look.glass-orchid). Choose **Move and resize light → Fill the card** to spread the petals behind the message. [Explore 44 Looks](docs/STYLES.md#named-looks) and compare any design with Free before you save. Previews and YAML are free. Applying the Pro Looks on your TV requires Pro.

[![Design Studio with Glass Orchid, the five new glass Looks and Compare with Free.](docs/images/looks/studio-080.webp)](https://herald.tbrkr.co/editor.html?ref=github#look.glass-orchid)

[Try floating camera icons in Design Studio](https://herald.tbrkr.co/editor.html?mode=yaml&buttons=floating&ref=github). Pick a corner, hide the button bar and copy the Home Assistant YAML. Test a reply with a quiet HA notification. [See how it works](docs/EXAMPLES.md#try-herald-080) or [copy plain YAML for all ten blueprint workflows](examples/automations.md).

[**TV recipes**](https://herald.tbrkr.co/recipes.html) · Try a remote shortcut, follow motion, change a reminder over time or [tell the other room you’ve got the door](https://herald.tbrkr.co/recipes.html#reply). [Copy the Home Assistant setup](docs/STUDIO_RECIPES.md) for free. To start with a paired TV, choose [Configure → Design Studio → Camera monitor](docs/STUDIO_RECIPES.md#motion) in HA.

**[Studio privacy](docs/PRIVACY.md#private-studio-examples)** · When private review is available, Studio automatically saves valid drafts and exports for the maintainer for up to 30 days. These can include Home Assistant entity IDs, actions, messages, spoken replies and original pattern images. Choose **Keep local** before editing to keep your drafts on this device.

**Companion protocol in 0.9.0** · [Pair a phone without Home Assistant](docs/COMPANION.md) over local HTTPS. The iPhone and Android companion apps use it and are in beta now at [herald.tbrkr.co/beta](https://herald.tbrkr.co/beta).

## Get started

1. **Install Herald.** Choose an APK from the [latest release](https://github.com/iwinties/herald/releases/latest), or enter **`7352769`** (**Standard**), **`9414112`** (**Remote shortcut**), or **`9247254`** (**Remote Keys add-on**) in Downloader on your TV. Both editions work with Free and Pro. [Install on your TV](docs/SETUP.md#sideload-the-tv-app) or [use ADB](docs/SETUP.md#install-with-adb).
2. **Try a card.** On your TV, open **Herald → Setup**. Turn on **Show cards over other apps**, choose **Test card**, then **Start receiving**.
3. **Pair Home Assistant.** [Install Herald from Marketplace or HACS](docs/HOME_ASSISTANT.md#install) and add your TV. Check that the fingerprints match before you enter the code. To check the connection, choose [**Configure → Test connection**](docs/HOME_ASSISTANT.md#test-the-tv-connection).
4. **Send your first action.** Open [**Configure → Design Studio → Starter YAML**](docs/HOME_ASSISTANT.md#starter-yaml) to copy a quiet card or a camera toggle with your TV already selected.

[![Open Herald in Home Assistant Marketplace or HACS](https://my.home-assistant.io/badges/hacs_repository.svg)](https://my.home-assistant.io/redirect/hacs_repository/?owner=iwinties&repository=herald&category=integration) [![Add Herald to Home Assistant](https://my.home-assistant.io/badges/config_flow_start.svg)](https://my.home-assistant.io/redirect/config_flow_start/?domain=herald)

| TV edition | Which APK should I use? |
|---|---|
| **Standard** · `herald-<version>.apk` | Start here for cards, cameras and controls. This edition omits Accessibility, Usage Access and Notification Access. |
| **Remote shortcut** · `herald-<version>-remote-shortcut.apk` | Choose this for remote keys or Home and Back commands (Accessibility), the current app (Usage Access) or media details and artwork (Notification Access). Each permission is optional. |
| **Herald Remote Keys add-on** · `herald-<version>-remote-keys.apk` | Add remote keys and Home and Back commands to **Standard** or Herald from **Google Play**. This separate app holds the Accessibility permission, has no internet access and talks only to Herald on the TV. You don’t need it with Remote shortcut. [Set up the add-on](docs/SETUP.md#herald-remote-keys-add-on) |

You can [use Herald without Home Assistant](docs/STANDALONE.md). Build a TV request in [Design Studio](https://herald.tbrkr.co/editor.html?mode=direct&ref=github) or try a Frigate person alert with Node-RED. [Send cards and get button presses over MQTT](docs/WITHOUT_HOME_ASSISTANT.md) with Homey, openHAB, ioBroker, Node-RED, Jeedom or Hubitat. The hub recipes follow each project’s docs and haven’t been tested on a real hub.

You can also send alerts from [Google Home and Apple Home](docs/GOOGLE_APPLE_HOME.md), [ntfy](docs/NTFY.md), [MQTT](docs/MQTT.md) or [a shell script](examples/curl.md). Coming from TvOverlay, PiPup or Notifications for Android TV? [Move your notifications to Herald](docs/MIGRATION.md).

## Highlights

- **Answer the door.** Show a live camera over your program. [Use the remote](docs/CAMERAS.md) to run a Home Assistant action, play a reply on a speaker at the door or do both. The [doorbell blueprint](docs/HOME_ASSISTANT.md#blueprints) fits two replies with Expand and Dismiss, or three with Dismiss, on Free.
- **Use the remote.** Open [Quick Controls](docs/QUICK_CONTROLS.md) to control lights and see live sensors. With Pro, you can also press Red for a movie scene or double-press it to turn on the porch light.
- **Design a card or panel.** Preview [all 44 Looks](docs/STYLES.md#named-looks) on TV. [Try Levitate](https://herald.tbrkr.co/editor.html?ref=github#look.levitate) in Studio. Change the colors, resize the panes or try one of the other [glass Looks](docs/STYLES.md#glass-looks). Choose from 128 popular Google Fonts. [Build a Home Assistant action](docs/CAMERAS.md#generate-the-yaml) with a preview, buttons and ready-to-copy YAML. [Apply your design in Home Assistant](docs/QUICK_CONTROLS.md#design-a-layout-in-your-browser). Editing is free.

## Highlight reel

<details>
<summary>Watch the one-minute demo</summary>

![Herald in action, from a dimmer and doorbell camera to a four-camera wall, dashboard, Metrics card and scrolling ticker.](docs/images/highlights.webp)

[Download the 13-second GIF](docs/images/herald-demo.gif) · [Download the full 720p video](docs/images/highlights.mp4)

</details>

<a id="free-core--optional-herald-pro"></a>

## Free and Herald Pro

Free includes unlimited local notifications, live cameras, animated GIFs and voice announcements on TVs and Cast speakers. [Herald Pro](https://herald.tbrkr.co/?ref=github#pro) continues to work as-is at **$5.99 once for your whole household** with no subscription. Where offered, the $19.99 Supporter purchase includes the same features.

> **Pricing note:** If the companion apps bring a different pricing model later, everyone who already bought Herald Pro or Supporter Edition keeps full access. [Join the open beta →](https://herald.tbrkr.co/beta)

| Feature | Free | Herald Pro adds |
|---|---|---|
| Cameras | Picture-in-picture, framing, quick replies and camera walls | Switch monitor feeds from Home Assistant or [follow motion](docs/HOME_ASSISTANT.md#follow-motion) |
| Card and monitor buttons | Up to 4, including Expand and Dismiss. Run HA actions or play speech. | Up to 6, with separate layouts for individual monitor feeds |
| Quick Controls | Up to 3 entities per TV | Up to 10, a two-column grid, custom panels and live adjustments |
| Remote keys | One shortcut to the HUD or a camera monitor | Up to 16 keys with press, hold and double-press actions, including Home Assistant triggers |
| TV in Home Assistant | A local `media_player` and app list. Remote shortcut can also report the current app and what’s playing. | Open apps and deep links, control playback or change volume |
| Cards and Looks | 10 built-in Looks, custom Looks, Google Fonts and colors with transparency | 34 more Looks, [16 background effects and five button finishes](docs/STYLES.md#background-light), [patterns and stripes](docs/STYLES.md#patterns-and-stripes), [drawn or imported tiles](docs/STYLES.md#draw-or-import-a-pattern), gradients, blur, edge glow, dashboards, web pages and live Metrics cards with up to 6 rows |
| [Typography](docs/STYLES.md#individual-typography) | Shared font, weight and size, the Google Fonts picker and tooltip settings | Separate fonts, weights and sizes for titles, messages, button labels and chip text |
| Design Studio | Unlimited previews and YAML copies. One free import per Home Assistant installation, shared across TVs | Unlimited imports on Pro TVs and theme sharing |

Remote keys and the Home and Back commands need Android Accessibility, either in the Remote shortcut edition or in the [Herald Remote Keys add-on](docs/SETUP.md#herald-remote-keys-add-on) next to Standard or Google Play. Every edition can [open the HUD or focus a camera from a remote mapper](docs/SETUP.md#open-the-hud-from-a-remote-mapper) without Accessibility. Your first successful import of a Free design includes 24 hours of adjustments on the same TV. Keep its name and type the same. [How imports work after an update](docs/QUICK_CONTROLS.md#apply-to-one-tv).

To activate a GitHub edition, open **Herald Pro → Activate by phone** on the TV and scan the QR code. Home Assistant can sync the household license to your other paired TVs. Herald verifies the signed license offline.

## Guides

- [Home Assistant features](docs/HOME_ASSISTANT.md#what-the-integration-provides) · [Automations and dashboards](examples/home-assistant.md) · [REST commands](examples/ha-rest-command.yaml) · [Voices and caching](docs/VOICE.md)
- [Herald without Home Assistant](docs/WITHOUT_HOME_ASSISTANT.md) · [Google Home, Apple Home and local cameras](docs/GOOGLE_APPLE_HOME.md) · [MQTT topics](docs/MQTT.md) · [ntfy](docs/NTFY.md)
- [Local HTTPS API and events](docs/API.md) · [Companion protocol](docs/COMPANION.md) · [TvOverlay compatibility](docs/COMPAT.md) · [Build from source](CONTRIBUTING.md)
- [0.9.3 changes and upgrade notes](CHANGELOG.md#093) · [iOS & Android beta](https://herald.tbrkr.co/beta) · [Privacy policy](docs/PRIVACY.md) · [Apache License 2.0](LICENSE)

[Ask a question or share your setup](https://github.com/iwinties/herald/discussions) · [Tell us how installation went](https://github.com/iwinties/herald/issues/1) · [Report a bug or request a feature](https://github.com/iwinties/herald/issues/new/choose)
