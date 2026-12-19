package co.tbrkr.herald;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import static co.tbrkr.herald.RemoteBridgeContract.*;

/**
 * The JVM bridge tests' Binder: Herald (the real RemoteBridgeHost) and the add-on (the real
 * RemoteKeysService, or a scripted peer) in one process, on one virtual-time main thread. Messages
 * are recorded when sent (Messenger.SENT) and delivered only when a test says so, so a test can
 * run the bridge thread ahead of the main thread, hold a message back or deliver it late.
 * PLAN-20261215-remote-keys-addon review fixes.
 */
public final class BridgeWire {
    public static final int HERALD_UID = 10_100;
    public static final int ADDON_UID = 10_200;
    public static final int OTHER_UID = 10_300;
    /** Herald's process, as RemoteBridgeService's Context. */
    public static final Context HERALD = new Context();
    /** RemoteBridgeService's binder: a message to it reaches RemoteBridgeHost.handleIncoming. */
    public static Binder heraldBinder = new Binder();
    private static final Set<Messenger.Sent> done = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final Set<Messenger.Sent> held = Collections.newSetFromMap(new IdentityHashMap<>());

    private BridgeWire() {}

    /** A fresh world: no session, Herald running with no keys, both apps installed and signed alike. */
    public static HeraldService reset() {
        Handler.resetForTest();
        RemoteBridgeHost.onServiceUnbound();
        Handler.runDue();
        Handler.resetForTest();
        Messenger.SENT.clear();
        done.clear();
        held.clear();
        Context.resetForTest();
        synchronized (PackageManager.UIDS) {
            PackageManager.UIDS.clear();
            PackageManager.UIDS.put(HERALD_PACKAGE, HERALD_UID);
            PackageManager.UIDS.put(ADDON_PACKAGE, ADDON_UID);
        }
        PackageManager.sameSignerForTest = true;
        Process.setMyUidForTest(HERALD_UID);
        Build.VERSION.SDK_INT = 29;
        SystemClock.setUptimeForTest(1_000);
        RemoteShortcutHost.resetForTest();
        heraldBinder = new Binder();
        return HeraldService.startForTest();
    }

    /** A bundle from key, value pairs (Long, Integer, Boolean or String values; null strings allowed). */
    public static Bundle bundle(Object... kv) {
        Bundle b = new Bundle();
        for (int i = 0; i < kv.length; i += 2) {
            String k = (String) kv[i];
            Object v = kv[i + 1];
            if (v instanceof Long) b.putLong(k, (Long) v);
            else if (v instanceof Integer) b.putInt(k, (Integer) v);
            else if (v instanceof Boolean) b.putBoolean(k, (Boolean) v);
            else b.putString(k, (String) v);
        }
        return b;
    }

    /** Herald's process sends what to the add-on's inbox now (a scripted Herald). */
    public static void toAddon(Messenger addonInbox, int what, long sid, Object... kv) {
        Message msg = Message.obtain(null, what);
        Bundle data = bundle(kv);
        if (!data.containsKey(KEY_PROTOCOL)) data.putInt(KEY_PROTOCOL, PROTOCOL_VERSION);
        data.putLong(KEY_SESSION_ID, sid);
        msg.setData(data);
        msg.sendingUid = HERALD_UID;
        addonInbox.handlerForTest().dispatchForTest(msg);
    }

    /** The add-on's process (uid) sends what to Herald's bridge thread now (a scripted add-on). */
    public static void toHerald(int uid, Messenger replyTo, int what, long sid, Object... kv) {
        Message msg = Message.obtain(null, what);
        Bundle data = bundle(kv);
        if (!data.containsKey(KEY_PROTOCOL)) data.putInt(KEY_PROTOCOL, PROTOCOL_VERSION);
        data.putLong(KEY_SESSION_ID, sid);
        msg.setData(data);
        msg.replyTo = replyTo;
        msg.sendingUid = uid;
        RemoteBridgeHost.handleIncoming(HERALD, msg);
    }

