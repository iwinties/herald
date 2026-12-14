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
            "blueprint", "swiss", "terracotta", "subtitle", "vfd", "quick-controls",
            "pit-lane", "pink-press", "lunar-tide", "mint-grid",
            "northern-lights", "marquee", "prism", "after-rain", "golden-hour",
            "ridgeline", "soundcheck", "atlas", "orbit", "weave", "aurora-glass",
            "tidal-glass", "fluted-glass", "glass-orchid", "liquid-pearl", "levitate"));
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
        keys.addAll(Style.TYPOGRAPHY_DEFAULTS.keySet());
        keys.addAll(Style.BUTTON_DEFAULTS.keySet());
        keys.addAll(Style.CHIP_FOCUS_DEFAULTS.keySet());
        keys.addAll(Style.CAMERA_DEFAULTS.keySet());
        keys.addAll(Style.CARD_STYLE_DEFAULTS.keySet());
        keys.addAll(Style.CHIP_STYLE_DEFAULTS.keySet());
        keys.addAll(Style.VISUAL_PRIMITIVES_DEFAULTS.keySet());
        keys.addAll(SurfaceDetails.DEFAULTS.keySet());
        keys.addAll(SurfaceDetails.CARD.keySet());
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
        // Type inherits unless a Look explicitly selects a shared font or a role.
        classic.keySet().removeAll(Arrays.asList("font", "font_weight"));
        classic.keySet().removeAll(Style.TYPOGRAPHY_DEFAULTS.keySet());
        classic.keySet().removeAll(MotionPresets.DEFAULTS.keySet());
        classic.keySet().removeAll(Style.BUTTON_DEFAULTS.keySet());
        classic.keySet().removeAll(Style.CHIP_FOCUS_DEFAULTS.keySet());
        classic.keySet().removeAll(Style.CAMERA_DEFAULTS.keySet());
        classic.keySet().removeAll(Style.CARD_STYLE_DEFAULTS.keySet());
        classic.keySet().removeAll(Style.CHIP_STYLE_DEFAULTS.keySet());
        classic.keySet().removeAll(Style.VISUAL_PRIMITIVES_DEFAULTS.keySet());
        classic.keySet().removeAll(SurfaceDetails.DEFAULTS.keySet());
        classic.keySet().removeAll(SurfaceDetails.CARD.keySet());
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
        builtin("pit-lane", "Pit Lane", classic, Json.fields(
                "surface", "flat", "button_style", "solid", "placement", "bottom_left", "background", "#16191A",
                "opacity", 100, "corner", "none", "padding", "roomy", "shadow", "strong", "accent_style", "none",
                "icon_color", "#DCFA41", "title_color", "#EDFF75", "text_color", "#F0F2EC", "pattern", "diagonal",
                "pattern_spacing", "fine", "pattern_color", "#E0FF85", "pattern_opacity", 10, "stripe", "left",
                "stripe_color", "#DCFA41", "stripe_width", "double", "title_font", "condensed",
                "title_font_weight", "black", "title_text_scale", 115, "button_font", "condensed",
                "button_font_weight", "bold", "button_shape", "square", "button_background", "#333837",
                "button_text_color", "#F6F9ED", "button_focus_background", "#DCFA41",
                "button_focus_text_color", "#131C07", "chip_shape", "rectangle", "chip_font", "condensed",
                "chip_focus_background", "#DCFA41", "chip_focus_text_color", "#131C07",
                "chip_focus_border_color", "#FBFFF0"));
        builtin("pink-press", "Pink Press", classic, Json.fields(
                "surface", "flat", "button_style", "solid", "placement", "top_right", "background", "#FFE7DC",
                "opacity", 100, "corner", "medium", "shadow", "strong", "padding", "roomy", "accent_style", "none",
                "icon_color", "#B7234C", "title_color", "#560F2B", "text_color", "#502637", "pattern", "dots",
                "pattern_spacing", "fine", "pattern_color", "#A60C42", "pattern_opacity", 25, "stripe", "top",
                "stripe_color", "#E82C61", "stripe_width", "bold", "title_font", "serif", "title_text_scale", 120,
                "button_font", "serif", "button_shape", "pill", "button_background", "#F4B9BB",
                "button_text_color", "#581532", "button_focus_background", "#8C153C",
                "button_focus_text_color", "#FFF5E9", "chip_shape", "rounded", "chip_font", "serif",
                "chip_focus_background", "#8C153C", "chip_focus_text_color", "#FFF5E9",
                "chip_focus_border_color", "#FFB6BB"));
        builtin("lunar-tide", "Lunar Tide", classic, Json.fields(
                "surface", "gradient", "button_style", "raised", "placement", "bottom_right",
                "background", "#111632", "opacity", 100, "corner", "large", "padding", "roomy", "shadow", "soft",
                "accent_style", "none", "icon_color", "#B1E7FA", "title_color", "#F4F2FF", "text_color", "#E0E8FF",
                "gradient_stops", "#16152F@0,#202259@55,#394288@100", "pattern", "rings", "pattern_spacing", "wide",
                "pattern_color", "#C2DAFF", "pattern_opacity", 30, "border", "thin", "border_color", "#8D9DE1",
                "title_font", "sans", "title_font_weight", "medium", "title_text_scale", 110, "body_font", "sans",
                "button_font_weight", "medium", "button_shape", "pill", "button_background", "#383E75",
                "button_text_color", "#ECEEFF", "button_focus_background", "#BADFF9",
                "button_focus_text_color", "#18204B", "chip_shape", "rounded", "chip_font_weight", "medium",
                "chip_focus_background", "#BADFF9", "chip_focus_text_color", "#18204B",
                "chip_focus_border_color", "#EDEFFF", "stripe", "none"));
        builtin("mint-grid", "Mint Grid", classic, Json.fields(
                "surface", "flat", "button_style", "solid", "placement", "top_left", "background", "#CFF5E3",
                "opacity", 100, "corner", "small", "shadow", "soft", "accent_style", "none", "icon_color", "#12534F",
                "title_color", "#073D3A", "text_color", "#124744", "pattern", "grid", "pattern_spacing", "normal",
                "pattern_color", "#075C50", "pattern_opacity", 15, "stripe", "right", "stripe_color", "#007965",
                "stripe_width", "bold", "title_font", "mono", "title_text_scale", 95, "button_font", "mono",
                "button_text_scale", 90, "button_shape", "square", "button_background", "#ABDDCB",
                "button_text_color", "#033834", "button_focus_background", "#075C50",
                "button_focus_text_color", "#F2FFF7", "chip_shape", "rectangle", "chip_font", "mono",
                "chip_focus_background", "#075C50", "chip_focus_text_color", "#F2FFF7",
                "chip_focus_border_color", "#73C1A3"));
        builtin("northern-lights", "Northern Lights", classic, Json.fields(
                "background_effect", "aurora", "effect_motion", "slow", "effect_strength", 100,
                "button_style", "glass", "surface", "gradient", "gradient_stops", "#102937@0,#101F36@60,#18213E@100",
                "placement", "bottom_right", "background", "#102637", "opacity", 100, "corner", "large",
                "padding", "roomy", "border", "thin", "border_color", "#699B9D", "shadow", "strong",
                "accent_style", "none", "icon_color", "#87FFDD", "title_color", "#EDFFFB", "text_color", "#D7F8F5",
                "title_font_weight", "semibold", "title_text_scale", 105, "button_shape", "pill",
                "button_background", "#204B54", "button_text_color", "#F0FFFF", "button_focus_background", "#83F5D9",
                "button_focus_text_color", "#062E32", "chip_shape", "pill", "chip_focus_background", "#93FBDF",
                "chip_focus_text_color", "#092C2D", "chip_focus_border_color", "#CCFFF2",
                "transition_in", "grow_fade", "transition_out", "shrink_fade"));
        builtin("marquee", "Marquee", classic, Json.fields(
                "background_effect", "chase", "effect_motion", "normal", "effect_strength", 100,
                "button_style", "neon", "surface", "radial", "placement", "top_left", "background", "#290E24",
                "opacity", 100, "corner", "medium", "padding", "roomy", "shadow", "strong", "glow", "border",
                "border", "thin", "border_color", "#F4549F", "accent_style", "none", "icon_color", "#FC92CD",
                "title_color", "#FFF3C2", "text_color", "#FFE6F0", "title_font", "condensed",
                "title_font_weight", "black", "title_text_scale", 120, "button_font", "condensed",
                "button_font_weight", "bold", "button_shape", "rounded", "button_background", "#35172C",
                "button_text_color", "#FFBFE2", "button_focus_background", "#FFBB4A",
                "button_focus_text_color", "#331514", "chip_shape", "rounded", "chip_font", "condensed",
                "chip_focus_background", "#FFBD57", "chip_focus_text_color", "#441132",
                "chip_focus_border_color", "#FFF2C5", "transition_in", "slide_top_fade", "transition_out", "fade"));
        builtin("prism", "Prism", classic, Json.fields(
                "background_effect", "prism", "effect_motion", "slow", "effect_strength", 90, "button_style", "cut",
                "surface", "sweep", "gradient_stops", "#151439@0,#241655@55,#432688@100", "placement", "bottom_left",
                "background", "#201A50", "opacity", 100, "corner", "none", "padding", "roomy", "border", "thin",
                "border_color", "#A6A5FF", "shadow", "strong", "accent_style", "none", "icon_color", "#B5B6FF",
                "title_color", "#FFFFFF", "text_color", "#F3EEFF", "title_font_weight", "extrabold",
                "title_text_scale", 105, "button_font_weight", "extrabold", "button_shape", "square",
                "button_background", "#3D376C", "button_text_color", "#F1F0FF", "button_focus_background", "#C2C6FF",
                "button_focus_text_color", "#1E1549", "chip_shape", "rectangle", "chip_focus_background", "#DAD8FF",
                "chip_focus_text_color", "#1E1549", "chip_focus_border_color", "#F4F2FF",
                "transition_in", "slide_left_fade", "transition_out", "slide_left_fade"));
        builtin("after-rain", "After Rain", classic, Json.fields(
                "background_effect", "rain", "effect_motion", "normal", "effect_strength", 90,
                "button_style", "keycap", "surface", "gradient",
                "gradient_stops", "#24313E@0,#132231@58,#0D1823@100", "placement", "top_right",
                "background", "#172433", "opacity", 100, "corner", "small", "padding", "roomy", "shadow", "strong",
                "accent_style", "none", "icon_color", "#FFB46B", "title_color", "#DDF0FF", "text_color", "#D6E7F7",
                "title_font", "mono", "title_font_weight", "bold", "title_text_scale", 95, "button_shape", "rounded",
                "button_font", "mono", "button_text_scale", 90, "button_background", "#38526D",
                "button_text_color", "#EEF7FF", "button_focus_background", "#FFB869",
                "button_focus_text_color", "#2D190C", "chip_shape", "rounded", "chip_font", "mono",
                "chip_focus_background", "#FFB869", "chip_focus_text_color", "#2D190C",
                "chip_focus_border_color", "#FFDA98", "transition_in", "fade", "transition_out", "fade"));
        builtin("golden-hour", "Golden Hour", classic, Json.fields(
                "background_effect", "bokeh", "effect_motion", "slow", "effect_strength", 100,
                "button_style", "ticket", "surface", "sweep", "gradient_stops", "#FFF5DD@0,#FFE9C2@55,#F6BD8B@100",
                "placement", "bottom", "background", "#FFE9CE", "opacity", 100, "corner", "medium",
                "padding", "roomy", "shadow", "soft", "accent_style", "none", "icon_color", "#9E4116",
                "title_color", "#48200F", "text_color", "#572A16", "title_font", "serif", "title_text_scale", 110,
                "button_shape", "rounded", "button_font", "serif", "button_font_weight", "bold",
                "button_background", "#FFE9C5", "button_text_color", "#562C1D", "button_focus_background", "#8D3817",
                "button_focus_text_color", "#FFF8E5", "chip_shape", "pill", "chip_font", "serif",
                "chip_focus_background", "#893015", "chip_focus_text_color", "#FFF2C4",
                "chip_focus_border_color", "#F1C47E", "transition_in", "slide_bottom_fade", "transition_out", "fade"));
        builtin("ridgeline", "Ridgeline", classic, Json.fields(
                "background_effect", "landscape", "effect_motion", "slow", "effect_strength", 100, "opacity", 100,
                "padding", "roomy", "accent_style", "none", "surface", "sweep",
                "gradient_stops", "#FFF3DE@0,#FFECD6@60,#F9C8A7@100", "background", "#FFEBD5",
                "placement", "bottom_left", "corner", "large", "shadow", "soft", "title_color", "#183634",
                "text_color", "#304741", "icon_color", "#9B421E", "title_font", "serif", "title_text_scale", 110,
                "button_style", "glass", "button_shape", "pill", "button_background", "#FFFAEB",
                "button_text_color", "#163B35", "button_focus_background", "#145750",
                "button_focus_text_color", "#FFFFF4", "chip_shape", "pill", "chip_focus_border_color", "#FFD9A8",
                "transition_in", "slide_bottom_fade", "chip_focus_background", "#145750",
                "chip_focus_text_color", "#FFFFF4", "transition_out", "fade"));
        builtin("soundcheck", "Soundcheck", classic, Json.fields(
                "background_effect", "equalizer", "effect_motion", "normal", "effect_strength", 100,
                "opacity", 100, "padding", "roomy", "accent_style", "none", "surface", "flat",
                "background", "#19102C", "placement", "bottom", "corner", "small", "shadow", "strong",
                "border", "thin", "border_color", "#715892", "title_color", "#ECFFA5", "text_color", "#EFE5FF",
                "icon_color", "#CBFFA3", "title_font", "condensed", "title_font_weight", "black",
                "title_text_scale", 120, "button_style", "neon", "button_shape", "square",
                "button_background", "#2E2146", "button_text_color", "#DFCBFF", "button_font", "condensed",
                "button_font_weight", "bold", "button_focus_background", "#CAFF61",
                "button_focus_text_color", "#26103F", "chip_shape", "rectangle", "chip_font", "condensed",
                "chip_focus_border_color", "#F6FFC2", "transition_in", "grow_fade",
                "chip_focus_background", "#CAFF61", "chip_focus_text_color", "#26103F", "transition_out", "fade"));
        builtin("atlas", "Atlas", classic, Json.fields(
                "background_effect", "contours", "effect_motion", "slow", "effect_strength", 100, "opacity", 100,
                "padding", "roomy", "accent_style", "none", "surface", "flat", "background", "#E6F1E9",
                "placement", "top_left", "corner", "none", "shadow", "soft", "border", "thin",
                "border_color", "#557F70", "title_color", "#12382E", "text_color", "#244539",
                "icon_color", "#87421D", "title_font", "mono", "title_text_scale", 95, "title_font_weight", "bold",
                "button_style", "ticket", "button_shape", "rounded", "button_background", "#C4DECD",
                "button_text_color", "#153D31", "button_font", "mono", "button_text_scale", 90,
                "button_focus_background", "#1B5242", "button_focus_text_color", "#F9FFF7",
                "chip_shape", "rectangle", "chip_font", "mono", "chip_focus_border_color", "#9FD3B9",
                "transition_in", "slide_left_fade", "chip_focus_background", "#1B5242",
                "chip_focus_text_color", "#F9FFF7", "transition_out", "fade"));
        builtin("orbit", "Orbit", classic, Json.fields(
                "background_effect", "orbit", "effect_motion", "slow", "effect_strength", 100, "opacity", 100,
                "padding", "roomy", "accent_style", "none", "surface", "radial",
                "gradient_stops", "#1B2A49@0,#0F1B32@53,#070D21@100", "background", "#101C36",
                "placement", "top_right", "corner", "large", "shadow", "strong", "title_color", "#FFF3C8",
                "text_color", "#DCEAFF", "icon_color", "#FFDA84", "title_font_weight", "medium",
                "title_text_scale", 110, "button_style", "keycap", "button_shape", "pill",
                "button_background", "#26395C", "button_text_color", "#EFF5FF",
                "button_focus_background", "#FED583", "button_focus_text_color", "#251B12", "chip_shape", "pill",
                "chip_focus_border_color", "#FFF2CA", "transition_in", "fade", "chip_focus_background", "#FED583",
                "chip_focus_text_color", "#251B12", "transition_out", "fade"));
        builtin("weave", "Weave", classic, Json.fields(
                "background_effect", "weave", "effect_motion", "slow", "effect_strength", 100, "opacity", 100,
                "padding", "roomy", "accent_style", "none", "surface", "sweep",
                "gradient_stops", "#331828@0,#442232@52,#612D38@100", "background", "#411C30",
                "placement", "bottom_right", "corner", "medium", "shadow", "soft", "title_color", "#FFF2DE",
                "text_color", "#FFDDDD", "icon_color", "#FFB88B", "title_font", "serif",
                "title_font_weight", "bold", "title_text_scale", 110, "button_style", "cut",
                "button_shape", "rounded", "button_background", "#623247", "button_text_color", "#FFEFED",
                "button_font_weight", "medium", "button_focus_background", "#FFB499",
                "button_focus_text_color", "#441125", "chip_shape", "rounded",
                "chip_focus_border_color", "#FFDBBB", "transition_in", "slide_right_fade",
                "chip_focus_background", "#FFB499", "chip_focus_text_color", "#441125", "transition_out", "fade"));
        builtin("aurora-glass", "Aurora Glass", classic, Json.fields(
                "background_effect", "aurora_glass", "effect_motion", "slow", "effect_strength", 100,
                "surface", "sweep", "gradient_stops", "#FA071C2B@0,#DD0C203C@62,#55103351@100", "opacity", 100,
                "placement", "top_right", "padding", "roomy", "accent_style", "none", "background", "#09182C",
                "corner", "large", "shadow", "soft", "border", "thin", "border_color", "#78BFCC",
                "title_color", "#FAFFFE", "text_color", "#E2F9FF", "icon_color", "#84FFE5", "title_font", "sans",
                "title_font_weight", "bold", "title_text_scale", 105, "button_style", "glass",
                "button_shape", "rounded", "button_background", "#142C43", "button_text_color", "#F0FFFF",
                "button_focus_background", "#97FFE7", "button_focus_text_color", "#0C2434", "chip_shape", "pill",
                "chip_focus_background", "#97FFE7", "chip_focus_text_color", "#0C2434",
                "chip_focus_border_color", "#EEFFFE", "transition_in", "grow_fade",
                "transition_out", "shrink_fade"));
        builtin("tidal-glass", "Tidal Glass", classic, Json.fields(
                "background_effect", "ripples", "effect_motion", "normal", "effect_strength", 100,
                "surface", "sweep", "gradient_stops", "#F8061A31@0,#E00A3052@56,#78144677@100", "opacity", 100,
                "placement", "bottom_right", "padding", "roomy", "accent_style", "none", "background", "#061E3B",
                "corner", "large", "shadow", "soft", "border", "thin", "border_color", "#65BCD8",
                "title_color", "#F1FDFF", "text_color", "#CDEFFA", "icon_color", "#78E8FF", "title_font", "sans",
                "title_font_weight", "bold", "title_text_scale", 110, "button_style", "glass",
                "button_shape", "pill", "button_background", "#163E60", "button_text_color", "#EEFBFF",
                "button_focus_background", "#78E8FF", "button_focus_text_color", "#01293C", "chip_shape", "pill",
                "chip_focus_background", "#78E8FF", "chip_focus_text_color", "#01293C",
                "chip_focus_border_color", "#F1FDFF", "transition_in", "slide_right_fade", "transition_out", "fade"));
        builtin("fluted-glass", "Fluted Glass", classic, Json.fields(
                "background_effect", "fluted", "effect_motion", "slow", "effect_strength", 100, "surface", "sweep",
                "gradient_stops", "#FFFDF4E4@0,#F0FEE9C7@52,#8ADFAA76@100", "opacity", 100, "placement", "top_right",
                "padding", "roomy", "accent_style", "none", "background", "#FAEED9", "corner", "small",
                "shadow", "soft", "border", "thin", "border_color", "#FFF7E9", "title_color", "#352012",
                "text_color", "#523522", "icon_color", "#7A3712", "title_font", "serif", "title_font_weight", "bold",
                "title_text_scale", 115, "button_style", "glass", "button_shape", "square",
                "button_background", "#FFF6E6", "button_text_color", "#4F280F", "button_focus_background", "#7A3712",
                "button_focus_text_color", "#FFF5DE", "chip_shape", "rectangle", "chip_focus_background", "#7A3712",
                "chip_focus_text_color", "#FFF5DE", "chip_focus_border_color", "#352012",
                "transition_in", "slide_top_fade", "transition_out", "fade"));
        builtin("glass-orchid", "Glass Orchid", classic, Json.fields(
                "background_effect", "bloom", "effect_motion", "slow", "effect_strength", 100, "surface", "sweep",
                "gradient_stops", "#F82B112A@0,#E7431639@58,#804F1545@100", "opacity", 100,
                "placement", "bottom_left", "padding", "roomy", "accent_style", "none", "background", "#341526",
                "corner", "large", "shadow", "soft", "border", "thin", "border_color", "#BE72A2",
                "title_color", "#FFF3F7", "text_color", "#FFDCEC", "icon_color", "#FFB7D5", "title_font", "serif",
                "title_font_weight", "bold", "title_text_scale", 110, "button_style", "glass",
                "button_shape", "rounded", "button_background", "#562546", "button_text_color", "#FFE7F7",
                "button_focus_background", "#FFB7D5", "button_focus_text_color", "#3D0C2F", "chip_shape", "rounded",
                "chip_focus_background", "#FFB7D5", "chip_focus_text_color", "#3D0C2F",
                "chip_focus_border_color", "#FFF3F7", "transition_in", "grow_fade", "transition_out", "shrink_fade"));
        builtin("liquid-pearl", "Liquid Pearl", classic, Json.fields(
                "background_effect", "liquid", "effect_motion", "slow", "effect_strength", 100, "surface", "sweep",
                "gradient_stops", "#FEF1F9FF@0,#E4E2F6FF@60,#8CA5C4FD@100", "opacity", 100, "placement", "top_left",
                "padding", "roomy", "accent_style", "none", "background", "#EAF6FF", "corner", "large",
                "shadow", "soft", "border", "thin", "border_color", "#FAFFFE", "title_color", "#0E2050",
                "text_color", "#233E65", "icon_color", "#234FBE", "title_font", "sans",
                "title_font_weight", "medium", "title_text_scale", 110, "button_style", "glass",
                "button_shape", "pill", "button_background", "#F5FAFF", "button_text_color", "#0F3667",
                "button_focus_background", "#234FBE", "button_focus_text_color", "#FAFFFE", "chip_shape", "pill",
                "chip_focus_background", "#234FBE", "chip_focus_text_color", "#FAFFFE",
                "chip_focus_border_color", "#0E2050", "transition_in", "fade", "transition_out", "fade"));
        builtin("levitate", "Levitate", classic, Json.fields(
                "background_effect", "layers", "effect_motion", "slow", "effect_strength", 100, "surface", "sweep",
                "gradient_stops", "#FA031E1B@0,#E0073427@58,#73106E52@100", "opacity", 100, "placement", "bottom",
                "padding", "roomy", "accent_style", "none", "background", "#062922", "corner", "medium",
                "shadow", "soft", "border", "thin", "border_color", "#3C9579", "title_color", "#F2FFF4",
                "text_color", "#D0F2DC", "icon_color", "#BDF993", "title_font", "mono", "title_font_weight", "bold",
                "title_text_scale", 100, "button_style", "glass", "button_shape", "rounded",
                "button_background", "#1B4A3E", "button_text_color", "#E1FFEA", "button_focus_background", "#BDF993",
                "button_focus_text_color", "#063322", "chip_shape", "rounded", "chip_focus_background", "#BDF993",
                "chip_focus_text_color", "#063322", "chip_focus_border_color", "#F2FFF4",
                "transition_in", "slide_bottom_fade", "transition_out", "fade"));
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
