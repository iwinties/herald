# Everyday Herald automations

[Install and pair a box](../docs/HOME_ASSISTANT.md#add-a-box) first. Replace the sample entity IDs with yours. Use the Herald notification entity for your TV wherever you see `notify.living_room_tv`. Leaving TV and speaker targets empty sends an announcement to **all connected TVs and configured speakers**.

## Keep a card up until dismissed

Set `style.duration: 0` for a sticky card. It inherits the receiver’s time limit. Add `style.sticky_cap: 0` to remove that timer for this card, or set a cap in seconds from 60 to 86400. Use a stable card ID so an automation can clear just that card later.

## Run a full-width ticker along the bottom

On Air scrolls only when the message is wider than the screen. Leave the title blank to give the bulletin the full row. [Watch this text scroll](../docs/images/field-ticker.mp4)

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  look: on-air
  message: >-
    Park bulletin  •  8:30 AM — The meadow trail is open. Watch for bison near the
    river and give wildlife room to cross.  •  10:00 AM — Meet at the visitor center
    for the waterfall walk. Bring water and a warm layer for the overlook.  •  1:00
    PM — Join the ranger at the boardwalk for a short talk about the hot springs.  •
    4:30 PM — The last shuttle leaves the north entrance. Check the board at the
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

When the doorbell rings, show its muted feed over the program. Select **Expand** for fullscreen or **Dismiss** to close. [Watch the Front Porch doorbell expand](../docs/images/field-camera.mp4)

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

Choose a camera that supplies a stream URL the TV can reach. If you have a snapshot camera with a Unix-seconds `timestamp` attribute, add `preview_camera: camera.front_porch_snapshot` under `video` to show a recent still while the stream starts.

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

Save a short recording as `dinner.wav` under **Media → My media**. Try this call in **Developer tools → Actions** in YAML mode. The TV plays your original voice. To have Herald read text aloud instead, replace the `media` line with `message: Dinner is ready.`

```yaml
action: herald.announce
data:
  entity_id: notify.living_room_tv
  media: media-source://media_source/local/dinner.wav
  chime: false
```

**Can I record directly from my dashboard?** Herald can play recorded audio. Microphone capture requires a separate dashboard frontend with microphone permission. That frontend can call `herald.announce` with `audio` containing the base64-encoded recording (up to 2 MiB decoded, without a data URL prefix). Send exactly one of `message`, `media` or `audio`. The built-in dashboard button above sends a preset message.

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

**Right** shows Doorbell in the same frame. **Down** selects the buttons. **Back** minimizes fullscreen first, then parks the monitor over the program. The dashboard button below restores focus on either edition. In **Herald with remote shortcut**, you can also enable **Hold Back** on a supported TV to recall the camera.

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

To close the monitor and release its streams from HA:

```yaml
action: herald.clear_card
data:
  entity_id: notify.example_tv
  id: outside
```

For one camera, pass `streams: camera.porch`. The default ID is `monitor`. A new Show with the same ID replaces the list and starts at the first feed. [Preloading, sleep and remote controls](../docs/HOME_ASSISTANT.md#camera-monitors)

## Open the TV status overlay

Replace the notify entity with your TV. Run these actions to show the clock and any active status chips when you open the HUD. The last action also works as a dashboard button. With `hud_close_visibility: briefly`, the **Close HUD · Back** hint fades after 4 seconds (or use `never` to hide it completely; Back still closes the HUD). `hud_on_card: pause` (default) pauses the HUD while an incoming interactive card is shown and restores it afterward; use `keep` to keep the HUD open alongside incoming cards, or `close` to dismiss it.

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

Remove the top header bar and `"Live"` text from a corner camera card, fill the frame cleanly, and keep action buttons hidden until the card is focused. The same style fields work in `herald.show_monitor` or a reusable Look via `herald.save_look`.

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
    camera_buttons: on_focus  # always | on_focus
    media_fit: crop           # fit | crop
```

When every button has only an icon, `on_focus` buttons are small buttons in a corner instead of a bar. To keep the title over the video, centered with its icon beside it:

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

Show up to four cameras at once, full screen. Press Back to return to the corner, or Dismiss to close it.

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

To cycle through the cameras one at a time instead, use `mode: rotate` with `interval: 15`. How many feeds play smoothly depends on the TV, the video format, and what else is playing. If a wall stutters, try fewer cameras or use their lower-resolution substreams.

### Cycle a monitor between single, rotating and wall

Give the monitor a third, icon-only button. Its press reaches Home Assistant with the monitor's current mode, and an automation shows the same monitor again in the next mode. The monitor stays on screen and keeps the remote's focus on that button, so you can press it again.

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

With more cameras than `max`, the wall shows them a page at a time. Left and Right turn the page. Add `interval` to turn it on a timer. A camera with a snapshot camera (a Unix-seconds `timestamp` attribute) can add `preview_camera` to show that still while its stream starts. After the first round, each cell that plays a stream URL shows the frame it last showed until its live picture returns. A WebRTC or WHEP cell shows its snapshot while that is recent, and Connecting… after it.

```yaml
action: herald.show_monitor
target:
  entity_id: notify.living_room_tv
data:
  id: wall
  mode: wall
  max: 4
  interval: 20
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

You don’t need custom chip automations for everyday smart-home controls. Open **Settings → Devices & services → Herald → Configure → HUD Quick Controls** on any paired TV, select up to **3 entities Free** (or up to **10 with [Herald Pro](https://herald.tbrkr.co/#pro)** — lights, switches, fans, thermostats, cameras, locks, garage doors, media players, scripts, or sensors), and choose **Square tiles**, **Control tiles**, **Icon only**, **Status chips**, or Pro **Quick Controls** cards.

To add a dashboard button that opens the TV’s Quick Controls HUD on demand:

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

[Full HUD Quick Controls guide (layouts, remote cheat sheet, per-domain table, and YAML overrides)](../docs/QUICK_CONTROLS.md)

## Show a live-updating Metrics card (Herald Pro)

Send up to 6 configurable rows of `label`, optional `value`, optional `progress` (`0–100`), and optional `#RRGGBB` `color`. Reuse the same `id` from any automation or script to update values and progress bars in place:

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

Display any local Home Assistant dashboard path directly over live TV (requires Home Assistant `trusted_networks` login bypass for the TV's local IP because TV WebViews do not carry HA session credentials). Omit `title` to render a frameless edge-to-edge dashboard card:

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
