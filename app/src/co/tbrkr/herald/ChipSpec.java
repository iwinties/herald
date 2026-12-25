package co.tbrkr.herald;

import java.util.Map;
import java.util.function.Predicate;

final class ChipSpec {
    static final String POSITIONS = "top_left top top_right bottom_left bottom bottom_right";
    final String id, text, sublabel, icon, color, priority, look, position;
    /** Null follows display.chip_visibility; otherwise always, with_cards or on_demand for this chip. */
    final String visibility;
    final long expiresAt;
    final Long outsideUntil, countdownUntil;
    final String countdownFormat, state, kind, variant, indicator, iconAnimation, badge, tileSize, onColor;
    /** False keeps the resting fill on a quick_control tile that is on but not running, such as an idle thermostat. */
    final Boolean lit;
    /** "quick_controls" for a chip the integration manages as a Quick Control; it uses that budget, not the 12 status chips. */
    final String source;
    // Trusted storage metadata. Never accepted from the wire or returned in row().
    String quickOwner;
    final Integer order;
    final Map<String,Object> button, meter;
    /** A tile picture: key, fit (icon or background) and shape, always all three. Null shows the icon. */
    final Map<String,Object> picture;
    /** A tile graph: points, each 0..1000 or null for a gap. */
    final Map<String,Object> graph;
    final String occurrence;
    final Map<String,Object> style;
    private static final Style BASE_STYLE = Style.defaults("none", "#FFFFFF", 10, "queue", "medium", "normal");
    private static final java.util.Set<String> STYLE_KEYS = new java.util.HashSet<>(java.util.Arrays.asList(
            "icon_color", "text_color", "background", "opacity", "border", "border_color", "chip_shape",
            "transition_in", "transition_out", "font", "font_weight", "blur", "surface", "gradient_stops"));


    static {
        STYLE_KEYS.addAll(Style.CHIP_FOCUS_DEFAULTS.keySet());
        STYLE_KEYS.add("focus_ring");
        for (String key : Style.TYPOGRAPHY_DEFAULTS.keySet()) if (key.startsWith("chip_")) STYLE_KEYS.add(key);
        STYLE_KEYS.addAll(Style.CHIP_STYLE_DEFAULTS.keySet());
        STYLE_KEYS.addAll(SurfaceDetails.DEFAULTS.keySet());
        STYLE_KEYS.addAll(Style.MOTIF_DEFAULTS.keySet());
        STYLE_KEYS.remove("chip_gap");
    }

    private ChipSpec(String id, Map<String, Object> doc, long seconds, boolean stored, Predicate<String> knownLook) {
        this.id = id;
        button = doc.containsKey("button") ? parseButton(doc.get("button")) : null;
        if (doc.containsKey("occurrence") && (button == null || !CardSpec.key(doc.get("occurrence"))))
            throw CardSpec.bad("chip");
        occurrence = (String) doc.get("occurrence");
        outsideUntil = doc.containsKey("outside_until") ? unixSeconds(doc.get("outside_until")) : null;
        countdownUntil = doc.containsKey("countdown_until") ? unixSeconds(doc.get("countdown_until")) : null;
        Object t = doc.getOrDefault("text", "");
        Object c = doc.getOrDefault("color", "#FFFFFF");
        if (!(t instanceof String) || ((String) t).length() > 40 || !(c instanceof String)
                || !Style.validColor(c)) throw CardSpec.bad("chip");
        text = (String) t;
        color = (String) c;
        sublabel = doc.get("sublabel") == null ? null : singleLine(doc.get("sublabel"), 40);
        meter = doc.get("meter") == null ? null : parseMeter(doc.get("meter"));
        picture = doc.get("picture") == null ? null : parsePicture(doc.get("picture"));
        graph = doc.get("graph") == null ? null : parseGraph(doc.get("graph"));
        try {
            countdownFormat = doc.get("countdown_format") == null ? null
                    : Settings.choice(doc.get("countdown_format"), "", "auto mmss short");
            if (countdownFormat != null && countdownUntil == null) throw CardSpec.bad("chip");
            state = doc.get("state") == null ? null : Settings.choice(doc.get("state"), "", "on off");
            kind = doc.get("kind") == null ? null : Settings.choice(doc.get("kind"), "", "status control");
            variant = doc.get("variant") == null ? null : Settings.choice(doc.get("variant"), "", "chip tile compact square icon quick_control");
            source = doc.get("source") == null ? null : Settings.choice(doc.get("source"), "", "quick_controls");
            indicator = doc.get("indicator") == null ? null : Settings.choice(doc.get("indicator"), "", "none toggle action level lock");
            iconAnimation = doc.get("icon_animation") == null ? null : Settings.choice(doc.get("icon_animation"), "", "none spin pulse");
            badge = doc.get("badge") == null ? null : singleLine(doc.get("badge"), 16);
            tileSize = doc.get("tile_size") == null ? null : Settings.choice(doc.get("tile_size"), "", "auto compact medium tall");
            Object fill = doc.get("lit");
            if (fill != null && !(fill instanceof Boolean)) throw CardSpec.bad("chip");
            lit = (Boolean) fill;
            if (doc.get("on_color") != null) {
                Object oc = doc.get("on_color");
                if (!Style.validColor(oc)) throw CardSpec.bad("chip");
                onColor = (String) oc;
            } else {
                onColor = null;
            }
            order = doc.get("order") == null ? null : Settings.integer(doc.get("order"), "", 0, 999);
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
            if (text.isEmpty() && icon.equals("none") && countdownUntil == null) throw CardSpec.bad("chip");
            if (stored) {
                Object end = doc.get("expires_at");
                expiresAt = end == null ? 0 : ((Number) end).longValue();
            } else {
                int expires = Settings.integer(doc.getOrDefault("expires", 0), "", 0, 604800);
                expiresAt = expires == 0 ? 0 : seconds + expires;
            }
        } catch (Settings.Invalid invalid) { throw CardSpec.bad("chip"); }
    }

