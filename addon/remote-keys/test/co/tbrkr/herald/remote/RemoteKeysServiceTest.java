package co.tbrkr.herald.remote;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Messenger;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import co.tbrkr.herald.BridgeHostTest;
import co.tbrkr.herald.BridgeWire;
import co.tbrkr.herald.HeraldService;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static co.tbrkr.herald.BridgeHostTest.check;
import static co.tbrkr.herald.BridgeHostTest.eq;
import static co.tbrkr.herald.BridgeWire.*;
import static co.tbrkr.herald.RemoteBridgeContract.*;

/**
 * The Herald Remote Keys add-on's AccessibilityService (the real RemoteKeysService) on the Android
 * test doubles in app/test/android-stubs: against a scripted Herald, mirroring the review probe
 * AddonCheck, and end to end against the real RemoteBridgeHost, mirroring DelayedCheck. Runs the
 * host tests (BridgeHostTest) first. tools/build.sh compiles and runs it; nothing here is packaged.
 * PLAN-20261215-remote-keys-addon review findings 2 to 6.
 */
public final class RemoteKeysServiceTest {
    private static final int REMOTE = 7;
    private static final String RED = "[{\"id\":\"red\",\"name\":\"Red\",\"key_code\":183,\"device\":null,"
            + "\"device_name\":null,\"press\":\"event\",\"hold\":\"none\",\"double\":\"none\",\"keep_normal\":false}]";

    private RemoteKeysServiceTest() {}

    public static void main(String[] args) throws Exception {
        BridgeHostTest.run();
        consent();
        classicSnapshot();
        independentReplays();
        disconnectDuringPendingAck();
        inactiveCleanup();
        noConfigRefuses();
        malformedKeepsBoundary();
        navigationDeadline();
        learnedTriggerEchoes();
        endToEndNavigation();
        endToEndClassic();
        endToEndCapture();
        learnedReleases();
        missingRelease();
        pauseAndResume();
        endToEndRevision();
        endToEndPendingGestureReplaced();
        delayedAddonClassicDeadline();
        volumeRepeatStopsOnTransition();
        System.out.println("PASS remote keys bridge: JVM regression tests for review findings 2-6 (host, add-on, end to end)");
    }

    /** One add-on process: the service Android binds, talking to the real Herald or a scripted one. */
    private static final class Addon {
        final RemoteKeysService s = new RemoteKeysService();
        final Binder herald;
        Messenger inbox;
        long sid;

        Addon(boolean scripted) {
            s.setPackageNameForTest(ADDON_PACKAGE);
            herald = scripted ? new Binder() : BridgeWire.heraldBinder;
            InputDevice.addForTest(REMOTE, "remote-descriptor-1", "Remote G20");
        }

        /** Android binds the AccessibilityService and, once it binds Herald, hands it Herald's binder. */
        Addon start() {
            int before = Context.BOUND.size();
            s.connectForTest();
            if (Context.BOUND.size() > before) bindHerald();
            return this;
        }

        void bindHerald() {
            Context.BOUND.get(Context.BOUND.size() - 1)
                    .onServiceConnected(new ComponentName(HERALD_PACKAGE, BRIDGE_SERVICE_CLASS), herald);
            session();
        }

        void session() {
            Messenger.Sent hello = last(MSG_HELLO);
            sid = hello.msg.peekData().getLong(KEY_SESSION_ID, 0);
            inbox = hello.msg.replyTo;
        }

        ServiceConnection binding() { return Context.BOUND.get(Context.BOUND.size() - 1); }

        /** A scripted Herald's config: active, Hold Back, parked monitor parked, keys at revision rev. */
        void config(long gen, String parked, String keys, long rev) {
            toAddon(inbox, MSG_CONFIG, sid, KEY_CONFIG_GEN, gen, KEY_ACTIVE, true, KEY_INACTIVE_REASON, REASON_NONE,
                    KEY_MODE, 2, KEY_TARGET_HUD, false, KEY_HUD_READY, false, KEY_PARKED_MONITOR_KEY, parked,
                    KEY_KEYS_JSON, keys, KEY_KEYS_REVISION, rev);
        }

        void say(int what, Object... kv) { toAddon(inbox, what, sid, kv); }

        boolean down(int code) {
            long now = SystemClock.uptimeMillis();
            return s.keyForTest(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, 0, REMOTE, 0));
        }

        boolean up(int code, long downAt) {
            return s.keyForTest(new KeyEvent(downAt, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, 0, REMOTE, 0));
        }

        /** A short press: down, 50 ms, up. */
        void tap(int code) {
            long at = SystemClock.uptimeMillis();
            down(code);
            Handler.advance(50);
            up(code, at);
        }

        List<Integer> actions() { return s.globalActionsForTest; }

