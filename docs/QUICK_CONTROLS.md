<a id="hud-quick-controls"></a>

# Quick Controls

Dim the lights, check the garage or open a live camera with your TV remote. Quick Controls puts Home Assistant entities in the TV’s on-demand overlay (HUD).

![Two columns of Quick Controls (Herald Pro) with room temperature, fan, dimmer and a live porch camera](images/quick-controls-panel.webp)

- **Free** has 2 controls per TV, as square tiles, control tiles, icons or chips in a row or column. TVs that ran Herald before `0.11.0` keep the [original Free limit](MIGRATION.md#keep-your-original-free-limits) of 3. This guide calls the two **New Free** and **Original Free**.
- **[Herald Pro](https://herald.tbrkr.co/#pro)** has up to 10 controls per TV. It adds filled cards in a grid, [pictures and graphs](#pictures-and-graphs-pro) on tiles, [saved panels](#saved-panels) and [panel changes from automations](#change-the-panel-from-an-automation). Pro costs $5.99 once for the household.

No TV app or integration yet? Start with [Setup](SETUP.md). To try colors and layouts first, [design a panel in your browser](#design-a-layout-in-your-browser).

![Original Free layout with three square tiles for lamps, a porch camera and the front door beside the clock (new Free TVs support up to two active controls)](images/quick-controls-free.webp)

## Quick start

1. In Home Assistant, open **Settings → Devices & services → Herald**. Select your TV and choose **Configure → Quick Controls**.
2. Under **Entities to show**, choose up to 2 on New Free, 3 on Original Free or 10 on [Herald Pro](https://herald.tbrkr.co/#pro). The TV keeps your order.
3. Choose **Control appearance**, **HUD position** (default **Bottom right**), **Bar layout** and **Look**. Open **Panel and dock**, **HUD behavior and labels** or **Advanced YAML overrides** for more options.
4. Choose **Save controls**. To shorten names, select **Customize entity labels next** before saving, then edit the names and choose **Save labels**.
5. Open the HUD:

| TV | Open the HUD with the remote |
|---|---|
| Android TV, Fire TV | With the Remote shortcut edition or the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on), also on [Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald.remote), enable **Hold Back**, set **Remote → Shortcut opens → HUD**, then hold Back. Or [map a remote button](SETUP.md#open-the-hud-from-a-remote-mapper) to Herald’s **Open HUD** shortcut. |
| LG webOS | Assign Herald to a Quick Access number (`1`-`8`) and long-press it. Rooted `webosbrew` TVs also support learned remote keys and `inputhook` → `triggerShortcut`. |
| Samsung Tizen | A learned remote key, when the TV reports `remote_keys_v1`. |
| Every TV | Call `herald.set_hud` with `state: open` or toggle `switch.<tv>_hud`. |

The HUD opens on your first control. Press **OK** to use it and the arrows to move or adjust.

## TV remote cheat sheet

| Remote key | In a row or column | In a 2D grid (`grid`) |
|---|---|---|
| **Arrows** | Move along the bar and past its end to the nearest control. Use the other two arrows to adjust dimmers, fans, temperature, volume or sources. | Move in all four directions, and past the edge to the nearest control. |
| **OK** | Toggle, run an action, open a camera or confirm. | Same actions. On active thermostats, adjust the temperature. |
| **Hold OK (about 380 ms)** | On a thermostat, media player or cover with [a second action](#a-second-action-on-one-tile), use the other two arrows for it. Press **OK** or **Back** to finish. | On an adjustable tile, use the arrows to change the value. Press **OK** or **Back** to finish. |
| **Back** | Cancel a confirmation or close the HUD. An enlarged camera shrinks first. | Finish adjusting or cancel a confirmation first. Then close the HUD. |

Hold an arrow for smooth adjustments. The TV moves the slider immediately while Home Assistant combines rapid presses into fewer calls.

### A second action on one tile

With Pro and a TV app that reports `chip_alt_v1`, thermostats, media players and covers have two things to adjust. Hold **OK** on the tile, or just press it on an active thermostat. Focus stays on the tile and the tooltip names both pairs of arrows.

| Tile | In a row | In a column or grid |
|---|---|---|
| Thermostat | ↑↓ temperature, ←→ mode | ←→ temperature, ↑↓ mode |
| Media player | ↑↓ volume, ←→ previous or next track | ←→ volume, ↑↓ previous or next track |
| Cover with a position | ↑↓ position, ←→ close or open | ←→ position, ↑↓ close or open |

Each press of the second pair counts once, so holding an arrow can’t skip through an album. If a tile has only one thing to adjust, every arrow does it. On Free or an older TV app, the tiles work without the second pair.

**Moving around the HUD.** The HUD opens on your first Quick Control, also when a camera shows with it. An arrow goes to the nearest control in that direction. If there isn’t one, focus stays where it is. When you come back to a panel or a row, you return to the control you left.

**Reaching a camera.** Press toward it. This selects its Expand or Dismiss buttons, even on a parked or frameless `camera_buttons: on_focus` monitor. With several feeds, **Left** and **Right** past the buttons switch feeds, so leave with **Up** or **Down**. With one feed, every arrow can leave.

**When the HUD closes.** An open camera stays on screen. Your program has the remote again, unless the camera fills the screen. To get back to the camera, open the HUD and press toward it, or press **OK** on its tile: it reads **Go to** while the camera is open, closes the HUD if cameras are set to do that, and puts the remote on the camera. Then **OK** on **Expand** enlarges it and **Dismiss** closes it. A [remote key set to **Focus monitor**](SETUP.md#focus-a-camera-monitor-with-the-remote) does the same without the HUD.

**What has focus.** One bold ring marks the focused control or camera. A filled tile means that device is on. Looks with their own artwork, such as Stereo, light up the focused tile in the panel instead.

## Supported entity domains

| Domain | Tile display | Live animation | Tap (`OK`) | Stepping / slider | Default confirm |
|---|---|---|---|---|---|
| `light` | Live RGB or Kelvin color tint + brightness % | None | Toggle | Brightness (`±10%`, bar) if the light can dim | No |
| `switch`, `input_boolean` | On / Off | None | Toggle | None | No |
| `fan` | Running / Off + speed % | Speed-scaled `spin` while on | Toggle | Speed (`percentage_step` or `25%`, ticks) | No |
| `climate` | Mode and what it’s doing (`Heating`, `Heat · Idle`), target and room temperature in your Home Assistant unit (corner badge on filled cards). A filled card is lit only while the equipment runs. | `pulse` while heating or cooling | Adjust an active single target with ←→. Confirm to turn power back on in the last HVAC mode or toggle dual targets or `step: false`. | `target_temp_step` or `1°` ticks between `min_temp` and `max_temp`. `heat_cool` shows its range, such as `68–74°`, without adjustment. Second pair: **mode**, including Off. | **Yes** for power |
| `camera` | `Live` / `Recording` / `Showing` / `View` (`mdi:doorbell-video` or `mdi:cctv`) | Breathing `pulse` while recording or showing | Opens a live monitor on this TV (`id: qc_camera`, Expand/Dismiss) in the `viewport` Look, or your `camera_look`. Tap again to put the remote on it | None | No |
| `lock` | `Locked` / `Unlocked` / `Jammed` / `Code needed` | None | Lock immediately and confirm to unlock (read-only when `code_format` is set) | None | **Yes** (on unlock) |
| `cover` | `Open` / `Opening…` / `Closing…` / `Closed` + position %, with icons for each `device_class` | `pulse` while moving | Open or close. While it moves, **Stop** if the cover supports it. | Position (`±10%`, bar) or open and close when not confirm-guarded. Second pair: **open / close**. | **Yes** to open or close a `garage` / `gate`. Never to stop. |
| `alarm_control_panel` | `Disarmed` / `Armed Home` / `Armed Away` / `Pending…` / `Triggered` | `pulse` while triggered, arming or pending | Arm Home (Away if unsupported) only when disarmed and `code_arm_required: false`. The TV can’t disarm it. | None | **Yes** |
| `media_player` | `Title · Artist`, marked `Paused ·` or `Muted ·` (with a mute icon), or the playback state + volume % (or active source) | None | Play/Pause, Stop or Power on/off | Volume (`±5%`, segmented), mute when there’s no volume or input source (`step: source`). Second pair: **previous / next track**, or mute without tracks. | No |
| `number`, `input_number` | Value + range | None | Steps up (wrapping at max) | Value (`step` attribute, bar) | No |
| `select`, `input_select` | Current option | None | Cycles to next option | Previous / Next option | No |
| `scene`, `script` | `Scene` / `Script` | None | Activates scene / runs script | None | No |
| `button`, `input_button` | `Press` | None | Presses button | None | No |
| `sensor` | Formatted value + unit (live relative timestamps for `timestamp` sensors) | None | Read-only (or custom `tap_service` / `tap_target`) | None | No |
| `binary_sensor` | Device-class icon + friendly state (`Open`/`Closed`, `Motion`/`Clear`, etc.) | None | Read-only (or custom `tap_service` / `tap_target`) | None | No |
| `vacuum` (Pro) | `Cleaning` / `Returning` / `Docked` / `Idle` / `Paused` / `Error` | `pulse` while cleaning or returning | While cleaning: pause, or send it home, or stop, whichever it supports first. Otherwise start. | None | No |
| `valve` (Pro) | `Open` / `Opening…` / `Closing…` / `Closed` + position % | `pulse` while moving | Open or close. While it moves, **Stop** if the valve supports it. | Position (`±10%`, bar) if the valve takes a position | No |
| `timer` (Pro) | `Until 18:05` / `Paused · 4:12 left` / `Idle · 5:00` | `pulse` while running | Pause a running timer, start or resume the others | None | No |
| `automation` (Pro) | `On` / `Off` | None | Turns the automation on or off. To run it instead, choose it as the tile’s Home Assistant action in **Edit a tile**. | None | No |
| `humidifier` (Pro) | Target humidity, current humidity (corner badge on filled cards) | None | Toggle | Target humidity (`target_humidity_step` or `5%`, bar) between `min_humidity` and `max_humidity` while on | No |
| `water_heater` (Pro) | Operation mode and target temperature, current temperature (corner badge on filled cards) | None | Adjust the target with ←→ while on. Without a target, switch it on or off if it supports that. | `target_temp_step` or `1°` ticks between `min_temp` and `max_temp` | **Yes** for power |
| `person` (Pro) | `Home` / `Away` or the name of a zone | None | Read-only (or custom `tap_service` / `tap_target`) | None | No |

On Free, the Pro kinds still show their live state with a **Pro** badge, and **OK** does nothing.

Thermostats, media players and covers only show controls that the entity lists in `supported_features`. A player without track skipping has no track arrows, and a cover without a stop command has no Stop. If nothing is supported, the tile just shows the state.

A light has brightness arrows if Home Assistant lists `brightness` for it. A light that lists only color modes, such as `color_temp`, has them unless it reports no brightness while it’s on. Set a number for `step` to keep them.

Herald uses the entity’s Home Assistant `icon`. If the TV doesn’t have that icon, Herald uses the domain icon.

## Safety, confirmations & custom tap actions

- **Confirm with OK.** Press **OK** twice within 3.5 seconds to unlock a `lock`, open or close a `garage` or `gate` cover, switch `climate` or `water_heater` power, or arm an `alarm_control_panel`. Look for “Press OK again”. Press **Back** to cancel. Set `confirm: true` or `confirm: false` to change a tile’s confirmation rule.
- **Thermostats.** An active single target opens temperature adjustment (←→) on **OK**. Power toggles apply when off, with dual targets or with `step: false`. Herald restores the last HVAC mode with `climate.set_hvac_mode` so a thermostat that defaults to heat with `climate.turn_on` can resume cooling.
- **Thermostat modes.** The tile shows each mode as you browse. Herald only sends the one you stop on, about a second after your last press, so passing **Off** or **Heat** doesn’t start or stop the equipment. With `confirm: true` the arrows leave out **Off** and wait until the thermostat is on. `step: false` removes them.
- **Garage doors and gates.** The arrows never move them, and a press only does what the tile said when you pressed it. While the door moves, one press on **OK** stops it. With `confirm: false` they work like any other cover, arrows included.
- **PINs.** A lock with `code_format` shows **Code needed** and has no unlock button. The TV can’t disarm alarm panels. It offers arming only with an explicit `code_arm_required: false`.
- **Custom actions.** For any entity, including read-only tiles, set `tap_service`, optional `tap_data`, `tap_target` and `tap_label` to run a service or toggle another entity with **OK**. Custom taps on locks and alarm panels require confirmation by default unless you set `confirm: false`. **Edit a tile** sets the common ones without YAML.
- **Herald actions.** **OK** can also run a Herald action on this TV: open a TV app (Pro), start a camera tour (Pro), set the viewing mode (Pro, except Normal), [move the open camera to another TV](CAMERAS.md#move-a-camera-to-another-tv) (Pro, integration `0.15.0+`) or focus the camera monitor. Choosing Normal this way doesn’t end Guest. Choose one in **Edit a tile → What OK does → Herald action**. It is saved as `tap_service: herald.<service>` with this TV’s `device_id` in `tap_data`. On Free a tile whose action needs Pro shows a **Pro** badge and **OK** does nothing.
- **Remote keys.** A learned remote key can press a tile without opening the HUD (Pro). Set it under **Configure → TV settings → Remote keys**. A tile that asks for a second **OK**, or whose **OK** adjusts a temperature, doesn’t run from a key. [Remote keys](HOME_ASSISTANT.md#events)
- **Remote buttons (ADB).** Buttons that Herald monitors over ADB can press a tile, run a Home Assistant action or a Herald action on Press and Hold (Pro). Set them under **Configure → TV settings → Remote buttons (ADB) → Button actions**. [Remote buttons](HOME_ASSISTANT.md#events)
- **Failed actions.** Herald waits for Home Assistant to accept the service call. If it fails, Herald logs the error and leaves the HUD open.

## Custom labels & per-entity YAML overrides

### Quick label editor

Open **Configure → Quick Controls labels** or select **Customize entity labels next** when saving controls. Leave a field blank to use the Home Assistant name.

### Edit a tile

**Configure → Edit a tile** changes one tile with a form, on Free and Pro. Pick a tile, then set any of:

- **Name**, **Icon**, and for tiles that turn on and off **Icon when on**, **Icon when off** and **Color when on**
- **Color**, **Tile size** and **Icon animation**
- **Picture** and, on sensors, **Graph**. See [Pictures and graphs](#pictures-and-graphs-pro).
- **Ask for a second OK** (default for this kind of tile, always or never), except on read-only tiles
- **Arrow step** on tiles with arrows: lights, fans, covers, valves, thermostats, humidifiers, water heaters, numbers and media players. `0` turns the arrows off.
- **What OK does**: what the tile does, a Home Assistant action (a script, scene or automation, a light, switch, fan or toggle helper, or a button), or a Herald action. A custom action from YAML shows as **Keep the custom action from YAML** and stays until you choose something else.
- **OK label**, the text the TV shows for **OK**

Leave a field blank to use the default. To clear a saved color, choose **Use the default color**. The form writes the same keys as `quick_controls_overrides` below and keeps every key it doesn’t show, such as `style`, `look` or `crop`. If a saved panel changes while the form is open, saving shows an error instead of overwriting it.

### Pictures and graphs (Pro)

A tile can show a picture, and a sensor tile can show how its value changed. Set both in **Configure → Edit a tile**.

**Picture**

| Choice | What the tile shows |
|---|---|
| **Media artwork**, **This camera** or **Entity picture** | The picture Home Assistant has for this entity, such as an album cover or a person’s photo |
| **Camera snapshot** | A still from a camera you choose next, for example the driveway on the garage door tile |
| **Image from a URL** | An `http` or `https` address that Home Assistant can open, without a user name or password in it. Redirects are not followed. |

- **Where the picture goes.** **In place of the icon**, or as the **Tile background** behind the name and state.
- **Picture shape.** **Circle**, **Rounded** or **Square** for a picture in place of the icon. **Automatic** uses a circle for people and rounded corners for everything else.
- **Updates.** Pictures load when the HUD opens and every minute while it stays open. Artwork also changes with the track. An image from a URL loads at most every 15 minutes.

**Graph**

Choose **1 hour**, **6 hours**, **24 hours** or **7 days** on a sensor tile. The line runs behind the value and replaces the slider. It has no scale: the lowest value in the period is at the bottom and the highest at the top.

The sensor needs a number as its state, and Home Assistant needs its [Recorder](https://www.home-assistant.io/integrations/recorder/). For 24 hours and 7 days, Herald uses long-term statistics if the sensor has them.

**Where they show**

- Tile backgrounds and graphs need a `square`, `tile` or `quick_control` tile. A compact Quick Controls card becomes medium to make room, unless you chose its size.
- Icons, chips, compact badges and sculpted Looks show the picture in place of the icon and no graph.
- On Free, the tile works as before and shows a **Pro** badge. If a picture can’t load, the tile shows its icon.

To see both before you upgrade, choose **Individual tiles** in [Design Studio](https://herald.tbrkr.co/editor). It uses a sample picture and graph.

In YAML, the same settings are the `picture` and `graph` keys:

```yaml
media_player.living_room:
  picture: {source: entity, fit: background}
cover.garage_door:
  picture: {source: camera, camera: camera.driveway, shape: rounded}
sensor.outdoor_temperature:
  graph: 24h
```

### Advanced per-entity overrides (`quick_controls_overrides`)

Enter a YAML map keyed by `entity_id`. Home Assistant flags unknown keys so you can fix typos.

| Key | Type | Effect |
|---|---|---|
| `name` | string (≤ 26 chars) | Custom tile label |
| `icon` | `mdi:...`, `emoji:...`, or built-in | Custom icon (both states) |
| `icon_on`, `icon_off` | `mdi:...`, `emoji:...`, or built-in | Separate icons for ON vs OFF states |
| `icon_animation` | `none`, `spin`, `pulse` | Override automatic icon animation |
| `tile_size` | `auto`, `compact`, `medium`, `tall` | Card height hint in Quick Controls two-column grids |
| `on_color` | preset (`sky`, `amber`, `lavender`, `coral`, `mint`), `#RRGGBB` or `#AARRGGBB` | Per-tile Quick Controls ON-state fill color |
| `show_room_temp` | boolean (default `true`) | Show or hide the room temperature on a thermostat tile |
| `color` | `#RRGGBB` or `#AARRGGBB` | Custom accent/icon color |
| `picture` | YAML map | [A picture on the tile](#pictures-and-graphs-pro) (Pro). `source` is `entity`, `camera` (with `camera`) or `url` (with `url`). `fit` is `icon` or `background`, `shape` is `circle`, `rounded` or `square`. |
| `graph` | `1h`, `6h`, `24h`, `7d` | [A small graph](#pictures-and-graphs-pro) on a `sensor` tile (Pro) |
| `look` | look ID | Per-tile Herald Look override |
| `variant` | `quick_control`, `square`, `tile`, `icon`, `chip`, `compact` | Per-tile presentation override |
| `step` | number (`0.1–50`), `false`, or `"source"` | Custom step size, disable stepping (including thermostat modes), or step `media_player` input sources |
| `meter_style` | `bar`, `ticks`, `segmented` | Slider style on the tile and in the focus tooltip |
| `meter_color` | `#RRGGBB` or `#AARRGGBB` | Custom slider color |
| `confirm` | boolean | Force or disable double-press confirmation. `true` also removes the arrows from a cover and **Off** from a thermostat’s mode arrows. |
| `confirm_label` | string (≤ 40 chars) | Custom confirmation tooltip prompt |
| `muted` | boolean (default `true`) | Initial audio mute state when tapping a `camera` tile |
| `expanded` | boolean (default `false`) | Open a tapped `camera` tile fullscreen immediately |
| `camera_look` | look ID (default `viewport`) | Look of the camera a `camera` tile opens. `look` styles the tile. A Look the TV doesn’t have, or a Pro Look on Free, falls back to `viewport`. |
| `camera_close_after` | whole seconds (`60`–`86400`), or `0` | Close the camera after this long. `0`: no time limit. |
| `preview_camera` | `camera.<id>` | Snapshot camera shown while a tapped `camera` stream connects |
| `crop` | YAML map | [Frame a camera](CAMERAS.md#frame-a-camera) in the corner. Use whole percentages for `x` and `y` (0–100) and `zoom` (100–300). Expand to see the full picture. |
| `tap_service` | `domain.service` | Custom Home Assistant service to call on tap |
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
  expanded: false
  camera_look: glass
  camera_close_after: 300
  preview_camera: camera.front_door_snapshot
  crop:
    x: 50
    y: 30
    zoom: 140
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

## Appearances & layouts

### Quick Controls drawer (vertical or horizontal)

Select **Quick Controls cards** (`quick_control`) for filled cards with high-contrast text, focus rings, animated icons and immediate feedback when you toggle a control.

- A side grid (`bottom_right`, `bottom_left`, `top_right` or `top_left`) staggers cards in two columns. To line up the cards next to each other instead, set **Panel and dock → Grid rows** to **Even rows**. Tall climate cards show room temperature. Media players and covers with a slider are tall too, so the title or state fits above it. Dimmers, fans, numbers and other covers and players use medium cards. Toggles, cameras and locks use compact cards.
- A horizontal row (`bottom` or `top`) uses equal-sized cards below the optional title and clock.

![Quick Controls horizontal bottom drawer (Herald Pro) with Quick Controls title, live clock, and six uniform rounded cards](images/quick-controls-bottom.webp)

### Control Center tiles, square grids & icon docks

Change **Control appearance** anytime. Your entities and custom labels stay in place.

![Control Center 2-up square tile grid in a dark panel dock at bottom right (grid and panel dock require Herald Pro)](images/quick-controls-square.webp)

![Control tile vertical sidebar in a panel dock at bottom left with icon badges, status lines, and toggle or level indicators (panel dock requires Herald Pro; vertical column with scrim or floating dock is Free)](images/quick-controls-sidebar.webp)

| Appearance | Best for | Visual summary |
|---|---|---|
| `quick_control` | Filled cards (Pro) | On uses `#87D1EB` or a preset or custom color. Off uses `#3A4246`. Cards show the state below the name, or at the right on compact cards. They have a white focus ring, staggered heights, `spin` or `pulse` icons and corner badges. |
| `square` | Square tiles (default) | Translucent tiles with an icon, two text lines, a toggle, level or lock indicator and a progress bar |
| `tile` | Vertical sidebar | Wide tiles with an icon, two status lines and a toggle, arrow, level or lock indicator |
| `icon` | Floating dock | Square or circular buttons. Circles show levels as a ring. |
| `chip` | Status row | Pill or rounded chips with live values such as `Lamps 75%` or `Patio 72°F` |
| `compact` | Small status bar | Smaller text and less padding |

### Panel & styling options

These settings apply to Quick Controls separately from your other status chips.

| Option | Values | Default |
|---|---|---|
| **Look** | Match TV status chips, pick one of [84 built-in Looks](STYLES.md#named-looks) or use a custom Look. It sets the dock background, border, title, tiles, focus ring, corners, font and tooltips. With Pro, try `quick-controls` for slate and ice blue or one of the 40 sculpted Looks. | Match TV status chips |
| **HUD position** | `bottom_right`, `bottom`, `bottom_left`, `top_right`, `top`, `top_left` | `bottom_right` |
| **Bar layout** | Choose `look` for a sculpted layout, `radial` for a dial or `paged` for four controls per page. These require Pro and work best with `appearance: quick_control`. Other choices include `row`, `column`, `auto` and `grid` (Pro). A grid has two columns on the sides or two rows at the top and bottom. | `row` (Free) or `grid` (Pro) |
| **Dock backdrop** | `scrim` (dark backdrop), `none` (floating) or `panel` (rounded panel, Pro) | `scrim` (Free) or `panel` (Pro) |
| **Panel title** (Pro) | One line, up to 40 characters. Leave blank to hide it. | Blank |
| **Show clock in panel header** (Pro) | Show the clock opposite the title using the TV’s `clock_format`. | Off |
| **Color when on** | `auto` follows the Look and keeps climate and RGB light colors. Choose `sky` (`#87D1EB`), `amber` (`#FFB74D`), `lavender` (`#C2C3EB`), `coral` (`#FFB4AB`), `mint` (`#81C784`), `#RRGGBB` or `#AARRGGBB`. | `auto` |
| **Panel background color** (Pro) | Use `#RRGGBB` or `#AARRGGBB`. Alpha sets panel opacity. Leave blank to use the Look. | Auto |
| **Panel background opacity** (Pro) | Auto uses 95% for cards, 89% for panels and 65% for a scrim. Choose 0–100% in steps of 5. | Auto |
| **Open and close animation** | `auto` (slide for Quick Controls panels), `slide` (Pro), `fade` or `none` | `auto` |
| **Grid rows** | For a two-column grid of Quick Controls cards. **Staggered columns** packs each column by card height. **Even rows** gives cards next to each other the same height. | Staggered columns |

## Auto-close timers

- **HUD idle timer for this TV (Pro)** (`quick_controls_auto_close`) sets `display.hud_idle_timeout` for the whole TV (0–600 seconds). Any remote key resets the timer. It pauses while the remote is on a camera or a camera fills the screen, and then starts over. A camera in the corner doesn’t hold the HUD open. Choose **Keep TV setting** if you manage the timer with `herald.set_display`.
- **Close HUD after a tap** (`quick_controls_auto_close_domains`) closes the HUD after a successful action in a selected domain, such as `camera`, `scene` or `script`.

## Saved panels

[Try two controls](https://herald.tbrkr.co/recipes#controls) in the local browser preview with sample lights. Setting up the current panel by hand is Free and uses no Studio import. Saved panels are managed in Home Assistant (`0.11.0`, with a TV running `0.11.0`, Samsung `0.4.0` or LG `0.2.0`). To keep different controls for a movie and for everyday use, choose a TV with Pro.

1. Under that TV’s **Configure → Quick Controls**, set up your everyday controls first. On update they stay together as the current panel.
2. Open **Configure → Saved panels → Save current panel as**. Name the copy **Movie**. Saving the copy makes it active. Edit the lights, labels and display under **Quick Controls**. Use **Choose active panel** to switch back. Keep the panel ID for automations.
3. Use **Link viewing modes** to choose Movie for Cinema. You can also pick another panel in the TV HUD or on a Manager phone. A manual selection lasts until the viewing mode changes. You can duplicate, rename or delete panels. Switch away from one before deleting it and keep at least one.
4. To switch from an automation, use the exact ID on an explicitly selected TV. Replace both sample IDs below. The action requires TV Pro.

```yaml
action: herald.select_quick_controls_panel
data:
  entity_id: notify.living_room_tv
  panel_id: movie
```

On a [Manager phone](COMPANION.md#switch-modes-panels-and-camera-tours), choose **Movie** to change just the panel. Choose **Cinema** to change the mode and let Home Assistant apply its link. Both choices work in the app with TV Pro. Saving either one for an action widget requires Herald Complete.

Home Assistant keeps the entity bindings and sends the TV the panel names, IDs and current controls. Only the linked Home Assistant can publish to that TV. A TV or phone request waits up to ten seconds for confirmation. If Home Assistant is offline, the previous panel stays active. Reconnect, check the current panel and try again. A missing entity shows **Unavailable**. Releasing a held button after a switch can’t adjust a different device.

When Pro ends, the saved panels stay in Home Assistant. The TV limits the active panel to its Free allowance. Restore access, review the panels and choose one to use. For a change to the current panel’s appearance, use [set_quick_controls](#change-the-panel-from-an-automation).

## Design a layout in your browser

1. Open [Design Studio](https://herald.tbrkr.co/editor) on a phone or computer. Choose **Notification Looks** or **Quick Controls**.
2. Pick an example, name it and drag the preview into position. Use **Next** or the section menu to change spacing, colors, type, focus and buttons.
3. Try the camera, image and tooltip samples. For Quick Controls, reorder tiles with the handles or arrows. Choose **Individual tiles** to edit just one.

Studio uses sample data. Controls without a named Look use Glass as their starting point. Your TV’s Look, fonts, video, motion, clipping and live states may differ.

When private review is on, Studio can save your design and control labels in [private examples](PRIVACY.md#private-studio-examples) for up to 30 days. Choose **Keep local** before editing to stop new examples from this browser. Listing a theme publicly is a separate choice in Home Assistant.

**Gradients.** Open **Colors & frame → Surface** to try a [gradient, sweep or radial fill](STYLES.md#gradient-stops). Set the three stops for the bar or override a control under **Individual tiles**. **Use bar stops** follows later bar edits. **Reset stops** restores the automatic preset for that tile.

Choose **Resting** to see the fill. Compare **All on**, **All off** and **Mixed with focus**. These states only affect the preview. Chips use state colors when on or focused. Filled Quick Controls cards always use a solid state color. For a resting gradient, choose **Chip**, **Compact**, **Icon**, **Square** or **Tile**.

The panel has its own solid color and opacity. Choose **Icon** for a circle. A chip with text uses a pill so its label fits.

**Fonts.** Choose **Browse Google Fonts** or **Type & icon** to compare [128 popular Google Fonts](https://herald.tbrkr.co/editor?mode=fonts) for free. Search by name, filter by style or type a sample phrase. Comfortaa is also available by name and under Display. Pick a sample to preview it. Choose **TV defaults** for built-in families or **Tooltip** for a separate tooltip font.

You can enter `system:family` or `google:Family` in **Font**. A suffix such as `google:Inter:700` overrides the weight control. Select the sample again to clear the override.

Studio hosts Latin samples. It may substitute fonts for unlisted families, missing characters or unsupported weights. Your TV may download the font separately.

**Chip text.** In **Type & icon → Individual typography**, choose **Chips**. Set a separate family, weight or size for the panel’s chip text. A per-entity style can override it, for example `style: {chip_font: mono, chip_font_weight: medium, chip_text_scale: 110}`. The dock title, clock and focus tooltip stay separate. Try it free in Studio. Applying [individual typography](STYLES.md#individual-typography) needs Pro. On Free or an older TV, Quick Controls keeps the saved choices and sends the shared settings.

**Preview size.** Switch between **TV scale** for placement and **Close-up** for detail. Studio scales a 1080p layout to fit your screen. A TV’s preferred font, category and live state can affect the result.

**HA YAML.** [Build an action](CAMERAS.md#generate-the-yaml) for a card, monitor or status chip. Preview buttons and copy the show action, event automation and clear action. This does not use a saved design import.

### Choose a starting point

Browse the [theme gallery](https://herald.tbrkr.co/themes) or enter a code such as `HT-XXXX-XXXX`. Select a Look and choose **Full TV** to check placement or **Close-up** for detail. The first page of **Featured** shows Aperture, Aurora Glass, Index, Porcelain, Stereo and Satsuma. Whisper opens the next page. **Edit a copy** opens your own draft.

### Try a sculpted panel

Open a picture to edit the four sample controls in Studio. These screenshots use **Mixed with focus** at close range. Tap a control to move focus. Switch to **TV scale** to see how much of the picture the panel will cover.

| Index · file tabs | Aperture · dial | Stereo · level meter |
|---|---|---|
| [![Index panel](images/looks/controls-index.webp)](https://herald.tbrkr.co/editor?ref=ha_docs#controls.index) | [![Aperture panel](images/looks/controls-aperture.webp)](https://herald.tbrkr.co/editor?ref=ha_docs#controls.aperture) | [![Stereo panel](images/looks/controls-stereo.webp)](https://herald.tbrkr.co/editor?ref=ha_docs#controls.stereo) |
| **Louver · overlapping slats** | **Whisper · side rail** | **Departures · split flaps** |
| [![Louver panel](images/looks/controls-louver.webp)](https://herald.tbrkr.co/editor?ref=ha_docs#controls.louver) | [![Whisper panel](images/looks/controls-whisper.webp)](https://herald.tbrkr.co/editor?ref=ha_docs#controls.whisper) | [![Departures panel](images/looks/controls-departures.webp)](https://herald.tbrkr.co/editor?ref=ha_docs#controls.departures) |

In **Quick Controls → Start**, choose a sculpted Look to try it with your own labels. On a new panel Studio selects **Look layout**, **Quick Controls cards** and a **Panel** backdrop. The design code includes those settings. A saved layout or tile appearance takes priority. Choose **Use … layout** under the preview to switch to the recommended arrangement. For a tile with its own variant, choose **Individual tiles → Variant → Inherit**. **Undo** restores the previous design.

**Notification Looks** includes 10 Free and 74 Pro Looks. The [40 sculpted Looks](STYLES.md#sculpted-looks) have custom layouts, focus states and icons. The [light and glass effects](STYLES.md#background-light) appear on notification cards. On new panels Studio pairs the darker palettes with a vertical list and the lighter ones with a row of square tiles. Your own layout takes priority. Use **See card effect** for the full notification.

Use **Colors & frame** to change the group palette or mix a custom accent. This updates the background, text, focus, tooltips and state colors. Your per-tile overrides still win. Choose **Still** under **Motif motion** to pause decorative movement. [Glass edge](STYLES.md#glass-edge) and animated backgrounds are for cards.

In **Colors & frame**, set a [pattern or edge stripe](STYLES.md#patterns-and-stripes) for the whole set. Under **Individual tiles**, select one control and change its pattern or stripe. Choose **Inherit** to match the other tiles. A named TV Look can style the dock too.

Choose [Draw or import a pattern](STYLES.md#draw-or-import-a-pattern) for the bar or a single control. A small symbol such as a paw print works well. Use **Pattern layout → Single** to show the symbol once or **Repeat** to fill the tile. Set X and Y to 50 for the center. Drag the pin to move the pattern and change **Pattern size** to scale it. Under **Individual tiles**, **Use bar position** restores the bar’s position and size. **Inherit** on Pattern restores the bar’s pattern and clears tile-specific adjustments. Custom patterns require Pro. When you replace the design, Home Assistant clears previous custom artwork on the controls you selected. Other local settings such as what happens when you press a button are preserved.

**Compare with Free** previews your current design and its Free version. Choose **Keep editing** to return without changing your draft.

Choose **New Free**, **Original Free** or **Pro** to match the TV you’re setting up. The preview starts at New Free. Studio never reads or changes your license. **Use Free settings** removes paid effects and keeps the first 2 controls for New Free or 3 for Original Free. Review the proposed list and use **Undo** to restore the draft.

To practice on a Free TV, open **Herald Pro → Try a sample room**. Press **OK** to try the sample lamp, fan, motion camera or scene. **Back** discards the sample.

### Free import and custom Look policy

**Storage** counts distinct custom Looks on this TV. A new Free TV stores 3. Original Free and Pro store 32. Replacing an eligible ID uses its existing slot. Deleting frees one slot. The 10 Free built-in Looks use none. Extra saved designs remain after paid access ends. You can export or delete them.

**Importing** uses a separate allowance. A free slot doesn’t tell you whether you still have an import. Previews, YAML copies, failed saves and choosing a built-in Look on the TV never use an import. Pro allows unlimited imports within the TV’s storage limit.

| Path | Where | Free allowance | After the allowance |
|---|---|---|---|
| **On-TV editor** | **Looks → More options → New Look** on Android TV and Fire TV, **Look Gallery → Edit** on Samsung, or **Gallery → Edit (Red)** on LG | Copy an included Free Look and edit basic colors, placement and shared text settings. Saving locally uses a slot and no import. | Replace an eligible Look, delete one or use Pro for more storage and effects. |
| **Direct API on Samsung and LG** | `PUT /v1/looks/<id>` or the `looks` list in `PUT /v1/settings` | 1 import per TV and 24 hours to adjust the same ID. Identical retries are free. | Another import or a later change requires Pro. Deletion keeps the receipt. |
| **Home Assistant Studio import** | **Configure → Design Studio → Import a design** | 1 import per Home Assistant installation, shared across TVs, for a Free Look or a Quick Controls panel. 24 hours of edits to the same design on the same TV. Identical retries are free. | **Free import already used**. Studio imports need Pro on the selected TV. |
| **Companion phone import** | **TVs → Import a Look** on a Household phone, approved with the TV remote | 1 import per TV, separate from Home Assistant. 24 hours to adjust the same named Look. | The TV answers `requires_pro`. Deleting the Look doesn’t reset the allowance. |

On Samsung Tizen, the phone import and the `/v1/looks` import share one free import receipt. On LG webOS they are counted separately. [API details](API.md#looks) · [Phone imports](COMPANION.md#send-a-studio-look-to-a-tv)

### Apply to one TV

Each Home Assistant installation includes **one free import** across all TVs, for a Free Look or a Quick Controls panel. With Pro on the selected TV, imports are unlimited.

- For 24 hours after the first save, you can edit that design on the same TV under the same name and type. Later changes need Pro. Saving the identical design again stays free.
- Only a successful save counts. Previews, YAML copies and choosing an included Look on the TV don’t.

If you see **Free import already used**, choose **Enter another code** to adjust the same design, or **Herald Pro** to enter your key. If you activated Pro on the TV, choose **Check this TV again**.

Keep the TV online. Home Assistant checks it over the paired connection when you confirm. The TV enforces Look, effect and control limits.

1. In Studio, choose **Apply or share → Copy design code**. In the gallery, choose **Copy theme code**. To move a draft to your phone first, scan the QR code and copy the design code there. Scanning doesn’t change the TV or require a camera on it.
2. In Home Assistant, open **Settings → Devices & services → Herald**. Choose the TV and **Configure → Design Studio → Import a design**. If the option is missing, update both the integration and TV app to matching versions that support imports.
3. Paste the code and choose **Review design**. Reporting the result to Herald is optional and off for every attempt. Choose a different local entity for each numbered slot. Check **I checked the TV and design**, then select **Apply to this TV**.

**For a Look**, note the ID shown at review. Reusing the design name replaces that website Look. Choose it under **Looks** on the TV. For a card, chip, monitor or the default chip Look in Home Assistant, use its ID or exact name. Use the ID if the name appears twice.

**For Quick Controls**, the design replaces that TV’s panel and updates the selected labels. Open the HUD to see it. Existing actions, confirmations and other overrides you didn’t edit remain. Check them before using the controls, since they can take priority over panel defaults.

Save the code or link before leaving. Reopen it under **Apply or share → Open a theme or design code → Open in Studio**. To restore a panel, reapply your previous design or edit **Configure → Quick Controls** in Home Assistant. Switch to your previous Look before deleting a new one.

Studio creates previews and QR links in your browser. Anyone with the link can read the design and labels in the URL fragment. Use generic labels and leave out addresses, credentials and personal details. A design can’t supply actions, credentials or a TV address. Home Assistant connects your entities and sends the changes to the paired TV. The TV may download [Google Fonts](STYLES.md).

### Share a theme with Pro

1. Use generic names and labels. In Studio, choose **Apply or share → Copy design code**.
2. In Home Assistant, select a Pro TV under **Herald**. Choose **Configure → Design Studio → Share a design**. Paste the full code and choose **Review theme** to see what others will receive.
3. Leave **List this theme in the public gallery** off to keep the copy unlisted. Anyone with the code or link can open it. Confirm, select **Share theme** and save your short code. Later edits stay in your draft.
4. To withdraw the theme, use **Configure → Design Studio → Remove a theme** with the same household license. Enter the code, confirm and select **Remove theme**. Copies others saved still work.

Sharing leaves your TV and import allowance unchanged. Sharing and removal require an online connection to Herald, a check of the selected TV and a signed household license synced to Home Assistant. If the TV has Pro but the license is missing, check **Configure → Herald Pro**. The shared design contains no license, TV address, entity IDs or actions.

Short codes need an online lookup. Full design codes work locally. Gallery counts include repeat previews, successful code or link copies and visits to Studio. They can’t identify individual users or confirm installations. [Privacy policy](PRIVACY.md)

## Limits & behavior notes

- New Free supports **2 Quick Controls and 3 status chips** per TV. Original Free keeps **3 and 12**. Pro allows **10 and 12**. A custom interactive chip outside Quick Controls still counts toward both the control limit and status space. Replacing a chip by ID uses the same slot. Changing the number visible per bar doesn’t add capacity.
- **Visible chips per bar** (`chip_max_visible`) applies across the TV. It accepts 1–10 and defaults to 5. If you choose more than 5 controls, Herald raises the limit once to match. It keeps later changes you make on the TV.
- Panel titles fit up to **40 characters** on one line.
- Removing a TV entry clears its `qc_*` chips. A full sync removes any leftover `qc_*` chips.

## Change the panel from an automation

With Pro, `herald.set_quick_controls` changes how a TV’s **current active panel** looks (to switch between saved panels, use [`herald.select_quick_controls_panel`](#saved-panels)). It saves the same settings as **Configure → Quick Controls** for the active panel only, so the options screen shows what your automation chose. Only the fields you send change. Your entities, labels and per-entity overrides stay as they are, and the TV shows the new panel before the action finishes.

| Field | Values |
|---|---|
| `appearance` | `quick_control`, `square`, `tile`, `icon`, `chip`, `compact` |
| `position` | `top_left`, `top`, `top_right`, `bottom_left`, `bottom`, `bottom_right` |
| `layout` | `auto`, `row`, `column`, `grid`, `look`, `radial`, `paged` |
| `dock` | `none`, `scrim`, `panel` |
| `look` | A Look ID or exact name. Use `inherit` to match the TV’s status chips. |
| `title` | Up to 40 characters on one line. An empty value hides the title. |
| `show_clock` | `true` or `false` |
| `on_color` | `auto`, `sky`, `amber`, `lavender`, `coral`, `mint`, `#RRGGBB` or `#AARRGGBB` |
| `dock_color` | `auto`, `#RRGGBB` or `#AARRGGBB` |
| `dock_opacity` | `auto` or 0–100. Herald rounds to the nearest 5. |
| `transition` | `auto`, `slide`, `fade`, `none` |
| `grid_rows` | `staggered` (default) or `even`. Sets the rows of a two-column grid with only `quick_control` cards. |

Choose the TV with `device_id` or `entity_id`. Leave both out to change every paired TV. A TV without Pro, or one that hasn’t reported its Pro status yet, answers with status 402 and keeps its panel. When a TV can’t take the new panel, for example because it went offline, the reply has `ok: false` and status 503. Home Assistant keeps the new settings and sends them again when the TV is back. Repeating the same call sends them again at once, and it answers 503 until the TV has the panel.

This script switches to a small icon dock for a movie and back to cards afterwards:

```yaml
movie_panel:
  alias: Movie panel
  fields:
    movie:
      selector:
        boolean: {}
  sequence:
    - if: "{{ movie }}"
      then:
        - action: herald.set_quick_controls
          data:
            entity_id: notify.living_room_tv
            appearance: icon
            position: bottom
            layout: row
            dock: none
      else:
        - action: herald.set_quick_controls
          data:
            entity_id: notify.living_room_tv
            appearance: quick_control
            position: bottom_right
            layout: grid
            dock: panel
            title: Living Room
```

To change one chip bar without saving it in the integration, use `herald.set_display` as shown below. The integration applies its own saved settings again the next time it syncs the panel.

## Direct API / automation recipe

Control a panel from Home Assistant with `herald.set_display` and `herald.set_chip`. For scripts, use `PUT /v1/settings` and `PUT /v1/chips/<id>`.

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

## Requirements

- Keep the TV app and Home Assistant integration on the same current release. Quick Controls requires `style_v3`. For older TVs, Home Assistant logs a warning and shows an update note in **Configure → Quick Controls**. It skips unsupported chip fields.
- [Saved panels](#saved-panels) require `panels_v1` (`0.11.0`, Samsung Tizen `0.4.0` or LG webOS `0.2.0`) and Home Assistant integration `0.11.0`.
- `camera_look`, `camera_close_after`, **Go to** on an open camera and thermostat tiles that rest while idle need the TV app and integration `0.11.8` (Samsung Tizen `0.4.3`, LG webOS `0.2.8`).
- Pictures, graphs and **Even rows** need TV app `0.13.0` or later (Samsung `0.6.0`, LG `0.4.0`). Update the TV app if **Edit a tile** has them but the TV shows the normal tile.
- Colors with alpha (`#AARRGGBB`) need TV app 0.7.4 or later. Older TVs receive the color without alpha.

## Troubleshooting

| Symptom | What to check |
|---|---|
| No controls in the HUD | Update the TV app and integration to matching versions with `style_v3`. Try **Hold Back** or `herald.set_hud`. |
| A dimmed tile won’t take focus | Check for `unavailable` or `unknown`. Sensors, PIN-protected locks and alarm panels can be read-only. |
| A lock or garage door doesn’t respond | Press **OK** again within 3.5 seconds while the confirmation appears. |
| No mode or track arrows | Hold **OK** on the tile. They need Pro, a TV app that reports `chip_alt_v1` and an entity with two or more modes or track skipping. |
| Only a few controls appear | Check **Display → Visible chips per bar** (`chip_max_visible`). On older versions, look for a 12-chip limit warning in the Home Assistant logs. |
| A design import says Herald Pro is required | Check the [Free import and custom Look policy](#free-import-and-custom-look-policy). Check the import receipt and edit window separately from the TV’s saved Look count. |
| A title or color stayed on the TV | Open **Configure → Quick Controls**, clear the field or choose **Auto** for opacity, then select **Save controls**. Herald checks the live settings and clears removed fields even after a restart. |
