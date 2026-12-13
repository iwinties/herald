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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Local opt-in shortcut. No accessibility events or window content are requested. */
public final class MonitorShortcut extends AccessibilityService {
    static final String[] MODES = {"Off", "Mute", "Hold Back", "Hold OK"};
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile MonitorShortcut connected;
    /** One capture for the learn API or local test, guarded by MonitorShortcut.class. */
    private static CompletableFuture<Map<String, Object>> learning;
    private static boolean testing;
    private final Handler main = new Handler(Looper.getMainLooper());
    private int heldKey = KeyEvent.KEYCODE_UNKNOWN, heldDevice, shortAction, replayKey;
    private long heldDown, replayUntil;
    /** The key a learn took: its repeats and up are consumed too. */
    private int learnedKey;
    private long learnedDown;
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

    static void targetHud(Context context, boolean enabled) {
        context.getSharedPreferences("monitor_shortcut", MODE_PRIVATE).edit().putBoolean("hud", enabled).apply();
        refresh();
    }

    private static boolean hudReady() {
        HeraldService service = HeraldService.instance();
        return service != null && service.canOpenHud();
    }

    static int mode(Context context) {
        return context.getSharedPreferences("monitor_shortcut", MODE_PRIVATE).getInt("mode", 2);
    }

    static boolean available() { return connected != null; }

    /** Runs a global navigation action (Home/Back) without changing key-event filtering. */
    static boolean performNavigation(int globalAction) {
        MonitorShortcut service = connected;
        if (service == null) return false;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return service.performGlobalAction(globalAction);
        }
        CountDownLatch latch = new CountDownLatch(1);
        boolean[] result = new boolean[1];
        MAIN.post(() -> {
            try {
                MonitorShortcut current = connected;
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

    /** The remote_shortcut object in /v1/status (PLAN-20261209-reliability-pack T01). */
    static java.util.Map<String, Object> status(Context c) {
        boolean enabled;
        try {
            enabled = KeyPolicy.shortcutListed(android.provider.Settings.Secure.getString(c.getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), c.getPackageName());
        } catch (RuntimeException unreadable) {
            enabled = false;
        }
        MonitorShortcut service = connected;
        HeraldService herald = HeraldService.instance();
        return Json.fields("enabled", enabled, "bound", service != null, "mode", KeyPolicy.shortcutModeKey(mode(c)),
                "target", targetsHud(c) ? "hud" : "monitor",
                "filtering", service != null && Boolean.TRUE.equals(service.listening),
                "keys", herald == null ? 0 : herald.storedRemoteKeys().size(),
                "active", herald == null ? 0 : herald.activeRemoteKeys().size());
    }

    static boolean supported(int mode) {
        if (mode == 0) return true;
        MonitorShortcut service = connected;
        if (service == null) return false;
        return KeyPolicy.shortcutSupported(mode, Build.VERSION.SDK_INT, m -> service.getSystemActions().stream()
                .anyMatch(item -> item.getId() == (m == 2 ? GLOBAL_ACTION_BACK : GLOBAL_ACTION_DPAD_CENTER)));
    }

    static void select(Context context, int mode) {
        if (mode < 0 || mode >= MODES.length || !supported(mode)) return;
        context.getSharedPreferences("monitor_shortcut", MODE_PRIVATE).edit().putInt("mode",mode).apply();
        refresh();
    }

    static void refresh() {
        // Request threads (remote key saves, learn) hand this to the main thread, where key events run.
        if (Looper.myLooper() != Looper.getMainLooper()) { MAIN.post(MonitorShortcut::refresh); return; }
        MonitorShortcut service = connected;
        if (service == null) return;
        int setting = mode(service);
        boolean listen = service.heldKey != 0 || setting != 0 && supported(setting)
                && (targetsHud(service) ? hudReady() : parked() != null)
                || service.learnedKey != 0 || learning() || !activeKeys().isEmpty();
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

    @Override protected void onServiceConnected() { connected = this; listening = null; refresh(); }

    @Override public void onSystemActionsChanged() { refresh(); }

    @Override public boolean onUnbind(Intent intent) {
        main.removeCallbacks(focus);
        heldKey = 0;
        target = null;
        learnedKey = 0;
        clearGestures();
        stopVolumeRepeat();
        if (connected == this) connected = null;
        synchronized (MonitorShortcut.class) {
            if (learning != null) learning.completeExceptionally(new IllegalStateException("shortcut off"));
        }
        return super.onUnbind(intent);
    }

    @Override protected boolean onKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        if (testingButton()) {
            // Leave Cancel reachable even if the user has assigned Back or OK.
            if (RemoteKeys.testNavigation(key)) return false;
            // A pressed shortcut (including classic Mute) must not open the HUD.
            if (learnKey(event, key)) return true;
        }
        if (key == KeyEvent.KEYCODE_VOLUME_MUTE || key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_DPAD_CENTER) {
            Boolean classic = classicKey(event, key);
            if (classic != null) return classic;
        }
        if (learnKey(event, key)) return true;
        if ((key == KeyEvent.KEYCODE_VOLUME_UP || key == KeyEvent.KEYCODE_VOLUME_DOWN) && !mappedCode(key)) {
            volumeKey(event, key);
            return false; // Android keeps handling the key, CEC included; this only adds the missing repeats.
        }
        return learnedMapping(event, key);
    }

    private static boolean mappedCode(int key) {
        for (RemoteKeys.Mapping m : activeKeys()) if (m.keyCode == key) return true;
        return false;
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
            long due = KeyPolicy.volumeRepeat(volumeDown, SystemClock.uptimeMillis(),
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
                heldKey = 0;
                target = null;
                refresh();
            }
            return true;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0 || heldKey != 0) return null;
        int setting = mode(this);
        if (!(setting == 1 && key == KeyEvent.KEYCODE_VOLUME_MUTE
                || setting == 2 && key == KeyEvent.KEYCODE_BACK
                || setting == 3 && key == KeyEvent.KEYCODE_DPAD_CENTER) || !supported(setting)) return null;
        openingHud = targetsHud(this);
        target = openingHud ? null : parked();
        if (openingHud ? !hudReady() : target == null) return null;
        heldKey = key;
        heldDevice = event.getDeviceId();
        heldDown = event.getDownTime();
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
            if (service != null) service.clearGestures();
            refresh();
        });
    }

