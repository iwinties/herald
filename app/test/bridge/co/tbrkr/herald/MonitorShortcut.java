package co.tbrkr.herald;

/**
 * Test double of MonitorShortcut for the JVM bridge tests (tools/build.sh): its two static
 * clean-ups, which tools/build.sh checks are copied verbatim from app/src. Never compiled into an
 * APK. PLAN-20261215-remote-keys-addon.
 */
final class MonitorShortcut {
    private MonitorShortcut() {}

    static String descriptor(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 64) return null;
        for (int i = 0; i < raw.length(); i++) if (raw.charAt(i) < 0x21 || raw.charAt(i) > 0x7e) return null;
        return raw;
    }

    /** A device name for display: control characters dropped, at most 64 characters, null when blank. */
    static String shown(String raw) {
        if (raw == null) return null;
        String name = raw.replaceAll("\\p{Cntrl}", " ").trim();
        if (name.length() > 64) name = name.substring(0, 64).trim();
        return name.isEmpty() ? null : name;
    }
}
