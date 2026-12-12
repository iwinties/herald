# Switching to Herald

This guide is for people moving to Herald from:

- **TvOverlay** (closed source, last updated in 2024).
- **PiPup** (upstream unmaintained since 2023, plus forks such as `mhoogenbosch/PiPup` and `alex-savin/PiPup`, and the `ha-pipup` integration).
- **Notifications for Android TV / Fire TV (`nfandroidtv`)** in Home Assistant (where HA core #192089 dropped remote image URLs from the new action).

Herald runs on Android TV and Google TV (Android 8 or newer) and connects to Home Assistant (2026.10 or newer) over paired local HTTPS.

## Before you switch

1. **Install the Herald TV app.** Pick **Herald** (standard) or **Herald with remote shortcut** (if you want a remote key to open the HUD or recall a camera), allow overlay permission in **Herald → Setup**, try **Test card**, and select **Start receiving**. See [Install and pair Herald](SETUP.md#sideload-the-tv-app).
2. **Check port 7979 if you use PiPup.** Herald's native HTTPS API defaults to port 7979, the same default port as PiPup. Stop or uninstall PiPup first, or choose **Use port** in **Herald → Setup** to pick another free port.
3. **Install the Herald integration and pair the TV.** Install Herald in Home Assistant from Marketplace (HA 2026.11 or newer) or HACS (HA 2026.10), then add your TV under **Settings → Devices & services**. See [Install](HOME_ASSISTANT.md#install) and [Add a box](HOME_ASSISTANT.md#add-a-box).

Once paired, each TV appears as a Home Assistant device and `notify.<tv>` entity. You do not need `rest_command` or `notify: platform: rest` entries in `configuration.yaml`.

## Moving from TvOverlay

You have two ways to move off TvOverlay:

- **Keep existing REST senders temporarily:** Herald includes an optional allowlisted TvOverlay-compatible HTTP listener on port 5001 (**Integrations → TvOverlay** on the TV). See [Compatibility](COMPAT.md) for its exact `/notify`, `/notify_fixed` and `/set/*` rules.
- **Switch directly to Home Assistant actions (recommended):** Replace your TvOverlay REST calls with `herald.show_card`, `herald.clear_card`, `herald.set_chip` and `herald.clear_chip`.

### TvOverlay `/notify` to `herald.show_card`

| TvOverlay field | Herald field (`herald.show_card`) | Notes |
|---|---|---|
| `id` | `id` | Reuse an ID to replace a visible card in place or clear it with `herald.clear_card`. |
| `title` | `title` | Card title. |
| `message` | `message` | Card body text. |
| `source` / `appTitle` | `from` | Optional. Omit `from` if you do not want a "RestAPI" or "Home Assistant" source line. |
| `image`, `largeIcon` | `image` | Object with one source: `url`, `camera`, `media`, `path`, `data` (base64), `key`, or `icon` (`mdi:...`). |
| `video` | `video` | Object with one source: `camera`, `url` (RTSP, RTSPS, HLS, DASH, HTTP/S), `whep`, `mjpeg`, or `snapshot`. |
| `smallIcon` | `icon` | Built-in icon name, `mdi:<name>`, `emoji:<text>`, or `image:<key>`. |
| `smallIconColor` | `style.icon_color` | `#RRGGBB` or `#AARRGGBB` (alpha first). |
| `corner` | `style.placement` | `top_start` -> `top_left`, `top_end` -> `top_right`, `bottom_start` -> `bottom_left`, `bottom_end` -> `bottom_right`. Herald also supports `top`, `bottom`, `left`, `right`, `center`, `fullscreen`. |
| `duration` (or HA `seconds`) | `style.duration` | Seconds from 3 to 3600, or `0` to keep the card until cleared or capped. |

**Before (TvOverlay REST notify):**

```yaml
action: notify.tv_overlay_notify
data:
  title: Front door
  message: Motion detected
  data:
    id: front_door
    image: https://192.0.2.10/snapshot.jpg
    smallIcon: mdi:motion-sensor
    smallIconColor: "#4FC3F7"
    corner: top_end
    seconds: 15
```

**After (Herald):**

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: front_door
  title: Front door
  message: Motion detected
  icon: mdi:motion-sensor
  image:
    url: https://192.0.2.10/snapshot.jpg
  style:
    placement: top_right
    duration: 15
    icon_color: "#4FC3F7"
```

For a live camera instead of a snapshot, replace `image` with `video: {camera: camera.front_door, muted: true}`.

### TvOverlay `/notify_fixed` to `herald.set_chip` and `herald.clear_chip`

| TvOverlay fixed field | Herald field | Notes |
|---|---|---|
| `id` | `id` | Required chip ID. |
| `visible: true` | `herald.set_chip` | Creates or updates the chip. |
| `visible: false` | `herald.clear_chip` | Removes the chip by `id`. |
| `message` / `text` | `text` | Chip label text. |
| `icon` | `icon` | Built-in icon, `mdi:<name>`, `emoji:<text>`, or `image:<key>`. |
| `iconColor` | `color` | Chip accent and default icon color (`#RRGGBB` or `#AARRGGBB`). |
| `messageColor` / `textColor` | `style.text_color` | Label color (`#RRGGBB` or `#AARRGGBB`). |
| `backgroundColor` | `style.background` | Chip background color (`#RRGGBB` or `#AARRGGBB`). |
| `borderColor` | `style.border` + `style.border_color` | Set `style.border: thin` with `style.border_color`. |
| `shape` | `style.chip_shape` | `rectangular` -> `rectangle`, `rounded` -> `rounded`, `circle` -> `circle` (also `auto`, `pill`). |
| `expiration` | `expires` | Seconds from 0 to 604800. Use `0` to keep the chip until cleared. |

**Before (TvOverlay fixed notification):**

```yaml
action: notify.tv_overlay_notify_fixed
data:
  message: Garage open
  data:
    id: garage
    text: Garage open
    icon: mdi:garage-open
    iconColor: "#FFB74D"
    textColor: "#FFFFFF"
    backgroundColor: "#263238"
    borderColor: "#FFB74D"
    shape: rounded
    visible: true
    expiration: 15m
```

**After (Herald):**

```yaml
action: herald.set_chip
data:
  entity_id: notify.living_room_tv
  id: garage
  text: Garage open
  icon: mdi:garage-open
  color: "#FFB74D"
  position: bottom_right
  expires: 900
  style:
    text_color: "#FFFFFF"
    background: "#263238"
    border: thin
    border_color: "#FFB74D"
    chip_shape: rounded
```

To remove the chip (replacing `visible: false`):

```yaml
action: herald.clear_chip
data:
  entity_id: notify.living_room_tv
  id: garage
```

## Moving from PiPup

Herald does **not** run a PiPup-compatible plain-HTTP listener. Port 7979 on Herald is reserved for its paired HTTPS API ([API reference](API.md)). Move PiPup `rest_command` calls and `ha-pipup` (`pipup.show`, `pipup.dismiss`) automations to Herald's Home Assistant actions.

If PiPup is still installed on the TV, stop or uninstall it before starting Herald, or choose **Use port** in **Herald → Setup**.

### PiPup `POST /notify` and `/cancel` to Herald actions

| PiPup / fork / `ha-pipup` field | Herald field | Notes |
|---|---|---|
| `title` | `title` | Card title. |
| `message` | `message` | Card body text. |
| `duration` | `style.duration` | Seconds from 3 to 3600, or `0` to keep the card until cleared (add `style.sticky_cap: 0` to remove the TV's sticky limit). |
| `position: 0` | `style.placement: top_right` | PiPup default position. |
| `position: 1` | `style.placement: top_left` | Top left. |
| `position: 2` | `style.placement: bottom_right` | Bottom right. |
| `position: 3` | `style.placement: bottom_left` | Bottom left. |
| `position: 4` | `style.placement: center` | Center. Herald also supports `top`, `bottom`, `left`, `right`, `fullscreen`. |
| `titleColor` | `style.title_color` | `#RRGGBB` or `#AARRGGBB`. |
| `messageColor` | `style.text_color` | `#RRGGBB` or `#AARRGGBB`. |
| `backgroundColor` | `style.background` | `#RRGGBB` or `#AARRGGBB` (alpha sets `style.opacity`). |
| `titleSize`, `messageSize` | `style.text_size` | Named scale: `small`, `medium`, `large`, or `xlarge`. |
| `media.image.uri` (and `width`) | `image: {url: ...}` + `style.size` | Or use `image.camera`, `image.path`, `image.media`, `image.data`, or `image.icon`. Width follows `style.size` (`small`, `medium`, `large`, `full`). |
| `media.video.uri` | `video: {url: ...}` or `video: {camera: ...}` | Supports RTSP, RTSPS, HLS, DASH, HTTP/S, WHEP, MJPEG, snapshot, and HA WebRTC relay. |
| `media.web.uri` (for cameras) | `video` (Free) | If you used `media.web` to show a go2rtc, Frigate, or MJPEG stream, use Herald's free native `video` (`camera`, `whep`, `mjpeg`, `snapshot`, or `url`). |
| `media.web.uri` (for web pages / dashboards) | `web` (Herald Pro) | Use `web: {url: ...}` or `web: {lovelace_path: /lovelace/...}` with optional `height`, `zoom`, `interactive`. HA dashboards require `trusted_networks` login bypass. |
| Fork `id` / `popup_id` | `id` | Reusing an ID updates the card in place and lets `herald.clear_card` remove it later. |
| `GET /cancel?id=...` / `pipup.dismiss` (`popup_id`) | `herald.clear_card` with `id` | Clears that card by ID. |
| `GET /cancel?all=true` / `pipup.dismiss` (`all: true`) | `herald.clear_card` with `all: true` | Clears every active card (or pass `category` to clear one category). |

**Before (PiPup `POST /notify` JSON payload via `rest_command`):**

```json
{
  "duration": 30,
  "position": 1,
  "title": "Front door",
  "titleColor": "#4FC3F7",
  "message": "Motion detected",
  "messageColor": "#FFFFFF",
  "backgroundColor": "#1A1D21",
  "media": {
    "video": {
      "uri": "rtsp://192.0.2.10/live",
      "width": 640
    }
  }
}
```

**After (Herald `herald.show_card`):**

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: doorbell
  title: Front door
  message: Motion detected
  video:
    camera: camera.front_door
    muted: true
  style:
    placement: top_left
    size: large
    duration: 30
    title_color: "#4FC3F7"
    text_color: "#FFFFFF"
    background: "#1A1D21"
```

If you prefer to pass a stream URL instead of a Home Assistant camera entity, replace `camera: camera.front_door` with `url: rtsp://192.0.2.10/live` (or `whep`, `mjpeg`, `snapshot`).

**Before (`ha-pipup` `pipup.dismiss` or `/cancel?id=doorbell`):**

```yaml
action: pipup.dismiss
target:
  device_id: your_tv_device_id
data:
  popup_id: doorbell
```

**After (Herald `herald.clear_card`):**

```yaml
action: herald.clear_card
data:
  entity_id: notify.living_room_tv
  id: doorbell
```

To clear every active card on the TV, replace `id: doorbell` with `all: true`.

## Moving from nfandroidtv

Home Assistant's `nfandroidtv` integration moved from `notify.<tv>` to `nfandroidtv.send_message` and dropped remote image URLs (HA core #192089). Herald's `herald.show_card` accepts remote `image.url` (HTTP or HTTPS, up to 2 MiB), relative Home Assistant paths, `image.camera`, `image.media`, `image.path`, base64 `image.data`, and offline `image.icon` (`mdi:...`), as well as live `video`.

For simple text-only messages without images or custom styling, you can also call `notify.send_message` against your TV's `notify.<tv>` entity.

### `nfandroidtv` fields to `herald.show_card`

| `nfandroidtv` option | Herald field (`herald.show_card`) | Notes |
|---|---|---|
| `title`, `message` | `title`, `message` | Card title and body text. |
| `position` (`top-right`, `top-left`, `bottom-right`, `bottom-left`, `center`) | `style.placement` | Replace hyphens with underscores: `top_right`, `top_left`, `bottom_right`, `bottom_left`, `center`. |
| `duration` | `style.duration` | Integer seconds (3 to 3600, or `0` until cleared). |
| `fontsize` (`small`, `medium`, `large`, `max`) | `style.text_size` | `small`, `medium`, `large`, or `xlarge` (for `max`). |
| `transparency` (`0%`, `25%`, `50%`, `75%`, `100%`) | `style.opacity` | Herald uses percent **opaque**: subtract transparency from 100 and round to a multiple of 5 (for example, `25%` transparency becomes `opacity: 75`). On Android 12 and newer, pass-through overlays draw at most about 80% opaque. |
| `color` / `bkgcolor` / `background_color` | `style.background` | Hex `#RRGGBB` or `#AARRGGBB` instead of color names. |
| `icon` | `icon` | Built-in icon name, `mdi:<name>`, `emoji:<text>`, or `image:<key>` (cached image key). |
| `file` / `image` (`url`, `path`, `media-source`) | `image` | Object with one key: `url`, `path`, `media`, `camera`, `data`, `key`, or `icon`. |
| `interrupt` | `buttons` | Herald does not use a single interactive click mode. Add explicit `buttons` (`action: event`, `expand`, or `dismiss`) when you want remote input on a card. |

**Before (`nfandroidtv` legacy `notify.<tv>` or `nfandroidtv.send_message`):**

```yaml
action: notify.living_room_tv
data:
  title: Front door
  message: Package delivered
  data:
    position: bottom-right
    duration: 15
    fontsize: large
    transparency: "25%"
    color: indigo
    file:
      url: https://example.com/snapshots/front_door.jpg
```

**After (Herald `herald.show_card`):**

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  title: Front door
  message: Package delivered
  icon: mdi:package-variant
  image:
    url: https://example.com/snapshots/front_door.jpg
  style:
    placement: bottom_right
    duration: 15
    text_size: large
    background: "#3F51B5"
    opacity: 75
```

For full styling options, see [Card styles and display policy](STYLES.md) and [Home Assistant action options](HA_ACTIONS.md).

## What Herald adds

- **Keep cards up until cleared and swap by ID.** Set `style.duration: 0` (and `style.sticky_cap: 0` for no timeout) to hold a card on screen, update it in place by reusing `id`, or clear it from another automation with `herald.clear_card`.
- **Target several TVs and speakers at once.** Pass multiple TVs in `entity_id` or `device_id`, or omit targets to send to every connected TV. Add `announce: true` (and optional `speakers`) to speak a card on TVs and Cast speakers.
- **Persistent camera monitors and walls.** Use `herald.show_monitor` to keep one camera, a rotating list, or a multi-camera wall (up to 9 feeds per page) on screen, with automatic RTSP, RTSPS, WebRTC, WHEP, MJPEG and snapshot handling plus Backup view fallback on timed cards.
- **Remote buttons, pause while shown, and blueprints.** Add up to three remote-control buttons to any card (`buttons`) and handle presses with `herald_event`. Use `style.focus_while_shown: true` with `style.audio_focus: pause` to pause playback while a card is up, or import the ready-made [Home Assistant blueprints](HOME_ASSISTANT.md#blueprints).
- **Reusable Looks and categories.** Pick a Look (`look: glass`, `viewport`, `on-air`, and others) or configure per-category defaults on the TV instead of repeating colors, fonts, and margins in every automation.

## Free vs Herald Pro

Everything below matches Herald 0.7.7.

### Included free (Apache 2.0)

- Unlimited local notifications, remote/local/camera images, and live camera cards (RTSP, RTSPS, HLS, DASH, Home Assistant WebRTC relay, WHEP, MJPEG, snapshot, and timed-card Backup view).
- Persistent camera monitors (`herald.show_monitor`), including single, rotating, and multi-camera wall views.
- Cast and TV voice announcements (`herald.announce`, `herald.play_sound`, and spoken cards).
- 10 built-in Looks (`classic`, `glass`, `minimal`, `banner`, `alert`, `pill`, `paper-note`, `night-shift`, `on-air`, `viewport`), plus custom Looks and Google Fonts.
- Status chips, actionable HUD chips, and live countdown timer chips (`timer_entity`, `countdown_until`).
- HUD Quick Controls for up to 3 entities (`row`/`column`, `square`/`tile`/`icon`/`chip`/`compact`, `scrim` or floating dock).
- Pause while shown (`style.focus_while_shown`) and the Doorbell / motion camera blueprint (including pause playback, doorbell audio, and quick replies).
- 1 free remote shortcut on the remote-shortcut edition (classic Hold Back, Hold OK, or Mute, or 1 learned remote key that opens the HUD or focuses a monitor).
- Request headers for protected image and camera URLs (`headers`, for example a bearer token), animated GIFs, and a larger remote focus ring (`style.focus_ring`).
- TV state in Home Assistant: a `media_player.<tv>` entity on every edition, plus current app, now-playing metadata, artwork, `sensor.<tv>_current_app`, and `sensor.<tv>_now_playing` (foreground app, now-playing, and artwork tracking need the remote-shortcut edition).
- Optional TvOverlay compatibility listener (port 5001), MQTT, and ntfy subscribers.

### Optional Herald Pro

[Herald Pro](https://herald.tbrkr.co/#pro) is a $5.99 one-time household license verified offline on the TV with no subscription. Activating on one TV syncs to all other paired TVs in Home Assistant. It adds:

- Embedded Home Assistant Lovelace and web cards (`web.url`, `web.lovelace_path`) and the Show a dashboard blueprint.
- Native Metrics cards (`metrics`) with up to 6 key/value rows and progress bars, plus the Live Metrics card blueprint.
- HUD Quick Controls for up to 10 entities, 2-column grids, filled `quick_control` cards, custom panel docks (room title, live clock, edge-slide transitions, idle auto-close), and live remote stepping for dimmers, fans, thermostats, volume, and covers.
- 14 extra Pro Looks (`terminal`, `daylight`, `spotlight`, `turntable`, `ember`, `editorial`, `chyron`, `ambient-glow`, `blueprint`, `swiss`, `terracotta`, `subtitle`, `vfd`, `quick-controls`) and visual effects (`blur`, `surface`, `frame_accent`, `edge_glow`).
- Up to 16 learned remote keys on the remote-shortcut edition, multiple actions per key (press, hold, double press), Home Assistant button triggers, and using learned keys alongside the classic shortcut.
- Switching a camera monitor's feed from Home Assistant (`herald.select_monitor_feed`, `POST /v1/monitors/{id}/select`) and the Follow motion blueprint.
- TV control from Home Assistant: launching apps and deep links, play, pause, skip, volume, and Home and Back on the remote-shortcut edition (`herald.launch_app`, `herald.media_command`, and the `media_player` controls).
