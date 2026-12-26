package co.tbrkr.herald;

import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Messenger;
import android.os.SystemClock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static co.tbrkr.herald.BridgeWire.*;
import static co.tbrkr.herald.RemoteBridgeContract.*;

/**
 * Herald's side of the Remote Keys bridge (the real RemoteBridgeHost) against a scripted add-on, on
 * the Android test doubles in app/test/android-stubs. Mirrors the review probes HostCheck and the
 * host half of DelayedCheck, each with a control that shows the same request runs when it is still
 * valid. tools/build.sh runs it through co.tbrkr.herald.remote.RemoteKeysServiceTest.
 * PLAN-20261215-remote-keys-addon review findings 3, 4 and 6.
 */
public final class BridgeHostTest {
    /** One event-only learned key (Pro) and one free HUD key. */
    static final String RED = "{\"id\":\"red\",\"name\":\"Red\",\"key_code\":183,\"device\":null,\"device_name\":null,"
            + "\"press\":\"event\",\"hold\":\"none\",\"double\":\"none\",\"keep_normal\":false}";
    static final String RED_AS_HUD = "{\"id\":\"red\",\"name\":\"Red\",\"key_code\":184,\"device\":null,\"device_name\":null,"
            + "\"press\":\"hud\",\"hold\":\"none\",\"double\":\"none\",\"keep_normal\":false}";

    private BridgeHostTest() {}

    /** The scripted add-on: its session and the inbox Herald answers to. */
    private static final class Peer {
        final long sid;
        final Messenger inbox = new Messenger(new Handler(Looper.getMainLooper(), msg -> true));

        Peer(long sid) { this.sid = sid; }

        void say(int what, Object... kv) { toHerald(ADDON_UID, inbox, what, sid, kv); }

        void hello() {
            say(MSG_HELLO, KEY_SUPPORTED_MODES, 0b1111, KEY_FILTERING, true);
            Handler.runDue();
        }

        Bundle config() {
            Messenger.Sent s = last(MSG_CONFIG);
            if (s == null || s.to != inbox) throw new AssertionError("no config for this session");
            return s.msg.peekData();
        }

        long gen() { return config().getLong(KEY_CONFIG_GEN, 0); }

        long rev() { return config().getLong(KEY_KEYS_REVISION, -1); }

        void key(String id, long gen, long rev) {
            say(MSG_TRIGGER_KEY, KEY_ID, id, KEY_NAME, "Red", KEY_GESTURE, "single_press", KEY_ACTION, "event",
                    KEY_CONFIG_GEN, gen, KEY_KEYS_REVISION, rev);
        }

        void classic(long gesture, long gen, String parked, long deadline) {
            say(MSG_TRIGGER_CLASSIC, KEY_GESTURE_ID, gesture, KEY_CONFIG_GEN, gen, KEY_TARGET_HUD, false,
                    KEY_PARKED_MONITOR_KEY, parked, KEY_DEADLINE, deadline);
        }

        /** took_focus of the last classic answer, or null when Herald sent none. */
        Boolean took(long gesture) {
            Boolean took = null;
            for (Messenger.Sent s : sent(MSG_TRIGGER_CLASSIC_RESULT)) {
                if (s.to == inbox && s.msg.peekData().getLong(KEY_GESTURE_ID, 0) == gesture)
                    took = s.msg.peekData().getBoolean(KEY_TOOK_FOCUS, false);
            }
            return took;
        }
    }

    private static HeraldService herald() {
        HeraldService h = reset();
        h.keysForTest(1, "[" + RED + "]");
        return h;
    }

    public static void run() throws Exception {
        copiedHelpers();
        queuedThenBye();
        byeAloneEndsSession();
        builtinAndPro();
        builtinHandover();
        pausedGeneration();
        staleRevision();
        staleClassicGeneration();
        classicDeadline();
        captures();
        navigation();
        strangers();
    }

    /** The MonitorShortcut test double copies the real descriptor/shown clean-ups word for word. */
    private static void copiedHelpers() throws Exception {
        String root = System.getProperty("herald.root", "/src");
        String real = new String(Files.readAllBytes(Paths.get(root, "app/src/co/tbrkr/herald/MonitorShortcut.java")),
                StandardCharsets.UTF_8);
        String copy = new String(Files.readAllBytes(Paths.get(root, "app/test/bridge/co/tbrkr/herald/MonitorShortcut.java")),
                StandardCharsets.UTF_8);
        String helpers = real.substring(real.indexOf("    static String descriptor(String raw)"),
                real.indexOf("\n    }", real.indexOf("    static String shown(String raw)")) + 6);
        check(copy.contains(helpers.trim()), "the MonitorShortcut double carries the real descriptor and shown");
    }

