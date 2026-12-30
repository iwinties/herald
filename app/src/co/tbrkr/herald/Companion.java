package co.tbrkr.herald;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Closed, local phone API. Project fields explicitly in both directions. */
final class Companion {
    private static final String ROOT = "/v1/companion";
    private static final String CARD = ROOT + "/cards";
    static final String IMAGES = ROOT + "/images";
    static final String LOOK_CODE = ROOT + "/looks/resolve";
    private static final String CAMERAS = ROOT + "/cameras";
    private static final String CAMERA = CAMERAS + "/";
    private static final String CLIENTS = ROOT + "/clients";
    private static final String CLIENT = CLIENTS + "/";
    private static final String SECRETS = ROOT + "/secrets";
    private static final String ANCS = ROOT + "/ancs/status";
    private static final String AWAY = ROOT + "/away";
    private static final String AWAY_PASS = AWAY + "/pass";
    private static final String AWAY_LINK = AWAY + "/link";
    private final Backend backend;
    private final Auth auth;
    private final Settings settings;
    private final CardBoard board;
    private final String id;
    private final Entitlements license;
    private final PhoneLooks phoneLooks;
    private final PhoneImages photos;
    private volatile AwayInbox awayInbox;
    private volatile AwayLink awayLink;

    void attachAway(AwayInbox inbox, AwayLink link) {
        this.awayInbox = inbox;
        this.awayLink = link;
    }

    Companion(Backend backend, Auth auth, Settings settings, CardBoard board, String id, Entitlements license, PhoneLooks phoneLooks,
            PhoneImages photos) {
        this.phoneLooks = phoneLooks;
        this.photos = photos;
        this.backend = backend;
        this.auth = auth;
        this.settings = settings;
        this.board = board;
        this.id = id;
        this.license = license;
    }

    static String key(Object v) {
        if (!(v instanceof String) || !((String)v).matches("[a-z0-9_-]{1,32}")) throw CardSpec.bad("key");
        return (String)v;
    }

    static String text(Map<?,?> doc, String field, int max) {
        Object value = doc.get(field);
        if (!(value instanceof String) || ((String)value).length() > max) throw CardSpec.bad(field);
        return (String)value;
    }

    static void allow(Map<?,?> doc, String... fields) {
        if (!Arrays.asList(fields).containsAll(doc.keySet())) throw CardSpec.bad("field");
    }

    private static Api.Failure method() { return new Api.Failure(405, "method not allowed"); }
    private static Api.Failure denied() { return new Api.Failure(403, "access denied"); }

