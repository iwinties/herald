# Herald on screen

[Design an action in Studio](https://herald.tbrkr.co/editor.html?mode=yaml) · [Camera replies and dashboard buttons](CAMERAS.md) · [Example automations](../examples/home-assistant.md)

[![A Glass notification, Cinema PiP doorbell, Terminal Metrics card and Quick Controls dimmer on the same TV (includes Herald Pro Looks, Metrics and Quick Controls)](images/hero-showcase.webp)](../README.md#highlight-reel)

[Watch the one-minute demo](../README.md#highlight-reel) · [Download the 13-second GIF](images/herald-demo.gif) · [Download the full 720p video](images/highlights.mp4)

## Try Herald 0.11.0

1. **Try the preview-only demos in your browser first:** Open [Cinema starter](https://herald.tbrkr.co/recipes#cinema), [two-control Quick Controls](https://herald.tbrkr.co/recipes#controls) or [Three-camera watch](https://herald.tbrkr.co/recipes#watch). These simulations use local sample data and never contact a TV or Home Assistant.
2. **Try it with your phone.** Open **Herald TV Companion** and try **Sample Mode**, or [pair a TV](COMPANION.md#pair-a-phone) running Android or Fire TV `0.11.0`, Samsung `0.4.0` or LG `0.2.0`. Ask a question with 2 answers on New Free or 4 on Original Free or Pro. Checking the current reply stays Free. With TV Pro, use a paired **Manager** phone to switch viewing modes or run a saved camera tour. You can also open **Display → Viewing mode** or **Camera tours** in Herald on the TV. Exiting Guest and returning to Normal stay Free.
3. **Try with Home Assistant (`0.11.0`):** Link playback in [Viewing modes](HOME_ASSISTANT.md#viewing-modes) so a laundry reminder waits for pause while a doorbell stays above the subtitle band, save and link a Movie panel under **Configure → Saved panels** ([guide](QUICK_CONTROLS.md#saved-panels)), and start a saved tour under **Configure → Camera tours** ([guide](CAMERAS.md#saved-camera-tours)). Existing TVs updated in place [keep their original Free limits](MIGRATION.md#keep-your-original-free-limits).

## Try Herald 0.9.0

[Hold OK on a thermostat, player or cover tile](QUICK_CONTROLS.md#a-second-action-on-one-tile) for its second pair of arrows · [Restyle the panel from an automation](QUICK_CONTROLS.md#change-the-panel-from-an-automation) with `herald.set_quick_controls` · [Use Herald without Home Assistant](WITHOUT_HOME_ASSISTANT.md) · [Pair a phone over the local Companion protocol](COMPANION.md)

The earlier examples below still work in 0.11.0 (check New Free vs Original Free button and control limits where noted).

## Camera-brand quickstart

| Camera / bridge | Recommended stream path | Quick setup notes |
| --- | --- | --- |
| **UniFi Protect** | Home Assistant `unifiprotect` camera entity (`video: {camera: camera.front_door}`), or `go2rtc` WHEP | Supports RTSPS certificate pinning out of the box. If a standalone LAN `go2rtc` WHEP feed starts slowly, check [local WebRTC startup](HOME_ASSISTANT.md#local-webrtc-startup). |
| **Reolink** | Home Assistant `reolink` camera entity, or direct RTSP sub-stream (`url: rtsp://...`) | Pick the H.264 fluent/sub-stream for lowest TV decode latency; enable RTSP in the Reolink app when streaming directly. |
| **Amcrest / Dahua** | Home Assistant camera entity or direct RTSP sub-stream (`subtype=1`), with optional MJPEG fallback | H.264 main or sub-streams play directly via Media3; see [if a camera does not play](HOME_ASSISTANT.md#if-a-camera-does-not-play) for decoder options. |
| **Frigate** | Home Assistant Frigate camera entity or Frigate’s built-in `go2rtc` WHEP / RTSP restream | Start with the [Frigate camera alert script](../examples/automations.md#frigate-camera-alert) or the [Frigate alerts guide](HOME_ASSISTANT.md#frigate-alerts-on-tv). |
| **Ring / Apple Home** | Local bridge via Scrypted or `go2rtc` (`whep` or `url`), or Companion notification forwarding | HomeKit Secure Video and Ring cloud streams do not expose raw LAN URLs directly; see [local bridges and platform notes](GOOGLE_APPLE_HOME.md#local-cameras-webrtc-whep-rtsp-scrypted-and-go2rtc). |

Ready for a turnkey doorbell workflow? Copy the [AI doorbell summary and 30-minute snooze recipe](../examples/automations.md#ai-doorbell-summary-and-30-minute-snooze), or start with [Doorbell and a reply](../examples/automations.md#doorbell-and-a-reply) and [Cameras and doorbell replies](CAMERAS.md).

## Try Herald 0.8.0

[Center the light or place a single motif](#move-the-artwork) · [Preview all 74 Looks](STYLES.md#named-looks) · [Try one doorbell reply across rooms](STUDIO_RECIPES.md)

[Try the four patterned Looks](#try-the-new-looks), [add moving light and buttons](#try-moving-light-and-buttons) or [resize a glass effect](#resize-a-glass-effect). In Studio, choose **Compare with Free** before saving.

For a ready-to-copy monitor with the current TV selected, choose [Configure → Design Studio → Camera monitor](STUDIO_RECIPES.md#motion) in HA.

[TV recipes](STUDIO_RECIPES.md) can build the matching YAML for a [remote key](https://herald.tbrkr.co/recipes.html#remote), [motion between two cameras](https://herald.tbrkr.co/recipes.html#motion), a [timed door reminder](https://herald.tbrkr.co/recipes.html#live) or [I’ll get it](STUDIO_RECIPES.md#reply) across two TVs. Try the sample TV first. Replace every sample entity before saving.

[Open Floating icons in Studio](https://herald.tbrkr.co/editor.html?mode=yaml&buttons=floating&ref=ha_docs). Change **Show icons** from **When focused** to **Always**. Turn off **Preview focus** and compare. Adjust the corner, title bar and background opacity. Switch to **Labels** to get the original text back.

[![Design Studio showing a porch with four floating icons (Original Free or Pro; New Free fits two) and the button layout choices.](images/studio-floating.png)](https://herald.tbrkr.co/editor.html?mode=yaml&buttons=floating&ref=ha_docs)

[Make a bar-free camera](CAMERAS.md#floating-camera-icons) · [Copy both parts and test a quiet response](CAMERAS.md#generate-the-yaml) · [Understand the arrow and check](HA_ACTIONS.md#confirm-a-button-press)

## Try Herald 0.7.8

Start with the [front door example in Design Studio](https://herald.tbrkr.co/editor.html?mode=yaml&ref=ha_docs). Choose **Buttons & replies** and **Close-up** for this view. The preview uses a sample photo. You can edit and copy YAML without an account, a TV or a design import.

[![Design Studio with a sample porch and four buttons for Original Free or Pro. Coming is selected and set to Notify in HA.](images/studio-camera.png)](https://herald.tbrkr.co/editor.html?mode=yaml&ref=ha_docs)

| I want to… | Start here |
| --- | --- |
| Write my own YAML | [Start with ten blueprint workflows as regular automations or scripts](../examples/automations.md). [Match an open-door chip to a light’s color](../examples/automations.md#a-chip-for-an-open-door). |
| Fix unknown TV sensors | [Check Current app and Now playing](HOME_ASSISTANT.md#check-app-and-playback-access) on Remote shortcut TVs. |
| Try a reply without playing audio | [Create a Home Assistant notification from the TV](CAMERAS.md#generate-the-yaml). Try **Coming** and look for **Pressed Coming**. |
| Play a message or run a script at the door | [Set up a doorbell button](CAMERAS.md#add-a-reply) with an HA action, a compatible speaker or both. [Import the blueprint](HOME_ASSISTANT.md#blueprints). |
| Fill the corner with the doorstep, then see the whole picture | [Frame the camera](CAMERAS.md#frame-a-camera) and press **Expand**. [Try a remote toggle](../examples/home-assistant.md#toggle-one-camera). |
| Show several cameras or give each one different actions | [Use a camera wall](#watch-several-cameras-at-once) or [give each feed its own buttons](../examples/home-assistant.md#use-different-buttons-on-each-camera) (Pro). |
| Show the driveway only while there’s motion | [Choose the Follow motion mode](HOME_ASSISTANT.md#follow-motion) (Pro). [Try two sensors](../examples/home-assistant.md#follow-two-motion-sensors). |
| Send a saved reminder or camera from a dashboard | [Set up a profile](CAMERAS.md#add-dashboard-buttons) and [paste a Manual card](../examples/camera-dashboard.yaml). |
| Choose a font or try a new Look | [Preview fonts](https://herald.tbrkr.co/editor.html?mode=fonts&ref=ha_docs), [browse starter themes](https://herald.tbrkr.co/themes.html?ref=ha_docs) or [save a design on your TV](QUICK_CONTROLS.md#design-a-layout-in-your-browser). |
| Troubleshoot one device | [Test the connection](HOME_ASSISTANT.md#test-the-tv-connection), [compare camera playback](HOME_ASSISTANT.md#test-a-camera-on-one-tv) or [check a remote key](SETUP.md#remote-keys) on the Remote shortcut edition or with the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on). |
| Use a script outside Home Assistant | [Post a camera card and read a button event](../examples/curl.md#try-a-camera-button) or [check what your TV supports](API.md#camera-framing-and-button-events). |

## Combine Looks across every corner

![Four different Herald Looks displayed at once: Paper Note reminder, Hi-Fi VFD audio status, Blueprint 3D printer Metrics, and Ember kitchen timer](images/multi-looks-showcase.webp)

Choose a Look and a corner for each category or notification. Try **Paper Note** for reminders, **Hi-Fi VFD** for audio, **Blueprint** for 3D print progress or **Ember** for kitchen alerts.

## Float Home Assistant Lovelace views & native Metrics (Pro)

![Home Assistant Lovelace weather forecast and solar sparkline floating in the top right beside a Blueprint Homelab & Energy native Metrics card and live countdown status chips](images/lovelace-web-card.webp)

With [Herald Pro](https://herald.tbrkr.co/#pro), show a Home Assistant dashboard over your program. Local Lovelace views need trusted-network login. For sensor readings, try a native **Metrics** card. It updates up to 6 color-coded rows in place without a WebView.

## Glance at motion

![Driveway motion detected with a muted live camera feed in the upper left and no buttons](images/field-motion.webp)

A motion sensor can show a five-second camera card while the remote stays with the program. [Copy the Home Assistant automation](../examples/home-assistant.md#glance-at-motion-without-picking-up-the-remote) · [Send it with curl](../examples/curl.md#show-a-motion-alert)

## Peek at a doorbell camera

![Front Porch doorbell with Expand, Unlock and Dismiss on Original Free or Pro, alongside a garage alert, washer countdown and clock](images/field-camera.webp)

A camera card appears over the program. Select **Expand** for the full frame, then **Minimize** to return to the corner. **Dismiss** closes it. [Watch the camera expand](images/field-camera.mp4) · [Show your doorbell camera](../examples/home-assistant.md#show-the-porch-camera-when-the-doorbell-rings)

## Browse more than one feed

[![Backyard Deck live camera inside a four-feed corner monitor](images/field-monitor.webp)](images/field-monitor.mp4)

Press **Left** or **Right** to switch cameras and **Down** for controls. On an independent corner monitor, **Back** leaves the feed visible and returns control to your program. Choose **Focus camera monitor** to return. [Watch the switch](images/field-monitor.mp4) · [Set up a monitor and Focus button](../examples/home-assistant.md#browse-cameras-on-the-tv)

## Watch several cameras at once

[![A corner wall with porch, driveway, backyard and nursery cameras expanding to fill the screen](images/field-wall.webp)](images/field-wall.mp4)

A new Free TV shows up to four live feeds per wall page. Original Free and Pro can show up to nine. [Try a saved tour](CAMERAS.md#saved-camera-tours) with Pro. **Expand** fills the screen and **Minimize** returns the wall to the corner. [Watch the wall](images/field-wall.mp4) · [Copy the camera wall](../examples/home-assistant.md#show-every-camera-on-one-screen)

[![A two-feed outdoor camera wall paging automatically every five seconds (Original Free or Pro; manual paging is Free on every TV)](images/field-wall-rotate.webp)](images/field-wall-rotate.mp4)

Press **Left** or **Right** to turn pages, or set `interval` (Original Free or Pro) to turn them automatically. While a feed connects, its tile can show a timestamped snapshot. On return visits, stream URLs can show the last frame. [Watch the wall change pages](images/field-wall-rotate.mp4) · [Show more cameras](../examples/home-assistant.md#page-through-more-cameras-than-fit)

## Bring up the clock, chips and cameras on demand

![The HUD showing a ticking Washer countdown, Package on porch reminder chip, corner clock, and Close HUD hint](images/hud-status.webp)

In **Display**, set the clock and chips to **On demand**. Open the HUD from Home Assistant or hold **Back** in the Remote shortcut edition or with the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on), with the [HUD shortcut enabled](SETUP.md#open-the-clock-and-status-chips-on-demand). Press **Back** to hide it.

![The HUD with a live Front Porch multi-camera monitor in the upper right and Doors locked, Washer countdown, and clock below](images/hud-monitor.webp)

Add a monitor with `visibility: hud` to bring your cameras up with the clock. Left and Right switch feeds. Back minimizes a fullscreen feed first, then hides the HUD. Reopening it returns to the selected camera. [Home Assistant example](../examples/home-assistant.md#open-the-tv-status-overlay) · [curl example](../examples/curl.md#open-a-status-overlay)

## Scroll a message

[![A weather and home briefing ticker scrolling across the bottom edge of the TV](images/field-ticker.webp)](images/field-ticker.mp4)

Choose **On Air**, leave the title blank, and send a message wider than the screen. It pauses briefly, then scrolls. Short messages stay still. [Watch the bulletin scroll](images/field-ticker.mp4) · [Copy the ticker](../examples/home-assistant.md#run-a-full-width-ticker-along-the-bottom)

## Keep an eye on the house

![Garden watered, Garage open, and ticking Washer countdown next to the clock pill at the bottom right](images/field-clock.webp)

Use a chip for something you want to see at a glance. Give it a stable ID so the same automation can change or clear it. Set the clock to the same corner to keep the indicators together. [Show a garage chip until the door closes](../examples/home-assistant.md#keep-a-garage-status-chip-visible-until-the-door-closes) · [Set up the clock](../examples/home-assistant.md#put-a-clock-beside-a-status-chip)

## Control your smart home from the HUD

![Quick Controls Pro 2-column drawer with Living Room AC room-temperature badge, spinning Ceiling Fan, Sconces dimmer slider, and active Front Porch live PiP](images/quick-controls-panel.webp)

Choose up to **2 controls with New Free**, **3 with Original Free** or **10 with [Herald Pro](https://herald.tbrkr.co/#pro)**. Free layouts include `square`, `tile`, `icon`, `chip` and `compact` in a row or column. Select a camera to see live video beside your controls. Select it again to close it. [Set up Quick Controls](QUICK_CONTROLS.md)

![Original Free layout with square tiles for lamps, the porch and the front door on a dark backdrop beside the clock (new Free TVs support up to two active controls)](images/quick-controls-free.webp)

![Quick Controls Pro horizontal bottom drawer showing Quick Controls title, live clock, brightness slider, and six rounded cards](images/quick-controls-bottom.webp)

## Try the new Looks

[Open Lunar Tide in Studio](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.lunar-tide). Compare its rings with the fine lines in **Pit Lane**, the dots in **Pink Press** and the grid in **Mint Grid**. Preview all four for free. To show one on a TV, update both parts to 0.8.0 and use a Pro TV.

In **Developer tools → Actions**, switch to YAML. Replace `notify.living_room_tv` with your Herald notify entity. This quiet reminder disappears after ten seconds.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  title: Laundry is ready
  message: Time to move the clothes to the dryer.
  announce: false
  look: lunar-tide
  style: {duration: 10, sound: none, audio_focus: none}
```

Try changing `look` to `pit-lane`, `pink-press` or `mint-grid`. For a smaller status update, this chip uses a grid with wider spacing and a stripe along the bottom. It clears after one minute.

```yaml
action: herald.set_chip
data:
  entity_id: notify.living_room_tv
  id: laundry
  text: Dryer running
  expires: 60
  look: mint-grid
  style:
    pattern_spacing: wide
    stripe: bottom
    stripe_width: double
```

For a custom version, choose **HA YAML → Status chip** in Studio. Open **Colors & frame → Draw or import a pattern**, start with **Paw** and choose **Use pattern**. Copy the resulting `pattern` and `pattern_tile` fields under `style` to reuse that design on the chip above.

For a Free version, switch to `look: classic` and remove the chip’s `style` block. [Pattern settings and defaults](STYLES.md#patterns-and-stripes)

## Try moving light and buttons

[Open Northern Lights in Studio](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.northern-lights). In **Buttons**, choose **Cut** to try the corners from Prism. This example pairs them with a slow aurora on a Pro TV. **Done** sends a [button event](HOME_ASSISTANT.md#events) and closes the reminder. **Dismiss** just closes it.

Replace `notify.living_room_tv` with your Herald notify entity.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: laundry_lights
  title: Laundry is ready
  message: Time to move the clothes to the dryer.
  announce: false
  look: northern-lights
  style:
    duration: 30
    sound: none
    audio_focus: none
    background_effect: aurora
    effect_color: "#7BEECC"
    effect_highlight_color: "#BA97FF"
    effect_motion: slow
    effect_strength: 70
    button_style: cut
  buttons:
    - {id: done, label: Done, action: event}
    - {id: dismiss, label: Dismiss, action: dismiss}
```

Try `effect_motion: still` for the same colors without movement. To run it on a Free TV, use `look: classic` and remove the last six style fields, from `background_effect` through `button_style`. [See all 16 lighting effects and five button finishes](STYLES.md#background-light).

[Aurora Glass](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.aurora-glass) lets the picture show through on the right. The same preset below changes the two light colors. Replace the TV entity with yours.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: porch_lights
  title: Porch lights
  message: "On until 10:30 PM."
  announce: false
  look: aurora-glass
  style:
    sound: none
    audio_focus: none
    effect_color: "#61F7DC"
    effect_highlight_color: "#AA98FF"
```

Omit the two color lines to use the original hues. To change how much shows through, choose [Glass edge](STYLES.md#glass-edge) in Studio and copy the updated YAML.

### Resize a glass effect

This quiet reminder uses [Levitate](STYLES.md#glass-looks) on a Pro TV. Its four panes float apart slowly. Set `effect_scale` to `70` for smaller panes or `130` for larger ones. Set `effect_motion` to `still` to keep the stack in place.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: ready_to_collect
  title: Pickup ready
  message: Your order is at the front desk.
  announce: false
  look: levitate
  style:
    sound: none
    audio_focus: none
    effect_scale: 110
    effect_motion: slow
    effect_color: "#61EDDA"
    effect_highlight_color: "#D1FF8E"
```

## Move the artwork

These two actions target one TV. Replace `notify.living_room_tv` with its Herald notification entity. Both designs need Herald 0.8.0 and Pro on the TV. You can edit them and copy YAML in Studio for free. The previews show Studio’s sample message and buttons. Add [your own buttons](HA_ACTIONS.md#confirm-a-button-press) if you want them.

### Center a glass flower

[Open Glass Orchid in Studio](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.glass-orchid). Choose **Move and resize light → Fill the card**. Set both coordinates to 50 for the center. Try 20 for X to move the flower left while keeping its height.

[![Glass Orchid with large translucent petals centered behind a laundry reminder.](images/looks/centered-orchid.webp)](STYLES.md#move-and-resize-light)

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: ready
  title: Laundry is ready
  message: Time to move the clothes to the dryer.
  announce: false
  look: glass-orchid
  style:
    sound: none
    audio_focus: none
    effect_x: 50
    effect_y: 50
    effect_scale: 360
    effect_strength: 40
```

### Show a single pattern

Keep Levitate’s green surface, turn off the light and place one Kite on the right. Try `pattern_mode: repeat` for a texture. To use a different symbol, choose **Draw or import a pattern** and copy the generated `pattern_tile`.

[![A single mint diamond on a Levitate card, above the second button.](images/looks/single-pattern.webp)](STYLES.md#patterns-and-stripes)

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: parcel
  title: Package delivered
  message: Check the front door.
  announce: false
  look: levitate
  style:
    sound: none
    audio_focus: none
    background_effect: none
    pattern: custom
    pattern_tile: auto
    pattern_mode: single
    pattern_spacing: wide
    pattern_x: 86
    pattern_y: 30
    pattern_scale: 140
    pattern_color: "#C4FFBD"
    pattern_opacity: 35
```

[See the equivalent TV API requests](API.md#position-effects-and-patterns) or [place artwork on a Quick Control](QUICK_CONTROLS.md#choose-a-starting-point).

## Recolor a sculpted Look or use radial Quick Controls

[Try the same lamp in all three views](https://herald.tbrkr.co/#looks). Start at 70% in Aperture, move right to the shades and choose **Dim to 15%**. Select **Chip** to see the new reading. **Card** shows **Dim** and **Turn off**. Only the preview changes.

For a quiet notification, use Odeon with the same two buttons. The TV reports button events. Connect them to your own automation if you want them to control a light.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  id: lamp_example
  title: Lamps
  message: "Living room · 70%"
  icon: mdi:lightbulb
  look: odeon
  style:
    motif_motion: still
  buttons:
    - {id: dim, label: Dim, action: event}
    - {id: turn_off, label: Turn off, action: event}
```

Change the primary color on Index to plum. These examples require Pro on a TV with `look_motifs_v1`. Replace the example notification entity with your TV’s entity.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  title: Movie night
  message: Dim the lamps and close the shades?
  look: index
  style:
    motif_color: "#803AA6"
```

Use a translucent pine background on Whisper. The opacity applies to the surface so the message stays readable.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  look: whisper
  title: Laundry is ready
  style:
    background: "#153732"
    opacity: 85
```

Change Cobalt’s blue background to vermilion while keeping its pale accent.

```yaml
action: herald.show_card
data:
  entity_id: notify.living_room_tv
  look: cobalt
  title: Front door
  message: Delivery at the porch
  style:
    background: "#B73520"
```

### Try the dial or the slats

Open [Aperture](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.aperture) or [Louver](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.louver) to try the panels before changing a TV. Both use filled Quick Controls cards. Selecting just a Look leaves your current tile appearance and layout in place.

This Pro action saves the layout for the TV’s existing entities. Change `look` to `louver` for overlapping slats or `whisper` for a compact side rail. Leave `layout: look` to follow each Look’s navigation.

```yaml
action: herald.set_quick_controls
data:
  entity_id: notify.living_room_tv
  look: aperture
  appearance: quick_control
  layout: look
  dock: panel
  show_clock: true
```

[See six panel screenshots and their editable designs](QUICK_CONTROLS.md#try-a-sculpted-panel).

## Choose a Look or reply with the remote

[![Aperture Quick Controls with a lamp at 70%](images/looks/studio-aperture.webp)](https://herald.tbrkr.co/#looks)

[See all 74 Looks](STYLES.md#named-looks).

**Minimal** works for a quiet lighting update. **Alert** brings a leak warning to the center. **Paper Note** gives reminders a light background and outlined actions. Any Look can use a different placement or transition. [Compare button finishes, shapes and focus states](STYLES.md#buttons-and-playback) · [Mark a reminder done](../examples/home-assistant.md#mark-a-reminder-done-from-the-tv-remote)

For audio, add a [dinner announcement button](../examples/home-assistant.md#call-everyone-to-dinner-from-a-dashboard) or [play a recorded voice note](../examples/home-assistant.md#play-a-recorded-voice-note).

We captured these screenshots and clips on a 1080p Android TV with Herald running over original sample footage.

### Select a reminder in the HUD

![A resting chip, its default focused tooltip and an individual style override](images/hud-chip-focus.webp)

- **Select a reminder.** Press toward it. With Quick Controls on screen, the HUD starts on the first one. Without them, Samsung and LG start on the first reminder. Android TV starts on **Close HUD**, or on the first reminder if a camera opens with the HUD or with `hud_close_visibility: never`.
- **Move between actions.** Each arrow goes to the nearest action in that direction, or stays put when there is none. Coming back to a group returns you to the action you left.
- **Switch between cameras and chips.** Press toward the camera, even when `camera_buttons: on_focus` hides its buttons. To leave, press toward a chip. On a camera with several feeds, **Left** and **Right** switch feeds and **Up** or **Down** leaves.
- **Use a control.** Press **OK** to act. In a grid, hold **OK** to adjust a dimmer, fan, thermostat or volume.
- **Go back.** Press **Back** to finish adjusting, cancel a confirmation or shrink an enlarged camera first. The next press closes the HUD. On Android TV without Quick Controls, **Back** on a chip first returns to a visible **Close HUD**.

[Quick Controls](QUICK_CONTROLS.md) · [Home Assistant reminder example](../examples/home-assistant.md#acknowledge-a-reminder-in-the-hud)
