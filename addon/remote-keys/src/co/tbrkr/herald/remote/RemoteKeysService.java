package co.tbrkr.herald.remote;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Build;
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
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;
import co.tbrkr.herald.Json;
import co.tbrkr.herald.KeyPolicy;
import co.tbrkr.herald.RemoteBridgeContract;
import co.tbrkr.herald.RemoteKeys;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static co.tbrkr.herald.RemoteBridgeContract.*;

/**
 * Herald Remote Keys: the add-on's AccessibilityService. It filters key events only while Herald
 * (co.tbrkr.herald) has something for a key to do, reports classic Hold Back/OK/Mute and learned
 * key gestures to Herald over the signature-checked bridge (protocol v1, RemoteBridgeContract), and
 * runs Home/Back when Herald asks. It never reads accessibility events or window content and has no
 * network access. Everything runs on the main thread.
 *
 * Until the user accepts the AccessibilityService API disclosure in SetupActivity (consent_accepted),
 * the service stays dormant even when Android binds it (an ADB-enabled service skips Android's own
 * dialog): no key filtering, no binding to Herald, every key passed on. Accepting wakes a bound service
 * at once; afterwards it activates on every bind. PLAN-20261215-remote-keys-addon T04 and review fixes.
 */
public final class RemoteKeysService extends AccessibilityService {
    private static final String TAG = "HeraldRemoteKeys";
    /** SetupActivity's preferences. */
    static final String PREFS = "remote_keys";
    /** Set when the user accepts the AccessibilityService API disclosure; nothing acts on keys before it. */
    static final String CONSENT = "consent_accepted";
    /** Waits before rebinding after Herald's bridge died (updated or crashed); the last one repeats. */
    private static final long[] BACKOFF_MS = {1000, 2000, 5000, 15000, 30000};
    /** A learn Herald forgot to cancel ends here at the latest. */
    private static final long MAX_LEARN_MS = 120000;
    /** Android may offer a replayed short Back/OK to the filter again within this window. */
    private static final long REPLAY_SUPPRESS_MS = 500;
    /**
     * A classic request's answer may still be in flight this long after its deadline (Herald acts only up
     * to the deadline), so the fallback replay waits until then.
     */
    private static final long CLASSIC_ACK_GRACE_MS = 50;

    /** Bridge states for SetupActivity (bridgeStatus). */
    static final String BRIDGE_OFF = "off";
    /** Android bound the service but the disclosure is not accepted: dormant. */
    static final String BRIDGE_CONSENT_REQUIRED = "consent_required";
    static final String BRIDGE_HERALD_MISSING = "herald_missing";
    static final String BRIDGE_SIGNATURE_MISMATCH = "signature_mismatch";
    static final String BRIDGE_PERMISSION_MISSING = "permission_missing";
    static final String BRIDGE_INCOMPATIBLE = "incompatible";
    static final String BRIDGE_CONNECTING = "connecting";
    static final String BRIDGE_DISCONNECTED = "disconnected";
    static final String BRIDGE_CONNECTED = "connected";

    /** What SetupActivity shows: the bridge state and, once connected, Herald's latest config. */
    static final class Status {
        final String bridge;
        /** Herald's inactive_reason, or null before the first valid config of this session. */
        final String inactiveReason;
        final boolean filtering;
        final int keys;

        Status(String bridge, String inactiveReason, boolean filtering, int keys) {
            this.bridge = bridge;
            this.inactiveReason = inactiveReason;
            this.filtering = filtering;
            this.keys = keys;
        }
    }

    /** The service Android has bound; main thread only. */
    private static RemoteKeysService connected;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Handler main = new Handler(Looper.getMainLooper());
    /** Herald's messages arrive on the main thread, the same thread as key events. */
    private final Messenger incoming = new Messenger(new Handler(Looper.getMainLooper(), msg -> {
        onHeraldMessage(msg);
        return true;
    }));

    /** consent_accepted was read as true for this binding; false keeps the service dormant. */
    private boolean consented;

    // ---- Bridge ----
    private Bridge connection;
    private Messenger herald;
    private long sessionId;
    private int retry;
    private String bridge = BRIDGE_OFF;
    private final Runnable reconnect = this::connectBridge;

    // ---- Herald's config (MSG_CONFIG) ----
    private boolean configured, active, paused;
    private String filterReason = "idle", reportedReason;
    private String inactiveReason;
    /** The generation of the config in force (echoed in triggers) and the highest one seen this session. */
    private long configGen, seenGen;
    private int mode;
    private boolean targetHud, hudReady;
    private String parkedKey, keysJson;
    /** Herald's learned-key revision behind keys (echoed in learned triggers). */
    private long keysRevision;
    private List<RemoteKeys.Mapping> keys = Collections.emptyList();
    private RemoteKeys.KeyIndex index = new RemoteKeys.KeyIndex(keys);

    // ---- Filtering ----
    private Boolean listening;
    private int reportedModes = -1;
    private Boolean reportedFiltering;

