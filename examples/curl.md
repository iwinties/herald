# A notification from a shell

Use Bash and curl. Run the [certificate bootstrap](../docs/API.md#herald-https-api-2) to set `box` and verify the public key `pin`, then use the [pairing example](../docs/API.md#pairing-and-device-identity) to obtain `HERALD_TOKEN`. Keep the credential in the client environment. Run the examples in that same Bash session so they reuse your verified address, pin and authorization helper.

## Show a motion alert

Show five seconds of muted camera video over the current program. Leave out `buttons` to keep the remote with the program. Replace the stream URL with one the TV can reach, or omit `video` for a text-only alert.

```bash
herald -fsS -H @<(auth) "$box/v1/cards" --json '{
  "title":"Motion detected", "message":"Meadow camera", "icon":"mdi:motion-sensor",
  "look":"glass", "announce":false,
  "video":{"url":"rtsp://meadow.example/live","muted":true},
  "style":{"placement":"top_left","duration":5,"sound":"none","transition_out":"fade"}
}'
```

## Ask for a reply

```bash
herald -fsS -H @<(auth) "$box/v1/cards" --json \
  '{"id":"update","title":"Update available","message":"Press OK to acknowledge","buttons":[{"id":"ack","label":"OK"}]}'
```

Inspect that card with `GET /v1/cards/update`. To dismiss it from the sender, use `DELETE /v1/cards/update`.

## Speak an announcement

```bash
herald -fsS -H @<(auth) "$box/v1/announce" --json \
  '{"text":"Update ready","request_id":"update-1"}'
```

Reuse `update-1` if retrying that same announcement after losing a reply. Choose a fresh ID for the next announcement. [Route reference](../docs/API.md)

## Open and focus a camera monitor

After pairing, use the same `box`, `herald` and `auth` from above. Replace the stream URLs with addresses reachable from the TV. For one camera, `streams` can be a single URL. For several, pass them in browsing order.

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

Back leaves the corner monitor visible and returns the remote to the program. To regain focus at the same camera:

```bash
herald -fsS -H @<(auth) -X POST "$box/v1/monitors/outside/focus" --json '{}'
```

When finished, close the monitor:

```bash
herald -fsS -H @<(auth) -X DELETE "$box/v1/cards/outside"
```

[See the camera switch](../docs/EXAMPLES.md#browse-more-than-one-feed) · [Monitor fields and limits](../docs/API.md#camera-monitors)

## Show a frameless live camera

Hide the top bar and `"Live"` label, crop the picture to fill the frame, and slide buttons in only while focused:

```bash
herald -fsS -H @<(auth) "$box/v1/cards" --json '{
  "category":"camera", "title":"Front Door",
  "video":{"url":"rtsp://porch.example/live","muted":true},
  "buttons":[{"id":"expand","label":"Expand","action":"expand"},{"id":"dismiss","label":"Dismiss","action":"dismiss"}],
  "style":{"placement":"top_right","size":"small","camera_header":"none","live_badge":"hide","camera_buttons":"on_focus","media_fit":"crop"}
}'
```

## Open a status overlay

Enable an on-demand pill clock with short date and configure how the HUD responds when an interactive card arrives (`pause`, `keep`, or `close`), then open and close the HUD on this TV. To include cameras, add `"visibility":"hud"` to the monitor request above.

```bash
herald -fsS -H @<(auth) -X PUT "$box/v1/settings" --json '{
  "display":{"clock_enabled":true,"clock_visibility":"on_demand","clock_pill":true,"clock_date":"short","hud_on_card":"pause"}
}'
herald -fsS -H @<(auth) -X PUT "$box/v1/hud" --json '{"open":true}'
herald -fsS -H @<(auth) "$box/v1/hud"
herald -fsS -H @<(auth) -X PUT "$box/v1/hud" --json '{"open":false}'
```
