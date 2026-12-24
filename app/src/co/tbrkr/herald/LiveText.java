package co.tbrkr.herald;

import java.util.Map;

/**
 * {clock} and {remaining} in a card's title and message (PLAN-20261223-pipup-ideas). Samsung, LG and Home Assistant
 * follow the same cases, tests/fixtures/live_text_r1.json.
 */
final class LiveText {
    static final String CLOCK = "{clock}", REMAINING = "{remaining}";
    private static final long MAX_UNTIL = 4102444800L;

    private LiveText() { }

    static boolean enabled(Map<String, Object> doc) {
        Object value = doc.getOrDefault("live_text", false);
        if (!(value instanceof Boolean)) throw CardSpec.bad("live_text");
        return (Boolean) value;
    }

    /** Unix seconds the countdown runs to, or null to count to the card's own end. */
    static Long until(Map<String, Object> doc, boolean live) {
        if (!doc.containsKey("countdown_until")) return null;
        Object value = doc.get("countdown_until");
        if (!live || !(value instanceof Number)) throw CardSpec.bad("countdown_until");
        long seconds = ((Number) value).longValue();
        if (((Number) value).doubleValue() != seconds || seconds < 0 || seconds > MAX_UNTIL) throw CardSpec.bad("countdown_until");
        return seconds;
    }

    static boolean uses(String text) { return text.contains(CLOCK) || text.contains(REMAINING); }

    /** When the countdown ends in ms, or null for a card that stays open without its own end. */
    static Long end(Long until, Long closes) { return until != null ? (Long) (until * 1000L) : closes; }

    /** Whole seconds left, rounded up. */
    static Long seconds(long now, Long end) { return end == null ? null : (Long) Math.max(0L, (end - now + 999L) / 1000L); }

    /** Ms until the text changes. */
    static long next(long now, Long end, boolean countdown) {
        if (!countdown) return 60000L - Math.floorMod(now, 60000L);
        return end == null || end <= now ? 1000L : (end - now - 1L) % 1000L + 1L;
    }

    static String remaining(Long seconds) { return seconds == null ? "" : ChipSpec.formatCountdown(seconds, "auto"); }

    static String render(String text, String clock, String remaining) {
        return text.replace(CLOCK, clock).replace(REMAINING, remaining);
    }

    /** The most room this clock text ever needs. 9:59 becomes 10:00. */
    static String wideClock(String clock, String digit) {
        return (clock.matches("(?s)[0-9][^0-9].*") ? digit : "") + clock.replaceAll("[0-9]", digit);
    }

    /** The most room this countdown needs from now on. Below a day it counts in hours, minutes and seconds. */
    static String wideRemaining(Long seconds, String digit) {
        String wide = remaining(seconds).replaceAll("[0-9]", digit);
        return seconds != null && seconds >= 86400L && wide.length() < 8
                ? digit + digit + ":" + digit + digit + ":" + digit + digit : wide;
    }

    /** Spoken text leaves the tokens out. */
    static String spoken(String text) {
        return uses(text) ? render(text, "", "").replaceAll(" {2,}", " ").trim() : text;
    }

    /**
     * The template with the line breaks that the widest text got, so later texts never move to another line.
     * ends holds where each line but the last ends in the widest text.
     */
    static String broken(String text, String wideClock, String wideRemaining, int[] ends) {
        StringBuilder out = new StringBuilder();
        int width = 0, line = 0;
        for (int i = 0; i < text.length();) {
            String token = text.startsWith(CLOCK, i) ? CLOCK : text.startsWith(REMAINING, i) ? REMAINING : text.substring(i, i + 1);
            width += token.equals(CLOCK) ? wideClock.length() : token.equals(REMAINING) ? wideRemaining.length() : 1;
            out.append(token);
            i += token.length();
            boolean cut = false;
            while (line < ends.length && ends[line] <= width) { line++; cut = true; }
            if (!cut || i >= text.length() || out.charAt(out.length() - 1) == '\n') continue;
            while (out.length() > 0 && out.charAt(out.length() - 1) == ' ') out.setLength(out.length() - 1);
            out.append('\n');
        }
        return out.toString();
    }
}