    Map<String,Object> handle(Http.Request req, InputStream in, String path, Auth.Client client) throws IOException {
        boolean get = req.method.equals("GET"), post = req.method.equals("POST"), delete = req.method.equals("DELETE");
        if (ROOT.equals(path)) {
            if (!get) throw method();
            boolean pro = license.isPro();
            List<Map<String,Object>> looks = new ArrayList<>();
            for (Map<String,Object> look : settings.looks()) {
                String name = (String)look.get("id");
                if (pro || (!Entitlements.isProBuiltinLook(name) && settings.availableLook(name)))
                    looks.add(Json.fields("id", name, "name", look.get("name")));
            }
            List<Map<String,Object>> categories = new ArrayList<>();
            for (Map<String,Object> cat : settings.categories()) {
                categories.add(Json.fields(
                        "id", cat.get("id"),
                        "name", cat.get("name"),
                        "look", cat.get("look"),
                        "builtin", cat.get("builtin")));
            }
            Map<String,Object> summary = Json.fields("ok", true, "id", id, "name", settings.name(), "role", client.role.key, "pro", pro,
                    "companion_pro", license.isCompanionPro(), "reply_limit", license.policy.replies(pro),
                    "cameras", client.role == Auth.Role.SENDER || board.guest() ? Collections.emptyList() : backend.cameraProfiles().summaries(),
                    "studio_v1", client.role == Auth.Role.HOUSEHOLD,
                    "look_resolve_v1", client.role != Auth.Role.SENDER,
                    "manager_v1", client.role.canManage(),
                    "images_v1", true,
                    "announce_options_v1", true,
                    "outputs", backend.availableOutputs(),
                    "camera_discovery_v1", client.role.canManage(),
                    "ancs_v1", client.role.canManage(),
                    "away_v1", awayInbox != null ? awayInbox.companionSummary()
                            : Json.fields("state", "off", "reason", null, "paid_through", null),
                    "looks", looks,
                    "categories", categories);
            if (client.role.canManage()) {
                summary.put("viewing_v1", true);
                summary.put("panels_v1", true);
                summary.put("tours_v1", true);
            }
            return summary;
        }
        if (path.equals(ROOT + "/looks")) {
            if (client.role != Auth.Role.HOUSEHOLD) throw denied();
            if (!post) throw method();
            Map<String,Object> design = Api.body(req, in);
            synchronized (board) {
                if (board.guest()) throw new Api.Failure(409, "privacy");
                return phoneLooks.submit(client, design);
            }
        }
        if (LOOK_CODE.equals(path)) {
            if (client.role == Auth.Role.SENDER) throw denied();
            if (!post) throw method();
            return backend.lookGallery().resolve(Api.body(req, in));
        }
        if (CAMERAS.equals(path)) {
            if (!client.role.canManage()) throw denied();
            if (!get) throw method();
            return Json.fields("ok", true, "cameras", board.guest() ? Collections.emptyList() : backend.cameraProfiles().details());
        }
        // Only POST: these words stay usable as camera IDs for PUT and DELETE below.
        if (post && path.equals(CAMERA + "discover") || post && path.equals(CAMERA + "probe")) {
            if (!client.role.canManage()) throw denied();
            Map<String,Object> doc = Api.body(req, in);
            return path.endsWith("discover") ? backend.cameraDiscovery().discover(doc) : backend.cameraDiscovery().probe(doc);
        }
        if (path.startsWith(CAMERA)) {
            if (!client.role.canManage()) throw denied();
            String name = key(path.substring(CAMERA.length()));
            if (delete) {
                backend.cameraProfiles().remove(name);
                return Json.fields("ok", true);
            }
            if (!req.method.equals("PUT")) throw method();
            CameraProfiles.Profile profile = backend.cameraProfiles().put(name, Api.body(req, in));
            return Json.fields("ok", true, "camera", profile.summary());
        }
        if (ANCS.equals(path)) {
            if (!client.role.canManage()) throw denied();
            if (!get) throw method();
            return backend.ancsStatus();
        }
        if (AWAY.equals(path)) {
            if (client.role != Auth.Role.MANAGER) throw denied();
            if (!post) throw method();
            Map<String, Object> doc = Api.body(req, in);
            allow(doc, "enabled");
            if (!(doc.get("enabled") instanceof Boolean)) throw CardSpec.bad("enabled");
            if (awayInbox == null) throw new Api.Failure(409, "no_pass");
            return awayInbox.setEnabled((Boolean) doc.get("enabled"));
        }
        if (AWAY_PASS.equals(path)) {
            if (!post) throw method();
            if (req.contentLength > AwaySeal.MAX_PASS_BODY_BYTES) throw new Api.Failure(400, "bad pass");
            Map<String, Object> doc = Api.body(req, in);
            allow(doc, "pass", "ticket");
            if (!(doc.get("pass") instanceof String) || !(doc.get("ticket") instanceof String)) {
                throw CardSpec.bad("pass");
            }
            String rawPass = (String) doc.get("pass");
            String rawTicket = (String) doc.get("ticket");
            if (!AwaySeal.passFrameFits(rawPass, rawTicket)) throw new Api.Failure(400, "bad pass");
            if (awayInbox == null) throw new Api.Failure(503, "no_connection");
            long through = awayInbox.acceptPass(rawPass, rawTicket);
            return Json.fields("ok", true, "paid_through", through);
        }
        if (AWAY_LINK.equals(path)) {
            if (delete) {
                if (awayInbox != null) awayInbox.deleteLinkForOwner(client.opaqueId());
                return Json.fields("ok", true);
            }
            if (!post) throw method();
            if (awayLink == null) throw new Api.Failure(409, "off");
            return awayLink.requestLink(client.opaqueId());
        }
        if (SECRETS.equals(path)) {
            if (!client.role.canManage()) throw denied();
            if (!get) throw method();
            Map<String, Object> out = Json.fields("ok", true);
            out.putAll(settings.companionSecrets());
            return out;
        }
        if (CLIENTS.equals(path)) {
            if (!client.role.canManage()) throw denied();
            if (!get) throw method();
            return Json.fields("ok", true, "clients", auth.managedClients(client));
        }
        if (path.startsWith(CLIENT)) {
            if (!client.role.canManage()) throw denied();
            if (!delete) throw method();
            String targetId = path.substring(CLIENT.length());
            if (!targetId.matches("[0-9a-f]{16}")) throw CardSpec.bad("client");
            if (!auth.removeById(targetId)) throw new Api.Failure(404, "unknown client");
            board.tick();
            return Json.fields("ok", true);
        }
        if (IMAGES.equals(path)) {
            if (!post) throw method();
            if (board.guest()) throw new Api.Failure(409, "privacy");
            byte[] upload = Http.readBody(in, (int)req.contentLength);
            synchronized (board) {
                if (board.guest()) throw new Api.Failure(409, "privacy");
                return Json.fields("ok", true, "image_key", photos.put(client, upload));
            }
        }
        if (CARD.equals(path)) {
            if (!post) throw method();
            return send(Api.body(req, in), client);
        }
        if (path.startsWith(CARD + "/")) {
            String phoneId = key(path.substring(CARD.length() + 1));
            String internal = client.scopedId("card", phoneId);
            if (delete) return Json.fields("ok", true, "found", board.delete(internal));
            if (!get) throw method();
            return result(phoneId, board.detail(internal, true));
        }
        if (path.equals(ROOT + "/announce")) {
            if (!post) throw method();
            return announce(Api.body(req, in), client);
        }
        throw new Api.Failure(404, "unknown route");
    }

