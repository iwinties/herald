# Migrating existing notifications

Use the optional TvOverlay HTTP listener to keep existing senders working. For Home Assistant actions that replace TvOverlay, PiPup or Notifications for Android TV, follow the [migration guide](MIGRATION.md). On Homey, openHAB, Jeedom, Hubitat, ioBroker or Node-RED, start with [Herald without Home Assistant](WITHOUT_HOME_ASSISTANT.md).

1. Open **Integrations → TvOverlay** on the TV. Samsung and LG have no **Integrations** menu. There, use a [Manager phone](COMPANION.md) or [`PUT /v1/settings`](API.md#put-v1settings).
2. Add the sender’s numeric IPv4 or IPv6 address or CIDR. Allow only trusted senders.
3. Enable the separate listener (default port 5001). Use **More options** to change the category or port. If the port is busy, choose another and update the sender.

Herald’s native API keeps its own port and pairing. [TvOverlay REST field reference](https://github.com/gugutab/TvOverlay#rest-api)

### Existing add-ons

These add-ons were written for TvOverlay. Herald 0.9.0 and later accept the messages they send (`ha-tvoverlay_ui` connection probes and numeric-string expirations need `0.15.1`, Samsung `0.6.4`, or LG `0.5.2`). That was tested with Herald’s code and copies of those messages, not with a real hub and TV.

| Sender | What Herald accepts |
|---|---|
| [TvOverlay UI for Home Assistant (`ha-tvoverlay_ui`)](https://github.com/manjotsc/ha-tvoverlay_ui) | Adding and reconfiguring the TV (`POST /notify {}` probe), polling `GET /get`, `tvoverlay_ui.notify` cards (text, images and video), and `tvoverlay_ui.notify_fixed` / `clear_fixed` chips. Control switches and sliders write `/set/*`, which Herald ignores. |
| [TvOverlay app for Homey](https://github.com/steffjenl/com-homey-tvoverlay) | Adding the TV, text, pictures and video. Its screen-on and layout cards do nothing on Herald. |
| [Android Notifications binding for openHAB](https://community.openhab.org/t/164620) | Finding the TV, the online check, cards and chips. |
| [TvOverlay plugin for Jeedom](https://github.com/replicatorbe/jeedom-plugin-tvoverlaybe) | The status request, showing and removing cards, and chips. |
| Hubitat recipes that post to `/notify` | Cards, with PiPup’s `position` and `media`. |

A TvOverlay sender can’t receive button presses. Use [MQTT](WITHOUT_HOME_ASSISTANT.md) for replies.

Null or empty fields count as not sent. Colors can have 6 or 8 hex digits, with or without `#`. Eight digits start with the opacity.

### POST /notify

The card inherits the category’s Look, style overrides (including **Sound** (`chime` or `clip:<key>`), **Sound volume**, **Video sound** and **Audio focus**) and announcement default. On Android TV and Fire TV, open **Categories → General** (or the category chosen under **Integrations → TvOverlay → More options**) and set **Sound** to **Chime** to play a chime without pausing playback, or turn on **Speak cards aloud** for chime + TTS. Your request can change the corner and duration for this card. It can’t override `announce`. For speech on a media card, include a title or message. Even if speech is refused and the card appears silently, the success reply keeps its usual format. An empty JSON body (`{}` or all-null fields) acknowledges a sender’s connection check with `200` without showing a card.

| Field | Status | Herald behavior |
|---|---|---|
| id | Applied | Card ID, generated if omitted. Repeat to update. Numbers work. Text outside Herald’s ID format, such as a name with spaces, gets a fixed replacement ID. |
| title | Applied | Card title |
| message | Applied | Card message |
| source, appTitle | Applied | Card from. `source` wins when both are sent. |
| image | Applied | HTTP/S image URL, base64 or a bundled `mdi:name`. Empty and unknown MDI candidates fall through to largeIcon. |
| video | Applied | Video URL, RTSP, HLS, DASH or progressive HTTP/S. RTSP uses RTP over TCP. Category video_sound determines audio. |
| largeIcon | Applied | Same picture formats, used when image is absent, empty or an unknown MDI name. |
| smallIcon | Applied | A recognized `mdi:name` sets the header icon. |
| smallIconColor, color | Applied | Icon tint. `smallIconColor` wins when both are sent. |
| corner | Applied | top_start, top_end, bottom_start, bottom_end map to top_left, top_right, bottom_left, bottom_right respectively. Other values give bad style. |
| duration, seconds | Applied | Native duration in seconds, 3–3600 or 0 until cleared/capped, as a number or text. 1 or 2 removes the card with that ID. If there is none, the card shows for 3 seconds. `duration` wins when both are sent. |
| position | Applied | PiPup’s number when there is no `corner`: 0 top right, 1 top left, 2 bottom right, 3 bottom left, 4 center. Other values give bad style. |
| media.video.uri, media.image.uri | Applied | PiPup’s video or picture address, used when `video` or `image` is not set. |
| media.web, titleColor, titleSize, messageColor, messageSize, backgroundColor | Ignored | Set colors and sizes in the category’s Look. Web pages need the [native API](API.md) and Pro. |
| SmoothStreaming video | Unsupported | No SmoothStreaming module. |

Replace the video placeholder with a supported live camera URL.

```json
{"id":"preview","source":"Monitor","title":"Activity","message":"Live view","video":"<video-url>","corner":"top_end","duration":30}
```

The `preview` card uses the compatibility category. It shows “From Monitor” at the top right for 30 seconds. The placeholder stays until the first video frame. Sound follows the category and starts off. If the stream fails, the card stays until the timer ends.

### POST /notify_fixed

| Field | Status | Herald behavior |
|---|---|---|
| id | Applied | Required chip ID, as text or a number. |
| visible | Applied | Boolean false deletes immediately. True upserts unless expiration is due. |
| icon | Applied | Native built-in name, `mdi:<name>`, `emoji:<text>` or `image:<cached-key>`. A picture sent as a URL or base64 is left out and the text still shows. Without text it gives bad chip. |
| message, text | Applied | Chip text, up to 40 characters. Empty requires an icon other than none. `message` wins when both are sent. |
| messageColor, textColor | Applied | Label color. `messageColor` wins when both are sent. |
| iconColor | Applied | Chip color, #RRGGBB. |
| borderColor | Applied | #RRGGBB gives the chip a thin outline. |
| backgroundColor | Applied | #RRGGBB sets the chip fill. |
| shape | Applied | rectangular, rounded or circle. A labeled circle uses a pill. |
| expiration | Applied | Integer or numeric string ≥1000000000 is epoch seconds. Smaller integers or numeric strings are relative seconds. Ordered duration strings may contain y, w, d, h, m, s (365-day years, 7-day weeks). Cap 604800 s. Absent/zero means never, negative seconds or a due epoch deletes, malformed values give bad chip. |

Fixed notifications count toward this TV’s [status chip allowance](MIGRATION.md#keep-your-original-free-limits) (3 on New Free, 12 on Original Free and Pro). Updating an existing ID reuses its slot.

### Status

`GET /get` tells an allowed sender about this TV. Each TV reports its own ID, the same one MQTT topics use.

```json
{"success":true,"result":{"status":{"id":"<device UUID>","version":"<version>","isScreenOn":true,"permissionState":"GRANTED"},"settings":{"deviceName":"Living Room","remotePort":5001,"pixelShift":true},"notifications":{"displayNotifications":true,"displayFixedNotifications":true,"notificationDuration":10},"overlay":{"overlayVisibility":0,"clockOverlayVisibility":0,"hotCorner":"top_end"}}}
```

| Field | Meaning on Herald |
|---|---|
| id, version | This TV’s ID and Herald’s version, both as text |
| isScreenOn | Whether the screen is on now |
| permissionState | `GRANTED` when Herald may draw over other apps, otherwise `DENIED` |
| deviceName, remotePort, pixelShift | The TV’s name, this listener’s port and the pixel shift setting |
| displayNotifications | False when Do Not Disturb is on or the listener’s category is hidden on this TV |
| displayFixedNotifications | False when Do Not Disturb is on or status chips show on demand |
| notificationDuration | The category’s duration in seconds |
| overlayVisibility | Program tint in percent |
| clockOverlayVisibility | 0 when the clock is off, otherwise its opacity in percent, at most 95 |
| hotCorner | The category’s corner. Absent when cards show somewhere other than a corner. |

`GET /get/status`, `/get/settings`, `/get/notifications` and `/get/overlay` return one part as `result`. `GET /notifications` returns the notifications part. The reply never includes tokens, paired devices, broker details, cards, chips or camera addresses. `/get/mqtt` and `/get/fixed_notifications` aren’t available. Herald leaves out `batteryOptimizationState`.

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
| /set/screen_on | Any | Ignored | Cards that arrive while the screen is off follow their category. To wake an Android TV or Fire TV, send a [native card](API.md#post-v1cards) with `wake: true`. |
| /add_notification_layout, /delete_notification_layout | Any | Unsupported | No TvOverlay presets. Use [Looks](STYLES.md). |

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
