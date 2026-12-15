package co.tbrkr.herald;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Apple Notification Center Service without any Bluetooth: packets in, control-point writes and cards out.
 * Alert text lives only in the fields of the call that turns it into a card. It is never logged, saved or
 * reported, and the recent-app list holds IDs and counts alone. Pure Java: no Android classes.
 */
final class AncsProtocol {
    static final int MAX_APPS = 64;
    static final int MAX_RECENT = 20;

    static final int ADDED = 0, MODIFIED = 1, REMOVED = 2;
    static final int FLAG_PRE_EXISTING = 1 << 2;
    static final int INCOMING_CALL = 1;

    private static final int GET_NOTIFICATION_ATTRIBUTES = 0;
    private static final int APP_ID = 0, TITLE = 1, SUBTITLE = 2, MESSAGE = 3, ATTRIBUTES = 4;
    private static final int TITLE_BYTES = 80, MESSAGE_BYTES = 240;

    /** Alerts waiting for their text on one phone. A burst beyond this drops the oldest. */
    private static final int MAX_QUEUE = 16;
    private static final int MAX_REPLY = 1024;
    /** A phone that has not finished answering by then never will. */
    static final long REPLY_MS = 5_000;

    private static final long REPEAT_MS = 60_000, CALL_REPEAT_MS = 5_000;
    /** Alerts remembered for the repeat rule. Calls skip the rate limit, so this bounds them too. */
    static final int MAX_SHOWN = 128;
    private static final long RATE_MS = 60_000;
    private static final int RATE_APP = 6, RATE_ALL = 20;

    private static final Pattern VALID_APP = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    // The phone apps apply the same rules before forwarding a notification (Companion NotificationFilter).
    private static final Pattern SECRET_PHRASE = Pattern.compile("\\b("
            + "one[- ]?time\\s+(?:pass(?:code|word)|code|pin)|otp|2fa|mfa|two[- ]?factor|"
            + "verification\\s+code|security\\s+code|sign[- ]?in\\s+code|login\\s+code|auth(?:entication)?\\s+code|"
            + "confirmation\\s+code|passcode|pin\\s+code|reset\\s+(?:your\\s+)?password|password\\s+reset|"
            + "recovery\\s+(?:code|phrase|key)|seed\\s+phrase|private\\s+key|"
            + "(?:do\\s+not|don['’]?t|never)\\s+share\\s+(?:this\\s+|your\\s+)?code|"
            + "cvv|ssn|social\\s+security)\\b", Pattern.CASE_INSENSITIVE);
    private static final String DIGITS = "\\b(?:\\d{4,8}|\\d{3}[- ]\\d{3})\\b";
    private static final Pattern SECRET_DIGITS = Pattern.compile(
            "\\b(?:code|verify|verification|login|sign[- ]?in|approve|token|pin)\\b.{0,24}" + DIGITS
            + "|" + DIGITS + ".{0,24}\\b(?:code|verify|verification|login|sign[- ]?in|expires?|one[- ]?time)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final List<String> SECRET_APPS = Arrays.asList("authenticator", "keychain", "password", "bitwarden",
            "onepassword", "1password", "keepass", "wallet", "credential");

    /** What the engine needs from the TV. Every call happens under the engine's lock. */
    interface Host {
        /** The "ancs" settings group as it is now. */
        Map<String, Object> settings();
        /** Quiet Hours or Do Not Disturb applies now. */
        boolean quiet();
        boolean pro();
        /** A card document for the local board. */
        void card(Map<String, Object> card);
        void pauseMedia();
    }

    static String cleanName(String raw) {
        if (raw == null) return null;
        String clean = raw.replaceAll("[\\p{C}\\p{Z}\\s]+", " ").trim();
        if (clean.isEmpty()) return null;
        if (clean.length() > 64) {
            int end = 64;
            if (Character.isHighSurrogate(clean.charAt(end - 1))) end--;
            clean = clean.substring(0, end).trim();
            if (clean.isEmpty()) return null;
        }
        return clean;
    }

