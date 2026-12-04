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
        private final Runnable played;
        private final java.util.function.Consumer<String> failedAll;
        private final int cells;
        private int failures;
        private String firstFailure;
        private boolean done;

        /** failedAll receives the first cell's failure reason, or null. */
        Report(Runnable played, java.util.function.Consumer<String> failedAll, int cells) {
            this.played = played;
            this.failedAll = failedAll;
            this.cells = cells;
        }

        void cell(String status, String failure) {
            if (done) return;
            if ("playing".equals(status)) {
                done = true;
                played.run();
                return;
            }
            if (firstFailure == null) firstFailure = failure;
            if (++failures >= cells) {
                done = true;
                failedAll.accept(firstFailure);
            }
        }
    }

    private final CameraPerf.Tile tile;
    private CameraPerf perf;
    private VideoCard.DecoderSample perfPoll;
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
    /** Rendered frames and the stall watch over them (PLAN-20261201-video-stall). */
    private final java.util.concurrent.atomic.AtomicLong frames = new java.util.concurrent.atomic.AtomicLong();
    private androidx.media3.exoplayer.video.VideoFrameMetadataListener frameCounter;
    private Runnable framePoll;

    WallCell(CardView view, int index, CardSpec cell, Backend backend, Report report, CameraPerf.Tile tile) {
        this.tile = tile;
        this.view = view;
        this.index = index;
        this.cell = cell;
        this.report = report;
        this.backend = backend;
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
        if (CardSpec.web(cell)) {
            startWeb(generation);
            return;
        }
        try {
            player = VideoCard.create(view.getContext(), cell, true);
            listener = new Player.Listener() {
                @Override public void onRenderedFirstFrame() {
                    if (listener == this) {
                        if (perf != null) perf.stage("first_release");
                        state.firstFrame(generation);
                    }
                }
                @Override public void onVideoSizeChanged(androidx.media3.common.VideoSize size) {
                    if (listener == this && state.owns(generation))
                        view.wallVideoSize(index, size.width, size.height, size.pixelWidthHeightRatio);
                }
                @Override public void onPlayerError(PlaybackException error) {
                    if (listener == this) {
                        if (perf != null) perf.stage("failure");
                        state.failed(generation, PlaybackFailure.of(error.errorCode, error, (String) cell.video.get("url")));
                    }
                }
                @Override public void onPlaybackStateChanged(int playbackState) {
                    if (listener == this && playbackState == Player.STATE_ENDED) state.failed(generation);
                }
            };
            player.addListener(listener);
            frameCounter = (presentationTimeUs, releaseTimeNs, format, mediaFormat) -> frames.incrementAndGet();
            player.setVideoFrameMetadataListener(frameCounter);
            if (perf != null) perfPoll = VideoCard.sampleDecoder(player, frames, main, perf);
            player.setVideoTextureView(view.wallTexture(index));
            main.postDelayed(timeout, (int) cell.video.get("timeout") * 1000L);
            player.prepare();
            player.play();
        } catch (RuntimeException unavailable) { state.failed(generation); }
    }

    private void startWeb(long generation) {
        try {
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
        } catch (java.io.IOException | RuntimeException unavailable) { state.failed(generation); }
    }

    void close() {
        closed = true;
        if (retry != null) main.removeCallbacks(retry);
        retry = null;
        if (state != null) state.release();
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
        if (framePoll != null) main.removeCallbacks(framePoll);
        framePoll = null;
        if (player != null) {
            if (listener != null) player.removeListener(listener);
            if (frameCounter != null) player.clearVideoFrameMetadataListener(frameCounter);
            listener = null;
            frameCounter = null;
            player.release();
            player = null;
        }
    }

    @Override public void show(boolean playing, String caption) {
        if (playing) failures = 0;
        String detail = PlaybackFailure.detailOf(caption);
        String head = closed ? "Unavailable" : "Reconnecting…";
        view.wallCell(index, playing, playing ? "" : detail.isEmpty() ? head : head + "\n" + detail);
        if (playing && !CardSpec.web(cell)) watchFrames(state.generation);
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

    /** After the first frame: a stall notice after 4 s without a new frame, Unavailable after 30 s. */
    private void watchFrames(long generation) {
        if (framePoll != null || !state.owns(generation)) return;
        StallWatch watch = new StallWatch(StallWatch.SHOW_MS, StallWatch.END_MS);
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
                        && !CardSpec.web(cell)) {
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

    @Override public void receipt(String status, boolean afterFirstFrame, String failure) {
        boolean first = failures == 0 && retry == null;
        if ("failed".equals(status)) scheduleRetry();
        // The page report counts each cell once: a retry reports only that it plays.
        if (!afterFirstFrame && (first || "playing".equals(status))) report.cell(status, failure);
    }
}
