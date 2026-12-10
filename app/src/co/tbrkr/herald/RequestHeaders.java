package co.tbrkr.herald;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/** Bounded custom HTTP request headers for image URLs and MJPEG/snapshot camera sources (PLAN-20261210-media-gaps). Pure. */
final class RequestHeaders {
    static final int MAX_HEADERS = 8;
    static final int MAX_NAME_LENGTH = 64;
    static final int MAX_VALUE_LENGTH = 2048;
    static final int MAX_TOTAL_LENGTH = 4096;

    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}$");

    static final Set<String> FORBIDDEN_NAMES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "host", "content-length", "transfer-encoding", "connection", "keep-alive",
            "upgrade", "te", "trailer", "proxy-connection", "expect")));

    private RequestHeaders() {}

    static Map<String, String> parse(Object raw, String errorField) {
        if (!(raw instanceof Map)) throw CardSpec.bad(errorField);
        Map<?, ?> map = (Map<?, ?>) raw;
        if (map.size() > MAX_HEADERS) throw CardSpec.bad(errorField);
        Map<String, String> out = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        int total = 0;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Object rawKey = entry.getKey();
            Object rawValue = entry.getValue();
            if (!(rawKey instanceof String) || !(rawValue instanceof String)) throw CardSpec.bad(errorField);
            String key = (String) rawKey;
            String value = (String) rawValue;
            if (key.length() > MAX_NAME_LENGTH || !NAME.matcher(key).matches()) throw CardSpec.bad(errorField);
            String lower = key.toLowerCase(Locale.ROOT);
            if (FORBIDDEN_NAMES.contains(lower) || !seen.add(lower)) throw CardSpec.bad(errorField);
            if (value.length() > MAX_VALUE_LENGTH) throw CardSpec.bad(errorField);
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c != '\t' && (c < 0x20 || c > 0x7E)) throw CardSpec.bad(errorField);
            }
            total += key.length() + value.length();
            if (total > MAX_TOTAL_LENGTH) throw CardSpec.bad(errorField);
            out.put(key, value);
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(out));
    }

    static Map<String, String> of(Map<String, Object> container) {
        if (container != null && container.get("headers") instanceof Map) {
            Map<?, ?> raw = (Map<?, ?>) container.get("headers");
            Map<String, String> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : raw.entrySet()) {
                if (entry.getKey() instanceof String && entry.getValue() instanceof String) {
                    out.put((String) entry.getKey(), (String) entry.getValue());
                }
            }
            return Collections.unmodifiableMap(out);
        }
        return Collections.emptyMap();
    }

    static boolean hasHeader(Map<String, String> headers, String name) {
        if (headers == null || name == null) return false;
        for (String key : headers.keySet()) {
            if (key.equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    static void applyForOrigin(String currentUrl, String originUrl, String basicAuth,
            Map<String, String> headers, BiConsumer<String, String> setter) {
        if (!WebRtcSessions.sameOrigin(currentUrl, originUrl)) return;
        if (basicAuth != null && !basicAuth.isEmpty() && !hasHeader(headers, "Authorization")) {
            setter.accept("Authorization", basicAuth);
        }
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                setter.accept(entry.getKey(), entry.getValue());
            }
        }
    }
}