    static synchronized boolean learning() { return learning != null; }
    private static synchronized boolean testingButton() { return testing; }

    /**
     * POST /v1/remote_keys/learn: waits for the next remote key that is not reserved and answers
     * {ok, key_code, key_name, device, device_name}. Runs on a request thread.
     */
    static Map<String, Object> learn(Context context, long timeoutMs) {
        CompletableFuture<Map<String, Object>> pending = beginCapture(false);
        Context app = context.getApplicationContext();
        try {
            MAIN.post(() -> {
                if (!pending.isDone()) Toast.makeText(app, "Press the remote button you want to add.", Toast.LENGTH_LONG).show();
            });
            return pending.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException late) {
            throw new Api.Failure(408, "no key");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new Api.Failure(408, "no key");
        } catch (ExecutionException unbound) {
            throw new Api.Failure(409, "shortcut off");
        } finally {
            pending.cancel(false);
        }
    }

    /** Both Add and Test own exactly one capture until completion or cancellation. */
    static CompletableFuture<Map<String, Object>> beginCapture(boolean test) {
        CompletableFuture<Map<String, Object>> pending = new CompletableFuture<>();
        synchronized (MonitorShortcut.class) {
            if (connected == null) throw new Api.Failure(409, "shortcut off");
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
            if (event.getAction() == KeyEvent.ACTION_UP) {
                learnedKey = 0;
                refresh();
            }
            return true;
        }
        if (learnedKey != 0 && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            // A new press means the learned key's up never came (remote gone): stop holding filtering on for it.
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
        return true;
    }

    /** A descriptor the mapping list accepts (1-64 printable ASCII), else null for any remote. */
    private static String descriptor(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 64) return null;
        for (int i = 0; i < raw.length(); i++) if (raw.charAt(i) < 0x21 || raw.charAt(i) > 0x7e) return null;
        return raw;
    }

