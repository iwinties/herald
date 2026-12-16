package co.tbrkr.herald;

/**
 * The fixed actions ShortcutActivity answers: open or toggle Quick Controls, or focus the parked
 * camera monitor. No extras, URLs or other actions are read. Pure Java: no Android classes.
 * PLAN-20261215-remote-keys-addon T01.
 */
final class ShortcutIntents {
    static final String ACTION_OPEN_HUD = "co.tbrkr.herald.action.OPEN_HUD";
    static final String ACTION_TOGGLE_HUD = "co.tbrkr.herald.action.TOGGLE_HUD";
    static final String ACTION_FOCUS_MONITOR = "co.tbrkr.herald.action.FOCUS_MONITOR";

    enum Action { OPEN_HUD, TOGGLE_HUD, FOCUS_MONITOR }

    private ShortcutIntents() {}

    /** The allowlisted action for an intent action string; null for null, blank or anything else. */
    static Action resolve(String action) {
        if (action == null || action.trim().isEmpty()) return null;
        switch (action) {
            case ACTION_OPEN_HUD: return Action.OPEN_HUD;
            case ACTION_TOGGLE_HUD: return Action.TOGGLE_HUD;
            case ACTION_FOCUS_MONITOR: return Action.FOCUS_MONITOR;
            default: return null;
        }
    }
}
