package co.tbrkr.herald;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** An effective style. Every instance has all fields, in API document order. */
final class Style {
    static final String FREE_BUTTONS = "solid outline underline raised";
    static final String BUTTON_STYLES = FREE_BUTTONS + " glass neon cut keycap ticket";
    static boolean proButton(Object value) {
        return "glass".equals(value) || "neon".equals(value) || "cut".equals(value)
                || "keycap".equals(value) || "ticket".equals(value);
    }
    static final String FOCUS_RINGS = "normal strong large";
    static final Map<String, Object> BUTTON_DEFAULTS = Collections.unmodifiableMap(Json.fields(
            "button_shape", "rounded", "button_spacing", "normal", "button_style", "solid",
            "button_background", "#303A46", "button_text_color", "#DCE3EA",
            "button_focus_background", "#526579", "button_focus_text_color", "#F3F6F8",
            "focus_ring", "normal", "button_border", "none", "button_border_color", "auto",
            "button_focus_border_color", "auto"));
    static final Map<String, Object> TYPOGRAPHY_DEFAULTS = Collections.unmodifiableMap(Json.fields(
            "title_font", "inherit", "title_font_weight", "inherit", "title_text_scale", 100,
            "body_font", "inherit", "body_font_weight", "inherit", "body_text_scale", 100,
            "button_font", "inherit", "button_font_weight", "inherit", "button_text_scale", 100,
            "chip_font", "inherit", "chip_font_weight", "inherit", "chip_text_scale", 100));
    static final Map<String, Object> CHIP_FOCUS_DEFAULTS = Collections.unmodifiableMap(Json.fields(
            "chip_focus_background", "#283B4A", "chip_focus_text_color", "#F3F8FF", "chip_focus_border_color", "#C7EAFF",
            "chip_tooltip_font", "sans", "chip_tooltip_font_weight", "normal", "chip_tooltip_size", "small",
            "chip_tooltip_text_color", "#EBEBEB", "chip_tooltip_background", "#27292C", "chip_tooltip_opacity", 95,
            "chip_tooltip_corner", "small", "chip_tooltip_border", "none", "chip_tooltip_border_color", "#667078",
            "chip_tooltip_padding", "normal", "chip_tooltip_shadow", "soft"));
    static final Map<String, Object> CAMERA_DEFAULTS = Collections.unmodifiableMap(Json.fields(
            "camera_header", "bar", "live_badge", "show", "live_badge_color", "auto",
            "camera_buttons", "always", "camera_icon_buttons", "bottom_end", "camera_icon_opacity", 65,
            "wall_labels", "show", "media_fit", "fit"));
    static final Map<String, Object> CARD_STYLE_DEFAULTS = Collections.unmodifiableMap(Json.fields(
            "padding", "normal", "image_position", "bottom", "max_lines", 0,
            "text_align", "start", "progress_bar", "none"));
    static final Map<String, Object> CHIP_STYLE_DEFAULTS = Collections.unmodifiableMap(Json.fields(
            "chip_size", "medium", "chip_padding", "normal", "chip_gap", "normal"));
    static final String MOTIF_CHOICES = "none fanfare porcelain index canopy whisper stereo odeon koi departures aperture bonbon extra_life cutout louver form_club thread sidecar proof lowlight bookmark selvedge mist terrazzo reserve cove sprint cobalt halftone fringe satsuma monument matcha signal_box postcard deep_sea lilac_press speedway rosewater nocturne ink_wash";
    static final Map<String, Object> MOTIF_DEFAULTS = Collections.unmodifiableMap(Json.fields(
            "motif", "none", "motif_color", "auto", "motif_secondary_color", "auto",
            "motif_surface_color", "auto", "motif_motion", "auto", "motif_navigation", "default"));
    static final Map<String, Object> VISUAL_PRIMITIVES_DEFAULTS = Collections.unmodifiableMap(Json.fields(
            "blur", "none", "surface", "flat", "gradient_stops", "auto", "frame_accent", "none", "edge_glow", "none"));
    final Map<String, Object> fields;

    private Style(Map<String, Object> fields) {
        this.fields = Collections.unmodifiableMap(fields);
    }

