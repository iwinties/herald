package co.tbrkr.herald;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Silent spare camera sessions for one visible monitor. All operations use the main looper. */
final class MonitorPreload {
    final MonitorSpec monitor;
    private final Context context;
    private final Backend backend;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Integer, Spare> spares = new HashMap<>();
    private final Set<Integer> attempted = new HashSet<>();
    private int selected, direction = 1;
    private boolean foregroundReady, stopped;

    MonitorPreload(Context context, Backend backend, MonitorSpec monitor) {
        this.context = context;
        this.backend = backend;
        this.monitor = monitor;
    }

    private final class Spare implements Player.Listener {
        final int index;
        final ExoPlayer player;
        final Runnable expired = this::fail;
        boolean preparing = true;
        Spare(int index, ExoPlayer player) {
            this.index = index;
            this.player = player;
        }
        void watch() {
            player.addListener(this);
            main.postDelayed(expired, 1000L * (int)monitor.streams.get(index).video.get("timeout"));
            onPlaybackStateChanged(player.getPlaybackState());
        }
        void unwatch() {
            main.removeCallbacks(expired);
            player.removeListener(this);
        }
        @Override public void onPlaybackStateChanged(int state) {
            if (spares.get(index) != this) return;
            if (state == Player.STATE_READY && preparing) {
                preparing = false;
                main.removeCallbacks(expired);
                schedule();
            } else if (state == Player.STATE_ENDED) fail();
        }
        @Override public void onPlayerError(PlaybackException error) {
            if (spares.get(index) != this) return;
            if (error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
                foregroundReady = false;
            fail();
        }
        private void fail() {
            if (spares.get(index) != this) return;
            drop(index);
            schedule();
        }
    }

    private void drop(int index) {
        ExoPlayer player = take(index);
        if (player != null) VideoCard.releaseExoPlayer(player, null, false);
    }

    ExoPlayer take(int index) {
        Spare spare = spares.remove(index);
        if (spare == null) return null;
        spare.unwatch();
        return spare.player;
    }

    void select(int index, int step) {
        selected = index;
        direction = step;
        foregroundReady = false;
        main.removeCallbacks(fill);
        attempted.clear();
        for (int i : new HashSet<>(spares.keySet()))
            if (i != selected && !monitor.wantsWarm(selected,direction,i)) drop(i);
    }

    void keep(int index, ExoPlayer player) {
        if (player == null) return;
        if (!stopped && monitor.wantsWarm(selected,direction,index)) add(index, player);
        else player.release();
    }

    void ready() { foregroundReady = true; schedule(); }

    private void schedule() {
        main.removeCallbacks(fill);
        if (foregroundReady && !stopped) main.postDelayed(fill, 100);
    }

    private void add(int index, ExoPlayer player) {
        Spare spare = new Spare(index, player);
        spares.put(index, spare);
        spare.watch();
    }

    private final Runnable fill = this::warmOne;
    private void warmOne() {
        if (monitor.wall()) return; // A wall page is never warmed (PLAN-20261201-camera-wall).
        for (Spare spare : spares.values()) if (spare.preparing) return;
        for (int offset = 1; offset < monitor.streams.size(); offset++) {
            int index = Math.floorMod(selected + offset * direction, monitor.streams.size());
            if (!monitor.wantsWarm(selected,direction,index) || spares.containsKey(index)
                    || !attempted.add(index)) continue;
            try {
                CardSpec stream = monitor.streams.get(index);
                if (!MjpegParser.surelyVideoUrl((String) stream.video.get("url"))) continue;
                String policy = MediaState.resolveDecoder(stream.video, backend.videoDecoder());
                boolean swOnly = "software".equals(policy);
                ExoPlayer player = VideoCard.create(context, stream, true, swOnly, true);
                add(index,player);
                player.prepare();
                player.play();
            } catch (RuntimeException unavailable) {
                drop(index);
                schedule();
            }
            return;
        }
    }

    boolean shed() {
        boolean had = !spares.isEmpty();
        foregroundReady = false;
        main.removeCallbacks(fill);
        for (int i : new HashSet<>(spares.keySet())) drop(i);
        return had;
    }

    void close() { stopped = true; shed(); }
}
