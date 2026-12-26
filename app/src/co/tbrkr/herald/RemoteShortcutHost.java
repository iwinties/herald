package co.tbrkr.herald;

import android.content.Context;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * One entry point for the remote shortcut, learned keys and Home/Back, whichever app provides
 * them: "builtin" (Herald's own MonitorShortcut) or "addon" (the Herald Remote Keys app,
 * co.tbrkr.herald.remote, over RemoteBridgeHost). Only one is in charge at a time, so a key never
 * fires twice: in the Remote shortcut edition always the built-in one, on Google Play the add-on
 * until someone turned the built-in one on (KeyPolicy.builtinInCharge). Owns the shortcut
 * preferences, which work with either provider.
 * PLAN-20261215-remote-keys-addon T03, PLAN-20261226-play-remote-keys-rollout T10.
 */
final class RemoteShortcutHost {
    static final String[] MODES = MonitorShortcut.MODES;
    private static final String PREFS = "monitor_shortcut";
    /** The manifest cannot change while this process runs, so these two are read once. */
    private static volatile Boolean builtin, play;

    private RemoteShortcutHost() {}

    static boolean builtinDeclared(Context c) {
        Boolean known = builtin;
        if (known == null) builtin = known = HeraldService.isShortcutDeclared(c);
        return known;
    }

    static boolean playBuild(Context c) {
        Boolean known = play;
        if (known == null) play = known = "play".equals(HeraldService.detectEdition(c));
        return known;
    }

    /** Herald's own service runs the buttons; the add-on, if there is one, stays idle. */
    static boolean builtinInCharge(Context c) {
        boolean declared = builtinDeclared(c), onPlay = declared && playBuild(c);
        boolean on = onPlay && MonitorShortcut.turnedOn(c);
        return KeyPolicy.builtinInCharge(declared, onPlay, on, onPlay && !on && KeyPolicy.addonKeeps(
                RemoteBridgeHost.isAddonInstalled(c), RemoteBridgeHost.addonTurnedOn(c), MonitorShortcut.used(c)));
    }

    /** "builtin", "addon", or null when this TV has neither. */
    static String provider(Context c) {
        if (builtinInCharge(c)) return "builtin";
        return RemoteBridgeHost.isAddonInstalled(c) ? "addon" : null;
    }

    static boolean supportedByBuildOrAddon(Context c) { return provider(c) != null; }

    /** The provider is connected: Accessibility is on and, for the add-on, the bridge is up. */
    static boolean available(Context c) {
        String p = provider(c);
        if ("builtin".equals(p)) return MonitorShortcut.available();
        return "addon".equals(p) && RemoteBridgeHost.available();
    }

    static boolean supported(Context c, int mode) {
        String p = provider(c);
        if ("builtin".equals(p)) return MonitorShortcut.supported(mode);
        if ("addon".equals(p)) return RemoteBridgeHost.supported(mode);
        return mode == 0;
    }

    static int mode(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("mode", 2);
    }

    static boolean paused(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("paused", false);
    }

    /** Main thread. Keep the mode, assignments and the navigation service intact. */
    static void setPaused(Context c, boolean paused) {
        if (paused(c) == paused) return;
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("paused", paused).apply();
        MonitorShortcut.refresh();
        RemoteBridgeHost.pauseChanged(c, paused);
        HeraldService service = HeraldService.instance();
        if (service != null) service.events().add("remote_shortcut.changed", Json.fields("paused", paused));
    }

    static void select(Context c, int mode) {
        if (mode < 0 || mode >= MODES.length || !supported(c, mode)) return;
        storeMode(c, mode);
        refresh(c);
    }

    /** Stores a mode without the provider check or refresh: ShortcutSwap has checked it, the caller refreshes. */
    static void storeMode(Context c, int mode) {
        if (mode < 0 || mode >= MODES.length) return;
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("mode", mode).apply();
    }

    static boolean targetsHud(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("hud", false);
    }

    static void targetHud(Context c, boolean enabled) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("hud", enabled).apply();
        refresh(c);
    }

    /** The remote_shortcut object in /v1/status, with its provider; null when this TV has none. */
    static Map<String, Object> status(Context c) {
        String p = provider(c);
        if (p == null) return null;
        Map<String, Object> state = "builtin".equals(p) ? MonitorShortcut.status(c) : RemoteBridgeHost.status(c);
        boolean paused = paused(c);
        state.put("paused", paused);
        if (paused) {
            state.put("active", 0);
            state.put("filter_reason", "paused");
        } else if (!Boolean.TRUE.equals(state.get("bound"))) {
            state.put("filter_reason", "disconnected");
        }
        return state;
    }

    /** Re-evaluates key filtering and sends the add-on its config when it changed. Any thread, no locks held. */
    static void refresh(Context c) {
        MonitorShortcut.refresh();
        RemoteBridgeHost.pushConfig(c, false);
    }

    /** The stored keys or Pro changed. */
    static void keysChanged(Context c) {
        MonitorShortcut.keysChanged();
        RemoteBridgeHost.pushConfig(c, false);
    }

    static boolean learning(Context c) {
        String p = provider(c);
        if ("builtin".equals(p)) return MonitorShortcut.learning();
        return "addon".equals(p) && RemoteBridgeHost.learning();
    }

    /** POST /v1/remote_keys/learn: {ok, key_code, key_name, device, device_name}, 408 no key, 409 shortcut off or learning. */
    static Map<String, Object> learn(Context c, long timeoutMs) {
        if (paused(c)) throw new Api.Failure(409, RemoteKeys.PAUSED);
        String p = provider(c);
        if ("builtin".equals(p)) return MonitorShortcut.learn(c, timeoutMs);
        if ("addon".equals(p)) return RemoteBridgeHost.learn(c, timeoutMs);
        throw new Api.Failure(409, "shortcut off");
    }

    /** One capture for Settings' Add key or Test a button; 409 when off or already waiting. */
    static CompletableFuture<Map<String, Object>> beginCapture(Context c, boolean test) {
        String p = provider(c);
        if ("builtin".equals(p)) return MonitorShortcut.beginCapture(test);
        if ("addon".equals(p)) return RemoteBridgeHost.beginCapture(c, test, 20000);
        throw new Api.Failure(409, "shortcut off");
    }

    /** Home or Back (AccessibilityService.GLOBAL_ACTION_*). Request threads only. */
    static RemoteBridgeHost.NavOutcome performNavigation(Context c, int globalAction) {
        String p = provider(c);
        if ("builtin".equals(p)) {
            if (!MonitorShortcut.available()) return RemoteBridgeHost.NavOutcome.DISCONNECTED;
            return MonitorShortcut.performNavigation(globalAction)
                    ? RemoteBridgeHost.NavOutcome.OK : RemoteBridgeHost.NavOutcome.REFUSED;
        }
        if ("addon".equals(p)) return RemoteBridgeHost.performNavigation(globalAction);
        return RemoteBridgeHost.NavOutcome.DISCONNECTED;
    }
}
