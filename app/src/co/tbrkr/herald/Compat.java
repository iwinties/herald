package co.tbrkr.herald;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/** The optional TvOverlay protocol. Only this listener accepts allowlisted, unpaired senders. */
final class Compat {
    private static final int WEEK = 604800;
    /** The shortest card Herald draws, in seconds. */
    private static final int SHORTEST = 3;
    /** TvOverlay corner names, each followed by Herald's placement. */
    private static final String[] CORNERS = {"top_start", "top_left", "top_end", "top_right",
            "bottom_start", "bottom_left", "bottom_end", "bottom_right"};
    /** PiPup sends a number: its Position enum in order, from github.com/rogro82/PiPup PopupProps.kt. */
    private static final String[] PIPUP = {"top_right", "top_left", "bottom_right", "bottom_left", "center"};
    private final Settings settings;
    private final Backend backend;
    private final RequestIds ids;
    private final CardBoard cards;
    private final ChipBoard chips;
    private final LongSupplier clock;
    private final String device, version;

    /** The device is this TV's stable id, the same one mDNS, the native API and MQTT give. */
    Compat(Settings settings, CardBoard cards, ChipBoard chips, LongSupplier clock, Backend backend, RequestIds ids,
            String device, String version) {
        this.backend = backend;
        this.ids = ids;
        this.settings = settings;
        this.cards = cards;
        this.chips = chips;
        this.clock = clock;
        this.device = device;
        this.version = version;
    }

    static Map<String,Object> config(Map<String,Object> document) {
        return Settings.object(Settings.object(document.get("compat"), "compat").get("tvoverlay"), "tvoverlay");
    }

    private Map<String,Object> authorize(String peer, int port) {
        Map<String,Object> cfg = config(settings.document());
        if ((boolean)cfg.get("enabled") && ((Number)cfg.get("port")).intValue() == port) {
            for (Object range : (List<?>)cfg.get("allowed")) {
                if (Cidr.parse((String)range).matches(peer)) return cfg;
            }
        }
        throw new Api.Failure(403, "sender not allowed");
    }

    void handle(String peer, int port, InputStream in, OutputStream out) throws IOException {
        int status = 200;
        String message;
        Map<String,Object> result = null;
        try {
            authorize(peer, port);
            Http.Request request = Http.readHead(in);
            int query = request.target.indexOf('?');
            String path = query < 0 ? request.target : request.target.substring(0, query);
            boolean card = path.equals("/notify");
            boolean fixed = path.equals("/notify_fixed");
            if (request.contentLength > (card || fixed ? 1572864 : 65536))
                throw new Api.Failure(413, "body too large");
            boolean read = reads(path);
            if (!card && !fixed && !read && !ignored(path)) throw new Api.Failure(404, "unknown path");
            if (!request.method.equals(read ? "GET" : "POST")) throw new Api.Failure(405, "method not allowed");
            if (read) {
                Http.readBody(in, (int)request.contentLength);
                result = report(path, port);
                message = null;
            } else if (card || fixed) {
                Map<String,Object> doc = Api.body(request, in);
                // A sender may have lost permission while uploading.
                Map<String,Object> cfg = authorize(peer, port);
                try {
                    if (card) show(clean(doc, true), (String)cfg.get("category"));
                    else fixed(clean(doc, false));
                } catch (Api.Failure failure) {
                    throw new Api.Failure(400, failure.getMessage());
                }
                message = "Notification received";
            } else {
                Http.readBody(in, (int)request.contentLength);
                message = "ignored by Herald";
            }
        } catch (Http.BadRequest invalid) {
            status = 400;
            message = "bad request";
        } catch (Api.Failure failure) {
            status = failure.status;
            message = failure.getMessage();
        }
        Http.write(out, status, Json.stringify(result != null ? Json.fields("success", true, "result", result)
                : Json.fields("success", status == 200, "message", message)));
    }

