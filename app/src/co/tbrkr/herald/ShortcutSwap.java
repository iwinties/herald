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

    /** Builds a PUT /v1/remote_keys body bound to the revision the caller read. */
    static java.util.Map<String, Object> putBody(int expectedRevision, java.util.List<Object> keys) {
        return Json.fields("revision", expectedRevision, "keys", keys);
    }

    /** One reading of the stored keys: the list and its revision. */
    interface Seen {
        int revision();

        java.util.List<RemoteKeys.Mapping> keys();
    }

    /**
     * What a remote-key dialog showed when it opened. Every body it sends is built from that reading, so keys
     * changed meanwhile refuse the save instead of being overwritten.
     */
    static final class Edit {
        final int revision;
        final java.util.List<RemoteKeys.Mapping> keys;

        Edit(java.util.function.Supplier<? extends Seen> live) {
            Seen seen = live.get();
            revision = seen.revision();
            keys = seen.keys();
        }

        java.util.Map<String, Object> add(java.util.Map<String, Object> key) {
            java.util.List<Object> next = RemoteKeys.toJson(keys);
            next.add(key);
            return putBody(revision, next);
        }

        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> change(String id, java.util.function.Consumer<java.util.Map<String, Object>> change) {
            java.util.List<Object> next = RemoteKeys.toJson(keys);
            for (Object item : next) {
                java.util.Map<String, Object> key = (java.util.Map<String, Object>) item;
                if (id.equals(key.get("id"))) change.accept(key);
            }
            return putBody(revision, next);
        }

        java.util.Map<String, Object> remove(String id) {
            java.util.List<Object> next = RemoteKeys.toJson(keys);
            next.removeIf(item -> id.equals(((java.util.Map<?, ?>) item).get("id")));
            return putBody(revision, next);
        }
    }

    /** Parsed PUT /v1/remote_keys request with its expected revision and validated mapping list. */
    static final class PutRequest {
        final double revision; // Any whole number: one no stored revision can reach is a conflict too.
        final java.util.List<RemoteKeys.Mapping> keys;

        PutRequest(double revision, java.util.List<RemoteKeys.Mapping> keys) {
            this.revision = revision;
            this.keys = keys;
        }
    }

    static PutRequest parsePut(java.util.Map<String, Object> body) {
        for (String key : body.keySet())
            if (!key.equals("revision") && !key.equals("keys")) throw new RemoteKeys.Invalid(key);
        Object rawRevision = body.get("revision");
        if (!(rawRevision instanceof Number)) throw new RemoteKeys.Invalid("revision");
        double asked = ((Number) rawRevision).doubleValue();
        if (asked != Math.floor(asked)) throw new RemoteKeys.Invalid("revision");
        if (!body.containsKey("keys")) throw new RemoteKeys.Invalid("keys");
        return new PutRequest(asked, RemoteKeys.parse(body.get("keys")));
    }

    /**
     * Caller holds the key lock: checks and saves a parsed PUT. Herald Free has one shortcut, so a saved hud or
     * monitor key also turns the classic mode off, in the same step: a mode chosen later must stay.
     * True when it did; the caller refreshes the provider outside the lock.
     */
    static boolean put(PutRequest req, int currentRevision, java.util.List<RemoteKeys.Mapping> currentKeys,
            Entitlements entitlements, Runnable save, java.util.function.IntConsumer storeMode) {
        checkPut(req, currentRevision, currentKeys, entitlements);
        boolean classicOff = !entitlements.isPro() && req.keys.stream().anyMatch(m -> m.has("hud") || m.has("monitor"));
        save.run();
        if (classicOff) storeMode.accept(0);
        return classicOff;
    }

    /** Checks optimistic concurrency and Pro entitlements for a parsed remote-key PUT. */
    static void checkPut(PutRequest req, int currentRevision,
            java.util.List<RemoteKeys.Mapping> currentKeys, Entitlements entitlements) {
        if (req.revision != currentRevision) throw new Api.Failure(409, REVISION_CHANGED);
        boolean pro = entitlements.isPro();
        // A list stored under Pro stays editable after a downgrade as long as it does not grow.
        if (RemoteKeys.needsPro(req.keys) && !pro
                && !(RemoteKeys.needsPro(currentKeys) && req.keys.size() <= currentKeys.size()))
            entitlements.requirePro("remote key triggers");
    }
}
