# Herald for Home Assistant

Send a card to your TV, browse cameras with the remote, or speak an announcement on TVs and Cast speakers. [See Herald on screen](EXAMPLES.md) · [Copy an automation](../examples/home-assistant.md) · [Switch from TvOverlay, PiPup or nfandroidtv](MIGRATION.md)

### Install

Install Herald on both the TV and Home Assistant. Each TV box and the HA integration must run the same Herald version. This integration requires Home Assistant 2026.10 or newer.

1. [Install Herald on the TV and enable receiving](SETUP.md#sideload-the-tv-app).
2. **In Home Assistant**, choose the instructions for your version below. Install the integration version that matches the TV APK, then restart Home Assistant.
3. [Pair the box and send the first card](#add-a-box).

**HA 2026.11 and newer — Marketplace.** [Open Herald in your Marketplace](https://my.home-assistant.io/redirect/hacs_repository/?owner=iwinties&repository=herald&category=integration), or go to **Settings → Marketplace → Add from link**, enter `https://github.com/iwinties/herald`, and select **Add**. Connect GitHub if prompted. If asked for the type, select **Integration**. Open **Herald** and choose **Install**.

**HA 2026.10 — HACS.** In HACS, open the menu (⋮) → **Custom repositories**, enter the same repository URL, and choose **Integration**. Open **Herald** and select **Download**.

**Manual installation.** Copy the `custom_components/herald` folder from the matching release tag into `<config>/custom_components/`. The manifest should be at `<config>/custom_components/herald/manifest.json`. Restart Home Assistant.

[Upgrade instructions for existing installations](../CHANGELOG.md#057).

### Add a box

1. On the TV, open **Herald → Setup** and check that it shows a receiving address.
2. In **Settings → Devices & services**, select the discovered TV by name and address. For manual setup, choose **Add integration → Herald → Add a Herald box** and enter the host and port separately.
3. Wake the TV and continue. Compare the fingerprint on both screens, then enter the six-digit code. Home Assistant saves the pairing for future calls.

If the form says something other than Herald answered, another app such as PiPup holds the port. On the TV, open **Herald → Setup**, choose **Use port**, then enter that port. See the [migration guide](MIGRATION.md#moving-from-pipup) to move PiPup automations to Herald.

To try it, select **Developer tools → Actions** and send a message to the new TV notification entity.

```yaml
action: notify.send_message
target:
  entity_id: notify.example_tv
data:
  message: Dinner is ready
```

### Import or share a Studio design

Open [Design Studio](https://herald.tbrkr.co/editor.html?ref=ha_docs) or start from the [theme gallery](https://herald.tbrkr.co/themes.html). Copy the full design or an HT code, then go to **Settings → Devices & services → Herald** and choose **Configure → Import website design** for the paired TV. Review the Look or select each control’s entity locally. Confirm only after checking the target TV. A new panel replaces its previous panel.

Editing and previewing are free. Each Home Assistant installation includes two successful imports using Free settings and 24 hours to adjust each on the same TV. Pro on the TV adds custom gradients and unlimited imports. Use **Configure → Shared themes** with Pro for an unlisted code or opt into a public listing. See the [import and sharing guide](QUICK_CONTROLS.md#design-a-layout-in-your-browser).

### What the integration provides

When a TV's Herald app starts (an update, a reboot) or Home Assistant first reaches it, the integration fires a `herald_event` of type `receiver.started`; the app has forgotten its cards, monitors and HUD monitor, so an automation can set them up again.

Camera sources from `webrtc` cameras keep working when Home Assistant restarts: the integration saves which camera each TV token belongs to, and a monitor's feed reconnects on its own once Home Assistant is back.

Each paired TV has a notification entity, a remote-button event entity, sensors for screen state, sound, overlay permission, quiet time and recent cards or audio, live control entities (`switch.<tv>_clock`, `switch.<tv>_do_not_disturb`, `switch.<tv>_hud`, `select.<tv>_chip_visibility`, `select.<tv>_video_decoder` on TVs running 0.7.1+, `number.<tv>_screen_dim`), and an update entity (`update.<tv>_herald_app`) that shows when the TV app is older than the integration. On the remote-shortcut edition a diagnostic `binary_sensor.<tv>_remote_shortcut` is on while Android has the shortcut turned on and connected, and is unavailable while the shortcut is set to Off and no learned remote key is in use. If the shortcut or a learned key is set up but the shortcut stays off for 2 minutes while the TV is on, Home Assistant shows a **Remote shortcut is off** repair. Each learned remote key with a Home Assistant action also gets its own button event entity, named after the key.

By default `update.<tv>_herald_app` links the GitHub release and never installs. For sideloaded TVs with Network Debugging enabled, you can optionally enable one-click updates under **Configure → TV app updates (ADB)** on each paired TV entry (off by default):
- Home Assistant downloads the exact matching edition (`standard` or `remote_shortcut`, auto-detected from `/v1/status`) and its `.sha256` sidecar strictly from `github.com/iwinties/herald/releases`, verifies both the SHA-256 digest and Herald's pinned release signing certificate before pushing over LAN ADB (`pm install -r`), verifies the on-device installed checksum, preserves the `MonitorShortcut` Accessibility permission, and confirms the new version over pinned HTTPS.
- Leave **ADB private key path** blank to generate a dedicated key at `/config/.storage/herald_adbkey` (its MD5 fingerprint is displayed in the form for TV-side verification), or point it at an existing trusted key such as `/config/.storage/androidtv_adbkey` for zero re-prompting. Google Play builds (`edition: play`) never expose LAN ADB install.

With ADB updates on, **Restart Herald over ADB if it stops answering** (on by default) lets Home Assistant ask Herald to start again when a TV that was on has not answered for 2 minutes, at most every 15 minutes. Device diagnostics show the last attempt and its result. With the same options on, the **Remote shortcut is off** repair can turn the shortcut back on over ADB. If an ADB attempt fails while the TV is still on the network, Home Assistant shows a **Home Assistant cannot use ADB** repair. Its fix connects again, so the TV can ask **Allow USB debugging?**.

Open **Configure → HUD Quick Controls** on a paired TV entry to mirror Home Assistant entities (lights, switches, fans, thermostats, cameras, locks, covers, alarm panels, media players, numbers, selects, scenes, scripts, buttons, and read-only sensors) in exact list order inside the TV’s on-demand HUD — up to **3 entities Free** (`row`/`column`, `square`/`tile`/`icon`/`chip`/`compact`, `scrim`/floating dock), or up to **10 entities with [Herald Pro](https://herald.tbrkr.co/#pro)**:

- **Appearances & panels:** Free includes Control Center **square** or **tile** cards, an **icon** dock, or classic status **chips**. **Herald Pro** adds filled **Quick Controls** (`quick_control`) cards, 2-column **grid** layouts, custom **panel** docks (room title, live clock, edge-slide transition, idle auto-close), and 14 Pro Looks.
- **Camera-on-tap & custom actions:** Tapping a `camera` tile opens its live `viewport` monitor on that TV (`herald.show_monitor`), and per-entity YAML overrides (`quick_controls_overrides`) support custom `icon_on`/`icon_off`, `tap_service`/`tap_target`/`tap_label`, stepping sizes, and confirmation rules.
- **Labels, sliders & safety:** Edit short TV labels under **Configure → Quick Control labels**, rely on built-in double-press confirmation for locks, garage/gate covers, and code-free alarms, and (with **Herald Pro**) adjust brightness/fan/temp/volume/position/source with live sliders (**Hold OK** in a 2D `grid`).

For screenshots, remote cheat sheets, the full per-domain behavior table, and every override key, see [HUD Quick Controls](QUICK_CONTROLS.md).

The screen-state binary sensor exposes `chip_actions_v1`. When that attribute is true, the TV supports actionable chips, temporary reminder windows, and focus and tooltip styling. Automations can send a plain chip to a TV that still runs an older version. Similarly, Home Assistant checks the receiver's `style_v2` capability before sending the newer camera, card, chip or display options (`camera_header`, `live_badge`, `camera_buttons`, `wall_labels`, `media_fit`, `padding`, `image_position`, `max_lines`, `text_align`, `progress_bar`, `chip_size`/`chip_padding`/`chip_gap`, `clock_pill`, `clock_date`, `clock_seconds`, `chip_max_visible`, `chip_layout`, `hud_close_visibility: never`, `hud_on_card`) and returns a clear update prompt rather than a raw error if a TV is still on an older release.

If a TV that was on stops answering for 15 minutes, Home Assistant shows a repair. Its fix checks the TV again and says whether the TV is off the network or Herald is not running. With ADB restart on, it also asks Herald to start again. The repair clears when the TV answers.

Each paired TV also exposes a TV media player (`media_player.<tv>`), plus `sensor.<tv>_current_app` and `sensor.<tv>_now_playing` on the remote-shortcut edition:
- **Free TV state (remote-shortcut edition):** reports the active foreground app (`app_id`, `app_name`, `sensor.<tv>_current_app`), active media playback state, title/artist/album/duration/position (`sensor.<tv>_now_playing`), proxied JPEG artwork, and the installed TV app list (`source_list`). On the standard (`edition: standard`) and Google Play (`edition: play`) editions, Usage Access and Notification Access are omitted so `sensor.<tv>_current_app` and `sensor.<tv>_now_playing` are not added while `media_player.<tv>`, `source_list`, Pro app launch, and `AudioManager` controls remain available. Some streaming apps omit media metadata or artwork (for example under DRM) or ignore transport controls during previews or custom players.
- **Herald Pro TV control (all editions):** enables `media_player.<tv>` playback controls, app source selection (`select_source`), deep links (`play_media`), and the `herald.launch_app` and `herald.media_command` actions. Without Herald Pro, state and artwork stay free while control calls refuse with a Herald Pro message.
- **Volume and mute toggle (off by default):** on TVs where the remote controls TV volume directly over IR and HDMI-CEC volume control is off, Android ignores app volume requests even when reporting `volume_fixed: false`. To avoid dead volume buttons, `media_player.<tv>` omits volume and mute controls by default. If volume commands from Home Assistant actually change your TV's volume, turn on **Configure -> TV control -> Volume and mute from Home Assistant** for that TV (`herald.media_command` always keeps `volume_up`, `volume_down`, and `mute` for explicit calls).
- **Permissions and opt-in ADB repairs:** on TVs running the remote-shortcut edition with **Configure -> TV app updates (ADB)** enabled, Home Assistant offers fixable repairs (`usage_stats_missing` and `media_listener_missing`) to grant foreground-app and now-playing access over LAN ADB. Without ADB updates enabled, those repairs are not raised; you can grant them manually in TV Settings or with `adb shell appops set co.tbrkr.herald GET_USAGE_STATS allow` and `adb shell cmd notification allow_listener co.tbrkr.herald/co.tbrkr.herald.TvStateNotificationListener`.

### Actions

| I want to… | Use |
|---|---|
| Show a notification, picture, video, or (Pro) metrics / Lovelace web widget | `herald.show_card` (supports `audio_focus`, `look`, plus **Herald Pro** `metrics` and `web` / `lovelace_path` — TV WebViews are unauthenticated so HA dashboards need trusted-network login bypass) · [Doorbell automation](../examples/home-assistant.md#show-the-porch-camera-when-the-doorbell-rings) · [Herald Pro](https://herald.tbrkr.co/#pro) |
| Keep one or more cameras on screen | `herald.show_monitor` and `herald.focus_monitor` · [Monitor controls](#camera-monitors) |
| Switch a monitor to another camera (Pro) | `herald.select_monitor_feed` with the monitor's ID and the feed's position, starting at 0 · [Follow motion blueprint](#blueprints) · [Herald Pro](https://herald.tbrkr.co/#pro) |
| Clear a card or monitor | `herald.clear_card` with its ID. You can also clear a category or all cards. |
| Acknowledge a reminder or mirror a countdown timer | `herald.set_chip` with `button`, `countdown_until`, or `timer_entity` (mirrors an HA `timer.*` entity automatically) · [Actionable reminder](../examples/home-assistant.md#acknowledge-a-reminder-in-the-hud) |
| Show a status until it changes | `herald.set_chip` and `herald.clear_chip` · [Garage door example](../examples/home-assistant.md#keep-a-garage-status-chip-visible-until-the-door-closes) |
| Open or close the TV status overlay | `herald.set_hud` · [On-demand clock and cameras](../examples/home-assistant.md#open-the-tv-status-overlay) |
| Show a clock, adjust night hours, or tint the program | `herald.set_display` · [Clock and chip example](../examples/home-assistant.md#put-a-clock-beside-a-status-chip) |
| Speak text or play a recording | `herald.announce` · [Dinner button](../examples/home-assistant.md#call-everyone-to-dinner-from-a-dashboard) · [Voice note](../examples/home-assistant.md#play-a-recorded-voice-note) |
| Play a sound or stop box audio | `herald.play_sound` or `herald.stop` |
| Reuse a card style | `herald.save_look` and `herald.delete_look` · [Looks and buttons](STYLES.md#named-looks) |
| Restore a TV’s settings | `herald.restore_settings`. Choose one of the last three saved snapshots. |
| Launch a TV app or open a deep link (Pro) | `herald.launch_app` with `package`, `uri`, or both (requires Herald Pro) |
| Send a TV media, volume, or navigation command (Pro) | `herald.media_command` with `command` (`play`, `pause`, `play_pause`, `stop`, `next`, `previous`, `volume_up`, `volume_down`, `mute`, `home`, `back`) and optional `package` (requires Herald Pro; `home`/`back` require the remote-shortcut edition) |

**Choose a target.** Use the TV’s Herald notify entity or device. For audio, select Cast speakers in `speakers`. With no targets, visual actions go to every paired TV. Announcements, sounds and explicitly spoken cards go to every paired TV and configured speaker.

[Speech timing, retries, delivery results and other action options](HA_ACTIONS.md)

### Direct URL headers, animated GIFs, and remote focus ring

- **Custom request headers:** Pass an optional `headers` map (such as `Authorization: Bearer ...` or `X-API-Key: ...`) on direct `image.url`, `video.mjpeg`, `video.snapshot`, `video.preview.url`, and `herald.show_monitor` `mjpeg`/`snapshot` stream objects. Home Assistant `camera` entities continue to use signed proxy URLs automatically with no headers needed. Header values are never logged or included in diagnostics. Needs TV app 0.7.5 or newer.
- **Animated GIFs:** Multi-frame GIFs sent with `herald.show_card` via `url`, `path`, `media`, `key`, or `data` animate automatically on Android 9+ TVs (up to 120 frames and 1920x1080 canvas, under the existing 2 MiB upload/fetch and 1 MiB inline base64 limits) and pause while hidden. Android 8 TVs show the first frame as a still.
- **Remote focus ring:** Set `style.focus_ring` to `normal` (default), `strong`, or `large` in `herald.show_card`, `herald.show_monitor`, `herald.save_look`, or `herald.set_chip` for a thicker double-contrast focus outline and subtle lift on card and chip buttons. Needs TV app 0.7.5 or newer.

### WebRTC cameras

Cameras without a stream source, such as Home Assistant's Ring cameras, play over WebRTC. Home Assistant brokers the session through the paired TV API, so the TV needs no route to Home Assistant, but it does need internet access for cloud cameras. `transport` on a card's `video` or a monitor source chooses the path: `auto` (default) tries a direct TV-reachable stream first, then Home Assistant WebRTC, and on short-lived cards (`herald.show_card`) also falls back to Home Assistant HLS or native MJPEG (on TVs running 0.7.1+, covering MJPEG cameras like ESPHome/ESP32-CAM without auto-polling still-only cameras); `stream` requires a direct stream source, `webrtc` requires WebRTC. On `herald.show_card`, you can also choose `hls` (Home Assistant HLS), `mjpeg` (Home Assistant's signed MJPEG proxy, zero video decoder), or `snapshot` (1 fps stills); signed proxy URLs are valid for the card's duration or `sticky_cap` (at least 15 minutes, up to 24 hours). Home Assistant's HLS and signed proxy URLs expire on idle or HA restart, so uncapped sticky cards (`duration: 0` with `sticky_cap: 0`) and `herald.show_monitor` disallow them and use direct streams, brokered WebRTC, or direct LAN `mjpeg:` / `snapshot:` / `whep:` / `url:` sources instead. `auto` relays through WebRTC (or HLS/MJPEG on cards) if the stream address uses a scheme the TV cannot play, or names `localhost`, a loopback IP, an address on Home Assistant's app network (172.30.32.0/23) or a name without a dot, such as `ccab4aaf-frigate` from the Frigate app. Those names usually resolve only inside Home Assistant; set `transport: stream` for a camera whose name your TV can resolve. A camera that offers both may play faster over WebRTC.

### rtsps cameras

TVs running Herald 0.6.2 or later play `rtsps` streams, such as UniFi Protect's, directly, with the video inside the TLS connection. Older TV apps cannot, so `auto` relays `rtsps` cameras to them over WebRTC, and a monitor plays `rtsps` directly only when every TV it is sent to can.

The TV checks the camera's certificate as strictly as Home Assistant does. If the camera's Home Assistant stream settings verify TLS (`verify_ssl`), the TV requires a certificate that your TV trusts and that names the camera's host. Otherwise, as with UniFi Protect's self-signed certificate, Home Assistant reads the certificate the camera presents and the TV accepts exactly that one. For an `rtsps` URL you type into a card or monitor, the TV checks the certificate unless you add `verify_ssl: false`:

```yaml
action: herald.show_monitor
data:
  streams:
    - url: rtsps://192.0.2.10:7441/abcdef
      verify_ssl: false
```

A card, announcement card or monitor that shows a camera, live or as a still `image`, needs read access to that camera for the user who runs the action.

#### If a camera does not play

Open the camera in Home Assistant first. If it does not play live there, Herald cannot play it either; fix it in the camera's integration. A Frigate camera needs a go2rtc stream named like the camera or listed in its `live.streams` (putting a lighter sub-stream first in `live.streams` also makes Home Assistant relay the lighter stream when WebRTC is used); when Frigate's **Use Frigate-native WebRTC support** option is enabled and its go2rtc stream uses a different name than the camera, Frigate's native WebRTC handler can fail with 404—Herald automatically falls back to Home Assistant's built-in WebRTC provider (`go2rtc`) when available, or you can disable **Use Frigate-native WebRTC support**, add a go2rtc alias matching the camera name, or set Frigate's **RTSP URL template** to a LAN address (which also avoids WebRTC's H.265 limitation below).

If the same camera fails to play on Herald TVs 3 times in a row, Home Assistant shows a repair named after the camera with the reason the TV gave and what usually fixes it. It clears the next time the camera plays.

If it plays in Home Assistant but not on the TV, the TV cannot reach or play its stream address. The TV's caption says why:

| Caption | Usual cause |
|---|---|
| Can't find *host* | The address names a host only Home Assistant can look up |
| Can't connect to *host:port* | Another network or firewall, or the port is not published |
| No answer from *host* | The camera or network is not answering |
| Login refused | The address needs a user name and password |
| Stream not found | The path names no stream, such as a go2rtc stream with another name |
| Unsupported video format, Can't decode this video | The TV cannot decode the codec or resolution; try a substream |
| Stream is missing its video setup | The stream leaves out its H.264 or H.265 setup and the camera never sends it in the video; see the go2rtc tip below |
| No picture from the camera | Connected, but no video arrived in time |
| WebRTC connection failed, Home Assistant could not open the camera | The relay through Home Assistant failed; check Home Assistant's log |
| Camera certificate not trusted | An `rtsps` camera's certificate is self-signed or names another host, or changed after Home Assistant read it; see [rtsps cameras](#rtsps-cameras) |
| Secure connection failed | The `rtsps` address answers without TLS; try `rtsp` or the camera's TLS port |

For an address the TV cannot reach, set `transport: webrtc` (or `hls`/`mjpeg` on `herald.show_card`) on that camera so Home Assistant relays it. Over WebRTC an H.265 camera may not play; use its H.264 stream.

Additional TV and camera tips:
- **TV hardware decoder conflicts (Live TV / Netflix / Sony / MediaTek / Amlogic):** Herald automatically retries muted if audio fails and falls back to software decoding if the hardware decoder errors or stalls (`auto` and `hardware` both try hardware first). On TVs where Live TV or another app always holds the hardware decoder, set `select.<tv>_video_decoder` (or TV Settings → Display → More options → Video decoder) to **Software** to skip the hardware wait, or use a direct `mjpeg:` / `snapshot:` stream (or `transport: mjpeg` / `snapshot` on `show_card`) which uses no video decoder at all.
- **WebRTC stuck on snapshot on some Android TV boxes (small UDP `rmem_max`):** WebRTC sends each keyframe as a rapid burst of UDP packets. Boxes with a small default kernel UDP receive buffer can drop large high-bitrate keyframes and stay on the poster. Lower the camera's stream bitrate or resolution (or put a lighter sub-stream first in `live.streams`) so keyframes fit comfortably in the TV's receive buffer.
- **Slow WHEP startup on LAN-only go2rtc:** go2rtc waits for STUN gathering before answering WHEP; on LAN-only setups, setting `webrtc: { ice_servers: [] }` in go2rtc removes external STUN waits.
- **Streams that leave out their video setup (some Reolink NVR substreams, some go2rtc streams):** Some RTSP streams describe H.264 or H.265 video without its setup (`sprop-parameter-sets`). Herald reads the setup from the video itself and plays the stream. On a card it waits up to 10 seconds for the camera's next keyframe, and that wait does not count toward the card's `timeout`. Herald remembers the setup until the TV app restarts or the stream fails to play, so later views start sooner. Device diagnostics show how it went as `rtsp_setup` under `last_camera`. For a camera that never sends it, add a go2rtc stream that copies the video through ffmpeg, such as `front_fixed: ffmpeg:front#video=copy` (in Frigate, under `go2rtc` `streams`), and point the card at it. Frigate releases that bundle go2rtc older than 1.10.0 can send a broken H.264 setup; the same copy stream avoids it.
- **Incomplete AAC audio:** A stream whose AAC audio track has an incomplete description plays without audio instead of failing.
- **Backup view:** When `herald.show_card` shows a camera entity on a timed card and its direct stream fails before the first frame, the TV switches once to Home Assistant's MJPEG stream of that camera and shows **Backup view** in a corner of the picture. For a camera without its own MJPEG stream this is a still picture about twice a second. Sticky cards with no time limit, monitors and an explicit `transport` do not use it. Needs TV app 0.7.3 or newer.
- **Frigate audio:** A muted card no longer asks Frigate's own WebRTC for the camera's audio.

#### Diagnose a slow or uneven camera

A wall's first `playing` receipt means a cell has shown video. Other cells may still be connecting or retrying. For ordinary alerts use the existing card events and Home Assistant device diagnostics. For a per-cell investigation, use a generated source with continuous numbered motion.

On an authorized receiver with local ADB access, save the current `log.tag.HeraldCameraPerf` property, set it to `DEBUG` before opening the fixture, and filter logcat to that tag. The receiver selects sampling when a camera presentation opens. Close the fixture and restore the previous property afterward. Start with one stream and repeat with the same source, codec, dimensions and rate on a wall.

```sh
adb shell getprop log.tag.HeraldCameraPerf
adb shell setprop log.tag.HeraldCameraPerf DEBUG
adb logcat -v brief -s HeraldCameraPerf:D
# If the saved value was empty, restore it after closing the fixture.
adb shell "setprop log.tag.HeraldCameraPerf ''"
```

For the HA side, use the `logger.set_level` action with `custom_components.herald.camera_performance: debug` for the test. Restore that logger's prior level afterward (`notset` restores inheritance when it was previously unset). Keep the setting limited to this child logger. The receiver and HA switches work independently.

Read one page/slot and attempt at a time. Look for offer dispatch and answer, then changes in video packets, complete frames received, decoded frames and presented frames. A first-observed packet or decode is bounded by the sample interval. Browser origin 1 uses video-frame callback metadata; 2 is a playback-quality estimate. Media3 origin 3 counts frame releases. Origin 0 and null counters mean unavailable. A callback gap can include missed callbacks; these measures end before physical display scanout. Compare the last successful tile with the first, and retain any timeout in the attempt count. For brokered WebRTC, the short-lived join digest and attempt number match receiver and HA rows. Compare elapsed durations on each host's own monotonic clock.

If only the wall has poor pacing, reduce `max` to show fewer cells per page and compare again. An explicitly configured lower-resolution camera source can reduce the bytes and pixels the TV must handle. Changing the size of the card affects display geometry. The practical number of simultaneous streams depends on actual encoded dimensions, codec, frame rate and other work on the TV.

### Camera monitors

`herald.show_monitor` takes `mode` (`single`, `rotate` or `wall`), `interval` (5–600 seconds), `max` (wall cameras per screen, 1–9) and `start` (`minimized` or `expanded`). `buttons` replaces Expand and Dismiss with your own (keep one Dismiss); a press of an event button arrives as a `herald_event` of type `card.button` with the monitor's `mode`, and on the TV's `event.<name>_button` entity with `card`, `button`, `mode` and `stream_index` attributes; the monitor stays open. Use `style.camera_header` (`bar`, `overlay`, `brief`, `none`), `style.live_badge` (`show`, `dot`, `dot_live`, `hide`), `style.live_badge_color`, `style.wall_labels` (`show`, `top`, `hide`), `style.media_fit` (`fit`, `crop`), `style.padding` (`compact`, `normal`, `roomy`) and `style.camera_buttons` (`always`, `on_focus`) — in a Look, category or per-call `style` — for minimal or frameless corner feeds. [Cycle a monitor's layout from the TV](../examples/home-assistant.md#cycle-a-monitor-between-single-rotating-and-wall)

```yaml
action: herald.show_monitor
data:
  id: outside
  mode: wall
  max: 4
  start: expanded
  streams: [camera.driveway, camera.front_door, camera.yard]
```


Choose **Herald: Show camera monitor**, select the TV, and add cameras in **Streams** or direct stream URLs in **Stream URLs** (or both, up to 16 total). By default the monitor stays until dismissed or cleared. Each camera needs a playable stream URL the TV can reach or WebRTC support, in a single feed or a wall. To choose the path for one camera, list it in YAML as `{camera: camera.driveway, transport: webrtc}`. Reopen the monitor to refresh an expired URL. Plain URLs in `streams` still work for existing YAML, though the visual editor marks them as unknown entities—use `urls` (**Stream URLs**) to avoid that warning.

A wall with more cameras than `max` shows a page at a time: Left and Right turn the page, and `interval` turns it on a timer. Add `preview_camera` to a source for a timestamped snapshot while it connects. After a page has been on screen, cells that play a stream URL show their last frames until the live pictures return; WebRTC and WHEP cells show their snapshot only while it is recent. [Page through more cameras](../examples/home-assistant.md#page-through-more-cameras-than-fit)

Cameras the calling user cannot read are refused, for cards, announcement cards and monitors alike.

| Remote | Result |
|---|---|
| Left / Right | Switch camera. The picture and title slide inside a steady frame. |
| Down / Up | Move to Expand and Dismiss, or back to browsing. |
| Back | Minimize fullscreen. From the corner, return to the program. Independent feeds stay visible. With HUD feeds hide. |
| Focus camera monitor (HA action) | Return to the same camera. Supply a monitor ID to choose one, or omit it for the last-used visible monitor. |

Both editions support `herald.focus_monitor` and `herald.set_hud` without Accessibility permission. In **Herald with remote shortcut**, you can also enable **Hold Back** to return to a parked monitor on a supported TV. [Physical shortcut settings](SETUP.md#focus-a-camera-monitor-with-the-remote)

For a monitor you can hide and recall, select **Visibility → With HUD**. Use **TV status overlay → Open**, or assign **HUD** to the optional physical shortcut in the remote-shortcut edition. Back hides the corner monitor and disconnects its cameras. Opening restores the same feed. **Dismiss monitor** removes the monitor. A receiver restart also clears it.

**Preload streams** defaults to **On demand**. **Next camera** warms one feed in the direction you’re browsing. **All cameras** tries to open every feed on each selected TV. Parking keeps those connections open, which can use bandwidth and camera battery. Dismissing the monitor or putting the receiver to sleep releases them.

[Watch the camera switch](images/field-monitor.mp4) · [Show, focus and clear a monitor](../examples/home-assistant.md#browse-cameras-on-the-tv)

### Configure Cast speakers

Add **Herald settings** once under **Settings → Devices & services → Add integration → Herald**. Open **Configure → Cast speakers**, choose the players and set announcement volume and night hours. Set an **internal Home Assistant URL** under **Settings → System → Network** that your speakers can reach.

A busy speaker skips ordinary announcements. The night policy can allow all, urgent only, or none. Herald temporarily changes the speaker volume for playback, then restores it when available. To use the same voice across TVs and speakers, [choose a default voice](VOICE.md).

### Motion and tickers

Select **On Air** and leave the title blank for a full-width scrolling message. In **Style**, choose how cards enter, leave or change camera. [Ticker recipe](../examples/home-assistant.md#run-a-full-width-ticker-along-the-bottom) · [Motion settings](STYLES.md#card-motion-and-the-on-air-ticker)

### Events

Use the TV’s **Button** event entity to act on a remote reply or dismissal. Match the card ID and button ID so another reminder cannot trigger the automation. [Mark laundry collected](../examples/home-assistant.md#mark-a-reminder-done-from-the-tv-remote)

To handle a **chip** press, listen for `herald_event` with `type: chip.button`. It carries the chip `id`, chosen `button`, optional `occurrence`, and the originating `device_id` and `entry_id`. The Button entity is for card replies and dismissals. Home Assistant drops presses older than 30 seconds. [Acknowledge a reminder in the HUD](../examples/home-assistant.md#acknowledge-a-reminder-in-the-hud)

**Remote keys** (Herald Pro, remote-shortcut edition). A learned remote key whose Press, Hold or Double press is set to Home Assistant appears as an event entity with device class `button`. Its event types are `single_press`, `multi_press` (with `multi_press_count: 2`), `long_press_start` and `long_press_end`, limited to the gestures you set. Use a State trigger on the entity with a condition on its `event_type` attribute. Home Assistant versions that have the newer Button pressed and Button held triggers can use those too. Presses older than 30 seconds are dropped.

```yaml
triggers:
  - trigger: state
    entity_id: event.tv_red
conditions:
  - condition: state
    entity_id: event.tv_red
    attribute: event_type
    state: long_press_start
```

Learn and change keys on the TV under **Display → More options → Remote keys**, or in Home Assistant under **Configure → Remote keys** on the TV entry. Adding a key there asks the TV to wait 20 seconds for the button.

### Blueprints

Ready-to-import blueprints live under `blueprints/automation/herald/` and `blueprints/script/herald/`. Select a button to import one into your Home Assistant, then create an automation or script from it.

- **[`doorbell_camera_pip.yaml`](../blueprints/automation/herald/doorbell_camera_pip.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fdoorbell_camera_pip.yaml)  
  Opens a live Cinema PiP (`viewport`) camera when a doorbell rings or motion starts, with an optional TV chime and audio focus (`none`, `duck` or `pause`), and closes it after the sensor clears. Set **Longest time on screen** to 0 to keep the camera up for as long as the motion lasts. Optional answer mode: pause what's playing for as long as the camera is up, play the doorbell's own audio, and add up to two quick replies that a speaker at the door says when you pick one on the TV. Replies need both a reply speaker and a text-to-speech entity. Pausing for the whole visit needs TV app 0.7.5 or newer.
- **[`doorbell_camera_wall.yaml`](../blueprints/automation/herald/doorbell_camera_wall.yaml)** [Import in Home Assistant](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fdoorbell_camera_wall.yaml)
  Show two to four different live cameras together when a binary sensor turns on. Each
  trigger refreshes the same wall. The TV closes it after 20 seconds by default (3–300).
  Expand can extend the viewing time. Optional chime and playback pause are off by default.
  This uses one wall with a common timer. Start with two low-resolution streams on slower TVs.
- **[`frigate_camera.yaml`](../blueprints/script/herald/frigate_camera.yaml)** [Import in Home Assistant](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fscript%2Fherald%2Ffrigate_camera.yaml)
  Add a live TV feed to an existing Frigate alert. Pick a fixed HA camera, title, duration
  and target TV. See [Frigate setup](#frigate-alerts-on-tv). For either recipe, leaving the
  target empty sends to all paired TVs.

- **[`monitor_follow_motion.yaml`](../blueprints/automation/herald/monitor_follow_motion.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fmonitor_follow_motion.yaml)  
  **Herald Pro.** Switches a camera monitor to the camera that sees motion, then back to a home camera once every sensor has been clear for a while. List the motion sensors in the same order as the monitor's cameras, and show the monitor first with `herald.show_monitor` and the same ID. Needs TV app 0.7.5 or newer.
- **[`phone_notification_mirror.yaml`](../blueprints/automation/herald/phone_notification_mirror.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fphone_notification_mirror.yaml)  
  Mirrors selected Android Companion App notifications (from a phone notification sensor) onto the TV, with a package allowlist, a Free or Pro Look and title/body formatting.
- **[`now_playing_toast.yaml`](../blueprints/automation/herald/now_playing_toast.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fnow_playing_toast.yaml)  
  Shows a Now Playing toast with album art when the track changes. It defaults to the Free `glass` Look; `turntable` and other Pro Looks are selectable.
- **[`live_timer_chip.yaml`](../blueprints/automation/herald/live_timer_chip.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Flive_timer_chip.yaml)  
  Mirrors any `timer.*` entity as a live countdown chip and clears it when the timer is idle or finished. (`herald.set_chip` with `timer_entity` samples the timer once; this blueprint adds the state-change trigger.)
- **[`live_metrics_card.yaml`](../blueprints/automation/herald/live_metrics_card.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Flive_metrics_card.yaml)  
  **Herald Pro.** Shows up to six sensors as a native Metrics card while a helper, switch or binary sensor is on, such as a running washer, solar and battery, or a 3D print. Values refresh in place, sensors measured in % get a progress bar, and the card clears when the entity turns off.
- **[`show_dashboard.yaml`](../blueprints/script/herald/show_dashboard.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fscript%2Fherald%2Fshow_dashboard.yaml)  
  **Herald Pro** script. Floats a Home Assistant dashboard view over whatever is playing. Add the script to [Quick Controls](QUICK_CONTROLS.md) to open it from the TV remote, or run it from an automation. The TV loads the dashboard without signing in, so let the TV's address in through Home Assistant's [`trusted_networks`](https://www.home-assistant.io/docs/authentication/providers/#trusted-networks) provider with `allow_bypass_login`.

### Frigate alerts on TV

Create a script from **Herald: Frigate alert on TV** for one camera. Select a specific TV
for your first test. Run the script manually while watching a video. Confirm the correct
camera opens and closes before connecting it to an automation.

In [SgtBatten's Frigate notification blueprint](https://github.com/SgtBatten/HA_blueprints/blob/main/Frigate_Camera_Notifications/Stable.yaml),
add **Script: Turn on** under **Custom Action (Auto Trigger)**. Select the script you created.
Keep the normal phone notification target, zone and object filters. Leave the loop action
alone unless repeated updates should renew the card. An equivalent HA action is

```yaml
- action: script.turn_on
  target:
    entity_id: script.herald_front_door
```

Use the actual script entity ID from your installation. For a multi-camera automation, branch
on the originating camera or use a separate automation per camera. The script displays its
configured live feed. It does not infer the camera from a payload or play a recorded clip.
Using `script.turn_on` lets the existing notification automation continue independently.
Remove that action to disconnect the TV alert.

### Sharing diagnostics

In **Settings → Devices & services → Herald**, download diagnostics from the affected TV entry. For speaker or voice issues, use the **Herald settings** entry. A slow camera’s report includes preparation, preview and first-frame timing when available. The audio summary shows which targets accepted, skipped or failed.

If a TV changes address, open its repair prompt. If it asks to pair again, compare the fingerprint on the TV before entering a fresh code. Review diagnostics and the filename before sharing. Crop local addresses and identifiers from TV screenshots. [Privacy](PRIVACY.md)