    /** HostCheck: a learned and a classic trigger queued for the main thread, then MSG_BYE: nothing runs. */
    private static void queuedThenBye() {
        HeraldService h = herald();
        Peer p = new Peer(3);
        p.hello();
        long gen = p.gen(), rev = p.rev();
        eq(1L, rev, "config carries the key revision");
        // Control: the same two triggers run while the session holds.
        p.key("red", gen, rev);
        p.classic(1, gen, "A", SystemClock.elapsedRealtime() + CLASSIC_ACK_TIMEOUT_MS);
        Handler.runDue();
        eq(1, h.remoteKeyEventsForTest().size(), "control: learned trigger emits remote.key");
        eq(1, h.focused.size(), "control: classic trigger focuses the parked monitor");
        eq(Boolean.TRUE, p.took(1), "control: classic answer took_focus=true");

        h.focused.clear();
        p.key("red", gen, rev);
        p.classic(2, gen, "A", SystemClock.elapsedRealtime() + CLASSIC_ACK_TIMEOUT_MS);
        p.say(MSG_BYE);
        Handler.runDue();
        eq(false, bound(), "queued -> BYE -> run: bound");
        eq(1, h.remoteKeyEventsForTest().size(), "queued -> BYE -> run: remote.key");
        eq(0, h.focused.size(), "queued -> BYE -> run: focus");
        eq(null, p.took(2), "queued -> BYE -> run: no answer to an ended session");
        System.out.println("PASS bridge host: learned and classic triggers queued before MSG_BYE run nothing"
                + " (bound=false remote.key=0 focus=0); the same triggers run in a live session");
    }

    /** MSG_BYE alone ends the session, unlinks the death recipient and fails waits, while the binder lives. */
    private static void byeAloneEndsSession() throws Exception {
        herald();
        Peer p = new Peer(4);
        p.hello();
        Binder peerBinder = (Binder) p.inbox.getBinder();
        eq(1, peerBinder.linkedForTest(), "hello links to the add-on's death");
        CompletableFuture<Map<String, Object>> capture = capture(false);
        p.say(MSG_BYE);
        eq(true, peerBinder.isAliveForTest(), "the add-on's binder is still alive");
        eq(false, bound(), "BYE: bound");
        eq(0, peerBinder.linkedForTest(), "BYE: death recipient unlinked");
        eq(true, capture.isCompletedExceptionally(), "BYE: a waiting capture fails");
        eq(false, learning(), "BYE: learning");
        // A BYE for another session ends nothing.
        Peer q = new Peer(5);
        q.hello();
        p.say(MSG_BYE);
        eq(true, bound(), "a stale session's BYE leaves the new session");
        System.out.println("PASS bridge host: MSG_BYE alone ends the session while the add-on's binder lives"
                + " (unlinked, capture failed); a stale BYE ends nothing");
    }

    /** HostCheck: built-in shortcut in charge, then Pro expired, while triggers wait for the main thread. */
    private static void builtinAndPro() {
        HeraldService h = herald();
        Peer p = new Peer(6);
        p.hello();
        long gen = p.gen(), rev = p.rev();
        p.key("red", gen, rev);
        p.classic(1, gen, "A", SystemClock.elapsedRealtime() + CLASSIC_ACK_TIMEOUT_MS);
        RemoteShortcutHost.builtin = true;
        Handler.runDue();
        eq(0, h.remoteKeyEventsForTest().size(), "builtin: remote.key");
        eq(0, h.focused.size(), "builtin: focus");
        eq(Boolean.FALSE, p.took(1), "builtin: classic answered took_focus=false");
        RemoteShortcutHost.builtin = false;
        Handler.runDue();
        p.key("red", gen, rev);
        h.pro = false;
        Handler.runDue();
        eq(0, h.remoteKeyEventsForTest().size(), "Pro expired: remote.key");
        h.pro = true;
        p.key("red", gen, rev);
        Handler.runDue();
        eq(1, h.remoteKeyEventsForTest().size(), "control: Pro back, remote.key");
        System.out.println("PASS bridge host: queued triggers run nothing once the built-in shortcut is in charge"
                + " (remote.key=0 focus=0, took_focus=false) or Pro has expired (remote.key=0)");
    }

