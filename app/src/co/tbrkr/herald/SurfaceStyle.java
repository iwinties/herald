package co.tbrkr.herald;

/**
 * Pure ARGB surface math for tinted fills, directional gradients, frosted specular rims,
 * and adaptive opacity compensation. Kept free of android.* imports so PureTest verifies it on JVM.
 */
final class SurfaceStyle {
    private SurfaceStyle() {}

    /** Parse #RRGGBB or #AARRGGBB into 0x00RRGGBB (the alpha is read with Style.alpha). */
    static int rgb(String hex) {
        return Integer.parseInt(hex.substring(hex.length() - 6), 16) & 0xFFFFFF;
    }

    /** Perceived luminance in [0, 255]. */
    static int luminance(int rgb) {
        int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
        return (299 * r + 587 * g + 114 * b) / 1000;
    }

    static boolean isLight(int rgb) { return luminance(rgb) >= 160; }

    /** Linearly mix two RGB colors (ignoring alpha); ratio 0 returns a, 1 returns b. */
    static int mixRgb(int a, int b, float ratio) {
        float t = Math.max(0f, Math.min(1f, ratio));
        int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
        int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        int r = Math.round(ar + (br - ar) * t);
        int g = Math.round(ag + (bg - ag) * t);
        int bl = Math.round(ab + (bb - ab) * t);
        return (clamp(r) << 16) | (clamp(g) << 8) | clamp(bl);
    }

    /** RGB of rgb drawn at alpha/255 over baseRgb; rgb itself when alpha is 255. */
    static int over(int baseRgb, int rgb, int alpha) {
        return alpha >= 255 ? rgb & 0xFFFFFF : mixRgb(baseRgb, rgb, alpha / 255f);
    }

    /** The tooltip's adjusting accent: the meter accent (ARGB), or the default blue when its RGB is black, as before alpha. */
    static int adjustingAccent(int accentArgb, boolean lightBg) {
        return (accentArgb & 0xFFFFFF) != 0 ? accentArgb : (lightBg ? 0xFF0284C7 : 0xFF4FC3F7);
    }

    static int withAlpha(int rgb, int alpha) {
        return (clamp(alpha) << 24) | (rgb & 0xFFFFFF);
    }

    /**
     * Effective surface opacity percent (0..100). When a card requests frosted blur but the host TV
     * does not enable cross-window blur behind floating overlays, nudge translucent fills slightly
     * upward so text remains legible over bright content without overriding fully transparent (0%) cards.
     */
    static int effectiveOpacity(int opacityPct, String blur, boolean crossWindowBlur) {
        if (opacityPct <= 0 || "none".equals(blur) || crossWindowBlur) return opacityPct;
        int boost = "strong".equals(blur) ? 8 : 5;
        return Math.min(95, opacityPct + boost);
    }

