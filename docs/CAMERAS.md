# Cameras and doorbell replies

Show the front door over a movie. Choose **Expand** and **Dismiss**, or add quick replies such as **Coming** and **Leave it** with the TV remote (2 buttons total on New Free, 4 on Original Free, up to 6 with Pro). Home Assistant can play a sentence on a speaker, turn on a light or run an existing script. The visitor hears a reply only if you set up a speaker or an action that can play it outside.

[Open the Studio YAML editor](https://herald.tbrkr.co/editor?mode=yaml) · [Install Herald](HOME_ASSISTANT.md#install) · [Test a camera](HOME_ASSISTANT.md#test-a-camera-on-one-tv) · [LG playback settings](HOME_ASSISTANT.md#camera-playback-on-lg-webos) · [Google Home, Apple Home & local bridges](GOOGLE_APPLE_HOME.md)

Prefer a regular automation? [Copy a doorbell trigger and a reply](../examples/automations.md#doorbell-and-a-reply) or [show both cameras](../examples/automations.md#doorbell-camera-wall). If a local go2rtc feed takes a while to appear, [check WebRTC startup](HOME_ASSISTANT.md#local-webrtc-startup).

In [Herald TV Companion](COMPANION.md#share-a-camera-on-the-tv), you can also save a source on the TV and open it from a household phone without Home Assistant. That view offers Expand and Dismiss. The speaker actions below use Home Assistant.

## Set up one camera

1. [Test the camera on your TV](HOME_ASSISTANT.md#test-a-camera-on-one-tv). Then import the [**Doorbell or motion camera** blueprint](HOME_ASSISTANT.md#blueprints) and create an automation from it. Already using it? Update the TV app and the integration, then re-import it.
2. Choose a doorbell or motion sensor, the camera and one paired TV for your first test. Leaving the TV list empty sends the card to all paired TVs.
3. For a binary sensor, the card can stay open until motion clears. Set **Longest time on screen** to `0` for that behavior, subject to the TV’s sticky limit. An `event` entity fires on a fresh timestamp. Set **Event type** to a specific value such as `ding` if the same entity reports several events. A zero timeout becomes 30 seconds for events and shortcuts.
4. Optionally choose a snapshot camera with a timestamp from the past two minutes. A still can fill the gap while live video starts. A missing, stale or inaccessible still does not establish whether the live stream works.
5. Leave the reply sections blank for Expand and Dismiss alone. To try a reply safely, set the first label to **Coming**, select an action such as **Create a persistent notification** and leave speech blank. Press the button and check the automation trace and your HA notifications.

Each automation has its own card ID. Presses are matched to the TV, current card and button. Two automations watching the same camera can run different actions. Each deliberate new press can run the action again. The blue arrow means the TV registered a press on a button that stays open. A green check means Home Assistant reached the [confirmation step](HA_ACTIONS.md#confirm-a-button-press). Older TVs use a check for the local press. Verify speech at the speaker.

Another ring can reopen the camera while an earlier reply finishes. Clearing the view leaves that reply running. If a script must finish before speech starts, call the script directly. Use `script.turn_on` only when the next step can run immediately.

## Add a reply

Open a reply section in the blueprint. Set a short **label** for the TV, then choose one or both options.

- **Home Assistant actions** run in order. Pick a device action or an existing script in the standard HA editor. The sequence can use `camera_entity_id`, `tv_device_id`, `button_id` and `reply_text`.
- **Spoken reply** uses the full text, a `tts` entity and a `media_player` speaker. For example, label the button **Leave it** and speak “Please leave the package by the door. Thank you.” If both options are configured, speech follows the action sequence. If an action stops the sequence, speech may never run.

An existing spoken reply can keep its full text as the source of the label. Herald shortens long labels to fit the TV and distinguishes collisions. Give each a distinct, short label when you can. For an action without speech, supply the label and the action. A label alone has nothing to run.

**Doorbell audio** plays incoming sound on the TV. Turning it on does not give Home Assistant a speaker at the door. A doorbell that offers two-way microphone audio in its own app may still lack an automation action for speaking a sentence.

### Ring and other speaker integrations

A Ring camera or an indoor chime alone cannot serve as a `tts.speak` target. Stock Ring-MQTT can supply a ring event and camera. For a visitor to hear a custom message, use an outdoor media player or a dedicated, independently tested speaker integration. Ring’s own Quick Replies are a separate feature.

If you already use [Ring Camera Messages](https://github.com/EndOfTheLine-HA/ring-camera-messages) with its compatible speaker bridge, the following is an example **reply action**. Use the stable camera identifier from `ring_camera_messages.cameras`. Test with an approved speaker before relying on an outdoor reply. Leave the blueprint’s TTS option empty to avoid sending a second message.

```yaml
- action: ring_camera_messages.speak
  data:
    camera: "REPLACE_WITH_STABLE_ID"
    message: "Please leave the package by the door. Thank you."
```

That integration is optional and third-party. It requires a different bridge with speaker support. Confirm your model, access controls, other Ring devices and live video still work before using it. Herald does not connect to your Ring account or send microphone audio.

## One reply across TVs

If the doorbell rings in two rooms, let the first person who answers handle it. [Try both remotes](https://herald.tbrkr.co/recipes#reply) in Studio. The sample is silent.

1. Update the integration and each participating TV to 0.8.0 or later. Both TVs need Pro. Import the current single-camera or camera wall blueprint again.
2. Choose a doorbell event or sensor, select at least two different **Herald TVs** and set up a reply. Turn on **One reply across TVs**. Leave it off to keep independent replies or a remote toggle.
3. Give each TV an area in Home Assistant if you want the room name to appear. Test with a quiet notification action first.

The first valid press Home Assistant receives runs the configured actions and speech once. The other screens show **Living room is replying…**, then **Living room answered**. Without an area, they show **Another TV**. A check or **Reply handled** confirms the HA steps finished. Only someone at the door can confirm they heard the audio.

After 15 seconds without confirmation, the TV shows **Reply unconfirmed**. The action may still run. Check the automation trace before trying again. There’s no automatic retry. The result closes after a few seconds. The original timeout or a sensor clear can close it sooner. The shared view waits up to 90 seconds for an answer. Each new ring starts a fresh visit. A TV that is off misses the visit, and the others still show it. A screen that goes offline later can miss the result.

### Ring your phones too

Needs Herald integration `0.15.0` or later and Pro (re-import the doorbell blueprint to get the new options). Someone upstairs or in the garden can answer as well. The phones ring at the same moment as the TVs, also while every TV is off. The first answer on any screen counts.

1. Install the Home Assistant app on each phone, sign in and allow notifications.
2. In the doorbell blueprint, turn on **One reply across TVs** and select at least one TV under **Herald TVs**. One TV and one phone are enough.
3. Select the phones under **Phones that can answer too**.
4. Ring, open the notification and choose a reply. On an iPhone, press and hold the notification to see the live camera and all replies.

The TVs show **Sam is replying…**, then **Sam answered**, with the name of that phone’s Home Assistant user. Every phone then drops its buttons and says who answered and what they chose. If nobody answers within 90 seconds, it says so.

An Android phone has room for the first three replies, so put the most important ones first. If a reply opens a door or a gate, turn on **Unlock the phone to answer**. Away from home, a phone needs its usual remote connection to Home Assistant for the camera picture and the reply. In your own actions, `answered_by` holds the name of the person or room, and `tv_device_id` is the first selected TV when a phone answered.

## Choose a button layout

| TV | Available on a card or monitor |
|---|---|
| 0.7.7 and earlier | Up to three buttons. With two blueprint replies, Herald keeps both replies and Dismiss. |
| New Free | 2 buttons total. Choose Expand and Dismiss, or Dismiss and one reply. |
| Original Free, including Free receivers from 0.7.8 before the change | 4 total. Use two replies with Expand and Dismiss, or three replies with Dismiss. |
| 0.7.8+ Pro | Up to six buttons. Each camera in a single or rotating monitor can have its own layout. |

The blueprints put navigation before the replies so the first OK press is a navigation action. Both Expand and Dismiss count. On New Free, the first reply replaces the generated Expand button. A second camera reply would require three buttons including Dismiss. In integration `0.15.0` and later, Herald shows the buttons that fit, lists what was left out, and adds a repair item explaining how to make the automation fit ([Over a Free limit](HOME_ASSISTANT.md#over-a-free-limit)). Custom button lists keep the layout you chose. Four buttons use two rows of two. Five use three above two. Six use three above three. Use the arrows to move between buttons and OK to press one. On a monitor, press Down to enter the actions. The [monitor guide](HOME_ASSISTANT.md#camera-monitors) explains navigation and focus.

Use the [doorbell camera wall blueprint](../blueprints/automation/herald/doorbell_camera_wall.yaml) for two to four cameras. Choose a binary sensor or event, then match the settings for **Camera 1**, **Camera 2** and so on to your selected order. Add a short label and an HA action for each button you want. **Camera wall** uses one shared row or grid of buttons. **Browse one at a time** shows the current feed’s own button when configured, which requires Pro. Framing and snapshots are independent for each camera.

## Show the porch while someone is there

In Frigate, configure a porch zone and track people. Enable MQTT and the Frigate integration in Home Assistant. Confirm the zone’s person occupancy binary sensor switches from off to on when someone steps inside the zone. Check that the camera plays on the TV. Paste [this automation](../examples/frigate-porch.yaml) into a new automation’s YAML editor. Replace the binary sensor, camera and **both** notification targets with your entity IDs.

A person in the zone opens a silent card, which works in Free. When the zone is empty again, Home Assistant clears just that card. An unavailable sensor sends no clear. The 60-second limit also closes the picture if someone stays longer or a clear is lost. Give each zone its own card ID. For a zone spanning several cameras, this example still shows only the selected camera. [More camera walkthroughs](https://herald.tbrkr.co/camera-guide)

## Saved camera tours

**Try it first.** [Three-camera watch](https://herald.tbrkr.co/recipes#watch) is a local, preview-only demo using sample pictures. Step between them, pause the rotation or preview what happens when Pro ends. Manual switching, preload-next on compatible streams and manual pages of up to four cameras are Free.

**On the TV (`0.11.0`, Samsung Tizen `0.4.0` or LG webOS `0.2.0`)**, add cameras under **Pairing & clients → Shared cameras** on Android TV or Fire TV (or via a paired Manager phone on Samsung and LG). Open **Display → Camera tours** (or **Pairing & clients → Camera tours**) on Android TV and Fire TV, **Settings → Camera Tours** on Samsung, or **Settings → Camera tours** on LG. Name a tour and choose the cameras in order. The silent 12-second test leaves the running tour and its position alone. Start a saved tour explicitly from the TV, the HUD or a [Manager phone](COMPANION.md#switch-modes-panels-and-camera-tours).

**In Home Assistant (`0.11.0`)**, open **Configure → Camera tours** for the target TV. Use **Create a camera tour** or **Three-camera watch starter**. Choose the cameras, edit their order, save and use **Copy automation YAML**. Home Assistant stores entity IDs, checks camera access and gets new streams at each start. A tour you create here remains under Home Assistant’s control.

With TV Pro, each collection holds up to 8 tours per TV with 1–16 distinct camera references per tour. Choose **Rotate** for one camera at a time or **Wall** for pages of 1–9 feeds. The interval is 5–600 seconds. Choose a minimized or expanded start. Both start muted. Rotating views can preload compatible streams as resources allow. Walls load on demand.

**If only one camera moves on a Samsung TV**, try setting `transport: push` for each Home Assistant camera in the wall. That sends JPEG frames over the paired connection and avoids asking the TV to decode several movies at once. For full-motion video, try a rotating tour. Herald [preloads compatible feeds](API.md#camera-monitors) without starting a second video decoder on Samsung.

For an existing Home Assistant tour with the ID `watch_three`, try this action on one TV. Replace both IDs with yours.

```yaml
action: herald.run_camera_tour
data:
  entity_id: notify.living_room_tv
  source: home_assistant
  tour_id: watch_three
  action: start
```

- Use `source: tv` to start a tour saved on the receiver. The two collections are separate. Only one tour runs on a TV at a time.
- Choose `pause` to freeze automatic changes. Use `previous` or `next` to step manually, `resume` to start a full interval, and `stop` to release the players. The TV won’t restart a tour on boot or when a purchase is restored.
- For `409 camera missing`, replace the missing camera. For `409 tour inactive`, check the collection, ID and current state. After a timeout, check the TV before starting again.
- If Pro ends, the running tour drops extra preloads and becomes a muted manual view within the TV’s Free limits. You can still step or stop. [Original Free](MIGRATION.md#keep-your-original-free-limits) keeps ordinary monitor rotation, timed paging, preload-all and up to nine visible cameras. Named tours require Pro on either Free version.

## Toggle from a remote

With Pro, on the Remote shortcut edition or with the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on), assign a supported key to a Home Assistant trigger. Select the resulting Herald remote event entity in the one-camera blueprint. Use `single_press` (default), `multi_press` or `long_press_start` to match the assignment. The first press opens the camera on the originating TV. The next closes that shortcut’s card. A TV selection can restrict which TVs respond. The shortcut does not clear a motion card for the same camera. [Set up a remote key](SETUP.md#remote-keys)

## Move a camera to another TV

You’re watching the driveway in the living room and head for the kitchen. One button sends the camera along (Pro, integration `0.15.0` or later).

- **On a tile:** choose a tile under **Edit a tile**, then **What OK does → Herald action → Move the camera to** and the other TV.
- **On a remote:** give a [learned key or a remote button](HOME_ASSISTANT.md#events) the same Herald action.
- **In an automation:** run `herald.move_camera` with the TV that has the camera and the TV that should get it.

```yaml
- action: herald.move_camera
  data:
    device_id: your_living_room_tv
    to_device_id: your_kitchen_tv
```

Herald moves the camera that opened last and is still on screen, whether a doorbell, a tile or another automation opened it. A camera wall moves as a whole, and a rotating view starts on the camera you had selected. The other TV shows it with **Expand** and **Dismiss**. Replies, the chime and the timer stay behind, so it remains open until you close it or the TV’s sticky limit ends it.

If the other TV is off, Herald turns it on where [Home Assistant can](HOME_ASSISTANT.md#turn-the-tv-on-for-a-card). If it can’t show the camera, the camera stays where it was. Home Assistant remembers its cameras until it restarts. It can’t move one that a phone or another app opened.

## Keep the programme playing on LG

If **Reduced motion · Keyframes** appears, the TV is showing the camera’s periodic full pictures to keep up. A picture age tells you how long it has been since the last draw. Try a lower-resolution H.264 source, then use the [30- or 60-second playback check](HOME_ASSISTANT.md#test-a-camera-on-one-tv) while watching your usual programme.

LG’s own video player takes the TV’s main video output, so the programme behind a camera can turn black. On webOS 23 and later, where the TV passes Herald’s decode check, Herald decodes H.264 from `rtsp://` cameras and WebRTC itself, and the programme keeps that output. For other video it can ask LG’s player for the TV’s second output, on TVs that honor the request. Both ways are silent, and results depend on the TV, its firmware, the camera stream and the app underneath. Choose an H.264 stream of 1920×1080 or less with a key frame every 1 to 2 seconds, and see [Camera playback on LG webOS](HOME_ASSISTANT.md#camera-playback-on-lg-webos) for the three modes.

## Frame a camera

In Studio, select **Camera** or choose a camera in **HA YAML**. Open **Frame a camera**, pick the sample aspect ratio and zoom or drag the picture. Use **Expand** to compare the whole image. The sample is local. Studio never opens your camera.

Use **Earlier** and **Later** under **Content** to move a feed with its name, still, framing and any per-camera buttons. Changing the live entity resets that feed’s framing. **Undo** restores it. Reducing a monitor to one feed keeps the first camera and its buttons. After reordering or removing feeds, replace both the show action and the button automation in Home Assistant so the feed numbers match.

For a single card put `crop` inside `video`. For a monitor put it inside the relevant `streams` entry. An explicit crop fills the available window before zooming. Set `x` and `y` to whole percentages from 0 to 100. Use 0 for the left or top, 50 for the center and 100 for the right or bottom. The percentages apply to the part outside the window. An axis with no overflow will not move. `zoom` runs from 100 to 300. Omitting `crop` restores the ordinary fit behavior.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_herald
  id: front_door
  category: camera
  title: Front door
  video:
    camera: camera.front_door
    muted: true
    crop: {x: 40, y: 55, zoom: 140}
  camera_navigation_first: true
  camera_controls:
    - {id: coming, label: Coming}
  style:
    duration: 30
    camera_header: overlay
    camera_buttons: always
```

On a TV without `camera_crop_v1`, omit `crop`. On a new Free TV the example shows Dismiss and Coming. Original Free and Pro also have room for Expand. The reply sends a `card.button` event. This example alone does not run a reply. Use the blueprint or write an automation for the event. For an explicit layout, use `buttons` instead of `camera_controls`. Never put a service call, credentials or a speech script in a TV button. Home Assistant should own the action.

## Floating camera icons

[Open the four-button example for Original Free or Pro](https://herald.tbrkr.co/editor?mode=yaml&buttons=floating&ref=ha_docs). Under **HA YAML → Buttons & replies**, choose a layout for a camera card, single or rotating monitor, or camera wall.

| Layout | On TV |
|---|---|
| **Labels** | Use your original text and icons. Your Look controls when the bar appears. |
| **Icon bar** | Icons sit below the picture, with no text. |
| **Floating icons** | Icons sit over the picture in one corner. The button bar and title bar start hidden. |

Choose **Always** or **When focused**, then toggle **Preview focus**. **Background** sets the opacity of the unselected buttons. At 0% their icons stay visible. **Start** is left in a left-to-right layout. Choose **Title bar → Hidden** for a clear picture. On a monitor you can still see a short navigation hint while browsing.

Switching layouts keeps your original labels, icons, actions, IDs, colors and camera assignments. Every button needs an icon before you can copy an icon-only layout. **Go to field** selects the missing icon, including on a different feed. Give spoken actions distinctive icons. **Put navigation first** moves Expand and Dismiss ahead of replies.

For a simple view with just two buttons, run this in **Developer tools → Actions → YAML** after replacing the entities. No button automation is needed for Expand and Dismiss.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_herald
  id: porch_camera
  category: camera
  title: Front door
  announce: false
  video: {camera: camera.front_door, muted: true}
  buttons:
    - {id: expand, action: expand, icon: "mdi:fullscreen"}
    - {id: dismiss, action: dismiss, icon: "mdi:close"}
  style:
    duration: 20
    sound: none
    camera_header: none
    camera_buttons: floating
    camera_icon_buttons: bottom_end
    camera_icon_opacity: 65
```

The 0.8.0 integration uses `on_focus` when an earlier TV supports corner icons but cannot keep them visible. A saved Look with `floating` requires a compatible TV. [All camera style options](STYLES.md)

## Generate the YAML

[Open the sample front door](https://herald.tbrkr.co/editor?mode=yaml&ref=ha_docs). Start here if you want to build the automation yourself. The [doorbell blueprint](#set-up-one-camera) already handles button presses, so you don’t need a second automation for its buttons.

1. In **Content**, replace **TV notify entity** and **Live entity** with one paired TV and a camera that already works in Home Assistant. Set a distinct card ID for each independent view.
2. Open **Buttons & replies**. Select **Coming** and keep **When pressed → Notify in HA** for a quiet test. Use **Close-up** for detail or **TV scale** to check placement. The 1080p preview uses a sample image. Font substitutions, device settings and the real camera can change the result.
3. Choose **View YAML → Button automation**. Copy it into a new Home Assistant automation in YAML mode and save it. This part listens for a press from the selected TV.
4. Choose **Show on TV**, copy the separate action into **Developer tools → Actions** in YAML mode and run it. Press **Coming** on the TV. Check Home Assistant notifications for **Pressed Coming**. The arrow on the TV marks the press. A check means HA reached the last step.
5. Select **Dismiss**, or run **Clear from TV** to remove that card. To use your own script later, change **When pressed** to **Run a script** and choose its entity. Update the automation too.

Use **Show on TV** in Studio to switch the example to a notification, single or rotating monitor, wall or chip. Save the generated parts before reloading. Replace both the show action and the automation after changing IDs, reassigning buttons or reordering feeds.

Editing, previewing and copying YAML are free. A Pro TV is required for paid features. **Use Free layout** proposes changes for the Free version you selected. Review which buttons, feeds and settings will change before applying it. Undo restores the draft. The Studio import allowance applies to saving shared designs through Home Assistant. Copying YAML does not consume an import. Sample messages, entities and actions stay out of shared design codes.

By default, Studio can save [private examples](PRIVACY.md#private-studio-examples) for the maintainer for up to 30 days, including entity IDs, camera names, button actions, messages, replies and original pattern images. Select **Keep local** before editing if you prefer. Never enter credentials.

## Add dashboard buttons

1. Import the [notification profile script](../blueprints/script/herald/notification_profile.yaml). Save two copies, one for a reminder and one with a camera. Choose the allowed TVs in each profile. Set the script entity IDs to `script.herald_reminder` and `script.herald_front_door` or edit the example to match yours.
2. Create a Text helper named `input_text.herald_message` and a Dropdown helper named `input_select.herald_tv`. Use each allowed TV’s exact Home Assistant device name as a dropdown option. Each name must identify one selected device.
3. Set the reminder’s message helper and set both profiles’ TV helper. Paste the [example dashboard YAML](../examples/camera-dashboard.yaml) into a Manual card. Replace the example sensor entities.
4. Try **Test camera**. It sends a muted 12-second card to the selected TV. The regular show and clear buttons use the ID of the saved profile, leaving unrelated cards alone.

Scripts can also pass `operation: show`, `test` or `clear`, `message` and a selected `tv` device ID directly. A missing or ambiguous dropdown match stops the script. [Script fields and actions in Home Assistant](https://www.home-assistant.io/integrations/script/)
