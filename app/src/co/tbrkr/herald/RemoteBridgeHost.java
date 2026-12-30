package co.tbrkr.herald;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static co.tbrkr.herald.RemoteBridgeContract.*;

/**
 * Herald's side of the Herald Remote Keys bridge (protocol v1, RemoteBridgeContract). One session
 * at a time, started by the add-on's MSG_HELLO and ended by MSG_BYE, its binder dying, or the
 * add-on unbinding. Every message must come from co.tbrkr.herald.remote's exact UID signed with
 * Herald's key. Herald stays authoritative: the add-on reports gestures, Herald looks the key up
 * in its own live list and decides what runs. A gesture waits on the bridge thread only until it
 * reaches the main thread, where everything is checked again before it runs: the session, the
 * provider, Herald running, the config generation and key revision it was decided on, Pro and, for
 * a classic focus request, its deadline. PLAN-20261215-remote-keys-addon T03 and review fixes.
 */
final class RemoteBridgeHost {
    private static final String TAG = "HeraldBridge";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** Guards the session, capture and navigation state below. */
    private static final Object LOCK = new Object();

    /** The result of a Home/Back request. */
    enum NavOutcome { OK, DISCONNECTED, REFUSED, TIMEOUT }

    private static long sessionId;
    private static Messenger replyTo;
    private static IBinder binder;
    private static IBinder.DeathRecipient death;
    private static int supportedModes;
    private static boolean filtering;
    private static String filterReason;
    /** Under LOCK. Only holds Herald actually sent to HA may need an end on pause. */
    private static final java.util.Set<RemoteKeys.Mapping> announcedHolds = new java.util.HashSet<>();
    /** Main thread only: the generation and digest of the last MSG_CONFIG sent this session. */
    private static long configGen;
    private static String lastConfigDigest;
    private static CompletableFuture<Map<String, Object>> capture;
    private static long captureId, nextCaptureId;
    private static final Map<Long, CompletableFuture<Boolean>> pendingNav = new HashMap<>();
    private static long nextNavId;
    /** RemoteBridgeService's message thread; performNavigation never waits on it. */
    private static volatile Looper bridgeLooper;

    private RemoteBridgeHost() {}

    static void bridgeLooper(Looper looper) { bridgeLooper = looper; }

    // ---- Identity ----

    /** The add-on is installed and signed with Herald's key. */
    static boolean isAddonInstalled(Context c) {
        PackageManager pm = c.getPackageManager();
        try {
            pm.getPackageInfo(ADDON_PACKAGE, 0);
            return pm.checkSignatures(c.getPackageName(), ADDON_PACKAGE) == PackageManager.SIGNATURE_MATCH;
        } catch (PackageManager.NameNotFoundException | RuntimeException absent) {
            return false;
        }
    }

