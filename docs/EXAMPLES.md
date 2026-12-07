# Herald on screen

[![Four simultaneous Herald overlays on Android TV: Glass notification, Cinema PiP doorbell stream, Terminal native Metrics, and Quick Controls drawer with dimmer slider](images/hero-showcase.webp)](../README.md#highlight-reel)

[Watch the 1-minute highlight reel](../README.md#highlight-reel) · [13s shareable GIF (`herald-demo.gif`)](images/herald-demo.gif) · [Full 720p MP4 (`highlights.mp4`)](images/highlights.mp4)

## Combine Looks across every corner

![Four different Herald Looks displayed at once: Paper Note reminder, Hi-Fi VFD audio status, Blueprint 3D printer Metrics, and Ember kitchen timer](images/multi-looks-showcase.webp)

Every category or individual notification can pick its own Look and corner placement — from crisp light **Paper Note** reminders and retro **Hi-Fi VFD** audio readouts to **Blueprint** 3D-printer progress bars and warm **Ember** kitchen alerts.

## Float Home Assistant Lovelace views & native Metrics (Pro)

![Home Assistant Lovelace weather forecast and solar sparkline floating in the top right beside a Blueprint Homelab & Energy native Metrics card and live countdown status chips](images/lovelace-web-card.webp)

With [Herald Pro](https://herald.tbrkr.co/#pro), float any local Home Assistant Lovelace view (weather, solar, calendars, or HACS cards — requires HA trusted-network login) right over live TV, or push fast native **Metrics** cards with up to 6 color-coded progress rows that update in place with zero WebView overhead.

## Glance at motion

![Driveway motion detected with a muted live camera feed in the upper left and no buttons](images/field-motion.webp)

A motion sensor can show a five-second camera card while the remote stays with the program. [Copy the Home Assistant automation](../examples/home-assistant.md#glance-at-motion-without-picking-up-the-remote) · [Send it with curl](../examples/curl.md#show-a-motion-alert)

## Peek at a doorbell camera

![Front Porch doorbell PiP with Expand, Unlock, and Dismiss buttons alongside Garage open, ticking Washer countdown, and corner clock](images/field-camera.webp)

A camera card appears over the program. Select **Expand** for the full frame, then **Minimize** to return to the corner. **Dismiss** closes it. [Watch the camera expand](images/field-camera.mp4) · [Show your doorbell camera](../examples/home-assistant.md#show-the-porch-camera-when-the-doorbell-rings)

## Browse more than one feed

[![Backyard Deck live camera inside a four-feed corner monitor](images/field-monitor.webp)](images/field-monitor.mp4)

Left and Right change the camera. Down selects the controls. On an independent monitor, Back from the corner leaves the feed visible while you use the program. The **Focus camera monitor** action returns to that feed. [Watch the switch](images/field-monitor.mp4) · [Set up a monitor and Focus button](../examples/home-assistant.md#browse-cameras-on-the-tv)

## Watch several cameras at once

[![Four live security cameras — Front Porch, Driveway, Backyard, and Nursery — in a corner wall, expanding to fullscreen](images/field-wall.webp)](images/field-wall.mp4)

A camera wall shows up to nine feeds in one monitor. **Expand** fills the screen and **Minimize** returns the wall to the corner. [Watch the wall](images/field-wall.mp4) · [Copy the camera wall](../examples/home-assistant.md#show-every-camera-on-one-screen)

[![A two-feed outdoor camera wall paging automatically every five seconds](images/field-wall-rotate.webp)](images/field-wall-rotate.mp4)

With more feeds than fit, Left and Right turn the page, and an `interval` turns it on a timer. Until a feed's live picture arrives, its cell shows a still: a timestamped snapshot when you supply one, then, for stream URL feeds, the frame it showed the last time its page was on screen. [Watch the wall turn its pages](images/field-wall-rotate.mp4) · [Page through more cameras](../examples/home-assistant.md#page-through-more-cameras-than-fit)

## Bring up the clock, chips and cameras on demand

![The HUD showing a ticking Washer countdown, Package on porch reminder chip, corner clock, and Close HUD hint](images/hud-status.webp)

Set the clock and chips to **On demand** in **Display**. Open the HUD from Home Assistant or hold **Back** in the remote-shortcut edition with the [HUD shortcut enabled](SETUP.md#open-the-clock-and-status-chips-on-demand). Press **Back** to hide it.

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

Mirror up to **3 Home Assistant entities Free** (`square`, `tile`, `icon`, `chip`, or `compact` in a horizontal row or column) — or up to **10 entities with [Herald Pro](https://herald.tbrkr.co/#pro)** — into the on-demand HUD. Tapping a camera tile opens its live feed right alongside your controls, and tapping again closes it. [Read the full HUD Quick Controls guide](QUICK_CONTROLS.md)

![Free-tier HUD Quick Controls showing three square Control Center glass tiles (Lamps, Front Porch, Front Door) in a scrim dock beside the corner clock](images/quick-controls-free.webp)

![Quick Controls Pro horizontal bottom drawer showing Quick Controls title, live clock, brightness slider, and six rounded cards](images/quick-controls-bottom.webp)

## Choose a Look or reply with the remote

[![All 24 built-in Herald Looks and the Quick Controls HUD side by side](images/default-looks.webp)](STYLES.md#named-looks)

[Open all 24 individual Look screenshots](STYLES.md#named-looks).

**Minimal** works for a quiet lighting update. **Alert** brings a leak warning to the center. **Paper Note** gives reminders a light background and outlined actions. Any Look can use a different placement or transition. [Compare button finishes, shapes and focus states](STYLES.md#buttons-and-playback) · [Mark a reminder done](../examples/home-assistant.md#mark-a-reminder-done-from-the-tv-remote)

For audio, add a [dinner announcement button](../examples/home-assistant.md#call-everyone-to-dinner-from-a-dashboard) or [play a recorded voice note](../examples/home-assistant.md#play-a-recorded-voice-note).

All screenshots and video clips above were captured live from Herald running on 1080p Android TV over original synthetic showcase footage.

### Select a reminder in the HUD

![A resting chip, its default focused tooltip and an individual style override](images/hud-chip-focus.webp)

From Close HUD, press toward a reminder (Quick Controls panels and `hud_close_visibility: never` auto-select your first control immediately when no monitor is open). From the monitor controls, press Down, or press Left or Right past the last control: Herald selects the nearest chip on that side, or wraps around to the far side of the screen. Press OK for the selected action (or Hold OK in a 2D grid to adjust dimmers, fans, thermostats, or volume). Press Back to exit Adjust Mode or confirmation first, then return to a monitor—or close the HUD in a single Back press when using a Quick Controls panel or `hud_close_visibility: never` (two Back presses when the Close HUD button is shown on classic bars). Left and Right move between actions, Down changes chip groups, and Up returns to the monitor controls or Close HUD. Pressing toward an open camera monitor from an edge chip hops focus directly back onto the monitor, even when frameless `camera_buttons: on_focus` buttons are hidden. [HUD Quick Controls](QUICK_CONTROLS.md) · [Home Assistant reminder example](../examples/home-assistant.md#acknowledge-a-reminder-in-the-hud)
