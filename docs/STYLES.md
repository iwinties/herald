# Card styles and display policy

Open **Looks** on the TV. Press **OK** on a thumbnail to preview it or hold **OK** to assign it to a category. Choose **More options → New Look** to make your own. On Samsung (**Look Gallery → Edit**) and LG (**Gallery → Edit (Red)**), copy and edit a Free Look locally or scan the **Design Studio** QR card for the web editor ([Free import policy](QUICK_CONTROLS.md#free-import-and-custom-look-policy)). [Watch the demo](../README.md#highlight-reel)

A new Free TV stores 3 custom Looks and an [Original Free](MIGRATION.md#keep-your-original-free-limits) or Pro TV stores 32. Built-ins use no slots. Local copies with Free settings use no import. Importing a design has a separate allowance and a fixed 24-hour adjustment window.

On Android TV, use the arrow keys in a full-screen Look preview to move focus between sample chips or Quick Controls. The preview uses local sample values and never sends a command. Press **Back** to close it. In a locked Pro preview, **OK** opens the Pro options.

## Clock and tint

In **Display**, give the clock and chips the same position to group them. `style.backdrop_opacity` dims the program during one alert; `display.tint_opacity` sets a persistent tint. [Clock and chip example](../examples/home-assistant.md#put-a-clock-beside-a-status-chip)

| Clock and chip visibility | When it appears |
|---|---|
| Always (default) | While the receiver screen is on |
| With cards | While a card or corner monitor shows, or the HUD is open |
| On demand | When you open the HUD |

**Show clock** takes a size (small to huge), weight (thin to black) and font: built-in (sans, condensed, serif, mono, light, thin), `system:<family>` or `google:<Family>` (optionally `google:Rubik:500`), downloaded once and shown in sans until then. [Font values](API.md#get-v1fonts) · [Privacy](PRIVACY.md)

- `clock_pill` adds a pill that follows `display.chip_look`. `clock_date` is `none`, `short` or `full`; `clock_seconds` shows seconds.
- `hud_close_visibility` controls the **Back · Close HUD** hint (`always`, `briefly` or `never`).
- `hud_on_card` sets what an interactive card does to the HUD: `pause` (default) hides and restores it, `keep` shows both, `close` dismisses it.

Full-screen video hides the clock and chips; closing the HUD restores your choices. Chips still expire on schedule.

## Choose an offline icon

Use a Material Design Icons name such as `mdi:doorbell` for a card or chip, or `"image":{"icon":"mdi:garage-open"}` for larger artwork. The bundled 7.4.47 set works offline. [Browse icons](https://pictogrammers.com/library/mdi/)

## How styles combine

Herald applies the category’s Look and customizations, then the card’s Look and style. Each layer changes only the fields it supplies, and a top-level `icon` beats the style icon. For example, `look: glass` with `style: {placement: bottom_left}` puts a Glass card at the lower left. Background opacity changes the card surface, not camera brightness.

## Named Looks

[Try the interactive preview](https://herald.tbrkr.co/#looks) with the same lamps on a card, a chip and a Quick Controls panel. All **74 Looks** are free to preview and edit. **10 are Free** on TV. **Herald Pro** ($5.99 once) adds the other **64**.

### Featured

1. **Aperture** opens with Lamps at 70%. Move right to Shades and watch the iris follow focus.
2. **Aurora Glass** shows a notification. Choose **Daylight** or **Night** and move focus between **Dim** and **Turn off**.
3. **Index** pulls the selected tab forward. Choose **Try plum**, then **Restore blue**.
4. **Porcelain** shows the lamp and its level on a ceramic chip.
5. **Stereo** moves the needle when you choose **Dim to 15%**.
6. **Satsuma** pairs an orange title band with two actions on cream.
7. **Whisper** opens the selected control beside a narrow strip of icons. Switch the dock between left and right.

Choose **Full TV** to check placement, then **Close-up** for details. The preview controls only change the sample. Compare the Free Glass, Cinema PiP and Paper Note Looks on the same screen. For a quieter example, [try Odeon or recolor Index](EXAMPLES.md#recolor-a-sculpted-look-or-use-radial-quick-controls).

In the [theme gallery](https://herald.tbrkr.co/themes.html), **Featured** is a curated order. **Most viewed** and **Most copied** use separate activity counts. On TV, open **Preview Pro Looks** and advance with **Next Look** or OK. Back leaves the preview without applying a Look.

### Browse all 74

Select a name to edit that Look in Studio or enter its code in the [Gallery](QUICK_CONTROLS.md#choose-a-starting-point). The images below are Studio previews. Choose **Compare with Free** to check the version you can import. **Start → Change colors** offers named palettes and a custom color. **Undo** restores the previous design. [Check bright and dark scenes](#glass-edge).

If Pro ends, the TV retains saved Looks and references. Pro-only styles and IDs beyond your Free allowance fall back to Classic. The eligible custom Looks still use their Free settings. You can export or delete the others. Review the originals when you restore access.

#### Everyday · Free

Selecting a built-in Free Look on the TV uses no import. The Studio copy of a Free Look can omit effects such as blur that require Pro on a custom design.

| Look | Studio preview | Theme code |
|---|---|---|
| [Glass](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.glass) `glass` | [![Glass in Studio](images/looks/studio-glass.webp)](images/looks/studio-glass.webp) | `HT-BASE-GLAS` |
| [Paper Note](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.paper-note) `paper-note` | [![Paper Note in Studio](images/looks/studio-paper-note.webp)](images/looks/studio-paper-note.webp) | `HT-BASE-PAPR` |
| [Night Shift](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.night-shift) `night-shift` | [![Night Shift in Studio](images/looks/studio-night-shift.webp)](images/looks/studio-night-shift.webp) | `HT-BASE-NGHT` |
| [Classic](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.classic) `classic` | [![Classic in Studio](images/looks/studio-classic.webp)](images/looks/studio-classic.webp) | `HT-BASE-CLAS` |
| [Pill](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.pill) `pill` | [![Pill in Studio](images/looks/studio-pill.webp)](images/looks/studio-pill.webp) | `HT-BASE-PLLM` |
| [Minimal](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.minimal) `minimal` | [![Minimal in Studio](images/looks/studio-minimal.webp)](images/looks/studio-minimal.webp) | `HT-BASE-MNML` |
| [Banner](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.banner) `banner` | [![Banner in Studio](images/looks/studio-banner.webp)](images/looks/studio-banner.webp) | `HT-BASE-BNNR` |
| [On Air](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.on-air) `on-air` | [![On Air in Studio](images/looks/studio-on-air.webp)](images/looks/studio-on-air.webp) | `HT-BASE-LYVE` |
| [Cinema PiP](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.viewport) `viewport` | [![Cinema PiP in Studio](images/looks/studio-viewport.webp)](images/looks/studio-viewport.webp) | `HT-BASE-CNEP` |
| [Alert](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.alert) `alert` | [![Alert in Studio](images/looks/studio-alert.webp)](images/looks/studio-alert.webp) | `HT-BASE-ALRT` |

#### Light and glass · Pro

<a id="glass-looks"></a>
<a id="light-and-motion"></a>

Use **Move and resize light** to place the artwork. Choose **Center** to keep the size or **Fill the card** for a broad, soft glow. [Try a Levitate reminder](EXAMPLES.md#resize-a-glass-effect), [adjust the speed](#background-light) or [change the glass edge](#glass-edge).

| Look | Studio preview | Theme code | Light | Speed | Buttons |
|---|---|---|---|---|---|
| [Aurora Glass](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.aurora-glass) `aurora-glass` | [![Aurora Glass](images/looks/studio-aurora-glass.webp)](images/looks/studio-aurora-glass.webp) | `HT-PRME-AURA` | `aurora_glass`: two curtains of light and a [glass edge](#glass-edge) | Slow | `glass` |
| [Golden Hour](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.golden-hour) `golden-hour` | [![Golden Hour](images/looks/studio-golden-hour.webp)](images/looks/studio-golden-hour.webp) | `HT-PRME-GHUR` | `bokeh`: soft circles in amber light | Slow | `ticket` |
| [Glass Orchid](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.glass-orchid) `glass-orchid` | [![Glass Orchid](images/looks/studio-glass-orchid.webp)](images/looks/studio-glass-orchid.webp) | `HT-PRME-PETL` | `bloom`: eight petals open and fold | Slow | `glass` |
| [Northern Lights](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.northern-lights) `northern-lights` | [![Northern Lights](images/looks/studio-northern-lights.webp)](images/looks/studio-northern-lights.webp) | `HT-PRME-NRTH` | `aurora`: mint and violet ribbons | Slow | `glass` |
| [Levitate](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.levitate) `levitate` | [![Levitate](images/looks/studio-levitate.webp)](images/looks/studio-levitate.webp) | `HT-PRME-LEVT` | `layers`: four panes lift and settle | Slow | `glass` |
| [Ridgeline](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.ridgeline) `ridgeline` | [![Ridgeline](images/looks/studio-ridgeline.webp)](images/looks/studio-ridgeline.webp) | `HT-PRME-RDGE` | `landscape`: sun and hills at different speeds | Slow | `glass` |
| [Tidal Glass](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.tidal-glass) `tidal-glass` | [![Tidal Glass](images/looks/studio-tidal-glass.webp)](images/looks/studio-tidal-glass.webp) | `HT-PRME-TDAL` | `ripples`: rings across a pool | Normal | `glass` |
| [Marquee](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.marquee) `marquee` | [![Marquee](images/looks/studio-marquee.webp)](images/looks/studio-marquee.webp) | `HT-PRME-MRQE` | `chase`: small lights along the edge | Normal | `neon` |
| [Fluted Glass](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.fluted-glass) `fluted-glass` | [![Fluted Glass](images/looks/studio-fluted-glass.webp)](images/looks/studio-fluted-glass.webp) | `HT-PRME-FLUT` | `fluted`: a highlight bends through ribs | Slow | `glass` |
| [After Rain](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.after-rain) `after-rain` | [![After Rain](images/looks/studio-after-rain.webp)](images/looks/studio-after-rain.webp) | `HT-PRME-RAYN` | `rain`: fine drops on slate | Normal | `keycap` |
| [Liquid Pearl](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.liquid-pearl) `liquid-pearl` | [![Liquid Pearl](images/looks/studio-liquid-pearl.webp)](images/looks/studio-liquid-pearl.webp) | `HT-PRME-PRLL` | `liquid`: a droplet and its reflection stretch | Slow | `glass` |
| [Soundcheck](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.soundcheck) `soundcheck` | [![Soundcheck](images/looks/studio-soundcheck.webp)](images/looks/studio-soundcheck.webp) | `HT-PRME-BEAT` | `equalizer`: bars on a timer | Normal | `neon` |
| [Atlas](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.atlas) `atlas` | [![Atlas](images/looks/studio-atlas.webp)](images/looks/studio-atlas.webp) | `HT-PRME-ATLS` | `contours`: fine map lines | Slow | `ticket` |
| [Prism](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.prism) `prism` | [![Prism](images/looks/studio-prism.webp)](images/looks/studio-prism.webp) | `HT-PRME-PRSM` | `prism`: a reflection over angled panes | Slow | `cut` |
| [Orbit](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.orbit) `orbit` | [![Orbit](images/looks/studio-orbit.webp)](images/looks/studio-orbit.webp) | `HT-PRME-STRS` | `orbit`: three lights in a star field | Slow | `keycap` |
| [Weave](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.weave) `weave` | [![Weave](images/looks/studio-weave.webp)](images/looks/studio-weave.webp) | `HT-PRME-WEAV` | `weave`: overlapping bands | Slow | `cut` |

### Sculpted Looks

These 30 Pro Looks give cards, status chips and Quick Controls their own shapes and focus cues. Try Index for stacked file tabs, Aperture for a radial dial or Whisper for a compact icon strip. You can edit and preview them in Studio for free. Applying them on a TV requires Pro and a receiver with `look_motifs_v1`.

Use `background` and `opacity` for the base. Set `motif_color`, `motif_secondary_color` or `motif_surface_color` to customize the artwork. Keep `auto` to let the Look choose each color. [Try the three color examples](EXAMPLES.md#recolor-a-sculpted-look-or-use-radial-quick-controls). These Looks draw their own frame, so `border` does not show on them. Button borders do.

Choose `still` for `motif_motion` to stop decorative movement. Choose **Panel → Layout → Look layout** and **Appearance → Quick Controls cards** to use the suggested arrangement. The final column opens the editable panel for each Look. [Compare six panel examples](QUICK_CONTROLS.md#try-a-sculpted-panel). The [API reference](API.md) lists the available motif and navigation options.

#### Instruments and controls · Pro

| Look | Studio preview | Theme code | Suggested controls |
|---|---|---|---|
| [Aperture](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.aperture) `aperture` | [![Aperture in Studio](images/looks/studio-aperture.webp)](images/looks/studio-aperture.webp) | `HT-PRME-LENS` | [Compass](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.aperture) |
| [Stereo](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.stereo) `stereo` | [![Stereo in Studio](images/looks/studio-stereo.webp)](images/looks/studio-stereo.webp) | `HT-PRME-STRE` | [Row](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.stereo) |
| [Louver](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.louver) `louver` | [![Louver in Studio](images/looks/studio-louver.webp)](images/looks/studio-louver.webp) | `HT-PRME-SLAT` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.louver) |
| [Departures](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.departures) `departures` | [![Departures in Studio](images/looks/studio-departures.webp)](images/looks/studio-departures.webp) | `HT-PRME-FLAP` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.departures) |
| [Extra Life](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.extra-life) `extra-life` | [![Extra Life in Studio](images/looks/studio-extra-life.webp)](images/looks/studio-extra-life.webp) | `HT-PRME-XLFE` | [Row](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.extra-life) |
| [Lowlight](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.lowlight) `lowlight` | [![Lowlight in Studio](images/looks/studio-lowlight.webp)](images/looks/studio-lowlight.webp) | `HT-SSET-LWLT` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.lowlight) |

#### Quiet and practical · Pro

| Look | Studio preview | Theme code | Suggested controls |
|---|---|---|---|
| [Index](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.index) `index` | [![Index in Studio](images/looks/studio-index.webp)](images/looks/studio-index.webp) | `HT-PRME-NDEX` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.index) |
| [Porcelain](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.porcelain) `porcelain` | [![Porcelain in Studio](images/looks/studio-porcelain.webp)](images/looks/studio-porcelain.webp) | `HT-PRME-PRCL` | [Grid](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.porcelain) |
| [Whisper](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.whisper) `whisper` | [![Whisper in Studio](images/looks/studio-whisper.webp)](images/looks/studio-whisper.webp) | `HT-PRME-WHSP` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.whisper) |
| [Sidecar](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.sidecar) `sidecar` | [![Sidecar in Studio](images/looks/studio-sidecar.webp)](images/looks/studio-sidecar.webp) | `HT-SSET-SDCR` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.sidecar) |
| [Cove](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.cove) `cove` | [![Cove in Studio](images/looks/studio-cove.webp)](images/looks/studio-cove.webp) | `HT-SSET-CVEE` | [Grid](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.cove) |
| [Thread](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.thread) `thread` | [![Thread in Studio](images/looks/studio-thread.webp)](images/looks/studio-thread.webp) | `HT-SSET-THRD` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.thread) |
| [Mist](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.mist) `mist` | [![Mist in Studio](images/looks/studio-mist.webp)](images/looks/studio-mist.webp) | `HT-SSET-MYST` | [Grid](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.mist) |
| [Proof](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.proof) `proof` | [![Proof in Studio](images/looks/studio-proof.webp)](images/looks/studio-proof.webp) | `HT-SSET-PRUF` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.proof) |
| [Bookmark](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.bookmark) `bookmark` | [![Bookmark in Studio](images/looks/studio-bookmark.webp)](images/looks/studio-bookmark.webp) | `HT-SSET-BKMR` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.bookmark) |

#### Print and color · Pro

| Look | Studio preview | Theme code | Suggested controls |
|---|---|---|---|
| [Satsuma](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.satsuma) `satsuma` | [![Satsuma in Studio](images/looks/studio-satsuma.webp)](images/looks/studio-satsuma.webp) | `HT-SSET-SATS` | [Grid](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.satsuma) |
| [Bonbon](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.bonbon) `bonbon` | [![Bonbon in Studio](images/looks/studio-bonbon.webp)](images/looks/studio-bonbon.webp) | `HT-PRME-BNBN` | [Grid](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.bonbon) |
| [Form Club](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.form-club) `form-club` | [![Form Club in Studio](images/looks/studio-form-club.webp)](images/looks/studio-form-club.webp) | `HT-PRME-FRMC` | [Row](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.form-club) |
| [Cutout](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.cutout) `cutout` | [![Cutout in Studio](images/looks/studio-cutout.webp)](images/looks/studio-cutout.webp) | `HT-PRME-CTUT` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.cutout) |
| [Cobalt](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.cobalt) `cobalt` | [![Cobalt in Studio](images/looks/studio-cobalt.webp)](images/looks/studio-cobalt.webp) | `HT-SSET-CBLT` | [Grid](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.cobalt) |
| [Halftone](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.halftone) `halftone` | [![Halftone in Studio](images/looks/studio-halftone.webp)](images/looks/studio-halftone.webp) | `HT-SSET-HLFT` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.halftone) |
| [Sprint](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.sprint) `sprint` | [![Sprint in Studio](images/looks/studio-sprint.webp)](images/looks/studio-sprint.webp) | `HT-SSET-SPRT` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.sprint) |
| [Fanfare](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.fanfare) `fanfare` | [![Fanfare in Studio](images/looks/studio-fanfare.webp)](images/looks/studio-fanfare.webp) | `HT-PRME-FNFR` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.fanfare) |
| [Fringe](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.fringe) `fringe` | [![Fringe in Studio](images/looks/studio-fringe.webp)](images/looks/studio-fringe.webp) | `HT-SSET-FRNG` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.fringe) |

