# Home Assistant action options

Start with an [everyday automation](../examples/home-assistant.md). Open **Developer tools → Actions** to see its fields. For complete triggers and scripts, [use any of the ten blueprint workflows without importing a blueprint](../examples/automations.md).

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
| Add quick replies | Give `herald.show_card` with video or `herald.show_monitor` an `id` and `camera_controls` with an `id` and `label` per entry. [Set up the actions](CAMERAS.md#add-a-reply). |
| Pick controls for each source | Use `streams[].buttons` on a single or rotating monitor (Pro). Or use `camera_controls` with a zero-based `feed` on every entry. Do not mix the two formats. |
| Frame the subject | Set `video.crop` or `streams[].crop` with `x`, `y` and `zoom`. [Frame a camera](CAMERAS.md#frame-a-camera). |
| Inspect delivery | Set `response_variable: delivery` on the action. Each selected target reports its result. Without a response variable, all-target failure raises an error and partial failures are logged. |
| Restore a saved configuration | Choose the TV and `snapshot` timestamp with `herald.restore_settings`. Omit the timestamp for the newest snapshot. |

## Camera buttons in Home Assistant

For a ready-made listener, [generate both parts in Studio](CAMERAS.md#generate-the-yaml) or [use a blueprint](HOME_ASSISTANT.md#blueprints). A button label by itself never runs a Home Assistant action.

- With `herald.show_card`, set a stable `id`, `video` and `announce: false`. With `herald.show_monitor`, set an `id` and `streams`. Use `camera_controls` for up to four reply definitions. Each needs a distinct `id` other than `expand` or `dismiss`, and a nonblank `label`. An empty list gives you Expand and Dismiss.
- For a custom layout, use `buttons` instead. Never combine it with `camera_controls` in the same call, including inside a stream. A monitor layout needs exactly one Dismiss. [Compare Free and Pro](CAMERAS.md#choose-a-button-layout).
- `camera_toggle: true` needs one explicitly selected TV, a dedicated card ID, video and no announcement. [Try the toggle](../examples/home-assistant.md#toggle-one-camera). The native [TV API](API.md#camera-framing-and-button-events) receives ordinary buttons and card requests.

## Diagnose a camera or announcement

If the hardware decoder fails or shows no picture, Herald tries software once. Look for `software decoder retry` in the TV log.

If the camera lacks a stream source or the TV can’t play or reach the stream, Herald can use WebRTC. Set `video.transport` to `stream` or `webrtc` to force a path. TV app 0.6.2 and later support direct `rtsps`. For a self-signed URL you enter yourself, `verify_ssl: false` disables certificate checks. Review [rtsps cameras](HOME_ASSISTANT.md#rtsps-cameras) first.

[Download diagnostics](HOME_ASSISTANT.md#sharing-diagnostics) from the affected TV or **Herald settings**.

- For slow video, compare Home Assistant preparation time with the TV’s first-frame time. A missing still may mean the snapshot was stale or live video arrived first.
- For a missed announcement, check which targets accepted it, any skip reasons and whether a target reported playback.