    /**
     * Compute ARGB color stops for a card or chip fill:
     * - "flat": 1 solid base color.
     * - "tinted": 1 flat color subtly washed with accent.
     * - "gradient": 3-stop top-to-bottom overhead light (soft top highlight -> true base -> grounded bottom).
     * - "sweep": 3-stop left-to-right studio sweep (accented key edge -> true base -> deep tail).
     * - "radial": 3-stop off-center radial vignette (luminous upper-left key -> true base -> deep corners).
     */
    static int[] fillColors(int baseRgb, int opacityPct, int accentRgb, String surface, String blur, boolean crossWindowBlur) {
        int alpha = Math.round(255 * effectiveOpacity(opacityPct, blur, crossWindowBlur) / 100f);
        if (alpha <= 0) return new int[]{0};
        if ("tinted".equals(surface)) {
            float ratio = isLight(baseRgb) ? .10f : .16f;
            return new int[]{withAlpha(mixRgb(baseRgb, accentRgb, ratio), alpha)};
        }
        if ("gradient".equals(surface)) {
            if (isLight(baseRgb)) {
                int top = mixRgb(mixRgb(baseRgb, 0xFFFFFF, .22f), accentRgb, .04f);
                int bottom = mixRgb(baseRgb, 0xCBD5E1, .16f);
                return new int[]{withAlpha(top, alpha), withAlpha(baseRgb, alpha), withAlpha(bottom, alpha)};
            }
            int top = mixRgb(mixRgb(baseRgb, 0xFFFFFF, .10f), accentRgb, .08f);
            int bottom = mixRgb(baseRgb, 0x000000, .20f);
            return new int[]{withAlpha(top, alpha), withAlpha(baseRgb, alpha), withAlpha(bottom, alpha)};
        }
        if ("sweep".equals(surface)) {
            if (isLight(baseRgb)) {
                int left = mixRgb(mixRgb(baseRgb, 0xFFFFFF, .12f), accentRgb, .10f);
                int right = mixRgb(baseRgb, 0x94A3B8, .16f);
                return new int[]{withAlpha(left, alpha), withAlpha(baseRgb, alpha), withAlpha(right, alpha)};
            }
            int left = mixRgb(mixRgb(baseRgb, 0xFFFFFF, .06f), accentRgb, .16f);
            int right = mixRgb(baseRgb, 0x000000, .22f);
            return new int[]{withAlpha(left, alpha), withAlpha(baseRgb, alpha), withAlpha(right, alpha)};
        }
        if ("radial".equals(surface)) {
            if (isLight(baseRgb)) {
                int core = mixRgb(mixRgb(baseRgb, 0xFFFFFF, .18f), accentRgb, .05f);
                int edge = mixRgb(baseRgb, 0x94A3B8, .18f);
                return new int[]{withAlpha(core, alpha), withAlpha(baseRgb, alpha), withAlpha(edge, alpha)};
            }
            int core = mixRgb(mixRgb(baseRgb, 0xFFFFFF, .09f), accentRgb, .10f);
            int edge = mixRgb(baseRgb, 0x000000, .26f);
            return new int[]{withAlpha(core, alpha), withAlpha(baseRgb, alpha), withAlpha(edge, alpha)};
        }
        return new int[]{withAlpha(baseRgb, alpha)};
    }

    static final String DEFAULT_STOPS = "auto@0,auto@50,auto@100";
    private static final java.util.regex.Pattern STOP = java.util.regex.Pattern.compile(
            "(?:auto|#[0-9a-fA-F]{6}(?:[0-9a-fA-F]{2})?)@(0|[1-9][0-9]?|100)");

    static boolean validStops(Object raw) {
        if ("auto".equals(raw)) return true;
        if (!(raw instanceof String) || ((String) raw).length() > 64) return false;
        String[] parts = ((String) raw).split(",", -1);
        if (parts.length != 3) return false;
        int prev = -1;
        for (String part : parts) {
            java.util.regex.Matcher stop = STOP.matcher(part);
            if (!stop.matches()) return false;
            int pos = Integer.parseInt(stop.group(1));
            if (pos <= prev) return false;
            prev = pos;
        }
        return true;
    }

    /** Preserve preset colors until a stop is overridden. Sample at each percent because
     * GradientDrawable has no explicit offset support before Android 10. */
    static int[] withStops(int[] preset, Object raw) {
        if (preset.length != 3 || "auto".equals(raw) || DEFAULT_STOPS.equals(raw) || !validStops(raw)) return preset;
        String[] parts = ((String) raw).split(",");
        int[] positions = new int[3], colors = preset.clone();
        for (int i = 0; i < 3; i++) {
            int at = parts[i].indexOf('@');
            positions[i] = Integer.parseInt(parts[i].substring(at + 1));
            String color = parts[i].substring(0, at);
            if (!"auto".equals(color)) {
                int alpha = color.length() == 9 ? Integer.parseInt(color.substring(1, 3), 16) : 255;
                colors[i] = withAlpha(rgb(color), (alpha * (preset[i] >>> 24) + 127) / 255);
            }
        }
        int[] ramp = new int[101];
        for (int p = 0; p <= 100; p++) {
            int i = p <= positions[1] ? 0 : 1;
            float ratio = (p - positions[i]) / (float) (positions[i+1] - positions[i]);
            int a = colors[i], b = colors[i+1];
            ramp[p] = ratio <= 0 ? a : ratio >= 1 ? b : withAlpha(mixRgb(a, b, ratio),
                    Math.round((a >>> 24) + ((b >>> 24) - (a >>> 24)) * ratio));
        }
        return ramp;
    }

