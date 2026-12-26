package co.tbrkr.herald;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Toast;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Local opt-in shortcut. No accessibility events or window content are requested. */
public final class MonitorShortcut extends AccessibilityService {
    static final String[] MODES = {"Off", "Mute", "Hold Back", "Hold OK"};
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile MonitorShortcut connected;
    /** One capture for the learn API or local test, guarded by MonitorShortcut.class. */
    private static volatile CompletableFuture<Map<String, Object>> learning;
    private static volatile boolean testing;
    private int classicMode;
    private boolean paused;
    private volatile String filterReason = "idle";
    private final Handler main = new Handler(Looper.getMainLooper());
    private int heldKey = KeyEvent.KEYCODE_UNKNOWN, heldDevice, shortAction, replayKey;
    private long heldDown, replayUntil;
    /** The key a learn took: its repeats and up are consumed too. */
    private int learnedKey;
    private long learnedDown;
    private final Runnable expireCapture = () -> {
        learnedKey = 0;
        refresh();
    };
    private final Runnable expireClassic = this::resetGesture;
    /** A held volume key whose repeats key filtering swallows (T09); main thread only. */
    private int volumeKey;
    private long volumeDown, volumeSteps;
    private boolean volumeSawRepeat;
    /** Learned keys' gesture state by mapping id; main thread only. */
    private final Map<String, Live> gestures = new HashMap<>();
    /** Written on the main thread, read by request threads for remote_shortcut.filtering. */
    private volatile Boolean listening;
    private CardSpec target;
    private boolean tookFocus, openingHud;

    static boolean targetsHud(Context context) {
        return context.getSharedPreferences("monitor_shortcut", MODE_PRIVATE).getBoolean("hud", false);
    }

    /** The preference is shared with the Herald Remote Keys add-on: RemoteShortcutHost owns the write. */
    static void targetHud(Context context, boolean enabled) { RemoteShortcutHost.targetHud(context, enabled); }

    private static boolean hudReady() {
        HeraldService service = HeraldService.instance();
        return service != null && service.canOpenHud();
    }

    static int mode(Context context) {
        return context.getSharedPreferences("monitor_shortcut", MODE_PRIVATE).getInt("mode", 2);
    }

    /** Connected and, on Google Play, agreed to: the service may act on keys. */
    static boolean available() { return active() != null; }

    private static MonitorShortcut active() {
        MonitorShortcut service = connected;
        return service == null || dormant(service) ? null : service;
    }

    // ---- Consent on Google Play (PLAN-20261226-play-remote-keys-rollout T10) ----

    /** A Play build whose person has not agreed to Herald's disclosure yet, even if Android already runs the service. */
    private static boolean dormant(Context c) {
        return KeyPolicy.builtinDormant(RemoteShortcutHost.playBuild(c),
                c.getSharedPreferences("monitor_shortcut", MODE_PRIVATE).getBoolean("consent_accepted", false));
    }

    /** The service has run with consent on this TV at least once. */
    static boolean used(Context c) {
        return c.getSharedPreferences("monitor_shortcut", MODE_PRIVATE).getBoolean("used", false);
    }

    /** On in Android's Accessibility settings and allowed to act. An unreadable setting counts as off. */
    static boolean turnedOn(Context c) { return listed(c) && !dormant(c); }