    // ---- Classic Off/Mute/Hold Back/Hold OK ----
    private int heldKey = KeyEvent.KEYCODE_UNKNOWN, heldDevice, shortAction, replayKey;
    private long heldDown, replayUntil, heldGesture, nextGesture;
    /** Herald was asked (long press or Mute), answered, and took focus. */
    private boolean heldSent, heldAnswered, heldTook;
    /** Taken at key-down: what the held key asks Herald for, whatever config arrives while it is held. */
    private long heldGen, heldDeadline;
    private boolean heldTargetHud;
    private String heldParkedKey;
    /** Released Hold Back/OK presses waiting for Herald's took_focus before their short press is replayed, by gesture id. */
    private final Map<Long, PendingReplay> pendingReplays = new HashMap<>();
    private final Runnable classicLong = this::classicLongPress;

    private static final class PendingReplay {
        final int key, action;
        Runnable fallback;

        PendingReplay(int key, int action) {
            this.key = key;
            this.action = action;
        }
    }

    // ---- Learn and Test a button (MSG_LEARN_START) ----
    private long captureId;
    private boolean testing;
    private final Runnable learnTimeout = this::endCapture;
    /** The key a capture took: its repeats and up are consumed too. */
    private int learnedKey;
    private long learnedDown;
    private final Runnable expireCapture = () -> {
        learnedKey = 0;
        refresh();
    };
    private final Runnable expireClassic = () -> {
        resetClassic();
        refresh();
    };

    // ---- Volume repeats while filtering (KeyPolicy.volumeRepeat) ----
    private int volumeKey;
    private long volumeDown, volumeSteps;
    private boolean volumeSawRepeat;

    /** Learned keys' gesture state by mapping id. */
    private final Map<String, Live> gestures = new HashMap<>();

    // ---- Status for SetupActivity and WakeReceiver (main thread) ----

    /** Whether the user accepted the AccessibilityService API disclosure on this TV. */
    static boolean consentAccepted(Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(CONSENT, false);
    }

    /**
     * SetupActivity's Agree: stores consent_accepted and, when Android has already bound the service
     * (Accessibility turned on before, over ADB for example), activates it now. Main thread.
     */
    static void recordConsent(Context context) {
        context.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(CONSENT, true).apply();
        RemoteKeysService service = connected;
        if (service != null) service.activate();
    }

    /** The bridge as SetupActivity should show it; "off" while Android has not bound the service. */
    static Status bridgeStatus() {
        RemoteKeysService service = connected;
        if (service == null) return new Status(BRIDGE_OFF, null, false, 0);
        return new Status(service.bridge, service.configured ? service.inactiveReason : null,
                Boolean.TRUE.equals(service.listening), service.configured && service.active ? service.keys.size() : 0);
    }

    /** Herald started or SetupActivity came back: reconnect now unless a session is already up. */
    static void requestReconnect() {
        RemoteKeysService service = connected;
        if (service != null) service.reconnectNow();
    }

    // ---- Lifecycle ----

    @Override protected void onServiceConnected() {
        connected = this;
        listening = null;
        reportedModes = -1;
        reportedFiltering = null;
        setFilter(false);
        retry = 0;
        consented = false;
        activate();
    }

    /** Binds Herald once consent_accepted is stored; without it the service stays dormant. */
    private void activate() {
        if (connected != this) return;
        if (!consentAccepted(this)) {
            dormant();
            return;
        }
        if (consented) {
            reconnectNow();
            return;
        }
        consented = true;
        retry = 0;
        connectBridge();
    }

    /** No consent: no session, no binding, no filtering; every key is passed on. */
    private void dormant() {
        consented = false;
        if (sessionId != 0) send(MSG_BYE, new Bundle());
        endSession();
        releaseBinding();
        main.removeCallbacks(reconnect);
        bridge = BRIDGE_CONSENT_REQUIRED;
        refresh();
    }

    @Override public void onSystemActionsChanged() {
        refresh();
        reportState();
    }

    @Override public boolean onUnbind(Intent intent) {
        shutdown();
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        shutdown();
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent unused) {}

    /**
     * Android interrupted the service: nothing held survives (inactive cleanup, a waiting capture is
     * refused) and the session starts over, so Herald sends a fresh config before any key acts again.
     */
    @Override public void onInterrupt() {
        clearInactiveState();
        configured = false;
        inactiveReason = null;
        if (sessionId != 0 && herald != null) {
            send(MSG_BYE, new Bundle());
            startSession();
        }
    }

    /** Accessibility turned off: say goodbye, stop filtering, drop every timer and the binding. */
    private void shutdown() {
        if (connected == this) connected = null;
        if (sessionId != 0) send(MSG_BYE, new Bundle());
        endSession();
        releaseBinding();
        main.removeCallbacksAndMessages(null);
        main.removeCallbacks(reconnect);
        setFilter(false);
        consented = false;
        bridge = BRIDGE_OFF;
    }

    // ---- Bridge connection ----

