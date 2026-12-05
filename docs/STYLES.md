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

To use a Look in an automation, set `look` to its lowercase ID, such as `paper-note`. You can override individual fields, including placement. [Looks API](API.md#looks)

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

| Field | Values and effect | Default |
|---|---|---|
| placement | top_left, top, top_right, left, center, right, bottom_left, bottom, bottom_right, fullscreen | top_right |
| size | small (24% screen width), medium (32%), large (44%), full (screen width). Fullscreen uses the screen bounds. | medium |
| text_size | small, medium, large, xlarge. Title/body sizes as % of height are 2.4/1.8, 3.0/2.2, 3.8/2.8 and 4.6/3.4. | medium |
| accent | #RRGGBB accent bar. On side and corner cards the bar faces the screen center. Other placements use the left edge. | Category accent |
| background | #RRGGBB background color | #000000 |
| opacity | Background opacity, 0–100 in steps of 5. At 0 the content remains visible. Android 12+ draws pass-through overlays at most about 80 % opaque, as seen on the onn 4K Pro and Android TV 16 emulator. | 90 |
| icon | none, info, bell, door, camera, alarm, warning, home, media, megaphone, person, package, tv, timer, check, `mdi:<name>` (offline Material Design Icon), `emoji:<text>` (1–8 Unicode code points, no whitespace, space characters or ISO controls), `image:<key>` (cached image key). A missing picture draws no icon. | Category icon |
| duration | Integer seconds 3–3600, or 0 until cleared or capped | Category duration |
| stacking | replace, queue, stack | Category stacking |
| sound | none, chime, clip:<key>. Plays through the announcement queue when the card appears, subject to night rules. Speak-and-show suppresses this sound. | none |
| sound_volume | Integer 0–100 | 60 |
| video_sound | on, off. An explicit video.muted boolean overrides it. Audible video mixes without requesting audio focus. | off |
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
| layout | card, text, strip, pill | card |
| corner | none, small, medium, large, pill | small |
| border | none, thin, medium, thick | none |
| border_color | #RRGGBB | #FFFFFF |
| shadow | none, soft, strong | none |
| glow | none, accent, border | none |
| accent_style | bar, badge, dot, underline, none | bar |
| icon_color | `auto` uses the contextual tint, or choose #RRGGBB for a vector icon, MDI artwork or a cached header icon. Emoji keep their own colors. | auto |
| chip_shape | auto, pill, rounded, rectangle or circle. Applies when a chip uses this look. | auto |
| backdrop_color, backdrop_opacity | Color behind a visible card (#RRGGBB) and opacity (0–60 in steps of 5). | #000000, 0 |
| title_color, text_color | #RRGGBB for title and body respectively | #FFFFFF |
| title_weight | bold, normal | bold |
| font, font_weight | The text font for cards, notifications and chips, with the same values as the clock font, and a weight from thin to black. Bold text such as a bold title uses at least bold. Built-in looks keep the defaults. | sans, normal |
| button_style | solid, outline, underline, raised | solid |
| button_shape | square, rounded, pill | rounded |
| button_spacing | compact, normal, roomy | normal |
| button_background, button_text_color | #RRGGBB fill and label for an unselected action | #303A46, #DCE3EA |
| button_focus_background, button_focus_text_color | #RRGGBB fill and label for the action selected with the remote | #526579, #F3F6F8 |
| label | none, category (uppercase category name) | none |
| padding | compact, normal, roomy. Inner spacing around card text and headers. | normal |
| image_position | bottom, left, right. Stacks still images below copy or places a thumbnail beside copy on non-camera image cards. | bottom |
| max_lines | Integer 0–10 (0 = unlimited). Caps card message lines with ellipsis. | 0 |
| text_align | start, center. Horizontal alignment of card header, title, message and sender. | start |
| progress_bar | none, bottom. Draws a thin accent countdown bar along the bottom edge of timed cards. | none |
| camera_header | bar (above video), overlay (translucent top scrim over video), brief (overlay that fades out after 3 s on arrival and camera switch), none (hides the top bar on camera cards and monitors; focused monitors float a compact hint pill over the video while browsing). | bar |
| live_badge | show (`Live` text), dot (colored circle), dot_live (`● Live`), hide. If hidden on a video card with no title, message, sender, icon or category label, the empty header bar collapses. | show |
| live_badge_color | `auto` (uses text color for text, `#FF5252` red for dot) or `#RRGGBB`. | auto |
| camera_buttons | always, on_focus. Controls action buttons on camera cards and monitors. `on_focus` floats buttons over the bottom of the video and slides/fades them in only while focused. | always |
| wall_labels | show (bottom-left of each cell), top (top-left, moving stamps to bottom-left), hide. Controls per-cell camera name labels in wall monitors. | show |
| media_fit | fit (letterbox/pillarbox, full frame), crop (center-crop to fill without black bars). | fit |
| chip_size, chip_padding, chip_gap | Chip text/icon size (`small`, `medium`, `large`), inner padding (`compact`, `normal`, `roomy`), and bar-level gap between chips (`compact`, `normal`, `roomy`, read from `display.chip_look`). | medium, normal, normal |

### Layout, decorations and placement

Cards with media or buttons always use the card layout. For text-only content, `text` removes the box and adds a shadow to the text. A `strip` uses the full screen width, at the bottom for bottom placements and at the top otherwise. A `pill` uses one ellipsized line with a middle dot between title and message. Strip and pill show the icon and omit the sender line. With any layout, `accent_style:dot` replaces the icon with a dot. A badge centers emoji on a transparent background and places other icons on an accent circle, underline draws a bottom line, and none removes the accent decoration. Emoji keep their color and cached picture icons are circle-cropped.

Small, medium and large corners use 1.2%, 2% and 3% of screen height. A pill radius is half the card height. Thin, medium and thick strokes are 0.1%, 0.2% and 0.35% of screen height, at least one pixel. Soft and strong drop shadows follow the rounded edge and fade into the scene below it. Strong casts a wider, deeper shadow. The shadow stays outside the surface so translucent cards and chips keep their chosen opacity. Glow extends 0.6% in the accent or border color. Placement anchors the **content** with the configured screen edge margin (3% by default) before adding these effects. An axis filled by the content has zero margin. Decorations may clip at the screen edge. Stacking uses a 1.5% screen-height gap between content edges and centers a centered stack as a group.

Chips resolve their chosen look over the base visual defaults. They use its background, opacity, border, shadow and glow. With `chip_shape: auto`, the shape is a pill except that corner `none` gives a small radius. Select `rounded`, `rectangle`, `pill` or `circle` in a Look or in the chip’s own style. A circle becomes a pill when you add text. Each chip has padding around its contents and a gap between its icon and label when both are present. Chip color supplies the accent glow and default foreground. Set the chip’s `style.text_color` and `style.icon_color` separately to keep a label readable against its chosen fill. Each position has its own row or column bar (`display.chip_layout`, default `row`) of up to `display.chip_max_visible` chips (1–10, default `5`) plus an overflow count in the display look. Visible high chips pulse three times over 1.5 seconds on appearance, promotion, or a text, color or icon change.

![Three Glass status chips with door, check and home icons](images/status-chips.webp)

### Card motion and the On Air ticker

Open **More options** in a custom Look or category to choose how cards arrive, leave, draw attention, expand and minimize. **Inherit** clears one override. Use **Preview motion** to try the effect. An ordinary card fades out in 180 ms. **Disappear instantly** removes it immediately. A directional slide names the edge it comes from on arrival or moves toward on exit. Attention plays once. System animation settings govern motion.

On Air uses zero outer margin. A short message stays still. A longer message scrolls after a short reading pause. Omit the title for a message-only ticker. Set `text_animation: none` for static text, or increase `edge_margin` to lift the strip above the bottom edge. [Watch the ticker demo](images/field-ticker.mp4).

### Live camera view

A camera wall shows up to nine feeds in a grid inside one monitor, defaults to the large card size, and fills the screen with Expand. While a feed connects, its cell shows a snapshot or, for a stream URL, the frame it last showed, labelled with its time. [Watch a wall](images/field-wall.mp4) · [Watch it page on a timer](images/field-wall-rotate.mp4)


A single camera follows the source proportions. Select **Expand** to see the whole feed and **Minimize** to return to the corner. Status chips and the clock hide while the camera is expanded. **Dismiss** closes the card. If the feed stops, **Live** gives way to **Reconnecting…**, and the card shows **Live view ended** after 30 seconds without a picture. [Watch it on a TV](images/field-camera.mp4)

A multi-camera monitor keeps its frame steady as you switch feeds. Square and portrait feeds have side bars. Set `style.transition_stream` to `slide`, `fade` or `none`. Android’s disabled-animation setting takes precedence. For a minimal or frameless feed, set `camera_header` to `overlay` or `none`, `live_badge` to `hide`, and `camera_buttons` to `on_focus` in a Look, category or card style; when `camera_header` is `none`, a focused monitor still floats a translucent camera/action hint while browsing and hides it again when unfocused. [Monitor controls](HOME_ASSISTANT.md#camera-monitors) · [Compare the feeds](images/field-monitor.mp4)

### Admission and timers

Priority is a top-level card field (low, normal, high, critical). For each arrival or promotion, Herald evaluates same-ID updates, eligibility, category stacking, then the visible cap. Skip reasons take precedence in the order screen_off, hidden, night, over_playback. Critical bypasses hidden, night hide and playback skip.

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

`button_spacing` controls the gap above the row, the space between actions, the padding inside each button and the gap before the remote hint. A card without buttons reserves no action space. The selected button also gets a light or dark outline against its selected fill. Use a contrasting label color for each fill.

A single action can override any of the four palette colors through its own `style` object. Shape and spacing apply to the whole row. See the [Home Assistant example](HOME_ASSISTANT.md#actions).

The most recently accepted eligible card with buttons and focus auto can take focus. With `display.focus_while_playing:false`, buttons draw at half opacity with “Pause to use buttons” during external sound and become available when it stops. Select with Left/Right then OK. Selection starts at the first button. At the edge of a row, press toward another card to move to its nearest usable button. Up and Down work between rows. An expanded card keeps focus until minimized or dismissed. A small **Back** keycap under the actions shows how to close the focused card. A focused card handles only the four D-pad directions, D-pad center, Enter, numeric Enter and Back. Other keys pass to Android, including media and volume keys supported by the active route.

An event button emits card.button then ends the card as button, unless it has `keep: true`. A button with an `icon` and no label is drawn as a compact icon-only button. Dismiss ends it as dismissed. Expand switches to fullscreen and gives a timed card at least 60 seconds. The action becomes **Minimize**. Selecting it restores the original placement and button label while the video keeps playing. A card that starts fullscreen minimizes to the upper right. Sticky cards keep their original cap. **Back** dismisses the card at either size. See the [API](API.md) for event fields and signal timing.

### Chip focus and tooltip

Set these in a Look to share them, or in an individual chip’s `style` to override just the fields you choose. The tooltip fits its action label and shows an outlined OK key.

| Field | Choices | Default |
|---|---|---|
| `chip_focus_background`, `chip_focus_text_color`, `chip_focus_border_color` | Hex colors | `#283B4A`, `#F3F8FF`, `#C7EAFF` |
| `chip_tooltip_font`, `chip_tooltip_font_weight` | Same font names and weights as cards | `sans`, `normal` |
| `chip_tooltip_size` | small, medium, large | small |
| `chip_tooltip_background`, `chip_tooltip_text_color` | Hex colors | `#27292C`, `#EBEBEB` |
| `chip_tooltip_opacity` | 0–100 in steps of 5 | 95 |
| `chip_tooltip_corner` | none, small, medium, large, pill | small |
| `chip_tooltip_border`, `chip_tooltip_border_color` | none, thin, medium or thick and a hex color | none, `#667078` |
| `chip_tooltip_padding` | compact, normal, roomy | normal |
| `chip_tooltip_shadow` | none, soft, strong | soft |

For example, give your Look `style: {chip_tooltip_font: mono, chip_tooltip_background: "#273241"}`. A chip using that Look can set `style: {chip_tooltip_corner: pill}` and inherit both the font and color.