    /** Geometry kind for a surface mode: "solid", "top_bottom", "left_right", or "radial". */
    static String fillKind(String surface) {
        if ("gradient".equals(surface)) return "top_bottom";
        if ("sweep".equals(surface)) return "left_right";
        if ("radial".equals(surface)) return "radial";
        return "solid";
    }

    /**
     * Subtle top-edge specular sheen colors [topColor, bottomColor] for frosted glass surfaces,
     * or null when blur is "none" or the card is transparent.
     */
    static int[] frostSheen(int baseRgb, int opacityPct, String blur) {
        if (opacityPct <= 0 || "none".equals(blur)) return null;
        boolean strong = "strong".equals(blur);
        if (isLight(baseRgb)) {
            int top = withAlpha(0xFFFFFF, strong ? 92 : 58);
            int mid = withAlpha(0xFFFFFF, 0);
            return new int[]{top, mid};
        }
        int top = withAlpha(0xFFFFFF, strong ? 44 : 28);
        int mid = withAlpha(0xFFFFFF, 0);
        return new int[]{top, mid};
    }

    /** Crisp 1px inner specular highlight rim color for frosted cards, or 0 when disabled. */
    static int frostRim(int baseRgb, int opacityPct, String blur) {
        if (opacityPct <= 0 || "none".equals(blur)) return 0;
        boolean strong = "strong".equals(blur);
        if (isLight(baseRgb)) return withAlpha(0xFFFFFF, strong ? 190 : 140);
        return withAlpha(0xFFFFFF, strong ? 72 : 46);
    }

    /** SurfaceFlinger blur radius in px for AmbientDisplay backdrop blur, or 0 when disabled. */
    static int backdropBlurRadius(String blur, int screenHeight) {
        if ("strong".equals(blur)) return Math.max(24, Math.round(screenHeight * .040f));
        if ("soft".equals(blur)) return Math.max(12, Math.round(screenHeight * .020f));
        return 0;
    }

    /** Resolve the effective edge glow mode ("none", "top", "edges", "frame") for a card style. */
    static String edgeGlowMode(String layout, String edgeGlow) {
        if ("edge_glow".equals(layout)) return "none".equals(edgeGlow) ? "frame" : edgeGlow;
        return edgeGlow == null ? "none" : edgeGlow;
    }

    /**
     * Pick a readable foreground RGB for chip text on the chip's surface. On dark or transparent
     * chips the caller's chip color is preserved; on opaque light surfaces (e.g. Daylight or Paper Note),
     * pale/white chip colors fall back to the look's dark text color so labels never wash out.
     */
    static int chipTextColor(int chipBaseRgb, int chipOpacity, int chipTintRgb, int lookTextRgb) {
        if (chipOpacity < 40) return chipTintRgb;
        int rgb = isLight(chipBaseRgb) && luminance(chipTintRgb) >= 150 ? lookTextRgb : chipTintRgb;
        return chipInk(chipBaseRgb, rgb, lookTextRgb);
    }

