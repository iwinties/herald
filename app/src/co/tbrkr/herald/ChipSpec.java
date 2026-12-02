package co.tbrkr.herald;

import java.util.Map;
import java.util.function.Predicate;

final class ChipSpec {
    static final String POSITIONS = "top_left top top_right bottom_left bottom bottom_right";
    final String id, text, icon, color, priority, look, position;
    /** Null follows display.chip_visibility; otherwise always, with_cards or on_demand for this chip. */
    final String visibility;
    final long expiresAt;
    final Map<String,Object> style;
    private static final Style BASE_STYLE = Style.defaults("none", "#FFFFFF", 10, "queue", "medium", "normal");
    private static final java.util.Set<String> STYLE_KEYS = new java.util.HashSet<>(java.util.Arrays.asList(
            "icon_color", "text_color", "background", "opacity", "border", "border_color", "chip_shape",
            "transition_in", "transition_out", "font", "font_weight"));


    private ChipSpec(String id, Map<String, Object> doc, long seconds, boolean stored, Predicate<String> knownLook) {
        this.id = id;
        Object t = doc.getOrDefault("text", "");
        Object c = doc.getOrDefault("color", "#FFFFFF");
        if (!(t instanceof String) || ((String) t).length() > 40 || !(c instanceof String)
                || !((String) c).matches("#[0-9a-fA-F]{6}")) throw CardSpec.bad("chip");
        text = (String) t;
        color = (String) c;
        try {
            Map<String,Object> overrides = CardSpec.object(doc.getOrDefault("style", Json.fields()), "chip");
            if (!STYLE_KEYS.containsAll(overrides.keySet())) throw CardSpec.bad("chip");
            style = java.util.Collections.unmodifiableMap(BASE_STYLE.sparse(overrides, "chip"));
            icon = Style.icon(doc.getOrDefault("icon", "none"), "");
            position = doc.get("position") == null ? null : Settings.choice(doc.get("position"), "", POSITIONS);
            visibility = doc.get("visibility") == null ? null
                    : Settings.choice(doc.get("visibility"), "", "always with_cards on_demand");
            Object requested = doc.get("look");
            if (requested != null && !(requested instanceof String)) throw CardSpec.bad("chip");
            look = (String) requested;
            if (!stored && look != null && !knownLook.test(look)) throw CardSpec.bad("look");
            priority = Settings.choice(doc.getOrDefault("priority", "normal"), "", "normal high");
            if (text.isEmpty() && icon.equals("none")) throw CardSpec.bad("chip");
            if (stored) {
                Object end = doc.get("expires_at");
                expiresAt = end == null ? 0 : ((Number) end).longValue();
            } else {
                int expires = Settings.integer(doc.getOrDefault("expires", 0), "", 0, 604800);
                expiresAt = expires == 0 ? 0 : seconds + expires;
            }
        } catch (Settings.Invalid invalid) { throw CardSpec.bad("chip"); }
    }

    static ChipSpec parse(String id, Map<String, Object> doc, long seconds, boolean stored, Predicate<String> knownLook) {
        if (!CardSpec.key(id)) throw CardSpec.bad("chip");
        return new ChipSpec(id, doc, seconds, stored, knownLook);
    }

    Map<String, Object> row() {
        Map<String,Object> row = Json.fields("id", id, "text", text, "icon", icon, "color", color, "priority", priority,
                "look", look, "position", position, "expires_at", expiresAt == 0 ? null : expiresAt);
        if (!style.isEmpty()) row.put("style", style);
        if (visibility != null) row.put("visibility", visibility);
        return row;
    }
}
