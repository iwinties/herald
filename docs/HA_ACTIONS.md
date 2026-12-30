# Home Assistant action options

Start with an [everyday automation](../examples/home-assistant.md). Open **Developer tools → Actions** to see its fields. For complete triggers and scripts, [use any of the ten blueprint workflows without importing a blueprint](../examples/automations.md).

### Find a field in the action editor

Choose the TV first. A device or its notification entity is enough. For a ready-to-run action with the TV selected, [open Starter YAML](HOME_ASSISTANT.md#starter-yaml).

| Action | Where to look |
|---|---|
| Show card | **Camera and media** for a feed, **Buttons and replies** for controls, **When to show** / **Maximum wait** for deferred delivery (TV Pro), **Speak this card** for speech |
| Show camera monitor | **Playback and rotation** for timing, **Buttons and replies** for controls |
| Choose viewing mode / Update viewing context | Explicit TV target (`viewing_v1`, TV Pro). Pick `mode` (`normal`, `auto`, `cinema`, `gaming`, `guest`, `night`) and optional `exit_guest`, or publish source entities / explicit `playback`, `source`, `presence` with `ttl_s`. |
| Change TV audio | Explicit TV target (`herald.set_audio`; admin or `POLICY_CONTROL`). Set `volume_tv` (0–100), `chime` or `dnd`, or expand **Attached speaker** for `volume_speaker` and `speaker_at_night` (`always`, `urgent`, `never`) on TVs with a `speaker` output. |
| Select Quick Controls panel | Explicit TV target and saved `panel_id` (`panels_v1`, TV Pro) |
| Run a camera tour | Explicit TV target, `tour_id`, `source` (`home_assistant` or `tv`) and `action` (`start`, `pause`, `resume`, `previous`, `next`, `stop`; TV Pro) |
| Set status chip | **Button and reminders** for interaction, **Timer and countdown** for time, **Tile and state** for live values |
| Announce | **Voice and language** for speech, **Recorded audio** for a file, **On-screen card** for text |
| Play sound | **Sound and volume** for playback options |
| Change TV display | **Clock style and position**, **Chip layout** and **Panels by position** for on-screen placement |

Expanding a section only changes the editor. Keep the same keys under `data` in YAML, including nested values under `style` or `video`.

### Common options

**Look** on a card, status chip or camera monitor and **Chip Look** in **Change TV display** offer all 74 built-in Looks. You can also type a saved Look’s exact name or ID. Home Assistant checks each selected TV separately. For example, `Movie Night` can use different colors on two TVs. An exact ID takes precedence. If two Looks have the same name, the error lists the IDs so you can choose one.

[Move artwork on a card](EXAMPLES.md#move-the-artwork) with `style.effect_x`, `style.effect_y` and `style.effect_scale`. For patterns on cards or chips, use `pattern_x`, `pattern_y`, `pattern_scale` and `pattern_mode` under `style`. Coordinates use 0 to 100, or -1 for Auto. Sizes use 40 to 600 in steps of 10. The new visual options require 0.8.0 and Pro on the TV. [Style reference](API.md#position-effects-and-patterns)

For a custom gradient, set `style.surface` to `gradient`, `sweep` or `radial`. Add a quoted value such as `gradient_stops: "#103050@0,auto@35,#80501B34@100"` under `style`. Cards, monitors, Looks and resting chips support [gradient stops](STYLES.md#gradient-stops) on compatible Pro TVs.

| When you need to… | Set |
|---|---|
| Target one TV | Pass its Herald notify entity in `entity_id` or select its device. `herald.set_audio`, viewing, panel and tour actions require explicit targets; untargeted cards/monitors go to all paired TVs. |
| Change TV audio or DND | Call `herald.set_audio` with explicit target(s) and `volume_tv`, `chime`, `dnd`, or (with `speaker` output) `volume_speaker` / `speaker_at_night`. Or use per-TV entities (`announcement_volume`, `speaker_volume`, `announcement_chime`, `speaker_at_night`, `viewing_mode`). |
| Hold a routine card | For a silent text or still-image card without actions, use `delivery: on_pause` or `next_available` with `wait_s: 120` (TV Pro). [Link playback first](HOME_ASSISTANT.md#viewing-modes). |
| Turn the TV on first | Set `wake: true` on `herald.show_card` or `herald.show_monitor`. On a card that closes by itself, `turn_off_after: true` turns the TV off again if nobody used it. [What each TV can do](HOME_ASSISTANT.md#turn-the-tv-on-for-a-card) |
| Choose a mode or supply playback | `herald.set_viewing_mode` uses `mode`. `herald.set_viewing_context` publishes one expiring snapshot. [Setup and examples](HOME_ASSISTANT.md#viewing-modes) |
| Switch a saved panel | `herald.select_quick_controls_panel` with `panel_id`. [Choose the ID](QUICK_CONTROLS.md#saved-panels) |
| Run a tour | `herald.run_camera_tour` with `tour_id` and `action`. Choose `source: tv` only for tours saved on that TV. [Camera tours](CAMERAS.md#saved-camera-tours) |
| Let motion choose the camera | Use the [Follow motion](HOME_ASSISTANT.md#follow-motion) blueprint (Pro). It calls `herald.follow_motion` for you. To switch feeds yourself, use `herald.select_monitor_feed`. |
| Target a speaker or override Cast volume | Put Cast media players in `speakers`. Pass `volume` (`0`–`100`) to temporarily set Cast volume (`volume / 100`) for that call only, restoring the previous level afterward. |
| Show and speak a card | Set `announce: true` on `herald.show_card`, or omit `announce` in a speaking category (`category.announce: true`; unknown categories fall back to `general`). Override text with `announce_text`, or silence with `announce: false`. Deferred, `toggle`, `camera_toggle`, camera-control and media-only cards automatically send `announce: false`, and inferred category Cast playback fails closed if any targeted TV is in Guest mode or unreadable. |
| Bypass quiet viewing or DND | Set `urgent: true` (or use `doorbell` / `high` / `critical` on spoken cards) to bypass default Cinema/Gaming/Night (`quiet`) and DND (`dnd`). Guest (`privacy`) silences all audio. |
| Show a clock or the time left | Set `live_text: true` on `herald.show_card` and write `{clock}` or `{remaining}` in the title or message. [Example](#show-the-time-left) |
| Change speech timing | On a spoken card, `announce_timing: now` shows the card immediately. Use `with_voice` to show it when speech starts. |
| Play a recording | Supply one of `message`, `media` or base64 `audio` to `herald.announce`. For a sound without the announcement chime, use `herald.play_sound`. |
| Change the voice or chime | Set `tts` for a single call, or [configure a shared voice](VOICE.md). Set `chime: false` for a silent introduction. |
| Retry the same announcement | Reuse its `request_id`. Omit the ID for a new announcement or supply a fresh one. |
| Turn a card on or off from a button or key | Call `herald.show_card` with `toggle: true` (or `camera_toggle: true` for a camera), a dedicated `id` and one TV. Use the same call to close it. |
| Add quick replies | Give `herald.show_card` with video or `herald.show_monitor` an `id` and `camera_controls` with an `id` plus a label, icon or both per entry. [Set up the actions](CAMERAS.md#add-a-reply). |
| Pick controls for each source | Use `streams[].buttons` on a single or rotating monitor (Pro). Or use `camera_controls` with a zero-based `feed` on every entry. Do not mix the two formats. |
| Frame the subject | Set `video.crop` or `streams[].crop` with `x`, `y` and `zoom`. [Frame a camera](CAMERAS.md#frame-a-camera). |
| Inspect delivery | Set `response_variable: delivery` on the action. Each selected target reports its result. Without a response variable, all-target failure raises an error and partial failures are logged. |
| Restore a saved configuration | Choose the TV and `snapshot` timestamp with `herald.restore_settings`. Omit the timestamp for the newest snapshot. |

## Show the time left

With `live_text: true`, a card replaces `{clock}` with the time in the TV’s own 12 or 24-hour format and `{remaining}` with the time left. The TV updates both while the card is on screen. This card follows a dishwasher timer:

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: dishwasher
  title: Dishwasher
  message: "Done in {remaining}"
  live_text: true
  countdown_until: timer.dishwasher
```

`countdown_until` takes a running timer or a date and time, such as `"2026-12-24 18:00"`. A time without a zone is in Home Assistant’s time zone. Without `countdown_until`, `{remaining}` counts down to when the card closes and stays empty on a card that has no end. A timer that is idle or paused is an error, so start it first. Home Assistant reads the timer when it sends the card. If the timer changes later, send the card again with the same `id`.

A spoken card leaves both out of the speech. Live text needs TV app `0.12.0` or later (Samsung `0.5.0`, LG `0.3.0`). On an older one the action fails with a message to update.

## Camera buttons in Home Assistant

For a ready-made listener, [generate both parts in Studio](CAMERAS.md#generate-the-yaml) or [use a blueprint](HOME_ASSISTANT.md#blueprints). A button label by itself never runs a Home Assistant action.

- With `herald.show_card`, set a stable `id`, `video` and `announce: false`. With `herald.show_monitor`, set an `id` and `streams`. Use `camera_controls` for one reply on New Free, up to three on Original Free or four on Pro. Herald keeps every requested reply and Dismiss. It adds Expand only if there’s room. In integration `0.15.0` and later, a request over a Free limit shows the buttons that fit, lists what was left out, and adds a repair item ([Over a Free limit](HOME_ASSISTANT.md#over-a-free-limit)). Each needs a distinct `id` other than `expand` or `dismiss`, and a `label`, `icon` or both. An empty list gives you Expand and Dismiss. If every reply has only an icon, the navigation buttons use icons too.
- To show only Expand and Dismiss as icons, use `camera_controls: []` and `style: {camera_buttons: floating, camera_header: none}`. With icon-only replies on some feeds, the other feeds keep icon navigation.
- Set `camera_navigation_first: true` alongside `camera_controls` to start on Expand or Dismiss. The doorbell blueprints and new two-button Free TVs default to navigation first. Existing direct calls on Original Free TVs keep replies first. Set the flag explicitly to choose your order. [Hide the button bar](CAMERAS.md#floating-camera-icons).
- For a custom layout, use `buttons` instead. Never combine it with `camera_controls` in the same call, including inside a stream. A monitor layout needs exactly one Dismiss. [Compare Free and Pro](CAMERAS.md#choose-a-button-layout).
- `toggle: true` (integration `0.15.0+`) needs one explicitly selected TV, a dedicated card ID and no announcement, and works for any card type (text, image, metrics, web or video). `camera_toggle: true` remains supported as a camera-only alias requiring `video`. [Toggle a card](../examples/home-assistant.md#toggle-an-image-or-info-card) · [Toggle a camera](../examples/home-assistant.md#toggle-one-camera). The native [TV API](API.md#camera-framing-and-button-events) receives ordinary buttons and card requests.

## One reply across TVs

Set `first_reply: true` on **Show card** or **Show monitor** and select at least two different Herald Pro TVs (Android TV / Fire TV `0.8.0+`, Samsung Tizen `0.3+`, or LG webOS `0.1+`). Provide an explicit card ID and at least one `camera_controls` item. Use a camera card or an independent monitor. A remote toggle still targets one TV. Omit the option for independent replies.

A selected TV that doesn’t answer only misses the card. The others show it, and even a single one can take the reply. A TV that is on but can’t take part, for example without Pro, stops the action before any TV shows the card.

[Copy a complete, silent automation from Studio](STUDIO_RECIPES.md#reply), or use the [doorbell blueprints](CAMERAS.md#one-reply-across-tvs). For your own listener, filter `herald_event` for `type: card.button`, `camera_control: true`, `first_reply: true`, the expected card ID, button, originating TV and feed. Claim the press **before** your actions.

```yaml
- action: herald.claim_reply
  data:
    device_id: "{{ trigger.event.data.device_id }}"
    id: "{{ trigger.event.data.id }}"
    button: "{{ trigger.event.data.button }}"
    receipt: "{{ trigger.event.data.button_receipt }}"
  response_variable: reply
- condition: template
  value_template: "{{ reply.accepted | default(false) }}"
```

Continue only on success. Run your own steps, then [confirm the press](#confirm-a-button-press) with the same device and receipt. The other TVs see the room name if an area is set. A failed or missing response must stop this run. Don’t retry. Keep separate listeners for ordinary buttons from also handling `first_reply` events.

### Let phones answer

Needs Herald integration `0.15.0` or later. Add `reply_phones` with the device IDs of phones that run the Home Assistant app. They ring at once, and the first press on a TV or a phone wins. One TV and one phone are enough. At least one TV must be selected and have Pro. TVs that are off or not loaded yet don’t hold up the phones.

```yaml
- action: herald.show_card
  data:
    device_id: [your_tv_device_id]
    id: front_door
    title: Front Door
    video: {camera: camera.front_door}
    camera_controls:
      - {id: coming, label: Coming}
      - {id: leave_it, label: Leave it there}
    first_reply: true
    reply_phones: [your_phone_device_id]
    phone_message: Someone is at the door.
    phone_unlock: false
```

`phone_message` is optional. `phone_unlock: true` asks for an unlocked phone before a reply runs. The phone shows the first Home Assistant camera of the card. It can’t open a direct stream URL.

A press on a phone sends the same `herald_event` as a press on a TV, with the phone in `device_id`, `phone: true` and the person’s name in `answered_by`. Claim and confirm it the same way, with that `device_id`. The response of the action has one entry for each phone.

## Confirm a button press

Keep a card open with `keep: true` on an event button. In the matching HA automation, **after** your chosen actions, add this last step. The [doorbell example](../examples/automations.md#doorbell-and-a-reply) includes the TV and button checks. The updated blueprints and Studio already add the step for you.

```yaml
- if: "{{ trigger.event.data.get('button_receipt') is string }}"
  then:
    - action: herald.confirm_button
      continue_on_error: true
      data:
        device_id: "{{ trigger.event.data.device_id }}"
        receipt: "{{ trigger.event.data.button_receipt }}"
```

The blue arrow marks a press on the TV. A green check means HA reached this step. A script started with `script.turn_on` can still be running. Listen at the speaker to verify speech.

The receipt works once, on the originating TV, within 15 seconds of the latest press on that card. A new press, replacement, dismissal or camera switch can make an earlier confirmation too late. If you only see the arrow, check the automation trace before pressing again. A missing confirmation leaves the action result unknown.

## Diagnose a camera or announcement

If the hardware decoder fails or shows no picture, Herald tries software once. Look for `software decoder retry` in the TV log.

If the camera lacks a stream source or the TV can’t play or reach the stream, Herald can use WebRTC. Set `video.transport` to `stream` or `webrtc` to force a path. TV app 0.6.2 and later support direct `rtsps`. For a self-signed URL you enter yourself, `verify_ssl: false` disables certificate checks. Review [rtsps cameras](HOME_ASSISTANT.md#rtsps-cameras) first.

[Download diagnostics](HOME_ASSISTANT.md#sharing-diagnostics) from the affected TV or **Herald settings**, or call the admin-only `herald.collect_diagnostics` action (with `run_probe: true` when no camera is currently showing on the TV) to collect a sanitized bundle in **Developer tools → Actions**:

```yaml
action: herald.collect_diagnostics
data:
  device_id:
    - <your_herald_tv_device_id>
  run_probe: true
response_variable: herald_diag
```

Share only the nested `diagnostics` object for the affected TV after reviewing it.

- For slow video, compare Home Assistant preparation time with the TV’s first-frame time and `receiver_diagnostics.media_attempts[].stages_ms`. A missing still may mean the snapshot was stale or live video arrived first.
- For a missed announcement, check target acceptance, skip reasons (`quiet`, `dnd`, `privacy`, `quiet hours`, `duplicate`, `unavailable` — all recorded under `skipped`, not `failed`) and playback receipts. Inspect `status.viewing_mode`, `viewing_selection`, `last_audio` and Android `status.tv.stream_music_*` to see whether a mode, DND or TV mute silenced output.
