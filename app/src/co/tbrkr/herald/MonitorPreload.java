package co.tbrkr.herald;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Silent bounded spare ExoPlayer sessions for one visible monitor. All operations use the main looper.
 * Delegates scheduling, decoder budget, once-per-round admission, stale-callback invalidation and pressure
 * shedding to {@link WarmPool}.
 */
final class MonitorPreload {
    final MonitorSpec monitor;
    private final Context context;
    private final Backend backend;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<ExoPlayer, Player.Listener> listeners = new IdentityHashMap<>();
    private final WarmPool<ExoPlayer> pool;

    MonitorPreload(Context context, Backend backend, MonitorSpec monitor) {
        this.context = context;
        this.backend = backend;
        this.monitor = monitor;
        WarmPool.Scheduler scheduler = new WarmPool.Scheduler() {
            @Override public Object postDelayed(Runnable task, long delayMs) {
                main.postDelayed(task, delayMs);
                return task;
            }
            @Override public void cancel(Object handle) {
                if (handle instanceof Runnable) main.removeCallbacks((Runnable) handle);
            }
        };
        WarmPool.Factory<ExoPlayer> factory = new WarmPool.Factory<ExoPlayer>() {
            @Override public ExoPlayer create(int index, CardSpec stream, long token) {
                String policy = MediaState.resolveDecoder(stream.video, backend.videoDecoder());
                boolean swOnly = "software".equals(policy);
                return VideoCard.create(context, stream, true, swOnly, true);
            }
            @Override public void start(ExoPlayer player, int index, long token) {
                attach(player, token, true);
                player.prepare();
                player.play();
                int state = player.getPlaybackState();
                if (state == Player.STATE_READY) pool.onReady(token);
                else if (state == Player.STATE_ENDED) pool.onError(token, false);
            }
            @Override public void watchParked(ExoPlayer player, int index, long token) {
                attach(player, token, false);
                if (player.getPlaybackState() == Player.STATE_ENDED) pool.onError(token, false);
            }
            @Override public void unwatch(ExoPlayer player) {
                Player.Listener listener = listeners.remove(player);
                if (listener != null) player.removeListener(listener);
            }
            @Override public void mute(ExoPlayer player) {
                VideoCard.mutePlayer(player);
            }
            @Override public void release(ExoPlayer player) {
                unwatch(player);
                VideoCard.releaseExoPlayer(player, null, false);
            }
            @Override public boolean eligible(int index, CardSpec stream) {
                return stream.video != null && stream.video.get("url") instanceof String
                        && MjpegParser.surelyVideoUrl((String) stream.video.get("url"));
            }
        };
        this.pool = new WarmPool<>(monitor, factory, scheduler);
    }

    private void attach(ExoPlayer player, long token, boolean preparing) {
        Player.Listener existing = listeners.remove(player);
        if (existing != null) player.removeListener(existing);
        Player.Listener listener = new Player.Listener() {
            @Override public void onPlaybackStateChanged(int state) {
                if (listeners.get(player) != this) return;
                if (preparing && state == Player.STATE_READY) pool.onReady(token);
                else if (state == Player.STATE_ENDED) pool.onError(token, false);
            }
            @Override public void onPlayerError(PlaybackException error) {
                if (listeners.get(player) != this) return;
                boolean pressure = error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED;
                pool.onError(token, pressure);
            }
        };
        listeners.put(player, listener);
        player.addListener(listener);
    }

    WarmPool.Take<ExoPlayer> takeWithMeta(int index) {
        return pool.take(index);
    }

    ExoPlayer take(int index) {
        WarmPool.Take<ExoPlayer> taken = pool.take(index);
        return taken == null ? null : taken.player;
    }

    void select(int index, int step) { pool.select(index, step); }

    void keep(int index, ExoPlayer player) { pool.keep(index, player); }

    void ready() { pool.ready(); }

    boolean shed() { return pool.shed(); }

    void close() { pool.close(); }

    WarmPool.Stats stats() { return pool.stats(); }
}