    /** TvOverlay settings that senders write and Herald keeps in its own settings. */
    private static boolean ignored(String path) {
        switch (path) {
            case "/set/overlay": case "/set/notifications": case "/set/settings": case "/set/mqtt":
            case "/set/screen_on": case "/add_notification_layout": case "/delete_notification_layout":
                return true;
            default: return false;
        }
    }

    // TvOverlay's /get/mqtt and /get/fixed_notifications stay unknown: they would show the broker
    // and the chips of other senders.
    private static boolean reads(String path) {
        switch (path) {
            case "/get": case "/get/status": case "/get/settings": case "/get/notifications": case "/get/overlay":
            case "/notifications":
                return true;
            default: return false;
        }
    }

    /**
     * What a sender may read: this TV's id and name, and the settings TvOverlay has a name for.
     * It never holds tokens, paired devices, broker details, card contents or camera addresses.
     */
    private Map<String,Object> report(String path, int port) {
        Map<String,Object> display = settings.display();
        Map<String,Object> style = settings.resolve((String)config(settings.document()).get("category"), null).fields;
        boolean dnd = (boolean)display.get("dnd");
        Map<String,Object> overlay = Json.fields("overlayVisibility", display.get("tint_opacity"),
                "clockOverlayVisibility", (boolean)display.get("clock_enabled")
                        ? Math.min(95, Style.alpha((String)display.get("clock_color")) * 100 / 255) : 0);
        // TvOverlay has no name for Herald's other places, such as center.
        for (int i = 0; i < CORNERS.length; i += 2)
            if (CORNERS[i + 1].equals(style.get("placement"))) overlay.put("hotCorner", CORNERS[i]);
        Map<String,Object> all = Json.fields(
                "status", Json.fields("id", device, "version", version, "isScreenOn", backend.screenOn(),
                        "permissionState", backend.overlayAllowed() ? "GRANTED" : "DENIED"),
                "settings", Json.fields("deviceName", settings.name(), "remotePort", port,
                        "pixelShift", display.get("pixel_shift")),
                "notifications", Json.fields("displayNotifications", !dnd && (boolean)style.get("show_here"),
                        "displayFixedNotifications", !dnd && !"on_demand".equals(display.get("chip_visibility")),
                        "notificationDuration", style.get("duration")),
                "overlay", overlay);
        return path.equals("/get") ? all
                : Settings.object(all.get(path.substring(path.lastIndexOf('/') + 1)), "section");
    }

    /**
     * One message in the form the mappings below read. Senders write the same value in several ways:
     * null, "" or a color of "#" for not set, a number as text, and second names for some fields.
     */
    private static Map<String,Object> clean(Map<String,Object> src, boolean card) {
        Map<String,Object> doc = new LinkedHashMap<>();
        src.forEach((key, value) -> { if (value != null) doc.put(key, value); });
        Object id = doc.get("id");
        if (id instanceof Number && ((Number)id).doubleValue() == ((Number)id).longValue())
            id = Long.toString(((Number)id).longValue());
        // TvOverlay takes any text. The same text gives the same id, so updates and deletes still match.
        if (id instanceof String && !((String)id).isEmpty() && !CardSpec.key(id))
            id = UUID.nameUUIDFromBytes(((String)id).getBytes(StandardCharsets.UTF_8)).toString();
        if (id != null) doc.put("id", id);
        if (card) {
            unset(doc, "id", "corner", "video", "duration", "seconds", "position");
            second(doc, "source", "appTitle");
            second(doc, "duration", "seconds");
            second(doc, "smallIconColor", "color");
            color(doc, "smallIconColor");
            for (String key : new String[]{"duration", "position"}) {
                Object value = doc.get(key);
                if (value instanceof String && ((String)value).matches("[0-9]{1,4}"))
                    doc.put(key, Integer.valueOf((String)value));
            }
        } else {
            unset(doc, "icon");
            second(doc, "message", "text");
            second(doc, "messageColor", "textColor");
            for (String key : new String[]{"messageColor", "iconColor", "backgroundColor", "borderColor"}) color(doc, key);
        }
        return doc;
    }

