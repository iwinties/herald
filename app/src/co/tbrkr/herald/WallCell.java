package co.tbrkr.herald;

import android.os.Handler;
import android.os.Looper;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;

/**
 * One muted feed of a camera wall page (PLAN-20261201-camera-wall). No software retry, to protect the CPU.
 * URL sources play in ExoPlayer; whep and HA-brokered webrtc sources play in the shared WebView player.
 * A failed feed starts a new attempt after StallWatch.retryMs while its page stays open, and a stalled or
 * failed feed is covered by its last healthy frame (PLAN-20261201-monitor-buttons T09).
 */
final class WallCell implements MediaState.Output {
    /** Reports the page once: playing on the first rendered cell, failed when every cell failed first. */
    static final class Report {
        private final java.util.function.IntConsumer played;
        private final java.util.function.BiConsumer<String, Integer> failedAll;
        private final int cells;
        private final CameraTours.WallHealth tour;
        private int failures;
        private String firstFailure;
        private int firstFailureSeq;
        private boolean done;

        /** failedAll receives the first cell's failure reason (or null) and diagnostic seq (or 0). */
        Report(java.util.function.IntConsumer played, java.util.function.BiConsumer<String, Integer> failedAll, int cells, boolean touring) {
            tour = touring ? new CameraTours.WallHealth(cells) : null;
            this.played = played;
            this.failedAll = failedAll;
            this.cells = cells;
        }

        void cell(int index, String status, String failure, int diagSeq) {
            if (tour != null) {
                String update = tour.update(index, status);
                if ("playing".equals(update)) played.accept(diagSeq);
                else if ("failed".equals(update)) failedAll.accept(failure, diagSeq);
                return;
            }
            if (done) return;
            if ("playing".equals(status)) {
                done = true;
                played.accept(diagSeq);
                return;
            }
            if (firstFailure == null) {
                firstFailure = failure;
                firstFailureSeq = diagSeq;
            }
            if (++failures >= cells) {
                done = true;
                failedAll.accept(firstFailure, firstFailureSeq);
            }
        }
    }

    private final CameraPerf.Tile tile;
    private CameraPerf perf;
    private VideoCard.DecoderSample perfPoll;
    private int lastDiagSeq;
    private final CardView view;
    private final int index;
    private final CardSpec cell;
    private final Report report;
    private MediaState state;
    private final Backend backend;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Runnable timeout;
    /** Failed attempts since the feed last played, the pending next attempt, and whether the page closed. */
    private int failures;
    private Runnable retry;
    private boolean closed;
    private ExoPlayer player;
    private Player.Listener listener;
    private WebRtcPlayer web;
    private MjpegPlayer mjpeg;
    private java.net.HttpURLConnection[] probe;
    private final WebRtcWall sharedWall;
    private boolean usingSharedWall;
    /** Rendered frames and the stall watch over them (PLAN-20261201-video-stall). */
    private final java.util.concurrent.atomic.AtomicLong frames = new java.util.concurrent.atomic.AtomicLong();
    private androidx.media3.exoplayer.video.VideoFrameMetadataListener frameCounter;
    private Runnable framePoll;

    WallCell(CardView view, int index, CardSpec cell, Backend backend, Report report, CameraPerf.Tile tile) {
        this(view, index, cell, backend, report, tile, null);
    }

    WallCell(CardView view, int index, CardSpec cell, Backend backend, Report report,
            CameraPerf.Tile tile, WebRtcWall sharedWall) {
        this.tile = tile;
        this.view = view;
        this.index = index;
        this.cell = cell;
        this.report = report;
        this.backend = backend;
        this.sharedWall = sharedWall;
    }

