package co.tbrkr.herald;

/**
 * Herald Free has one remote shortcut: choosing a classic mode (Mute, Hold Back, Hold OK) while a
 * learned key is saved replaces the learned keys. Settings binds its confirmation to the revision
 * the user saw, and the replacement is one step: nothing is removed unless the shortcut provider can
 * still run the mode and the keys are still at that revision. Pure Java; HeraldService runs it
 * under its key lock. PLAN-20261215-remote-keys-addon (review finding 10).
 */
final class ShortcutSwap {
    /** The shortcut provider is off or no longer offers the mode. */
    static final String PROVIDER_OFF = "shortcut off";
    /** The learned keys changed after the user confirmed. */
    static final String REVISION_CHANGED = "revision changed";

    /** The learned-key store. */
    interface Keys {
        int revision();

        /** Saves an empty list at revision() + 1. */
        void clear();
    }

    /** The remote shortcut provider (RemoteShortcutHost). */
    interface Shortcut {
        boolean available();

        boolean supported(int mode);

        /** Stores the mode as is; apply() has checked it. */
        void storeMode(int mode);
    }

    private ShortcutSwap() {}

    /** Null when mode replaced the learned keys; otherwise why nothing changed. */
    static String apply(Keys keys, Shortcut shortcut, int expectedRevision, int mode) {
        if (mode <= 0 || !shortcut.available() || !shortcut.supported(mode)) return PROVIDER_OFF;
        if (keys.revision() != expectedRevision) return REVISION_CHANGED;
        keys.clear();
        shortcut.storeMode(mode);
        return null;
    }
}
