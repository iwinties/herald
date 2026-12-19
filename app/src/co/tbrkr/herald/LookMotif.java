package co.tbrkr.herald;

import java.util.*;

/**
 * Pure JVM portable geometry, color derivation, live-level mapping, motion specs,
 * and optional per-Look navigation for the 15 First-Set sculpted Looks.
 * Mirrors pro-worker/public/look-motif.mjs and tizen/receiver/core/LookMotif.cs.
 * Zero android.* imports so PureTest exercises the exact geometry on the host JVM.
 */
final class LookMotif {

    static final List<String> FIRST_SET_MOTIFS = Arrays.asList(
            "fanfare", "porcelain", "index", "canopy", "whisper",
            "stereo", "odeon", "koi", "departures", "aperture",
            "bonbon", "extra_life", "cutout", "louver", "form_club");

    private static final Map<String, String> DEFAULT_ARRANGEMENT = new LinkedHashMap<>();
    private static final Map<String, String> DEFAULT_SECONDARY = new LinkedHashMap<>();
    private static final Map<String, String> DEFAULT_BG = new LinkedHashMap<>();
    private static final Map<String, MotionSpec> MOTION_SPECS = new LinkedHashMap<>();
    private static final Map<String, Provider> EXTRA_PROVIDERS = new LinkedHashMap<>();

    private static final String DEFAULT_BTN_FOCUS = "#526579";
    private static final String DEFAULT_CHIP_FOCUS = "#283B4A";
    private static final String DEFAULT_BTN_BG = "#303A46";

    static {
        DEFAULT_ARRANGEMENT.put("fanfare", "column");
        DEFAULT_ARRANGEMENT.put("porcelain", "grid");
        DEFAULT_ARRANGEMENT.put("index", "column");
        DEFAULT_ARRANGEMENT.put("canopy", "grid");
        DEFAULT_ARRANGEMENT.put("whisper", "column");
        DEFAULT_ARRANGEMENT.put("stereo", "row");
        DEFAULT_ARRANGEMENT.put("odeon", "column");
        DEFAULT_ARRANGEMENT.put("koi", "column");
        DEFAULT_ARRANGEMENT.put("departures", "column");
        DEFAULT_ARRANGEMENT.put("aperture", "radial");
        DEFAULT_ARRANGEMENT.put("bonbon", "grid");
        DEFAULT_ARRANGEMENT.put("extra_life", "row");
        DEFAULT_ARRANGEMENT.put("cutout", "column");
        DEFAULT_ARRANGEMENT.put("louver", "column");
        DEFAULT_ARRANGEMENT.put("form_club", "row");

        DEFAULT_SECONDARY.put("fanfare", "#FF6458");
        DEFAULT_SECONDARY.put("porcelain", "#E06939");
        DEFAULT_SECONDARY.put("index", "#FF7749");
        DEFAULT_SECONDARY.put("canopy", "#FFAE63");
        DEFAULT_SECONDARY.put("whisper", "#AFA0EF");
        DEFAULT_SECONDARY.put("stereo", "#C78745");
        DEFAULT_SECONDARY.put("odeon", "#B59965");
        DEFAULT_SECONDARY.put("koi", "#52758A");
        DEFAULT_SECONDARY.put("departures", "#CD6831");
        DEFAULT_SECONDARY.put("aperture", "#C793FF");
        DEFAULT_SECONDARY.put("bonbon", "#FC8ACE");
        DEFAULT_SECONDARY.put("extra_life", "#74E9AE");
        DEFAULT_SECONDARY.put("cutout", "#FE765E");
        DEFAULT_SECONDARY.put("louver", "#82A1AB");
        DEFAULT_SECONDARY.put("form_club", "#EC5134");

        DEFAULT_BG.put("fanfare", "#101D33");
        DEFAULT_BG.put("porcelain", "#EEEADE");
        DEFAULT_BG.put("index", "#F9FBFF");
        DEFAULT_BG.put("canopy", "#103F31");
        DEFAULT_BG.put("whisper", "#14131F");
        DEFAULT_BG.put("stereo", "#30231E");
        DEFAULT_BG.put("odeon", "#102E32");
        DEFAULT_BG.put("koi", "#FAF2DE");
        DEFAULT_BG.put("departures", "#161918");
        DEFAULT_BG.put("aperture", "#141321");
        DEFAULT_BG.put("bonbon", "#482066");
        DEFAULT_BG.put("extra_life", "#19163B");
        DEFAULT_BG.put("cutout", "#FCF4D6");
        DEFAULT_BG.put("louver", "#10171C");
        DEFAULT_BG.put("form_club", "#F8EED8");

        MOTION_SPECS.put("fanfare", new MotionSpec("rays", 230, 0, "ray_fan"));
        MOTION_SPECS.put("porcelain", new MotionSpec("tile", 235, 0, "cap_settle"));
        MOTION_SPECS.put("index", new MotionSpec("row", 235, 0, "file_pull"));
        MOTION_SPECS.put("canopy", new MotionSpec("tile", 230, 0, "leaf_unfurl"));
        MOTION_SPECS.put("whisper", new MotionSpec("rail", 220, 0, "rail_open"));
        MOTION_SPECS.put("stereo", new MotionSpec("needle", 360, 0, "needle_swing"));
        MOTION_SPECS.put("odeon", new MotionSpec("none", 0, 0, "still"));
        MOTION_SPECS.put("koi", new MotionSpec("tail", 370, 0, "tail_flick"));
        MOTION_SPECS.put("departures", new MotionSpec("cell", 170, 13, "split_flap"));
        MOTION_SPECS.put("aperture", new MotionSpec("blades", 280, 0, "iris_step"));
        MOTION_SPECS.put("bonbon", new MotionSpec("tile", 310, 0, "candy_bounce"));
        MOTION_SPECS.put("extra_life", new MotionSpec("sprite", 240, 0, "sprite_hop"));
        MOTION_SPECS.put("cutout", new MotionSpec("row", 190, 0, "sticker_straighten"));
        MOTION_SPECS.put("louver", new MotionSpec("slat", 220, 0, "slat_open"));
        MOTION_SPECS.put("form_club", new MotionSpec("hero", 230, 0, "shape_banner"));
    }

    static { SecondSetMotifs.registerAll(); }

    static void register(String name, Provider provider) {
        EXTRA_PROVIDERS.put(name, provider);
        DEFAULT_ARRANGEMENT.put(name, provider.arrangement());
        DEFAULT_BG.put(name, rgbHex(provider.defaultBg()));
        DEFAULT_SECONDARY.put(name, rgbHex(provider.defaultAlt()));
        MOTION_SPECS.put(name, new MotionSpec("tile", 145, 0, "settle"));
    }

    static final class SecondPalette {
        final String motif;
        final int bg;
        final int bgArgb;
        final int alpha;
        final int opacityPct;
        final int accent;
        final int ink;
        final int mid;
        final int alt;
        final int primary;
        final int onA;
        final int onM;
        final int secondary;
        final int quiet;
        final int edge;
        final int deep;
        final int paper;
        final int selected;
        final boolean bgChanged;
        final boolean accentChanged;
        final boolean light;

        SecondPalette(String motif, int bg, int bgArgb, int alpha, int opacityPct,
                     int accent, int ink, int mid, int alt, int primary, int onA, int onM,
                     int secondary, int quiet, int edge, int deep, int paper, int selected,
                     boolean bgChanged, boolean accentChanged, boolean light) {
            this.motif = motif;
            this.bg = bg;
            this.bgArgb = bgArgb;
            this.alpha = alpha;
            this.opacityPct = opacityPct;
            this.accent = accent;
            this.ink = ink;
            this.mid = mid;
            this.alt = alt;
            this.primary = primary;
            this.onA = onA;
            this.onM = onM;
            this.secondary = secondary;
            this.quiet = quiet;
            this.edge = edge;
            this.deep = deep;
            this.paper = paper;
            this.selected = selected;
            this.bgChanged = bgChanged;
            this.accentChanged = accentChanged;
            this.light = light;
        }
    }

    interface Provider {
        int defaultBg();
        int defaultAccent();
        int defaultInk();
        int defaultMid();
        int defaultAlt();
        String arrangement();
        void buildCard(DrawList dl, SecondPalette p, Map<String, Object> style, LiveLevel lvl);
        void buildChip(DrawList dl, SecondPalette p, Map<String, Object> style, LiveLevel lvl);
        void buildDock(DrawList dl, SecondPalette p, Map<String, Object> style);
        void buildTile(DrawList dl, SecondPalette p, Map<String, Object> style, int slotIdx, boolean focused, LiveLevel lvl);
    }

    private static Integer pickAutoRgb(Object raw) {
        if (!(raw instanceof String) || "auto".equals(raw) || !Style.validColor(raw)) return null;
        return parseRgb(raw, 0);
    }

    static int argbByte(int rgb, int alpha) {
        int a = Math.max(0, Math.min(255, alpha));
        return (a << 24) | (rgb & 0xffffff);
    }

    static int opaque(int rgb) {
        return 0xff000000 | (rgb & 0xffffff);
    }

    static int mix(int a, int b, float ratio) {
        float t = Math.max(0f, Math.min(1f, ratio));
        int ar = (a >> 16) & 0xff, ag = (a >> 8) & 0xff, ab = a & 0xff;
        int br = (b >> 16) & 0xff, bg = (b >> 8) & 0xff, bb = b & 0xff;
        int r = Math.round(ar * (1f - t) + br * t);
        int g = Math.round(ag * (1f - t) + bg * t);
        int bl = Math.round(ab * (1f - t) + bb * t);
        return (Math.max(0, Math.min(255, r)) << 16)
                | (Math.max(0, Math.min(255, g)) << 8)
                | Math.max(0, Math.min(255, bl));
    }

    static double relativeLuminance(int rgb) {
        int[] ch = {(rgb >> 16) & 0xff, (rgb >> 8) & 0xff, rgb & 0xff};
        double[] w = {0.2126, 0.7152, 0.0722};
        double sum = 0.0;
        for (int i = 0; i < 3; i++) {
            double x = ch[i] / 255.0;
            sum += (x <= 0.04045 ? x / 12.92 : Math.pow((x + 0.055) / 1.055, 2.4)) * w[i];
        }
        return sum;
    }

    static double contrastRatio(int a, int b) {
        double la = relativeLuminance(a);
        double lb = relativeLuminance(b);
        return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
    }

    static int legible(int bg, int preferred, double target) {
        int rep = contrastRatio(bg, 0xffffff) >= contrastRatio(bg, 0x10151c) ? 0xffffff : 0x10151c;
        if (contrastRatio(bg, preferred) >= target) return preferred & 0xffffff;
        for (float f = 0.12f; f <= 0.99f; f += 0.08f) {
            int cand = mix(preferred, rep, f);
            if (contrastRatio(bg, cand) >= target) return cand;
        }
        return rep;
    }

    static SecondPalette resolvePalette(Map<String, Object> style, int fallbackAccent, boolean hud) {
        return resolvePalette(style, fallbackAccent, hud, null, null, null);
    }

    static SecondPalette resolvePalette(Map<String, Object> style, int fallbackAccent, boolean hud,
                                       Integer tileBg, Integer tileAccent, Integer tileText) {
        Map<String, Object> s = style != null ? style : Collections.emptyMap();
        String motifName = s.get("motif") instanceof String ? (String) s.get("motif") : "none";
        Provider provider = EXTRA_PROVIDERS.get(motifName);
        int defBg = provider != null ? provider.defaultBg() : 0x151b21;
        int defAccent = provider != null ? provider.defaultAccent() : 0x8ae1cf;
        int defInk = provider != null ? provider.defaultInk() : 0xf6f8fc;
        int defMid = provider != null ? provider.defaultMid() : 0x293337;
        int defAlt = provider != null ? provider.defaultAlt() : 0x9eacbc;

        int bg = tileBg != null ? (tileBg & 0xffffff) : parseRgb(s.get("background"), defBg);
        int opacityPct = s.get("opacity") instanceof Number
                ? Math.max(0, Math.min(100, ((Number) s.get("opacity")).intValue()))
                : 95;
        int alpha = Math.round(opacityPct * 255f / 100f);

        Integer explicitAccent = tileAccent != null ? Integer.valueOf(tileAccent & 0xffffff) : pickAutoRgb(s.get("motif_color"));
        Integer rawChipFocus = pickAutoRgb(s.get("chip_focus_background"));
        if (hud && "fringe".equals(motifName) && rawChipFocus != null && rawChipFocus.intValue() == 0xFFFAFF) {
            rawChipFocus = null;
        }
        Integer focusAccent = hud
                ? (rawChipFocus != null ? rawChipFocus : pickAutoRgb(s.get("button_focus_background")))
                : (pickAutoRgb(s.get("button_focus_background")) != null
                    ? pickAutoRgb(s.get("button_focus_background")) : pickAutoRgb(s.get("chip_focus_background")));
        Integer iconAccent = pickAutoRgb(s.get("icon_color"));
        int accent = explicitAccent != null ? explicitAccent
                : focusAccent != null ? focusAccent
                : iconAccent != null ? iconAccent
                : (fallbackAccent & 0xffffff);

        boolean bgChanged = bg != (defBg & 0xffffff);
        boolean accentChanged = accent != (defAccent & 0xffffff);

        Integer explicitText = tileText != null ? Integer.valueOf(tileText & 0xffffff)
                : (pickAutoRgb(s.get("title_color")) != null ? pickAutoRgb(s.get("title_color")) : pickAutoRgb(s.get("text_color")));
        int ink;
        if (tileText != null) {
            ink = legible(bg, tileText, 4.5);
        } else if (bgChanged) {
            ink = legible(bg, explicitText != null ? explicitText : defInk, 6.0);
        } else {
            ink = legible(bg, explicitText != null ? explicitText : defInk, 4.5);
        }

        Integer explicitSurface = pickAutoRgb(s.get("motif_surface_color"));
        Integer btnBg = pickAutoRgb(s.get("button_background"));
        boolean btnBgEdited = btnBg != null && btnBg != (defMid & 0xffffff) && btnBg != 0x303a46;
        int mid;
        if (explicitSurface != null) {
            mid = explicitSurface;
        } else if (btnBgEdited && !bgChanged) {
            mid = btnBg;
        } else if (bgChanged) {
            mid = mix(bg, ink, 0.13f);
        } else if (accentChanged) {
            mid = mix(bg, accent, 0.14f);
        } else {
            mid = defMid;
        }

        Integer explicitAlt = pickAutoRgb(s.get("motif_secondary_color"));
        int alt = explicitAlt != null ? explicitAlt : (accentChanged ? mix(accent, defAlt, 0.52f) : defAlt);

        int primary = legible(bg, accent, 3.8);
        Integer rawOnA = pickAutoRgb(hud ? s.get("chip_focus_text_color") : s.get("button_focus_text_color"));
        int onA = rawOnA != null && !bgChanged && !accentChanged && contrastRatio(accent, rawOnA) >= 4.5
                ? rawOnA : legible(accent, bg, 5.25);
        int onM = legible(mid, ink, 5.35);
        int secondary = mix(bg, ink, 0.79f);
        int quiet = mix(bg, ink, 0.31f);
        int edge = mix(bg, ink, 0.185f);
        int deep = mix(bg, 0x000000, 0.18f);
        int paper = mix(bg, 0xffffff, 0.26f);
        int selected = legible(mid, accent, 3.1);

        return new SecondPalette(
                motifName, bg, argbByte(bg, alpha), alpha, opacityPct,
                accent, ink, mid, alt, primary, onA, onM,
                secondary, quiet, edge, deep, paper, selected,
                bgChanged, accentChanged, relativeLuminance(bg) > 0.36);
    }

    // HA repeats the panel palette on each filled control. A tile with its
    // own background inherits the Look by name and omits the repeated motif.
    static boolean sharesPanelPalette(Map<String, Object> row, Map<?, ?> style) {
        if (style == null || !"quick_controls".equals(row.get("source"))
                || !"quick_control".equals(row.get("variant"))) return false;
        Object motif = style.get("motif");
        return motif instanceof String && !"none".equals(motif)
                && ((String) motif).replace('_', '-').equals(row.get("look"));
    }

    @SuppressWarnings("unchecked")
    static boolean isActive(Map<String, Object> style) {
        if (style == null) return false;
        Object m = style.get("motif");
        if (!(m instanceof String)) return false;
        String s = (String) m;
        return !"none".equals(s) && (FIRST_SET_MOTIFS.contains(s) || EXTRA_PROVIDERS.containsKey(s));
    }

    static String motifOf(Map<String, Object> style) {
        if (style == null) return "none";
        Object m = style.get("motif");
        return m instanceof String ? (String) m : "none";
    }

    static boolean isSecondSet(String motif) {
        return motif != null && EXTRA_PROVIDERS.containsKey(motif);
    }

    static boolean hasHero(String motif) {
        return "stereo".equals(motif) || "aperture".equals(motif) || "extra_life".equals(motif)
                || "form_club".equals(motif) || "koi".equals(motif) || "odeon".equals(motif);
    }

    static boolean heroShowsCaption(String motif) {
        return "stereo".equals(motif) || "aperture".equals(motif)
                || "extra_life".equals(motif) || "form_club".equals(motif);
    }

    static final int LOUVER_CLOSED_H = 66;
    static final int LOUVER_OPEN_EXTRA = 75;
    static final int LOUVER_OPEN_H = LOUVER_CLOSED_H + LOUVER_OPEN_EXTRA;
    static final int SPLIT_FLAP_MAX_CELLS = 6;
    static final int SPLIT_FLAP_DURATION_MS = 170;
    static final int SPLIT_FLAP_STAGGER_MS = 13;

    // [width, height, spacing] in 1080p units, shared with the study fixtures.
    // A radial gap also reserves the center for the selected instrument.
    static int[] panelMetrics(String motif, String layout, boolean focused) {
        if ("radial".equals(layout)) return new int[] { 70, 70, 68 };
        if ("grid".equals(layout))
            return "canopy".equals(motif) ? new int[] { 180, 148, 10 } : new int[] { 182, 151, 10 };
        if ("row".equals(layout))
            return "form_club".equals(motif) ? new int[] { 87, 110, 8 } : new int[] { 76, 110, 15 };
        switch (motif) {
            case "fanfare": return new int[] { 361, 71, 10 };
            case "index": return new int[] { 360, 83, 0 };
            case "koi": return new int[] { 364, 75, 1 };
            case "odeon": return new int[] { 346, 60, 3 };
            case "departures": return new int[] { 370, 76, 6 };
            case "cutout": return new int[] { 342, 71, 7 };
            case "whisper": return new int[] { 378, 86, 13 };
            case "louver": return new int[] { 378, focused ? LOUVER_OPEN_H : LOUVER_CLOSED_H, 2 };
            case "sidecar": return new int[] { 402, 76, 9 };
            case "thread": return new int[] { 386, 78, 6 };
            default: return new int[] { 374, 74, 8 };
        }
    }

    static float vuNeedleAngleDeg(int level) {
        int lv = Math.max(0, Math.min(100, level));
        return -90f + (lv - 50) * .91f;
    }

    static float extraLifeSpriteX(float w, int slotIdx, int pageSlots) {
        int slots = Math.max(1, Math.min(4, pageSlots));
        int local = Math.max(0, Math.min(slots - 1, Math.floorMod(slotIdx, 4)));
        if (slots == 1) return Math.max(12f, (w - 28.8f) * 0.5f);
        return (w - 28.8f) * .5f + (local - (slots - 1) * .5f) * (w * 91f / 349f);
    }

    static MotionSpec motionSpec(String motif) {
        MotionSpec sp = MOTION_SPECS.get(motif);
        return sp != null ? sp : new MotionSpec("none", 0, 0, "still");
    }

    static boolean resolveMotion(Map<String, Object> style, boolean reducedMotion) {
        return !reducedMotion && !"odeon".equals(motifOf(style))
                && !"still".equals(str(style, "motif_motion", "auto"));
    }

    // -------------------------------------------------------------------------
    // Portable Motion Engine (shared by Android views and PureTest JVM checks)
    // -------------------------------------------------------------------------

