# Home Assistant action options

Use **Developer tools → Actions** to see the fields for each action. Start with the [everyday recipes](../examples/home-assistant.md) for complete automations.

For a custom gradient, set `style.surface` to `gradient`, `sweep` or `radial` and pass a quoted string such as `gradient_stops: "#103050@0,auto@35,#80501B34@100"` inside `style`. This applies to cards, monitors, Looks and resting chips. See [Gradient stops](STYLES.md#gradient-stops) for the format and TV requirements.

| When you need to… | Set |
|---|---|
| Target one TV | Put its Herald notify entity in `entity_id`, or select its device in the editor. Untargeted visual actions reach every paired TV. |
| Target a speaker | Put the Cast media player in `speakers`. Untargeted announcements, sounds and explicitly spoken cards reach every paired TV and configured speaker. |
| Show and speak a card | Set `announce: true` on `herald.show_card`. The title and message supply the speech. Override it with `announce_text`, or use `announce: false` to silence a speaking category. |
| Change speech timing | On a spoken card, `announce_timing: now` shows the card immediately. Use `with_voice` to show it when speech starts. |
| Play a recording | Supply one of `message`, `media` or base64 `audio` to `herald.announce`. For a sound without the announcement chime, use `herald.play_sound`. |
| Change the voice or chime | Set `tts` for a single call, or [configure a shared voice](VOICE.md). Set `chime: false` for a silent introduction. |
| Retry the same announcement | Reuse its `request_id`. Omit the ID for a new announcement or supply a fresh one. |
| Inspect delivery | Set `response_variable: delivery` on the action. Each selected target reports its result. Without a response variable, all-target failure raises an error and partial failures are logged. |
| Restore a saved configuration | Choose the TV and `snapshot` timestamp with `herald.restore_settings`. Omit the timestamp for the newest snapshot. |

## Diagnose a camera or announcement

If the TV's hardware decoder fails or shows no picture, Herald retries once with a software decoder. The TV log then contains `software decoder retry`. A camera without a stream source, or whose stream the TV cannot play or usually cannot reach, plays over WebRTC. Set `video.transport` to `stream` or `webrtc` to force one path. TVs running 0.6.2 or later play `rtsps` cameras directly; for a typed `rtsps` URL with a self-signed certificate, add `verify_ssl: false` (see [rtsps cameras](HOME_ASSISTANT.md#rtsps-cameras)).

Download diagnostics from the affected TV or **Herald settings** entry. For a delayed camera, compare HA preparation time with the receiver’s first-frame time. A missing still can mean the snapshot was stale or live video arrived first. For a missed announcement, compare target acceptance, skip reason and any observed playback. [Download and share diagnostics](HOME_ASSISTANT.md#sharing-diagnostics)
