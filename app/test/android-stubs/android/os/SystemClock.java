package android.os;

/** A virtual clock the tests move by hand; elapsedRealtime runs ahead of uptime, as after deep sleep. */
public final class SystemClock {
    private static final long SLEPT_MS = 5_000_000L;
    private static volatile long uptime = 1_000L;

    private SystemClock() {}

    public static long uptimeMillis() { return uptime; }

    public static long elapsedRealtime() { return uptime + SLEPT_MS; }

    /** Test hook: sets uptime (and with it elapsedRealtime) without running anything. */
    public static void setUptimeForTest(long now) { uptime = now; }
}