    /** On Google Play the built-in shortcut can be turned on and off again while the add-on stays bound. */
    private static void builtinHandover() {
        HeraldService h = herald();
        Peer p = new Peer(62);
        p.hello();
        long gen = p.gen(), rev = p.rev();
        RemoteShortcutHost.builtin = true;
        pushConfig();
        Handler.runDue();
        eq(false, p.config().getBoolean(KEY_ACTIVE, true), "built-in turned on: the add-on goes idle");
        eq(REASON_BUILTIN_ACTIVE, p.config().getString(KEY_INACTIVE_REASON), "built-in turned on: reason");
        RemoteShortcutHost.builtin = false;
        pushConfig();
        Handler.runDue();
        eq(true, p.config().getBoolean(KEY_ACTIVE, false), "built-in turned off: the add-on takes over");
        p.key("red", gen, rev);
        Handler.runDue();
        eq(0, h.remoteKeyEventsForTest().size(), "a press decided before the handover runs nothing");
        p.key("red", p.gen(), p.rev());
        Handler.runDue();
        eq(1, h.remoteKeyEventsForTest().size(), "one press after the handover runs once");
        System.out.println("PASS bridge host: the add-on goes idle when the built-in shortcut is turned on and runs"
                + " each press once after it is turned off");
    }

    private static void pausedGeneration() {
        HeraldService h = herald();
        Peer p = new Peer(61);
        p.hello();
        long gen = p.gen(), rev = p.rev();
        p.key("red", gen, rev);
        p.classic(17, gen, "A", SystemClock.elapsedRealtime() + CLASSIC_ACK_TIMEOUT_MS);
        pause(true);
        check(p.config().getBoolean(KEY_PAUSED, false), "pause in bridge config");
        check(p.config().getBoolean(KEY_ACTIVE, false), "navigation stays available");
        eq(0, p.config().getInt(KEY_MODE, -1), "legacy add-on mode off");
        eq("[]", p.config().getString(KEY_KEYS_JSON), "no learned keys for legacy add-on");
        eq(null, p.config().getString(KEY_PARKED_MONITOR_KEY), "no legacy target");
        eq("409 shortcuts paused", learn(100), "pause refuses capture");
        pause(false);
        check(p.gen() > gen, "rapid pause/resume invalidates in-flight gestures");
        eq(rev, p.rev(), "pause never replaces mappings");
        Handler.runDue();
        eq(0, h.remoteKeyEventsForTest().size(), "stale key after resume");
        eq(0, h.focused.size(), "stale classic after resume");
        eq(Boolean.FALSE, p.took(17), "stale classic refused");
        System.out.println("PASS pause preserves navigation and assignments and rejects in-flight triggers");
    }

    /** A learned trigger decided on revision N runs nothing once the same id names another key (N+1). */
    private static void staleRevision() {
        HeraldService h = herald();
        Peer p = new Peer(7);
        p.hello();
        long gen = p.gen();
        eq(1L, p.rev(), "revision N");
        p.key("red", gen, 1);
        h.keysForTest(2, "[" + RED + "]"); // Replaced: same id, new revision, config not yet resent.
        pushConfig();
        Handler.runDue();
        eq(0, h.remoteKeyEventsForTest().size(), "rev N trigger after rev N+1 replaced the mapping: remote.key");
        eq(2L, p.rev(), "Herald sent revision N+1");
        p.key("red", gen, 2);
        Handler.runDue();
        eq(0, h.remoteKeyEventsForTest().size(), "rev N+1 with the superseded generation: remote.key");
        p.key("red", p.gen(), 2);
        Handler.runDue();
        eq(1, h.remoteKeyEventsForTest().size(), "control: current generation and revision, remote.key");
        Map<String, Object> event = h.remoteKeyEventsForTest().get(0);
        eq("red|Red|single_press", event.get("key") + "|" + event.get("name") + "|" + event.get("gesture"),
                "the event comes from Herald's live mapping");
        System.out.println("PASS bridge host: a learned trigger for revision N runs nothing after the mapping"
                + " was replaced at N+1, nor for an older config generation (remote.key=0)");
    }

