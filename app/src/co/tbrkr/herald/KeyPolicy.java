package co.tbrkr.herald;

/**
 * Android KeyEvent values, kept platform-independent for the JVM policy tests. Public so the
 * Herald Remote Keys add-on (co.tbrkr.herald.remote) shares one policy (PLAN-20261215-remote-keys-addon T01).
 */
public final class KeyPolicy {
    private KeyPolicy() {}


    static final int UP = 19, DOWN = 20, LEFT = 21, RIGHT = 22;
    /** Prefer controls on the same row/column, then the closest center in the requested direction. */
    static double focusDistance(int dx, int dy, boolean aligned, int key) {
        int forward = key == 21 ? -dx : key == 22 ? dx : key == 19 ? -dy : dy;
        if (forward <= 0) return Double.POSITIVE_INFINITY;
        return (aligned ? 0 : 1e12) + (double)dx * dx + (double)dy * dy;
    }

    /** Remote-shortcut availability by MonitorShortcut.MODES index (Off, Mute, Hold Back, Hold OK).
     *  {@code listed} asks Android 11+'s system-action list whether a mode's short-press replay is offered. */
    public static boolean shortcutSupported(int mode, int sdk, java.util.function.IntPredicate listed) {
        switch (mode) {
            case 0: case 1: return true;                    // Off; Mute replays nothing
            case 2: return sdk < 30 || listed.test(mode);   // GLOBAL_ACTION_BACK dates from API 16; only API 30+ can list it
            case 3: return sdk >= 33 && listed.test(mode);  // GLOBAL_ACTION_DPAD_CENTER is API 33
            default: return false;
        }
    }

    /**
     * Finds the release of a held Back that Android passed on. Android waits 500 ms for an Accessibility service to answer
     * about a key and then lets the key through. Opening the HUD can block the main thread longer than that. The release
     * then goes to the HUD, before or after the service itself has seen it, and would close it. One Back per hold.
     */
    static final class PassedOnBack {
        private long until;

        /** A new press of Back. While the service keeps it, the only Back a window can get is its release. */
        void down(boolean consumed, long now) { until = consumed ? now + RemoteKeys.PRESS_TIMEOUT_MS : 0; }

        /**
         * The service has seen the release. An answer after 400 ms may be too late (the wait starts after eventTime),
         * and the input dispatcher keeps a key for up to 5 s until a window has the remote.
         */
        void up(long downTime, long eventTime, long now, long holdMs) {
            until = until != 0 && eventTime - downTime >= holdMs && now - eventTime >= 400 ? now + 5000 : 0;
        }

        /** Whether the Back that a window got at {@code now} is that release. */
        boolean take(long now) {
            boolean passedOn = now < until;
            until = 0;
            return passedOn;
        }
    }

    /** Status name for a MonitorShortcut.MODES index; unknown indexes read as off (PLAN-20261209-reliability-pack T01). */
    public static String shortcutModeKey(int mode) {
        switch (mode) {
            case 1: return "mute";
            case 2: return "hold_back";
            case 3: return "hold_ok";
            default: return "off";
        }
    }

    /** True when Settings.Secure ENABLED_ACCESSIBILITY_SERVICES lists this package's MonitorShortcut. */
    public static boolean shortcutListed(String enabledServices, String packageName) {
        return shortcutListed(enabledServices, packageName, "MonitorShortcut");
    }

    /**
     * True when Settings.Secure ENABLED_ACCESSIBILITY_SERVICES lists {@code packageName}'s service
     * {@code serviceSimpleName}, in the full ({@code pkg/pkg.Name}) or short ({@code pkg/.Name}) form.
     */
    public static boolean shortcutListed(String enabledServices, String packageName, String serviceSimpleName) {
        if (enabledServices == null || packageName == null || serviceSimpleName == null || serviceSimpleName.isEmpty())
            return false;
        String full = packageName + "/" + packageName + "." + serviceSimpleName, brief = packageName + "/." + serviceSimpleName;
        for (String entry : enabledServices.split(":"))
            if (entry.equals(full) || entry.equals(brief)) return true;
        return false;
    }

    /**
     * Whether Herald's own MonitorShortcut runs the remote buttons rather than the Herald Remote Keys add-on, so one
     * press never runs twice. Declared outside Google Play it always does. A Play build declares it for everyone, so
     * there it waits until the person turned it on, or until no add-on is left to keep the job
     * (PLAN-20261226-play-remote-keys-rollout T10).
     */
    public static boolean builtinInCharge(boolean declared, boolean play, boolean builtinOn, boolean addonKeeps) {
        return declared && (!play || builtinOn || !addonKeeps);
    }

    /**
     * The add-on keeps the job while it is on. One that Android turned off, for example after an update, keeps it too
     * until the built-in service has run once, so Home Assistant still offers to turn the add-on on again.
     */
    public static boolean addonKeeps(boolean installed, boolean on, boolean builtinUsed) {
        return installed && (on || !builtinUsed);
    }

    /** On Google Play the built-in service does nothing before the person agreed to Herald's disclosure. */
    public static boolean builtinDormant(boolean play, boolean consent) {
        return play && !consent;
    }

    /**
     * Volume steps a held key owes by now while key filtering swallows Android's repeats
     * (PLAN-20261209-remote-key-triggers T09): none before the repeat timeout or once a real repeat arrived.
     */
    public static long volumeRepeat(long downAt, long now, long timeoutMs, long delayMs, boolean sawRepeat) {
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