    void start() {
        MediaState attempt = new MediaState(cell, backend, this);
        state = attempt;
        long generation = attempt.generation;
        timeout = () -> {
            if (perf != null && !perf.hasFirst()) perf.stage("timeout");
            attempt.timeout(generation);
        };
        frames.set(0);
        perf = tile == null ? null : tile.start();
        lastDiagSeq = perf == null ? 0 : perf.diagSeq();
        if (perf != null && perf.attempt() != null) {
            perf.attempt().transport(MediaDiagnostics.transportForVideo(cell.video));
        }
        if (CardSpec.web(cell)) {
            startWeb(generation);
            return;
        }
        if (CardSpec.imageStream(cell)) {
            startMjpeg(generation, null, null, null);
            return;
        }
        String url = (String) cell.video.get("url");
        if (!MjpegParser.surelyVideoUrl(url)) {
            probeHttp(generation, url);
            return;
        }
        startExo(generation);
    }

    private void probeHttp(long generation, String url) {
        main.postDelayed(timeout, (int) cell.video.get("timeout") * 1000L);
        java.net.HttpURLConnection[][] ref = new java.net.HttpURLConnection[1][];
        java.net.HttpURLConnection[] handle = MjpegPlayer.probeAsync(url, (kind, conn, ct) -> {
            if (probe == ref[0]) probe = null;
            if (!state.owns(generation)) {
                if (conn != null) MjpegPlayer.cancelProbe(new java.net.HttpURLConnection[]{conn});
                return;
            }
            main.removeCallbacks(timeout);
            if (kind == MjpegParser.Kind.MJPEG || kind == MjpegParser.Kind.IMAGE) {
                startMjpeg(generation, conn, ct, kind);
            } else {
                startExo(generation);
            }
        });
        ref[0] = handle;
        probe = handle;
    }

    private void startMjpeg(long generation, java.net.HttpURLConnection existing, String existingCt,
            MjpegParser.Kind probedKind) {
        final CameraPerf curPerf = perf;
        try {
            boolean snapshotOnly = cell.video.containsKey("snapshot") || probedKind == MjpegParser.Kind.IMAGE;
            if (curPerf != null && curPerf.attempt() != null) {
                curPerf.attempt().transport(snapshotOnly ? "snapshot" : "mjpeg");
                curPerf.attempt().engine(snapshotOnly ? "snapshot" : "mjpeg");
                curPerf.attempt().surfacePath("ImageView");
                curPerf.attempt().codec(snapshotOnly ? "jpeg" : "mjpeg");
            }
            String targetUrl = cell.video.containsKey("mjpeg") ? (String) cell.video.get("mjpeg")
                    : cell.video.containsKey("snapshot") ? (String) cell.video.get("snapshot")
                    : (String) cell.video.get("url");
            mjpeg = new MjpegPlayer(view.getContext(), cell.id, targetUrl, RequestHeaders.of(cell.video),
                    snapshotOnly, 640, 100, state,
                    new MjpegPlayer.Surface() {
                        @Override public void attach(android.widget.ImageView img) { view.wallAttachImage(index, img); }
                        @Override public void size(int width, int height) {
                            view.wallVideoSize(index, width, height, 1f);
                            if (curPerf != null && curPerf.attempt() != null) curPerf.attempt().size(width, height);
                        }
                        @Override public void frames(long count) {
                            if (curPerf != null) {
                                if (!curPerf.hasFirst()) curPerf.stage("first_release");
                                if (curPerf.attempt() != null) curPerf.attempt().frames(count);
                            }
                            WallCell.this.frames.set(count);
                            watchFrames(state.generation);
                        }
                        @Override public void still(android.graphics.Bitmap frame) {
                            view.wallLastSeen(index, new WallGrid.Still(frame, System.currentTimeMillis() / 1000, false));
                        }
                    });
            main.postDelayed(timeout, (int) cell.video.get("timeout") * 1000L);
            mjpeg.start(existing, existingCt);
        } catch (RuntimeException unavailable) {
            if (existing != null) MjpegPlayer.cancelProbe(new java.net.HttpURLConnection[]{existing});
            state.failed(generation);
        }
    }