    private static boolean listed(Context c) {
        try {
            return KeyPolicy.shortcutListed(android.provider.Settings.Secure.getString(c.getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), c.getPackageName());
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    /** Main thread. The person agreed to the disclosure: a service Android already runs starts working now. */
    static void recordConsent(Context c) {
        c.getSharedPreferences("monitor_shortcut", MODE_PRIVATE).edit().putBoolean("consent_accepted", true).apply();
        MonitorShortcut service = connected;
        if (service != null) service.start();
    }

    /** Main thread. Starts filtering and hands the buttons over from the add-on, unless consent is missing. */
    private void start() {
        if (!dormant(this) && !used(this))
            getSharedPreferences("monitor_shortcut", MODE_PRIVATE).edit().putBoolean("used", true).apply();
        refresh();
        RemoteBridgeHost.pushConfig(this, false);
    }

    /** Runs a global navigation action (Home/Back) without changing key-event filtering. */
    static boolean performNavigation(int globalAction) {
        MonitorShortcut service = active();
        if (service == null) return false;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return service.performGlobalAction(globalAction);
        }
        CountDownLatch latch = new CountDownLatch(1);
        boolean[] result = new boolean[1];
        MAIN.post(() -> {
            try {
                MonitorShortcut current = active();
                if (current != null) result[0] = current.performGlobalAction(globalAction);
            } finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(2, TimeUnit.SECONDS)) return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return result[0];
    }

    /**
     * The remote_shortcut object in /v1/status (PLAN-20261209-reliability-pack T01). Every Play build has this
     * service, so one that never ran reports mode off and no active keys: Home Assistant warns about a shortcut in use.
     */
    static java.util.Map<String, Object> status(Context c) {
        MonitorShortcut service = active();
        HeraldService herald = HeraldService.instance();
        boolean unused = RemoteShortcutHost.playBuild(c) && !used(c);
        return Json.fields("enabled", listed(c), "bound", service != null,
                "mode", KeyPolicy.shortcutModeKey(unused ? 0 : mode(c)),
                "target", targetsHud(c) ? "hud" : "monitor",
                "filtering", service != null && Boolean.TRUE.equals(service.listening),
                "filter_reason", service == null ? "disconnected" : service.filterReason,
                "keys", herald == null ? 0 : herald.storedRemoteKeys().size(),
                "active", herald == null || unused ? 0 : herald.activeRemoteKeys().size(), "provider", "builtin");
    }

    static boolean supported(int mode) {
        if (mode == 0) return true;
        MonitorShortcut service = active();
        if (service == null) return false;
        return KeyPolicy.shortcutSupported(mode, Build.VERSION.SDK_INT, m -> service.getSystemActions().stream()
                .anyMatch(item -> item.getId() == (m == 2 ? GLOBAL_ACTION_BACK : GLOBAL_ACTION_DPAD_CENTER)));
    }

    /** The preference is shared with the Herald Remote Keys add-on: RemoteShortcutHost owns the write. */
    static void select(Context context, int mode) { RemoteShortcutHost.select(context, mode); }

    static void refresh() {
        // Request threads (remote key saves, learn) hand this to the main thread, where key events run.
        if (Looper.myLooper() != Looper.getMainLooper()) { MAIN.post(MonitorShortcut::refresh); return; }
        MonitorShortcut service = connected;
        if (service == null) return;
        boolean paused = RemoteShortcutHost.paused(service);
        if (paused && !service.paused) service.clearInput(RemoteKeys.PAUSED);
        service.paused = paused;
        service.classicMode = mode(service);
        boolean dormant = dormant(service);
        boolean classic = !paused && service.classicMode != 0 && supported(service.classicMode)
                && (targetsHud(service) ? hudReady() : parked() != null);
        service.filterReason = dormant ? "idle" : paused ? "paused" : RemoteKeys.filterReason(learning(), classic,
                !activeKeys().isEmpty(), service.heldKey != 0 || service.learnedKey != 0);
        boolean listen = !paused && !"idle".equals(service.filterReason);
        if (!listen) service.stopVolumeRepeat();
        if (service.listening != null && service.listening == listen) return;
        AccessibilityServiceInfo info = service.getServiceInfo();
        if (info == null) return;
        int flag = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
        int flags = listen ? info.flags | flag : info.flags & ~flag;
        if (flags != info.flags) {
            info.flags = flags;
            service.setServiceInfo(info);
        }
        service.listening = listen;
    }

    private static CardSpec parked() {
        HeraldService service = HeraldService.instance();
        return service != null && service.overlayAllowed() ? service.parkedMonitor() : null;
    }

    private final Runnable focus = () -> {
        HeraldService service = HeraldService.instance();
        if (openingHud != targetsHud(this) || service == null) return;
        if (!openingHud) { tookFocus = service.focusParkedMonitor(target); return; }
        if (service.canOpenHud()) {
            try { service.openHud(); tookFocus = true; }
            catch (Api.Failure noLongerAvailable) { tookFocus = false; }
        }
    };

    @Override protected void onServiceConnected() { connected = this; listening = null; start(); }

    @Override public void onSystemActionsChanged() { refresh(); }

    private void clearInput(String reason) {
        main.removeCallbacks(expireClassic);
        main.removeCallbacks(focus);
        main.removeCallbacks(expireCapture);
        heldKey = learnedKey = replayKey = 0;
        PASSED_ON.down(false, 0);
        target = null;
        for (Live live : gestures.values()) live.press.cancel();
        clearGestures();
        stopVolumeRepeat();
        synchronized (MonitorShortcut.class) {
            if (learning != null) learning.completeExceptionally(new IllegalStateException(reason));
        }
    }

    @Override public boolean onUnbind(Intent intent) {
        if (connected == this) connected = null;
        clearInput("shortcut off");
        RemoteBridgeHost.pushConfig(this, false); // An add-on that is still on takes over again.
        return super.onUnbind(intent);
    }

    /** Main thread only, like the key events and the overlay. */
    private static final KeyPolicy.PassedOnBack PASSED_ON = new KeyPolicy.PassedOnBack();

    /** Whether the Back the overlay just got is the release of the hold that opened it. */
    static boolean passedOnBack() { return PASSED_ON.take(SystemClock.uptimeMillis()); }

    @Override protected boolean onKeyEvent(KeyEvent event) {
        boolean consumed = handleKey(event);
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            long now = SystemClock.uptimeMillis();
            if (event.getAction() == KeyEvent.ACTION_UP)
                PASSED_ON.up(event.getDownTime(), event.getEventTime(), now, ViewConfiguration.getLongPressTimeout());
            else if (event.getRepeatCount() == 0) PASSED_ON.down(consumed, now);
        }
        return consumed;
    }

    private boolean handleKey(KeyEvent event) {
        if (paused || connected != this || !Boolean.TRUE.equals(listening)) return false;
        int key = event.getKeyCode();
        if (volumeKey != 0 && event.getAction() == KeyEvent.ACTION_UP && key == volumeKey) stopVolumeRepeat();
        if (testing) {
            // Leave Cancel reachable even if the user has assigned Back or OK.
            if (RemoteKeys.testNavigation(key)) return false;
            // A pressed shortcut (including classic Mute) must not open the HUD.
            if (learnKey(event, key)) return true;
        }
        if (key == KeyEvent.KEYCODE_VOLUME_MUTE || key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_DPAD_CENTER) {
            Boolean classic = classicKey(event, key);
            if (classic != null) return classic;
        }
        if ((learning != null || learnedKey != 0) && learnKey(event, key)) return true;
        HeraldService herald = HeraldService.instance();
        HeraldService.RemoteKeySet set = herald == null ? null : herald.remoteKeySet();
        boolean volume = key == KeyEvent.KEYCODE_VOLUME_UP || key == KeyEvent.KEYCODE_VOLUME_DOWN;
        if (set == null || !set.index.contains(key)) {
            if (volume) volumeKey(event, key);
            return false;
        }
        List<RemoteKeys.Mapping> active = herald.activeRemoteKeys(set);
        if (volume) {
            boolean mapped = false;
            for (RemoteKeys.Mapping m : active) if (m.keyCode == key) mapped = true;
            if (!mapped) {
                volumeKey(event, key);
                return false;
            }
        }
        return learnedMapping(event, key, active, set.index);
    }

    /**
     * Key filtering costs held volume keys their repeats (one step instead of eleven on the API 36
     * emulator, PLAN-20261209-reliability-pack evidence/volume-hold.md). Adds them back, and stops
     * as soon as Android's own repeats show up. On Android TV this never runs: KeyboardInterceptor
     * lets PhoneWindowManager consume volume keys before any filtering service sees them
     * (PLAN-20261209-remote-key-triggers T09 evidence/volume-keys.md). Kept for devices that pass them.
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
            if (volumeKey == 0) return;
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

    /** The classic Off/Mute/Hold Back/Hold OK path: true consumed, false passed on, null not taken here. */
    private Boolean classicKey(KeyEvent event, int key) {
        // Android may offer its synthesized short Back/OK to the filter a second time.
        if (event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD && key == replayKey
                && SystemClock.uptimeMillis() <= replayUntil) {
            if (event.getAction() == KeyEvent.ACTION_UP) replayKey = 0;
            return false;
        }
        if (heldKey == key && heldDevice == event.getDeviceId() && heldDown != event.getDownTime()
                && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) resetGesture();
        if (heldKey == key && heldDevice == event.getDeviceId() && heldDown == event.getDownTime()) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() > 0) {
                main.removeCallbacks(expireClassic);
                main.postDelayed(expireClassic, RemoteKeys.PRESS_TIMEOUT_MS);
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                main.removeCallbacks(focus);
                if (!tookFocus && !event.isCanceled() && shortAction != 0) {
                    if (event.getEventTime() - heldDown >= ViewConfiguration.getLongPressTimeout()) focus.run();
                    if (!tookFocus) {
                        replayKey = key;
                        replayUntil = SystemClock.uptimeMillis() + 500;
                        performGlobalAction(shortAction);
                    }
                }
                resetGesture();
            }
            return true;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0 || heldKey != 0) return null;
        int setting = classicMode;
        if (!(setting == 1 && key == KeyEvent.KEYCODE_VOLUME_MUTE
                || setting == 2 && key == KeyEvent.KEYCODE_BACK
                || setting == 3 && key == KeyEvent.KEYCODE_DPAD_CENTER) || !supported(setting)) return null;
        openingHud = targetsHud(this);
        target = openingHud ? null : parked();
        if (openingHud ? !hudReady() : target == null) return null;
        heldKey = key;
        heldDevice = event.getDeviceId();
        heldDown = event.getDownTime();
        main.postDelayed(expireClassic, RemoteKeys.PRESS_TIMEOUT_MS);
        shortAction = setting == 2 ? GLOBAL_ACTION_BACK : setting == 3 ? GLOBAL_ACTION_DPAD_CENTER : 0;
        tookFocus = false;
        if (setting == 1) focus.run();
        else main.postAtTime(focus, heldDown + ViewConfiguration.getLongPressTimeout());
        return true;
    }

    // ---- Learned remote keys (PLAN-20261209-remote-key-triggers T02) ----

    private static List<RemoteKeys.Mapping> activeKeys() {
        HeraldService service = HeraldService.instance();
        return service == null ? Collections.emptyList() : service.activeRemoteKeys();
    }

    /** The stored list or Pro changed: drop gesture state and recompute listening on the main thread. */
    static void keysChanged() {
        MAIN.post(() -> {
            MonitorShortcut service = connected;
            if (service != null) {
                service.clearGestures();
                service.stopVolumeRepeat();
            }
            refresh();
        });
    }

    static synchronized boolean learning() { return learning != null; }

    /**
     * POST /v1/remote_keys/learn: waits for the next remote key that is not reserved and answers
     * {ok, key_code, key_name, device, device_name}. Runs on a request thread.
     */
    static Map<String, Object> learn(Context context, long timeoutMs) {
        CompletableFuture<Map<String, Object>> pending = beginCapture(false);
        Context app = context.getApplicationContext();
        MAIN.post(() -> {
            if (!pending.isDone()) Toast.makeText(app, "Press the remote button you want to add.", Toast.LENGTH_LONG).show();
        });
        return Api.awaitRemoteKey(pending, timeoutMs);
    }

    /** Both Add and Test own exactly one capture until completion or cancellation. */
    static CompletableFuture<Map<String, Object>> beginCapture(boolean test) {
        CompletableFuture<Map<String, Object>> pending = new CompletableFuture<>();
        synchronized (MonitorShortcut.class) {
            MonitorShortcut service = active();
            if (service == null) throw new Api.Failure(409, "shortcut off");
            if (RemoteShortcutHost.paused(service)) throw new Api.Failure(409, RemoteKeys.PAUSED);
            if (learning != null) throw new Api.Failure(409, "learning");
            learning = pending;
            testing = test;
        }
        pending.whenComplete((result, error) -> {
            synchronized (MonitorShortcut.class) {
                if (learning == pending) {
                    learning = null;
                    testing = false;
                }
            }
            // Let learnKey latch the consumed down before reevaluating the filter.
            MAIN.post(MonitorShortcut::refresh);
        });
        refresh();
        return pending;
    }

    /** Takes the first learnable key down (RemoteKeys.learnable) while a learn waits, then its repeats and up. */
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
        CompletableFuture<Map<String, Object>> pending;
        synchronized (MonitorShortcut.class) { pending = learning; }
        if (pending == null || event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0
                || !RemoteKeys.learnable(key)) return false;
        InputDevice device = event.getDevice();
        Map<String, Object> learned = Json.fields("ok", true, "key_code", key,
                "key_name", RemoteKeys.keyName(key, KeyEvent.keyCodeToString(key)),
                "device", device == null ? null : descriptor(device.getDescriptor()),
                "device_name", device == null ? null : shown(device.getName()));
        if (!pending.complete(learned)) return false;
        learnedKey = key;
        learnedDown = event.getDownTime();
        main.postDelayed(expireCapture, RemoteKeys.PRESS_TIMEOUT_MS);
        return true;
    }

    /** A descriptor the mapping list accepts (1-64 printable ASCII), else null for any remote. */
    static String descriptor(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 64) return null;
        for (int i = 0; i < raw.length(); i++) if (raw.charAt(i) < 0x21 || raw.charAt(i) > 0x7e) return null;
        return raw;
    }

    /** A device name for display: control characters dropped, at most 64 characters, null when blank. */
    static String shown(String raw) {
        if (raw == null) return null;
        String name = raw.replaceAll("\\p{Cntrl}", " ").trim();
        if (name.length() > 64) name = name.substring(0, 64).trim();
        return name.isEmpty() ? null : name;
    }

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

    private boolean learnedMapping(KeyEvent event, int key, List<RemoteKeys.Mapping> active, RemoteKeys.KeyIndex index) {
        String device = null;
        if (index.needsDevice(key)) {
            InputDevice input = event.getDevice();
            device = input == null ? null : input.getDescriptor();
        }
        RemoteKeys.Mapping m = RemoteKeys.match(active, key, device);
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
    private static boolean passes(RemoteKeys.Mapping m) {
        if (m.keepNormal) return true;
        boolean replayable = m.keyCode == KeyEvent.KEYCODE_BACK || m.keyCode == KeyEvent.KEYCODE_DPAD_CENTER;
        return replayable && m.press.equals("none") && replayAction(m.keyCode) == 0;
    }

    private static int replayAction(int key) {
        if (key == KeyEvent.KEYCODE_BACK && supported(2)) return GLOBAL_ACTION_BACK;
        if (key == KeyEvent.KEYCODE_DPAD_CENTER && supported(3)) return GLOBAL_ACTION_DPAD_CENTER;
        return 0;
    }

    private void fire(RemoteKeys.Mapping m, String type) {
        if (!activeKeys().contains(m)) return;
        String action = m.actionFor(type);
        switch (action) {
            case "none":
                // A consumed Back or OK still does its normal job on a short press.
                if (type.equals("single_press") && !passes(m)) {
                    int global = replayAction(m.keyCode);
                    if (global != 0) {
                        replayKey = m.keyCode;
                        replayUntil = SystemClock.uptimeMillis() + 500;
                        performGlobalAction(global);
                    }
                }
                break;
            case "hud":
            case "monitor":
                if (!type.equals("long_press_end")) open(action.equals("hud"));
                break;
            case "event":
                HeraldService service = HeraldService.instance();
                if (service == null) break;
                // "gesture", not "type": EventLog.add sets the envelope's type to remote.key.
                Map<String, Object> fields = Json.fields("key", m.id, "name", m.name, "gesture", type);
                if (type.equals("multi_press")) fields.put("count", 2);
                service.events().add("remote.key", fields);
                break;
            default:
                break;
        }
    }

    /** A learned key's hud or monitor action: what the focus runnable does for that target. */
    private static void open(boolean hud) {
        HeraldService service = HeraldService.instance();
        if (service == null) return;
        if (!hud) {
            service.cameraKey();
            return;
        }
        if (service.canOpenHud()) {
            try { service.openHud(); }
            catch (Api.Failure noLongerAvailable) { /* nothing to open */ }
        }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent unused) {}
    private void resetGesture() {
        main.removeCallbacks(expireClassic);
        main.removeCallbacks(focus);
        heldKey = 0;
        target = null;
        refresh();
    }
    @Override public void onInterrupt() { clearInput("shortcut off"); refresh(); }
}
