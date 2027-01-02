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
    final String id, category, title, message, from, priority, requestedLook, replySession;
    /** The Pro Look that a TV without Pro left out of this card, or null. */
    final String replacedLook;
    final Map<String, Object> image, video, web, requestedStyle;
    final List<Map<String, Object>> buttons, metrics;
    final Style style;
    final boolean idGiven, phoneReply;
    final String delivery;
    final int waitSeconds;
    final boolean urgent, liveText;
    /** Turns the screen on when this card would show (CardBoard). */
    final boolean wake;
    /** Unix seconds for {remaining}; null counts to the card's own end. */
    final Long countdownUntil;
    // Set at the authenticated boundary only, never from a JSON key.
    String owner = "";
    long showBefore;
    boolean voice, privateOrigin, redacted;
    volatile boolean forceMute;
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

    private static Map<String, Object> image(Object value, boolean phone) {
        Map<String, Object> m = object(value, "image");
        if (m.size() == 1) {
            // Companion resolves a phone's own photo to this name. No request can send one.
            if (phone && key(m.get("photo"))) return m;
            if (Mdi.known(m.get("icon"))) return m;
            if (key(m.get("key")) || url(m.get("url"), false)) return m;
            if (m.get("data") instanceof String) {
                try {
                    byte[] decoded = Base64.getDecoder().decode((String) m.get("data"));
                    if (decoded.length <= 1048576) return Json.fields("data", decoded);
                } catch (IllegalArgumentException invalid) { /* malformed base64 */ }
            }
        } else if (m.size() == 2 && m.containsKey("url") && m.containsKey("headers") && url(m.get("url"), false)) {
            Map<String, String> headers = RequestHeaders.parse(m.get("headers"), "image");
            Map<String, Object> out = Json.fields("url", m.get("url"));
            if (!headers.isEmpty()) out.put("headers", headers);
            return java.util.Collections.unmodifiableMap(out);
        }
        throw bad("image");
    }

    static Map<String, Object> object(Object value, String error) {
        if (!(value instanceof Map)) throw bad(error);
        return Settings.object(value, error);
    }

    /** A webrtc token as WebRtcSessions.claim rewrote it: "<client>~<token>". Raw tokens never reach a spec. */
    private static final java.util.regex.Pattern TOKEN = java.util.regex.Pattern.compile("[0-9]{1,9}~[A-Za-z0-9_-]{22,64}");

    /** Exactly one source: url (ExoPlayer; rtsps through CameraTls), whep, webrtc (WebView; PLAN-20261201-webrtc-via-ha), mjpeg or snapshot. */
    private static Map<String, Object> video(Map<String, Object> m) {
        Object tcp = m.getOrDefault("tcp", true);
        int sources = (m.containsKey("url") ? 1 : 0) + (m.containsKey("whep") ? 1 : 0)
                + (m.containsKey("webrtc") ? 1 : 0) + (m.containsKey("mjpeg") ? 1 : 0)
                + (m.containsKey("snapshot") ? 1 : 0);
        if (sources != 1 || !(tcp instanceof Boolean)
                || !(m.getOrDefault("muted", true) instanceof Boolean)) throw bad("video");
        if (m.containsKey("url") && !url(m.get("url"), true)) throw bad("video");
        // The SHA-256 of an rtsps camera's certificate, read by Home Assistant (CameraTls).
        Object pin = m.get("cert_sha256");
        if (m.containsKey("cert_sha256") && !(pin instanceof String && CameraTls.PIN.matcher((String) pin).matches()
                && CameraTls.secure((String) m.get("url")))) throw bad("video");
        if (m.containsKey("whep") && !url(m.get("whep"), false)) throw bad("video");
        if (m.containsKey("mjpeg") && !url(m.get("mjpeg"), false)) throw bad("video");
        if (m.containsKey("snapshot") && !url(m.get("snapshot"), false)) throw bad("video");
        Map<String, String> headers = null;
        if (m.containsKey("headers")) {
            if (!m.containsKey("mjpeg") && !m.containsKey("snapshot")) throw bad("video");
            headers = RequestHeaders.parse(m.get("headers"), "video");
        }
        // A backup MJPEG view for a url source (PLAN-20261209-camera-icons-and-rtsp-setup T05).
        Map<String, Object> fallback = null;
        if (m.containsKey("fallback")) {
            Object f = m.get("fallback");
            if (!(f instanceof Map) || ((Map<?, ?>) f).size() != 1 || !m.containsKey("url")
                    || !url(((Map<?, ?>) f).get("mjpeg"), false)) throw bad("video");
            fallback = java.util.Collections.unmodifiableMap(Json.fields("mjpeg", ((Map<?, ?>) f).get("mjpeg")));
        }
        Map<String, Object> webrtc = m.containsKey("webrtc") ? webrtc(m.get("webrtc")) : null;
        Object decoder = m.get("decoder");
        if (m.containsKey("decoder") && !("auto".equals(decoder) || "hardware".equals(decoder) || "software".equals(decoder)))
            throw bad("video");
        try {
            int timeout = Settings.integer(m.getOrDefault("timeout", 12), "", 3, 60);
            Integer bufferMs = m.containsKey("buffer_ms") ? Settings.integer(m.get("buffer_ms"), "", 100, 10000) : null;
            Map<String, Object> result = Json.fields("tcp", tcp, "timeout", timeout);
            if (m.containsKey("url")) result.put("url", m.get("url"));
            if (m.containsKey("whep")) result.put("whep", m.get("whep"));
            if (webrtc != null) result.put("webrtc", webrtc);
            if (m.containsKey("mjpeg")) result.put("mjpeg", m.get("mjpeg"));
            if (m.containsKey("snapshot")) result.put("snapshot", m.get("snapshot"));
            if (headers != null && !headers.isEmpty()) result.put("headers", headers);
            if (m.containsKey("muted")) result.put("muted", m.get("muted"));
            if (pin != null) result.put("cert_sha256", pin);
            if (decoder != null) result.put("decoder", decoder);
            if (m.containsKey("crop")) result.put("crop", CameraCrop.parse(m.get("crop")).fields());
            if (bufferMs != null) result.put("buffer_ms", bufferMs);
            if (fallback != null) result.put("fallback", fallback);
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

    /** True when the source plays in MjpegPlayer (zero video decoder) rather than ExoPlayer or WebView. */
    static boolean imageStream(CardSpec spec) {
        return spec.video != null && (spec.video.containsKey("mjpeg") || spec.video.containsKey("snapshot"));
    }

    /** Up to 6 compact native metric / progress rows (label, optional value, optional 0..100 progress, optional color). */
    static List<Map<String, Object>> metrics(Object value) {
        if (!(value instanceof List)) throw bad("metrics");
        List<?> items = (List<?>) value;
        if (items.isEmpty() || items.size() > 6) throw bad("metrics");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : items) {
            Map<String, Object> m = object(item, "metrics");
            for (String field : m.keySet())
                if (!Arrays.asList("label", "value", "progress", "color").contains(field)) throw bad("metrics");
            Object lbl = m.get("label");
            if (!(lbl instanceof String) || ((String) lbl).trim().isEmpty() || ((String) lbl).length() > 32)
                throw bad("metrics");
            Map<String, Object> row = Json.fields("label", lbl);
            if (m.containsKey("value")) {
                Object val = m.get("value");
                if (!(val instanceof String) || ((String) val).length() > 32) throw bad("metrics");
                row.put("value", val);
            }
            if (m.containsKey("progress")) {
                try {
                    row.put("progress", Settings.integer(m.get("progress"), "metrics.progress", 0, 100));
                } catch (Settings.Invalid invalid) { throw bad("metrics"); }
            }
            if (m.containsKey("color")) {
                if (!Style.validColor(m.get("color"))) throw bad("metrics");
                row.put("color", m.get("color"));
            }
            result.add(java.util.Collections.unmodifiableMap(row));
        }
        return java.util.Collections.unmodifiableList(result);
    }

    /** Sandboxed embedded web / Lovelace widget specification. Mutually exclusive with video and wall. */
    static Map<String, Object> webSpec(Object value) {
        Map<String, Object> w = object(value, "web");
        for (String field : w.keySet())
            if (!Arrays.asList("url", "height", "zoom", "interactive").contains(field)) throw bad("web");
        if (!url(w.get("url"), false)) throw bad("web");
        Object inter = w.getOrDefault("interactive", false);
        if (!(inter instanceof Boolean)) throw bad("web");
        try {
            int height = Settings.integer(w.getOrDefault("height", 0), "web.height", 0, 900);
            if (height != 0 && height < 120) throw bad("web");
            int zoom = Settings.integer(w.getOrDefault("zoom", 100), "web.zoom", 50, 200);
            return java.util.Collections.unmodifiableMap(Json.fields(
                    "url", w.get("url"), "height", height, "zoom", zoom, "interactive", inter));
        } catch (Settings.Invalid invalid) { throw bad("web"); }
    }

    /**
     * Up to six buttons. Each has an id, an action (event, expand or dismiss), and a label, an icon
     * (`mdi:` or `emoji:`) or both; `keep: true` on an event button reports the press without ending the
     * card (PLAN-20261201-monitor-buttons).
     */
    static List<Map<String, Object>> buttons(Object value) {
        if (!(value instanceof List) || ((List<?>) value).size() > ButtonGrid.MAX) throw bad("buttons");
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
                        case "border_color": case "focus_border_color":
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
        this(doc, settings, false);
    }

    CardSpec(Map<String, Object> doc, Settings settings, boolean phoneReply) {
        this.phoneReply = phoneReply;
        privateOrigin = phoneReply;
        wall = null;
        Object requested = doc.getOrDefault("delivery", "now");
        if (!java.util.Arrays.asList("now", "on_pause", "next_available").contains(requested)) throw bad("delivery");
        delivery = doc.containsKey("delivery") ? (String)requested : null;
        Object wait = doc.getOrDefault("wait_s", 300);
        if (!(wait instanceof Number) || ((Number)wait).doubleValue() != ((Number)wait).intValue()
                || ((Number)wait).intValue() < 5 || ((Number)wait).intValue() > 900
                || doc.containsKey("wait_s") && !deferred()) throw bad("wait_s");
        waitSeconds = ((Number)wait).intValue();
        if (!(doc.getOrDefault("urgent", false) instanceof Boolean)) throw bad("urgent");
        urgent = Boolean.TRUE.equals(doc.get("urgent"));
        if (!(doc.getOrDefault("wake", false) instanceof Boolean)) throw bad("wake");
        wake = Boolean.TRUE.equals(doc.get("wake"));
        liveText = LiveText.enabled(doc);
        countdownUntil = LiveText.until(doc, liveText);
        title = text(doc, "title", 120);
        message = text(doc, "message", 1000);
        from = text(doc, "from", 40);
        Object key = doc.get("id");
        if (doc.containsKey("id") && !key(key)) throw bad("id");
        idGiven = key != null;
        id = key == null ? UUID.randomUUID().toString().replace("-", "").substring(0, 16) : (String) key;
        Object cat = doc.getOrDefault("category", "general");
        if (!(cat instanceof String) || !((String) cat).matches("[a-z0-9_]{1,32}")) throw bad("category");
        if (title.trim().isEmpty() && message.trim().isEmpty() && !doc.containsKey("image")
                && !doc.containsKey("video") && !doc.containsKey("metrics") && !doc.containsKey("web"))
            throw new Api.Failure(400, "empty card");
        Map<String, Object> stillImage = doc.containsKey("image") ? image(doc.get("image"), phoneReply) : null;
        Map<String, Object> videoFields = doc.containsKey("video") ? object(doc.get("video"), "video") : null;
        video = videoFields == null ? null : video(videoFields);
        web = doc.containsKey("web") ? webSpec(doc.get("web")) : null;
        if (web != null && video != null) throw bad("web");
        metrics = doc.containsKey("metrics") ? metrics(doc.get("metrics")) : java.util.Collections.emptyList();
        long timestamp = 0;
        if (videoFields != null && videoFields.containsKey("preview")) {
            Map<String, Object> preview = object(videoFields.get("preview"), "video");
            Object stamp = preview.get("timestamp");
            boolean hasHeaders = preview.size() == 3 && preview.containsKey("url") && preview.containsKey("headers")
                    && url(preview.get("url"), false);
            if (stillImage != null || (preview.size() != 2 && !hasHeaders) || !(stamp instanceof Number)
                    || ((Number)stamp).doubleValue() != ((Number)stamp).longValue()
                    || ((Number)stamp).longValue() <= 0 || ((Number)stamp).longValue() > 253402300799L)
                throw bad("video");
            timestamp = ((Number)stamp).longValue();
            if (hasHeaders) {
                Map<String, String> headers = RequestHeaders.parse(preview.get("headers"), "video");
                stillImage = Json.fields("url", preview.get("url"));
                if (!headers.isEmpty()) stillImage.put("headers", headers);
            } else if (key(preview.get("key"))) stillImage = Json.fields("key", preview.get("key"));
            else if (url(preview.get("url"), false)) stillImage = Json.fields("url", preview.get("url"));
            else throw bad("video");
        }
        image = stillImage;
        previewTimestamp = timestamp;
        buttons = buttons(doc.getOrDefault("buttons", java.util.Collections.emptyList()));
        replySession = SharedReply.session(doc);
        if (replySession != null)
            for (Map<String,Object> button : buttons)
                if ("event".equals(button.get("action")) && !Boolean.TRUE.equals(button.get("keep")))
                    throw bad("buttons");
        Object p = doc.getOrDefault("priority", "normal");
        if (!(p instanceof String) || !((String) p).matches("low|normal|high|critical")) throw bad("priority");
        priority = (String) p;
        if (deferred() && (!holdable() || !Boolean.FALSE.equals(doc.getOrDefault("announce", false)))) throw bad("delivery");
        try {
            synchronized (settings) {
                category = settings.categoryId((String) cat);
                Object look = doc.get("look");
                String effectiveLook = null;
                if (doc.containsKey("look")) {
                    if (!(look instanceof String)) throw bad("look");
                    effectiveLook = settings.resolveExternalLookId((String) look);
                    if (!settings.hasLook(effectiveLook)) throw bad("look");
                }
                // A card must still arrive after Pro ends, so it takes its category's Look instead.
                replacedLook = settings.lockedLook(effectiveLook) ? effectiveLook : null;
                requestedLook = replacedLook == null ? effectiveLook : null;
                Map<String, Object> rawStyle = object(doc.getOrDefault("style", Json.fields()), "style");
                requestedStyle = rawStyle.isEmpty()
                        ? java.util.Collections.emptyMap()
                        : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(rawStyle));
                Style base = LookFields.implied(settings.resolve(category, requestedLook, rawStyle), rawStyle);
                style = doc.containsKey("icon") ? base.merge(Json.fields("icon", doc.get("icon")), "style") : base;
            }
        } catch (Settings.Invalid invalid) { throw bad("style"); }
    }

    private CardSpec(CardSpec source, String id, Style style) {
        this(source, id, style, source.title, source.video, source.wall);
    }

    private CardSpec(CardSpec source, String id, Style style, String title, Map<String, Object> video, List<CardSpec> wall) {
        this(source, id, style, title, video, wall, false);
    }

    /** Tells the sender which Look was left out. */
    Map<String, Object> withReplacedLook(Map<String, Object> answer) {
        if (replacedLook != null) answer.put("look_replaced", replacedLook);
        return answer;
    }

    /** A Gaming glance never constructs hidden media, actions or accessibility content. */
    CardSpec pill() {
        return new CardSpec(this, id, style, title.isEmpty() ? "Activity" : title, null, null, true);
    }

    private CardSpec(CardSpec source, String id, Style style, String title, Map<String, Object> video,
            List<CardSpec> wall, boolean pill) {
        this(source, id, style, title, video, wall, pill, source.wake);
    }

    private CardSpec(CardSpec source, String id, Style style, String title, Map<String, Object> video,
            List<CardSpec> wall, boolean pill, boolean wake) {
        this.id = id;
        this.style = style;
        this.title = title;
        this.video = video;
        this.wall = wall;
        this.web = (pill || wall != null) ? null : source.web;
        this.metrics = pill ? java.util.Collections.emptyList() : source.metrics;
        idGiven = source.idGiven;
        phoneReply = source.phoneReply;
        owner = source.owner;
        showBefore = source.showBefore;
        delivery = source.delivery;
        waitSeconds = source.waitSeconds;
        urgent = source.urgent;
        this.wake = wake;
        liveText = source.liveText;
        countdownUntil = source.countdownUntil;
        voice = source.voice;
        privateOrigin = source.privateOrigin;
        redacted = source.redacted;
        forceMute = source.forceMute;
        category = source.category;
        message = pill ? "" : source.message;
        from = pill ? "" : source.from;
        priority = source.priority;
        requestedLook = source.requestedLook;
        replacedLook = source.replacedLook;
        requestedStyle = source.requestedStyle;
        previewTimestamp = wall != null ? 0 : source.previewTimestamp;
        image = (pill || wall != null) ? null : source.image;
        buttons = pill ? java.util.Collections.emptyList() : source.buttons;
        replySession = pill ? null : source.replySession;
    }

    /** Words for speech. A clock or countdown would be old before it is heard. */
    String spoken(String text) { return liveText ? LiveText.spoken(text) : text; }

    CardSpec withId(String id) { return new CardSpec(this, id, style); }

    /** Layout and clipping must agree even for media with no actions. */
    boolean requiresCardLayout() {
        return image != null || video != null || wall != null || web != null
                || !metrics.isEmpty() || !buttons.isEmpty();
    }

    /** A camera wall page: this card's identity, style and buttons with the given cells and no video of its own. */
    CardSpec asWall(List<CardSpec> cells, String title) {
        return new CardSpec(this, id, style, title, null, java.util.Collections.unmodifiableList(new ArrayList<>(cells)));
    }

    /** Only for the noninteractive, local Settings gallery. No request field enables a preview. */
    CardSpec preview(Look sample) { return new CardSpec(this, id, style.merge(sample.style, "look")); }

    CardSpec silent() { return new CardSpec(this, id, style.merge(Json.fields("sound", "none"), "style")); }

    /** An away card never wakes the screen, never stays sticky, and expires before attachment at showBefore. */
    CardSpec fromAway(long showBefore) {
        if (showBefore <= 0) throw new IllegalArgumentException("showBefore");
        Style nextStyle = sticky() ? style.merge(Json.fields("duration", 120), "style") : style;
        CardSpec copy = new CardSpec(this, id, nextStyle, title, video, wall, false, false);
        copy.showBefore = showBefore;
        return copy;
    }

    /** Muted, silent tour stream/page copy; test samples also disable focus (12s lifetime uses monotonic clock). */
    CardSpec forTour(String cardId, boolean test) {
        Map<String, Object> patch = Json.fields("sound", "none", "audio_focus", "none",
                "focus_while_shown", false, "video_sound", "off", "duration", 0, "sticky_cap", 0, "stacking", "stack");
        if (test) {
            patch.put("focus", "never");
        }
        Style nextStyle = style.merge(patch, "style");
        Map<String, Object> nextVideo = video;
        if (video != null) {
            nextVideo = new java.util.LinkedHashMap<>(video);
            nextVideo.put("muted", true);
        }
        List<CardSpec> nextWall = null;
        if (wall != null) {
            List<CardSpec> cells = new ArrayList<>(wall.size());
            for (CardSpec cell : wall) cells.add(cell.forTour(cardId, test));
            nextWall = java.util.Collections.unmodifiableList(cells);
        }
        CardSpec copy = new CardSpec(this, cardId, nextStyle, title, nextVideo, nextWall);
        copy.forceMute = true;
        return copy;
    }

    boolean deferred() { return delivery != null && !"now".equals(delivery); }
    boolean localPhotoControlsOnly() {
        if (!phoneReply || image == null || video != null || wall != null || buttons.isEmpty()) return false;
        for (Map<String, Object> button : buttons) {
            Object action = button.get("action");
            if (!"expand".equals(action) && !"dismiss".equals(action)) return false;
        }
        return true;
    }
    boolean holdable() {
        return video == null && wall == null && web == null && metrics.isEmpty()
                && (buttons.isEmpty() || localPhotoControlsOnly())
                && replySession == null && !voice && !redacted;
    }
    boolean immediate() { return urgent || rank() >= 2 || "doorbell".equals(category); }

    boolean sticky() { return style.fields.get("duration").equals(0); }
    int rank() { return java.util.Arrays.asList("low", "normal", "high", "critical").indexOf(priority); }
}
