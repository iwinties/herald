# Everyday Herald automations

[Prefer plain YAML to blueprints?](automations.md) Copy complete automations and scripts for doorbell buttons, motion, timers, now playing and the other blueprint workflows.

[Build a card, monitor or chip in Studio](https://herald.tbrkr.co/editor?mode=yaml&ref=ha_docs) · [All examples](../docs/EXAMPLES.md).

Enter the TV’s notify entity and replace the example actions. Choose **View YAML** to copy the show action, optional button automation and clear action. For a dashboard, try [the saved profile](../docs/CAMERAS.md#add-dashboard-buttons) and [Manual card](camera-dashboard.yaml).

[Install Herald and pair a TV](../docs/HOME_ASSISTANT.md#add-a-tv). Replace the sample entity IDs with yours. Use your TV’s Herald notification entity wherever you see `notify.living_room_tv`. Leave TV and speaker targets blank only if you want an announcement on **all connected TVs and configured speakers**.

For a first test, open the [camera card walk-through](../docs/CAMERAS.md#generate-the-yaml). The default buttons let you confirm the round trip without playing sound or changing a device.

## Keep a card up until dismissed

Set `style.duration: 0` for a sticky card. It uses the TV’s time limit. Set `style.sticky_cap: 0` for no timer or choose 60–86400 seconds. Give the card a stable ID so you can clear just that card.

For `herald.show_monitor`, a duration of `0` keeps the monitor open until you dismiss or clear it.

## Run a full-width ticker along the bottom

On Air scrolls only when the message is wider than the screen. Leave the title blank to give the bulletin the full row. [Watch this text scroll](../docs/images/field-ticker.mp4)

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  look: on-air
  message: >-
    Park bulletin  •  8:30 AM · The meadow trail is open. Watch for bison near the
    river and give wildlife room to cross.  •  10:00 AM · Meet at the visitor center
    for the waterfall walk. Bring water and a warm layer for the overlook.  •  1:00
    PM · Join the ranger at the boardwalk for a short talk about the hot springs.  •
    4:30 PM · The last shuttle leaves the north entrance. Check the board at the
    lodge for tomorrow’s walks.
  style:
    duration: 90
    text_size: large
    ticker_speed: fast
    transition_out: fade
```

## Glance at motion without picking up the remote

When the motion sensor turns on, show five seconds of muted video. The card clears itself and the remote keeps controlling the program. Replace the sensor, camera and TV with yours. For a text-only alert, omit `video`.

```yaml
alias: Show meadow motion on the TV
triggers:
  - trigger: state
    entity_id: binary_sensor.meadow_motion
    from: "off"
    to: "on"
actions:
  - action: herald.show_card
    data:
      entity_id: notify.living_room_tv
      title: Motion detected
      message: Meadow camera
      icon: mdi:motion-sensor
      look: glass
      announce: false
      video: {camera: camera.meadow, muted: true}
      style: {placement: top_left, duration: 5, sound: none, transition_out: fade}
```

## Show the porch camera when the doorbell rings

When the doorbell rings, show its muted feed over the program. Select **Expand** for fullscreen or **Dismiss** to close. [Watch the Front Porch doorbell expand](../docs/images/field-camera.mp4) This uses both buttons on a new Free TV. For a reply instead of Expand, see [Doorbell and a reply](automations.md#doorbell-and-a-reply).

```yaml
alias: Show the live porch camera when the doorbell rings
triggers:
  - trigger: state
    entity_id: binary_sensor.doorbell
    from: "off"
    to: "on"
actions:
  - action: herald.show_card
    data:
      entity_id: notify.living_room_tv
      id: porch_doorbell
      category: doorbell
      title: Doorbell
      message: Someone is at the front porch.
      look: glass
      style:
        duration: 30
        size: large
      video:
        camera: camera.front_porch
        muted: true
      buttons:
        - {id: expand, label: Expand, action: expand}
        - {id: dismiss, label: Dismiss, action: dismiss}
      announce: false
mode: restart
```

Choose a camera with a stream URL the TV can reach. For a recent still while video connects, set `preview_camera: camera.front_porch_snapshot` under `video`. The snapshot camera needs a `timestamp` in Unix seconds.

## Toggle one camera

For a basic toggle with your own TV and camera, use [**Configure → Design Studio → Starter YAML**](../docs/HOME_ASSISTANT.md#starter-yaml). The example below adds custom framing.

Run this action twice on the same TV in **Developer tools → Actions**. The first call opens a muted camera. A second call while it’s open closes it. Use a unique ID so the toggle won’t close another view. The small picture focuses on the doorway. **Expand** shows the whole frame.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: porch_toggle
  title: Front door
  category: camera
  camera_toggle: true
  camera_controls: []
  announce: false
  video:
    camera: camera.front_porch
    muted: true
    crop: {x: 40, y: 55, zoom: 140}
  style: {duration: 30, sound: none, audio_focus: none}
```

## Toggle an image or info card

From integration `0.15.0`, use `toggle: true` with a dedicated `id` on one TV to toggle any card type (image, text, metrics, web or camera) from a dashboard button or remote key. The first tap shows the card and a second tap closes just that card, even if another alert arrived in between.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: energy_chart
  toggle: true
  image:
    path: /config/www/energy_chart.png
  style:
    placement: fullscreen
    size: full
    media_fit: fit
    duration: 60
    sound: none
```

## Use different buttons on each camera

On a Pro TV, show separate actions as you browse left and right. This example offers a porch light button on the porch and a driveway light button on the driveway. Each press sends a `herald_event`. The example automation below reports which button you pressed, leaving the lights unchanged.

```yaml
action: herald.show_monitor
data:
  entity_id: notify.living_room_tv
  id: outdoor_buttons
  mode: single
  streams:
    - {name: Porch, camera: camera.front_porch}
    - {name: Driveway, camera: camera.driveway}
  camera_controls:
    - {id: porch_light, label: Porch light, feed: 0}
    - {id: drive_light, label: Driveway light, feed: 1}
```

Save this as a separate automation first. Use the same TV entity as above. A different camera order changes the feed numbers. For your own actions, try [Studio’s per-camera editor](https://herald.tbrkr.co/editor?mode=yaml&ref=ha_docs) under **Camera monitor → Buttons & replies → Different buttons per camera**. A wall uses shared buttons.

```yaml
alias: Check the outdoor camera buttons
triggers:
  - trigger: event
    event_type: herald_event
    event_data:
      type: card.button
      id: outdoor_buttons
      camera_control: true
conditions:
  - condition: template
    value_template: >-
      {% set press = trigger.event.data %}
      {{ press.get('device_id') and press.device_id == device_id('notify.living_room_tv')
         and (press.get('stream_index'), press.get('button'))
             in [(0, 'porch_light'), (1, 'drive_light')] }}
actions:
  - action: persistent_notification.create
    data:
      title: Outdoor camera
      message: "Pressed {{ trigger.event.data.button }} on feed {{ trigger.event.data.stream_index }}"
mode: queued
```

## Follow two motion sensors

For a Pro TV, [import Follow motion](../docs/HOME_ASSISTANT.md#blueprints) and create one automation. Use **Show only during motion**, choose one **Herald TV** and give it an unused **Monitor ID** such as `entry_motion`.

| Order | Motion sensors | Cameras for automatic modes |
| --- | --- | --- |
| First | `binary_sensor.porch_motion` | `camera.front_porch` |
| Second | `binary_sensor.driveway_motion` | `camera.driveway` |

Set **Quiet period** to 30 seconds. Motion at the driveway opens the second feed. With both sensors clear, the automation closes its monitor after 30 seconds. To switch an existing view instead, use **Switch an existing monitor**, open the monitor first and match the IDs. [Troubleshoot an unknown monitor or a connection failure](../docs/HOME_ASSISTANT.md#follow-motion).

## Call everyone to dinner from a dashboard

In your dashboard editor, add a **Manual** card and paste this YAML. Tapping the button shows and speaks the message on the selected TV and speaks it on the kitchen Cast speaker. For TV only, remove the `speakers` line. [Configure Cast speakers](../docs/HOME_ASSISTANT.md#configure-cast-speakers) · [Home Assistant button card](https://www.home-assistant.io/dashboards/button/)

```yaml
type: button
name: Dinner is ready
icon: mdi:silverware-fork-knife
tap_action:
  action: perform-action
  perform_action: herald.show_card
  data:
    entity_id: notify.living_room_tv
    speakers: [media_player.kitchen]
    title: Dinner is ready
    message: Come to the table.
    announce: true
```

## Play a recorded voice note

Save a short recording as `dinner.wav` under **Media → My media**. Run this example in YAML mode in **Developer tools → Actions** to hear it on the TV. For text-to-speech, replace the `media` line with `message: Dinner is ready.`

```yaml
action: herald.announce
data:
  entity_id: notify.living_room_tv
  media: media-source://media_source/local/dinner.wav
  chime: false
```

**Can I record from my dashboard?** Recording needs a separate dashboard frontend with microphone permission. It can send the recording to `herald.announce` as base64 `audio` (up to 2 MiB decoded, no data URL prefix). Send exactly one of `message`, `media` or `audio`. The built-in button above sends a preset message.

## Keep a garage status chip visible until the door closes

Paste this into a new automation's YAML editor. The same chip ID lets the close event remove exactly the indicator that the open event created. The garage contact in this example reports `on` when open and `off` when closed.

```yaml
alias: Show garage status on the TV
triggers:
  - trigger: state
    entity_id: binary_sensor.garage_door
    to: "on"
    id: opened
  - trigger: state
    entity_id: binary_sensor.garage_door
    to: "off"
    id: closed
actions:
  - if:
      - condition: trigger
        id: opened
    then:
      - action: herald.set_chip
        data:
          entity_id: notify.living_room_tv
          id: garage
          text: Garage open
          position: bottom_right
          expires: 0
    else:
      - action: herald.clear_chip
        data:
          entity_id: notify.living_room_tv
          id: garage
mode: queued
```

## Put a clock beside a status chip

![Two status chips alongside the clock](../docs/images/field-clock.webp)

Turn on the clock once, then send chips to the same position. This example shows a garage chip for three minutes.

```yaml
sequence:
  - action: herald.set_display
    data:
      entity_id: notify.living_room_tv
      clock_enabled: true
      clock_placement: bottom_right
      clock_font: mono
      clock_size: large
  - action: herald.set_chip
    data:
      entity_id: notify.living_room_tv
      id: garage
      position: bottom_right
      icon: mdi:garage-open
      text: Garage open
      expires: 180
      style: {chip_shape: rounded, icon_color: "#FFD180"}
```

Send `clock_enabled: false` to hide the clock. [Clock, chip and tint settings](../docs/STYLES.md#clock-and-tint)

## Mark a reminder done from the TV remote

Create a Toggle helper named **Laundry collected** and use its entity ID below. When the dryer finishes, have its automation reset the helper with `input_boolean.turn_off` and send this card:

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: laundry
  category: reminder
  look: paper-note
  title: The dryer is done
  message: Have you collected the laundry?
  buttons:
    - {id: done, label: Mark done, action: event}
    - {id: later, label: Later, action: dismiss}
```

Paper Note supplies the warm card and outlined actions. **Later** simply closes this card.

Add this automation to handle the reply. Select the **Button** event entity on the same Herald TV and replace the sample helper ID. Only **Mark done** on this reminder turns on the helper.

```yaml
alias: Mark laundry collected from the TV
triggers:
  - trigger: state
    entity_id: event.living_room_tv_button
    not_to: [unavailable, unknown]
conditions:
  - condition: template
    value_template: >-
      {{ trigger.to_state.attributes.get('event_type') == 'button'
         and trigger.to_state.attributes.get('card') == 'laundry'
         and trigger.to_state.attributes.get('button') == 'done' }}
actions:
  - action: input_boolean.turn_on
    target:
      entity_id: input_boolean.laundry_collected
mode: single
```

## Browse cameras on the TV

[Watch a wide and square camera switch in one monitor](../docs/images/field-monitor.mp4). Open a corner monitor on one TV and warm the next camera. Replace the example TV and cameras with your entities. Omitting the TV targets sends to every paired TV.

```yaml
action: herald.show_monitor
data:
  entity_id: notify.example_tv
  id: outside
  streams:
    - name: Porch
      camera: camera.porch
    - name: Doorbell
      camera: camera.doorbell
  preload: next
  style:
    placement: bottom_right
    transition_stream: slide
```

Press **Right** for Doorbell and **Down** for buttons. **Back** shrinks a full-screen monitor, then leaves it in the corner while you watch. Use the dashboard button below to return on any TV. With Remote shortcut, you can also enable **Hold Back** on supported TVs.

```yaml
type: button
name: Focus outside cameras
icon: mdi:remote-tv
tap_action:
  action: perform-action
  perform_action: herald.focus_monitor
  data:
    entity_id: notify.example_tv
    id: outside
```

To close the monitor and release its streams, run this action in Home Assistant.

```yaml
action: herald.clear_card
data:
  entity_id: notify.example_tv
  id: outside
```

For one camera, pass `streams: camera.porch`. The default ID is `monitor`. A new Show with the same ID replaces the list and starts at the first feed. [Preloading, sleep and remote controls](../docs/HOME_ASSISTANT.md#camera-monitors)

## Open the TV status overlay

Replace the notify entity with your TV. These actions show the clock and active chips when the HUD opens. You can also use the last action for a dashboard button.

- `hud_close_visibility: briefly` hides **Back · Close HUD** after 4 seconds. Choose `never` to hide the hint completely. Back still closes the HUD.
- `hud_on_card: pause` (default) hides the HUD during an interactive card and restores it afterward. Choose `keep` to show both or `close` to dismiss the HUD.

```yaml
sequence:
  - action: herald.set_display
    data:
      entity_id: notify.living_room_tv
      clock_enabled: true
      clock_visibility: on_demand
      clock_pill: true
      clock_date: short
      chip_visibility: on_demand
      chip_layout: row
      chip_max_visible: 6
      hud_close_visibility: briefly
      hud_on_card: pause
  - action: herald.set_hud
    data:
      entity_id: notify.living_room_tv
      state: open
```

To include cameras, send this once with camera entities your TV can stream. Replace the example entities with yours.

```yaml
action: herald.show_monitor
data:
  entity_id: notify.living_room_tv
  id: outside
  streams: [camera.porch, camera.driveway]
  visibility: hud
```

Press Back from the corner, or send `herald.set_hud` with `state: closed`. Use `herald.clear_card` with `id: outside` to forget the monitor.

## Show a frameless or minimal camera view

This example hides the header and Live label, fills the frame and shows buttons only on focus. Use the same style fields in `herald.show_monitor` or save a Look with `herald.save_look`.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  category: camera
  title: Front Door
  video:
    camera: camera.front_door
  style:
    placement: top_right
    size: small
    camera_header: none       # bar | overlay | brief | none
    live_badge: hide          # show | dot | dot_live | hide
    camera_buttons: on_focus  # always | on_focus | floating
    media_fit: crop           # fit | crop
```

If every button has an icon and no label, `on_focus` puts the icons in a corner. Use `floating` to keep them visible. Choose `camera_header: none` to remove the title. The next example keeps an overlay title. [Preview both](https://herald.tbrkr.co/editor?mode=yaml&buttons=floating&ref=ha_docs).

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  category: camera
  title: Front Door
  video:
    camera: camera.front_door
  buttons:
    - id: open
      icon: mdi:arrow-expand
      action: expand
    - id: close
      icon: mdi:close
      action: dismiss
  style:
    camera_header: overlay
    live_badge: hide
    text_align: center
    camera_buttons: on_focus
    camera_icon_buttons: bottom_end   # bottom_end | bottom_start | top_end | bar
    camera_icon_opacity: 65
```

## Show every camera on one screen

Show up to four cameras at once, full screen. Press Back to return to the corner, or Dismiss to close it. This manual wall works on a new Free TV. For a timed sequence, [save a camera tour](../docs/CAMERAS.md#saved-camera-tours) with Pro.

```yaml
action: herald.show_monitor
target:
  entity_id: notify.living_room_tv
data:
  id: wall
  mode: wall
  max: 4
  start: expanded
  streams:
    - camera.driveway
    - camera.front_door
    - camera.yard
```

On Original Free or Pro, to cycle through the cameras one at a time instead, use `mode: rotate` with `interval: 15`. How many feeds play smoothly depends on the TV, the video format, and what else is playing. If a wall stutters, try fewer cameras or use their lower-resolution substreams.

### Cycle a monitor between single, rotating and wall

**Original Free or Pro.** Add a third button with just an icon. Each press sends the current mode to Home Assistant. The automation reopens the same monitor in the next mode. The button keeps focus so you can press it again.

```yaml
action: herald.show_monitor
target:
  entity_id: notify.living_room_tv
data:
  id: cameras
  mode: single
  streams: [camera.driveway, camera.front_door, camera.yard, camera.garage]
  buttons:
    - {id: expand, label: Expand, action: expand}
    - {id: dismiss, label: Dismiss, action: dismiss}
    - {id: cycle_mode, icon: mdi:cctv}
```

```yaml
triggers:
  - trigger: event
    event_type: herald_event
    event_data: {type: card.button, id: cameras, button: cycle_mode}
actions:
  - variables:
      next: "{{ {'single': 'rotate', 'rotate': 'wall', 'wall': 'single'}[trigger.event.data.mode] }}"
      icon: "{{ {'single': 'mdi:cctv', 'rotate': 'mdi:autorenew', 'wall': 'mdi:view-grid'}[next] }}"
  - action: herald.show_monitor
    data:
      device_id: "{{ trigger.event.data.device_id }}"
      id: cameras
      mode: "{{ next }}"
      streams: [camera.driveway, camera.front_door, camera.yard, camera.garage]
      buttons:
        - {id: expand, label: Expand, action: expand}
        - {id: dismiss, label: Dismiss, action: dismiss}
        - {id: cycle_mode, icon: "{{ icon }}"}
```

### Page through more cameras than fit

If the wall has more cameras than `max`, press **Left** or **Right** to turn pages on any TV. Original Free and Pro can add `interval: 20` for automatic paging. Set `preview_camera` to a snapshot camera with a Unix-seconds `timestamp` for a still while video connects. When you return to a page, stream URLs show the last frame until video resumes. WebRTC and WHEP show recent snapshots, then **Connecting…** once they expire.

```yaml
action: herald.show_monitor
target:
  entity_id: notify.living_room_tv
data:
  id: wall
  mode: wall
  max: 4
  streams:
    - camera: camera.driveway
      preview_camera: camera.driveway_snapshot
    - camera.front_door
    - camera.yard
    - camera.garage
    - camera.patio
    - camera.side_gate
```


## Acknowledge a reminder in the HUD

Assume an `input_text.dishwasher_cycle` helper holds the current cycle ID, such as `load-204`, or `idle` when acknowledged. Run this action when the cycle finishes. The reminder appears for five minutes and then stays available in the HUD.

```yaml
action: herald.set_chip
data:
  id: dishwasher
  text: Dishwasher done
  visibility: on_demand
  outside_until: "{{ (as_timestamp(now()) | int) + 300 }}"
  occurrence: "{{ states('input_text.dishwasher_cycle') }}"
  button:
    id: unload
    label: Unloaded
  style:
    chip_focus_border_color: "#A8C3C0"
```

On any paired TV, open the HUD, select the chip and press OK. This automation updates the helper and clears the matching household reminder on the TVs. The occurrence check protects a new cycle from a delayed press. Both actions target all paired TVs by default.

```yaml
alias: Acknowledge dishwasher
triggers:
  - trigger: event
    event_type: herald_event
    event_data:
      type: chip.button
      id: dishwasher
      button: unload
conditions:
  - condition: template
    value_template: "{{ trigger.event.data.get('occurrence') == states('input_text.dishwasher_cycle') }}"
actions:
  - action: input_text.set_value
    target:
      entity_id: input_text.dishwasher_cycle
    data:
      value: idle
  - action: herald.clear_chip
    data:
      id: dishwasher
mode: queued
```

To keep a camera shortcut available after each press, publish a chip with `id: porch`, `text: Front porch` and `button: {id: watch, label: View porch camera, keep: true}`. This automation opens the feed on the TV that received the press.

```yaml
alias: View porch camera from the HUD
triggers:
  - trigger: event
    event_type: herald_event
    event_data:
      type: chip.button
      id: porch
      button: watch
actions:
  - action: herald.show_monitor
    data:
      device_id: "{{ trigger.event.data.device_id }}"
      streams: camera.porch
```

A press is applied locally even while Home Assistant is disconnected. Home Assistant drops button presses more than 30 seconds old. Keep pending work in a helper or sensor if another controller needs to reconcile it later.

## Control lights, climate, and cameras from the TV HUD

![Quick Controls Pro 2-column drawer with Living Room AC, spinning Ceiling Fan, Sconces dimmer slider, and active Front Porch live PiP](../docs/images/quick-controls-panel.webp)

In **Settings → Devices & services → Herald**, select a paired TV and open **Configure → Quick Controls**. Choose up to **2 entities with New Free**, **3 with Original Free** or **10 with [Herald Pro](https://herald.tbrkr.co/#pro)**. Try lights, cameras, thermostats, locks, scripts or sensors. [Link saved panels](../docs/QUICK_CONTROLS.md#saved-panels) to viewing modes with TV Pro.

Choose **Square tiles**, **Control tiles**, **Icons only**, **Status chips** or **Compact dock**. Pro also includes **Quick Controls cards**.

Use this dashboard button to open the HUD on your TV.

```yaml
type: button
name: Living Room Quick Controls
icon: mdi:remote-tv
tap_action:
  action: perform-action
  perform_action: herald.set_hud
  data:
    entity_id: notify.living_room_tv
    state: open
```

[Quick Controls layouts, remote shortcuts and YAML overrides](../docs/QUICK_CONTROLS.md)

## Show a live-updating Metrics card (Herald Pro)

Send up to 6 rows. Each needs a `label`. You can add a `value`, `progress` (0–100) and `color` (`#RRGGBB`). Reuse the `id` in an automation or script to update readings and progress bars in place.

```yaml
action: herald.show_card
data:
  id: home_energy_snapshot
  title: Home Energy
  look: vfd
  metrics:
    - label: Solar generation
      value: "{{ states('sensor.solar_power') }} W"
      progress: 78
      color: "#FBBF24"
    - label: Home battery
      value: "{{ states('sensor.battery_soc') }}%"
      progress: "{{ states('sensor.battery_soc') | int(0) }}"
      color: "#34D399"
    - label: Grid import
      value: "{{ states('sensor.grid_power') }} W"
```

## Float a Home Assistant Lovelace view over TV (Herald Pro)

Show a Home Assistant dashboard over your program. The TV’s WebView opens without Home Assistant credentials. Limit the `trusted_networks` login bypass to the TV’s local IP address. Omit `title` for a frameless card. `?kiosk` hides Home Assistant’s header and sidebar if you have the [Kiosk Mode](https://github.com/NemesisRE/kiosk-mode) plugin from HACS. Without it, leave `?kiosk` out. To show another page, use `url: https://…` instead of `lovelace_path`. [What web cards can do](../docs/API.md#web-cards)

```yaml
action: herald.show_card
data:
  id: weather_radar
  title: Weather
  web:
    lovelace_path: /lovelace/weather?kiosk
    height: 420
    zoom: 95
  style:
    duration: 25
```