    /** A classic request for generation G runs nothing once G+1 is published or Herald changed unsent. */
    private static void staleClassicGeneration() {
        HeraldService h = herald();
        Peer p = new Peer(8);
        p.hello();
        long g = p.gen();
        h.parkedKey = "B";
        pushConfig();
        Handler.runDue();
        eq(g + 1, p.gen(), "Herald published G+1");
        p.classic(1, g, "A", SystemClock.elapsedRealtime() + CLASSIC_ACK_TIMEOUT_MS);
        Handler.runDue();
        eq(0, h.focused.size(), "classic gen G after G+1: focus");
        eq(Boolean.FALSE, p.took(1), "classic gen G after G+1: took_focus=false");
        // Changed but not yet sent: the request's generation is current, the snapshot is not.
        h.parkedKey = "C";
        p.classic(2, g + 1, "B", SystemClock.elapsedRealtime() + CLASSIC_ACK_TIMEOUT_MS);
        Handler.runDue();
        eq(0, h.focused.size(), "classic on an unsent change: focus");
        eq(Boolean.FALSE, p.took(2), "classic on an unsent change: took_focus=false");
        eq(g + 2, p.gen(), "the unsent change went out at once");
        eq("C", p.config().getString(KEY_PARKED_MONITOR_KEY), "with the new parked monitor");
        p.classic(3, g + 2, "C", SystemClock.elapsedRealtime() + CLASSIC_ACK_TIMEOUT_MS);
        Handler.runDue();
        eq("[C]", h.focused.toString(), "control: current generation focuses");
        System.out.println("PASS bridge host: a classic request for config generation G takes no focus after G+1"
                + " or an unsent change (focus=0, took_focus=false; the change is sent at once)");
    }

    /** DelayedCheck: the main thread reaches a classic request 350 ms after it was sent; its deadline was 300 ms. */
    private static void classicDeadline() {
        HeraldService h = herald();
        Peer p = new Peer(9);
        p.hello();
        long gen = p.gen();
        p.classic(1, gen, "A", SystemClock.elapsedRealtime() + CLASSIC_ACK_TIMEOUT_MS);
        SystemClock.setUptimeForTest(SystemClock.uptimeMillis() + 350); // The main thread was busy.
        Handler.runDue();
        eq(0, h.focused.size(), "delayed classic host processing at 350ms: focus");
        eq(Boolean.FALSE, p.took(1), "delayed classic: took_focus=false so the add-on replays");
        p.classic(2, gen, "A", SystemClock.elapsedRealtime() + CLASSIC_ACK_TIMEOUT_MS);
        SystemClock.setUptimeForTest(SystemClock.uptimeMillis() + CLASSIC_ACK_TIMEOUT_MS);
        Handler.runDue();
        eq(0, h.focused.size(), "at the exact 300ms deadline tick: focus");
        eq(Boolean.FALSE, p.took(2), "at the exact 300ms deadline tick: took_focus=false");
        p.classic(3, gen, "A", SystemClock.elapsedRealtime() + CLASSIC_ACK_TIMEOUT_MS);
        SystemClock.setUptimeForTest(SystemClock.uptimeMillis() + CLASSIC_ACK_TIMEOUT_MS - 1);
        Handler.runDue();
        eq(1, h.focused.size(), "control: before the deadline (299ms), focus");
        p.classic(4, gen, "A", 0);
        Handler.runDue();
        eq(1, h.focused.size(), "a classic request without a deadline: focus");
        System.out.println("PASS bridge host: a classic request reaching the main thread after its 300 ms deadline"
                + " (350 ms) takes no focus and answers took_focus=false");
    }

    /** HostCheck and DelayedCheck: capture cancel, the add-on's refusal and unbind mid-capture. */
    private static void captures() throws Exception {
        herald();
        Peer p = new Peer(10);
        p.hello();
        CompletableFuture<Map<String, Object>> capture = capture(true);
        eq(MSG_LEARN_START, Messenger.SENT.get(Messenger.SENT.size() - 1).msg.what, "capture starts the add-on");
        capture.cancel(false);
        eq(MSG_LEARN_CANCEL, Messenger.SENT.get(Messenger.SENT.size() - 1).msg.what, "cancel sent");
        eq(false, learning(), "cancel: pending");

        // The add-on refuses (no active config): learn answers 409 at once, not after its timeout.
        CompletableFuture<String> learned = CompletableFuture.supplyAsync(() -> learn(10_000));
        long capture2 = await(MSG_LEARN_START, 1).msg.peekData().getLong(KEY_CAPTURE_ID, 0);
        long started = System.nanoTime();
        p.say(MSG_LEARN_REFUSED, KEY_CAPTURE_ID, capture2);
        eq("409 shortcut off", learned.get(5, TimeUnit.SECONDS), "refused learn");
        check(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5), "refused learn answers promptly");
        eq(false, learning(), "refused: pending");

