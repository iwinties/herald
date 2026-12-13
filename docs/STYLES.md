# Card styles and display policy

Open **Looks** on the TV. Press **OK** on a thumbnail to preview it or hold **OK** to assign it to a category. Choose **More options → New Look** to make your own. [Watch the demo](../README.md#highlight-reel)

## Clock and tint

In **Display**, give the clock and chips the same position to group them. Set `style.backdrop_opacity` to dim the program during one alert, or `display.tint_opacity` for a persistent tint. [Clock and chip example](../examples/home-assistant.md#put-a-clock-beside-a-status-chip)

The clock and status chips each have a visibility setting in **Display**.

| Setting | When it appears |
|---|---|
| Always (default) | While the receiver screen is on. |
| With cards | While a card or corner monitor is on screen, or when you open the HUD. |
| On demand | When you open the HUD. |

Turn on **Show clock** in **Display**. Choose a size from small to huge and a weight from thin to black. For the font, choose one of these sources.

- A built-in family (sans, condensed, serif, mono, light or thin)
- A font on the TV (`system:<family>`)
- A Google Font from Home Assistant or the API (`google:<Family>`, optionally with a weight such as `google:Rubik:500`)

The TV downloads each Google Font once and keeps it. The clock uses sans until it arrives. [Font values](API.md#get-v1fonts) · [Privacy](PRIVACY.md)

For a pill background that follows `display.chip_look`, turn on `clock_pill`. Set `clock_date` to `none`, `short` or `full`. Use `clock_seconds` to show seconds.

- `hud_close_visibility` controls the **Back · Close HUD** hint (`always`, `briefly` or `never`).
- `hud_on_card` controls what happens when an interactive card arrives. `pause` (default) hides the HUD and restores it afterward. `keep` shows both. `close` dismisses the HUD.

Full-screen video hides the clock and chips. Closing the HUD restores your visibility choices. Chips still expire on schedule.

## Choose an offline icon

Use a Material Design Icons name such as `mdi:doorbell` for a card or chip. For larger artwork, use `"image":{"icon":"mdi:garage-open"}`. Icons from the bundled 7.4.47 set work offline. [Browse icons](https://pictogrammers.com/library/mdi/)

## How styles combine

Herald applies the category’s Look and customizations, then the individual card’s Look and style. Each layer changes only the fields it supplies. A top-level `icon` takes priority over the style icon. For example, `look: glass` with `style: {placement: bottom_left}` puts a Glass card at the lower left. Background opacity changes the card surface. Camera video keeps its original brightness.

## Named Looks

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

All 24 built-in Looks coordinate chip shapes, focus colors, tooltips and [Quick Controls](QUICK_CONTROLS.md). Each styles the dock, tiles, focus ring, corners and type.

Set `look` to a lowercase ID such as `paper-note` or `spotlight`. You can still change placement or other fields. If a new built-in Look uses your custom ID, Herald renames your Look at startup (`<id>_custom`, then `<id>_custom_2` and so on). It updates categories, `display.chip_look`, ntfy topics and saved chips. [Looks API](API.md#looks)

General, announcement, reminder and system use Glass. Doorbell and camera use Classic, alarm uses Alert and media uses Pill. **Announce** starts off for all eight. Unknown valid IDs use general. New categories start from general with Glass and **Announce** off. You can have up to 32 categories including the built-ins.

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

Use `#RRGGBB` or, from TV app 0.7.4, `#AARRGGBB`. Alpha comes first (`00` transparent, `FF` solid). For `background`, `backdrop_color` and `chip_tooltip_background`, alpha sets the matching opacity field on save. Herald rounds to 5% steps and caps the backdrop at 60%. With `#RRGGBB`, set opacity separately.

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

In Design Studio, choose **Colors & frame → Surface**, then **Gradient**, **Sweep** or **Radial**.

1. Drag a numbered handle or type its percentage. Arrow keys move a focused handle by one percentage point. Hold **Shift** to move by ten.
2. Pick a swatch or type a hex color. **Auto** restores just that color. **Reset stops** restores the whole preset.

On the TV, open **More options** in a custom Look or category. Choose the surface. Use **Left** and **Right** to change stop colors and positions. Press **OK** on a color to enter hex.

For instance, this card has a blue top, the automatic middle color at 35%, and a translucent purple bottom.

```yaml
style:
  surface: gradient
  gradient_stops: "#103050@0,auto@35,#80501B34@100"
```

Send one string with three stops. Each color can be `auto`, `#RRGGBB` or `#AARRGGBB` (alpha first). Alpha multiplies surface opacity. Use increasing whole percentages from 0 to 100 without spaces or leading zeros. The outer colors extend to the edges. Sweep runs left to right. Radial starts 28% across and 22% down. Flat and tinted fills ignore stops.

Omit the field to inherit all stops, or set `gradient_stops: auto` to restore 0%, 50% and 100%. Custom stops need Pro on the TV. Check `gradient_stops_v1` before sending them. They apply to cards, monitors, resting chips and the clock pill through the chip Look. A panel clock uses the panel header. Focused chips, active controls and filled Quick Controls cards keep their state colors.

### Layout, decorations and placement

Cards with media or buttons always use the card layout. For text alone, choose `text` for shadowed text without a box, `strip` for full width or `pill` for a single line with a dot between title and message. A pill shortens long text with an ellipsis. Bottom placements put a strip at the bottom. All others put it at the top. Strips and pills show the icon and omit the sender.

With any layout, `accent_style:dot` replaces the icon with a dot. A badge centers emoji on a transparent background and puts other icons on an accent circle. Underline adds a bottom line. None removes the decoration. Emoji keep their color and cached pictures use a circular crop.

Corner radii are 1.2%, 2% and 3% of screen height for small, medium and large. A pill radius is half the card height. Thin, medium and thick strokes use 0.1%, 0.2% and 0.35% of screen height, with a one-pixel minimum.

Soft and strong shadows follow the rounded edge and fade outside the surface, preserving its opacity. Strong casts a wider, deeper shadow. Glow extends 0.6% in the accent or border color.

Placement anchors the **content** before decorations. The screen margin defaults to 3% and drops to zero along any axis the content fills. Decorations can clip at the edge. Stacks leave 1.5% of screen height between content edges. Centered stacks align as a group.

Chips inherit the Look’s background, opacity, border, shadow and glow.

- **Shapes and colors.** `chip_shape: auto` draws a pill or, with `corner: none`, a small radius. Choose `rounded`, `rectangle`, `pill` or `circle`. Circles use a square area for an icon and become pills with text. Chip `color` sets the accent glow and foreground. Override `style.text_color` and `style.icon_color` separately.
- **Bars.** Set `display.chip_layout` to `row`, `column` or `grid`. Override each position in `display.chip_layouts`. The TV-wide `display.chip_max_visible` allows 1–10 chips per bar (default 5). A `+N` badge counts extras.
- **Docks.** Set each position’s background (`display.chip_docks`), title and clock (`display.chip_dock_titles`, `display.chip_dock_clocks`), color and opacity (`display.chip_dock_colors`, `display.chip_dock_opacities`) and `slide` or `fade` animation (`display.chip_dock_transitions`).
- **Quick Controls cards.** Use `variant: quick_control` with Pro. Cards use `on_color` when on, `#3A4246` by default when off and contrasting text and focus rings. States fade over 200 ms. Presses briefly enlarge the card. Choose `spin` or `pulse` icons, corner `badge` text and `tile_size` for a staggered two-column grid. [All six appearances and remote controls](QUICK_CONTROLS.md)
- **Timers and alerts.** `countdown_until` counts down locally once a second using tabular numerals. Use `kind: control` with `state: on` or `state: off` for state colors. High-priority updates pulse three times.

![Glass chips for a watered garden, open garage and washer countdown beside the clock](images/status-chips.webp)

### Card motion and the On Air ticker

Open **More options** in a custom Look or category to choose how cards arrive, leave, draw attention, expand and minimize. **Inherit** clears one override. Use **Preview motion** to try the effect. An ordinary card fades out in 180 ms. **Disappear instantly** removes it immediately. A directional slide names the edge it comes from on arrival or moves toward on exit. Attention plays once. System animation settings govern motion.

On Air uses zero outer margin. A short message stays still. A longer message scrolls after a short reading pause. Omit the title for a message-only ticker. Set `text_animation: none` for static text, or increase `edge_margin` to lift the strip above the bottom edge. [Watch the ticker demo](images/field-ticker.mp4).

### Live camera view

To frame just one source, put [`crop`](CAMERAS.md#frame-a-camera) inside `video` or its `streams` entry. It applies while minimized. Expand restores the whole picture. In Studio choose **HA YAML** to preview the header, button layout, sample feed and crop together.

On 0.7.8, one to three buttons share a row. Four use two rows of two. Five and six (Pro) use up to three per row. The TV can shrink a long grid label to 75% and wrap it to two lines. Use a short label and keep any longer spoken response in Home Assistant.

A wall shows up to 9 feeds in one grid. It starts at the large card size. Choose **Expand** to fill the screen. While a stream connects, its tile can show a snapshot or, for a stream URL, its last frame with a timestamp. [Watch a wall](images/field-wall.mp4) · [Watch automatic paging](images/field-wall-rotate.mp4)


A single camera follows the source proportions. Select **Expand** to see the whole feed and **Minimize** to return to the corner. Status chips and the clock hide while the camera is expanded. **Dismiss** closes the card. If the feed stops, **Live** gives way to **Reconnecting…**, and the card shows **Live view ended** after 30 seconds without a picture. [Watch it on a TV](images/field-camera.mp4)

A multi-camera monitor keeps its frame steady as you switch feeds. Square and portrait feeds have side bars. Set `style.transition_stream` to `slide`, `fade` or `none`. Android’s disabled-animation setting takes precedence. For a minimal or frameless feed, set `camera_header` to `overlay` or `none`, `live_badge` to `hide`, and `camera_buttons` to `on_focus` in a Look, category or card style; when `camera_header` is `none`, a focused monitor still floats a translucent camera/action hint while browsing and hides it again when unfocused. [Monitor controls](HOME_ASSISTANT.md#camera-monitors) · [Compare the feeds](images/field-monitor.mp4)

### Admission and timers

Priority is a top-level card field (low, normal, high, critical). For each arrival or promotion, Herald evaluates same-ID updates, eligibility, category stacking, then the visible cap. Skip reasons take precedence in the order screen_off, dnd, hidden, night, over_playback. Critical bypasses Do Not Disturb (`display.dnd`), hidden, night hide and playback skip. When `display.dnd` is true, routine chips (`priority: normal`) also hide outside the open HUD.

- **Replace** ends visible cards in the same category (open camera monitors are never evicted by same-category `replace`). A noncritical arrival queues behind a critical card of that category. A critical arrival can replace any same-category card.
- **Queue** waits for all showing cards of that category to finish. **Stack** displays alongside them. At one placement the newest is nearest the top or bottom edge; center and side positions put newest on top, with 1.5% screen-height spacing.
- At the visible cap, the lowest-priority oldest noncritical card is replaced. If all are critical the arrival queues. Up to 32 queued and 16 waiting cards are admitted; higher priority then earlier arrival is served first.

A timed request while the screen is off is skipped. Screen-off expires active timed cards and moves until-cleared cards to waiting. Surplus waiting cards end as capped, lowest priority and oldest first. Screen-on readmits waiting cards. The sticky cap runs from acceptance across all states. Night uses the box's local hours. Dim multiplies opacity by 0.6, rounds to a multiple of five and steps size and text size down once.

### Buttons and playback

Pill keeps its capsule shape for a text notification. Add an image, camera, camera wall, web page, metrics or buttons and the TV uses large rounded corners so the content fits. Your saved Look stays the same. Studio follows this rule for images, cameras and buttons. It shows buttons while you edit them, even with `camera_buttons: on_focus`.

The default button uses a dark slate fill. Remote focus lightens it to blue-gray and adds an outline. Choose **Button style** in a category or custom Look to switch between Solid, Outline, Underline and Raised. Shape and spacing are independent. Paper Note starts with Outline, Night Shift with Raised and On Air with Underline.

![Solid, Outline, Underline and Raised with the remote on either action](images/button-finishes.webp)

![Square, rounded and pill buttons, each shown with compact, normal and roomy spacing](images/button-variations.webp)

![First and second action selected, buttons paused during playback, and a custom mint action](images/remote-states.webp)

On the TV, open **Looks** and edit a custom look, or open **Categories** and choose a category. Choose **Preview buttons** to try the current colors and move selection between two actions. Both sample actions close the preview.

`button_spacing` controls the gap above the row, the space between actions, the padding inside each button and the gap before the remote hint. A card without buttons reserves no action space. The selected button also gets a light or dark outline against its selected fill. Set `focus_ring: strong` or `large` (or **Remote focus ring** in a Look or category) for a thicker double-contrast focus ring and subtle scale lift that is easy to read from 3 m across a room. Use a contrasting label color for each fill.

A single action can override any of the four palette colors through its own `style` object. Shape and spacing apply to the whole row. See the [Home Assistant example](HOME_ASSISTANT.md#actions).

The newest eligible card with buttons and automatic focus can take the remote. With `display.focus_while_playing:false`, buttons appear at half opacity with “Pause playback to use buttons” during external sound. They become available when it stops.

Start at the first button. Use **Left** or **Right** to choose and **OK** to act. At the edge, press toward another card to reach its nearest available button. **Up** and **Down** move between rows. An expanded card keeps focus until you shrink or dismiss it.

A small **Back** hint shows how to close the focused card. The card handles only D-pad directions and center, Enter, numeric Enter and Back. Other keys pass to Android, including supported volume and media keys.

An event button emits `card.button` and ends the card as `button` unless `keep: true`. An `icon` without a label makes a compact button. **Dismiss** ends the card as `dismissed`.

**Expand** fills the screen and gives a timed card at least 60 seconds. **Minimize** restores placement and the button label without interrupting video. Cards that start full-screen shrink to the upper right. Sticky cards keep their cap. **Back** dismisses either size. See the [API](API.md) for event fields and timing.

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
