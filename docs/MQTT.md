# Discovery and MQTT

This page lists every topic and limit. For a first card, a doorbell with replies and steps for Homey, openHAB, ioBroker, Node-RED, Jeedom and Hubitat, see [Herald without Home Assistant](WITHOUT_HOME_ASSISTANT.md).

1. On your TV, open **Integrations → MQTT**. Enter your broker address and credentials, then enable MQTT. Samsung and LG have no **Integrations** menu. There, use a [Manager phone](COMPANION.md) or [`PUT /v1/settings`](API.md#put-v1settings).
2. Subscribe to `herald/+/availability` in your MQTT client to find the TV’s topic.
3. With commands enabled, publish `Dinner is ready` to `herald/<device UUID>/cmd/notify` with **retain off**. Look for a card on the TV.

Use **More options** to change the base topic or turn off incoming commands for status only. Allow only trusted clients to publish commands.

### TV publications

In the examples, `R` means `<base_topic>/<device UUID>`. The base topic defaults to `herald`. All payloads use UTF-8.

| Topic | QoS | Retained | Payload |
|---|---:|---|---|
| R/availability | 1 | Yes | Plain `online` at connect, `offline` on disconnect or last will |
| R/state | 1 | Yes | JSON with cards_visible, cards_queued, last_card, screen_on, overlay_allowed, and sound_playing. Published on connection, then on a changed state at the 2 s sample or a refresh after 60 s since the last state publication. Android TV also publishes it before an event when the broker has been silent for a second. |
| R/quiet | 0 | Yes | Plain decimal quiet_seconds, in seconds. Published on every connection, then only for a changed value at least 30 s after the last successful quiet publication. Intermediate values coalesce. |
| R/event | 0 | No | One native event with seq, time, type and event-specific fields from the [HTTP event table](API.md#get-v1events). A chip press includes `id`, `button` and optional `occurrence`. |
| R/button | 0 | No | `{"event_type":"button","card":"notice","button":"ack"}` or `{"event_type":"dismissed","card":"notice"}`. |
| R/result | 0 | No | `{"cmd":"card","ok":true,"error":null}` or e.g. `{"cmd":"chip","ok":false,"error":"bad chip"}`. A card result includes the native `announce` object when speech was attempted, including a nested refusal. Plain notify retains only `cmd`, `ok`, `error`. Any card, notify or announce result also has `look_replaced` when the TV has no Pro and [left out a Pro Look](API.md#card-looks-without-pro). Result means command handling completed. Later display and playback outcomes use events. |

An event is sent once. Before sending one, the TV checks that a broker it has not heard from for a second still answers. Without an answer in 4 s, the TV connects again and sends the events that were waiting, unless they have waited over 30 s. Events that occur while the TV knows it has no connection are not sent later.

### Commands

Commands are on by default. Herald subscribes at QoS 1 and ignores retained deliveries. Publish with retain off. Use `mqtt.commands: false` for reporting only. The broker controls access separately from HTTP pairing. Limit publishing on all six command topics to trusted clients. Reuse the same `request_id` when retrying an announcement.

| Topic | Payload | Byte limit |
|---|---|---:|
| R/cmd/card | Native card JSON with optional `look` and `announce`, e.g. `{"id":"notice","message":"Update ready"}` | 1572864 |
| R/cmd/clear | Exactly one selector, e.g. `{"id":"notice"}`, `{"category":"general"}` or `{"all":true}` | 65536 |
| R/cmd/chip | Chip fields plus id, e.g. `{"id":"status","text":"Ready"}`. Delete with `{"id":"status","delete":true}`; delete must be boolean when present. | 65536 |
| R/cmd/announce | Native announce object, e.g. `{"text":"Ready","request_id":"update-1"}` | 3145728 |
| R/cmd/stop | Any payload, including empty | 65536 |
| R/cmd/notify | Plain UTF-8 text, at most 1000 UTF-16 units. Creates a general card with the text as its message and uses the category look and announce default. | 1572864 |

An oversized payload returns `body too large`. Invalid UTF-8 or required JSON returns `bad json`. A long notification returns `message too long`. Validation and admission errors match HTTP, including this TV’s [installation limits](MIGRATION.md#keep-your-original-free-limits) (2 buttons and 3 status chips on New Free, 4 buttons and 12 chips on Original Free, 6 buttons and 12 chips on Pro); a rejected over-limit write leaves the active card or chip board intact. Unexpected failures return `command failed`.

For a blue doorbell with a white label, publish this to `R/cmd/chip` with retain off. It clears after three minutes. Configure a persistent clock on the TV or with the authenticated settings API.

```json
{"id":"porch","text":"At the porch","position":"bottom_right","expires":180,"icon":"mdi:doorbell","style":{"icon_color":"#63B3FF","text_color":"#FFFFFF","chip_shape":"rounded"}}
```

### Home Assistant MQTT discovery

With discovery enabled, each retained QoS 1 config goes to `<discovery_prefix>/<component>/herald_<id>/<object>/config` (prefix defaults to `homeassistant`). The device advertises identifiers `["herald_<id>"]`, name, model, manufacturer Herald and sw_version. Each unique_id is `herald_<id>_<object>`.

| Component | Objects |
|---|---|
| notify | notify sends plain text to cmd/notify |
| binary_sensor | screen_on, sound_playing, overlay_allowed (diagnostic) |
| sensor | quiet_seconds (s) reads the plain `R/quiet` value with `{{ value }}`, last_card (latest card ID) |
| event | button (button and dismissed events) |

HTTP `/v1/status` still includes `quiet_seconds`.

If you turn off discovery or change the prefix, Herald clears the previous configuration topics with empty retained payloads before publishing new ones. It keeps the old prefix per broker endpoint for retries. Android Doze can interrupt outgoing MQTT connections while the TV sleeps. See the battery exemption in [Setup](SETUP.md).
