package co.tbrkr.herald;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Named visual overrides. The same immutable map is exposed and applied. */
final class Look {
    static final List<String> BUILTIN_IDS = Collections.unmodifiableList(Arrays.asList(
            "classic", "glass", "minimal", "banner", "alert", "pill", "paper-note", "night-shift", "on-air",
            "viewport", "terminal", "daylight", "spotlight", "turntable", "ember", "editorial", "chyron", "ambient-glow",
            "blueprint", "swiss", "terracotta", "subtitle", "vfd", "quick-controls"));
    static final Set<String> VISUAL_KEYS;
    static {
        Set<String> keys = new LinkedHashSet<>(Arrays.asList(
            "placement", "size", "text_size", "background", "opacity", "layout", "corner", "border", "border_color",
            "shadow", "glow", "accent_style", "title_color", "text_color", "title_weight", "label", "animation",
            "font", "font_weight"));
        keys.add("icon");
        keys.add("icon_color");
        keys.add("chip_shape");
        keys.add("backdrop_color");
        keys.add("backdrop_opacity");
        keys.add("edge_margin");
        keys.addAll(MotionPresets.DEFAULTS.keySet());
        keys.addAll(Style.BUTTON_DEFAULTS.keySet());
        keys.addAll(Style.CHIP_FOCUS_DEFAULTS.keySet());
        keys.addAll(Style.CAMERA_DEFAULTS.keySet());
        keys.addAll(Style.CARD_STYLE_DEFAULTS.keySet());
        keys.addAll(Style.CHIP_STYLE_DEFAULTS.keySet());
        keys.addAll(Style.VISUAL_PRIMITIVES_DEFAULTS.keySet());
        VISUAL_KEYS = Collections.unmodifiableSet(keys);
    }
    private static final Style DEFAULTS = Style.defaults("info", "#4FC3F7", 10, "queue", "medium", "normal");
    static final Map<String, Object> BASE;
    private static final Map<String, Look> BUILTINS = new LinkedHashMap<>();

