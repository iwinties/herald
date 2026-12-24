package co.tbrkr.herald;

import android.accessibilityservice.AccessibilityService;
import android.app.AppOpsManager;
import android.app.NotificationManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageEventsQuery;
import android.app.usage.UsageStatsManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Android runtime for TV state (foreground app via UsageStatsManager, now playing and artwork via
 * MediaSessionManager + NotificationListenerService) and TV control (app launch/deep links,
 * media/volume/navigation).
 */
final class TvState {
    private static final String TAG = HeraldService.TAG;

    // Fire OS verdicts remain pending until T10; Fire TV support comes from runtime grant detection.
    private static final boolean T01_FIRE_OS_USAGE_STATS_FAILED = false;
    private static final boolean T01_FIRE_OS_NOTIFICATION_LISTENER_FAILED = false;
    private static final boolean T01_FIRE_OS_BAL_FAILED = false;

    private static final int[] ARTWORK_QUALITIES = {80, 65, 50};

    private final Context ctx;
    private final EventLog events;
    private final String edition;
    private final BooleanSupplier overlayAllowed;
    private final BooleanSupplier screenOn;
    private final PackageManager pm;
    private final AudioManager audio;
    private final AppOpsManager appOps;
    private final UsageStatsManager usageStats;
    private final MediaSessionManager mediaSessions;

    private final boolean isPlay;
    private final boolean isFireTv;
    private final boolean usageStatsSupported;
    private final boolean notificationListenerSupported;
    private final boolean appLaunchSupported;

    private final HandlerThread thread;
    private final Handler handler;
    private volatile boolean closed;

    // Foreground app tracking (mutated on handler; snapshot read on request threads).
    private long lastEventTimeMs;
    private volatile Map<String, Object> currentApp;

    // MediaSession tracking (mutated on handler; snapshots read on request threads).
    private boolean sessionListenerRegistered;
    private final List<MediaController> trackedControllers = new ArrayList<>();
    private final Map<MediaController, MediaController.Callback> controllerCallbacks = new HashMap<>();
    private volatile List<MediaController> activeControllers = Collections.emptyList();
    private volatile Map<String, Object> currentMedia;
    private volatile boolean canSeek;

    // Watch Next rows of the last day (Remote shortcut edition with READ_TV_LISTINGS). Memory only.
    private long watchReadAt = -WatchNext.EVERY_MS;
    private volatile List<Map<String, Object>> watchRows = Collections.emptyList();
    private volatile TvControl.Artwork currentArtwork;
    // Last content:// artwork URI read (success or failure), so playback updates don't re-read it.
    private volatile String lastContentArtUri;
    private Map<String, Object> lastEmittedMedia;

    TvState(Context ctx, EventLog events, String edition,
            BooleanSupplier overlayAllowed, BooleanSupplier screenOn) {
        this.ctx = ctx.getApplicationContext();
        this.events = events;
        this.edition = edition;
        this.overlayAllowed = overlayAllowed;
        this.screenOn = screenOn;
        this.pm = this.ctx.getPackageManager();
        this.audio = (AudioManager) this.ctx.getSystemService(Context.AUDIO_SERVICE);
        this.appOps = (AppOpsManager) this.ctx.getSystemService(Context.APP_OPS_SERVICE);
        this.usageStats = (UsageStatsManager) this.ctx.getSystemService(Context.USAGE_STATS_SERVICE);
        this.mediaSessions = (MediaSessionManager) this.ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);

        this.isPlay = "play".equals(edition);
        this.isFireTv = pm.hasSystemFeature("amazon.hardware.fire_tv")
                || "Amazon".equalsIgnoreCase(Build.MANUFACTURER);
        boolean stateDeclared = !isPlay && hasNotificationListenerDeclared(this.ctx);
        this.usageStatsSupported = stateDeclared && !(isFireTv && T01_FIRE_OS_USAGE_STATS_FAILED);
        this.notificationListenerSupported = stateDeclared && !(isFireTv && T01_FIRE_OS_NOTIFICATION_LISTENER_FAILED);
        this.appLaunchSupported = !(isFireTv && T01_FIRE_OS_BAL_FAILED);

        if (usageStatsSupported || notificationListenerSupported) {
            this.thread = new HandlerThread("herald-tv-state");
            this.thread.start();
            this.handler = new Handler(this.thread.getLooper());
        } else {
            this.thread = null;
            this.handler = null;
        }

