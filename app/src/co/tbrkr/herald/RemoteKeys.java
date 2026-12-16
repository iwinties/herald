package co.tbrkr.herald;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Learned remote keys: the stored mapping list, the free rule and the press/hold/double gesture
 * machine. Pure Java: no Android classes. PLAN-20261209-remote-key-triggers T01. Public so the
 * Herald Remote Keys add-on (co.tbrkr.herald.remote) runs the same parser and gesture machine
 * (PLAN-20261215-remote-keys-addon T01).
 */
public final class RemoteKeys {
    static final int MAX_KEYS = 16;
    /** Unknown, Home, Power, Assist, Sleep, Wakeup and Voice assist: never learned or mapped. */
    static final Set<Integer> RESERVED = new HashSet<>(Arrays.asList(0, 3, 26, 219, 223, 224, 231));
    static final List<String> ACTIONS = Arrays.asList("none", "hud", "monitor", "event");
    private static final List<String> FIELDS = Arrays.asList(
            "id", "name", "key_code", "device", "device_name", "press", "hold", "double", "keep_normal");

    private RemoteKeys() {}

    public static final class Invalid extends RuntimeException {
        public final String field;
        Invalid(String field) { super("bad remote key"); this.field = field; }
    }

    public static final class Mapping {
        public final String id, name, device, deviceName, press, hold, dbl;
        public final int keyCode;
        public final boolean keepNormal;

        Mapping(String id, String name, int keyCode, String device, String deviceName,
                String press, String hold, String dbl, boolean keepNormal) {
            this.id = id;
            this.name = name;
            this.keyCode = keyCode;
            this.device = device;
            this.deviceName = deviceName;
            this.press = press;
            this.hold = hold;
            this.dbl = dbl;
            this.keepNormal = keepNormal;
        }

        Mapping only(String gesture) {
            return new Mapping(id, name, keyCode, device, deviceName,
                    gesture.equals("press") ? press : "none",
                    gesture.equals("hold") ? hold : "none",
                    gesture.equals("double") ? dbl : "none", keepNormal);
        }

        /** The action for a gesture output (single_press, multi_press, long_press_start, long_press_end). */
        public String actionFor(String type) {
            switch (type) {
                case "single_press": return press;
                case "multi_press": return dbl;
                case "long_press_start":
                case "long_press_end": return hold;
                default: return "none";
            }
        }

        public int actions() {
            int n = 0;
            for (String a : new String[]{press, hold, dbl}) if (!a.equals("none")) n++;
            return n;
        }

        public boolean has(String action) { return press.equals(action) || hold.equals(action) || dbl.equals(action); }
    }

