package co.tbrkr.herald;

import java.util.concurrent.atomic.AtomicLong;

/** One main-looper playback attempt. Invalidate its token before releasing the decoder. */
final class MediaState {
    interface Output {
        void releasePlayer();
        void show(boolean playing, String caption);
        /** failure is a PlaybackFailure reason key, or null when unknown or playing; fallback is the
         *  primary source's failure once the backup view took over, else null. */
        void receipt(String state, boolean afterFirstFrame, String failure, String fallback);
        /** True when this output can show a backup view (pop-up cards; camera walls cannot). */
        default boolean canFallBack() { return false; }
        /** Captures the attempt's terminal outcome before releasePlayer() tears down the active player. */
        default void diagOutcome(String outcome, String failure, String fallback) {}
        /** Show the backup MJPEG view in place of the failed source, reporting to the same MediaState. */
        default void startFallback(String url) {}
    }

    private static final AtomicLong generations = new AtomicLong();
    final long generation = generations.incrementAndGet();
    private final Backend backend;
    private final Output output;
    private final boolean muted;
    private final String audioFocus;
    private boolean live = true, rendered, audible;
    /** video.fallback.mjpeg, and the primary's failure reason once the backup took over (T05). */
    private final String fallbackUrl;
    private String fellBack;

    MediaState(CardSpec spec, Backend backend, Output output) {
        this.backend = backend;
        this.output = output;
        muted = muted(spec);
        Object f = spec.style.fields.get("audio_focus");
        audioFocus = f instanceof String ? (String) f : "none";
        Object backup = spec.video.get("fallback");
        fallbackUrl = backup instanceof java.util.Map ? (String) ((java.util.Map<?, ?>) backup).get("mjpeg") : null;
    }

    /** True for a software decoder, by flag or by name, since some Android 10 OMX builds misreport the flag. */
    static boolean softwareDecoder(String name, boolean softwareOnly) {
        if (softwareOnly) return true;
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.startsWith("c2.google.")
                || n.contains(".sw.") || n.contains(".software.");
    }

    /** Standard AOSP software decoder names to try when broken TV media_codecs.xml omits them from MediaCodecList. */
    static java.util.List<String> fallbackSoftwareCodecNames(String mime) {
        if (mime == null) return java.util.Collections.emptyList();
        switch (mime.toLowerCase(java.util.Locale.ROOT)) {
            case "video/avc": return java.util.Arrays.asList("OMX.google.h264.decoder", "c2.android.avc.decoder");
            case "video/hevc": return java.util.Arrays.asList("OMX.google.hevc.decoder", "c2.android.hevc.decoder");
            case "video/x-vnd.on2.vp9": return java.util.Arrays.asList("OMX.google.vp9.decoder", "c2.android.vp9.decoder");
            case "video/x-vnd.on2.vp8": return java.util.Arrays.asList("OMX.google.vp8.decoder", "c2.android.vp8.decoder");
            case "video/mp4v-es": return java.util.Arrays.asList("OMX.google.mpeg4.decoder", "c2.android.mpeg4.decoder");
            case "video/mpeg2": return java.util.Arrays.asList("OMX.google.mpeg2.decoder", "c2.android.mpeg2.decoder");
            default: return java.util.Collections.emptyList();
        }
    }

    /** True when an ExoPlayer error is an AudioTrack/AudioSink or AudioRenderer failure (retry muted instead of failing). */
    static boolean isAudioError(int errorCode, String rendererName) {
        if (errorCode >= 5001 && errorCode <= 5004) return true;
        return rendererName != null && rendererName.toLowerCase(java.util.Locale.ROOT).contains("audio");
    }

    /** True when an ExoPlayer error indicates a video decoder failure suitable for automatic software-decoder retry. */
    static boolean isVideoDecoderError(int errorCode, String causeClassName) {
        if (errorCode >= 4001 && errorCode <= 4006) return true;
        if (errorCode == 7000 || errorCode == 7001) return true;
        if ((errorCode == 1000 || errorCode == 1003) && causeClassName != null) {
            String c = causeClassName.toLowerCase(java.util.Locale.ROOT);
            return c.contains("mediacodec") || c.contains("decoder");
        }
        return false;
    }

    /** ExoPlayer buffer durations [minMs, maxMs, startMs, rebufferMs], honoring optional per-stream buffer_ms (100..10000). */
    static int[] bufferDurations(Integer bufferMs) {
        if (bufferMs == null) return new int[]{500, 2000, 250, 500};
        int start = Math.max(100, Math.min(10_000, bufferMs));
        int rebuffer = Math.min(20_000, start * 2);
        int min = Math.max(rebuffer, 500);
        int max = Math.max(min * 2, 2_000);
        return new int[]{min, max, start, rebuffer};
    }

    /** Effective decoder policy ("auto", "hardware", or "software") from per-video override or TV setting. */
    static String resolveDecoder(java.util.Map<String, Object> video, String tvDefault) {
        Object requested = video == null ? null : video.get("decoder");
        if ("auto".equals(requested) || "hardware".equals(requested) || "software".equals(requested))
            return (String) requested;
        if ("hardware".equals(tvDefault) || "software".equals(tvDefault)) return tvDefault;
        return "auto";
    }

    static boolean muted(CardSpec spec) {
        return spec.forceMute || (boolean) spec.video.getOrDefault("muted", !"on".equals(spec.style.fields.get("video_sound")));
    }

    boolean owns(long token) { return live && token == generation; }

    void firstFrame(long token) {
        if (!owns(token) || rendered) return;
        rendered = true;
        output.show(true, fellBack != null ? "Backup view" : "");
        output.receipt("playing", false, null, fellBack);
    }

    void audioAdvancing(long token) {
        if (owns(token) && !muted && !audible) {
            audible = true;
            backend.ownVideoAudio(token, true, audioFocus);
        }
    }

    /** Releases any held audio ownership when retrying an unmuted stream silently after an audio failure. */
    void releaseAudio(long token) {
        if (owns(token) && audible) {
            audible = false;
            backend.ownVideoAudio(generation, false, "none");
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
        if (!rendered && fallbackUrl != null && fellBack == null && output.canFallBack()) {
            // Before any frame, switch once to the backup view instead of failing.
            fellBack = why.reason == null ? "unknown" : why.reason;
            if (audible) {
                audible = false;
                backend.ownVideoAudio(generation, false, "none");
            }
            output.diagOutcome("fallback", fellBack, null);
            output.releasePlayer();
            output.startFallback(fallbackUrl);
            return;
        }
        output.diagOutcome(rendered ? "failed_after_frame" : "failed_before_frame", why.reason, fellBack);
        release(false);
        output.show(false, why.caption(rendered));
        output.receipt("failed", rendered, why.reason, fellBack);
    }

    /** The primary source's failure reason after a switch to the backup view, else null. */
    String fallback() { return fellBack; }

    void release() {
        release(true);
    }

    private void release(boolean emitDiag) {
        if (!live) return;
        live = false;
        if (audible) backend.ownVideoAudio(generation, false, "none");
        if (emitDiag) output.diagOutcome(rendered ? "ended" : "cancelled", null, fellBack);
        output.releasePlayer();
    }
}