    static boolean validApp(Object value) {
        return value instanceof String && VALID_APP.matcher((String) value).matches();
    }

    /** One eight-byte Notification Source packet. */
    static final class Notice {
        final int event, flags, category, count;
        final long uid;

        private Notice(int event, int flags, int category, int count, long uid) {
            this.event = event;
            this.flags = flags;
            this.category = category;
            this.count = count;
            this.uid = uid;
        }

        /** Null for a packet of any other size, or an event Apple has not defined. */
        static Notice parse(byte[] packet) {
            if (packet == null || packet.length != 8 || (packet[0] & 255) > REMOVED) return null;
            return new Notice(packet[0] & 255, packet[1] & 255, packet[2] & 255, packet[3] & 255, uid(packet, 4));
        }

        boolean preExisting() { return (flags & FLAG_PRE_EXISTING) != 0; }
        boolean call() { return category == INCOMING_CALL; }
    }

    /** The four attributes of one alert. Their text goes no further than the card. */
    static final class Alert {
        final String app, title, subtitle, message;

        Alert(String app, String title, String subtitle, String message) {
            this.app = app;
            this.title = title;
            this.subtitle = subtitle;
            this.message = message;
        }
    }

    private static long uid(byte[] data, int at) {
        return (data[at] & 255L) | (data[at + 1] & 255L) << 8 | (data[at + 2] & 255L) << 16 | (data[at + 3] & 255L) << 24;
    }

    /** The Control Point write that asks for one alert's app, title, subtitle and message. */
    static byte[] request(long uid) {
        return new byte[] {GET_NOTIFICATION_ATTRIBUTES,
                (byte) uid, (byte) (uid >> 8), (byte) (uid >> 16), (byte) (uid >> 24),
                APP_ID,
                TITLE, (byte) TITLE_BYTES, 0,
                SUBTITLE, (byte) TITLE_BYTES, 0,
                MESSAGE, (byte) MESSAGE_BYTES, 0};
    }

    /** Joins the Data Source fragments of one reply. A reply that cannot be right is dropped whole. */
    /**
     * One write at a time to a phone's control point. A reply can arrive before Android reports the write that asked
     * for it, so the next request waits here. Android can also lose that report: lost() frees the line again.
     * Android reports writes in order and carries no number, so each report belongs to the oldest write not yet
     * reported. A late report of a write already given up as lost is told apart that way and never frees the line
     * of a newer write.
     */
    static final class Writes {
        /** Unreported writes tolerated on one GATT link before retiring and reconnecting fresh. */
        static final int MAX_UNREPORTED = 8;
        private final Deque<Integer> unreported = new ArrayDeque<>();
        private boolean writing;
        private byte[] next;
        private int count;

        /** True once too many writes went unreported on this GATT link to keep callback ownership unambiguous. */
        boolean saturated() { return unreported.size() >= MAX_UNREPORTED; }

        /** The number of a write that should go out now, 0 when queued, or -1 when the GATT link must be retired. */
        int begin(byte[] request) {
            if (writing) {
                next = request;
                return 0;
            }
            if (unreported.size() >= MAX_UNREPORTED) return -1;
            writing = true;
            unreported.addLast(++count);
            return count;
        }

        /** The write could not start, so Android will not report it. */
        void failed() {
            if (writing && !unreported.isEmpty() && unreported.peekLast() == count) unreported.removeLast();
            writing = false;
        }

        /**
         * Android reported a write. Returns true when it was the write in flight, which frees the line: waiting()
         * then has the request that waited for it. Returns false for the late report of a write given up as lost.
         */
        boolean done() {
            Integer n = unreported.pollFirst();
            if (n == null || !writing || n != count) return false;
            writing = false;
            return true;
        }

