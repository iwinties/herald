package co.tbrkr.herald;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What Home Assistant runs for a learned key's press, hold and double press, as text for the Remote keys
 * screen. Display only: a label never changes a key, its revision or what a button does. Pure Java: no
 * Android classes. PLAN-20261224-tile-pictures-graphs T10.
 */
final class RemoteKeyLabels {
    static final int MAX_TEXT = 60;
    private static final int LIST_TEXT = 40;
    private static final List<String> GESTURES = Arrays.asList("press", "hold", "double");

    private RemoteKeyLabels() {}

    /** {"labels": {key id: {press|hold|double: text}}}. Ids need not be in the key list. */
    static Map<String, Map<String, String>> parse(Object body) {
        if (!(body instanceof Map)) throw new RemoteKeys.Invalid("labels");
        Map<?, ?> document = (Map<?, ?>) body;
        Object raw = document.get("labels");
        if (document.size() != 1 || !(raw instanceof Map) || ((Map<?, ?>) raw).size() > RemoteKeys.MAX_KEYS)
            throw new RemoteKeys.Invalid("labels");
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) raw).entrySet()) {
            String id = String.valueOf(entry.getKey());
            // A malformed id is not echoed back.
            if (!id.matches("[a-z0-9_]{1,32}")) throw new RemoteKeys.Invalid("labels");
            RemoteKeys.Invalid invalid = new RemoteKeys.Invalid("labels." + id);
            if (!(entry.getValue() instanceof Map) || ((Map<?, ?>) entry.getValue()).isEmpty()) throw invalid;
            Map<String, String> texts = new LinkedHashMap<>();
            for (Map.Entry<?, ?> text : ((Map<?, ?>) entry.getValue()).entrySet()) {
                if (!GESTURES.contains(text.getKey()) || !shown(text.getValue())) throw invalid;
                texts.put((String) text.getKey(), (String) text.getValue());
            }
            out.put(id, Collections.unmodifiableMap(texts));
        }
        return Collections.unmodifiableMap(out);
    }

    private static boolean shown(Object value) {
        if (!(value instanceof String)) return false;
        String s = (String) value;
        if (s.trim().isEmpty() || s.codePointCount(0, s.length()) > MAX_TEXT) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') return false;
        }
        return true;
    }

    /** The text for one gesture of one key, or null. */
    static String of(Map<String, Map<String, String>> labels, String id, String gesture) {
        Map<String, String> texts = labels.get(id);
        return texts == null ? null : texts.get(gesture);
    }

    /** Fits a label in the key list, where one line names up to three gestures. */
    static String shorten(String label) {
        if (label.codePointCount(0, label.length()) <= LIST_TEXT) return label;
        return label.substring(0, label.offsetByCodePoints(0, LIST_TEXT)).trim() + "…";
    }
}