    static {
        Map<String, Object> base = new LinkedHashMap<>(DEFAULTS.fields);
        base.keySet().retainAll(VISUAL_KEYS);
        BASE = Collections.unmodifiableMap(base);
        Map<String, Object> classic = new LinkedHashMap<>(base);
        classic.keySet().removeAll(Arrays.asList("placement", "size", "text_size", "animation"));
        classic.keySet().removeAll(Arrays.asList("edge_margin", "icon", "icon_color", "chip_shape", "backdrop_color", "backdrop_opacity"));
        // Built-in looks leave the typeface to the defaults; a custom look may set font and font_weight.
        classic.keySet().removeAll(Arrays.asList("font", "font_weight"));
        classic.keySet().removeAll(MotionPresets.DEFAULTS.keySet());
        classic.keySet().removeAll(Style.BUTTON_DEFAULTS.keySet());
        classic.keySet().removeAll(Style.CHIP_FOCUS_DEFAULTS.keySet());
        classic.keySet().removeAll(Style.CAMERA_DEFAULTS.keySet());
        classic.keySet().removeAll(Style.CARD_STYLE_DEFAULTS.keySet());
        classic.keySet().removeAll(Style.CHIP_STYLE_DEFAULTS.keySet());
        classic.keySet().removeAll(Style.VISUAL_PRIMITIVES_DEFAULTS.keySet());
        builtin("classic", classic, Json.fields("shadow", "soft"));
        builtin("glass", classic, Json.fields("corner", "large", "border", "thin", "border_color", "#646E80",
                "shadow", "soft", "accent_style", "badge", "background", "#1B202A", "opacity", 75,
                "blur", "soft", "surface", "gradient",
                "button_background", "#2B3342", "button_text_color", "#E3EAF4",
                "button_focus_background", "#EEF4FF", "button_focus_text_color", "#141923",
                "chip_focus_background", "#2B384B", "chip_focus_text_color", "#F2F7FF", "chip_focus_border_color", "#9EC7FF"));
        builtin("minimal", classic, Json.fields("transition_in", "fade", "transition_out", "fade", "layout", "text", "corner", "none", "accent_style", "dot", "opacity", 0));
        builtin("banner", classic, Json.fields("transition_in", "slide_top", "transition_out", "slide_top", "layout", "strip", "placement", "top", "size", "full", "edge_margin", 0, "corner", "none",
                "shadow", "soft", "accent_style", "underline", "background", "#0F131B", "opacity", 90,
                "chip_shape", "rectangle", "chip_padding", "compact"));
        builtin("alert", classic, Json.fields("placement", "center", "size", "large", "text_size", "large",
                "corner", "medium", "border", "thick", "border_color", "#FF5C5C", "shadow", "strong", "glow", "border",
                "accent_style", "badge", "background", "#6E1117", "opacity", 95, "text_color", "#FFE8E8", "label", "category",
                "surface", "radial", "backdrop_color", "#1A0406", "backdrop_opacity", 15, "edge_glow", "frame",
                "button_style", "solid", "button_shape", "pill",
                "button_background", "#470B10", "button_text_color", "#FFDCDC",
                "button_focus_background", "#FFF6F6", "button_focus_text_color", "#5C0A11",
                "chip_focus_background", "#FFF2F2", "chip_focus_text_color", "#5C0A11", "chip_focus_border_color", "#FF8080",
                "chip_tooltip_background", "#3D0A0E", "chip_tooltip_text_color", "#FFE8E8"));
        builtin("pill", classic, Json.fields("layout", "pill", "placement", "top", "size", "medium", "corner", "pill",
                "border", "thin", "border_color", "#3C4352", "shadow", "soft", "accent_style", "badge",
                "background", "#171A21", "opacity", 85, "surface", "tinted",
                "chip_shape", "pill", "chip_padding", "compact",
                "button_shape", "pill", "button_background", "#282D38", "button_text_color", "#E4E8F0",
                "button_focus_background", "#FFFFFF", "button_focus_text_color", "#14171E",
                "chip_focus_background", "#FFFFFF", "chip_focus_text_color", "#14171E", "chip_focus_border_color", "#FFFFFF"));
        builtin("paper-note", "Paper Note", classic, Json.fields(
                "placement", "top_right", "background", "#F4EAD5", "opacity", 100,
                "corner", "small", "title_color", "#2B251F", "text_color", "#4E453B",
                "accent_style", "dot", "shadow", "soft", "button_style", "outline",
                "button_shape", "square", "button_background", "#DFD3BB", "button_text_color", "#423831",
                "button_focus_background", "#C3AF8C", "button_focus_text_color", "#28221C",
                "chip_shape", "rounded", "chip_focus_background", "#C3AF8C", "chip_focus_text_color", "#241E18",
                "chip_focus_border_color", "#7D6A4E", "chip_tooltip_background", "#E8DCC2",
                "chip_tooltip_text_color", "#2B251F", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#C3AF8C"));
        builtin("night-shift", "Night Shift", classic, Json.fields(
                "placement", "bottom_right", "background", "#132826", "opacity", 95,
                "corner", "large", "accent_style", "none", "border", "thin",
                "border_color", "#4D6D67", "title_color", "#DCF2E8", "text_color", "#B4CCC4",
                "shadow", "soft", "surface", "radial", "button_style", "raised", "button_shape", "pill",
                "button_background", "#233E39", "button_text_color", "#D1E6DB", "button_focus_background", "#456658",
                "button_focus_text_color", "#F1F8EA",
                "chip_focus_background", "#2C5048", "chip_focus_text_color", "#ECF9F2", "chip_focus_border_color", "#8FC4B4",
                "chip_tooltip_background", "#1B3632", "chip_tooltip_text_color", "#DCF2E8"));
        builtin("on-air", "On Air", classic, Json.fields(
                "layout", "strip", "placement", "bottom", "size", "full",
                "edge_margin", 0, "text_animation", "ticker", "transition_in", "slide_bottom_fade", "transition_out", "slide_bottom", "background", "#201E33",
                "opacity", 95, "corner", "none", "accent_style", "underline",
                "label", "none", "title_color", "#FAECD5", "text_color", "#DAD2E6",
                "shadow", "strong", "surface", "sweep", "button_style", "underline", "button_shape", "square",
                "button_background", "#39344D", "button_text_color", "#DDD7E7", "button_focus_background", "#635473",
                "button_focus_text_color", "#FAF0EA",
                "chip_shape", "rectangle", "chip_focus_background", "#5B4C6B", "chip_focus_text_color", "#FAF0EA", "chip_focus_border_color", "#FAECD5"));
        builtin("viewport", "Cinema PiP", classic, Json.fields(
                "background", "#0B0C0F", "opacity", 95, "corner", "large",
                "border", "thin", "border_color", "#2D313A", "shadow", "strong",
                "accent_style", "none", "padding", "compact",
                "camera_header", "brief", "live_badge", "dot_live", "camera_buttons", "on_focus",
                "wall_labels", "top", "media_fit", "crop",
                "transition_in", "grow_fade", "transition_out", "shrink_fade",
                "button_style", "solid", "button_shape", "pill",
                "button_background", "#23262E", "button_text_color", "#EEF2F7",
                "button_focus_background", "#FFFFFF", "button_focus_text_color", "#0B0C0F",
                "chip_shape", "pill", "chip_padding", "compact",
                "chip_focus_background", "#FFFFFF", "chip_focus_text_color", "#0B0C0F", "chip_focus_border_color", "#FFFFFF"));
        builtin("terminal", "Terminal", classic, Json.fields(
                "font", "mono", "font_weight", "normal",
                "background", "#09120D", "opacity", 95, "corner", "none", "chip_shape", "rectangle", "chip_padding", "compact",
                "border", "thin", "border_color", "#2ECC71", "glow", "none", "shadow", "strong", "surface", "flat",
                "frame_accent", "brackets", "accent_style", "bar", "label", "category",
                "title_color", "#69F0AE", "text_color", "#B9F6CA", "progress_bar", "bottom",
                "transition_in", "slide_right_fade", "transition_out", "fade",
                "button_style", "outline", "button_shape", "square",
                "button_background", "#10241A", "button_text_color", "#A5F3C1",
                "button_focus_background", "#2ECC71", "button_focus_text_color", "#06110A",
                "chip_focus_background", "#2ECC71", "chip_focus_text_color", "#06110A", "chip_focus_border_color", "#8FFFB8",
                "chip_tooltip_font", "mono", "chip_tooltip_corner", "none", "chip_tooltip_background", "#0C1A12",
                "chip_tooltip_text_color", "#C8FFE0", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#2ECC71"));
        builtin("daylight", "Daylight", classic, Json.fields(
                "background", "#F7F7F5", "opacity", 100, "corner", "large",
                "border", "thin", "border_color", "#DCDCD6", "shadow", "soft",
                "surface", "flat",
                "accent_style", "badge", "title_color", "#161618", "text_color", "#4F4F56",
                "button_style", "solid", "button_shape", "pill",
                "button_background", "#E6E6E1", "button_text_color", "#1D1D20",
                "button_focus_background", "#161618", "button_focus_text_color", "#FFFFFF",
                "chip_shape", "pill", "chip_focus_background", "#161618", "chip_focus_text_color", "#FFFFFF",
                "chip_focus_border_color", "#161618", "chip_tooltip_background", "#FFFFFF",
                "chip_tooltip_text_color", "#161618", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#D4D4CE"));
        builtin("spotlight", "Spotlight", classic, Json.fields(
                "placement", "center", "size", "large", "text_size", "large",
                "backdrop_color", "#000000", "backdrop_opacity", 15,
                "background", "#141518", "opacity", 95, "corner", "large",
                "padding", "roomy", "text_align", "center",
                "border", "thin", "border_color", "#32353E", "shadow", "strong", "glow", "none",
                "blur", "soft", "surface", "flat",
                "accent_style", "dot", "title_color", "#F8FAFC", "text_color", "#C7CCD6",
                "progress_bar", "bottom",
                "transition_in", "grow_fade", "transition_out", "shrink_fade", "attention_animation", "double_pulse",
                "button_style", "solid", "button_shape", "pill",
                "button_background", "#26282E", "button_text_color", "#E8E9EC",
                "button_focus_background", "#FFFFFF", "button_focus_text_color", "#111215",
                "chip_shape", "pill", "chip_padding", "roomy",
                "chip_focus_background", "#FFFFFF", "chip_focus_text_color", "#141518", "chip_focus_border_color", "#FFFFFF"));
        builtin("turntable", "Now Playing", classic, Json.fields(
                "placement", "bottom_left", "size", "medium", "padding", "compact",
                "image_position", "left", "max_lines", 2,
                "background", "#161518", "opacity", 95, "corner", "medium",
                "border", "thin", "border_color", "#2E2C33", "shadow", "strong", "surface", "tinted",
                "accent_style", "none", "title_color", "#FAFAFA", "text_color", "#A9A6B0",
                "progress_bar", "bottom",
                "transition_in", "slide_left_fade", "transition_out", "slide_left_fade",
                "button_style", "solid", "button_shape", "pill",
                "button_background", "#27262B", "button_text_color", "#E5E5EA",
                "button_focus_background", "#FAFAFA", "button_focus_text_color", "#161518",
                "chip_shape", "rounded", "chip_padding", "compact",
                "chip_focus_background", "#FAFAFA", "chip_focus_text_color", "#161518", "chip_focus_border_color", "#FAFAFA"));
        builtin("ember", "Ember", classic, Json.fields(
                "background", "#000000", "opacity", 100,
                "font", "light", "title_weight", "normal",
                "corner", "medium", "border", "thin", "border_color", "#2D1E12", "shadow", "none",
                "accent_style", "dot", "title_color", "#E8C59E", "text_color", "#9E8063",
                "transition_in", "fade", "transition_out", "fade",
                "button_style", "outline", "button_shape", "pill",
                "button_background", "#140D07", "button_text_color", "#CFA67A",
                "button_focus_background", "#3A2411", "button_focus_text_color", "#FFE7C8",
                "chip_shape", "pill", "chip_size", "small",
                "chip_focus_background", "#3A2411", "chip_focus_text_color", "#FFE7C8", "chip_focus_border_color", "#C48B52",
                "chip_tooltip_background", "#120B05", "chip_tooltip_text_color", "#E8C59E"));
        builtin("editorial", "Broadsheet", classic, Json.fields(
                "font", "serif", "title_weight", "normal",
                "background", "#191816", "opacity", 100, "corner", "none", "chip_shape", "rectangle", "padding", "roomy",
                "border", "none", "shadow", "strong", "surface", "flat",
                "accent_style", "underline", "label", "category",
                "title_color", "#F4EFE6", "text_color", "#BFB7A8",
                "button_style", "underline", "button_shape", "square",
                "button_background", "#262420", "button_text_color", "#DFD6C5",
                "button_focus_background", "#E5DAC3", "button_focus_text_color", "#191816",
                "chip_focus_background", "#E5DAC3", "chip_focus_text_color", "#191816", "chip_focus_border_color", "#E5DAC3",
                "chip_tooltip_font", "serif", "chip_tooltip_corner", "none",
                "chip_tooltip_background", "#24221E", "chip_tooltip_text_color", "#F4EFE6"));
        builtin("chyron", "Broadcast", classic, Json.fields(
                "placement", "bottom_left", "size", "medium", "padding", "compact", "edge_margin", 2,
                "font", "condensed", "font_weight", "semibold",
                "background", "#0E121A", "opacity", 100, "corner", "none", "chip_shape", "rectangle", "chip_padding", "compact",
                "border", "none", "shadow", "strong", "surface", "flat",
                "accent_style", "bar", "label", "category",
                "title_color", "#FFFFFF", "text_color", "#C9D3E0", "progress_bar", "bottom",
                "transition_in", "slide_left", "transition_out", "slide_left",
                "button_style", "solid", "button_shape", "square",
                "button_background", "#1D2432", "button_text_color", "#DCE4F0",
                "button_focus_background", "#FFFFFF", "button_focus_text_color", "#0E121A",
                "chip_focus_background", "#FFFFFF", "chip_focus_text_color", "#0E121A", "chip_focus_border_color", "#FFFFFF",
                "chip_tooltip_font", "condensed", "chip_tooltip_corner", "none"));
        builtin("ambient-glow", "Edge Glow", classic, Json.fields(
                "layout", "edge_glow", "edge_glow", "frame",
                "background", "#0E1117", "opacity", 75, "corner", "pill", "chip_shape", "pill",
                "border", "thin", "border_color", "#363E4D", "shadow", "none", "glow", "accent",
                "accent_style", "none", "transition_in", "fade", "transition_out", "fade",
                "chip_focus_background", "#FFFFFF", "chip_focus_text_color", "#0E1117", "chip_focus_border_color", "#FFFFFF"));
        builtin("blueprint", "Blueprint", classic, Json.fields(
                "font", "mono", "font_weight", "normal",
                "background", "#0E2A47", "opacity", 95, "corner", "none", "surface", "flat",
                "border", "thin", "border_color", "#78B7E6", "frame_accent", "brackets", "shadow", "soft",
                "accent_style", "bar", "label", "category",
                "title_color", "#F0F8FF", "text_color", "#B9DAF2",
                "button_style", "outline", "button_shape", "square",
                "button_background", "#143659", "button_text_color", "#E3F2FD",
                "button_focus_background", "#E8F4FF", "button_focus_text_color", "#0B223A",
                "chip_shape", "rectangle", "chip_padding", "compact",
                "chip_focus_background", "#E8F4FF", "chip_focus_text_color", "#0B223A", "chip_focus_border_color", "#78B7E6",
                "chip_tooltip_font", "mono", "chip_tooltip_corner", "none", "chip_tooltip_background", "#0B223A",
                "chip_tooltip_text_color", "#F0F8FF", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#78B7E6"));
        builtin("swiss", "Transit", classic, Json.fields(
                "font", "condensed", "font_weight", "semibold", "title_weight", "bold",
                "background", "#FFFFFF", "opacity", 100, "corner", "none", "surface", "flat",
                "border", "medium", "border_color", "#111111", "shadow", "none",
                "accent_style", "bar", "label", "category",
                "title_color", "#111111", "text_color", "#3A3A3A",
                "button_style", "solid", "button_shape", "square",
                "button_background", "#EAEAEA", "button_text_color", "#111111",
                "button_focus_background", "#111111", "button_focus_text_color", "#FFFFFF",
                "chip_shape", "rectangle", "chip_padding", "compact",
                "chip_focus_background", "#111111", "chip_focus_text_color", "#FFFFFF", "chip_focus_border_color", "#111111",
                "chip_tooltip_font", "condensed", "chip_tooltip_corner", "none", "chip_tooltip_background", "#111111",
                "chip_tooltip_text_color", "#FFFFFF"));
        builtin("terracotta", "Terracotta", classic, Json.fields(
                "font", "serif", "title_weight", "normal",
                "background", "#2B1B17", "opacity", 95, "corner", "large", "padding", "roomy",
                "surface", "radial", "border", "thin", "border_color", "#8C5843", "shadow", "soft",
                "accent_style", "dot",
                "title_color", "#FBF0E4", "text_color", "#DFC3AE",
                "button_style", "solid", "button_shape", "pill",
                "button_background", "#442A23", "button_text_color", "#F5DEC9",
                "button_focus_background", "#E8C5A5", "button_focus_text_color", "#241511",
                "chip_shape", "pill", "chip_padding", "normal",
                "chip_focus_background", "#E8C5A5", "chip_focus_text_color", "#241511", "chip_focus_border_color", "#F5DEC9",
                "chip_tooltip_font", "serif", "chip_tooltip_background", "#241613",
                "chip_tooltip_text_color", "#FBF0E4", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#8C5843"));
        builtin("subtitle", "Subtitle", classic, Json.fields(
                "placement", "bottom", "size", "large", "layout", "text", "text_align", "center",
                "background", "#101010", "opacity", 0, "corner", "none", "surface", "flat",
                "border", "none", "shadow", "none", "accent_style", "none", "icon", "none",
                "title_color", "#FFF7D6", "text_color", "#F5ECCE", "title_weight", "normal",
                "transition_in", "fade", "transition_out", "fade",
                "button_style", "outline", "button_shape", "pill",
                "button_background", "#1A1A1A", "button_text_color", "#FFF7D6",
                "button_focus_background", "#FFF7D6", "button_focus_text_color", "#141414",
                "chip_shape", "pill", "chip_focus_background", "#FFF7D6", "chip_focus_text_color", "#141414",
                "chip_focus_border_color", "#FFF7D6", "chip_tooltip_background", "#141414",
                "chip_tooltip_text_color", "#FFF7D6"));
        builtin("vfd", "Hi-Fi VFD", classic, Json.fields(
                "font", "mono", "font_weight", "normal",
                "background", "#070C10", "opacity", 95, "corner", "small", "surface", "sweep",
                "border", "thin", "border_color", "#1E6D7A", "glow", "accent", "shadow", "strong",
                "accent_style", "underline", "label", "category", "progress_bar", "bottom",
                "title_color", "#6CF6FF", "text_color", "#46C9D8",
                "button_style", "outline", "button_shape", "square",
                "button_background", "#0D1C24", "button_text_color", "#7DF8FF",
                "button_focus_background", "#6CF6FF", "button_focus_text_color", "#061015",
                "chip_shape", "rectangle", "chip_padding", "compact",
                "chip_focus_background", "#6CF6FF", "chip_focus_text_color", "#061015", "chip_focus_border_color", "#B4FCFF",
                "chip_tooltip_font", "mono", "chip_tooltip_corner", "none", "chip_tooltip_background", "#09151C",
                "chip_tooltip_text_color", "#6CF6FF", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#2A8C9B"));
        builtin("quick-controls", "Quick Controls", classic, Json.fields(
                "background", "#0F1416", "opacity", 95, "corner", "large",
                "border", "thin", "border_color", "#2C353A", "shadow", "strong",
                "surface", "flat", "accent_style", "badge",
                "title_color", "#F1F5F7", "text_color", "#DEE3E6",
                "button_style", "solid", "button_shape", "rounded",
                "button_background", "#3A4246", "button_text_color", "#DEE3E6",
                "button_focus_background", "#87D1EB", "button_focus_text_color", "#003543",
                "chip_shape", "rounded",
                "chip_focus_background", "#87D1EB", "chip_focus_text_color", "#003543", "chip_focus_border_color", "#FFFFFF",
                "chip_tooltip_background", "#171F23", "chip_tooltip_text_color", "#EEF4F7",
                "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#3A464D"));
    }

    final String id, name;
    final Map<String, Object> style;

    private Look(String id, String name, Map<String, Object> style) {
        this.id = id;
        this.name = name;
        this.style = Collections.unmodifiableMap(style);
    }

    private static void builtin(String id, Map<String, Object> classic, Map<String, Object> changes) {
        builtin(id, id, classic, changes);
    }

    private static void builtin(String id, String name, Map<String, Object> classic, Map<String, Object> changes) {
        Map<String, Object> style = new LinkedHashMap<>(classic);
        style.putAll(changes);
        BUILTINS.put(id, new Look(id, name, style));
    }

    static Look builtin(String id) { return BUILTINS.get(id); }

    static Look validate(String id, Map<String, Object> patch, String path) {
        Settings.rejectUnknown(patch, Json.fields("name", null, "style", null), path);
        Object name = patch.getOrDefault("name", id);
        if (!(name instanceof String) || ((String) name).isEmpty()
                || ((String) name).codePointCount(0, ((String) name).length()) > 40)
            throw new Settings.Invalid(path + ".name");
        String field = path + ".style";
        Map<String, Object> style = Settings.object(patch.get("style"), field);
        Settings.rejectUnknown(style, BASE, field);
        return new Look(id, (String) name, DEFAULTS.sparse(style, field));
    }

    Map<String, Object> document() { return Json.fields("id", id, "name", name, "style", style); }

    Map<String, Object> row() {
        Map<String, Object> result = document();
        result.put("builtin", BUILTINS.containsKey(id));
        return result;
    }
}
