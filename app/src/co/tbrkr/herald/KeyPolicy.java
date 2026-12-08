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