        boolean filtering() { return s.filteringForTest(); }
    }

    private static void consentStored() {
        RemoteKeysService.recordConsent(new Context());
    }

    private static Bundle lastData(int what) {
        Messenger.Sent s = last(what);
        if (s == null) throw new AssertionError("the add-on sent no message " + what);
        return s.msg.peekData();
    }

    // ---- Consent (finding 2) ----

    private static void consent() {
        reset();
        Addon a = new Addon(false);
        a.s.connectForTest();
        eq(0, Context.BOUND.size(), "no consent: Herald is not bound");
        eq(false, a.filtering(), "no consent: key filtering");
        eq(RemoteKeysService.BRIDGE_CONSENT_REQUIRED, RemoteKeysService.bridgeStatus().bridge, "no consent: status");
        eq(false, a.down(KeyEvent.KEYCODE_BACK), "no consent: Back consumed");
        eq(false, a.down(183), "no consent: a learnable key consumed");
        RemoteKeysService.requestReconnect(); // Herald's wake broadcast
        eq(0, Context.BOUND.size(), "no consent: Herald's wake binds nothing");
        eq(0, Messenger.SENT.size(), "no consent: messages sent");

        // SetupActivity's Agree, with Accessibility already on: the bound service activates at once.
        RemoteKeysService.recordConsent(a.s);
        eq(true, RemoteKeysService.consentAccepted(a.s), "consent stored");
        eq(1, Context.BOUND.size(), "consent: Herald bound in-process");
        a.bindHerald();
        pump();
        eq(true, bound(), "consent: session open");
        eq(RemoteKeysService.BRIDGE_CONNECTED, RemoteKeysService.bridgeStatus().bridge, "consent: status");
        eq(true, a.filtering(), "consent: Hold Back filters keys");

        // Accessibility off and on again (or a reboot): the stored consent activates without a prompt.
        a.s.onUnbind(null);
        pump();
        eq(false, bound(), "Accessibility off: Herald saw MSG_BYE");
        Addon b = new Addon(false).start();
        pump();
        eq(2, Context.BOUND.size(), "stored consent: the next bind binds Herald");
        eq(true, bound(), "stored consent: session open");
        eq(true, b.filtering(), "stored consent: filtering");
        System.out.println("PASS remote keys consent: without consent_accepted the bound service stays dormant"
                + " (no bind, filter=false, keys passed on, status consent_required); Agree activates the"
                + " connected service at once; a later bind activates without asking again");
    }

    // ---- Classic Hold Back (finding 4) ----

    private static Addon scripted() {
        reset();
        consentStored();
        Addon a = new Addon(true).start();
        a.config(1, "A", "[]", 0);
        return a;
    }

    /** AddonCheck: down while the config parks A, config moves to B, the hold still asks for A on gen 1. */
    private static void classicSnapshot() {
        Addon a = scripted();
        eq(true, a.down(KeyEvent.KEYCODE_BACK), "Hold Back down consumed");
        a.config(2, "B", "[]", 0);
        long sentAt = SystemClock.elapsedRealtime() + 400;
        Handler.advance(400);
        Bundle d = lastData(MSG_TRIGGER_CLASSIC);
        eq("A", d.getString(KEY_PARKED_MONITOR_KEY), "down on A -> config B -> hold sends parked_monitor_key");
        eq(1L, d.getLong(KEY_CONFIG_GEN, 0), "down on A -> config B -> hold sends config_gen");
        eq(false, d.getBoolean(KEY_TARGET_HUD, true), "hold sends target_hud from key-down");
        eq(sentAt + CLASSIC_ACK_TIMEOUT_MS, d.getLong(KEY_DEADLINE, 0), "hold sends a monotonic deadline");
        System.out.println("PASS remote keys classic: a hold asks for the target, config_gen and deadline taken at"
                + " key-down (A, gen 1), never the config that arrived while held (B, gen 2)");
    }

    /** AddonCheck: an unanswered hold, then a quick short press within its fallback: both replay. */
    private static void independentReplays() {
        Addon a = scripted();
        long first = SystemClock.uptimeMillis();
        a.down(KeyEvent.KEYCODE_BACK);
        Handler.advance(400);
        long g1 = lastData(MSG_TRIGGER_CLASSIC).getLong(KEY_GESTURE_ID, 0);
        Handler.advance(100);
        a.up(KeyEvent.KEYCODE_BACK, first);
        eq("[]", a.actions().toString(), "unanswered hold: waits for Herald until the deadline");
        Handler.advance(50);
        a.tap(KeyEvent.KEYCODE_BACK);
        eq("[1]", a.actions().toString(), "the short press replays at once");
        Handler.advance(400);
        eq("[1, 1]", a.actions().toString(), "no ack, followed within fallback by short press: replay count");
        a.say(MSG_TRIGGER_CLASSIC_RESULT, KEY_GESTURE_ID, g1, KEY_TOOK_FOCUS, true);
        eq(2, a.actions().size(), "an answer after the fallback replays nothing more");

        // Herald takes focus after the release but before the deadline: no replay.
        long second = SystemClock.uptimeMillis();
        a.down(KeyEvent.KEYCODE_BACK);
        Handler.advance(400);
        long g3 = lastData(MSG_TRIGGER_CLASSIC).getLong(KEY_GESTURE_ID, 0);
        Handler.advance(50);
        a.up(KeyEvent.KEYCODE_BACK, second);
        a.tap(KeyEvent.KEYCODE_BACK);
        eq(3, a.actions().size(), "the second quick press replays at once");
        a.say(MSG_TRIGGER_CLASSIC_RESULT, KEY_GESTURE_ID, g3, KEY_TOOK_FOCUS, true);
        Handler.advance(1000);
        eq(3, a.actions().size(), "took_focus=true for the earlier hold: it never replays");
        System.out.println("PASS remote keys classic: replays wait per request id; an unanswered hold and a quick"
                + " short press both replay (2), a hold Herald answered took_focus=true never does");
    }

    /** Herald dies while a released hold waits for its answer: nothing replays, a late answer is ignored. */
    private static void disconnectDuringPendingAck() {
        Addon a = scripted();
        long at = SystemClock.uptimeMillis();
        a.down(KeyEvent.KEYCODE_BACK);
        Handler.advance(400);
        long g = lastData(MSG_TRIGGER_CLASSIC).getLong(KEY_GESTURE_ID, 0);
        long oldSid = a.sid;
        Handler.advance(50);
        a.up(KeyEvent.KEYCODE_BACK, at);
        a.binding().onServiceDisconnected(new ComponentName(HERALD_PACKAGE, BRIDGE_SERVICE_CLASS));
        Handler.advance(1000);
        eq("[]", a.actions().toString(), "disconnect during pending ack: replays");
        eq(false, a.filtering(), "disconnect during pending ack: filter");
        toAddon(a.inbox, MSG_TRIGGER_CLASSIC_RESULT, oldSid, KEY_GESTURE_ID, g, KEY_TOOK_FOCUS, false);
        eq("[]", a.actions().toString(), "an answer for the ended session");
        eq(false, a.down(KeyEvent.KEYCODE_BACK), "after disconnect Back passes");
        System.out.println("PASS remote keys classic: Herald disconnecting while a hold waits for took_focus cancels"
                + " the replay; the old session's late answer does nothing; filter=false");
    }

    // ---- Inactive cleanup (finding 5) ----

    /** AddonCheck: a capture, a held key and learned keys, then each way of going inactive. */
    private static void inactiveCleanup() {
        String[] cases = {REASON_STOPPED, REASON_BUILTIN_ACTIVE, "unknown", "protocol 2", "interrupt", "disconnect"};
        StringBuilder report = new StringBuilder();
        for (String reason : cases) {
            Addon a = scripted();
            a.config(2, "A", RED, 1);
            a.say(MSG_LEARN_START, KEY_CAPTURE_ID, 11L, KEY_TESTING, false, KEY_TIMEOUT_MS, 20_000L);
            long at = SystemClock.uptimeMillis();
            eq(true, a.filtering(), reason + ": filtering before");
            switch (reason) {
                case "protocol 2":
                    a.say(MSG_CONFIG, KEY_PROTOCOL, 2, KEY_CONFIG_GEN, 3L, KEY_ACTIVE, true, KEY_INACTIVE_REASON, REASON_NONE,
                            KEY_KEYS_JSON, "[]");
                    break;
                case "interrupt":
                    a.s.onInterrupt();
                    break;
                case "disconnect":
                    a.binding().onServiceDisconnected(new ComponentName(HERALD_PACKAGE, BRIDGE_SERVICE_CLASS));
                    break;
                default:
                    a.say(MSG_CONFIG, KEY_CONFIG_GEN, 3L, KEY_ACTIVE, false, KEY_INACTIVE_REASON, reason, KEY_KEYS_JSON, "[]");
                    break;
            }
            boolean filter = a.filtering();
            boolean statusFilter = RemoteKeysService.bridgeStatus().filtering;
            boolean consumed = a.down(183);
            boolean upConsumed = a.up(183, SystemClock.uptimeMillis());
            if (reason.equals("interrupt")) {
                eq(2, count(MSG_HELLO), "interrupt: the session starts over");
                a.session();
            }
            a.say(MSG_NAVIGATE, KEY_NAV_ID, 3L, KEY_GLOBAL_ACTION, GLOBAL_ACTION_BACK,
                    KEY_DEADLINE, SystemClock.elapsedRealtime() + 2000);
            Handler.advance(1000);
            eq(false, filter, reason + ": filter");
            eq(false, statusFilter, reason + ": status filtering");
            eq(false, consumed, reason + " while learning: consumed");
            eq(false, upConsumed, reason + ": key up consumed");
            eq(0, count(MSG_LEARN_RESULT), reason + " while learning: result sent");
            eq(0, count(MSG_TRIGGER_KEY), reason + ": learned trigger sent");
            eq("[]", a.actions().toString(), reason + ": global actions");
            if (!reason.equals("disconnect")) {
                eq(1, count(MSG_LEARN_REFUSED), reason + ": Herald's learn refused at once");
                Bundle nav = lastData(MSG_NAV_RESULT);
                eq(false, nav.getBoolean(KEY_OK, true), reason + ": navigation refused");
            }
            report.append(reason).append(" ");
        }
        System.out.println("PASS remote keys inactive cleanup: " + report.toString().trim() + " while learning:"
                + " filter=false consumed=false result sent=false global actions=0 (learn refused, nav ok=false)");
    }

    /** Learn and navigation before any config (or after an inactive one) are refused at once. */
    private static void noConfigRefuses() {
        reset();
        consentStored();
        Addon a = new Addon(true).start();
        a.say(MSG_LEARN_START, KEY_CAPTURE_ID, 5L, KEY_TESTING, true, KEY_TIMEOUT_MS, 20_000L);
        eq(5L, lastData(MSG_LEARN_REFUSED).getLong(KEY_CAPTURE_ID, 0), "no config: learn refused");
        eq(false, a.down(183), "no config: key consumed");
        a.say(MSG_NAVIGATE, KEY_NAV_ID, 4L, KEY_GLOBAL_ACTION, GLOBAL_ACTION_HOME,
                KEY_DEADLINE, SystemClock.elapsedRealtime() + 2000);
        eq(false, lastData(MSG_NAV_RESULT).getBoolean(KEY_OK, true), "no config: navigation refused");
        a.say(MSG_CONFIG, KEY_CONFIG_GEN, 1L, KEY_ACTIVE, false, KEY_INACTIVE_REASON, REASON_STOPPED, KEY_KEYS_JSON, "[]");
        a.say(MSG_LEARN_START, KEY_CAPTURE_ID, 6L, KEY_TESTING, false, KEY_TIMEOUT_MS, 20_000L);
        eq(6L, lastData(MSG_LEARN_REFUSED).getLong(KEY_CAPTURE_ID, 0), "stopped: learn refused");
        eq("[]", a.actions().toString(), "no config: global actions");
        System.out.println("PASS remote keys inactive cleanup: learn and Home/Back without an active config are"
                + " refused at once (MSG_LEARN_REFUSED, ok=false)");
    }

    /** A malformed, missing-gen or mismatched-protocol config never rolls back the highest generation seen. */
    private static void malformedKeepsBoundary() {
        Addon a = scripted();
        a.say(MSG_CONFIG, KEY_CONFIG_GEN, 5L, KEY_ACTIVE, false, KEY_INACTIVE_REASON, "unknown", KEY_KEYS_JSON, "[]");
        eq(false, a.filtering(), "malformed gen 5: filter");
        a.config(5, "A", "[]", 0);
        eq(false, a.filtering(), "a replayed gen 5 after the malformed one");
        a.config(4, "A", "[]", 0);
        eq(false, a.filtering(), "an older gen 4");
        a.config(6, "A", "[]", 0);
        eq(true, a.filtering(), "control: gen 6");
        // Protocol mismatch at gen 8 moves the boundary so an older valid gen 7 is ignored.
        a.say(MSG_CONFIG, KEY_PROTOCOL, 2, KEY_CONFIG_GEN, 8L, KEY_ACTIVE, true, KEY_INACTIVE_REASON, REASON_NONE,
                KEY_KEYS_JSON, RED);
        eq(false, a.filtering(), "protocol mismatch gen 8: filter");
        a.config(7, "A", RED, 1);
        eq(false, a.filtering(), "older valid gen 7 after protocol mismatch gen 8");
        eq(false, a.down(183), "older valid gen 7 after protocol mismatch gen 8: consumed");
        a.config(9, "A", RED, 1);
        eq(true, a.filtering(), "control: gen 9 after protocol mismatch gen 8");
        // Missing config_gen (<= 0) is malformed: clears filtering and any active capture instead of being ignored.
        a.say(MSG_LEARN_START, KEY_CAPTURE_ID, 22L, KEY_TESTING, false, KEY_TIMEOUT_MS, 20_000L);
        a.say(MSG_CONFIG, KEY_ACTIVE, true, KEY_INACTIVE_REASON, REASON_NONE, KEY_KEYS_JSON, "bad");
        eq(false, a.filtering(), "missing config_gen: filter");
        eq(false, a.down(183), "missing config_gen: consumed");
        eq(0, count(MSG_LEARN_RESULT), "missing config_gen: learn results");
        eq(22L, lastData(MSG_LEARN_REFUSED).getLong(KEY_CAPTURE_ID, 0), "missing config_gen: learn refused");
        System.out.println("PASS remote keys inactive cleanup: malformed, mismatched-protocol and missing-gen configs"
                + " clear filtering and preserve the generation boundary");
    }

    // ---- Navigation deadline (finding 6) ----

    private static void navigationDeadline() {
        Addon a = scripted();
        long now = SystemClock.elapsedRealtime();
        a.say(MSG_NAVIGATE, KEY_NAV_ID, 1L, KEY_GLOBAL_ACTION, GLOBAL_ACTION_BACK, KEY_DEADLINE, now - 1);
        eq(false, lastData(MSG_NAV_RESULT).getBoolean(KEY_OK, true), "past deadline: ok");
        a.say(MSG_NAVIGATE, KEY_NAV_ID, 2L, KEY_GLOBAL_ACTION, GLOBAL_ACTION_BACK);
        eq(false, lastData(MSG_NAV_RESULT).getBoolean(KEY_OK, true), "no deadline: ok");
        a.say(MSG_NAVIGATE, KEY_NAV_ID, 3L, KEY_GLOBAL_ACTION, GLOBAL_ACTION_HOME, KEY_DEADLINE, now);
        eq(false, lastData(MSG_NAV_RESULT).getBoolean(KEY_OK, true), "at exact deadline tick: ok");
        eq("[]", a.actions().toString(), "late or exact-tick navigation: global actions");
        a.say(MSG_NAVIGATE, KEY_NAV_ID, 4L, KEY_GLOBAL_ACTION, GLOBAL_ACTION_HOME, KEY_DEADLINE, now + 1);
        eq(true, lastData(MSG_NAV_RESULT).getBoolean(KEY_OK, false), "control: before deadline, ok");
        a.say(MSG_NAVIGATE, KEY_NAV_ID, 5L, KEY_GLOBAL_ACTION, 20, KEY_DEADLINE, now + 2000);
        eq(false, lastData(MSG_NAV_RESULT).getBoolean(KEY_OK, true), "only Home and Back");
        eq("[2]", a.actions().toString(), "global actions");
        System.out.println("PASS remote keys navigation: a command at or past its elapsedRealtime deadline (or without"
                + " one) runs no global action and answers ok=false");
    }

    // ---- Learned triggers (finding 3) ----

    private static void learnedTriggerEchoes() {
        Addon a = scripted();
        a.config(3, "A", RED, 7);
        a.tap(183);
        Handler.advance(1000);
        Bundle d = lastData(MSG_TRIGGER_KEY);
        eq("red|single_press|3|7", d.getString(KEY_ID) + "|" + d.getString(KEY_GESTURE) + "|"
                + d.getLong(KEY_CONFIG_GEN, 0) + "|" + d.getLong(KEY_KEYS_REVISION, 0), "learned trigger echoes gen and rev");
        System.out.println("PASS remote keys learned trigger: carries the config_gen and keys_revision it was decided on");
    }

    // ---- End to end: the real add-on and the real Herald bridge ----

    private static Addon connected(HeraldService[] herald, String keys) {
        HeraldService h = reset();
        if (keys != null) h.keysForTest(1, keys);
        herald[0] = h;
        consentStored();
        Addon a = new Addon(false).start();
        pump();
        check(bound(), "end to end: session open");
        return a;
    }

    private static void learnedReleases() {
        HeraldService[] h = new HeraldService[1];
        String hold = RED.replace("\"hold\":\"none\"", "\"hold\":\"event\"");
        String dbl = RED.replace("\"double\":\"none\"", "\"double\":\"event\"");
        for (String keys : List.of(RED, dbl, RED.replace("\"press\":\"event\"", "\"press\":\"hud\""))) {
            Addon a = connected(h, keys);
            for (int presses : new int[]{1, 2}) {
                if (presses == 2 && !keys.equals(dbl)) continue;
                if (presses == 2) a.tap(183);
                long at = SystemClock.uptimeMillis();
                check(a.down(183), "mapped down consumed");
                Handler.advance(60);
                check(a.s.keyForTest(new KeyEvent(at, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP,
                        183, 0, 0, REMOTE, 0, KeyEvent.FLAG_CANCELED)), "canceled up consumed");
                Handler.advance(600);
                pump();
                // good-test: 2026-12-17 — a cancelled press must not dispatch a learned shortcut.
                eq(0, h[0].remoteKeyEventsForTest().size(), "canceled press must not emit");
                eq(0, h[0].hudOpened, "canceled press must not open HUD");
            }
        }
        for (boolean delayed : new boolean[]{true, false}) {
            Addon a = connected(h, hold);
            long at = SystemClock.uptimeMillis();
            a.down(183);
            if (delayed) SystemClock.setUptimeForTest(at + 550);
            else Handler.advance(550);
            a.up(183, at);
            Handler.advance(600);
            pump();
            eq(List.of("long_press_start", "long_press_end"),
                    h[0].remoteKeyEventsForTest().stream().map(v -> v.get("gesture")).toList(),
                    "hold must survive delayed handler " + delayed);
        }
        System.out.println("PASS learned keys: canceled clicks and delayed hold release");
    }

    private static void missingRelease() {
        HeraldService[] h = new HeraldService[1];
        Addon a = connected(h, null);
        long at = SystemClock.uptimeMillis();
        check(a.down(4), "Back down consumed");
        Handler.advance(100);
        h[0].parkedKey = null;
        pushConfig();
        pump();
        check(a.filtering(), "still waiting for Back up");
        Handler.advance(20000);
        pump();
        check(!a.filtering(), "lost Back up must not strand the filter");
        check(!a.up(4, at), "orphan release passes");
        eq(List.of(), a.actions(), "never replay a lost press");
        System.out.println("PASS lost Back release drops filtering without replay");
    }

    private static void pauseAndResume() throws Exception {
        HeraldService[] h = new HeraldService[1];
        String dbl = RED.replace("\"double\":\"none\"", "\"double\":\"event\"");
        Addon a = connected(h, dbl);
        eq("shortcut_and_keys", statusField("filter_reason"), "classic and learned keys");
        check(!a.down(22), "unrelated D-pad passes");
        a.tap(183); // single waiting for its double window
        long at = SystemClock.uptimeMillis();
        a.down(4);
        CompletableFuture<Map<String, Object>> pending = capture(true);
        pump();
        eq("capture", statusField("filter_reason"), "capture reason changes while still filtering");
        pause(true);
        pump();
        check(pending.isCompletedExceptionally() && !learning(), "pause releases capture");
        check(bound() && !a.filtering(), "service bound without filtering");
        eq(false, statusField("filtering"), "pause acknowledged by the real add-on");
        check(!a.up(4, at) && !a.down(183) && !a.down(4), "paused keys pass through");
        Handler.advance(1000);
        pump();
        eq(0, h[0].remoteKeyEventsForTest().size(), "pause drops pending single");
        eq(List.of(), a.actions(), "pause drops queued Back");
        CompletableFuture<String> nav = CompletableFuture.supplyAsync(() -> navigate(GLOBAL_ACTION_HOME, 5000));
        await(MSG_NAVIGATE, 0);
        pump();
        eq("OK", nav.get(5, TimeUnit.SECONDS), "Home works while paused");
        pause(false);
        pump();
        check(a.filtering(), "resume restores mappings");
        a.tap(183);
        Handler.advance(600);
        pump();
        eq(1, h[0].remoteKeyEventsForTest().size(), "first press after resume");
        eq(1, h[0].revisionForTest(), "saved revision stays the same");

        a = connected(h, RED.replace("\"hold\":\"none\"", "\"hold\":\"event\""));
        at = SystemClock.uptimeMillis();
        a.down(183);
        Handler.advance(550);
        pump();
        pause(true);
        pump();
        a.up(183, at);
        Handler.advance(11000);
        pump();
        eq(List.of("long_press_start", "long_press_end"),
                h[0].remoteKeyEventsForTest().stream().map(v -> v.get("gesture")).toList(),
                "pause balances an announced hold exactly once");

        a = connected(h, null);
        h[0].parkedKey = null;
        pushConfig();
        pump();
        check(!a.filtering(), "starts idle");
        pending = capture(false);
        pump();
        check(a.down(183), "captured button");
        pump();
        check(pending.isDone(), "capture completed on down");
        eq("finishing_press", statusField("filter_reason"), "awaiting capture release");
        Handler.advance(20000);
        pump();
        check(!a.filtering(), "lost capture release drops filtering");
        eq("idle", statusField("filter_reason"), "idle reason");
        System.out.println("PASS pause clears pending input, retains navigation and resumes saved keys");
    }

    /** Home/Back delivery is bounded by the request deadline. */
    private static void endToEndNavigation() throws Exception {
        Addon a = connected(new HeraldService[1], null);
        CompletableFuture<String> ok = CompletableFuture.supplyAsync(() -> navigate(GLOBAL_ACTION_BACK, 5_000));
        await(MSG_NAVIGATE, 0);
        pump();
        eq("OK", ok.get(5, TimeUnit.SECONDS), "control: prompt navigation");
        eq("[1]", a.actions().toString(), "control: one global action");

        CompletableFuture<String> late = CompletableFuture.supplyAsync(() -> navigate(GLOBAL_ACTION_BACK, 100));
        Messenger.Sent command = await(MSG_NAVIGATE, 1);
        check(hold(MSG_NAVIGATE) == command, "the command is held back");
        eq("TIMEOUT", late.get(5, TimeUnit.SECONDS), "delayed navigation");
        SystemClock.setUptimeForTest(SystemClock.uptimeMillis() + 101); // Delivered after the deadline.
        deliver(command);
        pump();
        eq("[1]", a.actions().toString(), "after delivery of timed-out command actual add-on performGlobalAction calls");

        // An ack that arrives after Herald's timeout completes nothing; the next command is unaffected.
        CompletableFuture<String> slow = CompletableFuture.supplyAsync(() -> navigate(GLOBAL_ACTION_HOME, 100));
        deliver(await(MSG_NAVIGATE, 2)); // In time: the add-on runs Home and answers at once.
        Messenger.Sent ack = hold(MSG_NAV_RESULT);
        check(ack != null, "the add-on answered in time");
        eq("TIMEOUT", slow.get(5, TimeUnit.SECONDS), "an answer held past the wait");
        deliver(ack);
        eq("[1, 2]", a.actions().toString(), "Home ran in time; only its answer was late");
        CompletableFuture<String> next = CompletableFuture.supplyAsync(() -> navigate(GLOBAL_ACTION_BACK, 5_000));
        await(MSG_NAVIGATE, 3);
        pump();
        eq("OK", next.get(5, TimeUnit.SECONDS), "the next command after a late ack");
        System.out.println("PASS remote keys end to end: Home/Back delivered after Herald's TIMEOUT runs no global"
                + " action (calls stay 1); a late ack is ignored and the next command still works");
    }

    /** DelayedCheck: Herald's main thread reaches a classic request at 350 ms; plus A -> B while held. */
    private static void endToEndClassic() {
        HeraldService[] herald = new HeraldService[1];
        Addon a = connected(herald, null);
        HeraldService h = herald[0];
        long at = SystemClock.uptimeMillis();
        a.down(KeyEvent.KEYCODE_BACK);
        Handler.advance(400);
        pump();
        Handler.advance(100);
        a.up(KeyEvent.KEYCODE_BACK, at);
        eq("[A]", h.focused.toString(), "control: Hold Back focuses the parked monitor");
        eq("[]", a.actions().toString(), "control: no replay after took_focus");

        at = SystemClock.uptimeMillis();
        a.down(KeyEvent.KEYCODE_BACK);
        Handler.advance(400);
        deliverQueued(); // Herald's bridge thread has it; its main thread is busy for 350 ms.
        SystemClock.setUptimeForTest(SystemClock.uptimeMillis() + 350);
        pump();
        a.up(KeyEvent.KEYCODE_BACK, at);
        eq("[A]", h.focused.toString(), "delayed classic host processing at 350ms: focus");
        eq("[1]", a.actions().toString(), "the add-on replays Back after took_focus=false");

        at = SystemClock.uptimeMillis();
        a.down(KeyEvent.KEYCODE_BACK);
        h.parkedKey = "B";
        pushConfig();
        pump();
        Handler.advance(400);
        pump();
        Handler.advance(100);
        a.up(KeyEvent.KEYCODE_BACK, at);
        eq("[A]", h.focused.toString(), "down on A, Herald moved to B: the hold never focuses B");
        eq("[1, 1]", a.actions().toString(), "and the press still does its Back");
        at = SystemClock.uptimeMillis();
        a.down(KeyEvent.KEYCODE_BACK);
        Handler.advance(400);
        pump();
        a.up(KeyEvent.KEYCODE_BACK, at);
        eq("[A, B]", h.focused.toString(), "control: the next hold focuses B");
        System.out.println("PASS remote keys end to end: a classic request Herald reaches after its deadline (350 ms)"
                + " takes no focus and Back is replayed; a hold begun on A never focuses B");
    }

    /** DelayedCheck: unbind while a capture waits; and a real learn. */
    private static void endToEndCapture() throws Exception {
        Addon a = connected(new HeraldService[1], null);
        CompletableFuture<Map<String, Object>> learned = capture(false);
        pump();
        eq(true, a.down(183), "the capture takes the key");
        pump();
        Map<String, Object> result = learned.get(1, TimeUnit.SECONDS);
        eq("183|remote-descriptor-1|Remote G20", result.get("key_code") + "|" + result.get("device") + "|"
                + result.get("device_name"), "control: learned key");
        eq(true, a.up(183, SystemClock.uptimeMillis()), "the learned key's up is consumed");

        CompletableFuture<Map<String, Object>> capture = capture(true);
        pump();
        unbind();
        eq(true, capture.isCompletedExceptionally(), "unbind: capture failed");
        eq(false, learning(), "unbind: learning");
        System.out.println("PASS remote keys end to end: unbind fails a waiting capture (failed=true learning=false);"
                + " a live capture learns key, device and name");
    }

    /** A learned trigger in flight when Herald replaces the mapping (same id, next revision) runs nothing. */
    private static void endToEndRevision() {
        HeraldService[] herald = new HeraldService[1];
        Addon a = connected(herald, RED);
        HeraldService h = herald[0];
        a.tap(183);
        Handler.advance(1000);
        deliverQueued(); // On Herald's bridge thread, not yet run.
        h.keysForTest(2, RED);
        pushConfig();
        pump();
        eq(0, h.remoteKeyEventsForTest().size(), "rev N trigger after rev N+1: remote.key");
        a.tap(183);
        Handler.advance(1000);
        pump();
        eq(1, h.remoteKeyEventsForTest().size(), "control: the next press on rev N+1");
        System.out.println("PASS remote keys end to end: a learned trigger decided on revision N runs nothing once"
                + " Herald replaced the mapping at N+1; the next press runs");
    }

    /**
     * A tap whose double-tap timer (or key-up) is still pending when Herald replaces the mapping
     * (e.g. HUD -> event on the same key id) must never fire the new mapping's action; an unrelated
     * config update at the same key revision keeps the timer alive.
     */
    private static void endToEndPendingGestureReplaced() {
        String hudDouble = RED.replace("\"press\":\"event\"", "\"press\":\"hud\"").replace("\"double\":\"none\"", "\"double\":\"hud\"");
        String eventDouble = hudDouble.replace("\"hud\"", "\"event\"").replace("\"Red\"", "\"New\"");
        for (boolean upBeforeReplace : new boolean[]{true, false}) {
            HeraldService[] herald = new HeraldService[1];
            Addon a = connected(herald, hudDouble);
            HeraldService h = herald[0];
            long downAt = SystemClock.uptimeMillis();
            check(a.down(183), "pending gesture: down consumed");
            Handler.advance(25);
            if (upBeforeReplace) check(a.up(183, downAt), "pending gesture: up consumed before replace");
            eq(0, count(MSG_TRIGGER_KEY), "before replace: double-tap timer still pending");
            h.keysForTest(2, eventDouble);
            pushConfig();
            pump();
            if (!upBeforeReplace) check(a.up(183, downAt), "pending gesture: up after replace");
            Handler.advance(400);
            pump();
            eq(0, count(MSG_TRIGGER_KEY), "replace (upBefore=" + upBeforeReplace + "): no stale trigger sent");
            eq(0, h.remoteKeyEventsForTest().size(), "replace (upBefore=" + upBeforeReplace + "): no remote.key event");
        }
        // Control: an unrelated config update (parked monitor changed, same keys & revision) keeps the timer.
        HeraldService[] herald = new HeraldService[1];
        Addon a = connected(herald, eventDouble);
        HeraldService h = herald[0];
        long downAt = SystemClock.uptimeMillis();
        check(a.down(183), "unrelated config: down");
        Handler.advance(25);
        check(a.up(183, downAt), "unrelated config: up");
        h.parkedKey = "B";
        pushConfig();
        pump();
        Handler.advance(400);
        pump();
        eq(1, h.remoteKeyEventsForTest().size(), "control: unrelated config keeps pending double-tap timer");
        System.out.println("PASS remote keys end to end: replacing a mapping cancels pending double-tap/held gestures"
                + " (no stale event); unrelated config updates preserve them");
    }

    /**
     * P1-2: A delayed add-on long-press callback keeps the absolute expiration frozen at key-down
     * (down + longPress + 300 ms) and never stretches it to take focus late.
     */
    private static void delayedAddonClassicDeadline() {
        // 150 ms main-thread stall on the add-on: request still carries the frozen down + 700 ms deadline.
        HeraldService[] herald = new HeraldService[1];
        Addon a = connected(herald, null);
        HeraldService h = herald[0];
        long downAt = SystemClock.uptimeMillis();
        long expectedDeadline = SystemClock.elapsedRealtime() + 400 + CLASSIC_ACK_TIMEOUT_MS;
        check(a.down(KeyEvent.KEYCODE_BACK), "delayed addon 150ms: down");
        SystemClock.setUptimeForTest(downAt + 550); // Main thread stalled 150 ms past the 400 ms hold threshold.
        Handler.runDue();
        Bundle sent = lastData(MSG_TRIGGER_CLASSIC);
        eq(expectedDeadline, sent.getLong(KEY_DEADLINE, 0), "delayed addon 150ms: deadline stays frozen at key-down");
        pump();
        a.up(KeyEvent.KEYCODE_BACK, downAt);
        eq("[A]", h.focused.toString(), "delayed addon 150ms: before frozen deadline, focuses A");

        // 300 ms stall: at or past the frozen key-down deadline -> never asks Herald, replays Back.
        for (long stall : new long[]{300}) {
            a = connected(herald, null);
            h = herald[0];
            downAt = SystemClock.uptimeMillis();
            check(a.down(KeyEvent.KEYCODE_BACK), "delayed addon " + stall + "ms: down");
            SystemClock.setUptimeForTest(downAt + 400 + stall);
            Handler.runDue();
            pump();
            eq(0, count(MSG_TRIGGER_CLASSIC), "delayed addon " + stall + "ms: never asks Herald late");
            eq("[]", h.focused.toString(), "delayed addon " + stall + "ms: no late focus");
            a.up(KeyEvent.KEYCODE_BACK, downAt);
            eq("[1]", a.actions().toString(), "delayed addon " + stall + "ms: Back replays on release");
        }

        // Delayed initial ACTION_DOWN delivery across Mute (+75 ms), Hold Back (+475 ms), and Hold OK (+475 ms):
        // the deadline remains anchored to the original KeyEvent.getDownTime(), never stretched by delivery lag.
        int[] modes = {1, 2, 3};
        int[] codes = {KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_CENTER};
        long[] lags = {75, 475, 475};
        long[] budgets = {300, 700, 700};
        for (int i = 0; i < modes.length; i++) {
            int savedSdk = android.os.Build.VERSION.SDK_INT;
            try {
                a = connected(herald, null);
                h = herald[0];
                if (modes[i] == 3) {
                    android.os.Build.VERSION.SDK_INT = 33;
                    a.s.getSystemActions().add(new android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_DPAD_CENTER, null));
                    a.s.onSystemActionsChanged();
                    pump();
                }
                co.tbrkr.herald.RemoteShortcutHost.mode = modes[i];
                pushConfig();
                pump();
                long origDown = SystemClock.uptimeMillis();
                long expected = SystemClock.elapsedRealtime() + budgets[i];
                SystemClock.setUptimeForTest(origDown + lags[i]); // Initial ACTION_DOWN arrives late.
                KeyEvent lateDown = new KeyEvent(origDown, origDown + lags[i], KeyEvent.ACTION_DOWN, codes[i], 0, 0, REMOTE, 0);
                check(a.s.keyForTest(lateDown), "delayed down mode=" + modes[i] + ": consumed");
                Handler.runDue(); // Fires immediately for already-elapsed hold thresholds; queued on Herald's main thread.
                deliverQueued();
                eq(expected, lastData(MSG_TRIGGER_CLASSIC).getLong(KEY_DEADLINE, 0),
                        "delayed down mode=" + modes[i] + ": deadline anchored to original downTime");
                SystemClock.setUptimeForTest(origDown + budgets[i] + 1); // Host runs 1 ms past true key-down expiry.
                Handler.runDue();
                pump();
                eq("[]", h.focused.toString(), "delayed down mode=" + modes[i] + ": host refuses late focus");
                KeyEvent up = new KeyEvent(origDown, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, codes[i], 0, 0, REMOTE, 0);
                a.s.keyForTest(up);
                Handler.advance(100);
                if (modes[i] == 2) eq("[1]", a.actions().toString(), "delayed down Hold Back: Back replays");
                else if (modes[i] == 3) eq("[20]", a.actions().toString(), "delayed down Hold OK: OK replays");
            } finally {
                android.os.Build.VERSION.SDK_INT = savedSdk;
            }
        }
        System.out.println("PASS remote keys classic: delayed add-on callbacks and delayed initial ACTION_DOWN"
                + " preserve the original key-down deadline across Mute, Hold Back and Hold OK");
    }

    /**
     * P2-2: Volume repeat stops when key filtering drops mid-press or when Volume Up becomes mapped.
     */
    private static void volumeRepeatStopsOnTransition() {
        // Case 1: parked monitor disappears mid-press so filtering turns off before key-up arrives.
        Addon a = scripted();
        long downAt = SystemClock.uptimeMillis();
        eq(false, a.down(KeyEvent.KEYCODE_VOLUME_UP), "volume up passes through");
        Handler.advance(40);
        a.config(2, null, "[]", 0); // No parked monitor, no learned keys -> filtering turns off.
        eq(false, a.filtering(), "volume case 1: filtering off");
        Handler.advance(5000);
        eq(0, Context.AUDIO.adjustments.size(), "volume case 1: 0 adjustments after filtering drops");

        // Case 2: Volume Up becomes a mapped learned key mid-press; release arrives after 40 ms.
        String volMapped = "[{\"id\":\"vol\",\"name\":\"Vol\",\"key_code\":24,\"device\":null,"
                + "\"device_name\":null,\"press\":\"event\",\"hold\":\"none\",\"double\":\"none\",\"keep_normal\":false}]";
        a = scripted();
        downAt = SystemClock.uptimeMillis();
        eq(false, a.down(KeyEvent.KEYCODE_VOLUME_UP), "volume case 2: down passes through");
        Handler.advance(20);
        a.config(2, "A", volMapped, 1);
        Handler.advance(20);
        a.up(KeyEvent.KEYCODE_VOLUME_UP, downAt);
        Handler.advance(5000);
        eq(0, Context.AUDIO.adjustments.size(), "volume case 2: 0 adjustments after mapping Volume Up");

        // Control: held normally with filtering active repeats, then stops on release.
        a = scripted();
        downAt = SystemClock.uptimeMillis();
        eq(false, a.down(KeyEvent.KEYCODE_VOLUME_UP), "volume control: down");
        Handler.advance(700);
        int heldSteps = Context.AUDIO.adjustments.size();
        check(heldSteps > 0, "volume control: repeats while held (" + heldSteps + ")");
        a.up(KeyEvent.KEYCODE_VOLUME_UP, downAt);
        Handler.advance(5000);
        eq(heldSteps, Context.AUDIO.adjustments.size(), "volume control: stops on release");
        System.out.println("PASS remote keys volume: active filtering drop or remapping cancels volume repeat"
                + " (0 runaway adjustments after 5 s)");
    }

}
