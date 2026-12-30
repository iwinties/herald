package co.tbrkr.herald;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** One private, bounded record per installation. No alert data and no reporting. */
final class ShowcasePolicy {
    static final boolean ENABLED = true; // Local build switch. Contextual previews remain available.
    static final long DAY = 86400L;
    private static final long MIN = 1704067200L, MAX = 4102444800L;
    private final FreePolicy.Store store;
    private final ZoneId zone;
    private final boolean enabled;
    private long first, last;
    private String day = "", month = "";
    private int days, next;
    private boolean disabled, failed;

    static ShowcasePolicy open(File directory) {
        return new ShowcasePolicy(FreePolicy.disk(directory, "showcase-v1.json", 512), null, ENABLED);
    }

    ShowcasePolicy(FreePolicy.Store store, ZoneId zone, boolean enabled) {
        this.store = store;
        this.zone = zone;
        this.enabled = enabled;
        try {
            String raw = store.read();
            if (raw == null) return;
            Map<String,Object> s = Json.parse(raw);
            first = ((Number)s.get("first_use_s")).longValue();
            last = ((Number)s.get("last_prompt_s")).longValue();
            day = (String)s.get("last_day");
            month = (String)s.get("last_month");
            days = ((Number)s.get("days")).intValue();
            next = ((Number)s.get("demo_index")).intValue();
            disabled = (boolean)s.get("dismiss_forever");
            // Accept only a complete record written by this version. Never reset corrupt cooldowns.
            if (!encode().equals(raw) || days < 0 || days > 3 || next < 0 || next > 2
                    || (days == 0 ? first != 0 || !day.isEmpty() : !valid(first) || !LocalDate.parse(day).toString().equals(day))
                    || (last == 0 ? !month.isEmpty() : days != 3 || !valid(last) || last < first + 7 * DAY
                    || !YearMonth.parse(month).toString().equals(month))) failed = true;
        } catch (IOException | RuntimeException invalid) { failed = true; }
    }

    private String encode() {
        return Json.stringify(Json.fields("first_use_s", first, "last_day", day, "days", days,
                "last_prompt_s", last, "last_month", month, "dismiss_forever", disabled, "demo_index", next));
    }

    private boolean save() {
        if (failed) return false;
        try {
            String value = encode();
            store.commit(value);
            if (value.equals(store.read())) return true;
        } catch (IOException | RuntimeException unavailable) { /* Never retry a prompt in memory. */ }
        failed = true;
        return false;
    }

    private static boolean valid(long now) { return now >= MIN && now < MAX; }
    private String date(long now) {
        return Instant.ofEpochSecond(now).atZone(zone == null ? ZoneId.systemDefault() : zone).toLocalDate().toString();
    }

    static boolean realCard(String id) {
        return id != null && !id.isEmpty() && !id.matches("(?i)(check|test|demo|diagnostic|preview|gallery_preview|replay)([_-].*)?");
    }

    synchronized void rendered(long now) {
        if (!enabled || failed || disabled || !valid(now) || now < first || now < last) return;
        String today = date(now);
        if (today.compareTo(day) <= 0) return;
        if (days == 0) first = now;
        days = Math.min(3, days + 1);
        day = today;
        save();
    }

    synchronized boolean reminders() { return enabled && !disabled && !failed; }
    synchronized boolean setReminders(boolean on) {
        disabled = !on;
        return save();
    }

    /** A local preview has three frames and a hard deadline, even after a delayed UI tick. */
    static int sceneFrame(long elapsedMs) {
        return elapsedMs < 0 || elapsedMs >= 10_000 ? -1 : elapsedMs < 3300 ? 0 : elapsedMs < 6600 ? 1 : 2;
    }

    /** The settings owner consumes its launch exactly once, including on a failed check. */
    static final class Launch {
        private boolean explicit;
        private long until = Long.MAX_VALUE;
        Launch(boolean explicit) { this.explicit = explicit; }

        /**
         * A launch can lead to a reminder only while its screen opens: for one second after the screen
         * was created. The Google Play edition must first hear from Google Play that nothing is owned,
         * and that answer can take longer, so it may wait three. Times are milliseconds of uptime.
         */
        Launch(boolean explicit, long createdMs, boolean playBuild) {
            this.explicit = explicit;
            until = createdMs + (playBuild ? 3000 : 1000);
        }

        /** Ends a launch whose screen has finished opening. Call it before each {@link #take}. */
        void at(long nowMs) { if (nowMs > until) cancel(); }
        void cancel() { explicit = false; }
        int take(ShowcasePolicy policy, long now, BooleanSupplier clear) {
            if (!explicit) return -1;
            cancel();
            return policy == null ? -1 : policy.reserve(now, clear);
        }
    }

    private int reserve(long now, BooleanSupplier clear) {
        if (!clear.getAsBoolean()) return -1;
        int index;
        synchronized (this) {
            if (!reminders() || days < 3 || !valid(now) || now < first + 7 * DAY || now < last + 30 * DAY) return -1;
            String today = date(now);
            if (today.compareTo(day) < 0 || today.substring(0, 7).compareTo(month) <= 0) return -1;
            index = next;
            next = (next + 1) % 3;
            last = now;
            month = today.substring(0, 7);
            if (!save()) return -1;
        }
        return clear.getAsBoolean() ? index : -1;
    }
}