        /** Takes the request that waited for the line, once the line is free. */
        byte[] waiting() {
            if (writing) return null;
            byte[] waiting = next;
            next = null;
            return waiting;
        }

        /** Write n had no report in time. Frees the line if it is still the one in flight; returns a waiting request. */
        byte[] lost(int n) {
            if (!writing || n != count) return null;
            writing = false; // n stays owed: Android may still report it.
            return waiting();
        }

        boolean busy() { return writing; }

        /** Drops the current session's in-flight/queued write while keeping owed callback IDs for this GATT link. */
        void reset() {
            writing = false;
            next = null;
        }
    }

    /**
     * Delayed Bluetooth work, such as a reconnect, belongs to one on-period of the feature. Turning the feature off
     * ends the period, so work posted before then never runs, not even after it is turned on again.
     */
    static final class Period {
        private int number;
        private boolean on;

        synchronized void set(boolean enabled) {
            if (on && !enabled) number++;
            on = enabled;
        }

        synchronized boolean current(int period) { return on && number == period; }

        Runnable guard(Runnable work) {
            int period;
            synchronized (this) { period = number; }
            return () -> { if (current(period)) work.run(); };
        }
    }

    static final class Reassembler {
        enum State { MORE, DONE, CORRUPT }

        private final long uid;
        private byte[] data = new byte[0];
        private Alert alert;

        Reassembler(long uid) { this.uid = uid; }

        Alert alert() { return alert; }

        State feed(byte[] chunk) {
            if (alert != null) return State.DONE;
            if (chunk == null || chunk.length == 0) return State.MORE;
            if (data.length + chunk.length > MAX_REPLY) return State.CORRUPT;
            int before = data.length;
            data = Arrays.copyOf(data, before + chunk.length);
            System.arraycopy(chunk, 0, data, before, chunk.length);
            if (data[0] != GET_NOTIFICATION_ATTRIBUTES || data.length >= 5 && uid(data, 1) != uid) {
                data = new byte[0]; // The tail of an earlier reply. This one may still come.
                return State.MORE;
            }
            if (data.length < 5) return State.MORE;
            String[] found = new String[ATTRIBUTES];
            int at = 5, seen = 0;
            while (seen < ATTRIBUTES) {
                if (at == data.length) return State.MORE;
                int id = data[at] & 255;
                if (id >= ATTRIBUTES || found[id] != null) return State.CORRUPT;
                if (at + 3 > data.length) return State.MORE;
                int length = (data[at + 1] & 255) | (data[at + 2] & 255) << 8;
                if (at + 3 + length > MAX_REPLY) return State.CORRUPT;
                if (at + 3 + length > data.length) return State.MORE;
                found[id] = new String(data, at + 3, length, StandardCharsets.UTF_8);
                at += 3 + length;
                seen++;
            }
            alert = new Alert(found[APP_ID], found[TITLE], found[SUBTITLE], found[MESSAGE]);
            data = new byte[0];
            return State.DONE;
        }
    }

    private static final class Recent {
        final String app, category;
        final int count;
        final long seen;

        Recent(String app, String category, int count, long seen) {
            this.app = app;
            this.category = category;
            this.count = count;
            this.seen = seen;
        }
    }

    private static final class Passed {
        final String app;
        final long at;

        Passed(String app, long at) {
            this.app = app;
            this.at = at;
        }
    }

    private final Host host;
    private final LongSupplier clock;
    private int sessions;
    /** Oldest first. */
    private final Map<String, Recent> recent = new LinkedHashMap<>();
    /** Hash of a shown alert to the time it stops counting as a repeat. */
    private final Map<String, Long> shown = new LinkedHashMap<>();
    private final Deque<Passed> passed = new ArrayDeque<>();

    /** clock: epoch milliseconds. */
    AncsProtocol(Host host, LongSupplier clock) {
        this.host = host;
        this.clock = clock;
    }

    /** One connected phone. Alert IDs mean nothing outside the connection they came from. */
    synchronized Session open() { return new Session(++sessions); }