        if (notificationListenerSupported && handler != null) {
            TvStateNotificationListener.setOnChange(this::postSyncMediaListener);
            postSyncMediaListener();
        }
        if (usageStatsSupported && handler != null && screenOn.getAsBoolean()) {
            handler.post(pollApp);
        }
    }

    private static boolean hasNotificationListenerDeclared(Context c) {
        try {
            c.getPackageManager().getServiceInfo(
                    TvStateNotificationListener.component(c),
                    PackageManager.MATCH_DISABLED_COMPONENTS);
            return true;
        } catch (PackageManager.NameNotFoundException missing) {
            return false;
        }
    }

    boolean tvStateSupported() {
        return usageStatsSupported || notificationListenerSupported;
    }

    void onScreenChanged(boolean on) {
        if (closed || handler == null) return;
        if (on && notificationListenerSupported) postSyncMediaListener();
        if (!usageStatsSupported) return;
        handler.removeCallbacks(pollApp);
        if (on) {
            handler.post(pollApp);
        }
    }

    private boolean usageStatsAllowed() {
        if (!usageStatsSupported || appOps == null) return false;
        try {
            int mode = Build.VERSION.SDK_INT >= 29
                    ? appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.getPackageName())
                    : appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private final Runnable pollApp = new Runnable() {
        @Override
        public void run() {
            if (closed || !usageStatsSupported) return;
            if (!screenOn.getAsBoolean()) return;
            try {
                sampleForegroundApp();
            } catch (RuntimeException e) {
                Log.w(TAG, "tv usage stats poll failed", e);
            }
            readWatchNext();
            if (!closed && screenOn.getAsBoolean() && handler != null) {
                handler.postDelayed(this, TvControl.POLL_INTERVAL_MS);
            }
        }
    };

    private void sampleForegroundApp() {
        if (!usageStatsAllowed() || usageStats == null) {
            if (currentApp != null) {
                currentApp = null;
                recomputeMedia();
            }
            lastEventTimeMs = 0L;
            return;
        }
        long now = System.currentTimeMillis();
        long begin = lastEventTimeMs == 0L
                ? Math.max(0L, now - TvControl.USAGE_COLD_LOOKBACK_MS)
                : Math.max(0L, lastEventTimeMs - TvControl.USAGE_OVERLAP_MS);
        UsageEvents ue = queryResumeEvents(begin, now);
        if (ue == null) return;

        UsageEvents.Event ev = new UsageEvents.Event();
        String latestPkg = null;
        long latestTs = lastEventTimeMs;
        while (ue.hasNextEvent()) {
            ue.getNextEvent(ev);
            if (ev.getEventType() != UsageEvents.Event.MOVE_TO_FOREGROUND) continue;
            String pkg = ev.getPackageName();
            if (pkg == null || pkg.isEmpty()) continue;
            long ts = ev.getTimeStamp();
            if (ts >= latestTs) {
                latestTs = ts;
                latestPkg = pkg;
            }
        }
        if (latestPkg == null) return;
        lastEventTimeMs = latestTs;

        String sanitizedPkg = TvControl.sanitizeSingleLine(latestPkg, TvControl.MAX_PACKAGE_LEN);
        if (sanitizedPkg == null) return;
        String label = resolveLabel(sanitizedPkg);
        Map<String, Object> next = Json.fields("package", sanitizedPkg, "label", label);
        Map<String, Object> prev = currentApp;
        if (TvControl.appChanged(prev, next)) {
            currentApp = next;
            events.add("tv.app", new LinkedHashMap<>(next));
            recomputeMedia();
        }
    }

    private boolean watchNextAllowed() {
        return usageStatsSupported && !isFireTv && Build.VERSION.SDK_INT >= 26
                && ctx.checkSelfPermission("android.permission.READ_TV_LISTINGS") == PackageManager.PERMISSION_GRANTED;
    }

    /** Android refuses a selection from apps, so the rows are filtered here. */
    private void readWatchNext() {
        if (!watchNextAllowed() || !usageStatsAllowed()) {
            watchRows = Collections.emptyList();
            return;
        }
        long elapsed = SystemClock.elapsedRealtime();
        if (elapsed - watchReadAt < WatchNext.EVERY_MS) return;
        watchReadAt = elapsed;
        long now = System.currentTimeMillis();
        List<Map<String, Object>> rows = new ArrayList<>();
        try (android.database.Cursor cursor = ctx.getContentResolver().query(
                android.media.tv.TvContract.WatchNextPrograms.CONTENT_URI, null, null, null, WatchNext.ENGAGED + " DESC")) {
            for (int n = 0; cursor != null && n < WatchNext.MAX_ROWS && cursor.moveToNext(); n++) {
                Map<String, Object> row = new HashMap<>();
                for (String column : WatchNext.COLUMNS) {
                    int at = cursor.getColumnIndex(column);
                    if (at >= 0 && !cursor.isNull(at)) row.put(column, cursor.getString(at));
                }
                if (WatchNext.pick(Collections.singletonList(row), (String) row.get(WatchNext.PACKAGE), now) != null) rows.add(row);
            }
        } catch (RuntimeException unavailable) {
            // A TV without this list, or one that refuses to share it.
            rows.clear();
        }
        watchRows = rows;
    }

    private UsageEvents queryResumeEvents(long begin, long end) {
        if (usageStats == null || end <= begin) return null;
        if (Build.VERSION.SDK_INT >= 35) {
            UsageEventsQuery query = new UsageEventsQuery.Builder(begin, end)
                    .setEventTypes(UsageEvents.Event.ACTIVITY_RESUMED)
                    .build();
            return usageStats.queryEvents(query);
        }
        return usageStats.queryEvents(begin, end);
    }

    private String resolveLabel(String pkg) {
        if (pkg == null) return null;
        try {
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            CharSequence raw = pm.getApplicationLabel(info);
            if (raw != null) {
                String clean = TvControl.sanitizeSingleLine(raw.toString(), TvControl.MAX_LABEL_LEN);
                if (clean != null) return clean;
            }
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            // Packages outside <queries> (such as launchers) fall back to raw package name.
        }
        return TvControl.sanitizeSingleLine(pkg, TvControl.MAX_LABEL_LEN);
    }

    // ---- MediaSession tracking ----

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener =
            new MediaSessionManager.OnActiveSessionsChangedListener() {
                @Override
                public void onActiveSessionsChanged(List<MediaController> controllers) {
                    if (closed) return;
                    updateControllers(controllers);
                }
            };

    private void postSyncMediaListener() {
        if (closed || !notificationListenerSupported || handler == null) return;
        handler.post(this::syncMediaListener);
    }

    private void syncMediaListener() {
        if (closed || !notificationListenerSupported || mediaSessions == null) return;
        ComponentName component = TvStateNotificationListener.component(ctx);
        if (TvStateNotificationListener.isConnected()) {
            if (!sessionListenerRegistered) {
                try {
                    mediaSessions.addOnActiveSessionsChangedListener(sessionsListener, component, handler);
                    sessionListenerRegistered = true;
                } catch (RuntimeException e) {
                    Log.w(TAG, "media session listener registration failed", e);
                }
            }
            try {
                updateControllers(mediaSessions.getActiveSessions(component));
            } catch (RuntimeException e) {
                Log.w(TAG, "getActiveSessions failed", e);
                updateControllers(Collections.emptyList());
            }
        } else {
            if (sessionListenerRegistered) {
                try {
                    mediaSessions.removeOnActiveSessionsChangedListener(sessionsListener);
                } catch (RuntimeException ignored) {}
                sessionListenerRegistered = false;
            }
            updateControllers(Collections.emptyList());
        }
    }

    private void updateControllers(List<MediaController> controllers) {
        for (Map.Entry<MediaController, MediaController.Callback> entry : controllerCallbacks.entrySet()) {
            try {
                entry.getKey().unregisterCallback(entry.getValue());
            } catch (RuntimeException ignored) {}
        }
        controllerCallbacks.clear();
        trackedControllers.clear();

        if (controllers != null && !closed) {
            for (MediaController controller : controllers) {
                if (controller == null) continue;
                MediaController.Callback cb = new MediaController.Callback() {
                    @Override
                    public void onPlaybackStateChanged(PlaybackState state) {
                        if (!closed) recomputeMedia();
                    }

                    @Override
                    public void onMetadataChanged(MediaMetadata metadata) {
                        if (!closed) recomputeMedia();
                    }

                    @Override
                    public void onSessionDestroyed() {
                        if (!closed) postSyncMediaListener();
                    }
                };
                try {
                    controller.registerCallback(cb, handler);
                    trackedControllers.add(controller);
                    controllerCallbacks.put(controller, cb);
                } catch (RuntimeException ignored) {}
            }
        }
        activeControllers = Collections.unmodifiableList(new ArrayList<>(trackedControllers));
        recomputeMedia();
    }

    private MediaController pickSession(List<MediaController> controllers, String target) {
        Map<String, Object> app = currentApp;
        String foreground = app == null ? null : (String) app.get("package");
        return TvControl.selectSession(controllers, foreground, target,
                MediaController::getPackageName, controller -> {
                    PlaybackState state = controller.getPlaybackState();
                    return state == null ? 0 : state.getState();
                });
    }

    private void recomputeMedia() {
        MediaController primary = pickSession(trackedControllers, null);
        if (primary != null) {
            try {
                readMedia(primary);
                return;
            } catch (RuntimeException ignored) {
                // The chosen app may have exited since the session query.
            }
        }
        currentMedia = null;
        canSeek = false;
        currentArtwork = null;
        lastContentArtUri = null;
        if (handler != null) handler.removeCallbacks(emitMedia);
        if (lastEmittedMedia != null) {
            lastEmittedMedia = null;
            events.add("tv.media", Json.fields("active", false, "state", "idle"));
        }
    }

    private void readMedia(MediaController primary) {
        String pkg = TvControl.sanitizeSingleLine(primary.getPackageName(), TvControl.MAX_PACKAGE_LEN);
        String label = resolveLabel(pkg);
        if (currentMedia != null && !pkg.equals(currentMedia.get("package"))) lastContentArtUri = null;
        PlaybackState ps = primary.getPlaybackState();
        String state = ps == null ? "none" : TvControl.playbackStateName(ps.getState());
        Long positionMs = (ps != null && ps.getPosition() >= 0L) ? ps.getPosition() : null;
        Long updatedAtMs = null;
        if (ps != null && ps.getLastPositionUpdateTime() > 0L) {
            long age = Math.max(0L, SystemClock.elapsedRealtime() - ps.getLastPositionUpdateTime());
            updatedAtMs = System.currentTimeMillis() - age;
        }
        Double playbackSpeed = ps == null ? null : (double) ps.getPlaybackSpeed();

        MediaMetadata md = primary.getMetadata();
        String title = firstMetaString(md, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
        String artist = firstMetaString(md, MediaMetadata.METADATA_KEY_ARTIST,
                MediaMetadata.METADATA_KEY_ALBUM_ARTIST, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
        String album = firstMetaString(md, MediaMetadata.METADATA_KEY_ALBUM);
        Long durationMs = null;
        if (md != null) {
            long rawDur = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
            if (rawDur > 0L) durationMs = rawDur;
        }

        // Bitmap keys first (the only source seen on Android 14), then a bounded content:// read, then https artwork_url.
        TvControl.Artwork art = extractArtwork(md);
        String artworkHash = null;
        String artworkUrl = null;
        if (art != null) {
            currentArtwork = art;
            artworkHash = art.hash;
        } else {
            currentArtwork = null;
            artworkUrl = extractHttpsArtworkUrl(md);
        }

        Map<String, Object> next = new LinkedHashMap<>();
        next.put("package", pkg);
        next.put("label", label);
        next.put("state", state);
        next.put("title", title);
        next.put("artist", artist);
        next.put("album", album);
        next.put("duration_ms", durationMs);
        next.put("position_ms", positionMs);
        next.put("updated_at_ms", updatedAtMs);
        next.put("playback_speed", playbackSpeed);
        next.put("artwork_hash", artworkHash);
        next.put("artwork_url", artworkUrl);

        currentMedia = next;
        canSeek = seekable(ps);
        if (TvControl.mediaSignificantlyChanged(lastEmittedMedia, next) && handler != null) {
            handler.removeCallbacks(emitMedia);
            handler.postDelayed(emitMedia, TvControl.MEDIA_EVENT_DEBOUNCE_MS);
        }
    }

    private final Runnable emitMedia = new Runnable() {
        @Override
        public void run() {
            if (closed) return;
            Map<String, Object> snap = currentMedia;
            if (snap == null) {
                if (lastEmittedMedia != null) {
                    lastEmittedMedia = null;
                    events.add("tv.media", Json.fields("active", false, "state", "idle"));
                }
                return;
            }
            if (TvControl.mediaSignificantlyChanged(lastEmittedMedia, snap)) {
                lastEmittedMedia = snap;
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("active", true);
                ev.putAll(snap);
                events.add("tv.media", ev);
            }
        }
    };

    private static String firstMetaString(MediaMetadata md, String... keys) {
        if (md == null) return null;
        for (String key : keys) {
            CharSequence raw = md.getText(key);
            if (raw != null) {
                String clean = TvControl.sanitizeSingleLine(raw.toString(), TvControl.MAX_META_LEN);
                if (clean != null) return clean;
            }
        }
        return null;
    }

    private TvControl.Artwork extractArtwork(MediaMetadata md) {
        if (md == null) return null;
        for (String key : new String[]{
                MediaMetadata.METADATA_KEY_ALBUM_ART,
                MediaMetadata.METADATA_KEY_ART,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON}) {
            Bitmap candidate = md.getBitmap(key);
            if (candidate != null && !candidate.isRecycled()
                    && candidate.getWidth() > 0 && candidate.getHeight() > 0) {
                lastContentArtUri = null;
                return encodeArtwork(candidate, false);
            }
        }
        String uri = null;
        for (String key : new String[]{
                MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                MediaMetadata.METADATA_KEY_ART_URI,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI}) {
            String raw = md.getString(key);
            if (raw != null && raw.trim().toLowerCase(Locale.ROOT).startsWith("content://")) {
                uri = raw.trim();
                break;
            }
        }
        if (uri == null) {
            lastContentArtUri = null;
            return null;
        }
        if (uri.equals(lastContentArtUri)) return currentArtwork;
        lastContentArtUri = uri;
        Bitmap decoded = decodeContentArtwork(uri);
        return decoded == null ? null : encodeArtwork(decoded, true);
    }

    // Reads at most ARTWORK_CONTENT_MAX_READ bytes, then decodes with inSampleSize near ARTWORK_MAX_DIM.
    private Bitmap decodeContentArtwork(String uri) {
        byte[] data;
        try (InputStream in = ctx.getContentResolver().openInputStream(Uri.parse(uri))) {
            if (in == null) return null;
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) != -1) {
                if (buf.size() + n > TvControl.ARTWORK_CONTENT_MAX_READ) return null;
                buf.write(chunk, 0, n);
            }
            data = buf.toByteArray();
        } catch (IOException | RuntimeException e) {
            // Includes SecurityException when the app did not grant read access.
            return null;
        }
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
            opts.inSampleSize = 1;
            while (maxDim / (opts.inSampleSize * 2) >= TvControl.ARTWORK_MAX_DIM) opts.inSampleSize *= 2;
            Bitmap out = BitmapFactory.decodeByteArray(data, 0, data.length, opts);
            return out != null && out.getWidth() > 0 && out.getHeight() > 0 ? out : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static TvControl.Artwork encodeArtwork(Bitmap src, boolean ownsSrc) {
        Bitmap working = src;
        boolean ownsWorking = false;
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            int maxDim = Math.max(w, h);
            if (maxDim > TvControl.ARTWORK_MAX_DIM) {
                float scale = (float) TvControl.ARTWORK_MAX_DIM / (float) maxDim;
                int dstW = Math.max(1, Math.round(w * scale));
                int dstH = Math.max(1, Math.round(h * scale));
                working = Bitmap.createScaledBitmap(src, dstW, dstH, true);
                ownsWorking = working != src;
            }
            byte[] jpeg = null;
            for (int quality : ARTWORK_QUALITIES) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                if (!working.compress(Bitmap.CompressFormat.JPEG, quality, baos)) {
                    return null;
                }
                byte[] candidate = baos.toByteArray();
                if (candidate.length > 0 && candidate.length <= TvControl.ARTWORK_MAX_BYTES) {
                    jpeg = candidate;
                    break;
                }
            }
            if (jpeg == null) return null;
            return new TvControl.Artwork(jpeg, "image/jpeg", TvControl.sha256Hex16(jpeg));
        } catch (RuntimeException e) {
            return null;
        } finally {
            if (ownsWorking && working != null && !working.isRecycled()) {
                working.recycle();
            }
            if (ownsSrc && !src.isRecycled()) {
                src.recycle();
            }
        }
    }

    private static String extractHttpsArtworkUrl(MediaMetadata md) {
        if (md == null) return null;
        for (String key : new String[]{
                MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                MediaMetadata.METADATA_KEY_ART_URI,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI}) {
            String raw = md.getString(key);
            if (raw == null) continue;
            String trimmed = raw.trim();
            if (trimmed.toLowerCase(Locale.ROOT).startsWith("https://") && TvControl.validUri(trimmed)) {
                return trimmed;
            }
        }
        return null;
    }

    // ---- API methods (called on request threads) ----

    // A listener can have access while Android is still binding it. Older TVs may
    // only expose the connection. Never treat an unavailable permission API as denial.
    Map<String, Object> accessStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("usage_stats_supported", usageStatsSupported);
        out.put("usage_stats_allowed", usageStatsAllowed());
        out.put("notification_listener_supported", notificationListenerSupported);
        boolean connected = notificationListenerSupported && TvStateNotificationListener.isConnected();
        out.put("notification_listener_connected", connected);
        if (connected) {
            out.put("notification_listener_allowed", true);
        } else if (notificationListenerSupported && Build.VERSION.SDK_INT >= 27) {
            try {
                NotificationManager manager = ctx.getSystemService(NotificationManager.class);
                if (manager != null) out.put("notification_listener_allowed",
                        manager.isNotificationListenerAccessGranted(TvStateNotificationListener.component(ctx)));
            } catch (RuntimeException unavailable) { /* Report only what we know. */ }
        }
        return out;
    }

    boolean playbackInProgress() {
        Map<String,Object> snapshot = currentMedia;
        if (snapshot == null) return false;
        Object state = snapshot.get("state");
        return !"stopped".equals(state) && !"none".equals(state) && !"paused".equals(state);
    }

    // Only the existing optional session and foreground grants may supply these values.
    void refreshViewing(ViewingPolicy policy) {
        Map<String,Object> app = usageStatsAllowed() ? currentApp : null;
        Map<String,Object> media = notificationListenerSupported && TvStateNotificationListener.isConnected() ? currentMedia : null;
        String player = media == null ? null : (String)media.get("state");
        if (!"playing".equals(player) && !"paused".equals(player) && !"stopped".equals(player)) player = null;
        policy.nativeState(app == null ? null : (String)app.get("package"), player);
    }

    Map<String, Object> status() {
        Map<String, Object> out = accessStatus();
        Map<String, Object> appSnap = Boolean.TRUE.equals(out.get("usage_stats_allowed")) ? copyMap(currentApp) : null;
        Map<String, Object> mediaSnap = Boolean.TRUE.equals(out.get("notification_listener_connected")) ? copyMap(currentMedia) : null;
        out.put("app_launch_supported", appLaunchSupported);
        out.put("volume_fixed", audio != null && audio.isVolumeFixed());
        int volume = 0, volumeMax = 0;
        boolean silenced = false;
        if (audio != null) {
            try {
                int vol = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
                int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                boolean muted = Build.VERSION.SDK_INT >= 23 && audio.isStreamMute(AudioManager.STREAM_MUSIC);
                out.putAll(TvControl.musicVolumeStatus(vol, max, muted));
                volume = vol;
                volumeMax = max;
                silenced = muted;
            } catch (RuntimeException unavailable) { /* Report only what we know. */ }
        }
        out.putAll(TvControl.controlStatus(mediaSnap != null && canSeek, audio == null || audio.isVolumeFixed(),
                volume, volumeMax, silenced));
        out.put("navigation_supported", RemoteShortcutHost.supportedByBuildOrAddon(ctx));
        out.put("app", appSnap);
        out.put("media", mediaSnap);
        Map<String, Object> next = appSnap == null || !watchNextAllowed() ? null
                : WatchNext.pick(watchRows, (String) appSnap.get("package"), System.currentTimeMillis());
        if (next != null) out.put("watch_next", next);
        return out;
    }

    TvControl.Artwork artwork() {
        if (!notificationListenerSupported || !TvStateNotificationListener.isConnected()) return null;
        return currentArtwork;
    }

    List<Map<String, Object>> apps() {
        String selfPkg = ctx.getPackageName();
        Map<String, AppEntry> byPkg = new HashMap<>();
        collectApps(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), true, selfPkg, byPkg);
        collectApps(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), false, selfPkg, byPkg);
        List<AppEntry> sorted = new ArrayList<>(byPkg.values());
        sorted.sort(Comparator
                .comparing((AppEntry a) -> a.label.toLowerCase(Locale.ROOT))
                .thenComparing(a -> a.pkg));
        int limit = Math.min(sorted.size(), TvControl.MAX_APPS);
        List<Map<String, Object>> out = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            AppEntry e = sorted.get(i);
            out.add(Json.fields("package", e.pkg, "label", e.label, "leanback", e.leanback));
        }
        return out;
    }

    private void collectApps(Intent query, boolean leanback, String selfPkg, Map<String, AppEntry> byPkg) {
        List<ResolveInfo> resolved;
        try {
            resolved = pm.queryIntentActivities(query, 0);
        } catch (RuntimeException e) {
            return;
        }
        if (resolved == null) return;
        for (ResolveInfo ri : resolved) {
            if (ri == null || ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || pkg.isEmpty() || pkg.equals(selfPkg)) continue;
            AppEntry existing = byPkg.get(pkg);
            if (existing != null) {
                if (leanback) existing.leanback = true;
                continue;
            }
            CharSequence rawLabel = null;
            try {
                rawLabel = ri.loadLabel(pm);
            } catch (RuntimeException ignored) {}
            String label = rawLabel == null ? null
                    : TvControl.sanitizeSingleLine(rawLabel.toString(), TvControl.MAX_LABEL_LEN);
            if (label == null) label = TvControl.sanitizeSingleLine(pkg, TvControl.MAX_LABEL_LEN);
            if (label == null) continue;
            byPkg.put(pkg, new AppEntry(pkg, label, leanback));
        }
    }

    private static final class AppEntry {
        final String pkg;
        final String label;
        boolean leanback;

        AppEntry(String pkg, String label, boolean leanback) {
            this.pkg = pkg;
            this.label = label;
            this.leanback = leanback;
        }
    }

    Map<String, Object> launch(TvControl.LaunchRequest req) {
        if (!appLaunchSupported) throw new Api.Failure(409, "not available");
        if (Build.VERSION.SDK_INT >= 29 && !overlayAllowed.getAsBoolean()) {
            throw new Api.Failure(409, "overlay not allowed");
        }
        Intent intent;
        if (req.uri != null) {
            intent = new Intent(Intent.ACTION_VIEW, Uri.parse(req.uri));
            if (req.pkg != null) intent.setPackage(req.pkg);
        } else {
            intent = pm.getLeanbackLaunchIntentForPackage(req.pkg);
            if (intent == null) intent = pm.getLaunchIntentForPackage(req.pkg);
            if (intent == null) throw new Api.Failure(404, "app not found");
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ResolveInfo resolved = pm.resolveActivity(intent, 0);
        if (resolved == null || resolved.activityInfo == null) {
            throw new Api.Failure(404, "app not found");
        }
        String resolvedPkg = resolved.activityInfo.packageName;
        String component = resolvedPkg + "/" + resolved.activityInfo.name;
        try {
            // T01 Android 14 verdict: direct Context.startActivity works with SYSTEM_ALERT_WINDOW.
            ctx.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            throw new Api.Failure(404, "app not found");
        } catch (SecurityException e) {
            throw new Api.Failure(409, "not available");
        }
        return Json.fields("package", resolvedPkg, "component", component, "uri", req.uri);
    }

    Map<String, Object> media(TvControl.MediaRequest req) {
        String cmd = req.command;
        if ("home".equals(cmd) || "back".equals(cmd)) {
            if (!RemoteShortcutHost.supportedByBuildOrAddon(ctx)) throw new Api.Failure(404, "not available");
            int action = "home".equals(cmd)
                    ? AccessibilityService.GLOBAL_ACTION_HOME
                    : AccessibilityService.GLOBAL_ACTION_BACK;
            switch (RemoteShortcutHost.performNavigation(ctx, action)) {
                case OK: return Json.fields("command", cmd, "method", "accessibility", "confirmed", true);
                case DISCONNECTED: throw new Api.Failure(409, "shortcut off");
                case TIMEOUT: throw new Api.Failure(504, "navigation timeout");
                default: throw new Api.Failure(409, "navigation failed");
            }
        }
        if ("volume_up".equals(cmd) || "volume_down".equals(cmd) || "mute".equals(cmd)) {
            if (audio == null) throw new Api.Failure(503, "audio unavailable");
            int dir = "volume_up".equals(cmd)
                    ? AudioManager.ADJUST_RAISE
                    : "volume_down".equals(cmd)
                            ? AudioManager.ADJUST_LOWER
                            : AudioManager.ADJUST_TOGGLE_MUTE;
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI);
            return Json.fields("command", cmd, "method", "audio_manager", "confirmed", true, "volume_fixed", audio.isVolumeFixed());
        }
        if ("volume_set".equals(cmd)) return setVolume(req.value);
        if ("wake".equals(cmd)) {
            boolean on = screenOn.getAsBoolean();
            if (!on && (!overlayAllowed.getAsBoolean() || !WakeActivity.start(ctx))) throw new Api.Failure(409, "wake not supported");
            // Android turns the screen on a moment later. screen_on in the status tells.
            return Json.fields("command", cmd, "method", "activity", "confirmed", on);
        }
        if ("seek".equals(cmd)) return seek(req);

        // Only an untargeted command may fall back to a global media key.
        if (notificationListenerSupported && TvStateNotificationListener.isConnected()) {
            MediaController target = pickSession(activeControllers, req.pkg);
            if (target != null && tryTransportControl(target, cmd)) {
                return Json.fields("command", cmd, "method", "transport", "confirmed", true, "package", target.getPackageName());
            }
        }
        if (req.pkg != null) throw new Api.Failure(409, "media session unavailable");
        if (audio == null) throw new Api.Failure(503, "audio unavailable");
        int keyCode = mediaKeyCode(cmd);
        long now = SystemClock.uptimeMillis();
        audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
        // Android does not say whether a player took the key.
        return Json.fields("command", cmd, "method", "audio_manager", "confirmed", false, "package", req.pkg);
    }

    private static boolean seekable(PlaybackState state) {
        return state != null && (state.getActions() & PlaybackState.ACTION_SEEK_TO) != 0L;
    }

    private Map<String, Object> seek(TvControl.MediaRequest req) {
        if (notificationListenerSupported && TvStateNotificationListener.isConnected()) {
            MediaController target = pickSession(activeControllers, req.pkg);
            try {
                if (target != null && seekable(target.getPlaybackState())) {
                    target.getTransportControls().seekTo(req.value);
                    return Json.fields("command", req.command, "method", "transport", "confirmed", true,
                            "package", target.getPackageName());
                }
            } catch (RuntimeException gone) { /* The app closed its session. */ }
        }
        throw new Api.Failure(409, "seek not supported");
    }

    private Map<String, Object> setVolume(int level) {
        if (audio == null) throw new Api.Failure(503, "audio unavailable");
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (audio.isVolumeFixed() || max <= 0) throw new Api.Failure(409, "volume not supported");
        int step = TvControl.volumeStep(level, max);
        try {
            if (step > 0 && audio.isStreamMute(AudioManager.STREAM_MUSIC))
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, step, AudioManager.FLAG_SHOW_UI);
        } catch (RuntimeException refused) { throw new Api.Failure(409, "volume not changed"); }
        // Some boxes pass the volume to a TV or soundbar and keep their own.
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) != step) throw new Api.Failure(409, "volume not changed");
        return Json.fields("command", "volume_set", "method", "audio_manager", "confirmed", true,
                "volume_level", TvControl.volumeLevel(step, max));
    }

    private static boolean tryTransportControl(MediaController controller, String cmd) {
        try {
            return transportControl(controller, cmd);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean transportControl(MediaController controller, String cmd) {
        PlaybackState ps = controller.getPlaybackState();
        long actions = ps == null ? 0L : ps.getActions();
        MediaController.TransportControls tc = controller.getTransportControls();
        if (tc == null) return false;
        switch (cmd) {
            case "play":
                if (actions != 0L && (actions & (PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PLAY_PAUSE)) == 0L) {
                    return false;
                }
                tc.play();
                return true;
            case "pause":
                if (actions != 0L && (actions & (PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE)) == 0L) {
                    return false;
                }
                tc.pause();
                return true;
            case "play_pause": {
                boolean active = ps != null && (ps.getState() == PlaybackState.STATE_PLAYING
                        || ps.getState() == PlaybackState.STATE_BUFFERING);
                long needed = active
                        ? (PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE)
                        : (PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PLAY_PAUSE);
                if (actions != 0L && (actions & needed) == 0L) return false;
                if (active) tc.pause();
                else tc.play();
                return true;
            }
            case "stop":
                if (actions != 0L && (actions & PlaybackState.ACTION_STOP) == 0L) return false;
                tc.stop();
                return true;
            case "next":
                if (actions != 0L && (actions & PlaybackState.ACTION_SKIP_TO_NEXT) == 0L) return false;
                tc.skipToNext();
                return true;
            case "previous":
                if (actions != 0L && (actions & PlaybackState.ACTION_SKIP_TO_PREVIOUS) == 0L) return false;
                tc.skipToPrevious();
                return true;
            default:
                return false;
        }
    }

    private static int mediaKeyCode(String cmd) {
        switch (cmd) {
            case "play": return KeyEvent.KEYCODE_MEDIA_PLAY;
            case "pause": return KeyEvent.KEYCODE_MEDIA_PAUSE;
            case "play_pause": return KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
            case "stop": return KeyEvent.KEYCODE_MEDIA_STOP;
            case "next": return KeyEvent.KEYCODE_MEDIA_NEXT;
            case "previous": return KeyEvent.KEYCODE_MEDIA_PREVIOUS;
            default: throw new Api.Failure(400, "bad command");
        }
    }

    private static Map<String, Object> copyMap(Map<String, Object> map) {
        return map == null ? null : new LinkedHashMap<>(map);
    }

    void close() {
        closed = true;
        TvStateNotificationListener.setOnChange(null);
        currentArtwork = null;
        lastContentArtUri = null;
        if (handler != null) {
            handler.removeCallbacks(pollApp);
            handler.removeCallbacks(emitMedia);
            handler.post(() -> {
                if (sessionListenerRegistered && mediaSessions != null) {
                    try {
                        mediaSessions.removeOnActiveSessionsChangedListener(sessionsListener);
                    } catch (RuntimeException ignored) {}
                    sessionListenerRegistered = false;
                }
                for (Map.Entry<MediaController, MediaController.Callback> entry : controllerCallbacks.entrySet()) {
                    try {
                        entry.getKey().unregisterCallback(entry.getValue());
                    } catch (RuntimeException ignored) {}
                }
                controllerCallbacks.clear();
                trackedControllers.clear();
                activeControllers = Collections.emptyList();
            });
        }
        if (thread != null) {
            thread.quitSafely();
        }
    }
}
