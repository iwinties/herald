# Home Assistant recipes without blueprints

Use these if you prefer writing your own automations and scripts. Each block stands on its own unless it names a companion. They cover ten of the [Herald blueprint workflows](../docs/HOME_ASSISTANT.md#blueprints) with one TV and fixed choices, plus standalone recipes for an open-door chip and an AI doorbell summary. The blueprints also handle optional inputs and more edge cases.

1. Choose **Settings → Automations & scenes**. Create an empty automation or script as indicated. Choose **Edit in YAML** and replace the whole editor with one block.
2. Replace every `notify.living_room_tv` with your Herald notify entity, including inside templates. Change the camera and sensor names. Leave the ID of each card or chip unique on that TV.
3. Save, then cause the event described in the example. **Run actions** skips triggers and conditions. For a manual test, run the [saved message script](#saved-message) first.

For a quiet second-room acknowledgment, [generate the I’ll get it automation](../docs/STUDIO_RECIPES.md#reply). It uses your TV notification entities and no speaker. For a custom action, [claim the first reply](../docs/HA_ACTIONS.md#one-reply-across-tvs) before doing anything.

Shortcuts to the examples

| Cameras | Cards and chips | Scripts |
| --- | --- | --- |
| [Doorbell and a reply](#doorbell-and-a-reply) | [Android phone alert](#android-phone-alert) | [Saved message](#saved-message) |
| [Doorbell camera wall](#doorbell-camera-wall) | [Now playing](#now-playing) | [Frigate camera alert](#frigate-camera-alert) |
| [Follow motion](#follow-motion) | [Live timer chip](#live-timer-chip) | [TV dashboard](#tv-dashboard) |
| [A chip for an open door](#a-chip-for-an-open-door) | [Live metrics](#live-metrics) | [More everyday examples](home-assistant.md) |
| [AI doorbell summary and 30-minute snooze](#ai-doorbell-summary-and-30-minute-snooze) | | |

## Doorbell and a reply

**Automation.** When the front door rings, show a muted picture for 30 seconds. Use the first trigger for an `event.*` doorbell that reports `ring`. Check your event entity’s `event_type` in Developer tools and change it if necessary. The second trigger is for a binary sensor. Keep only the trigger that matches your doorbell. Install the companion automation below to handle **Coming**. On a new Free TV, this fits Dismiss and Coming in two buttons. The same setup on Original Free or Pro can also show Expand.

```yaml
alias: Front door on the living room TV
triggers:
  - trigger: state
    entity_id: event.front_door_doorbell
    not_from: ["unknown", "unavailable"]
    not_to: ["unknown", "unavailable"]
    id: ring
  - trigger: state
    entity_id: binary_sensor.front_door_ding
    from: "off"
    to: "on"
    id: ding
conditions:
  - condition: template
    value_template: >-
      {{ trigger.id == 'ding' or
         (trigger.from_state is not none and trigger.to_state is not none
          and trigger.to_state.attributes.get('event_type') == 'ring'
          and not trigger.to_state.attributes.get('restored', false)
          and as_timestamp(trigger.to_state.state, 0) > as_timestamp(trigger.from_state.state, 0)
          and -2 <= as_timestamp(now()) - as_timestamp(trigger.to_state.state, 0) <= 30) }}
actions:
  - action: herald.show_card
    data:
      entity_id: notify.living_room_tv
      id: entry_doorbell
      title: Front door
      category: doorbell
      announce: false
      style: {duration: 30, sound: none, audio_focus: none}
      video:
        camera: camera.front_door
        muted: true
        crop: {x: 50, y: 55, zoom: 130}
      camera_navigation_first: true
      camera_controls:
        - {id: coming, label: Coming}
mode: queued
```

**Companion automation.** Test with a private notification in Home Assistant. The camera stays open. **Dismiss** comes before the reply. TVs with room for **Expand** show it first. A blue arrow marks the press and a green check means HA reached the confirmation step. The conditions check the originating TV and that Herald offered this control. Keep the two IDs and the TV consistent across both automations.

```yaml
alias: Respond to the front door from the living room TV
triggers:
  - trigger: event
    event_type: herald_event
    event_data:
      type: card.button
      id: entry_doorbell
      button: coming
      camera_control: true
conditions:
  - condition: template
    value_template: >-
      {{ trigger.event.data.get('device_id')
         and trigger.event.data.device_id == device_id('notify.living_room_tv')
         and trigger.event.data.get('camera_offered_at', 0) >= as_timestamp(this.last_changed) }}
actions:
  - action: persistent_notification.create
    data:
      title: Front door
      message: Coming was pressed on the living room TV.
  - if: "{{ trigger.event.data.get('button_receipt') is string }}"
    then:
      - action: herald.confirm_button
        continue_on_error: true
        data:
          device_id: "{{ trigger.event.data.device_id }}"
          receipt: "{{ trigger.event.data.button_receipt }}"
mode: queued
```

To speak outside, replace the notification with your own speaker script or a [compatible TTS action](../docs/CAMERAS.md#add-a-reply). A camera stream alone cannot speak through a doorbell. [Design more buttons and copy both pieces](../docs/CAMERAS.md#generate-the-yaml). The Studio sample uses its own IDs.

**UniFi Protect and other local cameras.** Try the camera entity first. If you run a separate LAN-only go2rtc server and a WHEP feed is slow to start, see the [local ICE setting](../docs/HOME_ASSISTANT.md#local-webrtc-startup). It belongs in go2rtc, outside these automations.

## AI doorbell summary and 30-minute snooze

**Automation.** When the front door rings, ask Home Assistant’s configured AI Task to summarize the live camera snapshot in one short sentence, then show the camera card on your TV with a **Snooze 30m** button. Create a Timer helper named `timer.herald_doorbell_snooze` (30-minute default duration) under **Settings → Devices & services → Helpers** first. If no AI Task integration is configured or the vision call times out, `continue_on_error: true` falls back to `"Someone is at the front door."` so the live camera still pops up right away. Keep only the trigger (`event.*` or `binary_sensor.*`) that matches your doorbell, and install the companion automation below to handle **Snooze 30m**.

```yaml
alias: Front door AI summary on the living room TV
triggers:
  - trigger: state
    entity_id: event.front_door_doorbell
    not_from: ["unknown", "unavailable"]
    not_to: ["unknown", "unavailable"]
    id: ring
  - trigger: state
    entity_id: binary_sensor.front_door_ding
    from: "off"
    to: "on"
    id: ding
conditions:
  - condition: state
    entity_id: timer.herald_doorbell_snooze
    state: "idle"
  - condition: template
    value_template: >-
      {{ trigger.id == 'ding' or
         (trigger.from_state is not none and trigger.to_state is not none
          and trigger.to_state.attributes.get('event_type') == 'ring'
          and not trigger.to_state.attributes.get('restored', false)
          and as_timestamp(trigger.to_state.state, 0) > as_timestamp(trigger.from_state.state, 0)
          and -2 <= as_timestamp(now()) - as_timestamp(trigger.to_state.state, 0) <= 30) }}
actions:
  - action: ai_task.generate_data
    continue_on_error: true
    data:
      task_name: Front door summary
      instructions: >-
        Describe who is at the front door in one short sentence under 14 words.
        Mention packages or deliveries if visible.
      attachments:
        media_content_id: media-source://camera/camera.front_door
        media_content_type: image/jpeg
    response_variable: doorbell_ai
  - action: herald.show_card
    data:
      entity_id: notify.living_room_tv
      id: entry_doorbell_ai
      title: Front door
      message: >-
        {{ (doorbell_ai.data if doorbell_ai is defined and doorbell_ai.data is string and doorbell_ai.data | trim
            else 'Someone is at the front door.')[:160] }}
      category: doorbell
      announce: false
      style: {duration: 30, sound: none, audio_focus: none}
      video:
        camera: camera.front_door
        muted: true
      camera_navigation_first: true
      camera_controls:
        - {id: snooze_30m, label: Snooze 30m}
mode: queued
```

**Companion automation.** Pressing **Snooze 30m** on the TV remote starts `timer.herald_doorbell_snooze` for 30 minutes, confirms the button press, and closes the camera card so repeated doorbell triggers stay quiet while the timer runs. Pair `timer.herald_doorbell_snooze` with the [Live timer chip](#live-timer-chip) recipe if you also want a countdown chip on screen during snooze. For additional reply buttons or outdoor speech, see [Add a reply](../docs/CAMERAS.md#add-a-reply).

```yaml
alias: Snooze front door alerts for 30 minutes from TV
triggers:
  - trigger: event
    event_type: herald_event
    event_data:
      type: card.button
      id: entry_doorbell_ai
      button: snooze_30m
      camera_control: true
conditions:
  - condition: template
    value_template: >-
      {{ trigger.event.data.get('device_id')
         and trigger.event.data.device_id == device_id('notify.living_room_tv')
         and trigger.event.data.get('camera_offered_at', 0) >= as_timestamp(this.last_changed) }}
actions:
  - action: timer.start
    target:
      entity_id: timer.herald_doorbell_snooze
    data:
      duration: "00:30:00"
  - if: "{{ trigger.event.data.get('button_receipt') is string }}"
    then:
      - action: herald.confirm_button
        continue_on_error: true
        data:
          device_id: "{{ trigger.event.data.device_id }}"
          receipt: "{{ trigger.event.data.button_receipt }}"
  - action: herald.clear_card
    data:
      entity_id: notify.living_room_tv
      id: entry_doorbell_ai
mode: queued
```

## Doorbell camera wall

**Automation.** Show the doorstep and driveway together for 30 seconds. This example uses a binary sensor. To use a doorbell event, copy the first trigger and conditions from [Doorbell and a reply](#doorbell-and-a-reply). The two-feed manual wall and its Expand and Dismiss buttons fit a new Free TV. [Named tours](../docs/CAMERAS.md#saved-camera-tours) and [pause-aware reminders](../docs/HOME_ASSISTANT.md#viewing-modes) have separate examples.

```yaml
alias: See both angles of the front door
triggers:
  - trigger: state
    entity_id: binary_sensor.wall_doorbell
    from: "off"
    to: "on"
actions:
  - action: herald.show_monitor
    data:
      entity_id: notify.living_room_tv
      id: entry_wall
      title: Front door
      category: doorbell
      mode: wall
      max: 2
      streams:
        - {camera: camera.front_door, name: Door}
        - {camera: camera.driveway, name: Driveway}
      camera_controls: []
      style: {duration: 30, sound: none, audio_focus: none}
mode: queued
```

## Follow motion

**Automation · Pro.** Match each motion sensor to a camera in the same order. Motion opens the matching feed or switches an existing view that this automation owns. Both sensors must be off for 30 seconds to close it. A refresh once a minute keeps the TV’s local timeout from closing the view while there’s motion. See [monitor behavior and recovery](../docs/HOME_ASSISTANT.md#follow-motion).

```yaml
alias: Follow porch and driveway motion
triggers:
  - trigger: state
    entity_id: [binary_sensor.porch_motion, binary_sensor.driveway_motion]
    to: "on"
    id: motion
  - trigger: template
    value_template: >-
      {{ is_state('binary_sensor.porch_motion', 'off')
         and is_state('binary_sensor.driveway_motion', 'off') }}
    for: "00:00:30"
    id: quiet
  - trigger: time_pattern
    minutes: "/1"
    id: renew
variables:
  sensors: [binary_sensor.porch_motion, binary_sensor.driveway_motion]
  tv: "{{ device_id('notify.living_room_tv') }}"
conditions:
  - condition: template
    value_template: >-
      {{ tv and (trigger.id != 'renew' or sensors | select('is_state', 'on') | list | count > 0) }}
actions:
  - condition: template
    value_template: >-
      {{ trigger.id != 'quiet' or sensors | select('is_state', 'off') | list | count == 2 }}
  - action: herald.follow_motion
    response_variable: monitor_results
    data:
      device_id: "{{ [tv] }}"
      automation: "{{ this.entity_id }}"
      id: entry_motion
      phase: "{{ trigger.id }}"
      behavior: motion_only
      quiet_seconds: 30
      sensors: "{{ sensors }}"
      cameras: [camera.front_door, camera.driveway]
      index: "{{ sensors.index(trigger.entity_id) if trigger.id == 'motion' else 0 }}"
mode: queued
```

## A chip for an open door

**Automation.** Show a chip while the door is open and remove it as soon as the contact closes. The icon follows the porch light’s RGB color, with a warm fallback when the light reports no color. Changes to the light alone won’t create a chip while the door is closed.

```yaml
alias: Front door chip with the porch light color
triggers:
  - trigger: state
    entity_id: binary_sensor.front_door
    to: ["on", "off"]
  - trigger: state
    entity_id: light.porch
    attribute: rgb_color
  - trigger: homeassistant
    event: start
actions:
  - choose:
      - conditions: "{{ is_state('binary_sensor.front_door', 'on') }}"
        sequence:
          - action: herald.set_chip
            data:
              entity_id: notify.living_room_tv
              id: open_front_door
              text: Front door open
              icon: mdi:door-open
              position: bottom_right
              visibility: always
              expires: 0
              style:
                chip_shape: rounded
                icon_color: >-
                  {% set rgb = state_attr('light.porch', 'rgb_color') %}
                  {{ '#%02X%02X%02X' % (rgb[0]|int, rgb[1]|int, rgb[2]|int)
                     if rgb is sequence and rgb is not string and rgb|length == 3
                     else '#FFB454' }}
      - conditions: "{{ is_state('binary_sensor.front_door', 'off') }}"
        sequence:
          - action: herald.clear_chip
            data:
              entity_id: notify.living_room_tv
              id: open_front_door
mode: queued
```

Use a contact with `on` for open and `off` for closed. If your light reports the last color even when off, add `is_state('light.porch', 'on') and` after `if` in the template. Thanks to the [first-install discussion](https://github.com/iwinties/herald/issues/1#issuecomment-7663092023) for the idea.

## Android phone alert

**Automation.** Enable the Android Companion app’s **Last notification** sensor. This example shows only the title of a new calendar alert. Replace the package name with one you trust and check that the title is suitable for everyone watching. A phone’s notification sensor is separate from the TV’s optional playback access.

```yaml
alias: Calendar alerts from my phone
triggers:
  - trigger: state
    entity_id: sensor.phone_last_notification
conditions:
  - condition: template
    value_template: >-
      {% set item = trigger.to_state %}
      {{ item is not none and trigger.from_state is not none
         and item.state not in ['unknown', 'unavailable']
         and not item.attributes.get('restored', false)
         and item.attributes.get('package') == 'com.google.android.calendar'
         and not item.attributes.get('is_ongoing', false) | bool(false) }}
actions:
  - action: herald.show_card
    data:
      entity_id: notify.living_room_tv
      id: calendar_alert
      title: Calendar
      message: "{{ (trigger.to_state.attributes.get('android.title') or 'Calendar reminder')[:100] }}"
      icon: mdi:calendar
      announce: false
      style: {duration: 10, sound: none, audio_focus: none}
mode: queued
```

## Now playing

**Automation.** Show a new track title and artist for eight seconds. Choose a player that reports `media_title`. For Herald’s own [TV media player](../docs/HOME_ASSISTANT.md#check-app-and-playback-access), use the Remote shortcut edition and enable Notification access first.

```yaml
alias: Show the next song
triggers:
  - trigger: state
    entity_id: media_player.stereo
    attribute: media_title
conditions:
  - condition: template
    value_template: >-
      {{ trigger.to_state is not none and trigger.to_state.state == 'playing'
         and trigger.to_state.attributes.get('media_title') | default('', true) | length > 0 }}
actions:
  - action: herald.show_card
    data:
      entity_id: notify.living_room_tv
      id: stereo_song
      category: media
      title: "{{ trigger.to_state.attributes.media_title[:100] }}"
      message: "{{ (trigger.to_state.attributes.get('media_artist') or 'Now playing')[:100] }}"
      announce: false
      style: {duration: 8, focus: never, sound: none, audio_focus: none}
mode: queued
```

## Live timer chip

**Automation.** Start or pause the kitchen timer. The TV counts down locally. The same action removes the chip when the timer finishes or is canceled. State and attribute changes both matter when you add time.

```yaml
alias: Kitchen timer on TV
triggers:
  - trigger: state
    entity_id: timer.kitchen
conditions:
  - condition: template
    value_template: "{{ states('timer.kitchen') in ['active', 'paused', 'idle'] }}"
actions:
  - action: herald.set_chip
    data:
      entity_id: notify.living_room_tv
      id: kitchen_timer
      timer_entity: timer.kitchen
      position: bottom_right
      visibility: always
mode: queued
```

## Live metrics

**Automation · Pro.** Turn on a toggle helper to see the battery charge. The same card refreshes every 30 seconds. It closes when the helper turns off and expires after 90 seconds if refreshes stop.

```yaml
alias: Battery level while watching
triggers:
  - trigger: state
    entity_id: input_boolean.show_battery
    to: ["on", "off"]
  - trigger: time_pattern
    seconds: "/30"
conditions:
  - condition: template
    value_template: "{{ trigger.platform == 'state' or is_state('input_boolean.show_battery', 'on') }}"
actions:
  - if: "{{ is_state('input_boolean.show_battery', 'on') }}"
    then:
      - action: herald.show_card
        data:
          entity_id: notify.living_room_tv
          id: house_battery
          title: Energy
          announce: false
          style: {duration: 90, focus: never, sound: none, audio_focus: none}
          metrics:
            - label: Battery
              value: "{{ states('sensor.battery_charge') ~ '%' if has_value('sensor.battery_charge') else 'Unavailable' }}"
    else:
      - action: herald.clear_card
        data:
          entity_id: notify.living_room_tv
          id: house_battery
mode: queued
```

## Saved message

**Script.** Run this from the script editor to show a quiet test. When calling the script from an automation, set `message` to change its text or `clear` to `true` to dismiss it early.

```yaml
alias: Living room message
fields:
  message:
    name: Message
    selector:
      text: {}
  clear:
    name: Dismiss
    selector:
      boolean: {}
sequence:
  - if: "{{ clear | default(false) | bool(false) }}"
    then:
      - action: herald.clear_card
        data:
          entity_id: notify.living_room_tv
          id: room_message
    else:
      - action: herald.show_card
        data:
          entity_id: notify.living_room_tv
          id: room_message
          title: Home
          message: "{{ message | default('Test message from Home Assistant', true) }}"
          announce: false
          style: {duration: 12, sound: none, audio_focus: none}
mode: queued
```

## Frigate camera alert

**Script.** Call this from the matching camera’s Frigate automation. Use the live camera entity from Home Assistant. Your existing Frigate trigger decides which events merit an alert.

```yaml
alias: Driveway camera alert
sequence:
  - action: herald.show_card
    data:
      entity_id: notify.living_room_tv
      id: driveway_alert
      category: camera
      title: Driveway
      look: viewport
      video: {camera: camera.driveway, muted: true}
      announce: false
      style: {duration: 20, sound: none, audio_focus: none}
mode: queued
```

## TV dashboard

**Script · Pro.** Open an existing read-only dashboard view for 30 seconds. Use this only if that view already opens without a sign-in on the TV. Keep credentials and access tokens out of the URL. If that would require broadening access, use [Live metrics](#live-metrics) instead.

```yaml
alias: Show the energy dashboard
sequence:
  - action: herald.show_card
    data:
      entity_id: notify.living_room_tv
      id: energy_dashboard
      title: Energy
      web: {lovelace_path: /lovelace/energy, zoom: 100}
      buttons:
        - {id: close, action: dismiss, label: Close}
      announce: false
      style: {duration: 30, sound: none, audio_focus: none}
mode: queued
```

For a custom arrangement, [start with the camera example in Design Studio](../docs/EXAMPLES.md#try-herald-080). Copying YAML is free. A Pro badge describes the features the TV needs when it receives the action.
