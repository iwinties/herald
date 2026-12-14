package co.tbrkr.herald;

import java.util.Collections;
import java.util.Map;

/** Shared geometry for a card, chip or dock. All sizes follow the TV height. */
final class SurfaceDetails {
    static final Map<String,Object> DEFAULTS = Collections.unmodifiableMap(Json.fields(
            "pattern", "none", "pattern_tile", "auto", "pattern_spacing", "normal", "pattern_color", "auto", "pattern_opacity", 15,
            "pattern_mode", "repeat", "pattern_x", -1, "pattern_y", -1, "pattern_scale", 100,
            "stripe", "none", "stripe_color", "auto", "stripe_width", "normal"));
    // Card-only light. Chips and dock shapes never run a background animation.
    static final Map<String,Object> CARD = Collections.unmodifiableMap(Json.fields(
            "background_effect", "none", "effect_motion", "still", "effect_strength", 80,
            "effect_color", "auto", "effect_highlight_color", "auto", "effect_x", -1, "effect_y", -1, "effect_scale", 100));
    static final String EFFECTS = "none aurora chase prism rain bokeh landscape equalizer contours orbit weave aurora_glass ripples fluted bloom liquid layers";
    static final String MOTION = "still slow normal";

    static int period(String motion, boolean enabled) {
        if (!enabled) return 0;
        return "normal".equals(motion) ? 6500 : "slow".equals(motion) ? 13000 : 0;
    }

    static final String PATTERNS = "none dots grid diagonal rings custom";
    static final String SPACING = "fine normal wide";
    static final String SIDES = "none left right top bottom";
    static final String WIDTHS = "fine normal bold double";

    static boolean enabled(Map<String,Object> s) {
        return s != null && (!"none".equals(s.getOrDefault("pattern","none"))
                || !"none".equals(s.getOrDefault("stripe","none")));
    }

    static Object validate(String key, Object value, String path) {
        switch (key) {
            case "background_effect": return Settings.choice(value, path, EFFECTS);
            case "effect_motion": return Settings.choice(value, path, MOTION);
            case "effect_x": case "effect_y": case "pattern_x": case "pattern_y":
                return Settings.integer(value, path, -1, 100);
            case "pattern_mode": return Settings.choice(value, path, "repeat single");
            case "effect_scale": case "pattern_scale":
                int scale = Settings.integer(value, path, 40, 600);
                if (scale % 10 != 0) throw new Settings.Invalid(path);
                return scale;
            case "effect_strength":
                int strength = Settings.integer(value, path, 20, 100);
                if (strength % 10 != 0) throw new Settings.Invalid(path);
                return strength;
            case "pattern": return Settings.choice(value, path, PATTERNS);
            case "pattern_tile":
                if ("auto".equals(value)) return value;
                if (value instanceof String && ((String)value).length() == 292 &&
                        ((String)value).matches("pt1:[0-9a-f]{288}") && !((String)value).matches("pt1:([05af])\\1+"))
                    return value;
                throw new Settings.Invalid(path);
            case "pattern_spacing": return Settings.choice(value, path, SPACING);
            case "stripe": return Settings.choice(value, path, SIDES);
            case "stripe_width": return Settings.choice(value, path, WIDTHS);
            case "effect_color": case "effect_highlight_color":
            case "stripe_color": case "pattern_color":
                if ("auto".equals(value) || Style.validColor(value)) return value;
                throw new Settings.Invalid(path);
            case "pattern_opacity":
                int percent = Settings.integer(value, path, 5, 35);
                if (percent % 5 != 0) throw new Settings.Invalid(path);
                return percent;
            default: throw new AssertionError(key);
        }
    }

    static int color(Object raw, int fallback) {
        if (!(raw instanceof String) || "auto".equals(raw)) return fallback;
        String hex = (String) raw;
        return (Style.alpha(hex) << 24) | Integer.parseInt(hex.substring(hex.length() - 6), 16);
    }

