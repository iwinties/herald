package co.tbrkr.herald;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.media.VolumeShaper;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import java.security.SecureRandom;
import java.util.UUID;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.util.concurrent.TimeUnit;

/**
 * Herald: a foreground service that listens on TCP port 7979 (Herald HTTPS API 2),
 * keeps the speech clips Home Assistant pushes to it (ClipStore) and plays them, turns text
 * into speech with the on-device engine, or plays a recording sent with the request (a voice
 * note), all the same way. Jobs run one after another: chime, 200 ms, then the voice with a
 * 150 ms fade-in, on the output the request asked for. Only duck-enabled jobs request transient audio focus. Card image URLs are fetched on image workers. On a sleeping box
 * the system pauses every player right after it starts; ours ignore that pause (ClipPlayer,
 * ChimeTrack) and the service ends playback only with release(). With the TV off it first
 * unmutes the speaker (wakeSpeaker). PLAN-20261125-herald-v1.
 */
public class HeraldService extends Service implements Backend {
    static final String TAG = "Herald";
    static final String VERSION = "0.15.0";
    /** Name prefix of a voice note's temporary file in getCacheDir(). */
    static final String VOICE_PREFIX = "voice-";
    static final int RATE = 22050;
    static final int CLIP_CAP = 200;
    static final int READ_TIMEOUT_MS = 10000;
    static final int MAX_CONNECTIONS = 16;
    static final long PLAY_TIMEOUT_MS = 60000;
    static final long SYNTH_TIMEOUT_MS = 30000;
    static final long WAKE_MS = 90000;
    static final long PAUSE_MS = 200;
    /** A speech engine that has not finished starting for this long may be replaced. */
    static final long ENGINE_START_MS = 10000;

    private static final AudioAttributes VOICE = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build();
    private static final AudioAttributes CHIME = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build();
    private static final VolumeShaper.Configuration FADE_IN = new VolumeShaper.Configuration.Builder()
            .setDuration(150)
            .setCurve(new float[] {0f, 1f}, new float[] {0f, 1f})
            .setInterpolatorType(VolumeShaper.Configuration.INTERPOLATOR_TYPE_LINEAR)
            .build();

    /**
     * A MediaPlayer that ignores pause(). A sleeping box pauses every player a few milliseconds
     * after it starts (the Herald never pauses its own players), so without this nothing is
     * heard with the TV off.
     */
    static final class ClipPlayer extends MediaPlayer {
        @Override public void pause() {
            Log.i(TAG, "ignored a pause of the clip player");
        }
    }

    /** A static AudioTrack that ignores pause(), for the same reason as ClipPlayer. */
    static final class ChimeTrack extends AudioTrack {
        ChimeTrack(AudioAttributes attributes, AudioFormat format, int bufferSizeInBytes) {
            super(attributes, format, bufferSizeInBytes, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE);
        }

        @Override public void pause() {
            Log.i(TAG, "ignored a pause of the chime");
        }
    }

    /**
     * One announcement: a cached clip (key), text made into a temporary WAV (speech), or a
     * voice note in a temporary file (recording).
     */
    private static final class Job {
        final AnnounceSpec spec;
        final String id, output;
        final SpokenCards.JobCard spoken;
        /** Keeps the announcement card's camera keys from retiring before the card can show. */
        final WebRtcSessions.Claim cameras;
        Long voiceAt;
        final long accepted = SystemClock.elapsedRealtime();
        long chimeMs, voiceMs, playbackDeadline;
        final File speech, recording;
        final int level;
        final float volume;
        final AudioDeviceInfo device;
        final CountDownLatch synthesized = new CountDownLatch(1);
        final CountDownLatch end = new CountDownLatch(1);
        final CountDownLatch finished = new CountDownLatch(1);
        volatile CountDownLatch clipEnd;
        volatile String error;
        volatile boolean cancelled;
        FutureTask<byte[]> fetch;
        long audioHoldOrder = -1;
        boolean reported;

        Job(AnnounceSpec spec, String id, String output, AudioDeviceInfo device, int level,
                File speechDir, File cacheDir, SpokenCards.JobCard spoken) {
            this.spoken = spoken;
            this.spec = spec;
            cameras = spec.cameras == null ? null : spec.cameras.hold();
            this.id = id;
            this.output = output;
            this.device = device;
            this.level = level;
            volume = level / 100f;
            speech = spec.text == null ? null : new File(speechDir, id + ".wav");
            recording = spec.audio == null && spec.url == null ? null : new File(cacheDir, VOICE_PREFIX + id);
        }

        long elapsed() { return SystemClock.elapsedRealtime() - accepted; }
    }

    private final AudioQueue<Job> queue = new AudioQueue<>();
    private final Object enqueue = new Object();
    private final Semaphore fetchSlot = new Semaphore(1);
    private RequestIds requestIds;
    private final Map<String, Job> synthesizing = new ConcurrentHashMap<String, Job>();
    private final Semaphore connections = new Semaphore(MAX_CONNECTIONS);
    private final Object engineLock = new Object();
    private final Set<String> failedTtsEngines = new LinkedHashSet<>(); // guarded by engineLock
    private String ttsEnginePackage;   // guarded by engineLock
    private TextToSpeech tts;          // guarded by engineLock
    private int engineGeneration;      // guarded by engineLock
    private long engineStarted;        // guarded by engineLock
    private boolean enginePending;     // guarded by engineLock
    private volatile boolean ttsReady;
    private volatile String last = "none";
    private volatile boolean running;
    private volatile boolean playChecked;
    volatile Runnable showcaseInterrupted;
    ShowcasePolicy showcase;
    UsageReporter usage;

    UsageReporter.Snapshot usageSnapshot() {
        boolean fireTv = getPackageManager().hasSystemFeature("amazon.hardware.fire_tv")
                || (Build.MANUFACTURER != null && Build.MANUFACTURER.toLowerCase(java.util.Locale.ROOT).contains("amazon"));
        String platform = UsageReporter.detectPlatform(fireTv, Build.MANUFACTURER);
        String tier = entitlements != null && entitlements.isPro() ? "pro" : "free";
        String osMajor = UsageReporter.formatOsMajor(fireTv, Build.VERSION.SDK_INT, Build.VERSION.RELEASE);
        boolean hasHa = false, hasCompanion = false;
        if (auth != null) {
            for (Auth.Client c : auth.localClients()) {
                if (c.role == Auth.Role.ADMIN) hasHa = true;
                else hasCompanion = true;
            }
        }
        boolean hasStandalone = compatPort > 0
                || (settings != null && (Boolean.TRUE.equals(settings.mqttPrivate().get("enabled"))
                || Boolean.TRUE.equals(settings.ntfyPrivate().get("enabled"))));
        String pairing = UsageReporter.detectPairingMode(hasHa, hasCompanion, hasStandalone);
        String camCap = "webrtc";
        return new UsageReporter.Snapshot(platform, VERSION, edition(), tier, osMajor, Build.MANUFACTURER, pairing, camCap);
    }

    void recordUsageFeature(String feature) {
        if (usage == null || !usage.isEnabled()) return;
        long now = System.currentTimeMillis() / 1000L;
        UsageReporter.Snapshot snap = usageSnapshot();
        main.post(() -> { if (usage != null) usage.recordRealActivity(feature, snap, now); });
    }

    void interruptShowcase() {
        Runnable stop = showcaseInterrupted;
        if (stop == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) stop.run();
        else main.post(stop);
    }

    void realSurfaceRendered() {
        // Never perform filesystem I/O under the board lock.
        long now = System.currentTimeMillis() / 1000L;
        String detectedFeature = detectActiveCardFeature();
        UsageReporter.Snapshot snap = usage != null && usage.isEnabled() ? usageSnapshot() : null;
        main.post(() -> {
            if (showcase != null) showcase.rendered(now);
            if (usage != null && snap != null) usage.recordRealActivity(detectedFeature, snap, now);
        });
    }

    private String detectActiveCardFeature() {
        try {
            if (overlay != null && overlay.cards != null) {
                List<CardBoard.Entry> showing = overlay.cards.showing();
                if (!showing.isEmpty()) {
                    CardSpec s = showing.get(0).spec;
                    if (s.wall != null && !s.wall.isEmpty()) return "camera_wall";
                    if (s.video != null) return "camera_alert";
                    if (s.owner != null && !s.owner.isEmpty()) return "phone_forward";
                    if (s.requestedLook != null && !s.requestedLook.isEmpty() && !Entitlements.FREE_LOOKS.contains(s.requestedLook)) return "custom_look";
                }
            }
        } catch (RuntimeException ignored) { }
        return null;
    }

    boolean previewInterrupted() {
        return (overlay != null && overlay.cards.interruptsSettings()) || pairingVisible() || audioBusy() || soundPlaying();
    }

    boolean clearForShowcase() {
        try {
            synchronized (listenerLock) {
                if (!running || server == null || server.isClosed() || portConflict != 0) return false;
            }
            return !policyWarning && playChecked && entitlements.knownFree()
                    && overlay != null && overlayAllowed() && !previewInterrupted()
                    && screenOn() && audio != null && !audio.isMusicActive()
                    && (tvState == null || !tvState.playbackInProgress())
                    && auth.tvCode() == null && auth.pairedName() == null && !auth.localClients().isEmpty()
                    && api != null && phoneLooks().current() == null;
        } catch (RuntimeException uncertain) { return false; }
    }
    private final Object listenerLock = new Object();
    private ServerSocket server, compatServer;
    private Compat compat;
    private int compatPort; // zero while disabled; guarded by listenerLock
    private long compatRevision;
    private volatile String compatStatus = "off";
    private volatile int listenerPort;
    private volatile TlsIdentity tlsIdentity;
    private volatile boolean tlsUnavailable;
    private volatile int portConflict;
    private volatile int suggestedPort;
    private final AtomicInteger tlsFailures = new AtomicInteger();
    private int listenerRevision;
    private Entitlements entitlements;
    private Settings settings;
    private ClipStore clips;
    private File speechDir;
    private short[] chimePcm;
    private PowerManager power;
    private PowerManager.WakeLock wake;
    private AudioManager audio;
    private final SoundDecision sound = new SoundDecision(SystemClock.elapsedRealtime());
    private HandlerThread soundThread;
    private Handler soundHandler;
    private TvState tvState;
    private Handler main;
    private Thread worker;

    private static volatile HeraldService instance;
    private SharedPreferences prefs;
    private PairingWindow pairingWindow;
    private Overlay overlay;
    private Auth auth;
    private CameraProfiles cameraProfiles;
    private CameraDiscovery cameraDiscovery;
    private Discovery discovery;
    private volatile String advertisedName;
    private MqttLink mqtt;
    private NtfyLink ntfy;
    private AncsBridge ancs;
    private AwayInbox awayInbox;
    private AwayLink awayLink;
    private int awayTickHalf;

    String ntfyStatus() { return ntfy.status(); }
    boolean awayVisible() { return awayInbox != null && awayInbox.visible(); }
    String awayState() { return awayInbox == null ? "off" : awayInbox.state(); }
    void turnOffAway(Runnable onDone) {
        if (awayInbox == null) {
            if (onDone != null) onDone.run();
            return;
        }
        Thread t = new Thread(() -> {
            try {
                awayInbox.setEnabled(false);
            } catch (RuntimeException failed) {
                Log.w(TAG, "away: turn off failed " + failed.getClass().getSimpleName());
            } finally {
                if (onDone != null) onDone.run();
            }
        }, "herald-away-off");
        t.setDaemon(true);
        t.start();
    }
    private ChipBoard chips;
    private String deviceId;
    private Api api;
    private EventLog events;
    private MediaDiagnostics mediaDiagnostics;
    private MediaDiagnostics.ProbeGate diagnosticsProbeGate;

