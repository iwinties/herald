# Herald on screen

[![A corner camera and status indicators over a winter river film](images/field-camera.webp)](../README.md#highlight-reel)

[Watch the highlight reel on GitHub](../README.md#highlight-reel) for all nine Looks, the scrolling ticker, status chips beside the clock, a motion alert, camera controls and a camera wall. The clips below show each task on its own.

## Glance at motion

![Motion detected with a muted meadow camera feed in the upper left and no buttons](images/field-motion.webp)

A motion sensor can show a five-second camera card while the remote stays with the program. [Copy the Home Assistant automation](../examples/home-assistant.md#glance-at-motion-without-picking-up-the-remote) · [Send it with curl](../examples/curl.md#show-a-motion-alert)

## Peek at a camera

A camera card appears over the program. Select **Expand** for the full frame, then **Minimize** to return to the corner. **Dismiss** closes it. [Watch the camera expand](images/field-camera.mp4) · [Show your doorbell camera](../examples/home-assistant.md#show-the-porch-camera-when-the-doorbell-rings)

## Browse more than one feed

[![Wide meadow and square waterfall feeds in the same corner monitor](images/field-monitor.webp)](images/field-monitor.mp4)

Left and Right change the camera. Down selects the controls. On an independent monitor, Back from the corner leaves the feed visible while you use the program. The **Focus camera monitor** action returns to that feed. [Watch the switch](images/field-monitor.mp4) · [Set up a monitor and Focus button](../examples/home-assistant.md#browse-cameras-on-the-tv)

## Watch several cameras at once

[![Four feeds in a corner wall over a river film, then expanded to fill the screen](images/field-wall.webp)](images/field-wall.mp4)

A camera wall shows up to nine feeds in one monitor. **Expand** fills the screen and **Minimize** returns the wall to the corner. [Watch the wall](images/field-wall.mp4) · [Copy the camera wall](../examples/home-assistant.md#show-every-camera-on-one-screen)

[![A two-feed wall turns to the next two feeds every five seconds](images/field-wall-rotate.webp)](images/field-wall-rotate.mp4)

With more feeds than fit, Left and Right turn the page, and an `interval` turns it on a timer. Until a feed's live picture arrives, its cell shows a still: a timestamped snapshot when you supply one, then, for stream URL feeds, the frame it showed the last time its page was on screen. [Watch the wall turn its pages](images/field-wall-rotate.mp4) · [Page through more cameras](../examples/home-assistant.md#page-through-more-cameras-than-fit)

## Bring up the clock, chips and cameras on demand

![The HUD shows two status chips and the clock over a river film, with a Close HUD button](images/hud-status.webp)

Set the clock and chips to **On demand** in **Display**. Open the HUD from Home Assistant or hold **Back** in the remote-shortcut edition with the [HUD shortcut enabled](SETUP.md#open-the-clock-and-status-chips-on-demand). Press **Back** to hide it.

![The same HUD with a two-feed monitor showing bison in the upper right and the status chips and clock below](images/hud-monitor.webp)

Add a monitor with `visibility: hud` to bring your cameras up with the clock. Left and Right switch feeds. Back minimizes a fullscreen feed first, then hides the HUD. Reopening it returns to the selected camera. [Home Assistant example](../examples/home-assistant.md#open-the-tv-status-overlay) · [curl example](../examples/curl.md#open-a-status-overlay)

## Scroll a message

[![A park bulletin fills the bottom edge of the TV](images/field-ticker.webp)](images/field-ticker.mp4)

Choose **On Air**, leave the title blank, and send a message wider than the screen. It pauses briefly, then scrolls. Short messages stay still. [Watch the bulletin scroll](images/field-ticker.mp4) · [Copy the ticker](../examples/home-assistant.md#run-a-full-width-ticker-along-the-bottom)

## Keep an eye on the house

![Garage open and Garden watered next to the clock at the bottom right](images/field-clock.webp)

Use a chip for something you want to see at a glance. Give it a stable ID so the same automation can change or clear it. Set the clock to the same corner to keep the indicators together. [Show a garage chip until the door closes](../examples/home-assistant.md#keep-a-garage-status-chip-visible-until-the-door-closes) · [Set up the clock](../examples/home-assistant.md#put-a-clock-beside-a-status-chip)

## Choose a Look or reply with the remote

[![Nine built-in card Looks side by side](images/default-looks.webp)](STYLES.md#named-looks)

[Open individual Look screenshots](STYLES.md#named-looks).

**Minimal** works for a quiet lighting update. **Alert** brings a leak warning to the center. **Paper Note** gives reminders a light background and outlined actions. Any Look can use a different placement or transition. [Compare button finishes, shapes and focus states](STYLES.md#buttons-and-playback) · [Mark a reminder done](../examples/home-assistant.md#mark-a-reminder-done-from-the-tv-remote)

For audio, add a [dinner announcement button](../examples/home-assistant.md#call-everyone-to-dinner-from-a-dashboard) or [play a recorded voice note](../examples/home-assistant.md#play-a-recorded-voice-note).

The recordings show Herald running on Android TV with recorded Yellowstone footage. Credit to the National Park Service: Neal Herbert for [Elk bugling](https://www.nps.gov/media/video/view.htm?id=D5715544-155D-451F-67F93D32146A9C94), [Bison grazing](https://www.nps.gov/media/video/view.htm?id=FDC8AC8C-155D-451F-6709D7392955B151) and [Firehole River](https://www.nps.gov/media/video/view.htm?id=8007D5B2-155D-451F-671C117CB0831EE1), and Jacob W. Frank for [Lower Falls](https://www.nps.gov/media/video/view.htm?id=77B87078-1DD8-B71B-0BF726FF93C0CA13).

### Select a reminder in the HUD

![A resting chip, its default focused tooltip and an individual style override](images/hud-chip-focus.webp)

From Close HUD, press toward a reminder. From the monitor controls, press Down, or press Left or Right past the last control: Herald selects the nearest reminder on that side, or wraps around to the far side of the screen. Press OK for the selected action or Back to close the HUD. Left and Right move between actions, Down changes chip groups, and Up returns to the monitor controls or Close HUD. After entering from the side, Left or Right past either end of the reminders returns to the monitor controls. [Home Assistant example](../examples/home-assistant.md#acknowledge-a-reminder-in-the-hud)
