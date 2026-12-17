# Herald for Home Assistant

Send a card to your TV, browse cameras with the remote or play an announcement on TVs and Cast speakers. [See Herald on screen](EXAMPLES.md) · [Copy an automation](../examples/home-assistant.md) · [Switch from TvOverlay, PiPup or nfandroidtv](MIGRATION.md)

### Install

You’ll need Home Assistant 2026.10 or later. Use the same Herald version on each TV and in Home Assistant.

1. [Install the TV app and start receiving](SETUP.md#sideload-the-tv-app).
2. Install the integration using one of the methods below. If this is an update, follow [Updating Herald](SETUP.md#updating-herald).
3. [Pair your TV and send a card](#add-a-box).

**Home Assistant 2026.11 and later.** Open [Herald in Marketplace](https://my.home-assistant.io/redirect/hacs_repository/?owner=iwinties&repository=herald&category=integration) or go to **Settings → Marketplace**, search for **Herald** and select **Install**. Continue into setup. If Home Assistant asks for a restart, do that first. [About Marketplace](https://www.home-assistant.io/integrations/marketplace/)

**Home Assistant 2026.10.** Open **HACS**, search for **Herald**, select **Download** and restart Home Assistant.

**If search comes up empty**, try adding `https://github.com/iwinties/herald` under **Add from link** in Marketplace or **⋮ → Custom repositories** in HACS. Choose **Integration** if prompted. Marketplace may ask you to connect GitHub for a custom repository.

**Manual installation.** Copy `custom_components/herald` from the matching release tag into `<config>/custom_components/`. Check for `<config>/custom_components/herald/manifest.json` before restarting.

[Upgrade instructions for 0.9.1](../CHANGELOG.md#091).

<a id="add-a-box"></a>

### Add a TV

1. Open **Herald → Setup** on the TV. Look for its receiving address.
2. In **Settings → Devices & services**, find the TV by name and address. To add it manually, choose **Add integration → Herald → Add a TV**. Enter the host and port separately.
3. Wake the TV and continue. Check that both screens show the same fingerprint before you enter the six-digit code. Home Assistant saves the pairing.

If another app answers, it may be using the same port. On your TV, open **Herald → Setup → Use port**. Enter the new port in Home Assistant. [Move PiPup automations to Herald](MIGRATION.md#moving-from-pipup)

To try it, open **Developer tools → Actions** and send a message to your new TV notification entity.

```yaml
action: notify.send_message
target:
  entity_id: notify.example_tv
data:
  message: Dinner is ready
```

### Find a setting

In **Settings → Devices & services → Herald**, choose **Configure** beside the TV you want. The name at the top tells you which TV you’re changing.

| What you want to do | Choose |
|---|---|
| Check permissions or try a live feed | **Test connection** or **Test a camera** |
| Build the on-screen panel or rename a control | **Quick Controls** or **Quick Controls labels** once you’ve added controls |
| Copy an action or bring in a Look or panel | **Design Studio** |
| Set up remote buttons, volume or app updates | **TV settings**. Available options depend on the TV app and edition. |
| Check the household license | **Herald Pro** |

For Cast speakers and the default voice, open the separate [Herald settings entry](#configure-cast-speakers).

### TV recipes

In **Configure → Design Studio**, choose [TV recipes](https://herald.tbrkr.co/recipes.html). Try a remote key, pair two sensors with two cameras, change a status chip after a delay or [answer from two rooms](STUDIO_RECIPES.md#reply). Enter your entities in the browser. The [setup guide](STUDIO_RECIPES.md) explains which code goes into an automation, a dashboard card or Developer tools. Copying YAML is free and keeps your included import available.

### Camera monitor

Select **Configure → Design Studio → Camera monitor**. Check the notification entity and the age of the last monitor report. Choose **Test connection** for another reading, or **Build monitor YAML** for two cameras on this TV. Add both sensors for optional Follow motion on Pro. [See the steps and motion modes](STUDIO_RECIPES.md#motion).

### Starter YAML

1. On the paired TV entry, choose **Configure → Design Studio → Starter YAML**. You’ll see an eight-second laundry card with this TV’s notification entity already filled in.
2. For a camera instead, select one and choose **Continue**. Give each toggle its own card ID. Run it once to show a muted camera for up to 30 seconds. Run it again while open to close it.
3. Copy the action into **Developer tools → Actions → YAML mode**. Check the TV, then choose **Perform action**.

Opening the example leaves the TV alone. It uses no imports and keeps your entity names in Home Assistant. If the TV’s notification entity is missing or disabled, enable it and reopen Starter YAML. Keep the target in the example. Removing it can send the card to every TV.

To add buttons, [build an action in Studio](CAMERAS.md#generate-the-yaml). For triggers and replies, [copy a complete automation](../examples/automations.md).

### Test the TV connection

In **Settings → Devices & services → Herald**, select the TV and choose **Configure → Test connection**. Home Assistant reads the TV’s status over the paired connection. You’ll see the response time or a troubleshooting tip. A successful check shows the app and integration versions, edition, permissions and last successful camera test since the integration started. The test sends no notification, opens no camera and skips ADB recovery.

From 0.8.0, check **Android screen** and **Last connection issue**. Herald shows the time since wake or sleep if it saw the change. A streaming box can be awake while the TV panel is off. If the test fails, the last screen report is historical and can be missing.

For a problem after sleep, try once with the TV awake and again with Herald open. Note which step restores contact. A successful check confirms the connection at that moment. It can’t tell you whether a monitor is open. After a connection loss, Follow motion checks status before changing feeds. A temporary read failure can trigger one retry, with three seconds per attempt. Herald never repeats a button action or feed switch as part of that check.

### Test a camera on one TV

In **Settings → Devices & services → Herald**, choose **Configure → Test a camera** on the paired TV. Check the TV name, choose a camera you can view and start with **Automatic**. Optionally choose a camera with a recent timestamped still. Select **Start camera test**. Herald requests a muted, 12-second camera card. Closing the dialog stops the test. A card already on screen can stay until its timer ends.

Compare **Automatic** with a direct stream, software decoding for a direct stream, WebRTC or MJPEG through Home Assistant. The TV must be able to reach the source for direct playback. Test the same camera on the same TV while your usual app is playing.

The result separates Home Assistant preparation time from the TV’s time to display a still or its first video frame. It also reports the playback path, any backup attempt and the previous successful test. A still by itself does not confirm live playback. If the TV reports no outcome, the result is unknown.

Check that the camera plays in Home Assistant, the TV is awake and Herald can show overlays. Try the test while watching your usual app. It may already be using a video decoder. The test leaves settings unchanged and omits camera names, stream addresses and credentials from the summary.

### Build an action in Studio

[Open the front door example](https://herald.tbrkr.co/editor.html?mode=yaml&ref=ha_docs). Enter one TV’s Herald notify entity and your camera. Choose **View YAML**. Save **Button automation** as a new automation, then run **Show on TV** in **Developer tools → Actions**. With the default settings, pressing **Coming** creates a notification in Home Assistant. **Clear from TV** removes the example.

[Step-by-step guide](CAMERAS.md#generate-the-yaml) · [More examples](EXAMPLES.md#try-herald-078). Previewing and copying YAML use no design imports. The TV checks Pro features. Use the import steps below to save a reusable Look or Quick Controls panel.

### Adjust text on its own

In **Show card**, **Show monitor** or **Save Look**, open **Style** and choose the font, weight or size for the text you want to change. For example, `style: {title_text_scale: 115, button_font_weight: medium}` makes just the heading larger and gives the buttons a medium weight. **Set chip** accepts the three chip settings. **Save Look** can store all four roles.

[Try individual typography](STYLES.md#individual-typography) without a license in Studio. The receiving TV needs Pro for custom values. Update both parts to 0.8.0 or later, or choose **Use Free settings** in Studio. Copying the YAML uses no import.

### Try a light effect

[Preview Marquee](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.marquee) to see lights travel around a card. Choose **Colors & frame → Background light → Speed → Still** to stop movement. Under **Buttons**, compare five Pro finishes with and without focus. Switch to **HA YAML** to copy the action or [try a quiet reminder](EXAMPLES.md#try-moving-light-and-buttons). Use a Pro TV and update Herald on both ends to 0.8.0 or later.

[Try Aurora Glass](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.aurora-glass) for light that moves over the TV picture. Choose **Change colors** for a complete palette or set **Main color** and **Highlight color** in **Background light**. Compare Daylight and Night under **Preview lighting** before you copy the YAML. The TV uses the colors you picked. The preview scene stays in Studio.

To start from a preset in HA, set **Look** to `aurora-glass`. For a Look you saved, type its exact name or ID. HA checks the name on each selected TV. If two Looks share that name, enter the ID. Its background effect uses `aurora_glass` with an underscore. [See the complete list](STYLES.md#named-looks)

For a full-card design, choose **Glass Orchid**. In the card style set **Effect X** and **Effect Y** to 50, **Effect size** to 360% and **Effect strength** to 40%. Only the artwork moves. Use -1 for either axis to restore its original position. [See all five glass Looks](STYLES.md#glass-looks) or [copy the YAML](EXAMPLES.md#move-the-artwork).

### Try a pattern or stripe

In [Design Studio](https://herald.tbrkr.co/editor.html?ref=ha_docs), select **Pit Lane**, **Pink Press**, **Lunar Tide** or **Mint Grid**. Choose **Compare with Free** to see which details need Pro. To try one on a card, set **Look** to `mint-grid` or add `style: {pattern: grid, stripe: right}`. The [examples](EXAMPLES.md#try-the-new-looks) use a card and a status chip.

You can also [draw a tile or use a picture](STYLES.md#draw-or-import-a-pattern) in Studio. Choose **Pattern layout → Single** to show one motif. **Pattern X** and **Pattern Y** move its center. **Pattern size** changes the size from 40% to 600%. Copy the HA YAML or import the design. The TV uses the tile in the code and needs no picture URL.

Update the integration and TV to 0.8.0 or later to use the new Looks and [pattern settings](STYLES.md#patterns-and-stripes). If Home Assistant asks you to update, you can also choose **Use Free settings** and copy a new code. A failed import does not use your allowance.

### Import or share a Studio design

1. In [Design Studio](https://herald.tbrkr.co/editor.html?ref=ha_docs), choose **Apply or share → Copy design code**. In the [theme gallery](https://herald.tbrkr.co/themes.html), choose **Copy theme code**.
2. Go to **Settings → Devices & services → Herald**. Select your TV and choose **Configure → Design Studio → Import a design**. Paste the code and choose **Review design**.
3. Review the Look or choose a local entity for each control. Confirm the TV and design, then select **Apply to this TV**. A new panel replaces the current one.

Editing, previews and YAML are free. Each Home Assistant installation includes one free import across all TVs. Adjust the same design on the same TV for 24 hours. Keep its name and type the same. Earlier free imports count after an upgrade. Pro on the TV adds custom gradients, unlimited imports and **Design Studio → Share a design** for unlisted or public sharing. [Import and sharing guide](QUICK_CONTROLS.md#design-a-layout-in-your-browser)

Reporting is optional and off for each attempt. If you opt in, Home Assistant can send one outcome to Herald (saved, restricted or failed), including a failure before review. The service sees your network address. Reporting never affects your allowance. Short theme codes still need an online lookup. [Privacy details](PRIVACY.md#design-studio-and-the-theme-gallery)

### What the integration provides

Each paired TV gets a notification entity, a remote button event entity and sensors for screen state, sound, overlay permission, quiet time and recent cards or audio.

| Control | Entity |
|---|---|
| Clock, Do Not Disturb and HUD | `switch.<tv>_clock`, `switch.<tv>_do_not_disturb`, `switch.<tv>_hud` |
| Chip visibility and screen dimming | `select.<tv>_chip_visibility`, `number.<tv>_screen_dim` |
| Video decoder (TV app 0.7.1 or later) | `select.<tv>_video_decoder` |
| TV app version and updates | `update.<tv>_herald_app` |

When Herald starts after a reboot or update, the TV loses its cards and monitors, including the HUD monitor. Listen for `herald_event` with type `receiver.started` to restore them. The event also fires when Home Assistant first reaches the TV.

For `webrtc` cameras, Home Assistant saves which camera each TV token belongs to. Monitor feeds reconnect when Home Assistant comes back after a restart.

#### Updates and recovery

The update entity shows when the TV app is older than the integration. By default it only links to the GitHub release. For sideloaded TVs, turn on Network Debugging and choose **Configure → TV settings → TV app updates (ADB)** to allow one-click updates on that TV. This starts off and is unavailable on Google Play (`edition: play`).

1. Leave **ADB private key path** blank to create `/config/.storage/herald_adbkey`. Compare the MD5 fingerprint in the form with the TV prompt before allowing access. You can reuse a trusted key such as `/config/.storage/androidtv_adbkey`.
2. Choose **Match the TV** to detect `standard` or `remote_shortcut` from `/v1/status`. Home Assistant downloads the matching APK and `.sha256` only from `github.com/iwinties/herald/releases`. It checks the SHA-256 hash and the pinned Herald signing certificate before using local ADB (`pm install -r`).
3. Home Assistant verifies the installed checksum, preserves the `MonitorShortcut` Accessibility permission and confirms the version over pinned HTTPS.

**Restart Herald over ADB if it stops answering** defaults to on with ADB updates. After 2 minutes without a reply from a TV that was on, Home Assistant can request a restart, at most once every 15 minutes. Device diagnostics show the last attempt and result. If ADB fails while the TV is online, use the **Home Assistant cannot use ADB** repair to reconnect. Check the TV for **Allow USB debugging?**.

**Google Play TVs with the Herald Remote Keys add-on** get **Configure → TV settings → Remote shortcut recovery (ADB)** instead of ADB updates. It only lets the **Remote shortcut is off** repair turn the add-on back on over local ADB. Home Assistant never installs or updates apps on that TV. Google Play keeps Herald up to date, and you update the [add-on](SETUP.md#herald-remote-keys-add-on) yourself. Turn on network debugging on the TV first. Leave the key path blank to create `/config/.storage/herald_adbkey` and compare its MD5 fingerprint with the TV prompt. Home Assistant tests the ADB connection when you turn recovery on and uses this recovery permission only when you run the repair.

On the Remote shortcut edition, or on Standard or Google Play with the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on), `binary_sensor.<tv>_remote_shortcut` turns on when Android enables and connects the shortcut. Home Assistant adds it when the TV first reports a shortcut, for example after you install the add-on. When the TV reports it, the `provider` attribute is `builtin` (Remote shortcut) or `addon` (Herald Remote Keys). The sensor is unavailable when the shortcut is off and there are no learned keys in use.

If a configured shortcut or key stays disconnected for 2 minutes while the TV is on, Home Assistant raises a **Remote shortcut is off** issue. For the add-on, an informational issue is raised only once Home Assistant has seen the add-on connected or Herald retains learned keys (so a newly installed add-on with no learned keys isn’t flagged before you turn it on). Turning the service back on over ADB (when ADB updates on sideloaded TVs or **Remote shortcut recovery (ADB)** on Google Play TVs is enabled) is offered only after Home Assistant has observed the current add-on connected (confirming someone agreed to its disclosure on the TV; provider changes or add-on reinstalls keep any learned-key issue informational until the add-on connects again). When fixable:

1. It reads the TV’s current status and uses the provider the TV reports. If the shortcut is already on, it finishes without ADB.
2. It turns on that provider’s Accessibility service over local ADB: **Herald** on Remote shortcut, **Herald Remote Keys** with the add-on. Other Accessibility services stay on.
3. It checks the TV for up to 8 seconds. The repair succeeds only when the TV reports the shortcut both enabled and connected. Otherwise it says the shortcut is still off. Turn it on in the TV’s Accessibility settings, then try again. The add-on also stays idle until someone has agreed to its disclosure on the TV. If it never was, open **Herald Remote Keys** on the TV and choose **Agree**; ADB can’t do that for you.

If ADB can’t connect, the repair shows **Cannot reach the TV over ADB**. On sideloaded TVs with ADB updates, Home Assistant can also offer the **Home Assistant cannot use ADB** repair. A Google Play TV with only Remote shortcut recovery on doesn’t get that repair. Check network debugging and the **Allow USB debugging?** prompt on the TV, then run the shortcut repair again.

Each key assigned to Home Assistant gets its own named button event entity. If the TV stops offering remote keys, for example after you uninstall the add-on, those entities become unavailable until it offers them again.

#### Quick Controls

Open **Configure → Quick Controls** on a paired TV. Select entities in the order you want them in the HUD. Choose lights, switches, fans, thermostats, cameras, locks, covers, alarm panels, media players, numbers, selects, scenes, scripts, buttons or read-only sensors.

- **Free** supports up to 3 entities in a row or column. Choose `square`, `tile`, `icon`, `chip` or `compact` with a `scrim` or floating dock.
- **[Herald Pro](https://herald.tbrkr.co/#pro)** supports up to 10 entities. It adds filled `quick_control` cards, a two-column `grid`, custom `panel` docks, room titles, a clock, slide animations and 34 more Looks. Hold **OK** in a grid to adjust brightness, fan speed, temperature, volume, position or source, and [on any layout](QUICK_CONTROLS.md#a-second-action-on-one-tile) to change the HVAC mode or skip tracks.
- A `camera` tile opens a live `viewport` monitor on that TV with `herald.show_monitor`. Edit names in **Configure → Quick Controls labels**. Use `quick_controls_overrides` for icons (`icon_on`, `icon_off`), actions (`tap_service`, `tap_target`, `tap_label`), adjustment sizes and confirmations.
- By default, unlocking, operating a garage door or gate and arming a code-free alarm take two presses of **OK**.

See [Quick Controls](QUICK_CONTROLS.md) for screenshots, idle timers, button actions and all override keys.

#### TV capabilities

Check `chip_actions_v1` on the screen-state binary sensor. If true, the TV supports chip actions, reminder windows, focus and tooltip styling. Send plain chips to older TVs.

Home Assistant checks `style_v2` and prompts you to update before sending unsupported options. These include `camera_header`, `live_badge`, `camera_buttons`, `wall_labels`, `media_fit`, `padding`, `image_position`, `max_lines`, `text_align`, `progress_bar`, `chip_size`, `chip_padding`, `chip_gap`, `clock_pill`, `clock_date`, `clock_seconds`, `chip_max_visible`, `chip_layout`, `hud_close_visibility: never` and `hud_on_card`.

If a TV that was on stops answering for 15 minutes, Home Assistant offers a repair. It checks again and reports whether the TV is offline or Herald isn’t answering. With ADB restart enabled, it can request a restart. The repair clears when the TV answers.

Whenever a paired TV reports `overlay_allowed` as false, Home Assistant immediately raises an **Overlay permission is missing** repair. When **Configure → TV settings → TV app updates (ADB)** is enabled for that TV, the repair offers a one-click fix over local ADB that grants `SYSTEM_ALERT_WINDOW` (and flushes `appops` settings) and clears once the TV confirms overlay access. On Fire TV, where no Settings toggle exists for overlays, users can start receiving and pair first via **Pairing & clients → Pair an app or script** before granting overlay permission through this repair; see [Amazon Fire TV](SETUP.md#amazon-fire-tv).

#### TV state and control

Every paired TV has a free `media_player.<tv>` and a list of installed apps (`source_list`).

- **Remote shortcut** can also report the current app (`app_id`, `app_name`, `sensor.<tv>_current_app`), playback state, title, artist, album, duration, position (`sensor.<tv>_now_playing`) and proxied JPEG artwork. Some apps hide metadata or artwork under DRM or ignore commands during previews or in custom players.
- **Standard** (`edition: standard`) and **Google Play** (`edition: play`) omit Usage Access and Notification Access. They skip both extra sensors. The media player, app list, Pro app launch and `AudioManager` controls remain available.
- **Pro on any edition** adds playback controls, app selection (`select_source`), deep links (`play_media`), `herald.launch_app` and `herald.media_command`. Free keeps state and artwork. Control calls return a Pro requirement. For playback, supply `package` only to control a specific app. If that session is unavailable, the command fails instead of affecting a different app. Leave it out for the TV’s usual media controls.

**Volume and mute** start off in the media player. With infrared volume control and HDMI-CEC volume off, Android may ignore volume requests even if `volume_fixed: false`. If Home Assistant can change TV volume, turn on **Configure → TV settings → Volume and mute → Allow volume and mute commands from Home Assistant**. For explicit calls, `herald.media_command` still offers `volume_up`, `volume_down` and `mute`.

#### Check app and playback access

**The cameras work but Current app and Now playing say unknown.** Those readings use the paired Herald connection. MQTT subscriptions, Accessibility and a Pro license are optional and do not unlock these readings.

1. In Home Assistant, open **Settings → Devices & services → Herald**, choose the TV and select **Configure → Test connection**. Check the edition and the two access rows. If you installed Standard, [switch to Remote shortcut](SETUP.md#updating-herald) and reload the Herald integration entry after the TV reconnects so HA can add the sensors.
2. On the Remote shortcut TV, start receiving. Open **Herald → Setup → Current app** for Usage access and **Setup → Now playing** for Notification access. Each is optional. Choose **Open settings** and select Herald if you want that reading. Menu names vary by TV. If the shortcuts cannot open, look under **Special app access** in TV settings.
3. Leave Herald, open a streaming app and start a video. Wait for the next status poll (about 30 seconds), then check the entities and run **Test connection** again. Try a second app if the first one hides playback. Local TV inputs and some streaming apps may expose no Android media session.

| What you see | What to check |
| --- | --- |
| **Allowed** with no app or session | Access is on. Open an app and start playback, then test again. The permission alone cannot make an app share its activity. |
| Current app is `unknown` | Look at `usage_stats_allowed` on the sensor. If true, switch apps while the screen is on. |
| Now playing is `unknown` and the player is `on` | The TV is awake. If `notification_listener_connected` is false, Herald cannot see playback. Check Notification access. This combination could show `idle` before 0.7.8. |
| **Allowed · waiting** on TV | Android has granted access but has not connected the listener. Reopen Herald and check again. A missing `notification_listener_allowed` value on an older TV leaves the permission status unknown. |
| The player is `idle` with a connected listener | Herald sees no active playback. Try a different app and compare. |

If you need help, share the TV model, Android version, both Herald versions and just the access results. Keep app names, media titles and addresses private.

**If your TV hides the settings.** On Remote shortcut TVs with ADB updates enabled, Home Assistant offers `usage_stats_missing` and `media_listener_missing` repairs for the current app and media details. Without ADB updates, grant access in TV settings or run `adb shell appops set co.tbrkr.herald GET_USAGE_STATS allow` and `adb shell cmd notification allow_listener co.tbrkr.herald/co.tbrkr.herald.TvStateNotificationListener`.

### Actions

**Doorbell replies.** To let one room answer for the household, use [One reply across TVs](CAMERAS.md#one-reply-across-tvs) in either doorbell blueprint. A custom listener can [claim and confirm the press](HA_ACTIONS.md#one-reply-across-tvs). The default keeps each TV independent.

| I want to… | Use |
|---|---|
| Show a notification, image, video, Metrics card or dashboard | `herald.show_card` supports `audio_focus` and `look`. [Herald Pro](https://herald.tbrkr.co/#pro) adds `metrics` and `web` with `lovelace_path`. The TV WebView opens without signing in, so dashboards need a trusted-network login bypass. [Doorbell automation](../examples/home-assistant.md#show-the-porch-camera-when-the-doorbell-rings) |
| Keep one or more cameras on screen | `herald.show_monitor` and `herald.focus_monitor` · [Monitor controls](#camera-monitors) |
| Switch a monitor to another camera (Pro) | `herald.select_monitor_feed` with the monitor's ID and the feed's position, starting at 0 · [Follow motion setup](#follow-motion) · [Herald Pro](https://herald.tbrkr.co/#pro) |
| Clear a card or monitor | `herald.clear_card` with its ID. You can also clear a category or all cards. |
| Acknowledge a reminder or show a countdown | `herald.set_chip` with `button`, `countdown_until` or `timer_entity` for a Home Assistant `timer.*`. [Actionable reminder](../examples/home-assistant.md#acknowledge-a-reminder-in-the-hud) |
| Show a status until it changes | `herald.set_chip` and `herald.clear_chip` · [Garage door example](../examples/home-assistant.md#keep-a-garage-status-chip-visible-until-the-door-closes) |
| Open or close the TV status overlay | `herald.set_hud` · [On-demand clock and cameras](../examples/home-assistant.md#open-the-tv-status-overlay) |
| Change a TV’s Quick Controls panel (Pro) | `herald.set_quick_controls` with `appearance`, `position`, `layout`, `dock` or [panel details](QUICK_CONTROLS.md#change-the-panel-from-an-automation) |
| Show a clock, adjust night hours, or tint the program | `herald.set_display` · [Clock and chip example](../examples/home-assistant.md#put-a-clock-beside-a-status-chip) |
| Speak text or play a recording | `herald.announce` · [Dinner button](../examples/home-assistant.md#call-everyone-to-dinner-from-a-dashboard) · [Voice note](../examples/home-assistant.md#play-a-recorded-voice-note) |
| Play a sound or stop TV audio from Herald | `herald.play_sound` or `herald.stop` |
| Reuse a card style | `herald.save_look` and `herald.delete_look` · [Looks and buttons](STYLES.md#named-looks) |
| Restore a TV’s settings | `herald.restore_settings`. Choose one of the last three saved snapshots. If it uses individual fonts or always-visible corner icons, update the TV to 0.8.0 or later before restoring. |
| Launch a TV app or open a deep link (Pro) | `herald.launch_app` with `package`, `uri` or both |
| Control playback, volume or navigation (Pro) | `herald.media_command` with `command` (`play`, `pause`, `play_pause`, `stop`, `next`, `previous`, `volume_up`, `volume_down`, `mute`, `home`, `back`) and optional `package`. Home and Back also need Remote shortcut or the Herald Remote Keys add-on, with its Accessibility service on. |

**Choose a target.** Use the TV’s Herald notify entity or device. For audio, select Cast speakers in `speakers`. With no targets, visual actions go to every paired TV. Announcements, sounds and explicitly spoken cards go to every paired TV and configured speaker.

[Speech timing, retries, delivery results and other action options](HA_ACTIONS.md)

### Direct URL headers, animated GIFs, and remote focus ring

- **Headers.** On TV app 0.7.5 or later, use a `headers` map for direct `image.url`, `video.mjpeg`, `video.snapshot`, `video.preview.url` or `herald.show_monitor` `mjpeg` and `snapshot` sources. Examples include `Authorization: Bearer ...` and `X-API-Key: ...`. Camera entities get signed proxy URLs automatically. Logs and diagnostics omit header values.
- **GIFs.** Send an animated GIF with `herald.show_card` using `url`, `path`, `media`, `key` or `data`. Android 9 and later play it and pause it while hidden. Android 8 shows the first frame. Limits are 120 frames, 1920×1080 pixels, 2 MiB per upload or fetch and 1 MiB for inline base64.
- **Remote focus.** On TV app 0.7.5 or later, set `style.focus_ring` to `normal` (default), `strong` or `large` in `herald.show_card`, `herald.show_monitor`, `herald.save_look` or `herald.set_chip`. Stronger rings give focused buttons a thicker double-contrast outline and a slight lift.

### WebRTC cameras

Cameras without a stream source, such as Ring cameras in Home Assistant, use WebRTC. Home Assistant sets up the session through the paired TV API. The TV doesn’t need a route back to Home Assistant for this, but it needs internet access for cloud cameras.

Set `transport` on a card’s `video` or a monitor source.

| Value | How it connects |
|---|---|
| `auto` (default) | Try a stream the TV can reach, then WebRTC. Short-lived cards can also try Home Assistant HLS or native MJPEG. From TV app 0.7.1, this includes ESPHome and ESP32-CAM MJPEG streams without polling still-only cameras. |
| `stream` | Require a direct stream source. |
| `webrtc` | Require WebRTC. This can start faster on cameras that support both paths. |
| `hls`, `mjpeg` or `snapshot` | For `herald.show_card` only. Use Home Assistant HLS, its signed MJPEG proxy without a video decoder, or stills at 1 fps. |

Signed proxy URLs cover the card duration or `sticky_cap`, with a 15-minute minimum and 24-hour maximum. Home Assistant HLS and signed proxy URLs can expire after inactivity or a restart. For unlimited sticky cards (`duration: 0` with `sticky_cap: 0`) and `herald.show_monitor`, use direct streams, WebRTC or direct local `mjpeg:`, `snapshot:`, `whep:` or `url:` sources.

`auto` uses a relay for unsupported schemes, `localhost`, loopback addresses, Home Assistant’s app network (`172.30.32.0/23`) or names without a dot, such as Frigate’s `ccab4aaf-frigate`. These names usually work only inside Home Assistant. Choose `transport: stream` if your TV can resolve the name.

### rtsps cameras

Herald 0.6.2 and later can play `rtsps` streams such as UniFi Protect directly over TLS. For older TVs, `auto` uses WebRTC. A monitor plays `rtsps` directly only if every target TV supports it.

For a camera entity with TLS verification (`verify_ssl`), the TV requires a trusted certificate that names the camera host. Otherwise, Home Assistant reads the certificate and the TV accepts only that certificate. This supports self-signed cameras such as UniFi Protect.

For an `rtsps` URL you enter directly, the TV checks the certificate by default. The following example turns off verification with `verify_ssl: false`.

```yaml
action: herald.show_monitor
data:
  streams:
    - url: rtsps://192.0.2.10:7441/abcdef
      verify_ssl: false
```

The user running the action needs read access to every camera, including still `image` sources on cards, announcements and monitors.

#### If a camera does not play

Check live video in Home Assistant first. If it fails there, fix the camera integration. For Frigate, name the go2rtc stream after the camera or list it in `live.streams`. Put a lighter substream first to use it for WebRTC.

With **Use Frigate-native WebRTC support** on, a different stream name can cause a 404. Herald tries Home Assistant’s built-in WebRTC provider (`go2rtc`) when available. You can also turn off that option, add a go2rtc alias matching the camera name or set Frigate’s **RTSP URL template** to a LAN address. The LAN route avoids WebRTC’s H.265 limitation.

After 3 consecutive failures on Herald TVs, Home Assistant shows a repair with the camera name, the TV’s reason and a suggested fix. The repair clears when the camera plays.

If the camera works in Home Assistant, check the caption on your TV.

| Caption | Usual cause |
|---|---|
| Can't find *host* | The address names a host only Home Assistant can look up |
| Can't connect to *host:port* | Another network or firewall, or the port is not published |
| No answer from *host* | The camera or network is not answering |
| Login refused | The address needs a user name and password |
| Stream not found | The path names no stream, such as a go2rtc stream with another name |
| Unsupported video format, Can't decode this video | Try a substream with a codec and resolution the TV supports. |
| Stream is missing its video setup | H.264 or H.265 setup data is missing from both the description and video. Try the go2rtc fix below. |
| No picture from the camera | Connected, but video didn’t arrive in time. |
| WebRTC connection failed, Home Assistant could not open the camera | The relay failed. Check the Home Assistant log. |
| Camera certificate not trusted | The certificate is self-signed, names another host or changed after Home Assistant read it. See [rtsps cameras](#rtsps-cameras). |
| Secure connection failed | The `rtsps` address answered without TLS. Check the camera’s TLS port or try `rtsp`. |

If the TV can’t reach the camera, set `transport: webrtc` so Home Assistant relays it. For `herald.show_card`, you can also try `hls` or `mjpeg`. If H.265 fails over WebRTC, use the camera’s H.264 stream.

**If video freezes or starts slowly**

- **Decoder busy.** Live TV, Netflix or another app may hold the hardware decoder on Sony, MediaTek or Amlogic TVs. Both `auto` and `hardware` try hardware first, then software on errors or stalls. To skip the wait, set `select.<tv>_video_decoder` or **Display → More options → Video decoder** to **Software**. Direct `mjpeg:` or `snapshot:` sources and `transport: mjpeg` or `snapshot` on `show_card` need no video decoder.
- **WebRTC stuck on a still.** A small UDP receive buffer (`rmem_max`) can drop large keyframes. Lower the bitrate or resolution, or put a lighter substream first in `live.streams`.
- **Slow WHEP on a local network.** Check [local WebRTC startup](#local-webrtc-startup) if you manage go2rtc yourself.
- **Missing H.264 or H.265 setup.** Some Reolink NVR and go2rtc streams omit `sprop-parameter-sets`. Herald reads the setup from the video. A card waits up to 10 seconds for a keyframe outside its `timeout`. Herald remembers the setup until a restart or playback failure. Check `last_camera` → `rtsp_setup` in diagnostics.
- **No setup in the video either.** Copy the stream with ffmpeg in go2rtc, for example `front_fixed: ffmpeg:front#video=copy`. In Frigate, add this under `go2rtc` → `streams` and point the card at it. This also works around malformed H.264 setup in Frigate releases with go2rtc older than 1.10.0.
- **Missing audio.** Herald retries muted if audio fails. It plays video without audio for incomplete AAC tracks. A muted card skips the audio request to Frigate’s WebRTC provider.

**Backup view.** On TV app 0.7.3 or later, if a timed `herald.show_card` camera entity loses its direct stream before the first frame, the TV tries Home Assistant’s MJPEG stream once. Look for **Backup view** in the corner. Without native MJPEG, you’ll see about two stills per second. Unlimited sticky cards, monitors and explicit transport choices skip this backup.

#### Local WebRTC startup

For a LAN-only WHEP feed on a go2rtc server you manage, try removing the default external STUN servers. This can shorten startup when both ends can connect directly. In the server’s go2rtc configuration, merge the following into your existing `webrtc` section.

```yaml
webrtc:
  ice_servers: []
```

This applies to that go2rtc server. It is not a Herald action field. Keep your existing settings if other clients need STUN or TURN to connect across networks. Save the previous settings and compare the time to first video before keeping the change. [go2rtc WebRTC settings](https://github.com/AlexxIT/go2rtc/blob/master/internal/webrtc/README.md)

#### Diagnose a slow or uneven camera

A wall’s first `playing` receipt means at least one cell showed video. Other cells may still be connecting or retrying. Start with card events and Home Assistant device diagnostics. For individual cells, use a generated video with continuous numbered motion.

On an authorized TV with local ADB, save the current `log.tag.HeraldCameraPerf` value. Set it to `DEBUG` before opening the test video. Herald selects sampling when the camera opens. Filter logcat to that tag, close the test and restore the previous value. Compare a single stream with a wall using the same source, codec, dimensions and frame rate.

```sh
adb shell getprop log.tag.HeraldCameraPerf
adb shell setprop log.tag.HeraldCameraPerf DEBUG
adb logcat -v brief -s HeraldCameraPerf:D
# If the saved value was empty, restore it after closing the fixture.
adb shell "setprop log.tag.HeraldCameraPerf ''"
```

For Home Assistant, use `logger.set_level` with `custom_components.herald.camera_performance: debug`. Limit the change to that logger. Restore its previous level afterward (`notset` restores inheritance). TV and Home Assistant sampling work independently.

Check one page, slot and attempt at a time. Follow the offer and answer, then packets, complete frames received, decoded frames and presented frames. First-packet and decode times are limited by the sampling interval.

| Origin | Measurement |
|---|---|
| 0 or null counters | Unavailable |
| 1 | Browser video-frame callback metadata |
| 2 | Browser playback-quality estimate |
| 3 | Media3 frame releases |

Gaps can include missed callbacks. These measurements end before physical display scanout. Compare the first and last successful tiles and count timeouts as attempts. For relayed WebRTC, match the TV and Home Assistant rows by short-lived digest and attempt number. Compare elapsed times on each host’s own monotonic clock.

If only the wall stutters, reduce `max` and compare again. Try a lower-resolution camera source to reduce the data the TV decodes. Resizing a card changes only its on-screen size. Capacity depends on encoded dimensions, codec, frame rate and other work on the TV.

### Camera monitors

Use `herald.show_monitor` for a persistent camera view.

| Setting | Options |
|---|---|
| `mode` | `single`, `rotate` or `wall` |
| `interval` | 5–600 seconds |
| `max` | 1–9 cameras per wall page |
| `start` | `minimized` or `expanded` |
| `buttons` | Replace the controls with up to 4 buttons on Free or 6 on Pro. Keep exactly one Dismiss and at most one Expand. Older apps accept up to 3. |
| `streams[].buttons` | Give a feed its own controls on a single or rotating monitor (Pro, 0.7.8+). Other feeds inherit the monitor’s buttons. Walls use a shared layout. |
| `camera_controls` | Give each reply an ID and a label, an icon or both. Herald adds Expand and Dismiss where supported. Set `camera_navigation_first: true` to focus navigation first. [Choose a layout](CAMERAS.md#choose-a-button-layout) or [confirm a button press](HA_ACTIONS.md#confirm-a-button-press). |
| `streams[].crop` | [Frame each camera](CAMERAS.md#frame-a-camera) while minimized (0.7.8+). |

An event button leaves the monitor open. It sends `herald_event` with type `card.button` and the monitor’s `mode`. The TV’s `event.<name>_button` entity includes `card`, `button`, `mode` and `stream_index`.

For a minimal or frameless view, set these options in a Look, category or per-call `style`.

- `style.camera_header` (`bar`, `overlay`, `brief`, `none`) and `style.camera_buttons` (`always`, `on_focus`, `floating`). [Try floating icons in Studio](https://herald.tbrkr.co/editor.html?mode=yaml&buttons=floating&ref=ha_docs) or [copy a two-button example](CAMERAS.md#floating-camera-icons).
- `style.live_badge` (`show`, `dot`, `dot_live`, `hide`), `style.live_badge_color` and `style.wall_labels` (`show`, `top`, `hide`)
- `style.media_fit` (`fit`, `crop`) and `style.padding` (`compact`, `normal`, `roomy`)

[Cycle the monitor layout from your TV](../examples/home-assistant.md#cycle-a-monitor-between-single-rotating-and-wall)

```yaml
action: herald.show_monitor
data:
  id: outside
  mode: wall
  max: 4
  start: expanded
  streams: [camera.driveway, camera.front_door, camera.yard]
```


Choose **Herald: Show camera monitor** and select the TV. Add cameras in **Streams**, direct links in **Stream URLs**, or both (16 total). Each feed needs a stream the TV can reach or WebRTC. By default the monitor stays until you dismiss or clear it. Reopen it to refresh an expired URL.

In YAML, select a path per camera with `{camera: camera.driveway, transport: webrtc}`. Plain URLs in `streams` still work, but the visual editor flags them as unknown entities. Use `urls` (**Stream URLs**) to avoid that warning.

If you have more cameras than `max`, press **Left** or **Right** to change pages or use `interval` to rotate them. Set `preview_camera` for a timestamped snapshot while a source connects. On a return visit, stream URLs show the last frame until playback resumes. WebRTC and WHEP cells show a snapshot only while it’s recent. [Page through more cameras](../examples/home-assistant.md#page-through-more-cameras-than-fit)

Check that the user running the action has read access to each camera.

| Remote | Result |
|---|---|
| Left / Right | Switch camera. The picture and title slide inside a steady frame. |
| Down / Up | Move to Expand and Dismiss, or back to browsing. |
| Back | Shrink a full-screen camera. From the corner, return to your program. Independent feeds stay visible. **With HUD** feeds hide. |
| Focus camera monitor (Home Assistant action) | Return to the same camera. Give a monitor ID or leave it blank for the last visible monitor you used. |

Every edition supports `herald.focus_monitor` and `herald.set_hud` without Accessibility. With the Remote shortcut edition or the Herald Remote Keys add-on, you can also use **Hold Back** to return to a parked monitor on supported TVs. [Remote shortcut settings](SETUP.md#focus-a-camera-monitor-with-the-remote)

To hide and recall a monitor, select **Visibility → With HUD**. Use **TV status overlay → Open** or set **Shortcut opens** to **HUD** on Remote shortcut or with the add-on. **Back** hides the corner monitor and disconnects its cameras. Open the HUD to return to the same feed. **Dismiss monitor** or a receiver restart removes it.

**Preload streams** defaults to **On demand**. **Next camera** warms one feed in the direction you’re browsing. **All cameras** tries to open every feed on each selected TV. Parking keeps those connections open, which can use bandwidth and camera battery. Dismissing the monitor or putting the receiver to sleep releases them.

[Watch the camera switch](images/field-monitor.mp4) · [Show, focus and clear a monitor](../examples/home-assistant.md#browse-cameras-on-the-tv)

### Follow motion

With Herald Pro, [import Follow motion](#blueprints) to switch to the camera that detects motion. Install integration 0.7.8 or later first.

Already using the blueprint? Save any local edits. Open **Settings → Automations & scenes → Blueprints**, choose its three-dot menu and select **[Re-import blueprint](https://www.home-assistant.io/docs/automation/using_blueprints/)**. Review your automation afterward. Updating HACS alone leaves the imported copy unchanged.

| Monitor behavior | When a sensor turns on | After the quiet period | TV app |
| --- | --- | --- | --- |
| Switch an existing monitor (default) | Select that camera on an existing single or rotating monitor, including one hidden in the HUD | Return to the home camera | 0.7.5+ |
| Open on motion and keep open | Open the monitor if missing or switch the active feed | Return home if the monitor is still open | 0.7.8+ |
| Show only during motion | Open the monitor if missing or switch the active feed | Close only this automation's monitor | 0.7.8+ |

1. Choose **Herald TVs**. Automatic modes require specific TVs. In existing mode, leaving this blank targets all loaded Herald TVs.
2. For an existing monitor, run **Show camera monitor** (`herald.show_monitor`) on the same TV in single or rotate mode. Leave both IDs blank for `monitor` or enter matching IDs. If the blueprint ID is blank and `monitor` is missing, it also tries the older `follow` ID. If both exist, enter the one you want.
3. For automatic opening, choose an unused ID and select cameras in the blueprint. It opens a single monitor on the requested feed without a separate Show action. Dismiss the old view before changing camera order, automation name or mode.
4. Select 1–16 distinct sensors in camera order. For porch and driveway feeds, choose the porch sensor first. Automatic modes need a different camera per sensor. **Home camera** starts at `0`. **Quiet period** accepts 10–3600 seconds and defaults to 60.
5. With the TV awake, trigger the second sensor. Check the second feed, clear all sensors and wait for the monitor to return home or close. New motion restarts the quiet period once the sensors clear again.

**After dismissal or restart.** Existing mode never opens a monitor. Run **Show camera monitor** again. Automatic modes can reopen a dismissed monitor on the next motion.

**Restore when Herald starts** is off by default. Turn it on to restore a view on the affected TV after a receiver restart or when Home Assistant first connects. A persistent view uses the first active sensor or the home feed. Motion-only views need active motion.

**If the TV disconnects**, motion-only views have a local timer. Home Assistant refreshes it every minute during motion. If contact stops, the TV closes the view after the quiet period plus 90 seconds from the last opening, switch or refresh. A refresh can’t reopen a missing view. Existing and keep-open monitors have no such timer.

**Troubleshooting.** Check `monitor_results` for each TV in the automation trace. Expected failures on one TV leave other targets running. The direct `herald.select_monitor_feed` action keeps its usual error behavior.

- `unknown monitor` means the requested ID was missing or belonged to a regular card. Check the target TV and both IDs. Check that the monitor was shown and has not expired or been dismissed.
- `monitor conflict` means the requested ID is in use by a different view. Choose a free ID or dismiss the old view yourself.
- `wall monitor` means the view uses camera pages. Choose single or rotate mode to switch individual feeds.
- If you see `cannot connect` or a network error, [test the TV connection](#test-the-tv-connection) right away. Note the time and both versions. For a refusal, check Herald and the port. For a timeout, unreachable network or hostname lookup failure, check power and networking. If the connection dropped mid-reply, the result is uncertain.

After a failed status poll, Follow motion checks the TV again before acting. This check and the manual test retry a transient failure once. Each read can take up to 3 seconds. The check never repeats a monitor command.

On TVs running 0.7.8 or later, a failed action’s local trace can show the most recently polled monitor IDs. The list can lag behind the screen. A missing list means the TV hasn’t reported one. An empty list means no monitor was active at the last check.

[Downloaded diagnostics](#sharing-diagnostics) show monitor availability and the last motion result. Aliases replace custom IDs. Keep raw traces, private names, addresses, URLs and credentials out of public reports.

### Configure Cast speakers

Open **Settings → Devices & services → Add integration → Herald**. Add **Herald settings (speakers, voice and Pro)** once. Choose **Configure → Cast speakers**, then set the players, announcement volume and night hours. Under **Settings → System → Network**, set an internal Home Assistant URL your speakers can reach.

A busy speaker skips ordinary announcements. The night policy can allow all, urgent only, or none. Herald temporarily changes the speaker volume for playback, then restores it when available. To use the same voice across TVs and speakers, [choose a default voice](VOICE.md).

### Motion and tickers

Select **On Air** and leave the title blank for a full-width scrolling message. In **Style**, choose how cards enter, leave or change camera. [Ticker recipe](../examples/home-assistant.md#run-a-full-width-ticker-along-the-bottom) · [Motion settings](STYLES.md#card-motion-and-the-on-air-ticker)

### Message my TV

Use your existing secure remote access to Home Assistant to ask one TV a question from the Home Assistant app. Home Assistant must be able to reach the TV at home. Keep the TV port private.

1. Pair the TV with the Herald integration. Confirm your phone has a working `notify.mobile_app_…` action in Developer tools. Copy your Home Assistant user ID from **Settings → People → Users**.
2. Under **Settings → Devices & services → Helpers**, create a Text helper named **TV message** and a Button helper named **Send to TV**. Use a separate pair for each sender.
3. Copy [the automation blueprint](../blueprints/automation/herald/message_my_tv.yaml) into `config/blueprints/automation/herald/` as `message_my_tv.yaml`. Reload automations. Create an automation from **Message my TV**, select both helpers and the TV, and enter the sender’s user ID and the full phone notification action.
4. Add a Manual card on the dashboard and paste [the dashboard YAML](../examples/message-my-tv.yaml). Match the two helper IDs to yours. Enter a question, finish editing the text, then press **Send to TV** and confirm. Test from your own account.

Only that user’s button press sends a nonblank draft. The TV shows **Yes**, **No** and **Call me** for 90 seconds. The automation waits up to two minutes for one matching TV, card and button, and sends only the answer to the chosen phone. Other presses during this wait are ignored. A timeout sends no notification.

The helper keeps the draft until edited. Other Home Assistant users with access can read or edit it. Review the draft before sending and avoid sensitive text. The automation disables stored traces, but Home Assistant history, events and mobile notifications can still be visible. [Companion replies](COMPANION.md#send-from-away-and-check-replies) stay separate.

### Remote buttons over ADB

Use **Configure → TV settings → Remote buttons (ADB)** with Herald Pro on a paired Android TV, including Standard and Play without Remote Keys. The TV must report TV controls and support network debugging and remote input access. This experimental feature is off by default and independent of app updates and repairs.

1. Enable network debugging only on a trusted network. ADB grants shell access and traditional TCP ADB can carry data unencrypted. Choose the TV’s ADB port and turn on monitoring. Herald uses its default local ADB key. If the form shows no fingerprint yet, let the first authorization time out. Compare the MD5 fingerprint on the form with the TV prompt before authorizing and retry.
2. Choose one remote, then select at least one button. Setup looks for devices with all four directional keys and rejects keyboards with letter keys. Supported choices include color buttons, Back, Menu, volume and media controls. Firmware may hide these or send them directly to another device.
3. Listen for `herald_adb_remote` in Home Assistant’s event tools. Choose your own TV’s `device_id` or `entry_id` and a specific button and gesture for each automation. The key name drops `KEY_` and uses lower case. For example, to open the HUD with the red button, replace both placeholders below.

```yaml
triggers:
  - trigger: event
    event_type: herald_adb_remote
    event_data:
      entry_id: YOUR_HERALD_ENTRY_ID
      key: red
      gesture: single_press
actions:
  - action: herald.set_hud
    data:
      entity_id: notify.your_tv
      state: open
```

**The TV still performs its usual action.** For a shortcut that consumes Back, use the Accessibility-based Hold Back option. Avoid configuring the same automation through both methods. A short tap fires on release. A hold fires `long_press_start` after 500 ms and `long_press_end` on release. Missing releases, long holds over 10 seconds and disconnects can leave a start without an end. Give any repeating automation its own timeout.

Monitoring pauses when Herald reports the screen off, loses its connection or loses Pro. Reopen setup if the TV address, input number or remote changes. Turn monitoring off and submit the first form to forget the selection. Revoke the TV’s debugging authorization separately if you no longer need ADB. See [privacy details](PRIVACY.md#remote-buttons-over-adb).

### Events

Use the TV’s **Button** event entity to act on a remote reply or dismissal. Match the card ID and button ID so another reminder cannot trigger the automation. [Mark laundry collected](../examples/home-assistant.md#mark-a-reminder-done-from-the-tv-remote)

To handle a **chip** press, listen for `herald_event` with `type: chip.button`. It carries the chip `id`, chosen `button`, optional `occurrence`, and the originating `device_id` and `entry_id`. The Button entity is for card replies and dismissals. Home Assistant drops presses older than 30 seconds. [Acknowledge a reminder in the HUD](../examples/home-assistant.md#acknowledge-a-reminder-in-the-hud)

**Remote keys** send Home Assistant events with Pro, on the Remote shortcut edition or on Standard or Google Play with the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on). Assign **Home Assistant** to **Press**, **Hold** or **Double press**. The key gets an event entity with device class `button` and only the gestures you assigned.

- A press sends `single_press`. A double press sends `multi_press` with `multi_press_count: 2`.
- A hold sends `long_press_start` and `long_press_end`.
- Presses older than 30 seconds expire.

Use a State trigger with a condition on `event_type`. If your version supports **Button pressed** and **Button held**, you can use those triggers too.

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

Manage keys on the TV under **Remote → Remote keys** or in Home Assistant under **Configure → TV settings → Remote keys**. In Home Assistant, choose **Add key → Start listening** and press the button within 20 seconds.

### Blueprints

Prefer writing your own automations and scripts? [Copy a complete example for any of the ten workflows](../examples/automations.md). There’s also a [door chip that follows a light’s color](../examples/automations.md#a-chip-for-an-open-door).

Choose a blueprint and select its import badge. Create an automation for a trigger such as a doorbell, or a script for a saved action such as a dashboard button. [Compare the camera examples](EXAMPLES.md#try-herald-078).

**Already using one?** Update the Herald integration and TV app first. Save any local edits. In **Settings → Automations & scenes → Blueprints**, open the blueprint menu and choose **Re-import blueprint**. Check your existing automation’s TV selection, camera order, labels and actions before running it. Start with one TV. A blank target in the doorbell blueprints sends to all paired TVs.

- **[`doorbell_camera_pip.yaml`](../blueprints/automation/herald/doorbell_camera_pip.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fdoorbell_camera_pip.yaml)  
  **Doorbell or motion camera.** [Open a camera](CAMERAS.md#set-up-one-camera) from a binary sensor, event or assigned remote key. Choose a chime, doorbell audio or playback pause. Show a recent still while connecting. Free fits two replies with Expand and Dismiss or three with Dismiss. Pro fits four with both controls. Each reply can run HA actions, speak or do both.
- **[`doorbell_camera_wall.yaml`](../blueprints/automation/herald/doorbell_camera_wall.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fdoorbell_camera_wall.yaml)<br>
  **Doorbell camera wall.** Show 2–4 live cameras for a binary sensor or event. Choose independent framing and snapshots. Add shared actions, or browse individual feeds with their own buttons (Pro). The default is 20 seconds. Try two low-resolution streams on slower TVs.
- **[`notification_profile.yaml`](../blueprints/script/herald/notification_profile.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fscript%2Fherald%2Fnotification_profile.yaml)<br>
  **Saved notification or camera.** Choose the TVs once. Add [dashboard buttons](CAMERAS.md#add-dashboard-buttons) to send a reminder, show a camera, run a short silent test or clear that profile.
- **[`frigate_camera.yaml`](../blueprints/script/herald/frigate_camera.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fscript%2Fherald%2Ffrigate_camera.yaml)<br>
  **Frigate camera alert.** Add a fixed live camera to an existing alert. Choose the title, duration and TV. For this script and the camera wall, leave the target blank for all paired TVs. [Frigate setup](#frigate-alerts-on-tv)

- **[`monitor_follow_motion.yaml`](../blueprints/automation/herald/monitor_follow_motion.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fmonitor_follow_motion.yaml)  
  **Herald Pro.** [Follow motion](#follow-motion) switches an existing monitor on TV app 0.7.5+ or opens one automatically on 0.7.8+. Choose whether to keep it open or close it when motion stops. Re-import after updating the integration.
- **[`phone_notification_mirror.yaml`](../blueprints/automation/herald/phone_notification_mirror.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fphone_notification_mirror.yaml)  
  **Android phone notifications.** Show messages from the Companion app’s Last Notification sensor. Limit apps by package name and choose a Free or Pro Look for titles and text. Anyone watching can see the message.
- **[`now_playing_toast.yaml`](../blueprints/automation/herald/now_playing_toast.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fnow_playing_toast.yaml)  
  **Now playing.** Show album art when the track changes. Start with Glass (`glass`, Free) or choose Now Playing (`turntable`) or another Pro Look.
- **[`live_timer_chip.yaml`](../blueprints/automation/herald/live_timer_chip.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Flive_timer_chip.yaml)  
  **Live timer chip.** Follow a `timer.*` countdown until it finishes or goes idle. `herald.set_chip` with `timer_entity` reads the timer once. The blueprint adds a trigger for state changes.
- **[`live_metrics_card.yaml`](../blueprints/automation/herald/live_metrics_card.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Flive_metrics_card.yaml)  
  **Live Metrics card (Pro).** Track up to 6 sensors while a helper, switch or binary sensor is on. Readings update in place and percentages get progress bars. The card closes when the entity turns off.
- **[`show_dashboard.yaml`](../blueprints/script/herald/show_dashboard.yaml)** [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fscript%2Fherald%2Fshow_dashboard.yaml)  
  **Show a dashboard (Pro).** Run this script from an automation or [Quick Controls](QUICK_CONTROLS.md). The TV opens the dashboard without signing in. Restrict Home Assistant’s [`trusted_networks`](https://www.home-assistant.io/docs/authentication/providers/#trusted-networks) login bypass to the TV’s address and enable `allow_bypass_login`.

### Frigate alerts on TV

Create a script from **Herald · Frigate camera alert** for one camera. Choose one TV and run the script manually while watching a video. Check that the right camera opens and closes before connecting the automation.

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

Download diagnostics **before restarting or reloading** the integration. In **Settings → Devices & services → Herald**, use the affected TV entry. For speaker or voice issues, use **Herald settings**.

- **Connection.** Under `connection`, check the last contact, status and event replies, recent response time and the last 20 failures, recoveries or observed receiver restarts. Times are relative to the download. Event requests can wait up to 25 seconds by design.
- **TV.** Under `status`, look for the last screen state, battery exemption and previous app exit reason. These can be stale while offline.
- **Camera and audio.** Look for preparation, preview and first-frame times when available. The audio summary shows which targets accepted, skipped or failed.

If the TV moved, open the address repair prompt. If you need to pair again, compare the fingerprint on the TV before entering a new code. Review the file and filename before sharing. Crop local addresses and identifiers from screenshots. [Privacy](PRIVACY.md)