    @SuppressWarnings("unchecked")
    public static List<Mapping> parse(Object json) {
        if (!(json instanceof List)) throw new Invalid("keys");
        List<Object> items = (List<Object>) json;
        if (items.size() > MAX_KEYS) throw new Invalid("keys");
        List<Mapping> result = new ArrayList<>();
        Set<String> ids = new HashSet<>(), pairs = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            String at = "keys[" + i + "].";
            if (!(items.get(i) instanceof Map)) throw new Invalid("keys[" + i + "]");
            Map<String, Object> item = (Map<String, Object>) items.get(i);
            Object id = item.get("id");
            if (!(id instanceof String) || !((String) id).matches("[a-z0-9_]{1,32}")) throw new Invalid(at + "id");
            String name = text(item.get("name"), at + "name", 40, false);
            Object code = item.get("key_code");
            if (!(code instanceof Number)) throw new Invalid(at + "key_code");
            double n = ((Number) code).doubleValue();
            if (n != (int) n || !learnable((int) n)) throw new Invalid(at + "key_code");
            String device = item.get("device") == null ? null : text(item.get("device"), at + "device", 64, true);
            String deviceName = item.get("device_name") == null ? null
                    : text(item.get("device_name"), at + "device_name", 64, false);
            String press = action(item.get("press"), at + "press");
            String hold = action(item.get("hold"), at + "hold");
            String dbl = action(item.get("double"), at + "double");
            Object keep = item.get("keep_normal");
            if (keep != null && !(keep instanceof Boolean)) throw new Invalid(at + "keep_normal");
            for (String key : item.keySet()) if (!FIELDS.contains(key)) throw new Invalid(at + key);
            Mapping m = new Mapping((String) id, name, (int) n, device, deviceName, press, hold, dbl,
                    Boolean.TRUE.equals(keep));
            if (m.actions() == 0) throw new Invalid(at + "press");
            if (!ids.add(m.id) || !pairs.add(m.keyCode + "|" + m.device)) throw new Invalid("keys");
            result.add(m);
        }
        return result;
    }

    private static String text(Object value, String field, int max, boolean ascii) {
        if (!(value instanceof String)) throw new Invalid(field);
        String s = (String) value;
        if (s.trim().isEmpty() || s.length() > max) throw new Invalid(field);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f || ascii && c > 0x7e) throw new Invalid(field);
        }
        return s;
    }

    private static String action(Object value, String field) {
        if (value == null) return "none";
        if (!(value instanceof String) || !ACTIONS.contains(value)) throw new Invalid(field);
        return (String) value;
    }

    public static List<Object> toJson(List<Mapping> keys) {
        List<Object> out = new ArrayList<>();
        for (Mapping m : keys) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", m.id);
            item.put("name", m.name);
            item.put("key_code", m.keyCode);
            item.put("device", m.device);
            item.put("device_name", m.deviceName);
            item.put("press", m.press);
            item.put("hold", m.hold);
            item.put("double", m.dbl);
            item.put("keep_normal", m.keepNormal);
            out.add(item);
        }
        return out;
    }

    /** Pro is needed for any Home Assistant action, a second key, or a second action on one key. */
    static boolean needsPro(List<Mapping> keys) {
        if (keys.size() > 1) return true;
        for (Mapping m : keys) if (m.has("event") || m.actions() > 1) return true;
        return false;
    }

    /**
     * The mappings that run. With Pro, all of them. Without, only the first hud or monitor action
     * found (keys in order, then press, hold, double), as a one-action mapping; none when there is none.
     */
    static List<Mapping> active(List<Mapping> keys, boolean pro) {
        if (pro) return keys;
        for (Mapping m : keys) {
            for (String gesture : new String[]{"press", "hold", "double"}) {
                String action = gesture.equals("press") ? m.press : gesture.equals("hold") ? m.hold : m.dbl;
                if (action.equals("hud") || action.equals("monitor")) {
                    List<Mapping> one = new ArrayList<>();
                    one.add(m.only(gesture)); // List.of needs Android 11; Herald runs on Android 8.
                    return one;
                }
            }
        }
        return new ArrayList<>();
    }

    /** Back, D-pad directions/center, Enter, Escape and numpad Enter operate the test dialog. */
    public static boolean testNavigation(int code) {
        return code == 4 || (code >= 19 && code <= 23) || code == 66 || code == 111 || code == 160;
    }

    /** A key code a mapping may use: 1..400 and not reserved for the system. */
    public static boolean learnable(int code) {
        return code >= 1 && code <= 400 && !RESERVED.contains(code);
    }

    /**
     * Sets one gesture's action on a key being edited. Free has one hud or monitor action, so on Free
     * picking one for a gesture moves it there (the other gestures go to none) instead of adding a
     * second action that needs Pro. A list saved under Pro keeps its actions after a downgrade.
     */
    static void pick(Map<String, Object> key, String gesture, String action, boolean pro, List<Mapping> stored) {
        if (!pro && (action.equals("hud") || action.equals("monitor")) && !needsPro(stored))
            for (String g : new String[]{"press", "hold", "double"}) key.put(g, "none");
        key.put(gesture, action);
    }

    /** The mapping for a key from a device: a device-bound mapping wins over an any-remote one. */
    public static Mapping match(List<Mapping> keys, int keyCode, String device) {
        Mapping any = null;
        for (Mapping m : keys) {
            if (m.keyCode != keyCode) continue;
            if (m.device == null) { if (any == null) any = m; }
            else if (m.device.equals(device)) return m;
        }
        return any;
    }

    /** A test is a read-only lookup. Never include the device descriptor in the result. */
    static String testResult(List<Mapping> keys, int code, String device, String label) {
        Mapping same = match(keys, code, device);
        return label + " (key " + code + ")\n\n" + (same == null
                ? "No match. Choose Add key to assign this button."
                : "Assigned to " + same.name + ". Settings unchanged.");
    }

    static String newId(String name, Set<String> taken) {
        String base = name == null ? "" : name.toLowerCase(Locale.ROOT).replace(' ', '_').replaceAll("[^a-z0-9_]", "");
        if (base.length() > 28) base = base.substring(0, 28);
        if (base.isEmpty()) base = "key";
        String id = base;
        for (int n = 2; taken.contains(id); n++) id = base + "_" + n;
        return id;
    }

    /** "KEYCODE_BUTTON_4" becomes "Button 4"; an unnamed code becomes "Key 191". */
    public static String keyName(int keyCode, String androidName) {
        if (androidName == null || androidName.matches("-?[0-9]+")) return "Key " + keyCode;
        String raw = androidName.startsWith("KEYCODE_") ? androidName.substring("KEYCODE_".length()) : androidName;
        StringBuilder out = new StringBuilder();
        for (String word : raw.split("_")) {
            if (word.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(word.substring(0, 1).toUpperCase(Locale.ROOT)).append(word.substring(1).toLowerCase(Locale.ROOT));
        }
        return out.length() == 0 ? "Key " + keyCode : out.toString();
    }

    /**
     * Turns one key's downs, ups and timer ticks into single_press, multi_press (count 2),
     * long_press_start and long_press_end. Times are monotonic milliseconds. The caller drops
     * repeats and calls timer(t) at nextTimer().
     */
    public static final class KeyGesture {
        private final boolean hasHold, hasDouble;
        private final long longPressMs, doubleTapMs;
        private long downAt = -1, upAt = -1, timerAt = -1;
        private boolean holdFired, pendingSingle, secondPress;

        public KeyGesture(boolean hasHold, boolean hasDouble, long longPressMs, long doubleTapMs) {
            this.hasHold = hasHold;
            this.hasDouble = hasDouble;
            this.longPressMs = longPressMs;
            this.doubleTapMs = doubleTapMs;
        }

        public String down(long t) {
            if (pendingSingle && hasDouble && t - upAt <= doubleTapMs) {
                pendingSingle = false;
                secondPress = true;
                timerAt = -1;
                downAt = t;
                return "multi_press";
            }
            // A single still pending past its window was due already; report it with the new press.
            String stale = pendingSingle ? "single_press" : null;
            pendingSingle = false;
            downAt = t;
            holdFired = false;
            secondPress = false;
            timerAt = hasHold ? t + longPressMs : -1;
            return stale;
        }

        public String up(long t) {
            if (downAt < 0) return null;
            downAt = -1;
            if (secondPress) {
                secondPress = false;
                timerAt = -1;
                return null;
            }
            if (holdFired) {
                holdFired = false;
                timerAt = -1;
                return "long_press_end";
            }
            if (hasDouble) {
                pendingSingle = true;
                upAt = t;
                timerAt = t + doubleTapMs;
                return null;
            }
            timerAt = -1;
            return "single_press";
        }

        public String timer(long t) {
            if (timerAt < 0 || t < timerAt) return null;
            timerAt = -1;
            if (downAt >= 0 && hasHold && !holdFired && !secondPress) {
                holdFired = true;
                return "long_press_start";
            }
            if (pendingSingle) {
                pendingSingle = false;
                return "single_press";
            }
            return null;
        }

        public long nextTimer() { return timerAt; }

        public boolean held() { return downAt >= 0; }
    }
}
