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
    static final List<String> BUILTIN_IDS;
    static final Set<String> VISUAL_KEYS;
    static {
        Set<String> keys = new LinkedHashSet<>(Arrays.asList(
            "placement", "size", "width", "text_size", "background", "opacity", "layout", "corner", "border", "border_color",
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
        keys.addAll(Style.MOTIF_DEFAULTS.keySet());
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
        classic.keySet().removeAll(Arrays.asList("placement", "size", "width", "text_size", "animation"));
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
        classic.keySet().removeAll(Style.MOTIF_DEFAULTS.keySet());
        builtin("classic", classic, Json.fields("shadow", "soft", "opacity", 100));
        builtin("glass", classic, Json.fields("corner", "large", "border", "thin", "border_color", "#646E80",
                "shadow", "soft", "accent_style", "badge", "background", "#1B202A", "opacity", 100,
                "blur", "soft", "surface", "gradient",
                "button_background", "#2B3342", "button_text_color", "#E3EAF4",
                "button_focus_background", "#EEF4FF", "button_focus_text_color", "#141923",
                "chip_focus_background", "#2B384B", "chip_focus_text_color", "#F2F7FF", "chip_focus_border_color", "#9EC7FF"));
        builtin("minimal", classic, Json.fields("transition_in", "fade", "transition_out", "fade", "layout", "text", "corner", "none", "accent_style", "dot", "opacity", 0));
        builtin("banner", classic, Json.fields("transition_in", "slide_top", "transition_out", "slide_top", "layout", "strip", "placement", "top", "size", "full", "edge_margin", 0, "corner", "none",
                "shadow", "soft", "accent_style", "underline", "background", "#0F131B", "opacity", 100,
                "chip_shape", "rectangle", "chip_padding", "compact"));
        builtin("alert", classic, Json.fields("placement", "center", "size", "large", "text_size", "large",
                "corner", "medium", "border", "thick", "border_color", "#FF5C5C", "shadow", "strong", "glow", "border",
                "accent_style", "badge", "background", "#6E1117", "opacity", 100, "text_color", "#FFE8E8", "label", "category",
                "surface", "radial", "backdrop_color", "#1A0406", "backdrop_opacity", 15, "edge_glow", "frame",
                "button_style", "solid", "button_shape", "pill",
                "button_background", "#470B10", "button_text_color", "#FFDCDC",
                "button_focus_background", "#FFF6F6", "button_focus_text_color", "#5C0A11",
                "chip_focus_background", "#FFF2F2", "chip_focus_text_color", "#5C0A11", "chip_focus_border_color", "#FF8080",
                "chip_tooltip_background", "#3D0A0E", "chip_tooltip_text_color", "#FFE8E8"));
        builtin("pill", classic, Json.fields("layout", "pill", "placement", "top", "size", "medium", "corner", "pill",
                "border", "thin", "border_color", "#3C4352", "shadow", "soft", "accent_style", "badge",
                "background", "#171A21", "opacity", 100, "surface", "tinted",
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
                "placement", "bottom_right", "background", "#132826", "opacity", 100,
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
                "opacity", 100, "corner", "none", "accent_style", "underline",
                "label", "none", "title_color", "#FAECD5", "text_color", "#DAD2E6",
                "shadow", "strong", "surface", "sweep", "button_style", "underline", "button_shape", "square",
                "button_background", "#39344D", "button_text_color", "#DDD7E7", "button_focus_background", "#635473",
                "button_focus_text_color", "#FAF0EA",
                "chip_shape", "rectangle", "chip_focus_background", "#5B4C6B", "chip_focus_text_color", "#FAF0EA", "chip_focus_border_color", "#FAECD5"));
        builtin("viewport", "Cinema PiP", classic, Json.fields(
                "background", "#0B0C0F", "opacity", 100, "corner", "large",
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
                "background", "#09120D", "opacity", 100, "corner", "none", "chip_shape", "rectangle", "chip_padding", "compact",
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
                "background", "#141518", "opacity", 100, "corner", "large",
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
                "background", "#161518", "opacity", 100, "corner", "medium",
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
                "accent_style", "dot", "title_color", "#E8C59E", "text_color", "#DCB994",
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
                "background", "#0E2A47", "opacity", 100, "corner", "none", "surface", "flat",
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
                "background", "#2B1B17", "opacity", 100, "corner", "large", "padding", "roomy",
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
                "background", "#070C10", "opacity", 100, "corner", "small", "surface", "sweep",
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
                "background", "#0F1416", "opacity", 100, "corner", "large",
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
                "surface", "sweep", "gradient_stops", "#071C2B@0,#0C203C@62,#103351@100", "opacity", 100,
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
                "surface", "sweep", "gradient_stops", "#061A31@0,#0A3052@56,#144677@100", "opacity", 100,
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
                "gradient_stops", "#FDF4E4@0,#FEE9C7@52,#DFAA76@100", "opacity", 100, "placement", "top_right",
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
                "gradient_stops", "#2B112A@0,#431639@58,#4F1545@100", "opacity", 100,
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
                "gradient_stops", "#F1F9FF@0,#E2F6FF@60,#A5C4FD@100", "opacity", 100, "placement", "top_left",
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
                "gradient_stops", "#031E1B@0,#073427@58,#106E52@100", "opacity", 100, "placement", "bottom",
                "padding", "roomy", "accent_style", "none", "background", "#062922", "corner", "medium",
                "shadow", "soft", "border", "thin", "border_color", "#3C9579", "title_color", "#F2FFF4",
                "text_color", "#D0F2DC", "icon_color", "#BDF993", "title_font", "mono", "title_font_weight", "bold",
                "title_text_scale", 100, "button_style", "glass", "button_shape", "rounded",
                "button_background", "#1B4A3E", "button_text_color", "#E1FFEA", "button_focus_background", "#BDF993",
                "button_focus_text_color", "#063322", "chip_shape", "rounded", "chip_focus_background", "#BDF993",
                "chip_focus_text_color", "#063322", "chip_focus_border_color", "#F2FFF4",
                "transition_in", "slide_bottom_fade", "transition_out", "fade"));
        // First-Set sculpted Pro Looks (15 designs).
        builtin("fanfare", "Fanfare", classic, Json.fields(
                "motif", "fanfare", "motif_secondary_color", "#FF6458", "placement", "top_left",
                "background", "#101D33", "opacity", 100, "corner", "none", "padding", "roomy", "shadow", "strong",
                "accent_style", "none", "label", "category", "icon_color", "#FFBE35", "title_color", "#FFF6DC",
                "text_color", "#E0E9FB", "font", "google:Manrope", "title_font", "google:Space Grotesk",
                "title_font_weight", "bold", "button_font", "google:Space Grotesk", "button_shape", "square",
                "button_style", "solid", "button_background", "#263A55", "button_text_color", "#FFF6DC",
                "button_focus_background", "#FFBE35", "button_focus_text_color", "#101D33",
                "chip_shape", "rectangle", "chip_font", "google:Space Grotesk", "chip_focus_background", "#FFBE35",
                "chip_focus_text_color", "#101D33", "chip_focus_border_color", "#FFF6DC",
                "chip_tooltip_background", "#101D33", "chip_tooltip_text_color", "#FFF6DC",
                "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#FFBE35",
                "transition_in", "slide_left_fade", "transition_out", "fade"));
        builtin("porcelain", "Porcelain", classic, Json.fields(
                "motif", "porcelain", "motif_secondary_color", "#E06939", "placement", "top_right",
                "background", "#EEEADE", "opacity", 100, "corner", "large", "padding", "roomy", "shadow", "soft",
                "border", "thin", "border_color", "#D7DBCF", "accent_style", "none", "label", "category",
                "icon_color", "#245A4E", "title_color", "#173F37", "text_color", "#173F37",
                "font", "google:Manrope", "title_font", "google:Manrope", "title_font_weight", "extrabold",
                "button_shape", "pill", "button_style", "raised", "button_background", "#E6E4D6",
                "button_text_color", "#173F37", "button_focus_background", "#245A4E",
                "button_focus_text_color", "#FFFFF4", "chip_shape", "pill", "chip_font", "google:Manrope",
                "chip_focus_background", "#245A4E", "chip_focus_text_color", "#FFFFF4",
                "chip_focus_border_color", "#245A4E", "chip_tooltip_background", "#F5F2E8",
                "chip_tooltip_text_color", "#173F37", "chip_tooltip_border", "thin",
                "chip_tooltip_border_color", "#C8C8BA", "transition_in", "fade", "transition_out", "fade"));
        builtin("index", "Index", classic, Json.fields(
                "motif", "index", "motif_secondary_color", "#FF7749", "placement", "top_left",
                "background", "#F9FBFF", "opacity", 100, "corner", "medium", "padding", "roomy", "shadow", "soft",
                "border", "thin", "border_color", "#244AD6", "accent_style", "none", "label", "category",
                "icon_color", "#244AD6", "title_color", "#132967", "text_color", "#132967",
                "font", "google:Manrope", "title_font", "google:Space Grotesk", "title_font_weight", "bold",
                "button_font", "google:Space Grotesk", "button_shape", "rounded", "button_style", "solid",
                "button_background", "#E0E8FA", "button_text_color", "#132967",
                "button_focus_background", "#244AD6", "button_focus_text_color", "#FFFFFF",
                "chip_shape", "rounded", "chip_font", "google:Space Grotesk", "chip_focus_background", "#244AD6",
                "chip_focus_text_color", "#FFFFFF", "chip_focus_border_color", "#FF7749",
                "chip_tooltip_background", "#132865", "chip_tooltip_text_color", "#F9FBFF",
                "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#244AD6",
                "transition_in", "slide_right_fade", "transition_out", "fade"));
        builtin("canopy", "Canopy", classic, Json.fields(
                "motif", "canopy", "motif_secondary_color", "#FFAE63", "placement", "bottom_left",
                "background", "#103F31", "opacity", 100, "corner", "large", "padding", "roomy", "shadow", "soft",
                "accent_style", "none", "label", "category", "icon_color", "#DFFF9B", "title_color", "#F6F8DD",
                "text_color", "#ECF4D9", "font", "google:Manrope", "title_font", "google:Fraunces",
                "title_font_weight", "semibold", "button_shape", "pill", "button_style", "solid",
                "button_background", "#225141", "button_text_color", "#F6F8DD",
                "button_focus_background", "#DFFF9B", "button_focus_text_color", "#103F31",
                "chip_shape", "pill", "chip_font", "google:Fraunces", "chip_focus_background", "#DFFF9B",
                "chip_focus_text_color", "#103F31", "chip_focus_border_color", "#F6F8DD",
                "chip_tooltip_background", "#103F31", "chip_tooltip_text_color", "#F6F8DD",
                "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#DFFF9B",
                "transition_in", "grow_fade", "transition_out", "shrink_fade"));
        builtin("whisper", "Whisper", classic, Json.fields(
                "motif", "whisper", "motif_secondary_color", "#AFA0EF", "placement", "bottom_right",
                "background", "#14131F", "opacity", 100, "corner", "large", "padding", "normal", "shadow", "soft",
                "accent_style", "none", "icon_color", "#D9CEFF", "title_color", "#F8F6FF",
                "text_color", "#E3DFF0", "font", "google:Manrope", "title_font", "google:Manrope",
                "title_font_weight", "semibold", "button_shape", "pill", "button_style", "solid",
                "button_background", "#14131F", "button_text_color", "#F8F6FF",
                "button_focus_background", "#D9CEFF", "button_focus_text_color", "#14131F",
                "chip_shape", "pill", "chip_font", "google:Manrope", "chip_focus_background", "#D9CEFF",
                "chip_focus_text_color", "#14131F", "chip_focus_border_color", "#F8F6FF",
                "chip_tooltip_background", "#14131F", "chip_tooltip_text_color", "#F8F6FF",
                "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#AFA0EF",
                "transition_in", "fade", "transition_out", "fade"));
        builtin("stereo", "Stereo", classic, Json.fields(
                "motif", "stereo", "motif_secondary_color", "#C78745", "placement", "bottom_left",
                "background", "#30231E", "opacity", 100, "corner", "small", "padding", "roomy", "shadow", "strong",
                "border", "thin", "border_color", "#C78745", "accent_style", "none", "label", "category",
                "icon_color", "#FF9B49", "title_color", "#FFF0D7", "text_color", "#FFF0D7",
                "font", "google:Manrope", "title_font", "google:Barlow Condensed", "title_font_weight", "bold",
                "title_text_scale", 115, "button_font", "google:Barlow Condensed", "button_font_weight", "bold",
                "button_shape", "square", "button_style", "raised", "button_background", "#D5BC9B",
                "button_text_color", "#211713", "button_focus_background", "#FF9B49",
                "button_focus_text_color", "#211713", "chip_shape", "rectangle",
                "chip_font", "google:Barlow Condensed", "chip_focus_background", "#FF9B49",
                "chip_focus_text_color", "#211713", "chip_focus_border_color", "#FFF0D7",
                "chip_tooltip_background", "#241914", "chip_tooltip_text_color", "#FFF0D7",
                "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#C78745",
                "transition_in", "slide_bottom_fade", "transition_out", "fade"));
        builtin("odeon", "Odeon", classic, Json.fields(
                "motif", "odeon", "motif_secondary_color", "#B59965", "motif_motion", "still",
                "placement", "top_right", "background", "#102E32", "opacity", 100, "corner", "none",
                "padding", "roomy", "shadow", "strong", "border", "thin", "border_color", "#F0CC89",
                "accent_style", "none", "label", "category", "icon_color", "#F0CC89", "title_color", "#FFF3D8",
                "text_color", "#FBEFDA", "font", "google:Manrope", "title_font", "google:Fraunces",
                "title_font_weight", "semibold", "button_shape", "square", "button_style", "outline",
                "button_background", "#1A4447", "button_text_color", "#FFF3D8",
                "button_focus_background", "#F0CC89", "button_focus_text_color", "#102E32",
                "chip_shape", "rectangle", "chip_font", "google:Fraunces", "chip_focus_background", "#F0CC89",
                "chip_focus_text_color", "#102E32", "chip_focus_border_color", "#FFF3D8",
                "chip_tooltip_background", "#102E32", "chip_tooltip_text_color", "#FFF3D8",
                "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#F0CC89",
                "transition_in", "fade", "transition_out", "fade"));
        builtin("koi", "Koi", classic, Json.fields(
                "motif", "koi", "motif_secondary_color", "#52758A", "placement", "top_right",
                "background", "#FAF2DE", "opacity", 100, "corner", "medium", "padding", "roomy", "shadow", "soft",
                "border", "thin", "border_color", "#DDC8A8", "accent_style", "none", "label", "category",
                "icon_color", "#A53729", "title_color", "#233448", "text_color", "#233448",
                "font", "google:Manrope", "title_font", "google:Fraunces", "title_font_weight", "semibold",
                "button_shape", "rounded", "button_style", "solid", "button_background", "#E8DDC8",
                "button_text_color", "#233448", "button_focus_background", "#A53729",
                "button_focus_text_color", "#FAF2DE", "chip_shape", "rounded", "chip_font", "google:Fraunces",
                "chip_focus_background", "#A53729", "chip_focus_text_color", "#FAF2DE",
                "chip_focus_border_color", "#233448", "chip_tooltip_background", "#FAF2DE",
                "chip_tooltip_text_color", "#233448", "chip_tooltip_border", "thin",
                "chip_tooltip_border_color", "#A53729", "transition_in", "slide_right_fade",
                "transition_out", "fade"));
        builtin("departures", "Departures", classic, Json.fields(
                "motif", "departures", "motif_secondary_color", "#CD6831", "placement", "top_left",
                "background", "#161918", "opacity", 100, "corner", "small", "padding", "roomy", "shadow", "strong",
                "border", "thin", "border_color", "#545750", "accent_style", "none", "label", "category",
                "icon_color", "#FFCD52", "title_color", "#F8F1DD", "text_color", "#F8F1DD",
                "font", "google:Manrope", "title_font", "google:Barlow Condensed", "title_font_weight", "bold",
                "title_text_scale", 115, "button_font", "google:Barlow Condensed", "button_font_weight", "bold",
                "button_shape", "square", "button_style", "solid", "button_background", "#313634",
                "button_text_color", "#F8F1DD", "button_focus_background", "#FFCD52",
                "button_focus_text_color", "#161918", "chip_shape", "rectangle",
                "chip_font", "google:Barlow Condensed", "chip_focus_background", "#FFCD52",
                "chip_focus_text_color", "#161918", "chip_focus_border_color", "#F8F1DD",
                "chip_tooltip_background", "#161918", "chip_tooltip_text_color", "#F8F1DD",
                "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#FFCD52",
                "transition_in", "slide_top_fade", "transition_out", "fade"));
        builtin("aperture", "Aperture", classic, Json.fields(
                "motif", "aperture", "motif_secondary_color", "#C793FF", "placement", "bottom_right",
                "background", "#141321", "opacity", 100, "corner", "large", "padding", "roomy", "shadow", "strong",
                "border", "thin", "border_color", "#79709B", "accent_style", "none", "label", "category",
                "icon_color", "#86F6DB", "title_color", "#FCF9FF", "text_color", "#FCF9FF",
                "font", "google:Manrope", "title_font", "google:Space Grotesk", "title_font_weight", "bold",
                "button_font", "google:Space Grotesk", "button_shape", "pill", "button_style", "solid",
                "button_background", "#302A44", "button_text_color", "#FCF9FF",
                "button_focus_background", "#86F6DB", "button_focus_text_color", "#141321",
                "chip_shape", "pill", "chip_font", "google:Space Grotesk", "chip_focus_background", "#86F6DB",
                "chip_focus_text_color", "#141321", "chip_focus_border_color", "#C793FF",
                "chip_tooltip_background", "#141321", "chip_tooltip_text_color", "#FCF9FF",
                "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#86F6DB",
                "transition_in", "grow_fade", "transition_out", "shrink_fade"));
        builtin("bonbon", "Bonbon", classic, Json.fields(
                "motif", "bonbon", "motif_secondary_color", "#FC8ACE", "placement", "bottom_right",
                "background", "#482066", "opacity", 100, "corner", "large", "padding", "roomy", "shadow", "strong",
                "border", "thin", "border_color", "#C084DA", "accent_style", "none", "label", "category",
                "icon_color", "#FFDA56", "title_color", "#FFF4FF", "text_color", "#FFF4FF",
                "font", "google:Manrope", "title_font", "google:Fredoka", "title_font_weight", "semibold",
                "title_text_scale", 115, "button_font", "google:Fredoka", "button_shape", "pill",
                "button_style", "raised", "button_background", "#663E89", "button_text_color", "#FFF4FF",
                "button_focus_background", "#FFDA56", "button_focus_text_color", "#482066",
                "chip_shape", "pill", "chip_font", "google:Fredoka", "chip_focus_background", "#FFDA56",
                "chip_focus_text_color", "#482066", "chip_focus_border_color", "#FFF7DA",
                "chip_tooltip_background", "#482066", "chip_tooltip_text_color", "#FFF4FF",
                "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#FFDA56",
                "transition_in", "grow_fade", "transition_out", "shrink_fade"));
        builtin("extra-life", "Extra Life", classic, Json.fields(
                "motif", "extra_life", "motif_secondary_color", "#74E9AE", "placement", "bottom",
                "background", "#19163B", "opacity", 100, "corner", "none", "padding", "roomy", "shadow", "strong",
                "border", "medium", "border_color", "#A59CFF", "accent_style", "none", "label", "category",
                "icon_color", "#F7D657", "title_color", "#F7D657", "text_color", "#F5F0FF",
                "font", "google:Manrope", "title_font", "google:Silkscreen", "title_font_weight", "normal",
                "title_text_scale", 95, "button_shape", "square", "button_style", "raised",
                "button_background", "#393361", "button_text_color", "#F5F0FF",
                "button_focus_background", "#F7D657", "button_focus_text_color", "#19163B",
                "chip_shape", "rectangle", "chip_font", "google:Barlow Condensed",
                "chip_focus_background", "#F7D657", "chip_focus_text_color", "#19163B",
                "chip_focus_border_color", "#FFFCC7", "chip_tooltip_background", "#19163B",
                "chip_tooltip_text_color", "#F5F0FF", "chip_tooltip_border", "thin",
                "chip_tooltip_border_color", "#74E9AE", "transition_in", "slide_bottom_fade",
                "transition_out", "fade"));
        builtin("cutout", "Cutout", classic, Json.fields(
                "motif", "cutout", "motif_secondary_color", "#FE765E", "placement", "top_left",
                "background", "#FCF4D6", "opacity", 100, "corner", "small", "padding", "roomy", "shadow", "strong",
                "border", "medium", "border_color", "#25211D", "accent_style", "none", "label", "category",
                "icon_color", "#25211D", "title_color", "#22211D", "text_color", "#22211D",
                "font", "google:Manrope", "title_font", "google:Space Grotesk", "title_font_weight", "bold",
                "button_font", "google:Space Grotesk", "button_shape", "pill", "button_style", "solid",
                "button_background", "#ADCAFF", "button_text_color", "#22211D",
                "button_focus_background", "#FE765E", "button_focus_text_color", "#22211D",
                "chip_shape", "pill", "chip_font", "google:Space Grotesk", "chip_focus_background", "#FE765E",
                "chip_focus_text_color", "#22211D", "chip_focus_border_color", "#25211D",
                "chip_tooltip_background", "#FCF4D6", "chip_tooltip_text_color", "#22211D",
                "chip_tooltip_border", "medium", "chip_tooltip_border_color", "#25211D",
                "transition_in", "slide_left_fade", "transition_out", "fade"));
        builtin("louver", "Louver", classic, Json.fields(
                "motif", "louver", "motif_secondary_color", "#82A1AB", "placement", "bottom_right",
                "background", "#10171C", "opacity", 100, "corner", "medium", "padding", "roomy", "shadow", "strong",
                "border", "thin", "border_color", "#6C7981", "accent_style", "none", "icon_color", "#64F7E3",
                "title_color", "#F1FAFA", "text_color", "#E2EFEE", "font", "google:Manrope",
                "title_font", "google:Space Grotesk", "title_font_weight", "bold",
                "button_font", "google:Space Grotesk", "button_shape", "square", "button_style", "solid",
                "button_background", "#303D48", "button_text_color", "#F1FAFA",
                "button_focus_background", "#64F7E3", "button_focus_text_color", "#10171C",
                "chip_shape", "rounded", "chip_font", "google:Space Grotesk", "chip_focus_background", "#64F7E3",
                "chip_focus_text_color", "#10171C", "chip_focus_border_color", "#EBFFFF",
                "chip_tooltip_background", "#10171C", "chip_tooltip_text_color", "#F1FAFA",
                "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#64F7E3",
                "transition_in", "slide_right_fade", "transition_out", "fade"));
        builtin("form-club", "Form Club", classic, Json.fields(
                "motif", "form_club", "motif_secondary_color", "#EC5134", "placement", "bottom_left",
                "background", "#F8EED8", "opacity", 100, "corner", "none", "padding", "roomy", "shadow", "none",
                "border", "thick", "border_color", "#1C232E", "accent_style", "none", "label", "category",
                "icon_color", "#1C232E", "title_color", "#182231", "text_color", "#182231",
                "font", "google:Manrope", "title_font", "google:Space Grotesk", "title_font_weight", "bold",
                "title_text_scale", 115, "button_font", "google:Space Grotesk", "button_shape", "pill",
                "button_style", "outline", "button_background", "#F8EED8", "button_text_color", "#182231",
                "button_focus_background", "#1C232E", "button_focus_text_color", "#F8EED8",
                "chip_shape", "rectangle", "chip_font", "google:Space Grotesk", "chip_focus_background", "#1C232E",
                "chip_focus_text_color", "#F8EED8", "chip_focus_border_color", "#EC5134",
                "chip_tooltip_background", "#1C232E", "chip_tooltip_text_color", "#F8EED8",
                "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#EC5134",
                "transition_in", "slide_left_fade", "transition_out", "fade"));
        builtin("thread", "Thread", classic, Json.fields(
                "background", "#151B21", "opacity", 100, "corner", "medium", "border", "thin", "border_color", "#3F464D", "shadow", "soft", "accent_style", "none", "title_color", "#F6F8FC", "text_color", "#C7CDD3", "motif", "thread", "placement", "top_right", "padding", "roomy", "surface", "flat", "icon_color", "#8AE1CF", "font", "google:Manrope", "title_font", "google:Manrope", "title_font_weight", "semibold", "body_font", "google:Manrope", "button_font", "google:Manrope", "button_font_weight", "bold", "button_style", "outline", "button_shape", "rounded", "button_background", "#293337", "button_text_color", "#C7CDD3", "button_focus_background", "#8AE1CF", "button_focus_text_color", "#151B21", "chip_shape", "rounded", "chip_font", "google:Manrope", "chip_focus_background", "#8AE1CF", "chip_focus_text_color", "#151B21", "chip_focus_border_color", "#8AE1CF", "chip_tooltip_background", "#1D242C", "chip_tooltip_text_color", "#F6F8FC", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#3F464D", "transition_in", "fade", "transition_out", "fade"));
        builtin("sidecar", "Sidecar", classic, Json.fields(
                "background", "#F6FCFF", "opacity", 100, "corner", "medium", "border_color", "#047394", "shadow", "soft", "accent_style", "none", "title_color", "#092B43", "text_color", "#1B3F56", "motif", "sidecar", "placement", "top_right", "padding", "roomy", "surface", "flat", "icon_color", "#047394", "font", "google:Space Grotesk", "title_font", "google:Space Grotesk", "title_font_weight", "bold", "body_font", "google:Manrope", "button_font", "google:Space Grotesk", "button_font_weight", "bold", "button_style", "solid", "button_shape", "rounded", "button_background", "#DCEFF6", "button_text_color", "#092B43", "button_focus_background", "#047394", "button_focus_text_color", "#F6FCFF", "chip_shape", "rounded", "chip_font", "google:Space Grotesk", "chip_focus_background", "#047394", "chip_focus_text_color", "#F6FCFF", "chip_focus_border_color", "#047394", "chip_tooltip_background", "#F6FCFF", "chip_tooltip_text_color", "#092B43", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#047394", "transition_in", "slide_right_fade", "transition_out", "fade"));
        builtin("proof", "Proof", classic, Json.fields(
                "background", "#F4F4ED", "opacity", 100, "corner", "none", "border", "medium", "border_color", "#212220", "accent_style", "none", "title_color", "#212220", "text_color", "#212220", "label", "category", "motif", "proof", "placement", "top_left", "padding", "roomy", "surface", "flat", "icon_color", "#20221F", "font", "google:Manrope", "title_font", "google:Manrope", "title_font_weight", "extrabold", "body_font", "google:Manrope", "button_font", "google:Manrope", "button_font_weight", "bold", "button_style", "outline", "button_shape", "square", "button_background", "#DADBD4", "button_text_color", "#212220", "button_focus_background", "#20221F", "button_focus_text_color", "#F4F4ED", "chip_shape", "rectangle", "chip_font", "google:Manrope", "chip_focus_background", "#20221F", "chip_focus_text_color", "#F4F4ED", "chip_focus_border_color", "#212220", "chip_tooltip_font", "mono", "chip_tooltip_corner", "none", "chip_tooltip_background", "#20221F", "chip_tooltip_text_color", "#F4F4ED", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#212220", "transition_in", "fade", "transition_out", "fade"));
        builtin("lowlight", "Lowlight", classic, Json.fields(
                "background", "#211319", "opacity", 100, "corner", "large", "border", "thin", "border_color", "#4A393D", "shadow", "soft", "accent_style", "none", "title_color", "#FFE5D6", "text_color", "#D1B8AD", "label", "category", "motif", "lowlight", "placement", "bottom_right", "padding", "roomy", "surface", "flat", "icon_color", "#FFAB87", "font", "google:Manrope", "title_font", "google:Manrope", "title_font_weight", "semibold", "body_font", "google:Manrope", "button_font", "google:Manrope", "button_font_weight", "semibold", "button_style", "outline", "button_shape", "square", "button_background", "#392329", "button_text_color", "#D1B8AD", "button_focus_background", "#FFAB87", "button_focus_text_color", "#211319", "chip_shape", "rounded", "chip_font", "google:Manrope", "chip_focus_background", "#FFAB87", "chip_focus_text_color", "#211319", "chip_focus_border_color", "#FFAB87", "chip_tooltip_background", "#2C1A21", "chip_tooltip_text_color", "#FFE5D6", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#FFAB87", "transition_in", "fade", "transition_out", "fade"));
        builtin("bookmark", "Bookmark", classic, Json.fields(
                "background", "#132849", "opacity", 100, "border", "thin", "border_color", "#5C6A7B", "shadow", "soft", "accent_style", "none", "title_color", "#FFF8E8", "text_color", "#E4E0D5", "label", "category", "motif", "bookmark", "placement", "top_right", "padding", "roomy", "surface", "flat", "icon_color", "#F2DB91", "font", "google:Manrope", "title_font", "google:Fraunces", "title_font_weight", "semibold", "body_font", "google:Manrope", "button_font", "google:Manrope", "button_font_weight", "bold", "button_style", "outline", "button_shape", "square", "button_background", "#203657", "button_text_color", "#FFF8E8", "button_focus_background", "#F2DB91", "button_focus_text_color", "#132849", "chip_shape", "rounded", "chip_font", "google:Fraunces", "chip_focus_background", "#F2DB91", "chip_focus_text_color", "#132849", "chip_focus_border_color", "#F2DB91", "chip_tooltip_font", "google:Fraunces", "chip_tooltip_background", "#1A3257", "chip_tooltip_text_color", "#FFF8E8", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#F2DB91", "transition_in", "slide_top_fade", "transition_out", "fade"));
        builtin("selvedge", "Selvedge", classic, Json.fields(
                "background", "#293953", "opacity", 100, "corner", "medium", "border", "thin", "border_color", "#6A7583", "shadow", "strong", "accent_style", "none", "title_color", "#FFF8E8", "text_color", "#E8E3D8", "motif", "selvedge", "placement", "bottom_left", "padding", "roomy", "surface", "gradient", "gradient_stops", "#38475F@0,#293953@50,#212E43@100", "icon_color", "#FFB680", "font", "google:Space Grotesk", "title_font", "google:Space Grotesk", "title_font_weight", "bold", "body_font", "google:Manrope", "button_font", "google:Space Grotesk", "button_font_weight", "bold", "button_style", "solid", "button_shape", "rounded", "button_background", "#394C6E", "button_text_color", "#FFF8E8", "button_focus_background", "#FFB680", "button_focus_text_color", "#293953", "chip_shape", "rounded", "chip_font", "google:Space Grotesk", "chip_focus_background", "#FFB680", "chip_focus_text_color", "#293953", "chip_focus_border_color", "#FFF8E8", "chip_tooltip_background", "#223047", "chip_tooltip_text_color", "#FFF8E8", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#FFB680", "transition_in", "grow_fade", "transition_out", "fade"));
        builtin("mist", "Mist", classic, Json.fields(
                "background", "#E9E7FB", "opacity", 100, "corner", "large", "border", "thin", "border_color", "#F4F2FD", "shadow", "soft", "accent_style", "none", "title_color", "#25204D", "text_color", "#383261", "motif", "mist", "placement", "top_right", "padding", "roomy", "surface", "sweep", "gradient_stops", "#F8C7C0@0,#E9E7FB@58,#C7C1E3@100", "icon_color", "#51418E", "font", "google:Manrope", "title_font", "google:Manrope", "title_font_weight", "extrabold", "body_font", "google:Manrope", "button_font", "google:Manrope", "button_font_weight", "bold", "button_style", "solid", "button_shape", "pill", "button_background", "#F4F3FD", "button_text_color", "#25204D", "button_focus_background", "#51418E", "button_focus_text_color", "#F6F5FE", "chip_shape", "pill", "chip_font", "google:Manrope", "chip_focus_background", "#51418E", "chip_focus_text_color", "#F6F5FE", "chip_focus_border_color", "#FFFFFF", "chip_tooltip_background", "#F4F3FD", "chip_tooltip_text_color", "#25204D", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#C7C1E3", "transition_in", "fade", "transition_out", "fade"));
        builtin("terrazzo", "Terrazzo", classic, Json.fields(
                "background", "#F9F0D8", "opacity", 100, "corner", "medium", "border", "thin", "border_color", "#CFCFB8", "shadow", "soft", "accent_style", "none", "title_color", "#173E3B", "text_color", "#2A4F4B", "motif", "terrazzo", "placement", "bottom_right", "padding", "roomy", "surface", "flat", "icon_color", "#135753", "font", "google:Space Grotesk", "title_font", "google:Space Grotesk", "title_font_weight", "bold", "body_font", "google:Manrope", "button_font", "google:Space Grotesk", "button_font_weight", "bold", "button_style", "solid", "button_shape", "rounded", "button_background", "#DED9BD", "button_text_color", "#173E3B", "button_focus_background", "#135753", "button_focus_text_color", "#F9F0D8", "chip_shape", "rounded", "chip_font", "google:Space Grotesk", "chip_focus_background", "#135753", "chip_focus_text_color", "#F9F0D8", "chip_focus_border_color", "#173E3B", "chip_tooltip_background", "#F9F0D8", "chip_tooltip_text_color", "#173E3B", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#135753", "transition_in", "slide_bottom_fade", "transition_out", "fade"));
        builtin("reserve", "Reserve", classic, Json.fields(
                "background", "#351F32", "opacity", 100, "corner", "large", "border", "thin", "border_color", "#F2D3A4", "shadow", "strong", "accent_style", "none", "title_color", "#FFF1DC", "text_color", "#E8D5BF", "label", "category", "motif", "reserve", "placement", "bottom_right", "padding", "roomy", "surface", "flat", "icon_color", "#F2D3A4", "font", "google:Manrope", "title_font", "google:Fraunces", "title_font_weight", "semibold", "body_font", "google:Manrope", "button_font", "google:Fraunces", "button_font_weight", "semibold", "button_style", "underline", "button_shape", "rounded", "button_background", "#543149", "button_text_color", "#FFF1DC", "button_focus_background", "#F2D3A4", "button_focus_text_color", "#351F32", "chip_shape", "pill", "chip_font", "google:Fraunces", "chip_focus_background", "#F2D3A4", "chip_focus_text_color", "#351F32", "chip_focus_border_color", "#FFF1DC", "chip_tooltip_font", "google:Fraunces", "chip_tooltip_background", "#2A1728", "chip_tooltip_text_color", "#FFF1DC", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#F2D3A4", "transition_in", "fade", "transition_out", "fade"));
        builtin("cove", "Cove", classic, Json.fields(
                "background", "#083E59", "opacity", 100, "corner", "large", "border", "thin", "border_color", "#336177", "shadow", "soft", "accent_style", "none", "title_color", "#F1FCFC", "text_color", "#D3EEF0", "label", "category", "motif", "cove", "placement", "bottom_right", "padding", "roomy", "surface", "flat", "icon_color", "#79EEE2", "font", "google:Manrope", "title_font", "google:Manrope", "title_font_weight", "extrabold", "body_font", "google:Manrope", "button_font", "google:Manrope", "button_font_weight", "bold", "button_style", "solid", "button_shape", "pill", "button_background", "#105371", "button_text_color", "#F1FCFC", "button_focus_background", "#79EEE2", "button_focus_text_color", "#083E59", "chip_shape", "rounded", "chip_font", "google:Manrope", "chip_focus_background", "#79EEE2", "chip_focus_text_color", "#083E59", "chip_focus_border_color", "#79EEE2", "chip_tooltip_background", "#0A4663", "chip_tooltip_text_color", "#F1FCFC", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#79EEE2", "transition_in", "slide_bottom_fade", "transition_out", "fade"));
        builtin("sprint", "Sprint", classic, Json.fields(
                "background", "#18191C", "opacity", 100, "border", "thin", "border_color", "#5E5E5C", "shadow", "strong", "accent_style", "none", "title_color", "#FAF7EB", "text_color", "#E3DFD3", "label", "category", "motif", "sprint", "placement", "bottom_left", "padding", "roomy", "surface", "flat", "icon_color", "#FF7447", "font", "google:Barlow Condensed", "title_font", "google:Barlow Condensed", "title_font_weight", "bold", "title_text_scale", 120, "body_font", "google:Manrope", "button_font", "google:Barlow Condensed", "button_font_weight", "bold", "button_text_scale", 110, "button_style", "solid", "button_shape", "square", "button_background", "#2F3035", "button_text_color", "#FAF7EB", "button_focus_background", "#FF7447", "button_focus_text_color", "#18191C", "chip_shape", "rectangle", "chip_font", "google:Barlow Condensed", "chip_font_weight", "bold", "chip_text_scale", 110, "chip_focus_background", "#FF7447", "chip_focus_text_color", "#18191C", "chip_focus_border_color", "#FAF7EB", "chip_tooltip_font", "google:Barlow Condensed", "chip_tooltip_corner", "small", "chip_tooltip_background", "#23252A", "chip_tooltip_text_color", "#FAF7EB", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#FF7447", "transition_in", "slide_left_fade", "transition_out", "slide_left"));
        builtin("cobalt", "Cobalt", classic, Json.fields(
                "background", "#163BBF", "opacity", 100, "corner", "large", "border", "thin", "border_color", "#3F5EC9", "shadow", "strong", "accent_style", "none", "title_color", "#F3F8FF", "text_color", "#E3EDFF", "label", "category", "motif", "cobalt", "placement", "top_right", "padding", "roomy", "surface", "flat", "icon_color", "#F6F6EC", "font", "google:Space Grotesk", "title_font", "google:Space Grotesk", "title_font_weight", "bold", "body_font", "google:Manrope", "button_font", "google:Space Grotesk", "button_font_weight", "bold", "button_style", "outline", "button_shape", "pill", "button_background", "#264BC9", "button_text_color", "#F3F8FF", "button_focus_background", "#F6F6EC", "button_focus_text_color", "#163BBF", "chip_shape", "pill", "chip_font", "google:Space Grotesk", "chip_focus_background", "#F6F6EC", "chip_focus_text_color", "#163BBF", "chip_focus_border_color", "#F6F6EC", "chip_tooltip_background", "#12309E", "chip_tooltip_text_color", "#F3F8FF", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#F6F6EC", "transition_in", "grow_fade", "transition_out", "fade"));
        builtin("halftone", "Halftone", classic, Json.fields(
                "background", "#FFE15F", "opacity", 100, "border", "medium", "border_color", "#222127", "shadow", "strong", "accent_style", "none", "title_color", "#222127", "text_color", "#222127", "label", "category", "motif", "halftone", "placement", "top_left", "padding", "roomy", "surface", "flat", "icon_color", "#222127", "font", "google:Barlow Condensed", "title_font", "google:Barlow Condensed", "title_font_weight", "bold", "title_text_scale", 120, "body_font", "google:Manrope", "button_font", "google:Barlow Condensed", "button_font_weight", "bold", "button_text_scale", 110, "button_style", "outline", "button_shape", "rounded", "button_background", "#FFE15F", "button_text_color", "#222127", "button_focus_background", "#222127", "button_focus_text_color", "#FFE15F", "chip_shape", "rounded", "chip_font", "google:Barlow Condensed", "chip_font_weight", "bold", "chip_text_scale", 110, "chip_focus_background", "#222127", "chip_focus_text_color", "#FFE15F", "chip_focus_border_color", "#222127", "chip_tooltip_font", "google:Barlow Condensed", "chip_tooltip_background", "#222127", "chip_tooltip_text_color", "#FFE15F", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#FFE15F", "transition_in", "slide_top_fade", "transition_out", "fade"));
        builtin("fringe", "Fringe", classic, Json.fields(
                "background", "#181829", "opacity", 100, "corner", "large", "border", "thin", "border_color", "#434353", "shadow", "strong", "accent_style", "none", "title_color", "#FFFAFF", "text_color", "#E4E0EE", "motif", "fringe", "placement", "bottom_right", "padding", "roomy", "surface", "flat", "icon_color", "#91F3FF", "font", "google:Space Grotesk", "title_font", "google:Space Grotesk", "title_font_weight", "bold", "body_font", "google:Manrope", "button_font", "google:Space Grotesk", "button_font_weight", "bold", "button_style", "solid", "button_shape", "rounded", "button_background", "#292945", "button_text_color", "#FFFAFF", "button_focus_background", "#91F3FF", "button_focus_text_color", "#181829", "chip_shape", "pill", "chip_font", "google:Space Grotesk", "chip_focus_background", "#FFFAFF", "chip_focus_text_color", "#181829", "chip_focus_border_color", "#91F3FF", "chip_tooltip_background", "#212138", "chip_tooltip_text_color", "#FFFAFF", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#91F3FF", "transition_in", "grow_fade", "transition_out", "fade"));
        builtin("satsuma", "Satsuma", classic, Json.fields(
                "background", "#FFF1DF", "opacity", 100, "corner", "large", "border_color", "#B43516", "shadow", "soft", "accent_style", "none", "title_color", "#351A12", "text_color", "#351A12", "motif", "satsuma", "placement", "top_right", "padding", "roomy", "surface", "flat", "icon_color", "#B43516", "font", "google:Manrope", "title_font", "google:Manrope", "title_font_weight", "extrabold", "body_font", "google:Manrope", "button_font", "google:Manrope", "button_font_weight", "bold", "button_style", "solid", "button_shape", "rounded", "button_background", "#F6DBBD", "button_text_color", "#351A12", "button_focus_background", "#B43516", "button_focus_text_color", "#FFF1DF", "chip_shape", "rounded", "chip_font", "google:Manrope", "chip_focus_background", "#B43516", "chip_focus_text_color", "#FFF1DF", "chip_focus_border_color", "#B43516", "chip_tooltip_background", "#FFF1DF", "chip_tooltip_text_color", "#351A12", "chip_tooltip_border", "thin", "chip_tooltip_border_color", "#B43516", "transition_in", "slide_top_fade", "transition_out", "fade"));
        builtin("monument", "Monument", classic, Json.fields(
                "background", "#121A26", "title_color", "#F0F4FC", "text_color", "#F0F4FC", "opacity", 100,
                "padding", "roomy", "corner", "none", "shadow", "soft", "accent_style", "none",
                "icon_color", "#FFD680", "button_background", "#121A26", "button_text_color", "#F0F4FC",
                "button_focus_background", "#FFD680", "button_focus_text_color", "#152039",
                "button_style", "outline", "chip_focus_background", "#FFD680", "chip_focus_text_color", "#152039",
                "chip_focus_border_color", "#F0F4FC", "chip_tooltip_background", "#121A26",
                "chip_tooltip_text_color", "#F0F4FC", "chip_tooltip_border_color", "#FFD680",
                "chip_tooltip_border", "thin", "title_font_weight", "bold", "body_font", "sans",
                "button_font_weight", "bold", "title_font", "serif", "button_shape", "square", "label", "category",
                "motif", "monument", "motif_color", "#FFD680", "motif_surface_color", "#28364B"));
        builtin("matcha", "Matcha", classic, Json.fields(
                "background", "#EEF5DF", "title_color", "#173622", "text_color", "#173622", "opacity", 100,
                "padding", "roomy", "corner", "large", "shadow", "soft", "accent_style", "none",
                "icon_color", "#285D42", "button_background", "#D7E6BC", "button_text_color", "#173622",
                "button_focus_background", "#285D42", "button_focus_text_color", "#F7FFEC",
                "button_style", "solid", "chip_focus_background", "#285D42", "chip_focus_text_color", "#F7FFEC",
                "chip_focus_border_color", "#173622", "chip_tooltip_background", "#EEF5DF",
                "chip_tooltip_text_color", "#173622", "chip_tooltip_border_color", "#285D42",
                "chip_tooltip_border", "thin", "title_font_weight", "bold", "body_font", "sans",
                "button_font_weight", "bold", "button_shape", "pill", "motif", "matcha", "motif_color", "#285D42",
                "motif_surface_color", "#D8E9C1"));
        builtin("signal-box", "Signal Box", classic, Json.fields(
                "background", "#161B20", "title_color", "#FFF6ED", "text_color", "#FFF6ED", "opacity", 100,
                "padding", "roomy", "corner", "small", "shadow", "soft", "accent_style", "none",
                "icon_color", "#FF9270", "button_background", "#161B20", "button_text_color", "#FFF6ED",
                "button_focus_background", "#FF9270", "button_focus_text_color", "#251109",
                "button_style", "keycap", "chip_focus_background", "#FF9270", "chip_focus_text_color", "#251109",
                "chip_focus_border_color", "#FFF6ED", "chip_tooltip_background", "#161B20",
                "chip_tooltip_text_color", "#FFF6ED", "chip_tooltip_border_color", "#FF9270",
                "chip_tooltip_border", "thin", "title_font_weight", "bold", "body_font", "sans",
                "button_font_weight", "bold", "title_font", "mono", "chip_font", "mono", "motif", "signal_box",
                "motif_color", "#FF9270", "motif_surface_color", "#303841"));
        builtin("postcard", "Postcard", classic, Json.fields(
                "background", "#FFF0DD", "title_color", "#492729", "text_color", "#492729", "opacity", 100,
                "padding", "roomy", "corner", "medium", "shadow", "soft", "accent_style", "none",
                "icon_color", "#A13425", "button_background", "#FFF0DD", "button_text_color", "#492729",
                "button_focus_background", "#A13425", "button_focus_text_color", "#FFFFFF",
                "button_style", "ticket", "chip_focus_background", "#A13425", "chip_focus_text_color", "#FFFFFF",
                "chip_focus_border_color", "#492729", "chip_tooltip_background", "#FFF0DD",
                "chip_tooltip_text_color", "#492729", "chip_tooltip_border_color", "#A13425",
                "chip_tooltip_border", "thin", "title_font_weight", "bold", "body_font", "sans",
                "button_font_weight", "bold", "title_font", "serif", "motif", "postcard", "motif_color", "#A13425",
                "motif_surface_color", "#F2D6B6"));
        builtin("deep-sea", "Deep Sea", classic, Json.fields(
                "background", "#071F31", "title_color", "#DBFAFC", "text_color", "#DBFAFC", "opacity", 100,
                "padding", "roomy", "corner", "large", "shadow", "soft", "accent_style", "none",
                "icon_color", "#71E3DD", "button_background", "#071F31", "button_text_color", "#DBFAFC",
                "button_focus_background", "#71E3DD", "button_focus_text_color", "#002639",
                "button_style", "outline", "chip_focus_background", "#71E3DD", "chip_focus_text_color", "#002639",
                "chip_focus_border_color", "#DBFAFC", "chip_tooltip_background", "#071F31",
                "chip_tooltip_text_color", "#DBFAFC", "chip_tooltip_border_color", "#71E3DD",
                "chip_tooltip_border", "thin", "title_font_weight", "bold", "body_font", "sans",
                "button_font_weight", "bold", "button_shape", "pill", "motif", "deep_sea",
                "motif_color", "#71E3DD", "motif_surface_color", "#10445B"));
        builtin("lilac-press", "Lilac Press", classic, Json.fields(
                "background", "#F2EDFF", "title_color", "#372652", "text_color", "#372652", "opacity", 100,
                "padding", "roomy", "corner", "none", "shadow", "soft", "accent_style", "none",
                "icon_color", "#5631A2", "button_background", "#F2EDFF", "button_text_color", "#372652",
                "button_focus_background", "#5631A2", "button_focus_text_color", "#FFFFFF",
                "button_style", "underline", "chip_focus_background", "#5631A2",
                "chip_focus_text_color", "#FFFFFF", "chip_focus_border_color", "#372652",
                "chip_tooltip_background", "#F2EDFF", "chip_tooltip_text_color", "#372652",
                "chip_tooltip_border_color", "#5631A2", "chip_tooltip_border", "thin", "title_font_weight", "bold",
                "body_font", "sans", "button_font_weight", "bold", "title_font", "serif", "button_shape", "square",
                "motif", "lilac_press", "motif_color", "#5631A2", "motif_surface_color", "#DCD0FA"));
        builtin("speedway", "Speedway", classic, Json.fields(
                "background", "#1B1926", "title_color", "#F8F5FF", "text_color", "#F8F5FF", "opacity", 100,
                "padding", "roomy", "corner", "small", "shadow", "soft", "accent_style", "none",
                "icon_color", "#BEF359", "button_background", "#1B1926", "button_text_color", "#F8F5FF",
                "button_focus_background", "#BEF359", "button_focus_text_color", "#202A0C", "button_style", "cut",
                "chip_focus_background", "#BEF359", "chip_focus_text_color", "#202A0C",
                "chip_focus_border_color", "#F8F5FF", "chip_tooltip_background", "#1B1926",
                "chip_tooltip_text_color", "#F8F5FF", "chip_tooltip_border_color", "#BEF359",
                "chip_tooltip_border", "thin", "title_font_weight", "bold", "body_font", "sans",
                "button_font_weight", "bold", "title_font", "condensed", "title_text_scale", 120,
                "label", "category", "button_shape", "square", "motif", "speedway", "motif_color", "#BEF359",
                "motif_surface_color", "#353146"));
        builtin("rosewater", "Rosewater", classic, Json.fields(
                "background", "#FFF0F1", "title_color", "#4B213C", "text_color", "#4B213C", "opacity", 100,
                "padding", "roomy", "corner", "large", "shadow", "soft", "accent_style", "none",
                "icon_color", "#932F58", "button_background", "#FFF0F1", "button_text_color", "#4B213C",
                "button_focus_background", "#932F58", "button_focus_text_color", "#FFFFFF",
                "button_style", "outline", "chip_focus_background", "#932F58", "chip_focus_text_color", "#FFFFFF",
                "chip_focus_border_color", "#4B213C", "chip_tooltip_background", "#FFF0F1",
                "chip_tooltip_text_color", "#4B213C", "chip_tooltip_border_color", "#932F58",
                "chip_tooltip_border", "thin", "title_font_weight", "bold", "body_font", "sans",
                "button_font_weight", "bold", "button_shape", "pill", "motif", "rosewater",
                "motif_color", "#932F58", "motif_surface_color", "#FBD5DC"));
        builtin("nocturne", "Nocturne", classic, Json.fields(
                "background", "#1E1733", "title_color", "#F5ECFF", "text_color", "#F5ECFF", "opacity", 100,
                "padding", "roomy", "corner", "medium", "shadow", "soft", "accent_style", "none",
                "icon_color", "#D7BCFF", "button_background", "#443365", "button_text_color", "#F5ECFF",
                "button_focus_background", "#D7BCFF", "button_focus_text_color", "#271638",
                "button_style", "raised", "chip_focus_background", "#D7BCFF", "chip_focus_text_color", "#271638",
                "chip_focus_border_color", "#F5ECFF", "chip_tooltip_background", "#1E1733",
                "chip_tooltip_text_color", "#F5ECFF", "chip_tooltip_border_color", "#D7BCFF",
                "chip_tooltip_border", "thin", "title_font_weight", "bold", "body_font", "sans",
                "button_font_weight", "bold", "title_font", "serif", "motif", "nocturne", "motif_color", "#D7BCFF",
                "motif_surface_color", "#403164"));
        builtin("ink-wash", "Ink Wash", classic, Json.fields(
                "background", "#EAF1F5", "title_color", "#182B38", "text_color", "#182B38", "opacity", 100,
                "padding", "roomy", "corner", "medium", "shadow", "soft", "accent_style", "none",
                "icon_color", "#164969", "button_background", "#CCDCE8", "button_text_color", "#182B38",
                "button_focus_background", "#164969", "button_focus_text_color", "#FFFFFF",
                "button_style", "solid", "chip_focus_background", "#164969", "chip_focus_text_color", "#FFFFFF",
                "chip_focus_border_color", "#182B38", "chip_tooltip_background", "#EAF1F5",
                "chip_tooltip_text_color", "#182B38", "chip_tooltip_border_color", "#164969",
                "chip_tooltip_border", "thin", "title_font_weight", "bold", "body_font", "sans",
                "button_font_weight", "bold", "title_font", "condensed", "title_text_scale", 115,
                "motif", "ink_wash", "motif_color", "#164969", "motif_surface_color", "#CCDFE8"));
        BUILTIN_IDS = Collections.unmodifiableList(new java.util.ArrayList<>(BUILTINS.keySet()));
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
