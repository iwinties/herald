# Migrating existing notifications

Use the optional TvOverlay HTTP listener to keep existing senders working. For Home Assistant actions that replace TvOverlay, PiPup or Notifications for Android TV, follow the [migration guide](MIGRATION.md).

1. Open **Integrations → TvOverlay** on the TV.
2. Add the sender’s numeric IPv4 or IPv6 address or CIDR. Allow only trusted senders.
3. Enable the separate listener (default port 5001). Use **More options** to change the category or port. If the port is busy, choose another and update the sender.

Herald’s native API keeps its own port and pairing. [TvOverlay REST field reference](https://github.com/gugutab/TvOverlay#rest-api)

### POST /notify

The card inherits the category’s Look, style overrides and announcement default. Your request can change the corner and duration for this card. It can’t override `announce`. For speech on a media card, include a title or message. Even if speech is refused and the card appears silently, the success reply keeps its usual format.

| Field | Status | Herald behavior |
|---|---|---|
| id | Applied | Card ID, generated if omitted. Repeat to update. |
| title | Applied | Card title |
| message | Applied | Card message |
| source | Applied | Card from |
| image | Applied | HTTP/S image URL, base64 or a bundled `mdi:name`. Empty and unknown MDI candidates fall through to largeIcon. |
| video | Applied | Video URL, RTSP, HLS, DASH or progressive HTTP/S. RTSP uses RTP over TCP. Category video_sound determines audio. |
| largeIcon | Applied | Same picture formats, used when image is absent, empty or an unknown MDI name. |
| smallIcon | Applied | A recognized `mdi:name` sets the header icon. |
| smallIconColor | Applied | #RRGGBB sets the icon tint. |
| corner | Applied | top_start, top_end, bottom_start, bottom_end map to top_left, top_right, bottom_left, bottom_right respectively. Other values give bad style. |
| duration | Applied | Native duration in seconds, 3–3600 or 0 until cleared/capped. |
| SmoothStreaming video | Unsupported | No SmoothStreaming module. |

Replace the video placeholder with a supported live camera URL.

```json
{"id":"preview","source":"Monitor","title":"Activity","message":"Live view","video":"<video-url>","corner":"top_end","duration":30}
```

The `preview` card uses the compatibility category. It shows “From Monitor” at the top right for 30 seconds. The placeholder stays until the first video frame. Sound follows the category and starts off. If the stream fails, the card stays until the timer ends.

### POST /notify_fixed

| Field | Status | Herald behavior |
|---|---|---|
| id | Applied | Required chip ID. |
| visible | Applied | Boolean false deletes immediately. True upserts unless expiration is due. |
| icon | Applied | Native built-in name, `mdi:<name>`, `emoji:<text>` or `image:<cached-key>`. URL and base64 icon values give bad chip. |
| message | Applied | Chip text. Empty requires an icon other than none. |
| messageColor | Applied | #RRGGBB sets the label color. |
| iconColor | Applied | Chip color, #RRGGBB. |
| borderColor | Applied | #RRGGBB gives the chip a thin outline. |
| backgroundColor | Applied | #RRGGBB sets the chip fill. |
| shape | Applied | rectangular, rounded or circle. A labeled circle uses a pill. |
| expiration | Applied | Integer ≥1000000000 is epoch seconds. Smaller integers are relative seconds. Ordered duration strings may contain y, w, d, h, m, s (365-day years, 7-day weeks). Cap 604800 s. Absent/zero means never, negative seconds or a due epoch deletes, malformed values give bad chip. |

### Settings routes

These POSTs acknowledge bounded payloads with `ignored by Herald`. Configure actual behavior in Herald's settings.

| Route | Field | Status | Effect or native equivalent |
|---|---|---|---|
| /set/overlay | clockOverlayVisibility | Ignored | Display → Clock or native `display.clock_enabled` |
| /set/overlay | overlayVisibility | Ignored | Display → More options or native `display.tint_opacity` |
| /set/overlay | hotCorner | Ignored | Per-category placement |
| /set/notifications | displayNotifications | Ignored | Per-category show_here |
| /set/notifications | displayFixedNotifications | Ignored | Manage individual chips |
| /set/notifications | notificationLayoutName | Unsupported | No TvOverlay presets |
| /set/notifications | notificationDuration | Ignored | Per-category duration |
| /set/notifications | fixedNotificationsVisibility | Ignored | Native chip styling |
| /set/settings | deviceName | Ignored | device.name |
| /set/settings | remotePort | Ignored | device.port or compat.tvoverlay.port |
| /set/settings | displayDebug | Ignored | About |
| /set/settings | pixelShift | Ignored | display.pixel_shift |
| /set/mqtt | displayMqttStatusChange | Ignored | Broker status in diagnostics |
| /set/mqtt | mqttConfig | Ignored | Configure broker in Herald |
| /set/mqtt | mqttConfig.broker | Ignored | mqtt.host |
| /set/mqtt | mqttConfig.port | Ignored | mqtt.port |
| /set/mqtt | mqttConfig.user | Ignored | mqtt.username |
| /set/mqtt | mqttConfig.password | Ignored | mqtt.password |

### Notifications for Android TV

Move these fields to a native card or the Home Assistant `herald.show_card` action. Herald doesn’t accept the original protocol. [Home Assistant integration reference](https://www.home-assistant.io/integrations/nfandroidtv/)

| Option | Herald equivalent |
|---|---|
| position | style.placement, e.g. top_right |
| duration | style.duration in seconds |
| fontsize | style.text_size |
| transparency | style.opacity is percent **opaque**. Subtract transparency percent from 100 and round to a multiple of 5. |
| background color | style.background, #RRGGBB |
| icon | Use a built-in `style.icon`, `mdi:<name>`, `emoji:<text>` or `image:<cached-key>`. |
| image | Card image (url, data, cached key or MDI artwork); HA also accepts supported media and camera sources. |
| interactive | Interactive mode is not supported. Native cards can define explicit remote-control buttons. |