    /** The add-on's service is on in Android's Accessibility settings. An unreadable setting counts as off. */
    static boolean addonTurnedOn(Context c) {
        try {
            return KeyPolicy.shortcutListed(android.provider.Settings.Secure.getString(c.getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), ADDON_PACKAGE, "RemoteKeysService");
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    /** True only for co.tbrkr.herald.remote's own UID, signed with Herald's key. */
    static boolean verifyPeerUid(Context c, int uid) {
        if (uid < 0) return false;
        PackageManager pm = c.getPackageManager();
        try {
            return pm.getPackageUid(ADDON_PACKAGE, 0) == uid
                    && pm.checkSignatures(Process.myUid(), uid) == PackageManager.SIGNATURE_MATCH;
        } catch (PackageManager.NameNotFoundException | RuntimeException unknown) {
            return false;
        }
    }

    // ---- Status ----

    static boolean available() {
        synchronized (LOCK) { return sessionId != 0; }
    }

    static boolean supported(int mode) {
        if (mode == 0) return true;
        synchronized (LOCK) { return sessionId != 0 && modeSupported(supportedModes, mode); }
    }

    static boolean learning() {
        synchronized (LOCK) { return capture != null; }
    }

    /** The remote_shortcut object in /v1/status when the add-on provides the shortcut. */
    static Map<String, Object> status(Context c) {
        boolean enabled = addonTurnedOn(c);
        boolean bound, filters;
        String reason;
        synchronized (LOCK) {
            bound = sessionId != 0;
            filters = bound && filtering;
            reason = !bound ? "disconnected" : !filters ? "idle"
                    : filterReason == null ? "unknown" : filterReason;
        }
        HeraldService herald = HeraldService.instance();
        return Json.fields("enabled", enabled, "bound", bound, "mode", KeyPolicy.shortcutModeKey(RemoteShortcutHost.mode(c)),
                "target", RemoteShortcutHost.targetsHud(c) ? "hud" : "monitor", "filtering", filters,
                "filter_reason", reason,
                "keys", herald == null ? 0 : herald.storedRemoteKeys().size(),
                "active", herald == null ? 0 : herald.activeRemoteKeys().size(), "provider", "addon");
    }

    // ---- Session lifecycle ----

    /** RemoteBridgeService.onUnbind/onDestroy: the add-on let go of the bridge. */
    static void onServiceUnbound() {
        synchronized (LOCK) { clearLocked(); }
    }

    private static final class SessionDeath implements IBinder.DeathRecipient {
        final long id;
        final IBinder peer;

        SessionDeath(long id, IBinder peer) {
            this.id = id;
            this.peer = peer;
        }

        @Override public void binderDied() {
            synchronized (LOCK) {
                // A late death notice must never end a newer session.
                if (sessionId == id && binder == peer) clearLocked();
            }
        }
    }

    /** Ends the session: the add-on is unbound, a waiting learn answers 409 and a waiting Home/Back DISCONNECTED. */
    private static void clearLocked() {
        if (binder != null && death != null) {
            try { binder.unlinkToDeath(death, 0); } catch (RuntimeException alreadyGone) { /* nothing to unlink */ }
        }
        sessionId = 0;
        replyTo = null;
        binder = null;
        death = null;
        supportedModes = 0;
        filtering = false;
        filterReason = null;
        announcedHolds.clear();
        if (capture != null) capture.completeExceptionally(new IllegalStateException("shortcut off"));
        for (CompletableFuture<Boolean> nav : new ArrayList<>(pendingNav.values()))
            nav.completeExceptionally(new IllegalStateException("shortcut off"));
        pendingNav.clear();
        MAIN.post(() -> lastConfigDigest = null);
    }

    // ---- Incoming (RemoteBridgeService's message thread) ----

    /** Handles one add-on message. Reads everything from msg before returning: the Handler recycles it. */
    static void handleIncoming(Context c, Message msg) {
        if (!verifyPeerUid(c, msg.sendingUid)) {
            Log.w(TAG, "bridge: refused a message from uid " + msg.sendingUid);
            return;
        }
        Bundle data;
        try {
            data = msg.peekData();
            if (data == null) return;
            data.size(); // Unparcel now so a malformed bundle fails here.
        } catch (RuntimeException malformed) {
            return;
        }
        long sid = data.getLong(KEY_SESSION_ID, 0);
        switch (msg.what) {
            case MSG_HELLO:
                hello(c, sid, data, msg.replyTo);
                break;
            case MSG_BYE:
                synchronized (LOCK) { if (sid != 0 && sid == sessionId) clearLocked(); }
                break;
            case MSG_STATE:
                synchronized (LOCK) {
                    if (sid == 0 || sid != sessionId) return;
                    supportedModes = data.getInt(KEY_SUPPORTED_MODES, 0);
                    filtering = data.getBoolean(KEY_FILTERING, false);
                    filterReason = data.getString(KEY_FILTER_REASON);
                }
                break;
            case MSG_TRIGGER_CLASSIC:
                triggerClassic(c, sid, data.getLong(KEY_GESTURE_ID, 0), data.getLong(KEY_CONFIG_GEN, 0),
                        data.getLong(KEY_DEADLINE, 0), data.getBoolean(KEY_TARGET_HUD, false),
                        data.getString(KEY_PARKED_MONITOR_KEY));
                break;
            case MSG_TRIGGER_KEY:
                triggerKey(c, sid, data.getString(KEY_ID), data.getString(KEY_GESTURE), data.getLong(KEY_CONFIG_GEN, 0),
                        data.getLong(KEY_KEYS_REVISION, -1));
                break;
            case MSG_LEARN_RESULT:
                learnResult(sid, data.getLong(KEY_CAPTURE_ID, 0), data.getInt(KEY_KEY_CODE, 0),
                        data.getString(KEY_DEVICE), data.getString(KEY_DEVICE_NAME));
                break;
            case MSG_LEARN_REFUSED:
                learnRefused(sid, data.getLong(KEY_CAPTURE_ID, 0));
                break;
            case MSG_NAV_RESULT:
                CompletableFuture<Boolean> nav;
                synchronized (LOCK) {
                    if (sid == 0 || sid != sessionId) return;
                    nav = pendingNav.remove(data.getLong(KEY_NAV_ID, 0));
                }
                if (nav != null) nav.complete(data.getBoolean(KEY_OK, false));
                break;
            default:
                break;
        }
    }

    private static void hello(Context c, long sid, Bundle data, Messenger reply) {
        if (data.getInt(KEY_PROTOCOL, -1) != PROTOCOL_VERSION || sid == 0 || reply == null) {
            Log.w(TAG, "bridge: refused an incompatible hello");
            return;
        }
        IBinder peer = reply.getBinder();
        SessionDeath recipient = new SessionDeath(sid, peer);
        try {
            peer.linkToDeath(recipient, 0);
        } catch (RemoteException | RuntimeException dead) {
            return;
        }
        synchronized (LOCK) {
            if (sessionId != 0) clearLocked(); // A new hello replaces the old session and fails its waits.
            sessionId = sid;
            replyTo = reply;
            binder = peer;
            death = recipient;
            supportedModes = data.getInt(KEY_SUPPORTED_MODES, 0);
            filtering = data.getBoolean(KEY_FILTERING, false);
        }
        pushConfig(c, true);
    }

    /**
     * Classic Hold Back/OK/Mute: focus now and tell the add-on whether it did, so it can replay a short
     * press. The add-on decided on config generation gen and asks for an answer by deadline; Herald takes
     * no focus for a request that reaches the main thread after the session ended, the config moved on or
     * the deadline passed, and answers took_focus=false instead while the session is still open.
     */
    private static void triggerClassic(Context c, long sid, long gestureId, long gen, long deadline, boolean targetHud,
            String parkedKey) {
        if (gestureId == 0 || !sameSession(sid)) return;
        Context app = c.getApplicationContext();
        MAIN.post(() -> {
            if (!sameSession(sid)) return; // MSG_BYE, death or unbind while this waited: nobody to answer.
            boolean took = false;
            HeraldService service = HeraldService.instance();
            if (service != null && !RemoteShortcutHost.builtinInCharge(app) && !RemoteShortcutHost.paused(app)
                    && configCurrent(app, service, sid, gen)
                    && RemoteShortcutHost.mode(app) != 0 && targetHud == RemoteShortcutHost.targetsHud(app)
                    && SystemClock.elapsedRealtime() < deadline) {
                if (targetHud) {
                    if (service.canOpenHud()) {
                        try { service.openHud(); took = true; }
                        catch (Api.Failure noLongerAvailable) { took = false; }
                    }
                } else {
                    took = service.focusParkedMonitorById(parkedKey);
                }
            }
            Bundle reply = new Bundle();
            reply.putLong(KEY_SESSION_ID, sid);
            reply.putLong(KEY_GESTURE_ID, gestureId);
            reply.putBoolean(KEY_TOOK_FOCUS, took);
            send(sid, MSG_TRIGGER_CLASSIC_RESULT, reply);
        });
    }

    /**
     * A learned key's gesture. Only the id and gesture are taken from the add-on: the mapping,
     * its name and the action come from Herald's live active list (Pro re-checked now). The add-on
     * decided on config generation gen and key revision rev; a trigger for an older config or list,
     * where the id may now name another key, runs nothing.
     */
    private static void triggerKey(Context c, long sid, String id, String gesture, long gen, long rev) {
        if (id == null || !isValidTriggerGesture(gesture) || !sameSession(sid)) return;
        Context app = c.getApplicationContext();
        MAIN.post(() -> {
            if (!sameSession(sid)) return;
            HeraldService service = HeraldService.instance();
            if (service == null || RemoteShortcutHost.builtinInCharge(app) || RemoteShortcutHost.paused(app)) return;
            if (gen == 0 || gen != configGen || lastConfigDigest == null) return;
            HeraldService.RemoteKeySet set = service.remoteKeySet();
            if (rev != set.revision) return;
            RemoteKeys.Mapping mapping = null;
            for (RemoteKeys.Mapping m : service.activeRemoteKeys(set)) if (m.id.equals(id)) mapping = m;
            if (mapping == null) return;
            String action = mapping.actionFor(gesture);
            switch (action) {
                case "hud":
                    if (gesture.equals("long_press_end") || !service.canOpenHud()) break;
                    try { service.openHud(); } catch (Api.Failure nothingToOpen) { /* closed meanwhile */ }
                    break;
                case "monitor":
                    if (gesture.equals("long_press_end")) break;
                    service.cameraKey();
                    break;
                case "event":
                    synchronized (LOCK) {
                        if (sid != sessionId) return;
                        if ("long_press_start".equals(gesture)) {
                            announcedHolds.retainAll(set.keys);
                            announcedHolds.add(mapping);
                        } else if ("long_press_end".equals(gesture)) {
                            announcedHolds.remove(mapping);
                        }
                    }
                    Map<String, Object> fields = Json.fields("key", mapping.id, "name", mapping.name, "gesture", gesture);
                    if (gesture.equals("multi_press")) fields.put("count", 2);
                    service.events().add("remote.key", fields);
                    break;
                default:
                    break; // "none": the add-on replays a consumed short Back/OK itself.
            }
        });
    }

    /**
     * Main thread: the add-on's config generation gen is the last one sent this session and still
     * describes Herald now. A change not yet sent goes out at once, so the add-on catches up.
     */
    private static boolean configCurrent(Context app, HeraldService service, long sid, long gen) {
        if (gen == 0 || gen != configGen || lastConfigDigest == null) return false;
        if (configSnapshot(app, service, sid).digest.equals(lastConfigDigest)) return true;
        sendConfig(app, false);
        return false;
    }

    /** The capture this session and id still wait for, or null. */
    private static CompletableFuture<Map<String, Object>> pendingCapture(long sid, long id) {
        synchronized (LOCK) {
            return sid == 0 || sid != sessionId || id == 0 || id != captureId ? null : capture;
        }
    }

    /** The add-on ended a capture without a key (inactive, or no active config): learn answers 409 now. */
    private static void learnRefused(long sid, long id) {
        CompletableFuture<Map<String, Object>> pending = pendingCapture(sid, id);
        if (pending != null) pending.completeExceptionally(new IllegalStateException("shortcut off"));
    }

    private static void learnResult(long sid, long id, int keyCode, String device, String deviceName) {
        CompletableFuture<Map<String, Object>> pending = pendingCapture(sid, id);
        if (pending == null || !RemoteKeys.learnable(keyCode)) return;
        pending.complete(Json.fields("ok", true, "key_code", keyCode,
                "key_name", RemoteKeys.keyName(keyCode, KeyEvent.keyCodeToString(keyCode)),
                "device", MonitorShortcut.descriptor(device), "device_name", MonitorShortcut.shown(deviceName)));
    }

    private static boolean sameSession(long sid) {
        synchronized (LOCK) { return sid != 0 && sid == sessionId; }
    }

    // ---- Outgoing ----

    /** Sends to the session sid if it is still current; a dead peer ends the session. */
    private static boolean send(long sid, int what, Bundle data) {
        Messenger target;
        synchronized (LOCK) {
            if (sid == 0 || sid != sessionId || replyTo == null) return false;
            target = replyTo;
        }
        Message msg = Message.obtain(null, what);
        data.putInt(KEY_PROTOCOL, PROTOCOL_VERSION);
        msg.setData(data);
        try {
            target.send(msg);
            return true;
        } catch (RemoteException | RuntimeException gone) {
            synchronized (LOCK) { if (sid == sessionId) clearLocked(); }
            return false;
        }
    }

    /**
     * Sends the add-on what it needs to act on keys: active or why not, mode, target, HUD and
     * parked-monitor readiness and the active key list. Runs on the main thread, outside every
     * caller's lock. An unchanged snapshot is not sent again unless forced, so the add-on's gesture
     * timers survive the overlay's 500 ms renders.
     */
    static void pushConfig(Context c, boolean force) {
        Context app = c.getApplicationContext();
        MAIN.post(() -> sendConfig(app, force));
    }

    /** Main thread. Advance the generation even for a rapid pause/resume before the next render. */
    static void pauseChanged(Context c, boolean paused) {
        if (paused) {
            CompletableFuture<Map<String, Object>> pending;
            java.util.List<RemoteKeys.Mapping> ending;
            synchronized (LOCK) {
                pending = capture;
                ending = new ArrayList<>(announcedHolds);
                announcedHolds.clear();
            }
            if (pending != null) pending.completeExceptionally(new IllegalStateException(RemoteKeys.PAUSED));
            HeraldService service = HeraldService.instance();
            if (service != null) {
                for (RemoteKeys.Mapping m : ending) if (service.activeRemoteKeys().contains(m))
                    service.events().add("remote.key", Json.fields("key", m.id, "name", m.name, "gesture", "long_press_end"));
            }
        }
        sendConfig(c.getApplicationContext(), false);
    }

    /** One config as it would be sent now, with the digest that says whether it changed. */
    private static final class ConfigSnapshot {
        final boolean active, paused;
        final String reason, parkedKey, keys, digest;
        final int mode;
        final boolean targetHud, hudReady;
        final long revision;

        ConfigSnapshot(long sid, boolean active, boolean paused, String reason, int mode, boolean targetHud, boolean hudReady,
                String parkedKey, long revision, String keys) {
            this.active = active;
            this.paused = paused;
            this.reason = reason;
            this.mode = mode;
            this.targetHud = targetHud;
            this.hudReady = hudReady;
            this.parkedKey = parkedKey;
            this.revision = revision;
            this.keys = keys;
            digest = sid + "|" + active + "|" + paused + "|" + reason + "|" + mode + "|" + targetHud + "|" + hudReady + "|"
                    + parkedKey + "|" + revision + "|" + keys;
        }
    }

    /** Main thread. */
    private static ConfigSnapshot configSnapshot(Context c, HeraldService service, long sid) {
        boolean builtin = RemoteShortcutHost.builtinInCharge(c);
        boolean active = !builtin && service != null;
        String reason = builtin ? REASON_BUILTIN_ACTIVE : service == null ? REASON_STOPPED : REASON_NONE;
        // Older peers ignore KEY_PAUSED. Leave no keys, mode or target for them to act on.
        boolean paused = active && RemoteShortcutHost.paused(c);
        int mode = paused ? 0 : RemoteShortcutHost.mode(c);
        boolean targetHud = !paused && RemoteShortcutHost.targetsHud(c);
        String keys = "[]", parkedKey = null;
        boolean hudReady = false;
        long revision = 0;
        if (active && !paused) {
            HeraldService.RemoteKeySet set = service.remoteKeySet();
            revision = set.revision;
            keys = Json.stringify(RemoteKeys.toJson(service.activeRemoteKeys(set)));
            parkedKey = service.overlayAllowed() ? service.parkedMonitorKey() : null;
            hudReady = service.canOpenHud();
        }
        return new ConfigSnapshot(sid, active, paused, reason, mode, targetHud, hudReady, parkedKey, revision, keys);
    }

    private static void sendConfig(Context c, boolean force) {
        long sid;
        synchronized (LOCK) { sid = sessionId; }
        if (sid == 0) return;
        ConfigSnapshot now = configSnapshot(c, HeraldService.instance(), sid);
        if (!force && now.digest.equals(lastConfigDigest)) return;
        Bundle data = new Bundle();
        long gen = ++configGen;
        data.putLong(KEY_SESSION_ID, sid);
        data.putLong(KEY_CONFIG_GEN, gen);
        data.putBoolean(KEY_ACTIVE, now.active);
        data.putBoolean(KEY_PAUSED, now.paused);
        data.putString(KEY_INACTIVE_REASON, now.reason);
        data.putInt(KEY_MODE, now.mode);
        data.putBoolean(KEY_TARGET_HUD, now.targetHud);
        data.putBoolean(KEY_HUD_READY, now.hudReady);
        data.putString(KEY_PARKED_MONITOR_KEY, now.parkedKey);
        data.putLong(KEY_KEYS_REVISION, now.revision);
        data.putString(KEY_KEYS_JSON, now.keys);
        // Recorded before sending: a gesture decided on an older generation never matches again.
        lastConfigDigest = null;
        if (send(sid, MSG_CONFIG, data)) lastConfigDigest = now.digest;
    }

    // ---- Learn ----

    /** POST /v1/remote_keys/learn through the add-on: same answers as MonitorShortcut.learn. Request thread. */
    static Map<String, Object> learn(Context context, long timeoutMs) {
        CompletableFuture<Map<String, Object>> pending = beginCapture(context, false, timeoutMs);
        Context app = context.getApplicationContext();
        MAIN.post(() -> {
            if (!pending.isDone()) Toast.makeText(app, "Press the remote button you want to add.", Toast.LENGTH_LONG).show();
        });
        return Api.awaitRemoteKey(pending, timeoutMs);
    }

    /** One capture (learn or the Settings button test) per session; it ends the add-on's capture whenever it ends. */
    static CompletableFuture<Map<String, Object>> beginCapture(Context context, boolean test, long timeoutMs) {
        CompletableFuture<Map<String, Object>> pending = new CompletableFuture<>();
        long sid, id;
        synchronized (LOCK) {
            if (RemoteShortcutHost.paused(context)) throw new Api.Failure(409, RemoteKeys.PAUSED);
            if (sessionId == 0) throw new Api.Failure(409, "shortcut off");
            if (capture != null) throw new Api.Failure(409, "learning");
            sid = sessionId;
            id = ++nextCaptureId;
            capture = pending;
            captureId = id;
        }
        pending.whenComplete((result, error) -> {
            synchronized (LOCK) {
                if (capture == pending) {
                    capture = null;
                    captureId = 0;
                }
            }
            // Timed out, cancelled or dismissed: the add-on stops holding the next key.
            if (result == null) cancelCapture(sid, id);
        });
        if (pending.isDone()) return pending;
        Bundle start = new Bundle();
        start.putLong(KEY_SESSION_ID, sid);
        start.putLong(KEY_CAPTURE_ID, id);
        start.putBoolean(KEY_TESTING, test);
        start.putLong(KEY_TIMEOUT_MS, timeoutMs);
        if (!send(sid, MSG_LEARN_START, start)) {
            pending.completeExceptionally(new IllegalStateException("shortcut off"));
            throw new Api.Failure(409, "shortcut off");
        }
        // Pause may have canceled this capture on the main thread just before START was sent.
        if (pending.isCompletedExceptionally()) cancelCapture(sid, id);
        return pending;
    }

    private static void cancelCapture(long sid, long id) {
        Bundle cancel = new Bundle();
        cancel.putLong(KEY_SESSION_ID, sid);
        cancel.putLong(KEY_CAPTURE_ID, id);
        send(sid, MSG_LEARN_CANCEL, cancel);
    }

    // ---- Navigation ----

    /**
     * Home or Back through the add-on. Waits up to NAV_TIMEOUT_MS for its MSG_NAV_RESULT on the
     * calling (request) thread; never on the main or bridge thread, where the answer would be blocked.
     * The request carries the same deadline, so a command that reaches the add-on after Herald gave
     * up (504) is refused there instead of running late.
     */
    static NavOutcome performNavigation(int globalAction) {
        return performNavigation(globalAction, NAV_TIMEOUT_MS);
    }

    /** performNavigation with another wait; the JVM bridge tests use a short one. */
    static NavOutcome performNavigation(int globalAction, long timeoutMs) {
        if (!isAllowedGlobalAction(globalAction)) return NavOutcome.REFUSED;
        Looper here = Looper.myLooper();
        if (here != null && (here == Looper.getMainLooper() || here == bridgeLooper)) {
            Log.w(TAG, "bridge: navigation refused on the main or bridge thread");
            return NavOutcome.REFUSED;
        }
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        long sid, navId;
        synchronized (LOCK) {
            if (sessionId == 0) return NavOutcome.DISCONNECTED;
            sid = sessionId;
            navId = ++nextNavId;
            pendingNav.put(navId, result);
        }
        try {
            Bundle data = new Bundle();
            data.putLong(KEY_SESSION_ID, sid);
            data.putLong(KEY_NAV_ID, navId);
            data.putInt(KEY_GLOBAL_ACTION, globalAction);
            data.putLong(KEY_DEADLINE, SystemClock.elapsedRealtime() + timeoutMs);
            if (!send(sid, MSG_NAVIGATE, data)) return NavOutcome.DISCONNECTED;
            return result.get(timeoutMs, TimeUnit.MILLISECONDS) ? NavOutcome.OK : NavOutcome.REFUSED;
        } catch (TimeoutException late) {
            return NavOutcome.TIMEOUT;
        } catch (ExecutionException unbound) {
            return NavOutcome.DISCONNECTED;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return NavOutcome.TIMEOUT;
        } finally {
            synchronized (LOCK) { pendingNav.remove(navId); }
        }
    }
}
