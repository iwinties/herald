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