    /** Delivers one recorded message as Binder would: to a local Handler, or to Herald's bridge thread. */
    public static void deliver(Messenger.Sent sent) {
        done.add(sent);
        held.remove(sent);
        Handler handler = sent.to.handlerForTest();
        if (handler != null) {
            sent.msg.sendingUid = HERALD_UID;
            handler.dispatchForTest(sent.msg);
        } else if (sent.to.getBinder() == heraldBinder) {
            sent.msg.sendingUid = ADDON_UID;
            RemoteBridgeHost.handleIncoming(HERALD, sent.msg);
        }
        // Anything else is a scripted peer's binder: the test reads Messenger.SENT itself.
    }

    private static Messenger.Sent nextUndelivered() {
        for (Messenger.Sent s : Messenger.SENT) if (!done.contains(s) && !held.contains(s)) return s;
        return null;
    }

    /** Runs due main-thread work and delivers every message not held, in order, until nothing moves. */
    public static void pump() {
        while (true) {
            Handler.runDue();
            Messenger.Sent next = nextUndelivered();
            if (next == null) return;
            deliver(next);
        }
    }

    /** Delivers what is recorded now without running main-thread work: the bridge thread runs ahead. */
    public static void deliverQueued() {
        Messenger.Sent next;
        while ((next = nextUndelivered()) != null) deliver(next);
    }

    /** Keeps the oldest undelivered message of this kind from delivery until deliver(); null when none. */
    public static Messenger.Sent hold(int what) {
        for (Messenger.Sent s : Messenger.SENT) {
            if (!done.contains(s) && !held.contains(s) && s.msg.what == what) {
                held.add(s);
                return s;
            }
        }
        return null;
    }

    /** Waits (real time) until a message of this kind is recorded, for one sent from another thread. */
    public static Messenger.Sent await(int what, int after) throws InterruptedException {
        long until = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < until) {
            List<Messenger.Sent> all = sent(what);
            if (all.size() > after) return all.get(after);
            Thread.sleep(2);
        }
        throw new AssertionError("no message " + what + " was sent");
    }

    public static List<Messenger.Sent> sent(int what) {
        List<Messenger.Sent> found = new ArrayList<>();
        for (Messenger.Sent s : Messenger.SENT) if (s.msg.what == what) found.add(s);
        return found;
    }

    public static Messenger.Sent last(int what) {
        List<Messenger.Sent> all = sent(what);
        return all.isEmpty() ? null : all.get(all.size() - 1);
    }

    public static int count(int what) { return sent(what).size(); }

    // ---- Herald's side, for tests outside its package ----

    public static boolean bound() { return RemoteBridgeHost.available(); }

    public static boolean learning() { return RemoteBridgeHost.learning(); }

    public static void unbind() { RemoteBridgeHost.onServiceUnbound(); }

    public static void pushConfig() { RemoteBridgeHost.pushConfig(HERALD, false); }

    public static void pause(boolean paused) {
        RemoteShortcutHost.paused = paused;
        RemoteBridgeHost.pauseChanged(HERALD, paused);
    }

    public static Object statusField(String field) { return RemoteBridgeHost.status(HERALD).get(field); }

    /** Herald's /v1/navigate through the add-on with a short wait; "OK", "TIMEOUT", ... */
    public static String navigate(int globalAction, long timeoutMs) {
        return RemoteBridgeHost.performNavigation(globalAction, timeoutMs).name();
    }

    /** Herald's Settings button test or learn; fails at once when the add-on is gone. */
    public static java.util.concurrent.CompletableFuture<java.util.Map<String, Object>> capture(boolean test) {
        return RemoteBridgeHost.beginCapture(HERALD, test, 20_000);
    }

    /** POST /v1/remote_keys/learn: the answer, or "409 shortcut off" style failures. */
    public static String learn(long timeoutMs) {
        try {
            return String.valueOf(RemoteBridgeHost.learn(HERALD, timeoutMs));
        } catch (Api.Failure failure) {
            return failure.status + " " + failure.getMessage();
        }
    }
}
