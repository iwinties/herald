package co.tbrkr.herald;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.TextureView;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class VideoCard implements MediaState.Output {
    private final CameraPerf.Tile tile;
    private CameraPerf perf;
    private VideoCard.DecoderSample perfPoll;
    private int lastDiagSeq;
    private String primaryTransport;
    private boolean softwareRetryPending;
    private boolean mutedRetryPending;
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
    private boolean mutedFallback;
    private final Backend backend;
    private WebRtcPlayer web;
    private MjpegPlayer mjpeg;
    private java.net.HttpURLConnection[] probe;
    private boolean software;
    private boolean framed;
    private boolean fromWarm;
    private boolean warmReady;
    private Runnable stall;
    /** The player whose RtspSetup reports count, and whether a probe paused timeout and stall
     *  (PLAN-20261209-rtsp-slow-keyframes); main thread only. */
    private Object setupAttempt;
    private boolean setupPaused;
    /** Rendered frames of the current attempt and the stall watch over them (PLAN-20261201-video-stall). */
    private final java.util.concurrent.atomic.AtomicLong frames = new java.util.concurrent.atomic.AtomicLong();
    private androidx.media3.exoplayer.video.VideoFrameMetadataListener frameCounter;
    private Runnable framePoll;
    static final long STALL_BEFORE_READY_MS = 10500, STALL_AFTER_READY_MS = 3000;
    private static final int COMPACT_MAX_WIDTH = 1280, COMPACT_MAX_HEIGHT = 720, COMPACT_MAX_BITRATE = 4_000_000;

    private static List<MediaCodecInfo> selectSoftware(String mime, List<MediaCodecInfo> all,
            boolean secure, boolean tunneling) {
        List<MediaCodecInfo> soft = new ArrayList<>();
        for (MediaCodecInfo info : all) {
            if (MediaState.softwareDecoder(info.name, info.softwareOnly)) soft.add(info);
        }
        if (!soft.isEmpty() || secure || tunneling) return soft;
        // Synthesize standard AOSP software codecs when a TV's media_codecs.xml omits them (PiPup #97/#100).
        for (String name : MediaState.fallbackSoftwareCodecNames(mime)) {
            soft.add(MediaCodecInfo.newInstance(name, mime, mime, null, false, true, false, false, false));
        }
        return soft;
    }

    /** Software video decoders only, falling back to all when none matches (PiPup #100). */
    private static final MediaCodecSelector SOFTWARE_ONLY = (mime, secure, tunneling) -> {
        List<MediaCodecInfo> all = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling);
        if (!MimeTypes.isVideo(mime)) return all;
        if (secure || tunneling) return Collections.emptyList();
        List<MediaCodecInfo> soft = selectSoftware(mime, all, false, false);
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
        software = "software".equals(MediaState.resolveDecoder(view.spec.video, backend.videoDecoder()));
        retried = false;
        mutedFallback = false;
        softwareRetryPending = false;
        mutedRetryPending = false;
    }

    static ExoPlayer create(android.content.Context context, CardSpec spec, boolean muted) {
        return create(context, spec, muted, false, true);
    }

    static ExoPlayer create(android.content.Context context, CardSpec spec, boolean muted, boolean software) {
        return create(context, spec, muted, software, true);
    }

    static ExoPlayer create(android.content.Context context, CardSpec spec, boolean muted,
            boolean softwareOnly, boolean compactCap) {
        return create(context, spec, muted, softwareOnly, compactCap, null);
    }

    /** Any failed play, including a timeout or a stall with no error, reads the setup from the stream again next time. */
    private void forgetSetup() {
        Object url = view.spec.video == null ? null : view.spec.video.get("url");
        RtspSetup.forget(url instanceof String ? rtspSessionUrl((String) url) : null);
    }

    /** The session URL an RtspSetup for this video url is built with (its cache and forget() key), or null
     *  when the url is not rtsp or rtsps. */
    static String rtspSessionUrl(String url) {
        if (url == null) return null;
        if (CameraTls.secure(url)) return CameraTls.sessionUrl(url);
        return "rtsp".equals(Uri.parse(url).normalizeScheme().getScheme()) ? url : null;
    }

    /** setup: a card's RtspSetup listener, which also gets the longer card probe window; null for walls and preload. */
    private static RtspSetup rtspSetup(javax.net.SocketFactory base, String sessionUrl, RtspSetup.Listener setup) {
        java.util.function.Consumer<String> log = m -> android.util.Log.i("Herald", m);
        return setup == null ? new RtspSetup(base, sessionUrl, log)
                : new RtspSetup(base, sessionUrl, log, RtspSetup.CARD_PROBE_MS, setup);
    }

    static ExoPlayer create(android.content.Context context, CardSpec spec, boolean muted,
            boolean softwareOnly, boolean compactCap, RtspSetup.Listener setup) {
        androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF);
        String url = (String) spec.video.get("url");
        Uri uri = Uri.parse(url).normalizeScheme();
        MediaSource.Factory factory;
        if (CameraTls.secure(url)) {
            // rtsps: Media3 opens rtsp://host:port over a TLS socket, with RTP inside it (PLAN-20261204-rtsps-direct).
            uri = Uri.parse(CameraTls.sessionUrl(url));
            // RtspSetup fills in a missing H.264/H.265 setup and drops audio Media3 would refuse (PLAN-20261209 T04).
            factory = new RtspMediaSource.Factory().setForceUseRtpTcp(true)
                    .setSocketFactory(rtspSetup(new CameraTls((String) spec.video.get("cert_sha256")),
                            rtspSessionUrl(url), setup));
        } else if ("rtsp".equals(uri.getScheme())) {
            factory = new RtspMediaSource.Factory().setForceUseRtpTcp((boolean) spec.video.get("tcp"))
                    .setSocketFactory(rtspSetup(javax.net.SocketFactory.getDefault(), rtspSessionUrl(url), setup));
        } else factory = new DefaultMediaSourceFactory(context);
        MediaSource source = factory.createMediaSource(MediaItem.fromUri(uri));
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(context).setEnableDecoderFallback(true);
        if (softwareOnly) renderers.setMediaCodecSelector(SOFTWARE_ONLY);
        DefaultTrackSelector trackSelector = new DefaultTrackSelector(context);
        DefaultTrackSelector.Parameters.Builder tb = trackSelector.buildUponParameters()
                .setExceedVideoConstraintsIfNecessary(true);
        if (compactCap) {
            tb.setMaxVideoSize(COMPACT_MAX_WIDTH, COMPACT_MAX_HEIGHT).setMaxVideoBitrate(COMPACT_MAX_BITRATE);
        }
        trackSelector.setParameters(tb);
        Object rawBuf = spec.video.get("buffer_ms");
        int[] buf = MediaState.bufferDurations(rawBuf instanceof Integer ? (Integer) rawBuf : null);
        ExoPlayer player = new ExoPlayer.Builder(context, renderers)
                .setTrackSelector(trackSelector)
                .setLoadControl(new DefaultLoadControl.Builder()
                        .setBufferDurationsMs(buf[0], buf[1], buf[2], buf[3])
                        .setPrioritizeTimeOverSizeThresholds(true)
                        .build())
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

    /** Orderly teardown stops and detaches the TextureView before release; fast teardown skips surface detach for hung codecs. */
    static void releaseExoPlayer(ExoPlayer p, TextureView tv, boolean fastTeardown) {
        if (p == null) return;
        try { p.stop(); } catch (RuntimeException ignored) {}
        if (!fastTeardown && tv != null) {
            try { p.clearVideoTextureView(tv); } catch (RuntimeException ignored) {}
        }
        try { p.release(); } catch (RuntimeException ignored) {}
    }

    private void updateTrackCap(boolean expanded) {
        ExoPlayer p = player;
        if (p == null) return;
        androidx.media3.common.TrackSelectionParameters.Builder b = p.getTrackSelectionParameters().buildUpon();
        if (expanded) b.setMaxVideoSize(Integer.MAX_VALUE, Integer.MAX_VALUE).setMaxVideoBitrate(Integer.MAX_VALUE);
        else b.setMaxVideoSize(COMPACT_MAX_WIDTH, COMPACT_MAX_HEIGHT).setMaxVideoBitrate(COMPACT_MAX_BITRATE);
        p.setTrackSelectionParameters(b.build());
    }
    static void mutePlayer(ExoPlayer player) {
        if (player != null) audio(player, true);
    }

    private static void audio(ExoPlayer player, boolean muted) {
        player.setVolume(muted ? 0 : 1);
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, muted).build());
    }

    void startWarm(WarmPool.Take<ExoPlayer> taken) {
        fromWarm = taken != null && taken.player != null;
        warmReady = fromWarm && taken.wasReady;
        start(taken == null ? null : taken.player);
    }

    void start(ExoPlayer prepared) {
        if (prepared == null) {
            fromWarm = false;
            warmReady = false;
        } else if (!fromWarm) {
            fromWarm = true;
            warmReady = prepared.getPlaybackState() == Player.STATE_READY;
        }
        CardSpec spec = view.spec;
        long generation = state.generation;
        framed = false;
        frames.set(0);
        perf = tile == null ? null : tile.start();
        lastDiagSeq = perf == null ? 0 : perf.diagSeq();
        primaryTransport = MediaDiagnostics.transportForVideo(spec.video);
        if (perf != null && perf.attempt() != null) {
            perf.attempt().transport(primaryTransport);
            if (softwareRetryPending) perf.attempt().softwareRetry(true);
            if (mutedRetryPending) perf.attempt().mutedRetry(true);
        }
        if (CardSpec.web(spec)) { startWeb(generation); return; }
        if (CardSpec.imageStream(spec)) { startMjpeg(generation, null, null, null, null); return; }
        String url = (String) spec.video.get("url");
        if (prepared == null && !MjpegParser.surelyVideoUrl(url)) {
            probeHttp(generation, url);
            return;
        }
        startExo(generation, prepared);
    }

    private void probeHttp(long generation, String url) {
        main.postDelayed(timeout, (int) view.spec.video.get("timeout") * 1000L);
        java.net.HttpURLConnection[][] ref = new java.net.HttpURLConnection[1][];
        java.net.HttpURLConnection[] handle = MjpegPlayer.probeAsync(url, (kind, conn, ct) -> {
            // releasePlayer() clears probe, so a cancelled probe (released, retried, or replaced by the
            // backup view under the same generation) must not start a second player.
            if (probe != ref[0] || !state.owns(generation)) {
                if (conn != null) MjpegPlayer.cancelProbe(new java.net.HttpURLConnection[]{conn});
                return;
            }
            probe = null;
            main.removeCallbacks(timeout);
            if (kind == MjpegParser.Kind.MJPEG || kind == MjpegParser.Kind.IMAGE) {
                startMjpeg(generation, conn, ct, kind, null);
            } else {
                startExo(generation, null);
            }
        });
        ref[0] = handle;
        probe = handle;
    }

    @Override public boolean canFallBack() { return true; }

    /** The backup MJPEG view after the primary failed before its first frame (T05). */
    @Override public void startFallback(String url) {
        if (closed || !state.owns(state.generation)) return;
        forgetSetup();
        framed = false;
        frames.set(0);
        perf = tile == null ? null : tile.start("fallback", "mjpeg");
        lastDiagSeq = perf == null ? 0 : perf.diagSeq();
        if (perf != null && perf.attempt() != null) {
            perf.attempt().fallbackFrom(primaryTransport);
        }
        startMjpeg(state.generation, null, null, null, url);
    }

    /** targetOverride: the backup view's URL, or null to play the card's own source. */
    private void startMjpeg(long generation, java.net.HttpURLConnection existing, String existingCt,
            MjpegParser.Kind probedKind, String targetOverride) {
        CardSpec spec = view.spec;
        final CameraPerf curPerf = perf;
        try {
            boolean snapshotOnly = targetOverride == null
                    && (spec.video.containsKey("snapshot") || probedKind == MjpegParser.Kind.IMAGE);
            if (curPerf != null && curPerf.attempt() != null) {
                if (targetOverride != null) {
                    curPerf.attempt().transport("fallback");
                    curPerf.attempt().engine("mjpeg");
                    curPerf.attempt().codec("mjpeg");
                } else {
                    curPerf.attempt().transport(snapshotOnly ? "snapshot" : "mjpeg");
                    curPerf.attempt().engine(snapshotOnly ? "snapshot" : "mjpeg");
                    curPerf.attempt().codec(snapshotOnly ? "jpeg" : "mjpeg");
                }
                curPerf.attempt().surfacePath("ImageView");
            }
            String targetUrl = targetOverride != null ? targetOverride
                    : spec.video.containsKey("mjpeg") ? (String) spec.video.get("mjpeg")
                    : spec.video.containsKey("snapshot") ? (String) spec.video.get("snapshot")
                    : (String) spec.video.get("url");
            MjpegPlayer page = new MjpegPlayer(view.getContext(), spec.id, targetUrl,
                    targetOverride == null ? RequestHeaders.of(spec.video) : Collections.emptyMap(),
                    snapshotOnly, 1280, 40, state,
                    new MjpegPlayer.Surface() {
                        @Override public void attach(android.widget.ImageView img) { view.addImageVideoView(img); }
                        @Override public void size(int width, int height) {
                            view.videoSize(width, height, 1f);
                            if (curPerf != null && curPerf.attempt() != null) curPerf.attempt().size(width, height);
                        }
                        @Override public void frames(long count) {
                            if (curPerf != null) {
                                if (!curPerf.hasFirst()) curPerf.stage("first_release");
                                if (curPerf.attempt() != null) curPerf.attempt().frames(count);
                            }
                            VideoCard.this.frames.set(count);
                            watchFrames(state.generation);
                        }
                        @Override public void still(android.graphics.Bitmap frame) { view.rememberFrame(frame); }
                    });
            mjpeg = page;
            main.postDelayed(timeout, (int) spec.video.get("timeout") * 1000L);
            page.start(existing, existingCt);
        } catch (RuntimeException unavailable) {
            if (existing != null) MjpegPlayer.cancelProbe(new java.net.HttpURLConnection[]{existing});
            state.failed(generation);
        }
    }

    private void startExo(long generation, ExoPlayer prepared) {
        CardSpec spec = view.spec;
        final CameraPerf curPerf = perf;
        if (curPerf != null && curPerf.attempt() != null) {
            curPerf.attempt().engine("exoplayer");
            curPerf.attempt().surfacePath("TextureView");
            curPerf.attempt().transport(primaryTransport);
        }
        try {
            if (prepared != null && prepared.getPlaybackState() == Player.STATE_ENDED) {
                releaseExoPlayer(prepared, null, false);
                prepared = null;
                fromWarm = false;
                warmReady = false;
            }
            boolean effectiveMuted = MediaState.muted(spec) || mutedFallback;
            Object attempt = new Object();
            setupAttempt = prepared == null ? attempt : null;
            setupPaused = false;
            player = prepared == null
                    ? create(view.getContext(), spec, effectiveMuted, software, !view.isExpanded(),
                            setupListener(generation, attempt, curPerf))
                    : prepared;
            if (prepared != null) {
                audio(player, effectiveMuted);
                updateTrackCap(view.isExpanded());
            }
            view.onExpandedChanged = this::updateTrackCap;
            listener = new Player.Listener() {
                @Override public void onVideoSizeChanged(androidx.media3.common.VideoSize size) {
                    if (listener == this && state.owns(generation) && size.height > 0) {
                        view.videoSize(size.width,size.height,size.pixelWidthHeightRatio);
                        if (curPerf != null && curPerf.attempt() != null) curPerf.attempt().size(size.width, size.height);
                    }
                }
                @Override public void onRenderedFirstFrame() {
                    if (listener != this) return;
                    framed = true;
                    if (curPerf != null) curPerf.stage("first_release");
                    if (stall != null) main.removeCallbacks(stall);
                    if (state.owns(generation)) {
                        if (fromWarm) {
                            cards.videoWarmHit(view.spec, warmReady);
                            fromWarm = false;
                        }
                        state.firstFrame(generation);
                        watchFrames(generation); // also after a software retry, which shows no new first frame
                    }
                }
                @Override public void onPlayerError(PlaybackException error) {
                    if (listener != this || !state.owns(generation)) return;
                    if (curPerf != null) curPerf.stage("failure");
                    int code = error.errorCode;
                    String rendererName = error instanceof ExoPlaybackException
                            ? ((ExoPlaybackException) error).rendererName : null;
                    String causeName = error.getCause() == null ? null : error.getCause().getClass().getName();
                    boolean isAudio = MediaState.isAudioError(code, rendererName);
                    if (!effectiveMuted && !mutedFallback && isAudio) {
                        mutedRetry(generation, "error " + code);
                    } else if (!isAudio && !retried && code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                            && shedStandbys.getAsBoolean()) {
                        retried = true;
                        if (curPerf != null && curPerf.attempt() != null) curPerf.attempt().complete("fallback", "decode");
                        releasePlayer(false);
                        view.replaceVideoTexture();
                        start(null);
                    } else if (!isAudio && !software && MediaState.isVideoDecoderError(code, causeName)) {
                        softwareRetry(generation, "error " + code, false);
                    } else {
                        // A setup that no longer plays is read from the stream again next time.
                        RtspSetup.forget(rtspSessionUrl((String) spec.video.get("url")));
                        state.failed(generation, PlaybackFailure.of(code, error, (String) spec.video.get("url")));
                    }
                }
                @Override public void onPlaybackStateChanged(int playbackState) {
                    if (listener != this || !state.owns(generation)) return;
                    if (playbackState == Player.STATE_READY && curPerf != null && curPerf.attempt() != null) {
                        curPerf.attempt().stage("prepared");
                    }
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
            if (curPerf != null && curPerf.wantsSamples()) perfPoll = VideoCard.sampleDecoder(player, frames, main, curPerf);
            audioListener = new AnalyticsListener() {
                @Override public void onAudioPositionAdvancing(EventTime time, long startMs) {
                    if (audioListener == this) state.audioAdvancing(generation);
                }
            };
            player.addAnalyticsListener(audioListener);
            androidx.media3.common.VideoSize size = player.getVideoSize();
            if (size.height > 0) {
                view.videoSize(size.width,size.height,size.pixelWidthHeightRatio);
                if (curPerf != null && curPerf.attempt() != null) curPerf.attempt().size(size.width, size.height);
            }
            player.setVideoTextureView(view.videoTexture);
            main.postDelayed(timeout, (int) spec.video.get("timeout") * 1000L);
            // The software attempt reuses this card's MediaState, whose timeout ends after the first
            // rendered frame, so it gets its own first-frame deadline (Astra review 2026-12-01).
            stall = software ? () -> { if (!framed) state.failed(generation, PlaybackFailure.NO_PICTURE); }
                    : () -> { if (!framed) softwareRetry(generation, "no frame", true); };
            main.postDelayed(stall, software ? (int) spec.video.get("timeout") * 1000L : STALL_BEFORE_READY_MS);
            if (prepared == null) player.prepare();
            player.play();
        } catch (RuntimeException unavailable) { state.failed(generation); }
    }

    /** whep or HA-brokered webrtc in the WebView (PLAN-20261201-webrtc-via-ha). */
    private void startWeb(long generation) {
        CardSpec spec = view.spec;
        if (perf != null && perf.attempt() != null) {
            perf.attempt().engine("webview");
            perf.attempt().surfacePath("WebView");
            perf.attempt().transport(spec.video.containsKey("webrtc") ? "webrtc" : "whep");
        }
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
        private boolean closed;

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
            if (closed) return;
            hardware = DecoderPolicy.isHardware(name);
            if (hardware != null && perf.attempt() != null) perf.attempt().hwDecoder(hardware == 1);
        }

        void close() {
            if (closed) return;
            closed = true;
            handler.removeCallbacks(this);
            player.removeAnalyticsListener(this);
        }

        androidx.media3.exoplayer.DecoderCounters previous;
        int rendered, dropped;
        long count, last;
        @Override public void run() {
            if (closed || !perf.wantsSamples()) {
                close();
                return;
            }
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
            if (!closed && perf.wantsSamples()) handler.postDelayed(this, 1000);
            else close();
        }
    }

    ExoPlayer park() {
        if (closed || !framed || web != null || mjpeg != null || probe != null
                || player == null || player.getPlaybackState() == Player.STATE_ENDED) {
            close();
            return null;
        }
        if (perfPoll != null) {
            perfPoll.close();
            perfPoll = null;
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

    private void softwareRetry(long generation, String reason, boolean fastTeardown) {
        if (software || !state.owns(generation)) return;
        software = true;
        softwareRetryPending = true;
        Log.i("Herald", "video " + view.spec.id + " software decoder retry (" + reason + ")");
        if (perf != null && perf.attempt() != null) {
            perf.attempt().complete("fallback", "no frame".equals(reason) ? "no_picture" : "decode");
        }
        releasePlayer(fastTeardown);
        view.replaceVideoTexture();
        start(null);
    }

    private void mutedRetry(long generation, String reason) {
        if (mutedFallback || !state.owns(generation)) return;
        mutedFallback = true;
        mutedRetryPending = true;
        state.releaseAudio(generation);
        Log.i("Herald", "video " + view.spec.id + " audio playback failed (" + reason + "); retrying muted");
        if (perf != null && perf.attempt() != null) {
            perf.attempt().complete("fallback", "audio");
        }
        releasePlayer(false);
        view.replaceVideoTexture();
        start(null);
    }

    @Override public void diagOutcome(String outcome, String failure, String fallback) {
        CameraPerf cur = perf;
        if (cur == null || cur.attempt() == null) return;
        String resolved = outcome;
        String resolvedFailure = failure;
        if ("failed_before_frame".equals(outcome) && cur.hasStage("timeout")) {
            resolved = "timeout";
            if (resolvedFailure == null) resolvedFailure = "no_picture";
        } else if ("failed_after_frame".equals(outcome) && cur.hasStage("stall_end")) {
            resolved = "stall";
            if (resolvedFailure == null) resolvedFailure = "timeout";
        }
        cur.attempt().complete(resolved, resolvedFailure);
    }

    @Override public void releasePlayer() {
        releasePlayer(false);
    }

    /** Time spent reading a missing setup from the stream does not count toward the card's timeout or the
     *  stall watch: both stop when a probe starts and start again in full when the setup is done. */
    private RtspSetup.Listener setupListener(long generation, Object attempt, CameraPerf curPerf) {
        return new RtspSetup.Listener() {
            @Override public void probing() {
                main.post(() -> {
                    if (setupAttempt != attempt || !state.owns(generation) || framed) return;
                    main.removeCallbacks(timeout);
                    if (stall != null) main.removeCallbacks(stall);
                    setupPaused = true;
                });
            }

            @Override public void finished(RtspSetup.Result result) {
                main.post(() -> {
                    if (setupAttempt != attempt || !state.owns(generation)) return;
                    if (setupPaused) {
                        setupPaused = false;
                        long cardTimeout = (int) view.spec.video.get("timeout") * 1000L;
                        main.postDelayed(timeout, cardTimeout);
                        if (stall != null) main.postDelayed(stall, software ? cardTimeout : STALL_BEFORE_READY_MS);
                    }
                    if (curPerf != null && curPerf.attempt() != null && result != null) {
                        curPerf.attempt().rtspSetup(result.outcome);
                    }
                    cards.videoSetup(view.spec, result);
                });
            }
        };
    }

    private void releasePlayer(boolean fastTeardown) {
        setupAttempt = null;
        setupPaused = false;
        view.onExpandedChanged = null;
        if (perf != null) {
            perf.close();
            perf = null;
        }
        if (perfPoll != null) perfPoll.close();
        perfPoll = null;
        main.removeCallbacks(timeout);
        if (probe != null) {
            MjpegPlayer.cancelProbe(probe);
            probe = null;
        }
        if (mjpeg != null) {
            MjpegPlayer img = mjpeg;
            mjpeg = null;
            img.release();
        }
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
            releaseExoPlayer(player, view.videoTexture, fastTeardown);
            player = null;
        }
    }

    @Override public void show(boolean playing, String caption) {
        failureDetail = playing ? "" : PlaybackFailure.detailOf(caption);
        Object url = view.spec.video.get("url");
        boolean pageOrImage = CardSpec.web(view.spec) || CardSpec.imageStream(view.spec) || mjpeg != null;
        boolean liveStream = playing && (player != null && player.isCurrentMediaItemLive() || pageOrImage
                || url instanceof String && ("rtsp".equalsIgnoreCase(Uri.parse((String) url).getScheme())
                        || CameraTls.secure((String) url)));
        view.showVideo(playing, liveStream, caption);
        if (playing) {
            if (perf != null) perf.firstFrame();
            failures = 0;
            ready.run();
            // WebRTC and MJPEG players start the watch with their first frame report.
            if (!pageOrImage) watchFrames(state.generation);
        }
    }

    /** After the first frame: Reconnecting… after 4 s (7 s on WebRTC/WHEP/MJPEG) without a new frame, Live view ended after 30 s. */
    private void watchFrames(long generation) {
        if (framePoll != null || !state.owns(generation)) return;
        boolean pageOrImage = CardSpec.web(view.spec) || CardSpec.imageStream(view.spec) || mjpeg != null;
        long showMs = pageOrImage ? StallWatch.WEB_SHOW_MS : StallWatch.SHOW_MS;
        StallWatch watch = new StallWatch(showMs, StallWatch.END_MS);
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
                // Texture feeds: keep an early healthy frame, then refresh periodically (page/image players send their own).
                if ((++ticks == 1 || ticks % StallWatch.STILL_EVERY == 0) && count > kept
                        && watch.state() == StallWatch.LIVE && !pageOrImage) {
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

    @Override public void receipt(String status, boolean afterFirstFrame, String failure, String fallback) {
        boolean first = failures == 0 && retry == null;
        if ("failed".equals(status)) {
            forgetSetup();
            scheduleRetry();
        }
        // Retries report only a recovery, not every failed attempt.
        if (!first && !"playing".equals(status)) return;
        long ms = cards.videoMedia(view.spec, status, afterFirstFrame, failure, fallback, lastDiagSeq);
        if (ms >= 0) Log.i("Herald", "video " + view.spec.id + " " + (afterFirstFrame ? "ended" : status) + " " + ms);
    }
}