    /** Why Herald cannot be reached at all, or null when it may be bound. */
    private String bridgeBlocker() {
        PackageManager pm = getPackageManager();
        try {
            pm.getPackageInfo(HERALD_PACKAGE, 0);
        } catch (PackageManager.NameNotFoundException | RuntimeException absent) {
            return BRIDGE_HERALD_MISSING;
        }
        try {
            if (pm.checkSignatures(getPackageName(), HERALD_PACKAGE) != PackageManager.SIGNATURE_MATCH)
                return BRIDGE_SIGNATURE_MISMATCH;
        } catch (RuntimeException unknown) {
            return BRIDGE_SIGNATURE_MISMATCH;
        }
        if (checkSelfPermission(PERMISSION_BRIDGE) != PackageManager.PERMISSION_GRANTED) return BRIDGE_PERMISSION_MISSING;
        return null;
    }

    private void connectBridge() {
        main.removeCallbacks(reconnect);
        if (connected != this || !consented || connection != null) return;
        String blocked = bridgeBlocker();
        if (blocked != null) {
            // Herald's wake broadcast or SetupActivity retries once Herald is installed or updated.
            bridge = blocked;
            return;
        }
        Bridge attempt = new Bridge();
        boolean bound;
        try {
            bound = bindService(new Intent().setComponent(new ComponentName(HERALD_PACKAGE, BRIDGE_SERVICE_CLASS)),
                    attempt, BIND_AUTO_CREATE);
        } catch (SecurityException denied) {
            bridge = BRIDGE_PERMISSION_MISSING;
            return;
        }
        if (!bound) {
            // An older Herald without the bridge service: Android still wants the unbind.
            try { unbindService(attempt); } catch (RuntimeException notBound) { /* nothing held */ }
            bridge = BRIDGE_INCOMPATIBLE;
            scheduleRetry();
            return;
        }
        connection = attempt;
        bridge = BRIDGE_CONNECTING;
    }

    private void scheduleRetry() {
        main.removeCallbacks(reconnect);
        long wait = BACKOFF_MS[Math.min(retry, BACKOFF_MS.length - 1)];
        if (retry < BACKOFF_MS.length - 1) retry++;
        main.postDelayed(reconnect, wait);
    }

    private void reconnectNow() {
        if (!consented) return;
        if (sessionId != 0 && herald != null) return; // Already talking to Herald.
        main.removeCallbacks(reconnect);
        retry = 0;
        // A binding still waiting for Herald's process is replaced by a fresh one.
        releaseBinding();
        connectBridge();
    }

    private void releaseBinding() {
        Bridge held = connection;
        connection = null;
        herald = null;
        if (held == null) return;
        try { unbindService(held); } catch (RuntimeException notBound) { /* already released */ }
    }

    /** One binding attempt; callbacks from a replaced attempt are ignored. */
    private final class Bridge implements ServiceConnection {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if (connection != this || connected != RemoteKeysService.this) return;
            herald = new Messenger(binder);
            retry = 0;
            startSession();
        }

        /** Herald's process died; Android keeps this binding and reconnects when it comes back. */
        @Override public void onServiceDisconnected(ComponentName name) {
            if (connection != this) return;
            herald = null;
            endSession();
            bridge = BRIDGE_DISCONNECTED;
        }

        /** Herald was updated or the binding can never deliver again: release it and rebind with backoff. */
        @Override public void onBindingDied(ComponentName name) {
            if (connection != this) return;
            endSession();
            releaseBinding();
            bridge = BRIDGE_DISCONNECTED;
            scheduleRetry();
        }

