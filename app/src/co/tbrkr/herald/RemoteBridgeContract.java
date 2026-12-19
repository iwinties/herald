package co.tbrkr.herald;

import java.nio.charset.StandardCharsets;

/**
 * Protocol v1 between Herald (co.tbrkr.herald) and the Herald Remote Keys add-on
 * (co.tbrkr.herald.remote): a bound Messenger guarded by the signature permission
 * {@link #PERMISSION_BRIDGE}. Both apps compile this file; pure Java, no Android classes.
 * PLAN-20261215-remote-keys-addon T01.
 */
public final class RemoteBridgeContract {
    public static final int PROTOCOL_VERSION = 1;

    public static final String HERALD_PACKAGE = "co.tbrkr.herald";
    public static final String ADDON_PACKAGE = "co.tbrkr.herald.remote";
    public static final String ADDON_SERVICE_CLASS = "co.tbrkr.herald.remote.RemoteKeysService";
    public static final String ADDON_SETUP_ACTIVITY = "co.tbrkr.herald.remote.SetupActivity";
    public static final String BRIDGE_SERVICE_CLASS = "co.tbrkr.herald.RemoteBridgeService";
    public static final String PERMISSION_BRIDGE = "co.tbrkr.herald.permission.REMOTE_BRIDGE";
    public static final String ACTION_BRIDGE_WAKE = "co.tbrkr.herald.action.BRIDGE_WAKE";

    /** The keys_json limit, counted in UTF-8 bytes. */
    public static final int MAX_KEYS_JSON_BYTES = 16384;
    public static final long NAV_TIMEOUT_MS = 2000L;
    /** How long the add-on waits for took_focus before it replays a short Back/OK itself. */
    public static final long CLASSIC_ACK_TIMEOUT_MS = 300L;
    /** AccessibilityService.GLOBAL_ACTION_BACK and GLOBAL_ACTION_HOME; the only remote navigation allowed. */
    public static final int GLOBAL_ACTION_BACK = 1;
    public static final int GLOBAL_ACTION_HOME = 2;

    public static final String REASON_NONE = "none";
    public static final String REASON_STOPPED = "stopped";
    public static final String REASON_BUILTIN_ACTIVE = "builtin_active";
    public static final String REASON_CONSENT_REQUIRED = "consent_required";

    // Add-on to Herald.
    public static final int MSG_HELLO = 1;
    public static final int MSG_STATE = 2;
    public static final int MSG_TRIGGER_CLASSIC = 3;
    public static final int MSG_TRIGGER_KEY = 4;
    public static final int MSG_LEARN_RESULT = 5;
    public static final int MSG_NAV_RESULT = 6;
    public static final int MSG_BYE = 7;
    /** A capture Herald started ended without a key (the add-on went inactive or had no active config). */
    public static final int MSG_LEARN_REFUSED = 8;

    // Herald to add-on.
    public static final int MSG_CONFIG = 101;
    public static final int MSG_LEARN_START = 102;
    public static final int MSG_LEARN_CANCEL = 103;
    public static final int MSG_NAVIGATE = 104;
    public static final int MSG_TRIGGER_CLASSIC_RESULT = 105;

    public static final String KEY_PROTOCOL = "protocol_version";
    public static final String KEY_SESSION_ID = "session_id";
    public static final String KEY_CONFIG_GEN = "config_gen";
    public static final String KEY_SUPPORTED_MODES = "supported_modes";
    public static final String KEY_FILTERING = "filtering";
    /** Optional v1 extensions. A paused host also sends an empty key list and mode Off. */
    public static final String KEY_PAUSED = "paused";
    public static final String KEY_FILTER_REASON = "filter_reason";
    public static final String KEY_ACTIVE = "active";
    public static final String KEY_INACTIVE_REASON = "inactive_reason";
    public static final String KEY_MODE = "mode";
    public static final String KEY_TARGET_HUD = "target_hud";
    public static final String KEY_HUD_READY = "hud_ready";
    public static final String KEY_PARKED_MONITOR_KEY = "parked_monitor_key";
    public static final String KEY_KEYS_JSON = "keys_json";
    public static final String KEY_GESTURE_ID = "gesture_id";
    public static final String KEY_TOOK_FOCUS = "took_focus";
    public static final String KEY_CAPTURE_ID = "capture_id";
    public static final String KEY_TESTING = "testing";
    public static final String KEY_TIMEOUT_MS = "timeout_ms";
    public static final String KEY_KEY_CODE = "key_code";
    public static final String KEY_KEY_NAME = "key_name";
    public static final String KEY_DEVICE = "device";
    public static final String KEY_DEVICE_NAME = "device_name";
    public static final String KEY_NAV_ID = "nav_id";
    public static final String KEY_GLOBAL_ACTION = "global_action";
    public static final String KEY_OK = "ok";
    public static final String KEY_ID = "id";
    public static final String KEY_NAME = "name";
    public static final String KEY_GESTURE = "gesture";
    public static final String KEY_ACTION = "action";
    /** The learned-key list revision a config's keys_json came from; learned key triggers echo it with config_gen. */
    public static final String KEY_KEYS_REVISION = "keys_revision";
    /**
     * A SystemClock.elapsedRealtime() instant, the same clock in both apps: Herald takes no focus for a
     * classic request after it, and the add-on runs no Home/Back for a navigation request after it.
     */
    public static final String KEY_DEADLINE = "deadline_elapsed_ms";

    /** Shortcut modes by MonitorShortcut.MODES index: Off, Mute, Hold Back, Hold OK. */
    private static final int MODE_COUNT = 4;

    private RemoteBridgeContract() {}

    /** Only Back and Home may be asked of the add-on over the bridge. */
    public static boolean isAllowedGlobalAction(int action) {
        return action == GLOBAL_ACTION_BACK || action == GLOBAL_ACTION_HOME;
    }

    /** A RemoteKeys.KeyGesture output. */
    public static boolean isValidTriggerGesture(String gesture) {
        return "single_press".equals(gesture) || "multi_press".equals(gesture)
                || "long_press_start".equals(gesture) || "long_press_end".equals(gesture);
    }

    /** An action a learned key can run; "none" never travels as a trigger. */
    public static boolean isValidTriggerAction(String action) {
        return "hud".equals(action) || "monitor".equals(action) || "event".equals(action);
    }

    public static boolean isValidInactiveReason(String reason) {
        return REASON_NONE.equals(reason) || REASON_STOPPED.equals(reason)
                || REASON_BUILTIN_ACTIVE.equals(reason) || REASON_CONSENT_REQUIRED.equals(reason);
    }

    /** A key list RemoteKeys.parse accepts, at most MAX_KEYS_JSON_BYTES UTF-8 bytes long. */
    public static boolean isValidKeysJson(String raw) {
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > MAX_KEYS_JSON_BYTES) return false;
        try {
            RemoteKeys.parse(Json.parseValue(raw));
            return true;
        } catch (RuntimeException invalid) { // IllegalArgumentException from Json, RemoteKeys.Invalid
            return false;
        }
    }

    /** The supported_modes bit for a mode index; 0 for an unknown mode. */
    public static int modeBit(int mode) {
        return mode >= 0 && mode < MODE_COUNT ? 1 << mode : 0;
    }

    public static boolean modeSupported(int mask, int mode) {
        int bit = modeBit(mode);
        return bit != 0 && (mask & bit) != 0;
    }
}