    /** A device name for display: control characters dropped, at most 64 characters, null when blank. */
    private static String shown(String raw) {
        if (raw == null) return null;
        String name = raw.replaceAll("\\p{Cntrl}", " ").trim();
        if (name.length() > 64) name = name.substring(0, 64).trim();
        return name.isEmpty() ? null : name;
    }

    /** One learned key's gesture machine; rebuilt when the key's shape changes. */
    private static final class Live {
        final String shape;
        final RemoteKeys.KeyGesture gesture;
        final int key;
        RemoteKeys.Mapping mapping;
        Runnable tick;

        Live(String shape, RemoteKeys.Mapping mapping) {
            this.shape = shape;
            this.mapping = mapping;
            this.key = mapping.keyCode;
            gesture = new RemoteKeys.KeyGesture(!mapping.hold.equals("none"), !mapping.dbl.equals("none"),
                    ViewConfiguration.getLongPressTimeout(), ViewConfiguration.getDoubleTapTimeout());
        }
    }

    private boolean learnedMapping(KeyEvent event, int key) {
        List<RemoteKeys.Mapping> active = activeKeys();
        boolean mapped = false, bound = false;
        for (RemoteKeys.Mapping m : active) {
            if (m.keyCode != key) continue;
            mapped = true;
            if (m.device != null) bound = true;
        }
        if (!mapped) return false;
        String device = null;
        if (bound) {
            InputDevice input = event.getDevice();
            device = input == null ? null : input.getDescriptor();
        }
        RemoteKeys.Mapping m = RemoteKeys.match(active, key, device);
        if (m == null) return false;
        Live live = live(m);
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            fire(live, live.gesture.down(event.getEventTime()));
        } else if (event.getAction() == KeyEvent.ACTION_UP) {
            fire(live, live.gesture.up(event.getEventTime()));
        }
        schedule(live);
        return !passes(m);
    }

    private Live live(RemoteKeys.Mapping m) {
        String shape = m.keyCode + "|" + m.device + "|" + m.hold.equals("none") + "|" + m.dbl.equals("none");
        Live live = gestures.get(m.id);
        if (live == null || !live.shape.equals(shape)) {
            if (live != null) main.removeCallbacksAndMessages(live);
            Live fresh = new Live(shape, m);
            fresh.tick = () -> {
                fire(fresh, fresh.gesture.timer(SystemClock.uptimeMillis()));
                schedule(fresh);
            };
            gestures.put(m.id, fresh);
            live = fresh;
        }
        live.mapping = m;
        return live;
    }

    private void schedule(Live live) {
        main.removeCallbacksAndMessages(live);
        long at = live.gesture.nextTimer();
        if (at >= 0) main.postAtTime(live.tick, live, at);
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

    private void fire(Live live, String type) {
        if (type == null) return;
        RemoteKeys.Mapping m = live.mapping;
        String action = m.actionFor(type);
        switch (action) {
            case "none":
                // A consumed Back or OK still does its normal job on a short press.
                if (type.equals("single_press") && !passes(m)) {
                    int global = replayAction(live.key);
                    if (global != 0) {
                        replayKey = live.key;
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
            CardSpec parked = parked();
            if (parked != null) service.focusParkedMonitor(parked);
            return;
        }
        if (service.canOpenHud()) {
            try { service.openHud(); }
            catch (Api.Failure noLongerAvailable) { /* nothing to open */ }
        }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent unused) {}
    private void resetGesture() {
        main.removeCallbacks(focus);
        heldKey = 0;
        target = null;
        refresh();
    }
    @Override public void onInterrupt() { learnedKey = 0; resetGesture(); clearGestures(); stopVolumeRepeat(); }
}
