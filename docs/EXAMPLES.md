# Herald on screen

[Design an action in Studio](https://herald.tbrkr.co/editor.html?mode=yaml) · [Camera replies and dashboard buttons](CAMERAS.md) · [Example automations](../examples/home-assistant.md)

[![A Glass notification, Cinema PiP doorbell, Terminal Metrics card and Quick Controls dimmer on the same TV](images/hero-showcase.webp)](../README.md#highlight-reel)

[Watch the one-minute demo](../README.md#highlight-reel) · [Download the 13-second GIF](images/herald-demo.gif) · [Download the full 720p video](images/highlights.mp4)

## Try Herald 0.7.8

Start with the [front door example in Design Studio](https://herald.tbrkr.co/editor.html?mode=yaml&ref=ha_docs). Choose **Buttons & replies** and **Close-up** for this view. The preview uses a sample photo. You can edit and copy YAML without an account, a TV or a design import.

[![Design Studio with a sample porch and four buttons. Coming is selected and set to Notify in HA.](images/studio-camera.png)](https://herald.tbrkr.co/editor.html?mode=yaml&ref=ha_docs)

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
| Troubleshoot one device | [Test the connection](HOME_ASSISTANT.md#test-the-tv-connection), [compare camera playback](HOME_ASSISTANT.md#test-a-camera-on-one-tv) or [check a remote key](SETUP.md#remote-keys) on the Remote shortcut edition. |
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

![Front Porch doorbell PiP with Expand, Unlock, and Dismiss buttons alongside Garage open, ticking Washer countdown, and corner clock](images/field-camera.webp)

A camera card appears over the program. Select **Expand** for the full frame, then **Minimize** to return to the corner. **Dismiss** closes it. [Watch the camera expand](images/field-camera.mp4) · [Show your doorbell camera](../examples/home-assistant.md#show-the-porch-camera-when-the-doorbell-rings)

## Browse more than one feed

[![Backyard Deck live camera inside a four-feed corner monitor](images/field-monitor.webp)](images/field-monitor.mp4)

Press **Left** or **Right** to switch cameras and **Down** for controls. On an independent corner monitor, **Back** leaves the feed visible and returns control to your program. Choose **Focus camera monitor** to return. [Watch the switch](images/field-monitor.mp4) · [Set up a monitor and Focus button](../examples/home-assistant.md#browse-cameras-on-the-tv)

## Watch several cameras at once

[![A corner wall with porch, driveway, backyard and nursery cameras expanding to fill the screen](images/field-wall.webp)](images/field-wall.mp4)

A camera wall shows up to nine feeds in one monitor. **Expand** fills the screen and **Minimize** returns the wall to the corner. [Watch the wall](images/field-wall.mp4) · [Copy the camera wall](../examples/home-assistant.md#show-every-camera-on-one-screen)

[![A two-feed outdoor camera wall paging automatically every five seconds](images/field-wall-rotate.webp)](images/field-wall-rotate.mp4)

Press **Left** or **Right** to turn pages, or set `interval` to turn them automatically. While a feed connects, its tile can show a timestamped snapshot. On return visits, stream URLs can show the last frame. [Watch the wall change pages](images/field-wall-rotate.mp4) · [Show more cameras](../examples/home-assistant.md#page-through-more-cameras-than-fit)

## Bring up the clock, chips and cameras on demand

![The HUD showing a ticking Washer countdown, Package on porch reminder chip, corner clock, and Close HUD hint](images/hud-status.webp)

In **Display**, set the clock and chips to **On demand**. Open the HUD from Home Assistant or hold **Back** in the Remote shortcut edition with the [HUD shortcut enabled](SETUP.md#open-the-clock-and-status-chips-on-demand). Press **Back** to hide it.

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

Choose up to **3 entities with Free** or **10 with [Herald Pro](https://herald.tbrkr.co/#pro)**. Free layouts include `square`, `tile`, `icon`, `chip` and `compact` in a row or column. Select a camera to see live video beside your controls. Select it again to close it. [Set up Quick Controls](QUICK_CONTROLS.md)

![Free layout with square tiles for lamps, the porch and the front door on a dark backdrop beside the clock](images/quick-controls-free.webp)

![Quick Controls Pro horizontal bottom drawer showing Quick Controls title, live clock, brightness slider, and six rounded cards](images/quick-controls-bottom.webp)

## Choose a Look or reply with the remote

[![All 24 built-in Herald Looks and the Quick Controls HUD side by side](images/default-looks.webp)](STYLES.md#named-looks)

[Open all 24 individual Look screenshots](STYLES.md#named-looks).

**Minimal** works for a quiet lighting update. **Alert** brings a leak warning to the center. **Paper Note** gives reminders a light background and outlined actions. Any Look can use a different placement or transition. [Compare button finishes, shapes and focus states](STYLES.md#buttons-and-playback) · [Mark a reminder done](../examples/home-assistant.md#mark-a-reminder-done-from-the-tv-remote)

For audio, add a [dinner announcement button](../examples/home-assistant.md#call-everyone-to-dinner-from-a-dashboard) or [play a recorded voice note](../examples/home-assistant.md#play-a-recorded-voice-note).

We captured these screenshots and clips on a 1080p Android TV with Herald running over original sample footage.

### Select a reminder in the HUD

![A resting chip, its default focused tooltip and an individual style override](images/hud-chip-focus.webp)

- **Select a reminder.** From **Close HUD**, press toward the reminder. Quick Controls panels and `hud_close_visibility: never` select the first control automatically when there’s no open monitor.
- **Move between actions.** Press **Left** or **Right**. **Down** changes chip groups. **Up** returns to the monitor controls or **Close HUD**.
- **Switch between cameras and chips.** From the monitor controls, press **Down** or move past the last control with **Left** or **Right**. Focus moves to the nearest chip on that side or wraps to the far side. From an edge chip, press toward the monitor to return, even when `camera_buttons: on_focus` hides its buttons.
- **Use a control.** Press **OK** to act. In a grid, hold **OK** to adjust a dimmer, fan, thermostat or volume.
- **Go back.** Press **Back** to finish adjusting or cancel a confirmation first. Then return to the monitor or close the HUD. With no monitor, a Quick Controls panel or `hud_close_visibility: never` takes one press. Classic bars with **Close HUD** visible take two.

[Quick Controls](QUICK_CONTROLS.md) · [Home Assistant reminder example](../examples/home-assistant.md#acknowledge-a-reminder-in-the-hud)