    MediaDiagnostics mediaDiagnostics() { return mediaDiagnostics; }

    boolean canOpenHud() { return overlay != null && overlay.cards.canOpenHud(); }

    void openHud() { overlay.cards.setHud(true); }

    String viewingLabel(String key) {
        int id = getResources().getIdentifier("view_" + key, "string", getPackageName());
        return id == 0 ? key : getString(id);
    }

    ViewingEditor viewingEditor() { return new ViewingEditor(overlay.cards, auth, this::viewingLabel); }

    TourEditor tourEditor() { return new TourEditor(overlay.cards); }

    CameraTours cameraTours() { return overlay.cards.tours(); }

    void onClientRemoved() {
        if (overlay != null) overlay.cards.tick();
    }

    /** Opens or closes the HUD atomically: true when it opened. Throws Api.Failure(409) when blocked. */
    boolean toggleHud() {
        boolean shown = overlay != null && overlay.cards.toggleHud();
        if (shown) recordUsageFeature("quick_controls");
        return shown;
    }

    /** A learned key or remote mapper for the camera: goes to the one on screen, or opens the HUD without one. */
    void cameraKey() {
        if (overlay == null) return;
        try { overlay.cards.cameraKey(); }
        catch (Api.Failure unavailable) { /* pairing, a denied overlay or an empty HUD */ }
    }

    CardSpec parkedMonitor() { return overlay.cards.parkedMonitor(); }

    /** The parked monitor's card id, or null (PLAN-20261215-remote-keys-addon T02). */
    String parkedMonitorKey() {
        CardSpec parked = overlay == null ? null : overlay.cards.parkedMonitor();
        return parked == null ? null : parked.id;
    }

    boolean focusParkedMonitor(CardSpec expected) {
        synchronized (overlay.cards) {
            if (expected == null || !overlayAllowed() || overlay.cards.parkedMonitor() != expected) return false;
            try { overlay.cards.focusMonitor(expected.id); return true; }
            catch (Api.Failure unavailable) { return false; }
        }
    }

    /** Focuses the parked monitor only when it is still the card the add-on saw (PLAN-20261215-remote-keys-addon T03). */
    boolean focusParkedMonitorById(String id) {
        if (id == null || overlay == null) return false;
        synchronized (overlay.cards) {
            CardSpec parked = overlay.cards.parkedMonitor();
            if (parked == null || !id.equals(parked.id) || !overlayAllowed()) return false;
            try { overlay.cards.focusMonitor(parked.id); return true; }
            catch (Api.Failure unavailable) { return false; }
        }
    }

    static HeraldService instance() { return instance; }
    static final String STOP = "co.tbrkr.herald.action.STOP";
    // Requests, service lifecycle and Setup run on this process's main thread.
    static boolean startPending, startRefused;
    String startCause;
    private Map<String,Object> pendingStop;

    /** Fixed vocabulary for Android's process exit reasons (PLAN-20261201-keep-receiving). */
    static String exitReason(int reason) {
        switch (reason) {
            case android.app.ApplicationExitInfo.REASON_EXIT_SELF: return "exited";
            case android.app.ApplicationExitInfo.REASON_SIGNALED: return "killed by system";
            case android.app.ApplicationExitInfo.REASON_LOW_MEMORY: return "low memory";
            case android.app.ApplicationExitInfo.REASON_CRASH: return "crash";
            case android.app.ApplicationExitInfo.REASON_CRASH_NATIVE: return "native crash";
            case android.app.ApplicationExitInfo.REASON_ANR: return "not responding";
            case android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "init failure";
            case android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "permission change";
            case android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "resources";
            case android.app.ApplicationExitInfo.REASON_USER_REQUESTED: return "force stopped";
            case android.app.ApplicationExitInfo.REASON_USER_STOPPED: return "stopped by user";
            case android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "dependency died";
            case android.app.ApplicationExitInfo.REASON_OTHER: return "other";
            case android.app.ApplicationExitInfo.REASON_FREEZER: return "frozen";
            case android.app.ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE: return "package changed";
            case android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED: return "package updated";
            default: return "unknown";
        }
    }
    private boolean screenRegistered;

    static boolean readPlayBuildFlag(Context c) {
        try {
            android.content.pm.ApplicationInfo info = c.getPackageManager()
                    .getApplicationInfo(c.getPackageName(), android.content.pm.PackageManager.GET_META_DATA);
            return info.metaData != null && info.metaData.getBoolean(Entitlements.PLAY_BUILD_META, false);
        } catch (Exception ignored) {
            return false;
        }
    }

    static boolean isShortcutDeclared(Context c) {
        try {
            c.getPackageManager().getServiceInfo(
                    new android.content.ComponentName(c, MonitorShortcut.class),
                    android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS);
            return true;
        } catch (android.content.pm.PackageManager.NameNotFoundException standardEdition) {
            return false;
        }
    }

    static String detectEdition(Context c) {
        if (Entitlements.isPlayBuild() || readPlayBuildFlag(c)) return "play";
        return isShortcutDeclared(c) ? "remote_shortcut" : "standard";
    }

    @Override public String edition() {
        return detectEdition(this);
    }

    /** The Remote shortcut edition, or any edition with the Herald Remote Keys add-on installed. */
    @Override public boolean remoteKeysSupported() {
        return RemoteShortcutHost.supportedByBuildOrAddon(this);
    }

