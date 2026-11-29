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
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;

final class VideoCard implements MediaState.Output {
    private final CardView view;
    private final CardBoard cards;
    private final MediaState state;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable timeout;
    private ExoPlayer player;
    private Player.Listener listener;
    private AnalyticsListener audioListener;
    private final Runnable ready;
    private final java.util.function.BooleanSupplier shedStandbys;
    private boolean retried;

    VideoCard(CardView view, CardBoard cards, Backend backend, Runnable ready,
            java.util.function.BooleanSupplier shedStandbys) {
        this.ready = ready;
        this.shedStandbys = shedStandbys;
        this.view = view;
        this.cards = cards;
        state = new MediaState(view.spec, backend, this);
        long generation = state.generation;
        timeout = () -> state.timeout(generation);
    }

    static ExoPlayer create(android.content.Context context, CardSpec spec, boolean muted) {
        androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF);
        Uri uri = Uri.parse((String) spec.video.get("url")).normalizeScheme();
        MediaSource.Factory factory = "rtsp".equals(uri.getScheme())
                ? new RtspMediaSource.Factory().setForceUseRtpTcp((boolean) spec.video.get("tcp"))
                : new DefaultMediaSourceFactory(context);
        MediaSource source = factory.createMediaSource(MediaItem.fromUri(uri));
        ExoPlayer player = new ExoPlayer.Builder(context)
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
        try {
            player = prepared == null ? create(view.getContext(),spec,MediaState.muted(spec)) : prepared;
            if (prepared != null) audio(player,MediaState.muted(spec));
            listener = new Player.Listener() {
                @Override public void onVideoSizeChanged(androidx.media3.common.VideoSize size) {
                    if (listener == this && state.owns(generation) && size.height > 0)
                        view.videoSize(size.width,size.height,size.pixelWidthHeightRatio);
                }
                @Override public void onRenderedFirstFrame() {
                    if (listener == this && state.owns(generation)) state.firstFrame(generation);
                }
                @Override public void onPlayerError(PlaybackException ignored) {
                    if (listener != this || !state.owns(generation)) return;
                    if (!retried && ignored.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                            && shedStandbys.getAsBoolean()) {
                        retried = true;
                        releasePlayer();
                        start(null);
                    } else state.failed(generation);
                }
                @Override public void onPlaybackStateChanged(int playbackState) {
                    if (listener == this && state.owns(generation) && playbackState == Player.STATE_ENDED) state.failed(generation);
                }
            };
            player.addListener(listener);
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
            if (prepared == null) player.prepare();
            player.play();
        } catch (RuntimeException unavailable) { state.failed(generation); }
    }

    ExoPlayer park() {
        ExoPlayer saved = player;
        if (saved != null) {
            saved.removeListener(listener);
            saved.removeAnalyticsListener(audioListener);
            audio(saved,true);
            saved.clearVideoTextureView(view.videoTexture);
            player = null;
        }
        close();
        return saved;
    }

    void close() { state.release(); }

    @Override public void releasePlayer() {
        main.removeCallbacks(timeout);
        if (player != null) {
            if (listener != null) player.removeListener(listener);
            if (audioListener != null) player.removeAnalyticsListener(audioListener);
            listener = null;
            audioListener = null;
            player.release();
            player = null;
        }
    }

    @Override public void show(boolean playing, String caption) {
        boolean liveStream = playing && (player != null && player.isCurrentMediaItemLive()
                || "rtsp".equalsIgnoreCase(Uri.parse((String)view.spec.video.get("url")).getScheme()));
        view.showVideo(playing, liveStream, caption);
        if (playing) ready.run();
    }

    @Override public void receipt(String status, boolean afterFirstFrame) {
        long ms = cards.videoMedia(view.spec, status, afterFirstFrame);
        if (ms >= 0) Log.i("Herald", "video " + view.spec.id + " " + (afterFirstFrame ? "ended" : status) + " " + ms);
    }
}