    private static void unset(Map<String,Object> doc, String... keys) {
        for (String key : keys) if ("".equals(doc.get(key))) doc.remove(key);
    }

    private static void second(Map<String,Object> doc, String key, String other) {
        if (!doc.containsKey(key)) copy(doc, other, doc, key);
    }

    private static void color(Map<String,Object> doc, String key) {
        Object value = doc.get(key);
        if ("".equals(value) || "#".equals(value)) doc.remove(key);
        else if (value instanceof String && Style.validColor("#" + value)) doc.put(key, "#" + value);
    }

    private void show(Map<String,Object> doc, String category) {
        // Senders such as ha-tvoverlay_ui probe connectivity with POST /notify {}.
        if (doc.isEmpty()) return;
        Object seconds = doc.get("duration");
        boolean brief = seconds instanceof Number
                && (((Number)seconds).doubleValue() == 1 || ((Number)seconds).doubleValue() == 2);
        if (brief) doc.put("duration", SHORTEST);
        CardSpec spec = card(doc, category);
        settings.enforceCard(spec);
        // Senders take a card away by sending it again for a second. Drawing it again would repeat its
        // sound and speech, so a card that is still here just ends.
        if (brief && doc.containsKey("id") && cards.delete(spec.id)) return;
        SpokenCards.post(spec, false, null, settings, backend, cards, ids);
    }

    private static void copy(Map<String,Object> src, String key, Map<String,Object> dest, String target) {
        if (src.containsKey(key)) dest.put(target, src.get(key));
    }

    private CardSpec card(Map<String,Object> src, String category) {
        Map<String,Object> doc = Json.fields("category", category);
        for (String key : new String[]{"id", "title", "message"}) copy(src, key, doc, key);
        copy(src, "source", doc, "from");
        for (String key : new String[]{"image", "largeIcon"}) {
            if (!src.containsKey(key)) continue;
            Object image = src.get(key);
            if (!(image instanceof String)) throw CardSpec.bad("image");
            String s = (String)image;
            if (Mdi.known(s)) {
                doc.put("image", Json.fields("icon", s));
                break;
            }
            if (s.isEmpty() || s.startsWith("mdi:")) continue;
            boolean url = s.regionMatches(true, 0, "http://", 0, 7) || s.regionMatches(true, 0, "https://", 0, 8);
            doc.put("image", Json.fields(url ? "url" : "data", s));
            break;
        }
        if (src.containsKey("video")) doc.put("video", Json.fields("url", src.get("video")));
        pipupMedia(src, doc);
        Map<String,Object> style = Json.fields();
        if (Mdi.known(src.get("smallIcon"))) doc.put("icon", src.get("smallIcon"));
        if (Style.validColor(src.get("smallIconColor"))) style.put("icon_color", src.get("smallIconColor"));
        copy(src, "duration", style, "duration");
        if (src.containsKey("corner")) {
            for (int i = 0; i < CORNERS.length; i += 2)
                if (CORNERS[i].equals(src.get("corner"))) style.put("placement", CORNERS[i + 1]);
            if (!style.containsKey("placement")) throw CardSpec.bad("style");
        } else if (src.containsKey("position")) {
            try {
                style.put("placement", PIPUP[Settings.integer(src.get("position"), "position", 0, PIPUP.length - 1)]);
            } catch (Settings.Invalid invalid) { throw CardSpec.bad("style"); }
        }
        doc.put("style", style);
        return new CardSpec(doc, settings);
    }

