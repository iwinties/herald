package co.tbrkr.herald;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class Api {
    static final class Failure extends RuntimeException {
        final int status;

        Failure(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final RequestIds ids;
    private final CardBoard cards;
    private final ChipBoard chips;
    private final ImageStore images;
    private final Backend backend;
    private final Auth auth;
    final Companion companion;
    final PhoneLooks phoneLooks;
    final PhoneImages phoneImages;
    private final EventLog events;
    interface PortChange {
        void afterReply(int revision, int port);
    }

    private final Settings settings;
    private final PortChange portChange;
    private final String id, model, version;
    private final Entitlements entitlements;

    Api(Backend backend, Auth auth, EventLog events, Settings settings, PortChange portChange, String id, String model, String version,
            CardBoard cards, ChipBoard chips, ImageStore images, RequestIds ids) {
        this(backend, auth, events, settings, portChange, id, model, version, cards, chips, images, ids, Entitlements.memory(true));
    }

    Api(Backend backend, Auth auth, EventLog events, Settings settings, PortChange portChange, String id, String model, String version,
            CardBoard cards, ChipBoard chips, ImageStore images, RequestIds ids, Entitlements entitlements) {
        this.ids = ids;
        this.cards = cards;
        this.chips = chips;
        this.images = images;
        this.backend = backend;
        this.auth = auth;
        this.events = events;
        this.id = id;
        this.settings = settings;
        this.portChange = portChange;
        this.model = model;
        this.version = version;
        this.entitlements = entitlements == null ? Entitlements.memory(true) : entitlements;
        cards.configureViewing(this.entitlements, auth);
        if (chips != null) cards.panels = new PanelState(cards, chips, auth, settings, events, this.entitlements);
        cards.configureTours(this.entitlements, backend, auth);
        this.phoneLooks = new PhoneLooks(auth, settings);
        this.phoneImages = new PhoneImages(auth, images.phones);
        this.companion = new Companion(backend, auth, settings, cards, id, this.entitlements, phoneLooks, phoneImages);
    }

    void attachAway(AwayInbox inbox, AwayLink link) {
        companion.attachAway(inbox, link);
    }

    void handle(InputStream in, OutputStream out) throws IOException {
        Map<String, Object> result;
        int status = 200;
        try {
            Http.Request req = Http.readHead(in);
            int queryAt = req.target.indexOf('?');
            String path = queryAt < 0 ? req.target : req.target.substring(0, queryAt);
            if (req.contentLength > limit(req.method, path)) throw new Failure(413, "body too large");
            boolean pairing = path.equals("/v1/pair/start") || path.equals("/v1/pair/finish")
                    || path.equals("/v1/pair/redeem");
            boolean open = pairing && req.method.equals("POST") || path.equals("/v1/info") && req.method.equals("GET");
            Auth.Client client = open ? null : auth.authorize(req.authorization);
            // Check the client before any special streaming path, settings write or future route.
            boolean phoneRoute = path.equals("/v1/companion") || path.startsWith("/v1/companion/");
            if (client != null && !client.role.canManage() && !phoneRoute
                    && !(path.equals("/v1/clients/self") && req.method.equals("DELETE")))
                throw new Failure(403, "access denied");
            if (path.equals("/v1/settings") && req.method.equals("PUT")) {
                putSettings(body(req, in), out);
                return;
            }
            if (path.equals("/v1/tv/artwork")) {
                method(req, "GET");
                TvControl.Artwork art = backend.tvArtwork();
                if (art == null) throw new Failure(404, "no artwork");
                Http.writeBytes(out, 200, art.contentType, art.bytes);
                return;
            }
            if (phoneRoute && queryAt >= 0) throw new Failure(400, "bad query");
            result = phoneRoute ? companion.handle(req, in, path, client) : dispatch(req, in, path, queryAt, client);
        } catch (Http.BadRequest e) {
            status = 400;
            result = Json.fields("ok", false, "error", "bad request");
        } catch (Settings.Invalid e) {
            status = 400;
            result = Json.fields("ok", false, "error", "bad settings", "field", e.field);
        } catch (RemoteKeys.Invalid e) {
            status = 400;
            result = Json.fields("ok", false, "error", "bad remote key", "field", e.field);
        } catch (Failure e) {
            status = e.status;
            result = Json.fields("ok", false, "error", e.getMessage());
        }
        Http.write(out, status, Json.stringify(result));
    }

    private static Map<String, Object> settingsResponse(Map<String, Object> document) {
        Map<String, Object> response = Json.fields("ok", true);
        response.putAll(document);
        return response;
    }

    private void putSettings(Map<String, Object> patch, OutputStream out) throws IOException {
        Map<String, Object> doc;
        int before, after, revision;
        boolean dndChanged;
        patch.remove("ok"); // GET response metadata, outside the settings document.
        synchronized (settings) {
            before = settings.port();
            boolean dndBefore = Boolean.TRUE.equals(settings.display().get("dnd"));
            doc = settings.put(patch);
            dndChanged = dndBefore != Boolean.TRUE.equals(settings.display().get("dnd"));
            after = settings.port();
            revision = settings.revision();
        }
        if (dndChanged) cards.tick();
        try {
            Http.write(out, 200, Json.stringify(settingsResponse(doc)));
        } finally {
            if (before != after) portChange.afterReply(revision, after);
        }
    }

    /** A fingerprint prevents one automation from taking over a different view. */
    private Map<String,Object> viewing(Http.Request req, InputStream in, String path, Auth.Client client) throws IOException {
        boolean get = "GET".equals(req.method);
        boolean disconnect = "DELETE".equals(req.method);
        if (path.equals("/v1/viewing/context")) {
            if (!disconnect) method(req, "POST");
        } else if (!get || !path.equals("/v1/viewing")) method(req, "PUT");
        Map<String,Object> doc = get ? null : body(req, in);
        synchronized (cards) {
            if (!auth.active(client) || !client.role.canManage()) throw new Failure(403, "access denied");
            String id = client.opaqueId();
            ViewingPolicy policy = cards.viewing();
            policy.checkPublisher(auth::mayPublish);
            if (path.equals("/v1/viewing/context")) policy.context(id, doc, disconnect);
            else if (path.equals("/v1/viewing/publisher")) policy.publisher(doc, id, auth::mayPublish);
            else if (!get) policy.put(doc);
            cards.tick();
            if (policy.guest()) phoneLooks.clearPreview();
            return policy.state(id);
        }
    }

    private Map<String, Object> tours(Http.Request req, InputStream in, String path, Auth.Client client) throws IOException {
        if (path.equals("/v1/tours")) {
            boolean get = "GET".equals(req.method);
            if (!get) method(req, "PUT");
            Map<String, Object> doc = get ? null : body(req, in);
            synchronized (cards) {
                if (!auth.active(client) || !client.role.canManage()) throw new Failure(403, "access denied");
                cards.tick();
                return get ? cards.tours().state(cards.guest()) : cards.tours().put(doc, cards);
            }
        }
        method(req, "POST");
        Map<String, Object> doc = body(req, in);
        WebRtcSessions.Claim claim = null;
        if (doc.get("monitor") instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> mon = (Map<String, Object>) doc.get("monitor");
            claim = WebRtcSessions.claim(mon, client);
        }
        try {
            synchronized (cards) {
                if (!auth.active(client) || !client.role.canManage()) throw new Failure(403, "access denied");
                return cards.tours().run(doc, client, cards);
            }
        } finally {
            if (claim != null) cards.settle(claim);
        }
    }

    private Map<String, Object> motion(String id, Map<String, Object> data, Auth.Client client) {
        Object owner = data.get("owner");
        if (!(owner instanceof String) || !((String) owner).matches("[a-f0-9]{32}"))
            throw CardSpec.bad("monitor");
        if (data.size() == 2 && Boolean.TRUE.equals(data.get("close")))
            return cards.closeMotionMonitor(id, (String) owner);
        int hold = 0;
        if (data.containsKey("hold_seconds")) {
            try { hold = Settings.integer(data.get("hold_seconds"), "", 100, 3690); }
            catch (Settings.Invalid bad) { throw CardSpec.bad("monitor"); }
            if (data.size() == 2) return cards.renewMotionMonitor(id, (String) owner, hold);
        }
        int index;
        try { index = Settings.integer(data.get("index"), "", 0, 15); }
        catch (Settings.Invalid bad) { throw new Failure(400, "bad index"); }
        int fields = hold == 0 ? 2 : 3;
        if (data.size() == fields) return cards.selectMonitorFeed(id, index, (String) owner, hold);
        if (data.size() != fields + 1 || !(data.get("streams") instanceof java.util.List))
            throw CardSpec.bad("monitor");
        Map<String, Object> request = Json.fields("id", id, "streams", data.get("streams"));
        if (hold > 0) request.put("style", Json.fields("sticky_cap", hold));
        WebRtcSessions.Claim claim = WebRtcSessions.claim(request, client);
        try {
            MonitorSpec spec = new MonitorSpec(request, settings, (String) owner, index);
            for (CardSpec source : spec.streams) source.owner = client.opaqueId();
            settings.enforceMonitor(spec);
            return cards.postMonitor(spec);
        } finally { cards.settle(claim); }
    }

    private Map<String, Object> dispatch(Http.Request req, InputStream in, String path, int queryAt,
            Auth.Client client) throws IOException {
        switch (path) {
            case "/v1/info":
                method(req, "GET");
                return Json.fields("ok", true, "app", "herald", "version", version, "edition", backend.edition(),
                        "api", 2, "tls", true, "cert_sha256", backend.certSha256(), "pin_sha256", backend.pinSha256(),
                        "id", id, "name", settings.name(), "model", model, "pairing", backend.pairingAllowed(),
                        "companion_v1", true, "remote_pairing_v1", true, "busy", cards.busy());
            case "/v1/pair/start":
                method(req, "POST");
                Map<String, Object> start = body(req, in);
                auth.startNetwork(start.get("client"), Auth.Role.requested(start));
                return Json.fields("ok", true, "expires_in", Auth.LIFETIME);
            case "/v1/pair/finish":
                method(req, "POST");
                Map<String, Object> fields = body(req, in);
                Auth.Role role = Auth.Role.requested(fields);
                String token = auth.finish(fields.get("client"), fields.get("code"), role);
                Map<String,Object> response = Json.fields("ok", true, "token", token, "id", id);
                if (role != Auth.Role.ADMIN) response.put("role", role.key);
                return response;
            case "/v1/pair/redeem": {
                method(req, "POST");
                Map<String, Object> redeem = body(req, in);
                Object roleArg = redeem.containsKey("role") && redeem.get("role") == null
                        ? Boolean.FALSE : redeem.get("role");
                Auth.RedemptionResult redeemed = auth.redeemRemoteSecret(
                        redeem.get("client"), redeem.get("secret"), roleArg);
                Map<String, Object> out = Json.fields(
                        "ok", true, "token", redeemed.token, "id", id, "method", redeemed.method);
                if (redeemed.role != Auth.Role.ADMIN) out.put("role", redeemed.role.key);
                return out;
            }
            case "/v1/clients":
                method(req, "GET");
                return Json.fields("ok", true, "clients", auth.clients());
            case "/v1/clients/invite": {
                method(req, "POST");
                Map<String, Object> invite = body(req, in);
                return auth.createInvite(client, invite.get("role"), invite.get("client"), invite.get("ttl"));
            }
            case "/v1/clients/invites": {
                if (req.method.equals("GET")) return Json.fields("ok", true, "invites", auth.listInvites());
                method(req, "DELETE");
                return Json.fields("ok", true, "revoked", auth.revokeAllInvites());
            }
            case "/v1/clients/self":
                method(req, "DELETE");
                auth.remove(client);
                cards.tick();
                return Json.fields("ok", true);
            case "/v1/panels":
            case "/v1/panels/select":
            case "/v1/panels/active": {
                if (queryAt >= 0) throw new Failure(400, "bad query");
                boolean get = "GET".equals(req.method);
                if (path.endsWith("/active")) method(req, "PUT");
                else if (path.endsWith("/select")) {
                    if (!"DELETE".equals(req.method)) method(req, "POST");
                } else if (!get && !"DELETE".equals(req.method)) method(req, "PUT");
                return cards.panels.handle(req.method, path, get ? null : body(req, in), client);
            }
            case "/v1/viewing":
            case "/v1/viewing/context":
            case "/v1/viewing/publisher":
                if (queryAt >= 0) throw new Failure(400, "bad query");
                return viewing(req, in, path, client);
            case "/v1/tours":
            case "/v1/tours/run":
                if (queryAt >= 0) throw new Failure(400, "bad query");
                return tours(req, in, path, client);
            case "/v1/status":
                method(req, "GET");
                Map<String, Object> status = Json.fields("ok", true, "version", version, "api", 2,
                        "tls_failures", backend.tlsFailures(), "id", id, "name", settings.name(), "stream", events.stream, "event_seq", events.latest(),
                        "screen_on", backend.screenOn(), "overlay_allowed", backend.overlayAllowed(),
                        "sound_playing", backend.soundPlaying(), "quiet_seconds", 0, "settings_revision", settings.revision(),
                        "mqtt", "off", "ntfy", "off", "compat", "off");
                status.putAll(backend.statusFields());
                status.putAll(cards.status());
                status.put("chip_actions_v1", true);
                status.put("style_v2", true);
                status.put("style_v3", true);
                status.put("gradient_stops_v1", true);
                status.put("typography_v1", true);
                status.put("surface_detail_v1", true);
                status.put("look_motifs_v1", true);
                status.put("style_v4", true);
                status.put("floating_icons_v1", true);
                status.put("button_receipts_v1", true);
                status.put("shared_replies_v1", true);
                status.put("style_v5", true);
                status.put("focus_hold_v1", true);
                status.put("monitor_select_v1", true);
                status.put("monitor_motion_v1", true);
                status.put("max_card_buttons", ButtonGrid.MAX);
                Map<String,Object> access = entitlements.status();
                status.put("free_card_buttons", entitlements.policy.buttons());
                status.put("allowances_v1", entitlements.policy.allowances(Boolean.TRUE.equals(access.get("pro"))));
                status.put("monitor_buttons_v1", true);
                status.put("camera_crop_v1", true);
                status.put("media_target_v1", true);
                status.put("shortcut_status_v1", true);
                status.put("media_headers_v1", true);
                status.put("animated_gif_v1", backend.animatedGifSupported());
                status.put("web_cards_v2", true);
                status.put("webview_available", backend.webViewAvailable());
                status.put("web_pages", backend.webPages());
                status.put("focus_ring_v1", true);
                status.put("button_border_v1", true);
                status.put("card_width_v1", true);
                status.put("live_text_v1", true);
                status.put("screen_wake_v1", backend.canWake());
                status.put("chip_alt_v1", true);
                status.put("chip_lit_v1", true);
                status.put("chip_picture_v1", true);
                status.put("chip_graph_v1", true);
                status.put("chip_grid_rows_v1", true);
                if (backend.remoteKeysSupported()) {
                    status.put("remote_keys_v1", true);
                    status.put("remote_key_labels_v1", true);
                }
                status.put("tv_state_v1", backend.tvStateSupported());
                status.put("tv_control_v1", true);
                status.put("remote_pairing_v1", true);
                status.put("diagnostics_v1", true);
                status.put("pro", access.get("pro"));
                status.put("pro_source", access.get("source"));
                status.put("pro_deactivated", access.get("deactivated"));
                status.put("companion_pro", access.get("companion_pro"));
                Object proExpires = access.get("expires_at");
                if (proExpires != null) status.put("pro_expires_at", proExpires); // A subscription. Permanent licenses have none.
                status.put("edition", backend.edition());
                // Video URL schemes this app plays; the integration sends rtsps only when listed (PLAN-20261204-rtsps-direct).
                status.put("video_schemes", Arrays.asList("http", "https", "rtsp", "rtsps"));
                status.put("video_transports", Arrays.asList("direct", "webrtc", "whep", "mjpeg", "snapshot", "fallback"));
                status.put("chips", chips.storedRows().size());
                status.put("images", images.count());
                status.put("event_seq", events.latest());
                return status;
            case "/v1/diagnostics": {
                method(req, "GET");
                Map<String, Object> diag = backend.diagnostics();
                if (diag == null) throw new Failure(404, "not available");
                return diag;
            }
            case "/v1/diagnostics/probe": {
                method(req, "POST");
                if (req.contentLength > 0) {
                    Map<String, Object> probeBody = body(req, in);
                    if (!probeBody.isEmpty()) throw new Failure(400, "bad request");
                }
                if (cards.hasActiveVideo()) throw new Failure(409, "busy");
                return backend.runDiagnosticsProbe();
            }
            case "/v1/license":
                if (req.method.equals("GET")) {
                    Map<String, Object> out = Json.fields("ok", true);
                    out.putAll(entitlements.status());
                    return out;
                }
                if (req.method.equals("DELETE")) {
                    entitlements.clearLicense();
                    Map<String, Object> out = Json.fields("ok", true);
                    out.putAll(entitlements.status());
                    return out;
                }
                method(req, "POST");
                Object rawTok = body(req, in).get("token");
                if (!(rawTok instanceof String)) throw new Failure(400, "bad token");
                entitlements.activate((String) rawTok);
                Map<String, Object> out = Json.fields("ok", true);
                out.putAll(entitlements.status());
                return out;
            case "/v1/license/export":
                method(req, "GET");
                return Json.fields("ok", true, "token", entitlements.rawToken());
            case "/v1/announce":
                method(req, "POST");
                Map<String,Object> spoken = body(req, in);
                WebRtcSessions.Claim cameras = WebRtcSessions.claim(spoken, client);
                try {
                    AnnounceSpec announcement = new AnnounceSpec(spoken, settings);
                    if (announcement.card != null) {
                        announcement.card.owner = client.opaqueId();
                        settings.enforceCard(announcement.card);
                    }
                    if (announcement.card != null && !cameras.keys.isEmpty()) announcement.cameras = cameras;
                    return backend.announce(announcement);
                } finally { cards.settle(cameras); }
            case "/v1/stop":
                method(req, "POST");
                backend.stop();
                return Json.fields("ok", true);
            case "/v1/remote_keys":
                remoteKeysAvailable();
                if ("GET".equals(req.method)) return withOk(backend.remoteKeys());
                method(req, "PUT");
                return withOk(backend.putRemoteKeys(body(req, in)));
            case "/v1/remote_keys/pause":
                remoteKeysAvailable();
                method(req, "PUT");
                Map<String, Object> pause = body(req, in);
                if (pause.size() != 1 || !(pause.get("paused") instanceof Boolean)) throw CardSpec.bad("json");
                boolean paused = (boolean) pause.get("paused");
                backend.pauseRemoteKeys(paused);
                return Json.fields("ok", true, "paused", paused);
            case "/v1/remote_keys/labels":
                remoteKeysAvailable();
                if ("GET".equals(req.method)) return withOk(backend.remoteKeyLabels());
                method(req, "PUT");
                return withOk(backend.putRemoteKeyLabels(body(req, in)));
            case "/v1/remote_keys/learn":
                remoteKeysAvailable();
                method(req, "POST");
                return backend.learnRemoteKey(learnTimeout(req.contentLength == 0
                        ? new java.util.LinkedHashMap<>() : body(req, in)));
            case "/v1/hud":
                if ("GET".equals(req.method)) return cards.hudStatus();
                method(req, "PUT");
                Map<String,Object> session = body(req, in);
                if (session.size() != 1 || !(session.get("open") instanceof Boolean))
                    throw CardSpec.bad("json");
                return cards.setHud((boolean) session.get("open"));
            case "/v1/webrtc":
                method(req, "GET");
                return Json.fields("ok", true, "stream", events.stream, "tokens", WebRtcSessions.list(client));
            case "/v1/buttons/reply":
                method(req, "POST");
                entitlements.requirePro("shared camera replies");
                return Json.fields("ok", true, "applied", cards.reply(new SharedReply.Update(body(req, in))));
            case "/v1/buttons/confirm":
                method(req, "POST");
                Map<String,Object> confirmation = body(req, in);
                if (confirmation.size() != 1 || !(confirmation.get("receipt") instanceof String)
                        || !((String) confirmation.get("receipt")).matches("h_[0-9a-f]{32}"))
                    throw CardSpec.bad("receipt");
                return Json.fields("ok", true, "applied", cards.confirmButton((String) confirmation.get("receipt")));
            case "/v1/monitors/focus":
                method(req, "POST");
                return cards.focusMonitor(null);
            case "/v1/monitors":
                method(req, "POST");
                Map<String,Object> monitor = body(req, in);
                WebRtcSessions.Claim streams = WebRtcSessions.claim(monitor, client);
                try {
                    MonitorSpec spec = new MonitorSpec(monitor, settings);
                    for (CardSpec source : spec.streams) source.owner = client.opaqueId();
                    settings.enforceMonitor(spec);
                    return cards.postMonitor(spec);
                }
                finally { cards.settle(streams); }
            case "/v1/cards":
                if (req.method.equals("POST")) {
                    Map<String,Object> doc = body(req, in);
                    WebRtcSessions.Claim camera = WebRtcSessions.claim(doc, client);
                    try {
                        CardSpec spec = new CardSpec(doc, settings);
                        spec.owner = client.opaqueId();
                        settings.enforceCard(spec);
                        return SpokenCards.post(spec, doc.containsKey("announce"), doc.get("announce"),
                                settings, backend, cards, ids);
                    } finally { cards.settle(camera); }
                }
                method(req, "GET");
                return Json.fields("ok", true, "cards", cards.rows());
            case "/v1/cards/clear":
                if (req.method.equals("POST"))
                    return Json.fields("ok", true, "cleared", cards.clear(body(req, in)));
                return cardItem(req, "clear");
            case "/v1/fonts":
                method(req, "GET");
                return Json.fields("ok", true, "system", FontNames.systemFamilies(), "downloaded", backend.downloadedFonts());
            case "/v1/chips":
                if (req.method.equals("GET")) return Json.fields("ok", true, "chips", chips.storedRows());
                method(req, "PUT");
                chips.replace(body(req, in));
                return Json.fields("ok", true);
            case "/v1/settings":
                method(req, "GET");
                return settingsResponse(settings.document());
            case "/v1/looks":
                method(req, "GET");
                return Json.fields("ok", true, "looks", settings.looks());
            case "/v1/categories":
                method(req, "GET");
                return Json.fields("ok", true, "categories", settings.categories());
            case "/v1/events":
                method(req, "GET");
                return poll(queryAt < 0 ? "" : req.target.substring(queryAt + 1), client);
            case "/v1/tv/apps":
                method(req, "GET");
                return Json.fields("ok", true, "apps", backend.tvApps());
            case "/v1/tv/launch": {
                method(req, "POST");
                TvControl.LaunchRequest parsed = TvControl.parseLaunch(body(req, in));
                entitlements.requirePro("TV app launch");
                return withOk(backend.tvLaunch(parsed));
            }
            case "/v1/tv/media": {
                method(req, "POST");
                TvControl.MediaRequest parsed = TvControl.parseMedia(body(req, in));
                entitlements.requirePro("TV media control");
                return withOk(backend.tvMedia(parsed));
            }
            default:
                if (path.matches("/v1/clients/invites/[0-9a-f]{8}")) {
                    method(req, "DELETE");
                    if (!auth.revokeInvite(path.substring("/v1/clients/invites/".length()))) {
                        throw new Failure(404, "unknown invite");
                    }
                    return Json.fields("ok", true);
                }
                if (path.matches("/v1/monitors/[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}/focus")) {
                    method(req, "POST");
                    return cards.focusMonitor(path.split("/")[3]);
                }
                if (path.matches("/v1/monitors/[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}/motion")) {
                    method(req, "POST");
                    entitlements.requirePro("switching monitor feeds");
                    return motion(path.split("/")[3], body(req, in), client);
                }
                if (path.matches("/v1/monitors/[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}/select")) {
                    method(req, "POST");
                    entitlements.requirePro("switching monitor feeds");
                    Map<String, Object> b = body(req, in);
                    Object i = b.get("index");
                    if (b.size() != 1 || !(i instanceof Number)
                            || ((Number) i).doubleValue() != Math.floor(((Number) i).doubleValue())
                            || Math.abs(((Number) i).doubleValue()) > 1000)
                        throw new Failure(400, "bad index");
                    return cards.selectMonitorFeed(path.split("/")[3], ((Number) i).intValue());
                }
                if (path.matches("/v1/cards/[^/]+")) return cardItem(req, path.substring("/v1/cards/".length()));
                if (path.startsWith("/v1/clips/") && path.indexOf('/', 10) < 0) {
                    String key = path.substring(10);
                    if (!req.method.equals("GET")) method(req, "PUT");
                    if (!ClipStore.validKey(key)) throw new Failure(400, "bad key");
                    long size;
                    if (req.method.equals("GET")) {
                        size = backend.clipSize(key);
                        if (size < 0) throw new Failure(404, "not cached");
                    } else {
                        byte[] data = Http.readBody(in, (int) req.contentLength);
                        size = data.length;
                        if (size == 0) throw new Failure(400, "empty body");
                        if (!backend.putClip(key, data)) throw new Failure(500, "store failed");
                    }
                    return Json.fields("ok", true, "size", size);
                }
                if (path.matches("/v1/images/[^/]+")) {
                    String key = path.substring("/v1/images/".length());
                    if (req.method.equals("GET")) return Json.fields("ok", true, "size", images.size(key));
                    method(req, "PUT");
                    ImageStore.checkKey(key);
                    byte[] bytes = Http.readBody(in, (int) req.contentLength);
                    images.put(key, bytes);
                    return Json.fields("ok", true, "size", bytes.length);
                }
                if (path.matches("/v1/chips/[^/]+")) {
                    String key = path.substring("/v1/chips/".length());
                    if (req.method.equals("DELETE")) return Json.fields("ok", true, "found", chips.delete(key));
                    method(req, "PUT");
                    ChipBoard.checkId(key);
                    chips.put(key, body(req, in), client.opaqueId());
                    return Json.fields("ok", true);
                }
                if (path.startsWith("/v1/looks/") && path.indexOf('/', "/v1/looks/".length()) < 0) {
                    String key = path.substring("/v1/looks/".length());
                    if (req.method.equals("PUT")) {
                        Settings.writableLookId(key);
                        return Json.fields("ok", true, "look", settings.putLook(key, body(req, in)));
                    }
                    method(req, "DELETE");
                    settings.deleteLook(key);
                    return Json.fields("ok", true);
                }
                if (path.matches("/v1/categories/[^/]+")) {
                    String key = path.substring("/v1/categories/".length());
                    if (req.method.equals("PUT")) {
                        return Json.fields("ok", true, "category", settings.putCategory(key, body(req, in)));
                    }
                    method(req, "DELETE");
                    settings.deleteCategory(key);
                    return Json.fields("ok", true);
                }
                if (path.matches("/v1/webrtc/[A-Za-z0-9_-]{22,64}")) {
                    String webrtcToken = path.substring("/v1/webrtc/".length());
                    if (req.method.equals("GET")) return WebRtcSessions.offer(webrtcToken, client);
                    method(req, "POST");
                    return WebRtcSessions.post(webrtcToken, client, body(req, in));
                }
                throw new Failure(404, "unknown path");
        }
    }

    /** Remote keys need MonitorShortcut (Remote shortcut edition) or the Herald Remote Keys add-on. */
    private void remoteKeysAvailable() {
        if (!backend.remoteKeysSupported()) throw new Failure(404, "not available");
    }

    private static Map<String, Object> withOk(Map<String, Object> document) {
        Map<String, Object> out = Json.fields("ok", true);
        out.putAll(document);
        return out;
    }

    /** Both providers complete the capture with the reason it stopped. */
    static Map<String, Object> awaitRemoteKey(CompletableFuture<Map<String, Object>> pending, long timeoutMs) {
        try {
            return pending.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException late) {
            throw new Failure(408, "no key");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new Failure(408, "no key");
        } catch (ExecutionException stopped) {
            throw new Failure(409, RemoteKeys.captureReason(stopped.getCause()));
        } finally {
            pending.cancel(false);
        }
    }

    /** POST /v1/remote_keys/learn body: {} or {"timeout": 1..30} seconds, default 20. */
    static int learnTimeout(Map<String, Object> body) {
        for (String key : body.keySet()) if (!key.equals("timeout")) throw new RemoteKeys.Invalid(key);
        Object raw = body.get("timeout");
        if (raw == null) return 20;
        if (!(raw instanceof Number)) throw new RemoteKeys.Invalid("timeout");
        double t = ((Number) raw).doubleValue();
        if (t != Math.floor(t) || t < 1 || t > 30) throw new RemoteKeys.Invalid("timeout");
        return (int) t;
    }

    private Map<String, Object> cardItem(Http.Request req, String id) {
        if (req.method.equals("GET")) return cards.detail(id);
        method(req, "DELETE");
        return Json.fields("ok", true, "found", cards.delete(id));
    }

    private Map<String, Object> poll(String query, Auth.Client client) {
        long after = 0, seconds = 0;
        if (!query.isEmpty()) {
            for (String field : query.split("&", -1)) {
                String[] pair = field.split("=", 2);
                if (pair.length != 2 || !pair[1].matches("[0-9]+")) throw new Failure(400, "bad query");
                long value;
                try {
                    value = Long.parseLong(pair[1]);
                } catch (NumberFormatException e) {
                    throw new Failure(400, "bad query");
                }
                if (pair[0].equals("after")) after = value;
                else if (pair[0].equals("wait") && value <= 30) seconds = value;
                else throw new Failure(400, "bad query");
            }
        }
        return events.await(after, seconds * 1000, client);
    }

    static Map<String, Object> body(Http.Request req, InputStream in) throws IOException {
        byte[] data = Http.readBody(in, (int) req.contentLength);
        try {
            return Json.parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString());
        } catch (CharacterCodingException | IllegalArgumentException e) {
            throw new Failure(400, "bad json");
        }
    }

    private static void method(Http.Request req, String expected) {
        if (!req.method.equals(expected)) throw new Failure(405, "method not allowed");
    }

    private static int limit(String method, String path) {
        if (method.equals("POST")) {
            if (path.equals("/v1/cards")) return 1572864;
            if (path.equals("/v1/companion/looks")) return 24576;
            if (path.equals(Companion.LOOK_CODE)) return 1024;
            if (path.equals(Companion.IMAGES)) return PhoneImages.LIMIT;
            if (path.equals("/v1/announce") || path.equals("/v1/companion/announce")) return 3145728;
        }
        if (method.equals("PUT")) {
            if (path.matches("/v1/clips/[^/]+")) return 4194304;
            if (path.matches("/v1/images/[^/]+")) return 2097152;
        }
        return 65536;
    }
}
