# Card styles and display policy

Open **Looks** on the TV and press OK on a thumbnail to preview it. Hold OK to assign it to a category. To make your own, choose **More options → New look**. [Watch the highlight reel](../README.md#highlight-reel)

## Clock and tint

In **Display**, give the clock and chips the same position to group them. Set `style.backdrop_opacity` to dim the program during one alert, or `display.tint_opacity` for a persistent tint. [Clock and chip example](../examples/home-assistant.md#put-a-clock-beside-a-status-chip)

The clock and status chips each have a visibility setting in **Display**.

| Setting | When it appears |
|---|---|
| Always (default) | While the receiver screen is on. |
| With cards | While a card or corner monitor is on screen, or when you open the HUD. |
| On demand | When you open the HUD. |

In **Display**, choose the clock's font, weight (thin to black) and size (small to huge). A font is a built-in (sans, condensed, serif, mono, light or thin), a family the TV already has (`system:<family>`), or a Google Font set from Home Assistant or the API (`google:<Family>`, optionally with a weight such as `google:Rubik:500`). The TV downloads a Google Font once and keeps it. Until it arrives, the clock uses sans. [Font values](API.md#get-v1fonts) · [Privacy](PRIVACY.md)

The clock also needs **Show clock** enabled. Optional clock display settings in **Display** include `clock_pill` (wraps the clock in a pill styled with `display.chip_look`), `clock_date` (`none`, `short`, `full`), and `clock_seconds`. For the HUD, `hud_close_visibility` (`always`, `briefly`, `never`) controls the **Close HUD · Back** hint, and `hud_on_card` (`pause` default, `keep`, `close`) chooses whether an incoming interactive card temporarily pauses and restores the HUD, keeps the HUD visible alongside the card, or closes the HUD. Fullscreen video hides both indicators. Closing the HUD restores each indicator’s chosen behavior. Chips expire on their original schedule.

## Choose an offline icon

Use a Material Design Icons name such as `mdi:doorbell` for a card or chip. For larger artwork, use `"image":{"icon":"mdi:garage-open"}`. Icons from the bundled 7.4.47 set work offline. [Browse icons](https://pictogrammers.com/library/mdi/)

## How styles combine

A category provides the starting style. Its Look and customizations apply first, followed by the Look and style on the individual card. Each layer overrides only the fields it supplies. A top-level `icon` wins over a style icon. For example, `look: glass` with `style: {placement: bottom_left}` puts a Glass card in the lower left. Background opacity affects the card surface. Camera footage keeps its source brightness.

## Named looks

Select a screenshot to see the full TV frame. The reel shows each card entering and leaving. [Watch the transitions](../README.md#highlight-reel)

| Classic | Glass | Minimal |
|---|---|---|
| [![Classic on the TV](images/looks/classic.webp)](images/looks/classic.webp) | [![Glass on the TV](images/looks/glass.webp)](images/looks/glass.webp) | [![Minimal on the TV](images/looks/minimal.webp)](images/looks/minimal.webp) |

| Banner | Alert | Pill |
|---|---|---|
| [![Banner on the TV](images/looks/banner.webp)](images/looks/banner.webp) | [![Alert on the TV](images/looks/alert.webp)](images/looks/alert.webp) | [![Pill on the TV](images/looks/pill.webp)](images/looks/pill.webp) |

| Paper Note | Night Shift | On Air |
|---|---|---|
| [![Paper Note on the TV](images/looks/paper-note.webp)](images/looks/paper-note.webp) | [![Night Shift on the TV](images/looks/night-shift.webp)](images/looks/night-shift.webp) | [![On Air on the TV](images/looks/on-air.webp)](images/looks/on-air.webp) |

| Cinema PiP (`viewport`) | Terminal (`terminal`) | Daylight (`daylight`) |
|---|---|---|
| [![Cinema PiP on the TV](images/looks/viewport.webp)](images/looks/viewport.webp) | [![Terminal on the TV](images/looks/terminal.webp)](images/looks/terminal.webp) | [![Daylight on the TV](images/looks/daylight.webp)](images/looks/daylight.webp) |

| Spotlight (`spotlight`) | Now Playing (`turntable`) | Ember (`ember`) |
|---|---|---|
| [![Spotlight on the TV](images/looks/spotlight.webp)](images/looks/spotlight.webp) | [![Now Playing on the TV](images/looks/turntable.webp)](images/looks/turntable.webp) | [![Ember on the TV](images/looks/ember.webp)](images/looks/ember.webp) |

| Broadsheet (`editorial`) | Broadcast (`chyron`) | Edge Glow (`ambient-glow`) |
|---|---|---|
| [![Broadsheet on the TV](images/looks/editorial.webp)](images/looks/editorial.webp) | [![Broadcast on the TV](images/looks/chyron.webp)](images/looks/chyron.webp) | [![Edge Glow on the TV](images/looks/ambient-glow.webp)](images/looks/ambient-glow.webp) |

| Blueprint (`blueprint`) | Transit (`swiss`) | Terracotta (`terracotta`) |
|---|---|---|
| [![Blueprint on the TV](images/looks/blueprint.webp)](images/looks/blueprint.webp) | [![Transit on the TV](images/looks/swiss.webp)](images/looks/swiss.webp) | [![Terracotta on the TV](images/looks/terracotta.webp)](images/looks/terracotta.webp) |

| Subtitle (`subtitle`) | Hi-Fi VFD (`vfd`) | Quick Controls (`quick-controls`) |
|---|---|---|
| [![Subtitle on the TV](images/looks/subtitle.webp)](images/looks/subtitle.webp) | [![Hi-Fi VFD on the TV](images/looks/vfd.webp)](images/looks/vfd.webp) | [![Quick Controls on the TV](images/quick-controls-panel.webp)](images/quick-controls-panel.webp) |

All 24 built-in looks also pair matching chip shapes, focus colors, tooltip styles, and cohesive HUD Quick Controls themes (dock backdrop, OFF/ON tiles, focus ring, corners, and typography). For interactive smart-home HUD panels and Quick Controls cards, see [HUD Quick Controls](QUICK_CONTROLS.md).

To use a Look in an automation, set `look` to its lowercase ID, such as `paper-note` or `spotlight`. You can override individual fields, including placement. If an upgrade adds a built-in look whose ID matches an existing custom look, Herald automatically renames the custom look to `<id>_custom` (or `<id>_custom_2`, etc.) on startup and repoints categories, `display.chip_look`, ntfy topics, and saved chips to it. [Looks API](API.md#looks)

General, announcement, reminder and system start with glass. Doorbell and camera use classic, alarm uses alert and media uses pill. All eight start with Announce off. Unknown valid category IDs resolve to general. New custom categories use general's base with glass and Announce off. The limit is 32 categories including the built-ins.

| Built-in id | Name | Icon | Accent | Seconds | Stacking | Special default |
|---|---|---|---|---:|---|---|
| general | General | info | #4FC3F7 | 10 | queue | |
| doorbell | Doorbell | door | #FFB74D | 30 | replace | |
| camera | Camera | camera | #81C784 | 30 | replace | |
| alarm | Alarm | alarm | #E57373 | 0 | replace | large size |
| media | Media | media | #BA68C8 | 12 | queue | |
| announcement | Announcement | megaphone | #FFF176 | 15 | queue | |
| reminder | Reminder | bell | #90A4AE | 12 | queue | dim at night |
| system | System | tv | #B0BEC5 | 30 | replace | |

Colors are `#RRGGBB`, or `#AARRGGBB` with the alpha first (`00` clear, `FF` solid) to make that color see-through. Alpha needs TV app 0.7.4 or newer. `background`, `backdrop_color` and `chip_tooltip_background` also have their own opacity field. An alpha on one of them sets that field when the style is saved, rounded to 5% (backdrop at most 60%). The opacity fields still work with `#RRGGBB`.

| Field | Values and effect | Default |
|---|---|---|
| placement | top_left, top, top_right, left, center, right, bottom_left, bottom, bottom_right, fullscreen | top_right |
| size | small (24% screen width), medium (32%), large (44%), full (screen width). Fullscreen uses the screen bounds. | medium |
| text_size | small, medium, large, xlarge. Title/body sizes as % of height are 2.4/1.8, 3.0/2.2, 3.8/2.8 and 4.6/3.4. | medium |
| accent | #RRGGBB accent bar. On side and corner cards the bar faces the screen center. Other placements use the left edge. | Category accent |
| background | #RRGGBB background color. An #AARRGGBB alpha sets `opacity`. | #000000 |
| opacity | Background opacity, 0–100 in steps of 5. At 0 the content remains visible. Android 12+ draws pass-through overlays at most about 80 % opaque, as seen on the onn 4K Pro and Android TV 16 emulator. | 90 |
| icon | none, info, bell, door, camera, alarm, warning, home, media, megaphone, person, package, tv, timer, check, `mdi:<name>` (offline Material Design Icon), `emoji:<text>` (1–8 Unicode code points, no whitespace, space characters or ISO controls), `image:<key>` (cached image key). A missing picture draws no icon. | Category icon |
| duration | Integer seconds 3–3600, or 0 until cleared or capped | Category duration |
| stacking | replace, queue, stack | Category stacking |
| sound | none, chime, clip:<key>. Plays through the announcement queue when the card appears, subject to night rules. Speak-and-show suppresses this sound. | none |
| sound_volume | Integer 0–100 | 60 |
| video_sound | on, off. An explicit video.muted boolean overrides it. | off |
| audio_focus | none, duck (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`), pause (`AUDIOFOCUS_GAIN_TRANSIENT`). Requests audio focus for card chimes, spoken cards (overridden by explicit `announce.duck` / `announce.audio_focus`), and audible camera video. | none |
| focus_while_shown | true, false. Keeps the `audio_focus` request while the card is on screen, so most players stay paused or ducked until it ends. Needs TV app 0.7.5 or newer. | false |
| show_here | true, false | true |
| over_playback | show, skip | show |
| night | normal, dim, hide | normal |
| focus | auto, never | auto |
| transition_in, transition_out | none, fade, slide_auto, slide_left, slide_right, slide_top, slide_bottom, grow, shrink. Append `_fade` to any slide, grow or shrink. | slide_auto in, fade out |
| transition_expand, transition_minimize | morph, morph_fade, fade, none | morph |
| transition_stream | slide, fade, none. Switches camera title and picture inside a multi-camera monitor. | slide |
| attention_animation | none, pulse, double_pulse, glow, nudge | none |
| text_animation | none, ticker (scrolls overflowing text only) | none |
| ticker_speed | slow, normal, fast (1.2, 1.8 and 2.7 em per second at the displayed text size) | normal |
| edge_margin | Whole percent of the screen on each anchored axis, 0–10. Full-width cards fill the horizontal axis. | 3 |
| animation | Legacy entrance alias: slide, fade, none. Explicit transition_in wins within the same style. | slide |
| layout | card, text, strip, pill, edge_glow (`edge_glow` renders only a breathing edge glow in the accent color with no visible card box) | card |
| blur | none, soft, strong. Adds a frosted specular sheen and inner rim on cards; on Android 12+ devices with cross-window blur enabled, `backdrop_opacity > 0` also blurs behind the backdrop. | none |
| surface | flat, tinted (subtle accent wash), gradient (3-stop overhead light), sweep (3-stop left-to-right studio sweep), radial (subtle off-center vignette) | flat |
| gradient_stops | Preset or [three custom gradient stops](#gradient-stops) (Pro) | auto |
| frame_accent | none, brackets (HUD corner L-brackets drawn on the card frame) | none |
| edge_glow | none, top, edges (left + right), frame (all four TV edges). Renders a hardware-accelerated breathing bezel glow in the accent color. | none |
| corner | none, small, medium, large, pill | small |
| border | none, thin, medium, thick | none |
| border_color | #RRGGBB | #FFFFFF |
| shadow | none, soft, strong | none |
| glow | none, accent, border | none |
| accent_style | bar, badge, dot, underline, none | bar |
| icon_color | `auto` uses the contextual tint, or choose #RRGGBB for a vector icon, MDI artwork or a cached header icon. Emoji keep their own colors. | auto |
| chip_shape | auto, pill, rounded, rectangle or circle. Applies when a chip uses this look. | auto |
| backdrop_color, backdrop_opacity | Color behind a visible card (#RRGGBB) and opacity (0–60 in steps of 5). An #AARRGGBB alpha sets `backdrop_opacity`. | #000000, 0 |
| title_color, text_color | #RRGGBB for title and body respectively | #FFFFFF |
| title_weight | bold, normal | bold |
| font, font_weight | The text font for cards, notifications and chips, with the same values as the clock font, and a weight from thin to black. Bold text such as a bold title uses at least bold. Built-in looks keep the defaults. | sans, normal |
| button_style | solid, outline, underline, raised | solid |
| button_shape | square, rounded, pill | rounded |
| button_spacing | compact, normal, roomy | normal |
| button_background, button_text_color | #RRGGBB fill and label for an unselected action | #303A46, #DCE3EA |
| button_focus_background, button_focus_text_color | #RRGGBB fill and label for the action selected with the remote | #526579, #F3F6F8 |
| focus_ring | `normal`, `strong`, `large`. Thicker double-contrast focus ring and subtle lift on card and chip buttons. Needs TV app 0.7.5 or newer. | normal |
| label | none, category (uppercase category name) | none |
| padding | compact, normal, roomy. Inner spacing around card text and headers. | normal |
| image_position | bottom, left, right. Stacks still images below copy or places a thumbnail beside copy on non-camera image cards. | bottom |
| max_lines | Integer 0–10 (0 = unlimited). Caps card message lines with ellipsis. | 0 |
| text_align | start, center. Horizontal alignment of card header, title, message and sender. On camera cards whose header sits over the video (`camera_header: overlay` or `brief`), the icon stays beside a centered title. | start |
| progress_bar | none, bottom. Draws a thin accent countdown bar along the bottom edge of timed cards. | none |
| camera_header | bar (above video), overlay (translucent top scrim over video), brief (overlay that fades out after 3 s on arrival and camera switch), none (hides the top bar on camera cards and monitors; focused monitors float a compact hint pill over the video while browsing). | bar |
| live_badge | show (`Live` text), dot (colored circle), dot_live (`● Live`), hide. If hidden on a video card with no title, message, sender, icon or category label, the empty header bar collapses. | show |
| live_badge_color | `auto` (uses text color for text, `#FF5252` red for dot) or `#RRGGBB`. | auto |
| camera_buttons | always, on_focus. Controls action buttons on camera cards and monitors. `on_focus` floats buttons over the bottom of the video and slides/fades them in only while focused. When every button has only an icon, `on_focus` shows small buttons in a corner of the picture instead of a bar (see `camera_icon_buttons`). | always |
| camera_icon_buttons | bottom_end, bottom_start, top_end, bar. Where icon-only `on_focus` camera buttons sit; `bar` keeps the bar. They follow `button_shape`, `button_style` and the button colours. Needs TV app 0.7.3 or newer. | bottom_end |
| camera_icon_opacity | 0 to 100. How opaque unselected icon-only camera buttons are. Needs TV app 0.7.3 or newer. The selected button uses `button_focus_background`; give it an alpha, such as `#4DFFFFFF`, to see the picture through it. | 65 |
| wall_labels | show (bottom-left of each cell), top (top-left, moving stamps to bottom-left), hide. Controls per-cell camera name labels in wall monitors. | show |
| media_fit | fit (letterbox/pillarbox, full frame), crop (center-crop to fill without black bars). | fit |
| chip_size, chip_padding, chip_gap | Chip text/icon size (`small`, `medium`, `large`), inner padding (`compact`, `normal`, `roomy`), and bar-level gap between chips (`compact`, `normal`, `roomy`, read from `display.chip_look`). | medium, normal, normal |

### Gradient stops

In Design Studio, open **Colors & frame → Surface** and choose **Gradient**, **Sweep** or **Radial**. Drag the numbered handles or type percentages. Arrow keys move a focused handle by one point and Shift with an arrow moves it by ten. Choose colors with the swatches or type hex. Each **Auto** button restores just that color. **Reset stops** returns the whole ramp to the preset. On the TV, use **More options** in a custom Look or category. Change the surface, then use left and right for stop colors and positions. Press OK on a color to enter hex.

For instance, this card has a blue top, the automatic middle color at 35%, and a translucent purple bottom.

```yaml
style:
  surface: gradient
  gradient_stops: "#103050@0,auto@35,#80501B34@100"
```

The receiver accepts one string with three stops. Each color can be `auto`, `#RRGGBB` or `#AARRGGBB` (alpha first). Alpha multiplies the surface opacity. Use whole percentages from 0 through 100 in increasing order, without spaces or leading zeros. The first and last colors extend to the edges. A sweep runs left to right. Radial starts near the upper left, 28% across and 22% down. Flat and tinted fills ignore stops.

Omit the field to inherit the entire ramp, or set `gradient_stops: auto` to restore the original 0%, 50%, 100% preset. A custom ramp requires Pro on the TV. Check `gradient_stops_v1` in TV status before sending the field. It applies to cards, monitors, resting chips and the optional clock pill through the TV’s chip Look. The clock inside a panel uses the panel header instead. Focused chips, active controls and filled Quick Control tiles keep their state colors.

### Layout, decorations and placement

Cards with media or buttons always use the card layout. For text-only content, `text` removes the box and adds a shadow to the text. A `strip` uses the full screen width, at the bottom for bottom placements and at the top otherwise. A `pill` uses one ellipsized line with a middle dot between title and message. Strip and pill show the icon and omit the sender line. With any layout, `accent_style:dot` replaces the icon with a dot. A badge centers emoji on a transparent background and places other icons on an accent circle, underline draws a bottom line, and none removes the accent decoration. Emoji keep their color and cached picture icons are circle-cropped.

Small, medium and large corners use 1.2%, 2% and 3% of screen height. A pill radius is half the card height. Thin, medium and thick strokes are 0.1%, 0.2% and 0.35% of screen height, at least one pixel. Soft and strong drop shadows follow the rounded edge and fade into the scene below it. Strong casts a wider, deeper shadow. The shadow stays outside the surface so translucent cards and chips keep their chosen opacity. Glow extends 0.6% in the accent or border color. Placement anchors the **content** with the configured screen edge margin (3% by default) before adding these effects. An axis filled by the content has zero margin. Decorations may clip at the screen edge. Stacking uses a 1.5% screen-height gap between content edges and centers a centered stack as a group.

Chips resolve their chosen look over the base visual defaults, inheriting its background, opacity, border, shadow, and glow:

- **Shapes & colors:** `chip_shape: auto` draws a pill (or a small radius when `corner: none`). Select `rounded`, `rectangle`, `pill`, or `circle` in a Look or chip style (a circle stays square for icon-only chips and becomes a pill with text). Chip `color` supplies the accent glow and default foreground; override `style.text_color` and `style.icon_color` independently when needed.
- **Bars & docks:** Each position renders its own `row`, `column`, or 2D `grid` bar (`display.chip_layout`, overridden per position by `display.chip_layouts`) holding up to `display.chip_max_visible` chips (1–10, default `5`, global across bars) plus a `+N` overflow badge. Optional per-position containers add a dock backdrop (`display.chip_docks`), header title and live clock (`display.chip_dock_titles`, `display.chip_dock_clocks`), custom panel color and opacity (`display.chip_dock_colors`, `display.chip_dock_opacities`), and whole-bar `slide` or `fade` animations (`display.chip_dock_transitions`).
- **Quick Controls:** Setting `variant: quick_control` renders solid-fill Quick Controls cards (vibrant ON-state `on_color` with auto-contrast ink, `#3A4246` default OFF fill, high-contrast focus ring, 200 ms state crossfade, bouncy press pop, animated `spin`/`pulse` icons, corner `badge` pills, and staggered 2-column masonry sizing via `tile_size`). See [HUD Quick Controls](QUICK_CONTROLS.md) for all 6 variants and remote controls.
- **Timers & alerts:** Chips support local 1 Hz `countdown_until` timers with tabular numerals, stateful `kind: control` + `state: on|off` styling, and three-pulse emphasis on high-priority updates.

![Three Glass status chips — Garden watered, Garage open, and a ticking Washer countdown — beside the corner clock](images/status-chips.webp)

### Card motion and the On Air ticker

Open **More options** in a custom Look or category to choose how cards arrive, leave, draw attention, expand and minimize. **Inherit** clears one override. Use **Preview motion** to try the effect. An ordinary card fades out in 180 ms. **Disappear instantly** removes it immediately. A directional slide names the edge it comes from on arrival or moves toward on exit. Attention plays once. System animation settings govern motion.

On Air uses zero outer margin. A short message stays still. A longer message scrolls after a short reading pause. Omit the title for a message-only ticker. Set `text_animation: none` for static text, or increase `edge_margin` to lift the strip above the bottom edge. [Watch the ticker demo](images/field-ticker.mp4).

### Live camera view

A camera wall shows up to nine feeds in a grid inside one monitor, defaults to the large card size, and fills the screen with Expand. While a feed connects, its cell shows a snapshot or, for a stream URL, the frame it last showed, labelled with its time. [Watch a wall](images/field-wall.mp4) · [Watch it page on a timer](images/field-wall-rotate.mp4)


A single camera follows the source proportions. Select **Expand** to see the whole feed and **Minimize** to return to the corner. Status chips and the clock hide while the camera is expanded. **Dismiss** closes the card. If the feed stops, **Live** gives way to **Reconnecting…**, and the card shows **Live view ended** after 30 seconds without a picture. [Watch it on a TV](images/field-camera.mp4)

A multi-camera monitor keeps its frame steady as you switch feeds. Square and portrait feeds have side bars. Set `style.transition_stream` to `slide`, `fade` or `none`. Android’s disabled-animation setting takes precedence. For a minimal or frameless feed, set `camera_header` to `overlay` or `none`, `live_badge` to `hide`, and `camera_buttons` to `on_focus` in a Look, category or card style; when `camera_header` is `none`, a focused monitor still floats a translucent camera/action hint while browsing and hides it again when unfocused. [Monitor controls](HOME_ASSISTANT.md#camera-monitors) · [Compare the feeds](images/field-monitor.mp4)

### Admission and timers

Priority is a top-level card field (low, normal, high, critical). For each arrival or promotion, Herald evaluates same-ID updates, eligibility, category stacking, then the visible cap. Skip reasons take precedence in the order screen_off, dnd, hidden, night, over_playback. Critical bypasses Do Not Disturb (`display.dnd`), hidden, night hide and playback skip. When `display.dnd` is true, routine chips (`priority: normal`) also hide outside the open HUD.

- **Replace** ends visible cards in the same category (open camera monitors are never evicted by same-category `replace`). A noncritical arrival queues behind a critical card of that category. A critical arrival can replace any same-category card.
- **Queue** waits for all showing cards of that category to finish. **Stack** displays alongside them. At one placement the newest is nearest the top or bottom edge; center and side positions put newest on top, with 1.5% screen-height spacing.
- At the visible cap, the lowest-priority oldest noncritical card is replaced. If all are critical the arrival queues. Up to 32 queued and 16 waiting cards are admitted; higher priority then earlier arrival is served first.

A timed request while the screen is off is skipped. Screen-off expires active timed cards and moves until-cleared cards to waiting. Surplus waiting cards end as capped, lowest priority and oldest first. Screen-on readmits waiting cards. The sticky cap runs from acceptance across all states. Night uses the box's local hours. Dim multiplies opacity by 0.6, rounds to a multiple of five and steps size and text size down once.

### Buttons and playback

The default button uses a dark slate fill. Remote focus lightens it to blue-gray and adds an outline. Choose **Button style** in a category or custom Look to switch between Solid, Outline, Underline and Raised. Shape and spacing are independent. Paper Note starts with Outline, Night Shift with Raised and On Air with Underline.

![Solid, Outline, Underline and Raised with the remote on either action](images/button-finishes.webp)

![Square, rounded and pill buttons, each shown with compact, normal and roomy spacing](images/button-variations.webp)

![First and second action selected, buttons paused during playback, and a custom mint action](images/remote-states.webp)

On the TV, open **Looks** and edit a custom look, or open **Categories** and choose a category. Choose **Preview buttons** to try the current colors and move selection between two actions. Both sample actions close the preview.

`button_spacing` controls the gap above the row, the space between actions, the padding inside each button and the gap before the remote hint. A card without buttons reserves no action space. The selected button also gets a light or dark outline against its selected fill. Set `focus_ring: strong` or `large` (or **Remote focus ring** in a Look or category) for a thicker double-contrast focus ring and subtle scale lift that is easy to read from 3 m across a room. Use a contrasting label color for each fill.

A single action can override any of the four palette colors through its own `style` object. Shape and spacing apply to the whole row. See the [Home Assistant example](HOME_ASSISTANT.md#actions).

The most recently accepted eligible card with buttons and focus auto can take focus. With `display.focus_while_playing:false`, buttons draw at half opacity with “Pause to use buttons” during external sound and become available when it stops. Select with Left/Right then OK. Selection starts at the first button. At the edge of a row, press toward another card to move to its nearest usable button. Up and Down work between rows. An expanded card keeps focus until minimized or dismissed. A small **Back** keycap under the actions shows how to close the focused card. A focused card handles only the four D-pad directions, D-pad center, Enter, numeric Enter and Back. Other keys pass to Android, including media and volume keys supported by the active route.

An event button emits card.button then ends the card as button, unless it has `keep: true`. A button with an `icon` and no label is drawn as a compact icon-only button. Dismiss ends it as dismissed. Expand switches to fullscreen and gives a timed card at least 60 seconds. The action becomes **Minimize**. Selecting it restores the original placement and button label while the video keeps playing. A card that starts fullscreen minimizes to the upper right. Sticky cards keep their original cap. **Back** dismisses the card at either size. See the [API](API.md) for event fields and signal timing.

### Chip focus and tooltip

Set these in a Look to share them, or in an individual chip’s `style` to override just the fields you choose. The tooltip fits its action label and shows an outlined OK key.

| Field | Choices | Default |
|---|---|---|
| `chip_focus_background`, `chip_focus_text_color`, `chip_focus_border_color` | Hex colors | `#283B4A`, `#F3F8FF`, `#C7EAFF` |
| `focus_ring` | `normal`, `strong`, `large` | `normal` |
| `chip_tooltip_font`, `chip_tooltip_font_weight` | Same font names and weights as cards | `sans`, `normal` |
| `chip_tooltip_size` | small, medium, large | small |
| `chip_tooltip_background`, `chip_tooltip_text_color` | Hex colors. An alpha on the background sets `chip_tooltip_opacity`. | `#27292C`, `#EBEBEB` |
| `chip_tooltip_opacity` | 0–100 in steps of 5 | 95 |
| `chip_tooltip_corner` | none, small, medium, large, pill | small |
| `chip_tooltip_border`, `chip_tooltip_border_color` | none, thin, medium or thick and a hex color | none, `#667078` |
| `chip_tooltip_padding` | compact, normal, roomy | normal |
| `chip_tooltip_shadow` | none, soft, strong | soft |

For example, give your Look `style: {chip_tooltip_font: mono, chip_tooltip_background: "#273241"}`. A chip using that Look can set `style: {chip_tooltip_corner: pill}` and inherit both the font and color.