        capture = capture(true);
        pause(true);
        pause(false);
        checkCaptureReason(capture, "shortcuts paused");

        capture = capture(true);
        unbind();
        pause(true);
        checkCaptureReason(capture, "shortcut off");
        eq(true, capture.isCompletedExceptionally(), "unbind: capture failed");
        eq(false, learning(), "unbind: learning");
        System.out.println("PASS bridge host: a cancelled capture sends MSG_LEARN_CANCEL, MSG_LEARN_REFUSED fails"
                + " learn with 409 at once, and unbind fails a waiting capture");
    }

    /** Delay delivery until a preference change would hide the original reason. */
    private static void checkCaptureReason(CompletableFuture<Map<String, Object>> capture, String reason) {
        eq(reason, capture.handle((result, error) -> RemoteKeys.captureReason(error)).join(), "TV capture reason");
        try {
            Api.awaitRemoteKey(capture, 100);
            throw new AssertionError("canceled capture succeeded");
        } catch (Api.Failure error) {
            eq(409, error.status, "capture conflict");
            eq(reason, error.getMessage(), "delayed learn response");
        }
    }

    /** HostCheck and DelayedCheck: Home/Back with no answer, a late answer, and unbind while waiting. */
    private static void navigation() throws Exception {
        herald();
        Peer p = new Peer(11);
        p.hello();
        long before = SystemClock.elapsedRealtime();
        eq("TIMEOUT", navigate(GLOBAL_ACTION_BACK, 100), "no nav response");
        Bundle nav = last(MSG_NAVIGATE).msg.peekData();
        eq(before + 100, nav.getLong(KEY_DEADLINE, 0), "the command carries elapsedRealtime + timeout");
        long lateId = nav.getLong(KEY_NAV_ID, 0);

        CompletableFuture<String> second = CompletableFuture.supplyAsync(() -> navigate(GLOBAL_ACTION_HOME, 5_000));
        long secondId = await(MSG_NAVIGATE, 1).msg.peekData().getLong(KEY_NAV_ID, 0);
        p.say(MSG_NAV_RESULT, KEY_NAV_ID, lateId, KEY_OK, true); // The timed-out command's late ack.
        Thread.sleep(50);
        eq(false, second.isDone(), "a late ack completes no other command");
        p.say(MSG_NAV_RESULT, KEY_NAV_ID, secondId, KEY_OK, true);
        eq("OK", second.get(5, TimeUnit.SECONDS), "control: the matching ack");

        CompletableFuture<String> third = CompletableFuture.supplyAsync(() -> navigate(GLOBAL_ACTION_HOME, 5_000));
        await(MSG_NAVIGATE, 2);
        unbind();
        eq("DISCONNECTED", third.get(5, TimeUnit.SECONDS), "unbind mid nav");
        eq("REFUSED", navigate(GLOBAL_ACTION_DPAD_CENTER_FOR_TEST, 100), "only Home and Back");
        System.out.println("PASS bridge host: Home/Back carries a monotonic deadline (TIMEOUT after it), a late ack"
                + " completes nothing, unbind mid-navigation answers DISCONNECTED");
    }

    private static final int GLOBAL_ACTION_DPAD_CENTER_FOR_TEST = 20;

    /** Only the add-on's own UID with Herald's signature opens a session. */
    private static void strangers() {
        herald();
        Peer p = new Peer(12);
        toHerald(OTHER_UID, p.inbox, MSG_HELLO, p.sid, KEY_SUPPORTED_MODES, 0b1111);
        eq(false, bound(), "a stranger's hello");
        android.content.pm.PackageManager.sameSignerForTest = false;
        p.hello();
        eq(false, bound(), "a differently signed add-on's hello");
        android.content.pm.PackageManager.sameSignerForTest = true;
        p.hello();
        eq(true, bound(), "control: the add-on's hello");
        System.out.println("PASS bridge host: messages from another UID or signer open no session");
    }

    // ---- Assertions ----

    public static void eq(Object want, Object got, String what) {
        if (want == null ? got != null : !want.equals(got))
            throw new AssertionError(what + ": want " + want + ", got " + got);
    }

    public static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