        /** Herald returned no binder: not a bridge this add-on understands. */
        @Override public void onNullBinding(ComponentName name) {
            if (connection != this) return;
            endSession();
            releaseBinding();
            bridge = BRIDGE_INCOMPATIBLE;
        }
    }

    private void startSession() {
        long id;
        do { id = RANDOM.nextLong(); } while (id == 0 || id == sessionId);
        endSession();
        sessionId = id;
        bridge = BRIDGE_CONNECTED;
        Bundle hello = new Bundle();
        reportedModes = supportedModes();
        reportedFiltering = Boolean.TRUE.equals(listening);
        hello.putInt(KEY_SUPPORTED_MODES, reportedModes);
        hello.putBoolean(KEY_FILTERING, reportedFiltering);
        if (!send(MSG_HELLO, hello)) bridge = BRIDGE_DISCONNECTED;
    }

    /** Forgets the session: Herald's config and everything inactive cleanup drops; filtering off. */
    private void endSession() {
        clearInactiveState();
        sessionId = 0;
        configured = false;
        inactiveReason = null;
        configGen = 0;
        seenGen = 0;
        refresh();
    }

    /**
     * The one cleanup for every state in which no key may act: a stopped, builtin_active or untrusted
     * config, the end of a session, onInterrupt and missing consent. Ends the capture and test mode
     * (telling Herald while the session is open, so its learn answers now), the learned key's repeats,
     * the held classic key and every pending replay, learned-key gestures, volume repeats and the key
     * list, then turns key filtering off. Keeps seenGen: a malformed config never rolls it back.
     */
    private void clearInactiveState() {
        long refused = captureId;
        main.removeCallbacks(learnTimeout);
        captureId = 0;
        testing = false;
        main.removeCallbacks(expireCapture);
        learnedKey = 0;
        resetClassic();
        cancelReplays();
        active = paused = false;
        mode = 0;
        targetHud = false;
        hudReady = false;
        parkedKey = null;
        keysJson = null;
        keysRevision = 0;
        keys = Collections.emptyList();
        index = new RemoteKeys.KeyIndex(keys);
        clearGestures();
        stopVolumeRepeat();
        refresh();
        if (refused != 0) refuseCapture(refused);
    }

    /** Herald's capture id ends without a key. */
    private void refuseCapture(long id) {
        Bundle refused = new Bundle();
        refused.putLong(KEY_CAPTURE_ID, id);
        send(MSG_LEARN_REFUSED, refused);
    }

    /** Sends one message in the current session; a dead Herald ends the session and the binding waits. */
    private boolean send(int what, Bundle data) {
        Messenger target = herald;
        long sid = sessionId;
        if (target == null || sid == 0) return false;
        data.putInt(KEY_PROTOCOL, PROTOCOL_VERSION);
        data.putLong(KEY_SESSION_ID, sid);
        Message msg = Message.obtain(null, what);
        msg.setData(data);
        msg.replyTo = incoming;
        try {
            target.send(msg);
            return true;
        } catch (RemoteException | RuntimeException gone) {
            Log.w(TAG, "bridge: Herald is gone");
            herald = null;
            endSession();
            bridge = BRIDGE_DISCONNECTED;
            return false;
        }
    }

    /** Tells Herald when filtering or the supported modes changed, for /v1/status remote_shortcut. */
    private void reportState() {
        if (sessionId == 0) return;
        int modes = supportedModes();
        boolean filters = Boolean.TRUE.equals(listening);
        if (modes == reportedModes && reportedFiltering != null && reportedFiltering == filters
                && filterReason.equals(reportedReason)) return;
        reportedReason = filterReason;
        reportedModes = modes;
        reportedFiltering = filters;
        Bundle state = new Bundle();
        state.putInt(KEY_SUPPORTED_MODES, modes);
        state.putBoolean(KEY_FILTERING, filters);
        state.putString(KEY_FILTER_REASON, filterReason);
        send(MSG_STATE, state);
    }

    // ---- Herald to add-on ----

    /** Only co.tbrkr.herald's own UID, signed with this app's key, may talk to the add-on. */
    private boolean fromHerald(Message msg) {
        int uid = msg.sendingUid;
        if (uid < 0) return false;
        PackageManager pm = getPackageManager();
        try {
            return pm.getPackageUid(HERALD_PACKAGE, 0) == uid
                    && pm.checkSignatures(Process.myUid(), uid) == PackageManager.SIGNATURE_MATCH;
        } catch (PackageManager.NameNotFoundException | RuntimeException unknown) {
            return false;
        }
    }

    /** Reads everything from msg before returning: the Handler recycles it. */
    private void onHeraldMessage(Message msg) {
        if (connected != this || !fromHerald(msg)) {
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
        if (sid == 0 || sid != sessionId) return; // A message for an ended session.
        if (data.getInt(KEY_PROTOCOL, -1) != PROTOCOL_VERSION) {
            if (msg.what == MSG_CONFIG) {
                long gen = data.getLong(KEY_CONFIG_GEN, 0);
                if (gen > seenGen) seenGen = gen;
                incompatibleConfig();
            }
            return;
        }
        switch (msg.what) {
            case MSG_CONFIG:
                config(data);
                break;
            case MSG_TRIGGER_CLASSIC_RESULT:
                finishReplay(data.getLong(KEY_GESTURE_ID, 0), data.getBoolean(KEY_TOOK_FOCUS, false));
                break;
            case MSG_LEARN_START:
                learnStart(data.getLong(KEY_CAPTURE_ID, 0), data.getBoolean(KEY_TESTING, false),
                        data.getLong(KEY_TIMEOUT_MS, 0));
                break;
            case MSG_LEARN_CANCEL:
                if (captureId != 0 && data.getLong(KEY_CAPTURE_ID, 0) == captureId) endCapture();
                break;
            case MSG_NAVIGATE:
                navigate(data.getLong(KEY_NAV_ID, 0), data.getInt(KEY_GLOBAL_ACTION, 0), data.getLong(KEY_DEADLINE, 0));
                break;
            default:
                break;
        }
    }

    /** Herald speaks another protocol or sent a config this add-on cannot trust: hold no key at all. */
    private void incompatibleConfig() {
        clearInactiveState();
        configured = false;
        inactiveReason = null;
        bridge = BRIDGE_INCOMPATIBLE;
    }

    private void config(Bundle data) {
        long gen = data.getLong(KEY_CONFIG_GEN, 0);
        if (gen <= 0) {
            incompatibleConfig();
            return;
        }
        if (gen <= seenGen) return; // Out of order or replayed.
        // Even a malformed config moves the boundary: nothing older is taken after it.
        seenGen = gen;
        String reason = data.getString(KEY_INACTIVE_REASON);
        String rawKeys = data.getString(KEY_KEYS_JSON);
        boolean on = data.getBoolean(KEY_ACTIVE, false);
        if (!isValidInactiveReason(reason) || on != REASON_NONE.equals(reason) || on && !isValidKeysJson(rawKeys)) {
            incompatibleConfig();
            return;
        }
        bridge = BRIDGE_CONNECTED;
        configGen = gen;
        configured = true;
        inactiveReason = reason;
        if (!on) {
            // Herald stopped or its built-in shortcut is active: hold no key at all.
            clearInactiveState();
            return;
        }
        if (data.getBoolean(KEY_PAUSED, false)) {
            clearInactiveState();
            active = true; // Home/Back navigation still uses the same authorized session.
            paused = true;
            return;
        }
        paused = false;
        long newRevision = data.getLong(KEY_KEYS_REVISION, 0);
        boolean sameKeys = rawKeys.equals(keysJson) && newRevision == keysRevision;
        active = true;
        mode = data.getInt(KEY_MODE, 0);
        targetHud = data.getBoolean(KEY_TARGET_HUD, false);
        hudReady = data.getBoolean(KEY_HUD_READY, false);
        parkedKey = data.getString(KEY_PARKED_MONITOR_KEY);
        keysRevision = newRevision;
        if (!sameKeys) {
            keysJson = rawKeys;
            keys = Collections.unmodifiableList(new ArrayList<>(RemoteKeys.parse(Json.parseValue(rawKeys))));
            index = new RemoteKeys.KeyIndex(keys);
            // Match MonitorShortcut.keysChanged(): drop every pending gesture/timer when the key list or
            // revision changes so a tap started under an old mapping never fires a newer mapping's action.
            clearGestures();
            if (volumeKey != 0 && mappedCode(volumeKey)) stopVolumeRepeat();
        }
        refresh();
    }

    /** The session can navigate even when interception is paused. */
    private boolean activeConfig() {
        return consented && sessionId != 0 && configured && active;
    }

    /**
     * Home or Back for Herald, only under an active config and before the request's deadline: a command
     * Herald already gave up on (its 504) never runs late.
     */
    private void navigate(long navId, int globalAction, long deadline) {
        if (navId == 0) return;
        // Only Home and Back, never the local replay actions or anything else.
        boolean ok = activeConfig() && isAllowedGlobalAction(globalAction)
                && deadline > 0 && SystemClock.elapsedRealtime() < deadline
                && performGlobalAction(globalAction);
        Bundle result = new Bundle();
        result.putLong(KEY_NAV_ID, navId);
        result.putBoolean(KEY_OK, ok);
        send(MSG_NAV_RESULT, result);
    }

    // ---- Filtering ----

    private boolean supported(int setting) {
        if (setting == 0) return true;
        // getSystemActions() is Android 11+; KeyPolicy only asks on the releases that have it.
        return KeyPolicy.shortcutSupported(setting, Build.VERSION.SDK_INT, m -> getSystemActions().stream()
                .anyMatch(item -> item.getId() == (m == 2 ? GLOBAL_ACTION_BACK : GLOBAL_ACTION_DPAD_CENTER)));
    }

    private int supportedModes() {
        int bits = 0;
        for (int m = 0; m < 4; m++) if (supported(m)) bits |= modeBit(m);
        return bits;
    }

    private boolean classicReady() {
        return active && mode != 0 && supported(mode) && (targetHud ? hudReady : parkedKey != null);
    }

    /** Filters keys only while one of them can do something; reports a change to Herald. */
    private void refresh() {
        if (connected != this) return;
        filterReason = RemoteKeys.filterReason(captureId != 0, classicReady(), !keys.isEmpty(),
                heldKey != 0 || learnedKey != 0);
        boolean listen = consented && !paused && !"idle".equals(filterReason);
        if (!listen) stopVolumeRepeat();
        if (listening == null || listening != listen) setFilter(listen);
        reportState();
    }

    private void setFilter(boolean listen) {
        AccessibilityServiceInfo info = getServiceInfo();
        if (info == null) {
            listening = false;
            return;
        }
        int flag = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
        int flags = listen ? info.flags | flag : info.flags & ~flag;
        if (flags != info.flags) {
            info.flags = flags;
            setServiceInfo(info);
        }
        listening = listen;
    }

    // ---- Keys ----

    /** Never blocks: decisions use the last config, Herald is told afterwards. Dormant: every key passes. */
    @Override protected boolean onKeyEvent(KeyEvent event) {
        if (!consented || paused || !Boolean.TRUE.equals(listening)) return false;
        int key = event.getKeyCode();
        if (volumeKey != 0 && event.getAction() == KeyEvent.ACTION_UP && key == volumeKey) {
            stopVolumeRepeat();
        }
        if (captureId != 0 && testing) {
            // Leave Cancel reachable even if the user has assigned Back or OK.
            if (RemoteKeys.testNavigation(key)) return false;
            // A pressed shortcut (including classic Mute) must not open the HUD.
            if (learnKey(event, key)) return true;
        }
        if (key == KeyEvent.KEYCODE_VOLUME_MUTE || key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_DPAD_CENTER) {
            Boolean classic = classicKey(event, key);
            if (classic != null) return classic;
        }
        if ((captureId != 0 || learnedKey != 0) && learnKey(event, key)) return true;
        if (!active) return false;
        if ((key == KeyEvent.KEYCODE_VOLUME_UP || key == KeyEvent.KEYCODE_VOLUME_DOWN) && !mappedCode(key)) {
            volumeKey(event, key);
            return false; // Android keeps handling the key, CEC included; this only adds the missing repeats.
        }
        return index.contains(key) && learnedMapping(event, key);
    }

    private boolean mappedCode(int key) {
        return index.contains(key);
    }

    /** The classic Off/Mute/Hold Back/Hold OK path: true consumed, false passed on, null not taken here. */
    private Boolean classicKey(KeyEvent event, int key) {
        // Android may offer the synthesized short Back/OK to the filter a second time.
        if (event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD && key == replayKey
                && SystemClock.uptimeMillis() <= replayUntil) {
            if (event.getAction() == KeyEvent.ACTION_UP) replayKey = 0;
            return false;
        }
        if (heldKey == key && heldDevice == event.getDeviceId() && heldDown != event.getDownTime()
                && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            resetClassic();
            refresh();
        }
        if (heldKey == key && heldDevice == event.getDeviceId() && heldDown == event.getDownTime()) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() > 0) {
                main.removeCallbacks(expireClassic);
                main.postDelayed(expireClassic, RemoteKeys.PRESS_TIMEOUT_MS);
            }
            if (event.getAction() == KeyEvent.ACTION_UP) classicUp(event, key);
            return true;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0 || heldKey != 0) return null;
        if (!(mode == 1 && key == KeyEvent.KEYCODE_VOLUME_MUTE
                || mode == 2 && key == KeyEvent.KEYCODE_BACK
                || mode == 3 && key == KeyEvent.KEYCODE_DPAD_CENTER) || !classicReady()) return null;
        // An earlier press still waiting for its answer keeps its own replay (pendingReplays).
        heldKey = key;
        heldDevice = event.getDeviceId();
        heldDown = event.getDownTime();
        main.postDelayed(expireClassic, RemoteKeys.PRESS_TIMEOUT_MS);
        heldGesture = ++nextGesture;
        heldSent = false;
        heldAnswered = false;
        heldTook = false;
        heldGen = configGen;
        heldTargetHud = targetHud;
        heldParkedKey = targetHud ? null : parkedKey;
        long holdWindow = mode == 1 ? 0 : ViewConfiguration.getLongPressTimeout();
        // Translate KeyEvent.getDownTime() (uptimeMillis) into elapsedRealtime while preserving negative
        // delivery lag (clamping only bogus future timestamps), so delayed ACTION_DOWN never extends expiry.
        long downOffset = Math.min(0L, heldDown - SystemClock.uptimeMillis());
        heldDeadline = SystemClock.elapsedRealtime() + downOffset + holdWindow + CLASSIC_ACK_TIMEOUT_MS;
        shortAction = mode == 2 ? GLOBAL_ACTION_BACK : mode == 3 ? GLOBAL_ACTION_DPAD_CENTER : 0;
        if (mode == 1) sendClassic();
        else main.postAtTime(classicLong, heldDown + holdWindow);
        refresh();
        return true;
    }

    /** The hold reached the long-press timeout: ask Herald to take focus. */
    private void classicLongPress() {
        if (heldKey != 0 && !heldSent) sendClassic();
    }

    /**
     * Asks Herald for the target and expiration taken at key-down, never a newer one; Herald refuses a
     * request whose generation is no longer current or that reaches it at or after the deadline.
     */
    private void sendClassic() {
        heldSent = true;
        if (SystemClock.elapsedRealtime() >= heldDeadline) {
            // The key-down deadline already passed (delayed callback): never ask Herald late.
            heldAnswered = true;
            heldTook = false;
            return;
        }
        Bundle trigger = new Bundle();
        trigger.putLong(KEY_GESTURE_ID, heldGesture);
        trigger.putLong(KEY_CONFIG_GEN, heldGen);
        trigger.putBoolean(KEY_TARGET_HUD, heldTargetHud);
        trigger.putString(KEY_PARKED_MONITOR_KEY, heldParkedKey);
        trigger.putLong(KEY_DEADLINE, heldDeadline);
        send(MSG_TRIGGER_CLASSIC, trigger);
    }

    private void classicUp(KeyEvent event, int key) {
        main.removeCallbacks(classicLong);
        if (!heldTook && !event.isCanceled() && shortAction != 0) {
            // A long press whose timer had not run yet still asks Herald, like a timely one.
            if (!heldSent && event.getEventTime() - heldDown >= ViewConfiguration.getLongPressTimeout()) sendClassic();
            long wait = heldDeadline + CLASSIC_ACK_GRACE_MS - SystemClock.elapsedRealtime();
            if (heldSent && !heldAnswered && sessionId != 0 && wait > 0) {
                // Herald has not answered yet and may still act until its deadline: replay the short
                // press only if no took_focus arrives by then.
                awaitAnswer(heldGesture, key, shortAction, wait);
            } else {
                replay(key, shortAction);
            }
        }
        resetClassic();
        refresh();
    }

    /** Holds one released press's replay until Herald answers or its own fallback runs. */
    private void awaitAnswer(long gesture, int key, int action, long wait) {
        PendingReplay pending = new PendingReplay(key, action);
        pending.fallback = () -> {
            if (pendingReplays.get(gesture) == pending) finishReplay(gesture, false);
        };
        pendingReplays.put(gesture, pending);
        main.postDelayed(pending.fallback, wait);
    }

    /** Herald's took_focus for a gesture, or that gesture's fallback (took false). */
    private void finishReplay(long gesture, boolean took) {
        if (gesture == 0) return;
        if (heldKey != 0 && gesture == heldGesture) {
            // Still held: the release decides.
            heldAnswered = true;
            heldTook = took;
            return;
        }
        PendingReplay pending = pendingReplays.remove(gesture);
        if (pending == null) return; // Stale or already replayed.
        main.removeCallbacks(pending.fallback);
        if (!took) replay(pending.key, pending.action);
    }

    private void cancelReplays() {
        for (PendingReplay pending : pendingReplays.values()) main.removeCallbacks(pending.fallback);
        pendingReplays.clear();
    }

    /** A consumed short Back or OK still does its normal job. */
    private void replay(int key, int action) {
        if (action == 0) return;
        replayKey = key;
        replayUntil = SystemClock.uptimeMillis() + REPLAY_SUPPRESS_MS;
        performGlobalAction(action);
    }

    private void resetClassic() {
        main.removeCallbacks(expireClassic);
        main.removeCallbacks(classicLong);
        heldKey = 0;
        heldSent = false;
        heldAnswered = false;
        heldTook = false;
        heldParkedKey = null;
        heldDeadline = 0;
    }

    // ---- Volume ----

    /**
     * Key filtering costs held volume keys their repeats; adds them back and stops as soon as
     * Android's own repeats show up (MonitorShortcut's behaviour, PLAN-20261209-remote-key-triggers T09).
     */
    private void volumeKey(KeyEvent event, int key) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            main.removeCallbacks(volumeRepeat);
            volumeKey = key;
            volumeDown = event.getDownTime();
            volumeSteps = 0;
            volumeSawRepeat = false;
            main.postAtTime(volumeRepeat, volumeDown + ViewConfiguration.getKeyRepeatTimeout());
        } else if (event.getAction() == KeyEvent.ACTION_DOWN && key == volumeKey) {
            volumeSawRepeat = true;
        } else if (event.getAction() == KeyEvent.ACTION_UP && key == volumeKey) {
            stopVolumeRepeat();
        }
    }

    private void stopVolumeRepeat() {
        volumeKey = 0;
        main.removeCallbacks(volumeRepeat);
    }

    private final Runnable volumeRepeat = new Runnable() {
        @Override public void run() {
            if (volumeKey == 0 || !Boolean.TRUE.equals(listening) || !active || mappedCode(volumeKey)) {
                stopVolumeRepeat();
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (now - volumeDown >= RemoteKeys.PRESS_TIMEOUT_MS) {
                stopVolumeRepeat();
                return;
            }
            long due = KeyPolicy.volumeRepeat(volumeDown, now,
                    ViewConfiguration.getKeyRepeatTimeout(), ViewConfiguration.getKeyRepeatDelay(), volumeSawRepeat);
            AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
            int direction = volumeKey == KeyEvent.KEYCODE_VOLUME_UP ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
            while (audio != null && volumeSteps < due) {
                audio.adjustSuggestedStreamVolume(direction, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI);
                volumeSteps++;
            }
            if (volumeKey != 0 && !volumeSawRepeat) main.postDelayed(this, ViewConfiguration.getKeyRepeatDelay());
        }
    };

    // ---- Learn ----

    private void learnStart(long id, boolean test, long timeoutMs) {
        if (id == 0) return;
        if (paused || !activeConfig()) {
            // Stopped, built-in shortcut in charge or no trusted config: no key is taken for Herald.
            refuseCapture(id);
            return;
        }
        endCapture();
        captureId = id;
        testing = test;
        long wait = timeoutMs <= 0 ? MAX_LEARN_MS : Math.min(timeoutMs, MAX_LEARN_MS);
        // Herald cancels on its own timeout; this only bounds a cancel that never arrives.
        main.postDelayed(learnTimeout, wait + 1000);
        refresh();
    }

    private void endCapture() {
        main.removeCallbacks(learnTimeout);
        captureId = 0;
        testing = false;
        refresh();
    }

    /** Takes the first learnable key down while a capture waits, then its repeats and up. */
    private boolean learnKey(KeyEvent event, int key) {
        if (learnedKey != 0 && key == learnedKey && event.getDownTime() == learnedDown) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() > 0) {
                main.removeCallbacks(expireCapture);
                main.postDelayed(expireCapture, RemoteKeys.PRESS_TIMEOUT_MS);
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                main.removeCallbacks(expireCapture);
                learnedKey = 0;
                refresh();
            }
            return true;
        }
        if (learnedKey != 0 && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            // A new press means the learned key's up never came (remote gone): stop holding filtering on for it.
            main.removeCallbacks(expireCapture);
            learnedKey = 0;
            refresh();
        }
        if (captureId == 0 || !activeConfig() || event.getAction() != KeyEvent.ACTION_DOWN
                || event.getRepeatCount() != 0 || !RemoteKeys.learnable(key)) return false;
        InputDevice device = event.getDevice();
        Bundle result = new Bundle();
        result.putLong(KEY_CAPTURE_ID, captureId);
        result.putInt(KEY_KEY_CODE, key);
        result.putString(KEY_KEY_NAME, RemoteKeys.keyName(key, KeyEvent.keyCodeToString(key)));
        result.putString(KEY_DEVICE, device == null ? null : device.getDescriptor());
        result.putString(KEY_DEVICE_NAME, device == null ? null : device.getName());
        if (!send(MSG_LEARN_RESULT, result)) return false;
        main.removeCallbacks(learnTimeout);
        captureId = 0;
        testing = false;
        learnedKey = key;
        learnedDown = event.getDownTime();
        main.postDelayed(expireCapture, RemoteKeys.PRESS_TIMEOUT_MS);
        refresh();
        return true;
    }

    // ---- Learned keys (RemoteKeys.KeyGesture, as MonitorShortcut runs them) ----

    /** Immutable mappings keep the same identity until an edit or an entitlement change. */
    private final class Live implements Runnable {
        final RemoteKeys.Press press;

        Live(RemoteKeys.Mapping mapping) {
            press = new RemoteKeys.Press(mapping, ViewConfiguration.getLongPressTimeout(),
                    ViewConfiguration.getDoubleTapTimeout(), type -> fire(mapping, type));
        }

        @Override public void run() {
            press.tick(SystemClock.uptimeMillis());
            schedule();
        }

        void schedule() {
            main.removeCallbacksAndMessages(this);
            long at = press.nextTimer();
            if (at >= 0) main.postAtTime(this, this, at);
        }
    }

    private boolean learnedMapping(KeyEvent event, int key) {
        String device = null;
        if (index.needsDevice(key)) {
            InputDevice input = event.getDevice();
            device = input == null ? null : input.getDescriptor();
        }
        RemoteKeys.Mapping m = RemoteKeys.match(keys, key, device);
        if (m == null) return false;
        Live live = gestures.get(m.id);
        if (live == null || live.press.mapping != m) {
            if (live != null) main.removeCallbacksAndMessages(live);
            live = new Live(m);
            gestures.put(m.id, live);
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            live.press.down(event.getDeviceId(), event.getDownTime(), event.getEventTime(), SystemClock.uptimeMillis());
            live.schedule();
        } else if (live.press.matches(event.getDeviceId(), event.getDownTime())) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                live.press.up(event.getEventTime(), event.isCanceled());
                live.schedule();
            } else if (event.getAction() == KeyEvent.ACTION_DOWN) {
                live.press.repeat(SystemClock.uptimeMillis());
            }
        }
        return !passes(m);
    }

    private void clearGestures() {
        for (Live live : gestures.values()) main.removeCallbacksAndMessages(live);
        gestures.clear();
    }

    /**
     * True when Android keeps the key: keep_normal, or a Back/OK whose short press is unmapped but
     * this Android cannot replay it (Hold OK needs Android 13), so the key is never left dead.
     */
    private boolean passes(RemoteKeys.Mapping m) {
        if (m.keepNormal) return true;
        boolean replayable = m.keyCode == KeyEvent.KEYCODE_BACK || m.keyCode == KeyEvent.KEYCODE_DPAD_CENTER;
        return replayable && m.press.equals("none") && replayAction(m.keyCode) == 0;
    }

    private int replayAction(int key) {
        if (key == KeyEvent.KEYCODE_BACK && supported(2)) return GLOBAL_ACTION_BACK;
        if (key == KeyEvent.KEYCODE_DPAD_CENTER && supported(3)) return GLOBAL_ACTION_DPAD_CENTER;
        return 0;
    }

    private void fire(RemoteKeys.Mapping m, String type) {
        String action = m.actionFor(type);
        switch (action) {
            case "none":
                // A consumed Back or OK still does its normal job on a short press.
                if (type.equals("single_press") && !passes(m)) replay(m.keyCode, replayAction(m.keyCode));
                break;
            case "hud":
            case "monitor":
                if (!type.equals("long_press_end")) trigger(m, type, action);
                break;
            case "event":
                trigger(m, type, action);
                break;
            default:
                break;
        }
    }

    /**
     * Herald looks the key up in its own live list and decides what runs; the name and action are
     * informational. The config generation and key revision let Herald refuse a trigger decided on an
     * older list, where the same id may now be another key.
     */
    private void trigger(RemoteKeys.Mapping m, String gesture, String action) {
        if (!activeConfig() || !isValidTriggerGesture(gesture) || !isValidTriggerAction(action)) return;
        Bundle trigger = new Bundle();
        trigger.putLong(KEY_CONFIG_GEN, configGen);
        trigger.putLong(KEY_KEYS_REVISION, keysRevision);
        trigger.putString(KEY_ID, m.id);
        trigger.putString(KEY_NAME, m.name);
        trigger.putString(KEY_GESTURE, gesture);
        trigger.putString(KEY_ACTION, action);
        send(MSG_TRIGGER_KEY, trigger);
    }
}
