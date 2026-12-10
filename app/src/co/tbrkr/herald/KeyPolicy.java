package co.tbrkr.herald;

/** Android KeyEvent values, kept platform-independent for the JVM policy tests. */
final class KeyPolicy {
    static final int UP = 19, DOWN = 20, LEFT = 21, RIGHT = 22;
    /** Prefer controls on the same row/column, then the closest center in the requested direction. */
    static double focusDistance(int dx, int dy, boolean aligned, int key) {
        int forward = key == 21 ? -dx : key == 22 ? dx : key == 19 ? -dy : dy;
        if (forward <= 0) return Double.POSITIVE_INFINITY;
        return (aligned ? 0 : 1e12) + (double)dx * dx + (double)dy * dy;
    }

    /** Remote-shortcut availability by MonitorShortcut.MODES index (Off, Mute, Hold Back, Hold OK).
     *  {@code listed} asks Android 11+'s system-action list whether a mode's short-press replay is offered. */
    static boolean shortcutSupported(int mode, int sdk, java.util.function.IntPredicate listed) {
        switch (mode) {
            case 0: case 1: return true;                    // Off; Mute replays nothing
            case 2: return sdk < 30 || listed.test(mode);   // GLOBAL_ACTION_BACK dates from API 16; only API 30+ can list it
            case 3: return sdk >= 33 && listed.test(mode);  // GLOBAL_ACTION_DPAD_CENTER is API 33
            default: return false;
        }
    }

    /** Status name for a MonitorShortcut.MODES index; unknown indexes read as off (PLAN-20261209-reliability-pack T01). */
    static String shortcutModeKey(int mode) {
        switch (mode) {
            case 1: return "mute";
            case 2: return "hold_back";
            case 3: return "hold_ok";
            default: return "off";
        }
    }

    /** True when Settings.Secure ENABLED_ACCESSIBILITY_SERVICES lists this package's MonitorShortcut. */
    static boolean shortcutListed(String enabledServices, String packageName) {
        if (enabledServices == null || packageName == null) return false;
        String full = packageName + "/" + packageName + ".MonitorShortcut", brief = packageName + "/.MonitorShortcut";
        for (String entry : enabledServices.split(":"))
            if (entry.equals(full) || entry.equals(brief)) return true;
        return false;
    }

    /**
     * Volume steps a held key owes by now while key filtering swallows Android's repeats
     * (PLAN-20261209-remote-key-triggers T09): none before the repeat timeout or once a real repeat arrived.
     */
    static long volumeRepeat(long downAt, long now, long timeoutMs, long delayMs, boolean sawRepeat) {
        if (sawRepeat || now < downAt + timeoutMs) return 0;
        return 1 + (now - downAt - timeoutMs) / delayMs;
    }

    static boolean isCardKey(int keyCode) {
        switch (keyCode) {
            case 4:   // BACK
            case 19:  // DPAD_UP
            case 20:  // DPAD_DOWN
            case 21:  // DPAD_LEFT
            case 22:  // DPAD_RIGHT
            case 23:  // DPAD_CENTER
            case 66:  // ENTER
            case 160: // NUMPAD_ENTER
                return true;
            default:
                return false;
        }
    }
}
