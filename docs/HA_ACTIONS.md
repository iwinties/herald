# Home Assistant action options

Start with an [everyday automation](../examples/home-assistant.md). Open **Developer tools → Actions** to see its fields. For complete triggers and scripts, [use any of the ten blueprint workflows without importing a blueprint](../examples/automations.md).

### Find a field in the action editor

Choose the TV first. A device or its notification entity is enough. For a ready-to-run action with the TV selected, [open Starter YAML](HOME_ASSISTANT.md#starter-yaml).

| Action | Where to look |
|---|---|
| Show card | **Camera and media** for a feed, **Buttons and replies** for controls, **Speak this card** for speech |
| Show camera monitor | **Playback and rotation** for timing, **Buttons and replies** for controls |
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
| Target one TV | Put its Herald notify entity in `entity_id`, or select its device in the editor. Untargeted visual actions reach every paired TV. |
| Target a speaker | Put the Cast media player in `speakers`. Untargeted announcements, sounds and explicitly spoken cards reach every paired TV and configured speaker. |
| Show and speak a card | Set `announce: true` on `herald.show_card`. The title and message supply the speech. Override it with `announce_text`, or use `announce: false` to silence a speaking category. |
| Change speech timing | On a spoken card, `announce_timing: now` shows the card immediately. Use `with_voice` to show it when speech starts. |
| Play a recording | Supply one of `message`, `media` or base64 `audio` to `herald.announce`. For a sound without the announcement chime, use `herald.play_sound`. |
| Change the voice or chime | Set `tts` for a single call, or [configure a shared voice](VOICE.md). Set `chime: false` for a silent introduction. |
| Retry the same announcement | Reuse its `request_id`. Omit the ID for a new announcement or supply a fresh one. |
| Turn a camera on or off from a key | Call `herald.show_card` with `camera_toggle: true`, `video`, a dedicated `id` and one TV. Use the same call to close it. |
| Add quick replies | Give `herald.show_card` with video or `herald.show_monitor` an `id` and `camera_controls` with an `id` plus a label, icon or both per entry. [Set up the actions](CAMERAS.md#add-a-reply). |
| Pick controls for each source | Use `streams[].buttons` on a single or rotating monitor (Pro). Or use `camera_controls` with a zero-based `feed` on every entry. Do not mix the two formats. |
| Frame the subject | Set `video.crop` or `streams[].crop` with `x`, `y` and `zoom`. [Frame a camera](CAMERAS.md#frame-a-camera). |
| Inspect delivery | Set `response_variable: delivery` on the action. Each selected target reports its result. Without a response variable, all-target failure raises an error and partial failures are logged. |
| Restore a saved configuration | Choose the TV and `snapshot` timestamp with `herald.restore_settings`. Omit the timestamp for the newest snapshot. |

## Camera buttons in Home Assistant

For a ready-made listener, [generate both parts in Studio](CAMERAS.md#generate-the-yaml) or [use a blueprint](HOME_ASSISTANT.md#blueprints). A button label by itself never runs a Home Assistant action.

- With `herald.show_card`, set a stable `id`, `video` and `announce: false`. With `herald.show_monitor`, set an `id` and `streams`. Use `camera_controls` for up to four reply definitions. Each needs a distinct `id` other than `expand` or `dismiss`, and a `label`, `icon` or both. An empty list gives you Expand and Dismiss. If every reply has only an icon, the navigation buttons use icons too.
- To show only Expand and Dismiss as icons, use `camera_controls: []` and `style: {camera_buttons: floating, camera_header: none}`. With icon-only replies on some feeds, the other feeds keep icon navigation.
- Set `camera_navigation_first: true` alongside `camera_controls` to start on Expand or Dismiss. The 0.8.0 doorbell blueprints use this order. Existing direct calls keep replies first by default. [Hide the button bar](CAMERAS.md#floating-camera-icons).
- For a custom layout, use `buttons` instead. Never combine it with `camera_controls` in the same call, including inside a stream. A monitor layout needs exactly one Dismiss. [Compare Free and Pro](CAMERAS.md#choose-a-button-layout).
- `camera_toggle: true` needs one explicitly selected TV, a dedicated card ID, video and no announcement. [Try the toggle](../examples/home-assistant.md#toggle-one-camera). The native [TV API](API.md#camera-framing-and-button-events) receives ordinary buttons and card requests.

## One reply across TVs

Set `first_reply: true` on **Show card** or **Show monitor** and select at least two different Herald Pro TVs running 0.8.0 or later. Provide an explicit card ID and at least one `camera_controls` item. Use a camera card or an independent monitor. A remote toggle still targets one TV. Omit the option for independent replies.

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

Continue only on success. Run your own steps, then [confirm the press](#confirm-a-button-press) with the same TV and receipt. The other TVs see the room name if an area is set. A failed or missing response must stop this run. Don’t retry. Keep separate listeners for ordinary buttons from also handling `first_reply` events.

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

The blue arrow marks a local press on TV 0.8.0. A green check means HA reached this step. A script started with `script.turn_on` can still be running. Listen at the speaker to verify speech.

The receipt works once, on the originating TV, within 15 seconds of the latest press on that card. A new press, replacement, dismissal or camera switch can make an earlier confirmation too late. If you only see the arrow, check the automation trace before pressing again. A missing confirmation leaves the action result unknown.

## Diagnose a camera or announcement

If the hardware decoder fails or shows no picture, Herald tries software once. Look for `software decoder retry` in the TV log.

If the camera lacks a stream source or the TV can’t play or reach the stream, Herald can use WebRTC. Set `video.transport` to `stream` or `webrtc` to force a path. TV app 0.6.2 and later support direct `rtsps`. For a self-signed URL you enter yourself, `verify_ssl: false` disables certificate checks. Review [rtsps cameras](HOME_ASSISTANT.md#rtsps-cameras) first.

[Download diagnostics](HOME_ASSISTANT.md#sharing-diagnostics) from the affected TV or **Herald settings**, or call the admin-only `herald.collect_diagnostics` action (with `run_probe: true` when no camera is currently showing on the TV) to collect a sanitized bundle in **Developer Tools → Actions**:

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
- For a missed announcement, check which targets accepted it, any skip reasons and whether a target reported playback.
