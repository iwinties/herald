package co.tbrkr.herald;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Test double of HeraldService for the JVM bridge tests (tools/build.sh): the members
 * RemoteBridgeHost and MqttLink use, with the real key set and Pro filter (RemoteKeys.active) and a
 * real EventLog. Never compiled into an APK. PLAN-20261215-remote-keys-addon review fixes.
 */
public final class HeraldService {
    static final String VERSION = "test";
    private static volatile HeraldService instance;

    static HeraldService instance() { return instance; }

    /** Test hook: Herald running (a fresh service) or stopped (null). */
    public static HeraldService startForTest() {
        instance = new HeraldService();
        return instance;
    }

    public static void stopForTest() { instance = null; }

    static final class RemoteKeySet {
        final int revision;
        final List<RemoteKeys.Mapping> keys;

        RemoteKeySet(int revision, List<RemoteKeys.Mapping> keys) {
            this.revision = revision;
            this.keys = keys;
        }
    }

    private volatile RemoteKeySet remoteKeySet = new RemoteKeySet(0, new ArrayList<>());
    private final EventLog events = new EventLog(() -> 0L, new SecureRandom());
    public volatile boolean pro = true;
    public volatile boolean hudReady = true;
    public volatile boolean overlay = true;
    public volatile String parkedKey = "A";
    /** Monitors focused (classic or learned), in order; HUD openings. */
    public final List<String> focused = Collections.synchronizedList(new ArrayList<>());
    public volatile int hudOpened;

    /** Test hook: Herald saves keys (a JSON array) at revision. */
    public void keysForTest(int revision, String json) {
        remoteKeySet = new RemoteKeySet(revision, RemoteKeys.parse(Json.parseValue(json)));
    }

    public int revisionForTest() { return remoteKeySet.revision; }

    /** Test hook: the remote.key events Herald emitted, oldest first. */
    @SuppressWarnings("unchecked")
    public List<java.util.Map<String, Object>> remoteKeyEventsForTest() {
        List<java.util.Map<String, Object>> found = new ArrayList<>();
        for (Object e : (List<Object>) events.await(0, 0).get("events")) {
            java.util.Map<String, Object> event = (java.util.Map<String, Object>) e;
            if ("remote.key".equals(event.get("type"))) found.add(event);
        }
        return found;
    }

    RemoteKeySet remoteKeySet() { return remoteKeySet; }

    List<RemoteKeys.Mapping> storedRemoteKeys() { return remoteKeySet.keys; }

    List<RemoteKeys.Mapping> activeRemoteKeys() { return activeRemoteKeys(remoteKeySet); }

    List<RemoteKeys.Mapping> activeRemoteKeys(RemoteKeySet set) { return RemoteKeys.active(set.keys, pro); }

    boolean canOpenHud() { return hudReady; }

    void openHud() {
        if (!hudReady) throw new Api.Failure(409, "no hud");
        hudOpened++;
    }

    boolean overlayAllowed() { return overlay; }

    String parkedMonitorKey() { return parkedKey; }

    CardSpec parkedMonitor() { return null; }

    boolean focusParkedMonitor(CardSpec expected) { return false; }

    boolean focusParkedMonitorById(String id) {
        if (id == null || !id.equals(parkedKey)) return false;
        focused.add(id);
        return true;
    }

    void cameraKey() {
        if (!focusParkedMonitorById(parkedKey)) openHud();
    }

    EventLog events() { return events; }

    private final Settings settings = new Settings("Test TV", null, json -> {}, events);

    Settings settings() { return settings; }

    String mqttState() { return "{\"screen_on\":true}"; }

    long quietSeconds() { return 0; }

    Map<String, Object> command(String name, byte[] payload) { return Json.fields("cmd", name, "ok", true, "error", null); }
}