    private Map<String,Object> result(String key, Map<String,Object> answer) {
        return Json.fields("ok", true, "id", key, "state", answer.get("state"),
                "reason", answer.get("reason"), "button", answer.get("button"), "shown", answer.get("shown"));
    }

    private static final String[] EXPAND_IDS = {
        "expand", "_herald_expand", "_herald_expand_1", "_herald_expand_2", "_herald_expand_3", "_herald_expand_4"
    };

    private static String expandButtonId(List<Map<String,Object>> buttons) {
        java.util.Set<Object> used = new java.util.HashSet<>();
        for (Map<String,Object> b : buttons) used.add(b.get("id"));
        for (String candidate : EXPAND_IDS) {
            if (!used.contains(candidate)) return candidate;
        }
        return EXPAND_IDS[EXPAND_IDS.length - 1];
    }

    /** Dispatches an already-authorized away request through Companion.send without touching local routes. */
    String handleAway(Auth.Client client, String method, String path, Map<String, Object> body, long showBefore) {
        if (client == null) return "owner_removed";
        if (!"POST".equals(method) || !CARD.equals(path)) return "not_allowed_from_away";
        try {
            send(body, client, showBefore);
            return null;
        } catch (Api.Failure refused) {
            return refused.getMessage();
        }
    }

    private Map<String,Object> send(Map<String,Object> doc, Auth.Client client) {
        return send(doc, client, 0L);
    }

