package co.tbrkr.herald;

import android.content.Context;

/**
 * Test double of RemoteShortcutHost for the JVM bridge tests (tools/build.sh): the remote shortcut
 * settings RemoteBridgeHost reads. Never compiled into an APK. PLAN-20261215-remote-keys-addon.
 */
public final class RemoteShortcutHost {
    /** Herald's own MonitorShortcut runs the buttons instead of the add-on (KeyPolicy.builtinInCharge). */
    public static volatile boolean builtin;
    /** 0 Off, 1 Mute, 2 Hold Back, 3 Hold OK. */
    public static volatile int mode = 2;
    public static volatile boolean hud, paused;

    static boolean paused(Context c) { return paused; }

    private RemoteShortcutHost() {}

    static boolean builtinInCharge(Context c) { return builtin; }

    static int mode(Context c) { return mode; }

    static boolean targetsHud(Context c) { return hud; }

    public static void resetForTest() {
        builtin = false;
        mode = 2;
        hud = paused = false;
    }
}