    synchronized void clear() {
        recent.clear();
        shown.clear();
        passed.clear();
    }

    /** Newest first: {app_id, category, count, last_seen}. No alert text. */
    synchronized List<Map<String, Object>> recentApps() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Recent r : recent.values())
            rows.add(0, Json.fields("app_id", r.app, "category", r.category, "count", r.count, "last_seen", r.seen));
        return rows;
    }

    /** Asks for one alert at a time, because a phone's replies carry no other way to tell them apart. */
    final class Session {
        private final int number;
        private final Deque<Notice> queue = new ArrayDeque<>();
        private Notice current;
        private Reassembler reply;
        private long asked;
        /** The phone withdrew the current alert. Its reply is still read, so the next one starts clean. */
        private boolean gone;

        private Session(int number) { this.number = number; }

        /** A Notification Source packet. Returns a Control Point write to send now, or null. */
        byte[] notice(byte[] packet) {
            synchronized (AncsProtocol.this) {
                Notice n = Notice.parse(packet);
                if (n == null || !enabled()) return null;
                queue.removeIf(waiting -> waiting.uid == n.uid);
                if (n.event == REMOVED) {
                    if (current != null && current.uid == n.uid) gone = true;
                    return null;
                }
                // A phone lists everything already in Notification Center each time it connects.
                if (n.preExisting()) return null;
                if (n.call() && n.event == ADDED && on("auto_pause_calls") && host.pro()) host.pauseMedia();
                if (queue.size() >= MAX_QUEUE) queue.removeFirst();
                queue.addLast(n);
                return current == null ? next() : null;
            }
        }

        /** A Data Source fragment. Returns the next Control Point write, or null. */
        byte[] data(byte[] chunk) {
            synchronized (AncsProtocol.this) {
                if (current == null) return null;
                Reassembler.State state = reply.feed(chunk);
                if (state == Reassembler.State.MORE) return null;
                if (state == Reassembler.State.DONE && !gone && enabled()) show(this, current, reply.alert());
                return next();
            }
        }

        /** The phone refused the last write. Usually the alert is already gone. */
        byte[] refused() {
            synchronized (AncsProtocol.this) { return current == null ? null : next(); }
        }

        /** Gives up on a reply that never finished. Returns the next write, or null. */
        byte[] expire() {
            synchronized (AncsProtocol.this) {
                return current != null && clock.getAsLong() - asked >= REPLY_MS ? next() : null;
            }
        }

        boolean waiting() { synchronized (AncsProtocol.this) { return current != null; } }

        private byte[] next() {
            current = queue.pollFirst();
            reply = current == null ? null : new Reassembler(current.uid);
            asked = clock.getAsLong();
            gone = false;
            return current == null ? null : request(current.uid);
        }
    }

    private boolean on(String field) { return Boolean.TRUE.equals(host.settings().get(field)); }
    private boolean enabled() { return on("enabled"); }

    private void show(Session session, Notice notice, Alert alert) {
        Map<String, Object> settings = host.settings();
        String app = alert.app;
        if (!validApp(app)) return;
        Object mapped = settings.get("app_categories") instanceof Map
                ? ((Map<?, ?>) settings.get("app_categories")).get(app) : null;
        String category = (String) (mapped instanceof String ? mapped : settings.get("default_category"));
        long now = clock.getAsLong();
        Recent before = recent.remove(app);
        recent.put(app, new Recent(app, category, before == null ? 1 : before.count + (notice.event == ADDED ? 1 : 0), now / 1000));
        if (recent.size() > MAX_RECENT) recent.remove(recent.keySet().iterator().next());

        if (!allowed(settings, app)) return;
        String title = clean(alert.title), subtitle = clean(alert.subtitle), message = whole(alert.message, clean(alert.message));
        if (Boolean.TRUE.equals(settings.get("skip_otp"))
                && (secretApp(app) || secret(title + "\n" + subtitle + "\n" + message))) return;
        // A ringing phone is the one alert that cannot wait for morning.
        if (Boolean.TRUE.equals(settings.get("quiet_hours")) && !notice.call() && host.quiet()) return;
        if (notice.call() && title.isEmpty() && message.isEmpty()) title = "Incoming call";
        String body = subtitle.isEmpty() ? message : message.isEmpty() ? subtitle : subtitle + "\n" + message;
        if (title.isEmpty() && body.isEmpty()) return;
        String hash = hash(app, title, body);
        if (repeat(hash, now) || !notice.call() && flooding(app, now)) return;
        // Only an alert that is shown counts as a repeat later, never one the rate limit held back.
        remember(hash, now, notice.call());
        host.card(Json.fields("id", "ancs-" + session.number + "-" + notice.uid, "from", "iPhone",
                "category", category, "title", title, "message", body, "priority", notice.call() ? "high" : "normal"));
    }

    private static boolean allowed(Map<String, Object> settings, String app) {
        return "all_except_blocked".equals(settings.get("mode"))
                ? !((List<?>) settings.get("blocked_apps")).contains(app)
                : ((List<?>) settings.get("allow_apps")).contains(app);
    }

    private static boolean secretApp(String app) {
        String name = app.toLowerCase(Locale.ROOT);
        return SECRET_APPS.stream().anyMatch(name::contains);
    }

    /** Looks like a one-time code, a password reset or another secret. */
    static boolean secret(String text) {
        return SECRET_PHRASE.matcher(text).find() || SECRET_DIGITS.matcher(text).find();
    }

    private boolean repeat(String hash, long now) {
        shown.values().removeIf(until -> until <= now || until > now + REPEAT_MS);
        return shown.containsKey(hash);
    }

    private void remember(String hash, long now, boolean call) {
        shown.remove(hash);
        shown.put(hash, now + (call ? CALL_REPEAT_MS : REPEAT_MS));
        for (Iterator<String> oldest = shown.keySet().iterator(); shown.size() > MAX_SHOWN;) {
            oldest.next();
            oldest.remove();
        }
    }

    /** How many alerts the repeat rule remembers. For tests. */
    synchronized int remembered() { return shown.size(); }

    private boolean flooding(String app, long now) {
        for (Iterator<Passed> i = passed.iterator(); i.hasNext();) {
            long at = i.next().at;
            if (at <= now - RATE_MS || at > now) i.remove();
        }
        if (passed.size() >= RATE_ALL || passed.stream().filter(p -> p.app.equals(app)).count() >= RATE_APP) return true;
        passed.addLast(new Passed(app, now));
        return false;
    }

    /** Says so when the phone held back the rest of a long message. */
    private static String whole(String raw, String shown) {
        return raw.getBytes(StandardCharsets.UTF_8).length > MESSAGE_BYTES - 4 ? shown + "\u2026" : shown;
    }

    /** Drops control and direction marks, and the half character a byte limit can leave at the end. */
    private static String clean(String text) {
        StringBuilder out = new StringBuilder(text.length());
        text.codePoints().forEach(c -> {
            if (c == '\n' || c == ' ' || c == ' ') out.append('\n');
            else if (c == '\t') out.append(' ');
            else if (!Character.isISOControl(c) && !(c >= 0x200e && c <= 0x200f) && !(c >= 0x202a && c <= 0x202e)
                    && !(c >= 0x2066 && c <= 0x2069)) out.appendCodePoint(c);
        });
        int end = out.length();
        while (end > 0 && out.charAt(end - 1) == '�') end--;
        return out.substring(0, end).trim();
    }

    private static String hash(String... parts) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                sha.update(part.getBytes(StandardCharsets.UTF_8));
                sha.update((byte) 0);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : sha.digest()) hex.append(Character.forDigit((b & 255) >> 4, 16)).append(Character.forDigit(b & 15, 16));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
