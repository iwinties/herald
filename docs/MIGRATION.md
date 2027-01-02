# Switching to Herald

Move existing automations to Herald one at a time. Jump to [TvOverlay](#moving-from-tvoverlay), [PiPup](#moving-from-pipup) or [Notifications for Android TV and Fire TV](#moving-from-nfandroidtv) (`nfandroidtv`). The PiPup examples also cover forks such as `mhoogenbosch/PiPup` and `alex-savin/PiPup` and the `ha-pipup` integration.

Herald runs on Android TV and Google TV (Android 8+) and Amazon Fire TV (Fire OS 7 and 8), with previews for Samsung Tizen (`0.6.8`) and LG webOS (`0.5.6`). It pairs with Home Assistant 2026.10+ over local HTTPS.

## Keep your original Free limits

Already use Herald? **Update in place and keep this TV’s app data.** A TV initialized before `0.11.0` (Samsung `0.4.0`, LG `0.2.0`) keeps its original Free allowances with no data loss, including actions your automations send without saving them first. This also applies if the TV has Pro when you update or skips an intermediate release. A fresh installation starts with the new limits. A second TV has its own history.

| Per TV | New Free | Original Free | TV Pro or Complete |
| --- | ---: | ---: | ---: |
| Status chips | 3 | 12 | 12 |
| Active Quick Controls | 2 | 3 | 10 |
| Saved custom Looks | 3 | 32 | 32 |
| Card or monitor buttons | 2 | 4 | 6 |
| Companion reply choices | 2 | 4 | 4 |
| Simultaneous wall feeds | 4 | 9 | 9 |
| Sources for manual switching | 16 | 16 | 16 |
| Automatic rotation, timed paging and preload-all | No | Yes | Yes |
| Quick Controls panels | 1 | 1 | 8 |
| Saved camera tours and viewing modes | No | No | Yes |

The 10 Free built-in Looks use no slots. Copy and edit a Free Look on the TV (**Looks → More options → New Look** on Android TV and Fire TV, **Look Gallery → Edit** on Samsung, or **Gallery → Edit (Red)** on LG) to use a slot without spending an import. [Import allowances](QUICK_CONTROLS.md#free-import-and-custom-look-policy) have their own receipts and 24-hour edit windows. The TV counts Expand and Dismiss as buttons. Manual switching and compatible preload-next remain Free.

### Upgrade checklist

1. Note the TV’s edition and your update method. Keep the app installed. On Android and Fire TV, use a compatible package and signing identity (`install -r`, Downloader, Home Assistant ADB updates or Google Play). On Samsung, keep the original author profile and choose **Cancel** if the installer warns of a mismatch or removal. On LG, renew Developer Mode before it expires and choose **Cancel** on any removal prompt. [See update methods](SETUP.md#keeping-your-free-limits).
2. Update the receiver in place. Update the integration and phone apps separately. The TV saves a local record of which Free limits apply. Uninstalling, clearing app data, losing a Developer Mode installation or resetting the device can erase it, along with settings and pairings. Exporting settings or restoring a purchase can’t copy that record to a fresh installation.
3. Check each TV in Herald or read the authenticated [status response](API.md#installation-limits). `existing` means Original Free, `current` means New Free. On an older receiver without that field, keep using its original capabilities. If the app reports a storage error, fix the storage problem and restart Herald with the data intact.
4. Test an existing automation on one TV. In a mixed group, check the smallest limit before sending. For example, a two-button camera monitor can use **Expand + Dismiss** or **Dismiss + one reply**. A phone question can offer two answers. To use a larger layout, select just the TVs that support it or review a Free copy in Studio.
5. If paid access ends, the TV returns to its own Free limits. Saved originals remain. Extra controls become inactive, unavailable Looks fall back to Classic and active tours become muted manual views. Choose **Restore** on the original purchase channel or check another eligible paired TV before buying again. Review the configuration and explicitly start any new action.

## Before you switch

1. **[Install the TV app](SETUP.md#sideload-the-tv-app).** Choose **Standard**, or **Remote shortcut** for remote keys, the current app and media details. In **Herald → Setup**, turn on **Show cards over other apps**, choose **Test card**, then **Start receiving**.
2. **Check the port.** PiPup and Herald both default to 7979. Stop or uninstall PiPup, or select **Use port** in **Herald → Setup** for a free port.
3. **[Install the integration](HOME_ASSISTANT.md#install).** Use Marketplace on Home Assistant 2026.11 or later or HACS on 2026.10. [Add your TV](HOME_ASSISTANT.md#add-a-box) under **Settings → Devices & services**. Compare the fingerprint on both screens before entering the pairing code.

Each paired TV gets a Home Assistant device and a `notify.<tv>` entity. You can use Herald without `rest_command` or `notify: platform: rest` in `configuration.yaml`.

## Moving from TvOverlay

- **Move to Home Assistant actions.** Replace TvOverlay REST calls or `tvoverlay_ui` (`ha-tvoverlay_ui`) actions (`tvoverlay_ui.notify`, `tvoverlay_ui.notify_fixed`, `tvoverlay_ui.clear_fixed`) with `herald.show_card`, `herald.clear_card`, `herald.set_chip` and `herald.clear_chip`.
- **Keep existing senders during the switch.** Open **Integrations → TvOverlay** on the TV. The optional HTTP listener uses port 5001 by default. Allow only trusted senders. Check the [compatibility guide](COMPAT.md) for `/notify`, `/notify_fixed` and `/set/*` rules.
- **Add a chime without rebuilding automations.** Built-in categories start silent. To chime on every card arriving through the TvOverlay listener, open **Categories → General** on the TV (or pick another category under **Integrations → TvOverlay → More options**) and set **Sound** to **Chime** (mixes over playback by default; choose **Audio focus** under **More options** to duck or pause). For native actions, add `style: {sound: chime}` to `herald.show_card`, use the [Doorbell or motion camera blueprint](CAMERAS.md#set-up-one-camera) (chime on by default), or call `herald.play_sound` with `media:` or `path:` for a custom `.mp3` or `.wav` chime.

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
| `corner` | `style.placement` | `top_start` → `top_left`, `top_end` → `top_right`, `bottom_start` → `bottom_left`, `bottom_end` → `bottom_right`. Herald also supports `top`, `bottom`, `left`, `right`, `center`, `fullscreen`. |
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
    sound: chime
```

For a live camera instead of a snapshot, replace `image` with `video: {camera: camera.front_door, muted: true}`. Omit `sound: chime` for a silent card, set `audio_focus: duck` to lower playback during the chime, or call `herald.play_sound` (`media:` or `path:`) for a custom audio file.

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
| `shape` | `style.chip_shape` | `rectangular` → `rectangle`, `rounded` → `rounded`, `circle` → `circle` (also `auto`, `pill`). |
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

Herald uses port 7979 for its [paired HTTPS API](API.md). It can’t accept PiPup’s plain HTTP requests. Replace PiPup `rest_command` calls and `ha-pipup` actions (`pipup.show` and `pipup.dismiss`) with Herald actions.

If PiPup is still installed on the TV, stop or uninstall it before starting Herald, or choose **Use port** in **Herald → Setup**.

### Moving an HA automation

Keep one working automation while testing Herald on a different port. Replace `pipup.show` with `herald.show_card`. Choose a paired TV, give the card a stable ID and test one video source. For a doorbell or motion sensor, the [one-camera blueprint](CAMERAS.md#set-up-one-camera) handles opening, replies and clearing the card.

[Build an example in Studio](https://herald.tbrkr.co/editor?mode=yaml). Choose **Camera card**, enter the TV and camera entities and add buttons. Copy both the show action and the button automation. Check the IDs against your existing automations before enabling the new trigger. Disable the old trigger when switching over so the same press cannot run both.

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
| `popup_width` | `style.width` | Add `px`: `popup_width: 640` becomes `width: 640px`. `0` becomes `auto`. A value below 384 becomes `384px`. Pixels count on a 1920-pixel-wide screen, so a card looks the same on every TV. |
| `border_color` with `border_width` | `style.border_color` with `style.border` | A `border_width` up to 2 becomes `thin`, 3 or 4 `medium` and more `thick`. |
| `button_border_color` | `buttons[].style.border_color` | Set it on each button, or use `style.button_border_color` for all buttons on the card. A color is enough for a thin border. |
| `media.image.uri` (and `width`) | `image: {url: ...}` + `style.width` | Or use `image.camera`, `image.path`, `image.media`, `image.data`, or `image.icon`. Without `style.width`, the card follows `style.size` (`small`, `medium`, `large`, `full`). |
| `media.video.uri` | `video: {url: ...}` or `video: {camera: ...}` | Supports RTSP, RTSPS, HLS, DASH, HTTP/S, WHEP, MJPEG, snapshot, and HA WebRTC relay. |
| `media.web.uri` (for cameras) | `video` (Free) | If you used `media.web` to show a go2rtc, Frigate, or MJPEG stream, use Herald's free native `video` (`camera`, `whep`, `mjpeg`, `snapshot`, or `url`). |
| `media.web.uri` (for web pages / dashboards) | `web` (Herald Pro) | Use `web: {url: ...}` or `web: {lovelace_path: /lovelace/...}` with optional `height`, `zoom`, `interactive`. HA dashboards require `trusted_networks` login bypass. |
| `camera_entity` or `video_url` | `video.camera` or `video.url` | Use one source. A Home Assistant camera lets HA select the transport. |
| `poster_url` | `video.preview` or `video.preview_camera` | For a doorbell still, prefer an HA camera with a fresh timestamp. Never relabel an old poster as a current snapshot. |
| `center_left`, `center_right`, `top_center`, `bottom_center` | `style.placement` | Use `left`, `right`, `top` or `bottom`. |
| `buffer_ms` | `video.buffer_ms` | Choose 100–10000 ms for a supported source. Start with the receiver default. |
| `software_decoder` | `video.decoder: software` | Try Automatic first. Use [Test a camera](HOME_ASSISTANT.md#test-a-camera-on-one-tv) to compare playback. |
| `buttons_keep_open` or a button’s `keep_open` | `buttons[].keep` | Use the individual value if present, otherwise the shared value. Set `keep: true` on each event button that should leave the card open. Include a Dismiss route. |
| Button callback | HA automation for `herald_event` | Match the TV, card ID and button ID. For per-camera actions also check `stream_index`. [Reply examples](CAMERAS.md#add-a-reply) |
| Fork `id` / `popup_id` | `id` | Reusing an ID updates the card in place and lets `herald.clear_card` remove it later. |
| `GET /cancel?id=...` / `pipup.dismiss` (`popup_id`) | `herald.clear_card` with `id` | Clears that card by ID. |
| `GET /cancel?all=true` / `pipup.dismiss` (`all: true`) | `herald.clear_card` with `all: true` | Clears every active card (or pass `category` to clear one category). |

An exact width, button borders and live text need TV app `0.12.0` or later (Samsung `0.5.0`, LG `0.3.0`). For a changing time, set `live_text: true` and write `{clock}` or `{remaining}` in the title or message ([example](HA_ACTIONS.md#show-the-time-left)), or use a countdown chip. Capturing the TV screen and sending arbitrary Android keys have no direct equivalent. Media artwork, where available, comes from the playback session.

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

Home Assistant moved `nfandroidtv` from `notify.<tv>` to `nfandroidtv.send_message` and dropped remote image URLs (Home Assistant core #192089). With `herald.show_card`, use `image.url` for HTTP or HTTPS files up to 2 MiB or relative Home Assistant paths. You can also use `image.camera`, `image.media`, `image.path`, base64 `image.data`, offline `image.icon` (`mdi:...`) or live `video`.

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

- **Update a card in place.** Reuse its `id`. Set `style.duration: 0` for a sticky card. Add `style.sticky_cap: 0` for no timeout. Use `herald.clear_card` to close it from another automation.
- **Reach several TVs.** List them in `entity_id` or `device_id`. Omit targets for every connected TV. Add `announce: true` and optional `speakers` to speak on TVs and Cast speakers.
- **Keep cameras visible.** Use `herald.show_monitor` for one camera or a manual wall with up to 4 feeds per page on a new Free TV. Original Free and Pro also support rotation and up to 9 feeds per page. Sources include RTSP, RTSPS, WebRTC, WHEP, MJPEG and snapshots. Timed camera cards can also use Backup view.
- **Add remote actions.** Add up to 2 `buttons` on New Free, 4 on Original Free or 6 on Pro and listen for `herald_event`. Check the receiver’s capabilities on older releases. Set `style.focus_while_shown: true` with `style.audio_focus: pause` to pause playback while a card is open. Try the [Home Assistant blueprints](HOME_ASSISTANT.md#blueprints).
- **Reuse a style.** Choose a Look such as `look: glass`, `viewport` or `on-air`. Save colors, fonts and margins as category defaults on the TV.

## Free vs Herald Pro

The list below describes a new installation with the updated receiver and integration. See the [per-TV comparison](#keep-your-original-free-limits) for an in-place upgrade.

### Included free (Apache 2.0)

- Unlimited local notifications, remote/local/camera images, and live camera cards (RTSP, RTSPS, HLS, DASH, Home Assistant WebRTC relay, WHEP, MJPEG, snapshot, and timed-card Backup view).
- Persistent camera monitors (`herald.show_monitor`), framing, manual switching, walls with up to 4 visible feeds and up to 2 shared buttons. [Float icons over the picture](CAMERAS.md#floating-camera-icons) and [confirm presses from HA](HA_ACTIONS.md#confirm-a-button-press).
- Cast and TV voice announcements (`herald.announce`, `herald.play_sound`, and spoken cards).
- 10 built-in Looks (`classic`, `glass`, `minimal`, `banner`, `alert`, `pill`, `paper-note`, `night-shift`, `on-air`, `viewport`), plus 3 saved custom Looks and Google Fonts.
- Up to 3 status chips, actionable HUD chips, and live countdown timer chips (`timer_entity`, `countdown_until`).
- Quick Controls for up to 2 entities (`row` or `column` with `square`, `tile`, `icon`, `chip` or `compact`, and a `scrim` or floating dock).
- Pause during a card (`style.focus_while_shown`) and the Doorbell or motion camera blueprint with playback pause, doorbell audio and quick replies.
- One shortcut with Accessibility, in the Remote shortcut edition or the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on), also on [Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald.remote). Use **Hold Back**, **Hold OK** or **Mute**, or teach one key to open the HUD or focus a monitor.
- Request headers for protected image and camera URLs (`headers`, for example a bearer token), animated GIFs, and a larger remote focus ring (`style.focus_ring`).
- A `media_player.<tv>` entity on every edition. Remote shortcut can also report the current app, media details and artwork through optional permissions. It adds `sensor.<tv>_current_app` and `sensor.<tv>_now_playing`.
- Optional TvOverlay compatibility listener (port 5001), MQTT, and ntfy subscribers.

### Optional Herald Pro

[Herald Pro](https://herald.tbrkr.co/#pro) costs $7.99 once for the household. The TV purchase has no recurring fee. Activate on one TV and Home Assistant can sync the license to the others you’ve paired. Each TV verifies it offline. Herald Complete adds mobile reply history, sending to multiple TVs and advanced editing from the phone. The current answer stays Free. Eligible TV Pro purchases before January 1, 2027 (00:00 UTC) keep mobile Complete. Otherwise, Complete is a subscription or a one-time Lifetime purchase in the phone app. GitHub APKs and the Home Assistant integration ship together; Google Play TV updates and App Store / Google Play Companion updates follow each store’s review schedule.

- Cinema, Gaming, Guest and Night, [pause-aware alerts](HOME_ASSISTANT.md#viewing-modes), 8 saved Quick Controls panels, 8 saved camera tours and 32 custom Look slots.
- Up to 6 buttons on a card or monitor, 4 choices on a phone message, 12 status chips, rotation, automatic wall paging, 9 simultaneous wall feeds and preload-all on compatible streams.
- Dashboards and web pages on cards (`web.url`, `web.lovelace_path`), up to three at once where the TV has enough memory, the Show a dashboard blueprint and [pinned web pages](HOME_ASSISTANT.md#pinned-web-pages).
- Native Metrics cards (`metrics`) with up to 6 key/value rows and progress bars, plus the Live Metrics card blueprint.
- Up to 10 Quick Controls, a two-column grid, filled `quick_control` cards and panels with room titles, clocks, slide animations and idle timers. Seven more kinds of tile: vacuums, valves, timers, automations, humidifiers, water heaters and people. [Pictures and small graphs](QUICK_CONTROLS.md#pictures-and-graphs-pro) on tiles.
- 74 extra Pro Looks, including [40 sculpted designs](STYLES.md#sculpted-looks) and these 34 Looks (`terminal`, `daylight`, `spotlight`, `turntable`, `ember`, `editorial`, `chyron`, `ambient-glow`, `blueprint`, `swiss`, `terracotta`, `subtitle`, `vfd`, `quick-controls`, `pit-lane`, `pink-press`, `lunar-tide`, `mint-grid`, `northern-lights`, `marquee`, `prism`, `after-rain`, `golden-hour`, `ridgeline`, `soundcheck`, `atlas`, `orbit`, `weave`, `aurora-glass`, `tidal-glass`, `fluted-glass`, `glass-orchid`, `liquid-pearl`, `levitate`), [16 background effects and five button finishes](STYLES.md#background-light), [patterns and stripes](STYLES.md#patterns-and-stripes), [individual typography](STYLES.md#individual-typography) and visual effects (`blur`, `surface`, `frame_accent`, `edge_glow`).
- Up to 16 learned keys with Accessibility, in the Remote shortcut edition or the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on). A press, hold or double press can press a Quick Controls tile, run a Home Assistant or Herald action, or trigger an automation. [Buttons read over ADB](HOME_ASSISTANT.md#remote-buttons-over-adb) can do the same. Keep the classic shortcut alongside learned keys.
- Switch cameras using `herald.select_monitor_feed`, `POST /v1/monitors/{id}/select` or the [Follow motion blueprint](HOME_ASSISTANT.md#follow-motion). Re-import the blueprint after updating the integration to 0.7.8. Keep any explicit monitor ID, including `follow`. Existing monitors need TV app 0.7.5 or later. Automatic opening, optional restart recovery and motion-only closing require selected TVs with TV app 0.7.8 or later. From integration `0.15.0`, you can also move an open camera to another TV with `herald.move_camera` or a tile or remote key, and let [One reply across TVs ring Home Assistant phones too](CAMERAS.md#ring-your-phones-too) (re-import doorbell blueprints to get the new options).
- Open apps or deep links and control playback and volume with `herald.launch_app`, `herald.media_command` and `media_player`. Home and Back also need Accessibility, in Remote shortcut or the Herald Remote Keys add-on.