    static int chipIconColor(int chipBaseRgb, int chipOpacity, int chipTintRgb, int lookTextRgb) {
        if (chipOpacity < 40) return chipTintRgb;
        int rgb = chipTintRgb;
        if (isLight(chipBaseRgb)) {
            int r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, b = rgb & 255;
            int spread = Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b));
            if (spread < 28 && luminance(rgb) >= 150) rgb = lookTextRgb;
            else if (luminance(rgb) >= 155) rgb = mixRgb(rgb, 0, .38f);
        }
        return chipInk(chipBaseRgb, rgb, lookTextRgb);
    }

    private static int chipInk(int bg, int tint, int lookText) {
        if (LookMotif.contrastRatio(bg, tint) >= 4.5) return tint;
        return stateInk(bg, LookMotif.opaque(lookText)) & 0xffffff;
    }

    /**
     * Whether a chip bar or Quick Controls tile should inherit its dock/tile palette from a Look.
     * Explicit per-bar/per-chip looks always theme the bar; inherited TV chip_look themes the bar
     * when changed from the default glass/classic look, preserving classic Quick Controls colors out of the box.
     */
    static boolean usesLookTheme(String explicitLookId, String tvChipLookId) {
        if (explicitLookId != null && !explicitLookId.isEmpty()) return true;
        return tvChipLookId != null && !tvChipLookId.isEmpty()
                && !"glass".equals(tvChipLookId) && !"classic".equals(tvChipLookId);
    }

    /** Resolve the 24-bit dock panel backdrop RGB from explicit override, active Look, or built-in default. */
    static int dockRgb(String dockColorHex, String dockMode, boolean hasQuickControl,
            boolean themedLook, java.util.Map<String, Object> lookStyle) {
        if (Style.validColor(dockColorHex)) return rgb(dockColorHex); // its alpha is the dock opacity (ChipBar)
        if (themedLook && lookStyle != null && lookStyle.get("background") instanceof String) {
            String bg = (String) lookStyle.get("background");
            if (Style.validColor(bg)) return rgb(bg);
        }
        return hasQuickControl ? 0x0F1416 : ("panel".equals(dockMode) ? 0x0E131D : 0x0A0E16);
    }

    /** Resolve ARGB border stroke for a dock panel. */
    static int dockStrokeColor(int dockRgb, String dockMode, boolean hasQuickControl,
            boolean themedLook, java.util.Map<String, Object> lookStyle) {
        if (themedLook && lookStyle != null
                && !"none".equals(lookStyle.get("border"))
                && lookStyle.get("border_color") instanceof String) {
            String hex = (String) lookStyle.get("border_color");
            if (Style.validColor(hex)) {
                String bw = String.valueOf(lookStyle.get("border"));
                int alpha = "thick".equals(bw) ? 200 : "medium".equals(bw) ? 175 : 120;
                return Style.scaleAlpha(withAlpha(rgb(hex), alpha), Style.alpha(hex));
            }
        }
        boolean panel = "panel".equals(dockMode);
        return isLight(dockRgb)
                ? (hasQuickControl ? 0x24000000 : (panel ? 0x2C000000 : 0x1E000000))
                : (hasQuickControl ? 0x20FFFFFF : (panel ? 0x29FFFFFF : 0x1AFFFFFF));
    }

    /** Resolve ARGB ink color for dock panel title and embedded header clock. */
    static int dockHeaderInk(int dockRgb, boolean themedLook, java.util.Map<String, Object> lookStyle) {
        if (themedLook && LookMotif.isActive(lookStyle)) {
            LookMotif.MotifPalette p = LookMotif.MotifPalette.resolve(lookStyle, "#4FC3F7", true);
            if ("satsuma".equals(p.motif)) {
                return LookMotif.opaque(LookMotif.resolvePalette(lookStyle, p.primary, true).onA);
            }
            int plate = "index".equals(p.motif) ? p.caseBg : p.bg;
            return stateInk(LookMotif.opaque(plate), LookMotif.opaque(p.ink));
        }
        if (themedLook && lookStyle != null && lookStyle.get("title_color") instanceof String) {
            String hex = (String) lookStyle.get("title_color");
            if (Style.validColor(hex)) {
                int tc = rgb(hex);
                if (Math.abs(luminance(tc) - luminance(dockRgb)) >= 65) return withAlpha(tc, Style.alpha(hex));
            }
        }
        return isLight(dockRgb) ? 0xFF1A2024 : 0xFFDEE3E6;
    }

    /**
     * Resolve {fillArgb, inkArgb} for a Quick Controls tile. Explicit onColorHex always wins for lit tiles;
     * otherwise a themed Look supplies its chip_focus_background/text for lit tiles and
     * button_background/text for off tiles, with contrast guards against the dock surface.
     */
    static int[] quickControlTileColors(boolean lit, boolean unavailable, String onColorHex, int tintRgb,
            boolean themedLook, java.util.Map<String, Object> lookStyle) {
        return quickControlTileColors(lit, unavailable, onColorHex, tintRgb, 255, themedLook, lookStyle);
    }

    /** As above; tintAlpha is the chip colour's alpha. Every colour keeps its own alpha (255 for #RRGGBB). */
    // Test the actual foreground over its state fill, including foreground
    // opacity. Keep a readable custom color, otherwise use the stronger pole.
    static int stateInk(int fillArgb, int preferredArgb) {
        int bg = fillArgb & 0xffffff;
        int visible = over(bg, preferredArgb & 0xffffff, preferredArgb >>> 24);
        if (LookMotif.contrastRatio(bg, visible) >= 4.5) return preferredArgb;
        if (LookMotif.contrastRatio(bg, preferredArgb & 0xffffff) >= 4.5) return preferredArgb | 0xff000000;
        return LookMotif.contrastRatio(bg, 0xffffff) >= LookMotif.contrastRatio(bg, 0)
                ? 0xffffffff : 0xff000000;
    }

    static int[] quickControlTileColors(boolean lit, boolean unavailable, String onColorHex, int tintRgb, int tintAlpha,
            boolean themedLook, java.util.Map<String, Object> lookStyle) {
        int[] pair = tilePalette(lit, unavailable, onColorHex, tintRgb, tintAlpha, themedLook, lookStyle);
        if (!unavailable) pair[1] = stateInk(pair[0], pair[1]);
        return pair;
    }

    private static int[] tilePalette(boolean lit, boolean unavailable, String onColorHex, int tintRgb, int tintAlpha,
            boolean themedLook, java.util.Map<String, Object> lookStyle) {
        if (lit) {
            if (Style.validColor(onColorHex)) {
                int onRgb = rgb(onColorHex);
                int ink = isLight(onRgb) ? 0xFF003543 : 0xFFFFFFFF;
                return new int[]{withAlpha(onRgb, Style.alpha(onColorHex)), ink};
            }
            if (themedLook && lookStyle != null && lookStyle.get("chip_focus_background") instanceof String) {
                String bgHex = (String) lookStyle.get("chip_focus_background");
                if (Style.validColor(bgHex)) {
                    int onRgb = rgb(bgHex);
                    int inkRgb = isLight(onRgb) ? 0x003543 : 0xFFFFFF;
                    int inkAlpha = 255;
                    if (lookStyle.get("chip_focus_text_color") instanceof String) {
                        String inkHex = (String) lookStyle.get("chip_focus_text_color");
                        if (Style.validColor(inkHex)) {
                            int cand = rgb(inkHex);
                            if (Math.abs(luminance(cand) - luminance(onRgb)) >= 70) {
                                inkRgb = cand;
                                inkAlpha = Style.alpha(inkHex);
                            }
                        }
                    }
                    return new int[]{withAlpha(onRgb, Style.alpha(bgHex)), withAlpha(inkRgb, inkAlpha)};
                }
            }
            int ink = isLight(tintRgb) ? 0xFF003543 : 0xFFFFFFFF;
            return new int[]{withAlpha(tintRgb, tintAlpha), ink};
        }
        if (themedLook && lookStyle != null && lookStyle.get("button_background") instanceof String) {
            String offHex = (String) lookStyle.get("button_background");
            if (Style.validColor(offHex)) {
                int offRgb = rgb(offHex);
                int dockBg = (lookStyle.get("background") instanceof String
                        && Style.validColor(lookStyle.get("background")))
                        ? rgb((String) lookStyle.get("background")) : 0x0F1416;
                if (offRgb == dockBg) {
                    offRgb = isLight(dockBg) ? mixRgb(dockBg, 0x000000, .10f) : mixRgb(dockBg, 0xFFFFFF, .14f);
                }
                int inkRgb = isLight(offRgb) ? 0x1D1D20 : 0xDEE3E6;
                int inkAlpha = 255;
                if (lookStyle.get("button_text_color") instanceof String) {
                    String inkHex = (String) lookStyle.get("button_text_color");
                    if (Style.validColor(inkHex)) {
                        int cand = rgb(inkHex);
                        if (Math.abs(luminance(cand) - luminance(offRgb)) >= 65) {
                            inkRgb = cand;
                            inkAlpha = Style.alpha(inkHex);
                        }
                    }
                }
                return new int[]{Style.scaleAlpha(withAlpha(offRgb, unavailable ? 216 : 255), Style.alpha(offHex)),
                        Style.scaleAlpha(withAlpha(inkRgb, unavailable ? 153 : 255), inkAlpha)};
            }
        }
        return unavailable
                ? new int[]{0xD83A4246, 0x99BFC8CC}
                : new int[]{0xFF3A4246, 0xFFDEE3E6};
    }

    /** Resolve a high-contrast ARGB focus ring for a focused Quick Controls tile over its dock. */
    static int quickControlFocusRing(int fillArgb, int dockRgb, boolean themedLook, java.util.Map<String, Object> lookStyle) {
        int fillRgb = fillArgb & 0xFFFFFF;
        int ringRgb = 0xFFFFFF;
        int ringAlpha = 255;
        if (themedLook && lookStyle != null && lookStyle.get("chip_focus_border_color") instanceof String) {
            String hex = (String) lookStyle.get("chip_focus_border_color");
            if (Style.validColor(hex)) {
                ringRgb = rgb(hex);
                ringAlpha = Style.alpha(hex);
            }
        }
        if (Math.abs(luminance(ringRgb) - luminance(fillRgb)) < 55) {
            ringAlpha = 255;
            if (isLight(fillRgb)) {
                ringRgb = isLight(dockRgb) ? 0x0F1416 : 0x38BDF8;
            } else {
                ringRgb = 0xFFFFFF;
            }
        }
        return withAlpha(ringRgb, ringAlpha);
    }

    /** The ring a focused chip, tile or camera wears in the HUD: bold enough to find from the sofa. */
    static String hudFocusRing(Object focusRing) { return "large".equals(focusRing) ? "large" : "strong"; }

    /** Focus ring stroke width in px for a card button, chip, or Close HUD button. */
    static int focusStrokePx(String focusRing, int screenHeight, int basePx) {
        if ("strong".equals(focusRing)) return Math.max(basePx + 2, Math.round(screenHeight * .0050f));
        if ("large".equals(focusRing)) return Math.max(basePx + 4, Math.round(screenHeight * .0075f));
        return basePx;
    }

    /** Subtle focus scale lift when focus_ring is strong or large; 1.0 for normal. */
    static float focusScale(String focusRing, boolean chip) {
        if ("strong".equals(focusRing)) return chip ? 1.04f : 1.03f;
        if ("large".equals(focusRing)) return chip ? 1.07f : 1.05f;
        return 1f;
    }

    /** Opposite-contrast backing color for a double-contrast focus ring. */
    static int focusBackingColor(int ringArgb) {
        return isLight(ringArgb & 0xFFFFFF) ? 0xCC000000 : 0xCCFFFFFF;
    }

    /**
     * Pick a readable foreground RGB for non-Quick Controls card tiles (square/tile), preserving the
     * selected Look's text_color whenever it has sufficient contrast against the tile background.
     */
    static int cardTileTextColor(int chipBaseRgb, int lookTextRgb) {
        if (Math.abs(luminance(lookTextRgb) - luminance(chipBaseRgb)) >= 65) return lookTextRgb;
        return isLight(chipBaseRgb) ? 0x1D1D20 : 0xF8FAFC;
    }

    /** A half-height radius cuts through media, metrics and buttons on tall cards. */
    static String cardCorner(String corner, boolean requiresCard) {
        return "pill".equals(corner) && requiresCard ? "large" : corner;
    }

    /**
     * Resolve the fixed corner radius for card-style tiles (square/tile/quick_control) from the
     * resolved Look's chip_shape and corner tokens while keeping text legible inside multi-line tiles.
     */
    static float cardTileCornerRadius(String chipShape, String corner, int h, boolean quickControl, boolean themedLook) {
        if (quickControl) {
            if (!themedLook) return .012f * h;
            if ("rectangle".equals(chipShape) || "none".equals(corner)) return 0f;
            if ("small".equals(corner)) return .007f * h;
            if ("pill".equals(chipShape)) return .022f * h;
            return .012f * h;
        }
        if ("rectangle".equals(chipShape) || "none".equals(corner)) return 0f;
        if ("small".equals(corner)) return .007f * h;
        if ("pill".equals(chipShape)) return .026f * h;
        return .015f * h;
    }

    private static int clamp(int v) { return Math.max(0, Math.min(255, v)); }
}
