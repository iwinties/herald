# A notification from a shell

You’ll need Bash and curl. Run the [certificate check](../docs/API.md#herald-https-api-2) to set `box` and verify the public key `pin`. Then [pair your client](../docs/API.md#pairing-and-device-identity) to get `HERALD_TOKEN`.

Keep the token in the client environment. Run these examples in the same Bash session to reuse your verified address, pin and authorization helper.

## Show a motion alert

Show muted video for five seconds. Use a stream URL your TV can reach. Leave out `buttons` to keep the remote with your program, or omit `video` for a text alert.

```bash
herald -fsS -H @<(auth) "$box/v1/cards" --json '{
  "title":"Motion detected", "message":"Meadow camera", "icon":"mdi:motion-sensor",
  "look":"glass", "announce":false,
  "video":{"url":"rtsp://meadow.example/live","muted":true},
  "style":{"placement":"top_left","duration":5,"sound":"none","transition_out":"fade"}
}'
```

## Ask for a reply

Read `allowances_v1.card_buttons` in `/v1/status` for the effective limit. New Free accepts two, Original Free four and Pro six. The legacy `max_card_buttons` is the protocol ceiling. A pre-0.7.8 TV without that field accepts up to three. For a camera, [frame the picture](../docs/CAMERAS.md#frame-a-camera) and give each reply an `event` action with `keep: true`. Home Assistant or your client handles the resulting `card.button` event.

```bash
herald -fsS -H @<(auth) "$box/v1/cards" --json \
  '{"id":"update","title":"Update available","message":"Press OK to acknowledge","buttons":[{"id":"ack","label":"OK"}]}'
```

Inspect that card with `GET /v1/cards/update`. To dismiss it from the sender, use `DELETE /v1/cards/update`.

## Try a camera button

**Original Free or Pro.** This four-button example checks for a compatible TV. On a new Free TV, use the [two-button camera example](../docs/CAMERAS.md#floating-camera-icons). On 0.8.0, a paired handler can [confirm a kept press](../docs/API.md#post-v1buttonsconfirm). Replace the sample RTSP URL with a reachable camera. The card stays open for 30 seconds. Press **Coming** or **Leave it**. The loop prints the selected ID without running a device action. **Expand** and **Dismiss** are handled on the TV.

```bash
(
  set -euo pipefail
  status=$(herald -fsS -H @<(auth) "$box/v1/status")
  jq -e '.camera_crop_v1 and (if has("allowances_v1") then (.allowances_v1.card_buttons | . == 4 or . == 6) else (.max_card_buttons >= 4 and (.pro == true or .free_card_buttons == 4)) end)' <<<"$status" >/dev/null
  stream=$(jq -er '.stream' <<<"$status")
  sent=$(herald -fsS -H @<(auth) "$box/v1/cards" --json '{
    "id":"porch_sample","title":"Front door","announce":false,
    "video":{"url":"rtsp://camera.example/live","muted":true,"crop":{"x":40,"y":55,"zoom":140}},
    "style":{"duration":30,"sound":"none","audio_focus":"none"},
    "buttons":[
      {"id":"coming","label":"Coming","action":"event","keep":true},
      {"id":"delivery","label":"Leave it","action":"event","keep":true},
      {"id":"expand","label":"Expand","action":"expand"},
      {"id":"dismiss","label":"Dismiss","action":"dismiss"}
    ]
  }')
  cursor=$(jq -er 'select(.state == "showing") | .event_seq' <<<"$sent")
  end=$((SECONDS + 30))
  while (( SECONDS < end )); do
    batch=$(herald -fsS -H @<(auth) "$box/v1/events?after=$cursor&wait=3")
    jq -e --arg stream "$stream" '.stream == $stream and (.reset or .gap | not)' <<<"$batch" >/dev/null
    result=$(jq -r '[.events[] | select(.id == "porch_sample") |
      if .type == "card.button" then .button elif .type == "card.ended" then "closed" else empty end][0] // empty' <<<"$batch")
    if [[ -n $result ]]; then printf '%s\n' "$result"; break; fi
    cursor=$(jq -er '.seq' <<<"$batch")
  done
)
```

Expect `coming` or `delivery`. A terminal event without a press prints `closed`. The example stops if the TV skips the card, the event stream changes or the cursor is invalid. Check [status and button events](../docs/API.md#camera-framing-and-button-events) before retrying. For automatic Home Assistant handling, [use the generated button automation](../docs/CAMERAS.md#generate-the-yaml).

## Speak an announcement

```bash
herald -fsS -H @<(auth) "$box/v1/announce" --json \
  '{"text":"Update ready","request_id":"update-1"}'
```

Lost the reply? Reuse `update-1` to retry the same announcement. Use a new ID for the next one. [Route reference](../docs/API.md)

## Open and focus a camera monitor

Reuse `box`, `herald` and `auth` from pairing. Set `streams` to one URL the TV can reach or list several in browsing order.

```bash
herald -fsS -H @<(auth) "$box/v1/monitors" --json '{
  "id":"outside",
  "streams":[
    {"name":"Porch","url":"rtsp://porch.example/live"},
    {"name":"Driveway","url":"rtsp://driveway.example/live"}
  ],
  "preload":"next",
  "style":{"placement":"top_right","transition_stream":"slide"}
}'
```

Press **Back** to leave the corner monitor visible while you control the program. Run this request to return to the same camera.

```bash
herald -fsS -H @<(auth) -X POST "$box/v1/monitors/outside/focus" --json '{}'
```

Close the monitor when you finish.

```bash
herald -fsS -H @<(auth) -X DELETE "$box/v1/cards/outside"
```

[See the camera switch](../docs/EXAMPLES.md#browse-more-than-one-feed) · [Monitor fields and limits](../docs/API.md#camera-monitors)

## Show a frameless live camera

Hide the header and Live label, crop the picture to fit and float two icons over it. Use `floating` only when `GET /v1/status` reports `floating_icons_v1: true`. On older TVs with `style_v4`, change it to `on_focus`.

```bash
herald -fsS -H @<(auth) "$box/v1/cards" --json '{
  "category":"camera", "title":"Front Door",
  "video":{"url":"rtsp://porch.example/live","muted":true},
  "buttons":[{"id":"expand","icon":"mdi:fullscreen","action":"expand"},{"id":"dismiss","icon":"mdi:close","action":"dismiss"}],
  "style":{"placement":"top_right","size":"small","camera_header":"none","live_badge":"hide","camera_buttons":"floating","camera_icon_buttons":"bottom_end","media_fit":"crop"}
}'
```

## Open a status overlay

Set an on-demand clock with a pill background and short date. Choose what happens when an interactive card arrives (`pause`, `keep` or `close`), then open and close the HUD. For cameras, add `"visibility":"hud"` to the monitor request above.

```bash
herald -fsS -H @<(auth) -X PUT "$box/v1/settings" --json '{
  "display":{"clock_enabled":true,"clock_visibility":"on_demand","clock_pill":true,"clock_date":"short","hud_on_card":"pause"}
}'
herald -fsS -H @<(auth) -X PUT "$box/v1/hud" --json '{"open":true}'
herald -fsS -H @<(auth) "$box/v1/hud"
herald -fsS -H @<(auth) -X PUT "$box/v1/hud" --json '{"open":false}'
```
