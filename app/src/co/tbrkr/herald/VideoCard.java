package co.tbrkr.herald;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import java.util.ArrayList;
import java.util.List;

final class VideoCard implements MediaState.Output {
    private final CameraPerf.Tile tile;
    private CameraPerf perf;
    private VideoCard.DecoderSample perfPoll;
    private final CardView view;
    private final CardBoard cards;
    private MediaState state;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Runnable timeout;
    /** A showing monitor's failed feed tries again (PLAN-20261201-monitor-buttons T09); pop-ups end. */
    private int failures;
    /** The last failed attempt's reason line (PlaybackFailure), shown under Reconnecting… while it retries. */
    private String failureDetail = "";
    private Runnable retry;
    private boolean closed;
    private ExoPlayer player;
    private Player.Listener listener;
    private AnalyticsListener audioListener;
    private final Runnable ready;
    private final java.util.function.BooleanSupplier shedStandbys;
    private boolean retried;
    private final Backend backend;
    private WebRtcPlayer web;
    private boolean software;
    private boolean framed;
    private Runnable stall;
    /** Rendered frames of the current attempt and the stall watch over them (PLAN-20261201-video-stall). */
    private final java.util.concurrent.atomic.AtomicLong frames = new java.util.concurrent.atomic.AtomicLong();
    private androidx.media3.exoplayer.video.VideoFrameMetadataListener frameCounter;
    private Runnable framePoll;
    static final long STALL_BEFORE_READY_MS = 10500, STALL_AFTER_READY_MS = 3000;
    /** Software decoders only, falling back to every decoder when none matches (PiPup #100). */
    private static final MediaCodecSelector SOFTWARE = (mime, secure, tunneling) -> {
        List<MediaCodecInfo> all = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling);
        List<MediaCodecInfo> soft = new ArrayList<>();
        for (MediaCodecInfo info : all) if (MediaState.softwareDecoder(info.name, info.softwareOnly)) soft.add(info);
        return soft.isEmpty() ? all : soft;
    };

    VideoCard(CardView view, CardBoard cards, Backend backend, Runnable ready,
            java.util.function.BooleanSupplier shedStandbys, CameraPerf.Tile tile) {
        this.tile = tile;
        this.ready = ready;
        this.shedStandbys = shedStandbys;
        this.view = view;
        this.cards = cards;
        this.backend = backend;
        attempt();
    }

    /** Fresh playback state for one attempt; the software retry reuses it. */
    private void attempt() {
        MediaState next = new MediaState(view.spec, backend, this);
        state = next;
        long generation = next.generation;
        timeout = () -> {
            if (perf != null && !perf.hasFirst()) perf.stage("timeout");
            next.timeout(generation);
        };
        software = false;
        retried = false;
    }

    static ExoPlayer create(android.content.Context context, CardSpec spec, boolean muted) {
        return create(context, spec, muted, false);
    }

    static ExoPlayer create(android.content.Context context, CardSpec spec, boolean muted, boolean software) {
        androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF);
        String url = (String) spec.video.get("url");
        Uri uri = Uri.parse(url).normalizeScheme();
        MediaSource.Factory factory;
        if (CameraTls.secure(url)) {
            // rtsps: Media3 opens rtsp://host:port over a TLS socket, with RTP inside it (PLAN-20261204-rtsps-direct).
            uri = Uri.parse(CameraTls.sessionUrl(url));
            factory = new RtspMediaSource.Factory().setForceUseRtpTcp(true)
                    .setSocketFactory(new CameraTls((String) spec.video.get("cert_sha256")));
        } else if ("rtsp".equals(uri.getScheme())) {
            factory = new RtspMediaSource.Factory().setForceUseRtpTcp((boolean) spec.video.get("tcp"));
        } else factory = new DefaultMediaSourceFactory(context);
        MediaSource source = factory.createMediaSource(MediaItem.fromUri(uri));
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(context).setEnableDecoderFallback(true);
        if (software) renderers.setMediaCodecSelector(SOFTWARE);
        ExoPlayer player = new ExoPlayer.Builder(context, renderers)
                .setLoadControl(new DefaultLoadControl.Builder().setBufferDurationsMs(500, 2000, 250, 500).build())
                .build();
        try {
            audio(player, muted);
            player.setMediaSource(source);
            return player;
        } catch (RuntimeException failure) {
            player.release();
            throw failure;
        }
    }
    private static void audio(ExoPlayer player, boolean muted) {
        player.setVolume(muted ? 0 : 1);
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, muted).build());
    }

    void start(ExoPlayer prepared) {
        CardSpec spec = view.spec;
        long generation = state.generation;
        framed = false;
        frames.set(0);
        perf = tile == null ? null : tile.start();
        if (CardSpec.web(spec)) { startWeb(generation); return; }
        try {
            player = prepared == null ? create(view.getContext(),spec,MediaState.muted(spec),software) : prepared;
            if (prepared != null) audio(player,MediaState.muted(spec));
            listener = new Player.Listener() {
                @Override public void onVideoSizeChanged(androidx.media3.common.VideoSize size) {
                    if (listener == this && state.owns(generation) && size.height > 0)
                        view.videoSize(size.width,size.height,size.pixelWidthHeightRatio);
                }
                @Override public void onRenderedFirstFrame() {
                    if (listener != this) return;
                    framed = true;
                    if (perf != null) perf.stage("first_release");
                    if (stall != null) main.removeCallbacks(stall);
                    if (state.owns(generation)) {
                        state.firstFrame(generation);
                        watchFrames(generation); // also after a software retry, which shows no new first frame
                    }
                }
                @Override public void onPlayerError(PlaybackException error) {
                    if (listener != this || !state.owns(generation)) return;
                    if (perf != null) perf.stage("failure");
                    int code = error.errorCode;
                    if (!retried && code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                            && shedStandbys.getAsBoolean()) {
                        retried = true;
                        releasePlayer();
                        start(null);
                    } else if (!software && (code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                            || code == PlaybackException.ERROR_CODE_DECODING_FAILED
                            || code == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
                            || code == PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED)) {
                        softwareRetry(generation, "error " + code);
                    } else state.failed(generation, PlaybackFailure.of(code, error, (String) spec.video.get("url")));
                }
                @Override public void onPlaybackStateChanged(int playbackState) {
                    if (listener != this || !state.owns(generation)) return;
                    if (playbackState == Player.STATE_READY && !framed && !software && stall != null) {
                        main.removeCallbacks(stall);
                        main.postDelayed(stall, STALL_AFTER_READY_MS);
                    }
                    if (playbackState == Player.STATE_ENDED) state.failed(generation);
                }
            };
            player.addListener(listener);
            frameCounter = (presentationTimeUs, releaseTimeNs, format, mediaFormat) -> frames.incrementAndGet();
            player.setVideoFrameMetadataListener(frameCounter);
            if (perf != null) perfPoll = VideoCard.sampleDecoder(player, frames, main, perf);
            audioListener = new AnalyticsListener() {
                @Override public void onAudioPositionAdvancing(EventTime time, long startMs) {
                    if (audioListener == this) state.audioAdvancing(generation);
                }
            };
            player.addAnalyticsListener(audioListener);
            androidx.media3.common.VideoSize size = player.getVideoSize();
            if (size.height > 0) view.videoSize(size.width,size.height,size.pixelWidthHeightRatio);
            player.setVideoTextureView(view.videoTexture);
            main.postDelayed(timeout, (int) spec.video.get("timeout") * 1000L);
            // The software attempt reuses this card's MediaState, whose timeout ends after the first
            // rendered frame, so it gets its own first-frame deadline (Astra review 2026-12-01).
            stall = software ? () -> { if (!framed) state.failed(generation, PlaybackFailure.NO_PICTURE); }
                    : () -> { if (!framed) softwareRetry(generation, "no frame"); };
            main.postDelayed(stall, software ? (int) spec.video.get("timeout") * 1000L : STALL_BEFORE_READY_MS);
            if (prepared == null) player.prepare();
            player.play();
        } catch (RuntimeException unavailable) { state.failed(generation); }
    }

    /** whep or HA-brokered webrtc in the WebView (PLAN-20261201-webrtc-via-ha). */
    private void startWeb(long generation) {
        CardSpec spec = view.spec;
        try {
            WebRtcPlayer page = new WebRtcPlayer(view.getContext(), spec, state, backend, new WebRtcPlayer.Surface() {
                @Override public void attach(android.webkit.WebView web) { view.addVideoView(web); }
                @Override public void size(int width, int height) { view.videoSize(width, height, 1f); }
                @Override public void frames(long count) {
                    VideoCard.this.frames.set(count);
                    watchFrames(state.generation);
                }
                @Override public void still(android.graphics.Bitmap frame) { view.rememberFrame(frame); }
            }, MediaState.muted(spec), perf);
            web = page;
            main.postDelayed(timeout, (int) spec.video.get("timeout") * 1000L);
            page.start();
        } catch (java.io.IOException | RuntimeException unavailable) { state.failed(generation); }
    }

    /** Media3 counters measure decoder output and frame releases, not display presentation. */
    static DecoderSample sampleDecoder(ExoPlayer player, java.util.concurrent.atomic.AtomicLong releases,
            Handler handler, CameraPerf perf) {
        return new DecoderSample(player, releases, handler, perf);
    }

    static final class DecoderSample implements Runnable, AnalyticsListener {
        final ExoPlayer player;
        final java.util.concurrent.atomic.AtomicLong releases;
        final Handler handler;
        final CameraPerf perf;
        Integer hardware;

        DecoderSample(ExoPlayer player, java.util.concurrent.atomic.AtomicLong releases, Handler handler, CameraPerf perf) {
            this.player = player;
            this.releases = releases;
            this.handler = handler;
            this.perf = perf;
            last = android.os.SystemClock.elapsedRealtime();
            count = releases.get();
            player.addAnalyticsListener(this);
            handler.postDelayed(this, 1000);
        }

        @Override public void onVideoDecoderInitialized(EventTime time, String name, long initializedMs, long durationMs) {
            hardware = null;
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                try {
                    for (android.media.MediaCodecInfo info : new android.media.MediaCodecList(
                            android.media.MediaCodecList.ALL_CODECS).getCodecInfos()) {
                        if (info.getName().equals(name)) {
                            hardware = info.isHardwareAccelerated() ? 1 : info.isSoftwareOnly() ? Integer.valueOf(0) : null;
                            break;
                        }
                    }
                } catch (RuntimeException unavailable) { /* Keep unknown on vendor query failure. */ }
            } else if (MediaState.softwareDecoder(name, false)) hardware = 0;
        }

        void close() {
            handler.removeCallbacks(this);
            player.removeAnalyticsListener(this);
        }

        androidx.media3.exoplayer.DecoderCounters previous;
        int rendered, dropped;
        long count, last;
        @Override public void run() {
            long now = android.os.SystemClock.elapsedRealtime(), current = releases.get();
            androidx.media3.exoplayer.DecoderCounters counters = player.getVideoDecoderCounters();
            androidx.media3.common.Format format = player.getVideoFormat();
            if (counters != null) counters.ensureUpdated();
            boolean same = counters != null && counters == previous
                    && counters.renderedOutputBufferCount >= rendered && counters.droppedBufferCount >= dropped;
            Integer out = same ? counters.renderedOutputBufferCount - rendered : null;
            Integer drops = same ? counters.droppedBufferCount - dropped : null;
            String mime = format == null ? null : format.sampleMimeType;
            int codec = java.util.Arrays.asList("video/avc", "video/x-vnd.on2.vp8", "video/x-vnd.on2.vp9",
                    "video/av01", "video/hevc").indexOf(mime) + 1;
            perf.sample(Json.fields("dt", now - last, "origin", 3, "released", current - count,
                    "output", out, "dropped", drops, "width", format == null || format.width < 0 ? null : format.width,
                    "height", format == null || format.height < 0 ? null : format.height,
                    "fps", format == null || format.frameRate < 0 ? null : Math.round(format.frameRate),
                    "codec", codec == 0 ? null : codec, "hw", hardware, "packets", null, "decoded", null,
                    "shown", null, "reset", same ? 0 : 1));
            previous = counters;
            if (counters != null) {
                rendered = counters.renderedOutputBufferCount;
                dropped = counters.droppedBufferCount;
            }
            last = now; count = current;
            handler.postDelayed(this, 1000);
        }
    }

    ExoPlayer park() {
        if (web != null) {
            close();
            return null;
        }
        ExoPlayer saved = player;
        if (saved != null) {
            saved.removeListener(listener);
            saved.removeAnalyticsListener(audioListener);
            if (frameCounter != null) saved.clearVideoFrameMetadataListener(frameCounter);
            frameCounter = null;
            audio(saved,true);
            saved.clearVideoTextureView(view.videoTexture);
            player = null;
        }
        close();
        return saved;
    }

    void close() {
        closed = true;
        if (retry != null) main.removeCallbacks(retry);
        retry = null;
        state.release();
    }

    /** The next attempt for a showing monitor's failed feed: an HA restart or a camera hiccup heals. */
    private void scheduleRetry() {
        if (closed || retry != null || !cards.showingMonitor(view.spec)) return;
        if (tile != null) tile.retry();
        long delay = StallWatch.retryMs(failures++);
        Log.i("Herald", "video " + view.spec.id + " retry in " + delay / 1000 + " s");
        view.stalled(true, failureDetail);
        retry = () -> {
            retry = null;
            if (closed || !cards.showingMonitor(view.spec)) return;
            attempt();
            start(null);
        };
        main.postDelayed(retry, delay);
    }

    private void softwareRetry(long generation, String reason) {
        if (software || !state.owns(generation)) return;
        software = true;
        Log.i("Herald", "video " + view.spec.id + " software decoder retry (" + reason + ")");
        releasePlayer();
        start(null);
    }

    @Override public void releasePlayer() {
        if (perf != null) perf.close();
        if (perfPoll != null) perfPoll.close();
        perfPoll = null;
        main.removeCallbacks(timeout);
        if (web != null) {
            WebRtcPlayer page = web;
            web = null;
            page.release();
        }
        if (stall != null) main.removeCallbacks(stall);
        if (framePoll != null) main.removeCallbacks(framePoll);
        framePoll = null;
        if (player != null) {
            if (listener != null) player.removeListener(listener);
            if (audioListener != null) player.removeAnalyticsListener(audioListener);
            if (frameCounter != null) player.clearVideoFrameMetadataListener(frameCounter);
            listener = null;
            audioListener = null;
            frameCounter = null;
            player.release();
            player = null;
        }
    }

    @Override public void show(boolean playing, String caption) {
        failureDetail = playing ? "" : PlaybackFailure.detailOf(caption);
        Object url = view.spec.video.get("url");
        boolean liveStream = playing && (player != null && player.isCurrentMediaItemLive() || CardSpec.web(view.spec)
                || url instanceof String && ("rtsp".equalsIgnoreCase(Uri.parse((String) url).getScheme())
                        || CameraTls.secure((String) url)));
        view.showVideo(playing, liveStream, caption);
        if (playing) {
            failures = 0;
            ready.run();
            // WebRTC pages start the watch with their first frame report; a page without a counter has none.
            if (!CardSpec.web(view.spec)) watchFrames(state.generation);
        }
    }

    /** After the first frame: Reconnecting… after 4 s without a new frame, Live view ended after 30 s. */
    private void watchFrames(long generation) {
        if (framePoll != null || !state.owns(generation)) return;
        StallWatch watch = new StallWatch(StallWatch.SHOW_MS, StallWatch.END_MS);
        // A new attempt (software retry) clears a notice the previous one left, and counts from now.
        view.stalled(false);
        watch.sample(android.os.SystemClock.elapsedRealtime(), frames.get());
        framePoll = new Runnable() {
            private int ticks;
            private long kept = -1;
            @Override public void run() {
                if (framePoll != this || !state.owns(generation)) return;
                long count = frames.get();
                int change = watch.sample(android.os.SystemClock.elapsedRealtime(), count);
                // Texture feeds: keep a healthy frame every few seconds (page players send their own).
                if (++ticks % StallWatch.STILL_EVERY == 0 && count > kept && watch.state() == StallWatch.LIVE
                        && !CardSpec.web(view.spec)) {
                    kept = count;
                    view.rememberFrame(view.captureFrame());
                }
                if (change == StallWatch.STALLED && perf != null) perf.stage("stall");
                if (change == StallWatch.STALLED) {
                    view.stalled(true);
                    Log.i("Herald", "video " + view.spec.id + " stalled");
                } else if (change == StallWatch.LIVE) {
                    view.stalled(false);
                } else if (change == StallWatch.ENDED) {
                    if (perf != null) perf.stage("stall_end");
                    Log.i("Herald", "video " + view.spec.id + " ended after a 30 s stall");
                    state.failed(generation);
                    return;
                }
                main.postDelayed(this, 1000);
            }
        };
        main.postDelayed(framePoll, 1000);
    }

    @Override public void receipt(String status, boolean afterFirstFrame, String failure) {
        boolean first = failures == 0 && retry == null;
        if ("failed".equals(status)) scheduleRetry();
        // Retries report only a recovery, not every failed attempt.
        if (!first && !"playing".equals(status)) return;
        long ms = cards.videoMedia(view.spec, status, afterFirstFrame, failure);
        if (ms >= 0) Log.i("Herald", "video " + view.spec.id + " " + (afterFirstFrame ? "ended" : status) + " " + ms);
    }
}