    static final class MotionPose {
        static final MotionPose IDENTITY = new MotionPose(null, 0f, 0f, 1f, 1f, 0f, 1f, 0.5f, 0.5f);
        final String part; // null = whole tile/view, else op part tag ("rays", "rail", "needle", "tail", "blades", "sprite", "hero")
        final float tx, ty;
        final float scaleX, scaleY;
        final float rotationDeg;
        final float alpha;
        final float originX, originY;

        MotionPose(String part, float tx, float ty, float scaleX, float scaleY,
                   float rotationDeg, float alpha, float originX, float originY) {
            this.part = part;
            this.tx = tx;
            this.ty = ty;
            this.scaleX = scaleX;
            this.scaleY = scaleY;
            this.rotationDeg = rotationDeg;
            this.alpha = Math.max(0f, Math.min(1f, alpha));
            this.originX = originX;
            this.originY = originY;
        }

        boolean isIdentity() {
            return Math.abs(tx) < 1e-4f && Math.abs(ty) < 1e-4f
                    && Math.abs(scaleX - 1f) < 1e-4f && Math.abs(scaleY - 1f) < 1e-4f
                    && Math.abs(rotationDeg) < 1e-4f && Math.abs(alpha - 1f) < 1e-4f;
        }
    }

    static float cubicBezier(float x1, float y1, float x2, float y2, float x) {
        if (x <= 0f) return 0f;
        if (x >= 1f) return 1f;
        float t = x;
        for (int i = 0; i < 6; i++) {
            float u = 1f - t;
            float bx = 3f * u * u * t * x1 + 3f * u * t * t * x2 + t * t * t;
            float dx = 3f * u * u * x1 + 6f * u * t * (x2 - x1) + 3f * t * t * (1f - x2);
            if (Math.abs(bx - x) < 1e-5f) break;
            if (Math.abs(dx) < 1e-5f) break;
            t = Math.max(0f, Math.min(1f, t - (bx - x) / dx));
        }
        float lo = 0f, hi = 1f;
        float u0 = 1f - t;
        float err = Math.abs((3f * u0 * u0 * t * x1 + 3f * u0 * t * t * x2 + t * t * t) - x);
        if (err > 1e-4f) {
            t = x;
            for (int i = 0; i < 12; i++) {
                float u = 1f - t;
                float bx = 3f * u * u * t * x1 + 3f * u * t * t * x2 + t * t * t;
                if (bx < x) lo = t;
                else hi = t;
                t = 0.5f * (lo + hi);
            }
        }
        float u = 1f - t;
        return 3f * u * u * t * y1 + 3f * u * t * t * y2 + t * t * t;
    }

    static float easeMotif(float t) {
        return cubicBezier(0.2f, 0.75f, 0.25f, 1.0f, t);
    }