    static Style defaults(String icon, String accent, int duration, String stacking, String size, String night) {
        Map<String, Object> values = Json.fields("placement", "top_right", "size", size, "width", "auto", "text_size", "medium",
                "accent", accent, "background", "#000000", "opacity", 90, "icon", icon, "duration", duration,
                "stacking", stacking, "sound", "none", "sound_volume", 60, "video_sound", "off", "audio_focus", "none",
                "focus_while_shown", false,
                "show_here", true, "over_playback", "show", "night", night, "focus", "auto", "animation", "slide",
                "layout", "card", "corner", "small", "border", "none", "border_color", "#FFFFFF",
                "shadow", "none", "glow", "none", "accent_style", "bar", "title_color", "#FFFFFF",
                "text_color", "#FFFFFF", "title_weight", "bold", "label", "none");
        values.put("font", "sans");
        values.put("font_weight", "normal");
        values.putAll(TYPOGRAPHY_DEFAULTS);
        values.put("icon_color", "auto");
        values.put("chip_shape", "auto");
        values.put("backdrop_color", "#000000");
        values.put("backdrop_opacity", 0);
        values.putAll(BUTTON_DEFAULTS);
        values.putAll(CHIP_FOCUS_DEFAULTS);
        values.putAll(CAMERA_DEFAULTS);
        values.putAll(CARD_STYLE_DEFAULTS);
        values.putAll(CHIP_STYLE_DEFAULTS);
        values.putAll(VISUAL_PRIMITIVES_DEFAULTS);
        values.putAll(SurfaceDetails.DEFAULTS);
        values.putAll(SurfaceDetails.CARD);
        values.putAll(MOTIF_DEFAULTS);
        values.put("edge_margin",3);
        values.put("sticky_cap", "inherit");
        values.putAll(MotionPresets.DEFAULTS);
        return new Style(values);
    }

    /** #RRGGBB, or #AARRGGBB with the alpha first (00 clear, FF solid). */
    static boolean validColor(Object value) {
        return value instanceof String && ((String) value).matches("#(?:[A-Fa-f0-9]{6}|[A-Fa-f0-9]{8})");
    }

    /** The colour's alpha, 0-255; 255 for #RRGGBB. */
    static int alpha(String hex) {
        return hex != null && hex.length() == 9 ? Integer.parseInt(hex.substring(1, 3), 16) : 255;
    }

    /** argb with its alpha multiplied by alpha/255; exact (unchanged) when alpha is 255. */
    static int scaleAlpha(int argb, int alpha) {
        if (alpha >= 255) return argb;
        return (argb & 0xffffff) | (Math.round(((argb >>> 24) * alpha) / 255f) << 24);
    }

    /** Colours that have their own opacity setting: an alpha on them becomes that opacity when saved. */
    private static final String[][] PAIRED = {
            {"background", "opacity", "100"},
            {"backdrop_color", "backdrop_opacity", "60"},
            {"chip_tooltip_background", "chip_tooltip_opacity", "100"}};

    static int opacityOfAlpha(int alpha, int max) {
        return Math.min(max, Math.round(alpha * 100 / 255f / 5f) * 5);
    }

    static int tintOpacity(Object value, String field) {
        int percent = Settings.integer(value, field, 0, 60);
        if (percent % 5 != 0) throw new Settings.Invalid(field);
        return percent;
    }

    static String icon(Object value, String field) {
        if (value instanceof String) {
            String s = (String) value;
            if (Mdi.known(s)) return s;
            if (s.startsWith("image:") && CardSpec.key(s.substring(6))) return s;
            if (s.startsWith("emoji:")) {
                String text = s.substring(6);
                int length = text.codePointCount(0, text.length());
                if (length >= 1 && length <= 8 && text.codePoints().noneMatch(cp ->
                        Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.isISOControl(cp))) return s;
            }
        }
        return Settings.choice(value, field, "none info bell door camera alarm warning home media megaphone person package tv timer check");
    }

