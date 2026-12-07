package co.tbrkr.herald;

import java.util.concurrent.atomic.AtomicLong;

/** One main-looper playback attempt. Invalidate its token before releasing the decoder. */
final class MediaState {
    interface Output {
        void releasePlayer();
        void show(boolean playing, String caption);
        /** failure is a PlaybackFailure reason key, or null when unknown or playing. */
        void receipt(String state, boolean afterFirstFrame, String failure);
    }

    private static final AtomicLong generations = new AtomicLong();
    final long generation = generations.incrementAndGet();
    private final Backend backend;
    private final Output output;
    private final boolean muted;
    private final String audioFocus;
    private boolean live = true, rendered, audible;

    MediaState(CardSpec spec, Backend backend, Output output) {
        this.backend = backend;
        this.output = output;
        muted = muted(spec);
        Object f = spec.style.fields.get("audio_focus");
        audioFocus = f instanceof String ? (String) f : "none";
    }

    /** True for a software decoder, by flag or by name, since some Android 10 OMX builds misreport the flag. */
    static boolean softwareDecoder(String name, boolean softwareOnly) {
        if (softwareOnly) return true;
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.startsWith("c2.google.")
                || n.contains(".sw.") || n.contains(".software.");
    }

    static boolean muted(CardSpec spec) {
        return (boolean) spec.video.getOrDefault("muted", !"on".equals(spec.style.fields.get("video_sound")));
    }

    boolean owns(long token) { return live && token == generation; }

    void firstFrame(long token) {
        if (!owns(token) || rendered) return;
        rendered = true;
        output.show(true, "");
        output.receipt("playing", false, null);
    }

    void audioAdvancing(long token) {
        if (owns(token) && !muted && !audible) {
            audible = true;
            backend.ownVideoAudio(token, true, audioFocus);
        }
    }

    void timeout(long token) {
        if (!rendered) failed(token, PlaybackFailure.NO_PICTURE);
    }

    void failed(long token) {
        failed(token, PlaybackFailure.UNKNOWN);
    }

    void failed(long token, PlaybackFailure why) {
        if (!owns(token)) return;
        release();
        output.show(false, why.caption(rendered));
        output.receipt("failed", rendered, why.reason);
    }

    void release() {
        if (!live) return;
        live = false;
        if (audible) backend.ownVideoAudio(generation, false, "none");
        output.releasePlayer();
    }
}
