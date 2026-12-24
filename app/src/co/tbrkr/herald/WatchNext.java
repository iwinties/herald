package co.tbrkr.herald;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What an app says it is playing, from its row in Android TV's Watch Next list. It fills gaps for the app in front.
 * Whether that app is playing at this moment never comes from here. TvState reads the rows; this class has no Android.
 */
final class WatchNext {
    static final int MAX_ROWS = 200;
    static final long EVERY_MS = 30_000L, MAX_AGE_MS = 24 * 3_600_000L;
    /** Column names of android.media.tv.TvContract.WatchNextPrograms. */
    static final String PACKAGE = "package_name", ENGAGED = "last_engagement_time_utc_millis";
    static final List<String> COLUMNS = List.of(PACKAGE, ENGAGED, "type", "title", "episode_title",
            "season_display_number", "episode_display_number", "duration_millis", "last_playback_position_millis", "poster_art_uri");
    private static final long EPISODE = 3;

    private WatchNext() { }

    /** The newest row of this app from the last 24 hours, or null. A TV may leave out any column. */
    static Map<String, Object> pick(List<Map<String, Object>> rows, String app, long now) {
        Map<String, Object> newest = null;
        long engaged = 0;
        for (Map<String, Object> row : rows) {
            Long at = number(row.get(ENGAGED));
            if (app == null || !app.equals(row.get(PACKAGE)) || at == null || Math.abs(now - at) > MAX_AGE_MS
                    || newest != null && at <= engaged) continue;
            newest = row;
            engaged = at;
        }
        if (newest == null) return null;
        String title = text(newest.get("title")), episode = text(newest.get("episode_title"));
        Long type = number(newest.get("type"));
        Integer season = part(newest.get("season_display_number")), part = part(newest.get("episode_display_number"));
        boolean series = type != null && type == EPISODE || episode != null || part != null;
        Map<String, Object> out = Json.fields("package", app);
        put(out, "title", series && episode != null ? episode : title);
        if (series) {
            put(out, "series", title);
            put(out, "season", season);
            put(out, "episode", part);
        }
        Long duration = number(newest.get("duration_millis")), position = number(newest.get("last_playback_position_millis"));
        if (duration != null && duration > 0) out.put("duration_ms", duration);
        if (position != null && position >= 0) out.put("position_ms", position);
        String art = newest.get("poster_art_uri") instanceof String ? ((String) newest.get("poster_art_uri")).trim() : "";
        if (art.toLowerCase(Locale.ROOT).startsWith("https://") && TvControl.validUri(art)) out.put("artwork_url", art);
        return out.containsKey("title") ? out : null;
    }

    private static void put(Map<String, Object> out, String key, Object value) { if (value != null) out.put(key, value); }

    private static String text(Object value) {
        return value instanceof String ? TvControl.sanitizeSingleLine((String) value, TvControl.MAX_META_LEN) : null;
    }

    /** Android returns every column as text. */
    private static Long number(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        try { return value instanceof String ? (Long) Long.parseLong(((String) value).trim()) : null; }
        catch (NumberFormatException other) { return null; }
    }

    /** A season or episode from 1 to 9999. Some apps write a name there. */
    private static Integer part(Object value) {
        Long number = number(value);
        return number == null || number < 1 || number > 9999 ? null : (Integer) number.intValue();
    }
}