    /** PiPup nests its picture or video. Its web pages are left out: a web card needs the native API and Pro. */
    private static void pipupMedia(Map<String,Object> src, Map<String,Object> doc) {
        if (!src.containsKey("media")) return;
        Map<String,Object> media = CardSpec.object(src.get("media"), "json");
        for (String kind : new String[]{"video", "image"}) {
            if (media.get(kind) == null || doc.containsKey(kind)) continue;
            Object uri = CardSpec.object(media.get(kind), kind).get("uri");
            if (uri != null && !"".equals(uri)) doc.put(kind, Json.fields("url", uri));
        }
    }

    /** A chip draws built-in icons only, not a picture from a URL or sent as base64. */
    private static boolean picture(Object icon) {
        return icon instanceof String && ((String)icon).matches("(?i)https?://.*|[a-z0-9+/=\\s]{64,}");
    }

    private void fixed(Map<String,Object> src) {
        if (!CardSpec.key(src.get("id"))) throw CardSpec.bad("id");
        String id = (String)src.get("id");
        Object visible = src.getOrDefault("visible", true);
        if (!(visible instanceof Boolean)) throw CardSpec.bad("chip");
        if (!(boolean)visible) {
            chips.delete(id);
            return;
        }
        int ttl = expiration(src.getOrDefault("expiration", 0), clock.getAsLong() / 1000);
        if (ttl < 0) {
            chips.delete(id);
            return;
        }
        Map<String,Object> doc = Json.fields("expires", ttl);
        copy(src, "message", doc, "text");
        copy(src, "iconColor", doc, "color");
        // The chip keeps its text. Without text it would be empty, and ChipSpec refuses that.
        if (!picture(src.get("icon"))) copy(src, "icon", doc, "icon");
        Map<String,Object> style = Json.fields();
        if (Style.validColor(src.get("messageColor"))) copy(src, "messageColor", style, "text_color");
        if (Style.validColor(src.get("backgroundColor"))) copy(src, "backgroundColor", style, "background");
        if (Style.validColor(src.get("borderColor"))) {
            style.put("border", "thin");
            copy(src, "borderColor", style, "border_color");
        }
        Object shape = src.get("shape");
        if ("rectangular".equals(shape)) style.put("chip_shape", "rectangle");
        if ("circle".equals(shape) || "rounded".equals(shape)) style.put("chip_shape", shape);
        if (!style.isEmpty()) doc.put("style", style);
        chips.put(id, doc);
    }

    // Negative means delete. Saturate as we parse so even a long duration cannot overflow.
    private static int expiration(Object value, long now) {
        if (value instanceof Number) {
            double n = ((Number)value).doubleValue();
            if (n != Math.rint(n)) throw CardSpec.bad("chip");
            if (n >= 1000000000) {
                if (n <= now) return -1;
                n -= now;
            }
            return n < 0 ? -1 : (int)Math.min(WEEK, n);
        }
        if (!(value instanceof String)) throw CardSpec.bad("chip");
        String s = (String)value;
        if (s.isEmpty()) throw CardSpec.bad("chip");
        if (s.matches("-?[0-9]+")) {
            if (s.charAt(0) == '-') return s.matches("-0+") ? 0 : -1;
            int start = 0;
            while (start < s.length() - 1 && s.charAt(start) == '0') start++;
            String digits = s.substring(start);
            if (digits.length() > 15) return WEEK;
            long n = Long.parseLong(digits);
            if (n >= 1000000000L) {
                if (n <= now) return -1;
                n -= now;
            }
            return (int)Math.min(WEEK, n);
        }
        int[] scales = {365 * 86400, WEEK, 86400, 3600, 60, 1};
        int previous = -1, total = 0;
        for (int i = 0; i < s.length();) {
            int start = i, count = 0;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                count = Math.min(WEEK, count * 10 + s.charAt(i++) - '0');
            }
            if (i == start || i == s.length()) throw CardSpec.bad("chip");
            int unit = "ywdhms".indexOf(s.charAt(i++));
            if (unit <= previous) throw CardSpec.bad("chip");
            total = (int)Math.min(WEEK, total + (long)count * scales[unit]);
            previous = unit;
        }
        return total;
    }
}
