package co.tbrkr.herald;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;

/** Local opt-in shortcut. No accessibility events or window content are requested. */
public final class MonitorShortcut extends AccessibilityService {
    static final String[] MODES = {"Off", "Mute", "Hold Back", "Hold OK"};
    private static MonitorShortcut connected;
    private final Handler main = new Handler(Looper.getMainLooper());
    private int heldKey = KeyEvent.KEYCODE_UNKNOWN, heldDevice, shortAction, replayKey;
    private long heldDown, replayUntil;
    private Boolean listening;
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

    static boolean supported(int mode) {
        if (mode == 0) return true;
        if (connected == null) return false;
        if (mode == 1) return true;
        if (Build.VERSION.SDK_INT < 30 || mode == 3 && Build.VERSION.SDK_INT < 33) return false;
        int action = mode == 2 ? GLOBAL_ACTION_BACK : GLOBAL_ACTION_DPAD_CENTER;
        return connected.getSystemActions().stream().anyMatch(item -> item.getId() == action);
    }

    static void select(Context context, int mode) {
        if (mode < 0 || mode >= MODES.length || !supported(mode)) return;
        context.getSharedPreferences("monitor_shortcut", MODE_PRIVATE).edit().putInt("mode",mode).apply();
        refresh();
    }

    static void refresh() {
        MonitorShortcut service = connected;
        if (service == null) return;
        int setting = mode(service);
        boolean listen = service.heldKey != 0 || setting != 0 && supported(setting)
                && (targetsHud(service) ? hudReady() : parked() != null);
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
        if (connected == this) connected = null;
        return super.onUnbind(intent);
    }

    @Override protected boolean onKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        if (key != KeyEvent.KEYCODE_VOLUME_MUTE && key != KeyEvent.KEYCODE_BACK
                && key != KeyEvent.KEYCODE_DPAD_CENTER) return false;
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
        if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0 || heldKey != 0) return false;
        int setting = mode(this);
        if (!(setting == 1 && key == KeyEvent.KEYCODE_VOLUME_MUTE
                || setting == 2 && key == KeyEvent.KEYCODE_BACK
                || setting == 3 && key == KeyEvent.KEYCODE_DPAD_CENTER) || !supported(setting)) return false;
        openingHud = targetsHud(this);
        target = openingHud ? null : parked();
        if (openingHud ? !hudReady() : target == null) return false;
        heldKey = key;
        heldDevice = event.getDeviceId();
        heldDown = event.getDownTime();
        shortAction = setting == 2 ? GLOBAL_ACTION_BACK : setting == 3 ? GLOBAL_ACTION_DPAD_CENTER : 0;
        tookFocus = false;
        if (setting == 1) focus.run();
        else main.postAtTime(focus, heldDown + ViewConfiguration.getLongPressTimeout());
        return true;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent unused) {}
    private void resetGesture() {
        main.removeCallbacks(focus);
        heldKey = 0;
        target = null;
        refresh();
    }
    @Override public void onInterrupt() { resetGesture(); }
}
