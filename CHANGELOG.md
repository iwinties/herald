# Changelog

## 0.15.6

<!-- release:v0.15.6 -->
### Pro & Supporter TV screens, Pro Look fallback, and multi-profile ADB fixes

- **Pro Look fallback (all TVs).** Cards that name a Pro Look after Pro ends still appear in their category’s Look (returning [`look_replaced`](https://github.com/iwinties/herald/blob/v0.15.6/docs/API.md#card-looks-without-pro)) instead of failing, and restore automatically when Pro returns.
- **Updated Herald Pro screen (all TVs).** Herald Pro and Supporter Edition now appear side by side with clear TV-only coverage (Herald Complete is sold in the Companion phone app); Google Play TV sells both directly, and other TVs open a phone QR checkout.
- **Home Assistant (`0.15.6`).** Overlay, usage-access, and TCL auto-start ADB grants now pass `--user 0` for multi-profile / Kids-profile TVs, and the **Configure → Herald Pro** menu summary is clearer across all 8 locales.

**Updating** · Update Android/Fire TV and Home Assistant to `0.15.6` (LG webOS `0.5.6`, Samsung Tizen `0.6.8`; LG installer `0.1.11` and Samsung installer `0.1.8` unchanged), then restart Home Assistant. Eligible TVs with [daily auto-updates](https://github.com/iwinties/herald/blob/v0.15.6/docs/SETUP.md#automatic-tv-updates) (**Keep Herald updated daily, including prereleases** is on by default and may briefly interrupt Herald) pick up `0.15.6` automatically; Google Play updates on its own schedule.

Like Herald? A [GitHub star](https://github.com/iwinties/herald) moves it up the Marketplace list.
<!-- /release -->

## 0.15.5

<!-- release:v0.15.5 -->
### LG webOS camera tests, smoother WebRTC previews, and Home Assistant fixes

**Cameras on LG webOS (`0.5.5` and Home Assistant `0.15.5`)**

- **Find a playback mode for each camera.** In Home Assistant, open **Configure → Test a camera → LG camera test** for your TV. [Compare Automatic, Protect and Quality](https://github.com/iwinties/herald/blob/v0.15.5/docs/HOME_ASSISTANT.md#test-a-camera-on-one-tv) for 30 or 60 seconds each. Tell Herald where the picture appeared, whether your programme kept playing and how smooth the video looked. Save the recommended setting for that camera and TV, or copy the automation YAML.
- **Keep the preview moving while the camera starts.** Some cameras start at low resolution and can appear outside the card ([#26](https://github.com/iwinties/herald/issues/26)). On supported LG TVs, Automatic and Quality can now show a muted H.264 WebRTC or WHEP preview in the card until LG’s player shows the larger picture. Switching to LG’s player can interrupt your programme. [Protect current playback](https://github.com/iwinties/herald/blob/v0.15.5/docs/CAMERAS.md#keep-the-programme-playing-on-lg) avoids that switch.
- **See when a camera slows down.** Cards show when video is starting, when the TV switches to keyframes and how old the last picture is. Camera tests count pictures correctly across that switch. Dismissing a camera now releases its startup timing data.

**Home Assistant (`0.15.5`)**

- **Google Nest WebRTC cameras.** Camera tests and automatic backups now skip image sources that would only show Nest’s placeholder. Nest RTSP cameras can still use real snapshots.
- **Android TV and Fire TV updates.** Herald now creates and removes the temporary folder for ADB updates in the background so those operations don’t block Home Assistant.

**Updating** · Update the TV app and Home Assistant integration to `0.15.5` in any order, then restart Home Assistant; LG webOS updates to `0.5.5` (Samsung `0.6.7`, Samsung installer `0.1.8` and LG installer `0.1.11` are unchanged). Eligible TVs with [daily auto-updates](https://github.com/iwinties/herald/blob/v0.15.5/docs/SETUP.md#automatic-tv-updates) (**Keep Herald updated daily, including prereleases** is on by default for eligible TVs and may briefly interrupt Herald) pick up `0.15.5` / LG `0.5.5` automatically; Google Play updates on its own schedule.
<!-- /release -->

## 0.15.4

<!-- release:v0.15.4 -->
### Ten illustrated Pro Looks, clearer cards over video, and Herald Anywhere

**New in 0.15.4**

- **Google Nest WebRTC cameras (Android/Fire TV `0.15.4`, Samsung `0.6.7`, LG `0.5.4`, Home Assistant `0.15.4`).** Fixed WebRTC offer section ordering (`audio`, `video`, `application`) for cameras that require a data channel, such as Google Nest doorbells and cameras. Updated both the TV camera player (Android TV, LG webOS including software video mode, and Samsung Tizen) and the Home Assistant integration so older TV apps are covered too, and added a short safe hint to warning logs for known offer errors ([#25](https://github.com/iwinties/herald/issues/25)).
- **Samsung Tizen 5.0–8.x startup hardening (`0.6.7`).** Hardened early startup on older Samsung TVs (such as 2020 QLED / Tizen 5.5 models) by removing native DNS-SD construction on API 4.0 in favor of the built-in LAN responder, pairing matching OpenSSL library families cleanly, deferring Chromium webview, text-to-speech and settings gallery initialization until after Herald opens and serves `/v1/info`, and recording safe local startup diagnostics.
- **Samsung Tizen installer diagnostics & reliability (`0.1.8`).** Added privacy-safe TV version, launch status and port `7979` reachability diagnostics to TV checks and installs, preserved package installation outcomes when a TV rejects or times out on auto-launch, normalized prefixed Tizen platform strings across package selection and automatic updates, and tightened port and platform validation across the wizard and CLI.

**Highlights from 0.15.2**

**Ten new built-in Pro Looks**

- Try `look: postcard` on a delivery alert for an airmail stamp and ticket-shaped buttons. Choose **Deep Sea** with **Look layout** in Quick Controls to turn your lights and shades into gauges.
- [See all ten cards and matching panels](https://github.com/iwinties/herald/blob/v0.15.4/docs/STYLES.md#illustrated-looks). Preview and edit them for free in Studio. Using them on TV requires Pro and an updated receiver (`0.15.4`, Samsung `0.6.7`, LG `0.5.4`). They use no custom Look slots.

| Notification | Quick Controls | Notification | Quick Controls |
| --- | --- | --- | --- |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/monument.webp" width="224" alt="Monument notification"><br>**Monument** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/controls-monument.webp" width="112" alt="Monument Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/matcha.webp" width="224" alt="Matcha notification"><br>**Matcha** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/controls-matcha.webp" width="112" alt="Matcha Quick Controls"> |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/signal-box.webp" width="224" alt="Signal Box notification"><br>**Signal Box** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/controls-signal-box.webp" width="112" alt="Signal Box Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/postcard.webp" width="224" alt="Postcard notification"><br>**Postcard** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/controls-postcard.webp" width="112" alt="Postcard Quick Controls"> |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/deep-sea.webp" width="224" alt="Deep Sea notification"><br>**Deep Sea** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/controls-deep-sea.webp" width="112" alt="Deep Sea Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/lilac-press.webp" width="224" alt="Lilac Press notification"><br>**Lilac Press** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/controls-lilac-press.webp" width="112" alt="Lilac Press Quick Controls"> |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/speedway.webp" width="224" alt="Speedway notification"><br>**Speedway** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/controls-speedway.webp" width="112" alt="Speedway Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/rosewater.webp" width="224" alt="Rosewater notification"><br>**Rosewater** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/controls-rosewater.webp" width="112" alt="Rosewater Quick Controls"> |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/nocturne.webp" width="224" alt="Nocturne notification"><br>**Nocturne** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/controls-nocturne.webp" width="112" alt="Nocturne Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/ink-wash.webp" width="224" alt="Ink Wash notification"><br>**Ink Wash** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.4/docs/images/looks/controls-ink-wash.webp" width="112" alt="Ink Wash Quick Controls"> |

**Herald Anywhere**

- **Message your TV from away, without a VPN or a Herald account.** Herald Anywhere is now live for Android TV, Fire TV, Samsung Tizen and LG webOS with Herald TV Companion `1.2.0`, included with the monthly and yearly plans while active. Messages and remote replies travel end-to-end encrypted and stay off until you turn them on at home. [How Herald Anywhere works](https://github.com/iwinties/herald/blob/v0.15.4/docs/ANYWHERE.md)

**Look legibility, Home Assistant & receivers**

- **Clearer cards and matching Quick Controls across TVs.** Improved contrast over bright video across the built-in Look catalog and aligned card and Quick Controls styling across Android TV (`0.15.4`), Samsung (`0.6.7`), LG (`0.5.4`) and Design Studio.
- **Google TV replacement remotes now work with Remote buttons.** Herald used to skip a remote that Android calls a "Keyboard". Thanks [@djevrek](https://github.com/djevrek) ([#24](https://github.com/iwinties/herald/issues/24)).
- **Reliability fixes across receivers, Home Assistant and installers.** Fixed ADB permission/restart checks, household license persistence and usage-statistics opt-out handling in Home Assistant; receiver stability and display fixes on Android TV (`0.15.4`), Samsung (`0.6.7`) and LG (`0.5.4`); Samsung Tizen installer `0.1.8` (including `cert capture`, browser DevTools paste formats, CA lookup hardening, and launch/reachability diagnostics); and LG webOS installer `0.1.11` (stricter `.ipk` control validation).

**Updating** · Update the TV app and Home Assistant integration to `0.15.4` in any order, restart Home Assistant, and update the Samsung (`0.1.8`) or LG (`0.1.11`) installer if you use one. Eligible TVs with [daily auto-updates](https://github.com/iwinties/herald/blob/v0.15.4/docs/SETUP.md#automatic-tv-updates) (**Keep Herald updated daily, including prereleases** is on by default for eligible TVs and may briefly interrupt Herald) pick up `0.15.4` / Samsung `0.6.7` / LG `0.5.4` automatically; Google Play updates on its own schedule.
<!-- /release -->

## 0.15.3

<!-- release:v0.15.3 -->
### Ten illustrated Pro Looks, clearer cards over video, and Herald Anywhere

**New in 0.15.3**

- **Samsung Tizen 5.0–8.x startup crash fix (`0.6.6`).** Fixed an immediate crash on launch on Samsung TVs whose firmware omits the native DNS-SD library (such as 2020 QLED / Tizen 5.5 models), where Herald now falls back cleanly to its built-in LAN responder.

**Highlights from 0.15.2**

**Ten new built-in Pro Looks**

- Try `look: postcard` on a delivery alert for an airmail stamp and ticket-shaped buttons. Choose **Deep Sea** with **Look layout** in Quick Controls to turn your lights and shades into gauges.
- [See all ten cards and matching panels](https://github.com/iwinties/herald/blob/v0.15.3/docs/STYLES.md#illustrated-looks). Preview and edit them for free in Studio. Using them on TV requires Pro and an updated receiver (`0.15.3`, Samsung `0.6.6`, LG `0.5.3`). They use no custom Look slots.

| Notification | Quick Controls | Notification | Quick Controls |
| --- | --- | --- | --- |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/monument.webp" width="224" alt="Monument notification"><br>**Monument** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/controls-monument.webp" width="112" alt="Monument Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/matcha.webp" width="224" alt="Matcha notification"><br>**Matcha** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/controls-matcha.webp" width="112" alt="Matcha Quick Controls"> |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/signal-box.webp" width="224" alt="Signal Box notification"><br>**Signal Box** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/controls-signal-box.webp" width="112" alt="Signal Box Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/postcard.webp" width="224" alt="Postcard notification"><br>**Postcard** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/controls-postcard.webp" width="112" alt="Postcard Quick Controls"> |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/deep-sea.webp" width="224" alt="Deep Sea notification"><br>**Deep Sea** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/controls-deep-sea.webp" width="112" alt="Deep Sea Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/lilac-press.webp" width="224" alt="Lilac Press notification"><br>**Lilac Press** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/controls-lilac-press.webp" width="112" alt="Lilac Press Quick Controls"> |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/speedway.webp" width="224" alt="Speedway notification"><br>**Speedway** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/controls-speedway.webp" width="112" alt="Speedway Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/rosewater.webp" width="224" alt="Rosewater notification"><br>**Rosewater** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/controls-rosewater.webp" width="112" alt="Rosewater Quick Controls"> |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/nocturne.webp" width="224" alt="Nocturne notification"><br>**Nocturne** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/controls-nocturne.webp" width="112" alt="Nocturne Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/ink-wash.webp" width="224" alt="Ink Wash notification"><br>**Ink Wash** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.3/docs/images/looks/controls-ink-wash.webp" width="112" alt="Ink Wash Quick Controls"> |

**Herald Anywhere**

- **Message your TV from away, without a VPN or a Herald account.** Herald Anywhere is now live for Android TV, Fire TV, Samsung Tizen and LG webOS with Herald TV Companion `1.2.0`, included with the monthly and yearly plans while active. Messages and remote replies travel end-to-end encrypted and stay off until you turn them on at home. [How Herald Anywhere works](https://github.com/iwinties/herald/blob/v0.15.3/docs/ANYWHERE.md)

**Look legibility, Home Assistant & receivers**

- **Clearer cards and matching Quick Controls across TVs.** Improved contrast over bright video across the built-in Look catalog and aligned card and Quick Controls styling across Android TV (`0.15.3`), Samsung (`0.6.6`), LG (`0.5.3`) and Design Studio.
- **Google TV replacement remotes now work with Remote buttons.** Herald used to skip a remote that Android calls a "Keyboard". Thanks [@djevrek](https://github.com/djevrek) ([#24](https://github.com/iwinties/herald/issues/24)).
- **Reliability fixes across receivers, Home Assistant and installers.** Fixed ADB permission/restart checks, household license persistence and usage-statistics opt-out handling in Home Assistant; receiver stability and display fixes on Android TV (`0.15.3`), Samsung (`0.6.6`) and LG (`0.5.3`); Samsung Tizen installer `0.1.7` (desktop binaries now include `cert capture` and browser DevTools paste formats for remote Samsung sign-in, plus CA lookup hardening); and LG webOS installer `0.1.11` (stricter `.ipk` control validation).

**Updating** · Update the TV app and Home Assistant integration to `0.15.3` in any order, restart Home Assistant, and update the Samsung (`0.1.7`) or LG (`0.1.11`) installer if you use one. Eligible TVs with [daily auto-updates](https://github.com/iwinties/herald/blob/v0.15.3/docs/SETUP.md#automatic-tv-updates) (**Keep Herald updated daily, including prereleases** is on by default for eligible TVs and may briefly interrupt Herald) pick up `0.15.3` / Samsung `0.6.6` / LG `0.5.3` automatically; Google Play updates on its own schedule.
<!-- /release -->

## 0.15.2

<!-- release:v0.15.2 -->
### Ten illustrated Pro Looks, clearer cards over video, and Herald Anywhere

**Ten new built-in Pro Looks**

- Try `look: postcard` on a delivery alert for an airmail stamp and ticket-shaped buttons. Choose **Deep Sea** with **Look layout** in Quick Controls to turn your lights and shades into gauges.
- [See all ten cards and matching panels](https://github.com/iwinties/herald/blob/v0.15.2/docs/STYLES.md#illustrated-looks). Preview and edit them for free in Studio. Using them on TV requires Pro and an updated receiver (`0.15.2`, Samsung `0.6.5`, LG `0.5.3`). They use no custom Look slots.

| Notification | Quick Controls | Notification | Quick Controls |
| --- | --- | --- | --- |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/monument.webp" width="224" alt="Monument notification"><br>**Monument** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/controls-monument.webp" width="112" alt="Monument Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/matcha.webp" width="224" alt="Matcha notification"><br>**Matcha** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/controls-matcha.webp" width="112" alt="Matcha Quick Controls"> |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/signal-box.webp" width="224" alt="Signal Box notification"><br>**Signal Box** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/controls-signal-box.webp" width="112" alt="Signal Box Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/postcard.webp" width="224" alt="Postcard notification"><br>**Postcard** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/controls-postcard.webp" width="112" alt="Postcard Quick Controls"> |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/deep-sea.webp" width="224" alt="Deep Sea notification"><br>**Deep Sea** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/controls-deep-sea.webp" width="112" alt="Deep Sea Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/lilac-press.webp" width="224" alt="Lilac Press notification"><br>**Lilac Press** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/controls-lilac-press.webp" width="112" alt="Lilac Press Quick Controls"> |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/speedway.webp" width="224" alt="Speedway notification"><br>**Speedway** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/controls-speedway.webp" width="112" alt="Speedway Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/rosewater.webp" width="224" alt="Rosewater notification"><br>**Rosewater** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/controls-rosewater.webp" width="112" alt="Rosewater Quick Controls"> |
| <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/nocturne.webp" width="224" alt="Nocturne notification"><br>**Nocturne** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/controls-nocturne.webp" width="112" alt="Nocturne Quick Controls"> | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/ink-wash.webp" width="224" alt="Ink Wash notification"><br>**Ink Wash** | <img src="https://raw.githubusercontent.com/iwinties/herald/v0.15.2/docs/images/looks/controls-ink-wash.webp" width="112" alt="Ink Wash Quick Controls"> |

**Herald Anywhere**

- **Message your TV from away, without a VPN or a Herald account.** Herald Anywhere is now live for Android TV, Fire TV, Samsung Tizen and LG webOS with Herald TV Companion `1.2.0`, included with the monthly and yearly plans while active. Messages and remote replies travel end-to-end encrypted and stay off until you turn them on at home. [How Herald Anywhere works](https://github.com/iwinties/herald/blob/v0.15.2/docs/ANYWHERE.md)

**Look legibility, Home Assistant & receivers**

- **Clearer cards and matching Quick Controls across TVs.** Improved contrast over bright video across the built-in Look catalog and aligned card and Quick Controls styling across Android TV (`0.15.2`), Samsung (`0.6.5`), LG (`0.5.3`) and Design Studio.
- **Google TV replacement remotes now work with Remote buttons.** Herald used to skip a remote that Android calls a "Keyboard". Thanks [@djevrek](https://github.com/djevrek) ([#24](https://github.com/iwinties/herald/issues/24)).
- **Reliability fixes across receivers, Home Assistant and installers.** Fixed ADB permission/restart checks, household license persistence and usage-statistics opt-out handling in Home Assistant; receiver stability and display fixes on Android TV (`0.15.2`), Samsung (`0.6.5`) and LG (`0.5.3`); Samsung Tizen installer `0.1.7` (desktop binaries now include `cert capture` and browser DevTools paste formats for remote Samsung sign-in, plus CA lookup hardening); and LG webOS installer `0.1.11` (stricter `.ipk` control validation).

**Updating** · Update the TV app and Home Assistant integration to `0.15.2` in any order, restart Home Assistant, and update the Samsung (`0.1.7`) or LG (`0.1.11`) installer if you use one. Eligible TVs with [daily auto-updates](https://github.com/iwinties/herald/blob/v0.15.2/docs/SETUP.md#automatic-tv-updates) (**Keep Herald updated daily, including prereleases** is on by default for eligible TVs and may briefly interrupt Herald) pick up `0.15.2` / Samsung `0.6.5` / LG `0.5.3` automatically; Google Play updates on its own schedule.
<!-- /release -->

## 0.15.1

<!-- release:v0.15.1 -->
### Doorbells on your phones, cameras that follow you from room to room, and Wi-Fi ADB pairing

**New in 0.15.1**

- **TV category chimes and full `ha-tvoverlay_ui` compatibility (Android/Fire TV `0.15.1`, Samsung `0.6.4`, LG `0.5.2`).** Open **Categories** on Android TV or Fire TV to set **Sound** to **Chime** (or a custom clip) without turning on text-to-speech, plus **Sound volume** and **Video sound** under **More options**. The optional TvOverlay compatibility listener now acknowledges empty `POST /notify {}` connection checks and numeric-string expirations from `manjotsc/ha-tvoverlay_ui`. [TvOverlay compatibility](https://github.com/iwinties/herald/blob/v0.15.1/docs/COMPAT.md)

**Highlights from 0.15.0**

- **Ring your phones when someone's at the door (Pro).** Turn on **One reply across TVs** in a doorbell blueprint and choose Home Assistant phones — they ring even if every TV is off, and the first reply clears the rest. [Set it up](https://github.com/iwinties/herald/blob/v0.15.1/docs/CAMERAS.md#ring-your-phones-too)
- **Hand a live camera to another TV (Pro).** Move an open camera straight to another room from a tile, remote key, or `herald.move_camera`. [How it works](https://github.com/iwinties/herald/blob/v0.15.1/docs/CAMERAS.md#move-a-camera-to-another-tv)
- **Pair Android 11+ TVs over Wi-Fi for ADB.** Connect with a 6-digit Wireless debugging code for updates, restarts, power-off, and remote keys — thanks [@djevrek](https://github.com/djevrek) ([#22](https://github.com/iwinties/herald/issues/22)). [Setup](https://github.com/iwinties/herald/blob/v0.15.1/docs/HOME_ASSISTANT.md#updates-and-recovery)
- **Toggle any card with one button.** Pass `toggle: true` and an `id` to `herald.show_card` so pressing the same button opens and closes it. [Example](https://github.com/iwinties/herald/blob/v0.15.1/examples/home-assistant.md#toggle-an-image-or-info-card)
- **Cards over a Free limit still come through.** Instead of dropping the card, Home Assistant shows what fits and adds a repair to help you tidy it up. [Limits](https://github.com/iwinties/herald/blob/v0.15.1/docs/HOME_ASSISTANT.md#over-a-free-limit)
- **Samsung Tizen 4.0–8.x stays out of your way (`0.6.4`).** Fixed a bug where cards after pressing **Home** pulled the full Herald app back over live TV, and added silent wake recovery after standby reboots — thanks [@Hausmeister486](https://github.com/Hausmeister486) ([#23](https://github.com/iwinties/herald/issues/23)). [Recovery](https://github.com/iwinties/herald/blob/v0.15.1/docs/SETUP.md#samsung-tizen)

**Fixes & polish**

- **Android & Fire TV MQTT:** commands no longer drop the broker connection or miss quick follow-ups.
- **`sensor.<tv>_last_card`:** separates card visibility and state (`showing`, `ended`, `skipped`) from media playback state.
- **Message my TV** defaults to **Yes** and **No** on Free TVs, and Pro screens on TVs (Samsung `0.6.4`, LG `0.5.2`) match the live website price and open phone activation directly.

**Updating** · Update the TV app and Home Assistant integration to `0.15.1` in any order, restart Home Assistant, and re-import any blueprint whose new options you want. Eligible TVs with [daily auto-updates](https://github.com/iwinties/herald/blob/v0.15.1/docs/SETUP.md#automatic-tv-updates) (on by default; may briefly interrupt Herald) pick up `0.15.1` / Samsung `0.6.4` / LG `0.5.2` automatically (installers stay on `0.1.5` and `0.1.10`); Google Play updates on its own schedule.
<!-- /release -->

## 0.15.0

<!-- release:v0.15.0 -->
### Doorbells on your phones, cameras that follow you from room to room, and Wi-Fi ADB pairing

- **Ring your phones when someone's at the door (Pro).** Turn on **One reply across TVs** in a doorbell blueprint and choose Home Assistant phones — they ring even if every TV is off, and the first reply clears the rest. [Set it up](https://github.com/iwinties/herald/blob/v0.15.0/docs/CAMERAS.md#ring-your-phones-too)
- **Hand a live camera to another TV (Pro).** Move an open camera straight to another room from a tile, remote key, or `herald.move_camera`. [How it works](https://github.com/iwinties/herald/blob/v0.15.0/docs/CAMERAS.md#move-a-camera-to-another-tv)
- **Pair Android 11+ TVs over Wi-Fi for ADB.** Connect with a 6-digit Wireless debugging code for updates, restarts, power-off, and remote keys — thanks [@djevrek](https://github.com/djevrek) ([#22](https://github.com/iwinties/herald/issues/22)). [Setup](https://github.com/iwinties/herald/blob/v0.15.0/docs/HOME_ASSISTANT.md#updates-and-recovery)
- **Toggle any card with one button.** Pass `toggle: true` and an `id` to `herald.show_card` so pressing the same button opens and closes it. [Example](https://github.com/iwinties/herald/blob/v0.15.0/examples/home-assistant.md#toggle-an-image-or-info-card)
- **Cards over a Free limit still come through.** Instead of dropping the card, Home Assistant shows what fits and adds a repair to help you tidy it up. [Limits](https://github.com/iwinties/herald/blob/v0.15.0/docs/HOME_ASSISTANT.md#over-a-free-limit)
- **Samsung Tizen 4.0–8.x stays out of your way (`0.6.3`).** Fixed a bug where cards after pressing **Home** pulled the full Herald app back over live TV, and added silent wake recovery after standby reboots — thanks [@Hausmeister486](https://github.com/Hausmeister486) ([#23](https://github.com/iwinties/herald/issues/23)). [Recovery](https://github.com/iwinties/herald/blob/v0.15.0/docs/SETUP.md#samsung-tizen)

**Fixes & polish**

- **Android & Fire TV MQTT:** commands no longer drop the broker connection or miss quick follow-ups.
- **`sensor.<tv>_last_card`:** separates card visibility and state (`showing`, `ended`, `skipped`) from media playback state.
- **Message my TV** defaults to **Yes** and **No** on Free TVs, and Pro screens on TVs (Samsung `0.6.3`, LG `0.5.1`) match the live website price and open phone activation directly.

**Updating** · Update the TV app and Home Assistant integration to `0.15.0` in any order, restart Home Assistant, and re-import any blueprint whose new options you want. Eligible TVs with [daily auto-updates](https://github.com/iwinties/herald/blob/v0.15.0/docs/SETUP.md#automatic-tv-updates) (on by default; may briefly interrupt Herald) pick up `0.15.0` / Samsung `0.6.3` / LG `0.5.1` automatically (installers stay on `0.1.5` and `0.1.10`); Google Play updates on its own schedule.

Like Herald? A [GitHub star](https://github.com/iwinties/herald) moves it up the Marketplace list.
<!-- /release -->

## 0.14.1

<!-- release:v0.14.1 -->
### Cameras on LG that leave your programme running

**LG webOS** · `0.5.0`

- **A camera no longer turns the programme black.** LG’s own video player takes the TV’s main video output, so the show behind a camera card went dark. On webOS 23 and later, Herald now decodes H.264 from `rtsp://` cameras and WebRTC itself and the programme keeps playing. For H.265, HLS and MP4 it asks LG’s player for the TV’s second video output where the TV allows it.
- **Protect current playback** now shows live video where the TV can decode it, and images otherwise. It never opens LG’s player.
- Video shown this way is silent. Camera walls and monitors still use LG’s player. For the best picture, use an H.264 stream of 1920×1080 or less with a key frame every 1 to 2 seconds. [How Herald plays cameras on LG](https://github.com/iwinties/herald/blob/v0.14.1/docs/HOME_ASSISTANT.md#camera-playback-on-lg-webos)

**Home Assistant integration**

- **A TV that turned off could freeze Home Assistant.** With remote buttons over ADB, a connection the TV had closed was read again and again, for up to 30 minutes, until Home Assistant stopped answering or restarted. A closed connection now fails at once and Herald reconnects while the TV is on. The same fault could stall ADB updates, repairs, restarts and TV power for 10 to 90 seconds. Reported in [#20](https://github.com/iwinties/herald/issues/20).
- **A lost connection shows within about a minute.** Home Assistant used to say “Listening” for up to 30 minutes after a router dropped a quiet connection.
- **Diagnostics** count the connections the TV closed (`peer_closed`) and name the version of the ADB library. [Sharing diagnostics](https://github.com/iwinties/herald/blob/v0.14.1/docs/HOME_ASSISTANT.md#sharing-diagnostics)

**Android TV, Fire TV and Samsung** · No changes. The Android app only gets the new version number, and Samsung stays on `0.6.2`.

**Updating** · Update the Home Assistant integration to `0.14.1` and restart Home Assistant. On LG, choose **Install / Update Latest Release** in the installer, or leave daily updates on. The new camera playback needs both. Daily automatic TV updates are on by default for eligible TVs and can interrupt Herald briefly ([how to opt out](https://github.com/iwinties/herald/blob/v0.14.1/docs/SETUP.md#automatic-tv-updates)). Installers stay on `0.1.5` for Samsung and `0.1.10` for LG. Google Play follows its own schedule.

**Testing scope.** Automated tests passed. Camera playback on LG ran on LG’s firmware in an emulator. There, LG’s player sometimes failed to start right after Herald launched, and on webOS 24 the programme sometimes covered a camera on the second output. Herald then moves on to the next way it has. We have not tested this release on a physical TV.
<!-- /release -->

## 0.14.0

<!-- release:v0.14.0 -->
### What you open with Hold Back stays open

**Android TV and Fire TV**

- **Hold Back on a slow TV.** With the Remote shortcut edition, the HUD or camera you opened with **Hold Back** could close again right away. It now stays open.
- **Herald Remote Keys from Google Play.** If you installed Herald from Google Play, Home Assistant now names the add-on in the TV settings. **Remote** on the TV will open its page in the store once Google Play has a newer version of Herald than 0.13.0.

**All TV apps** · Samsung `0.6.2` and LG `0.4.2`

- **Activate by phone** now also tells herald.tbrkr.co which type of TV app asks for the code: Android TV, Fire TV, LG or Samsung. The website counts checkouts by type. See the [privacy policy](https://github.com/iwinties/herald/blob/v0.14.0/docs/PRIVACY.md#herald-pro-on-the-website).

**Updating** · Update the TV app and the Home Assistant integration to `0.14.0` in any order, and restart Home Assistant when it suits you. On Samsung and LG, choose **Install / Update Latest Release** in the installer, or leave daily updates on. Daily automatic TV updates are on by default for eligible TVs and can interrupt Herald briefly ([how to opt out](https://github.com/iwinties/herald/blob/v0.14.0/docs/SETUP.md#automatic-tv-updates)). Installers stay on `0.1.5` for Samsung and `0.1.10` for LG. Google Play follows its own schedule.

**Testing scope.** Automated tests passed, and so did all Android TV checks on an emulator. We have not tested this release on a physical TV.
<!-- /release -->

## 0.13.1

<!-- release:v0.13.1 -->
### LG: live cameras keep playing

**LG `0.4.1`**

- **RTSP cameras.** The live view no longer ends with **Live view unavailable** a few seconds after the picture appears. LG’s player shows video without reporting its frames, and Herald took that for a frozen picture. A camera without a backup now has 12 seconds to start, as the guide says.
- For a camera that sends a key frame only every 10 seconds, live view still fails. Set the key frame interval to 1 or 2 seconds in the camera’s settings. [Camera playback on LG](https://github.com/iwinties/herald/blob/v0.13.1/docs/HOME_ASSISTANT.md#camera-playback-on-lg-webos)
- The optional anonymous usage statistics now include the webOS version, as the [privacy policy](https://github.com/iwinties/herald/blob/v0.13.1/docs/PRIVACY.md) already says. They stay off unless you turn them on.

**LG and Samsung**

- **Gladys Assistant.** The Herald pages on the TV now also say how pairing with Gladys starts. Samsung moves to `0.6.1` for this.

**Guides**

- **LG account.** The Developer Mode app needs your normal LG account, after you sign in once on LG’s developer site. The guides now say so and link to the page. [Install on LG](https://github.com/iwinties/herald/blob/v0.13.1/docs/SETUP.md#install-on-lg)
- **Herald Remote Keys on Google Play.** The guides link to the add-on in the store for Android TV and Google TV. [Set it up](https://github.com/iwinties/herald/blob/v0.13.1/docs/SETUP.md#herald-remote-keys-add-on)
- **Tautulli.** A script sends Plex alerts with poster art to the TV. [Tautulli script](https://github.com/iwinties/herald/blob/v0.13.1/examples/tautulli/README.md)

**Android TV, Fire TV and Home Assistant** · No changes. They move to `0.13.1` with the release.

**Updating** · On LG, choose **Install / Update Latest Release** in the installer, or leave daily updates on. Daily automatic TV updates are on by default for eligible TVs and can interrupt Herald briefly ([how to opt out](https://github.com/iwinties/herald/blob/v0.13.1/docs/SETUP.md#automatic-tv-updates)). Update the Home Assistant integration to `0.13.1` and restart Home Assistant when it suits you. Installers stay on `0.1.5` for Samsung and `0.1.10` for LG. Google Play follows its own schedule.

**Testing scope.** Automated tests passed. We also played an RTSP camera with the LG app on LG’s own webOS 24 and webOS 26 firmware in an emulator. We have not tested this release on a physical TV.
<!-- /release -->

## 0.13.0

<!-- release:v0.13.0 -->
### Quick Controls with pictures and graphs, and remote keys that act

**Quick Controls**

- **Pictures on tiles (Pro).** Show album art, a person’s photo, a camera snapshot or your own image, in place of the icon or as the tile’s background.
- **Graphs on sensor tiles (Pro).** See how a temperature or a power reading changed over the last hour, 6 hours, 24 hours or 7 days. [Pictures and graphs](https://github.com/iwinties/herald/blob/v0.13.0/docs/QUICK_CONTROLS.md#pictures-and-graphs-pro)
- **Edit a tile.** **Configure → Edit a tile** changes a tile’s name, icons, colors, size, arrow step and what **OK** does, without YAML. [Edit a tile](https://github.com/iwinties/herald/blob/v0.13.0/docs/QUICK_CONTROLS.md#edit-a-tile)
- **Seven more kinds of tile (Pro).** Vacuums, valves, timers, automations, humidifiers, water heaters and people. On Free they show their state with a **Pro** badge. [Supported entity domains](https://github.com/iwinties/herald/blob/v0.13.0/docs/QUICK_CONTROLS.md#supported-entity-domains)
- **Herald actions.** **OK** on a tile can open a TV app (Pro), start a camera tour (Pro), set the viewing mode (Pro, except Normal) or focus the camera monitor. [Herald actions](https://github.com/iwinties/herald/blob/v0.13.0/docs/QUICK_CONTROLS.md#safety-confirmations--custom-tap-actions)
- **The same panel on every TV.** Tiles, chips and titles now have the same sizes on Android TV, Fire TV, Samsung and LG and in Design Studio, so your panel can look a little different after the update. The staggered grid now also works on Samsung and LG. For cards of equal height next to each other, choose **Panel and dock → Grid rows → Even rows**.
- **Android TV and Fire TV.** Compact cards show their state, such as the time left on a timer. `meter_style` now also changes the slider on the tile.

**Remote keys and buttons**

- **Run a tile or an action from the remote (Pro).** In Home Assistant, **Press**, **Hold** and **Double press** on a learned key can press a Quick Controls tile or run a script, a scene, a light or a Herald action, without an automation. Suggested by [@vednolacni](https://github.com/vednolacni) in [#18](https://github.com/iwinties/herald/issues/18). [Remote keys](https://github.com/iwinties/herald/blob/v0.13.0/docs/HOME_ASSISTANT.md#events)
- **The same for buttons over ADB (Pro).** Set Press and Hold under **Remote buttons (ADB) → Button actions**. Android still performs the button’s normal action. [Remote buttons over ADB](https://github.com/iwinties/herald/blob/v0.13.0/docs/HOME_ASSISTANT.md#remote-buttons-over-adb)
- **See what a key does.** The Remote keys screen on Android TV and Fire TV now names what Home Assistant runs, such as **Porch light**.

**Web pages on cards (Pro)**

- **Up to three at once.** This includes pinned pages. TVs with little memory still show one. [Web cards](https://github.com/iwinties/herald/blob/v0.13.0/docs/API.md#web-cards)
- **Floating pages.** A page with a transparent background floats over the picture with its buttons below. To keep the card, name a Look or a style field such as `border`.
- **Steadier layout.** The empty strips above and below some pages are gone, and the automatic height no longer jumps.

**Languages**

- **Slovenian** in Home Assistant, on Android TV and Fire TV and in the [setup guide](https://herald.tbrkr.co/sl?ref=release), translated by [@vednolacni](https://github.com/vednolacni) in [#17](https://github.com/iwinties/herald/pull/17).
- **[Design Studio](https://herald.tbrkr.co/editor?ref=release)** in German, Spanish, French, Italian, Dutch and Slovenian.
- More than 150 corrections in the other languages.

**Faster and steadier**

- **A TV that is off holds up nothing.** Cards reach the other TVs at once, also with **One reply across TVs**. Home Assistant notices within seconds when a TV loses power for a moment, and reply buttons work right after it restarts.
- **Quick Controls.** The first press after the TV was away works. One tile’s running action no longer blocks the others, and a panel change no longer interrupts a cover, a valve or a Herald action.
- **MQTT.** Events go out at once instead of up to half a second later. A button press on a connection that died unnoticed arrives a few seconds later instead of being lost.
- **Cameras.** MJPEG stays live on Android TV and Fire TV when the camera sends faster than the TV can decode. On LG, snapshot cameras refresh, RTSP no longer stops at a split packet, a picture that stands still for two minutes keeps its stream, and a wall plays more than six MJPEG cameras from one address.

**Samsung and LG**

- **Back closes a pairing code** that an app asked for, and **transparent web pages** show the card behind them, as on Android TV.
- **Samsung, Tizen 4 (2018 TVs).** Google Fonts, theme codes, ntfy, and pictures and cameras with an HTTPS address work. Before, the TV refused every HTTPS address. A public address needs a certificate from Let’s Encrypt or Google.
- **Samsung, Tizen 4 to 8.** The remote reaches the buttons of cards with a web page or a WebRTC camera. Chips, tiles and hints fit the text in every font, and a panel with narrow chips no longer cuts off its title.
- **Samsung.** Text no longer becomes far too large or too bold the first time a Look downloads its font, and Herald no longer closes. Passwords and headers for a camera or picture address no longer follow a redirect to another site.
- **LG.** Pressing Back while Herald opens no longer turns later cards into plain LG messages. The clock and chips follow **Clock and chip edge inset**. Tiles and chips switch to a Google Font as soon as it has downloaded.

**Installers**

- **Samsung.** The installer asks before it replaces an expired author certificate, because the new one can require a reinstall. Automatic updates keep working when a TV gets a new address.
- **LG.** Developer Mode is renewed soon after each start of the installer, not only once a day.
- **Obtainium.** There is now a preset for the Herald Remote Keys add-on.

**Other fixes**

- Home Assistant: forms keep what you typed after an error, urgent spoken cards skip the queue, and three blueprints handle a missing TV, a restart or an empty key.
- Android TV and Fire TV: text and tiles switch to a Google Font as soon as it has downloaded, also on Free, and the shadow of a short card keeps its shape while the card changes size.
- Design Studio: changing a gradient back to a plain or tinted background updates the preview, and every tile that can draw a graph offers one.

**Updating** · Update the Home Assistant integration to `0.13.0` and restart Home Assistant, then update the TV app. Samsung moves to receiver `0.6.0` and LG to `0.4.0`. Pictures, graphs and the new panel sizes need both. The new kinds of tile, **Edit a tile** and actions on remote keys work with the TV app you have. Update the Samsung installer to `0.1.5` and the LG installer to `0.1.10`. Before you go back to an older integration, remove new kinds of tile, pictures, graphs and **Even rows** from your panels.

**Testing scope.** Automated tests passed. We also compared the new tiles and panels on Android TV and Samsung emulators and, for LG, in a desktop browser. We have not tested this release on a physical TV.
<!-- /release -->

## 0.12.0

<!-- release:v0.12.0 -->
### The TV turns on for the messages that matter

**All TVs**

- **Turn the TV on for a card.** Switch on **Turn the TV on** in `herald.show_card` or `herald.show_monitor`. Android TV and Fire TV wake by themselves. Other TVs use their own entity in Home Assistant or Wake-on-LAN. The TV stays on afterwards unless you also choose **Turn the TV off afterwards**, and many TVs stay on even then, because Herald turns a TV off only when it can tell that nobody used it. [What each TV can do](https://github.com/iwinties/herald/blob/v0.12.0/docs/HOME_ASSISTANT.md#turn-the-tv-on-for-a-card)
- **Exact card width and border colors.** Set `width` to a percentage of the screen or to pixels, such as `40` or `"720px"`. Give a card, all its buttons or one button a border color. All of it is in Design Studio. [Looks and buttons](https://github.com/iwinties/herald/blob/v0.12.0/docs/STYLES.md#exact-width)
- **Live text.** Write `{clock}` or `{remaining}` in a card and the TV keeps the time or the countdown up to date. [Example](https://github.com/iwinties/herald/blob/v0.12.0/docs/HA_ACTIONS.md#show-the-time-left)
- **A card when the washing machine is done.** A new blueprint watches the power an appliance uses and reminds you until someone presses **Done**. [Blueprints](https://github.com/iwinties/herald/blob/v0.12.0/docs/HOME_ASSISTANT.md#blueprints)
- **Automatic updates wait for what is on screen.** An update no longer closes a card, camera, HUD or sound. It installs after 24 hours at the latest. This starts with the first update after this one.
- **Media player (Pro).** Turn the TV on and off, seek and set an exact volume, where the TV allows it. If no player confirmed play or pause, `herald.media_command` now says so.
- **Pinned web pages (Pro).** Save up to four pages per TV and switch them on and off from Home Assistant. [Pinned web pages](https://github.com/iwinties/herald/blob/v0.12.0/docs/HOME_ASSISTANT.md#pinned-web-pages)
- **Dutch.** Home Assistant and the Android TV and Fire TV app are now available in Dutch.
- **Node-RED.** An example flow shows a doorbell card and returns the answer from the remote. [Import it](https://github.com/iwinties/herald/blob/v0.12.0/docs/WITHOUT_HOME_ASSISTANT.md#node-red)

**Android TV and Fire TV**

- **OK works next to Herald’s remote keys.** On some Google TV home screens, the OK button could stop working while Herald’s remote key service was on. Herald’s service no longer has the property that causes it.
- Herald answers sooner after the TV starts, and TCL TVs that update over ADB now let Herald start by itself. [Staying alive on TCL TVs](https://github.com/iwinties/herald/blob/v0.12.0/docs/SETUP.md#staying-alive-on-tcl-tvs)
- **What was watched last.** With the Remote shortcut edition and one ADB permission, Herald reads the series, season and episode from the Watch Next row. It is off until you grant it.

**LG `0.3.0`** · A color with transparency in a Look now shows that transparency.

**Updating** · Update the Home Assistant integration to `0.12.0` and restart Home Assistant. Update the Samsung installer to `0.1.4` and the LG installer to `0.1.9`, so TV updates wait there too. Samsung moves to receiver `0.5.0`. Daily automatic TV updates are on by default for eligible TVs and can interrupt Herald briefly ([how to opt out](https://github.com/iwinties/herald/blob/v0.12.0/docs/SETUP.md#automatic-tv-updates)). Google Play gets this version later.

**Testing scope.** Automated tests passed. We also ran the new features on Android TV and Samsung emulators, and the LG app on LG’s own webOS 24 and webOS 26 firmware in an emulator. We have not tested this release on a physical TV.
<!-- /release -->

## 0.11.9

<!-- release:v0.11.9 -->
### LG: the remote stays with your show

**LG `0.2.9`**

- **A card without buttons leaves the remote with what you’re watching.** On LG TVs it used to take the remote when it opened, so your next key press closed the card instead of reaching your app or input. The same goes for cameras in the corner, chips and the clock. Cards with buttons still take the remote until you answer or dismiss them.
- **Pressing a key while Herald is still opening no longer closes it.** **Back** still does.
- **Volume, mute and switching inputs work without root (Pro).** Herald called services that LG TVs don’t have. The TV’s inputs now appear as sources in Home Assistant. Listing installed apps and showing the current app still need a rooted TV. [LG features](https://github.com/iwinties/herald/blob/v0.11.9/docs/SETUP.md#lg-webos)

**Android TV, Fire TV and Samsung** · No changes in the TV apps. Android TV and Fire TV move to `0.11.9` with the release. Samsung stays on receiver `0.4.3`.

**Updating** · Update the Home Assistant integration to `0.11.9` and restart Home Assistant. Daily automatic TV updates are on by default for eligible TVs and can interrupt Herald briefly ([how to opt out](https://github.com/iwinties/herald/blob/v0.11.9/docs/SETUP.md#automatic-tv-updates)). Installers stay on `0.1.3` for Samsung and `0.1.8` for LG.

**Testing scope.** Automated tests passed. We also ran the LG app on LG’s own webOS 24 and webOS 26 firmware in an emulator. We have not tested this release on a physical TV.
<!-- /release -->

## 0.11.8

<!-- release:v0.11.8 -->
### Get back to your cameras, and web pages on every TV

**All TVs**

- **You can always get back to a camera on screen.** Open the HUD and press toward it, press its Quick Controls tile, or use a remote key set to **Focus monitor**. **Back** on a small camera gives the remote back to your program. [How it works](https://github.com/iwinties/herald/blob/v0.11.8/docs/SETUP.md#focus-a-camera-monitor-with-the-remote)
- **The HUD is easier to follow.** Arrows go to the nearest control and one bold ring marks it. A filled tile now only means that the device is on.
- **Web cards (Pro) show dashboards and any web page the same way on every TV.** If a page can’t open, the card says why. [Web cards](https://github.com/iwinties/herald/blob/v0.11.8/docs/API.md#web-cards)
- **Quick Controls.** Give a camera tile its own [Look and time limit](https://github.com/iwinties/herald/blob/v0.11.8/docs/QUICK_CONTROLS.md). Thermostat tiles light up only while heating, cooling, drying or running the fan. Lights that can’t dim no longer show brightness arrows.

**Samsung `0.4.3`**

- Web cards now open on Tizen 9 and later. They used to stay empty.
- Fixed two crashes: when a card or panel needed a new window on Tizen 9 and later, and when a WebRTC camera closed on Tizen 10.
- The pairing screen names the app its code is for and shows the time left. Text on lit tiles is readable in Looks with their own artwork.

**LG `0.2.8`** · A camera in the corner no longer takes the remote from your program. Camera tours can be reached from the HUD.

**Changed** · Pressing the tile of an open camera now goes to it instead of closing it. Choose **Dismiss** to close it.

**Updating** · Update the Home Assistant integration to `0.11.8` and restart Home Assistant. Daily automatic TV updates are on by default for eligible TVs and can interrupt Herald briefly ([how to opt out](https://github.com/iwinties/herald/blob/v0.11.8/docs/SETUP.md#automatic-tv-updates)). Google Play gets this version later. Installers stay on `0.1.3` for Samsung and `0.1.8` for LG.

**Testing scope.** Automated tests passed. We also checked the remote and web cards on Android TV and Samsung emulators, and LG in a browser. We have not tested this release on a physical TV.
<!-- /release -->

## 0.11.7

<!-- release:v0.11.7 -->
### Easier pairing

- **Adding any supported TV in Home Assistant is easier to follow.** The first screen asks only for the TV’s address, and the next one only for the six-digit code. One-time pairing secrets moved into a closed section, and a code typed there by mistake leads you to the right screen. [Add a TV](https://github.com/iwinties/herald/blob/v0.11.7/docs/HOME_ASSISTANT.md#add-a-box)
- **You can add a TV by address even if Home Assistant already discovered it.** Setup used to stop because it was “already in progress”.
- **An expired or locked code no longer leaves you stuck.** Home Assistant offers a new one. A code that is already on the TV has its own screen instead of an error, and you can type a code the way the TV groups it, such as `123 456`.
- **LG webOS Preview · Receiver `0.2.7`:** The pairing screen says which app its code is for and what to do next, and shows the fingerprint the way Home Assistant does. Codes disappear when they expire or when Herald restarts, and a late notification no longer shows an earlier code.

**Android TV, Fire TV and Samsung** · No functional changes in the TV apps. The new Home Assistant screens apply to these TVs too. Android TV and Fire TV move to `0.11.7` with the release. Samsung stays on receiver `0.4.2` and installer `0.1.3`, and the LG installer stays on `0.1.8`.

**Updating** · Update the Home Assistant integration to `0.11.7` and restart Home Assistant. TVs that are already paired stay paired. Daily automatic TV updates remain on by default for eligible TVs: a running [LG installer](https://github.com/iwinties/herald/blob/v0.11.7/docs/SETUP.md#lg-webos) updates the TV in place to `0.2.7`, and Home Assistant updates eligible Android TVs over ADB, which can interrupt Herald briefly ([how to opt out](https://github.com/iwinties/herald/blob/v0.11.7/docs/SETUP.md#automatic-tv-updates)).

**Testing scope.** Automated package, browser and Home Assistant tests passed, including pairing against the LG and Samsung receivers. We have not tested this release on a physical LG TV.
<!-- /release -->

## 0.11.6

<!-- release:v0.11.6 -->
### LG webOS Preview · Receiver 0.2.6

- **Home Assistant starts Herald on LG by itself.** If the TV is also set up in Home Assistant’s LG webOS TV integration, the Herald integration opens Herald quietly when the TV is on and Herald isn’t answering. Nothing appears on screen. It tries up to three times each time the TV turns on and needs receiver `0.2.5` or later. Turn it off or choose the TV under **Configure → TV settings → Start Herald on LG**. [How it works](https://github.com/iwinties/herald/blob/v0.11.6/docs/HOME_ASSISTANT.md#start-herald-on-lg-after-a-restart)
- **The full-access pairing screen names the app that asked for the code**, such as Home Assistant or Gladys.

**Android TV, Fire TV and Samsung** · No functional changes. Android TV and Fire TV move to `0.11.6` with the release. Samsung stays on receiver `0.4.2` and installer `0.1.3`, and the LG installer stays on `0.1.8`.

**Updating** · Update the Home Assistant integration to `0.11.6` and restart Home Assistant. Daily automatic TV updates remain on by default for eligible TVs: a running [LG installer](https://github.com/iwinties/herald/blob/v0.11.6/docs/SETUP.md#lg-webos) updates the TV in place to `0.2.6`, and Home Assistant updates eligible Android TVs over ADB, which can interrupt Herald briefly ([how to opt out](https://github.com/iwinties/herald/blob/v0.11.6/docs/SETUP.md#automatic-tv-updates)).

**Testing scope.** Automated package, browser and Home Assistant tests passed. We have not tested this release on a physical LG TV, so the automatic start may behave differently by model and firmware.
<!-- /release -->

## 0.11.5

<!-- release:v0.11.5 -->
### LG webOS Preview · Receiver 0.2.5 and installer 0.1.8

- **Settings open from the Home icon again.** With the clock turned on and no Quick Controls, opening Herald from Home showed only the clock, and Settings stayed out of reach. Herald now opens Settings when it has nothing else to show. If you use Quick Controls, open Herald once for the controls and again for Settings. ([#15](https://github.com/iwinties/herald/issues/15))
- **More ways to start Herald after the TV restarts in Developer Mode.** LG doesn’t start sideloaded apps at power-on. If the background start fails, installer `0.1.8` opens Herald quietly on a TV with receiver `0.2.5`: nothing appears on screen and the window closes after a few seconds. Every TV start gets a fresh set of tries. [Recovery and retry limits](https://github.com/iwinties/herald/blob/v0.11.5/webos/installer/README.md#automatic-tv-updates)
- **New blueprint: Start Herald when an LG TV turns on.** If you use Home Assistant’s LG webOS TV integration, this blueprint opens Herald quietly each time the TV turns on. The LG “stopped answering” repair now points to it. [Import the blueprint](https://github.com/iwinties/herald/blob/v0.11.5/docs/HOME_ASSISTANT.md#blueprints)

**Android TV, Fire TV and Samsung** · No functional changes. Android TV and Fire TV move to `0.11.5` with the release. Samsung stays on receiver `0.4.2` and installer `0.1.3`.

**Updating** · Update the Home Assistant integration to `0.11.5` and restart Home Assistant. Update the [LG installer](https://github.com/iwinties/herald/blob/v0.11.5/docs/SETUP.md#lg-webos) to `0.1.8`, then update the TV in place to `0.2.5` to keep pairings and [original Free limits](https://github.com/iwinties/herald/blob/v0.11.5/docs/MIGRATION.md#keep-your-original-free-limits). Daily automatic TV updates remain on by default for eligible TVs, so a running installer updates an eligible LG TV by itself and Home Assistant updates eligible Android TVs over ADB, which can interrupt Herald briefly ([how to opt out](https://github.com/iwinties/herald/blob/v0.11.5/docs/SETUP.md#automatic-tv-updates)).

**Testing scope.** Automated package, browser and Home Assistant tests passed. We have not tested this release on a physical LG TV, so the quiet start and the blueprint may behave differently by model and firmware.
<!-- /release -->

## 0.11.4

<!-- release:v0.11.4 -->
### Optional anonymous usage statistics (off by default)

- Android TV / Fire TV (`0.11.4`), Samsung Tizen (`0.4.2`), LG webOS (`0.2.4`) and the Home Assistant integration (`0.11.4`) add an optional **Share anonymous usage statistics** setting under Privacy / Settings.
- **It starts off by default** and never prompts repeatedly. When turned on, a TV or Home Assistant shares occasional anonymous counts of version, platform, coarse device category, active milestones, monthly feature categories and household TV count bucket (`1`, `2`, `3` or `4+`) with `herald.tbrkr.co`.
- No persistent device ID, license key, IP log, notification text, camera URL or entity ID is sent. Herald Companion for iOS and Android remains at zero analytics. [Privacy policy](https://github.com/iwinties/herald/blob/v0.11.4/docs/PRIVACY.md#optional-anonymous-usage-statistics-tv-receivers--home-assistant-starting-0114)

**Updating** · Update the Home Assistant integration to `0.11.4` and restart Home Assistant. Update TVs in place (`0.11.4` Android/Fire TV, `0.4.2` Samsung via installer `0.1.3`, `0.2.4` LG via installer `0.1.7`) to keep pairings and [original Free limits](https://github.com/iwinties/herald/blob/v0.11.4/docs/MIGRATION.md#keep-your-original-free-limits). Daily automatic TV updates remain on by default for eligible TVs ([how to opt out](https://github.com/iwinties/herald/blob/v0.11.4/docs/SETUP.md#automatic-tv-updates)).
<!-- /release -->

## 0.11.3

<!-- release:v0.11.3 -->
### Camera alerts on LG TVs and richer Companion alerts

- If video won’t start or freezes, LG camera alerts can switch to **Backup view** (**Last seen** marks a still).
- To avoid interrupting a show, try **Protect current playback**. Use **Test a camera** in Home Assistant to [compare playback options](https://github.com/iwinties/herald/blob/v0.11.3/docs/HOME_ASSISTANT.md#camera-playback-on-lg-webos).
- Saved Home Assistant tours use each TV’s playback settings and share its two push feeds with alerts and monitors. Offline warnings for LG and Samsung TVs point to the right installer.
- **Companion 1.1.1 phone alerts:** With Herald Complete, **Title & message** rules show full text (including recent chat messages on Android), plus optional alert pictures and up to three TV remote action buttons (Android 12+). Without Complete, **Title & message** sends a 10-character preview; **Preset only** and **Title only** stay free. [Forward phone alerts](https://github.com/iwinties/herald/blob/v0.11.3/docs/COMPANION.md#forward-phone-alerts)

**Updating** · Update the Home Assistant integration to `0.11.3` and restart Home Assistant. Update TVs in place (`0.11.3` Android/Fire TV, `0.4.1` Samsung via installer `0.1.3`, `0.2.3` LG via installer `0.1.7`) to keep pairings and [original Free limits](https://github.com/iwinties/herald/blob/v0.11.3/docs/MIGRATION.md#keep-your-original-free-limits). Daily automatic TV updates remain on by default for eligible TVs ([how to opt out](https://github.com/iwinties/herald/blob/v0.11.3/docs/SETUP.md#automatic-tv-updates)).
<!-- /release -->

## 0.11.2

<!-- release:v0.11.2 -->
### Photos, announcements and viewing modes

- Press **Expand** on a photo from Companion to see it full screen. Press **Back** to shrink it. Herald keeps the original proportions.
- Choose which announcements play in each viewing mode. Cinema, Gaming and Night allow urgent audio by default. Guest stays silent.
- Adjust volume and chimes for each TV. Samsung and LG can play voice notes from Companion.
- In Home Assistant, use `herald.set_audio` for TV settings or choose a volume for a single Cast announcement.
- The Samsung installer now handles TVs that ask for a host key. It also helps you spot a wrong PC address or a TV clock that needs adjusting.

**Android TV and Google TV** · [Get Herald on Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald). Play handles updates for this edition. If you already use an APK, keep your current edition.

**Updating** · Update the Home Assistant integration to `0.11.2` and restart Home Assistant. Update TVs in place (`0.11.2` Android/Fire TV, `0.4.1` Samsung via installer `0.1.3`, `0.2.2` LG via installer `0.1.7`) to keep pairings and [original Free limits](https://github.com/iwinties/herald/blob/v0.11.2/docs/MIGRATION.md#keep-your-original-free-limits). Daily automatic TV updates remain on by default for eligible TVs ([how to opt out](https://github.com/iwinties/herald/blob/v0.11.2/docs/SETUP.md#automatic-tv-updates)).

<!-- /release -->

## 0.11.1

<!-- release:v0.11.1 -->
### LG webOS Preview · Receiver 0.2.1 and installer 0.1.7

Herald now releases passive overlays so you can keep using the Magic Remote. If the overlay cannot open, Herald limits retries and can use LG notifications for active cards and pairing requests. Diagnostics report whether a chip reached the screen and whether camera video stopped producing frames.

**Update in place.** Update the [LG installer](https://github.com/iwinties/herald/blob/v0.11.1/docs/SETUP.md#lg-webos), select your TV and choose **Install / Update Latest Release**. Keep your app data and renew Developer Mode before it expires. Updating the Home Assistant integration alone leaves the TV package unchanged.

**After a restart**, leave the installer running with automatic TV updates enabled. For example, if Herald stops answering after the TV wakes, check **Automatic TV updates → Refresh status**. The installer checks eligible Developer Mode TVs about once a minute and tries to start Herald in the background. If LG denies startup, open Herald manually. [Recovery and retry limits](https://github.com/iwinties/herald/blob/v0.11.1/webos/installer/README.md#automatic-tv-updates)

Automatic TV updates are on by default for eligible TVs, including existing installations. Turning them off for a TV also stops background recovery. Custom and pinned installs stay paused.

**Testing scope.** Automated package, browser and Home Assistant tests passed. We have not tested this release on a physical LG TV. Standby recovery, Magic Remote behavior over apps and HDMI, and camera playback can vary by model and firmware.
<!-- /release -->

## 0.11.0

<!-- release:v0.11.0 -->
### Keep your Free limits when you update

**Update in place and keep Herald’s app data.** A TV set up before this release keeps its original Free limits through future updates, even if you skip a version or have Pro today. This includes requests sent only by an automation. You can still use 12 chips, 3 Quick Controls, 32 saved custom Looks, 4 buttons or phone answers, 9 simultaneous feeds, automatic rotation, timed paging and preload-all.

Use the same Android edition or Google Play. On Samsung, use the same author profile and cancel if asked to reinstall. Renew LG Developer Mode before it expires. Removing the app or clearing its data can erase your original limits, settings and pairings. [Update checklist](https://github.com/iwinties/herald/blob/v0.11.0/docs/MIGRATION.md#keep-your-original-free-limits)

### Let the laundry wait for a pause

With TV Pro, Cinema keeps cards clear of subtitles, Gaming leaves room for your HUD, Night quiets routine alerts and Guest hides personal items. Group updates in Activity, set rules or switch modes yourself. Save up to 8 [Quick Controls panels](https://github.com/iwinties/herald/blob/v0.11.0/docs/QUICK_CONTROLS.md#saved-panels) and 8 [camera tours](https://github.com/iwinties/herald/blob/v0.11.0/docs/CAMERAS.md#saved-camera-tours) per TV. Manager phones can switch modes and panels and run tours.

Try [Cinema in Studio](https://herald.tbrkr.co/recipes#cinema). With a [playback signal](https://github.com/iwinties/herald/blob/v0.11.0/docs/HOME_ASSISTANT.md#viewing-modes), this card waits up to two minutes for a pause. Leave your doorbell immediate.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: laundry
  message: The washing machine has finished
  announce: false
  delivery: on_pause
  wait_s: 120
```

### What a new TV includes

- **Free** includes 3 chips, 2 Quick Controls, 3 saved custom Looks, 2 buttons per card or monitor (including Expand and Dismiss), 2 phone answers and 4 simultaneous feeds. Manual switching, compatible preload-next, sending to one TV and the current reply stay Free. Home Assistant and Companion keep separate one-import allowances and 24-hour edit windows.
- **TV Pro** raises those limits to 12 chips, 10 controls, 32 Looks, 6 buttons, 4 answers and 9 feeds. It adds automatic rotation, timed paging and preload-all. [Herald Complete](https://github.com/iwinties/herald/blob/v0.11.0/docs/COMPANION.md#tv-and-mobile-access) includes the mobile reply inbox and multi-TV sending.
- **Preview Pro** in settings. After regular use, a Free TV may offer a dismissible settings demo at most monthly. You can turn it off. Paid TVs skip it.

### Other fixes and updates

Home Assistant recognizes more Android remote keys and can follow a controller when its input number changes. LG clears expired pairing codes, preserves leading zeros and reports notification health separately.

Update Home Assistant’s integration to **0.11.0** and restart Home Assistant. HACS and Marketplace update only the integration. TV versions are **0.11.0** on Android TV and Fire TV, **0.4.0** on Samsung and **0.2.0** on LG. Update the Samsung installer or add-on to **0.1.2** and LG’s to **0.1.5**.

**Daily TV updates, including published prereleases, default to on for eligible existing and new TVs.** Updates can interrupt Herald. Android TV and Fire TV need ADB update permission and keep the installed edition. Google Play and Remote Keys update separately. Samsung and LG need the installer running. Both installer add-ons start on boot by default. [How to opt out per TV](https://github.com/iwinties/herald/blob/v0.11.0/docs/SETUP.md#automatic-tv-updates)
<!-- /release -->

## 0.10.4

<!-- release:v0.10.4 -->
### LG webOS startup and installer recovery

**LG receiver `0.1.3`** fixes a startup crash on LG firmware that calls the service with an undefined name. On rooted TVs, the new boot script prefers the Homebrew Channel launcher and keeps a fallback for older installations. If another process is already listening on the receiver port, the script leaves it running. Cold restart the TV and use **Check TV** to confirm the new version. LG support remains in preview. These fixes passed automated checks and still need confirmation on a retail TV.

**Update the LG installer to `0.1.4`** separately from the Home Assistant integration. Open the updated add-on or standalone wizard, select the saved TV and choose **Install / Update Latest Release**. If you already upgraded the receiver with an older boot script, run `node webos/installer/app/cli.mjs elevate --tv living-room` once with your saved TV ID. [LG setup](https://github.com/iwinties/herald/blob/v0.10.4/docs/SETUP.md#lg-webos)

**Rooted TV asking for an SSH password?** Authorize a dedicated public key on the TV first. Enroll its unencrypted private key in the wizard over HTTPS or localhost, or use the CLI’s `enroll-root --key` option. Password prompts are unsupported. [Rooted SSH keys](https://github.com/iwinties/herald/blob/v0.10.4/webos/installer/README.md#rooted-ssh-keys)

### Updating Herald

Update the Home Assistant integration to `0.10.4` and restart Home Assistant. HACS updates the integration separately from TV apps. Android TV and Fire TV move to `0.10.4`. Samsung stays at `0.3.2` with installer `0.1.1`.

Daily updates, including published prereleases, default to on for existing and new eligible TVs. Updates can interrupt Herald. On Android TV and Fire TV, this requires permission for Herald to update over ADB. Clear **Keep Herald updated daily, including prereleases** to opt out. On LG and Samsung, the installer must be running. Both installer add-ons default to **Start on boot**. Choose **Turn off** beside a TV to opt out. [Automatic TV updates](https://github.com/iwinties/herald/blob/v0.10.4/docs/SETUP.md#automatic-tv-updates)
<!-- /release -->

## 0.10.3

<!-- release:v0.10.3 -->
### LG webOS pairing and startup fixes

- **LG webOS `0.1.2`:** generates standard hyphenated UUID v4 device IDs so Herald Companion on Android and iOS accepts the TV, hardens background JS service cold-start registration and resilient data-directory selection, keeps on-TV Settings visible with live IP:port, TLS fingerprint, phone-first Companion pairing guidance and a dedicated Home Assistant admin code action, and falls back cleanly to Settings with a Reconnect option instead of closing blank when the background service is slow to answer.
- **LG webOS installer `0.1.3`:** adds a post-launch Luna service wake ping, widens cold-boot HTTPS `:7979` readiness retries across 15 seconds, serializes wizard job polling, and updates Step 4 pairing instructions for phone-first Companion setup and manual Home Assistant IP entry.

### 74-Look visual parity across all four TV receivers

Android TV (`0.10.3`), Samsung Tizen 9.0+ and 4.0-8.x (`0.3.2`), LG webOS (`0.1.2`) and Design Studio now render sculpted motif status chip readouts and sizing, canonical countdown timers, tile indicators and compact Quick Controls rows, `[Back] to close` hints, confirmed single-camera `Live` badges and floating camera icon buttons consistently across all 74 Looks. Samsung Tizen 9.0+ also partitions pooled overlay windows by size bucket to prevent cross-aspect stretch on first draw.

**Updating** · Update the Home Assistant integration to `0.10.3`, restart Home Assistant and update each TV receiver (`0.10.3` on Android TV and Fire TV, `0.3.2` on Samsung Tizen with installer `0.1.1`, `0.1.2` on LG webOS with installer `0.1.3`). Existing pairings carry over. [Installation and updates](https://github.com/iwinties/herald/blob/v0.10.3/docs/SETUP.md)
<!-- /release -->

### LG webOS `0.1.2` and installer `0.1.3`

- **Canonical UUID v4 device identity:** the LG webOS receiver now generates RFC 4122 lowercase UUID v4 device IDs required by Herald Companion for Android and iOS, deterministically hyphenating legacy 32-hex identities on disk while keeping existing certificates and pins intact.
- **Reliable service activation and storage:** registers background service methods synchronously before listeners bind (queueing cold-start bridge replies), verifies write/rename/unlink before picking a data directory (preserving existing state and flagging temporary storage explicitly), and tracks visible vs hidden overlay sockets so hidden windows do not block incoming pairing or notification launches.
- **On-TV pairing UX and bridge recovery:** Settings displays `Local Service Connected` with TV IP:port, TLS fingerprint, client count, phone-first Companion pairing steps (avoiding HTTP 409 conflicts from TV-initiated sessions), and a dedicated **Pair Home Assistant (Admin)** action. The on-TV overlay adds bounded service-bridge retries with transport fallback, automatic port reacquisition after service restarts, foreground window activation on relaunch, cold Settings-shortcut preservation, and a Settings fallback screen on offline startup.
- **Installer `0.1.3`:** pings the bundled background service after launch (distinguishing permission denial from startup errors), retries HTTPS `:7979` across the 15-second cold-boot window, serializes wizard job polling, and updates Step 4 handoff text for phone-first Companion pairing.

### Four-receiver 74-Look visual parity (`0.10.3` / Tizen `0.3.2` / webOS `0.1.2`)

- Aligned motif status chip readouts and `chip_size` scaling, canonical countdown formatting (`tabular-nums`), tile switches/percentages/chevrons and compact HUD rows, locale-aware 12h/24h clocks, keycap tooltips, right-aligned `[Back] to close` hints, `3%` outer card margins, pure edge glow for `ambient-glow`, confirmed single-camera `Live` badges, and icon-only floating camera buttons across Android TV, Tizen 9.0+ NUI, Tizen 4.0-8.x ElmSharp, LG webOS and Design Studio.
- Partitioned Tizen 9.0+ pooled overlay windows into 6 size/shape buckets so wide HUD bars and large centered cards draw cleanly on the first frame.

## 0.10.2

<!-- release:v0.10.2 -->
### Send a message from your phone

Get Herald Companion on [Google Play for Android](https://play.google.com/store/apps/details?id=co.tbrkr.herald.companion) or the [App Store for iPhone and iPad](https://apps.apple.com/app/id6847168187). Pair one TV for free, ask “Ready for dinner?” and get a reply from the remote.

### Check your TV update settings

**Daily TV updates are on by default for eligible new and existing TVs, including published prereleases.** An update can interrupt Herald. You may need to reopen it.

- **Android TV and Fire TV** require explicit TV app update permission over ADB in Home Assistant. The installed Standard or Remote shortcut edition stays the same. To opt out per TV, open **Configure → TV settings → TV app updates (ADB)** and clear **Keep Herald updated daily, including prereleases**.
- **Samsung installer 0.1.1 and LG installer 0.1.2** can pick up existing TVs. Both Home Assistant add-ons start automatically by default. To opt out, select **Turn off** beside the TV in **Automatic TV updates**.

[Review automatic updates and installation requirements](https://github.com/iwinties/herald/blob/v0.10.2/docs/SETUP.md#automatic-tv-updates).

**LG installation fix.** If installation stopped after upload and showed only an OpenSSH warning, update the LG installer to 0.1.2 and retry. The webOS TV app stays at 0.1.1.

Home Assistant actions now accept Herald media player entities. Remote button detection also explains when a key is unsupported.
<!-- /release -->

### Android TV and Fire TV updates through Home Assistant

**Daily updates now default to on for TVs already authorized for Herald app updates over ADB.** This includes existing connections. Home Assistant follows [official releases, including published prereleases](docs/SETUP.md#automatic-tv-updates), even when the integration is older. It keeps the installed Standard or Remote shortcut edition. An update restarts Herald.

For manual installs only, open **Configure → TV settings → TV app updates (ADB)** and clear **Keep Herald updated daily, including prereleases**. Debugging, remote buttons or shortcut recovery alone grant no install permission. Google Play and the separate Remote Keys add-on keep their own update paths.

### Automatic TV updates for Samsung and LG

**Daily TV updates are on by default, including published prereleases.** Starting with installer 0.1.1, the running installer can pick up [existing Samsung and LG installations](docs/SETUP.md#automatic-tv-updates) automatically. It checks for a newer compatible receiver and verifies the TV, installed version and package checksum before updating. It never performs a first install automatically.

To keep manual control, clear **Keep Herald updated daily** during installation or choose **Turn off** beside the TV under **Automatic TV updates**. The installer remembers your choice. An update may interrupt Herald and you may need to reopen it.

### Home Assistant actions and ADB remote buttons

- Herald actions (such as `herald.set_hud` and `herald.show_card`) now accept a connected TV’s Herald `media_player.*` entity alongside `notify.*` and `device_id`.
- **Remote buttons (ADB)** press-to-detect now distinguishes an unsupported button press from silence without sending unsupported key names, records skipped keyboard-like inputs in diagnostics as a plain integer, redirects ADB authorization errors during detection to the MD5 fingerprint screen, and rolls over its 30-minute stream without a false `stream_error`.

## 0.10.1

<!-- release:v0.10.1 -->
### Quick Controls that match your Look

Choose **Quick Controls** in [Design Studio](https://herald.tbrkr.co/editor?ref=release) to see actual panels for all 64 Pro Looks. The 30 sculpted Looks now open with their suggested layout on a new panel. Tap a control to move focus, then try [Louver’s expanding slats](https://herald.tbrkr.co/editor?ref=release#controls.louver), [Aperture’s dial](https://herald.tbrkr.co/editor?ref=release#controls.aperture) or [Whisper’s side rail](https://herald.tbrkr.co/editor?ref=release#controls.whisper).

If you already chose a layout, Studio keeps it. To switch, choose **Use … layout** below the preview. You can recolor the whole panel and still give one tile its own background. This update fixes a problem where importing a panel through Home Assistant could flatten its artwork on the TV.

[Six editable examples](https://github.com/iwinties/herald/blob/v0.10.1/docs/QUICK_CONTROLS.md#try-a-sculpted-panel) · [Home Assistant example](https://github.com/iwinties/herald/blob/v0.10.1/docs/EXAMPLES.md#try-the-dial-or-the-slats) · [All 74 Looks](https://github.com/iwinties/herald/blob/v0.10.1/docs/STYLES.md#browse-all-74)

### More ways to try Herald

Preview a doorbell camera with floating replies or corner icons in Studio and the [Gallery](https://herald.tbrkr.co/themes?ref=release). Follow the new [video guides](https://herald.tbrkr.co/videos) or [setup guide in Spanish](https://herald.tbrkr.co/es).

**Updating** · Update the Home Assistant integration to 0.10.1, restart Home Assistant and update each receiver. Android TV, Google TV and Fire TV use 0.10.1. The preview receivers are Samsung Tizen 0.3.1 and LG webOS 0.1.1. In the Samsung or LG installer, select each TV and choose **Install / Update Latest Release**. HACS updates the integration separately. Your existing pairing carries over. [Installation and updates](https://github.com/iwinties/herald/blob/v0.10.1/docs/SETUP.md)
<!-- /release -->

- The website and Gallery can open a sculpted Quick Controls panel directly for editing. Card lighting and glass effects appear on notifications. Studio shows how their colors translate to controls.
- A new panel uses **Look layout**, **Quick Controls cards** and a **Panel** backdrop for sculpted Looks. The exported settings include the layout and appearance. Individual tile overrides stay in place.
- Home Assistant sends the panel’s named Look with shared colors. Android TV, LG webOS and both Samsung Tizen renderers preserve the artwork when a panel uses a custom background.
- The [Quick Controls guide](docs/QUICK_CONTROLS.md#try-a-sculpted-panel) and [examples](docs/EXAMPLES.md#try-the-dial-or-the-slats) show how to use the same settings in Studio and Home Assistant.

## 0.10.0

<!-- release:v0.10.0 -->
### 30 new sculpted Looks

Herald now has **74 built-in Looks**: 10 Free and 64 Pro. The 30 new sculpted Pro Looks, such as Aperture, Index, Porcelain, Stereo, Satsuma and Whisper, give cards, status chips and Quick Controls their own shapes. Recolor them, keep them still, or use their radial and paged Quick Controls. They work on Android TV, Google TV, Fire TV, Samsung and LG TVs. Preview any Look for free in Design Studio.

[Try the Looks in Studio](https://herald.tbrkr.co/editor?ref=release) · [Browse all 74](https://github.com/iwinties/herald/blob/v0.10.0/docs/STYLES.md#browse-all-74) · [Recolor a sculpted Look](https://github.com/iwinties/herald/blob/v0.10.0/docs/EXAMPLES.md#recolor-a-sculpted-look-or-use-radial-quick-controls)

### Samsung and LG TVs (Preview)

Samsung Tizen `0.3.0` runs on Tizen 4.0 and later. LG webOS `0.1.0` runs with LG’s Developer Mode app or on a rooted TV, and has not yet been tested on a physical LG TV. [Add the Herald add-on repository to Home Assistant](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald) in one click for **Herald Tizen Installer** (port 8099) and **Herald webOS Installer** (port 8098). For Samsung TVs you can also use the single-file desktop installer for Linux, macOS or Windows below.

[Samsung setup](https://herald.tbrkr.co/samsung-tizen-tv-notifications?ref=release) · [LG setup](https://herald.tbrkr.co/lg-webos-tv-notifications?ref=release) · [All platforms](https://github.com/iwinties/herald/blob/v0.10.0/docs/SETUP.md)

### Remote buttons over ADB, now press to detect

With Pro, **Configure → TV settings → Remote buttons (ADB)** detects a button when you press it, gives each button its own event entity (such as `event.your_tv_menu_adb`) and shows the connection status and last press. [Setup and example](https://github.com/iwinties/herald/blob/v0.10.0/docs/HOME_ASSISTANT.md#remote-buttons-over-adb)

**Updating** · Install 0.10.0 in Home Assistant, restart Home Assistant and update the TV app to match. Existing pairings carry over. A custom Look that shares its ID with a new built-in Look is kept as `<id>_custom`.

**TV Downloader codes** · **`7352769`** Standard · **`9414112`** Remote shortcut · **`9247254`** Remote Keys add-on
<!-- /release -->

Herald now runs on Samsung and LG smart TVs as a preview, alongside Android TV, Google TV and Fire TV. Each platform has its own version family: Android TV and Fire TV `0.10.x`, Samsung Tizen `0.3.x` and LG webOS `0.1.x`. [Install guides by platform](docs/SETUP.md)

### 74 Looks across every TV

- **30 sculpted Pro Looks (`look_motifs_v1`).** Fanfare, Porcelain, Index, Canopy, Whisper, Stereo, Odeon, Koi, Departures, Aperture, Bonbon, Extra Life, Cutout, Louver, Form Club, Thread, Sidecar, Proof, Lowlight, Bookmark, Selvedge, Mist, Terrazzo, Reserve, Cove, Sprint, Cobalt, Halftone, Fringe and Satsuma, in Design Studio, Home Assistant, Android TV, Samsung Tizen 9.0+ and 4.0-8.x, and LG webOS. That makes 74 built-in Looks: 10 Free and 64 Pro.
- **Editable motifs.** `motif_color`, `motif_secondary_color`, `motif_surface_color` and `motif_motion` (`auto`, `still`, `normal`) adjust each sculpted Look. `motif_navigation` (`look`, `radial`, `paged`) opts Quick Controls into the Look’s own navigation. Without it, navigation, hold-to-adjust and confirmations are unchanged. [API reference](docs/API.md)
- **Featured order.** Studio, the gallery and the homepage open with Aperture, Aurora Glass, Index, Porcelain, Stereo, Satsuma and Whisper, and preview every Look for free.
- **Upgrade-safe custom Looks.** A custom Look whose ID matches a new built-in Look moves to `<id>_custom` on Android TV, Samsung Tizen and LG webOS.

### Samsung Tizen (`0.3.x`, Preview)

- **Two packages, one installer.** A native receiver for Tizen 9.0 and later and a `tizen40` package for Tizen 4.0-8.x. The installer reads the TV’s Tizen version, not its model year, and picks the right one.
- **Full Look parity on older TVs.** Tizen 4.0-8.x draws all 16 background light effects with an anti-aliased software renderer. Live cameras stay above the card surface, and camera framing reports `camera_crop_v1: false` there so senders show the full picture.
- **Gallery and Design Studio.** The on-TV Gallery lists built-in and custom Looks, applies them to General, Doorbell, Camera, Alert or HUD Chips, and shows a **Design Studio** QR code for making your own.
- **Steadier overlays.** Messages sit flush left, camera wall cells keep 16:9, and the receiver reuses overlay windows instead of creating new ones for every card.

### LG webOS (`0.1.x`, Preview)

- **Overlay receiver and Store Preview.** The sideloaded overlay `.ipk` is the full receiver. The Store Preview build is a card-only Look Gallery without the background receiver.
- **Gallery apply and Design Studio.** The Gallery lists custom Looks, applies the selected Look to general cards over the overlay receiver, and shows a Design Studio QR code. Without the receiver it is marked **Preview only**. Settings adds **Chip position** and **Card position**.
- **HUD and cameras.** Free TVs no longer show paid HUD styles, the **LIVE** badge appears only once video plays, and the D-pad moves through every HUD position.

### Installers and Home Assistant add-ons

- **One-click add-on repository.** [Add the Herald add-on repository](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald) to install **Herald Tizen Installer** (port 8099) and **Herald webOS Installer** (port 8098) side by side, with prebuilt `amd64` and `aarch64` images on GHCR.
- **Samsung desktop installer.** Single-file `herald-tizen-installer` apps for Linux x64, macOS Apple silicon and Windows x64, each with a `.sha256`. Run `serve` and open `http://127.0.0.1:8799`.
- **LG Developer Mode renewal.** The webOS add-on renews LG’s Developer Mode timer every 24 hours while it runs. Rooted `webosbrew` TVs can opt into boot persistence. `install`, `update` and `status` report installation, renewal and boot persistence on separate lines.

### Remote buttons over ADB (Android TV, Pro)

- **Press to detect.** Select **Start listening** and press Back, Menu, volume, media or a color button within 20 seconds. Herald listens across all of the remote’s non-keyboard inputs, so a button that the remote sends on a separate Bluetooth input is still found, and only buttons you press are added. **Choose buttons manually** is still available.
- **One event entity per button.** Each saved button gets an `event.<tv>_<button>_adb` entity with `single_press`, `long_press_start` and `long_press_end`, so automations no longer need `entry_id` or `device_id`. `herald_adb_remote` still fires with the same fields, and existing button setups carry over.
- **Status and diagnostics.** Reopening the form shows the connection state, any error, the configured entities and the last press. Diagnostics now include the monitor’s state, last error, buttons and last press, without input names or paths. [Setup and example](docs/HOME_ASSISTANT.md#remote-buttons-over-adb)

### Across every platform

- **One free custom Look per Samsung or LG TV.** Without Pro, `PUT /v1/looks/<id>` and the `looks` list in `PUT /v1/settings` accept one custom Look per TV, editable for 24 hours, with free identical retries. Android TV and Fire TV are unchanged. [Free import and custom Look policy](docs/QUICK_CONTROLS.md#free-import-and-custom-look-policy)
- **Same pairing rules.** Five wrong codes start a 60-second lockout on every TV.
- **Monitor stream keys.** Android TV now accepts `fallback`, `tls_insecure` and `push` in monitor streams, like the other receivers.
- **Herald Pro copy.** The Android TV Pro screen names Samsung Tizen and LG webOS among the TVs your household license covers, and shows one **Preview Pro Looks** button.

## 0.9.4

<!-- release:v0.9.4 -->
### Herald TV Companion is now available on iOS

[Download Herald TV Companion for iPhone and iPad on the App Store](https://apps.apple.com/app/id6847168187). Send “Dinner’s ready” from your phone and get a reply from the TV remote. You can use one TV for free, with or without Home Assistant.

[Pair your phone](https://github.com/iwinties/herald/blob/v0.9.4/docs/COMPANION.md#pair-a-phone) · [Get Companion for Android](https://play.google.com/store/apps/details?id=co.tbrkr.herald.companion)

### Set up Herald in your language

TV pairing, permissions, shared replies and Pro previews now follow your TV language in **German, French, Russian and Italian**. Home Assistant adds setup, options and repair text in those four languages and **Spanish**. Some advanced TV settings still use English.

[Deutsch](https://herald.tbrkr.co/de?ref=release) · [Français](https://herald.tbrkr.co/fr?ref=release) · [Русский](https://herald.tbrkr.co/ru?ref=release) · [Italiano](https://herald.tbrkr.co/it?ref=release)

### Two things to try in Home Assistant

- **Show the porch when someone arrives.** The [Frigate example](https://github.com/iwinties/herald/blob/v0.9.4/docs/CAMERAS.md#show-the-porch-while-someone-is-there) uses a zone’s person occupancy sensor. A second visitor won’t reopen the camera. The picture closes when the zone clears or after 60 seconds, whichever comes first. This works with Free.
- **Use a remote button to trigger an automation.** With Pro, open **Configure → TV settings → Remote buttons (ADB)** and choose one remote and the buttons you want. This experimental option is off by default. It requires a compatible Android TV and network debugging on a trusted network. The TV still performs its usual action. [Setup and example](https://github.com/iwinties/herald/blob/v0.9.4/docs/HOME_ASSISTANT.md#remote-buttons-over-adb)

**Updating** · Install 0.9.4 in Home Assistant, restart Home Assistant and update the TV app to match. Existing pairings carry over.

**TV Downloader codes** · **`7352769`** Standard · **`9414112`** Remote shortcut · **`9247254`** Remote Keys add-on

[Watch the demo](https://youtu.be/QezYU7b5qIc) · [Two-minute setup](https://youtu.be/w-hY7ra9Dtk) · [Fire TV setup](https://youtu.be/048NN7V6bC0)
<!-- /release -->

### More changes in 0.9.4

- Home Assistant checks the receiver edition before offering Android update and repair actions.
- See the [copyable porch automation](examples/frigate-porch.yaml) and [remote button privacy notes](docs/PRIVACY.md#remote-buttons-over-adb).

## 0.9.3

<!-- release:v0.9.3 -->
**Watch Herald in action:** [90-Second Demo](https://youtu.be/QezYU7b5qIc) · [2-Minute Setup](https://youtu.be/w-hY7ra9Dtk) · [Fire TV Setup](https://youtu.be/048NN7V6bC0) · [Doorbell & Replies](https://youtu.be/IGq-2QJbiE0) · [Design Studio](https://youtu.be/YdgYGfmMKY8)

**TV Downloader codes:** **`7352769`** (Standard) · **`9414112`** (Remote shortcut) · **`9247254`** (Remote Keys add-on)
[Get Herald Companion for iPhone, iPad or Android](https://herald.tbrkr.co/companion?ref=release)

### Live Pro Look previews on TV & 1-click Home Assistant household unlock

- **Preview animated Pro Looks on your TV.** Open **Herald Pro → Preview Pro Looks** (or **Preview Pro Looks** from any upgrade prompt) to try five animated Pro Looks (`Aurora Glass`, `Glass Orchid`, `Northern Lights`, `Marquee`, and `Levitate`) live at 10-foot scale alongside the interactive sample room, with zero changes to your saved settings and no overlay permission required.
- **Direct household unlock from Home Assistant & Design Studio.** In Home Assistant (**Configure → Herald Pro** or when reaching the Free design import limit on GitHub/sideload TVs), open checkout directly from your browser and copy your verified offline `HRLD1` household license in one click to sync across all paired TVs on your LAN. Design Studio also saves your active draft automatically across checkout and restores it when you return.
- **Camera-brand quickstart & AI doorbell snooze recipe.** Added a [camera-brand stream quickstart table](https://github.com/iwinties/herald/blob/v0.9.3/docs/EXAMPLES.md#camera-brand-quickstart) (UniFi Protect, Reolink, Amcrest / Dahua, Frigate, and Ring / Apple Home via Scrypted or `go2rtc`) and a self-contained [AI doorbell summary and 30-minute snooze](https://github.com/iwinties/herald/blob/v0.9.3/examples/automations.md#ai-doorbell-summary-and-30-minute-snooze) Home Assistant recipe.
<!-- /release -->

### Full 0.9.3 changes

#### New

- **Live 10-foot `Preview Pro Looks` showcase on TV.** Free TVs can now preview five animated built-in Pro Looks (`Aurora Glass`, `Glass Orchid`, `Northern Lights`, `Marquee`, and `Levitate`) in place from **Herald Pro** and feature upgrade prompts, cycle through Looks with **Next Look**, jump to the interactive **Sample room**, and start phone QR activation (or open Google Play billing on Play builds) in one press.
- **Camera-brand quickstart and AI doorbell snooze recipe.** Added [camera-brand stream setup guidance](docs/EXAMPLES.md#camera-brand-quickstart) and a tested [AI doorbell summary and 30-minute snooze recipe](examples/automations.md#ai-doorbell-summary-and-30-minute-snooze) using Home Assistant's `ai_task.generate_data` with automatic fallback and a 30-minute `timer.herald_doorbell_snooze` remote button.

#### Changed

- **Desktop Home Assistant household unlock handoff.** **Configure → Herald Pro** and the Free design import-limit step now include a direct browser checkout link (`herald.tbrkr.co/activate?mode=ha`) on non-Play setups so Home Assistant admins can unlock Supporter Edition or TV Pro and paste their offline `HRLD1` household token without walking to a TV (Google Play TV entries continue to omit external purchase links).
- **Updated non-Play QR activation guidance.** Non-Play TV activation instructions now list both **Supporter Edition** (TV + mobile Complete) and **TV Pro** alongside existing license keys.

## 0.9.2

<!-- release:v0.9.2 -->
**Watch Herald in action:** [90-Second Demo](https://youtu.be/QezYU7b5qIc) · [2-Minute Setup](https://youtu.be/w-hY7ra9Dtk) · [Doorbell & Replies](https://youtu.be/IGq-2QJbiE0) · [Design Studio](https://youtu.be/YdgYGfmMKY8) · [Dinner Reply Short](https://youtube.com/shorts/9idm2xRJeBA) · [44 Looks Short](https://youtube.com/shorts/L_bJvtKQJm8)

**TV Downloader codes:** **`7352769`** (Standard) · **`9414112`** (Remote shortcut) · **`9247254`** (Remote Keys add-on)
[Get Herald Companion for iPhone, iPad or Android](https://herald.tbrkr.co/companion?ref=release)

### Amazon Fire TV support (Fire OS 7 and 8)

- **Verified on real Fire OS 8 hardware (Fire TV Stick 4K 2nd Gen, Android 11).** Herald now officially supports Amazon Fire TV devices running Fire OS 7 and 8 (Fire OS 6 and older and Vega OS are not supported). Herald automatically detects Fire TV, skips dead-end App Info and battery settings screens, catches signature-protected settings exceptions without crashing, and displays inline Fire TV setup instructions. [Fire TV setup guide](https://github.com/iwinties/herald/blob/v0.9.2/docs/SETUP.md#amazon-fire-tv)
- **Computer-free onboarding with 1-click Home Assistant ADB overlay setup.** Start receiving, open **Pairing & clients → Pair an app or script** before overlay permission is allowed, pair in Home Assistant, and submit the **Overlay permission is missing** repair to grant `SYSTEM_ALERT_WINDOW` over local ADB when **TV app updates (ADB)** is enabled. [Home Assistant guide](https://github.com/iwinties/herald/blob/v0.9.2/docs/HOME_ASSISTANT.md)
- **Fire OS 8 visual and voice fixes.** Replaced `AlertDialog` with frameless `Dialog` windows across Settings modals and pickers (fixing the full-height gray backdrop column on Fire OS 8), and added automatic TTS engine fallback when Fire OS 8's OEM speech service (`com.ivona.tts.oem`) fails to synthesize.

### Cleaner Settings navigation & updated Herald Pro overview

- **Dedicated Remote Settings section.** Moved **Shortcut opens**, **Remote shortcut**, **Remote keys** (with add-on and zero-permission remote mapper guidance on Standard and Google Play), and **Allow button focus during playback** into a dedicated **Remote** rail section directly below **Display**.
- **Grouped Display options & refreshed Herald Pro cards.** Organized **Display → More options** under **Clock styling**, **Screen & protection**, and **Card limits & video**, and updated **Herald Pro** cards, upgrade modal, and Free summary to reflect Dashboards & Metrics, two-action Quick Controls, 16 remote keys, camera actions and motion follow, 44 Looks with custom typography, Companion pairing, and one-purchase household sharing across Android TV, Google TV, and Fire TV.
<!-- /release -->

### Full 0.9.2 changes

#### New

- **Amazon Fire TV support (Fire OS 7 and 8).** Verified on real Fire OS 8 hardware (Fire TV Stick 4K 2nd Gen, Android 11) with [Fire TV setup documentation](docs/SETUP.md#amazon-fire-tv) covering supported Fire OS 7 and 8 models (excluding Fire OS 6 and older and Vega OS), Downloader and ADB sideloading, optional Remote shortcut Accessibility over ADB, standby and reboot timing, and Herald Pro QR activation.
- **Fire TV Setup guidance.** Herald detects Fire TV devices automatically, skips Fire OS's dead-end App Info and battery settings screens, catches signature-protected settings exceptions without crashing, and displays inline Fire TV setup instructions.
- **TV-initiated pairing before overlay permission.** You can start receiving, open **Pairing & clients → Pair an app or script**, and pair with Home Assistant before overlay permission is allowed, enabling computer-free onboarding on Fire TV.
- **Home Assistant ADB overlay permission repair.** When a paired TV lacks overlay permission (`overlay_allowed: false`), Home Assistant raises an **Overlay permission is missing** repair that grants `SYSTEM_ALERT_WINDOW` (and flushes `appops` settings) in one click over local ADB when **TV app updates (ADB)** is enabled.

#### Changed

- **Dedicated Remote Settings section.** Moved **Shortcut opens**, **Remote shortcut**, **Remote keys** (with add-on and zero-permission remote mapper guidance on Standard and Google Play), and **Allow button focus during playback** into a dedicated **Remote** section directly below **Display** so remote controls no longer sit behind **More options**.
- **Grouped Display options and refreshed Herald Pro cards.** Organized **Display → More options** under **Clock styling**, **Screen & protection**, and **Card limits & video**, and updated the **Herald Pro** feature cards, upgrade dialog, and Free summary to cover Dashboards & Metrics, Quick Controls with two actions per tile and live adjustments, up to 16 remote keys with Home and Back, camera actions and motion follow, all 44 Looks and custom typography, Companion app pairing, and one-purchase household sharing across Android TV, Google TV, and Fire TV.
- **Remote Keys Downloader code (`9247254`).** Added Downloader code `9247254` (`herald.tbrkr.co/dl/remote-keys`) across setup docs, privacy notes, and the in-app updater dialog alongside `7352769` (**Standard**) and `9414112` (**Remote shortcut**).

#### Fixed

- **Frameless Settings dialogs on Fire OS 8.** Replaced `AlertDialog` with frameless `Dialog` windows across Settings modals and pickers, removing the opaque full-height gray backdrop column observed on Fire OS 8.
- **Automatic TTS engine fallback on Fire TV.** Detected Fire OS 8's incompatible OEM TTS service (`com.ivona.tts.oem`) and automatically selected a working installed speech engine (preferring Google Speech Services or Pico TTS), rotating engines automatically after synthesis failures.

## 0.9.1

<!-- release:v0.9.1 -->
### Herald Remote Keys add-on & zero-permission shortcut intents

- **Herald Remote Keys add-on (`co.tbrkr.herald.remote`).** Standard and Google Play TVs can now use **Hold Back**, **Hold OK**, **Mute**, up to 16 learned remote buttons (Pro) and Home/Back commands without switching to the Remote shortcut edition. The add-on is a separate zero-`INTERNET` APK signed with Herald’s release key that talks only to `co.tbrkr.herald` over a signature-checked bound service, stays dormant until you accept its in-app Accessibility disclosure, and survives Google Play auto-updates to Herald. [Set up the add-on](https://github.com/iwinties/herald/blob/v0.9.1/docs/SETUP.md#herald-remote-keys-add-on)
- **Zero-permission remote mapper intents & shortcuts.** Every edition of Herald now exposes exported `ShortcutActivity` intents (`co.tbrkr.herald.action.OPEN_HUD`, `TOGGLE_HUD`, `FOCUS_MONITOR`) and three static launcher shortcuts (**Open HUD**, **Toggle HUD**, **Camera**) so third-party Android TV mappers such as *tvQuickActions*, *Button Mapper* or *Projectivy* (and ADB `am start`) can open Quick Controls or focus a parked camera monitor with zero Accessibility services. [Mapper setup](https://github.com/iwinties/herald/blob/v0.9.1/docs/SETUP.md#open-the-hud-from-a-remote-mapper)
- **Home Assistant parity for Play & Standard TVs.** Home Assistant dynamically detects `remote_shortcut.provider` (`builtin` or `addon`), manages learned-key entities as the add-on comes and goes without reloading, adds an explicit repair-only **Remote shortcut recovery (ADB)** option for Google Play TVs (while keeping Play APK updates blocked), and adds the **Message my TV** blueprint. [Home Assistant guide](https://github.com/iwinties/herald/blob/v0.9.1/docs/HOME_ASSISTANT.md)
<!-- /release -->

### Full 0.9.1 changes

- **Herald Remote Keys add-on (`herald-0.9.1-remote-keys.apk`, package `co.tbrkr.herald.remote`).**
  - Gives **Standard** and **Google Play** Herald TVs Hold Back, Hold OK, Mute, learned remote keys and Pro Home/Back commands while keeping `BIND_ACCESSIBILITY_SERVICE`, `PACKAGE_USAGE_STATS`, `BIND_NOTIFICATION_LISTENER_SERVICE` and `QUERY_ALL_PACKAGES` out of `herald.apk` and `herald.aab`.
  - Declares zero `INTERNET`, Usage Access, Notification Listener, overlay or Play Billing permissions; communicates only with `co.tbrkr.herald` on the same TV via the `protectionLevel="signature"` `co.tbrkr.herald.permission.REMOTE_BRIDGE` bound service, checking peer UID and `SIGNATURE_MATCH` on every message.
  - Enforces affirmative in-app consent (`consent_accepted`) inside `RemoteKeysService` itself: even if enabled over ADB, the service remains dormant (no key filtering, no bridge binding) until accepted in **Herald Remote Keys → Setup**.
  - Built-in `MonitorShortcut` on **Remote shortcut** always takes precedence (`builtin_active`) so having both installed never fires a key twice.
  - Authoritative host-side re-validation on Herald’s main thread for session, provider, config generation, key revision, Pro tier and monotonic deadlines (`409 navigation failed`, `504 navigation timeout`).
- **Zero-permission `ShortcutActivity` intents and static launcher shortcuts (all editions).**
  - Exported `co.tbrkr.herald.action.OPEN_HUD`, `co.tbrkr.herald.action.TOGGLE_HUD` (backed by atomic `CardBoard.toggleHud()`), and `co.tbrkr.herald.action.FOCUS_MONITOR`, plus three static launcher shortcuts attached to `SettingsActivity`. Never starts `HeraldService` when receiving is off and ignores extras.
- **Home Assistant integration.**
  - Live-verified, provider-aware `shortcut_off` repair (`builtin` vs `addon`) with monotonic 8-second bound verification, strict separation between informational learned-key prompts and observed-bind ADB consent, and repair-only **Remote shortcut recovery (ADB)** for Google Play TVs (APK updates on Play stay blocked).
  - Dynamic `binary_sensor.<tv>_remote_shortcut` creation, `provider` state attribute when reported, sequence-ordered status reconciliation across polling and `probe_connection()`, and clean cache/entity invalidation when capability or provider changes.
  - Added the **Message my TV** automation blueprint (`blueprints/automation/herald/message_my_tv.yaml`) and TV display receipts (`shown`) for Companion phone reply cards.
- **Setup & docs.**
  - Added TV Downloader codes **`7352769`** (**Standard**) and **`9414112`** (**Remote shortcut**) across setup, homepage and in-app updater. Refreshed Companion links, setup videos and Pro inbox documentation.

## 0.9.0

<!-- release:v0.9.0 -->
### Richer Quick Controls for thermostats, media players and covers

- **Second action on a tile.** Thermostat tiles now show equipment state, respect your °F or °C setting and show the full range in `heat_cool`. Media player tiles show title, artist and paused/muted state. Cover tiles show position and stop moving blinds, doors or gates in one press (garage doors and gates still confirm open/close). With Pro, hold **OK** to use the second pair of arrows for HVAC mode, previous/next track or open/close. Update both the TV app and the Home Assistant integration for the second pair of arrows. [Quick Controls guide](https://github.com/iwinties/herald/blob/v0.9.0/docs/QUICK_CONTROLS.md#a-second-action-on-one-tile)
- **Automate your Quick Controls panel.** With Pro, [`herald.set_quick_controls`](https://github.com/iwinties/herald/blob/v0.9.0/docs/QUICK_CONTROLS.md#change-the-panel-from-an-automation) switches a TV between cards, tiles and an icon dock, moves the panel or changes its Look, title and backdrop from any Home Assistant automation.

### Clearer cards on Android 12+ and standalone smart-home support

- **Fixed: faded cards on Android 12 and later.** With an edge glow or dimmed background on screen, cards and chips could drop to ~30% opacity. The edge glow now renders as four thin edge strips so cards stay close to the highest opacity Android allows over other apps, and apps under the center keep receiving taps.
- **Use Herald without Home Assistant.** Design Studio’s **TV API** workspace produces JSON, Bash and MQTT examples, and new guides cover [standalone smart-home hubs over MQTT](https://github.com/iwinties/herald/blob/v0.9.0/docs/WITHOUT_HOME_ASSISTANT.md) (Homey, openHAB, ioBroker, Node-RED, Jeedom and Hubitat, written from each hub’s docs and not yet tested on live hubs), [Google Home, Apple Home and local cameras](https://github.com/iwinties/herald/blob/v0.9.0/docs/GOOGLE_APPLE_HOME.md), and expanded [TvOverlay and PiPup compatibility](https://github.com/iwinties/herald/blob/v0.9.0/docs/COMPAT.md).

### Herald Companion for iOS and Android

Herald TV 0.9.0 introduced local phone pairing, photo sharing, announcement audio controls, camera search, Look codes and optional iPhone Bluetooth alerts (experimental, off by default). [Get Companion](https://herald.tbrkr.co/companion?ref=release) to send messages and receive replies without Home Assistant.

Early Herald Pro and Supporter purchases include mobile access. [Check your purchase](https://herald.tbrkr.co/support#purchases).
<!-- /release -->

### Full 0.9.0 changes

- **Change Quick Controls from an automation.** With Pro, [`herald.set_quick_controls`](docs/QUICK_CONTROLS.md#change-the-panel-from-an-automation) switches a TV’s panel between cards, tiles and an icon dock, moves it, or changes its Look, title and backdrop. It saves the same settings as **Configure → Quick Controls**.
- **Better thermostats, players and covers in [Quick Controls](docs/QUICK_CONTROLS.md#a-second-action-on-one-tile).** Thermostat tiles show what the equipment is doing, use your °F or °C setting and display the full range in `heat_cool`. Player tiles show the title and artist and mark paused or muted playback. Cover tiles show the position, and one press stops a moving blind, door or gate. With Pro, hold **OK** to use the other two arrows for HVAC mode, previous and next track, or open and close. Garage doors and gates still ask before they open or close. Controls an entity doesn’t support no longer appear. Update both the TV app and the integration for the second pair of arrows.
- **Use Herald without Home Assistant.** [Standalone setup](docs/STANDALONE.md) and Design Studio’s **TV API** workspace produce JSON, Bash and MQTT examples for your own controller. New guides cover [Homey, openHAB, ioBroker, Node-RED, Jeedom and Hubitat over MQTT](docs/WITHOUT_HOME_ASSISTANT.md) (following each project’s docs; not yet tested on a real hub) and [Google Home, Apple Home and local cameras](docs/GOOGLE_APPLE_HOME.md).
- **TvOverlay and PiPup add-ons.** Herald now answers the status requests that the Homey app, openHAB binding and Jeedom plugin use to find the TV. It also reads the field names, short durations, colors and empty values they send, and PiPup’s `position` and `media`. The listener stays off until you turn it on and allow a sender. [Every field](docs/COMPAT.md)
- **Fixed: faded cards on Android 12 and later.** With an edge glow or a dimmed background on screen, every other card and chip could drop to about 30% opacity. Cards now stay close to the most Android allows over other apps. The glow stays at the edges of the screen, so apps under the middle keep receiving taps.
- **TV-side [Herald Companion protocol](docs/COMPANION.md) for [iOS and Android](https://herald.tbrkr.co/companion?ref=release).**
  - Restricted phone pairing (`sender`, `household` and opt-in `manager` roles) with a [pairing QR code](docs/COMPANION.md#pairing-qr-code) alongside the six-digit code.
  - [Photo cards](docs/COMPANION.md#photos) uploaded directly to the TV and deleted automatically after ten minutes.
  - [Announcement audio options](docs/COMPANION.md#announcement-audio-options) for output, volume, chime, audio focus/ducking and urgency.
  - [Local network camera search](docs/COMPANION.md#find-a-camera-from-a-manager-phone) (ONVIF, go2rtc, Frigate and MediaMTX on private IPv4 addresses only) and stream testing for Manager phones.
  - [Studio Look review](docs/COMPANION.md#send-a-studio-look-to-a-tv) (one free phone import per TV with a 24-hour adjustment window, separate from Home Assistant) and [theme short codes](docs/COMPANION.md#theme-codes) resolved on demand.
  - **iPhone alerts over Bluetooth (ANCS), off by default.** Opt-in experimental receiver for [iPhone alerts](docs/COMPANION.md#iphone-alerts-over-bluetooth) on Android 12+ TVs with app filtering, sign-in code skipping and optional Pro call-pause. Untested on a real TV and iPhone yet. Adds Android’s Bluetooth permissions to every edition.
  - **License order and Companion grandfathering.** Permanent licenses never give way to expiring subscriptions, Home Assistant syncs renewed or upgraded household licenses across paired TVs, and every Herald Pro or Supporter license issued before January 1, 2027 automatically includes full Companion Pro access.
- **Household licenses in Home Assistant.** A key you enter that is weaker than the saved household license no longer reaches any TV. No key you enter reaches a TV where Pro was deactivated on purpose or clears its opt-out: that TV stays Free until Pro is activated on it. A TV with a better license, for example one bought on the TV, now becomes the household license. TVs before 0.9 get renewals for an expiring license and keep a permanent one, even when their last status still said Free, because Home Assistant asks them first. A Companion Pro claim on such a TV’s license is read from its signed token. Removing the stored household license now stays removed when a TV reports its own license, also while Home Assistant is reading that license.
- **Thermostat modes and panel automations.** A mode you were browsing with the arrows is dropped when another controller changes the thermostat first, also after a mode you sent earlier has arrived, and Herald checks Pro and the supported modes again before sending it. `herald.set_quick_controls` needs a TV that reports Pro and answers `ok: false` when the TV could not take the new panel. Repeating the same call sends the panel again and answers `ok: false` until the TV has it.
- **Camera search and iPhone alerts.** A camera user name and password go only to the camera you searched, never to another address its answer names. The iPhone alert bridge keeps a bounded repeat memory and recovers when Android loses a Bluetooth write report. A late report of a write it gave up on no longer lets the next request out while another write is in flight.

## 0.8.0

<!-- release:v0.8.0 -->
### Move the artwork, keep the message in place

[Open Glass Orchid in Design Studio](https://herald.tbrkr.co/editor.html?ref=release#look.glass-orchid). Choose **Move and resize light → Fill the card**. Drag the flower behind the text, turn down the light or try the same idea with ripples and floating panes. **Compare with Free** shows both versions side by side. Previews and YAML are free.

![The Android TV renderer with five repositioned glass effects and a single paw pattern.](https://raw.githubusercontent.com/iwinties/herald/v0.8.0/docs/images/looks/glass-tv.webp)

The library now has **44 Looks**, including 10 Free and 20 new Pro designs. [See all 20 with examples and Studio links](https://github.com/iwinties/herald/blob/v0.8.0/docs/STYLES.md#named-looks). Try **Tidal Glass**, **Fluted Glass**, **Glass Orchid**, **Liquid Pearl** and **Levitate** at the top of Studio.

- **Light and motion.** Move and scale all 16 effects from 40% to 600%. Choose separate colors, strength and motion. Reduced motion keeps the effect still. [Aurora Glass](https://herald.tbrkr.co/editor.html?ref=release#look.aurora-glass) lets the picture show through without reading the screen.
- **Patterns.** Draw a tile or import a picture. Repeat it, use a single motif, or style one control differently. [See the placement examples](https://github.com/iwinties/herald/blob/v0.8.0/docs/EXAMPLES.md#move-the-artwork).
- **Type and buttons.** Adjust the font, weight and size of titles, body text, buttons and chips separately. Compare Glass, Neon, Cut, Keycap and Ticket buttons with and without focus.
- **Colors.** Try six palettes, or build one around an accent. **Undo** restores the previous design in one step. Your shared fonts, existing button styles and color tools stay free.

Applying the new effects, patterns, button finishes and individual type settings requires Pro on the TV. [Open the style and API reference](https://github.com/iwinties/herald/blob/v0.8.0/docs/API.md#position-effects-and-patterns).

### Leave more room for the camera

[Try floating camera icons](https://herald.tbrkr.co/editor.html?mode=yaml&buttons=floating&ref=release). Pick a corner, hide the bar and choose **Always** or **When focused**. All three button layouts are free. Free supports four buttons. Pro adds buttons five and six and different actions per camera.

[Try a quiet reply](https://github.com/iwinties/herald/blob/v0.8.0/docs/CAMERAS.md#generate-the-yaml). Set your TV and camera in **Content**, choose **View YAML** and save **Button automation** in Home Assistant. Run **Show on TV** and pick the sample reply. A blue arrow means the TV registered a press. A green check means HA reached the confirmation step. Check any spoken reply at the speaker.

### See who’s getting the door

[Try the two-room recipe](https://herald.tbrkr.co/recipes.html#reply). One TV can confirm a press for free. With **One reply across TVs** on Pro, Home Assistant accepts the first reply and tells the other room who answered.

![Studio example with the front door on two TVs. The living room answered and the kitchen shows the result.](https://raw.githubusercontent.com/iwinties/herald/v0.8.0/docs/images/looks/recipe-080.webp)

[Try the other TV recipes](https://herald.tbrkr.co/recipes.html). Test a remote shortcut, follow motion between cameras or fast-forward a door reminder. Each recipe includes preview controls and Home Assistant YAML. One shortcut, Show, Focus, Clear and two-stage reminders are free. Multiple gestures, remote HA events and automatic camera switching require Pro. Remote keys require the Remote shortcut edition.

### Find the right Home Assistant settings

- **Configure → Design Studio** groups imports, sharing, [Starter YAML](https://github.com/iwinties/herald/blob/v0.8.0/docs/HOME_ASSISTANT.md#starter-yaml) for the selected TV and camera monitor examples. Add two cameras for Show and Clear or two sensors for Follow motion.
- **TV settings** groups remote keys, volume and updates. Both tests and Quick Controls stay on the first screen. Six action forms now group related options. **Show card**, **Set chip**, **Show monitor** and the chip Look in **Change TV display** offer all 44 Looks. Enter a saved Look’s exact name or ID. Each TV resolves its own matching Look. If names repeat, use the ID. Existing YAML still works.
- When a TV needs an update to show floating camera icons, Studio imports explain which app to update before checking the Free allowance. An empty license key keeps the import open. A settings restore checks compatibility before writing to the TV.
- [Test connection](https://github.com/iwinties/herald/blob/v0.8.0/docs/HOME_ASSISTANT.md#test-the-tv-connection) shows recent Android screen timing when available and distinguishes missing access from an app or playback session waiting for data.
- The [doorbell blueprints](https://github.com/iwinties/herald/blob/v0.8.0/docs/HOME_ASSISTANT.md#blueprints) put navigation before replies. Studio includes **Put navigation first** for existing layouts.

### Private Studio examples

When private review is available, Studio automatically saves valid drafts and exports for the maintainer for up to 30 days. This includes active entity IDs, actions, labels, messages, spoken replies and uncropped pattern images. Choose **Keep local** before editing to keep your drafts on this device. [What Studio saves](https://github.com/iwinties/herald/blob/v0.8.0/docs/PRIVACY.md#private-studio-examples)

### Studio import change

Free now includes **one successful import per Home Assistant installation**, down from two. Studio and gallery codes share it across TVs. Earlier free imports count. You keep your saved designs and each existing 24-hour adjustment window keeps its original deadline. Editing, previews and YAML stay free. Pro TVs have unlimited imports. [How it works](https://github.com/iwinties/herald/blob/v0.8.0/docs/QUICK_CONTROLS.md#apply-to-one-tv).

If Pro becomes inactive, categories using a built-in Pro Look now display Classic. Custom Looks keep their Free settings. Your saved Pro styling returns when you reactivate Pro.

### Update both parts

Update the HA integration, restart HA and install the matching TV APK over your current edition. Reimport the doorbell blueprints you use. For custom automations, [add the confirmation step](https://github.com/iwinties/herald/blob/v0.8.0/docs/HA_ACTIONS.md#confirm-a-button-press) or replace the existing button automation from Studio. TVs with earlier corner icon support show floating controls on focus. Earlier TV versions keep their original press feedback.
<!-- /release -->

## 0.7.8

<!-- release:v0.7.8 -->
**[Try the front door camera in Design Studio](https://herald.tbrkr.co/editor.html?mode=yaml&ref=release)**

What should happen when you press **Leave it** on the TV remote? Open **Buttons & replies** and pick a Home Assistant script, a spoken reply on a compatible speaker, or both. The sample starts with a notification in Home Assistant so you can test it quietly.

Choose **View YAML** to copy the TV action and its separate button automation. You can preview and copy YAML free before installing Herald. Copying YAML doesn’t use a design import. [Walk through the example](https://github.com/iwinties/herald/blob/v0.7.8/docs/CAMERAS.md#generate-the-yaml).

### What else is new

- [Frame a camera](https://github.com/iwinties/herald/blob/v0.7.8/docs/CAMERAS.md#frame-a-camera) around the doorstep, then expand for the full picture. Free fits four buttons, including Expand and Dismiss. Pro fits six and adds per-camera buttons on single and rotating monitors.
- [Follow motion](https://github.com/iwinties/herald/blob/v0.7.8/docs/HOME_ASSISTANT.md#follow-motion) (Pro) can open a monitor and close it after a quiet period. This update also fixes a mismatch between the default monitor IDs.
- [Test a connection or camera](https://github.com/iwinties/herald/blob/v0.7.8/docs/HOME_ASSISTANT.md#test-the-tv-connection) on one TV. The Remote shortcut edition also lets you [test a key](https://github.com/iwinties/herald/blob/v0.7.8/docs/SETUP.md#remote-keys) without changing its assignment.
- [Use plain automations and scripts](https://github.com/iwinties/herald/blob/v0.7.8/examples/automations.md) for all ten blueprint workflows. There’s also an open-door chip that follows a light’s color.
- [Check Current app and Now playing](https://github.com/iwinties/herald/blob/v0.7.8/docs/HOME_ASSISTANT.md#check-app-and-playback-access) in **Setup** on Remote shortcut TVs. Home Assistant now shows `on` when the TV is awake and its playback listener is disconnected. If you automate on `idle`, check your trigger.

[Browse the 0.7.8 examples](https://github.com/iwinties/herald/blob/v0.7.8/docs/EXAMPLES.md#try-herald-078) · [Studio privacy and Keep local](https://github.com/iwinties/herald/blob/v0.7.8/docs/PRIVACY.md#private-studio-examples)

### Update both parts

Update the integration in Home Assistant, restart Home Assistant and install the matching APK over your current edition. Pairing and existing spoken replies carry over. [Reimport the blueprints you use](https://github.com/iwinties/herald/blob/v0.7.8/docs/HOME_ASSISTANT.md#blueprints) and check the selected TVs, camera order and actions.
<!-- /release -->

### More camera and control changes

- A second ring can show the [doorbell camera](docs/CAMERAS.md#add-a-reply) while an earlier reply finishes. Each automation controls its own view. A TV clock a few seconds fast no longer blocks a fresh reply on a 0.7.8 TV.
- Open a camera from a binary sensor, timestamped event or assigned Herald remote key. Show a recent still while the video loads. [Save a profile](docs/CAMERAS.md#add-dashboard-buttons) for dashboard reminders and cameras.
- A Free doorbell view fits two replies with both controls or three with Dismiss. Older TVs can show two blueprint replies with Dismiss. A brief check mark confirms a press on a button that keeps the card open.
- With a blank monitor ID, Follow motion tries `monitor` and then the older `follow` when switching an existing view. Explicit IDs stay exact. Restore after restart is optional and off by default. The trace shows results for each TV. Diagnostics use aliases for custom monitor IDs.
- Playback state prefers an active session. [Commands targeting an app](docs/API.md#post-v1tvmedia) now fail if that app has no controllable session. Omit the package for ordinary TV playback.

### Studio and the TV preview

- Build notifications, camera cards, monitors, walls and status chips at a simulated 1080p, with 128 Google Fonts. Preview button focus and tooltips, reorder cameras with their actions, undo framing changes or jump to an invalid field. The TV checks paid features.
- Pill keeps its capsule shape for text. Images, cameras, web pages, metrics and buttons use smaller corners so the content fits.
- Studio links to Pro when needed. The site counts editing and checkout events in aggregate. [Import reporting](docs/PRIVACY.md#design-studio-and-the-theme-gallery) is off by default. Studio can share [private examples](docs/PRIVACY.md#private-studio-examples) of draft layouts and action structure for up to 30 days. In 0.7.8 the reader used sample text and entity IDs. Select **Keep local** to opt out.

### Setup and troubleshooting

- [Test connection](docs/HOME_ASSISTANT.md#test-the-tv-connection) shows response time or a troubleshooting tip. Home Assistant keeps a short local history and rechecks an unavailable TV before following motion.
- [Test a camera](docs/HOME_ASSISTANT.md#test-a-camera-on-one-tv) compares playback routes on one selected TV with a muted 12-second card. See preparation, still and first-frame times and whether the backup view appeared.
- [Test a button](docs/SETUP.md#remote-keys) checks a supported key and its assignment without saving changes in the Remote shortcut edition. Setup instructions and permission prompts now use consistent terms across the app and guides.

## 0.7.7

Update Herald in HACS, restart Home Assistant and install the matching APK over your current edition. Use **Remote shortcut** for learned keys and optional foreground-app and now-playing sensors. **Standard** omits those permissions. See [Updating Herald](docs/SETUP.md#updating-herald).

- Start from ten editable TV Looks and six examples in the [theme gallery](https://herald.tbrkr.co/themes.html). Open [Design Studio](https://herald.tbrkr.co/editor.html?ref=release) without signing in. Pro users can share an unlisted code or list a design publicly through Home Assistant.
- Edit [three gradient stops](docs/STYLES.md#gradient-stops) on a custom Look, category, card, monitor or chip. Choose a color and position for each or keep the preset. Studio previews chip shapes, focus, on/off states and the optional clock pill.
- Two successful imports of Free designs are included per Home Assistant installation, each with 24 hours to adjust on the same TV. Pro on the TV adds custom gradients and unlimited imports. Update both the TV app and the integration before importing.

- Compare 24 Google Fonts in the design studio and preview your selection on notifications, controls and tooltips.
- Import a [visual design](docs/QUICK_CONTROLS.md#design-a-layout-in-your-browser) into one paired TV. Review the Look or assign Quick Controls locally in Home Assistant before applying.
- Try a simulated room under Herald Pro. The preview changes no real devices or licenses. Remote key examples appear on the remote shortcut edition.
- Add a timed two-to-four-camera doorbell wall and a [Frigate alert companion](docs/HOME_ASSISTANT.md#frigate-alerts-on-tv). Both work on Free.

## 0.7.6

Play-Protect-clean standard APK without Usage Access or Notification Access permissions.

### Changed
- **Standard APK permission cleanup.** `herald-<version>.apk` (the standard edition) now omits `PACKAGE_USAGE_STATS` and `BIND_NOTIFICATION_LISTENER_SERVICE` (`.TvStateNotificationListener`) in addition to Android Accessibility for cleaner sideloading and Play Protect compatibility. `herald-<version>-remote-shortcut.apk` keeps foreground-app and now-playing tracking (`sensor.<tv>_current_app`, `sensor.<tv>_now_playing`, artwork) alongside physical remote shortcuts and learned remote keys. Every edition keeps `media_player.<tv>`, the installed app list, and Herald Pro app launch, deep links, and `AudioManager` media/volume controls.
- **Home Assistant LAN ADB manifest check.** Home Assistant's opt-in LAN ADB updater now verifies that standard-edition APKs do not declare `PACKAGE_USAGE_STATS`, `.TvStateNotificationListener`, `BIND_NOTIFICATION_LISTENER_SERVICE`, or `BIND_ACCESSIBILITY_SERVICE`.
- **Cleaner edition UI in Home Assistant and the TV app.** Home Assistant now omits `sensor.<tv>_current_app` and `sensor.<tv>_now_playing` on standard and Google Play TVs instead of showing permanently unavailable entities, hides the LAN ADB updates menu item on Google Play builds, and explains edition capabilities in **Configure -> TV control** and **Configure -> TV app updates (ADB)**. The standard TV APK also notes under **Display -> More options**, **About**, and **Update Herald** that remote keys and TV state sensors live in the remote-shortcut edition (omitted on Google Play builds).
- **AccessibilityService API prominent disclosure.** Updated the in-app Accessibility consent dialog, Android Accessibility service description, and privacy policy with explicit AccessibilityService API disclosure, equal-prominence **No, thanks** and **Agree & open settings** buttons, and accurate local Home Assistant button-trigger wording.

**Upgrade.** Install the same APK edition over 0.7.5, update Herald in HACS, and restart Home Assistant. If you used `sensor.<tv>_current_app` or `sensor.<tv>_now_playing` on the standard 0.7.5 APK, install `herald-0.7.6-remote-shortcut.apk` over Herald to keep them.

## 0.7.5

TV state and control, learnable remote keys, doorbell answer mode, media upgrades, and smarter Home Assistant repairs.

### New
- **TV state and control.** Every paired TV now exposes a `media_player.<tv>` entity plus `sensor.<tv>_current_app` and `sensor.<tv>_now_playing`. Foreground app tracking, now-playing metadata, compressed artwork, and the installed TV app list are Free on sideloaded editions. App launch, deep links, media/volume controls (with an opt-in per-TV volume toggle under **Configure -> TV control**, off by default), `herald.launch_app`, and `herald.media_command` (with `home`/`back` on the remote-shortcut edition) require Herald Pro. Sideloaded TVs with ADB updates enabled get opt-in fixable repairs for Usage Access and Notification Access; the Google Play edition omits Usage Access and Notification Access while keeping app launch and `AudioManager` media controls.
- **Remote keys.** On the remote-shortcut edition, Herald can learn buttons on your remote, such as color or app buttons, and run an action on a press, a hold or a double press: open the HUD, focus a camera monitor, or trigger Home Assistant. Herald Free gets one key for the HUD or a monitor. Home Assistant triggers, more keys and more actions per key need Herald Pro. Set them up under **Display → More options → Remote keys** on the TV or **Configure → Remote keys** in Home Assistant. While Herald listens for buttons, Android TV doesn't repeat a held volume button, so each press moves the volume one step.
- **Pause while shown.** Cards and monitors can keep their audio focus for as long as they are on screen (`focus_while_shown`, **Pause while shown** in category settings), so most players stay paused or ducked until the card ends.
- **Doorbell answer mode.** The doorbell blueprint can pause what's playing for the whole visit, play the doorbell's own audio, and offer up to two quick replies that a speaker at the door says when you pick one on the TV.
- **Switch a monitor's camera from Home Assistant (Pro).** `herald.select_monitor_feed` (and `POST /v1/monitors/{id}/select`) shows a chosen feed. The new Follow motion blueprint uses it to show the camera that sees motion and go back to a home camera when it is quiet. Both need Herald Pro.
- **Custom request headers for image and camera URLs.** Pass an optional `headers` map (such as a bearer token or API key) on `image.url`, `video.mjpeg`, `video.snapshot`, `video.preview.url`, and monitor `mjpeg`/`snapshot` streams. Headers are bounded, stripped on cross-origin redirects, and never logged or shown in status, events, or diagnostics.
- **Animated GIFs in image cards.** Multi-frame GIFs sent by URL, key, inline data, or Home Assistant `path`/`media` animate on Android 9+ TVs with frame and canvas bounds and automatic pause when hidden, falling back to the first frame on Android 8.
- **High-visibility remote focus ring.** Set `focus_ring` to `strong` or `large` (or **Remote focus ring** in a Look or category on the TV) for a thicker double-contrast focus outline and subtle lift on card buttons, chips, Quick Controls tiles, and the Close HUD button.
- **Migration guide.** Added a [migration guide](docs/MIGRATION.md) with setup steps and Home Assistant action mappings for TvOverlay, PiPup (including forks and ha-pipup) and Notifications for Android TV (`nfandroidtv`).

### Reliability & Home Assistant repairs
- **Remote shortcut sensor and repair.** On the remote-shortcut edition, Home Assistant shows whether the shortcut is on and raises a repair when Android turns it off. With ADB updates on, the repair can turn it back on.
- **Home Assistant can restart Herald over ADB.** With ADB updates on, a TV that stops answering for 2 minutes gets asked to start Herald again, at most every 15 minutes. If an ADB attempt fails while the TV is still on the network, Home Assistant shows a **Home Assistant cannot use ADB** repair whose fix reconnects so the TV can show the Allow prompt.
- **Smarter offline and camera repairs.** The **TV stopped answering** repair now has a fix button that checks whether the TV is offline or Herald stopped and restarts Herald over ADB when enabled. If the same camera fails to play 3 times in a row, Home Assistant raises a repair for that camera with the failure reason and clears it on the next clean play.
- **Platform groundwork.** Early internal groundwork for an eventual Google Play edition (including in-app Google Play Billing that shares Herald Pro across the home through Home Assistant) and Fire TV setup/overlay handling.

**Upgrade.** Install the same APK edition over 0.7.4, update Herald in HACS, and restart Home Assistant.


## 0.7.4

Colors with alpha, more room for status chips and steadier RTSP cameras.

### New
- **Colors with alpha.** Every color field also takes `#AARRGGBB` (alpha first) to make that color see-through, for example `button_focus_background: "#4DFFFFFF"` for a see-through selected camera button. On `background`, `backdrop_color` and `chip_tooltip_background` the alpha sets their opacity. Home Assistant asks you to update an older TV app. ([#8](https://github.com/iwinties/herald/issues/8))

### Fixes
- **Quick Controls no longer use status chip slots.** A TV keeps up to 12 status chips beside its Quick Controls (10 with Pro, 3 without).
- **Cameras with slow keyframes.** A stream that leaves out its video setup gets up to 10 seconds to send it, outside the card's timeout, and later views reuse it. Device diagnostics show how the setup went. ([#1](https://github.com/iwinties/herald/issues/1))

**Upgrade.** Install the same APK edition over 0.7.3, update Herald in HACS, and restart Home Assistant.

## 0.7.3

Camera card updates: corner icon buttons, a backup view and RTSP fixes.

### New
- **Camera icon buttons.** Icon-only `on_focus` camera buttons sit in a corner of the picture and follow the Look. `camera_icon_buttons` picks the corner or keeps the bar, and `camera_icon_opacity` sets their opacity. ([#8](https://github.com/iwinties/herald/issues/8))
- **Backup view.** If a timed camera card's stream fails before it starts, the TV switches to Home Assistant's MJPEG view of that camera and marks it **Backup view**.

### Fixes
- **RTSP streams missing their video setup** now play when the camera sends it in the video, and otherwise say so on the card. ([#1](https://github.com/iwinties/herald/issues/1))
- **RTSP streams with incomplete AAC audio** play muted instead of failing.
- **Frigate:** muted cards no longer ask Frigate's WebRTC for audio.
- **Centered camera titles** keep their icon.

**Upgrade.** Install the same APK edition over 0.7.2, update Herald in HACS, and restart Home Assistant.

## 0.7.2

Fixes for older Android TVs and two new Pro blueprints.

### Fixes
- **Remote shortcut on Android 8 to 10.** Hold Back now works on Android 8, 9 and 10. Hold OK still needs Android 13. ([#6](https://github.com/iwinties/herald/issues/6))
- **Clock on Android 8 and 9.** Shows the full time instead of only AM or PM.
- **Cameras on older Android System WebView.** WebRTC and WHEP cameras no longer fail with a script error.
- **Audio on Android 8.** Chime and speech stay on the same output. Choosing a specific output needs Android 9 or newer.
- **Display on Android 8 to 10.** Bold Google Fonts no longer look extra heavy, and full-screen layers such as Edge Glow cover the whole screen.
- **Close HUD focus.** The Close HUD button shows a focus ring again when it has focus.

### Blueprints
- **New Pro blueprints:** Live Metrics card and Show a dashboard on the TV.
- **Doorbell / motion camera:** set **Longest time on screen** to 0 to keep the camera up while motion lasts.
- Every blueprint in the Home Assistant guide has a one-click import button.

**Upgrade.** Install the same APK edition over 0.7.1, update Herald in HACS, and restart Home Assistant.

## 0.7.1

Camera reliability, shared-WebView WebRTC walls, native MJPEG/snapshot streams, and decoder hardening.

### Camera & Transport Improvements (included free for everyone)
- **Single shared WebView for WebRTC camera walls.** Multi-camera WebRTC/WHEP walls now run all active streams inside one shared WebView instead of spinning up a WebView per tile, with live geometry syncing across compact, fullscreen, and morph transitions (measured **3× faster** 4-camera wall startup and **-75% WebViews** on Android TV).
- **Native zero-WebView MJPEG and snapshot transports.** Added `mjpeg` and `snapshot` video transports (plus automatic HTTP `Content-Type` probing on plain `url` streams) rendered directly via `ImageView` with zero WebViews and zero hardware video decoders. Includes EXIF-safe streaming boundary parsing, backpressure, decode caps, and cross-origin redirect `Authorization` stripping.
- **Authenticated and CORS-less WHEP support.** WHEP streams with embedded credentials or servers lacking CORS headers now proxy their SDP `POST`/`DELETE` exchange through Herald's local HTTPS server (`GET/POST /v1/webrtc/<token>`), keeping credentials out of browser logs and aborting redirects before sending `Authorization`.
- **WebRTC disconnect recovery and go2rtc/MediaMTX audio handling.** Frame-gated ICE disconnect recovery prevents tearing down healthy streams on transient disconnects; muted `go2rtc` streams no longer hang waiting on unused audio tracks; MediaMTX WHEP audio negotiates cleanly; snapshot warmups back off gracefully.
- **ExoPlayer reliability & decoder control.** Added audio-track fallback (automatic muted retry when unsupported audio codecs fail), fresh `TextureView` swap on stalled/shed playback retries, adaptive compact-tile track caps, `buffer_ms` tuning (`100–10000 ms`), and per-stream or TV-wide `video_decoder` policy (`auto` / `hardware` / `software`, exposed in Settings and as `select.<tv>_video_decoder` in Home Assistant).
- **Home Assistant transport selection and 0.7.0 compatibility.** Added `transport` (`auto`, `direct`, `webrtc`, `hls`, `mjpeg`, `snapshot`), `decoder`, and `buffer_ms` options to `herald.show_card` / `herald.show_monitor` with automatic signed proxy TTL sizing for short-lived cards, safe gating on `/v1/status` `video_transports` so older 0.7.0 TVs get a clear update message, and diagnostic fields for `video_transports` and `video_decoder`.

**Upgrade.** Install the same APK edition (`0.7.1`, version code 20) over `0.7.0` (or click **Update** on `update.<tv>_herald_app` if LAN ADB updates are enabled), update Herald in HACS, and restart Home Assistant. Existing pairings, TLS pins, cameras, Quick Controls, Looks, and Pro unlocks carry over unchanged.

## 0.7.0

Showcase, Looks gallery & Herald Pro: **[herald.tbrkr.co](https://herald.tbrkr.co)**

### New in Free (included for everyone)
- **Play-Protect-safe TV updates (Option A & Option B):**
  - TV `/v1/info`, `/v1/status`, and **About** now report the installed build `edition` (`standard`, `remote_shortcut`, or `play`), and Herald enforces zero `REQUEST_INSTALL_PACKAGES` permission across every APK and AAB.
  - **Home Assistant one-click LAN ADB updates (opt-in):** Enable **Configure → TV app updates (ADB)** on a paired TV to install verified GitHub Releases (SHA-256 + pinned release signing certificate + on-device checksum check, preserving Accessibility permissions) directly from `update.<tv>_herald_app`.
  - **Non-ADB sideload handoff:** Ready-to-import Obtainium presets (`docs/obtainium/`), edition-matched Downloader short links (`herald.tbrkr.co/dl/standard`, `herald.tbrkr.co/dl/remote-shortcut`), and an explicit **About → Update Herald** QR + **Check for update** modal on non-Play TV builds.

- **HUD Quick Controls (up to 3 entities).** Mirror Home Assistant lights, switches, fans, locks, garage doors, thermostats, media players, scripts, sensors, and live cameras into Herald’s on-demand HUD (`Configure → HUD Quick Controls`), complete with custom MDI icons, custom labels, camera-on-tap, and double-OK confirmation for locks and garage doors. Free includes `square`, `tile`, `icon`, `chip`, and `compact` appearances in a horizontal `row` or vertical `column` with `scrim` or floating dock. [Quick Controls guide](docs/QUICK_CONTROLS.md)
- **Cinema PiP Look (`viewport`) + 10 Free Looks.** All 9 original built-in Looks from 0.6.3 plus the new **Cinema PiP** (`viewport`) Look are included free, along with copying built-in Free Looks, custom Looks, and Google Fonts.
- **Countdown & timer chips.** Mirror any Home Assistant `timer.*` entity (`timer_entity`) or Unix deadline (`countdown_until`) directly on a live status chip.
- **Audio focus control (`audio_focus`).** Control whether spoken cards and announcements duck or pause background media on Android TV.
- **Smarter HUD focus & monitor navigation.** Open HUD panels automatically focus your first control and let you hop between a parked camera monitor and status/control chips seamlessly.

### New in Herald Pro ($5.99 one-time · whole household)

Scan a QR code once under **Settings → Herald Pro** on one TV (no typing on the TV, no subscription, verified offline right on your TV) and Home Assistant unlocks every other paired TV in your home automatically. [See everything in Pro at herald.tbrkr.co](https://herald.tbrkr.co/#pro)

- **Embedded Lovelace & Web dashboard cards (`web` / `lovelace_path`).** Float any Home Assistant Lovelace view over live TV with automatic sizing. Try weather, solar, calendars, energy or custom HACS cards.
- **Native Metrics cards (`metrics`).** Build custom native TV cards with up to 6 configurable key/value rows, optional 0–100 progress bars, custom colors, and live in-place updates for any Home Assistant sensors, energy & solar, server stats, scores, downloads, batteries, or custom script output.
- **Full HUD Quick Controls (up to 10 entities).** Unlock up to 10 entities, 2-column staggered `grid` layouts, filled `quick_control` cards with animated icons, and custom `panel` docks (room header title, live clock, background color/opacity, edge-slide transitions, and idle auto-close).
- **Live remote stepping.** Hold **OK** (or press perpendicular arrows in a row/column) to adjust dimmers, fans, thermostats, volume, covers, and media sources smoothly in place.
- **14 Pro Looks & visual effects.** Unlock `quick-controls`, `ember`, `terminal`, `daylight`, `spotlight`, `turntable`, `editorial`, `chyron`, `ambient-glow`, `blueprint`, `swiss`, `terracotta`, `subtitle`, and `vfd`, plus backdrop blur, gradient surfaces, corner brackets, and edge-glow framing.

**Upgrade.** Install the same APK edition (`0.7.0`, version code 19) over `0.6.3`, update Herald in HACS/Marketplace, and restart Home Assistant. Existing pairings, certificates, cameras, custom Looks, and `0.6.3` features keep working without re-pairing; any custom Look ID that collides with a new `0.7.0` built-in Look name is migrated and durably aliased automatically so existing HA automations, MQTT publishers, and scripts keep rendering your custom Look until you delete it.

## 0.6.3

- **Frameless and minimal live cameras.** Hide or float the top bar (`camera_header`), customize or hide the Live badge (`live_badge`), crop video to fill the frame (`media_fit`), move or hide wall labels (`wall_labels`), and reveal camera buttons only when focused (`camera_buttons: on_focus`). (#5) [Live camera view](docs/STYLES.md#live-camera-view) · [Example](examples/home-assistant.md#show-a-frameless-or-minimal-camera-view)
- **HUD stays intact when alerts arrive.** New `display.hud_on_card` defaults to `pause`. It hides the HUD while an interactive card is shown and restores it afterward. Choose `keep` to show both side by side or `close` for the prior behavior. Same-category `replace` cards no longer evict an open camera monitor. [HUD settings](docs/API.md#status-overlay-hud)
- **More card, chip, and clock styling.** Cards add padding, left/right thumbnails, line limits, centered text, and a bottom countdown bar. Chips add size, padding, spacing, vertical column layout, and a configurable bar limit. Clocks add a pill background, date, and seconds, and the Close HUD hint now supports `never`. [Styles](docs/STYLES.md)
- **Clear update prompt on older TVs.** Home Assistant checks for `style_v2` before sending the new style or display options and returns a clear update prompt instead of a raw error.

**Upgrade.** Install the same APK edition over your existing installation, update Herald in HACS, and restart Home Assistant. Set `hud_on_card: close` if you prefer incoming interactive cards to permanently close the HUD.

## 0.6.2

- **Frigate camera entities are relayed through Home Assistant.** A camera whose stream address names a host that usually resolves only inside Home Assistant, such as `ccab4aaf-frigate` from the Frigate app or an address on its app network (172.30.32.0/23), is now relayed over WebRTC by Home Assistant when the camera offers it. Before, the TV received an address it could not reach and showed no picture. [WebRTC cameras](docs/HOME_ASSISTANT.md#webrtc-cameras)
- **The TV opens `rtsps` camera streams itself.** Cameras such as UniFi Protect's stream over `rtsps`. The TV now connects to them directly, with the video inside the TLS connection, and checks the camera's certificate as strictly as Home Assistant does: for UniFi Protect's self-signed certificate, it accepts exactly the certificate Home Assistant reads from the camera. A typed `rtsps` URL takes `verify_ssl: false` for a self-signed camera. TVs with an older app get `rtsps` cameras relayed over WebRTC through Home Assistant instead of refusing them with "bad streams". [rtsps cameras](docs/HOME_ASSISTANT.md#rtsps-cameras)
- **Cameras say why they don't play.** When a feed fails, the TV's caption names the reason: a host it can't find, a port it can't reach, a refused login, a missing stream, a certificate it doesn't trust or a format it can't decode. A monitor keeps the reason under Reconnecting… while it retries. `card.media` events and diagnostics carry the same reason, and Home Assistant's error names a camera it can't play and says why. [If a camera does not play](docs/HOME_ASSISTANT.md#if-a-camera-does-not-play)
- **Reach reminders sideways from a camera monitor.** In the HUD, Left or Right past a monitor's last button selects the nearest reminder on that side, or wraps around to the far side of the screen. Left or Right past either end of the reminders returns to the monitor. Down still works. [Remote controls](docs/EXAMPLES.md#select-a-reminder-in-the-hud)
- The OK hint in a chip tooltip is centered, with its letters whole, on Android 14 and earlier. These versions had shifted it right and cut off the K.

**Upgrade.** Install the same APK edition over your existing installation for direct `rtsps` cameras, the new captions and remote navigation. Update Herald in HACS and restart Home Assistant for the camera relays, `rtsps` certificates and clearer errors.

## 0.6.1

- **Act on a reminder from the TV.** Select a status chip in the HUD to see its action, then press OK. A reminder can appear briefly over a program and stay available in the HUD afterward. [Remote controls and screenshots](docs/EXAMPLES.md#select-a-reminder-in-the-hud)
- **Connect chips to Home Assistant.** Use a chip to acknowledge a dishwasher cycle across paired TVs or open a camera on the TV where you pressed OK. Automations can match the reminder occurrence so an old press cannot clear a newer reminder. [Example automations](examples/home-assistant.md#acknowledge-a-reminder-in-the-hud)
- **Style the focus and tooltip.** Set the outline, text, background, padding, corners and shadow in a look, then override individual chips. Moving chips keep their shadows as the row rearranges. [Chip styles](docs/STYLES.md)
- **Diagnose slow camera feeds.** Optional per-tile logging helps trace connection setup, incoming video, decoding and presentation. The camera guide explains how to read a wall’s first playing event and choose a lighter wall layout. [Camera diagnostics](docs/HOME_ASSISTANT.md#webrtc-cameras)

**Upgrade.** Install the same APK edition over your existing installation. Update Herald in HACS and restart Home Assistant to use the new chip actions.

## 0.6.0

**Cameras**

- **WebRTC cameras through Home Assistant.** Cameras with no stream source, such as Home Assistant's Ring cameras, now play on the TV. Home Assistant brokers the session over the paired TV connection, so the TV needs no route to Home Assistant and no Home Assistant credential. In testing, the first picture arrived about 1.5 seconds sooner than RTSP through ring-mqtt. Direct WHEP sources (go2rtc, Frigate, MediaMTX) work too. [WebRTC cameras](docs/HOME_ASSISTANT.md#webrtc-cameras) · [WebRTC sources](docs/API.md#webrtc-sources)
- **Monitor modes.** A camera monitor can show one feed (`single`), advance through its feeds on a timer (`rotate`, every 5–600 seconds), or show up to nine feeds at once (`wall`). Left and Right page a wall with more feeds than fit, and an `interval` pages it on a timer. Any monitor can start expanded. [Watch a wall](docs/EXAMPLES.md#watch-several-cameras-at-once) · [Home Assistant example](examples/home-assistant.md#show-every-camera-on-one-screen)
- **Your own buttons.** Card and monitor buttons can show an icon, alone or before the label. A monitor can replace Expand and Dismiss with up to three buttons, and its button events report the current mode and feed, so an automation can cycle a monitor between layouts. [Cycle a monitor](examples/home-assistant.md#cycle-a-monitor-between-single-rotating-and-wall)
- **Feeds that stall or fail.** After 4 seconds without a new frame, a feed shows **Reconnecting…** over its last good frame instead of a frozen picture. A failed monitor feed retries on its own after 5, 15 and 30 seconds, then every minute. If the TV's hardware decoder fails or shows nothing, Herald retries once in software.
- Camera links survive a Home Assistant restart. Cameras the calling user cannot read are refused.
- A monitor in a corner keeps its place, and later cards stack beyond it. Expand, minimize and arrival are smooth, with no stretched or stale first frame, and cameras start once the card has arrived. The gray play symbol no longer shows behind a connecting feed.

**HUD, chips, clock and fonts**

- Each status chip can choose its own visibility: `always`, `with_cards` or `on_demand` (only in the HUD). [Chip fields](docs/API.md#put-v1chipsid)
- Chips can have their own enter and leave transitions, the other chips slide out of the way, and a row of chips stops short of a card in its corner.
- The **Close HUD · Back** hint can fade after 4 seconds (`hud_close_visibility: briefly`).
- The clock gains xlarge and huge sizes and weights from thin to black. The clock, cards, notifications, chips and Looks can use built-in fonts, fonts the TV already has, or Google Fonts, which the TV downloads once. `GET /v1/fonts` lists the TV's fonts. [Clock and fonts](docs/STYLES.md#clock-and-tint) · [Privacy](docs/PRIVACY.md)

**Staying up**

- **Keep receiving.** Opening Herald restarts it if Android stopped it, the TV records why it last stopped (`last_stop`, **Status → Last stop**), and a background check restarts it at most every 15 minutes. Home Assistant shows a repair when a TV that was on stops answering for 15 minutes. [Keep receiving](docs/SETUP.md#ports-and-removal)
- If another app such as PiPup holds port 7979, Setup says so and offers **Use port**. Home Assistant's add-TV form says another app answered.
- Each TV has a Home Assistant update entity showing its app version against the integration's. It never installs anything. When a TV's Herald app starts, the integration fires a `receiver.started` event so automations can show their monitors and chips again. [What the integration provides](docs/HOME_ASSISTANT.md#what-the-integration-provides)

**For integrators**

- New routes `/v1/webrtc` and `GET /v1/fonts`. New events `video.offer`, `video.closed` and `video.retired`. Monitor fields `mode`, `interval`, `max`, `start` and `buttons`. Button fields `icon` and `keep`. Chip `visibility` and style `transition_in`, `transition_out`, `font` and `font_weight`. Display fields `hud_close_visibility`, `clock_font` and `clock_weight`. Status `last_stop`. A TV app older than 0.6.0 answers 404 to `/v1/webrtc` and is skipped. [API reference](docs/API.md)

**Upgrade.** Install the signed APK over Herald 0.4.0 or later, choosing the same edition as before, then update Herald in HACS and restart Home Assistant. Settings and pairings carry over. On Android 12 and later, set **Setup → More options → Battery (optional) → Exempt** so the background check can restart Herald.

## 0.5.9

- **Herald** is the recommended TV download. It includes cards, cameras, announcements and Home Assistant controls without requesting Android Accessibility access.
- **Upgrading from 0.5.8?** If you use Hold Back, Hold OK or Mute to recall Herald while watching another app, choose **Herald with remote shortcut** for this and future updates. Open the APK over your existing installation, then update the same Herald integration in HACS and restart Home Assistant. [Installation and permissions](docs/SETUP.md#sideload-the-tv-app)

## 0.5.8

- Choose when the clock and status chips appear on each TV. Set each to **Always**, **With cards**, or **On demand**. Open the HUD from Home Assistant or assign it to the optional Hold Back shortcut. [See the HUD on screen](docs/EXAMPLES.md#bring-up-the-clock-chips-and-cameras-on-demand).
- Add a camera monitor to the HUD with `visibility: hud`. Back minimizes a fullscreen camera first, then hides the HUD and stops its streams. Reopening the HUD reconnects to the camera you last selected. [Home Assistant example](examples/home-assistant.md#open-the-tv-status-overlay) · [curl example](examples/curl.md#open-a-status-overlay).
- To upgrade from 0.5.7, install the signed APK over the existing TV app, update Herald in HACS, and restart Home Assistant. Existing settings and pairings carry over.

## 0.5.7

- Open one camera or browse an ordered list in a single TV monitor. Switch feeds with Left and Right, expand for a closer look, or press Back from the corner to return the remote to the program. Open only the active stream, preload the next, or keep all feeds ready. [Camera monitor and Home Assistant Focus button](examples/home-assistant.md#browse-cameras-on-the-tv).
- Bring a parked monitor back with the Focus action or an optional physical remote shortcut. Hold Back is the default gesture after setup on supported TVs. [Remote setup](docs/SETUP.md#focus-a-camera-monitor-with-the-remote).
- Camera controls fit the feed, and the remote can move between visible cards. Sticky cards can override the TV’s time limit, including staying on screen until dismissed.
- Use bundled Material Design Icons for card headers, artwork and chips. Choose chip shapes and separate icon and label colors. Emoji headers display without a colored badge.
- Add a minute clock to any status-chip position. Choose its typeface, weight, size, color and time format. [See the clock and chips together](examples/home-assistant.md#put-a-clock-beside-a-status-chip).
- Tint the program behind a particular alert or set a persistent tint for a TV. The clock and program tint default to off. [Doorbell camera example](examples/home-assistant.md#show-the-porch-camera-when-the-doorbell-rings).
- The [embedded highlight reel](README.md#highlight-reel), [Look screenshots](docs/STYLES.md#named-looks), and [motion alert without buttons](docs/EXAMPLES.md#glance-at-motion) show what each example looks like on TV.
- **Upgrade from 0.4.0 or later.** Install the signed APK over the existing TV app, update the Herald integration to 0.5.7 in HACS or Marketplace, and restart Home Assistant. Existing settings and pairings carry over.

## 0.5.6

- Camera diagnostics show how long the TV took to display the card, show a preview and render the first live frame. Those timings remain available after the card closes. The report also explains skipped previews and shows how long Home Assistant spent preparing the source.
- Connection diagnostics show the age of the last successful status and event responses, retries and recoveries. Announcement diagnostics show how many TVs and speakers accepted, skipped or failed an action and which reported playback.
- Shared diagnostics summarize settings and activity while omitting household identifiers, credentials, media addresses and topic names. Downloading diagnostics uses cached observations. [Guide to sharing diagnostics](docs/HOME_ASSISTANT.md#sharing-diagnostics)
- Install the signed APK over Herald 0.4.0 or later, update the integration in HACS, and restart Home Assistant. Existing pairings and settings carry over.

## 0.5.5

- Home Assistant diagnostics now redact MQTT usernames and ntfy topic names from status and saved settings snapshots. Update Herald in HACS, restart Home Assistant, and generate a fresh diagnostics file before sharing it. Older downloads may still contain those values.
- If you publicly shared an older download containing a private ntfy topic on a public server, switch to a new topic in Herald and in each sender that publishes to it.
- For TVs running 0.4.0 or later, install the signed APK over the existing app to retain settings and pairings.

## 0.5.4

- **Camera previews.** Show a recent timestamped snapshot while live video connects. Home Assistant can use a cached camera with `video.preview_camera`. The first live frame replaces the still. [Set up a doorbell camera](examples/home-assistant.md#show-the-porch-camera-when-the-doorbell-rings).
- **Camera controls.** Actions fit their labels beneath a corner video. Expand fills the screen with the playing camera and keeps Minimize selected in a small floating row. Back closes the card at either size. [Watch the updated demo](docs/images/field-camera.mp4).
- **Card motion.** Choose entrance, exit, attention, expand and minimize effects for a Look or category, or override them on one card. Options include directional slides, fades, scale effects and instant transitions.
- **On Air ticker.** The built-in banner runs flush along the bottom. Long messages scroll at your chosen speed, and short messages stay still. Omit the title for a message-only ticker. Other cards can set their own screen-edge margin. [See motion and ticker settings](docs/STYLES.md#card-motion-and-the-on-air-ticker).
- **Upgrade from 0.4.0 or later.** Install the signed APK over the existing TV app, update Herald to 0.5.4 in HACS, and restart Home Assistant. Existing settings and pairings carry over. Earlier versions need the [package migration](#040).

## 0.5.3

- **Expand and Minimize** switch between the camera card and full screen while the video keeps playing. Back dismisses the card at either size. [Watch the porch delivery demo](docs/images/field-camera.mp4) or [use the matching Home Assistant automation](examples/home-assistant.md#show-the-porch-camera-when-the-doorbell-rings).
- **Paper Note**, **Night Shift** and **On Air** join the built-in Looks. Buttons now use a muted blue-gray selection with a visible focus outline. Choose Solid, Outline, Underline or Raised with any button shape. [Browse the Looks and buttons](docs/STYLES.md#named-looks).
- Classic gains a soft drop shadow. Status chips keep their chosen colors and have more space around the icon and label.
- **Upgrade from 0.4.0 or later.** Install the signed APK over the existing TV app, update the Herald integration to 0.5.3 in HACS or Marketplace, then restart Home Assistant. Existing pairings and settings carry over. For earlier versions, follow the [package migration](#040).

## 0.5.2

- Setup shows the TV address and the next pairing step. Home Assistant identifies discovered TVs by name and address, explains pairing refusals and accepts a code started on the TV after you compare the fingerprint.
- Pick TVs by notification entity or device in Home Assistant. Actions offer clearer labels, common choices and feedback when delivery fails.
- On TV, color settings show swatches. Removing a paired client, deleting a Look or category, and resetting a category now ask for confirmation.
- Try the [remote-button reminder](examples/home-assistant.md#mark-a-reminder-done-from-the-tv-remote) to let someone mark laundry collected without leaving the TV.
- **Upgrade from 0.4.0 or later:** Install the signed APK over the existing TV app, update Herald to the same version in HACS or Marketplace, then restart Home Assistant. Your settings and pairings carry over. For an earlier TV installation, follow the [package migration](#040).

## 0.5.1

- Cards and status chips cast a soft shadow that follows their rounded corners. The existing Soft and Strong settings control its depth, and the shadow leaves translucent cards and camera video clear.
- Interactive cards show the remote’s Back button as a small keycap beside “to close.”
- Try four [Home Assistant examples](examples/home-assistant.md) for a doorbell camera, a dinner announcement, recorded voice playback and a garage status chip.
- **Upgrading from 0.5.0:** Install the APK over Herald on each TV, update the integration in HACS or Marketplace, then restart Home Assistant. Existing settings and pairings carry over.

## 0.5.0

- Preview a Look at its actual screen position. Press OK on its thumbnail for a full-size preview, then press OK or Back to return. Each settings screen remembers its own **More options** choice. MQTT, ntfy and TvOverlay are together under **Integrations**. The new megaphone icon identifies Herald on the TV and in Home Assistant.
- Live camera cards show video at full brightness and clip it inside the rounded frame. The border and shadow stay visible. Video cards receive pointer input inside their window. Touches outside a corner window can reach the underlying app.
- Customize action buttons with square, rounded or pill shapes, compact to roomy spacing, and separate fill and text colors for normal and focused buttons. Try them with **Preview buttons**. [Button styling](docs/STYLES.md#buttons-and-playback)
- Home Assistant can guide you through a box address change using its saved certificate and identity.
- **Upgrading from 0.4.0:** Install the APK over the existing app on each TV. Update Herald in HACS or Marketplace and restart Home Assistant. Both settings and pairings carry over. For older installations, follow the [package migration notes](#040).

## 0.4.0

- The Android package is now `co.tbrkr.herald`. Android requires a clean install. On each TV, uninstall the old Herald in **Settings → Apps**, or run `adb -s '<serial>' uninstall io.github.iwinties.herald`. Install 0.4.0, open **Herald → Setup** and enable receiving again.
- The new installation has a new device ID and certificate. Settings and pairings do not carry over. Update Herald to 0.4.0 in HACS, restart Home Assistant, then delete the old Herald box entry and add the box again. [Pair a box](docs/HOME_ASSISTANT.md#add-a-box)

## 0.3.0

- **Upgrading from 0.2.0:** Update every box in place first, then update the Herald integration in HACS and restart Home Assistant. A 0.2 integration cannot reach a 0.3 box. The 0.3 integration pins each upgraded box’s certificate on first contact and reuses its existing pairing.
- The native API is HTTPS-only. Scripts must verify the box fingerprint and pin the public key on pairing and subsequent requests. [Pairing and device identity](docs/API.md#pairing-and-device-identity)
- Fresh installs start with receiving off. Open **Setup** with the remote, grant overlay access, try a test card and choose **Start receiving**. A previously used 0.2 box keeps receiving on after upgrade. Herald no longer requests notification permission.
- Subscribe to up to four ntfy topics on one server without Home Assistant. Cards are silent by default. Each topic can opt in to speaking priority-5 messages. [ntfy setup](docs/NTFY.md)
- Herald has a named banner in the TV launcher. [Privacy policy](docs/PRIVACY.md)

## 0.2.0

- Cards can announce their title and message, use custom speech, and appear immediately or at voice start. Request IDs support safe spoken-card retries.
- Six built-in looks, custom named looks, per-category appearance and speech defaults, new style controls, emoji and cached picture icons. Chips support looks, separate positions and high-priority pulses.
- The TV app adds look previews, real test cards, category tweaks, Status and voice tests. The pairing overlay shows grouped digits and a countdown. Focused cards leave media and volume keys to Android.
- Home Assistant supports spoken cards on boxes and Cast speakers, custom look actions and a default TTS voice. MQTT publishes state on change or refresh and reports quiet time on a separate retained topic.
- Settings use schema 2. Installation is clean and requires removing 0.1.0 first.
- First public release. The Home Assistant integration installs as a [HACS custom repository](docs/HOME_ASSISTANT.md#install).

## 0.1.0

- Local Android TV service for styled cards, images, live RTSP/HLS/DASH video, remote-control buttons and persistent status chips.
- Speech, clips and one-shot audio with output selection, quiet hours and request IDs for retries.
- Voice playback is prepared before the chime and scheduled for 200 ms after its end. Job timestamps record when chime and voice playback start.
- RTSP video uses RTP over TCP by default, including TvOverlay-compatible notifications. Native cards can set `video.tcp` to false to try UDP first.
- Paired HTTP API, long-poll events, DNS-SD, optional MQTT commands and HA discovery, and an allowlisted TvOverlay compatibility listener.
- Home Assistant integration with native actions, settings snapshots, Cast announcements and sounds.