    private void startExo(long generation) {
        final CameraPerf curPerf = perf;
        if (curPerf != null && curPerf.attempt() != null) {
            curPerf.attempt().engine("exoplayer");
            curPerf.attempt().surfacePath("TextureView");
            curPerf.attempt().transport(MediaDiagnostics.transportForVideo(cell.video));
        }
        try {
            view.wallShowTexture(index);
            String policy = MediaState.resolveDecoder(cell.video, backend.videoDecoder());
            boolean swOnly = "software".equals(policy);
            player = VideoCard.create(view.getContext(), cell, true, swOnly, true);
            listener = new Player.Listener() {
                @Override public void onRenderedFirstFrame() {
                    if (listener == this) {
                        if (curPerf != null) curPerf.stage("first_release");
                        state.firstFrame(generation);
                    }
                }
                @Override public void onVideoSizeChanged(androidx.media3.common.VideoSize size) {
                    if (listener == this && state.owns(generation)) {
                        view.wallVideoSize(index, size.width, size.height, size.pixelWidthHeightRatio);
                        if (curPerf != null && curPerf.attempt() != null && size.height > 0) {
                            curPerf.attempt().size(size.width, size.height);
                        }
                    }
                }
                @Override public void onPlayerError(PlaybackException error) {
                    if (listener == this) {
                        if (curPerf != null) curPerf.stage("failure");
                        RtspSetup.forget(VideoCard.rtspSessionUrl((String) cell.video.get("url")));
                        state.failed(generation, PlaybackFailure.of(error.errorCode, error, (String) cell.video.get("url")));
                    }
                }
                @Override public void onPlaybackStateChanged(int playbackState) {
                    if (listener == this) {
                        if (playbackState == Player.STATE_READY && curPerf != null && curPerf.attempt() != null) {
                            curPerf.attempt().stage("prepared");
                        }
                        if (playbackState == Player.STATE_ENDED) state.failed(generation);
                    }
                }
            };
            player.addListener(listener);
            frameCounter = (presentationTimeUs, releaseTimeNs, format, mediaFormat) -> frames.incrementAndGet();
            player.setVideoFrameMetadataListener(frameCounter);
            if (curPerf != null && curPerf.wantsSamples()) perfPoll = VideoCard.sampleDecoder(player, frames, main, curPerf);
            player.setVideoTextureView(view.wallTexture(index));
            main.postDelayed(timeout, (int) cell.video.get("timeout") * 1000L);
            player.prepare();
            player.play();
        } catch (RuntimeException unavailable) { state.failed(generation); }
    }

    private void startWeb(long generation) {
        if (perf != null && perf.attempt() != null) {
            perf.attempt().engine("webview");
            perf.attempt().surfacePath("WebView");
            perf.attempt().transport(cell.video.containsKey("webrtc") ? "webrtc" : "whep");
        }
        try {
            if (sharedWall != null && !sharedWall.isDead()) {
                usingSharedWall = true;
                sharedWall.startSlot(index, cell, state, perf, new WebRtcWall.SlotCallbacks() {
                    @Override public void size(int width, int height) { view.wallVideoSize(index, width, height, 1f); }
                    @Override public void frames(long count) {
                        WallCell.this.frames.set(count);
                        watchFrames(state.generation);
                    }
                    @Override public void still(android.graphics.Bitmap frame) {
                        view.wallLastSeen(index, new WallGrid.Still(frame, System.currentTimeMillis() / 1000, false));
                    }
                });
                main.postDelayed(timeout, (int) cell.video.get("timeout") * 1000L);
                return;
            }
            usingSharedWall = false;
            web = new WebRtcPlayer(view.getContext(), cell, state, backend, new WebRtcPlayer.Surface() {
                @Override public void attach(android.webkit.WebView page) { view.wallAttach(index, page); }
                @Override public void size(int width, int height) { view.wallVideoSize(index, width, height, 1f); }
                @Override public void frames(long count) {
                    WallCell.this.frames.set(count);
                    watchFrames(state.generation);
                }
                @Override public void still(android.graphics.Bitmap frame) {
                    view.wallLastSeen(index, new WallGrid.Still(frame, System.currentTimeMillis() / 1000, false));
                }
            }, true, perf);
            main.postDelayed(timeout, (int) cell.video.get("timeout") * 1000L);
            web.start();
        } catch (java.io.IOException | RuntimeException unavailable) {
            usingSharedWall = false;
            state.failed(generation);
        }
    }