    /** Coordinates refer to the motif's center inside the surface. -1 preserves one native axis. */
    static final class Placement {
        final int x, y;
        final float scale;
        Placement(Map<String,Object> style, String layer) {
            x = (int)style.getOrDefault(layer + "_x", -1);
            y = (int)style.getOrDefault(layer + "_y", -1);
            scale = (int)style.getOrDefault(layer + "_scale", 100) / 100f;
        }
        boolean edited() { return x >= 0 || y >= 0 || scale != 1f; }
        float x(float w, float automatic) { return x < 0 ? automatic : w * x / 100f; }
        float y(float h, float automatic) { return y < 0 ? automatic : h * y / 100f; }
    }

    // Keep the original pivot even when the designer only changes size.
    static float pivotX(String name, float w) {
        switch (name) {
            case "ripples": case "bloom": case "liquid": case "layers": return .86f * w;
            case "fluted": return .84f * w;
            case "orbit": return .835f * w;
            case "landscape": return .83f * w;
            case "chase": return .62f * w;
            case "prism": return .80f * w;
            case "equalizer": return .84f * w;
            case "contours": return .97f * w;
            case "weave": return .973f * w;
            case "aurora_glass": return .82f * w;
            default: return .5f * w;
        }
    }
    static float pivotY(String name, float w, float h) {
        switch (name) {
            case "ripples": case "bloom": case "liquid": case "layers": return Math.min(.5f*h, .108f*w);
            case "fluted": return .36f * h;
            case "orbit": return .335f * h;
            case "landscape": return .285f * h;
            case "contours": return .04f * h;
            case "weave": return .20f * h;
            case "aurora_glass": return .40f * h;
            case "chase": return 0;
            case "prism": return .43f * h;
            case "equalizer": return .86f * h;
            default: return .5f * h;
        }
    }

    final Placement placement;
    final boolean single;
    final int step, line, stripeWidth, patternColor, stripeColor;
    final float dotRadius;
    final boolean twice;
    final String pattern, stripe, tile;

    // Match the Studio tile. Pairs hold 2-bit ink levels in row order.
    int inkAt(int x, int y) {
        if ("auto".equals(tile)) {
            int r = Math.abs(2*x-23) + Math.abs(2*y-23);
            return r == 16 || r == 18 ? 3 : r <= 4 ? 2 : 0;
        }
        int i = y * 24 + x;
        return (Character.digit(tile.charAt(4 + i/2), 16) >> ((i & 1) == 0 ? 2 : 0)) & 3;
    }

    SurfaceDetails(Map<String,Object> style, int height, int accent, int background, int alpha) {
        placement = new Placement(style, "pattern");
        single = "single".equals(style.get("pattern_mode"));
        pattern = (String) style.getOrDefault("pattern", "none");
        tile = (String) style.getOrDefault("pattern_tile", "auto");
        stripe = (String) style.getOrDefault("stripe", "none");
        Object width = style.get("stripe_width"), spacing = style.get("pattern_spacing");
        twice = "double".equals(width);
        step = ("custom".equals(pattern) ? 2 : 1) * Math.max(6, Math.round(height * ("fine".equals(spacing) ? .016f
                : "wide".equals(spacing) ? .04f : .025f)));
        line = Math.max(1, Math.round(height * .00135f));
        dotRadius = Math.max(.9f, height * .0021f);
        stripeWidth = Math.max(1, Math.round(height * (twice || "fine".equals(width) ? .003f
                : "bold".equals(width) ? .009f : .0055f)));
        int contrast = SurfaceStyle.isLight(background) ? 0xff000000 : 0xffffffff;
        int pct = (int)style.getOrDefault("pattern_opacity", 15);
        patternColor = Style.scaleAlpha(color(style.get("pattern_color"), contrast), Math.round(alpha * pct / 100f));
        stripeColor = Style.scaleAlpha(color(style.get("stripe_color"), accent), alpha);
    }
}
