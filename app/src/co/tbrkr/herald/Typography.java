package co.tbrkr.herald;

import java.util.Map;
import java.util.regex.Matcher;

/** Resolve one role after all style layers have merged. Keep layout and icon sizes independent. */
final class Typography {
    static final int MIN = 85, MAX = 125, STEP = 5;
    final String font;
    final int weight, percent;
    final boolean custom, fixedWeight;

    static Object validate(String key, Object value, String field) {
        if (key.endsWith("_text_scale")) {
            int percent = Settings.integer(value, field, MIN, MAX);
            if (percent % STEP != 0) throw new Settings.Invalid(field);
            return percent;
        }
        if ("inherit".equals(value)) return value;
        return key.endsWith("_font") ? FontNames.validate(value, field) : FontNames.weight(value, field);
    }

    private static final float[] TITLE = {.024f, .030f, .038f, .046f};
    private static final float[] BODY = {.018f, .022f, .028f, .034f};

    static float baseSize(Map<String, Object> style, String role, int height) {
        if ("chip".equals(role)) return chipSize(style, height, false);
        int index = java.util.Arrays.asList("small", "medium", "large", "xlarge").indexOf(style.get("text_size"));
        return height * ("title".equals(role) ? TITLE : BODY)[index < 0 ? 1 : index];
    }

    static int chipSize(Map<String, Object> style, int height, boolean compact) {
        Object size = style.get("chip_size");
        float fraction = "small".equals(size) ? .017f : "large".equals(size) ? .028f : .022f;
        return Math.max(1, Math.round(height * (compact ? fraction * .86f : fraction)));
    }

    /** Keep the action glyph at the shared size even when its label grows or shrinks. */
    static float buttonGlyphScale(Map<String, Object> style, boolean labeled) {
        int scale = labeled ? ((Number) style.getOrDefault("button_text_scale", 100)).intValue() : 100;
        return 1.25f * 100 / scale;
    }

    /** Unstyled supporting text, including category labels and status hints. */
    Typography(Map<String, Object> style, boolean bold) {
        font = (String) style.getOrDefault("font", "sans");
        weight = Math.max(bold ? 700 : 0, FontNames.weightValue(style.get("font_weight")));
        percent = 100;
        custom = fixedWeight = false;
    }

    Typography(Map<String, Object> style, String role, boolean bold) {
        String family = (String) style.getOrDefault(role + "_font", "inherit");
        String word = (String) style.getOrDefault(role + "_font_weight", "inherit");
        percent = ((Number) style.getOrDefault(role + "_text_scale", 100)).intValue();
        boolean inheritFont = "inherit".equals(family);
        boolean explicitWeight = !"inherit".equals(word);
        custom = !inheritFont || explicitWeight || percent != 100;
        if (inheritFont) family = (String) style.getOrDefault("font", "sans");
        Matcher google = FontNames.GOOGLE.matcher(family);
        boolean pinned = google.matches() && google.group(2) != null;
        fixedWeight = explicitWeight || pinned;
        if (explicitWeight) {
            // A role can also change the weight of a pinned family or a thin sans alias.
            if (pinned) family = "google:" + google.group(1);
            if ("light".equals(family) || "thin".equals(family)) family = "sans";
            weight = FontNames.weightValue(word);
        } else {
            int global = FontNames.weightValue(style.get("font_weight"));
            weight = bold ? Math.max(700, global) : global;
        }
        font = family;
    }

    /** Only a custom role using the TV's download pipeline can outlive its fallback. */
    boolean watchFont() {
        return custom && font.startsWith("google:");
    }

    /** At most two visible characters when an icon tile has only text. */
    static String initials(String text) {
        java.text.BreakIterator characters = java.text.BreakIterator.getCharacterInstance();
        characters.setText(text);
        int end = characters.next(2);
        return end == java.text.BreakIterator.DONE ? text : text.substring(0, end);
    }

    float size(float base) {
        return percent == 100 ? base : base * percent / 100f;
    }
}
