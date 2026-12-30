package co.tbrkr.herald;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static co.tbrkr.herald.Json.fields;
import static co.tbrkr.herald.PureTest.*;

/** The iPhone alert engine against a phone that speaks Apple's packets, with real Settings and a real card board. */
final class AncsProtocolTest implements AncsProtocol.Host {
    private static final String CHAT = "com.example.chat", BELL = "com.example.bell", PHONE = "com.apple.mobilephone";

    private final Fake tv = new Fake();
    private final List<Map<String, Object>> cards = new ArrayList<>();
    private boolean quiet, pro = true;
    private int pauses;
    private final AncsProtocol engine = new AncsProtocol(this, () -> tv.now);
    private AncsProtocol.Session phone = engine.open();

    @Override public Map<String, Object> settings() { return tv.settings.ancs(); }
    @Override public boolean quiet() { return quiet; }
    @Override public boolean pro() { return pro; }
    @Override public void card(Map<String, Object> card) { cards.add(card); }
    @Override public void pauseMedia() { pauses++; }

    private void set(Object... patch) { tv.settings.put(fields("ancs", fields(patch))); }

    static void run() {
        new AncsProtocolTest().packets();
        pass("ANCS reads Notification Source packets and asks for four bounded attributes");
        new AncsProtocolTest().replies();
        pass("ANCS joins replies split anywhere and survives truncated, repeated and corrupt frames");
        new AncsProtocolTest().queue();
        pass("ANCS asks one alert at a time, drops withdrawn ones and recovers from a silent phone");
        new AncsProtocolTest().apps();
        pass("ANCS app rules allow only chosen apps or all but the blocked ones");
        new AncsProtocolTest().secrets();
        pass("ANCS skips one-time codes, password resets and password apps unless the owner opts out");
        new AncsProtocolTest().quietHours();
        pass("ANCS respects Quiet Hours and Do Not Disturb except for a ringing phone");
        new AncsProtocolTest().calls();
        pass("ANCS pauses media for an incoming call only when chosen and with Pro");
        new AncsProtocolTest().repeats();
        pass("ANCS drops repeats and floods without losing other apps");
        new AncsProtocolTest().repeatMemory();
        pass("ANCS remembers only shown alerts for repeats, and at most " + AncsProtocol.MAX_SHOWN);
        writesAndPeriods();
        pass("ANCS writes recover from a lost write report, and turning off cancels delayed reconnects");
        new AncsProtocolTest().recentApps();
        pass("ANCS recent apps keep twenty IDs and counts, never alert text");
        new AncsProtocolTest().cards();
        pass("ANCS alerts become cards from iPhone in the mapped category");
        new AncsProtocolTest().saved();
        pass("ANCS settings start off, survive older documents and follow deleted categories");
    }

    private static byte[] notice(int event, int flags, int category, long uid) {
        return new byte[] {(byte) event, (byte) flags, (byte) category, 1, (byte) uid, (byte) (uid >> 8), (byte) (uid >> 16), (byte) (uid >> 24)};
    }

