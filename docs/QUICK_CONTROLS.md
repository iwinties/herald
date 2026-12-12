# HUD Quick Controls

Control lights, thermostats, fans, locks, garage doors, media players, scripts, and live cameras right from your TV remote—without leaving the show you’re watching.

![Quick Controls Pro vertical staggered 2-column drawer with Living Room AC room temperature badge, spinning Ceiling Fan, Sconces dimmer slider, and active Front Porch live camera PiP](images/quick-controls-panel.webp)

Quick Controls mirror Home Assistant entities into Herald’s on-demand HUD: up to **3 entities Free** (`square`, `tile`, `icon`, `chip`, or `compact` in a `row` or `column` with `scrim` or floating dock), or up to **10 entities with [Herald Pro](https://herald.tbrkr.co/#pro)** ($5.99 one-time for all household TVs), unlocking filled **Quick Controls** cards (`quick_control`), staggered 2-column **grid** layouts, **panel** dock styling (room title, live clock, color/opacity, edge-slide transition, idle auto-close), and live remote stepping.

![Free-tier Quick Controls row showing three square Control Center glass tiles (Lamps, Front Porch, Front Door) in a subtle scrim dock beside the corner clock](images/quick-controls-free.webp)

---

## Design a layout in your browser

Open the [Herald design studio](https://herald.tbrkr.co/editor.html) on a computer or phone.
Choose **Notification Look** or **Quick Controls**. Pick an example, give it a name, then
drag the preview to snap it into position. Use **Next** or the section menu to change
spacing, colors, type, focus, buttons and other details. Try the camera, picture and tooltip
samples. For controls, use the handles or arrows to reorder tiles and **Individual tiles**
to edit one at a time. The preview uses sample data. Motion, font, video, clipping, actual
entity states and inherited TV styles can differ on a device.

Use **Colors & frame → Surface** to try a [gradient, sweep or radial fill](STYLES.md#gradient-stops).
Edit the three stops for the bar or choose **Individual tiles** to override one control.
**Use bar stops** follows later bar edits. **Reset stops** sets the selected tile to the
automatic preset. Select **Resting** to see the fill and compare it with **All on**, **All off**
and **Mixed + focus**. These sample states stay in Studio. The preview assumes the factory Glass
chip Look. A custom TV chip Look can change inherited settings.

On and focused chips use state colors. The filled **Quick control** variant always uses a solid
state color. Choose **Chip**, **Compact**, **Icon**, **Square** or **Tile** for a resting gradient.
The panel backdrop has a separate solid color and opacity. For a circle use **Icon**. A labeled
chip uses a pill so the text still fits.

Choose **Browse Google Fonts** or open **Type & icon** to compare 24 Google Fonts.
Filter by category or search by name, then pick a sample to update the preview.
Use **Tooltip** to choose a separate tooltip face. Choose **TV defaults** for built-in
families. You can also enter `system:family` or `google:Family` directly in **Font**.
A suffix such as `google:Inter:700` fixes the weight, overriding the weight control.
Choose the sample again to remove the override.

The editor hosts its own Latin samples. Unlisted families, unsupported weights and
missing characters may use substitutes. The TV may fetch Google Fonts separately.
Choosing a font is free.

### Choose a starting point

Browse the [theme gallery](https://herald.tbrkr.co/themes.html) or enter an **HT-XXXX-XXXX**
code there. Select a thumbnail to see placement on the screen. **Use as a starting point**
opens an independent draft. In Studio, **Free TV Looks** offers all ten included Looks.
Some originals use effects such as blur. Their editable bases follow the TV’s Free copy
rules and leave those effects out. Choosing the original on your TV uses no import.

Try premium visual settings without entering a key. Studio labels what needs Pro on a TV
and never reads your license. **Use free settings** removes paid effects and keeps the first
three controls. Undo restores the draft. The fourteen paid TV Looks stay locked on Free TVs
and are not distributed as editable presets. To try a simulated panel on the TV itself,
open **Herald Pro → Try a sample room**.
Use OK to change the pretend lamp, fan, motion camera and scene. Back discards the sample.

### Apply to one TV

Free includes two successful imports across all paired TVs per Home Assistant installation.
Studio designs and gallery codes share this allowance. Keep the same TV, design name and type
to adjust each import for 24 hours after its first save. Edits do not extend the deadline.
After that, another change uses the next import. A repeat of the last identical save with
the same device selections is free. Canceled and failed saves cost nothing. Existing designs
keep working and manual Free settings remain available. Pro allows unlimited imports.
Home Assistant checks the selected TV over its paired connection at confirmation.
Keep the TV reachable. The TV enforces paid Looks, effects and control limits.

1. Choose **Apply or share** and copy the full design code, or copy a short code from the gallery.
   To switch devices first, scan the QR with your phone, then copy the code there.
   The TV does not need a camera. Scanning never changes anything by itself.
2. In Home Assistant, go to **Settings → Devices & services → Herald**, select the paired
   TV entry and choose **Configure → Import website design**. If this option is missing,
   update the integration and TV to matching versions that include website design import.
3. Paste the code. Review the TV, design and control order. Choose a different local entity
   for each numbered slot. Check **Apply** and submit only when ready.
4. A **Look** is saved under the ID displayed at review. Reusing the same design name
   replaces that website Look. Select it under Looks on the TV or use its ID in an automation.
   A **Quick Controls** design replaces the selected TV's panel and labels. Open the HUD to
   see it. Existing per-entity actions, confirmations and overrides you did not edit stay
   in place. They can take precedence over panel defaults. Review these before using the controls.

Save the code or link before leaving if you want to reuse the design or restore it later.
To reopen a saved code, choose **Apply or share → Enter a theme code or paste a saved design → Load in editor**.
To revert an imported panel, reapply a previous design or edit **HUD Quick Controls** in HA.
For a saved Look, switch back to the prior Look before deleting the new one.

The editor builds the preview and QR locally. The sharing link carries the design, including
labels, in its URL fragment. Anyone with the link can read it. Use generic labels and keep
credentials, addresses and personal information out. Home Assistant binds actual entities
and sends changes to the paired TV. A design cannot supply actions, credentials or a TV address.
Google Fonts chosen for a Look may be downloaded by the TV. See [font settings](STYLES.md).

### Share a theme with Pro

1. In **Apply or share**, copy your full design code. Choose generic names and labels.
2. In Home Assistant, choose a paired Pro TV under **Herald → Configure → Shared themes →
   Share a design**. Paste the full code and review what will be visible. This leaves the
   TV and your import allowance unchanged.
3. Confirm to get a short code. Keep the gallery checkbox clear for an unlisted code.
   Anyone with the code or its link can open that copy. Check the box only if you want it
   listed publicly. Save the code. Later edits stay in your draft.
4. To withdraw it, choose **Shared themes → Remove a theme** under the same household
   license, enter your code and confirm. Copies others already saved keep working.

Sharing and removal check the selected TV and use the signed household authorization
already synced to Home Assistant. They require an online connection to Herald. If a TV
shows Pro but no signed household license is available, check **Configure → Herald Pro**.
No license, TV address, entity ID or action is part of the shared design.

The gallery counts preview openings, successful code or link copies and clicks through to
Studio. Counts include repeat actions. They tell you nothing about individual users or
successful installs. Short codes require an online lookup. The full design code works locally.
See the [privacy policy](PRIVACY.md) for details.

## Requirements

- **Herald TV app** and **Herald Home Assistant integration** both on the same current release (Quick Controls require a receiver advertising `style_v3`).
- On an older TV app without `style_v3`, the Home Assistant integration logs a warning and displays an update note in **Configure → HUD Quick Controls** instead of pushing unsupported chip fields.
- Colors with alpha (`#AARRGGBB`) need TV app 0.7.4 or newer. An older TV app gets the same color without its alpha.

---

## Quick start

1. In Home Assistant, go to **Settings → Devices & services → Herald**, pick your TV entry, and select **Configure → HUD Quick Controls** (you can also manage or activate **Herald Pro** directly from that same **Configure** menu).
2. Select up to **3 entities** on Free — or up to **10 entities** with [Herald Pro](https://herald.tbrkr.co/#pro) — in **Entities to show in HUD**. Entities render in the exact order you select them.
3. Choose **Control appearance** (**Square tiles**, **Control tiles**, **Icon only**, **Status chips**, or **Compact** on Free; **Quick Controls** cards on Pro), **HUD position** (default `Bottom right`), **Bar layout** (`row`/`column` on Free; `grid` on Pro), and optionally expand the collapsible **Panel styling**, **HUD behavior**, or **Advanced per-entity overrides** sections for Pro dock styling, auto-close, or per-entity YAML overrides.
4. Select **Submit** (check **Customize entity labels next** first if you want shorter tile names like `Sconces` or `Garage`).
5. Open the HUD on the TV:
   - Press and hold **Back** in **Herald with remote shortcut** (with **HUD** selected in **Herald → Remote shortcut**), or
   - Call `herald.set_hud` with `state: open` (or toggle `switch.<tv>_hud`).

When the HUD opens with a Quick Controls drawer (or with `hud_close_visibility: never`), Herald automatically focuses your first control so you can navigate and press **OK** immediately.

---

## Appearances & layouts

### Quick Controls drawer (vertical or horizontal)

Select **Quick Controls** (`quick_control`) for filled Material-style cards with automatic high-contrast text, crisp focus rings, snappy state crossfades, instant optimistic toggle feedback, and animated icons:

- In a 2-column side **grid** (`bottom_right`, `bottom_left`, `top_right`, `top_left`), Herald lays cards out in staggered masonry: **tall** climate hero cards (with a top-right ambient room-temperature pill), **medium** dimmers/fans/covers/media/numbers, and **compact** single-row toggles/cameras/locks.
- In a **horizontal row** (`bottom` or `top`), every card uses uniform rounded proportions below the optional title + live clock header.

![Quick Controls horizontal bottom drawer with Quick Controls title, live clock, and six uniform rounded cards](images/quick-controls-bottom.webp)

### Control Center tiles, square grids & icon docks

Prefer translucent HUD glass over solid filled cards? Switch **Control appearance** at any time without losing your entity list or custom labels:

![Control Center 2-up square tile grid in a dark panel dock at bottom right](images/quick-controls-square.webp)

![Control tile vertical sidebar in a panel dock at bottom left with icon badges, status lines, and toggle or level indicators](images/quick-controls-sidebar.webp)

| Appearance | Best for | Visual summary |
|---|---|---|
| `quick_control` | Filled Quick Controls drawer | Solid ON-state fill (`#87D1EB` default or preset/custom hex) + `#3A4246` OFF fill, white focus ring, staggered 2-col heights, animated `spin`/`pulse` icons, corner `badge` pills |
| `square` | 2-up Control Center grid (default) | Translucent glass cards with icon badge, 2-line title/status, toggle/level/lock cue, and bottom progress bar |
| `tile` | Vertical sidebar column | Wide horizontal cards with icon badge, 2-line status, and right-side toggle switch, chevron, level, or lock dot |
| `icon` | Minimal floating dock | Compact square or circular icon-only buttons (circular buttons render dimmers/levels as a concentric ring) |
| `chip` | Classic Herald status row | Standard pill/rounded chips with inline live values (`Lamps 75%`, `Patio 72°F`) |
| `compact` | Tight status strip | Smaller padding and typography for dense bars |

### Panel & styling options

Every setting below applies to the Quick Controls bar independently of your regular status chips:

| Option | Values | Default |
|---|---|---|
| **Theme look** | Inherit TV chip look, **`quick-controls`** (dark slate & ice blue), or any of Herald's 24 built-in / custom Looks (`viewport`, `ember`, `daylight`, `paper-note`, `blueprint`, `vfd`, `terminal`, `terracotta`, `swiss`, etc.) — skins dock backdrop, border, header, OFF/ON tiles, focus ring, corners, font, and tooltips in one setting | Inherit |
| **HUD position** | `bottom_right`, `bottom`, `bottom_left`, `top_right`, `top`, `top_left` | `bottom_right` |
| **Bar layout** | `grid` (Pro — 2 cols on sides, 2 rows on top/bottom), `column`, `row`, `auto` | `row` (Free) / `grid` (Pro) |
| **Dock backdrop** | `panel` (Pro — rounded container), `scrim` (subtle dark backing), `none` (floating) | `scrim` (Free) / `panel` (Pro) |
| **Panel header title** | Single-line text, up to 40 characters (leave empty to hide) | *(empty)* |
| **Embedded panel clock** | Shows a live clock opposite the panel title (`clock_format` from TV settings) | Off |
| **Active (ON) card color** | `auto` (follows the selected Look while keeping climate Cool/Heat and live RGB light colors), `sky` (`#87D1EB`), `amber` (`#FFB74D`), `lavender` (`#C2C3EB`), `coral` (`#FFB4AB`), `mint` (`#81C784`), or any `#RRGGBB` or `#AARRGGBB` | `auto` |
| **Panel background color** | Optional `#RRGGBB` or `#AARRGGBB` override (clear to follow the selected Look automatically). An alpha sets the panel's opacity itself. | Automatic |
| **Panel background opacity** | `Automatic` (95% Quick Controls cards, 89% panel, 65% scrim) or `0%–100%` in steps of 5 | `Automatic` |
| **Panel transition** | `auto` (`slide` for Quick Controls panels), `slide`, `fade`, `none` | `auto` |

---

## TV remote cheat sheet

| Remote key | In a row or column | In a 2D grid (`grid`) |
|---|---|---|
| **Arrows** | Move along the bar; perpendicular arrows step dimmers, fans, thermostats, volume, or sources | Move in all 4 directions across the grid |
| **OK (short press)** | Toggle, trigger, open camera, or arm/confirm a guarded action | Toggle, trigger, open camera, enter Temp Adjust on active thermostats, or arm/confirm a guarded action |
| **Hold OK (~380 ms)** | — | Enter **Adjust Mode** on any steppable tile; use **Left/Right** or **Up/Down** to step the live slider, then **OK** or **Back** to finish |
| **Back** | Exits confirmation, returns to an open camera monitor, or closes the HUD (one press closes a Quick Controls / `never`-hint HUD when no monitor is open) | Exits Adjust Mode or confirmation first, then returns to an open camera monitor or closes the HUD |

Rapid held arrow presses are coalesced in Home Assistant while the TV animates the slider optimistically in place, so stepping brightness or temperature stays smooth without flooding HA with service calls.

When both a corner camera monitor (including a parked or frameless `camera_buttons: on_focus` monitor) and status/control chips are open in the HUD, pressing toward the monitor from the edge chip jumps focus directly onto the monitor's Expand/Dismiss controls. Pressing **OK** again on an already-showing camera tile in Quick Controls closes the camera immediately.

---

## Supported entity domains

| Domain | Tile display | Live animation | Tap (`OK`) | Stepping / slider | Default confirm |
|---|---|---|---|---|---|
| `light` | Live RGB or Kelvin color tint + brightness % | — | Toggle | Brightness (`±10%`, bar) | No |
| `switch`, `input_boolean` | On / Off | — | Toggle | — | No |
| `fan` | Running / Off + speed % | Speed-scaled `spin` while on | Toggle | Speed (`percentage_step` or `25%`, ticks) | No |
| `climate` | Mode (`Heat`/`Cool`/`Auto`), target temp, ambient temp corner pill on filled Quick Controls cards | Breathing `pulse` while actively heating/cooling | Enters Temp Adjust (`←→`) while active; double-press confirm to turn back on (restoring last HVAC mode) or toggle dual-setpoint / `step: false` thermostats | Single-setpoint temp (`target_temp_step` or `1°`, ticks); dual-setpoint (`heat_cool`) displays range without stepping | **Yes** (on power toggle) |
| `camera` | `Live` / `Recording` / `Showing` / `View` (`mdi:doorbell-video` or `mdi:cctv`) | Breathing `pulse` while recording or showing | Opens live `viewport` monitor on this TV (`id: qc_camera`, Expand/Dismiss); tap again to close | — | No |
| `lock` | `Locked` / `Unlocked` / `Jammed` / `Code needed` | — | Lock immediately; unlock requires confirmation (read-only when `code_format` is set) | — | **Yes** (on unlock) |
| `cover` | `Open` / `Opening…` / `Closing…` / `Closed` + position % | — | Toggle | Position (`±10%`, bar) when not confirm-guarded | **Yes** (`garage` / `gate`) |
| `alarm_control_panel` | `Disarmed` / `Armed Home` / `Armed Away` / `Pending…` / `Triggered` | Breathing `pulse` while triggered, arming, or pending | Arms Home (or Away if Home unsupported) only when disarmed and `code_arm_required: false`; never disarms without a code | — | **Yes** |
| `media_player` | Track title or `Playing`/`Paused`/`Muted` + volume % (or active source) | — | Play/Pause or Power on/off | Volume (`±5%`, segmented) or input source (`step: source`) | No |
| `number`, `input_number` | Value + range | — | Steps up (wrapping at max) | Value (`step` attribute, bar) | No |
| `select`, `input_select` | Current option | — | Cycles to next option | Previous / Next option | No |
| `scene`, `script` | `Scene` / `Script` | — | Activates scene / runs script | — | No |
| `button`, `input_button` | `Press` | — | Presses button | — | No |
| `sensor` | Formatted value + unit (live relative timestamps for `timestamp` sensors) | — | Read-only (or custom `tap_service` / `tap_target`) | — | No |
| `binary_sensor` | Device-class icon + friendly state (`Open`/`Closed`, `Motion`/`Clear`, etc.) | — | Read-only (or custom `tap_service` / `tap_target`) | — | No |

Entities automatically inherit their Home Assistant `icon` attribute when set (falling back cleanly to the domain icon if an unbundled icon name is rejected by the TV).

---

## Safety, confirmations & custom tap actions

- **Double-press confirmation:** Unlocking a `lock`, toggling a `garage` or `gate` cover, toggling `climate` power (when off, dual-setpoint, or `step: false`), or arming an `alarm_control_panel` requires pressing **OK** twice within 3.5 seconds (`Press OK again: …`). Active single-setpoint thermostats instead open Temp Adjust (`←→`) on **OK**, and turning a thermostat back on restores its last active HVAC mode via `climate.set_hvac_mode` so thermostats that default `climate.turn_on` to heat stay in `cool`. Press **Back** to cancel. You can opt out or force confirmation on any tile via `confirm: false` / `confirm: true` in overrides.
- **PIN / code protection:** Locks with `code_format` display **Code needed** and omit the unlock button. Alarm panels never disarm from the TV and only offer arming when `code_arm_required` is explicitly `false`.
- **Custom tap actions:** Add `tap_service` (with optional `tap_data`), `tap_target`, and `tap_label` to any entity override—even a read-only `sensor` or `binary_sensor`—to run a Home Assistant service or toggle another entity when you press **OK**. Custom taps on `lock` or `alarm_control_panel` entities still enable confirmation by default unless you set `confirm: false`.
- **Failure safety:** Actions wait for Home Assistant to accept the service call; if a service fails, the error is logged and domain auto-close is skipped so the HUD stays open.

---

## Auto-close timers

- **HUD idle auto-close (`quick_controls_auto_close`):** Writes `display.hud_idle_timeout` (`0–600` seconds) on the TV. Any remote key resets the timer, and auto-close pauses automatically while a camera monitor is open in the HUD. Because `hud_idle_timeout` is a TV-wide setting, choose **Keep TV setting** if you manage it separately via `herald.set_display`.
- **Auto-close after tapping (`quick_controls_auto_close_domains`):** Immediately closes the HUD after a successful tap on entities in the selected domains (for example, `camera`, `scene`, or `script`).

---

## Custom labels & per-entity YAML overrides

### Quick label editor

Open **Configure → Quick Control labels** (or check **Customize entity labels next** while saving Quick Controls) to give each entity a short TV-friendly name. Leave a field blank to fall back to Home Assistant’s friendly name.

### Advanced per-entity overrides (`quick_controls_overrides`)

Supply a YAML map keyed by `entity_id`. Unknown keys are rejected with a form validation error so typos are never silently dropped.

| Key | Type | Effect |
|---|---|---|
| `name` | string (≤ 26 chars) | Custom tile label |
| `icon` | `mdi:...`, `emoji:...`, or built-in | Custom icon (both states) |
| `icon_on`, `icon_off` | `mdi:...`, `emoji:...`, or built-in | Separate icons for ON vs OFF states |
| `icon_animation` | `none`, `spin`, `pulse` | Override automatic icon animation |
| `tile_size` | `auto`, `compact`, `medium`, `tall` | Card height hint in Quick Controls 2-col masonry grids |
| `on_color` | preset (`sky`, `amber`, `lavender`, `coral`, `mint`), `#RRGGBB` or `#AARRGGBB` | Per-tile Quick Controls ON-state fill color |
| `show_room_temp` | boolean (default `true`) | Show/hide the top-right room temperature pill on Quick Controls climate cards |
| `color` | `#RRGGBB` or `#AARRGGBB` | Custom accent/icon color |
| `look` | look ID | Per-tile Herald Look override |
| `variant` | `quick_control`, `square`, `tile`, `icon`, `chip`, `compact` | Per-tile presentation override |
| `step` | number (`0.1–50`), `false`, or `"source"` | Custom step size, disable stepping, or step `media_player` input sources |
| `meter_style` | `bar`, `ticks`, `segmented` | Slider style in the focus tooltip |
| `meter_color` | `#RRGGBB` or `#AARRGGBB` | Custom slider color |
| `confirm` | boolean | Force or disable double-press confirmation |
| `confirm_label` | string (≤ 40 chars) | Custom confirmation tooltip prompt |
| `muted` | boolean (default `true`) | Initial audio mute state when tapping a `camera` tile |
| `expanded` | boolean (default `false`) | Open a tapped `camera` tile fullscreen immediately |
| `preview_camera` | `camera.<id>` | Snapshot camera shown while a tapped `camera` stream connects |
| `tap_service` | `domain.service` | Custom HA service to call on tap |
| `tap_data` | YAML map | Service data passed to `tap_service` |
| `tap_target` | `domain.entity` | Target entity for `tap_service` (or `homeassistant.toggle` if `tap_service` omitted) |
| `tap_label` | string (≤ 40 chars) | Custom focus tooltip label for a `tap_service` / `tap_target` action |
| `style` | YAML map | Per-chip visual overrides (`background`, `opacity`, `border`, `chip_tooltip_*`, etc.) |

#### Example YAML override map

```yaml
light.living_room_sconces:
  name: Sconces
  icon_on: mdi:wall-sconce-flat
  icon_off: mdi:wall-sconce-flat-outline
  step: 5
camera.front_door_live_view:
  name: Front Door
  expanded: true
  preview_camera: camera.front_door_snapshot
media_player.denon_avr:
  name: Receiver
  step: source
sensor.porch_temperature:
  name: Porch
  tap_service: light.toggle
  tap_target: light.porch_light
  tap_label: Toggle porch light
cover.side_gate:
  confirm: false
```

---

## Limits & behavior notes

- **10 Quick Controls per TV** (3 without Herald Pro). They have their own room on the TV, so status chips from your automations still get **up to 12** however many Quick Controls you use. This needs the TV app and the integration at 0.7.4 or newer. With an older TV app or integration, Quick Controls and status chips share 12, and Home Assistant logs a warning on HTTP 409 when they are full.
- **`chip_max_visible` (1–10, default 5)** is a TV-wide per-bar cap. When you configure more than 5 Quick Controls, Herald raises `chip_max_visible` automatically once to match your count without clobbering a later manual change on the TV.
- **Panel header titles** accept up to **40 characters** on a single line.
- Removing a TV entry from Home Assistant automatically cleans up its `qc_*` chips on the TV, and full syncs prune any orphaned `qc_*` chips.

---

## Direct API / automation recipe

You can also drive Quick Controls panels directly from automations or scripts using `herald.set_display` and `herald.set_chip` (or `PUT /v1/settings` and `PUT /v1/chips/<id>`):

```yaml
sequence:
  - action: herald.set_display
    data:
      entity_id: notify.living_room_tv
      chip_max_visible: 8
      chip_layouts: {bottom_right: grid}
      chip_docks: {bottom_right: panel}
      chip_dock_titles: {bottom_right: Living Room}
      chip_dock_clocks: {bottom_right: true}
      chip_dock_colors: {bottom_right: "#0F1416"}
      chip_dock_opacities: {bottom_right: 90}
      chip_dock_transitions: {bottom_right: slide}
  - action: herald.set_chip
    data:
      entity_id: notify.living_room_tv
      id: living_ac
      position: bottom_right
      visibility: on_demand
      kind: control
      variant: quick_control
      tile_size: tall
      state: "on"
      text: Living Room AC
      sublabel: Cool
      badge: "75°"
      icon: mdi:air-conditioner
      icon_animation: pulse
      on_color: "#87D1EB"
      meter: {value: 72, min: 60, max: 85, step: 1, unit: "°", style: ticks}
      button: {id: adjust, label: Adjust Living Room AC temp, keep: true, step: true, step_hint: Temp}
```

---

## Troubleshooting

| Symptom | What to check |
|---|---|
| No Quick Controls appear when opening the HUD | Confirm the TV app is updated to the same version as the integration (`style_v3`), and open the HUD with **Hold Back** or `herald.set_hud`. |
| A tile is dimmed and won’t focus | The Home Assistant entity is `unavailable` or `unknown`, or it is a read-only `sensor` / `binary_sensor` / PIN-protected `lock` or `alarm_control_panel`. |
| Pressing OK does nothing on a lock or garage | Guarded tiles require a **second OK press** within 3.5 seconds while the confirmation tooltip is showing. |
| Only the first few controls show up | Check **Settings → Display → Visible chips per bar** (`chip_max_visible`), or check HA logs for a 12-chip total cap warning if you also run many status chips. |
| A panel title or custom color stayed on the TV | Open **Configure → HUD Quick Controls**, clear the field (or choose **Automatic** for opacity), and press **Submit**; Herald diffs against the TV’s live display settings and clears removed fields cleanly even across HA restarts. |
