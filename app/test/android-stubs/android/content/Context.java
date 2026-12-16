package android.content;

import android.content.pm.PackageManager;
import android.media.AudioManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** One process-wide preference store per name; bindService records the connection for the test. */
public class Context {
    public static final int BIND_AUTO_CREATE = 1;
    public static final int MODE_PRIVATE = 0;
    public static final String AUDIO_SERVICE = "audio";

    /** Test hook: every connection passed to bindService, in order. */
    public static final List<ServiceConnection> BOUND = new ArrayList<>();
    /** Test hook: every connection passed to unbindService, in order. */
    public static final List<ServiceConnection> UNBOUND = new ArrayList<>();
    /** Test hook: shared AudioManager double returned for AUDIO_SERVICE. */
    public static final AudioManager AUDIO = new AudioManager();
    private static final Map<String, Preferences> PREFERENCES = new HashMap<>();
    private static final PackageManager PACKAGES = new PackageManager();
    private String packageName = "co.tbrkr.herald";

    public Context getApplicationContext() { return this; }

    public PackageManager getPackageManager() { return PACKAGES; }

    public String getPackageName() { return packageName; }

    /** Test hook. */
    public void setPackageNameForTest(String name) { packageName = name; }

    public ContentResolver getContentResolver() { return new ContentResolver(); }

    public Object getSystemService(String name) { return AUDIO_SERVICE.equals(name) ? AUDIO : null; }

    public int checkSelfPermission(String permission) { return PackageManager.PERMISSION_GRANTED; }

    public boolean bindService(Intent service, ServiceConnection conn, int flags) {
        BOUND.add(conn);
        return true;
    }

    public void unbindService(ServiceConnection conn) { UNBOUND.add(conn); }

    public SharedPreferences getSharedPreferences(String name, int mode) {
        synchronized (PREFERENCES) { return PREFERENCES.computeIfAbsent(name, n -> new Preferences()); }
    }

    /** Test hook: forgets every preference, binding and unbinding. */
    public static void resetForTest() {
        synchronized (PREFERENCES) { PREFERENCES.clear(); }
        BOUND.clear();
        UNBOUND.clear();
        AUDIO.adjustments.clear();
    }

    private static final class Preferences implements SharedPreferences {
        private final Map<String, Object> values = new HashMap<>();

        @Override public synchronized boolean getBoolean(String key, boolean fallback) {
            Object v = values.get(key);
            return v instanceof Boolean ? (Boolean) v : fallback;
        }

        @Override public synchronized int getInt(String key, int fallback) {
            Object v = values.get(key);
            return v instanceof Integer ? (Integer) v : fallback;
        }

        @Override public synchronized String getString(String key, String fallback) {
            Object v = values.get(key);
            return v instanceof String ? (String) v : fallback;
        }

        @Override public Editor edit() {
            Map<String, Object> changes = new HashMap<>();
            return new Editor() {
                @Override public Editor putBoolean(String key, boolean value) { changes.put(key, value); return this; }

                @Override public Editor putInt(String key, int value) { changes.put(key, value); return this; }

                @Override public Editor putString(String key, String value) { changes.put(key, value); return this; }

                @Override public Editor remove(String key) { changes.put(key, null); return this; }

                @Override public void apply() { commit(); }

                @Override public boolean commit() {
                    synchronized (Preferences.this) {
                        for (Map.Entry<String, Object> e : changes.entrySet()) {
                            if (e.getValue() == null) values.remove(e.getKey());
                            else values.put(e.getKey(), e.getValue());
                        }
                    }
                    return true;
                }
            };
        }
    }
}