    Map<String, Object> sparse(Map<String, Object> patch, String path) {
        Map<String, Object> validated = new LinkedHashMap<>(merge(patch, path).fields);
        java.util.Set<String> keep = new java.util.HashSet<>(patch.keySet());
        for (String[] pair : PAIRED) {
            Object colour = patch.get(pair[0]);
            if (colour instanceof String && ((String) colour).length() == 9) keep.add(pair[1]);
        }
        validated.keySet().retainAll(keep);
        return Collections.unmodifiableMap(validated);
    }

    Style merge(Map<String, Object> patch, String path) {
        Map<String, Object> result = new LinkedHashMap<>(fields);
        for (String key : fields.keySet()) {
            if (!patch.containsKey(key)) continue;
            Object v = patch.get(key);
            String field = path + "." + key;
            switch (key) {
                case "placement": v = Settings.choice(v, field, "top_left top top_right left center right bottom_left bottom bottom_right fullscreen"); break;
                case "chip_tooltip_size": case "chip_size": v = Settings.choice(v, field, "small medium large"); break;
                case "size": v = Settings.choice(v, field, "small medium large full"); break;
                case "width": v = LookFields.width(v, field); break;
                case "text_size": v = Settings.choice(v, field, "small medium large xlarge"); break;
                case "chip_focus_background": case "chip_focus_text_color": case "chip_focus_border_color":
                case "chip_tooltip_background": case "chip_tooltip_text_color": case "chip_tooltip_border_color":
                case "accent": case "background": case "border_color": case "backdrop_color": case "title_color": case "text_color":
                case "button_background": case "button_text_color": case "button_focus_background": case "button_focus_text_color":
                    if (!validColor(v)) throw new Settings.Invalid(field);
                    break;
                case "backdrop_opacity": v = tintOpacity(v, field); break;
                case "chip_tooltip_opacity": case "opacity":
                    v = Settings.integer(v, field, 0, 100);
                    if ((int) v % 5 != 0) throw new Settings.Invalid(field);
                    break;
                case "icon_color": case "live_badge_color": case "button_border_color": case "button_focus_border_color":
                    if (!"auto".equals(v) && !validColor(v)) throw new Settings.Invalid(field);
                    break;
                case "icon": v = icon(v, field); break;
                case "edge_margin": v = Settings.integer(v, field, 0, 10); break;
                case "sticky_cap":
                    if (!"inherit".equals(v)) v = Settings.stickyCap(v, field);
                    break;
                case "duration":
                    v = Settings.integer(v, field, 0, 3600);
                    if ((int) v == 1 || (int) v == 2) throw new Settings.Invalid(field);
                    break;
                case "stacking": v = Settings.choice(v, field, "replace queue stack"); break;
                case "sound":
                    if (!"none".equals(v) && !"chime".equals(v) && !(v instanceof String
                            && ((String) v).startsWith("clip:") && ClipStore.validKey(((String) v).substring(5)))) {
                        throw new Settings.Invalid(field);
                    }
                    break;
                case "sound_volume": v = Settings.integer(v, field, 0, 100); break;
                case "video_sound": v = Settings.choice(v, field, "on off"); break;
                case "audio_focus": v = Settings.choice(v, field, "none duck pause"); break;
                case "show_here": if (!(v instanceof Boolean)) throw new Settings.Invalid(field); break;
                case "focus_while_shown": if (!(v instanceof Boolean)) throw new Settings.Invalid(field); break;
                case "over_playback": v = Settings.choice(v, field, "show skip"); break;
                case "night": v = Settings.choice(v, field, "normal dim hide"); break;
                case "focus": v = Settings.choice(v, field, "auto never"); break;
                case "animation": v = Settings.choice(v, field, "slide fade none"); break;
                case "layout": v = Settings.choice(v, field, "card text strip pill edge_glow"); break;
                case "blur": v = Settings.choice(v, field, "none soft strong"); break;
                case "gradient_stops":
                    if (!SurfaceStyle.validStops(v)) throw new Settings.Invalid(field);
                    break;
                case "surface": v = Settings.choice(v, field, "flat tinted gradient sweep radial"); break;
                case "frame_accent": v = Settings.choice(v, field, "none brackets"); break;
                case "edge_glow": v = Settings.choice(v, field, "none top edges frame"); break;
                case "chip_tooltip_corner": case "corner": v = Settings.choice(v, field, "none small medium large pill"); break;
                case "chip_tooltip_border": case "border": case "button_border": v = Settings.choice(v, field, LookFields.BORDERS); break;
                case "chip_tooltip_shadow": case "shadow": v = Settings.choice(v, field, "none soft strong"); break;
                case "glow": v = Settings.choice(v, field, "none accent border"); break;
                case "accent_style": v = Settings.choice(v, field, "bar badge dot underline none"); break;
                case "button_style": v = Settings.choice(v, field, BUTTON_STYLES); break;
                case "focus_ring": v = Settings.choice(v, field, FOCUS_RINGS); break;
                case "chip_shape": v = Settings.choice(v, field, "auto pill rounded rectangle circle"); break;
                case "button_shape": v = Settings.choice(v, field, "square rounded pill"); break;
                case "chip_tooltip_padding": case "button_spacing": case "padding":
                case "chip_padding": case "chip_gap":
                    v = Settings.choice(v, field, "compact normal roomy"); break;
                case "camera_header": v = Settings.choice(v, field, "bar overlay brief none"); break;
                case "live_badge": v = Settings.choice(v, field, "show dot dot_live hide"); break;
                case "camera_buttons": v = Settings.choice(v, field, "always on_focus floating"); break;
                case "camera_icon_buttons": v = Settings.choice(v, field, "bottom_end bottom_start top_end bar"); break;
                case "camera_icon_opacity": v = Settings.integer(v, field, 0, 100); break;
                case "wall_labels": v = Settings.choice(v, field, "show top hide"); break;
                case "media_fit": v = Settings.choice(v, field, "fit crop"); break;
                case "image_position": v = Settings.choice(v, field, "bottom left right"); break;
                case "max_lines": v = Settings.integer(v, field, 0, 10); break;
                case "text_align": v = Settings.choice(v, field, "start center"); break;
                case "progress_bar": v = Settings.choice(v, field, "none bottom"); break;
                case "title_weight": v = Settings.choice(v, field, "bold normal"); break;
                case "chip_tooltip_font": case "font": v = FontNames.validate(v, field); break;
                case "chip_tooltip_font_weight": case "font_weight": v = FontNames.weight(v, field); break;
                case "motif": v = Settings.choice(v, field, MOTIF_CHOICES); break;
                case "motif_color": case "motif_secondary_color": case "motif_surface_color":
                    if (!"auto".equals(v) && !validColor(v)) throw new Settings.Invalid(field);
                    break;
                case "motif_motion": v = Settings.choice(v, field, "auto still normal"); break;
                case "motif_navigation": v = Settings.choice(v, field, "default look radial paged"); break;
                case "label": v = Settings.choice(v, field, "none category"); break;
                default:
                    if (SurfaceDetails.DEFAULTS.containsKey(key) || SurfaceDetails.CARD.containsKey(key)) {
                        v = SurfaceDetails.validate(key, v, field);
                        break;
                    }
                    if (TYPOGRAPHY_DEFAULTS.containsKey(key)) {
                        v = Typography.validate(key, v, field);
                        break;
                    }
                    if (!MotionPresets.OPTIONS.containsKey(key)) throw new AssertionError(key);
                    v = Settings.choice(v, field, (String) MotionPresets.OPTIONS.get(key));
            }
            result.put(key, v);
        }
        if (patch.containsKey("animation") && !patch.containsKey("transition_in")) {
            Object old = patch.get("animation");
            result.put("transition_in", "slide".equals(old) ? "slide_auto" : old);
        }
        Settings.rejectUnknown(patch, fields, path);
        for (String[] pair : PAIRED) {
            Object colour = patch.get(pair[0]);
            if (!(colour instanceof String) || ((String) colour).length() != 9) continue;
            String hex = (String) colour;
            result.put(pair[0], "#" + hex.substring(3));
            result.put(pair[1], opacityOfAlpha(alpha(hex), Integer.parseInt(pair[2])));
        }
        return new Style(result);
    }
}
