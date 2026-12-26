# Use Herald without Home Assistant

Turn on the receiver in **Setup** on the TV and allow it to display over other apps. Then choose how you want to send something.

| What you want | Start here |
| --- | --- |
| Send a message, hear an announcement, ask for a reply, open a saved camera or switch viewing modes and TV camera tours from a phone | [Herald Companion](COMPANION.md), with Herald `0.9.0+` (`0.11.0`, Samsung `0.4.0` or LG `0.2.0` for Manager shortcuts) |
| Send a simple alert from a phone or a service | [ntfy](NTFY.md), including the Tasker, Shortcuts and `frigate-notify` notes below |
| Send Plex alerts with poster art from Tautulli | [Tautulli script](../examples/tautulli/README.md), using pinned HTTPS or the TvOverlay listener |
| Connect a doorbell, camera or sensor through a broker | [MQTT](MQTT.md) and the Frigate example below |
| Send cards from Homey, openHAB, ioBroker, Node-RED, Jeedom or Hubitat, or keep a TvOverlay add-on | [Other smart homes](WITHOUT_HOME_ASSISTANT.md) |
| Use a local script or a hub that supports certificate pinning | [Herald HTTPS API](API.md) |
| Generate a styled card, chip or camera monitor in your browser | **Design Studio → TV API**, for Herald 0.9.0 and later |

A paired phone can only use its own cards, announcements and approved cameras. Keep full-access script credentials off phones and out of Studio. A phone token cannot run the general TV API examples.

## Design a TV request

From Herald 0.9.0, open **Design Studio → TV API** (`/editor.html?mode=direct`). Choose **Notification** and change the text. Use **Buttons & replies** to add remote buttons. Choose **New Free**, **Original Free** or **Pro** to simulate a TV’s button, chip and camera limits locally without contacting a TV. Choose a Look, then select **View request**. Previewing and copying a request are free. The TV checks whether your design needs Pro.

| Format | How to use the output |
| --- | --- |
| HTTPS · JSON | Send the JSON to the method and path above it, using a paired client and the TV's verified certificate. Clear requests have no body. |
| HTTPS · Bash | Run the [API guide’s pairing and certificate checks](API.md) first. Use the same Bash session with `box`, `pin`, `HERALD_TOKEN`, `herald` and `auth` available. Review the snippet before running it. |
| MQTT | Set the TV's actual base topic and device UUID in your publisher. Publish the JSON with retain off. Start monitors over HTTPS. |

For cameras, replace each `nvr.example` address with a source the TV can reach **after** you copy the example. Keep credentials in a trusted local client. Clients that can read MQTT commands can also read any stream URLs in them. Choose a camera shared through [Companion](COMPANION.md#share-a-camera-on-the-tv) if you prefer to keep the URL on the TV.

Use **Clear from TV** with the same ID to remove a card, monitor or chip. To update a card or chip, send new content with its current ID. An **Event** button reports a press. Your controller decides what happens next. It needs to listen to the [event stream](API.md) or [MQTT events](MQTT.md). The example cannot run an HA script or connect to a camera entity by itself.

The TV API workspace keeps its own drafts in this tab. It generates text locally and sends nothing to your TV. Other Studio modes have separate drafts and review settings. Leave private camera addresses, passwords and tokens out of the editor.

## Send a quick alert with Tasker or Apple Shortcuts

Set up a protected topic like `tv-notices` on a trusted HTTPS [ntfy server](https://docs.ntfy.sh/publish/). In **Integrations → ntfy** on the TV, subscribe to that topic with read access. Give the sender a separate token that can publish only to that topic. Keep the token out of shared tasks and exported shortcuts.

1. In [Tasker](https://tasker.joaoapps.com/userguide/en/help/ah_http_request.html), add **HTTP Request**. In [Shortcuts](https://support.apple.com/guide/shortcuts/apd58d46713f/ios), add **URL** and **Get Contents of URL**.
2. Choose `POST` and use your ntfy server’s base URL, such as `https://notify.example/`. Add `Authorization` with the value `Bearer <your publish token>` and `Content-Type` with `application/json`. Leave certificate validation on.
3. In Tasker paste the following body. In Shortcuts pick **JSON** and add the same fields. Use a number for priority.

```json
{
  "topic": "tv-notices",
  "title": "Laundry",
  "message": "The washer has finished.",
  "priority": 3
}
```

Run once with yourself in front of the TV. A successful publish confirms that the server received the message. Check the TV separately. For speech, turn on **Speak priority 5** for that topic and use priority `5` for a message you want spoken. Everyone in earshot may hear it. The ntfy server can see your messages.

For direct iPhone actions with Herald TV Companion, choose **Send a Message**, **Announce** or **Show a Camera** in Shortcuts. A TV selected explicitly stays the destination. If it’s unavailable, the request fails. For Google Home and Apple Home alert forwarding plus Scrypted / `go2rtc` local camera bridges, see [Google Home, Apple Home, and local cameras](GOOGLE_APPLE_HOME.md).

## Show a Frigate person alert with Node-RED

[Import the disabled Node-RED flow](../examples/standalone/frigate-node-red.json) if you already use [Frigate review events](https://docs.frigate.video/integrations/mqtt/) and a trusted MQTT broker. It opens a muted camera card for 20 seconds with **Expand** and **Dismiss**.

1. Configure **Integrations → MQTT** on the TV. In a trusted client, subscribe to `herald/+/availability` to find your TV’s UUID. Verify you can show a plain `cmd/notify` card first.
2. Import the JSON into Node-RED. Keep the tab disabled. Select your broker on both MQTT nodes. Limit the input to Frigate review messages and the publisher to that TV’s card topic.
3. In the [Function node](https://nodered.org/docs/user-guide/writing-functions), replace the camera IDs and stream URLs in `feeds`. Remove unused cameras. Use a read-only stream the TV can open. If you changed Frigate’s topic prefix, change both the incoming topic and the topic check in the function.
4. Set the output to `herald/<device UUID>/cmd/card`, replacing the placeholder and base topic if needed. Keep retain off. Test with a Debug node in place of the MQTT output first, using only placeholder URLs in debug output.
5. Connect the output, enable the tab and deploy when ready. Verify a single alert, then send a second update for the same review. It should leave the current card alone. Disable the tab to stop future cards.

The filter accepts new or updated, active `alert` reviews containing `person` for a mapped camera. It skips retained messages, reviews over two minutes old and timestamps more than ten seconds ahead. It keeps up to 256 recent IDs for three minutes in Node-RED context. A restart or a busy system can shorten that window. Camera selection comes from the fixed map. No incoming review can specify a stream URL or a TV command.

For text-only Frigate alerts without Node-RED or an MQTT broker, point [frigate-notify](https://github.com/0x2142/frigate-notify) at an [ntfy](NTFY.md) server (`alerts.ntfy` in `config.yml`) and subscribe to the same topic under **Integrations → ntfy** on the TV. Herald's ntfy receiver renders text, priority, icon tags and optional priority-5 speech rather than image attachments.