    /** Lets a running Herald Remote Keys add-on reconnect now instead of at its next retry. */
    private void wakeRemoteKeys() {
        if (!RemoteBridgeHost.isAddonInstalled(this)) return;
        try {
            sendBroadcast(new Intent(RemoteBridgeContract.ACTION_BRIDGE_WAKE).setPackage(RemoteBridgeContract.ADDON_PACKAGE),
                    RemoteBridgeContract.PERMISSION_BRIDGE);
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "remote keys: could not wake the add-on", unavailable);
        }
    }

    @Override public boolean animatedGifSupported() {
        return android.os.Build.VERSION.SDK_INT >= 28;
    }

    @Override public String videoDecoder() {
        return settings == null ? "auto" : settings.videoDecoder();
    }

    private static FreePolicy verifiedPolicy;
    static volatile boolean policyWarning;

    static synchronized FreePolicy readPolicy(Context c) throws java.io.IOException {
        SharedPreferences p = c.getSharedPreferences("herald", MODE_PRIVATE);
        File dir = c.getFilesDir();
        try {
            FreePolicy result = FreePolicy.resolve(FreePolicy.disk(dir),
                    () -> FreePolicy.initialized(p.getString("device_id", null), p.getString("auth", null),
                            p.getString("settings", null), new File(dir, "chips.json")), verifiedPolicy);
            policyWarning = result.repair;
            if (!result.repair) verifiedPolicy = result;
            return result;
        } catch (java.io.IOException e) {
            policyWarning = true;
            throw e;
        }
    }

    static boolean receiving(Context c) {
        SharedPreferences p = c.getSharedPreferences("herald", MODE_PRIVATE);
        Boolean stored = p.contains("receiving") ? p.getBoolean("receiving", false) : null;
        boolean on = Setup.resolveReceiving(stored, p.contains("device_id"), p.contains("auth"), p.contains("settings"));
        if (stored == null) p.edit().putBoolean("receiving", on).commit();
        return on;
    }

    static boolean tryStart(Context c, String cause) {
        try {
            c.startForegroundService(new Intent(c, HeraldService.class).putExtra("cause", cause));
            startPending = instance == null;
            startRefused = false;
            return true;
        } catch (IllegalStateException e) {
            Log.w(TAG, "start refused", e);
            startPending = false;
            startRefused = true;
            return false;
        }
    }

    static boolean requestStart(Context c, boolean before, String cause) {
        SharedPreferences p = c.getSharedPreferences("herald", MODE_PRIVATE);
        p.edit().putBoolean("receiving", true).commit();
        if (tryStart(c, cause)) return true;
        p.edit().putBoolean("receiving", Setup.afterStart(before, true)).commit();
        return false;
    }

    static boolean armBootstrap(Context context, String hashHex, String nonceHex, int ttlSeconds, String boundClient) {
        HeraldService svc = instance;
        if (svc == null || !svc.running) return false;
        Auth current = svc.auth;
        if (current == null) return false;
        boolean armed = current.armBootstrap(hashHex, nonceHex, ttlSeconds, boundClient);
        if (armed) Log.i(TAG, "bootstrap pairing armed");
        return armed;
    }

    Auth auth() { return auth; }
    PhoneLooks phoneLooks() { return api.phoneLooks; }
    Settings settings() { return settings; }
    Entitlements entitlements() { return entitlements; }
    @Override public EventLog events() { return events; }
    String deviceId() { return deviceId; }
    @Override public String certSha256() {
        TlsIdentity identity = tlsIdentity;
        return identity == null ? "" : identity.fingerprint();
    }
    @Override public String pinSha256() {
        TlsIdentity identity = tlsIdentity;
        return identity == null ? "" : identity.pin();
    }
    @Override public int tlsFailures() { return tlsFailures.get(); }
    String assignedName() { return discovery.assignedName(); }
    int portConflict() { return portConflict; }
    int suggestedPort() { return suggestedPort; }

    private static boolean portFree(int port) {
        try (ServerSocket probe = new ServerSocket()) {
            probe.bind(new InetSocketAddress(port));
            return true;
        } catch (IOException taken) {
            return false;
        }
    }

    void changeSettings(Map<String,Object> patch) {
        boolean dndChanged;
        synchronized (settings) {
            int before = settings.port();
            boolean dndBefore = Boolean.TRUE.equals(settings.display().get("dnd"));
            settings.put(patch);
            dndChanged = dndBefore != Boolean.TRUE.equals(settings.display().get("dnd"));
            if (before != settings.port()) rebind(settings.revision(), settings.port());
        }
        if (dndChanged && overlay != null) overlay.cards.tick();
    }

    Map<String,Object> command(String name, byte[] payload) {
        return MqttTopics.run(name, payload, this, settings, overlay.cards, chips, requestIds);
    }

    String mqttState() {
        Map<String,Object> state = overlay.cards.status();
        state.put("screen_on", screenOn());
        state.put("overlay_allowed", overlayAllowed());
        state.put("sound_playing", soundPlaying());
        return Json.stringify(state);
    }

    long quietSeconds() {
        synchronized (sound) { return sound.quietSeconds(SystemClock.elapsedRealtime()); }
    }

    private void refreshDiscovery() {
        synchronized (listenerLock) {
            int bound = server == null || server.isClosed() ? 0 : server.getLocalPort();
            discovery.advertise(advertisedName, bound);
        }
    }

    // Signed monotonic timestamp, positive for wake and negative for sleep. Zero until a broadcast.
    private volatile long lastScreenChange;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            auth.expire();
            boolean on = Intent.ACTION_SCREEN_ON.equals(intent.getAction());
            lastScreenChange = on ? SystemClock.elapsedRealtime() : -SystemClock.elapsedRealtime();
            events.add("screen", Json.fields("on", on));
            overlay.cards.screen(on);
            if (on && awayInbox != null) awayInbox.onScreenOn();
            if (tvState != null) tvState.onScreenChanged(on);
        }
    };

    private final UtteranceProgressListener progress = new UtteranceProgressListener() {
        @Override public void onStart(String id) {}
        @Override public void onDone(String id) { synthesized(id, null); }
        @Override public void onError(String id) { synthesized(id, "failed"); }
        @Override public void onError(String id, int code) { synthesized(id, "code " + code); }
        @Override public void onStop(String id, boolean interrupted) { synthesized(id, "stopped"); }
    };

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        DecoderPolicy.prime();
        prefs = getSharedPreferences("herald", MODE_PRIVATE);
        startPending = false;
        try {
            goForeground();
        } catch (RuntimeException e) {
            Log.e(TAG, "could not start in the foreground", e);
            prefs.edit().putBoolean("start_error", true).commit();
            stopSelf();
            return;
        }
        FreePolicy policy;
        try {
            policy = readPolicy(this);
            if (policy.repair && !prefs.contains("device_id"))
                throw new java.io.IOException("Identity creation requires storage");
        } catch (java.io.IOException unavailable) {
            Log.w(TAG, "Could not open local allowances. Retry setup when storage is available.");
            prefs.edit().putBoolean("start_error", true).commit();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }
        boolean on = receiving(this);
        prefs.edit().remove("start_error").commit();
        if (!on) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }
        if (prefs.getBoolean("service_running", false)) {
            String reason = "stopped unexpectedly";
            long at = System.currentTimeMillis() / 1000;
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    long since = prefs.getLong("service_started_at", 0);
                    for (android.app.ApplicationExitInfo e : getSystemService(android.app.ActivityManager.class)
                            .getHistoricalProcessExitReasons(getPackageName(), 0, 5)) {
                        if (e.getTimestamp() < since) continue;
                        reason = exitReason(e.getReason());
                        at = e.getTimestamp() / 1000;
                        break;
                    }
                } catch (RuntimeException unavailable) { /* keep the generic reason */ }
            }
            pendingStop = Json.fields("reason", reason, "at", at);
        }
        prefs.edit().putBoolean("service_running", true).putLong("service_started_at", System.currentTimeMillis()).commit();
        Watchdog.schedule(this);
        main = new Handler(Looper.getMainLooper());
        power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "herald:job");
        wake.setReferenceCounted(false);
        clips = new ClipStore(new File(getCacheDir(), "clips"), CLIP_CAP);
        speechDir = new File(getCacheDir(), "speech");
        File[] leftovers = speechDir.listFiles();
        if (leftovers != null) for (File f : leftovers) f.delete();
        File[] notes = getCacheDir().listFiles((dir, name) -> name.startsWith(VOICE_PREFIX));
        if (notes != null) for (File f : notes) f.delete();
        requestIds = new RequestIds(new File(getFilesDir(), "request-ids.json"), System::currentTimeMillis);
        chimePcm = Chime.pcm(RATE);
        String id = prefs.getString("device_id", null);
        if (id == null) {
            id = UUID.randomUUID().toString();
            if (!prefs.edit().putString("device_id", id).commit()) throw new IllegalStateException("device id write failed");
        }
        deviceId = id;
        discovery = new Discovery(getSystemService(android.net.nsd.NsdManager.class), main, id);
        String name = android.provider.Settings.Global.getString(getContentResolver(), android.provider.Settings.Global.DEVICE_NAME);
        SecureRandom random = new SecureRandom();
        events = new EventLog(System::currentTimeMillis, random);
        cameraProfiles = new CameraProfiles(prefs.getString("companion_cameras", null), json -> {
            if (!prefs.edit().putString("companion_cameras", json).commit()) throw new Api.Failure(500, "camera storage failed");
        });
        cameraDiscovery = new CameraDiscovery(new CameraNet(this), cameraProfiles::hosts);
        auth = Auth.fromJson(prefs.getString("auth", null), this, events, System::currentTimeMillis, random);
        pairingWindow = new PairingWindow(this);
        String rawStoredSettings = prefs.getString("settings", null);
        String defaultName = name == null || name.isEmpty() ? Build.MODEL : name;
        java.util.function.Consumer<String> persistSettings = json -> {
            if (!prefs.edit().putString("settings", json).commit()) throw new Api.Failure(500, "settings store failed");
            Map<String,Object> doc = Json.parse(json);
            configureCompat(doc);
            if (ntfy != null) ntfy.configure(Settings.object(doc.get("ntfy"), "ntfy"));
            if (mqtt != null) mqtt.configure(Settings.object(doc.get("mqtt"), "mqtt"));
            if (ancs != null) ancs.configure(Boolean.TRUE.equals(Settings.object(doc.get("ancs"), "ancs").get("enabled")));
            if (awayLink != null) awayLink.onSettingsChanged();
            advertisedName = (String)Settings.object(doc.get("device"), "device").get("name");
            refreshDiscovery();
        };
        try {
            settings = new Settings(defaultName, rawStoredSettings, persistSettings, events);
        } catch (RuntimeException badSettings) {
            String detail = badSettings instanceof Settings.Invalid ? ((Settings.Invalid) badSettings).field : badSettings.getMessage();
            Log.w(TAG, "settings: stored document invalid (" + detail + "); backing up and falling back to defaults");
            if (rawStoredSettings != null) prefs.edit().putString("settings_backup", rawStoredSettings).apply();
            settings = new Settings(defaultName, null, persistSettings, events);
        }
        if (settings.discardedStored()) {
            if (rawStoredSettings != null) {
                prefs.edit().putString("settings_backup", rawStoredSettings).apply();
            }
            Log.w(TAG, "settings: backed up and replaced unreadable or unsupported stored document");
        }
        listenerPort = settings.port();
        advertisedName = settings.name();
        Entitlements.setPlayBuild(readPlayBuildFlag(this));
        entitlements = new Entitlements(new File(getFilesDir(), "license.token"), null, policy);
        showcase = ShowcasePolicy.open(getFilesDir());
        usage = UsageReporter.open(getFilesDir());
        entitlements.setOnChange(() -> {
            interruptShowcase();
            events.add("license.changed", entitlements.status());
            // Pro decides which learned keys run and downgrades running tours on expiry.
            main.post(() -> {
                if (overlay != null) overlay.cards.tick();
                RemoteShortcutHost.keysChanged(this);
            });
        });
        playChecked = !Entitlements.isPlayBuild() || entitlements.isDeactivated();
        PlayActivation.reconcile(this, entitlements, o -> interruptShowcase(), () -> playChecked = true);
        loadRemoteKeys();
        settings.setEntitlements(entitlements);
        chips = new ChipBoard(new File(getFilesDir(), "chips.json"), System::currentTimeMillis,
                settings::hasLook, settings::migratedLook, settings::resolveExternalLookId);
        if (chips.discardedStored()) Log.w(TAG, "chips: discarded unreadable stored chip entries");
        chips.setEntitlements(entitlements);
        if (!settings.migratedLookIds().isEmpty()) {
            Log.i(TAG, "settings: migrated colliding custom look IDs " + settings.migratedLookIds());
            settings.persistMigration();
        }
        ImageStore images = new ImageStore(new File(getCacheDir(), "images"), Overlay::decodes);
        WebRtcSessions.reset(); // A new receiver run: no camera keys from a previous board survive.
        WebViewInfo wv = inspectWebView();
        String primaryAbi = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0] : null;
        mediaDiagnostics = new MediaDiagnostics(SystemClock::elapsedRealtime,
                MediaDiagnostics.platform("android",
                        MediaDiagnostics.normalizeAndroidRelease(Build.VERSION.RELEASE),
                        Build.VERSION.SDK_INT,
                        MediaDiagnostics.normalizeArch(primaryAbi),
                        edition(),
                        wv.available,
                        wv.major,
                        java.util.Arrays.asList("TextureView", "WebView", "ImageView")),
                DecoderPolicy::codecSummary);
        diagnosticsProbeGate = new MediaDiagnostics.ProbeGate(mediaDiagnostics, SystemClock::elapsedRealtime);
        overlay = new Overlay(this, settings, events, chips, images);
        pairingWindow.setOnChanged(overlay::changed);
        api = new Api(this, auth, events, settings, this::rebind, id, Build.MODEL, VERSION, overlay.cards, chips, images, requestIds, entitlements);
        File awayFile = new File(getFilesDir(), "away.json");
        AwayInbox.Store awayStore = new AwayInbox.Store() {
            @Override public String load() {
                if (!awayFile.exists()) return null;
                try {
                    byte[] bytes = java.nio.file.Files.readAllBytes(awayFile.toPath());
                    return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                } catch (IOException | RuntimeException unreadable) {
                    Log.w(TAG, "away: unreadable store put aside (" + unreadable.getClass().getSimpleName() + ")");
                    putAside();
                    return null;
                }
            }
            @Override public void putAside() {
                if (!awayFile.exists()) return;
                File aside = new File(getFilesDir(), "away.json.corrupt");
                aside.delete();
                if (!awayFile.renameTo(aside)) awayFile.delete();
            }
            @Override public synchronized void save(String json) throws IOException {
                File tmp = File.createTempFile("away-", ".tmp", getFilesDir());
                try {
                    try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                        fos.write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        fos.getFD().sync();
                    }
                    if (!tmp.renameTo(awayFile)) {
                        throw new IOException("away store rename failed");
                    }
                } finally {
                    if (tmp.exists()) tmp.delete();
                }
            }
        };
        awayInbox = new AwayInbox(overlay.cards, auth, awayStore, () -> System.currentTimeMillis() / 1000L,
                this::screenOn, settings::name, () -> AwayLink.serverFrom(settings.away()), AwayKeys::forServer,
                msg -> Log.w(TAG, msg), true);
        awayLink = new AwayLink(awayInbox, settings::away, () -> System.currentTimeMillis() / 1000L, msg -> Log.i(TAG, msg));
        awayInbox.setSender(awayLink);
        awayInbox.setRunner(api.companion::handleAway);
        overlay.cards.setAway(awayInbox);
        auth.setOnRemoved(awayInbox::onClientRemoved);
        api.attachAway(awayInbox, awayLink);
        overlay.cards.viewingLabels(this::viewingLabel);
        overlay.cards.installViewing(new ViewingPolicy(FreePolicy.disk(getFilesDir(), ViewingPolicy.FILE, 65536),
                entitlements, settings::hasCategory, SystemClock::elapsedRealtime, ViewingPolicy::wallMinute, events), auth);
        overlay.cards.installTours(new CameraTours(FreePolicy.disk(getFilesDir(), CameraTours.FILE, 65536),
                entitlements, () -> cameraProfiles, settings, SystemClock::elapsedRealtime, events), auth);
        cameraProfiles.setOnRemoved(key -> overlay.cards.onCameraRemoved(key));
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenReceiver, filter);
        screenRegistered = true;
        running = true;
        if (usage != null && usage.isEnabled()) {
            usage.recordSetupComplete(usageSnapshot(), System.currentTimeMillis() / 1000L);
        }
        mqtt = new MqttLink(this, prefs, events, id, settings.mqttPrivate());
        ntfy = new NtfyLink(getSharedPreferences("ntfy", MODE_PRIVATE), settings, doc -> {
            CardSpec spec = Ntfy.prepareCard(doc, settings);
            if (spec == null) {
                Log.i(TAG, "ntfy: skipped card due to entitlement or policy check");
                return;
            }
            SpokenCards.post(spec, true, doc.get("announce"), settings, this, overlay.cards, requestIds);
        });
        compat = new Compat(settings, overlay.cards, chips, System::currentTimeMillis, this, requestIds, id, VERSION);
        configureCompat(settings.document());
        new Thread(this::listenCompat, "herald-compat").start();
        instance = this;
        RemoteShortcutHost.keysChanged(this); // The add-on, if bound, now gets an active config.
        wakeRemoteKeys();
        newEngine();
        worker = new Thread(this::work, "herald-worker");
        worker.start();
        soundThread = new HandlerThread("herald-sound");
        soundThread.start();
        soundHandler = new Handler(soundThread.getLooper());
        soundHandler.post(sampleSound);
        soundHandler.post(expirePhotos);
        tvState = new TvState(this, events, detectEdition(this), this::overlayAllowed, this::screenOn);
        ntfy.configure(settings.ntfyPrivate());
        ancs = new AncsBridge(this, new AncsProtocol(ancsHost, System::currentTimeMillis));
        ancs.configure(Boolean.TRUE.equals(settings.ancs().get("enabled")));
        new Thread(this::listen, "herald-http").start();
        awayInbox.start();
        awayLink.start();
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW && overlay != null) overlay.shedPreloads();
    }

    @Override public void onLowMemory() {
        super.onLowMemory();
        if (overlay != null) overlay.shedPreloads();
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        boolean stopping = i != null && STOP.equals(i.getAction());
        if (!stopping) {
            startCause = i == null || i.getStringExtra("cause") == null ? "system" : i.getStringExtra("cause");
            Log.i(TAG, "service start: " + startCause);
        }
        if (!stopping && pendingStop != null) {
            pendingStop.put("restart", startCause);
            prefs.edit().putString("last_stop", Json.stringify(pendingStop)).commit();
            Log.w(TAG, "previous run ended: " + pendingStop.get("reason") + ", restarted by " + startCause);
            pendingStop = null;
        }
        if (i != null && STOP.equals(i.getAction()) && !receiving(this)) {
            prefs.edit().putBoolean("receiving", false).commit();
            Watchdog.cancel(this);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        return running ? START_STICKY : START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        instance = null;
        if (prefs != null) prefs.edit().putBoolean("service_running", false).commit();
        RemoteShortcutHost.refresh(this); // The add-on, if bound, now gets inactive_reason "stopped".
        running = false;
        if (diagnosticsProbeGate != null) diagnosticsProbeGate.cancel();
        if (ntfy != null) ntfy.close();
        if (ancs != null) ancs.close();
        if (awayLink != null) awayLink.close();
        if (awayInbox != null) awayInbox.close();
        if (mqtt != null) mqtt.close();
        if (discovery != null) discovery.close();
        if (soundHandler != null) {
            soundHandler.removeCallbacks(sampleSound);
            soundHandler.removeCallbacks(expirePhotos);
        }
        if (soundThread != null) soundThread.quitSafely();
        if (tvState != null) tvState.close();
        if (screenRegistered) unregisterReceiver(screenReceiver);
        if (auth != null) auth.close();
        if (pairingWindow != null) pairingWindow.close();

        synchronized (listenerLock) {
            close(server);
            close(compatServer);
            listenerLock.notifyAll();
        }
        if (overlay != null) {
            stop();
            overlay.close();
        }
        if (worker != null) worker.interrupt();
        synchronized (engineLock) {
            if (tts != null) tts.shutdown();
            tts = null;
            ttsEnginePackage = null;
            ttsReady = false;
        }
        synchronized (videoFocus) {
            for (AudioFocusRequest req : videoFocus.values()) {
                try { if (audio != null) audio.abandonAudioFocusRequest(req); } catch (RuntimeException ignored) {}
            }
            videoFocus.clear();
        }
        synchronized (cardFocus) {
            for (AudioFocusRequest req : cardFocus.values()) {
                try { if (audio != null) audio.abandonAudioFocusRequest(req); } catch (RuntimeException ignored) {}
            }
            cardFocus.clear();
        }
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }

    private void goForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("svc", "Herald", NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, "svc")
                .setContentTitle("Herald")
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(1, n);
    }

    // ---- Backend (called on request threads) ----

    private static final class WebViewInfo {
        final boolean available;
        final Integer major;
        WebViewInfo(boolean available, Integer major) {
            this.available = available;
            this.major = major;
        }
    }

    private static WebViewInfo inspectWebView() {
        try {
            android.content.pm.PackageInfo pkg = android.webkit.WebView.getCurrentWebViewPackage();
            if (pkg == null) return new WebViewInfo(false, null);
            return new WebViewInfo(true, MediaDiagnostics.parseMajorVersion(pkg.versionName));
        } catch (RuntimeException | LinkageError unavailable) {
            return new WebViewInfo(false, null);
        }
    }

    @Override public boolean webViewAvailable() { return inspectWebView().available; }

    @Override public int webPages() {
        Overlay shown = overlay;
        return !webViewAvailable() ? 0 : shown == null ? 1 : shown.webPages();
    }

    @Override public Map<String, Object> diagnostics() {
        MediaDiagnostics diag = mediaDiagnostics;
        return diag == null ? null : diag.snapshot();
    }

    @Override public Map<String, Object> runDiagnosticsProbe() {
        MediaDiagnostics diag = mediaDiagnostics;
        MediaDiagnostics.ProbeGate gate = diagnosticsProbeGate;
        Overlay currentOverlay = overlay;
        if (diag == null || gate == null || currentOverlay == null) {
            throw new Api.Failure(503, "service stopped");
        }
        return gate.run(5000L, deadlineMs -> {
            long startedMs = SystemClock.elapsedRealtime();
            Map<String, Object> checks = new java.util.LinkedHashMap<>();
            WebViewInfo wv = inspectWebView();
            diag.updateWebView(wv.available, wv.major);
            checks.put("webview", wv.available ? "ok" : "unavailable");

            long policyWaitMs = Math.min(2500L, Math.max(0L, deadlineMs - SystemClock.elapsedRealtime()));
            boolean codecsProbed = DecoderPolicy.awaitProbed(policyWaitMs);
            boolean ok;
            String failureReason = null;
            if (!codecsProbed) {
                checks.put("decoder_h264", "skipped");
                ok = false;
                failureReason = DecoderPolicy.probeFinished() ? "decode" : "timeout";
            } else {
                Map<String, Object> codecs = DecoderPolicy.codecSummary();
                boolean hasH264 = Boolean.TRUE.equals(codecs.get("h264"));
                if (Build.VERSION.SDK_INT < 29) {
                    // Capability-only on API < 29 to avoid MediaTek Android 8 decoder allocation deadlocks.
                    checks.put("decoder_h264", "skipped");
                    ok = hasH264;
                    if (!hasH264) failureReason = "unsupported";
                } else if (!hasH264) {
                    checks.put("decoder_h264", "unavailable");
                    ok = false;
                    failureReason = "unsupported";
                } else if (SystemClock.elapsedRealtime() >= deadlineMs) {
                    checks.put("decoder_h264", "skipped");
                    ok = false;
                    failureReason = "timeout";
                } else {
                    if (currentOverlay.cards.hasActiveVideo()) throw new Api.Failure(409, "busy");
                    android.media.MediaCodec codec = null;
                    try {
                        codec = android.media.MediaCodec.createDecoderByType("video/avc");
                        android.media.MediaCodecInfo info = codec.getCodecInfo();
                        String mode;
                        if (info != null && info.isHardwareAccelerated()) mode = "hw";
                        else if (info != null && info.isSoftwareOnly()) mode = "sw";
                        else {
                            Integer hw = DecoderPolicy.isHardware(codec.getName());
                            mode = hw == null ? "ok" : (hw == 1 ? "hw" : "sw");
                        }
                        checks.put("decoder_h264", mode);
                        ok = true;
                    } catch (IOException | RuntimeException failed) {
                        checks.put("decoder_h264", "failed");
                        ok = false;
                        failureReason = "decode";
                    } finally {
                        if (codec != null) {
                            try { codec.release(); } catch (RuntimeException ignored) {}
                        }
                    }
                }
            }
            long elapsed = Math.max(0L, SystemClock.elapsedRealtime() - startedMs);
            Map<String, Object> result = Json.fields("ok", ok, "elapsed_ms", elapsed, "checks", checks);
            if (!ok && failureReason != null) result.put("failure_reason", failureReason);
            return result;
        });
    }

    @Override public Map<String, Object> statusFields() {
        String[] speech = speechDir.list();
        String[] notes = getCacheDir().list((dir, name) -> name.startsWith(VOICE_PREFIX));
        Map<String, Object> fields = Json.fields("battery_exempt", power.isIgnoringBatteryOptimizations(getPackageName()),
                "tts_ready", ttsReady, "outputs", availableOutputs(), "audio_busy", audioBusy(),
                "last_audio", last, "clips", clips.count(),
                "temp_files", (speech == null ? 0 : speech.length) + (notes == null ? 0 : notes.length));
        synchronized (sound) {
            fields.put("sound_playing", sound.playing());
            fields.put("quiet_seconds", sound.quietSeconds(SystemClock.elapsedRealtime()));
        }
        long transition = lastScreenChange;
        boolean on = screenOn();
        fields.put("screen_on", on);
        if (transition != 0 && (transition > 0) == on)
            fields.put("screen_changed_s", (SystemClock.elapsedRealtime() - Math.abs(transition)) / 1000);
        fields.put("mqtt", mqtt.status());
        fields.put("ntfy", ntfy.status());
        String stop = prefs.getString("last_stop", null);
        Object lastStop = null;
        if (stop != null) {
            try { lastStop = Json.parse(stop); } catch (RuntimeException malformed) { lastStop = null; }
        }
        fields.put("last_stop", lastStop);
        if (remoteKeysSupported()) {
            try {
                Map<String, Object> shortcut = RemoteShortcutHost.status(this);
                if (shortcut != null) fields.put("remote_shortcut", shortcut);
            } catch (RuntimeException e) { Log.w(TAG, "remote shortcut status unavailable", e); }
        }
        fields.put("compat", compatStatus);
        if (tvState != null) fields.put("tv", tvState.status());
        return fields;
    }

    @Override public List<String> availableOutputs() {
        List<String> outputs = new ArrayList<>();
        if (device("speaker") != null) outputs.add("speaker");
        if (device("tv") != null) outputs.add("tv");
        return outputs;
    }

    Map<String, Object> tvAccessStatus() {
        return tvState == null ? java.util.Collections.emptyMap() : tvState.accessStatus();
    }

    @Override public boolean tvStateSupported() {
        return tvState != null && tvState.tvStateSupported();
    }

    @Override public List<Map<String, Object>> tvApps() {
        return tvState == null ? java.util.Collections.emptyList() : tvState.apps();
    }

    @Override public TvControl.Artwork tvArtwork() {
        return tvState == null ? null : tvState.artwork();
    }

    @Override public Map<String, Object> tvLaunch(TvControl.LaunchRequest req) {
        if (tvState == null) throw new Api.Failure(503, "tv state unavailable");
        return tvState.launch(req);
    }

    @Override public Map<String, Object> tvMedia(TvControl.MediaRequest req) {
        if (tvState == null) throw new Api.Failure(503, "tv state unavailable");
        return tvState.media(req);
    }

    // ---- Learned remote keys (PLAN-20261209-remote-key-triggers T02) ----

    private final Object remoteKeyLock = new Object();
    private SharedPreferences remoteKeyPrefs;

    /**
     * The stored keys and the revision they were saved under, replaced together so a reader never pairs a
     * list with another revision (the add-on's learned triggers echo the revision; PLAN-20261215-remote-keys-addon).
     */
    static final class RemoteKeySet {
        final int revision;
        final List<RemoteKeys.Mapping> keys, freeKeys;
        final RemoteKeys.KeyIndex index;

        RemoteKeySet(int revision, List<RemoteKeys.Mapping> keys) {
            this.revision = revision;
            this.keys = java.util.Collections.unmodifiableList(new ArrayList<>(keys));
            freeKeys = java.util.Collections.unmodifiableList(RemoteKeys.active(this.keys, false));
            index = new RemoteKeys.KeyIndex(this.keys);
        }
    }

    private volatile RemoteKeySet remoteKeySet = new RemoteKeySet(0, new ArrayList<>());

    private void loadRemoteKeys() {
        remoteKeyPrefs = getSharedPreferences("remote_keys", MODE_PRIVATE);
        int revision = remoteKeyPrefs.getInt("revision", 0);
        String stored = remoteKeyPrefs.getString("keys", null);
        List<RemoteKeys.Mapping> keys = new ArrayList<>();
        if (stored != null) {
            try { keys = RemoteKeys.parse(Json.parseValue(stored)); }
            catch (RuntimeException unreadable) { Log.w(TAG, "remote keys: ignoring an unreadable stored list"); }
        }
        remoteKeySet = new RemoteKeySet(revision, keys);
        String labels = getSharedPreferences("remote_key_labels", MODE_PRIVATE).getString("labels", null);
        if (labels != null) {
            try { remoteKeyLabels = RemoteKeyLabels.parse(Json.parseValue(labels)); }
            catch (RuntimeException unreadable) { Log.w(TAG, "remote key labels: ignoring unreadable stored labels"); }
        }
    }

    /** What Home Assistant runs per key and gesture. Text for the Remote keys screen, kept apart from the keys. */
    private volatile Map<String, Map<String, String>> remoteKeyLabels = java.util.Collections.emptyMap();

    Map<String, Map<String, String>> storedRemoteKeyLabels() { return remoteKeyLabels; }

    @Override public Map<String, Object> remoteKeyLabels() { return Json.fields("labels", remoteKeyLabels); }

    @Override public Map<String, Object> putRemoteKeyLabels(Map<String, Object> body) {
        Map<String, Map<String, String>> next = RemoteKeyLabels.parse(body);
        Map<String, Object> document = Json.fields("labels", next);
        synchronized (remoteKeyLock) {
            if (!next.equals(remoteKeyLabels)) {
                boolean saved = getSharedPreferences("remote_key_labels", MODE_PRIVATE).edit()
                        .putString("labels", Json.stringify(document)).commit();
                if (!saved) throw new Api.Failure(500, "store failed");
                remoteKeyLabels = next;
            }
        }
        return document;
    }

    List<RemoteKeys.Mapping> storedRemoteKeys() { return remoteKeySet.keys; }

    /** The stored keys with their revision, read at once. */
    RemoteKeySet remoteKeySet() { return remoteKeySet; }

    /** The learned keys that run now: all of them with Pro, otherwise the one free hud or monitor action. */
    List<RemoteKeys.Mapping> activeRemoteKeys() { return activeRemoteKeys(remoteKeySet); }

    /** set's keys that run now, with Pro checked at this moment. */
    List<RemoteKeys.Mapping> activeRemoteKeys(RemoteKeySet set) {
        Entitlements e = entitlements;
        return e != null && e.isPro() ? set.keys : set.freeKeys;
    }

    Map<String, Object> remoteKeysDocument() {
        synchronized (remoteKeyLock) {
            RemoteKeySet set = remoteKeySet;
            return Json.fields("revision", set.revision, "keys", RemoteKeys.toJson(set.keys),
                    "learning", RemoteShortcutHost.learning(this), "pro_required", RemoteKeys.needsPro(set.keys));
        }
    }

    @Override public Map<String, Object> remoteKeys() { return remoteKeysDocument(); }

    /** Serialize API writes with the TV toggle, key handling and bridge generations. */
    @Override public void pauseRemoteKeys(boolean paused) {
        FutureTask<Void> task = new FutureTask<>(() -> RemoteShortcutHost.setPaused(this, paused), null);
        main.post(task);
        try {
            task.get(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Api.Failure(503, "shortcut unavailable");
        } catch (ExecutionException | TimeoutException e) {
            throw new Api.Failure(503, "shortcut unavailable");
        } finally {
            task.cancel(false);
        }
    }

    @Override public Map<String, Object> putRemoteKeys(Map<String, Object> body) {
        for (String key : body.keySet())
            if (!key.equals("revision") && !key.equals("keys")) throw new RemoteKeys.Invalid(key);
        Object rawRevision = body.get("revision");
        if (!(rawRevision instanceof Number)) throw new RemoteKeys.Invalid("revision");
        double asked = ((Number) rawRevision).doubleValue();
        if (asked != Math.floor(asked)) throw new RemoteKeys.Invalid("revision");
        if (!body.containsKey("keys")) throw new RemoteKeys.Invalid("keys");
        List<RemoteKeys.Mapping> next = RemoteKeys.parse(body.get("keys"));
        boolean pro;
        synchronized (remoteKeyLock) {
            int revision = remoteKeySet.revision;
            if (asked != revision) throw new Api.Failure(409, "revision changed");
            List<RemoteKeys.Mapping> old = remoteKeySet.keys;
            pro = entitlements.isPro();
            // A list stored under Pro stays editable after a downgrade as long as it does not grow.
            if (RemoteKeys.needsPro(next) && !pro && !(RemoteKeys.needsPro(old) && next.size() <= old.size()))
                entitlements.requirePro("remote key triggers");
            saveRemoteKeys(next, revision + 1);
        }
        // One free shortcut: a learned hud or monitor key replaces the classic Hold mode.
        if (!pro && hasShortcutAction(next)) RemoteShortcutHost.select(this, 0);
        RemoteShortcutHost.keysChanged(this);
        return remoteKeysDocument();
    }

    /**
     * Settings' Herald Free "Use <mode> instead of <key>?": replaces the learned keys with a classic mode in
     * one step under the key lock, only while the provider can run the mode and the keys are still at the
     * revision the user confirmed (ShortcutSwap). 409 with ShortcutSwap's reason when nothing changed.
     */
    void replaceRemoteKeysWithShortcut(int expectedRevision, int mode) {
        String refused;
        synchronized (remoteKeyLock) {
            refused = ShortcutSwap.apply(new ShortcutSwap.Keys() {
                @Override public int revision() { return remoteKeySet.revision; }
                @Override public void clear() { saveRemoteKeys(new ArrayList<>(), remoteKeySet.revision + 1); }
            }, new ShortcutSwap.Shortcut() {
                @Override public boolean available() { return RemoteShortcutHost.available(HeraldService.this); }
                @Override public boolean supported(int m) { return RemoteShortcutHost.supported(HeraldService.this, m); }
                @Override public void storeMode(int m) { RemoteShortcutHost.storeMode(HeraldService.this, m); }
            }, expectedRevision, mode);
        }
        if (refused != null) throw new Api.Failure(409, refused);
        RemoteShortcutHost.refresh(this);
        RemoteShortcutHost.keysChanged(this);
    }

    /** Caller holds remoteKeyLock. */
    private void saveRemoteKeys(List<RemoteKeys.Mapping> keys, int revision) {
        boolean saved = remoteKeyPrefs.edit().putString("keys", Json.stringify(RemoteKeys.toJson(keys)))
                .putInt("revision", revision).commit();
        if (!saved) throw new Api.Failure(500, "store failed");
        remoteKeySet = new RemoteKeySet(revision, keys);
        events.add("remote_keys.changed", Json.fields("revision", revision));
    }

    private static boolean hasShortcutAction(List<RemoteKeys.Mapping> keys) {
        for (RemoteKeys.Mapping m : keys) if (m.has("hud") || m.has("monitor")) return true;
        return false;
    }

    @Override public Map<String, Object> learnRemoteKey(int timeoutSeconds) {
        return RemoteShortcutHost.learn(this, timeoutSeconds * 1000L);
    }

    /** A photo must leave the TV on time even when no phone calls again. */
    private final Runnable expirePhotos = new Runnable() {
        @Override public void run() {
            if (!running) return;
            api.phoneImages.expire();
            if ((++awayTickHalf & 1) == 0 && awayInbox != null) awayInbox.tick();
            soundHandler.postDelayed(this, 30000);
        }
    };

    private final Runnable sampleSound = new Runnable() {
        @Override public void run() {
            if (!running) return;
            synchronized (sound) {
                // Serialize the platform read with ownership changes on the worker and UI threads.
                try {
                    if (sound.sample(audio.isMusicActive(), SystemClock.elapsedRealtime())) {
                        events.add("sound", Json.fields("playing", sound.playing()));
                    }
                } catch (RuntimeException unavailable) {
                    // An unavailable audio service supplies no evidence for either state.
                }
            }
            if (running) soundHandler.postDelayed(this, 2000);
        }
    };

    @Override public boolean soundPlaying() {
        synchronized (sound) { return sound.playing(); }
    }

    private final Map<Long, AudioFocusRequest> videoFocus = new java.util.HashMap<>();
    /** Focus held for a focus_while_shown card's time on screen, by card id (doorbell answer mode T01). */
    private final Map<String, AudioFocusRequest> cardFocus = new java.util.HashMap<>();

    @Override public void holdCardFocus(String id, String mode) {
        synchronized (cardFocus) {
            if (cardFocus.containsKey(id)) return;
            AudioFocusRequest req = requestAudioFocus(mode);
            if (req != null) cardFocus.put(id, req);
            else Log.i(TAG, "card focus refused");
        }
    }

    @Override public void releaseCardFocus(String id) {
        synchronized (cardFocus) {
            AudioFocusRequest req = cardFocus.remove(id);
            if (req != null && audio != null) {
                try { audio.abandonAudioFocusRequest(req); }
                catch (RuntimeException e) { Log.w(TAG, "card audio focus release failed"); }
            }
        }
    }

    @Override public void ownVideoAudio(long generation, boolean playing) {
        ownVideoAudio(generation, playing, "none");
    }

    @Override public void ownVideoAudio(long generation, boolean playing, String audioFocus) {
        synchronized (sound) { sound.ownVideoAudio(generation, playing, SystemClock.elapsedRealtime()); }
        synchronized (videoFocus) {
            if (playing) {
                if (!"none".equals(audioFocus) && !videoFocus.containsKey(generation)) {
                    AudioFocusRequest req = requestAudioFocus(audioFocus);
                    if (req != null) videoFocus.put(generation, req);
                }
            } else {
                AudioFocusRequest req = videoFocus.remove(generation);
                if (req != null && audio != null) {
                    try { audio.abandonAudioFocusRequest(req); }
                    catch (RuntimeException e) { Log.w(TAG, "video audio focus release failed"); }
                }
            }
        }
    }

    private void ownJobAudio(boolean playing) {
        synchronized (sound) { sound.ownJob(playing, SystemClock.elapsedRealtime()); }
    }

    Map<String,Object> settingsStatus() {
        Map<String,Object> status = statusFields();
        status.putAll(overlay.cards.status());
        status.put("version", VERSION);
        synchronized (listenerLock) {
            status.put("api_status", tlsUnavailable ? "TLS unavailable"
                    : server != null && !server.isClosed() ? "HTTPS"
                    : portConflict != 0 ? Setup.portInUse(portConflict) : "Waiting");
        }
        status.put("screen_on", screenOn());
        status.put("overlay_allowed", overlayAllowed());
        return status;
    }

    @Override public void testChime(int volume) {
        announce(AnnounceSpec.cardSound("chime", volume));
    }

    @Override public void playCardSound(String sound, int volume) {
        playCardSound(sound, volume, "none", false);
    }

    @Override public void playCardSound(String sound, int volume, String audioFocus) {
        playCardSound(sound, volume, audioFocus, false);
    }

    @Override public void playCardSound(String sound, int volume, String audioFocus, boolean urgent) {
        try { announce(AnnounceSpec.cardSound(sound, volume, audioFocus, urgent)); }
        catch (Api.Failure refused) { /* A card remains visible when its optional sound is refused. */ }
    }

    @Override public boolean audioBusy() { synchronized (enqueue) { return queue.busy(); } }
    @Override public java.util.List<String> downloadedFonts() {
        return overlay == null ? java.util.Collections.emptyList() : overlay.fonts.downloaded();
    }
    @Override public boolean hasHudChips() {
        try { return chips != null && !chips.rows().isEmpty(); }
        catch (Api.Failure unavailable) { return false; }
    }
    @Override public boolean pairingVisible() { return pairingWindow != null && pairingWindow.visible(); }

    @Override public boolean screenOn() { return power.isInteractive(); }
    @Override public boolean canWake() { return overlayAllowed(); }
    @Override public void wake() { WakeActivity.start(this); }
    @Override public boolean overlayAllowed() { return android.provider.Settings.canDrawOverlays(this); }
    @Override public boolean pairingAllowed() { return settings.pairingAllowed(); }

    @Override public CameraProfiles cameraProfiles() { return cameraProfiles; }

    @Override public CameraDiscovery cameraDiscovery() { return cameraDiscovery; }

    private final LookGallery lookGallery = new LookGallery();
    @Override public LookGallery lookGallery() { return lookGallery; }

    @Override public Map<String, Object> ancsStatus() {
        if (ancs == null) throw new Api.Failure(503, "not available");
        return ancs.status();
    }

    /** Settings calls this after the owner answers Android's permission question. */
    void refreshAncs() { if (ancs != null) ancs.refresh(); }

    private final AncsProtocol.Host ancsHost = new AncsProtocol.Host() {
        @Override public Map<String, Object> settings() { return settings.ancs(); }
        @Override public boolean pro() { return entitlements.isPro(); }

        @Override public boolean quiet() {
            Map<String, Object> display = settings.display();
            return Boolean.TRUE.equals(display.get("dnd")) || CardBoard.night(display, System.currentTimeMillis());
        }

        @Override public void card(Map<String, Object> card) {
            try {
                CardSpec spec = Ntfy.prepareCard(card, settings);
                if (spec != null) {
                    spec.privateOrigin = true;
                    overlay.cards.post(spec); // Shown, never read aloud.
                }
            } catch (RuntimeException refused) {
                Log.w(TAG, "ancs: card refused"); // The reason could quote the alert.
            }
        }

        @Override public void pauseMedia() {
            try { tvMedia(new TvControl.MediaRequest("pause", null, 0)); }
            catch (RuntimeException nothing) { Log.i(TAG, "ancs: nothing to pause"); }
        }
    };

    @Override public boolean showPairingCode(String client, String code, int seconds, Auth.Role role) {
        interruptShowcase();
        String fingerprint = certSha256();
        String uri = role == Auth.Role.ADMIN ? null : PairingUri.offer(lanHost(), listenerPort, fingerprint, role, code);
        return pairingWindow.showCode(client, code, advertisedName, seconds, fingerprint, role, uri);
    }

    /** This TV's IPv4 address on Wi-Fi or Ethernet, or null. A phone can't reach a VPN address. */
    @SuppressWarnings("deprecation") // The network callback that replaces getAllNetworks gives no answer right away.
    private String lanHost() {
        try {
            ConnectivityManager connections = getSystemService(ConnectivityManager.class);
            Network active = connections.getActiveNetwork();
            List<InetAddress> found = new ArrayList<>();
            for (Network network : connections.getAllNetworks()) {
                NetworkCapabilities can = connections.getNetworkCapabilities(network);
                LinkProperties link = connections.getLinkProperties(network);
                if (can == null || link == null || can.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                        || !can.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        && !can.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue;
                int at = network.equals(active) ? 0 : found.size();
                for (LinkAddress each : link.getLinkAddresses()) found.add(at++, each.getAddress());
            }
            return PairingUri.lanHost(found);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    @Override public void hidePairingCode() { pairingWindow.hide(); }

    @Override public void showPaired(String client) {
        if (overlayAllowed()) pairingWindow.showPaired(client);
    }

    @Override public void persistAuth(String json) {
        if (!prefs.edit().putString("auth", json).commit()) throw new Api.Failure(500, "credential store failed");
    }

    // Android keeps the order of apply() and commit(), so this never replaces a newer persistAuth().
    @Override public void persistAuthLater(String json) {
        prefs.edit().putString("auth", json).apply();
    }

    @Override public long clipSize(String key) {
        return clips.size(key);
    }

    @Override public boolean putClip(String key, byte[] body) {
        try {
            clips.put(key, body);
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "clip store failed");
            return false;
        }
    }

    @Override public void refreshViewing(ViewingPolicy policy) {
        if (tvState != null) tvState.refreshViewing(policy);
    }

    @Override public void silenceForViewing() {
        silenceForViewing(true);
    }

    // The caller owns the board. Cancel immediately without waiting for a worker that needs that lock.
    @Override public void silenceForViewing(boolean cancelAll) {
        if (overlay != null && overlay.cards.guest() && api != null) api.phoneLooks.clearPreview();
        synchronized (enqueue) {
            for (Job job : cancelJobs(cancelAll ? j -> true : j -> !j.spec.urgent)) endJobCard(job, "stopped");
        }
    }

    @Override public Object admissionLock() { return enqueue; }

    private final class Admission {
        final AnnounceSpec spec;
        final AudioDeviceInfo device;
        final String output;
        final int level;

        Admission(AnnounceSpec spec) {
            this.spec = spec;
            Map<String,Object> config = AnnounceSpec.audioSettings(settings);
            AudioDeviceInfo tv = device("tv"), speaker = device("speaker");
            output = spec.checkOutput(key -> clips.size(key) >= 0,
                    route -> route.equals("tv") ? tv != null : speaker != null,
                    CardBoard.night(settings.display(), System.currentTimeMillis()), config, () -> {
                        if (ttsReady) return true;
                        renewEngine();
                        return false;
                    });
            device = output.equals("tv") ? tv : speaker;
            level = spec.volume(output, config);
        }
    }

    @Override public Object checkSpeech(AnnounceSpec spec, boolean journalFull) {
        Admission checked = new Admission(spec);
        if (journalFull) throw new Api.Failure(429, "too many request ids");
        if (!running || queue.full()) throw new Api.Failure(429, "busy");
        return checked;
    }

    @Override public void queueSpeech(Object checked, String id, CardSpec owned, long generation) {
        Admission a = (Admission)checked;
        if (a.spec.clip != null) clips.touch(a.spec.clip);
        if (a.spec.chimeKey != null) clips.touch(a.spec.chimeKey);
        queue.add(new Job(a.spec, id, a.output, a.device, a.level, speechDir, getCacheDir(),
                owned == null ? null : new SpokenCards.JobCard(owned, generation)));
        enqueue.notifyAll();
    }

    @Override public Map<String,Object> announce(AnnounceSpec spec) {
        interruptShowcase();
        recordUsageFeature("tts_announce");
        synchronized (overlay.cards) {
            synchronized (enqueue) {
                final Admission[] checked = new Admission[1];
                // A repeated request gets its first answer, also when the TV is silent by now.
                return requestIds.admit(spec.requestId, () -> {
                    String silence = overlay.cards.audioSilenceReason(spec.urgent);
                    if (silence != null) throw new Api.Failure(409, silence);
                    checked[0] = new Admission(spec);
                }, () -> !running || queue.full(), id -> queueSpeech(checked[0], id, null, -1));
            }
        }
    }

    @Override public void stop() {
        List<Job> stopped;
        synchronized (overlay.cards) {
            synchronized (enqueue) { stopped = cancelJobs(); }
        }
        for (Job j : stopped) {
            endJobCard(j, "stopped");
            await(j.finished, READ_TIMEOUT_MS);
        }
    }

    // Caller holds board then enqueue, serializing cancellation with a display attempt.
    private List<Job> cancelJobs() {
        return cancelJobs(j -> true);
    }

    private List<Job> cancelJobs(java.util.function.Predicate<Job> shouldCancel) {
        List<Job> stopped = new ArrayList<>();
        List<Job> pending = queue.stopWhere(shouldCancel, j -> {
            j.cancelled = true;
            j.synthesized.countDown();
            j.end.countDown();
            if (j.clipEnd != null) j.clipEnd.countDown();
            if (j.fetch != null) j.fetch.cancel(true);
            if (j.speech != null) synchronized (engineLock) { if (tts != null) tts.stop(); }
            stopped.add(j);
        });
        for (Job j : pending) {
            j.cancelled = true;
            report(j, "stopped");
            j.finished.countDown();
            stopped.add(j);
        }
        return stopped;
    }

    private void endJobCard(Job j, String outcome) {
        if (j.audioHoldOrder > 0 && ("played".equals(outcome) || "error".equals(outcome))) {
            CardSpec card = j.spoken != null ? j.spoken.owned : j.spec.card;
            if (card != null) overlay.cards.releaseAudioHold(card.id, j.audioHoldOrder, CardBoard.AUDIO_HOLD_GRACE_MS);
            j.audioHoldOrder = -1;
        }
        if (j.spoken != null) j.spoken.end(overlay.cards, outcome);
        else j.spec.endCard(overlay.cards, outcome);
        if (j.cameras != null) overlay.cards.settle(j.cameras);
    }

    /** "speaker": the built-in speaker; "tv": the first HDMI output by type. null: none now. */
    private AudioDeviceInfo device(String output) {
        int[] types = output.equals("speaker")
                ? new int[] {AudioDeviceInfo.TYPE_BUILTIN_SPEAKER}
                : new int[] {AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC};
        AudioDeviceInfo[] all = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        for (int type : types) {
            for (AudioDeviceInfo d : all) {
                if (d.getType() == type) return d;
            }
        }
        return null;
    }

    // ---- Speech engine ----

    /** Package names of installed TTS services in resolver order, deduplicated. */
    @SuppressWarnings("deprecation") // queryIntentServices(Intent, int) runs on API 26-36.
    private List<String> installedTtsEngines() {
        Set<String> found = new LinkedHashSet<>();
        try {
            List<ResolveInfo> resolved = getPackageManager().queryIntentServices(
                    new Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0);
            if (resolved != null) {
                for (ResolveInfo ri : resolved) {
                    if (ri == null || ri.serviceInfo == null || ri.serviceInfo.packageName == null) continue;
                    String pkg = ri.serviceInfo.packageName.trim();
                    if (!pkg.isEmpty()) found.add(pkg);
                }
            }
        } catch (RuntimeException ignored) { }
        return new ArrayList<>(found);
    }

    private String defaultTtsEngine() {
        try {
            String def = android.provider.Settings.Secure.getString(getContentResolver(), "tts_default_synth");
            if (def == null) return null;
            def = def.trim();
            return def.isEmpty() ? null : def;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String defaultEngineOf(TextToSpeech engine) {
        if (engine == null) return null;
        try {
            String def = engine.getDefaultEngine();
            if (def == null) return null;
            def = def.trim();
            return def.isEmpty() ? null : def;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** Caller holds engineLock. */
    private String activeTtsEngineLocked() {
        if (ttsEnginePackage != null && !ttsEnginePackage.isEmpty()) return ttsEnginePackage;
        return defaultEngineOf(tts);
    }

    private void noteTtsFailure(String pkg) {
        String failed = pkg == null ? "" : pkg.trim();
        if (failed.isEmpty()) return;
        Log.w(TAG, "speech engine failed: " + failed);
        List<String> installed = installedTtsEngines();
        synchronized (engineLock) {
            failedTtsEngines.add(failed);
            boolean anyEligible = false;
            for (String candidate : installed) {
                if (!AnnounceSpec.isBrokenTtsEngine(candidate) && !failedTtsEngines.contains(candidate)) {
                    anyEligible = true;
                    break;
                }
            }
            if (!anyEligible) failedTtsEngines.clear();
        }
    }

    /** Main thread only: replaces the speech engine instance. */
    private void newEngine() {
        List<String> installed = installedTtsEngines();
        String configuredDefault = defaultTtsEngine();
        synchronized (engineLock) {
            if (tts != null) {
                try {
                    tts.shutdown();
                } catch (RuntimeException e) {
                    Log.w(TAG, "speech engine shutdown failed", e);
                }
            }
            ttsReady = false;
            enginePending = true;
            engineStarted = SystemClock.elapsedRealtime();
            final int generation = ++engineGeneration;
            String effectiveDefault;
            if (configuredDefault != null) {
                effectiveDefault = configuredDefault;
            } else if (installed.contains(AnnounceSpec.BROKEN_OEM_TTS)) {
                effectiveDefault = AnnounceSpec.BROKEN_OEM_TTS;
            } else if (!failedTtsEngines.isEmpty()) {
                effectiveDefault = null;
            } else {
                effectiveDefault = installed.isEmpty() ? null : installed.get(0);
            }
            String chosen = AnnounceSpec.chooseTtsEngine(effectiveDefault, installed, failedTtsEngines);
            TextToSpeech t = chosen != null
                    ? new TextToSpeech(this, status -> engineInit(generation, status), chosen)
                    : new TextToSpeech(this, status -> engineInit(generation, status));
            t.setOnUtteranceProgressListener(progress);
            tts = t;
            if (chosen != null) {
                ttsEnginePackage = chosen;
            } else {
                String actualDefault = defaultEngineOf(t);
                ttsEnginePackage = actualDefault != null ? actualDefault : effectiveDefault;
            }
        }
    }

    private void engineInit(int generation, int status) {
        String pkg;
        synchronized (engineLock) {
            if (generation != engineGeneration) return;
            enginePending = false;
            ttsReady = status == TextToSpeech.SUCCESS;
            if (ttsEnginePackage == null) ttsEnginePackage = defaultEngineOf(tts);
            pkg = ttsEnginePackage;
        }
        Log.i(TAG, "speech engine init status " + status + (pkg != null ? " engine " + pkg : ""));
        if (status != TextToSpeech.SUCCESS && pkg != null) noteTtsFailure(pkg);
    }

    /** Any thread: a new engine instance, unless the current one is still starting. */
    private void renewEngine() {
        main.post(() -> {
            synchronized (engineLock) {
                if (enginePending && SystemClock.elapsedRealtime() - engineStarted < ENGINE_START_MS) return;
            }
            newEngine();
        });
    }

    private void synthesized(String id, String error) {
        Job j = id == null ? null : synthesizing.remove(id);
        if (j == null) return;
        if (error != null) j.error = error;
        j.synthesized.countDown();
    }

    // ---- Jobs (worker thread) ----

    private void work() {
        while (running) {
            Job j;
            synchronized (enqueue) {
                while ((j = queue.start()) == null) {
                    if (!running) return;
                    try { enqueue.wait(); } catch (InterruptedException done) { return; }
                }
            }
            boolean played = false;
            AudioFocusRequest focus = null;
            try {
                wake.acquire(WAKE_MS);
                synchronized (enqueue) {
                    if (stopped(j)) continue;
                    events.add("announce.started", Json.fields("job", j.id));
                }
                File file = prepare(j);
                synchronized (enqueue) {
                    if (stopped(j)) continue;
                    requestIds.state(j.spec.requestId, j.id, "playing");
                    ownJobAudio(true);
                    focus = j.spec.focus(this::requestAudioFocus);
                }
                wakeSpeaker(j);
                if (!stopped(j)) played = run(j, file);
            } catch (IOException | RuntimeException e) {
                last = j.spec.failure("playback");
            } finally {
                ownJobAudio(false);
                if (focus != null) {
                    try { audio.abandonAudioFocusRequest(focus); }
                    catch (RuntimeException e) { Log.w(TAG, "audio focus release failed"); }
                }
                synchronized (overlay.cards) {
                    String outcome = stopped(j) ? "stopped" : played ? "played" : "error";
                    if (j.spoken != null) endJobCard(j, outcome);
                    synchronized (enqueue) {
                        if (stopped(j)) last = j.spec.failure("stopped");
                        discard(j);
                        report(j, outcome);
                        queue.finished();
                        if (!queue.busy() && wake.isHeld()) wake.release();
                    }
                    if (j.spoken == null) endJobCard(j, outcome);
                }
                j.finished.countDown();
            }
        }
    }

    private AudioFocusRequest requestAudioFocus(String mode) {
        if (audio == null || "none".equals(mode)) return null;
        int gain = "pause".equals(mode)
                ? AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                : AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK;
        AudioFocusRequest focus = new AudioFocusRequest.Builder(gain)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener(change -> {}).build();
        try { return audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ? focus : null; }
        catch (RuntimeException refused) { return null; }
    }

    private void report(Job j, String outcome) {
        if (j.reported) return;
        j.reported = true;
        try { requestIds.state(j.spec.requestId, j.id, outcome); }
        catch (Api.Failure failure) { Log.w(TAG, "job outcome store failed"); }
        events.add("announce.ended", Json.fields("job", j.id, "result", outcome, "voice_at", j.voiceAt));
        Log.i(TAG, "job " + j.id + " out " + j.output + " vol " + j.level
                + (j.spec.chime ? " chime " + j.chimeMs : "") + " voice " + j.voiceMs + " end " + j.elapsed());
    }

    private boolean stopped(Job j) { return j.cancelled; }

    private void discard(Job j) {
        synthesizing.remove(j.id);
        if (j.speech != null) j.speech.delete();
        if (j.recording != null) j.recording.delete();
    }

    private File prepare(Job j) throws IOException {
        if (j.spec.clip != null) return clips.file(j.spec.clip);
        if (j.recording != null) {
            byte[] data = j.spec.url == null ? j.spec.audio : fetch(j);
            if (stopped(j)) throw new IOException();
            try (FileOutputStream out = new FileOutputStream(j.recording)) { out.write(data); }
            return j.recording;
        }
        if (j.speech == null) return null; // Internal chime-only job.
        boolean synthStartFailed = false;
        String failedEngine = null;
        synchronized (enqueue) {
            if (stopped(j)) throw new IOException();
            speechDir.mkdirs();
            synthesizing.put(j.id, j);
            synchronized (engineLock) {
                if (tts == null) {
                    renewEngine();
                    throw new IOException();
                }
                int synthResult;
                try {
                    synthResult = tts.synthesizeToFile(j.spec.text, new Bundle(), j.speech, j.id);
                } catch (RuntimeException e) {
                    synthResult = TextToSpeech.ERROR;
                }
                if (synthResult != TextToSpeech.SUCCESS) {
                    failedEngine = activeTtsEngineLocked();
                    synthStartFailed = true;
                }
            }
        }
        if (synthStartFailed) {
            noteTtsFailure(failedEngine);
            renewEngine();
            throw new IOException();
        }
        if (!await(j.synthesized, SYNTH_TIMEOUT_MS) || j.error != null || j.speech.length() == 0) {
            boolean cancelled = stopped(j);
            synchronized (engineLock) {
                if (tts != null) {
                    if (!cancelled) failedEngine = activeTtsEngineLocked();
                    try { tts.stop(); } catch (RuntimeException ignored) { }
                }
            }
            if (!cancelled) {
                noteTtsFailure(failedEngine);
                renewEngine();
            }
            throw new IOException();
        }
        return j.speech;
    }

    // The caller enforces the total deadline even if DNS or a trickling response stalls.
    // A lingering network reader cannot create files and occupies the only fetch slot.
    private byte[] fetch(Job j) throws IOException {
        FutureTask<byte[]> task = new FutureTask<>(() -> {
            HttpURLConnection c = (HttpURLConnection) new URL(j.spec.url).openConnection();
            c.setConnectTimeout(READ_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            try {
                if (c.getResponseCode() / 100 != 2 || c.getContentLengthLong() > 4194304) throw new IOException();
                try (InputStream in = c.getInputStream()) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted() || bytes.size() + n > 4194304) throw new IOException();
                        bytes.write(buffer, 0, n);
                    }
                    return bytes.toByteArray();
                }
            } finally { c.disconnect(); }
        });
        synchronized (enqueue) {
            if (stopped(j) || !fetchSlot.tryAcquire()) throw new IOException();
            j.fetch = task;
            new Thread(() -> {
                try { task.run(); } finally { fetchSlot.release(); }
            }, "herald-audio-fetch").start();
        }
        try { return task.get(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS); }
        catch (InterruptedException | ExecutionException | TimeoutException | CancellationException e) { throw new IOException(); }
        finally { task.cancel(true); }
    }

    private boolean run(Job j, File file) {
        j.playbackDeadline = SystemClock.elapsedRealtime() + PLAY_TIMEOUT_MS;
        String name = j.spec.clip != null ? j.spec.clip : j.recording != null ? "voice" : "speech";
        AudioTrack tone = null;
        try (PreparedFile voice = file == null ? null : new PreparedFile()) {
            if (voice != null) {
                voice.prepare(j, file);
                if (voice.failed) {
                    last = j.spec.failure("play " + name);
                    return false;
                }
            }
            if (stopped(j)) return false;
            if (j.spec.chimeKey != null) {
                if (!playChimeClip(j, name)) return false;
            } else if (j.spec.chime) {
                tone = startChime(j, name);
                if (tone == null && (voice == null || j.spoken != null)) return false;
                if (tone != null) {
                    awaitChime(j, AudioTiming.remainingMs(j.chimeMs, chimePcm.length, RATE, PAUSE_MS, j.elapsed()));
                    if (!canStart(j, name)) return false;
                }
            }
            if (voice != null) return playFile(j, voice, true, name);
            if (stopped(j)) return false;
            last = "played chime";
            return true;
        } catch (IOException | RuntimeException failure) {
            last = j.spec.failure("play " + name);
            return false;
        } finally {
            if (tone != null) tone.release();
        }
    }

    private boolean playChimeClip(Job j, String name) throws IOException {
        long duration;
        try (PreparedFile chime = new PreparedFile()) {
            chime.prepare(j, clips.file(j.spec.chimeKey));
            duration = chime.player.getDuration();
            if (!playFile(j, chime, false, name)) return false;
            if (duration < 0) duration = j.elapsed() - j.chimeMs;
        }
        awaitChime(j, j.chimeMs + duration + PAUSE_MS - j.elapsed());
        return true;
    }

    private void awaitChime(Job j, long remaining) {
        await(j.end, Math.max(0L, Math.min(remaining, j.playbackDeadline - SystemClock.elapsedRealtime())));
    }

    private boolean canStart(Job j, String name) {
        if (stopped(j)) return false;
        if (SystemClock.elapsedRealtime() < j.playbackDeadline) return true;
        last = j.spec.failure("timeout " + name);
        return false;
    }

    /**
     * Unmutes the box speaker when the TV is off. The box mutes its speaker amplifier while the
     * TV plays and unmutes it only when sound is newly routed to the speaker. With the TV off
     * the route already is the speaker, so nothing unmutes it and a clip plays into a muted
     * amplifier. A quarter second of silence sent to another output first (the box lists a
     * "Mute Device") makes the speaker route new again. Seen on the Living Room box on
     * 2026-11-25: kernel log `spk_mute_set: mute flag = 0` right after this step.
     * With an HDMI output present nothing is done: choosing the speaker is a new route then.
     */
    private void wakeSpeaker(Job j) {
        if (device("tv") != null) return;
        AudioDeviceInfo other = null;
        for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (d.getType() != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                other = d;
                break;
            }
        }
        if (other == null) return;
        AudioTrack t = null;
        try {
            short[] silence = new short[RATE / 4];
            t = new ChimeTrack(CHIME,
                    new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    silence.length * 2);
            if (t.write(silence, 0, silence.length) != silence.length) {
                throw new IllegalStateException("silence write failed");
            }
            t.setPreferredDevice(other);
            t.setVolume(0f);
            t.play();
            await(j.end, 400);
        } catch (RuntimeException e) {
            Log.w(TAG, "speaker wake failed", e);
        } finally {
            if (t != null) t.release();
        }
        if (!stopped(j)) await(j.end, 150);
    }

    private AudioTrack startChime(Job j, String name) {
        AudioTrack t = null;
        try {
            t = new ChimeTrack(CHIME,
                    new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    chimePcm.length * 2);
            if (t.write(chimePcm, 0, chimePcm.length) != chimePcm.length) {
                throw new IllegalStateException("chime write failed");
            }
            if (j.device != null && AudioTiming.supportsOutputRouting(Build.VERSION.SDK_INT)) t.setPreferredDevice(j.device);
            t.setVolume(j.volume);
            synchronized (enqueue) {
                if (!canStart(j, name)) {
                    t.release();
                    return null;
                }
                t.play();
                j.chimeMs = j.elapsed();
            }
            return t;
        } catch (RuntimeException e) {
            last = "error chime";
            Log.w(TAG, "chime failed", e);
            if (t != null) t.release();
            return null;
        }
    }

    private static final class PreparedFile implements AutoCloseable {
        final MediaPlayer player = new ClipPlayer();
        final CountDownLatch ended = new CountDownLatch(1);
        volatile boolean failed;
        VolumeShaper fade;

        void prepare(Job j, File file) throws IOException {
            player.setAudioAttributes(VOICE);
            player.setOnCompletionListener(m -> ended.countDown());
            player.setOnErrorListener((m, what, extra) -> {
                failed = true;
                ended.countDown();
                return true;
            });
            try (FileInputStream in = new FileInputStream(file)) {
                player.setDataSource(in.getFD());
            }
            player.prepare();
            if (j.device != null && AudioTiming.supportsOutputRouting(Build.VERSION.SDK_INT)) player.setPreferredDevice(j.device);
            player.setVolume(j.volume, j.volume);
            try {
                fade = player.createVolumeShaper(FADE_IN);
                fade.apply(VolumeShaper.Operation.PLAY);
            } catch (RuntimeException e) {
                Log.w(TAG, "no fade-in", e);
            }
        }

        @Override public void close() {
            if (fade != null) {
                try { fade.close(); }
                catch (RuntimeException e) { Log.w(TAG, "fade-in close failed", e); }
            }
            player.release();
        }
    }

    private boolean playFile(Job j, PreparedFile file, boolean voice, String name) {
        boolean showCard = voice && j.spec.card != null && (j.spoken == null || j.spoken.generation >= 0);
        if (showCard && !j.spec.chime) showVoiceCard(j, file);
        synchronized (enqueue) {
            if (!canStart(j, name)) return false;
            file.player.start();
            if (voice) {
                j.voiceAt = System.currentTimeMillis();
                j.voiceMs = j.elapsed();
                if (j.spec.clip != null) last = "playing " + j.spec.clip;
            } else {
                j.chimeMs = j.elapsed();
            }
            j.clipEnd = file.ended;
        }
        try {
            if (showCard && j.spec.chime) showVoiceCard(j, file);
            else if (voice && j.spec.card != null && !showCard) holdVoiceCard(j);
            boolean complete = await(file.ended, Math.max(0L, j.playbackDeadline - SystemClock.elapsedRealtime()));
            if (stopped(j)) last = j.spec.failure("stopped");
            else if (!complete) last = j.spec.failure("timeout " + name);
            else if (file.failed) last = j.spec.failure("play " + name);
            else {
                if (voice) last = j.spec.played();
                return true;
            }
            return false;
        } finally {
            synchronized (enqueue) { j.clipEnd = null; }
        }
    }

    private void showVoiceCard(Job j, PreparedFile file) {
        synchronized (overlay.cards) {
            if (stopped(j)) return;
            try {
                int length = file.player.getDuration();
                if (j.spoken != null) j.spoken.show(overlay.cards, length);
                else j.spec.show(overlay.cards, length);
                CardSpec card = j.spoken != null ? j.spoken.owned : j.spec.card;
                j.audioHoldOrder = overlay.cards.holdAudio(card, CardBoard.MAX_AUDIO_HOLD_MS);
            }
            catch (Api.Failure refused) { /* Display eligibility does not suppress speech. */ }
        }
    }

    private void holdVoiceCard(Job j) {
        synchronized (overlay.cards) {
            if (stopped(j)) return;
            CardSpec card = j.spoken != null ? j.spoken.owned : j.spec.card;
            j.audioHoldOrder = overlay.cards.holdAudio(card, CardBoard.MAX_AUDIO_HOLD_MS);
        }
    }

    private static boolean await(CountDownLatch latch, long ms) {
        try {
            return latch.await(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    // ---- HTTP (listener and request threads) ----

    private void rebind(int revision, int port) {
        synchronized (listenerLock) {
            if (revision <= listenerRevision) return;
            listenerRevision = revision;
            listenerPort = port;
            if (server != null && server.getLocalPort() != port) close(server);
            listenerLock.notifyAll();
        }
    }

    private void listen() {
        try {
            tlsIdentity = AndroidTls.identity(this, deviceId);
        } catch (java.security.GeneralSecurityException | IOException | RuntimeException e) {
            tlsUnavailable = true;
            Log.w(TAG, "TLS identity unavailable");
            return;
        }
        while (running) {
            int port = listenerPort;
            SSLServerSocket s = null;
            try {
                s = (SSLServerSocket) tlsIdentity.sslContext().getServerSocketFactory().createServerSocket();
                TlsIdentity.configure(s);
                s.setReuseAddress(true);
                synchronized (listenerLock) {
                    if (!running) return;
                    port = listenerPort;
                    s.bind(new InetSocketAddress(port));
                    server = s;
                    refreshDiscovery();
                }
                Log.i(TAG, "listening on port " + port);
                portConflict = 0;
                suggestedPort = 0;
                accept(s, false);
            } catch (java.net.BindException e) {
                if (running && port == listenerPort) {
                    int avoid;
                    synchronized (listenerLock) { avoid = compatPort; }
                    suggestedPort = Setup.nextPort(port, avoid, HeraldService::portFree);
                    portConflict = port;
                    Log.w(TAG, "port " + port + " in use; trying again in 5 s");
                }
            } catch (IOException e) {
                if (running && port == listenerPort) Log.w(TAG, "listener failed; trying again in 5 s", e);
            } finally {
                synchronized (listenerLock) {
                    close(s);
                    if (s != null && server == s) {
                        server = null;
                        refreshDiscovery();
                    }
                }
            }
            if (running && port == listenerPort) SystemClock.sleep(5000);
        }
    }

    private void configureCompat(Map<String,Object> doc) {
        Map<String,Object> cfg = Compat.config(doc);
        int port = (boolean)cfg.get("enabled") ? ((Number)cfg.get("port")).intValue() : 0;
        synchronized (listenerLock) {
            if (port != compatPort) {
                close(compatServer);
                compatStatus = "off";
            }
            compatPort = port;
            compatRevision++;
            listenerLock.notifyAll();
        }
    }

    private void listenCompat() {
        long attempted = -1;
        while (running) {
            ServerSocket s = null;
            try {
                synchronized (listenerLock) {
                    // A port swap must wait for the main listener's after-reply rebind.
                    while (running && (compatPort == 0 || compatPort == listenerPort || attempted == compatRevision))
                        listenerLock.wait();
                    if (!running) return;
                    attempted = compatRevision;
                    s = new ServerSocket();
                    s.setReuseAddress(true);
                    s.bind(new InetSocketAddress(compatPort));
                    compatServer = s;
                    compatStatus = "listening";
                }
                accept(s, true);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException failure) {
                synchronized (listenerLock) {
                    if (running && (s == null || !s.isClosed()) && attempted == compatRevision) {
                        compatStatus = "port in use";
                        Log.w(TAG, "compat listener unavailable");
                    }
                }
            } finally {
                synchronized (listenerLock) {
                    close(s);
                    if (compatServer == s) compatServer = null;
                }
            }
        }
    }

    private void accept(ServerSocket listener, boolean compatibility) throws IOException {
        while (running) {
            Socket c = listener.accept();
            if (!connections.tryAcquire()) {
                close(c);
                continue;
            }
            try {
                new Thread(() -> serve(c, compatibility), "herald-request").start();
            } catch (Throwable failure) {
                connections.release();
                close(c);
                Log.w(TAG, "no thread for a request");
            }
        }
    }

    private void serve(Socket c, boolean compatibility) {
        try {
            c.setSoTimeout(READ_TIMEOUT_MS);
            if (!compatibility && !TlsIdentity.handshake((SSLSocket) c, tlsFailures)) return;
            BufferedOutputStream out = new BufferedOutputStream(c.getOutputStream());
            if (compatibility) {
                String peer = c.getInetAddress().getHostAddress();
                int zone = peer.indexOf('%');
                compat.handle(zone < 0 ? peer : peer.substring(0, zone), c.getLocalPort(), c.getInputStream(), out);
            } else api.handle(c.getInputStream(), out);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "request failed");
        } finally {
            close(c);
            connections.release();
        }
    }

    private static void close(Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException e) {
            // closing anyway
        }
    }
}