    void close() {
        closed = true;
        if (retry != null) main.removeCallbacks(retry);
        retry = null;
        if (state != null) state.release();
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
        if (usingSharedWall && sharedWall != null) {
            usingSharedWall = false;
            sharedWall.stopSlot(index);
        }
        if (web != null) {
            WebRtcPlayer page = web;
            web = null;
            page.release();
        }
        if (framePoll != null) main.removeCallbacks(framePoll);
        framePoll = null;
        if (player != null) {
            if (listener != null) player.removeListener(listener);
            if (frameCounter != null) player.clearVideoFrameMetadataListener(frameCounter);
            listener = null;
            frameCounter = null;
            VideoCard.releaseExoPlayer(player, view.wallTexture(index), false);
            player = null;
        }
    }

    @Override public void show(boolean playing, String caption) {
        if (playing) {
            if (perf != null) perf.firstFrame();
            failures = 0;
        }
        String detail = PlaybackFailure.detailOf(caption);
        String head = closed ? "Unavailable" : "Reconnecting…";
        view.wallCell(index, playing, playing ? "" : detail.isEmpty() ? head : head + "\n" + detail);
        boolean pageOrImage = CardSpec.web(cell) || CardSpec.imageStream(cell) || mjpeg != null;
        if (playing && !pageOrImage) watchFrames(state.generation);
    }

    /** The next attempt for a failed feed while the page stays open (an HA restart or a camera hiccup). */
    private void scheduleRetry() {
        if (closed || retry != null) return;
        if (tile != null) tile.retry();
        long delay = StallWatch.retryMs(failures++);
        android.util.Log.i("Herald", "wall " + cell.id + " retry in " + delay / 1000 + " s");
        retry = () -> {
            retry = null;
            if (closed) return;
            framePoll = null;
            start();
        };
        main.postDelayed(retry, delay);
    }

    /** After the first frame: a stall notice after 4 s (7 s on WebRTC/WHEP/MJPEG) without a new frame, Unavailable after 30 s. */
    private void watchFrames(long generation) {
        if (framePoll != null || !state.owns(generation)) return;
        boolean pageOrImage = CardSpec.web(cell) || CardSpec.imageStream(cell) || mjpeg != null;
        long showMs = pageOrImage ? StallWatch.WEB_SHOW_MS : StallWatch.SHOW_MS;
        StallWatch watch = new StallWatch(showMs, StallWatch.END_MS);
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
                    view.wallLastSeen(index, view.wallCapture(index));
                }
                if (change == StallWatch.STALLED && perf != null) perf.stage("stall");
                if (change == StallWatch.STALLED) view.wallCell(index, false, "Reconnecting…");
                else if (change == StallWatch.LIVE) view.wallCell(index, true, "");
                else if (change == StallWatch.ENDED) {
                    if (perf != null) perf.stage("stall_end");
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
            // Any failed play, including a timeout or a stall with no error, reads the setup from the stream again.
            Object url = cell.video == null ? null : cell.video.get("url");
            RtspSetup.forget(url instanceof String ? VideoCard.rtspSessionUrl((String) url) : null);
            scheduleRetry();
        }
        // The page report counts each cell once: a retry reports only that it plays.
        if (report.tour != null || !afterFirstFrame && (first || "playing".equals(status)))
            report.cell(index, status, failure, lastDiagSeq);
    }
}
