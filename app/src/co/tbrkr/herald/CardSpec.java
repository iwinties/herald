package co.tbrkr.herald;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class CardSpec {
    final String id, category, title, message, from, priority;
    final Map<String, Object> image, video;
    final List<Map<String, Object>> buttons;
    final Style style;
    final boolean idGiven;
    final long previewTimestamp;
    /** Cells of a camera wall page (PLAN-20261201-camera-wall); null for every other card. */
    final List<CardSpec> wall;
    static final long PREVIEW_AGE_SECONDS = 120;

    static boolean freshPreview(long timestamp, long nowSeconds) {
        return timestamp > 0 && timestamp >= nowSeconds - PREVIEW_AGE_SECONDS && timestamp <= nowSeconds + 2;
    }

    static boolean key(Object v) {
        return v instanceof String && ((String) v).matches("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}");
    }

    static Api.Failure bad(String field) { return new Api.Failure(400, "bad " + field); }

    private static String text(Map<String, Object> doc, String field, int limit) {
        Object v = doc.getOrDefault(field, "");
        if (!(v instanceof String)) throw bad("json");
        String s = (String) v;
        if (s.length() <= limit) return s;
        return s.substring(0, Character.isHighSurrogate(s.charAt(limit - 1)) ? limit - 1 : limit);
    }

    private static boolean url(Object v, boolean video) {
        if (!(v instanceof String)) return false;
        try {
            URI u = URI.create((String) v);
            return u.getHost() != null && ("https".equalsIgnoreCase(u.getScheme()) || "http".equalsIgnoreCase(u.getScheme())
                    || video && ("rtsp".equalsIgnoreCase(u.getScheme()) || "rtsps".equalsIgnoreCase(u.getScheme())));
        } catch (IllegalArgumentException invalid) { return false; }
    }

    private static Map<String, Object> image(Object value) {
        Map<String, Object> m = object(value, "image");
        if (m.size() == 1) {
            if (Mdi.known(m.get("icon"))) return m;
            if (key(m.get("key")) || url(m.get("url"), false)) return m;
            if (m.get("data") instanceof String) {
                try {
                    byte[] decoded = Base64.getDecoder().decode((String) m.get("data"));
                    if (decoded.length <= 1048576) return Json.fields("data", decoded);
                } catch (IllegalArgumentException invalid) { /* malformed base64 */ }
            }
        }
        throw bad("image");
    }

    static Map<String, Object> object(Object value, String error) {
        if (!(value instanceof Map)) throw bad(error);
        return Settings.object(value, error);
    }

    /** A webrtc token as WebRtcSessions.claim rewrote it: "<client>~<token>". Raw tokens never reach a spec. */
    private static final java.util.regex.Pattern TOKEN = java.util.regex.Pattern.compile("[0-9]{1,9}~[A-Za-z0-9_-]{22,64}");

    /** Exactly one source: url (ExoPlayer; rtsps through CameraTls), whep or webrtc (WebView; PLAN-20261201-webrtc-via-ha). */
    private static Map<String, Object> video(Map<String, Object> m) {
        Object tcp = m.getOrDefault("tcp", true);
        int sources = (m.containsKey("url") ? 1 : 0) + (m.containsKey("whep") ? 1 : 0) + (m.containsKey("webrtc") ? 1 : 0);
        if (sources != 1 || !(tcp instanceof Boolean)
                || !(m.getOrDefault("muted", true) instanceof Boolean)) throw bad("video");
        if (m.containsKey("url") && !url(m.get("url"), true)) throw bad("video");
        // The SHA-256 of an rtsps camera's certificate, read by Home Assistant (CameraTls).
        Object pin = m.get("cert_sha256");
        if (m.containsKey("cert_sha256") && !(pin instanceof String && CameraTls.PIN.matcher((String) pin).matches()
                && CameraTls.secure((String) m.get("url")))) throw bad("video");
        if (m.containsKey("whep") && !url(m.get("whep"), false)) throw bad("video");
        Map<String, Object> webrtc = m.containsKey("webrtc") ? webrtc(m.get("webrtc")) : null;
        try {
            int timeout = Settings.integer(m.getOrDefault("timeout", 12), "", 3, 60);
            Map<String, Object> result = Json.fields("tcp", tcp, "timeout", timeout);
            if (m.containsKey("url")) result.put("url", m.get("url"));
            if (m.containsKey("whep")) result.put("whep", m.get("whep"));
            if (webrtc != null) result.put("webrtc", webrtc);
            if (m.containsKey("muted")) result.put("muted", m.get("muted"));
            if (pin != null) result.put("cert_sha256", pin);
            return result;
        } catch (Settings.Invalid invalid) { throw bad("video"); }
    }

    private static Map<String, Object> webrtc(Object value) {
        Map<String, Object> w = object(value, "video");
        for (String key : w.keySet())
            if (!key.equals("token") && !key.equals("ice_servers") && !key.equals("data_channel")) throw bad("video");
        if (!(w.get("token") instanceof String) || !TOKEN.matcher((String) w.get("token")).matches()) throw bad("video");
        Object servers = w.getOrDefault("ice_servers", new ArrayList<>());
        if (!(servers instanceof List) || ((List<?>) servers).size() > 8) throw bad("video");
        for (Object server : (List<?>) servers) if (!(server instanceof Map)) throw bad("video");
        Object channel = w.get("data_channel");
        if (channel != null && (!(channel instanceof String) || ((String) channel).length() > 64)) throw bad("video");
        Map<String, Object> result = Json.fields("token", w.get("token"), "ice_servers", servers);
        if (channel != null) result.put("data_channel", channel);
        return result;
    }

    /** True when the source plays in the WebView rather than ExoPlayer. */
    static boolean web(CardSpec spec) {
        return spec.video != null && (spec.video.containsKey("whep") || spec.video.containsKey("webrtc"));
    }

    /**
     * Up to three buttons. Each has an id, an action (event, expand or dismiss), and a label, an icon
     * (`mdi:` or `emoji:`) or both; `keep: true` on an event button reports the press without ending the
     * card (PLAN-20261201-monitor-buttons).
     */
    static List<Map<String, Object>> buttons(Object value) {
        if (!(value instanceof List) || ((List<?>) value).size() > 3) throw bad("buttons");
        List<Map<String, Object>> result = new ArrayList<>();
        Set<Object> ids = new HashSet<>();
        for (Object item : (List<?>) value) {
            Map<String, Object> b = object(item, "buttons");
            for (String field : b.keySet())
                if (!Arrays.asList("id", "label", "action", "icon", "keep", "style").contains(field)) throw bad("buttons");
            Object label = b.get("label"), id = b.get("id"), action = b.getOrDefault("action", "event");
            Object icon = b.get("icon"), keep = b.get("keep");
            boolean labelled = b.containsKey("label");
            if (!key(id) || !ids.add(id) || labelled && (!(label instanceof String) || ((String) label).isEmpty()
                    || ((String) label).length() > 24) || !labelled && icon == null
                    || b.containsKey("icon") && !buttonIcon(icon)
                    || b.containsKey("keep") && (!(keep instanceof Boolean) || !"event".equals(action))
                    || !("event".equals(action) || "expand".equals(action)
                    || "dismiss".equals(action))) throw bad("buttons");
            Map<String, Object> button = Json.fields("id", id, "action", action);
            if (labelled) button.put("label", label);
            if (icon != null) button.put("icon", icon);
            if (Boolean.TRUE.equals(keep)) button.put("keep", true);
            if (b.containsKey("style")) {
                Map<String, Object> colors = object(b.get("style"), "buttons");
                for (Map.Entry<String, Object> entry : colors.entrySet()) {
                    switch (entry.getKey()) {
                        case "background": case "text_color": case "focus_background": case "focus_text_color":
                            if (!Style.validColor(entry.getValue())) throw bad("buttons");
                            break;
                        default: throw bad("buttons");
                    }
                }
                button.put("style", new java.util.LinkedHashMap<>(colors));
            }
            result.add(button);
        }
        return result;
    }

    /** Button icons are drawn as text, so only the font forms: `mdi:<name>` and `emoji:<1-8 code points>`. */
    static boolean buttonIcon(Object icon) {
        if (!(icon instanceof String)) return false;
        String s = (String) icon;
        if (Mdi.known(s)) return true;
        if (!s.startsWith("emoji:")) return false;
        String text = s.substring(6);
        int length = text.codePointCount(0, text.length());
        return length >= 1 && length <= 8 && text.codePoints().noneMatch(cp ->
                Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.isISOControl(cp));
    }

    CardSpec(Map<String, Object> doc, Settings settings) {
        wall = null;
        title = text(doc, "title", 120);
        message = text(doc, "message", 1000);
        from = text(doc, "from", 40);
        Object key = doc.get("id");
        if (doc.containsKey("id") && !key(key)) throw bad("id");
        idGiven = key != null;
        id = key == null ? UUID.randomUUID().toString().replace("-", "").substring(0, 16) : (String) key;
        Object cat = doc.getOrDefault("category", "general");
        if (!(cat instanceof String) || !((String) cat).matches("[a-z0-9_]{1,32}")) throw bad("category");
        if (title.trim().isEmpty() && message.trim().isEmpty() && !doc.containsKey("image") && !doc.containsKey("video"))
            throw new Api.Failure(400, "empty card");
        Map<String, Object> stillImage = doc.containsKey("image") ? image(doc.get("image")) : null;
        Map<String, Object> videoFields = doc.containsKey("video") ? object(doc.get("video"), "video") : null;
        video = videoFields == null ? null : video(videoFields);
        long timestamp = 0;
        if (videoFields != null && videoFields.containsKey("preview")) {
            Map<String, Object> preview = object(videoFields.get("preview"), "video");
            Object stamp = preview.get("timestamp");
            if (stillImage != null || preview.size() != 2 || !(stamp instanceof Number)
                    || ((Number)stamp).doubleValue() != ((Number)stamp).longValue()
                    || ((Number)stamp).longValue() <= 0 || ((Number)stamp).longValue() > 253402300799L)
                throw bad("video");
            timestamp = ((Number)stamp).longValue();
            if (key(preview.get("key"))) stillImage = Json.fields("key", preview.get("key"));
            else if (url(preview.get("url"), false)) stillImage = Json.fields("url", preview.get("url"));
            else throw bad("video");
        }
        image = stillImage;
        previewTimestamp = timestamp;
        buttons = buttons(doc.getOrDefault("buttons", java.util.Collections.emptyList()));
        Object p = doc.getOrDefault("priority", "normal");
        if (!(p instanceof String) || !((String) p).matches("low|normal|high|critical")) throw bad("priority");
        priority = (String) p;
        try {
            synchronized (settings) {
                category = settings.categoryId((String) cat);
                Object look = doc.get("look");
                if (doc.containsKey("look") && (!(look instanceof String) || !settings.hasLook((String) look))) throw bad("look");
                Style base = settings.resolve(category, (String) look, object(doc.getOrDefault("style", Json.fields()), "style"));
                style = doc.containsKey("icon") ? base.merge(Json.fields("icon", doc.get("icon")), "style") : base;
            }
        } catch (Settings.Invalid invalid) { throw bad("style"); }
    }

    private CardSpec(CardSpec source, String id, Style style) {
        this(source, id, style, source.title, source.video, source.wall);
    }

    private CardSpec(CardSpec source, String id, Style style, String title, Map<String, Object> video, List<CardSpec> wall) {
        this.id = id;
        this.style = style;
        this.title = title;
        this.video = video;
        this.wall = wall;
        idGiven = source.idGiven;
        category = source.category;
        message = source.message;
        from = source.from;
        priority = source.priority;
        previewTimestamp = wall != null ? 0 : source.previewTimestamp;
        image = wall != null ? null : source.image;
        buttons = source.buttons;
    }

    CardSpec withId(String id) { return new CardSpec(this, id, style); }

    /** A camera wall page: this card's identity, style and buttons with the given cells and no video of its own. */
    CardSpec asWall(List<CardSpec> cells, String title) {
        return new CardSpec(this, id, style, title, null, java.util.Collections.unmodifiableList(new ArrayList<>(cells)));
    }

    CardSpec silent() { return new CardSpec(this, id, style.merge(Json.fields("sound", "none"), "style")); }

    boolean sticky() { return style.fields.get("duration").equals(0); }
    int rank() { return java.util.Arrays.asList("low", "normal", "high", "critical").indexOf(priority); }
}