    private Map<String,Object> send(Map<String,Object> doc, Auth.Client client, long showBefore) {
        allow(doc, "id", "title", "message", "buttons", "duration", "look", "category", "camera", "image_key", "expandable");
        String phoneId = key(doc.get("id"));
        boolean hasDuration = doc.containsKey("duration");
        boolean hasCategory = doc.containsKey("category");
        Map<String,Object> card = Json.fields("id", client.scopedId("card", phoneId), "from", "Herald Companion");
        if (hasDuration) {
            Object duration = doc.get("duration");
            if (!(duration instanceof Number) || ((Number)duration).doubleValue() != ((Number)duration).intValue()
                    || ((Number)duration).intValue() < 3 || ((Number)duration).intValue() > 120)
                throw CardSpec.bad("duration");
            card.put("style", Json.fields("duration", duration));
        } else if (!hasCategory) {
            card.put("style", Json.fields("duration", 15));
        }
        if (hasCategory) {
            String category = text(doc, "category", 32);
            if (!settings.hasCategory(category)) throw CardSpec.bad("category");
            card.put("category", category);
        }
        if (doc.containsKey("title")) card.put("title", text(doc, "title", 80));
        if (doc.containsKey("message")) card.put("message", text(doc, "message", 500));
        if (doc.containsKey("look")) {
            String look = text(doc, "look", 64);
            if (!settings.hasLook(look)) throw CardSpec.bad("look");
            card.put("look", look);
        }
        List<Map<String,Object>> buttons = null;
        if (doc.containsKey("camera")) {
            if (client.role == Auth.Role.SENDER) throw denied();
            if (doc.containsKey("buttons")) throw CardSpec.bad("buttons");
            if (doc.containsKey("image_key")) throw CardSpec.bad("image_key");
            if (doc.containsKey("expandable")) throw CardSpec.bad("expandable");
            CameraProfiles.Profile profile = backend.cameraProfiles().get(key(doc.get("camera")));
            card.put("title", profile.name);
            card.put("video", profile.video());
            card.put("buttons", Arrays.asList(
                    Json.fields("id", "expand", "label", "Expand", "action", "expand"),
                    Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss")));
        } else if (doc.containsKey("buttons")) {
            Object value = doc.get("buttons");
            if (!(value instanceof List) || ((List<?>)value).isEmpty() || ((List<?>)value).size() > 4)
                throw CardSpec.bad("buttons");
            buttons = new ArrayList<>();
            for (Object choice : (List<?>)value) {
                if (!(choice instanceof Map)) throw CardSpec.bad("buttons");
                Map<?,?> row = (Map<?,?>)choice;
                allow(row, "id", "label");
                String label = text(row, "label", 24).trim();
                if (label.isEmpty()) throw CardSpec.bad("label");
                buttons.add(Json.fields("id", key(row.get("id")), "label", label, "action", "event"));
            }
            card.put("buttons", buttons);
        }
        if (doc.containsKey("expandable")) {
            if (!doc.containsKey("image_key") || !(doc.get("expandable") instanceof Boolean))
                throw CardSpec.bad("expandable");
        }
        if (doc.containsKey("image_key")) {
            card.put("image", Json.fields("photo", photos.name(client, key(doc.get("image_key")))));
            if (!Boolean.FALSE.equals(doc.get("expandable"))) {
                if (buttons == null) {
                    card.put("buttons", Arrays.asList(
                            Json.fields("id", "expand", "label", "Expand", "action", "expand", "icon", "mdi:fullscreen"),
                            Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss")));
                } else {
                    buttons.add(Json.fields("id", expandButtonId(buttons), "label", "Expand", "action", "expand", "icon", "mdi:fullscreen"));
                }
            }
        }
        CardSpec spec = new CardSpec(card, settings, true);
        if (showBefore > 0) spec = spec.fromAway(showBefore);
        spec.owner = client.opaqueId();
        settings.enforceCard(spec);
        return result(phoneId, board.post(spec));
    }

    private Map<String,Object> announce(Map<String,Object> doc, Auth.Client client) {
        allow(doc, "request_id", "text", "audio", "output", "chime", "audio_focus", "volume", "urgent");
        if (doc.containsKey("text") == doc.containsKey("audio")) throw CardSpec.bad("announcement");
        String key = key(doc.get("request_id"));
        Map<String,Object> source = Json.fields("request_id", client.scopedId("voice", key));
        announceOptions(doc, source);
        if (doc.containsKey("text")) {
            String message = text(doc, "text", 500).trim();
            if (message.isEmpty()) throw CardSpec.bad("text");
            source.put("text", message);
        } else {
            Object audio = doc.get("audio");
            if (!(audio instanceof String)) throw CardSpec.bad("audio");
            if (((String)audio).length() > 2796204) throw new Api.Failure(413, "audio too large");
            String encoded = (String)audio;
            // Phone senders may attach one inline, unwrapped MPEG-4 recording, never a playlist.
            if (encoded.length() % 4 != 0 || encoded.indexOf(' ') >= 0 || encoded.indexOf('\n') >= 0
                    || encoded.indexOf('\r') >= 0 || encoded.indexOf('\t') >= 0) throw CardSpec.bad("audio");
            source.put("audio", audio);
        }
        AnnounceSpec spec = new AnnounceSpec(source, settings);
        if (spec.audio != null) {
            byte[] data = spec.audio;
            if (data.length < 16 || data[4] != 'f' || data[5] != 't' || data[6] != 'y' || data[7] != 'p')
                throw CardSpec.bad("audio");
            int size = java.nio.ByteBuffer.wrap(data).getInt();
            if (size < 16 || size > data.length) throw CardSpec.bad("audio");
        }
        String silence = board.audioSilenceReason(spec.urgent);
        if (silence != null) throw new Api.Failure(409, silence);
        Map<String,Object> result = backend.announce(spec);
        return Json.fields("ok", true, "job", result.get("job"));
    }

    /**
     * Copies the phone's audio choices. Stricter than the full API: a phone names no stored clip as its
     * chime, and an out-of-range volume is refused instead of clamped. An omitted field keeps the TV default.
     */
    private static void announceOptions(Map<String,Object> doc, Map<String,Object> source) {
        oneOf(doc, source, "output", "auto", "tv", "speaker");
        oneOf(doc, source, "audio_focus", "none", "duck", "pause");
        for (String flag : new String[]{"chime", "urgent"}) {
            if (!doc.containsKey(flag)) continue;
            if (!(doc.get(flag) instanceof Boolean)) throw CardSpec.bad(flag);
            source.put(flag, doc.get(flag));
        }
        if (doc.containsKey("volume")) {
            Object level = doc.get("volume");
            if (!(level instanceof Number) || ((Number)level).doubleValue() != ((Number)level).intValue()
                    || ((Number)level).intValue() < 0 || ((Number)level).intValue() > 100) throw CardSpec.bad("volume");
            source.put("volume", ((Number)level).intValue());
        }
    }

    private static void oneOf(Map<String,Object> doc, Map<String,Object> source, String field, String... choices) {
        if (!doc.containsKey(field)) return;
        Object value = doc.get(field);
        if (!(value instanceof String) || !Arrays.asList(choices).contains(value)) throw CardSpec.bad(field);
        source.put(field, value);
    }
}
