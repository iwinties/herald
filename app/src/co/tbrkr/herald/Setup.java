package co.tbrkr.herald;

/** Setup decisions shared by the TV controls and the startup paths. */
final class Setup {
    static final String OVERLAY_COMMAND = "adb shell appops set co.tbrkr.herald SYSTEM_ALERT_WINDOW allow";
    static final String BATTERY_COMMAND = "adb shell dumpsys deviceidle whitelist +co.tbrkr.herald";

    enum Target { PACKAGE_OVERLAY, OVERLAY, APP_DETAILS, BATTERY, ADB }

    /** Fire TV: the amazon.hardware.fire_tv feature, or an Amazon device whose model starts with AFT. */
    static boolean isFireTv(boolean hasFireTvFeature, String manufacturer, String model) {
        return hasFireTvFeature || ("Amazon".equalsIgnoreCase(manufacturer) && model != null && model.startsWith("AFT"));
    }

    static Target overlayTarget(boolean withPackage, boolean plain, boolean details) {
        return overlayTarget(false, withPackage, plain, details);
    }

    static Target overlayTarget(boolean fireTv, boolean withPackage, boolean plain, boolean details) {
        if (withPackage) return Target.PACKAGE_OVERLAY;
        if (plain) return Target.OVERLAY;
        if (fireTv) return Target.ADB;
        return details ? Target.APP_DETAILS : Target.ADB;
    }

    static Target batteryTarget(boolean resolves) { return batteryTarget(false, resolves); }

    static Target batteryTarget(boolean fireTv, boolean resolves) { return !fireTv && resolves ? Target.BATTERY : Target.ADB; }
    static String trackingStatus(java.util.Map<String, Object> tv, boolean playback) {
        if (!Boolean.TRUE.equals(tv.get(playback ? "notification_listener_supported" : "usage_stats_supported")))
            return null;
        if (playback && Boolean.TRUE.equals(tv.get("notification_listener_connected"))) return "Connected";
        Object allowed = tv.get(playback ? "notification_listener_allowed" : "usage_stats_allowed");
        if (Boolean.TRUE.equals(allowed)) return playback ? "Allowed · waiting" : "Allowed";
        return Boolean.FALSE.equals(allowed) ? "Off" : "Check access";
    }

    static boolean resolveReceiving(Boolean stored, boolean hasDeviceId, boolean hasAuth, boolean hasSettings) {
        return stored != null ? stored : hasDeviceId || hasAuth || hasSettings;
    }

    /** Returns true only when both strings are strict X.Y.Z semver and latest > installed numerically. */
    static boolean isNewerVersion(String installed, String latest) {
        int[] cur = parseSemver(installed);
        int[] nxt = parseSemver(latest);
        if (cur == null || nxt == null) return false;
        for (int i = 0; i < 3; i++) {
            if (nxt[i] != cur[i]) return nxt[i] > cur[i];
        }
        return false;
    }

    private static int[] parseSemver(String raw) {
        if (raw == null || !raw.matches("\\d{1,4}\\.\\d{1,4}\\.\\d{1,4}")) return null;
        String[] parts = raw.split("\\.");
        return new int[]{
                Integer.parseInt(parts[0]),
                Integer.parseInt(parts[1]),
                Integer.parseInt(parts[2]),
        };
    }

    static boolean afterStart(boolean before, boolean refused) { return !refused || before; }

    static boolean available(String section, boolean receiving) {
        return receiving || "Setup".equals(section) || "Herald Pro".equals(section) || "About".equals(section);
    }

    static String receivingStatus(boolean on, boolean starting, boolean error) {
        if (starting) return "Starting…";
        if (error) return "Could not start";
        return on ? "On" : "Off";
    }

    /** Status row text for the latest unexpected stop, or null without a complete record. */
    static String lastStop(Object value, java.time.ZoneId zone) {
        if (!(value instanceof java.util.Map)) return null;
        java.util.Map<?, ?> m = (java.util.Map<?, ?>) value;
        Object reason = m.get("reason"), at = m.get("at"), restart = m.get("restart");
        if (!(reason instanceof String) || !(at instanceof Number) || !(restart instanceof String)) return null;
        String time = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
                .format(java.time.Instant.ofEpochSecond(((Number) at).longValue()).atZone(zone));
        return reason + " · " + time + " · restarted by " + restart;
    }

    static final int PORT_SEARCH = 20;

    static String portInUse(int port) { return "Port " + port + " in use"; }

    /** First port after {@code port}, within PORT_SEARCH and 65535, that is not {@code avoid} and is free; 0 if none. */
    static int nextPort(int port, int avoid, java.util.function.IntPredicate free) {
        for (int p = port + 1; p <= Math.min(65535, port + PORT_SEARCH); p++)
            if (p != avoid && free.test(p)) return p;
        return 0;
    }
}