#### Materials and craft · Pro

| Look | Studio preview | Theme code | Suggested controls |
|---|---|---|---|
| [Odeon](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.odeon) `odeon` | [![Odeon in Studio](images/looks/studio-odeon.webp)](images/looks/studio-odeon.webp) | `HT-PRME-DECN` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.odeon) |
| [Koi](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.koi) `koi` | [![Koi in Studio](images/looks/studio-koi.webp)](images/looks/studio-koi.webp) | `HT-PRME-KARP` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.koi) |
| [Canopy](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.canopy) `canopy` | [![Canopy in Studio](images/looks/studio-canopy.webp)](images/looks/studio-canopy.webp) | `HT-PRME-CNPY` | [Grid](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.canopy) |
| [Terrazzo](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.terrazzo) `terrazzo` | [![Terrazzo in Studio](images/looks/studio-terrazzo.webp)](images/looks/studio-terrazzo.webp) | `HT-SSET-TRZZ` | [Grid](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.terrazzo) |
| [Reserve](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.reserve) `reserve` | [![Reserve in Studio](images/looks/studio-reserve.webp)](images/looks/studio-reserve.webp) | `HT-SSET-RSRV` | [List](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.reserve) |
| [Selvedge](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.selvedge) `selvedge` | [![Selvedge in Studio](images/looks/studio-selvedge.webp)](images/looks/studio-selvedge.webp) | `HT-SSET-SLVG` | [Grid](https://herald.tbrkr.co/editor.html?ref=ha_docs#controls.selvedge) |

### Pattern Looks

[Make your own tile](#draw-or-import-a-pattern) or start with these four Pro Looks.

| Look | Studio preview | Theme code |
|---|---|---|
| [Pit Lane](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.pit-lane) `pit-lane` | [![Pit Lane](images/looks/studio-pit-lane.webp)](images/looks/studio-pit-lane.webp) | `HT-PRME-PYTL` |
| [Pink Press](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.pink-press) `pink-press` | [![Pink Press](images/looks/studio-pink-press.webp)](images/looks/studio-pink-press.webp) | `HT-PRME-PNKR` |
| [Lunar Tide](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.lunar-tide) `lunar-tide` | [![Lunar Tide](images/looks/studio-lunar-tide.webp)](images/looks/studio-lunar-tide.webp) | `HT-PRME-LUNA` |
| [Mint Grid](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.mint-grid) `mint-grid` | [![Mint Grid](images/looks/studio-mint-grid.webp)](images/looks/studio-mint-grid.webp) | `HT-PRME-MYNT` |

### TV classics · Pro

All 14 classics have Studio presets. A named Pro Look requires Pro on the TV. Some editable copies use only Free settings, as shown in Studio.

| Look | Studio preview | Theme code |
|---|---|---|
| [Hi-Fi VFD](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.vfd) `vfd` | [![Hi-Fi VFD in Studio](images/looks/studio-vfd.webp)](images/looks/studio-vfd.webp) | `HT-PRME-HFVD` |
| [Terminal](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.terminal) `terminal` | [![Terminal in Studio](images/looks/studio-terminal.webp)](images/looks/studio-terminal.webp) | `HT-PRME-TERM` |
| [Blueprint](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.blueprint) `blueprint` | [![Blueprint in Studio](images/looks/studio-blueprint.webp)](images/looks/studio-blueprint.webp) | `HT-PRME-BLUE` |
| [Transit](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.swiss) `swiss` | [![Transit in Studio](images/looks/studio-swiss.webp)](images/looks/studio-swiss.webp) | `HT-PRME-TRNS` |
| [Daylight](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.daylight) `daylight` | [![Daylight in Studio](images/looks/studio-daylight.webp)](images/looks/studio-daylight.webp) | `HT-PRME-DAYL` |
| [Broadcast](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.chyron) `chyron` | [![Broadcast in Studio](images/looks/studio-chyron.webp)](images/looks/studio-chyron.webp) | `HT-PRME-BRDC` |
| [Subtitle](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.subtitle) `subtitle` | [![Subtitle in Studio](images/looks/studio-subtitle.webp)](images/looks/studio-subtitle.webp) | `HT-PRME-SUBT` |
| [Spotlight](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.spotlight) `spotlight` | [![Spotlight in Studio](images/looks/studio-spotlight.webp)](images/looks/studio-spotlight.webp) | `HT-PRME-SPTL` |
| [Edge Glow](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.ambient-glow) `ambient-glow` | [![Edge Glow in Studio](images/looks/studio-ambient-glow.webp)](images/looks/studio-ambient-glow.webp) | `HT-PRME-EDGE` |
| [Ember](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.ember) `ember` | [![Ember in Studio](images/looks/studio-ember.webp)](images/looks/studio-ember.webp) | `HT-PRME-EMBR` |
| [Terracotta](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.terracotta) `terracotta` | [![Terracotta in Studio](images/looks/studio-terracotta.webp)](images/looks/studio-terracotta.webp) | `HT-PRME-TERA` |
| [Broadsheet](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.editorial) `editorial` | [![Broadsheet in Studio](images/looks/studio-editorial.webp)](images/looks/studio-editorial.webp) | `HT-PRME-BRDS` |
| [Now Playing](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.turntable) `turntable` | [![Now Playing in Studio](images/looks/studio-turntable.webp)](images/looks/studio-turntable.webp) | `HT-PRME-TRNT` |
| [Quick Controls](https://herald.tbrkr.co/editor.html?ref=ha_docs#look.quick-controls) `quick-controls` | [![Quick Controls in Studio](images/looks/studio-quick-controls.webp)](images/looks/studio-quick-controls.webp) | `HT-PRME-QCTL` |

### Full TV examples

[Watch the transitions](../README.md#highlight-reel) or compare [artwork placement on Android TV](EXAMPLES.md#move-the-artwork).

[![Android TV emulator showing different artwork placements](images/looks/glass-tv.webp)](EXAMPLES.md#move-the-artwork)

All 74 built-in Looks also style chips, focus colors, tooltips and [Quick Controls](QUICK_CONTROLS.md) (dock, tiles, focus ring, corners and type). Set `look` to a lowercase ID such as `paper-note` and change any other field. If a new built-in Look takes your custom ID, Herald renames yours at startup (`<id>_custom`, then `<id>_custom_2`) and updates categories, `display.chip_look`, ntfy topics and saved chips. [Looks API](API.md#looks)

General, announcement, reminder and system use Glass; doorbell and camera Classic; alarm Alert; media Pill. **Announce** starts off for all eight. Unknown valid IDs use general. New categories copy general with Glass and **Announce** off, up to 32 categories in all.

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

Colors are `#RRGGBB` or, from TV app 0.7.4, `#AARRGGBB` (alpha first: `00` transparent, `FF` solid). On `background`, `backdrop_color` and `chip_tooltip_background`, alpha sets the matching opacity on save, rounded to 5% (backdrop capped at 60%).

| Field | Values and effect | Default |
|---|---|---|
| placement | top_left, top, top_right, left, center, right, bottom_left, bottom, bottom_right, fullscreen | top_right |
| size | small (24% of screen width), medium (32%), large (44%), full (screen width). Fullscreen uses the screen bounds. | medium |
| width | `auto` (follows `size`), 20-100 (% of the screen) or `384px`-`1920px` (counted on a 1920-wide screen, so it looks the same on every TV). For the `card` and `text` layouts. [Exact width](#exact-width) | auto |
| text_size | small, medium, large, xlarge (title/body 2.4/1.8, 3.0/2.2, 3.8/2.8, 4.6/3.4% of height) | medium |
| accent | #RRGGBB bar, facing the screen center on side and corner cards, else on the left | Category accent |
| background | #RRGGBB. An #AARRGGBB alpha sets `opacity`. | #000000 |
| opacity | 0-100 in steps of 5; content stays visible at 0. Android 12+ caps pass-through overlays near 80% (seen on onn 4K Pro and the Android TV 16 emulator). | 90 |
| icon | none, info, bell, door, camera, alarm, warning, home, media, megaphone, person, package, tv, timer, check, `mdi:<name>` (offline), `emoji:<text>` (1-8 code points, no whitespace or ISO controls), `image:<key>` (cached). A missing picture draws no icon. | Category icon |
| duration | Seconds 3-3600, or 0 until cleared or capped | Category duration |
| stacking | replace, queue, stack | Category stacking |
| sound, sound_volume | none, chime, clip:<key> through the announcement queue on arrival (night rules apply; speak-and-show suppresses it), and 0-100 | none, 60 |
| video_sound | on, off. An explicit video.muted wins. | off |
| audio_focus | none, duck (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`), pause (`AUDIOFOCUS_GAIN_TRANSIENT`) for chimes, spoken cards (unless `announce.duck` / `announce.audio_focus` is set) and audible camera video | none |
| focus_while_shown | true, false. Holds the `audio_focus` request while the card shows, so most players stay paused or ducked (0.7.5+). | false |
| show_here, over_playback, night, focus | true or false; show or skip; normal, dim or hide; auto or never | true, show, normal, auto |
| transition_in, transition_out | none, fade, slide_auto, slide_left, slide_right, slide_top, slide_bottom, grow, shrink; append `_fade` to any slide, grow or shrink | slide_auto in, fade out |
| transition_expand, transition_minimize | morph, morph_fade, fade, none | morph |
| transition_stream | slide, fade, none (camera switches in a multi-camera monitor) | slide |
| attention_animation | none, pulse, double_pulse, glow, nudge | none |
| text_animation, ticker_speed | none or ticker (scrolls overflowing text only); slow, normal or fast (1.2, 1.8, 2.7 em/s) | none, normal |
| edge_margin | Whole percent per anchored axis, 0-10. Full-width cards fill horizontally. | 3 |
| animation | Legacy entrance alias: slide, fade, none. transition_in wins. | slide |
| layout | card, text, strip, pill, edge_glow (only a breathing accent edge glow, no card box) | card |
| blur | none, soft, strong. A frosted sheen and inner rim; with Android 12+ cross-window blur, a centered card or `backdrop_opacity` above zero can blur the screen behind. | none |
| surface | flat, tinted (accent wash), gradient (3-stop overhead light), sweep (3-stop left to right), radial (off-center vignette) | flat |
| gradient_stops | Preset or [three custom stops](#gradient-stops) (Pro) | auto |
| background_effect | none, aurora, chase, prism, rain, bokeh, landscape, equalizer, contours, orbit, weave, aurora_glass, ripples, fluted, bloom, liquid, layers. [Background light](#background-light) (Pro) | none |
| effect_color, effect_highlight_color | Main and secondary effect colors: `auto` (original hues), `#RRGGBB` or `#AARRGGBB` | auto |
| effect_motion, effect_strength | still, slow, normal; 20-100 in steps of 10 | still, 80 |
| effect_x, effect_y | Center, 0 (left or top) to 100; -1 is the original position | -1 |
| effect_scale | Size of any of the 16 effects, 40-600% in steps of 10 | 100 |
| pattern | none, dots, grid, diagonal, rings, custom. [Patterns and stripes](#patterns-and-stripes) (Pro) | none |
| pattern_tile | auto (Kite) or a [custom pattern](#draw-or-import-a-pattern) | auto |
| pattern_spacing | fine, normal, wide | normal |
| pattern_mode | `repeat` tiles the surface, `single` draws one motif | repeat |
| pattern_x, pattern_y | Motif center 0-100, or -1 for Auto | -1 |
| pattern_scale | 40-600% of the spacing, steps of 10 | 100 |
| pattern_color, pattern_opacity | auto, #RRGGBB or #AARRGGBB; 5-35% in steps of 5 | auto, 15 |
| stripe, stripe_width, stripe_color | none, left, right, top or bottom (Pro); fine, normal, bold or double; auto, #RRGGBB or #AARRGGBB | none, normal, auto |
| frame_accent | none, brackets (HUD corner L-brackets on the frame) | none |
| edge_glow | none, top, edges (left and right), frame (all four TV edges): a breathing accent bezel glow | none |
| corner | none, small, medium, large, pill | small |
| border, border_color | none, thin, medium, thick; #RRGGBB | none, #FFFFFF |
| shadow, glow | none, soft, strong; none, accent, border | none, none |
| accent_style | bar, badge, dot, underline, none | bar |
| icon_color | `auto` (contextual tint) or #RRGGBB for vector, MDI or cached header icons. Emoji keep their colors. | auto |
| chip_shape | auto, pill, rounded, rectangle, circle (chips using this Look) | auto |
| backdrop_color, backdrop_opacity | Color behind a visible card (#RRGGBB) and 0-60 in steps of 5. An #AARRGGBB alpha sets `backdrop_opacity`. | #000000, 0 |
| title_color, text_color, title_weight | #RRGGBB for title and body; bold or normal | #FFFFFF, bold |
| font, font_weight | Card, notification and chip font (clock font values) and weight thin to black. Bold stays at least bold unless the font pins a weight or you set an [individual weight](#individual-typography). | sans, normal |
| button_style, button_shape, button_spacing | solid, outline, underline, raised (Pro adds glass, neon, cut, keycap, ticket); square, rounded, pill; compact, normal, roomy | solid, rounded, normal |
| button_background, button_text_color | #RRGGBB fill and label of an unselected action | #303A46, #DCE3EA |
| button_focus_background, button_focus_text_color | #RRGGBB fill and label of the selected action | #526579, #F3F6F8 |
| button_border | none, thin, medium, thick line inside each action (2, 4 or 6 px at 1080p). Replaces the line of `button_style: outline`. | none |
| button_border_color, button_focus_border_color | `auto`, #RRGGBB or #AARRGGBB of an unselected and the selected action. Auto uses the text color at 60% and keeps the usual focus ring. | auto |
| focus_ring | `normal`, `strong`, `large`: thicker double-contrast ring and slight lift on card and chip buttons (0.7.5+) | normal |
| label, padding | none or category (uppercase name); compact, normal or roomy inner spacing | none, normal |
| image_position | bottom, left, right (still images below or beside copy on non-camera cards) | bottom |
| max_lines | 0-10 message lines with ellipsis (0 = unlimited) | 0 |
| text_align | start, center for header, title, message and sender. With `camera_header: overlay` or `brief`, the icon stays beside a centered title. | start |
| progress_bar | none, bottom (thin accent countdown on timed cards) | none |
| camera_header | bar (above video), overlay (translucent scrim), brief (overlay fading after 3 s on arrival and switch), none (no top bar; focused monitors float a compact hint pill while browsing) | bar |
| live_badge, live_badge_color | show (`Live`), dot, dot_live (`● Live`), hide (an otherwise empty video header collapses); `auto` (text color, `#FF5252` for a dot) or `#RRGGBB` | show, auto |
| camera_buttons | `always` (bar below video), `on_focus` (over the picture on focus), `floating` (icon-only over the picture even without focus, 0.8.0). A text label or explicit `bar` keeps the bar. | always |
| camera_icon_buttons | `bottom_end`, `bottom_start`, `top_end`, `bar`. Corners need icon-only buttons with `on_focus` or `floating`; start and end follow reading direction. [All three layouts](CAMERAS.md#floating-camera-icons) | bottom_end |
| camera_icon_opacity | 0-100 background of unselected corner buttons (icon stays visible at 0); the selected one uses `button_focus_background` | 65 |
| wall_labels | show (bottom-left of each cell), top (top-left, stamps move bottom-left), hide | show |
| media_fit | fit (full frame with bars), crop (center-crop to fill) | fit |
| chip_size, chip_padding, chip_gap | Chip size (`small`, `medium`, `large`), padding and bar gap (`compact`, `normal`, `roomy`; gap read from `display.chip_look`) | medium, normal, normal |

### Background light

In Studio’s **Colors & frame → Background light**, pick an effect, **Main color** and **Highlight color** (**Auto** restores the originals). **Speed** and **Strength** are independent: **Slow** repeats in 13 seconds, **Normal** in 6.5. Each Look’s effect, speed and finish is in [Named Looks](#named-looks). Soundcheck never listens to the TV or a microphone. Mix any effect with a [button finish](#buttons-and-playback) ([quiet reminder](EXAMPLES.md#try-moving-light-and-buttons)). Cameras cover part of the light and text-only or edge-glow cards have none. Reduced motion, Android with animations off, an expanded camera or a hidden card stop it. Herald draws on the card without reading the picture.

To turn off inherited light, choose **None**. To reset every field, set `background_effect: none`, `effect_motion: still`, `effect_strength: 80`, `effect_scale: 100`, `effect_x: -1`, `effect_y: -1`, `effect_color: auto` and `effect_highlight_color: auto`. A new non-default value needs Pro, even with the light hidden.

#### Move and resize light

All 16 effects. In Studio, drag the small position preview (the TV preview moves the card), use arrows (Shift for 10), clear a coordinate for Auto or **Reset**. On the TV, **OK** offers common values and **Left**/**Right** step 1 point (position) or 10 (size). Art clips at the card edge behind text and video; try 40% strength if it crosses text. Marquee’s size changes the bulbs, Soundcheck’s position moves the tall bars and Ridgeline keeps hills at both edges. [Copy a centered card and a single motif](EXAMPLES.md#move-the-artwork)

### Glass edge

**Aurora Glass** adds a translucent right edge that shows the picture behind it. The TV blends the layers: Herald never reads the program, and it works with system blur off. **Preview lighting** checks a design over Dusk, Daylight, Night and Changing light in Studio only. On another card, **Glass edge → Subtle**, **Balanced** or **Clear** sets **Sweep** at 100% and replaces the [gradient stops](#gradient-stops) so the right edge is about 65%, 33% or 10% opaque (Subtle suits long messages). Edge and light are independent: `background_effect: aurora_glass` keeps your fill, `look: aurora-glass` gives both. Studio saves real colors and stops.

### Patterns and stripes

In **Colors & frame → Patterns and stripes**, try **Grid** with **Wide** spacing for a quiet background, or **Double** on the left edge to make a reminder stand out. Pattern and stripe are independent; leave one at **None** to try the other.

```yaml
style:
  pattern: grid
  pattern_spacing: wide
  pattern_opacity: 10
  stripe: left
  stripe_width: double
  stripe_color: "#DCFA41"
```

**Auto** contrasts with the background and the stripe uses the accent; translucent surfaces weaken both. Apply them to a Look, category, card, monitor, chip or [Quick Controls](QUICK_CONTROLS.md#choose-a-starting-point). Omit a field to inherit, or use `pattern: none` / `stripe: none` to hide one. **Use Free settings** removes their custom colors, widths and spacing. **Pattern layout → Single** draws one dot, square, slash, ring or tile and **Repeat** fills the surface; **Pattern spacing** sets the base size, **Pattern size** scales 40-600%, and the anchor (or **Center**) moves the motif.

#### Draw or import a pattern

1. Choose **Draw or import a pattern** under **Patterns and stripes** and start from Kite, Waves, Spark, Paw or Weave. Drag or use the arrow keys and Space, with **Erase**, **Light**, **Mid** and **Ink**.
2. Or **Choose image**: PNG, JPEG or WebP up to 8 MB, 24 megapixels and 8192 pixels per side, cropped square. Adjust **Zoom**, **Across**, **Down** and **Contrast**, pick **Opacity** (transparent logo) or **Dark areas** (drawing on white), then **Finish crop** and paint over it. A tile needs at least two shades.
3. Check the repeat at three sizes and choose **Use pattern**.

The TV repeats the 24 × 24 tile in your pattern color; design codes, themes and HA YAML carry it. With [private examples](PRIVACY.md#private-studio-examples) on, applying a picture shares the whole original (beyond the crop) with the maintainer for up to 30 days: select **Keep local** first to skip this. Applying a custom tile or any non-default setting needs Pro on the TV, and older TVs need an update. API clients check [`surface_detail_v1`](API.md#get-v1status).

### Individual typography

The shared font picker, `font`, `font_weight`, `title_weight`, `text_size`, `chip_size`, clock and tooltip settings stay Free. To change one kind of text, open **Type & icon → Individual typography** in [Studio](QUICK_CONTROLS.md#design-a-layout-in-your-browser) and choose **Title**, **Body**, **Buttons** or **Chips**, or on the TV open **More options** in a custom Look or category (the chip row is in custom Looks).

| Text | Font | Weight | Size (%) |
|---|---|---|---|
| Title or camera heading | `title_font` | `title_font_weight` | `title_text_scale` |
| Message, including ticker text | `body_font` | `body_font_weight` | `body_text_scale` |
| Button labels | `button_font` | `button_font_weight` | `button_text_scale` |
| Chip and Quick Controls text | `chip_font` | `chip_font_weight` | `chip_text_scale` |

Omit a field to keep the previous layer, use `inherit` for the shared [font or weight](API.md#get-v1fonts) and `100` for the original size. Sizes run 85-125% in steps of 5. Buttons scale from the unadjusted message size. A specific weight beats bold emphasis and a font suffix such as `:300`. This keeps the shared message font, enlarges the heading 15% and lightens button labels:

```yaml
style:
  font: sans
  title_font: "google:Rubik"
  title_text_scale: 115
  button_font_weight: medium
```

Only changed settings need Pro. **Reset** clears a role and **Use Free settings** removes Pro options. If Pro lapses, saved typography stays but new cards use shared settings. Custom labels can shrink to 75% and wrap to two lines; long headings and chips end in an ellipsis. The TV may substitute weights or glyphs. Icons, tooltips and the clock keep their sizes.

### Gradient stops

1. In Design Studio, choose **Colors & frame → Surface**, then **Gradient**, **Sweep** or **Radial**.
2. Drag a numbered handle or type its percentage (arrow keys move 1 point, Shift 10).
3. Pick a swatch or hex color. **Auto** restores that color; **Reset stops** restores the preset.

On the TV, open **More options** in a custom Look or category, choose the surface and use **Left**/**Right** for stop colors and positions (**OK** on a color to enter hex). This card has a blue top, the automatic middle at 35% and a translucent purple bottom:

```yaml
style:
  surface: gradient
  gradient_stops: "#103050@0,auto@35,#80501B34@100"
```

Send one string of three stops: `auto`, `#RRGGBB` or `#AARRGGBB` (alpha multiplies surface opacity) at increasing whole percentages 0-100, no spaces or leading zeros. Sweep runs left to right, radial starts 28% across and 22% down, and flat and tinted ignore stops. Omit to inherit, or `gradient_stops: auto` for 0/50/100%. Custom stops need Pro and `gradient_stops_v1`. They apply to cards, monitors, resting chips and the clock pill (a panel clock uses the panel header); focused chips and active or filled controls keep state colors.

### Layout, decorations and placement

Cards with media or buttons use the card layout. For text, `text` is shadowed text without a box, `strip` is full width (bottom for bottom placements, else top) and `pill` is one line with a dot between title and message. Strips and pills show the icon, not the sender. `accent_style:dot` swaps the icon for a dot, a badge puts icons on an accent circle (emoji on transparent), underline adds a line. Cached pictures use a circular crop.

| Detail | Size |
|---|---|
| Corner radius | small 1.2%, medium 2%, large 3% of screen height; pill is half the card height |
| Border | thin 0.1%, medium 0.2%, thick 0.35% of screen height (at least one pixel) |
| Shadow and glow | Soft or strong (wider, deeper) shadows follow the edge outside the surface; glow extends 0.6% in the accent or border color |
| Placement | Anchors the **content** before decorations with a 3% margin, zero along a filled axis. Decorations can clip. Stacks keep 1.5% of screen height between cards, and centered stacks align as a group. |

Chips inherit the Look’s background, opacity, border, shadow and glow.

For an illustrated status chip, leave the button unset. Adding a button gives the label and icon a clear surface with room for the action. Move focus with the remote to see the selected chip’s fill, text and border together. The action hint follows focus. A level control shows its value beside the track, with a marker for a continuous level or lit segments for a stepped meter. A low-contrast foreground can fall back to a readable color without changing your saved Look.

- **Shapes and colors.** `chip_shape: auto` is a pill, or a small radius with `corner: none`. `rounded`, `rectangle`, `pill` or `circle` (square for an icon, pill with text). Chip `color` sets the glow and foreground; `style.text_color` and `style.icon_color` override it.
- **Bars.** `display.chip_layout` is `row`, `column` or `grid`, per position in `display.chip_layouts`. `display.chip_max_visible` allows 1-10 chips per bar (default 5) with a `+N` badge for extras.
- **Docks.** Per position: background (`display.chip_docks`), title and clock (`display.chip_dock_titles`, `display.chip_dock_clocks`), color and opacity (`display.chip_dock_colors`, `display.chip_dock_opacities`) and `slide` or `fade` (`display.chip_dock_transitions`).
- **Quick Controls cards.** `variant: quick_control` (Pro) uses `on_color` when on and `#3A4246` when off, with contrasting text and focus, 200 ms state fades and a brief press scale. Add `spin` or `pulse` icons, corner `badge` text and `tile_size` for a staggered grid. [All six appearances](QUICK_CONTROLS.md)
- **Timers and alerts.** `countdown_until` counts down each second in tabular numerals. `kind: control` with `state: on` or `off` uses state colors. High-priority updates pulse three times.

![Glass chips for a watered garden, open garage and washer countdown beside the clock](images/status-chips.webp)

### Exact width

`size` picks one of four widths. `width` sets your own, for the `card` and `text` layouts:

```yaml
style:
  width: 60        # 60% of the screen
  # width: 900px   # 900 px on a 1920-wide screen, in proportion on others
```

`auto` returns to `size`. Strips, pills and fullscreen cards ignore `width`. A camera card keeps its picture shape and at most half the screen height, so it can end up narrower than you asked. Night, gaming and cinema modes shrink an exact width to three quarters, never below 384 px. This needs TV app `0.12.0` or later (Samsung `0.5.0`, LG `0.3.0`), which reports `card_width_v1`.

### Card motion and the On Air ticker

In **More options** of a custom Look or category, set how cards arrive, leave, draw attention, expand and minimize (**Inherit** clears one, **Preview motion** tries it). Cards fade out in 180 ms unless **Disappear instantly**; slides name their edge; attention plays once; system animation settings win. On Air has no outer margin and scrolls long messages after a pause. Omit the title for a ticker, set `text_animation: none` for static text or raise `edge_margin` to lift it. [Ticker demo](images/field-ticker.mp4)

### Live camera view

- **Framing.** [`crop`](CAMERAS.md#frame-a-camera) in `video` or a `streams` entry frames it while minimized; Expand shows everything. Studio’s **HA YAML** previews header, buttons, feed and crop.
- **Buttons.** A new Free TV fits two. Original Free fits four and Pro fits six. Count Expand and Dismiss. One to three buttons share a row, four use two rows and five or six use up to three per row. Long labels shrink to 75% and wrap.
- **Single camera.** Follows the source shape. **Expand** shows the whole feed (chips and clock hide), **Minimize** returns to the corner, **Dismiss** closes. A stalled feed shows **Reconnecting…**, then **Live view ended** after 30 seconds. [Watch it on a TV](images/field-camera.mp4)
- **Wall.** Up to 4 feeds per manual page on a new Free TV. Original Free and Pro allow automatic paging and up to 9 simultaneous feeds. **Expand** fills the screen. Connecting tiles show a snapshot or a stream’s last frame with a timestamp. [Watch a wall](images/field-wall.mp4) · [Watch automatic paging](images/field-wall-rotate.mp4)
- **Multi-camera monitor.** The frame stays steady across feeds (square and portrait feeds get side bars). `style.transition_stream` is `slide`, `fade` or `none`, and Android’s disabled-animation setting wins. For a frameless feed, set `camera_header` to `overlay` or `none`, `live_badge` to `hide` and `camera_buttons` to `on_focus`; with `none`, a focused monitor still floats a translucent hint while browsing. [Monitor controls](HOME_ASSISTANT.md#camera-monitors) · [Compare the feeds](images/field-monitor.mp4)

### Admission and timers

Priority is a top-level card field (low, normal, high, critical). Herald checks same-ID updates, eligibility, category stacking, then the visible cap. Skip reasons rank screen_off, dnd, hidden, night, over_playback. On receivers with [Viewing modes](HOME_ASSISTANT.md#viewing-modes) (`viewing_v1`, TV Pro), Guest mode can also skip private alerts (`privacy`), deferred routine cards can wait for pause or exit with `wait_expired`, `pro_required` or `owner_removed`, and safe placement can report `no_safe_slot` when reserved zones leave no room ([delivery rules](API.md#viewing-modes-and-delivery)). Critical bypasses Do Not Disturb (`display.dnd`), hidden, night hide and playback skip. With `display.dnd` true, routine chips (`priority: normal`) also hide outside the open HUD.

- **Replace** ends visible cards in the category (never open camera monitors). Noncritical arrivals queue behind a critical card there; a critical arrival can replace any card in it.
- **Queue** waits for the category’s cards to finish. **Stack** shows alongside them: at one placement the newest is nearest the top or bottom edge, center and side positions put it on top, 1.5% of screen height apart.
- At the visible cap, the oldest lowest-priority noncritical card is replaced; if all are critical, the arrival queues. Up to 32 queued and 16 waiting cards are admitted, served by priority then arrival.

Timed requests with the screen off are skipped. Screen-off expires timed cards and moves until-cleared cards to waiting (surplus ends as capped, lowest priority and oldest first); screen-on readmits them. The sticky cap runs from acceptance. Night uses local hours; dim multiplies opacity by 0.6 (rounded to 5) and steps size and text size down once.

### Buttons and playback

Pill keeps its capsule for text; media, web, metrics or buttons switch it to large rounded corners without changing the saved Look (Studio matches, and shows buttons while editing even with `camera_buttons: on_focus`). Buttons default to dark slate, lightening to blue-gray with an outline on focus. Solid, Outline, Underline and Raised are free; Paper Note starts with Outline, Night Shift with Raised, On Air with Underline.

![Solid, Outline, Underline and Raised with the remote on either action](images/button-finishes.webp)

**Try a finish** in Studio’s **Buttons** shows the Pro finishes: **Glass** reflects light, **Neon** lights the outline, **Cut** clips corners, **Keycap** adds a lip and **Ticket** has notched ends and a seam. [Examples](#named-looks). They work on [floating camera icons](CAMERAS.md#floating-camera-icons) too, where the selected icon keeps its finish even at 0% opacity.

![Square, rounded and pill buttons, each shown with compact, normal and roomy spacing](images/button-variations.webp)

![First and second action selected, buttons paused during playback, and a custom mint action](images/remote-states.webp)

On the TV, **Preview buttons** in a custom Look or category tries two sample actions. `button_spacing` sets gaps above, between, inside and after buttons. `focus_ring: strong` or `large` (**Remote focus ring**) is readable from 3 m. One action can override the four palette colors and the two border colors in its own `style`; shape, spacing and border thickness apply to the row. [Home Assistant example](HOME_ASSISTANT.md#actions)

| Remote and focus | Behavior |
|---|---|
| Who gets focus | The newest eligible card with buttons and automatic focus. With `display.focus_while_playing:false`, buttons dim to half opacity with “Pause playback to use buttons” during external sound. |
| Moving | Start at the first button. **Left**/**Right** choose, **OK** acts, pressing past the edge reaches another card’s nearest button, **Up**/**Down** change rows. An expanded card keeps focus until shrunk or dismissed. |
| Keys | A small **Back** hint shows how to close. Cards take only D-pad, center, Enter, numeric Enter and Back; other keys, including supported volume and media keys, pass to Android. |
| Results | An event button emits `card.button` and ends the card as `button` unless `keep: true`. An `icon` without a label is a compact button. **Dismiss** ends it as `dismissed`. |
| Expand and Minimize | **Expand** fills the screen and gives a timed card at least 60 seconds; **Minimize** restores placement without interrupting video. Full-screen cards shrink to the upper right, sticky cards keep their cap, and **Back** dismisses either size. [API](API.md) |

### Chip focus and tooltip

Set these in a Look to share them, or in a chip’s `style` to override single fields. The tooltip fits its action label and shows an outlined OK key.

Focus draws a ring in `chip_focus_border_color` and leaves the chip’s own colors alone. To fill the focused chip as well, set `chip_focus_background` and `chip_focus_text_color` in a custom Look or in the chip’s `style`. Built-in Looks only draw the ring. On Quick Controls, many Looks use these two colors to show that a device is on.

| Field | Choices | Default |
|---|---|---|
| `chip_focus_background`, `chip_focus_text_color`, `chip_focus_border_color` | Hex colors | `#283B4A`, `#F3F8FF`, `#C7EAFF` |
| `focus_ring` | `normal`, `strong`, `large`. In the HUD, `normal` draws the same ring as `strong`. | `normal` |
| `chip_tooltip_font`, `chip_tooltip_font_weight` | Same font names and weights as cards | `sans`, `normal` |
| `chip_tooltip_size` | small, medium, large | small |
| `chip_tooltip_background`, `chip_tooltip_text_color` | Hex colors. An alpha on the background sets `chip_tooltip_opacity`. | `#27292C`, `#EBEBEB` |
| `chip_tooltip_opacity` | 0-100 in steps of 5 | 95 |
| `chip_tooltip_corner` | none, small, medium, large, pill | small |
| `chip_tooltip_border`, `chip_tooltip_border_color` | none, thin, medium or thick and a hex color | none, `#667078` |
| `chip_tooltip_padding` | compact, normal, roomy | normal |
| `chip_tooltip_shadow` | none, soft, strong | soft |

For example, a Look with `style: {chip_tooltip_font: mono, chip_tooltip_background: "#273241"}` lets a chip set `style: {chip_tooltip_corner: pill}` and inherit both.