    private static String singleLine(Object raw, int maxCodePoints) {
        if (!(raw instanceof String)) throw CardSpec.bad("chip");
        String s = (String) raw;
        if (s.codePointCount(0, s.length()) > maxCodePoints
                || s.codePoints().allMatch(ch -> Character.isWhitespace(ch) || Character.isSpaceChar(ch))
                || s.codePoints().anyMatch(ch -> Character.isISOControl(ch) || ch == 0x2028 || ch == 0x2029))
            throw CardSpec.bad("chip");
        return s;
    }

    private static Map<String,Object> parseButton(Object raw) {
        Map<String,Object> fields = CardSpec.object(raw, "chip");
        if (!java.util.Arrays.asList("id", "label", "keep", "step", "step_hint", "alt", "alt_hint", "confirm", "confirm_label").containsAll(fields.keySet())
                || !CardSpec.key(fields.get("id")) || !(fields.get("label") instanceof String)
                || !(fields.getOrDefault("keep", false) instanceof Boolean)
                || !(fields.getOrDefault("step", false) instanceof Boolean)
                || !(fields.getOrDefault("alt", false) instanceof Boolean)
                || !(fields.getOrDefault("confirm", false) instanceof Boolean)) throw CardSpec.bad("chip");
        boolean step = Boolean.TRUE.equals(fields.get("step"));
        if (step && !Boolean.TRUE.equals(fields.get("keep"))) throw CardSpec.bad("chip");
        if (fields.containsKey("step_hint")) {
            if (!step) throw CardSpec.bad("chip");
            singleLine(fields.get("step_hint"), 24);
        }
        boolean alt = Boolean.TRUE.equals(fields.get("alt"));
        if (alt && !Boolean.TRUE.equals(fields.get("keep"))) throw CardSpec.bad("chip");
        if (fields.containsKey("alt_hint")) {
            if (!alt) throw CardSpec.bad("chip");
            singleLine(fields.get("alt_hint"), 24);
        }
        boolean confirm = Boolean.TRUE.equals(fields.get("confirm"));
        if (fields.containsKey("confirm_label")) {
            if (!confirm) throw CardSpec.bad("chip");
            singleLine(fields.get("confirm_label"), 40);
        }
        singleLine(fields.get("label"), 40);
        return java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(fields));
    }

    private static double finiteNumber(Object raw, double lo, double hi) {
        if (!(raw instanceof Number)) throw CardSpec.bad("chip");
        double v = ((Number) raw).doubleValue();
        if (!Double.isFinite(v) || v < lo || v > hi) throw CardSpec.bad("chip");
        return v;
    }

    private static Map<String,Object> parseMeter(Object raw) {
        Map<String,Object> fields = CardSpec.object(raw, "chip");
        if (!java.util.Arrays.asList("value", "min", "max", "step", "unit", "color", "style").containsAll(fields.keySet())
                || !fields.containsKey("value")) throw CardSpec.bad("chip");
        double value = finiteNumber(fields.get("value"), -1000d, 10000d);
        double min = fields.containsKey("min") ? finiteNumber(fields.get("min"), -1000d, 10000d) : 0d;
        double max = fields.containsKey("max") ? finiteNumber(fields.get("max"), -1000d, 10000d) : 100d;
        if (max <= min) throw CardSpec.bad("chip");
        double step = fields.containsKey("step") ? finiteNumber(fields.get("step"), 0.01d, max - min)
                : Math.min(max - min, Math.max(1d, (max - min) / 10d));
        String unit = "";
        if (fields.containsKey("unit") && fields.get("unit") != null) {
            if (!(fields.get("unit") instanceof String)) throw CardSpec.bad("chip");
            String u = (String) fields.get("unit");
            if (u.codePointCount(0, u.length()) > 8
                    || u.codePoints().anyMatch(ch -> Character.isISOControl(ch) || ch == 0x2028 || ch == 0x2029))
                throw CardSpec.bad("chip");
            unit = u;
        }
        String color = null;
        if (fields.containsKey("color") && fields.get("color") != null) {
            if (!Style.validColor(fields.get("color")))
                throw CardSpec.bad("chip");
            color = (String) fields.get("color");
        }
        String style = "bar";
        if (fields.containsKey("style") && fields.get("style") != null) {
            try { style = Settings.choice(fields.get("style"), "", "bar ticks segmented"); }
            catch (Settings.Invalid invalid) { throw CardSpec.bad("chip"); }
        }
        Map<String,Object> out = new java.util.LinkedHashMap<>();
        out.put("value", value);
        out.put("min", min);
        out.put("max", max);
        out.put("step", step);
        if (!unit.isEmpty()) out.put("unit", unit);
        if (color != null) out.put("color", color);
        if (!"bar".equals(style)) out.put("style", style);
        return java.util.Collections.unmodifiableMap(out);
    }

    /** Shape only: a missing image must not reject a saved panel, so the tile falls back when it draws. */
    private static Map<String,Object> parsePicture(Object raw) {
        Map<String,Object> fields = CardSpec.object(raw, "chip");
        if (!java.util.Arrays.asList("key", "fit", "shape").containsAll(fields.keySet())
                || !CardSpec.key(fields.get("key"))) throw CardSpec.bad("chip");
        try {
            return java.util.Collections.unmodifiableMap(Json.fields("key", fields.get("key"),
                    "fit", Settings.choice(fields.getOrDefault("fit", "icon"), "", "icon background"),
                    "shape", Settings.choice(fields.getOrDefault("shape", "circle"), "", "circle rounded square")));
        } catch (Settings.Invalid invalid) { throw CardSpec.bad("chip"); }
    }

    private static Map<String,Object> parseGraph(Object raw) {
        Map<String,Object> fields = CardSpec.object(raw, "chip");
        if (fields.size() != 1 || !(fields.get("points") instanceof java.util.List)) throw CardSpec.bad("chip");
        java.util.List<?> points = (java.util.List<?>) fields.get("points");
        if (points.size() < 2 || points.size() > 48) throw CardSpec.bad("chip");
        java.util.List<Object> out = new java.util.ArrayList<>(points.size());
        int known = 0;
        try {
            for (Object point : points) {
                out.add(point == null ? null : (Object) Settings.integer(point, "", 0, 1000));
                if (point != null) known++;
            }
        } catch (Settings.Invalid invalid) { throw CardSpec.bad("chip"); }
        if (known < 2) throw CardSpec.bad("chip");
        return java.util.Collections.unmodifiableMap(Json.fields("points", java.util.Collections.unmodifiableList(out)));
    }

    static float meterFraction(Map<?,?> meter, double value) {
        if (meter == null) return 0f;
        double min = meter.get("min") instanceof Number ? ((Number) meter.get("min")).doubleValue() : 0d;
        double max = meter.get("max") instanceof Number ? ((Number) meter.get("max")).doubleValue() : 100d;
        if (max <= min) return 0f;
        return (float) Math.max(0d, Math.min(1d, (value - min) / (max - min)));
    }

    static double stepMeterValue(Map<?,?> meter, double current, boolean up) {
        double min = meter.get("min") instanceof Number ? ((Number) meter.get("min")).doubleValue() : 0d;
        double max = meter.get("max") instanceof Number ? ((Number) meter.get("max")).doubleValue() : 100d;
        double step = meter.get("step") instanceof Number ? ((Number) meter.get("step")).doubleValue() : 10d;
        double next = current + (up ? step : -step);
        double scale = Math.rint(step) == step ? 1d : (Math.abs(step * 10d - Math.rint(step * 10d)) < 1e-6 ? 10d : 100d);
        next = Math.rint(next * scale) / scale;
        return Math.max(min, Math.min(max, next));
    }

    static String formatMeterValue(double value, String unit) {
        String num;
        if (Math.abs(value - Math.rint(value)) < 0.001d) num = String.valueOf((long) Math.rint(value));
        else if (Math.abs(value * 10d - Math.rint(value * 10d)) < 0.001d)
            num = String.format(java.util.Locale.ROOT, "%.1f", value);
        else num = String.format(java.util.Locale.ROOT, "%.2f", value);
        if (unit == null || unit.isEmpty()) return num;
        if (unit.startsWith("%") || unit.startsWith("°")) return num + unit;
        return num + " " + unit;
    }

    /** The state a tile is filled for. Its text, slider and button follow the real state. */
    static String fillState(Map<String, Object> row, String state) {
        return "on".equals(state) && "quick_control".equals(row.get("variant")) && Boolean.FALSE.equals(row.get("lit"))
                ? "off" : state;
    }

    /** The value beside a tile's slider. An off tile reads "Off", except a closed cover, which keeps its position. */
    static String levelText(String state, String sublabel, double value, String unit) {
        boolean closed = sublabel != null && sublabel.startsWith("Closed");
        return "off".equals(state) && !closed ? "Off" : formatMeterValue(value, unit);
    }

    /** Whether the value of the slider says more than the state line, such as "Open" of a blind at 60%. */
    static boolean addsLevel(String state, String sublabel, String level) {
        return !"off".equals(state) && sublabel != null && !sublabel.isEmpty() && level != null && !level.isEmpty()
                && !sublabel.contains(level);
    }

    /**
     * What a square or control tile says about its state: the line under its name, and the slider's value where that
     * stands apart in the corner (null when it does not). In the line both read "Open · 60%".
     */
    static String[] stateText(String state, String sublabel, String level, boolean corner) {
        if (sublabel == null || sublabel.isEmpty()) return new String[]{level, null};
        if (!addsLevel(state, sublabel, level)) return new String[]{sublabel, null};
        return corner ? new String[]{sublabel, level} : new String[]{sublabel + " · " + level, null};
    }

    /** Whether a tile's state line only says on, off or the slider's value, which the TV can predict after a press. */
    static boolean plainState(String sublabel, String level) {
        return sublabel == null || sublabel.isEmpty() || "On".equalsIgnoreCase(sublabel) || "Off".equalsIgnoreCase(sublabel)
                || "Running".equalsIgnoreCase(sublabel) || level != null && !level.isEmpty() && sublabel.contains(level);
    }

    /** The number of steps a slider bar shows, up to 13. More than 12 have no marks. */
    static int meterSteps(Map<?, ?> meter) {
        double min = meter.get("min") instanceof Number ? ((Number) meter.get("min")).doubleValue() : 0d;
        double max = meter.get("max") instanceof Number ? ((Number) meter.get("max")).doubleValue() : 100d;
        double step = meter.get("step") instanceof Number ? ((Number) meter.get("step")).doubleValue() : 10d;
        return step > 0d ? (int) Math.round(Math.min(13d, Math.max(0d, max - min) / step)) : 10;
    }

    /**
     * Strip a redundant trailing " · <value>" (matching with or without "%") from a chip label
     * when the same value is already shown in a motif chip's dedicated value lane.
     */
    static String stripRedundantValueSuffix(String label, String value) {
        if (label == null) return "";
        if (value == null) return label;
        String v = value.trim();
        if (v.isEmpty()) return label;
        String sep = " · ";
        int idx = label.lastIndexOf(sep);
        if (idx <= 0) return label;
        String tail = label.substring(idx + sep.length()).trim();
        if (tail.isEmpty()) return label;
        if (tail.equalsIgnoreCase(v)) return label.substring(0, idx).trim();
        String vNoPct = v.endsWith("%") ? v.substring(0, v.length() - 1).trim() : v;
        String tNoPct = tail.endsWith("%") ? tail.substring(0, tail.length() - 1).trim() : tail;
        if (!vNoPct.isEmpty() && tNoPct.equalsIgnoreCase(vNoPct)) {
            return label.substring(0, idx).trim();
        }
        return label;
    }

    private static long unixSeconds(Object value) {
        if (!(value instanceof Number)) throw CardSpec.bad("chip");
        double seconds = ((Number)value).doubleValue();
        if (seconds != Math.rint(seconds) || seconds < 0 || seconds > 253402300799L)
            throw CardSpec.bad("chip");
        return (long)seconds;
    }

    static ChipSpec parse(String id, Map<String, Object> doc, long seconds, boolean stored, Predicate<String> knownLook) {
        if (!CardSpec.key(id)) throw CardSpec.bad("chip");
        return new ChipSpec(id, doc, seconds, stored, knownLook);
    }

    static String formatCountdown(long remainingSeconds, String format) {
        long rem = Math.max(0L, remainingSeconds);
        long h = rem / 3600L, m = (rem % 3600L) / 60L, s = rem % 60L;
        if ("short".equals(format)) {
            if (h >= 24L) return (h / 24L) + "d " + (h % 24L) + "h";
            if (h > 0L) return m > 0L ? h + "h " + m + "m" : h + "h";
            if (m > 0L) return m + "m";
            return s + "s";
        }
        if ("mmss".equals(format)) {
            return h > 0L ? String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s)
                    : String.format(java.util.Locale.ROOT, "%d:%02d", m, s);
        }
        // "auto" (default): crisp tabular clock countdown; switches to d/h beyond 24h.
        if (h >= 24L) return (h / 24L) + "d " + (h % 24L) + "h";
        if (h > 0L) return String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s);
        return String.format(java.util.Locale.ROOT, "%d:%02d", m, s);
    }

    static String displayText(String text, Long countdownUntil, String countdownFormat, long nowEpochSec) {
        if (countdownUntil == null) return text == null ? "" : text;
        String formatted = formatCountdown(countdownUntil - nowEpochSec, countdownFormat);
        if (text == null || text.isEmpty()) return formatted;
        if (text.contains("{remaining}")) return text.replace("{remaining}", formatted);
        return text + " · " + formatted;
    }

    Map<String, Object> row() {
        Map<String,Object> row = Json.fields("id", id, "text", text, "icon", icon, "color", color, "priority", priority,
                "look", look, "position", position, "expires_at", expiresAt == 0 ? null : expiresAt);
        if (sublabel != null) row.put("sublabel", sublabel);
        if (outsideUntil != null) row.put("outside_until", outsideUntil);
        if (countdownUntil != null) row.put("countdown_until", countdownUntil);
        if (countdownFormat != null) row.put("countdown_format", countdownFormat);
        if (state != null) row.put("state", state);
        if (kind != null) row.put("kind", kind);
        if (variant != null) row.put("variant", variant);
        if (source != null) row.put("source", source);
        if (indicator != null) row.put("indicator", indicator);
        if (iconAnimation != null) row.put("icon_animation", iconAnimation);
        if (badge != null) row.put("badge", badge);
        if (tileSize != null) row.put("tile_size", tileSize);
        if (onColor != null) row.put("on_color", onColor);
        if (lit != null) row.put("lit", lit);
        if (order != null) row.put("order", order);
        if (meter != null) row.put("meter", meter);
        if (picture != null) row.put("picture", picture);
        if (graph != null) row.put("graph", graph);
        if (button != null) row.put("button", button);
        if (occurrence != null) row.put("occurrence", occurrence);
        if (!style.isEmpty()) row.put("style", style);
        if (visibility != null) row.put("visibility", visibility);
        return row;
    }
}
