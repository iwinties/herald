package co.tbrkr.herald;

import java.util.Map;

/**
 * Exact card width and button borders (PLAN-20261223-pipup-ideas). Samsung, LG and Home Assistant follow
 * the same cases, tests/fixtures/look_fields_r1.json.
 */
final class LookFields {
    static final String BORDERS = "none thin medium thick";
    /** Card widths in px count on a screen this wide, so a value looks the same on every TV. */
    private static final int REFERENCE = 1920, MIN_PX = 384;

    private LookFields() { }

    /** auto, 20-100 percent of the screen or 384px-1920px. */
    static Object width(Object value, String field) {
        if ("auto".equals(value)) return value;
        if (!(value instanceof String)) return Settings.integer(value, field, 20, 100);
        String text = (String) value;
        if (!text.matches("[1-9][0-9]{2,3}px")) throw new Settings.Invalid(field);
        int valuePx = px(text);
        if (valuePx < MIN_PX || valuePx > REFERENCE) throw new Settings.Invalid(field);
        return text;
    }

    private static int px(String text) { return Integer.parseInt(text.substring(0, text.length() - 2)); }

    /** The card's width on this screen, or 0 where its size applies. */
    static int cardWidth(Object width, String layout, boolean fullscreen, int screenWidth) {
        if (width == null || "auto".equals(width) || fullscreen || !("card".equals(layout) || "text".equals(layout))) return 0;
        return width instanceof String ? (screenWidth * px((String) width) + REFERENCE / 2) / REFERENCE
                : (screenWidth * (int) width + 50) / 100;
    }

    /** Night, gaming and cinema: three quarters of the width, never under a fifth of the screen. */
    static Object smaller(Object width) {
        if (width == null || "auto".equals(width)) return "auto";
        int px = width instanceof String ? px((String) width) : (REFERENCE * (int) width + 50) / 100;
        return Math.max(MIN_PX, (3 * px + 2) / 4) + "px";
    }

    /** Line thickness inside a button: 0, 2, 4 or 6 px at 1080p. */
    static int line(String border, int screenHeight) {
        int at1080 = "thin".equals(border) ? 2 : "medium".equals(border) ? 4 : "thick".equals(border) ? 6 : 0;
        return at1080 == 0 ? 0 : Math.max(1, (screenHeight * at1080 + 540) / 1080);
    }

    /**
     * One colour is enough: a border colour in the request draws a thin border when neither the request nor the
     * Look sets a width. Only for a request. Sidecar and Satsuma keep a border colour without a border.
     */
    static Style implied(Style style, Map<String, Object> request) {
        Map<String, Object> patch = Json.fields();
        if (request.containsKey("border_color") && !request.containsKey("border")
                && "none".equals(style.fields.get("border"))) patch.put("border", "thin");
        if (!"auto".equals(request.getOrDefault("button_border_color", "auto")) && !request.containsKey("button_border")
                && "none".equals(style.fields.get("button_border"))) patch.put("button_border", "thin");
        return patch.isEmpty() ? style : style.merge(patch, "style");
    }

    /** none, thin, medium or thick for one button. Its own border colour is enough too. */
    static String buttonBorder(Map<String, Object> style, Map<String, Object> request, Map<String, Object> own) {
        String border = (String) style.getOrDefault("button_border", "none");
        return "none".equals(border) && own.containsKey("border_color") && !request.containsKey("button_border") ? "thin" : border;
    }

    /** ARGB of a button's border at rest. Auto is its text colour at 60 percent. */
    static int borderColor(Map<String, Object> style, Map<String, Object> own) {
        Object color = own.getOrDefault("border_color", style.getOrDefault("button_border_color", "auto"));
        if (!"auto".equals(color)) return argb((String) color);
        int text = argb((String) own.getOrDefault("text_color", style.get("button_text_color")));
        return Style.scaleAlpha((text & 0xffffff) | 0x99000000, text >>> 24);
    }

    /** ARGB of the selected button's ring, or null for the usual ring. */
    static Integer focusColor(Map<String, Object> style, Map<String, Object> own) {
        Object color = own.getOrDefault("focus_border_color", style.getOrDefault("button_focus_border_color", "auto"));
        return "auto".equals(color) ? null : (Integer) argb((String) color);
    }

    private static int argb(String hex) {
        long value = Long.parseLong(hex.substring(1), 16);
        return (int) (hex.length() == 7 ? value | 0xff000000L : value);
    }
}
