package co.tbrkr.herald;

/**
 * Notices live video that stops delivering frames after its first one (PLAN-20261201-video-stall). Pure.
 * Fed once a second with the rendered-frame count: no change for SHOW_MS reports a stall, a change
 * clears it, and no change for END_MS ends the playback for good.
 */
final class StallWatch {
    static final int LIVE = 0, STALLED = 1, ENDED = 2;
    /** WebRTC/WHEP allows a longer gap before showing Reconnecting… so 4–6 s GOP keyframe waits don't flash. */
    static final long SHOW_MS = 4000, WEB_SHOW_MS = 7000, END_MS = 30000;
    /** Seconds between rendered-frame checks that keep a copy of a healthy frame for a later stall. */
    static final int STILL_EVERY = 5;

    /** Wait before a monitor's next attempt after this many failed ones: 5 s, 15 s, 30 s, then every minute. */
    static long retryMs(int failures) {
        return failures <= 0 ? 5000 : failures == 1 ? 15000 : failures == 2 ? 30000 : 60000;
    }

    private final long showMs, endMs;
    private long frames = -1, changedAt;
    private int state = LIVE;

    StallWatch(long showMs, long endMs) {
        this.showMs = showMs;
        this.endMs = endMs;
    }

    int state() { return state; }

    /** Returns the new state when this sample changes it, else -1. ENDED is final. */
    int sample(long nowMs, long frameCount) {
        if (state == ENDED) return -1;
        if (frames < 0 || frameCount != frames) {
            frames = frameCount;
            changedAt = nowMs;
            if (state == STALLED) {
                state = LIVE;
                return LIVE;
            }
            return -1;
        }
        long quiet = nowMs - changedAt;
        if (quiet >= endMs) {
            state = ENDED;
            return ENDED;
        }
        if (quiet >= showMs && state == LIVE) {
            state = STALLED;
            return STALLED;
        }
        return -1;
    }
}
