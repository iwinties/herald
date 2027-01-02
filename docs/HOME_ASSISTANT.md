# Herald for Home Assistant

Send a card to your TV, browse cameras with the remote or play an announcement on TVs and Cast speakers. [See Herald on screen](EXAMPLES.md) · [Copy an automation](../examples/home-assistant.md) · [Switch from TvOverlay, PiPup or nfandroidtv](MIGRATION.md)

### Install

[Install Herald on your TV](SETUP.md) first. The Samsung and LG add-ons install the **TV app**. You’ll also need the **Herald integration** to send alerts from Home Assistant.

- On **Home Assistant 2026.11 or later**, [open Herald in Marketplace](https://my.home-assistant.io/redirect/hacs_repository/?owner=iwinties&repository=herald&category=integration) or search for **Herald** in **Settings → Marketplace**. Select **Install**.
- On **Home Assistant 2026.10**, search for **Herald** in HACS and select **Download**.

Restart Home Assistant, then [add your TV](#add-a-box). Already paired? [Update Herald](SETUP.md#updating-herald).

<details>
<summary>Can’t find Herald or prefer a manual install?</summary>

In Marketplace, choose **Add from link**. In HACS, choose **⋮ → Custom repositories**. Paste `https://github.com/iwinties/herald` and choose **Integration** if asked. [Marketplace](https://www.home-assistant.io/integrations/marketplace/) may ask you to connect GitHub.

For a manual install, copy `custom_components/herald` from the matching release into `<config>/custom_components/`. Check for `<config>/custom_components/herald/manifest.json` before restarting.

The [Herald AI Notification Center](https://github.com/Mesteriis/ha-herald) integration is a different project that uses the same `herald` domain and folder, so Home Assistant can have only one of the two installed.

</details>

<a id="add-a-box"></a>

### Add a TV

1. Open Herald on the TV and leave it awake. Note the address on screen.
2. In Home Assistant, go to **Settings → Devices & services** and choose the discovered TV. If it’s missing, select **Add integration → Herald → Add a TV** and enter the TV address and port (usually `7979`).
3. Select **Next**. The TV shows a six-digit code. If it already shows a code for Home Assistant, use that one.
4. Compare the fingerprints on both screens. If they match, enter the six digits.

### Send your first message

Open **Developer tools → Actions**, switch to YAML mode and paste this example. Replace `notify.example_tv` with your TV’s notification entity and select **Perform action**.

```yaml
action: notify.send_message
target:
  entity_id: notify.example_tv
data:
  message: Dinner is ready
```

You should see “Dinner is ready” on the TV. [Try an automation](../examples/home-assistant.md).

<details>
<summary>Pairing codes, one-time invitations and port conflicts</summary>

A code expires after two minutes. After five incorrect attempts, wait one minute. Home Assistant then offers a new code. A code for the phone app doesn’t work in Home Assistant.

If your installer gave you a one-time pairing secret (`hb_…`) or an admin sent you an invite (`hi_…`), open **I have a one-time pairing secret** below the TV address and paste it there. The TV needs `remote_pairing_v1`. Never enter the six-digit code there. This works during discovery, manual setup or reauthentication, even with the screen off. Home Assistant pins the TV certificate, redeems the secret over HTTPS and never saves it.

If another app uses the same port, choose **Herald → Setup → Use port** on the TV. [Move PiPup automations](MIGRATION.md#moving-from-pipup).

</details>

### Find a setting

In **Settings → Devices & services → Herald**, choose **Configure** beside the TV.

| What you want to do | Choose |
|---|---|
| Check permissions or try a live feed | **Test connection** or **Test a camera** |
| Build the on-screen panel or rename a control | **Quick Controls**, then **Quick Controls labels** |
| Change one tile, or give it a [picture or graph](QUICK_CONTROLS.md#pictures-and-graphs-pro) (Pro) | **Edit a tile** |
| Save, switch or link Quick Controls panels to modes | **Saved panels** (TV Pro) |
| Create, edit or copy YAML for a camera tour | **Camera tours** (TV Pro) |
| Copy an action or bring in a Look or panel | **Design Studio** (TV recipes, Camera monitor, Starter YAML, Import a design) |
| Set up remote keys and buttons, volume or app updates | **TV settings**. Options depend on the TV app and edition. |
| Keep a web page on the TV | **TV settings → Pinned web pages** (TV Pro) |
| Check the household license | **Herald Pro** |

Cast speakers and the default voice live in the separate [Herald settings entry](#configure-cast-speakers). In Design Studio, [TV recipes](https://herald.tbrkr.co/recipes) build a remote key, two sensors with two cameras, a delayed chip change or [an answer from two rooms](STUDIO_RECIPES.md#reply) ([guide](STUDIO_RECIPES.md)), and **Camera monitor** builds two-camera monitor YAML with optional Follow motion ([modes](STUDIO_RECIPES.md#motion)). Copying YAML is free. You can also [preview Cinema, Quick Controls and a camera tour](STUDIO_RECIPES.md#cinema-starter) before linking a TV.

### Starter YAML

1. On the paired TV entry, choose **Configure → Design Studio → Starter YAML**. You’ll see an eight-second laundry card with this TV’s notification entity filled in.
2. For a camera instead, select one and choose **Continue**. Give each toggle its own card ID. Run it once to show a muted camera for up to 30 seconds, again to close it.
3. Copy the action into **Developer tools → Actions → YAML mode**, check the TV, then choose **Perform action**.

Opening it uses no imports. If the notification entity is missing or disabled, enable it and reopen. Keep the target, or the card can go to every TV. [Add buttons in Studio](CAMERAS.md#generate-the-yaml) · [Complete automations](../examples/automations.md)

### Test the TV connection

**Configure → Test connection** reads the TV’s status and shows the response time or a tip, versions, edition, permissions and the last good camera test. It sends nothing, opens no camera and skips ADB recovery. From 0.8.0, check **Android screen** and **Last connection issue** (a streaming box can be awake while the TV itself is off; after a failure the report is historical). For sleep problems, test with the TV awake and again with Herald open. A failed read gets one 3-second retry, and Herald never repeats a button or feed switch.

**LG webOS** shows **TV state** and **TV control** separately. If both say **Unavailable**, the media player is unavailable even when Herald is connected. **Not reported** means the receiver omitted that information.

Notifications work independently of those two capabilities. The notification entity can show **Unknown** until the first send. Try the [text notification](#send-your-first-message) and check the TV for the message. If the entity says **Unavailable**, open Herald on the TV and run **Test connection** again.

### Test a camera on one TV

Open **Settings → Devices & services → Herald** and choose **Configure → Test a camera** for your TV. Pick a camera and start with **Automatic** for a muted 12-second preview.

On LG webOS, **Compare supported routes** tries each transport for six seconds. To check a camera that slows down later, use **LG camera test**. Pick one playback mode or choose **Compare playback modes** to try Automatic, Protect and Quality in sequence. Each test uses automatic transport and runs for 30 or 60 seconds after playback starts. Start each mode separately. Automatic and Quality can interrupt the programme.

After each mode, tell Herald where the picture appeared, whether the programme kept playing and whether motion was smooth enough. Only complete, confirmed results can earn a recommendation. A picture drawn by the TV can still appear outside the card. If evidence is missing or a test ends early, try again.

If the TV switches to keyframes, the result shows how long it spent in that mode when the TV reports both parts of the test. You can still use Protect if the motion was acceptable. Herald prefers video over an image backup, then the mode that spent less time showing only keyframes. A backup can qualify if it supplied the first picture and kept playing for the full test.

**Use this setting** saves the recommendation for that camera on this TV. **Copy automation** shows a selectable YAML action for just that TV and camera. Running tests leaves [playback settings](#camera-playback-on-lg-webos) and automatic recovery history unchanged.

### Build an action in Studio

[Open the front door example](https://herald.tbrkr.co/editor?mode=yaml&ref=ha_docs), enter a TV’s notify entity and camera, and choose **View YAML**. Save **Button automation**, then run **Show on TV** in Developer tools. **Coming** creates a Home Assistant notification; **Clear from TV** removes it. [Guide](CAMERAS.md#generate-the-yaml) · [More examples](EXAMPLES.md#find-an-example)

| Try | How | Needs |
|---|---|---|
| **Text on its own** | In **Show card**, **Show monitor** or **Save Look**, open **Style**, for example `style: {title_text_scale: 115, button_font_weight: medium}`. **Set chip** takes three chip settings; **Save Look** all four roles. [Typography](STYLES.md#individual-typography) | Pro |
| **A light effect** | [Preview Marquee](https://herald.tbrkr.co/editor?ref=ha_docs#look.marquee); **Background light → Speed → Still** stops it and **Buttons** compares five Pro finishes. [Aurora Glass](https://herald.tbrkr.co/editor?ref=ha_docs#look.aurora-glass) moves light over the picture: set **Main color** and **Highlight color**, compare Daylight and Night. [Quiet reminder](EXAMPLES.md#try-moving-light-and-buttons) | Pro |
| **Move the artwork** | **Glass Orchid** with **Effect X**/**Y** 50, **Effect size** 360%, **Effect strength** 40%. -1 restores an axis. [Glass Looks](STYLES.md#glass-looks) · [YAML](EXAMPLES.md#move-the-artwork) | Pro |
| **A ticker or motion** | Select **On Air** with a blank title for a full-width scrolling message. **Style** sets how cards enter, leave or change camera. [Ticker recipe](../examples/home-assistant.md#run-a-full-width-ticker-along-the-bottom) · [Motion](STYLES.md#card-motion-and-the-on-air-ticker) | |
| **A pattern or stripe** | **Pit Lane**, **Pink Press**, **Lunar Tide** or **Mint Grid** with **Compare with Free**, or `look: mint-grid` / `style: {pattern: grid, stripe: right}`. [Draw a tile or use a picture](STYLES.md#draw-or-import-a-pattern) with **Pattern layout → Single**, **Pattern X**/**Y** and **Pattern size** 40-600%. [Examples](EXAMPLES.md#try-the-new-looks) | 0.8.0+, [settings](STYLES.md#patterns-and-stripes) |

Set **Look** to a preset such as `aurora-glass`, or a saved Look’s exact name or ID (the ID if names repeat). Its effect is `aurora_glass` with an underscore. [All Looks](STYLES.md#named-looks). If asked to update, choose **Use Free settings** in Studio and copy a new code.

### Import or share a Studio design

1. In [Design Studio](https://herald.tbrkr.co/editor?ref=ha_docs), choose **Apply or share → Copy design code**, or **Copy theme code** in the [theme gallery](https://herald.tbrkr.co/themes).
2. Choose **Configure → Design Studio → Import a design**, paste the code and choose **Review design**.
3. Review the Look or pick a local entity for each control, confirm, then select **Apply to this TV**. A new panel replaces the current one.

Free includes one Studio import for the whole Home Assistant installation, with 24 hours to adjust that design on the same TV. Pro on the TV removes the limit and adds custom gradients and **Design Studio → Share a design**. [Full policy](QUICK_CONTROLS.md#free-import-and-custom-look-policy) · [Import and sharing guide](QUICK_CONTROLS.md#design-a-layout-in-your-browser)

Short theme codes need an online lookup. Telling Herald whether an import worked is optional and asked each time. [Privacy](PRIVACY.md#design-studio-and-the-theme-gallery)

### What the integration provides

Each paired TV gets a notification entity, a remote button event entity and sensors for screen state, sound, overlay permission, quiet time and recent cards or audio.

| Control | Entity |
|---|---|
| Clock, Do Not Disturb and HUD | `switch.<tv>_clock`, `switch.<tv>_do_not_disturb`, `switch.<tv>_hud` |
| Announcement volume and chime | `number.<tv>_announcement_volume`, `switch.<tv>_announcement_chime` |
| Attached speaker volume and night policy (discovered when `speaker` is in `outputs`) | `number.<tv>_speaker_volume`, `select.<tv>_speaker_at_night` |
| Viewing mode control and effective mode (discovered when `viewing_v1` is true) | `select.<tv>_viewing_mode`, `sensor.<tv>_viewing_mode` |
| Last card state | `sensor.<tv>_last_card` |
| Chip visibility and screen dimming | `select.<tv>_chip_visibility`, `number.<tv>_screen_dim` |
| Video decoder | `select.<tv>_video_decoder` |
| TV app version and updates | `update.<tv>_herald_app` |
| TV power, playback, position and volume ([details](#tv-state-and-control)) | `media_player.<tv>` |
| Remote shortcut state | `binary_sensor.<tv>_remote_shortcut` |
| Pause remote shortcuts | `switch.<tv>_pause_remote_shortcuts` |
| [Pinned web pages](#pinned-web-pages) (TV Pro, one set per page) | `switch.<tv>_<page>`, `select.<tv>_<page>_position`, `number.<tv>_<page>_width` |

- **Attached speaker.** The two speaker entities appear when the TV reports a separate speaker output.
- **Viewing mode.** The select sets the mode. The sensor shows the one in effect, such as `normal` while **Auto** is selected. In **Guest**, choose **Normal** there before you pick another mode.
- **Last card.** `sensor.<tv>_last_card` reports the latest card ID as its state. From integration `0.15.0`, its `state` attribute is always the card lifecycle (`showing`, `ended` or `skipped`), and `visible` is `true` while `state` is `showing` and `false` otherwise. Image and video progress appear separately in `media_state` (`shown`, `playing` or `failed`) and `media_kind` (`image` or `video`) without changing `state` or `visible`; `reason` and `category` are included when reported. To toggle a specific card from a dashboard button or remote key reliably even when other cards appear, use `toggle: true` on `herald.show_card` (`0.15.0+`) instead of checking `sensor.<tv>_last_card`.
- **Restarts.** A reboot or update clears the TV’s cards and monitors, including the HUD monitor: restore them on `herald_event` type `receiver.started`, which also fires when Home Assistant first reaches the TV. `webrtc` monitor feeds reconnect after a Home Assistant restart.
- **Chips.** If `chip_actions_v1` is true on the screen-state binary sensor, the TV supports chip actions, reminder windows, focus and tooltip styling. Send plain chips to older TVs.
- **Style.** Home Assistant checks `style_v2` and prompts you to update before sending `camera_header`, `live_badge`, `camera_buttons`, `wall_labels`, `media_fit`, `padding`, `image_position`, `max_lines`, `text_align`, `progress_bar`, `chip_size`, `chip_padding`, `chip_gap`, `clock_pill`, `clock_date`, `clock_seconds`, `chip_max_visible`, `chip_layout`, `hud_close_visibility: never` or `hud_on_card`.
- **Offline.** After 15 minutes without an answer from a TV that was on, a repair reports whether the TV is offline or Herald isn’t answering, can request an ADB restart, and clears when the TV answers. For TVs that lose power when off (projector, USB port, smart plug), choose **Disable offline warnings for this TV** there or in **Configure → TV settings → Offline warnings**.
- **Overlay.** When `overlay_allowed` is false, **Overlay permission is missing** appears. With ADB updates on, its fix grants `SYSTEM_ALERT_WINDOW` and flushes `appops`. On Fire TV, start receiving and pair first. See [Amazon Fire TV](SETUP.md#amazon-fire-tv).

#### Updates and recovery

**Samsung Tizen and LG webOS.** The update entity reports the installed TV version. The [Samsung and LG installers](SETUP.md#automatic-tv-updates) warn before any reinstall that could lose original Free limits and update eligible TVs daily by default (opt out per TV under **Automatic TV updates → Turn off**). Home Assistant Marketplace or HACS updates the integration separately.

**Android TV and Fire TV.** For a sideloaded app, enable debugging on a trusted network and open **Configure → TV settings → TV app updates (ADB)** on that TV’s entry. Select **Allow Home Assistant to update this TV over ADB** and choose your connection mode. Debugging alone, remote buttons and shortcut recovery do not grant update permission. Google Play updates its own edition.

- **Classic network debugging (TCP port 5555).** Leave **ADB private key path** blank to create `/config/.storage/herald_adbkey` (or reuse a trusted key such as `/config/.storage/androidtv_adbkey`) and compare the MD5 fingerprint with the **Allow USB debugging?** prompt on the TV.
- **Wireless debugging (Android 11+, integration `0.15.0+`, pairing code and TLS).** Requires Wi-Fi (Android turns Wireless debugging off on Ethernet). Choose **Wireless debugging**, then enter the pairing port and 6-digit code from **Developer options → Wireless debugging → Pair device with pairing code** on the TV. The code is used once and never saved. Home Assistant finds the current Wireless debugging port automatically over mDNS (`_adb-tls-connect._tcp`, pinned to the paired TV’s device ID and address) and connects over TLS 1.3. If Home Assistant cannot receive mDNS (for example, in a container without host networking or on another subnet), enter the current port shown under **IP address & Port** manually. Android may turn Wireless debugging off after a TV restart or Wi-Fi change and assigns a new port when it turns back on; turning Wireless debugging back on lets mDNS reconnect (or enter the new port in the **Home Assistant cannot use ADB** repair). By default, Android revokes ADB keys that have not connected for 7 days, so turn on **Disable adb authorization timeout** in Developer options to avoid having to re-pair after quiet weeks.

1. Leave **Keep Herald updated daily, including prereleases** checked to follow the latest official release. This defaults to on for existing TVs with ADB update permission too. Home Assistant checks about a minute after setup or restart, daily after that and in an hour if the TV is offline or a download fails. An update waits while Herald shows a card, camera, HUD or pairing code or plays a sound. It looks again every 10 minutes and installs after 24 hours at the latest. Updates restart Herald. An installation already sent to Android may finish.
2. For manual updates only, clear the daily option. You can do this while the TV is offline. **Install** on `update.<tv>_herald_app` still works and targets the integration version. **APK edition for manual installs** lets you switch editions or select one for an older TV that cannot report its edition.

Automatic installs always keep the reported Standard or Remote shortcut edition and require a newer version. Home Assistant skips Google Play, the separate Remote Keys add-on, unknown editions and versions you skipped in Home Assistant. The update entity links to the release and reports `automatic_update_status` and `next_automatic_check` when available. An `attention` result means you should check the ADB connection, authorization or package before the next daily attempt.

For both methods Home Assistant checks the paired TV identity over pinned HTTPS, verifies the official APK’s SHA-256, package, version and pinned signing certificate, then updates the installed app over local ADB. It checks the installed checksum and confirms the TV identity, version and edition again after the restart. If you use **Remote buttons (ADB)**, Home Assistant pauses button monitoring during the transfer and resumes it afterward.

**Restart Herald over ADB if it stops answering** is on with ADB updates: after 2 minutes without a reply from a TV that was on, Home Assistant can restart Herald, at most every 15 minutes (see device diagnostics). If ADB fails while the TV is online, run the **Home Assistant cannot use ADB** repair to accept **Allow USB debugging?** (classic mode) or turn Wireless debugging back on and optionally update its manual port (Wireless debugging mode). **Google Play TVs with the Herald Remote Keys add-on** get **Remote shortcut recovery (ADB)** instead, which only lets the **Remote shortcut is off** repair turn the add-on back on (using either classic network debugging or Wireless debugging). Home Assistant never installs apps there and tests ADB only when you turn it on or run the repair; Google Play or you update the [add-on](SETUP.md#herald-remote-keys-add-on).

<details>
<summary>Remote shortcut sensor, pause switch and the <b>Remote shortcut is off</b> repair</summary>

`binary_sensor.<tv>_remote_shortcut` turns on when Android enables and connects the shortcut (Remote shortcut edition, or Standard or Google Play with the [add-on](SETUP.md#herald-remote-keys-add-on)). Attributes: `provider` (`builtin` or `addon`), `enabled`, `bound`, `paused`, `filter_reason`, `active` (active learned keys) and `keys`. It can be **on** with `filtering: false` while letting buttons through. **Pause remote shortcuts** (`switch.<tv>_pause_remote_shortcuts`) matches the TV’s [Remote](SETUP.md#pause-remote-shortcuts) setting, keeps assignments and Accessibility, and suppresses shortcut repairs. ADB button monitoring has separate controls.

If a configured shortcut or key stays disconnected for 2 minutes with the TV on, Home Assistant raises **Remote shortcut is off** (for the add-on, only once it has seen it connected or Herald keeps learned keys). The ADB fix needs ADB updates or recovery on and proof the current add-on connected (someone agreed to its disclosure). It reads the reported provider, finishes without ADB if the shortcut is already on, otherwise turns on **Herald** or **Herald Remote Keys** in Accessibility over local ADB (other services stay on) and checks for up to 8 seconds that it is enabled and connected. If nobody agreed to the add-on’s disclosure, open **Herald Remote Keys** on the TV and choose **Agree**; ADB can’t. **Cannot reach the TV over ADB** means check debugging on the TV: for classic mode, confirm network debugging is on and accept **Allow USB debugging?**; for Wireless debugging, confirm the TV is on Wi-Fi with Wireless debugging on (and re-pair or update the manual port under **Home Assistant cannot use ADB** if needed), then retry. Each key assigned to Home Assistant gets a button event entity, unavailable while the TV stops offering remote keys (for example after removing the add-on).

</details>

#### Quick Controls

Open **Configure → Quick Controls** and select entities in HUD order: lights, switches, fans, thermostats, cameras, locks, covers, alarm panels, media players, numbers, selects, scenes, scripts, buttons or read-only sensors. With Pro you can also add vacuums, valves, timers, automations, humidifiers, water heaters and people. On Free those show their state with a **Pro** badge.

| | Free | [Herald Pro](https://herald.tbrkr.co/#pro) |
|---|---|---|
| Entities | 2 on New Free or 3 on Original Free, in a row or column | Up to 10 |
| Panels | One current panel | [8 saved panels](QUICK_CONTROLS.md#saved-panels), with mode links and manual selection |
| Appearance | `square`, `tile`, `icon`, `chip` or `compact`, with a `scrim` or floating dock | Adds filled `quick_control` cards, a two-column `grid`, optional `look`, `radial` and `paged` layouts, custom `panel` docks, room titles, a clock, slide animations and 74 more Looks |
| Hold **OK** | | Adjust brightness, fan speed, temperature, volume, position or source in a grid, and [on any layout](QUICK_CONTROLS.md#a-second-action-on-one-tile) change HVAC mode or skip tracks |

**Configure → Edit a tile** changes one tile in a form: its name, icons, colors, size, arrow step and what **OK** does, such as a script or a [Herald action](QUICK_CONTROLS.md#safety-confirmations--custom-tap-actions). With Pro it can also show a [picture or a small graph](QUICK_CONTROLS.md#pictures-and-graphs-pro).

A `camera` tile opens a `viewport` monitor via `herald.show_monitor`. Pressed again, it puts the remote on that camera. `quick_controls_overrides` sets icons (`icon_on`, `icon_off`), actions (`tap_service`, `tap_target`, `tap_label`), step sizes, confirmations, and the camera’s Look and time limit (`camera_look`, `camera_close_after`). Unlocks, garage doors, gates and code-free arming need two **OK** presses. [Quick Controls guide](QUICK_CONTROLS.md)

#### Pinned web pages

Keep a clock, a weather map or a dashboard on the TV and turn it on and off like a light. This needs Pro on the TV and TV app `0.12.0` or later (Samsung `0.5.0`, LG `0.3.0`). If the TV app is too old, the step asks you to update it.

1. Open **Configure → TV settings → Pinned web pages → Add a page** and enter a name and the page’s address. A TV holds four pages.
2. Turn on the page’s switch on the TV’s device page.
3. Choose one of nine positions and a width from 20 to 60% of the screen. A page that is showing changes right away.

- **How many at once.** A TV with enough memory shows three pages at once. TVs with little memory and earlier TV apps show one. When there is no room for another page, the one you turned on first turns off.
- **The remote stays with your program.** A pinned page never takes the remote, so Back doesn’t close it. Turn off its switch instead. The switch also goes off when another app or card closes or replaces the page.
- **Restarts.** Pages that were on come back after the TV or Home Assistant restarts, in the order you turned them on.
- **Screen off.** A page never turns the TV on. It appears once the screen is on.
- **Sign-ins.** The TV opens the page without your browser’s sign-ins. Don’t use an address with a password or access token. Home Assistant leaves the address out of entity attributes, logs and diagnostics.

To show a page for a moment instead, use `web` in `herald.show_card`. [Web cards](API.md#web-cards)

#### TV state and control

Every paired TV has a free `media_player.<tv>`. Its availability depends on TV state or control support. The installed apps appear in `source_list` when the TV shares them. [Check LG webOS support](#test-the-tv-connection)

| Edition | What it adds |
|---|---|
| **Remote shortcut** | The current app (`app_id`, `app_name`, `sensor.<tv>_current_app`), playback state, title, artist, album, duration, position (`sensor.<tv>_now_playing`) and proxied JPEG artwork. Some apps hide metadata under DRM or ignore commands in custom players. |
| **Standard** (`edition: standard`), **Google Play** (`edition: play`) | No Usage Access or Notification Access, so neither extra sensor. The media player, app list, Pro app launch and `AudioManager` controls remain. |
| **Pro on any edition** | Playback controls, `select_source`, deep links (`play_media`), `herald.launch_app` and `herald.media_command`. Free keeps state and artwork; control calls return a Pro requirement. Supply `package` only to control one app; if that session is gone, the command fails instead of affecting another app. |

**Volume and mute** start off. Android may ignore them without infrared or HDMI-CEC volume, even with `volume_fixed: false`. To allow them, turn on **Configure → TV settings → Volume and mute → Allow volume and mute commands from Home Assistant**. `herald.media_command` still offers `volume_up`, `volume_down` and `mute`.

**Turn on and off** (Pro) uses the same [TV entity, MAC address and ADB connection](#turn-the-tv-on-for-a-card) as cards that turn the TV on. The buttons appear only when Home Assistant has a way to do it. A TV that can be turned on stays available while it’s off and shows **Off**.

**Seek and exact volume** (Pro) appear when the TV reports `can_seek` or `volume_set_supported`. Exact volume also needs **Allow volume and mute commands from Home Assistant**. If the TV doesn’t take the command, the action fails and says why.

**Series, season and episode** come from the app that plays. If the app leaves something out, Herald fills it in from the launcher’s Watch Next row, but only for the app on the screen and never for the play state or position.

#### Check app and playback access

Current app and Now playing use the paired connection; MQTT, Accessibility and Pro don’t unlock them.

1. Run **Test connection** and check the edition and access rows. On Standard, [switch to Remote shortcut](SETUP.md#updating-herald) and reload the entry once the TV reconnects.
2. On the TV, open **Herald → Setup → Current app** (Usage access) and **Now playing** (Notification access), choose **Open settings** and select Herald, or look under **Special app access**.
3. Play a video, wait about 30 seconds for the next poll and test again. Local inputs and some apps expose no media session.

| What you see | What to check |
| --- | --- |
| **Allowed** with no app or session | Start playback in an app, then test again. |
| Current app is `unknown` | If `usage_stats_allowed` is true, switch apps with the screen on. |
| Now playing is `unknown` and the player is `on` | If `notification_listener_connected` is false, check Notification access. |
| **Allowed · waiting** on TV | Android hasn’t connected the listener. Reopen Herald. A missing `notification_listener_allowed` on an older TV means unknown. |
| The player is `idle` with a connected listener | No active playback. Try another app. |

Hidden settings? With ADB updates, use the `usage_stats_missing` and `media_listener_missing` repairs; otherwise run `adb shell appops set --user 0 co.tbrkr.herald GET_USAGE_STATS allow` and `adb shell cmd notification allow_listener co.tbrkr.herald/co.tbrkr.herald.TvStateNotificationListener`. For help, share only the TV model, Android version, Herald versions and access results.

### Actions

| I want to… | Use |
|---|---|
| Show a notification, image, video, Metrics card or dashboard | `herald.show_card` with `audio_focus` and `look`. [Herald Pro](https://herald.tbrkr.co/#pro) adds `metrics` and `web` with `lovelace_path`. The TV WebView opens without signing in, so dashboards need a trusted-network login bypass. [Doorbell automation](../examples/home-assistant.md#show-the-porch-camera-when-the-doorbell-rings) |
| Keep one or more cameras on screen | `herald.show_monitor` and `herald.focus_monitor` · [Camera monitors](#camera-monitors) |
| Move an open camera to another TV (Pro) | `herald.move_camera` · [Move a camera](CAMERAS.md#move-a-camera-to-another-tv) |
| Choose Cinema or send a temporary playback signal | `herald.set_viewing_mode` and `herald.set_viewing_context` · [Viewing modes](#viewing-modes) |
| Change TV announcement volume, chime, DND or speaker settings | `herald.set_audio` (explicit TV target required; admin or `POLICY_CONTROL` on every target TV entity; 5 visible fields plus collapsed **Attached speaker** section) |
| Use a saved Quick Controls panel | `herald.select_quick_controls_panel` · [Panel automation](QUICK_CONTROLS.md#saved-panels) |
| Start, pause, resume or stop a saved tour | `herald.run_camera_tour` · [Saved tours](CAMERAS.md#saved-camera-tours) |
| Switch a monitor to another camera (Pro) | `herald.select_monitor_feed` with the monitor’s ID and the feed position, starting at 0 |
| Let motion choose the camera (Pro) | The [Follow motion](#follow-motion) blueprint. It calls `herald.follow_motion`, which returns to the home camera or closes the monitor after the quiet period. |
| Clear a card or monitor | `herald.clear_card` with its ID, a category or all cards |
| Acknowledge a reminder or show a countdown | `herald.set_chip` with `button`, `countdown_until` or `timer_entity` for a `timer.*`. [Actionable reminder](../examples/home-assistant.md#acknowledge-a-reminder-in-the-hud) |
| Show a status until it changes | `herald.set_chip` and `herald.clear_chip` · [Garage door example](../examples/home-assistant.md#keep-a-garage-status-chip-visible-until-the-door-closes) |
| Open or close the HUD | `herald.set_hud` · [On-demand clock and cameras](../examples/home-assistant.md#open-the-tv-status-overlay) |
| Change a TV’s Quick Controls panel (Pro) | `herald.set_quick_controls` with `appearance`, `position`, `layout`, `dock` or [panel details](QUICK_CONTROLS.md#change-the-panel-from-an-automation) |
| Show a clock, adjust night hours or tint the program | `herald.set_display` · [Clock and chip example](../examples/home-assistant.md#put-a-clock-beside-a-status-chip) |
| Speak text or play a recording | `herald.announce` · [Dinner button](../examples/home-assistant.md#call-everyone-to-dinner-from-a-dashboard) · [Voice note](../examples/home-assistant.md#play-a-recorded-voice-note) |
| Play a sound or stop TV audio from Herald | `herald.play_sound` or `herald.stop` |
| Reuse a card style | `herald.save_look` and `herald.delete_look` · [Looks and buttons](STYLES.md#named-looks) |
| Restore a TV’s settings | `herald.restore_settings` with one of the last three snapshots. |
| Launch a TV app or open a deep link (Pro) | `herald.launch_app` with `package`, `uri` or both |
| Control playback, volume or navigation (Pro) | `herald.media_command` with `command` (`play`, `pause`, `play_pause`, `stop`, `next`, `previous`, `volume_up`, `volume_down`, `mute`, `home`, `back`) and optional `package`. Home and Back need Remote shortcut or the Herald Remote Keys add-on with Accessibility on. The response has `confirmed` for each TV. It is `false` when Android only took a system key and Herald can’t tell whether a player reacted. |
| Create a short-lived remote pairing invite | `herald.create_pairing_invite` for one paired TV (`device_id`) with `role` (`sender`, `household`, `manager` or `admin`), optional `client` and optional `ttl` (`30`-`600` seconds, default `300`). Returns the one-time `hi_…` secret, opaque `id` and verified TLS fingerprint. |
| Revoke pending remote pairing invites | `herald.revoke_pairing_invites` for one or more TVs, with an optional 8-hex `invite_id`, or none to cancel all pending invites |
| Collect diagnostics on demand | `herald.collect_diagnostics` · [Sharing diagnostics](#sharing-diagnostics) |

**Choose a target.** Use the TV’s notify entity or device, and Cast speakers in `speakers`. With no targets, visual actions go to every paired TV. The other TVs don’t wait for one that Home Assistant already lists as unavailable, with or without targets. Without targets, that TV gets one second to answer. Announcements, sounds and spoken cards go to every TV and configured speaker (with fail-closed Guest privacy checks when speech is inferred from a speaking category). Audio, viewing, panel selection and tour actions (`herald.set_audio`, `herald.set_viewing_mode`, `herald.set_viewing_context`, `herald.select_quick_controls_panel`, `herald.run_camera_tour`) always require explicit TV targets. **Doorbell replies:** to let one room answer for everyone, use [One reply across TVs](CAMERAS.md#one-reply-across-tvs) in either doorbell blueprint, or [claim and confirm the press](HA_ACTIONS.md#one-reply-across-tvs) in a custom listener. [Speech timing, speaking categories, Cast volume, retries and delivery results](HA_ACTIONS.md)

<a id="over-a-free-limit"></a>
**Over a Free limit.** From integration `0.15.0`, a request that asks for more than Free allows on a TV is shown as far as it fits, and the automation carries on.

- **Buttons.** A card or monitor with too many buttons keeps the first ones, in your order. A monitor always keeps Dismiss. Buttons for single cameras are left off.
- **Cameras.** A rotating monitor shows its first camera. A timed wall is turned with the remote. A wall that asks for more cameras at once than fit shows that many on each page.
- **Chips.** A status chip or control chip beyond the limit is not added. The chips the TV has stay.

The response says what was left out for each TV, for example `trimmed: [{kind: buttons, left_out: 1}]`. The kinds are `buttons`, `camera_buttons`, `rotation`, `timed_pages`, `wall_cameras`, `chips` and `quick_controls`. A chip that was not added also has `skipped: free_limit`. Under **Settings → System → Repairs**, Home Assistant shows one repair for each kind of limit, naming the first TV and action that met it. Select **I changed the automation** to remove it. It returns only when the limit is met again, and it goes when every TV has Pro.

A TV with the [original Free limits](MIGRATION.md#keep-your-original-free-limits) is cut to those limits, never below them. What Free has no shorter form for still returns an error and gets a repair of its own, for example `preload: all`, a `delivery` that waits for playback, `herald.launch_app`, `herald.media_command` and `herald.set_quick_controls`. `herald.save_look` and `herald.restore_settings` return their error only.

<details>
<summary>Direct URL headers, animated GIFs and the focus ring</summary>

- **Headers.** A `headers` map works for direct `image.url`, `video.mjpeg`, `video.snapshot`, `video.preview.url` and `herald.show_monitor` `mjpeg` and `snapshot` sources, for example `Authorization: Bearer ...` or `X-API-Key: ...`. Camera entities get signed proxy URLs automatically. Logs and diagnostics omit header values.
- **GIFs.** Send an animated GIF with `herald.show_card` using `url`, `path`, `media`, `key` or `data`. Android 9+ plays it and pauses while hidden; Android 8 shows the first frame. Limits: 120 frames, 1920×1080 pixels, 2 MiB per upload or fetch, 1 MiB inline base64.
- **Remote focus.** Set `style.focus_ring` to `normal` (default), `strong` or `large` in `herald.show_card`, `herald.show_monitor`, `herald.save_look` or `herald.set_chip` for a thicker double-contrast outline and slight lift. In the HUD, `normal` already draws the `strong` ring.

</details>

### WebRTC cameras

For cameras without a stream URL, such as Ring and WebRTC-only Nest cameras, Home Assistant can negotiate WebRTC through the paired TV connection. The TV must list `webrtc` in `video_transports`. Cloud cameras still need internet access.

Set `transport` inside a card’s `video` or on a monitor source. With `auto`, a timed card can include an image backup. If the TV supports `stream_push_v1` and `fallback`, Home Assistant can send JPEGs over the paired connection even when the TV can’t reach Home Assistant.

| Value | How it connects |
|---|---|
| `auto` (default) | Try a direct stream, then WebRTC. Short cards can also try Home Assistant HLS or MJPEG. TVs that support JPEG push can use it as a last resort. |
| `stream` | Require a direct stream source. |
| `webrtc` | Require WebRTC (refused if not listed). Can start faster on cameras that support both. |
| `push` | Require outbound JPEG push over the paired `:7979` API (`stream_push_v1`). Works on `herald.show_card` and `herald.show_monitor` without inbound firewall rules. |
| `hls`, `mjpeg` or `snapshot` | Use Home Assistant HLS, its signed MJPEG proxy or refreshed stills with `herald.show_card` only. |

Signed proxy URLs last the card duration or `sticky_cap` (15 minutes to 24 hours) and can expire after inactivity or a restart, so unlimited sticky cards (`duration: 0`, `sticky_cap: 0`) and monitors should use direct streams, WebRTC, `push` or local `mjpeg:`, `snapshot:`, `whep:` or `url:` sources. `auto` relays unsupported schemes, `localhost`, loopback, Home Assistant’s app network (`172.30.32.0/23`) and dotless names such as `ccab4aaf-frigate`; use `transport: stream` if the TV can resolve them.

| TV | Camera notes |
|---|---|
| Android TV, Fire TV | Direct streams, WebRTC, WHEP, MJPEG and snapshots (no `push`). Hardware decoding with software fallback (`select.<tv>_video_decoder`). |
| Samsung Tizen 9.0+ | Direct HTTP/HLS, `rtsp://` and pinned `rtsps://` (remuxed on the TV), WebRTC, WHEP, `push`, MJPEG and snapshots. Camera framing (`camera_crop_v1`). |
| Samsung Tizen 4.0-8.x | As above, but WebRTC and WHEP go through Herald’s own bridge where the TV has no browser engine, with `fallback.push` as backup. Reports `camera_crop_v1: false`, so `streams[].crop` is ignored. |
| LG webOS | Direct streams, WebRTC, WHEP, `push`, MJPEG and snapshots. Camera framing (`camera_crop_v1`). Software H.264 on webOS 23 and later, where the TV passes Herald’s decode check (`video_decoders`, `soft_h264`). |

### Camera playback on LG webOS

LG’s own video player takes the TV’s main video output. The programme behind the camera then turns black, while its sound may go on. Herald has two other ways to show live video:

- **Herald decodes the video itself.** On webOS 23 and later, where the TV passes Herald’s decode check, it can do this for H.264 from `rtsp://` cameras and WebRTC. The TV’s video outputs stay with the programme. Of a stream that is too heavy for the TV it shows only the key frames: one picture a second if the camera sends a key frame every second, one every four seconds if it sends one every four.
- **LG’s player on the TV’s second video output.** This also covers H.265, and HLS or MP4 addresses. Herald asks for it only on a TV that reports its video outputs. While a programme plays it does so once the TV has shown that it honors the request, or when nothing else can show the camera. In our emulator tests on webOS 24, the programme sometimes covered the camera’s picture. Herald goes on to the next way when the TV reports this. To avoid it, use an H.264 `rtsp://` or WebRTC stream, or **Protect current playback** with an image source.

Both are silent. On supported LG TVs, Herald tries to show a camera without taking over the programme's video output. Results depend on the TV, its firmware, the camera stream and the app playing underneath.

For the best result, choose an H.264 stream of 1920×1080 or less, usually the camera’s second stream, and set the key frame interval (I-frame or GOP) to 1 or 2 seconds in the camera’s settings. At 10 seconds, live view on LG fails.

To choose how a TV plays cameras, go to **Settings → Devices & services → Herald** and open **Configure → TV settings → Camera playback (webOS)** for that TV.

An explicit `webos_playback` in the action takes priority over a saved camera choice, followed by the TV default. To return to the default, use **Forget a camera setting** here and select one camera or all cameras. Deleted cameras appear as numbered **Removed camera** entries so you can free one slot at a time. Forgetting camera settings keeps automatic recovery history. Clearing recovery history leaves saved choices in place.

- **Automatic** looks at what the TV is showing. With nothing playing it uses LG’s player. Over a programme it uses the two ways above, then the images of a backup. If none of them can show the camera, LG’s player is used and the programme may turn black. A timed alert can switch to **Backup view** if video never starts or freezes. **Last seen** marks a still.
- **Protect current playback** never uses LG’s player. Herald decodes H.264 itself where the TV can, and shows JPEG push, MJPEG or snapshots otherwise. The action fails if Herald finds no such source while it prepares the card. A card that is on the screen when its camera stops stays there and says that the live view is unavailable. Some apps may still pause or hide the alert.
- **Prefer video quality** asks for LG’s player even over a programme or when Automatic has learned to start with images. A backup can still take over.

On some LG TVs, starting LG’s player at low resolution can put the picture outside the card. For a single muted H.264 WebRTC or WHEP camera, **Automatic** and **Prefer video quality** can show the first pictures in software while waiting for a higher resolution. If the stream stays small, Herald can keep it in the card this way for the entire alert. When LG’s player takes over, the programme behind the card may turn black.

LG’s player is still used for cards with sound when nothing is playing, for camera walls and monitors, and, when the camera has no image backup, on TVs that cannot decode the video themselves.

Saved Home Assistant tours use each TV’s playback setting. For one `herald.show_card` or `herald.show_monitor` action, set `webos_playback` to `auto`, `protect` or `quality` alongside `entity_id`. With `protect`, use a camera entity or image source. A direct `rtsp://` or WHEP address works once the TV has shown that it can decode H.264 itself. Other video addresses, the `hls` transport and `decoder: hardware` are rejected, and so are video addresses in a monitor.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: front_door
  title: Front door
  webos_playback: protect
  video:
    camera: camera.front_door
  style:
    duration: 12
```

**Adaptive image recovery** is off by default. Turn it on to let Automatic start a camera with images after two video failures with a working backup on this TV. It can try video again after 30 minutes. History expires after six hours, clears on restart and can be reset in **Camera playback (webOS)**.

Alerts, monitors and tours share **two push feeds per TV**, each limited to two minutes per attempt. A backup can wait up to 15 seconds for a free slot. Set `max: 2` to page through a wall, or `max: 1` if another alert needs a feed. For longer views or more feeds at once, use `mjpeg:` or `snapshot:` URLs the TV can reach. [Compare routes on your TV](#test-a-camera-on-one-tv).

### Start Herald on LG after a restart

LG doesn’t start Herald when a Developer Mode TV turns on. If the TV is also set up in Home Assistant’s **LG webOS TV** integration, the Herald integration asks it to open Herald quietly whenever the TV is on and Herald isn’t answering. Nothing appears on screen, and the receiver starts in the background. You don’t need the installer or a blueprint for this.

- The TV needs Herald `0.2.5` or later. Home Assistant remembers the version from the last time the TV answered, so the TV has to connect once after you update.
- Home Assistant matches the two integrations by the TV’s address. If they use different addresses, choose the TV under **Configure → TV settings → Start Herald on LG**. You can turn the feature off for a TV there too.
- Home Assistant tries up to three times each time the TV turns on, then waits for the next power-on. The **stopped answering** repair also tries once when you select **Submit**.
- This hasn’t been tested on a physical LG TV yet, so it may behave differently by model and firmware.

### Turn the TV on for a card

Set `wake: true` on `herald.show_card` or `herald.show_monitor`. A TV that is already on stays as it is.

```yaml
action: herald.show_card
data:
  title: Front door
  message: Someone is at the door
  wake: true
  turn_off_after: true
```

Home Assistant tries these in order:

1. An Android TV that still answers in standby turns its own screen on. This needs TV app `0.12.0` or later (`screen_wake_v1`).
2. The TV’s entity in another integration. Home Assistant finds it when **LG webOS TV**, **Samsung Smart TV**, **Android TV Remote** or **Android Debug Bridge** uses the same address as Herald. LG and Samsung entities can turn a TV on only if that integration is set up for it.
3. A Wake-on-LAN packet to the TV’s MAC address. Turn on network standby or Wake-on-LAN in the TV’s own settings for this.

Choose another entity, or enter the MAC address, under **Configure → TV settings → Power**. Home Assistant then waits up to 60 seconds for Herald to answer. If one TV can’t be turned on, the others still show the card. A TV that was off when Home Assistant started has to be on once before Herald can turn it on.

**Turning it off again.** The TV stays on unless you also set `turn_off_after: true` on the card. The card has to close by itself, so it can’t have `duration: 0`. Herald turns the TV off only when all of this is true:

- This action turned the TV on, and Home Assistant saw it off before.
- The card has closed by itself, and Herald shows and plays nothing else.
- Nothing plays, and the app on the screen is the one from right after the TV turned on.
- Nobody pressed a Herald button, and no other Herald action used the TV in the meantime.

If anything is unknown, the TV stays on. Herald looks again for up to 30 minutes, and a restart of Home Assistant ends the check. The reason is in the Home Assistant log at info level.

| TV | Turning off after a card |
|---|---|
| Android TV and Fire TV | Needs the Remote shortcut edition with [app and playback access](#check-app-and-playback-access), and [TV app updates over ADB](#updates-and-recovery) set up. Only ADB shows whether somebody used the remote. The Standard and Google Play editions stay on. |
| LG | Turns off through its entity, and only from the Home screen. Herald can’t see every press of the TV’s remote, such as a volume button. |
| Samsung | Stays on. The TV doesn’t tell Herald which app is open. |

This hasn’t been tested on physical TVs yet, so it may behave differently by model.

### rtsps cameras

Herald 0.6.2+ plays `rtsps` (such as UniFi Protect) directly over TLS; older TVs use WebRTC, and a monitor plays it directly only if every target TV can. A camera entity with `verify_ssl` needs a trusted certificate naming the host; otherwise Home Assistant reads the certificate and the TV pins it, which supports self-signed cameras. For an `rtsps` URL you enter, the TV checks the certificate unless `verify_ssl: false`:

```yaml
action: herald.show_monitor
data:
  streams:
    - url: rtsps://192.0.2.10:7441/abcdef
      verify_ssl: false
```

The user running the action needs read access to every camera, including still `image` sources on cards, announcements and monitors.

#### If a camera does not play

1. Check live video in Home Assistant and fix the camera integration if it fails there. For Frigate, name the go2rtc stream after the camera or list it in `live.streams`, lighter substream first. With **Use Frigate-native WebRTC support**, another stream name can 404: Herald tries the `go2rtc` provider, or turn the option off, add a go2rtc alias or set the **RTSP URL template** to a LAN address (avoiding WebRTC’s H.265 limit).
2. Read the TV caption. After 3 failures in a row a repair names the camera, reason and fix, and clears when it plays.

| Caption | Usual cause |
|---|---|
| Can't find *host* · Can't connect to *host:port* · No answer from *host* | Only Home Assistant can look up the host · another network, a firewall or an unpublished port · the camera or network isn’t answering |
| Login refused · Stream not found | The address needs a user name and password · no stream at that path, such as a go2rtc stream with another name |
| Unsupported video format, Can't decode this video · Stream is missing its video setup · No picture from the camera | Try a substream with a codec and resolution the TV supports · H.264 or H.265 setup data is missing (try the go2rtc copy below) · connected, but video didn’t arrive in time |
| WebRTC connection failed, Home Assistant could not open the camera | The relay failed. Check the Home Assistant log. |
| Camera certificate not trusted · Secure connection failed | Self-signed, another host name or changed since Home Assistant read it ([rtsps cameras](#rtsps-cameras)) · the `rtsps` address answered without TLS: check the TLS port or try `rtsp` |

If the TV can’t reach the camera, set `transport: webrtc` so Home Assistant relays it, or try `hls` or `mjpeg` on `herald.show_card`. If H.265 fails over WebRTC, use the H.264 stream.

<details>
<summary>If video freezes or starts slowly</summary>

- **Decoder busy.** Live TV or another app may hold the decoder on Sony, MediaTek or Amlogic TVs. `auto` and `hardware` try hardware, then software; set `select.<tv>_video_decoder` or **Display → More options → Video decoder** to **Software** to skip the wait. `mjpeg:`/`snapshot:` sources and `transport: mjpeg`/`snapshot` need no decoder.
- **WebRTC stuck on a still.** A small UDP buffer (`rmem_max`) drops large keyframes. Lower the bitrate or put a lighter substream first. Slow local WHEP: see [local WebRTC startup](#local-webrtc-startup).
- **Missing H.264 or H.265 setup** (`sprop-parameter-sets`, common on Reolink NVR and go2rtc). Herald reads it from the video, waiting up to 10 seconds for a keyframe outside `timeout`, until a restart or failure. Check `last_camera` → `rtsp_setup`. If the video lacks it too, copy the stream in go2rtc (`front_fixed: ffmpeg:front#video=copy` under `go2rtc` → `streams` in Frigate); this also fixes malformed setup with go2rtc before 1.10.0.
- **Missing audio.** Herald retries muted and drops incomplete AAC tracks. Muted cards skip the audio request to Frigate’s WebRTC provider.
- **Backup view.** Timed camera alerts on Android TV can try Home Assistant MJPEG if a direct stream fails before the first frame. On [LG webOS](#camera-playback-on-lg-webos), a backup can also take over after video freezes. If the backup fails, choose **Retry** when available or send a new alert.

</details>

#### Local WebRTC startup

For a LAN-only WHEP feed on your own go2rtc server, removing the default STUN servers can speed startup. Merge this into that server’s `webrtc` section (not a Herald field), keep STUN or TURN if other clients cross networks, and compare time to first video. [go2rtc WebRTC settings](https://github.com/AlexxIT/go2rtc/blob/master/internal/webrtc/README.md)

```yaml
webrtc:
  ice_servers: []
```

<details>
<summary>Diagnose a slow or uneven camera</summary>

A wall’s first `playing` receipt means one cell showed video. Start with card events and diagnostics, then test cells with a generated numbered-motion video. On an authorized TV with ADB, set `log.tag.HeraldCameraPerf` to `DEBUG` before opening the test and restore it after. Compare one stream with a wall of the same source, codec, size and frame rate.

```sh
adb shell getprop log.tag.HeraldCameraPerf
adb shell setprop log.tag.HeraldCameraPerf DEBUG
adb logcat -v brief -s HeraldCameraPerf:D
# If the saved value was empty, restore it after closing the fixture.
adb shell "setprop log.tag.HeraldCameraPerf ''"
```

In Home Assistant, set `logger.set_level` `custom_components.herald.camera_performance: debug` and restore it after (`notset` restores inheritance). Follow one page, slot and attempt: offer and answer, packets, complete, decoded and presented frames. Origin 0 or null means unavailable, 1 browser frame callbacks, 2 browser playback quality, 3 Media3 releases; all end before scanout and are limited by sampling. Match relayed WebRTC rows by digest and attempt, each on its own monotonic clock. If only the wall stutters, reduce `max` or use a lower-resolution source; resizing changes only on-screen size.

</details>

### Viewing modes

A TV with Pro can hold routine alerts during playback while doorbells still appear immediately. [Preview Cinema in Studio](https://herald.tbrkr.co/recipes#cinema), or set up one TV below (mode, context, panel and tour actions always require an explicit TV target).

1. On the TV, open **Display → Viewing mode** (Android TV and Fire TV) or **Settings → Display · Viewing mode** (Samsung Tizen and LG webOS). Choose Cinema, Gaming, Night or Guest for a manual switch. Normal restores ordinary behavior. Auto uses the first matching rule after a two-second delay. You can match a local time range, a supported app ID, playback, a source key or a presence key. Guest is always deliberate.
2. For playback-aware delivery, check the current signal. Android’s Remote shortcut edition can use native playback when Notification Access and the player allow it. Standard, Google Play, Fire TV Standard, Samsung Tizen and LG webOS use the explicit Home Assistant signal below (or manual mode selection) without needing TV sensing permissions. Never assume an active HDMI input or silence means pause.
3. To supply the signal, select this Home Assistant as publisher on the TV, or run the first action below once while no publisher is linked. Import [Viewing context](#blueprints), select the TV and an external player. Optionally add an input select or an occupancy sensor. Keep Herald’s own media player out of the inputs. The blueprint refreshes at half the chosen lifetime and on changes.
4. Test with the player running. Use the examples below in **Developer tools → Actions** one at a time. Replace the TV and source entity IDs. Confirm the last reminder appears when you pause and never after its two-minute deadline.

```yaml
action: herald.set_viewing_context
data:
  entity_id: notify.living_room_tv
  link: true
  entities: [media_player.movie_player]
  ttl_s: 60
```

```yaml
action: herald.set_viewing_mode
data:
  entity_id: notify.living_room_tv
  mode: cinema
```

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

The first action sends one snapshot. Keep the blueprint enabled to send changes. Alternatively, send explicit `playback` (`playing`, `paused` or `stopped`), `source` or `presence` keys. Each snapshot replaces the previous fields for 1–300 seconds. Unavailable inputs drop out of the next snapshot. Use `withdraw: true` on its own to withdraw the current signal, or unlink the publisher on the TV. No title or channel is needed.

- **Cinema** reserves a bottom band for subtitles (18% default), groups routine alerts in **Activity**, and defaults `allow_audio` to `urgent` (doorbells and urgent alerts speak; routine audio is silenced as `quiet`). Without a playback signal it shows a quiet compact alert, and explicit deferral returns `409 playback unavailable`.
- **Gaming** keeps alerts compact, reserves a game HUD zone (top-left 30% × 20% default), and defaults `allow_audio` to `urgent`.
- **Night** dims and shrinks routine alerts with `allow_audio: urgent` by default (urgent spoken cards stay on screen while speaking). Do Not Disturb (`switch.<tv>_do_not_disturb` / `herald.set_audio`) also silences non-urgent audio as `dnd`.
- **Guest** hides personal content, cameras and sensitive controls, and locks `allow_audio` to `none` (silencing all audio as `privacy`). Exit deliberately with `mode: normal, exit_guest: true` or by selecting `normal` on `select.<tv>_viewing_mode`.

Change a non-Guest preset’s **Audio** rule (`Silent`, `Urgent only`, `All`) on the TV or via `allow_audio` in `PUT /v1/viewing`. Use `select.<tv>_viewing_mode` and `sensor.<tv>_viewing_mode` in dashboards and automations.

For text or still pictures without actions or speech, `delivery: on_pause` needs a real pause. `next_available` also accepts stopped playback. Use `wait_s` from 5 to 900 seconds (default 300). A stale signal never releases an alert by itself. Use `delivery: now` without `wait_s` for immediate delivery subject to privacy and quiet rules. Leave live cameras, replies, voice jobs and urgent actions immediate. [Delivery details](API.md#viewing-modes-and-delivery)

### Camera monitors

`herald.show_monitor` keeps cameras on screen until dismissed or cleared. Add cameras in **Streams**, direct links in **Stream URLs** (`urls`, so the editor doesn’t flag them), or both (16 total). Pick a path per camera with `{camera: camera.driveway, transport: webrtc}`. Reopen to refresh an expired URL.

**New Free** supports manual switching or a manual wall of up to four simultaneous cameras. A wall with nine sources can show pages of four, four and one. To page manually, omit `interval`. Rotation, timed paging, preload-all and pages with more than four visible cameras require TV Pro on a new installation. Without it, a monitor that asks for rotation, timed paging or a larger page [appears in the form Free allows](#over-a-free-limit). [Original Free](MIGRATION.md#keep-your-original-free-limits) keeps these features. [Named tours](CAMERAS.md#saved-camera-tours) require TV Pro on both.

| Cameras | `mode: single` | `mode: rotate` | `mode: wall` |
|---|---|---|---|
| 1 | One full camera | One camera | One cell |
| 2-4 | One camera. Left/Right switches. | Switches every `interval` (5-600 s) | One page, 2x1 or 2x2 |
| 5-6 | One camera. Left/Right switches. | Switches every `interval` | Default `max: 4`: page 1 has 4 cells and page 2 has 1-2. Set `max: 6` for one 3x2 page. |

Change wall pages with **Left**/**Right** at the edge of the button row, or **Channel Up/Down** on Samsung and LG TVs. [Page through more cameras](../examples/home-assistant.md#page-through-more-cameras-than-fit)

| Setting | Options |
|---|---|
| `max` | 1–9 cameras per wall page (default 4). The largest populated page determines access. |
| `start` | `minimized` or `expanded`. `mode` and `interval` are in the table above. |
| `buttons` | 2 on New Free, 4 on Original Free or 6 on Pro. Include exactly one Dismiss and at most one Expand. |
| `streams[].buttons` | Per-feed controls on a single or rotating monitor (Pro). Walls share one layout. |
| `camera_controls` | Replies with an ID and a label, icon or both. Herald keeps every reply and Dismiss. It adds Expand when there is room. New Free fits one reply plus Dismiss. `camera_navigation_first: true` focuses navigation first. [Choose a layout](CAMERAS.md#choose-a-button-layout) · [Confirm a press](HA_ACTIONS.md#confirm-a-button-press) |
| `streams[].crop` | [Frame each camera](CAMERAS.md#frame-a-camera) while minimized (needs `camera_crop_v1`) |

For a minimal view, set in a Look, category or per-call `style`: `camera_header` (`bar`, `overlay`, `brief`, `none`), `camera_buttons` (`always`, `on_focus`, `floating`; [try floating icons](https://herald.tbrkr.co/editor?mode=yaml&buttons=floating&ref=ha_docs) or [copy an example](CAMERAS.md#floating-camera-icons)), `live_badge` (`show`, `dot`, `dot_live`, `hide`), `live_badge_color`, `wall_labels` (`show`, `top`, `hide`), `media_fit` (`fit`, `crop`) and `padding` (`compact`, `normal`, `roomy`). [Cycle the layout from your TV](../examples/home-assistant.md#cycle-a-monitor-between-single-rotating-and-wall)

```yaml
action: herald.show_monitor
data:
  entity_id: notify.living_room_tv
  id: outside
  mode: wall
  max: 4
  start: expanded
  streams: [camera.driveway, camera.front_door, camera.yard]
```

An event button leaves the monitor open and sends `herald_event` type `card.button` with the monitor’s `mode`; `event.<name>_button` adds `card`, `button`, `mode` and `stream_index`. `preview_camera` shows a timestamped snapshot while a source connects. Returning stream URLs show the last frame; WebRTC and WHEP cells only a recent snapshot. The user running the action needs read access to each camera.

- **Remote:** **Left**/**Right** switches camera inside a steady frame, **Down**/**Up** moves to Expand and Dismiss, **Back** shrinks a full-screen camera, then returns to your program (independent feeds stay, **With HUD** feeds hide). A camera you left stays without the remote, also when you update it, until you go back to it: open the HUD and press toward it, press its Quick Controls tile, or use a remote key set to **Focus monitor**. `herald.focus_monitor` returns to the same camera (by ID, or the last visible monitor) on every edition without Accessibility, as does **Hold Back** with Remote shortcut or the add-on. [Remote shortcut](SETUP.md#focus-a-camera-monitor-with-the-remote)
- **With HUD.** **Visibility → With HUD** hides a monitor until `herald.set_hud` opens the HUD or **Shortcut opens → HUD**. **Back** hides it and disconnects its cameras. **Dismiss monitor** or a restart removes it.
- **Preload streams.** Choose **On demand** (the default) or **Next camera** (Free on compatible direct single/rotate streams) to prepare an adjacent compatible feed. **All cameras** (Pro on New Free; kept on Original Free) tries to warm additional compatible sources as capacity allows. Walls stay on demand. The TV can drop spare players to protect the active view. Extra streams use bandwidth and may draw camera battery power. Dismissal and sleep release them.

[Watch the camera switch](images/field-monitor.mp4) · [Show, focus and clear a monitor](../examples/home-assistant.md#browse-cameras-on-the-tv)

### Follow motion

With Herald Pro, [import Follow motion](#blueprints) to switch to the camera that detects motion. Updating Herald doesn’t change an imported copy: save edits and choose **[Re-import blueprint](https://www.home-assistant.io/docs/automation/using_blueprints/)**.

| Monitor behavior | When a sensor turns on | After the quiet period | TV app |
| --- | --- | --- | --- |
| Switch an existing monitor (default) | Select that camera on an existing single or rotating monitor, including one hidden in the HUD | Return to the home camera | 0.7.5+ |
| Open on motion and keep open | Open the monitor if missing or switch the active feed | Return home if still open | 0.7.8+ |
| Show only during motion | Open the monitor if missing or switch the active feed | Close only this automation’s monitor | 0.7.8+ |

1. Choose **Herald TVs** (automatic modes need specific TVs; blank in existing mode means all).
2. Existing mode: run **Show camera monitor** in single or rotate mode on that TV, with both IDs blank for `monitor` (or the older `follow`) or matching. Automatic modes: choose an unused ID and cameras, and dismiss the old view before changing cameras, name or mode.
3. Select 1-16 distinct sensors in camera order, a different camera per sensor in automatic modes. **Home camera** starts at `0`; **Quiet period** is 10-3600 seconds (default 60).
4. With the TV awake, trigger the second sensor, check the feed, clear the sensors and wait for home or close.

Existing mode never opens a dismissed monitor; automatic modes reopen on motion, and **Restore when Herald starts** (off by default) restores views after a restart. If contact drops, motion-only views close after the quiet period plus 90 seconds (refreshed every minute during motion). Follow motion rechecks once after a failed poll and never repeats a monitor command.

<details>
<summary>Follow motion troubleshooting</summary>

Check `monitor_results` per TV in the trace; one TV’s failure leaves others running. `unknown monitor`: the ID is missing, expired, dismissed or a regular card. `monitor conflict`: another view uses the ID. `wall monitor`: choose single or rotate. `cannot connect`: [test the TV connection](#test-the-tv-connection) right away (refusal: Herald or port; timeout or lookup failure: power or network). On 0.7.8+ a trace can list the last polled monitor IDs (missing: not reported; empty: none). [Diagnostics](#sharing-diagnostics) alias custom IDs. Keep raw traces, names, addresses, URLs and credentials out of public reports.

</details>

### Configure Cast speakers

Add **Herald settings (speakers, voice and Pro)** once under **Add integration → Herald**, then configure players, volume and night hours under **Configure → Cast speakers** (plus an internal URL reachable by the speakers in **Settings → System → Network**). Passing `volume` (`0`–`100`) on `herald.announce`, `herald.play_sound` or a spoken `herald.show_card` overrides Cast speaker volume for that call (`volume / 100`) and restores the previous level afterward. [Default voice](VOICE.md)

**Speaking categories with HA TTS and Cast.** Home Assistant caches each TV’s category `announce` settings (falling back to `general` for unknown categories). When `herald.show_card` omits `announce` on a speaking category, it routes through HA TTS and Cast automatically:
- Pass `announce: false` to keep a card silent (card `style.sound` still plays).
- Deferred (`on_pause`/`next_available`), `toggle`, `camera_toggle`, `camera_controls` and media-only cards automatically send `announce: false` to avoid speech errors.
- **Fail-closed Guest privacy:** TV-only targets never add Cast speakers and speaker-only targets never infer TV categories. On untargeted or mixed calls, inferred Cast speech runs only after a speaking TV accepts speech, zero TVs report Guest `privacy`, and a fresh `GET /v1/status` check on any quiet TV confirms it is not in Guest mode (never calling `GET /v1/viewing`). Explicit `announce: true`, `herald.announce` and `herald.play_sound` stay concurrent.

### Message my TV

Ask one TV a question from the Home Assistant app over your existing secure remote access. Home Assistant must reach the TV at home. Keep the TV port private.

1. Pair the TV. Confirm a working `notify.mobile_app_…` action in Developer tools and copy your user ID from **Settings → People → Users**.
2. Under **Settings → Devices & services → Helpers**, create a Text helper **TV message** and a Button helper **Send to TV**, one pair per sender.
3. Copy [the blueprint](../blueprints/automation/herald/message_my_tv.yaml) to `config/blueprints/automation/herald/message_my_tv.yaml` and reload automations. Create an automation from **Message my TV** with both helpers, the TV, the sender’s user ID and the full phone notification action.
4. Add a Manual card with [the dashboard YAML](../examples/message-my-tv.yaml), matching the helper IDs. Enter a question, press **Send to TV** and confirm.

Only that user’s press sends a nonblank draft. From `0.15.0`, the TV shows **Yes** and **No** by default; on a TV with Pro or the original Free limits, turn on **Offer “Call me” as a third reply** in the blueprint for a third button (already-imported copies keep their earlier buttons until you re-import). The card stays up for 90 seconds; the automation waits two minutes for one matching answer and notifies only that phone (a timeout sends nothing). Other users can read the helper draft, and history, events and notifications can show it even with traces off, so avoid sensitive text. [Companion replies](COMPANION.md#send-from-away-and-check-replies) stay separate.

### Remote buttons over ADB

With Herald Pro on a paired Android TV (including Standard and Google Play without Remote Keys), **Configure → TV settings → Remote buttons (ADB)** gives each button an event entity (such as `event.your_tv_menu_adb`) and fires `herald_adb_remote`. It doesn’t open the HUD by itself, and **Android still performs the button’s normal action**.

1. **Turn on monitoring.** Enable debugging only on a trusted network: ADB grants shell access, and classic network debugging is unencrypted while Wireless debugging uses TLS 1.3. Choose **Classic network debugging** (usually port `5555`) or **Wireless debugging** (Android 11+ on Wi-Fi, with a 6-digit pairing code and automatic mDNS port discovery or manual port fallback). For classic mode, if the fingerprint is empty, submit once, let the prompt time out, compare the MD5 fingerprint with **Allow USB debugging?**, authorize and submit again. For Wireless debugging, the TV must be on Wi-Fi (Android turns Wireless debugging off on Ethernet), Android may turn it off after a TV restart or Wi-Fi change and picks a new port when turned back on, and Android revokes unused ADB keys after 7 days unless you enable **Disable adb authorization timeout** in Developer options.
2. **Press a button.** With the screen on, select **Start listening** and press Back, Menu, Exit, Info, Audio, channel, volume, media or a color button within 20 seconds; **Detect another button**, then **Save buttons**. Some remotes report color or brand buttons under another internal system name (such as `Stop (media)`, `Eject`, `Shuffle`, `Search`, or `Web`); that’s normal, and you can rename the Home Assistant entity. The form tells two outcomes apart: the remote sent a button Herald doesn’t support yet, or no press arrived at all (the button uses IR directly or a keyboard-style input, or works only in Live TV), so try another button. Prefer this to **Choose buttons manually**, whose Bluetooth Consumer Control list includes buttons your remote may lack.
3. **Create an automation** with the new entity (or in [`doorbell_camera_pip.yaml`](../blueprints/automation/herald/doorbell_camera_pip.yaml)). Herald actions such as `herald.set_hud` target the TV by `device_id`, `notify.your_tv` or Herald’s own `media_player.your_tv`; use one of them, not another integration’s media player. Don’t open the HUD on Back `single_press`: Back closes the HUD on release, and that release opens it again. Use Menu, Mute or a media key, or `long_press_end` on Back. For example, open the HUD on Menu:

```yaml
triggers:
  - trigger: state
    entity_id: event.your_tv_menu_adb
    not_from: unavailable
conditions:
  - condition: state
    entity_id: event.your_tv_menu_adb
    attribute: event_type
    state: single_press
actions:
  - action: herald.set_hud
    data:
      entity_id: notify.your_tv
      state: open
```

`single_press` fires on release; `long_press_start` after 500 ms and `long_press_end` on release (holds over 10 seconds or disconnects may omit it, so add a timeout). To consume Back, use Hold Back instead. Reopen the form for status and the last press, or listen to `herald_adb_remote` in **Developer tools → Events** for `entry_id` and `device_id`. Herald automatically follows a saved remote by its capability fingerprint if Android renumbers its input device across a reboot or Bluetooth reconnect. Monitoring pauses with the screen off or without Pro or a connection. **Remove buttons** or turn monitoring off under **Port and monitoring**, and revoke debugging on the TV separately. [Privacy](PRIVACY.md#remote-buttons-over-adb)

**Button actions** (Pro) runs something without an automation. Under **Remote buttons (ADB) → Button actions**, pick a monitored button, then set **Press** and **Hold** to a **Quick Controls tile**, a **Home Assistant action** or a **Herald action**, the same choices as [remote keys](#events). Press runs on `single_press` and Hold once on `long_press_start`. Nothing runs in Guest, without Pro, or for a button you no longer monitor. Android still performs the button’s normal action, so prefer a button you don’t otherwise use, and the event entity still fires.

### Events

- **Card replies and dismissals:** use the TV’s **Button** event entity and match both card ID and button ID. [Mark laundry collected](../examples/home-assistant.md#mark-a-reminder-done-from-the-tv-remote)
- **Chip presses:** listen for `herald_event` with `type: chip.button`, carrying the chip `id`, `button`, optional `occurrence`, `device_id` and `entry_id`. [Acknowledge a reminder in the HUD](../examples/home-assistant.md#acknowledge-a-reminder-in-the-hud)
- **Remote keys** (Pro, on Remote shortcut or with the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on)): manage keys on the TV under **Remote → Remote keys** or in **Configure → TV settings → Remote keys → Add key → Start listening** (press within 20 seconds). In Home Assistant, **Press**, **Hold** and **Double press** each offer:
  - **Home Assistant event**: the key gets an event entity with device class `button` and only the gestures you assigned: `single_press`, `multi_press` with `multi_press_count: 2`, `long_press_start` and `long_press_end`. On the TV, this choice is called **Home Assistant**.
  - **Quick Controls tile**: does what **OK** does on that tile, including its `tap_service`, `tap_data` and `tap_target`, without opening the HUD. The tile has to be on the current Quick Controls. A tile that asks for a second **OK**, such as an unlock, or whose **OK** adjusts a temperature, doesn’t run from a remote key.
  - **Home Assistant action**: runs a script, scene or automation, toggles a light, switch, fan or `input_boolean`, or presses a `button` or `input_button`. Put anything else in a script.
  - **Herald action**: on this TV, opens a TV app, starts a camera tour, sets the viewing mode, moves the open camera to another TV or focuses the camera monitor.

  **Press** runs on a single press, **Double press** on a double press and **Hold** once, when the hold starts. Tiles and actions don’t run in Guest, or for a press that arrives after Home Assistant lost the connection to the TV. The TV’s Remote keys screen shows what each gesture runs, and the event entity still fires.
- **Remote buttons (ADB)** create the same kind of `button` entity without Accessibility. See [Remote buttons over ADB](#remote-buttons-over-adb).

Presses older than 30 seconds are dropped. Use a State trigger with a condition on `event_type`, or **Button pressed** and **Button held** triggers where supported.

```yaml
triggers:
  - trigger: state
    entity_id: event.tv_red
    not_from: unavailable
conditions:
  - condition: state
    entity_id: event.tv_red
    attribute: event_type
    state: long_press_start
```

### Blueprints

Prefer your own? [Copy standalone automation and script recipes](../examples/automations.md), including the [door chip that follows a light](../examples/automations.md#a-chip-for-an-open-door) and the [AI doorbell summary](../examples/automations.md#ai-doorbell-summary-and-30-minute-snooze). Otherwise select an import badge. [Compare the camera examples](EXAMPLES.md#find-an-example). **Already using one?** Update both parts, save local edits, choose **Re-import blueprint** in **Settings → Automations & scenes → Blueprints**, and recheck TVs, cameras, labels and actions on one TV first. A blank target in the doorbell blueprints sends to all paired TVs.

| Blueprint | What it does |
|---|---|
| [`doorbell_camera_pip.yaml`](../blueprints/automation/herald/doorbell_camera_pip.yaml) [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fdoorbell_camera_pip.yaml) | **Doorbell or motion camera.** [Open a camera](CAMERAS.md#set-up-one-camera) from a binary sensor, event or remote key, with a chime, doorbell audio or playback pause and a recent still while connecting. New Free fits Expand and Dismiss or one reply and Dismiss. Original Free fits two replies with both or three with Dismiss. Pro fits four with both and can [ring Home Assistant phones too](CAMERAS.md#ring-your-phones-too) (`0.15.0+`). Replies can run actions, speak or both. |
| [`viewing_mode.yaml`](../blueprints/automation/herald/viewing_mode.yaml) [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fviewing_mode.yaml) | **Viewing context** (TV Pro). Refresh a linked TV’s playback, input or occupancy signals. [Link a publisher first](#viewing-modes). |
| [`doorbell_camera_wall.yaml`](../blueprints/automation/herald/doorbell_camera_wall.yaml) [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fdoorbell_camera_wall.yaml) | **Doorbell camera wall.** 2-4 live cameras for a binary sensor or event, with independent framing and snapshots, shared actions or per-feed buttons (Pro), and optional [phone replies](CAMERAS.md#ring-your-phones-too) (Pro, `0.15.0+`). Default 20 seconds. Try two low-resolution streams on slower TVs. |
| [`notification_profile.yaml`](../blueprints/script/herald/notification_profile.yaml) [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fscript%2Fherald%2Fnotification_profile.yaml) | **Saved notification or camera.** Choose the TVs once and add [dashboard buttons](CAMERAS.md#add-dashboard-buttons) to send a reminder, show a camera, run a silent test or clear it. |
| [`frigate_camera.yaml`](../blueprints/script/herald/frigate_camera.yaml) [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fscript%2Fherald%2Ffrigate_camera.yaml) | **Frigate camera alert.** Add a fixed live camera to an existing alert with a title, duration and TV. A blank target (here and in the wall) means all paired TVs. [Frigate setup](#frigate-alerts-on-tv) |
| [`monitor_follow_motion.yaml`](../blueprints/automation/herald/monitor_follow_motion.yaml) [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fmonitor_follow_motion.yaml) | **Herald Pro.** [Follow motion](#follow-motion) switches an existing monitor (0.7.5+) or opens one (0.7.8+), kept open or closed when motion stops. Re-import after updating. |
| [`phone_notification_mirror.yaml`](../blueprints/automation/herald/phone_notification_mirror.yaml) [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fphone_notification_mirror.yaml) | **Android phone notifications.** Show messages from the Companion app’s Last Notification sensor, limited by package name, with a Free or Pro Look. Anyone watching can see them. |
| [`now_playing_toast.yaml`](../blueprints/automation/herald/now_playing_toast.yaml) [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fnow_playing_toast.yaml) | **Now playing.** Album art when the track changes. Glass (`glass`, Free), Now Playing (`turntable`) or another Pro Look. |
| [`live_timer_chip.yaml`](../blueprints/automation/herald/live_timer_chip.yaml) [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Flive_timer_chip.yaml) | **Live timer chip.** Follow a `timer.*` until it finishes or goes idle. `herald.set_chip` with `timer_entity` reads the timer once; the blueprint adds a trigger for changes. |
| [`appliance_finished.yaml`](../blueprints/automation/herald/appliance_finished.yaml) [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Fappliance_finished.yaml) | **Appliance finished.** A card when the washing machine, dryer or dishwasher is done, from the power it uses. First create a toggle helper for each appliance under **Settings → Devices & services → Helpers**: it remembers a running cycle, also through a restart. The defaults count more than 10 W for 1 minute as running and less than 5 W for 3 minutes as done. Optional: turn the TV on for the card and off afterwards, or repeat the card until someone selects **Done**. |
| [`live_metrics_card.yaml`](../blueprints/automation/herald/live_metrics_card.yaml) [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald%2Flive_metrics_card.yaml) | **Live Metrics card (Pro).** Up to 6 sensors while a helper, switch or binary sensor is on, updated in place with progress bars for percentages. Closes when the entity turns off. |
| [`lg_start_herald_on_power.yaml`](../blueprints/automation/herald_setup/lg_start_herald_on_power.yaml) [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fautomation%2Fherald_setup%2Flg_start_herald_on_power.yaml) | **Start Herald when an LG TV turns on** (LG Developer Mode, Herald `0.2.5`+). Opens Herald quietly through the LG webOS TV integration so alerts work again after the TV restarts. [When you need it](SETUP.md#update-lg). |
| [`show_dashboard.yaml`](../blueprints/script/herald/show_dashboard.yaml) [![Import this blueprint](https://my.home-assistant.io/badges/blueprint_import.svg)](https://my.home-assistant.io/redirect/blueprint_import/?blueprint_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald%2Fblob%2Fmain%2Fblueprints%2Fscript%2Fherald%2Fshow_dashboard.yaml) | **Show a dashboard (Pro).** From an automation or [Quick Controls](QUICK_CONTROLS.md). The TV opens it without signing in: restrict the [`trusted_networks`](https://www.home-assistant.io/docs/authentication/providers/#trusted-networks) bypass to the TV’s address and enable `allow_bypass_login`. |

### Frigate alerts on TV

1. Create a script from **Herald · Frigate camera alert** for one camera and one TV. Run it while watching a video and check that the right camera opens and closes.
2. In [SgtBatten's Frigate notification blueprint](https://github.com/SgtBatten/HA_blueprints/blob/main/Frigate_Camera_Notifications/Stable.yaml), add **Script: Turn on** under **Custom Action (Auto Trigger)** and select your script. Keep the phone target, zone and object filters. Leave the loop action alone unless repeated updates should renew the card. The equivalent action, with your script’s entity ID:

```yaml
- action: script.turn_on
  target:
    entity_id: script.herald_front_door
```

For several cameras, branch on the camera or use one automation each. The script shows its configured live feed, not a clip or a camera from the payload, and `script.turn_on` lets the notification continue. Remove the action to disconnect the TV alert.

### Sharing diagnostics

Download diagnostics **before restarting or reloading** the integration, from the affected TV entry (or **Herald settings** for speaker and voice issues).

| Section | What to check |
|---|---|
| `connection` | Last contact, status and event replies, recent response time and the last 20 failures, recoveries or receiver restarts, relative to the download. Event requests can wait 25 seconds by design. |
| `status` | Last screen state, viewing mode, capability flags, Android media volume, battery exemption and last exit reason. Can be stale while offline. Remote keys appear only as a count, a revision and flags. |
| `receiver_diagnostics` | On TVs with `diagnostics_v1`, Home Assistant fetches `GET /v1/diagnostics` live (cached if the TV drops) and re-filters it through an allowlist: `platform` (OS version, codecs, WebView/OpenSSL), `launch_caller` (on Samsung `0.6.3+`, the app ID that last opened Herald, kept in memory), `media_attempts` (up to 5 recent attempts with timings, codec, decoder, resolution/FPS, loss, drops, stalls and fallback reasons) and `last_probe`. |
| Camera, push stream, audio | Preparation, preview and first-frame times, `webrtc` stats, `push_stream` counters (`ffmpeg_runs`, `snapshot_fallbacks`, `frames_sent`, `frame_errors`, `last_first_frame_ms`) and which audio targets accepted, skipped (including `quiet`, `dnd`, `privacy` and `quiet hours` policy skips) or failed. |
| `adb_remote` &amp; ADB mode | `adb_connection_mode` (`classic` or `wireless`) and `adb_wireless_paired` (`true`/`false`), never pairing codes, ports or Wireless debugging device IDs. With [remote buttons over ADB](#remote-buttons-over-adb): `adb_remote` adds the monitoring state, `connection_mode`, counts and the last press. `peer_closed` counts the button connections that the other end closed since Home Assistant last started or the TV entry was reloaded, so zero proves nothing about an earlier incident. `adb_shell` is the version of the ADB library, shown once the library is loaded. |

**On demand:** administrators can call the response-only `herald.collect_diagnostics` in **Developer tools → Actions**, optionally with `run_probe: true` and an explicit TV to run the offline media self-test when no camera is showing. For a GitHub issue, copy only the TV’s nested `diagnostics` object (not the outer device ID) and review it. If the TV moved, use the address repair; if you re-pair, compare the fingerprint first. Crop local addresses and identifiers from screenshots. [Privacy](PRIVACY.md)
