package android.os;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Typed getters return the default for a missing key or a value of another type, as Android's do. */
public final class Bundle {
    private final Map<String, Object> values = new HashMap<>();

    public int size() { return values.size(); }

    public boolean containsKey(String key) { return values.containsKey(key); }

    public Set<String> keySet() { return values.keySet(); }

    public long getLong(String key, long fallback) {
        Object v = values.get(key);
        return v instanceof Long ? (Long) v : fallback;
    }

    public int getInt(String key, int fallback) {
        Object v = values.get(key);
        return v instanceof Integer ? (Integer) v : fallback;
    }

    public boolean getBoolean(String key, boolean fallback) {
        Object v = values.get(key);
        return v instanceof Boolean ? (Boolean) v : fallback;
    }

    public String getString(String key) {
        Object v = values.get(key);
        return v instanceof String ? (String) v : null;
    }

    public void putLong(String key, long value) { values.put(key, value); }

    public void putInt(String key, int value) { values.put(key, value); }

    public void putBoolean(String key, boolean value) { values.put(key, value); }

    public void putString(String key, String value) { values.put(key, value); }

    @Override public String toString() { return new TreeMap<>(values).toString(); }
}
