# Herald without Home Assistant

Herald can show cards from Homey, openHAB, ioBroker, Node-RED, Jeedom, Hubitat or anything else that sends MQTT messages. MQTT also tells your system which button someone pressed on the TV.

> These recipes follow each project’s own documentation. They haven’t been tested on a real hub. Every JSON example on this page is tested with Herald’s code. [Tell us what worked and what didn’t](https://github.com/iwinties/herald/discussions).

| What you want | What to use |
|---|---|
| Cards with buttons that do something | MQTT, the rest of this page |
| To keep a TvOverlay add-on you already use | [Keep your TvOverlay add-on](#keep-your-tvoverlay-add-on). It can’t receive button presses. |
| Simple alerts from phones, scripts or services | [ntfy](NTFY.md). It can’t receive button presses. |
| Plex alerts with poster art from Tautulli | [Tautulli script](../examples/tautulli/README.md). Runs over the paired HTTPS API or the TvOverlay listener. |
| Messages, replies, saved cameras, viewing modes and TV camera tours from a phone | [Herald Companion](COMPANION.md), with Herald `0.11.0` (basic pairing from `0.9.0+`), Samsung `0.4.0` or LG `0.2.0` |
| A styled request from Design Studio or a Frigate example | [The standalone guide](STANDALONE.md) |

## Turn on MQTT

You need an MQTT broker that your TV and your hub can both reach. [Mosquitto](https://mosquitto.org/download/) is a common free choice. Some systems below include one.

1. Install Herald on the TV: [Android TV and Fire TV](SETUP.md#android-tv-and-fire-tv), [Samsung Tizen](SETUP.md#samsung-tizen) or the [LG webOS](SETUP.md#lg-webos) overlay receiver. On Android TV, open **Herald → Setup** and turn on **Show cards over other apps**.
2. Open **Integrations → MQTT**. Enter the broker’s address, port, username and password, then enable MQTT. Samsung and LG TVs have no MQTT screen: set the `mqtt` group with [`PUT /v1/settings`](API.md#put-v1settings) from a paired client.
3. In your MQTT tool, subscribe to `herald/+/availability`. The TV answers `online`. The long text between the slashes is your TV’s ID.

Replace `<TV ID>` with that ID in every example. Each TV has its own.

Keep the broker on your home network and give it a password. Anyone who can send messages to it can put cards on your TV.

## Send your first card

Send this to `herald/<TV ID>/cmd/card`:

```json cmd/card
{"id":"hello","title":"Hello","message":"Herald is connected."}
```

**Turn retain off.** Herald ignores retained messages, so an old doorbell card can’t come back when the TV reconnects. If retain is on, nothing shows and you get no error.

If the card still doesn’t show, subscribe to `herald/<TV ID>/result` and send it again. `"ok":true` means Herald accepted the card. Otherwise `error` says what is wrong. Test with the screen on. Later you can add `"wake": true` to a card so an Android TV or Fire TV turns its screen on.

For plain text without JSON, send the words to `herald/<TV ID>/cmd/notify`:

```text cmd/notify
Dinner is ready
```

## Show the doorbell with replies

Send this to `herald/<TV ID>/cmd/card` when someone rings. Use a camera address your TV can open. This version uses two buttons and works on a new Free TV.

```json cmd/card
{
  "id": "doorbell",
  "category": "doorbell",
  "title": "Front door",
  "message": "Someone is at the door",
  "video": {"url": "rtsp://192.0.2.20:554/front"},
  "style": {"duration": 60},
  "buttons": [
    {"id": "coming", "label": "Coming"},
    {"id": "dismiss", "label": "Dismiss", "action": "dismiss"}
  ]
}
```

**Original Free or Pro.** For two replies plus navigation, send the following alternative to the same topic. An existing installation keeps this four-button layout after an [in-place update](MIGRATION.md#keep-your-original-free-limits).

```json original-free
{
  "id": "doorbell",
  "category": "doorbell",
  "title": "Front door",
  "message": "Someone is at the door",
  "video": {"url": "rtsp://192.0.2.20:554/front"},
  "style": {"duration": 60},
  "buttons": [
    {"id": "coming", "label": "Coming"},
    {"id": "leave_it", "label": "Leave it there"},
    {"id": "expand", "label": "Expand", "action": "expand"},
    {"id": "dismiss", "label": "Dismiss", "action": "dismiss"}
  ]
}
```

- The card closes after 60 seconds or when someone picks a reply. **Expand** makes the picture bigger and shows it for at least another minute.
- A new Free TV accepts two buttons, Original Free four and Pro six. Expand and Dismiss count. An over-limit update leaves the previous card intact.
- Use the same `id` to update a card. A new message with that `id` replaces it.
- Use RTSP, HLS, DASH or a video file address for the camera. [Camera setup](CAMERAS.md) covers other sources and problems.
- If the address holds a camera password, anyone who can read your broker’s messages can read it too. Use a camera account that can only view.

To close the card yourself, send this to `herald/<TV ID>/cmd/clear`:

```json cmd/clear
{"id":"doorbell"}
```

## Act on the button

When someone presses **Coming**, the TV sends this to `herald/<TV ID>/button`:

```json button
{"event_type":"button","card":"doorbell","button":"coming"}
```

When someone dismisses the card, it sends:

```json button
{"event_type":"dismissed","card":"doorbell"}
```

Expand stays on the TV and sends nothing. Check both `card` and `button`, so a reply to another card can’t open your gate. The TV sends each press once. If your hub is offline at that moment, it misses the press.

## Homey

Use the community app [MQTT Client](https://homey.app/a/nl.scanno.mqtt/). Enter your broker’s address and login in the app’s settings.

1. **Send the card.** Create a Flow that starts with your doorbell. Add the MQTT Client card **Send [Message] on topic [Topic]**. Paste the doorbell card as the message and `herald/<TV ID>/cmd/card` as the topic. If you use the card with a retain option, leave retain off.
2. **Act on the reply.** Create a second Flow with the MQTT Client card **Trigger when a message is received on [Topic]** and the topic `herald/<TV ID>/button`. Add two Logic cards that check if the **message** tag contains `"card":"doorbell"` and `"button":"coming"`. Then add what should happen, such as turning on the porch light.

## openHAB

Install the [MQTT binding](https://www.openhab.org/addons/bindings/mqtt/) and add your broker as a Thing. This example calls it `mqtt:broker:home`. The button press arrives on a trigger channel. Save it in a `.things` file:

```java
Thing mqtt:topic:herald "Herald TV" (mqtt:broker:home) {
    Channels:
        Type string : press [ stateTopic="herald/<TV ID>/button", trigger=true ]
}
```

Then add two rules in a `.rules` file. Change the item names to yours:

```java
rule "Show the doorbell on TV"
when
    Item Doorbell changed to ON
then
    val card = '{"id":"doorbell","title":"Front door","video":{"url":"rtsp://192.0.2.20:554/front"},"buttons":[{"id":"coming","label":"Coming"},{"id":"dismiss","label":"Dismiss","action":"dismiss"}]}'
    val mqttActions = getActions("mqtt", "mqtt:broker:home")
    mqttActions.publishMQTT("herald/<TV ID>/cmd/card", card, false)
end

rule "Someone is coming"
when
    Channel "mqtt:topic:herald:press" triggered
then
    if (receivedEvent.contains('"card":"doorbell"') && receivedEvent.contains('"button":"coming"')) {
        Porch_Light.sendCommand(ON)
    }
end
```

The last value in `publishMQTT` is retain. Keep it `false`. [openHAB rules](https://www.openhab.org/docs/configuration/rules-dsl.html)

## ioBroker

Install the [MQTT adapter](https://github.com/ioBroker/ioBroker.mqtt) and the JavaScript adapter. There are two ways to connect:

- **You already have a broker.** Run the adapter as a client and connect it to that broker. Add `herald/#` to its subscribe patterns. Turn off **Publish only on change**, or the same reply twice in a row counts once.
- **ioBroker is the broker.** Run the adapter as a server and point the TV at ioBroker. Turn on **Publish messages without "retain" flag**. ioBroker sets retain by default, and Herald ignores those messages.

This script sends a card and waits for the reply:

```js
const tv = '<TV ID>';

const card = {"id":"doorbell","title":"Front door","video":{"url":"rtsp://192.0.2.20:554/front"},"buttons":[{"id":"coming","label":"Coming"},{"id":"dismiss","label":"Dismiss","action":"dismiss"}]};

on({id: 'javascript.0.doorbell', val: true}, () => {
    sendTo('mqtt.0', 'sendMessage2Client', {topic: `herald/${tv}/cmd/card`, message: JSON.stringify(card), retain: false});
});

on({id: `mqtt.0.herald.${tv}.button`, change: 'any'}, (event) => {
    const reply = JSON.parse(event.state.val);
    if (reply.card === 'doorbell' && reply.button === 'coming') setState('javascript.0.porch_light', true);
});
```

Change `javascript.0.doorbell` and `javascript.0.porch_light` to your own states. The button state appears after the first press. [ioBroker scripts](https://github.com/ioBroker/ioBroker.javascript/blob/master/docs/en/javascript.md)

## Node-RED

[Download the two-way delivery flow](../examples/standalone/doorbell-reply.json). Open the JSON file on GitHub, choose **Download raw file**, then use **Import** in Node-RED. The flow uses built-in nodes and starts disabled.

1. Set your local broker in both MQTT nodes. Replace the TV ID placeholder in both topics with the ID shown on that TV. Keep retain off. Enable the flow and deploy.
2. Open Debug and click **Ring**. The TV shows **Leave it** and **Dismiss**. Press **Leave it** within 30 seconds. Look for “Please leave the package at the door. Thank you.” in Debug. This test only prints the phrase.
3. To show a camera, set the camera constant in **Build delivery card** to a stream the TV can open. Keep passwords out of shared flows. After testing you can connect the reply output to a speaker action and replace **Ring** with a doorbell trigger.

Only the latest ring is active. Dismiss, retained messages, repeat presses and expired replies produce no phrase. A button event identifies a choice on that TV. Keep sensitive actions behind a separate confirmation.

### Build a simple flow by hand

Node-RED includes the MQTT nodes. [Connect to your broker](https://cookbook.nodered.org/mqtt/connect-to-broker) first.

1. **Send the card.** Connect an **inject** node to an **mqtt out** node. Set the inject payload type to JSON and paste the doorbell card. In **mqtt out**, set the topic to `herald/<TV ID>/cmd/card` and **Retain** to false. Press the inject button to test, then replace it with your doorbell. [Publish to a topic](https://cookbook.nodered.org/mqtt/publish-to-topic)
2. **Act on the reply.** Add an **mqtt in** node with the topic `herald/<TV ID>/button` and the output set to a parsed JSON object. Connect it to a **switch** node that checks `msg.payload.card` is `doorbell`, then to one that checks `msg.payload.button` is `coming`. Connect your action after that. [Receive a JSON message](https://cookbook.nodered.org/mqtt/receive-json)

## Jeedom

Install the official plugin [MQTT Manager](https://github.com/jeedom/plugin-mqtt2/blob/master/docs/en_US/index.md). It can install Mosquitto for you or use a broker you have. Enter the same broker and login on the TV.

1. Add an equipment in the plugin with the root topic `herald/<TV ID>`.
2. Add an **action** command. Set its topic to `cmd/card`. Set its message to `json::` followed by the doorbell card, and leave retain off.
3. Add two **info** commands with the subtype **Other** and the topics `button/card` and `button/button`. Jeedom reads those two fields from the reply. In the second command’s settings, set **Repeat identical values** to yes, so the same reply twice counts twice.
4. Create a scenario that starts when the `button/button` command changes. Check that `button/card` is `doorbell` and `button/button` is `coming`, then add your action.

## Hubitat

Hubitat needs a community driver for this. The steps below use [Simple MQTT Client](https://github.com/sethkinast/hubitat-simple-mqtt) and a broker on another device.

1. [Install both drivers](https://docs2.hubitat.com/en/how-to/install-custom-drivers), the client and the topic. Add a virtual device with the type **Simple MQTT Client** and enter your broker’s address and port.
2. Use the device’s **Add Topic** command twice, for `herald/<TV ID>/cmd/card` and `herald/<TV ID>/button`.
3. **Send the card.** In Rule Machine, send a notification to the `cmd/card` topic device with the doorbell card as the text.
4. **Act on the reply.** Start a second rule when **Button 1** is pushed on the `button` topic device. That event comes just before the text, so wait one second. Then check that the device’s `variable` attribute is exactly `{"event_type":"button","card":"doorbell","button":"coming"}`.

## Keep your TvOverlay add-on

Herald can also receive messages meant for TvOverlay. Choose this if you already use the [TvOverlay app for Homey](https://github.com/steffjenl/com-homey-tvoverlay), the [Android Notifications binding for openHAB](https://community.openhab.org/t/164620) or the [TvOverlay plugin for Jeedom](https://github.com/replicatorbe/jeedom-plugin-tvoverlaybe). It needs Herald 0.9.0 or later. On 0.8.0 and earlier they can’t add the TV or show it as offline.

1. On the TV, open **Integrations → TvOverlay**. Add your hub’s IP address to the allowed senders, then enable the listener.
2. In the add-on, enter the TV’s IP address and port 5001.

Cards, chips, pictures and video work. Button presses can’t come back this way. [Every supported field](COMPAT.md)

Two ready-made integrations can’t reach Herald, because their ports are fixed. Hubitat’s PiPup driver always uses 7979. ioBroker’s Android TV notification adapter uses 7676 and 7979. Herald doesn’t listen on 7676, and on 7979 it accepts only paired HTTPS clients. Use MQTT on those systems.

## What you can’t do over MQTT

| Feature | Without Home Assistant |
|---|---|
| [Camera monitors](API.md#camera-monitors) and [saved camera tours](API.md#saved-camera-tours) | Not available over MQTT. A script can manage them with the paired [HTTPS API](API.md), or use a Manager phone for saved TV tours (TV Pro). Follow motion needs Home Assistant. |
| [Viewing modes](API.md#viewing-modes-and-delivery) (Cinema, Gaming, Guest, Night) | Not available over MQTT. Switch modes on the TV, over `/v1/viewing` or from a Manager phone (TV Pro; exiting Guest and returning to Normal stay Free). |
| [Quick Controls](QUICK_CONTROLS.md) and [saved panels](QUICK_CONTROLS.md#saved-panels) | Needs the Home Assistant integration. Over MQTT you can show [single chips](MQTT.md#commands). |
| One reply across TVs | Needs Home Assistant and Pro. Over MQTT, let your hub send `cmd/clear` to the other TVs after a reply. |
| The green check after a button press | Needs a paired HTTPS client. |
| Home Assistant cameras and WebRTC | Use the camera’s own RTSP, HLS, WHEP, MJPEG or snapshot address. |
| Opening apps and controlling playback | Needs Home Assistant or the HTTPS API, and Pro. |

[All MQTT topics and limits](MQTT.md) · [All card fields](API.md) · [Examples to copy](EXAMPLES.md)