    private static byte[] reply(long uid, String... attributes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {0, (byte) uid, (byte) (uid >> 8), (byte) (uid >> 16), (byte) (uid >> 24)});
        for (int i = 0; i < attributes.length; i++) {
            byte[] text = attributes[i].getBytes(StandardCharsets.UTF_8);
            out.writeBytes(new byte[] {(byte) i, (byte) text.length, (byte) (text.length >> 8)});
            out.writeBytes(text);
        }
        return out.toByteArray();
    }

    private static List<byte[]> split(byte[] whole, int size) {
        List<byte[]> parts = new ArrayList<>();
        for (int i = 0; i < whole.length; i += size) parts.add(Arrays.copyOfRange(whole, i, Math.min(whole.length, i + size)));
        return parts;
    }

    private long uid = 1;

    /** One whole alert. Returns the cards it made. */
    private List<Map<String, Object>> alert(int category, String app, String title, String subtitle, String message) {
        cards.clear();
        long id = uid++;
        check(phone.notice(notice(0, 0, category, id)) != null, "asks at once");
        for (byte[] part : split(reply(id, app, title, subtitle, message), 20)) phone.data(part);
        check(!phone.waiting(), "done");
        return new ArrayList<>(cards);
    }

    private boolean shows(String app, String title, String message) {
        tv.now += 61_000; // Clear of the repeat and rate rules, which have their own test.
        return !alert(4, app, title, "", message).isEmpty();
    }

    private void packets() {
        AncsProtocol.Notice n = AncsProtocol.Notice.parse(new byte[] {1, 0x1c, 6, 3, (byte) 0xfe, (byte) 0xff, 0x01, (byte) 0x80});
        eq("1 28 6 3 2147614718", n.event + " " + n.flags + " " + n.category + " " + n.count + " " + n.uid, "fields, with an unsigned little-endian ID");
        check(n.preExisting() && !n.call(), "flags");
        check(AncsProtocol.Notice.parse(notice(0, 0, 1, 7)).call(), "incoming call");
        for (byte[] bad : new byte[][] {null, {}, new byte[7], new byte[9], notice(3, 0, 0, 1), notice(255, 0, 0, 1)})
            eq(null, AncsProtocol.Notice.parse(bad), "not a notice");
        eq("[0, -2, -1, 1, -128, 0, 1, 80, 0, 2, 80, 0, 3, -16, 0]", Arrays.toString(AncsProtocol.request(0x8001fffeL)), "control point request");

        eq(null, phone.notice(notice(0, 0, 4, 5)), "silent while off");
        eq(null, phone.data(reply(5, CHAT, "a", "", "b")), "nothing expected");
        set("enabled", true, "allow_apps", List.of(CHAT));
        for (byte[] bad : new byte[][] {null, {}, new byte[7], notice(9, 0, 0, 1)}) eq(null, phone.notice(bad), "ignored");
        eq(null, phone.notice(notice(0, AncsProtocol.FLAG_PRE_EXISTING, 4, 5)), "old alerts are not replayed on connection");
        eq(Arrays.toString(AncsProtocol.request(5)), Arrays.toString(phone.notice(notice(0, 0, 4, 5))), "a new one is asked for");
    }

    private void replies() {
        set("enabled", true, "mode", "all_except_blocked");
        String message = "Dinner 🍝 at seven. " + "é".repeat(90);
        byte[] whole = reply(9, CHAT, "Sam 🎈", "Family", message);
        for (int size = 1; size <= whole.length; size++) {
            AncsProtocol.Reassembler r = new AncsProtocol.Reassembler(9);
            List<byte[]> parts = split(whole, size);
            for (int i = 0; i < parts.size() - 1; i++) eq(AncsProtocol.Reassembler.State.MORE, r.feed(parts.get(i)), "waits for the rest");
            eq(AncsProtocol.Reassembler.State.DONE, r.feed(parts.get(parts.size() - 1)), "complete at " + size);
            eq(CHAT + "Sam 🎈Family" + message, r.alert().app + r.alert().title + r.alert().subtitle + r.alert().message, "characters split across packets");
            eq(AncsProtocol.Reassembler.State.DONE, r.feed(new byte[] {1}), "nothing after the end");
        }
        AncsProtocol.Reassembler r = new AncsProtocol.Reassembler(9);
        eq(AncsProtocol.Reassembler.State.MORE, r.feed(null), "no data");
        eq(AncsProtocol.Reassembler.State.MORE, r.feed(new byte[0]), "empty frame");
        eq(AncsProtocol.Reassembler.State.MORE, r.feed(reply(8, CHAT, "late", "", "")), "another alert's reply");
        eq(AncsProtocol.Reassembler.State.MORE, r.feed(new byte[] {7, 7, 7}), "another command");
        eq(AncsProtocol.Reassembler.State.DONE, r.feed(whole), "still reads its own");

        byte[] wrongAttribute = reply(9, CHAT, "a", "b", "c"), repeated = wrongAttribute.clone(), endless = reply(9, CHAT, "a");
        wrongAttribute[5] = 9;
        repeated[5 + 3 + CHAT.length()] = 0;
        endless[endless.length - 2] = (byte) 0xff;
        endless[endless.length - 3] = (byte) 0xff;
        for (byte[] bad : new byte[][] {wrongAttribute, repeated, endless})
            eq(AncsProtocol.Reassembler.State.CORRUPT, new AncsProtocol.Reassembler(9).feed(bad), "corrupt");
        AncsProtocol.Reassembler full = new AncsProtocol.Reassembler(9);
        AncsProtocol.Reassembler.State state = full.feed(reply(9, "a".repeat(900)));
        eq(AncsProtocol.Reassembler.State.MORE, state, "long but allowed");
        eq(AncsProtocol.Reassembler.State.CORRUPT, full.feed(new byte[200]), "bounded buffer");

        // Whatever a radio delivers, the next alert still arrives.
        Random random = new Random(7);
        for (int round = 0; round < 3000; round++) {
            byte[] noise = new byte[random.nextInt(40)];
            random.nextBytes(noise);
            if (random.nextBoolean()) phone.notice(noise.length < 8 ? noise : Arrays.copyOf(noise, 8));
            else if (random.nextBoolean()) phone.data(noise);
            else {
                byte[] cut = reply(random.nextInt(4), CHAT, "t", "s", "m" + round);
                if (cut.length > 6) cut[random.nextInt(cut.length)] ^= 1 << random.nextInt(8);
                phone.data(Arrays.copyOf(cut, random.nextInt(cut.length + 1)));
            }
            tv.now += 100;
        }
        for (int i = 0; phone.waiting() && i < 100; i++) {
            tv.now += AncsProtocol.REPLY_MS;
            phone.expire();
        }
        check(shows(CHAT, "After the noise", "still here"), "recovered");
    }

    private static long asked(byte[] request) {
        return request == null ? -1 : (request[1] & 255L) | (request[2] & 255L) << 8;
    }

    private void queue() {
        set("enabled", true, "mode", "all_except_blocked");
        eq(1L, asked(phone.notice(notice(0, 0, 4, 1))), "first");
        for (int id = 2; id <= 4; id++) eq(null, phone.notice(notice(0, 0, 4, id)), "one at a time");
        eq(null, phone.notice(notice(2, 0, 4, 3)), "withdrawn while waiting");
        eq(2L, asked(phone.data(reply(1, CHAT, "One", "", ""))), "then the next");
        eq(null, phone.notice(notice(2, 0, 4, 2)), "withdrawn while being read");
        eq(null, phone.data(Arrays.copyOf(reply(2, CHAT, "Two", "", ""), 12)), "its reply is still drained");
        byte[] two = reply(2, CHAT, "Two", "", "");
        eq(4L, asked(phone.data(Arrays.copyOfRange(two, 12, two.length))), "so the next one starts clean");
        eq(null, phone.data(reply(4, CHAT, "Four", "", "")), "queue empty");
        eq("[One, Four]", titles().toString(), "withdrawn alerts are not shown");

        eq(5L, asked(phone.notice(notice(0, 0, 4, 5))), "five");
        eq(null, phone.notice(notice(0, 0, 4, 6)), "six waits");
        tv.now += AncsProtocol.REPLY_MS - 1;
        eq(null, phone.expire(), "still time");
        tv.now += 1;
        eq(6L, asked(phone.expire()), "a phone that never answers does not block the rest");
        eq(null, phone.data(reply(5, CHAT, "Five, late", "", "")), "a late reply is not mistaken for the next");
        eq(null, phone.data(reply(6, CHAT, "Six", "", "")), "six arrives");
        eq("[One, Four, Six]", titles().toString(), "late text never shown");

        eq(7L, asked(phone.notice(notice(0, 0, 4, 7))), "seven");
        eq(null, phone.refused(), "the phone no longer has it");
        check(!phone.waiting(), "idle");
        eq(8L, asked(phone.notice(notice(0, 0, 4, 8))), "eight");
        for (int id = 100; id < 130; id++) phone.notice(notice(0, 0, 4, id));
        eq(114L, asked(phone.data(reply(8, CHAT, "Eight", "", ""))), "a burst keeps the newest sixteen");

        AncsProtocol.Session other = engine.open();
        eq(8L, asked(other.notice(notice(0, 0, 4, 8))), "a second phone has its own line");
        set("enabled", false);
        cards.clear();
        eq(null, phone.notice(notice(0, 0, 4, 200)), "off");
        other.data(reply(8, CHAT, "Other", "", ""));
        eq(List.of(), cards, "nothing shown once off, even mid-reply");
        check(!engine.recentApps().toString().contains("Other"), "nothing kept");
    }

    private List<Object> titles() {
        List<Object> titles = new ArrayList<>();
        for (Map<String, Object> card : cards) titles.add(card.get("title"));
        return titles;
    }

    private void apps() {
        set("enabled", true);
        check(!shows(CHAT, "Sam", "hi"), "an empty allowlist shows nothing");
        set("allow_apps", List.of(CHAT));
        check(shows(CHAT, "Sam", "hi"), "allowed");
        check(!shows(BELL, "Door", "ding"), "not allowed");
        check(!shows(CHAT + ".beta", "Sam", "hi") && !shows("com.example.Chat", "Sam", "hi"), "whole IDs only");
        set("blocked_apps", List.of(CHAT));
        check(shows(CHAT, "Sam", "hi"), "the block list waits for its own mode");
        set("mode", "all_except_blocked");
        check(!shows(CHAT, "Sam", "hi"), "blocked");
        check(shows(BELL, "Door", "ding"), "everything else");
        for (String bad : List.of("", "a b", "x".repeat(129), "com.example/é")) check(!shows(bad, "Sam", "hi"), "not an app ID");
        eq(null, engine.recentApps().stream().filter(row -> !AncsProtocol.validApp(row.get("app_id"))).findAny().orElse(null), "nor listed as one");
    }

    private void secrets() {
        set("enabled", true, "mode", "all_except_blocked");
        String[][] codes = {{"Bank", "Your verification code is 482910"}, {"Security alert", "Your one-time passcode is 773102. Do not share this code."},
                {"Login code", "Use 991204 to sign in"}, {"Reset your password", "Tap to continue"}, {"Acme", "G-482910 is your Acme verification code"},
                {"Acme", "Enter 4821 to verify your phone"}, {"Acme", "482910\nexpires in 5 minutes"}, {"Acme code", "123-456"}, {"Acme", "Code: 123 456"},
                {"OTP", "Tap to view"}, {"2FA", "Approve sign-in?"}, {"Wallet", "Your recovery phrase is ready"}, {"Acme", "Don’t share your code with anyone"},
                {"Acme", "YOUR PASSCODE"}, {"Acme", "PIN 4455"}, {"Acme", "Social Security statement"}};
        for (String[] code : codes) {
            check(!shows(CHAT, code[0], code[1]), "skipped: " + code[1]);
            tv.now += 61_000;
            check(alert(4, CHAT, code[0], code[1], "").isEmpty(), "skipped in a subtitle: " + code[1]);
        }
        for (String app : List.of("com.example.Authenticator", "com.agilebits.onepassword-ios", "com.8bit.bitwarden", "com.example.keychain"))
            check(!shows(app, "Sign in", "Open the app"), "password app");
        String[][] plain = {{"Sam", "Dinner at 1830?"}, {"Parcel", "Order 48291044 has shipped"}, {"Coach", "Practice moved to 5:30"}, {"Sam", "Bring the zip code list"},
                {"Bank", "You spent $1204 at the garage"}};
        for (String[] text : plain) check(shows(CHAT, text[0], text[1]), "ordinary: " + text[1]);
        set("skip_otp", false);
        check(shows(CHAT, codes[0][0], codes[0][1]), "the owner can choose to see codes");
        check(shows("com.example.Authenticator", "Sign in", "Open the app"), "and those apps");
    }

    private void quietHours() {
        set("enabled", true, "mode", "all_except_blocked");
        quiet = true;
        check(!shows(CHAT, "Sam", "hi"), "quiet");
        eq(1, alert(1, PHONE, "Mum", "", "Incoming call").size(), "a call still shows");
        eq(1, engine.recentApps().get(1).get("count"), "a held alert still counts as seen");
        set("quiet_hours", false);
        check(shows(CHAT, "Sam", "hi"), "the owner can turn this off");
        set("quiet_hours", true);
        quiet = false;
        check(shows(CHAT, "Sam", "hi again"), "daytime");
    }

    private void calls() {
        set("enabled", true, "allow_apps", List.of(PHONE));
        Map<String, Object> call = alert(1, PHONE, "Mum", "", "Incoming call").get(0);
        eq("high", call.get("priority"), "ahead of other alerts");
        eq(0, pauses, "not chosen");
        set("auto_pause_calls", true);
        tv.now += 61_000;
        phone.notice(notice(0, 0, 1, 900));
        eq(1, pauses, "paused before the caller's name arrives");
        phone.notice(notice(1, 0, 1, 900));
        phone.notice(notice(2, 0, 1, 900));
        eq(1, pauses, "once per call");
        phone.data(reply(900, PHONE, "Mum", "", ""));
        phone.notice(notice(0, AncsProtocol.FLAG_PRE_EXISTING, 1, 901));
        eq(1, pauses, "not for a call already there when the phone connects");
        for (int category : new int[] {0, 2, 3, 4, 11}) alert(category, CHAT, "a" + category, "", "b");
        eq(1, pauses, "calls only, not a missed one");
        pro = false;
        eq(1, alert(1, PHONE, "Dad", "", "Incoming call").size(), "the card is free");
        eq(1, pauses, "pausing is Pro");
        pro = true;
        set("allow_apps", List.of());
        eq(0, alert(1, PHONE, "Dad", "", "Incoming call").size(), "no card for an app that is not allowed");
        eq(2, pauses, "pausing has its own switch");
        set("allow_apps", List.of(PHONE));
        tv.now += 61_000;
        eq("Incoming call", alert(1, PHONE, "", "", "").get(0).get("title"), "a caller without a name");
        eq(3, pauses, "still a call");
        set("enabled", false);
        phone.notice(notice(0, 0, 1, 950));
        eq(3, pauses, "off");
    }

    private static void writesAndPeriods() {
        AncsProtocol.Writes writes = new AncsProtocol.Writes();
        byte[] first = {1}, second = {2}, third = {3};
        int one = writes.begin(first);
        check(one > 0 && writes.busy(), "the first write goes out");
        eq(0, writes.begin(second), "the next waits for Android's report");
        check(writes.done(), "Android reports the write in flight");
        eq(second, writes.waiting(), "then goes out");
        int two = writes.begin(second);
        eq(null, writes.lost(one), "an old timer does not touch a newer write");
        check(writes.busy(), "still in flight");
        eq(0, writes.begin(third), "waits");
        eq(third, writes.lost(two), "a lost report frees the line for the waiting request");
        check(!writes.busy(), "free");
        int three = writes.begin(third);
        eq(null, writes.lost(three), "nothing waiting");
        check(!writes.busy(), "and a later request can go out");
        check(writes.begin(first) > 0, "goes out");
        writes.failed();
        check(!writes.busy(), "a write that could not start frees the line");
        writes.begin(first);
        writes.begin(second);
        writes.reset();
        check(!writes.busy() && !writes.done() && writes.waiting() == null, "a restart drops the waiting request");

        // Write 1 times out and write 2 goes out. Android's late report of write 1 must not free write 2's line,
        // or write 3 would go out while write 2 is still in flight.
        writes = new AncsProtocol.Writes();
        byte[] w1 = {11}, w2 = {12}, w3 = {13};
        int lostOne = writes.begin(w1);
        check(lostOne > 0, "write 1 goes out");
        eq(null, writes.lost(lostOne), "write 1 times out with nothing waiting");
        int nowTwo = writes.begin(w2);
        check(nowTwo > lostOne && writes.busy(), "write 2 goes out");
        check(!writes.done(), "the late report of write 1 is not write 2's");
        check(writes.busy(), "write 2 keeps the line");
        eq(null, writes.waiting(), "nothing is taken while write 2 is in flight");
        eq(0, writes.begin(w3), "write 3 waits for write 2");
        check(writes.done(), "write 2's own report");
        eq(w3, writes.waiting(), "then write 3 goes out");
        int nowThree = writes.begin(w3);
        check(nowThree > nowTwo && writes.busy(), "write 3 in flight");
        check(writes.done() && !writes.busy() && writes.waiting() == null, "and its report frees the line");
        check(!writes.done(), "a stray report with nothing owed changes nothing");
        // A write that could not start is owed no report.
        int four = writes.begin(w1);
        writes.failed();
        int five = writes.begin(w2);
        check(five > four && writes.done() && !writes.busy(), "the next report is the next write's");
        // Lost write across a GATT service-changed reset: the old report must not free a write started after reset().
        writes = new AncsProtocol.Writes();
        int beforeReset = writes.begin(w1);
        eq(null, writes.lost(beforeReset), "write times out before service change");
        writes.reset();
        int afterReset = writes.begin(w2);
        check(afterReset > beforeReset && writes.busy(), "new write after reset");
        eq(0, writes.begin(w3), "queued behind new write");
        check(!writes.done() && writes.busy(), "old write's late report after reset does not free the new write");
        check(writes.done() && !writes.busy(), "new write's own report frees the line");
        eq(w3, writes.waiting(), "queued successor releases only after its own predecessor");
        // An in-flight write aborted by reset() still keeps its owed slot so its late report cannot free a newer write.
        writes = new AncsProtocol.Writes();
        check(writes.begin(w1) > 0, "in-flight before reset");
        writes.reset();
        check(writes.begin(w2) > 0 && writes.busy(), "new write after active reset");
        check(!writes.done() && writes.busy(), "late report from pre-reset write does not free new write");
        check(writes.done() && !writes.busy(), "new write's report frees it");
        // Once MAX_UNREPORTED writes go unreported, ownership is ambiguous and the GATT link must be retired instead of evicting FIFO.
        writes = new AncsProtocol.Writes();
        for (int i = 0; i < AncsProtocol.Writes.MAX_UNREPORTED; i++) {
            int id = writes.begin(w1);
            check(id > 0, "lost " + i);
            eq(null, writes.lost(id), "times out " + i);
        }
        check(writes.saturated(), "saturated after MAX_UNREPORTED lost writes");
        eq(-1, writes.begin(w2), "refuses further writes so AncsBridge retires and reconnects fresh");
        check(!writes.busy(), "line stays closed to new writes once saturated");

        AncsProtocol.Period period = new AncsProtocol.Period();
        int[] ran = {0};
        period.set(true);
        Runnable now = period.guard(() -> ran[0]++);
        now.run();
        eq(1, ran[0], "work runs while on");
        Runnable stale = period.guard(() -> ran[0]++);
        period.set(false);
        stale.run();
        eq(1, ran[0], "not after turning off");
        period.set(true);
        stale.run();
        eq(1, ran[0], "nor after turning on again");
        period.guard(() -> ran[0]++).run();
        eq(2, ran[0], "new work runs");
        period.set(true);
        now = period.guard(() -> ran[0]++);
        now.run();
        eq(3, ran[0], "turning on twice keeps the period");
    }

    private void repeatMemory() {
        set("enabled", true, "mode", "all_except_blocked");
        // An alert the rate limit held back is not a repeat: it shows once the limit passes.
        for (int i = 0; i < 6; i++) eq(1, alert(4, CHAT, "Burst", "", "line " + i).size(), "within the limit");
        tv.now += 59_000;
        eq(0, alert(4, CHAT, "Burst", "", "held back").size(), "over the limit");
        tv.now += 2_000;
        eq(1, alert(4, CHAT, "Burst", "", "held back").size(), "not remembered as shown");
        eq(0, alert(4, CHAT, "Burst", "", "held back").size(), "remembered once shown");
        // Calls skip the rate limit, so a burst of them must not grow the memory without end.
        tv.now += 120_000;
        for (int i = 0; i < 300; i++) eq(1, alert(1, PHONE, "Caller " + i, "", "Incoming call").size(), "each call shows");
        check(engine.remembered() <= AncsProtocol.MAX_SHOWN, "bounded: " + engine.remembered());
        eq(0, alert(1, PHONE, "Caller 299", "", "Incoming call").size(), "the newest are kept");
        tv.now += 5_000;
        eq(1, alert(1, PHONE, "Caller 299", "", "Incoming call").size(), "and expire");
    }

    private void repeats() {
        set("enabled", true, "mode", "all_except_blocked");
        eq(1, alert(4, CHAT, "Sam", "", "hi").size(), "first");
        eq(0, alert(4, CHAT, "Sam", "", "hi").size(), "the same words again");
        eq(1, alert(4, CHAT, "Sam", "", "hi!").size(), "other words");
        eq(1, alert(4, BELL, "Sam", "", "hi").size(), "another app");
        AncsProtocol.Session second = engine.open();
        cards.clear();
        second.notice(notice(0, 0, 4, 1));
        second.data(reply(1, CHAT, "Sam", "", "hi"));
        eq(List.of(), cards, "the same alert on a second phone");
        tv.now += 60_000;
        eq(1, alert(4, CHAT, "Sam", "", "hi").size(), "a minute later it is news");

        // A changed alert replaces its own card.
        cards.clear();
        phone.notice(notice(0, 0, 4, 500));
        phone.data(reply(500, CHAT, "Ride", "", "5 minutes away"));
        phone.notice(notice(1, 0, 4, 500));
        phone.data(reply(500, CHAT, "Ride", "", "5 minutes away"));
        phone.notice(notice(1, 0, 4, 500));
        phone.data(reply(500, CHAT, "Ride", "", "Arriving now"));
        eq(2, cards.size(), "only a real change shows");
        eq(cards.get(0).get("id"), cards.get(1).get("id"), "in place");

        tv.now += 120_000;
        int shown = 0;
        for (int i = 0; i < 30; i++) shown += alert(4, CHAT, "Group", "", "message " + i).size();
        eq(6, shown, "one app cannot fill the TV");
        eq(1, alert(4, BELL, "Door", "", "ding").size(), "another still gets through");
        for (int i = 0; i < 40; i++) shown += alert(4, "com.example.app" + i, "App", "", "hello " + i).size();
        eq(19, shown, "nor can many at once");
        eq(1, alert(1, PHONE, "Mum", "", "Incoming call").size(), "a call always gets through");
        eq(0, alert(1, PHONE, "Mum", "", "Incoming call").size(), "once");
        tv.now += 5_000;
        eq(1, alert(1, PHONE, "Mum", "", "Incoming call").size(), "and again when they call back");
        tv.now += 60_000;
        eq(1, alert(4, CHAT, "Group", "", "later").size(), "the limit passes");
        tv.now -= 3_600_000; // The TV's clock was corrected.
        eq(1, alert(4, CHAT, "Group", "", "later").size(), "and a clock change cannot lock it");
    }

    private void recentApps() {
        set("enabled", true, "allow_apps", List.of(CHAT), "app_categories", fields(BELL, "doorbell"));
        tv.now = 1_734_200_000_999L;
        alert(4, CHAT, "Sam private", "Family private", "words private");
        alert(4, BELL, "Door private", "", "ding private");
        alert(4, CHAT, "Sam private", "", "more private");
        eq(List.of(fields("app_id", CHAT, "category", "general", "count", 2, "last_seen", 1_734_200_000L),
                fields("app_id", BELL, "category", "doorbell", "count", 1, "last_seen", 1_734_200_000L)), engine.recentApps(),
                "newest first, with apps that are not shown so the owner can allow them");
        for (int i = 0; i < 30; i++) alert(4, "com.example.app" + i, "t private" + i, "", "m private");
        List<Map<String, Object>> rows = engine.recentApps();
        eq(AncsProtocol.MAX_RECENT, rows.size(), "twenty apps");
        eq("com.example.app29", rows.get(0).get("app_id"), "newest");
        eq("com.example.app10", rows.get(19).get("app_id"), "oldest dropped");
        for (Map<String, Object> row : rows) eq(java.util.Set.of("app_id", "category", "count", "last_seen"), row.keySet(), "four fields");
        check(!Json.stringify(rows).contains("private"), "no alert text");
        check(tv.settingsJson == null || !tv.settingsJson.contains("private") && !tv.settingsJson.contains("app29"), "nothing saved");
        check(!tv.events.await(0, 0).toString().contains("private"), "nothing in events");
        alert(4, "com.example.app15", "x", "", "y");
        eq("com.example.app15", engine.recentApps().get(0).get("app_id"), "an app heard again moves up");
        engine.clear();
        eq(List.of(), engine.recentApps(), "cleared");
    }

    private void cards() {
        set("enabled", true, "mode", "all_except_blocked", "app_categories", fields(BELL, "doorbell"), "default_category", "media");
        Map<String, Object> card = alert(4, CHAT, "Sam‮\u0007", "Family\tchat", "Dinner at seven").get(0);
        eq(fields("id", "ancs-1-1", "from", "iPhone", "category", "media", "title", "Sam", "message", "Family chat\nDinner\nat seven", "priority", "normal"),
                card, "clean text in the default category");
        CardSpec spec = Ntfy.prepareCard(card, tv.settings);
        eq("iPhone", spec.from, "a card the TV takes");
        eq("media", spec.category, "default category");
        tv.cards.post(spec);
        eq("ancs-1-1", tv.cards.showing().get(0).spec.id, "on screen");
        eq(0, tv.admissions, "never read aloud");
        eq("doorbell", alert(4, BELL, "Door", "", "ding").get(0).get("category"), "mapped category");
        eq("Only a title", alert(4, CHAT, "Only a title", "", "").get(0).get("title"), "no message");
        eq("", alert(4, CHAT, "Only a title ", "", "").isEmpty() ? "" : "shown", "trimmed text is the same text");
        eq("Sub", alert(4, CHAT, "T", "Sub", "").get(0).get("message"), "subtitle alone");
        eq(List.of(), alert(4, CHAT, " ", "", "\n"), "nothing to show");

        // The phone cuts text by bytes, so a character can arrive in half.
        byte[] text = ("é".repeat(119) + "🎈").getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream half = new ByteArrayOutputStream();
        half.writeBytes(reply(700, CHAT, "Long", ""));
        half.writeBytes(new byte[] {3, (byte) 240, 0});
        half.write(text, 0, 240);
        cards.clear();
        phone.notice(notice(0, 0, 4, 700));
        for (byte[] part : split(half.toByteArray(), 20)) phone.data(part);
        eq("é".repeat(119) + "…", cards.get(0).get("message"), "cut cleanly and marked");
        phone = engine.open();
        check(!alert(4, CHAT, "New connection", "", "").get(0).get("id").equals("ancs-1-1"), "IDs do not cross connections");
    }

    private void saved() {
        Map<String, Object> defaults = fields("enabled", false, "mode", "allowlist", "allow_apps", List.of(), "blocked_apps", List.of(),
                "app_categories", new HashMap<>(), "default_category", "general", "skip_otp", true, "quiet_hours", true, "auto_pause_calls", false);
        eq(defaults, tv.settings.ancs(), "off, strict and free by default");
        tv.settings.put(fields("audio", fields("volume_tv", 40)));
        Map<String, Object> older = Json.parse(tv.settingsJson);
        eq(2.0, older.get("schema"), "same schema");
        older.remove("ancs");
        Settings upgraded = new Settings("TV", Json.stringify(older), json -> {}, tv.events);
        eq(defaults, upgraded.ancs(), "a document from before this feature");
        check(!upgraded.discardedStored(), "kept whole");
        eq(40, AnnounceSpec.audioSettings(upgraded).get("volume_tv"), "with its other settings");

        tv.settings.putCategory("family", fields("name", "Family", "look", "glass"));
        set("enabled", true, "default_category", "family", "allow_apps", List.of(CHAT), "app_categories", fields(CHAT, "family", BELL, "doorbell"));
        Settings again = new Settings("TV", tv.settingsJson, json -> {}, tv.events);
        eq(tv.settings.ancs(), again.ancs(), "survives a restart");
        Map<String, Object> copy = tv.settings.document();
        tv.settings.deleteCategory("family");
        eq("general", tv.settings.ancs().get("default_category"), "a deleted category moves to General");
        eq(fields(CHAT, "general", BELL, "doorbell"), tv.settings.ancs().get("app_categories"), "for each app too");
        copy.keySet().retainAll(List.of("categories", "ancs"));
        tv.settings.put(copy);
        eq("family", tv.settings.ancs().get("default_category"), "a restored copy brings both back");

        String[] expected = {"cannot receive", "Allow nearby devices", "Turn on Bluetooth", "Starting", "open Settings", "Connected to Sam’s iPhone. No apps are allowed",
                "Connected to Sam’s iPhone, iPad."};
        Map<String, Object> status = fields("supported", false, "permission_granted", false, "bluetooth_on", false, "advertising", false, "connected_devices", List.of());
        Map<String, Object> rules = new HashMap<>(defaults);
        Object[][] steps = {{}, {"supported", true}, {"permission_granted", true}, {"bluetooth_on", true}, {"advertising", true},
                {"connected_devices", List.of("Sam’s iPhone")}, {"connected_devices", List.of("Sam’s iPhone", "iPad")}};
        for (int i = 0; i < steps.length; i++) {
            if (steps[i].length > 0) status.put((String) steps[i][0], steps[i][1]);
            if (i == 6) rules.put("allow_apps", List.of(CHAT));
            String next = SettingsModel.ancsStatus(status, rules, true);
            check(next.contains(expected[i]), "next step " + i + ": " + next);
            check(next.equals(SettingsModel.ancsStatus(status, rules, false)) == (i != 4), "only the pairing step depends on the Android version");
        }
        Map<String, Object> named = new HashMap<>(status);
        named.put("connected_devices", List.of());
        named.put("bluetooth_name", "GoogleTV8650");
        check(SettingsModel.ancsStatus(named, rules, true).contains("choose GoogleTV8650."), "pairing step names the TV's Bluetooth adapter");
        named.put("bluetooth_name", "   ");
        check(SettingsModel.ancsStatus(named, rules, true).contains("choose this TV."), "blank Bluetooth name falls back cleanly");
        eq(null, AncsProtocol.cleanName(null), "null Bluetooth name");
        eq(null, AncsProtocol.cleanName(" \u00A0\u2000\u3000\t\n "), "Unicode-only whitespace Bluetooth name is blank");
        // good-test: 2026-12-15 — saved device names must strip directional and control characters.
        eq("Living Room TV", AncsProtocol.cleanName("\u202ELiving\u0007 Room\u00A0TV\u2000"), "controls and bidi stripped");
        String withEmoji = "a".repeat(63) + "\uD83D\uDE00";
        String cleaned = AncsProtocol.cleanName(withEmoji);
        eq("a".repeat(63), cleaned, "truncation never splits a surrogate pair");
        check(!Character.isHighSurrogate(cleaned.charAt(cleaned.length() - 1)), "no trailing lone high surrogate");
    }
}