    static float easeOut(float t) {
        return cubicBezier(0.0f, 0.0f, 0.58f, 1.0f, t);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float lerp3(float a, float b, float c, float e) {
        float clamped = Math.max(0f, Math.min(1f, e));
        if (clamped <= 0.5f) return lerp(a, b, clamped * 2f);
        return lerp(b, c, (clamped - 0.5f) * 2f);
    }

    /** Resting geometric offset/tilt applied to panel tiles even when motion is still or reduced. */
    static MotionPose restingTilePose(String motif, int slotIndex, boolean focused, boolean lookPanel) {
        if (!lookPanel || motif == null) return MotionPose.IDENTITY;
        if ("index".equals(motif)) {
            return new MotionPose(null, focused ? -7.5f : 7.5f, 0f, 1f, 1f, 0f, 1f, 0.5f, 0.5f);
        }
        if ("cutout".equals(motif)) {
            float rot = focused ? 0f : (Math.floorMod(slotIndex, 2) == 1 ? -1.5f : 1.5f);
            return new MotionPose(null, 0f, 0f, 1f, 1f, rot, 1f, 0.5f, 0.5f);
        }
        return MotionPose.IDENTITY;
    }

    /** Duration in ms for a focused tile/part motif animation on focus move or value change, or 0 if none. */
    static int tileMotionDurationMs(Map<String, Object> style, boolean reducedMotion,
                                    boolean focusMoved, boolean valueChanged) {
        if (!isActive(style) || !resolveMotion(style, reducedMotion)) return 0;
        String m = motifOf(style);
        if (isSecondSet(m)) return (focusMoved || valueChanged) ? 145 : 0;
        switch (m) {
            case "fanfare": return (focusMoved || valueChanged) ? 230 : 0;
            case "porcelain": return (focusMoved || valueChanged) ? 235 : 0;
            case "index": return (focusMoved || valueChanged) ? 235 : 0;
            case "canopy": return (focusMoved || valueChanged) ? 230 : 0;
            case "whisper": return focusMoved ? 220 : 0;
            case "bonbon": return (focusMoved || valueChanged) ? 310 : 0;
            case "cutout": return (focusMoved || valueChanged) ? 190 : 0;
            default: return 0;
        }
    }

    static MotionPose evaluateTileMotion(String motif, int slotIndex, float rawT) {
        float e = easeMotif(rawT);
        if (isSecondSet(motif)) {
            float sc = lerp(0.976f, 1f, e);
            float al = lerp(0.88f, 1f, e);
            return new MotionPose(null, 0f, 0f, sc, sc, 0f, al, 0.5f, 0.5f);
        }
        if (motif == null) return MotionPose.IDENTITY;
        switch (motif) {
            case "fanfare": {
                float sc = lerp3(0.4f, 1.09f, 1f, e);
                float rot = lerp3(-17f, 3f, 0f, e);
                return new MotionPose("rays", 0f, 0f, sc, sc, rot, 1f, 0f, 0.5f);
            }
            case "porcelain": {
                float sc = lerp3(0.964f, 1.01f, 1f, e);
                return new MotionPose(null, 0f, 0f, sc, sc, 0f, 1f, 0.5f, 0.5f);
            }
            case "index": {
                float tx = lerp(15f, 0f, e);
                return new MotionPose(null, tx, 0f, 1f, 1f, 0f, 1f, 0.5f, 0.5f);
            }
            case "canopy": {
                int q = Math.floorMod(slotIndex, 4);
                float ox = (q % 2 == 1) ? 0f : 1f;
                float oy = (q < 2) ? 1f : 0f;
                float sc = lerp(0.91f, 1f, e);
                float rot = lerp(-2f, 0f, e);
                return new MotionPose(null, 0f, 0f, sc, sc, rot, 1f, ox, oy);
            }
            case "whisper": {
                float sx = lerp(0.26f, 1f, e);
                return new MotionPose("rail", 0f, 0f, sx, 1f, 0f, 1f, 1f, 0.5f);
            }
            case "bonbon": {
                float sx = lerp3(1.035f, 0.98f, 1f, e);
                float sy = lerp3(0.92f, 1.035f, 1f, e);
                return new MotionPose(null, 0f, 0f, sx, sy, 0f, 1f, 0.5f, 0.5f);
            }
            case "cutout": {
                float tx = lerp(-3f, 0f, e);
                float ty = lerp(2f, 0f, e);
                float rot = lerp(-3f, 0f, e);
                return new MotionPose(null, tx, ty, 1f, 1f, rot, 1f, 0.5f, 0.5f);
            }
            default:
                return MotionPose.IDENTITY;
        }
    }

    /** Duration in ms for a hero instrument animation, or 0 if not triggered. */
    static int heroMotionDurationMs(Map<String, Object> style, boolean reducedMotion,
                                    boolean focusMoved, boolean levelChanged, boolean valueChanged) {
        if (!isActive(style) || !resolveMotion(style, reducedMotion)) return 0;
        String m = motifOf(style);
        switch (m) {
            case "stereo": return levelChanged ? 360 : 0;
            case "aperture": return (focusMoved || levelChanged || valueChanged) ? 280 : 0;
            case "koi": return (focusMoved || levelChanged || valueChanged) ? 370 : 0;
            case "extra_life": return focusMoved ? 240 : 0;
            case "form_club": return focusMoved ? 230 : 0;
            default: return 0;
        }
    }

    /**
     * Evaluate hero instrument part motion at raw progress {@code rawT} in [0..1].
     * paramA: stereo=startAngleDeltaDeg, aperture=startRotDeg (+13 closing / -13 opening), extra_life=startDx.
     * paramB: extra_life=hopHeight (positive design px).
     */
    static MotionPose evaluateHeroMotion(String motif, float rawT, float paramA, float paramB) {
        if (motif == null) return MotionPose.IDENTITY;
        switch (motif) {
            case "stereo": {
                float e = easeOut(rawT);
                float rot = lerp3(paramA, -paramA * (4f / 91f), 0f, e);
                return new MotionPose("needle", 0f, 0f, 1f, 1f, rot, 1f, 0.5f, 1f);
            }
            case "aperture": {
                float e = easeMotif(rawT);
                float rot = lerp(paramA, 0f, e);
                float sc = lerp(0.92f, 1f, e);
                return new MotionPose("blades", 0f, 0f, sc, sc, rot, 1f, 0.5f, 0.5f);
            }
            case "koi": {
                float e = easeMotif(rawT);
                float rot = lerp3(-13f, 17f, 0f, e);
                return new MotionPose("tail", 0f, 0f, 1f, 1f, rot, 1f, 0.5f, 0f);
            }
            case "extra_life": {
                float e = easeMotif(rawT);
                float tx = lerp3(paramA, paramA * (42f / 91f), 0f, e);
                float ty = lerp3(0f, -paramB, 0f, e);
                return new MotionPose("sprite", tx, ty, 1f, 1f, 0f, 1f, 0.5f, 0.5f);
            }
            case "form_club": {
                float e = easeMotif(rawT);
                float sc = lerp(0.36f, 1f, e);
                float rot = lerp(-8f, 0f, e);
                return new MotionPose("hero", 0f, 0f, sc, sc, rot, 1f, 0.5f, 0.5f);
            }
            default:
                return MotionPose.IDENTITY;
        }
    }

    static int cardActionMotionDurationMs(Map<String, Object> style, boolean reducedMotion) {
        return isActive(style) && resolveMotion(style, reducedMotion) ? 130 : 0;
    }

    static float evaluateCardActionScale(float rawT) {
        return lerp(0.965f, 1f, easeMotif(rawT));
    }

    static int statusChipPulseDurationMs(Map<String, Object> style, boolean reducedMotion) {
        return isActive(style) && resolveMotion(style, reducedMotion) ? 320 : 0;
    }

    static float evaluateStatusChipPulseScale(float rawT) {
        return lerp3(1f, 1.035f, 1f, easeMotif(rawT));
    }

    static int statusChipPartDurationMs(Map<String, Object> style, boolean reducedMotion,
                                        boolean levelChanged, boolean valueChanged) {
        if (!isActive(style) || !resolveMotion(style, reducedMotion)) return 0;
        String m = motifOf(style);
        switch (m) {
            case "stereo": return levelChanged ? 360 : 0;
            case "koi": return (levelChanged || valueChanged) ? 370 : 0;
            case "aperture": return (levelChanged || valueChanged) ? 280 : 0;
            default: return 0;
        }
    }

    static int louverMotionDurationMs(Map<String, Object> style, boolean reducedMotion, boolean focusMoved) {
        return "louver".equals(motifOf(style)) && resolveMotion(style, reducedMotion) && focusMoved ? 220 : 0;
    }

    static final class LouverSlatTransition {
        final float startOffsetY;
        final float startHeight;
        final float targetHeight;

        LouverSlatTransition(float startOffsetY, float startHeight, float targetHeight) {
            this.startOffsetY = startOffsetY;
            this.startHeight = startHeight;
            this.targetHeight = targetHeight;
        }

        boolean needsAnimation() {
            return Math.abs(startOffsetY) > 0.5f || Math.abs(startHeight - targetHeight) > 0.5f;
        }

        float offsetYAt(float rawT) {
            return lerp(startOffsetY, 0f, easeMotif(rawT));
        }

        float heightAt(float rawT) {
            return lerp(startHeight, targetHeight, easeMotif(rawT));
        }
    }

    /**
     * Plans a seamless zero-gap FLIP transition for Louver slats from their current visual tops and heights
     * (including mid-animation interruptions) to their new layout heights.
     */
    static LouverSlatTransition[] planLouverTransition(float[] curTops, float[] curHeights,
                                                       float[] targetHeights, float gap) {
        int n = Math.min(curTops.length, Math.min(curHeights.length, targetHeights.length));
        LouverSlatTransition[] out = new LouverSlatTransition[n];
        float targetY = 0f;
        for (int i = 0; i < n; i++) {
            float offset = curTops[i] - targetY;
            out[i] = new LouverSlatTransition(offset, curHeights[i], targetHeights[i]);
            targetY += targetHeights[i] + gap;
        }
        return out;
    }

    /**
     * Synchronizes default preset chrome colors when a user customizes Index's primary motif_color
     * or Whisper's background, without clobbering any explicit custom button/tile overrides.
     * Mirrors pro-worker/public/look-motif.mjs applyMotifStyleSync().
     */
    static Map<String, Object> applyStyleSync(Map<String, Object> style) {
        if (style == null || !isActive(style)) return style;
        String motif = motifOf(style);
        if ("index".equals(motif) && validHex(style.get("motif_color")) && !sameHex(style.get("motif_color"), "#244AD6")) {
            Map<String, Object> out = new LinkedHashMap<>(style);
            String pri = (String) out.get("motif_color");
            int priRgb = parseRgb(pri, 0x803AA6);
            String fg = rgbHex(readableOn(priRgb, null, 0x132967, 0xFFFFFF));
            if (sameHex(out.get("button_focus_background"), "#244AD6")) {
                out.put("button_focus_background", pri);
                out.put("button_focus_text_color", fg);
            }
            if (sameHex(out.get("chip_focus_background"), "#244AD6")) {
                out.put("chip_focus_background", pri);
                out.put("chip_focus_text_color", fg);
            }
            if (sameHex(out.get("icon_color"), "#244AD6")) out.put("icon_color", pri);
            if (sameHex(out.get("border_color"), "#244AD6")) out.put("border_color", pri);
            if (sameHex(out.get("chip_tooltip_border_color"), "#244AD6")) out.put("chip_tooltip_border_color", pri);
            if (sameHex(out.get("chip_tooltip_background"), "#132865") || sameHex(out.get("chip_tooltip_background"), "#172B66")) {
                out.put("chip_tooltip_background", rgbHex(mixRgb(priRgb, 0x080D1C, 0.54)));
            }
            if (sameHex(out.get("button_background"), "#E0E8FA")) {
                out.put("button_background", rgbHex(mixRgb(parseRgb(out.get("background"), 0xF9FBFF), priRgb, 0.14)));
            }
            return out;
        }
        if ("whisper".equals(motif) && validHex(style.get("background")) && !sameHex(style.get("background"), "#14131F")) {
            Map<String, Object> out = new LinkedHashMap<>(style);
            String bgHex = (String) out.get("background");
            int bgRgb = parseRgb(bgHex, 0x153732);
            String textOnBg = rgbHex(readableOn(bgRgb, null, 0x141820, 0xF8F6FF));
            if (sameHex(out.get("button_background"), "#14131F")) {
                out.put("button_background", bgHex);
                out.put("button_text_color", textOnBg);
            }
            if (sameHex(out.get("chip_tooltip_background"), "#14131F")) {
                out.put("chip_tooltip_background", bgHex);
                out.put("chip_tooltip_text_color", textOnBg);
            }
            if (sameHex(out.get("button_focus_text_color"), "#14131F")) {
                out.put("button_focus_text_color", rgbHex(readableOn(parseRgb(out.get("button_focus_background"), 0xD9CEFF), bgRgb, 0x10201C, 0xFFFFFF)));
            }
            if (sameHex(out.get("chip_focus_text_color"), "#14131F")) {
                out.put("chip_focus_text_color", rgbHex(readableOn(parseRgb(out.get("chip_focus_background"), 0xD9CEFF), bgRgb, 0x10201C, 0xFFFFFF)));
            }
            return out;
        }
        Provider meta = EXTRA_PROVIDERS.get(motif);
        if (meta != null) {
            SecondPalette palette = resolvePalette(style, meta.defaultAccent(), false);
            if (palette.bgChanged || palette.accentChanged) {
                Map<String, Object> out = new LinkedHashMap<>(style);
                if (sameHex(out.get("button_background"), rgbHex(meta.defaultMid()))) {
                    out.put("button_background", rgbHex(palette.mid));
                    out.put("button_text_color", rgbHex(palette.onM));
                }
                if (sameHex(out.get("button_focus_text_color"), rgbHex(meta.defaultBg()))) {
                    out.put("button_focus_text_color", rgbHex(palette.onA));
                }
                if (sameHex(out.get("chip_focus_text_color"), rgbHex(meta.defaultBg()))) {
                    out.put("chip_focus_text_color", rgbHex(palette.onA));
                }
                if (sameHex(out.get("title_color"), rgbHex(meta.defaultInk()))) {
                    out.put("title_color", rgbHex(palette.ink));
                }
                Object textCol = out.get("text_color");
                if (validHex(textCol) && contrastRatio(palette.bg, parseRgb(textCol, palette.ink)) < 4.5) {
                    out.put("text_color", rgbHex(palette.secondary));
                }
                return out;
            }
        }
        return style;
    }

    // -------------------------------------------------------------------------
    // Color helpers (identical math to look-motif.mjs)
    // -------------------------------------------------------------------------

    static boolean validHex(Object v) {
        if (!(v instanceof String)) return false;
        String s = (String) v;
        if ((s.length() != 7 && s.length() != 9) || s.charAt(0) != '#') return false;
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) return false;
        }
        return true;
    }

    static int parseRgb(Object v, int fallback) {
        if (!validHex(v)) return fallback & 0xFFFFFF;
        String s = (String) v;
        return Integer.parseInt(s.substring(s.length() - 6), 16) & 0xFFFFFF;
    }

    static String rgbHex(int rgb) {
        return String.format(Locale.ROOT, "#%06X", rgb & 0xFFFFFF);
    }

    static int argb(int rgb, float alpha01) {
        int a = Math.max(0, Math.min(255, Math.round(alpha01 * 255f)));
        return (a << 24) | (rgb & 0xFFFFFF);
    }

    static int luminanceRgb(int rgb) {
        int r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, b = rgb & 255;
        return (299 * r + 587 * g + 114 * b) / 1000;
    }

    static boolean isLightRgb(int rgb) {
        return luminanceRgb(rgb) >= 160;
    }

    static int mixRgb(int a, int b, double ratio) {
        double t = Math.max(0.0, Math.min(1.0, ratio));
        int ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        int br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        int r = (int) Math.round(ar + (br - ar) * t);
        int g = (int) Math.round(ag + (bg - ag) * t);
        int bl = (int) Math.round(ab + (bb - ab) * t);
        return ((Math.max(0, Math.min(255, r)) << 16)
                | (Math.max(0, Math.min(255, g)) << 8)
                | Math.max(0, Math.min(255, bl))) & 0xFFFFFF;
    }

    private static double relLum(int rgb) {
        int[] ch = { (rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255 };
        double[] w = { 0.2126, 0.7152, 0.0722 };
        double out = 0.0;
        for (int i = 0; i < 3; i++) {
            double v = ch[i] / 255.0;
            double lin = v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
            out += w[i] * lin;
        }
        return out;
    }

    static double contrastRgb(int a, int b) {
        double x = relLum(a) + 0.05;
        double y = relLum(b) + 0.05;
        return x >= y ? x / y : y / x;
    }

    static int readableOn(int bgRgb, Integer preferredRgb, int darkFallback, int lightFallback) {
        if (preferredRgb != null && contrastRgb(bgRgb, preferredRgb) >= 4.2) return preferredRgb;
        return contrastRgb(bgRgb, darkFallback) >= contrastRgb(bgRgb, lightFallback) ? darkFallback : lightFallback;
    }

    private static boolean sameHex(Object a, String b) {
        if (!validHex(a) || !validHex(b)) return false;
        String sa = (String) a;
        return sa.substring(sa.length() - 6).equalsIgnoreCase(b.substring(b.length() - 6));
    }

    private static String str(Map<String, Object> map, String key, String fallback) {
        if (map == null) return fallback;
        Object v = map.get(key);
        return v instanceof String ? (String) v : fallback;
    }

    private static int integer(Map<String, Object> map, String key, int fallback) {
        if (map == null) return fallback;
        Object v = map.get(key);
        return v instanceof Number ? ((Number) v).intValue() : fallback;
    }

    // -------------------------------------------------------------------------
    // Palette & Live Level
    // -------------------------------------------------------------------------

    static final class MotionSpec {
        final String target;
        final int durationMs;
        final int staggerMs;
        final String kind;

        MotionSpec(String target, int durationMs, int staggerMs, String kind) {
            this.target = target;
            this.durationMs = durationMs;
            this.staggerMs = staggerMs;
            this.kind = kind;
        }
    }

    static final class MotifPalette {
        final String motif;
        final int bg;
        final boolean bgChanged;
        final float bgAlpha;
        final int opacityPct;
        final boolean lightBg;
        final int ink, bodyInk;
        final int primary, secondary, surface, border;
        final int onPrimary, onSecondary;
        final int focusBg, focusInk, focusBorder;
        final int btnBg, btnInk, btnFocusBg, btnFocusInk;
        final int gradTop, gradBot;
        final int caseBg, folderBack;
        final int[] folderTabs;
        final int[] irisBlades;
        final int[] cutoutStickers;
        final int[] formColors;

        private MotifPalette(
                String motif, int bg, boolean bgChanged, float bgAlpha, int opacityPct, boolean lightBg,
                int ink, int bodyInk, int primary, int secondary, int surface, int border,
                int onPrimary, int onSecondary, int focusBg, int focusInk, int focusBorder,
                int btnBg, int btnInk, int btnFocusBg, int btnFocusInk,
                int gradTop, int gradBot, int caseBg, int folderBack,
                int[] folderTabs, int[] irisBlades, int[] cutoutStickers, int[] formColors) {
            this.motif = motif;
            this.bg = bg;
            this.bgChanged = bgChanged;
            this.bgAlpha = bgAlpha;
            this.opacityPct = opacityPct;
            this.lightBg = lightBg;
            this.ink = ink;
            this.bodyInk = bodyInk;
            this.primary = primary;
            this.secondary = secondary;
            this.surface = surface;
            this.border = border;
            this.onPrimary = onPrimary;
            this.onSecondary = onSecondary;
            this.focusBg = focusBg;
            this.focusInk = focusInk;
            this.focusBorder = focusBorder;
            this.btnBg = btnBg;
            this.btnInk = btnInk;
            this.btnFocusBg = btnFocusBg;
            this.btnFocusInk = btnFocusInk;
            this.gradTop = gradTop;
            this.gradBot = gradBot;
            this.caseBg = caseBg;
            this.folderBack = folderBack;
            this.folderTabs = folderTabs;
            this.irisBlades = irisBlades;
            this.cutoutStickers = cutoutStickers;
            this.formColors = formColors;
        }

        static MotifPalette resolve(Map<String, Object> style, String fallbackAccent, boolean hud) {
            String motif = motifOf(style);
            int bg = parseRgb(style != null ? style.get("background") : null, 0x101D33);
            int opacityPct = Math.max(0, Math.min(100, integer(style, "opacity", 95)));
            float bgAlpha = opacityPct / 100f;
            boolean lightBg = isLightRgb(bg);
            int titleRgb = parseRgb(style != null ? style.get("title_color") : null, lightBg ? 0x141C26 : 0xFFFFFF);
            int textRgb = parseRgb(style != null ? style.get("text_color") : null, lightBg ? 0x263240 : 0xE6EEF8);
            int ink = readableOn(bg, titleRgb, 0x141B24, 0xFFFDF8);
            int bodyInk = readableOn(bg, textRgb, 0x24303C, 0xEAF0FA);
            int accentFallback = parseRgb(fallbackAccent, 0x4FC3F7);

            Object rawMotif = style != null ? style.get("motif_color") : null;
            Object rawChipFocus = style != null ? style.get("chip_focus_background") : null;
            Object rawBtnFocus = style != null ? style.get("button_focus_background") : null;
            Object rawIcon = style != null ? style.get("icon_color") : null;
            Object rawBorder = style != null ? style.get("border_color") : null;
            Object rawBtnBg = style != null ? style.get("button_background") : null;

            Integer explicitMotif = validHex(rawMotif) ? parseRgb(rawMotif, 0) : null;
            Integer explicitChipFocus = validHex(rawChipFocus) && !sameHex(rawChipFocus, DEFAULT_CHIP_FOCUS)
                    ? parseRgb(rawChipFocus, 0) : null;
            Integer explicitBtnFocus = validHex(rawBtnFocus) && !sameHex(rawBtnFocus, DEFAULT_BTN_FOCUS)
                    ? parseRgb(rawBtnFocus, 0) : null;
            Integer explicitIcon = validHex(rawIcon) ? parseRgb(rawIcon, 0) : null;
            Integer explicitBorder = validHex(rawBorder) ? parseRgb(rawBorder, 0) : null;

            int primary;
            if (explicitMotif != null) primary = explicitMotif;
            else if (hud && explicitChipFocus != null) primary = explicitChipFocus;
            else if (explicitBtnFocus != null) primary = explicitBtnFocus;
            else if (explicitChipFocus != null) primary = explicitChipFocus;
            else if (explicitIcon != null) primary = explicitIcon;
            else primary = accentFallback;

            Object rawSec = style != null ? style.get("motif_secondary_color") : null;
            int secondary;
            if (validHex(rawSec)) {
                secondary = parseRgb(rawSec, 0);
            } else if (DEFAULT_SECONDARY.containsKey(motif) && explicitMotif == null) {
                secondary = parseRgb(DEFAULT_SECONDARY.get(motif), primary);
            } else {
                secondary = mixRgb(primary, lightBg ? 0x33222D : 0xFFF6DC, 0.35);
            }

            String defBg = DEFAULT_BG.get(motif);
            boolean bgChanged = defBg != null && !sameHex(style != null ? style.get("background") : null, defBg);

            Object rawSurf = style != null ? style.get("motif_surface_color") : null;
            int surface;
            if (validHex(rawSurf)) {
                surface = parseRgb(rawSurf, 0);
            } else if (!bgChanged && !"whisper".equals(motif) && validHex(rawBtnBg)
                    && !sameHex(rawBtnBg, DEFAULT_BTN_BG) && parseRgb(rawBtnBg, bg) != bg) {
                surface = parseRgb(rawBtnBg, bg);
            } else {
                surface = mixRgb(bg, lightBg ? 0x000000 : 0xFFFFFF, lightBg ? 0.11 : 0.16);
            }

            int focusBg = explicitChipFocus != null ? explicitChipFocus : primary;
            Object rawFocusInk = style != null ? style.get("chip_focus_text_color") : null;
            int focusInk = readableOn(focusBg, validHex(rawFocusInk) ? parseRgb(rawFocusInk, 0) : null,
                    mixRgb(bg, 0x080D14, 0.5), 0xFFFFFF);
            Object rawFocusBorder = style != null ? style.get("chip_focus_border_color") : null;
            int focusBorder = validHex(rawFocusBorder) ? parseRgb(rawFocusBorder, primary) : primary;

            int btnBg = (!bgChanged && validHex(rawBtnBg) && !sameHex(rawBtnBg, DEFAULT_BTN_BG))
                    ? parseRgb(rawBtnBg, surface) : surface;
            Object rawBtnInk = style != null ? style.get("button_text_color") : null;
            int btnInk = readableOn(btnBg, validHex(rawBtnInk) ? parseRgb(rawBtnInk, bodyInk) : bodyInk, 0x161E26, 0xFFFFFF);
            int btnFocusBg = explicitBtnFocus != null ? explicitBtnFocus : primary;
            Object rawBtnFocusInk = style != null ? style.get("button_focus_text_color") : null;
            int btnFocusInk = readableOn(btnFocusBg, validHex(rawBtnFocusInk) ? parseRgb(rawBtnFocusInk, 0) : null, bg, 0xFFFFFF);

            int onPrimary = readableOn(primary, btnFocusInk, mixRgb(bg, 0x080E18, 0.4), 0xFFFFFF);
            int onSecondary = readableOn(secondary, null, 0x161412, 0xFFFFFF);
            int border = (!bgChanged && explicitBorder != null && !sameHex(rawBorder, "#FFFFFF"))
                    ? explicitBorder : mixRgb(bg, primary, lightBg ? 0.38 : 0.46);

            int gradTop = mixRgb(bg, 0xFFFFFF, lightBg ? 0.45 : 0.13);
            int gradBot = mixRgb(bg, 0x000000, lightBg ? 0.08 : 0.24);
            int caseBg = mixRgb(primary, 0x080D1C, 0.54);
            int folderBack = mixRgb(primary, bg, 0.42);
            int[] folderTabs = {
                    mixRgb(primary, bg, 0.36),
                    mixRgb(primary, bg, 0.56),
                    mixRgb(primary, bg, 0.80),
                    mixRgb(primary, bg, 0.68)
            };
            int[] irisBlades = new int[8];
            for (int b = 0; b < 8; b++) {
                double t = b / 7.0;
                int baseBlade = mixRgb(secondary, primary, t);
                irisBlades[b] = (b % 3 == 1) ? mixRgb(baseBlade, bg, 0.25) : baseBlade;
            }
            int[] cutoutStickers = {
                    secondary,
                    mixRgb(0xADCAFF, bg, 0.10),
                    mixRgb(0xFFACD1, secondary, 0.12),
                    mixRgb(0xDAEF74, bg, 0.08)
            };
            int[] formColors = {
                    (explicitMotif != null && luminanceRgb(primary) > 70) ? primary : 0xF9BB28,
                    0x6386F9,
                    secondary,
                    0x299F73
            };

            return new MotifPalette(motif, bg, bgChanged, bgAlpha, opacityPct, lightBg,
                    ink, bodyInk, primary, secondary, surface, border, onPrimary, onSecondary,
                    focusBg, focusInk, focusBorder, btnBg, btnInk, btnFocusBg, btnFocusInk,
                    gradTop, gradBot, caseBg, folderBack, folderTabs, irisBlades, cutoutStickers, formColors);
        }
    }

    // Coordinates are local to the artwork. A zero icon position means that
    // the illustration takes its place. No label or state is baked into it.
    static final class Face {
        int w, h, ix, iy, glyphSize, x, y, end, size, vx, vy, right, valueSize;
        int ink, value, icon;
        boolean centered, inlineMeter, showName = true, showValue = true;

        Face(int width, int height, int text, int state, int glyph) {
            w = width; h = height;
            ix = 37; iy = y = vy = h / 2;
            glyphSize = 30; size = 23; valueSize = 25;
            x = 75; vx = 182; right = 266;
            ink = text; value = state; icon = glyph;
        }

        void finish() {
            end = vx - 5;
            ink = opaque(ink); value = opaque(value); icon = opaque(icon);
        }
    }

    static Face statusFace(Map<String, Object> style, String accentHex) {
        MotifPalette p = MotifPalette.resolve(style, accentHex, true);
        String m = p.motif;
        SecondPalette q = EXTRA_PROVIDERS.containsKey(m) ? resolvePalette(style, p.primary, true) : null;
        int ink = q == null ? p.ink : q.ink;
        int primary = q == null ? p.primary : q.primary;
        Face b = new Face(288, 84, ink, primary, primary);
        boolean illustrated = false;
        switch (m) {
            case "fanfare": b.ix = 30; b.vx = 161; b.right = 235; b.icon = p.onPrimary; break;
            case "porcelain": b.ix = 44; b.x = 88; b.glyphSize = 26; b.icon = p.onPrimary; b.value = ink; b.inlineMeter = true; break;
            case "index": b.iy = b.y = b.vy = 54; b.x = 66; break;
            case "whisper": b.ix = 30; b.x = 55; b.vx = 132; b.right = 198; b.size = 20; break;
            case "stereo": illustrated = true; b.ix = 136; b.right = 253; b.inlineMeter = true; break;
            case "odeon": illustrated = true; b.ix = 100; b.right = 253; break;
            case "koi": case "aperture": illustrated = true; b.ix = 100; b.inlineMeter = true; break;
            case "canopy": case "bonbon": case "louver": illustrated = true; b.ix = 84; break;
            case "extra_life": b.iy = b.y = b.vy = 35; b.inlineMeter = true; break;
            case "cutout": illustrated = true; b.ix = 84; b.ink = b.value = legible(p.cutoutStickers[3], ink, 4.5); break;
            case "form_club": b.ix = 42; b.x = 87; b.icon = legible(p.formColors[0], ink, 3.0); b.value = ink; break;
            case "thread": b.x = 66; b.value = ink; b.inlineMeter = true; break;
            case "sidecar": b.ix = 38; b.x = 96; b.icon = q.onA; b.value = ink; break;
            case "proof": b.ix = 32; b.x = 65; b.vx = 192; b.icon = b.value = ink; break;
            case "lowlight": illustrated = true; b.ix = 84; b.inlineMeter = true; break;
            case "bookmark": b.iy = 29; b.ix = 36; b.x = 85; b.icon = q.onA; break;
            case "selvedge": b.x = 85; b.icon = q.onA; break;
            case "mist": b.ix = 40; b.x = 85; b.value = ink; break;
            case "reserve": b.ix = 36; b.x = 85; b.glyphSize = 22; b.icon = q.onA; break;
            case "cove": b.iy = b.y = b.vy = 37; b.inlineMeter = true; break;
            case "sprint": b.vx = 195; b.right = 253; b.value = q.onA; break;
            case "cobalt": b.ix = 43; b.x = 82; b.icon = legible(q.accent, q.bg, 3.0); b.value = ink; break;
            case "halftone": b.x = 63; b.vx = 157; b.right = 213; break;
            case "satsuma": b.ix = 34; b.x = 85; b.icon = q.onA; break;
        }
        if (illustrated) {
            b.glyphSize = 25;
            b.icon = b.ink;
            b.x = b.ix + 20;
            b.vx = 198;
            b.size = 20;
        }
        b.valueSize = Math.min(27, (int)Math.round((b.right - b.vx) / 2.7));
        b.finish();
        if ("stereo".equals(m)) {
            b.centered = true;
            b.y = 28; b.vy = 56; b.vx = b.x; b.end = b.right; b.valueSize = 24;
        }
        return b;
    }

    // The plate is drawn in design pixels. Keep copy and actions clear of its
    // ornament, including previews whose artwork is sampled at half resolution.
    static int[] cardInsets(String motif, int width, int padX, int padY, int scale) {
        int left = 0, top = 0, right = 0;
        switch (motif) {
            case "fanfare": left = 22; top = 21; right = 150; break;
            case "porcelain": right = 98; break;
            case "index": top = 34; right = 90; break;
            case "canopy": right = 157; break;
            case "whisper": right = 83; break;
            case "stereo": left = 26; right = 205; break;
            case "odeon": left = 25; right = 178; break;
            case "koi": right = 160; break;
            case "departures": right = 80; break;
            case "aperture": right = 144; break;
            case "bonbon": right = 143; break;
            case "extra_life": right = 122; break;
            case "cutout": right = 113; break;
            case "louver": top = 31; right = 116; break;
            case "form_club": right = 152; break;
            case "sidecar": left = 130; break;
            case "proof": top = 66; break;
            case "lowlight": right = 124; break;
            case "bookmark": right = 118; break;
            case "selvedge": left = 96; break;
            case "mist": left = 117; break;
            case "terrazzo": left = 32; top = 32; right = 32; break;
            case "reserve": left = 100; break;
            case "cove": left = 56; right = 94; break;
            case "sprint": top = 52; right = 122; break;
            case "halftone": top = 52; right = 164; break;
        }
        return new int[] {
            Math.max(padX, Math.min(left * scale, width * 30 / 100)),
            Math.max(padY, top * scale),
            Math.max(padX, Math.min(right * scale, width * 36 / 100))
        };
    }

    static Face controlFace(Map<String, Object> style, String accentHex, int index, boolean focused,
                            boolean meter, String arrangement) {
        MotifPalette p = MotifPalette.resolve(style, accentHex, true);
        String m = p.motif;
        SecondPalette q = EXTRA_PROVIDERS.containsKey(m) ? resolvePalette(style, p.primary, true) : null;
        int ink = focused ? p.focusInk : p.ink;
        int glyph = ink;
        if (q != null) {
            ink = q.ink;
            glyph = q.primary;
            if (focused) {
                switch (m) {
                    case "fringe": ink = glyph = legible(q.ink, q.bg, 5.0); break;
                    case "proof": case "selvedge": case "mist": case "terrazzo":
                    case "sprint": case "cobalt": case "halftone": case "satsuma":
                        ink = glyph = q.onA; break;
                    case "lowlight": case "bookmark": ink = q.onM; break;
                    case "thread": case "reserve": ink = q.primary; break;
                }
            } else {
                switch (m) {
                    case "mist": ink = legible(q.paper, q.ink, 4.5); glyph = legible(q.paper, q.accent, 3.2); break;
                    case "selvedge": case "cove": case "sprint": case "fringe": case "satsuma":
                        ink = glyph = q.onM; break;
                    case "thread": case "reserve": glyph = q.secondary; break;
                }
            }
        }
        Face b = new Face(374, 74, ink, ink, glyph);
        b.ix = 36; b.glyphSize = 32; b.size = b.valueSize = 24; b.vx = 239; b.right = 351;
        switch (m) {
            case "fanfare": b.vx -= 21; b.right -= 21; break;
            case "odeon": b.vx -= 21; b.right -= 21;
                b.value = focused ? p.focusInk : legible(p.surface, p.primary, 4.5); break;
            case "thread": b.ix = 67; b.x = 103; break;
            case "sidecar": b.w = 402; b.h = 76; b.ix = 37; b.x = 105; b.icon = focused ? q.onA : q.onM;
                if (focused) b.value = q.primary; break;
            case "lowlight": if (meter) b.ix = 0; break;
            case "proof": b.ix = 0; break;
            case "bookmark": b.ix = 29; b.glyphSize = 26; b.icon = focused ? q.onA : q.onM; break;
            case "reserve": b.ix = 29; b.glyphSize = 26; if (focused) b.icon = q.onA; break;
            case "cobalt": b.icon = focused ? legible(q.bg, q.accent, 3.0) : q.onM; break;
            case "halftone": b.vx -= 30; b.right -= 30; break;
            case "sprint": b.vx = 253; b.right = 347; b.value = focused ? q.primary : q.onA; break;
            case "index":
                b.w = 360; b.h = 83; b.x = 66; b.vx = 242; b.right = 340; b.iy = b.y = b.vy = 56;
                b.icon = b.ink = legible(focused ? p.bg : p.folderTabs[index % 4], p.ink, 4.5);
                b.value = focused ? p.focusInk : b.ink;
                break;
            case "porcelain":
                b.ink = b.value = legible(focused ? mixRgb(p.bg, p.primary, .12) : p.bg, p.ink, 4.5);
                b.icon = legible(focused ? mixRgb(p.primary, 0xFFFFFF, .1) : p.bg, focused ? p.focusInk : p.ink, 3.0);
                break;
            case "canopy": case "bonbon":
                b.value = focused ? p.focusInk : legible(p.surface, p.primary, 4.5);
                break;
            case "extra_life": b.ink = focused ? legible(p.bg, p.primary, 4.5) : p.ink; break;
            case "whisper": b.w = 378; b.h = 86; b.iy = b.y = b.vy = 43;
                b.ix = 335; b.x = 30; b.vx = 156; b.right = 221;
                b.ink = p.ink; b.value = p.primary; b.showName = b.showValue = focused; break;
            case "louver": b.ix = 46; b.x = 83; b.showValue = focused;
                if (focused) { b.h = LOUVER_OPEN_H; b.iy = b.y = b.vy = 42; b.size = 30; b.valueSize = 30; }
                else { b.h = LOUVER_CLOSED_H; b.iy = b.y = b.vy = 33; }
                break;
            case "stereo": b.ink = focused ? p.primary : p.ink;
                b.icon = legible(focused ? p.focusBg : p.surface, p.focusInk, 3.0); break;
            case "koi":
                b.ix = 34; b.ink = p.ink; b.value = focused ? legible(p.bg, p.primary, 4.5) : p.ink;
                b.icon = legible(focused ? p.focusBg : p.surface, focused ? p.focusInk : p.ink, 3.0); break;
            case "departures": b.x = 59; b.vx = 212; b.right = 357; b.size = 22;
                b.ink = p.ink; b.value = b.icon = focused ? p.primary : p.ink; break;
            case "cutout": b.ix = 67; b.x = 96;
                b.ink = b.icon = b.value = legible(p.cutoutStickers[index % 4], p.ink, 4.5); break;
            case "form_club": b.ink = focused ? p.bg : p.ink;
                b.icon = legible(p.formColors[index % 4], p.ink, 3.0); break;
        }
        b.finish();
        if ("grid".equals(arrangement)) {
            b.w = 180; b.h = 148; b.ix = 40; b.iy = b.vy = 42;
            b.x = 20; b.y = 113; b.end = 164; b.vx = 66; b.right = 164;
            b.size = 25; b.valueSize = 22;
            switch (m) {
                case "cobalt": b.ix = 44; b.iy = b.vy = 43; b.glyphSize = 32; break;
                case "mist": b.ix = 42; b.iy = b.vy = 45; b.y = 105; break;
                case "cove": b.y = 88; break;
                case "porcelain": b.ix = 46; b.iy = b.vy = 54; b.vx = 86; b.y = 119; b.end = 139; b.size = 23; break;
                case "canopy": case "bonbon":
                    b.ix = 90; b.iy = 43; b.glyphSize = 37; b.x = b.vx = 10; b.end = b.right = 170;
                    b.centered = true; b.y = 84; b.vy = 117; break;
            }
        } else if ("row".equals(arrangement) || "radial".equals(arrangement)) {
            boolean radial = "radial".equals(arrangement);
            b.w = radial ? 70 : 88; b.h = radial ? 70 : 116;
            b.ix = b.w / 2; b.iy = radial ? 35 : 32; b.x = 3; b.end = b.w - 3;
            b.y = 97; b.iy = "form_club".equals(m) ? 41 : 36; b.size = 18; b.centered = true; b.showName = !radial; b.showValue = false;
        }
        return b;
    }

    // Preserve the clock and long panel names alongside the printed corners and header ornaments.
    static int headerInset(String motif, int width, boolean right) {
        switch (motif) {
            case "halftone": return right ? Math.round(Math.max(10f, Math.min(14f, width * .028f)) * 8) + 12 : 0;
            case "thread": return right ? 0 : Math.round(width * .075f) + 9;
            case "terrazzo": return 16;
            case "proof": return right ? 52 : 0;
            case "selvedge": return right ? 56 : 0;
            case "porcelain": return right ? 98 : 0;
            case "departures": return right ? 118 : 0;
            case "canopy": return right ? 82 : 0;
            case "bonbon": return right ? 64 : 0;
            default: return 0;
        }
    }

    static final class LiveLevel {
        final int level;
        final boolean hasLevel;
        final boolean idle;

        // An on/off state has a visual level but no numeric instrument.
        final boolean hasMeter;

        LiveLevel(int level, boolean hasLevel, boolean idle) {
            this(level, hasLevel, idle, true);
        }

        LiveLevel(int level, boolean hasLevel, boolean idle, boolean metered) {
            this.level = Math.max(0, Math.min(100, level));
            this.hasLevel = hasLevel;
            this.hasMeter = hasLevel && metered;
            this.idle = idle;
        }

        static LiveLevel idleDefault() {
            return new LiveLevel(50, false, true);
        }

        static LiveLevel fromMeterOrState(Double value, Double min, Double max, String state) {
            if (value != null && Double.isFinite(value)) {
                double lo = min != null ? min : 0.0;
                double hi = max != null ? max : 100.0;
                double frac = hi > lo ? (value - lo) / (hi - lo) : 0.0;
                return new LiveLevel((int) Math.round(Math.max(0.0, Math.min(1.0, frac)) * 100.0), true, false);
            }
            if ("on".equals(state)) return new LiveLevel(100, true, false, false);
            if ("off".equals(state)) return new LiveLevel(0, true, false, false);
            return idleDefault();
        }
    }

    // -------------------------------------------------------------------------
    // Optional per-Look / radial / paged navigation
    // -------------------------------------------------------------------------

    static final class ControlsNav {
        final boolean optedIn;
        final String mode;
        final String arrangement;
        final int pageSize;
        final boolean holdToAdjust;

        ControlsNav(boolean optedIn, String mode, String arrangement, int pageSize, boolean holdToAdjust) {
            this.optedIn = optedIn;
            this.mode = mode;
            this.arrangement = arrangement;
            this.pageSize = pageSize;
            this.holdToAdjust = holdToAdjust;
        }
    }

    static final class PageSlice {
        final int page, pageCount, start, end, localIndex;

        PageSlice(int page, int pageCount, int start, int end, int localIndex) {
            this.page = page;
            this.pageCount = pageCount;
            this.start = start;
            this.end = end;
            this.localIndex = localIndex;
        }
    }

    static final class NavStep {
        final int index;
        final boolean pageChanged;
        final String action; // null | "step_up" | "step_down" | "exit"

        NavStep(int index, boolean pageChanged, String action) {
            this.index = index;
            this.pageChanged = pageChanged;
            this.action = action;
        }
    }

    static ControlsNav resolveNav(String layout, Map<String, Object> style) {
        String navOpt = str(style, "motif_navigation", "default");
        String mode = ("look".equals(layout) || "radial".equals(layout) || "paged".equals(layout))
                ? layout
                : ("look".equals(navOpt) || "radial".equals(navOpt) || "paged".equals(navOpt))
                ? navOpt : "default";
        if ("default".equals(mode)) {
            String arr = "grid".equals(layout) ? "grid" : "column".equals(layout) ? "column" : "row";
            return new ControlsNav(false, "default", arr, 0, "grid".equals(layout));
        }
        if ("radial".equals(mode)) {
            return new ControlsNav(true, "radial", "radial", 4, true);
        }
        String motif = motifOf(style);
        String defaultArr = isActive(style)
                ? DEFAULT_ARRANGEMENT.getOrDefault(motif, "grid")
                : ("column".equals(layout) ? "column" : "row".equals(layout) ? "row" : "grid");
        if ("paged".equals(mode)) {
            String arr = "radial".equals(defaultArr) ? "grid" : defaultArr;
            return new ControlsNav(true, "paged", arr, 4, "grid".equals(arr));
        }
        return new ControlsNav(true, "radial".equals(defaultArr) ? "radial" : "paged",
                defaultArr, 4, "grid".equals(defaultArr) || "radial".equals(defaultArr));
    }

    static PageSlice pageSlice(int totalCount, int selectedIndex, int pageSize) {
        int count = Math.max(0, totalCount);
        if (count == 0) return new PageSlice(0, 1, 0, 0, 0);
        int sel = Math.max(0, Math.min(count - 1, selectedIndex));
        int size = pageSize > 0 ? pageSize : count;
        int page = sel / size;
        int pageCount = Math.max(1, (count + size - 1) / size);
        int start = page * size;
        int end = Math.min(count, start + size);
        return new PageSlice(page, pageCount, start, end, sel - start);
    }

    static NavStep stepNav(ControlsNav nav, int totalCount, int selectedIndex, String dir, boolean hasStep) {
        int count = Math.max(0, totalCount);
        if (count == 0) return new NavStep(0, false, null);
        int sel = Math.max(0, Math.min(count - 1, selectedIndex));
        int pSize = nav.pageSize > 0 ? nav.pageSize : 4;
        PageSlice slice = pageSlice(count, sel, pSize);

        if ("page_next".equals(dir) && slice.pageCount > 1) {
            return new NavStep(((slice.page + 1) % slice.pageCount) * pSize, true, null);
        }
        if ("page_prev".equals(dir) && slice.pageCount > 1) {
            return new NavStep(((slice.page - 1 + slice.pageCount) % slice.pageCount) * pSize, true, null);
        }

        int pageLen = slice.end - slice.start;

        if ("radial".equals(nav.arrangement)) {
            int targetLocal = -1;
            if (pageLen == 4) {
                if ("up".equals(dir)) targetLocal = 0;
                else if ("right".equals(dir)) targetLocal = 1;
                else if ("down".equals(dir)) targetLocal = 2;
                else if ("left".equals(dir)) targetLocal = 3;
            } else if (pageLen == 3) {
                if ("up".equals(dir)) targetLocal = 0;
                else if ("right".equals(dir)) targetLocal = 1;
                else if ("left".equals(dir)) targetLocal = 2;
            } else if (pageLen == 2) {
                if ("left".equals(dir)) targetLocal = 0;
                else if ("right".equals(dir)) targetLocal = 1;
            } else if ("up".equals(dir)) {
                targetLocal = 0;
            }
            if (targetLocal >= 0) {
                if (targetLocal != slice.localIndex) return new NavStep(slice.start + targetLocal, false, null);
                if (slice.pageCount > 1) {
                    int delta = ("right".equals(dir) || "down".equals(dir)) ? 1 : -1;
                    return new NavStep(((slice.page + delta + slice.pageCount) % slice.pageCount) * 4, true, null);
                }
                return new NavStep(sel, false, null);
            }
            if (slice.pageCount > 1) {
                int delta = ("right".equals(dir) || "down".equals(dir)) ? 1 : -1;
                return new NavStep(((slice.page + delta + slice.pageCount) % slice.pageCount) * 4, true, null);
            }
            return new NavStep(sel, false, null);
        }

        if ("column".equals(nav.arrangement)) {
            if ("up".equals(dir)) {
                if (sel > 0) return new NavStep(sel - 1, ((sel - 1) / pSize) != slice.page, null);
                return new NavStep(sel, false, "exit");
            }
            if ("down".equals(dir)) {
                if (sel + 1 < count) return new NavStep(sel + 1, ((sel + 1) / pSize) != slice.page, null);
                return new NavStep(sel, false, null);
            }
            if (hasStep && ("left".equals(dir) || "right".equals(dir))) {
                return new NavStep(sel, false, "right".equals(dir) ? "step_up" : "step_down");
            }
            return new NavStep(sel, false, null);
        }

        if ("row".equals(nav.arrangement)) {
            if ("left".equals(dir)) {
                if (sel > 0) return new NavStep(sel - 1, ((sel - 1) / pSize) != slice.page, null);
                return new NavStep(sel, false, null);
            }
            if ("right".equals(dir)) {
                if (sel + 1 < count) return new NavStep(sel + 1, ((sel + 1) / pSize) != slice.page, null);
                return new NavStep(sel, false, null);
            }
            if (hasStep && ("up".equals(dir) || "down".equals(dir))) {
                return new NavStep(sel, false, "up".equals(dir) ? "step_up" : "step_down");
            }
            return new NavStep(sel, false, null);
        }

        // 2x2 paged grid
        int row = slice.localIndex >> 1;
        int col = slice.localIndex & 1;
        if ("right".equals(dir)) {
            if (col == 0 && slice.localIndex + 1 < pageLen) return new NavStep(sel + 1, false, null);
            if (slice.page + 1 < slice.pageCount) return new NavStep((slice.page + 1) * 4, true, null);
            return new NavStep(sel, false, null);
        }
        if ("left".equals(dir)) {
            if (col == 1) return new NavStep(sel - 1, false, null);
            if (slice.page > 0) return new NavStep(slice.page * 4 - 1, true, null);
            return new NavStep(sel, false, null);
        }
        if ("down".equals(dir)) {
            if (row == 0 && slice.localIndex + 2 < pageLen) return new NavStep(sel + 2, false, null);
            if (row == 0 && pageLen == 3) return new NavStep(sel + 1, false, null);
            if (slice.page + 1 < slice.pageCount) {
                int target = (slice.page + 1) * 4 + Math.min(col, count - (slice.page + 1) * 4 - 1);
                return new NavStep(target, true, null);
            }
            return new NavStep(sel, false, null);
        }
        if ("up".equals(dir)) {
            if (row == 1) return new NavStep(sel - 2, false, null);
            if (slice.page > 0) return new NavStep((slice.page - 1) * 4 + 2 + col, true, null);
            return new NavStep(sel, false, "exit");
        }
        return new NavStep(sel, false, null);
    }

    // -------------------------------------------------------------------------
    // Split-flap cell helper for Departures (only changed cells animate)
    // -------------------------------------------------------------------------

    static String[] splitFlapCells(String text, int maxCells) {
        String s = text == null ? "" : text.trim().toUpperCase(Locale.ROOT);
        int cap = Math.max(1, maxCells);
        int len = Math.min(cap, s.length());
        String[] out = new String[len];
        for (int i = 0; i < len; i++) out[i] = String.valueOf(s.charAt(i));
        return out;
    }

    /** Returns value cells for Departures (up to 6 characters), or null when a single fallback label should be used. */
    static String[] splitFlapValueCells(String text) {
        if (text == null) return null;
        String s = text.trim().toUpperCase(Locale.ROOT);
        if (s.isEmpty() || s.length() > SPLIT_FLAP_MAX_CELLS) return null;
        String[] out = new String[s.length()];
        for (int i = 0; i < s.length(); i++) out[i] = String.valueOf(s.charAt(i));
        return out;
    }

    /** Right-aligned diff matching a mechanical departure board value strip: unchanged glyphs stay still. */
    static boolean[] splitFlapDiffRightAligned(String prevText, String nextText) {
        String[] next = splitFlapValueCells(nextText);
        if (next == null) return new boolean[0];
        boolean[] changed = new boolean[next.length];
        if (prevText == null) return changed;
        String prevClean = prevText.trim().toUpperCase(Locale.ROOT);
        String nextClean = nextText.trim().toUpperCase(Locale.ROOT);
        if (prevClean.equals(nextClean)) return changed;
        for (int i = 0; i < next.length; i++) {
            int prevIdx = prevClean.length() - (next.length - i);
            changed[i] = prevIdx < 0 || prevClean.charAt(prevIdx) != nextClean.charAt(i);
        }
        return changed;
    }

    static int splitFlapTotalDurationMs(boolean[] changed) {
        if (changed == null) return 0;
        int maxDelay = -1;
        for (int i = 0; i < changed.length; i++) {
            if (changed[i]) maxDelay = Math.max(maxDelay, (changed.length - i) * SPLIT_FLAP_STAGGER_MS);
        }
        return maxDelay < 0 ? 0 : maxDelay + SPLIT_FLAP_DURATION_MS;
    }

    static final class SplitFlapFrame {
        static final SplitFlapFrame REST = new SplitFlapFrame(1f, 1f);
        final float scaleY, alpha;

        SplitFlapFrame(float scaleY, float alpha) {
            this.scaleY = scaleY;
            this.alpha = alpha;
        }
    }

    // Like the TV web renderer, reveal the new glyph once. Stagger by its
    // distance from the units column, even when the number of digits changes.
    static SplitFlapFrame evaluateSplitFlapCell(long elapsedMs, int fromRight, boolean changed) {
        if (!changed) return SplitFlapFrame.REST;
        long delay = fromRight * SPLIT_FLAP_STAGGER_MS;
        if (elapsedMs < delay || elapsedMs >= delay + SPLIT_FLAP_DURATION_MS) return SplitFlapFrame.REST;
        float progress = (elapsedMs - delay) / (float) SPLIT_FLAP_DURATION_MS;
        return new SplitFlapFrame(lerp(.18f, 1f, progress), lerp(.4f, 1f, progress));
    }

    static boolean[] splitFlapChanged(String prevText, String nextText, int maxCells) {
        String[] a = splitFlapCells(prevText, maxCells);
        String[] b = splitFlapCells(nextText, maxCells);
        boolean[] changed = new boolean[b.length];
        for (int i = 0; i < b.length; i++) {
            int prevIdx = a.length - (b.length - i);
            changed[i] = prevIdx < 0 || !a[prevIdx].equals(b[i]);
        }
        return changed;
    }

    // -------------------------------------------------------------------------
    // Portable DrawList primitives (shared by MotifCanvas.java and JVM tests)
    // -------------------------------------------------------------------------

    enum OpKind {
        FILL_RECT, FILL_ROUND_RECT, STROKE_ROUND_RECT, STROKE_DASH_ROUND_RECT,
        FILL_CIRCLE, STROKE_CIRCLE, FILL_ELLIPSE, STROKE_ELLIPSE,
        STROKE_ARC, FILL_PATH, STROKE_PATH, LINE, LINEAR_GRAD, PIXEL_GRID
    }

    static final class Op {
        final OpKind kind;
        final float x, y, w, h, rx, ry, strokeWidth;
        final float startAngle, sweepAngle;
        final int color, color2;
        final int[] gradColors;
        final float[] gradStops;
        final float[] points; // [x0,y0, x1,y1, ...] for paths / gradients
        final float[] dashes;
        final String[] pixels;
        final Map<Character, Integer> pixelColors;
        final String part;
        final float pivotX, pivotY;

        private Op(OpKind kind, float x, float y, float w, float h, float rx, float ry,
                   float strokeWidth, float startAngle, float sweepAngle, int color, int color2,
                   int[] gradColors, float[] gradStops,
                   float[] points, float[] dashes, String[] pixels, Map<Character, Integer> pixelColors,
                   String part, float pivotX, float pivotY) {
            this.kind = kind;
            this.x = x; this.y = y; this.w = w; this.h = h;
            this.rx = rx; this.ry = ry; this.strokeWidth = strokeWidth;
            this.startAngle = startAngle; this.sweepAngle = sweepAngle;
            this.color = color; this.color2 = color2;
            this.gradColors = gradColors; this.gradStops = gradStops;
            this.points = points; this.dashes = dashes;
            this.pixels = pixels; this.pixelColors = pixelColors;
            this.part = part; this.pivotX = pivotX; this.pivotY = pivotY;
        }
    }

    static final class DrawList {
        float headerRuleY;
        final float width, height;
        final List<Op> ops = new ArrayList<>();
        private String currentPart;
        private float currentPivotX, currentPivotY;

        DrawList(float width, float height) {
            this.width = width;
            this.height = height;
        }

        void beginPart(String part, float pivotX, float pivotY) {
            this.currentPart = part;
            this.currentPivotX = pivotX;
            this.currentPivotY = pivotY;
        }

        void endPart() {
            this.currentPart = null;
            this.currentPivotX = 0f;
            this.currentPivotY = 0f;
        }

        boolean hasPart(String part) {
            if (part == null) return false;
            for (int i = 0; i < ops.size(); i++) {
                if (part.equals(ops.get(i).part)) return true;
            }
            return false;
        }

        void rect(float x, float y, float w, float h, float r, int fill, int stroke, float sw) {
            if (fill != 0) fillRoundRect(x,y,w,h,r,fill);
            if (stroke != 0 && sw > 0) strokeRoundRect(x,y,w,h,r,sw,stroke);
        }

        void dashedRect(float x, float y, float w, float h, float r, int stroke, float sw, float on, float off) {
            strokeDashRoundRect(x,y,w,h,r,sw,stroke,new float[] {on,off});
        }

        void gradRect(float x, float y, float w, float h, float r, int[] colors, float[] stops, int stroke, float sw) {
            linearGradRect(x, y, w, h, r, colors, stops, "slant");
            if (stroke != 0 && sw > 0) strokeRoundRect(x,y,w,h,r,sw,stroke);
        }

        void circle(float x, float y, float r, int fill, int stroke, float sw) {
            if (fill != 0) fillCircle(x,y,r,fill);
            if (stroke != 0 && sw > 0) strokeCircle(x,y,r,sw,stroke);
        }

        void oval(float x, float y, float rx, float ry, int fill, int stroke, float sw) {
            if (fill != 0) fillEllipse(x,y,rx,ry,fill);
            if (stroke != 0 && sw > 0) strokeEllipse(x,y,rx,ry,sw,stroke);
        }

        void segment(float x1, float y1, float x2, float y2, int stroke, float sw) {
            line(x1,y1,x2,y2,sw,stroke);
        }

        void arc(float x, float y, float r, float start, float sweep, int stroke, float sw) {
            strokeArc(x,y,r,start,sweep,sw,stroke);
        }

        void path(float[] xs, float[] ys, boolean closed, int fill, int stroke, float sw) {
            int n = xs.length;
            float[] points = new float[(n + (closed ? 1 : 0)) * 2];
            for (int i = 0; i < points.length / 2; i++) {
                points[2*i] = xs[i%n];
                points[2*i+1] = ys[i%n];
            }
            if (fill != 0) fillPath(points,fill);
            if (stroke != 0 && sw > 0) strokePath(points,sw,stroke);
        }

        // A ten-unit cap height keeps the tab and receipt figures legible
        // without depending on font availability inside the bitmap renderer.
        private static final float[][] FIGURES = {
            {3,0, 5,1, 6,3, 6,7, 5,9, 3,10, 1,9, 0,7, 0,3, 1,1, 3,0},
            {0,2, 3,0, 3,10, 0,10, 6,10},
            {0,2, 1,0, 4,0, 6,2, 6,4, 0,10, 6,10},
            {0,0, 6,0, 3,4, 5,4, 6,6, 6,8, 4,10, 1,10, 0,9},
            {5,10, 5,0, 0,7, 6,7},
            {6,0, 1,0, 0,5, 2,4, 4,4, 6,6, 6,8, 4,10, 1,10, 0,9},
            {5,0, 3,0, 1,2, 0,5, 0,8, 2,10, 4,10, 6,8, 6,6, 4,4, 2,4, 0,6},
            {0,0, 6,0, 2,10},
            {2,5, 0,3, 0,1, 2,0, 4,0, 6,1, 6,3, 4,5, 2,5, 0,7, 0,9, 2,10, 4,10, 6,9, 6,7, 4,5},
            {1,10, 3,10, 5,8, 6,5, 6,2, 4,0, 2,0, 0,2, 0,4, 2,6, 4,6, 6,4}
        };

        void number(int slot, float x, float y, float size, int color) {
            float u = size / 12f;
            for (int digit = 0; digit < 2; digit++) {
                float[] points = FIGURES[(slot / (digit == 0 ? 10 : 1)) % 10].clone();
                for (int i = 0; i < points.length; i += 2) {
                    points[i] = x + (points[i] + digit * 9 - 7.5f) * u;
                    points[i + 1] = y + (points[i + 1] - 5) * u;
                }
                strokePath(points, 1.8f * u, color);
            }
        }

        void fillRect(float x, float y, float w, float h, int color) {
            ops.add(new Op(OpKind.FILL_RECT, x, y, w, h, 0, 0, 0, 0, 0, color, 0, null, null, null, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void fillRoundRect(float x, float y, float w, float h, float r, int color) {
            ops.add(new Op(OpKind.FILL_ROUND_RECT, x, y, w, h, r, r, 0, 0, 0, color, 0, null, null, null, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void strokeRoundRect(float x, float y, float w, float h, float r, float sw, int color) {
            ops.add(new Op(OpKind.STROKE_ROUND_RECT, x, y, w, h, r, r, sw, 0, 0, color, 0, null, null, null, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void strokeDashRoundRect(float x, float y, float w, float h, float r, float sw, int color, float[] dashes) {
            ops.add(new Op(OpKind.STROKE_DASH_ROUND_RECT, x, y, w, h, r, r, sw, 0, 0, color, 0, null, null, null, dashes, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void fillCircle(float cx, float cy, float r, int color) {
            ops.add(new Op(OpKind.FILL_CIRCLE, cx, cy, r * 2, r * 2, r, r, 0, 0, 0, color, 0, null, null, null, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void strokeCircle(float cx, float cy, float r, float sw, int color) {
            ops.add(new Op(OpKind.STROKE_CIRCLE, cx, cy, r * 2, r * 2, r, r, sw, 0, 0, color, 0, null, null, null, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void fillEllipse(float cx, float cy, float rx, float ry, int color) {
            ops.add(new Op(OpKind.FILL_ELLIPSE, cx, cy, rx * 2, ry * 2, rx, ry, 0, 0, 0, color, 0, null, null, null, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void strokeEllipse(float cx, float cy, float rx, float ry, float sw, int color) {
            ops.add(new Op(OpKind.STROKE_ELLIPSE, cx, cy, rx * 2, ry * 2, rx, ry, sw, 0, 0, color, 0, null, null, null, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void strokeArc(float cx, float cy, float r, float startDeg, float sweepDeg, float sw, int color) {
            ops.add(new Op(OpKind.STROKE_ARC, cx, cy, r * 2, r * 2, r, r, sw, startDeg, sweepDeg, color, 0, null, null, null, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void fillPath(float[] pts, int color) {
            ops.add(new Op(OpKind.FILL_PATH, 0, 0, 0, 0, 0, 0, 0, 0, 0, color, 0, null, null, pts, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void fillGradPath(float[] pts, int[] colors, float[] stops, float x0, float y0, float x1, float y1) {
            int c1 = colors != null && colors.length > 0 ? colors[0] : 0;
            int c2 = colors != null && colors.length > 0 ? colors[colors.length - 1] : 0;
            ops.add(new Op(OpKind.FILL_PATH, x0, y0, x1, y1, 0, 0, 0, 0, 0, c1, c2, colors, stops, pts, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void strokePath(float[] pts, float sw, int color) {
            ops.add(new Op(OpKind.STROKE_PATH, 0, 0, 0, 0, 0, 0, sw, 0, 0, color, 0, null, null, pts, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void line(float x1, float y1, float x2, float y2, float sw, int color) {
            ops.add(new Op(OpKind.LINE, x1, y1, x2, y2, 0, 0, sw, 0, 0, color, 0, null, null, null, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void linearGradRect(float x, float y, float w, float h, float r, int c1, int c2, boolean vertical) {
            float[] pts = vertical ? new float[] { x, y, x, y + h } : new float[] { x, y, x + w, y };
            ops.add(new Op(OpKind.LINEAR_GRAD, x, y, w, h, r, r, 0, 0, 0, c1, c2, null, null, pts, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void linearGradRect(float x, float y, float w, float h, float r, int[] colors, float[] stops, String dir) {
            if (colors == null || colors.length == 0) return;
            if (colors.length == 1) {
                fillRoundRect(x, y, w, h, r, colors[0]);
                return;
            }
            float[] pts = "h".equals(dir)
                    ? new float[] { x, y, x + w, y }
                    : "slant".equals(dir)
                            ? new float[] { x, y, x + w, y + h }
                            : new float[] { x, y, x, y + h };
            ops.add(new Op(OpKind.LINEAR_GRAD, x, y, w, h, r, r, 0, 0, 0,
                    colors[0], colors[colors.length - 1], colors, stops,
                    pts, null, null, null, currentPart, currentPivotX, currentPivotY));
        }

        void pixelGrid(float x, float y, float cell, String[] rows, Map<Character, Integer> colors) {
            ops.add(new Op(OpKind.PIXEL_GRID, x, y, cell, cell, 0, 0, 0, 0, 0, 0, 0, null, null, null, null, rows, colors, currentPart, currentPivotX, currentPivotY));
        }
    }

    private static final String[] PIXEL_ADVENTURER = {
            "...jjjjj....",
            "..jmmmmmj...",
            ".jmmwwmmmj..",
            ".jmmmmmmmj..",
            "jjjjjjjjjjjj",
            ".ywwwwwwy...",
            ".ywjwwjwy...",
            "..ywwwwy....",
            ".rrommorr...",
            "r.yommoy.r..",
            "..yooooo....",
            "..cc..cc....",
            "..cc..ccc..."
    };

    private static final String[] PIXEL_SPARKLE = {
            "...y...",
            "...y...",
            "..ywy..",
            "yywwwyy",
            "..ywy..",
            "...y...",
            "...y..."
    };

    private static Map<Character, Integer> pixelPalette(MotifPalette p, float a) {
        Map<Character, Integer> m = new HashMap<>();
        m.put('j', argb(mixRgb(p.bg, 0x0A0818, 0.55), a));
        m.put('m', argb(p.secondary, a));
        m.put('o', argb(mixRgb(p.surface, 0x486ABB, 0.55), a));
        m.put('w', argb(p.ink, a));
        m.put('r', argb(mixRgb(p.secondary, 0xFF7560, 0.72), a));
        m.put('y', argb(p.primary, a));
        m.put('c', argb(mixRgb(p.border, 0xB684FF, 0.5), a));
        return m;
    }

    // -------------------------------------------------------------------------
    // Surface Builders (Card, Chip, Dock, Hero, Tile)
    // -------------------------------------------------------------------------

    static DrawList buildCard(MotifPalette p, Map<String, Object> style, float w, float h, LiveLevel lv) {
        DrawList d = new DrawList(w, h);
        if (p == null || "none".equals(p.motif)) return d;
        LiveLevel level = lv != null ? lv : LiveLevel.idleDefault();
        Provider ext = EXTRA_PROVIDERS.get(p.motif);
        if (ext != null) { ext.buildCard(d, resolvePalette(style, p.primary, false), style, level); return d; }

        float a = p.bgAlpha;
        switch (p.motif) {
            case "fanfare": {
                float cut = Math.min(40f, Math.round(Math.min(w, h) * 0.17f));
                float fw = w - 8f, fh = h - 9f;
                d.fillPath(new float[] { 6, 7, 6 + fw, 7, 6 + fw, 7 + fh - cut, 6 + fw - cut, 7 + fh, 6, 7 + fh },
                        argb(p.secondary, a));
                d.fillGradPath(new float[] { 2, 2, 2 + fw, 2, 2 + fw, 2 + fh - cut, 2 + fw - cut, 2 + fh, 2, 2 + fh },
                        new int[] { argb(p.gradTop, a), argb(p.bg, a), argb(p.gradBot, a) }, null,
                        2, 2, 2 + fw, 2 + fh);
                d.fillPath(new float[] { w - 148, 2, w - 6, 2, w - 6, Math.min(h * 0.44f, 102f),
                        w - 38, 70, w - 58, 110, w - 92, 64, w - 130, 76 },
                        argb(mixRgb(p.bg, p.surface, 0.65), a * 0.85f));
                d.fillPath(new float[] { w - 131, 54, w - 87, 19, w - 74, 80, w - 128, 69 }, argb(p.primary, a));
                d.fillPath(new float[] { w - 122, 71, w - 106, 72, w - 96, 91, w - 110, 94 }, argb(p.secondary, a));
                d.line(w - 84, 17, w - 70, 81, 8, argb(mixRgb(p.primary, 0xFFFFFF, 0.5), a));
                d.line(w - 138, 55, w - 135, 71, 8, argb(mixRgb(p.primary, 0xFFFFFF, 0.35), a));
                d.fillPath(new float[] { w - 68, 42, w - 45, 19, w - 39, 29, w - 64, 47 }, argb(p.primary, a));
                d.fillPath(new float[] { w - 60, 51, w - 31, 43, w - 32, 55, w - 58, 57 }, argb(p.primary, a));
                break;
            }
            case "porcelain": {
                float rad = Math.min(38f, h * 0.16f);
                d.fillRoundRect(3, 7, w - 6, h - 9, rad, argb(mixRgb(p.bg, 0x000000, 0.28), a));
                d.linearGradRect(3, 3, w - 6, h - 9, rad,
                        new int[] { argb(p.gradTop, a), argb(p.bg, a), argb(p.gradBot, a) }, null, "slant");
                d.strokeRoundRect(3, 3, w - 6, h - 9, rad, 2f, argb(p.gradTop, a));
                addPorcelainKnob(d, p, w - 58f, 56f, 0.86f, level.level, true, a);
                break;
            }
            case "index": {
                float tw = Math.min(w * 0.34f, 175f);
                d.fillPath(folderCardPath(18, 2, w - 22, h - 18, Math.min(w - 60, tw + 115)), argb(p.folderBack, a));
                d.fillPath(folderCardPath(9, 5, w - 21, h - 14, Math.min(w - 50, tw + 65)), argb(p.primary, a));
                d.fillPath(folderCardPath(2, 11, w - 21, h - 13, tw), argb(p.bg, a));
                for (int fi = 0; fi < 3; fi++) {
                    d.fillRoundRect(w - 78 + fi * 10, 52, 6, fi == 1 ? 16 : 10, 2, argb(p.primary, a));
                }
                break;
            }
            case "canopy": {
                float r1 = Math.min(68f, h * 0.30f), r2 = Math.min(44f, h * 0.19f);
                float[] body = roundedCornersPoly(3, 3, w - 6, h - 6, r1, r1, r1, r2);
                d.fillGradPath(body, new int[] { argb(p.gradTop, a), argb(p.bg, a), argb(p.gradBot, a) }, null,
                        3, 3, w - 3, h - 3);
                int lvVal = level.hasLevel ? level.level : 100;
                addCanopySprig(d, p, w - 102f, Math.min(h - 36f, 146f), 0.88f, -6f, lvVal, a);
                addCanopySprig(d, p, w - 48f, Math.min(h - 46f, 134f), 0.50f, -12f, lvVal, a);
                break;
            }
            case "whisper": {
                float wr = Math.min(34f, h * 0.24f);
                d.fillRoundRect(2, 2, w - 4, h - 4, wr, argb(p.bg, a));
                break;
            }
            case "stereo": {
                addStereoCase(d, p, w, h, a);
                addStereoMeter(d, p, w - 118f, 88f, 0.68f, level.level, a);
                break;
            }
            case "odeon": {
                addOdeonFrame(d, p, w, h, a, 22f);
                float sunY = Math.min(96f, h - 24f);
                float sunSc = Math.min(0.78f, Math.max(0.35f, (sunY - 12f) / 83f));
                addOdeonSun(d, p, w - 98f, sunY, sunSc, a);
                break;
            }
            case "koi": {
                addKoiPaper(d, p, w, h, a);
                d.fillCircle(w - 92f, 66f, 50f, argb(mixRgb(p.primary, p.bg, 0.56), a));
                addKoiSwash(d, p, w - 130f, 92f, 0.74f, a);
                addKoiMark(d, w - 80f, 66f, 58.5f, p, a);
                break;
            }
            case "departures": {
                addDeparturesPlate(d, p, w, h, a);
                addDeparturesCaution(d, p, w - 132f, 24f, 8, a);
                break;
            }
            case "aperture": {
                float rad = Math.min(36f, h * 0.16f);
                d.linearGradRect(3, 3, w - 6, h - 6, rad,
                        new int[] { argb(p.gradTop, a), argb(p.bg, a), argb(p.gradBot, a) }, null, "slant");
                d.strokeRoundRect(3, 3, w - 6, h - 6, rad, 2f, argb(p.border, a));
                addIris(d, w - 76f, Math.min(76f, h * 0.5f), Math.min(55.5f, h * 0.36f), p, level, a);
                break;
            }
            case "bonbon": {
                addBonbonShell(d, p, w, h, a);
                addBonbonPopstar(d, p, w - 82f, 74f, 0.92f, 12f, a);
                addBonbonPopstar(d, p, w - 44f, 38f, 0.32f, 0f, a);
                d.fillCircle(w - 38f, Math.min(108f, h - 22f), 7f, argb(p.secondary, a * 0.92f));
                break;
            }
            case "extra_life": {
                addPixelFrame(d, p, w, h, a, 15f);
                Map<Character, Integer> cmap = pixelPalette(p, a);
                d.pixelGrid(w - 96f, 30f, 5.2f, PIXEL_ADVENTURER, cmap);
                d.pixelGrid(w - 124f, 42f, 2.5f, PIXEL_SPARKLE, cmap);
                d.pixelGrid(w - 42f, 24f, 2.2f, PIXEL_SPARKLE, cmap);
                break;
            }
            case "cutout": {
                addCutoutSticker(d, p, 12f, 14f, w - 24f, h - 26f, 11f, p.bg, -1.2f, a);
                // Striped translucent masking tape top-left at (68, 16) rotated -10 deg
                float[] tape = rotatedRectPoly(68f, 16f, 88f, 22f, -10f);
                d.fillPath(tape, argb(mixRgb(p.bg, 0x8BC0FF, 0.55), a * 0.85f));
                int stripeCol = argb(mixRgb(p.secondary, 0x7EB3F5, 0.72), a * 0.72f);
                for (int ti = 0; ti < 5; ti++) {
                    float[] seg = transformPoints(68f, 16f, 1f, -10f,
                            new float[] { -34f + 16f * ti, -8f, -29f + 16f * ti, 13f });
                    d.line(seg[0], seg[1], seg[2], seg[3], 2f, stripeCol);
                }
                // Highlighter streak behind headline
                d.fillPath(new float[] { 26, 66, Math.min(w - 165, 360), 52, Math.min(w - 170, 354), 84, 34, 94 },
                        argb(p.cutoutStickers[2], a * 0.88f));
                addCutoutBolt(d, p, w - 74f, 72f, 1.0f, 9f, a);
                float[] scribble = transformPoints(w - 168f, 32f, 0.78f, 0f,
                        new float[] { 0, 16, 21, 3, 16, 18, 36, 6, 33, 18, 56, 1 });
                d.strokePath(scribble, 3.5f, argb(p.ink, a));
                break;
            }
            case "louver": {
                addLouverCasing(d, p, w, h, a);
                addLouverVanes(d, p, 36f, 18f, w - 72f, 20f, 2, 0, a);
                d.fillRoundRect(18f, 42f, w - 36f, Math.max(70f, h - 140f), 6f, argb(mixRgb(p.bg, 0x040B0D, 0.55), a));
                addLouverVanes(d, p, w - 102f, 48f, 68f, 72f, 6, level.hasLevel ? level.level : 55, a);
                addLouverVanes(d, p, 40f, h - 26f, w - 80f, 12f, 1, 0, a);
                break;
            }
            case "form_club": {
                d.fillRoundRect(3, 3, w - 6, h - 6, 3, argb(p.bg, a));
                d.strokeRoundRect(3, 3, w - 6, h - 6, 3, 5f, argb(p.ink, a));
                float px = w - 82f, py = 72f, s = 1.06f, r = 48f * 0.52f * s;
                addFormShape(d, px - 26f * s, py - 24f * s, r, 0, p, a);
                addFormShape(d, px + 26f * s, py - 24f * s, r, 1, p, a);
                addFormShape(d, px - 26f * s, py + 27f * s, r, 2, p, a);
                addFormShape(d, px + 26f * s, py + 27f * s, r, 3, p, a);
                break;
            }
            default:
                break;
        }
        return d;
    }

    static DrawList buildChip(MotifPalette p, Map<String, Object> style, float w, float h, LiveLevel lv) {
        DrawList d = new DrawList(w, h);
        if (p == null || "none".equals(p.motif)) return d;
        LiveLevel level = lv != null ? lv : LiveLevel.idleDefault();
        Provider ext = EXTRA_PROVIDERS.get(p.motif);
        if (ext != null) { ext.buildChip(d, resolvePalette(style, p.primary, true), style, level); return d; }
        float a = p.bgAlpha;
        switch (p.motif) {
            case "fanfare": {
                float cut = Math.round(h * 0.28f);
                d.fillGradPath(new float[] { 2, 3, w - 2, 3, w - 2, h - 3 - cut, w - 2 - cut, h - 3, 2, h - 3 },
                        new int[] { argb(p.gradTop, a), argb(p.bg, a), argb(p.gradBot, a) }, null,
                        2, 3, w - 2, h - 3);
                d.fillPath(new float[] { 2, 3, Math.round(h * 0.82f), 3, Math.round(h * 0.60f), h - 3, 2, h - 3 },
                        argb(p.primary, a));
                d.fillPath(transformPoints(w - 40f, h * 0.5f, 0.72f, 0f,
                        new float[] { 0, -5, 28, -25, 32, -13, 3, 1 }), argb(p.primary, a));
                d.fillPath(transformPoints(w - 40f, h * 0.5f, 0.72f, 0f,
                        new float[] { 6, 7, 37, 4, 34, 17, 6, 14 }), argb(p.primary, a));
                break;
            }
            case "porcelain": {
                d.fillRoundRect(3, 6, w - 6, h - 10, h * 0.5f, argb(mixRgb(p.bg, 0x000000, 0.28), a));
                d.linearGradRect(3, 3, w - 6, h - 10, h * 0.5f,
                        new int[] { argb(p.gradTop, a), argb(p.bg, a), argb(p.gradBot, a) }, null, "slant");
                d.strokeRoundRect(3, 3, w - 6, h - 10, h * 0.5f, 2f, argb(p.gradTop, a));
                addPorcelainKnob(d, p, h * 0.52f, h * 0.48f, (h / 84f) * 0.80f, level.level, true, a);
                break;
            }
            case "index": {
                d.fillPath(folderChipPath(7, 1, w - 9, h - 8, Math.min(82f, w * 0.38f)), argb(p.primary, a));
                d.fillPath(folderChipPath(2, 5, w - 11, h - 7, Math.min(58f, w * 0.28f)), argb(p.bg, a));
                for (int fi = 0; fi < 3; fi++) {
                    d.fillRoundRect(18f + fi * 8f, 12f, 5f, fi == 1 ? 12f : 8f, 2f, argb(p.primary, a));
                }
                break;
            }
            case "canopy": {
                float r = Math.min(50f, h * 0.60f);
                float[] leaf = roundedCornersPoly(3, 3, w - 6, h - 6, 0f, r, 0f, r);
                d.fillGradPath(leaf, new int[] { argb(p.gradTop, a), argb(p.bg, a), argb(p.gradBot, a) }, null,
                        3, 3, w - 3, h - 3);
                addCanopySprig(d, p, 24f, h - 15f, 0.36f, 6f, level.level, a);
                break;
            }
            case "whisper": {
                d.fillRoundRect(3, 5, w - 6, h - 10, (h - 10f) * 0.5f, argb(p.bg, a));
                addWhisperWaves(d, p, w - 74f, h * 0.5f, level.level, 0.78f, a);
                break;
            }
            case "stereo": {
                addStereoCase(d, p, w, h, a);
                addStereoMeter(d, p, 76f, h * 0.72f, 0.38f, level.level, a);
                break;
            }
            case "odeon": {
                addOdeonFrame(d, p, w, h, a, 14f);
                addOdeonSun(d, p, 52f, h * 0.66f, 0.34f, a);
                break;
            }
            case "koi": {
                addKoiPaper(d, p, w, h, a);
                d.fillCircle(42f, h * 0.5f, h * 0.34f, argb(mixRgb(p.primary, p.bg, 0.56), a));
                addKoiMark(d, 42f, h * 0.48f, 31.3f, p, a);
                break;
            }
            case "departures": {
                addDeparturesPlate(d, p, w, h, a);
                break;
            }
            case "aperture": {
                d.linearGradRect(2, 3, w - 4, h - 6, (h - 6f) * 0.5f,
                        new int[] { argb(p.gradTop, a), argb(p.bg, a), argb(p.gradBot, a) }, null, "slant");
                d.strokeRoundRect(2, 3, w - 4, h - 6, (h - 6f) * 0.5f, 2f, argb(p.border, a));
                addIris(d, h * 0.52f, h * 0.5f, (h / 84f) * 0.33f * 111f, p, level, a);
                break;
            }
            case "bonbon": {
                addBonbonShell(d, p, w, h, a);
                addBonbonPopstar(d, p, 42f, h * 0.49f, 0.54f, 12f, a);
                break;
            }
            case "extra_life": {
                addPixelFrame(d, p, w, h, a, 10f);
                addPixelPowerBar(d, p, 68f, h - 22f, Math.max(80f, w - 92f), 9f, level.level, a);
                break;
            }
            case "cutout": {
                addCutoutSticker(d, p, 10f, 12f, w - 22f, h - 24f, Math.min(24f, (h - 24f) * 0.5f), p.cutoutStickers[3], -1.8f, a);
                addCutoutBolt(d, p, 38f, h * 0.5f, 0.56f, -7f, a);
                break;
            }
            case "louver": {
                addLouverCasing(d, p, w, h, a);
                addLouverVanes(d, p, 22f, 13f, 40f, h - 26f, 5, level.level, a);
                break;
            }
            case "form_club": {
                d.fillRect(3, 5, w - 6, h - 10, argb(p.bg, a));
                d.strokeRoundRect(3, 5, w - 6, h - 10, 0, 4.5f, argb(p.ink, a));
                addFormShape(d, 42f, h * 0.5f, 48f * 0.52f, 0, p, a);
                break;
            }
            default:
                break;
        }
        return d;
    }

    static DrawList buildDock(MotifPalette p, Map<String, Object> style, float w, float h) {
        return buildDock(p, style, w, h, 0);
    }

    static DrawList buildDock(MotifPalette p, Map<String, Object> style, float w, float h, float headerRuleY) {
        DrawList d = new DrawList(w, h);
        d.headerRuleY = headerRuleY;
        if (p == null || "none".equals(p.motif)) return d;
        Provider ext = EXTRA_PROVIDERS.get(p.motif);
        if (ext != null) { ext.buildDock(d, resolvePalette(style, p.primary, true), style); return d; }
        float a = p.bgAlpha;
        switch (p.motif) {
            case "whisper":
            case "cutout":
                // Whisper (floating icon spine) and Cutout (floating tilted stickers) have no enclosing dock box.
                return d;
            case "index":
                d.fillRoundRect(3, 3, w - 6, h - 6, 22, argb(p.caseBg, a));
                return d;
            case "fanfare": {
                float cut = Math.min(38f, Math.round(Math.min(w, h) * 0.11f));
                float fw = w - 8f, fh = h - 8f;
                d.fillPath(new float[] { 6, 7, 6 + fw, 7, 6 + fw, 7 + fh - cut, 6 + fw - cut, 7 + fh, 6, 7 + fh },
                        argb(p.secondary, a));
                d.fillGradPath(new float[] { 2, 2, 2 + fw, 2, 2 + fw, 2 + fh - cut, 2 + fw - cut, 2 + fh, 2, 2 + fh },
                        new int[] { argb(p.gradTop, a), argb(p.bg, a), argb(p.gradBot, a) }, null,
                        2, 2, 2 + fw, 2 + fh);
                return d;
            }
            case "porcelain": {
                d.fillRoundRect(4, 7, w - 8, h - 10, 36, argb(mixRgb(p.bg, 0x000000, 0.26), a));
                d.linearGradRect(4, 3, w - 8, h - 10, 36,
                        new int[] { argb(p.gradTop, a), argb(p.bg, a), argb(p.gradBot, a) }, null, "slant");
                d.strokeRoundRect(4, 3, w - 8, h - 10, 36, 2f, argb(p.gradTop, a));
                int ventCol = argb(mixRgb(p.bg, 0x000000, 0.25), a);
                for (int pi = 0; pi < 9; pi++) {
                    d.fillRoundRect(w - 106f + pi * 10f, 22f, 4.5f, 20f, 2.2f, ventCol);
                }
                return d;
            }
            case "canopy": {
                d.linearGradRect(3, 3, w - 6, h - 6, 56,
                        new int[] { argb(p.gradTop, a), argb(p.bg, a), argb(p.gradBot, a) }, null, "slant");
                addCanopySprig(d, p, w - 76f, 54f, 0.32f, 26f, 100, a);
                return d;
            }
            case "koi": {
                addKoiPaper(d, p, w, h, a);
                return d;
            }
            case "departures": {
                addDeparturesPlate(d, p, w, h, a);
                addDeparturesCaution(d, p, w - 126f, 26f, 8, a);
                return d;
            }
            case "bonbon": {
                addBonbonShell(d, p, w, h, a);
                addBonbonPopstar(d, p, w - 42f, 34f, 0.42f, 12f, a);
                return d;
            }
            case "stereo":
                addStereoCase(d, p, w, h, a);
                return d;
            case "louver": {
                addLouverCasing(d, p, w, h, a);
                addLouverVanes(d, p, 28f, 14f, w - 56f, 12f, 1, 0, a);
                addLouverVanes(d, p, 28f, h - 26f, w - 56f, 12f, 1, 0, a);
                return d;
            }
            case "aperture": {
                float radius = Math.min(84f, Math.min(w, h) * 0.22f);
                d.linearGradRect(3, 3, w - 6, h - 6, radius,
                        new int[] { argb(p.gradTop, a), argb(p.bg, a), argb(p.gradBot, a) }, null, "slant");
                d.strokeRoundRect(3, 3, w - 6, h - 6, radius, 2f, argb(p.border, a));
                return d;
            }
            case "odeon":
                addOdeonFrame(d, p, w, h, a, 20f);
                return d;
            case "extra_life":
                addPixelFrame(d, p, w, h, a, 15f);
                return d;
            case "form_club":
                d.fillRoundRect(3, 3, w - 6, h - 6, 3, argb(p.bg, a));
                d.strokeRoundRect(3, 3, w - 6, h - 6, 3, 5f, argb(p.ink, a));
                return d;
            default:
                d.fillRoundRect(0, 0, w, h, 20, argb(p.bg, a));
                d.strokeRoundRect(1.5f, 1.5f, w - 3, h - 3, 18, 1.5f, argb(p.border, a * 0.65f));
                return d;
        }
    }

    // The title and clock reserve a separate column around this paper bolt.
    static DrawList cutoutHeader(MotifPalette p, float w, float h, float x) {
        DrawList d = new DrawList(w, h);
        d.fillRoundRect(2, 2, w - 4, h - 4, 9, opaque(p.bg));
        d.strokeRoundRect(2, 2, w - 4, h - 4, 9, 3f, opaque(p.ink));
        float u = Math.min(18f, h * .45f), y = h / 2;
        float[] bolt = {x-u*.2f,y-u, x+u*.56f,y-u*.92f, x+u*.1f,y-u*.21f,
            x+u*.7f,y-u*.13f, x-u*.54f,y+u, x-u*.2f,y+u*.1f, x-u*.65f,y, x-u*.2f,y-u};
        d.strokePath(bolt, 5, opaque(mixRgb(p.bg, 0xFFFFFF, .85)));
        d.fillPath(bolt, opaque(mixRgb(p.secondary, 0xFFDA54, .72)));
        d.strokePath(bolt, 2, opaque(p.ink));
        return d;
    }

    static DrawList buildExtraLifePowerBar(MotifPalette p, float w, float h, LiveLevel lv) {
        DrawList d = new DrawList(w, h);
        if (p == null) return d;
        LiveLevel level = lv != null ? lv : LiveLevel.idleDefault();
        addPixelPowerBar(d, p, 0f, 0f, w, h, level.level, p.bgAlpha);
        return d;
    }

    static DrawList buildHero(MotifPalette p, Map<String, Object> style, float w, float h,
                              int slotIdx, LiveLevel lv, int page, int pageCount) {
        return buildHero(p, style, w, h, slotIdx, lv, page, pageCount, 4);
    }

    static DrawList buildHero(MotifPalette p, Map<String, Object> style, float w, float h,
                              int slotIdx, LiveLevel lv, int page, int pageCount, int pageSlots) {
        DrawList d = new DrawList(w, h);
        if (p == null || "none".equals(p.motif)) return d;
        LiveLevel level = lv != null ? lv : LiveLevel.idleDefault();
        Provider ext = EXTRA_PROVIDERS.get(p.motif);
        if (ext != null) { return d; }
        float a = p.bgAlpha;
        switch (p.motif) {
            case "odeon": {
                // Keep the sun in its own band, clear of both the title and clock.
                float sc = Math.min(0.56f, Math.max(0.25f, (h - 14f) / 86f));
                addOdeonSun(d, p, w * 0.5f, h - 10f, sc, a);
                d.line(18f, h - 10f, Math.max(18f, w * 0.5f - 58f), h - 10f, 2f, argb(p.secondary, a));
                d.line(Math.min(w - 18f, w * 0.5f + 58f), h - 10f, w - 18f, h - 10f, 2f, argb(p.secondary, a));
                break;
            }
            case "stereo": {
                float ventStart = Math.max(w * 0.48f, w - 150f);
                float ledX = Math.min(146f, Math.max(24f, ventStart - 24f));
                d.fillCircle(ledX, 20f, 7f, argb(0x13120E, a));
                d.fillCircle(ledX, 20f, 4.5f, argb(p.primary, a));
                for (int vi = 0; vi < 14; vi++) {
                    d.fillRoundRect(ventStart + vi * 8f, 12f, 4f, 16f, 2f, argb(0x131310, a));
                }
                float sc = Math.min((w - 28f) / 232f, Math.max(0.35f, (h - 46f) / 94f));
                addStereoMeter(d, p, w * 0.5f, h - 14f, sc, level.level, a);
                break;
            }
            case "aperture":
                addIris(d, w * 0.5f, h * 0.5f, Math.min(w, h) * 0.5f, p, level, a, true);
                break;
            case "koi": {
                float r = Math.max(14f, Math.min(35f, h * 0.52f));
                float fx = w - 46f;
                float fy = h * 0.50f;
                addKoiSwash(d, p, w - 92f, h * 0.68f, 0.44f, a);
                addKoiMark(d, fx, fy, r, p, a);
                break;
            }
            case "extra_life": {
                addPixelHills(d, p, 8f, 8f, w - 16f, h - 16f, a);
                Map<Character, Integer> cmap = pixelPalette(p, a);
                for (int si = 0; si < 5; si++) {
                    d.pixelGrid(22f + si * ((w - 54f) / 4f), 10f + (si % 3) * 8f, 1.8f, PIXEL_SPARKLE, cmap);
                }
                float spriteCenterX = extraLifeSpriteX(w, slotIdx, pageSlots) + 14.4f;
                float spriteX = Math.max(8f, Math.min(w - 52f, spriteCenterX - 21.6f));
                float spriteY = Math.max(8f, h - 62f);
                d.beginPart("sprite", spriteX + 21.6f, spriteY + 23.4f);
                d.pixelGrid(spriteX, spriteY, 3.6f, PIXEL_ADVENTURER, cmap);
                d.endPart();
                break;
            }
            case "form_club": {
                int sIdx = Math.abs(slotIdx) % 4;
                d.fillRoundRect(0, 0, w, h, 3, argb(p.ink, a));
                float cx = Math.min(h * 0.58f, w * 0.28f), cy = h * 0.5f, r = Math.min(w, h) * 0.36f;
                d.beginPart("hero", cx, cy);
                addFormShape(d, cx, cy, r, sIdx, p, a);
                d.endPart();
                break;
            }
            default:
                break;
        }
        return d;
    }

    private static void addFormShape(DrawList d, float cx, float cy, float r, int idx, MotifPalette p, float a) {
        int paint = argb(p.formColors[idx], a);
        if (idx == 0) {
            d.fillCircle(cx, cy, r, paint);
            float[] cap = new float[34];
            for (int i = 0; i <= 16; i++) {
                double theta = Math.PI * i / 16;
                cap[i * 2] = cx - r * (float)Math.cos(theta);
                cap[i * 2 + 1] = cy - r * (float)Math.sin(theta);
            }
            d.fillPath(cap, argb(0xFFF3CF, a * .4f));
        } else if (idx == 1) {
            float u = r / 3;
            d.fillPath(new float[] { cx-r, cy+r, cx-r, cy+u, cx-u, cy+u, cx-u, cy-u,
                    cx+u, cy-u, cx+u, cy-r, cx+r, cy-r, cx+r, cy+r }, paint);
        } else if (idx == 2) {
            float u = r * .54f, petal = r * .48f;
            d.fillCircle(cx, cy-u, petal, paint);
            d.fillCircle(cx+u, cy, petal, paint);
            d.fillCircle(cx, cy+u, petal, paint);
            d.fillCircle(cx-u, cy, petal, paint);
            d.fillCircle(cx, cy, petal, paint);
        } else {
            float[] sector = new float[36];
            sector[0] = cx - r;
            sector[1] = cy - r;
            for (int i = 0; i <= 16; i++) {
                double theta = Math.PI * i / 32;
                sector[i * 2 + 2] = cx - r + 2 * r * (float)Math.cos(theta);
                sector[i * 2 + 3] = cy - r + 2 * r * (float)Math.sin(theta);
            }
            d.fillPath(sector, paint);
        }
    }

    static DrawList buildTile(MotifPalette p, Map<String, Object> style, float w, float h,
                              int slotIdx, boolean focused, LiveLevel lv) {
        DrawList d = new DrawList(w, h);
        if (p == null || "none".equals(p.motif)) return d;
        LiveLevel level = lv != null ? lv : LiveLevel.idleDefault();
        Provider ext = EXTRA_PROVIDERS.get(p.motif);
        if (ext != null) { ext.buildTile(d, resolvePalette(style, p.primary, true), style, slotIdx, focused, level); return d; }
        float a = p.bgAlpha;
        switch (p.motif) {
            case "fanfare": {
                float cut = Math.min(14f, h * 0.26f);
                int fill = focused ? p.focusBg : p.surface;
                d.fillPath(new float[] { 0, 0, w, 0, w, h - cut, w - cut, h, 0, h }, argb(fill, a));
                if (focused) {
                    d.beginPart("rays", w - 28f, h * 0.44f);
                    d.fillPath(new float[] { w - 28, h * 0.38f, w - 10, h * 0.20f, w - 8, h * 0.36f }, argb(p.focusInk, a));
                    d.fillPath(new float[] { w - 28, h * 0.56f, w - 8, h * 0.52f, w - 10, h * 0.68f }, argb(p.focusInk, a));
                    d.endPart();
                }
                if (level.hasLevel) {
                    d.fillRect(14, h - 7, (w - 36) * (level.level / 100f), 3.5f,
                            argb(focused ? p.secondary : p.primary, a));
                }
                break;
            }
            case "porcelain": {
                int plate = focused ? mixRgb(p.bg, p.primary, .12) : p.bg;
                d.fillRoundRect(2, 2, w - 4, h - 4, 27, argb(plate, a));
                d.strokeRoundRect(2, 2, w - 4, h - 4, 27, 4, argb(focused ? p.primary : p.ink, focused ? a : a * .22f));
                addPorcelainKnob(d, p, 46f, 54f, 0.95f, level.level, focused, a);
                d.fillCircle(w - 27, h - 30, 6, argb(level.hasLevel && level.level > 0 ? p.secondary : p.border, a));
                break;
            }
            case "index": {
                int tint = focused ? p.bg : p.folderTabs[Math.abs(slotIdx) % 4];
                int tabInk = legible(tint, p.ink, 4.5);
                d.fillPath(new float[] { 0, 45, 0, 15, 2, 7, 7, 2, 15, 0, 66, 0, 76, 3, 84, 12, 98, 30, w - 14, 30,
                        w - 5, 33, w, 44, w, h - 14, w - 4, h - 4, w - 14, h, 14, h, 4, h - 4, 0, h - 14 }, argb(tint, a));
                d.number(slotIdx + 1, 28, 16, 15, argb(tabInk, a));
                if (focused) d.fillCircle(55, 17, 6, argb(p.secondary, a));
                d.fillRoundRect(w - 119, 35, 107, 42, 11, argb(focused ? p.focusBg : p.bg, focused ? a : a * .46f));
                break;
            }
            case "canopy": {
                // Only two opposing corners round off. A single path keeps translucent leaves uniform.
                boolean forward = slotIdx % 4 == 0 || slotIdx % 4 == 3;
                float[] leaf = new float[40];
                for (int i = 0; i <= 8; i++) {
                    float t = i / 8f;
                    float x = w - 78 * (1 - t) * (1 - t), y = 79 * t * t;
                    leaf[2 + 2 * i] = forward ? x : w - x;
                    leaf[3 + 2 * i] = y;
                    leaf[22 + 2 * i] = forward ? w - x : x;
                    leaf[23 + 2 * i] = h - y;
                }
                leaf[0] = forward ? 0 : w;
                leaf[20] = forward ? w : 0;
                leaf[21] = h;
                d.fillPath(leaf, argb(focused ? p.focusBg : p.surface, a));
                break;
            }
            case "whisper":
                if (focused) {
                    d.beginPart("rail", w, h * 0.5f);
                    d.fillRoundRect(0, 0, w, h, h * 0.5f, argb(p.bg, a));
                    addWhisperWaves(d, p, Math.max(20f, w - h - 66f), h * 0.5f, level.level, 0.69f, a);
                    d.endPart();
                    d.fillCircle(w - h * 0.5f, h * 0.5f, h * 0.46f, argb(p.focusBg, a));
                } else {
                    d.fillCircle(w - h * 0.5f, h * 0.5f, h * 0.46f, argb(p.bg, a));
                }
                break;
            case "stereo":
                d.fillRoundRect(2, 2, w - 4, h * .69f, 5, argb(p.bg, a));
                d.strokeRoundRect(2, 2, w - 4, h * .69f, 5, focused ? 4 : 2, argb(focused ? p.primary : p.border, a));
                d.linearGradRect(7, 9, w - 14, h * .56f, 3,
                        argb(focused ? p.focusBg : mixRgb(p.surface, 0xFFFFFF, .38), a),
                        argb(focused ? p.focusBg : mixRgb(p.surface, 0, .25), a), true);
                break;
            case "odeon": {
                float[] ticket = { 12, 2, w - 12, 2, w - 2, 12, w - 2, h - 12, w - 12, h - 2, 12, h - 2, 2, h - 12, 2, 12, 12, 2 };
                d.fillPath(ticket, argb(focused ? p.focusBg : p.surface, a));
                d.strokePath(ticket, 2, argb(focused ? p.ink : p.secondary, a));
                float x = w - 25, y = h * .5f;
                d.fillPath(new float[] { x, y - 8, x + 6, y, x, y + 8, x - 6, y }, argb(focused ? p.focusInk : p.secondary, a));
                break;
            }
            case "koi": {
                d.fillCircle(34, h * .5f, 29, argb(focused ? p.focusBg : p.surface, a));
                d.line(81, h - 1, w - 4, h - 1, 2, argb(p.ink, a * .18f));
                break;
            }
            case "departures":
                d.fillRoundRect(0, 0, w, h, 5, argb(focused ? p.surface : mixRgb(p.bg, p.surface, .42), a));
                if (focused) d.fillRoundRect(0, 0, 7, h, 3, argb(p.primary, a));
                break;
            case "aperture":
                d.fillCircle(w * 0.5f, h * 0.5f, Math.min(w, h) * 0.46f, argb(focused ? p.focusBg : p.surface, a));
                d.strokeCircle(w * 0.5f, h * 0.5f, Math.min(w, h) * 0.46f, focused ? 3f : 1.5f,
                        argb(focused ? p.secondary : p.border, a));
                break;
            case "bonbon": {
                int tint = focused ? p.focusBg : p.surface;
                d.linearGradRect(4, 5, w - 8, h - 9, 44, argb(mixRgb(tint, 0xFFFFFF, .32), a),
                        argb(mixRgb(tint, 0, .14), a), true);
                d.strokeRoundRect(4, 5, w - 8, h - 9, 44, 4, argb(p.ink, focused ? a : a * .45f));
                d.strokeArc(44, 45, 30, 182, 88, 6, argb(p.ink, a * .61f));
                d.fillCircle(53, 15, 4, argb(p.ink, a * .72f));
                break;
            }
            case "extra_life": {
                d.fillRect(3, 3, w - 6, 62, argb(focused ? p.focusBg : p.surface, a));
                d.strokeRoundRect(3, 3, w - 6, 62, 0, 4, argb(focused ? p.ink : p.border, a));
                break;
            }
            case "cutout": {
                int sticker = p.cutoutStickers[Math.abs(slotIdx) % 4];
                float radius = slotIdx % 2 == 0 ? 29 : 10;
                d.strokeRoundRect(34, 6, w - 40, h - 12, radius, 11, argb(p.bg, a));
                d.fillRoundRect(34, 6, w - 40, h - 12, radius, argb(sticker, a));
                d.strokeRoundRect(34, 6, w - 40, h - 12, radius, 4, argb(p.ink, a));
                if (focused) {
                    float mid = h / 2;
                    float[] pointer = { 2, mid - 18, 31, mid, 2, mid + 18, 8, mid, 2, mid - 18 };
                    d.fillPath(pointer, argb(p.ink, a));
                    d.strokePath(pointer, 3, argb(p.bg, a));
                }
                break;
            }
            case "louver": {
                float slant = Math.min(11f, Math.max(7f, h * 0.08f));
                int fill = focused ? p.focusBg : p.surface;
                d.fillPath(new float[] { slant, 0, w, 0, w - slant, h, 0, h }, argb(fill, a));
                d.line(slant, 1f, w - 1f, 1f, 1.5f, argb(mixRgb(fill, 0xFFFFFF, focused ? 0.55 : 0.28), a));
                if (focused) {
                    float barY = h >= 100f ? 84f : Math.max(h - 24f, h * 0.58f);
                    float barH = h >= 100f ? Math.min(30f, Math.max(12f, h - barY - 16f)) : 12f;
                    if (level.hasLevel && barY + 6f < h) {
                        addLouverBars(d, 34f, barY, w - 68f, barH, p.focusInk, mixRgb(p.focusBg, p.focusInk, 0.22), level, a);
                    }
                } else {
                    for (int r = 0; r < 3; r++) {
                        d.fillPath(new float[] {
                                w - 72f + 5f, h * 0.26f + r * 10f,
                                w - 22f, h * 0.26f + r * 10f,
                                w - 27f, h * 0.26f + r * 10f + 5f,
                                w - 72f, h * 0.26f + r * 10f + 5f
                        }, argb(mixRgb(p.surface, p.ink, 0.24), a * 0.72f));
                    }
                }
                break;
            }
            case "form_club": {
                if (focused) d.fillRoundRect(0, 0, w, h, 2, argb(p.ink, a));
                addFormShape(d, w * .5f, 41, 30, Math.abs(slotIdx) % 4, p, a);
                break;
            }
            default:
                break;
        }
        return d;
    }

    // -------------------------------------------------------------------------
    // Shared Vector Helpers
    // -------------------------------------------------------------------------

    private static final class Poly {
        private float[] pts = new float[64];
        private int len = 0;
        private float lx = 0f, ly = 0f;

        Poly moveTo(float x, float y) { add(x, y); return this; }
        Poly lineTo(float x, float y) { add(x, y); return this; }

        Poly quadTo(float cx, float cy, float x, float y, int steps) {
            float x0 = lx, y0 = ly;
            for (int i = 1; i <= steps; i++) {
                float t = i / (float) steps;
                float mt = 1f - t;
                add(mt * mt * x0 + 2f * mt * t * cx + t * t * x,
                    mt * mt * y0 + 2f * mt * t * cy + t * t * y);
            }
            return this;
        }

        Poly closeLoop() {
            if (len >= 2) add(pts[0], pts[1]);
            return this;
        }

        private void add(float x, float y) {
            if (len + 2 > pts.length) pts = Arrays.copyOf(pts, pts.length * 2);
            pts[len++] = x;
            pts[len++] = y;
            lx = x;
            ly = y;
        }

        float[] toArray() { return Arrays.copyOf(pts, len); }
    }

    private static float[] transformPoints(float tx, float ty, float sc, float deg, float[] pts) {
        float[] out = new float[pts.length];
        double rad = Math.toRadians(deg);
        float c = (float) Math.cos(rad);
        float s = (float) Math.sin(rad);
        for (int i = 0; i + 1 < pts.length; i += 2) {
            float x = pts[i] * sc;
            float y = pts[i + 1] * sc;
            out[i] = tx + x * c - y * s;
            out[i + 1] = ty + x * s + y * c;
        }
        return out;
    }

    private static float[] folderCardPath(float ox, float oy, float fw, float fh, float tabW) {
        float tw = Math.max(24f, Math.min(tabW, fw - 36f));
        return new Poly()
                .moveTo(ox, oy + 18f)
                .quadTo(ox, oy, ox + 18f, oy, 4)
                .lineTo(ox + tw - 12f, oy)
                .quadTo(ox + tw, oy, ox + tw + 8f, oy + 13f, 4)
                .lineTo(ox + tw + 21f, oy + 28f)
                .lineTo(ox + fw - 15f, oy + 28f)
                .quadTo(ox + fw, oy + 28f, ox + fw, oy + 43f, 4)
                .lineTo(ox + fw, oy + fh - 16f)
                .quadTo(ox + fw, oy + fh, ox + fw - 16f, oy + fh, 4)
                .lineTo(ox + 16f, oy + fh)
                .quadTo(ox, oy + fh, ox, oy + fh - 16f, 4)
                .toArray();
    }

    private static float[] folderChipPath(float ox, float oy, float fw, float fh, float tabW) {
        float tw = Math.max(20f, Math.min(tabW, fw - 26f));
        return new Poly()
                .moveTo(ox, oy + 12f)
                .quadTo(ox, oy, ox + 12f, oy, 4)
                .lineTo(ox + tw - 8f, oy)
                .quadTo(ox + tw, oy, ox + tw + 6f, oy + 10f, 4)
                .lineTo(ox + tw + 16f, oy + 20f)
                .lineTo(ox + fw - 10f, oy + 20f)
                .quadTo(ox + fw, oy + 20f, ox + fw, oy + 30f, 4)
                .lineTo(ox + fw, oy + fh - 12f)
                .quadTo(ox + fw, oy + fh, ox + fw - 12f, oy + fh, 4)
                .lineTo(ox + 12f, oy + fh)
                .quadTo(ox, oy + fh, ox, oy + fh - 12f, 4)
                .toArray();
    }

    private static float[] roundedCornersPoly(float x, float y, float w, float h,
                                              float rTL, float rTR, float rBR, float rBL) {
        float maxR = Math.min(w, h) * 0.5f;
        float tl = Math.max(0f, Math.min(rTL, maxR));
        float tr = Math.max(0f, Math.min(rTR, maxR));
        float br = Math.max(0f, Math.min(rBR, maxR));
        float bl = Math.max(0f, Math.min(rBL, maxR));
        Poly p = new Poly();
        p.moveTo(x, y + tl);
        if (tl > 0f) p.quadTo(x, y, x + tl, y, 6);
        p.lineTo(x + w - tr, y);
        if (tr > 0f) p.quadTo(x + w, y, x + w, y + tr, 6);
        p.lineTo(x + w, y + h - br);
        if (br > 0f) p.quadTo(x + w, y + h, x + w - br, y + h, 6);
        p.lineTo(x + bl, y + h);
        if (bl > 0f) p.quadTo(x, y + h, x, y + h - bl, 6);
        return p.toArray();
    }

    private static float[] rotatedRectPoly(float cx, float cy, float w, float h, float deg) {
        float hw = w * 0.5f, hh = h * 0.5f;
        return transformPoints(cx, cy, 1f, deg, new float[] {
                -hw, -hh, hw, -hh, hw, hh, -hw, hh
        });
    }

    private static void addPorcelainKnob(DrawList d, MotifPalette p, float cx, float cy,
                                         float sc, int level, boolean focused, float a) {
        float rOuter = 39f * sc;
        d.linearGradRect(cx - rOuter, cy - rOuter, rOuter * 2f, rOuter * 2f, rOuter,
                argb(mixRgb(p.bg, 0x000000, 0.16), a), argb(p.gradTop, a), true);
        d.fillCircle(cx, cy + sc, 34f * sc, argb(mixRgb(p.bg, 0x000000, 0.25), a));
        float rCap = 33f * sc;
        int capTop = focused ? mixRgb(p.primary, 0xFFFFFF, 0.18) : p.gradTop;
        int capBot = focused ? p.primary : p.bg;
        d.linearGradRect(cx - rCap, cy - sc - rCap, rCap * 2f, rCap * 2f, rCap,
                argb(capTop, a), argb(capBot, a), true);
        d.strokeCircle(cx, cy - sc, rCap, Math.max(1f, 2f * sc),
                argb(focused ? p.primary : p.gradTop, a));
        float angle = -130f + Math.max(0, Math.min(100, level)) * 2.6f;
        int ptrRgb = focused ? mixRgb(p.secondary, 0xFFF4D0, 0.35) : p.secondary;
        float[] seg = transformPoints(cx, cy, sc, angle, new float[] { 0f, -29.2f, 0f, -25.8f });
        d.line(seg[0], seg[1], seg[2], seg[3], Math.max(2f, 5.6f * sc), argb(ptrRgb, a));
    }

    private static void addCanopySprig(DrawList d, MotifPalette p, float x, float y,
                                       float sc, float rotDeg, int level, float a) {
        int[] filled = {
                mixRgb(p.bg, p.primary, 0.45),
                p.primary,
                mixRgb(p.bg, p.primary, 0.65),
                p.secondary
        };
        int empty = mixRgb(p.bg, 0xFFFFFF, 0.22);
        float[] stem = transformPoints(x, y, sc, rotDeg,
                new Poly().moveTo(0f, 0f).quadTo(42f, -60f, 72f, -123f, 8).toArray());
        d.strokePath(stem, Math.max(1.2f, 2.6f * sc), argb(mixRgb(p.primary, p.bg, 0.25), a));
        float[] unitLeaf = new Poly()
                .moveTo(0f, 0f)
                .quadTo(-36f, -7f, -29f, -48f, 6)
                .quadTo(4f, -36f, 0f, 0f, 6)
                .toArray();
        float[] unitVein = new Poly()
                .moveTo(-2f, -5f)
                .quadTo(-14f, -18f, -22f, -36f, 4)
                .toArray();
        for (int j = 0; j < 7; j++) {
            float lsc = 0.72f + (j % 3) * 0.12f;
            float lrot = (j % 2 == 1) ? 88f : 14f;
            float lx = j * 10f, ly = -j * 17f;
            int fillRgb = (j * 14 < level) ? filled[j % 4] : empty;
            float[] leafPts = transformPoints(x, y, sc, rotDeg,
                    transformPoints(lx, ly, lsc, lrot, unitLeaf));
            float[] veinPts = transformPoints(x, y, sc, rotDeg,
                    transformPoints(lx, ly, lsc, lrot, unitVein));
            d.fillPath(leafPts, argb(fillRgb, a));
            d.strokePath(veinPts, Math.max(0.8f, 1.7f * sc), argb(p.bg, a * 0.35f));
        }
    }

    private static void addWhisperWaves(DrawList d, MotifPalette p, float x, float cy,
                                        int level, float sc, float a) {
        int[] heights = { 6, 10, 17, 22, 10, 15, 28, 20, 10, 16, 19, 12, 8, 6 };
        int dim = argb(mixRgb(p.bg, p.ink, 0.36), a * 0.85f);
        int lit = argb(p.primary, a);
        for (int j = 0; j < 14; j++) {
            float bh = heights[j] * sc;
            d.fillRoundRect(x + j * 6f * sc, cy - bh * 0.5f, 3.3f * sc, bh, 2f * sc,
                    (j * 100 < level * 14) ? lit : dim);
        }
    }

    private static void addStereoCase(DrawList d, MotifPalette p, float w, float h, float a) {
        d.linearGradRect(3f, 3f, w - 6f, h - 6f, 12f, new int[] {
                argb(mixRgb(p.bg, 0x000000, 0.12), a),
                argb(mixRgb(p.bg, p.secondary, 0.45), a),
                argb(p.bg, a),
                argb(mixRgb(p.bg, 0x000000, 0.30), a)
        }, null, "h");
        d.strokeRoundRect(3f, 3f, w - 6f, h - 6f, 12f, 3.5f, argb(mixRgb(p.bg, 0x000000, 0.35), a));
        for (int j = 0; j < 8; j++) {
            float gx = 6f + ((j * 7) % 14);
            int gc = (j % 2 != 0) ? argb(p.secondary, a * 0.28f) : argb(0x000000, a * 0.25f);
            d.strokePath(new Poly().moveTo(gx, 9f).quadTo(gx + 3f, 9f + h * 0.5f, gx, h - 9f, 5).toArray(), 1f, gc);
            d.strokePath(new Poly().moveTo(w - gx, 9f).quadTo(w - gx + 3f, 9f + h * 0.5f, w - gx, h - 9f, 5).toArray(), 1f, gc);
        }
        d.linearGradRect(21f, 5f, w - 42f, h - 10f, 5f, new int[] {
                argb(mixRgb(p.secondary, 0xFFFFFF, 0.48), a),
                argb(p.secondary, a),
                argb(mixRgb(p.secondary, 0xFFFFFF, 0.36), a),
                argb(mixRgb(p.secondary, 0x000000, 0.22), a)
        }, null, "v");
        d.linearGradRect(25f, 9f, w - 50f, h - 18f, 3f, new int[] {
                argb(mixRgb(p.bg, 0xFFFFFF, 0.14), a),
                argb(mixRgb(p.bg, 0x000000, 0.36), a),
                argb(mixRgb(p.bg, 0x000000, 0.52), a)
        }, null, "v");
        float[] sx = { 12f, w - 12f };
        float[] sy = { 15f, h - 15f };
        int screwFill = argb(mixRgb(p.bg, 0x000000, 0.35), a);
        int screwSlot = argb(p.secondary, a);
        for (int i = 0; i < 2; i++) {
            for (int k = 0; k < 2; k++) {
                d.fillCircle(sx[i], sy[k], 3.4f, screwFill);
                d.line(sx[i] - 2f, sy[k] + 2f, sx[i] + 2f, sy[k] - 2f, 1f, screwSlot);
            }
        }
    }

    private static void addStereoMeter(DrawList d, MotifPalette p, float x, float y,
                                       float sc, int level, float a) {
        int redZone = mixRgb(p.secondary, 0xBC411E, 0.72);
        int darkInk = mixRgb(p.bg, 0x1A1008, 0.6);
        d.fillRoundRect(x - 114f * sc, y - 82f * sc, 228f * sc, 92f * sc, 8f * sc, argb(0x171415, a));
        d.linearGradRect(x - 108f * sc, y - 76f * sc, 216f * sc, 80f * sc, 4f * sc, new int[] {
                argb(mixRgb(p.ink, p.primary, 0.14), a),
                argb(mixRgb(p.ink, p.primary, 0.38), a),
                argb(mixRgb(p.secondary, p.primary, 0.35), a)
        }, null, "v");
        d.strokeRoundRect(x - 108f * sc, y - 76f * sc, 216f * sc, 80f * sc, 4f * sc,
                Math.max(1f, 2f * sc), argb(p.secondary, a));
        float[] scaleArc = transformPoints(x, y, sc, 0f,
                new Poly().moveTo(-86f, -29f).quadTo(0f, -85f, 86f, -29f, 12).toArray());
        d.strokePath(scaleArc, Math.max(1f, 2f * sc), argb(darkInk, a));
        float[] redArc = transformPoints(x, y, sc, 0f,
                new Poly().moveTo(45f, -49f).quadTo(70f, -41f, 86f, -29f, 6).toArray());
        d.strokePath(redArc, Math.max(2f, 5f * sc), argb(redZone, a));
        for (int j = 0; j < 25; j++) {
            float deg = -35f + j * (70f / 24f);
            float outerY = (j % 3 != 0) ? -145f : -150f;
            float[] localTick = transformPoints(0f, 82f, 1f, deg, new float[] { 0f, -139f, 0f, outerY });
            float[] tick = transformPoints(x, y, sc, 0f, localTick);
            d.line(tick[0], tick[1], tick[2], tick[3],
                    Math.max(0.8f, (j % 3 != 0 ? 1.4f : 2.5f) * sc),
                    argb(j > 18 ? redZone : darkInk, a));
        }
        int vv = Math.max(0, Math.min(100, level));
        float nx = (vv - 50f) * 1.6f;
        float ny = -63f + (vv - 50f) * (vv - 50f) * 0.009f;
        float pivotY = y + 6f * sc;
        d.beginPart("needle", x, pivotY);
        d.line(x, pivotY, x + nx * sc, y + ny * sc, Math.max(1.5f, 3.6f * sc), argb(redZone, a));
        d.endPart();
        d.fillRoundRect(x - 17f * sc, y - 7f * sc, 34f * sc, 12f * sc, 6f * sc, argb(darkInk, a));
    }

    private static float[] odeonContour(float z, float dw, float dh, float s, float s2) {
        return new float[] {
                z, z + s, z + s2, z + s, z + s2, z + s2, z + s, z + s2, z + s, z,
                z + dw - s, z, z + dw - s, z + s2, z + dw - s2, z + s2, z + dw - s2, z + s, z + dw, z + s,
                z + dw, z + dh - s, z + dw - s2, z + dh - s, z + dw - s2, z + dh - s2, z + dw - s, z + dh - s2, z + dw - s, z + dh,
                z + s, z + dh, z + s, z + dh - s2, z + s2, z + dh - s2, z + s2, z + dh - s, z, z + dh - s,
                z, z + s
        };
    }

    // Emits exactly 3 ops (plate fill + outer & inner stepped Deco borders).
    private static void addOdeonFrame(DrawList d, MotifPalette p, float w, float h, float a, float step) {
        float s = Math.min(step, Math.min(w, h) * 0.25f);
        float s2 = Math.round(s * 0.55f);
        float[] outer = odeonContour(3f, w - 6f, h - 6f, s, s2);
        float[] inner = odeonContour(10f, w - 20f, h - 20f, s, s2);
        d.fillPath(outer, argb(p.bg, a));
        d.strokePath(outer, 1.9f, argb(p.primary, a));
        d.strokePath(inner, 1.9f, argb(p.primary, a));
    }

    private static void addOdeonSun(DrawList d, MotifPalette p, float x, float y, float sc, float a) {
        int gold = argb(p.primary, a);
        for (int j = 0; j < 17; j++) {
            float tip = (j % 2 != 0) ? -71f : -83f;
            float[] ray = transformPoints(x, y, sc, -80f + j * 10f,
                    new float[] { -2f, -18f, 0f, tip, 2f, -18f });
            d.fillPath(ray, gold);
        }
        d.fillCircle(x, y, 14f * sc, gold);
        d.fillRect(x - 84f * sc, y, 169f * sc, 17f * sc, argb(p.bg, a));
        d.line(x - 84f * sc, y, x + 84f * sc, y, Math.max(1.5f, 3f * sc), gold);
        d.line(x - 57f * sc, y + 8f * sc, x + 57f * sc, y + 8f * sc, Math.max(1f, 2f * sc), gold);
    }

    private static void addKoiPaper(DrawList d, MotifPalette p, float w, float h, float a) {
        d.fillRoundRect(3f, 3f, w - 6f, h - 6f, 14f, argb(p.bg, a));
        d.strokeRoundRect(3f, 3f, w - 6f, h - 6f, 14f, 2f, argb(p.border, a));
        int fiber = argb(mixRgb(p.bg, p.ink, 0.35), a * 0.14f);
        int spanX = Math.max(20, (int) (w - 30f));
        int spanY = Math.max(16, (int) (h - 20f));
        for (int j = 0; j < 28; j++) {
            float fx = 13f + ((j * 157) % spanX);
            float fy = 10f + ((j * 71) % spanY);
            d.line(fx, fy, fx + 6f, fy - 2f, 1f, fiber);
        }
    }

    private static void addKoiSwash(DrawList d, MotifPalette p, float x, float y, float sc, float a) {
        float[] wave = transformPoints(x, y, sc, 0f, new Poly()
                .moveTo(0f, 0f)
                .quadTo(-21f, -58f, 41f, -104f, 6)
                .quadTo(-9f, -61f, 5f, 2f, 6)
                .quadTo(32f, 59f, 100f, 36f, 6)
                .quadTo(25f, 70f, 0f, 0f, 6)
                .toArray());
        d.fillPath(wave, argb(p.secondary, a * 0.48f));
        float[] r1 = transformPoints(x, y, sc, 0f,
                new Poly().moveTo(-5f, 26f).quadTo(-40f, -52f, 17f, -87f, 6).toArray());
        float[] r2 = transformPoints(x, y, sc, 0f,
                new Poly().moveTo(46f, 55f).quadTo(80f, 61f, 125f, 31f, 6).toArray());
        d.strokePath(r1, Math.max(0.9f, 1.7f * sc), argb(p.secondary, a * 0.78f));
        d.strokePath(r2, Math.max(0.9f, 1.7f * sc), argb(p.secondary, a * 0.78f));
        d.fillCircle(x + 21f * sc, y + 53f * sc, Math.max(1.2f, 3f * sc), argb(p.secondary, a));
        d.fillCircle(x + 39f * sc, y + 60f * sc, Math.max(0.9f, 1.8f * sc), argb(p.secondary, a));
    }

    private static void addDeparturesPlate(DrawList d, MotifPalette p, float w, float h, float a) {
        d.fillRoundRect(3f, 3f, w - 6f, h - 6f, 12f, argb(p.bg, a));
        d.strokeRoundRect(3f, 3f, w - 6f, h - 6f, 12f, 2.8f, argb(p.border, a));
        d.strokeRoundRect(9f, 9f, w - 18f, h - 18f, 8f, 1.8f, argb(0x000000, a * 0.72f));
    }

    private static void addDeparturesCaution(DrawList d, MotifPalette p, float x, float y, int n, float a) {
        int col = argb(p.primary, a);
        for (int k = 0; k < n; k++) {
            float cx = x + k * 14f;
            d.fillPath(new float[] { cx, y + 10f, cx + 5f, y, cx + 12f, y, cx + 7f, y + 10f }, col);
        }
    }

    private static void addBonbonShell(DrawList d, MotifPalette p, float w, float h, float a) {
        float r = Math.min(48f, h * 0.5f);
        d.fillRoundRect(4f, 6f, w - 8f, h - 9f, r, argb(mixRgb(p.bg, 0x000000, 0.42), a));
        d.linearGradRect(4f, 3f, w - 8f, h - 10f, r, new int[] {
                argb(mixRgb(p.bg, 0xFFFFFF, 0.24), a),
                argb(p.bg, a),
                argb(mixRgb(p.bg, 0x000000, 0.28), a)
        }, null, "slant");
        d.strokeRoundRect(4f, 3f, w - 8f, h - 10f, r, 3f, argb(mixRgb(p.bg, 0xFFFFFF, 0.42), a));
    }

    private static void addBonbonPopstar(DrawList d, MotifPalette p, float x, float y,
                                         float sc, float rotDeg, float a) {
        float[] star = transformPoints(x, y, sc, rotDeg, new Poly()
                .moveTo(-6f, -40f)
                .quadTo(0f, -58f, 8f, -40f, 5)
                .quadTo(11f, -16f, 39f, -9f, 5)
                .quadTo(58f, 0f, 39f, 9f, 5)
                .quadTo(15f, 13f, 8f, 40f, 5)
                .quadTo(0f, 58f, -8f, 40f, 5)
                .quadTo(-13f, 14f, -39f, 9f, 5)
                .quadTo(-58f, 0f, -39f, -9f, 5)
                .quadTo(-12f, -16f, -6f, -40f, 5)
                .closeLoop()
                .toArray());
        d.fillGradPath(star, new int[] {
                argb(mixRgb(p.primary, 0xFFFFFF, 0.48), a),
                argb(p.primary, a),
                argb(mixRgb(p.primary, 0x000000, 0.16), a)
        }, null, x, y - 50f * sc, x, y + 50f * sc);
        d.strokePath(star, Math.max(1.5f, 3f * sc), argb(mixRgb(p.primary, 0xFFFFFF, 0.55), a));
        float[] gloss = transformPoints(x, y, sc, rotDeg,
                new Poly().moveTo(-23f, -4f).quadTo(-5f, -8f, -3f, -29f, 5).toArray());
        d.strokePath(gloss, Math.max(1.8f, 4f * sc), argb(0xFFFCE6, a * 0.92f));
    }

    private static float[] pixelFrameContour(float inset, float notch, float w, float h) {
        return new float[] {
                inset, notch, notch, notch, notch, inset,
                w - notch, inset, w - notch, notch, w - inset, notch,
                w - inset, h - notch, w - notch, h - notch, w - notch, h - inset,
                notch, h - inset, notch, h - notch, inset, h - notch,
                inset, notch
        };
    }

    private static void addPixelFrame(DrawList d, MotifPalette p, float w, float h, float a, float notch) {
        float n = Math.min(notch, Math.min(w, h) * 0.25f);
        float n2 = Math.min(n + 6f, Math.min(w, h) * 0.35f);
        float[] outer = pixelFrameContour(4f, n, w, h);
        float[] inner = pixelFrameContour(10f, n2, w, h);
        d.fillPath(outer, argb(p.bg, a));
        d.strokePath(outer, 5f, argb(mixRgb(p.bg, 0x080618, 0.5), a));
        d.strokePath(inner, 3.5f, argb(p.border, a));
    }

    private static void addPixelPowerBar(DrawList d, MotifPalette p, float x, float y,
                                         float w, float h, int level, float a) {
        int empty = argb(mixRgb(p.bg, p.surface, 0.72), a * 0.92f);
        int onCol = argb(p.secondary, a);
        float segW = w / 10f;
        for (int j = 0; j < 10; j++) {
            boolean on = ((j + 0.5) * 10.0) <= level;
            d.fillRect(x + j * segW, y, Math.max(2f, segW - 3f), h, on ? onCol : empty);
        }
    }

    private static void addPixelHills(DrawList d, MotifPalette p, float x, float y, float w, float h, float a) {
        int c1 = argb(mixRgb(p.bg, p.border, 0.34), a);
        int c2 = argb(mixRgb(p.bg, p.surface, 0.62), a);
        int grassTop = argb(p.secondary, a);
        int grassBot = argb(mixRgb(p.secondary, p.bg, 0.62), a);
        int cols = Math.max(12, (int) Math.floor(w / 10f));
        float bw = w / cols;
        for (int j = 0; j < cols; j++) {
            float v = Math.round(h * (0.28 + 0.34 * (0.5 + 0.3 * Math.sin(j * 0.62) + 0.2 * Math.cos(j * 0.34))));
            d.fillRect(x + j * bw, y + h - v - 10f, bw + 0.5f, v, c1);
            d.fillRect(x + j * bw, y + h - v * 0.52f - 10f, bw + 0.5f, v * 0.52f, c2);
        }
        d.fillRect(x, y + h - 12f, w, 6f, grassTop);
        d.fillRect(x, y + h - 6f, w, 7f, grassBot);
    }

    private static void addCutoutSticker(DrawList d, MotifPalette p, float x, float y,
                                         float w, float h, float r, int fillRgb, float deg, float a) {
        int dieCut = argb(mixRgb(p.bg, 0xFFFFFF, 0.85), a);
        int inkCol = argb(p.ink, a);
        float cx = x + w * 0.5f, cy = y + h * 0.5f;
        float[] base = roundedCornersPoly(-w * 0.5f, -h * 0.5f, w, h, r, r, r, r);
        float[] closedBase = Arrays.copyOf(base, base.length + 2);
        closedBase[base.length] = base[0];
        closedBase[base.length + 1] = base[1];
        float[] shadowLocal = new float[closedBase.length];
        for (int i = 0; i < closedBase.length; i += 2) {
            shadowLocal[i] = closedBase[i] + 4f;
            shadowLocal[i + 1] = closedBase[i + 1] + 6f;
        }
        float[] shadowPts = transformPoints(cx, cy, 1f, deg, shadowLocal);
        float[] mainPts = transformPoints(cx, cy, 1f, deg, closedBase);
        d.fillPath(shadowPts, inkCol);
        d.strokePath(shadowPts, 4.5f, inkCol);
        d.strokePath(mainPts, 9f, dieCut);
        d.fillPath(mainPts, argb(fillRgb, a));
        d.strokePath(mainPts, 3.5f, inkCol);
    }

    private static void addCutoutBolt(DrawList d, MotifPalette p, float x, float y,
                                      float sc, float rotDeg, float a) {
        int dieCut = argb(mixRgb(p.bg, 0xFFFFFF, 0.85), a);
        int boltFill = argb(mixRgb(p.secondary, 0xFFDA54, 0.72), a);
        int inkCol = argb(p.ink, a);
        float[] bolt = transformPoints(x, y, sc, rotDeg, new float[] {
                -10f, -49f, 28f, -49f, 8f, -10f, 34f, -10f,
                -25f, 48f, -8f, 6f, -31f, 6f, -10f, -49f
        });
        d.strokePath(bolt, Math.max(4f, 13f * sc), dieCut);
        d.fillPath(bolt, boltFill);
        d.strokePath(bolt, Math.max(1.5f, 4.5f * sc), inkCol);
    }

    private static void addLouverCasing(DrawList d, MotifPalette p, float w, float h, float a) {
        d.linearGradRect(3f, 3f, w - 6f, h - 6f, 16f, new int[] {
                argb(mixRgb(p.bg, 0xFFFFFF, 0.14), a),
                argb(p.bg, a),
                argb(mixRgb(p.bg, 0x000000, 0.35), a)
        }, null, "v");
        d.strokeRoundRect(3f, 3f, w - 6f, h - 6f, 16f, 2.5f, argb(p.border, a));
    }

    private static void addLouverVanes(DrawList d, MotifPalette p, float x, float y,
                                       float w, float h, int num, int litPct, float a) {
        if (num <= 0) return;
        float z = h / num;
        int[] litGrad = {
                argb(mixRgb(p.primary, 0xFFFFFF, 0.45), a),
                argb(p.primary, a),
                argb(mixRgb(p.primary, 0x000000, 0.12), a)
        };
        int[] dimGrad = {
                argb(mixRgb(p.surface, 0xFFFFFF, 0.22), a),
                argb(p.surface, a),
                argb(mixRgb(p.surface, 0x000000, 0.25), a)
        };
        int litEdge = argb(mixRgb(p.primary, 0xFFFFFF, 0.65), a);
        int dimEdge = argb(mixRgb(p.surface, 0xFFFFFF, 0.35), a);
        for (int j = 0; j < num; j++) {
            boolean active = (j / (float) num) * 100f < litPct;
            float vy = y + j * z;
            float vh = Math.max(2f, z - 2f);
            float[] vane = { x, vy, x + w, vy, x + w - 9f, vy + vh, x - 9f, vy + vh };
            d.fillGradPath(vane, active ? litGrad : dimGrad, null, x, vy, active ? x + w : x, vy + vh);
            d.line(x, vy, x + w, vy, 1.3f, active ? litEdge : dimEdge);
        }
    }

    // Flattened Studio contours. Project the fish around the same center on
    // cards, chips and controls. Only the forked tail has a live pivot.
    private static float[] koiPath(float x, float y, float r, float... points) {
        float scale = r / 68f;
        for (int i = 0; i < points.length; i += 2) {
            float u = points[i], v = points[i + 1];
            points[i] = x + scale * (.682f * u - .7314f * v);
            points[i + 1] = y + scale * (.7314f * u + .682f * v);
        }
        return points;
    }

    private static void addKoiMark(DrawList d, float cx, float cy, float r, MotifPalette p, float a) {
        int fins = argb(mixRgb(p.primary, p.bg, .38), a);
        int red = argb(p.primary, a), ink = argb(p.ink, a);
        d.fillPath(koiPath(cx, cy, r, 22,-9, 30,-7, 37,-2, 41,5, 44,13, 15,6), fins);
        d.fillPath(koiPath(cx, cy, r, -17,-22, -29,-19, -37,-14, -43,-7, -46,2, -32,2, -17,-3), fins);
        float[] outline = koiPath(cx, cy, r, 1,-62, 12,-60, 20,-53, 24,-42, 25,-29, 24,-14, 21,3, 18,17,
                16,28, 16,38, 19,46, 23,53, 12,46, 2,37, -7,26, -14,15, -24,-9, -27,-25, -26,-39,
                -22,-50, -15,-57, -7,-61, 1,-62);
        d.fillPath(outline, argb(mixRgb(p.bg, 0xFFFFFF, .80), a));
        d.strokePath(outline, Math.max(1f, r * .021f), argb(p.ink, .45f * a));
        d.fillPath(koiPath(cx, cy, r, -22,-47, -14,-56, -6,-61, 4,-62, 14,-57, 22,-38,
                18,-32, 10,-28, -4,-28, -13,-27, -19,-33), red);
        d.fillPath(koiPath(cx, cy, r, -24,-7, -16,-14, -5,-15, 5,-9, 16,-10, 19,0, 10,8, -5,8, 1,27, -11,18), red);
        d.fillPath(koiPath(cx, cy, r, -10,-23, -7,-33, 2,-35, 10,-24, 5,-13), ink);
        d.fillPath(koiPath(cx, cy, r, -23,0, -13,4, -8,16), ink);
        d.fillPath(koiPath(cx, cy, r, 10,23, 16,32, 16,41, 6,27), ink);
        float[] eyes = koiPath(cx, cy, r, -19,-47, 16,-48);
        for (int i = 0; i < 4; i += 2) {
            d.fillCircle(eyes[i], eyes[i + 1], r * .059f, ink);
            d.fillCircle(eyes[i], eyes[i + 1], r * .036f, argb(p.bg, a));
        }
        float rootX = cx - r * .212f, rootY = cy + r * .419f;
        d.beginPart("tail", rootX, rootY);
        addKoiTailOnly(d, rootX, rootY, r, p, a);
        d.endPart();
    }

    private static void addKoiTailOnly(DrawList d, float rootX, float rootY, float r, MotifPalette p, float a) {
        d.fillPath(koiPath(rootX, rootY, r, -4,-7, -8,9, -7,24, -2,41, 8,57, 10,48,
                15,40, 23,37, 16,31, 10,21, 7,10, 6,-2), argb(p.primary, a));
    }

    private static void addIris(DrawList d, float cx, float cy, float r, MotifPalette p, LiveLevel lv, float a) {
        addIris(d, cx, cy, r, p, lv, a, false);
    }

    private static void addIris(DrawList d, float cx, float cy, float r, MotifPalette p, LiveLevel lv, float a, boolean caption) {
        float u = r / 111f;
        d.fillCircle(cx, cy, r, argb(mixRgb(p.bg, 0x05040B, .6), a));
        d.strokeCircle(cx, cy, r, Math.max(1f, 2f * u), argb(p.border, a));
        for (int i = 0; i < 48; i++) {
            double theta = (i * 7.5 - 90) * Math.PI / 180;
            float x = (float)Math.cos(theta) * u, y = (float)Math.sin(theta) * u;
            boolean major = i % 6 == 0;
            float inside = major ? 89 : 97;
            d.line(cx + x * 101, cy + y * 101, cx + x * inside, cy + y * inside,
                    Math.max(.5f, (major ? 3f : 1.5f) * u), argb(major ? p.primary : p.secondary, major ? a : a * .65f));
        }
        d.fillCircle(cx, cy, 86 * u, argb(p.surface, a));
        d.beginPart("blades", cx, cy);
        // Each curved outer edge spans 45 degrees. The inner pair forms a
        // continuous aperture around the live value, even when fully closed.
        float inner = (caption ? 50f + lv.level * .27f : 15f + lv.level * .44f) * u;
        for (int i = 0; i < 8; i++) {
            double angle = (i * 45 - 8) * Math.PI / 180;
            float[] points = new float[22];
            for (int k = 0; k <= 8; k++) {
                double t = angle + k * Math.PI / 32;
                points[2 * k] = cx + (float)Math.sin(t) * 89 * u;
                points[2 * k + 1] = cy - (float)Math.cos(t) * 89 * u;
            }
            for (int k = 0; k < 2; k++) {
                double t = angle + (3 - 2 * k) * Math.PI / 8;
                points[18 + 2 * k] = cx + (float)Math.sin(t) * inner;
                points[19 + 2 * k] = cy - (float)Math.cos(t) * inner;
            }
            d.fillPath(points, argb(p.irisBlades[i], a));
            d.line(points[0], points[1], points[20], points[21], Math.max(.4f, u), argb(p.bg, a));
        }
        d.endPart();
        d.fillCircle(cx, cy, inner - 2 * u, argb(mixRgb(p.bg, 0x050410, .6), a));
        if (!caption) {
            d.fillCircle(cx - 13 * u, cy - 14 * u, 7 * u, argb(0xFFFFFF, a * .28f));
            d.fillCircle(cx + 12 * u, cy + 7 * u, 15 * u, argb(p.surface, a * .72f));
        }
    }

    private static void addLouverBars(DrawList d, float x, float y, float w, float h, int onCol, int offCol, LiveLevel lv, float a) {
        int n = h >= 20f ? 25 : 16;
        float step = w / n;
        int lit = (int) Math.round(n * (lv.level / 100.0));
        for (int i = 0; i < n; i++) {
            float bx = x + i * step;
            float bw = Math.max(2f, step * 0.62f);
            d.fillPath(new float[] { bx + 3, y, bx + 3 + bw, y, bx + bw, y + h, bx, y + h },
                    argb(i < lit ? onCol : offCol, a));
        }
    }
}
