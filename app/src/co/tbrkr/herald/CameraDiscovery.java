package co.tbrkr.herald;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import javax.net.ssl.SSLException;

/**
 * Finds cameras and camera servers for a phone that manages this TV: ONVIF, go2rtc, Frigate and MediaMTX. Every
 * address goes through {@link LanNet}'s private-network check. Nothing here logs, and no error names a URL, a user or
 * a password. Pure Java: no Android classes.
 */
final class CameraDiscovery {
    static final int MAX_STREAMS = 64;
    private static final int MAX_DEVICES = 64, MAX_HOSTS = 32, MAX_PROFILES = 16;
    private static final int MAX_XML = 256 * 1024, MAX_JSON = 2 * 1024 * 1024;
    private static final long CALL_MS = 4_000, PROBE_MS = 12_000, TEST_MS = 4_000, SCAN_CALL_MS = 1_500;

    private static final String DEVICE = "http://www.onvif.org/ver10/device/wsdl", MEDIA = "http://www.onvif.org/ver10/media/wsdl";
    /** HTTP services, RTSP services, and the server Home Assistant runs on, where these bridges usually live. */
    private static final String[] SERVICES = {"_http._tcp.local", "_rtsp._tcp.local", "_home-assistant._tcp.local"};

    private final LanNet net;
    private final Supplier<List<String>> knownHosts;
    private final AtomicBoolean scanning = new AtomicBoolean();

    /** knownHosts: where saved cameras already live. A bridge there needs no announcement to be found. */
    CameraDiscovery(LanNet net, Supplier<List<String>> knownHosts) {
        this.net = net;
        this.knownHosts = knownHosts;
    }

    private static final class AuthFailed extends IOException {
        AuthFailed() { super("camera auth failed"); }
    }

    private static Api.Failure failure(IOException e) {
        if (e instanceof AuthFailed) return new Api.Failure(401, "camera auth failed");
        if (e instanceof LanNet.BadReply) return new Api.Failure(502, "bad camera response");
        if (e instanceof SocketTimeoutException) return new Api.Failure(504, "camera did not answer");
        return new Api.Failure(502, "camera unreachable");
    }

    // ---- POST /v1/companion/cameras/probe ----

    Map<String, Object> probe(Map<String, Object> doc) {
        Object mode = doc.get("mode");
        try {
            if ("onvif".equals(mode)) return onvif(doc);
            if ("bridge".equals(mode)) return bridge(doc);
        } catch (IOException e) { throw failure(e); }
        if ("test".equals(mode)) return test(doc);
        throw CardSpec.bad("mode");
    }

    private static String optional(Map<String, Object> doc, String field, int max) {
        if (!doc.containsKey(field)) return "";
        String value = Companion.text(doc, field, max);
        if (value.codePoints().anyMatch(Character::isISOControl)) throw CardSpec.bad(field); // It ends up in a header.
        return value;
    }

    /** {user, password}, or null when the phone gave neither. */
    private static String[] credentials(Map<String, Object> doc) {
        String user = optional(doc, "username", 128), password = optional(doc, "password", 256);
        return user.isEmpty() && password.isEmpty() ? null : new String[] {user, password};
    }

    private static int port(Map<String, Object> doc, int fallback) {
        if (!doc.containsKey("port")) return fallback;
        Object port = doc.get("port");
        if (!(port instanceof Number) || ((Number) port).doubleValue() != ((Number) port).intValue()
                || ((Number) port).intValue() < 1 || ((Number) port).intValue() > 65535) throw CardSpec.bad("port");
        return ((Number) port).intValue();
    }

    private static Map<String, Object> streams(List<Map<String, Object>> rows) {
        return Json.fields("ok", true, "streams", rows.size() > MAX_STREAMS ? rows.subList(0, MAX_STREAMS) : rows);
    }

    // ---- ONVIF ----

    private static final class Camera {
        LanNet.Target target;
        String[] credentials;
        long deadline, clockOffsetMs;
    }

    static final class Profile {
        String token, encoding = "", source = "";
        int width, height;

        long area() { return (long) width * height; }
        int codec() { return encoding.equalsIgnoreCase("H264") ? 0 : encoding.equalsIgnoreCase("H265") ? 1 : 2; }
    }

    private Map<String, Object> onvif(Map<String, Object> doc) throws IOException {
        Companion.allow(doc, "mode", "xaddr", "host", "port", "username", "password");
        if (doc.containsKey("xaddr") == doc.containsKey("host")) throw CardSpec.bad("host");
        Camera camera = new Camera();
        camera.credentials = credentials(doc);
        camera.deadline = LanNet.in(PROBE_MS);
        String path = "/onvif/device_service";
        if (doc.containsKey("xaddr")) {
            if (doc.containsKey("port")) throw CardSpec.bad("port");
            URI url = httpUrl(Companion.text(doc, "xaddr", 2048));
            if (url == null) throw CardSpec.bad("xaddr");
            boolean tls = "https".equalsIgnoreCase(url.getScheme());
            camera.target = net.target(url, tls, tls ? 443 : 80, camera.deadline);
            path = path(url);
        } else {
            int port = port(doc, 80);
            String host = Companion.text(doc, "host", 253).trim();
            camera.target = new LanNet.Target(false, host, net.lan(host, camera.deadline), port);
        }
        if (camera.credentials != null) camera.clockOffsetMs = clockOffset(camera, path);

        String name = "Camera";
        try {
            Xml info = soap(camera, path, DEVICE, "GetDeviceInformation", "");
            String maker = info.textOf("Manufacturer"), model = info.textOf("Model");
            String full = model.toLowerCase(Locale.ROOT).startsWith(maker.toLowerCase(Locale.ROOT)) ? model : maker + " " + model;
            name = cameraName(full, name);
        } catch (AuthFailed | LanNet.BadReply notAllowed) { /* A viewer account may still read the streams. */ }

        String media = path;
        try {
            Xml service = soap(camera, path, DEVICE, "GetCapabilities", "<Category>Media</Category>").first("Media");
            URI url = service == null ? null : httpUrl(service.textOf("XAddr"));
            // Cameras with two networks name the wrong one here. Only the path and port are taken, so the
            // password can go nowhere but the address the phone gave.
            if (url != null) {
                media = path(url);
                boolean tls = "https".equalsIgnoreCase(url.getScheme());
                camera.target = new LanNet.Target(tls, camera.target.host, camera.target.address,
                        url.getPort() < 0 ? tls ? 443 : 80 : url.getPort());
            }
        } catch (AuthFailed | LanNet.BadReply unsupported) { /* Media often answers at the device address too. */ }

        List<Profile> profiles = profiles(soap(camera, media, MEDIA, "GetProfiles", ""));
        if (profiles.isEmpty()) throw new LanNet.BadReply();
        List<String> sources = new ArrayList<>();
        Map<String, Long> largest = new LinkedHashMap<>();
        for (Profile p : profiles) {
            if (!sources.contains(p.source)) sources.add(p.source);
            largest.merge(p.source, p.area(), Math::max);
        }
        profiles.sort(Comparator.<Profile>comparingInt(p -> sources.indexOf(p.source))
                .thenComparingInt(Profile::codec).thenComparingLong(Profile::area));

        List<Map<String, Object>> rows = new ArrayList<>(), snapshots = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        IOException lost = null;
        for (Profile p : profiles) {
            String label = sources.size() < 2 ? name : cameraName(name + " " + (sources.indexOf(p.source) + 1), name);
            String token = "<ProfileToken>" + Xml.escape(p.token) + "</ProfileToken>";
            boolean main = p.area() == largest.get(p.source);
            try {
                String uri = streamUri(camera, soap(camera, media, MEDIA, "GetStreamUri",
                        "<StreamSetup><Stream xmlns=\"http://www.onvif.org/ver10/schema\">RTP-Unicast</Stream>"
                        + "<Transport xmlns=\"http://www.onvif.org/ver10/schema\"><Protocol>RTSP</Protocol></Transport></StreamSetup>"
                        + token), "url");
                if (uri != null && seen.add(uri)) rows.add(row(label, "url", uri, main ? "main" : "sub", p));
                if (snapshots.stream().noneMatch(s -> label.equals(s.get("name")))) {
                    String still = streamUri(camera, soap(camera, media, MEDIA, "GetSnapshotUri", token), "snapshot");
                    if (still != null && seen.add(still)) snapshots.add(row(label, "snapshot", still, "snapshot", p));
                }
            } catch (AuthFailed | LanNet.BadReply skipped) {
                lost = skipped; // One profile a camera will not share does not hide the others.
            } catch (IOException gone) {
                lost = gone;
                break; // What it gave so far is still useful.
            }
        }
        rows.addAll(snapshots);
        if (rows.isEmpty()) throw lost == null ? new LanNet.BadReply() : lost;
        return streams(rows);
    }

    private static Map<String, Object> row(String name, String kind, String source, String profile, Profile p) {
        Map<String, Object> row = Json.fields("name", name, "kind", kind, "source", source, "profile", profile);
        if (p.area() > 0) row.put("resolution", p.width + "x" + p.height);
        return row;
    }

    /**
     * The address in a GetStreamUri or GetSnapshotUri answer, or null. The phone's credentials are added only when
     * the answer names the camera that was asked: a second network or another camera never receives them.
     */
    private String streamUri(Camera camera, Xml answer, String kind) throws IOException {
        String uri = answer.textOf("Uri");
        return usable(uri, kind, sameHost(camera.target, uri) ? camera.credentials : null, camera.deadline);
    }

    /** Whether a URI's host is the verified camera address, by the name the phone gave or its resolved address. */
    static boolean sameHost(LanNet.Target target, String uri) {
        String host;
        try { host = URI.create(uri).getHost(); }
        catch (IllegalArgumentException malformed) { return false; }
        if (host == null || host.isEmpty()) return false;
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        return host.equalsIgnoreCase(target.host)
                || (target.address != null && host.equalsIgnoreCase(target.address.getHostAddress()));
    }

    private String usable(String uri, String kind, String[] credentials, long deadline) throws IOException {
        if (uri.contains("://") && credentials != null && RtspSetup.userInfo(uri) == null) uri = signIn(uri, credentials);
        try {
            new CameraProfiles.Profile("found", Json.fields("name", "Camera", kind, uri)); // Importable as it is.
            net.lan(URI.create(uri).getHost(), deadline);
            return uri;
        } catch (Api.Failure refused) { return null; }
    }

    static String signIn(String uri, String[] credentials) {
        int at = uri.indexOf("://") + 3;
        return uri.substring(0, at) + encode(credentials[0]) + ":" + encode(credentials[1]) + "@" + uri.substring(at);
    }

    static List<Profile> profiles(Xml answer) {
        List<Profile> found = new ArrayList<>();
        for (Xml node : answer.all("Profiles")) {
            Profile p = new Profile();
            p.token = node.attributes.getOrDefault("token", "");
            if (p.token.isEmpty() || p.token.length() > 128 || found.size() >= MAX_PROFILES) continue;
            Xml video = node.first("VideoEncoderConfiguration"), source = node.first("VideoSourceConfiguration");
            if (video != null) {
                p.encoding = video.textOf("Encoding");
                p.width = size(video.textOf("Width"));
                p.height = size(video.textOf("Height"));
            }
            if (source != null) p.source = source.textOf("SourceToken");
            found.add(p);
        }
        return found;
    }

    private static int size(String digits) { return digits.matches("[0-9]{1,5}") ? Integer.parseInt(digits) : 0; }

    /** Cameras refuse a signature dated by a clock that disagrees with their own. */
    private long clockOffset(Camera camera, String path) throws IOException {
        try {
            String[] credentials = camera.credentials;
            camera.credentials = null;
            Xml utc;
            try { utc = soap(camera, path, DEVICE, "GetSystemDateAndTime", "").first("UTCDateTime"); }
            finally { camera.credentials = credentials; }
            if (utc == null) return 0;
            return ZonedDateTime.of(size(utc.textOf("Year")), size(utc.textOf("Month")), size(utc.textOf("Day")),
                    size(utc.textOf("Hour")), size(utc.textOf("Minute")), Math.min(59, size(utc.textOf("Second"))), 0, ZoneOffset.UTC)
                    .toInstant().toEpochMilli() - System.currentTimeMillis();
        } catch (AuthFailed | LanNet.BadReply | DateTimeException unknown) { return 0; }
    }

    private Xml soap(Camera camera, String path, String namespace, String action, String body) throws IOException {
        long deadline = LanNet.sooner(camera.deadline, LanNet.in(CALL_MS));
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/soap+xml; charset=utf-8; action=\"" + namespace + "/" + action + "\"");
        LanNet.Reply reply = send(camera, path, headers, envelope(camera, namespace, action, body), deadline);
        if (reply.status == 401 && camera.credentials != null) {
            RtspSetup.Auth auth = RtspSetup.Auth.from(reply.headers("WWW-Authenticate"), camera.credentials);
            if (auth == null) throw new AuthFailed();
            headers.put("Authorization", auth.header("POST", path));
            reply = send(camera, path, headers, envelope(camera, namespace, action, body), deadline);
        }
        if (reply.status == 401 || reply.status == 403) throw new AuthFailed();
        Xml answer;
        try { answer = Xml.parse(reply.text()); }
        catch (IllegalArgumentException malformed) { throw new LanNet.BadReply(); }
        Xml fault = answer.first("Fault");
        if (fault != null) {
            String why = fault.allText().toLowerCase(Locale.ROOT);
            if (why.contains("notauthorized") || why.contains("not authorized") || why.contains("failedauthentication")
                    || why.contains("unauthorized")) throw new AuthFailed();
            throw new LanNet.BadReply();
        }
        if (!reply.ok()) throw new LanNet.BadReply();
        return answer;
    }

    private LanNet.Reply send(Camera camera, String path, Map<String, String> headers, String envelope, long deadline) throws IOException {
        return net.http(camera.target, "POST", path, headers, envelope.getBytes(StandardCharsets.UTF_8), MAX_XML, deadline);
    }

    private static String envelope(Camera camera, String namespace, String action, String body) {
        String security = "";
        if (camera.credentials != null) {
            byte[] nonce = new byte[16];
            new SecureRandom().nextBytes(nonce);
            String created = Instant.ofEpochMilli(System.currentTimeMillis() + camera.clockOffsetMs).truncatedTo(ChronoUnit.SECONDS).toString();
            security = usernameToken(camera.credentials[0], camera.credentials[1], nonce, created);
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\">"
                + "<s:Header>" + security + "</s:Header><s:Body><" + action + " xmlns=\"" + namespace + "\">" + body
                + "</" + action + "></s:Body></s:Envelope>";
    }

    /** WS-Security PasswordDigest: Base64(SHA-1(nonce + created + password)). */
    static String passwordDigest(byte[] nonce, String created, String password) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-1");
            sha.update(nonce);
            sha.update(created.getBytes(StandardCharsets.UTF_8));
            sha.update(password.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(sha.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    static String usernameToken(String user, String password, byte[] nonce, String created) {
        String oasis = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-";
        return "<Security s:mustUnderstand=\"1\" xmlns=\"" + oasis + "wssecurity-secext-1.0.xsd\"><UsernameToken>"
                + "<Username>" + Xml.escape(user) + "</Username>"
                + "<Password Type=\"" + oasis + "username-token-profile-1.0#PasswordDigest\">" + passwordDigest(nonce, created, password) + "</Password>"
                + "<Nonce EncodingType=\"" + oasis + "soap-message-security-1.0#Base64Binary\">" + Base64.getEncoder().encodeToString(nonce) + "</Nonce>"
                + "<Created xmlns=\"" + oasis + "wssecurity-utility-1.0.xsd\">" + created + "</Created></UsernameToken></Security>";
    }

    // ---- go2rtc, Frigate and MediaMTX ----

    private static int defaultPort(String bridge) {
        switch (bridge) {
            case "go2rtc": return 1984;
            case "frigate": return 5000;
            case "mediamtx": return 9997;
            default: throw CardSpec.bad("bridge");
        }
    }

    private Map<String, Object> bridge(Map<String, Object> doc) throws IOException {
        Companion.allow(doc, "mode", "bridge", "host", "port", "username", "password");
        String bridge = Companion.text(doc, "bridge", 16);
        int port = port(doc, defaultPort(bridge));
        String[] credentials = credentials(doc);
        String host = Companion.text(doc, "host", 253).trim();
        long deadline = LanNet.in(PROBE_MS);
        return streams(bridge(bridge, new LanNet.Target(false, host, net.lan(host, deadline), port), credentials, CALL_MS, deadline));
    }

    private List<Map<String, Object>> bridge(String bridge, LanNet.Target at, String[] credentials, long callMs, long deadline)
            throws IOException {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (bridge.equals("go2rtc")) {
            for (String stream : go2rtc(at, credentials, callMs, deadline)) {
                String name = cameraName(stream, "Camera");
                add(rows, bridge, name, "whep", at.origin() + "/api/webrtc?src=" + encode(stream), "webrtc", credentials);
                add(rows, bridge, name, "snapshot", at.origin() + "/api/frame.jpeg?src=" + encode(stream), "snapshot", credentials);
            }
        } else if (bridge.equals("frigate")) {
            Map<String, Object> config = json(at, "/api/config", credentials, callMs, deadline);
            if (!(config.get("cameras") instanceof Map)) throw new LanNet.BadReply();
            Map<?, ?> cameras = (Map<?, ?>) config.get("cameras");
            Set<String> live = frigateLive(config, at.withPort(1984), credentials, callMs, deadline);
            for (Map.Entry<?, ?> camera : cameras.entrySet()) {
                String id = (String) camera.getKey(), name = cameraName(id, "Camera");
                String stream = frigateStream(id, camera.getValue(), live);
                if (stream != null) add(rows, bridge, name, "whep",
                        at.withPort(1984).origin() + "/api/webrtc?src=" + encode(stream), "webrtc", credentials);
                add(rows, bridge, name, "snapshot", at.origin() + "/api/" + encode(id) + "/latest.jpg", "snapshot", credentials);
            }
        } else {
            Object items = json(at, "/v3/paths/list", credentials, callMs, deadline).get("items");
            if (!(items instanceof List)) throw new LanNet.BadReply();
            for (Object item : (List<?>) items) {
                Object path = item instanceof Map ? ((Map<?, ?>) item).get("name") : null;
                if (!(path instanceof String) || ((String) path).isEmpty()) continue;
                String name = cameraName((String) path, "Camera"), encoded = encodePath((String) path);
                add(rows, bridge, name, "whep", at.withPort(8889).origin() + "/" + encoded + "/whep", "webrtc", credentials);
                add(rows, bridge, name, "url", "rtsp://" + at.host + ":8554/" + encoded, "rtsp", credentials);
            }
        }
        return rows;
    }

    private static void add(List<Map<String, Object>> rows, String bridge, String name, String kind, String source,
            String profile, String[] credentials) {
        if (rows.size() >= MAX_STREAMS) return;
        if (credentials != null) source = signIn(source, credentials);
        if (source.length() <= 2048)
            rows.add(Json.fields("name", name, "kind", kind, "source", source, "bridge", bridge, "profile", profile));
    }

    private Map<String, Object> json(LanNet.Target at, String path, String[] credentials, long callMs, long deadline) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        if (credentials != null) headers.put("Authorization", WebRtcSessions.basicAuth(credentials[0] + ":" + credentials[1]));
        LanNet.Reply reply = net.http(at, "GET", path, headers, null, MAX_JSON, LanNet.sooner(deadline, LanNet.in(callMs)));
        if (reply.status == 401 || reply.status == 403) throw new AuthFailed();
        if (!reply.ok()) throw new LanNet.BadReply();
        try { return Json.parse(reply.text()); }
        catch (IllegalArgumentException notJson) { throw new LanNet.BadReply(); }
    }

    /** Stream names only. The same answer holds camera passwords, which go no further than this method. */
    private Set<String> go2rtc(LanNet.Target at, String[] credentials, long callMs, long deadline) throws IOException {
        Map<String, Object> streams = json(at, "/api/streams", credentials, callMs, deadline);
        for (Object value : streams.values())
            if (value != null && !(value instanceof Map)) throw new LanNet.BadReply(); // Something else answers on this port.
        return streams.keySet();
    }

    /** go2rtc streams a Frigate server offers on its own port. Empty when it keeps that port to itself. */
    private Set<String> frigateLive(Map<String, Object> config, LanNet.Target at, String[] credentials, long callMs, long deadline) {
        Object section = config.get("go2rtc"), named = section instanceof Map ? ((Map<?, ?>) section).get("streams") : null;
        try { return go2rtc(at, credentials, Math.min(callMs, 1_500), deadline); }
        catch (AuthFailed locked) {
            Set<String> names = new HashSet<>();
            if (named instanceof Map) for (Object key : ((Map<?, ?>) named).keySet()) names.add((String) key);
            return names;
        } catch (IOException closed) { return Collections.emptySet(); }
    }

    /** Frigate can give a camera's live view another name than the camera's own. */
    private static String frigateStream(String id, Object camera, Set<String> live) {
        Object view = camera instanceof Map ? ((Map<?, ?>) camera).get("live") : null;
        if (view instanceof Map) {
            List<Object> names = new ArrayList<>();
            Object many = ((Map<?, ?>) view).get("streams");
            if (many instanceof Map) names.addAll(((Map<?, ?>) many).values());
            names.add(((Map<?, ?>) view).get("stream_name"));
            for (Object name : names) if (name instanceof String && live.contains(name)) return (String) name;
        }
        return live.contains(id) ? id : null;
    }

    // ---- Stream test ----

    private Map<String, Object> test(Map<String, Object> doc) {
        Companion.allow(doc, "mode", "kind", "source");
        String kind = Companion.text(doc, "kind", 16);
        if (!Arrays.asList("url", "whep", "mjpeg", "snapshot").contains(kind)) throw CardSpec.bad("kind");
        String source = Companion.text(doc, "source", 2048);
        new CameraProfiles.Profile("test", Json.fields("name", "Camera", kind, source));
        URI url = URI.create(source);
        String scheme = url.getScheme().toLowerCase(Locale.ROOT);
        long deadline = LanNet.in(TEST_MS);
        try {
            boolean tls = scheme.equals("https") || scheme.equals("rtsps");
            int fallback = scheme.equals("rtsp") ? 554 : scheme.equals("rtsps") ? CameraTls.DEFAULT_PORT : tls ? 443 : 80;
            LanNet.Target at = net.target(url, tls, fallback, deadline);
            return scheme.startsWith("rtsp") ? testRtsp(at, source, deadline) : testHttp(at, url, kind, deadline);
        } catch (SocketTimeoutException e) { return tested(false, "No answer within 4 seconds");
        } catch (SSLException e) { return tested(false, "No secure connection. The TV may not trust the camera's certificate");
        } catch (LanNet.BadReply e) { return tested(false, "The camera sent no usable answer");
        } catch (IOException e) { return tested(false, "Could not connect to the camera"); }
    }

    private static Map<String, Object> tested(boolean reachable, String detail) {
        return Json.fields("ok", true, "reachable", reachable, "detail", detail);
    }

    private static Map<String, Object> refused(boolean gaveCredentials) {
        return tested(true, gaveCredentials ? "The camera refused that user name or password" : "The camera asks for a user name and password");
    }

    private Map<String, Object> testRtsp(LanNet.Target at, String source, long deadline) throws IOException {
        String uri = RtspSetup.withoutUserInfo(source);
        String[] credentials = RtspSetup.userInfo(source);
        LanNet.Reply reply = net.rtspOptions(at, uri, null, deadline);
        if (reply.status == 401) {
            RtspSetup.Auth auth = RtspSetup.Auth.from(reply.headers("WWW-Authenticate"), credentials);
            if (auth != null) reply = net.rtspOptions(at, uri, auth.header("OPTIONS", uri), deadline);
        }
        if (reply.status == 401) return refused(credentials != null);
        if (reply.ok()) return tested(true, "RTSP camera answered");
        return tested(false, "RTSP error " + reply.status);
    }

    private Map<String, Object> testHttp(LanNet.Target at, URI url, String kind, long deadline) throws IOException {
        String[] credentials = RtspSetup.userInfo(url.toString());
        Map<String, String> headers = new LinkedHashMap<>();
        if (credentials != null) headers.put("Authorization", WebRtcSessions.basicAuth(credentials[0] + ":" + credentials[1]));
        boolean whep = kind.equals("whep");
        LanNet.Reply reply = net.http(at, whep ? "OPTIONS" : "GET", path(url), headers, null, 0, deadline);
        int status = reply.status;
        if (status == 401 || status == 403) return refused(credentials != null);
        if (status >= 300 && status < 400) return tested(true, "The camera answered with a redirect");
        // A WHEP server that skips OPTIONS still shows that it is there.
        if (whep && (status == 400 || status == 405 || status == 501)) return tested(true, "WebRTC server answered");
        if (status == 404) return tested(false, "Nothing at that address");
        if (!reply.ok()) return tested(false, "HTTP error " + status);
        if (whep) return tested(true, "WebRTC server answered");
        String type = reply.header("Content-Type").toLowerCase(Locale.ROOT);
        if (kind.equals("snapshot") && !type.startsWith("image/")) return tested(false, "The answer is not a picture");
        if (kind.equals("mjpeg") && !type.startsWith("multipart/")) return tested(false, "The answer is not an MJPEG stream");
        return tested(true, kind.equals("snapshot") ? "Snapshot ready" : kind.equals("mjpeg") ? "MJPEG stream ready" : "Video server answered");
    }

    // ---- POST /v1/companion/cameras/discover ----

    /** What a scan has found so far. Bridge checks run on their own threads while replies still come in. */
    private final class Scan {
        final long deadline;
        final Map<String, Map<String, Object>> devices = new LinkedHashMap<>();
        final List<Map<String, Object>> streams = new ArrayList<>();
        final Set<String> asked = new HashSet<>();
        final Set<String> hosts = new HashSet<>();
        final ExecutorService pool = Executors.newFixedThreadPool(8, work -> {
            Thread thread = new Thread(work, "herald-camera-scan");
            thread.setDaemon(true);
            return thread;
        });
        boolean over;

        Scan(long deadline) { this.deadline = deadline; }

        void reply(InetAddress from, byte[] data) {
            if (data.length > 0 && (data[0] == '<' || data[0] == (byte) 0xef || Character.isWhitespace(data[0]))) {
                Map<String, Object> device = onvifDevice(new String(data, StandardCharsets.UTF_8));
                if (device != null) device(device.get("host") + ":" + device.get("port"), device);
                return;
            }
            String host = from.getHostAddress();
            for (Service service : Service.parse(data)) {
                String name = service.name.toLowerCase(Locale.ROOT);
                for (String bridge : new String[] {"go2rtc", "frigate", "mediamtx"})
                    if (name.contains(bridge) && service.port > 0) check(bridge, host, from, service.port, true);
            }
            usual(host, from);
        }

        void usual(String host, InetAddress address) {
            synchronized (this) {
                if (over || hosts.size() >= MAX_HOSTS || !hosts.add(host)) return;
            }
            check("go2rtc", host, address, 1984, true);
            check("frigate", host, address, 5000, false);
            check("mediamtx", host, address, 9997, true);
        }

        /** named: a locked door here still says which bridge is behind it. */
        private synchronized void check(String bridge, String host, InetAddress address, int port, boolean named) {
            if (over || !asked.add(bridge + " " + host + ":" + port)) return;
            LanNet.Target at = new LanNet.Target(false, host, address, port);
            pool.execute(() -> {
                boolean locked = false;
                List<Map<String, Object>> found = Collections.emptyList();
                try { found = CameraDiscovery.this.bridge(bridge, at, null, SCAN_CALL_MS, deadline); }
                catch (AuthFailed e) {
                    if (!named) return;
                    locked = true;
                } catch (IOException | RuntimeException nothingThere) { return; }
                answered(bridge, at, locked, found);
            });
        }

        private synchronized void answered(String bridge, LanNet.Target at, boolean locked, List<Map<String, Object>> found) {
            if (over) return;
            device(at.host + ":" + at.port, Json.fields("kind", "bridge", "bridge", bridge, "name", bridge + " (" + at.host + ")",
                    "host", at.host, "port", at.port, "needs_auth", locked));
            for (Map<String, Object> stream : found)
                if (streams.size() < MAX_STREAMS && streams.stream().noneMatch(s -> s.get("source").equals(stream.get("source"))))
                    streams.add(stream);
        }

        private synchronized void device(String key, Map<String, Object> device) {
            if (!over && devices.size() < MAX_DEVICES) devices.putIfAbsent(key, device);
        }

        synchronized Map<String, Object> finish() {
            over = true;
            return Json.fields("ok", true, "devices", new ArrayList<>(devices.values()), "streams", new ArrayList<>(streams));
        }
    }

    Map<String, Object> discover(Map<String, Object> doc) {
        Companion.allow(doc, "timeout_ms");
        int timeout = 3000;
        if (doc.containsKey("timeout_ms")) {
            Object value = doc.get("timeout_ms");
            if (!(value instanceof Number) || ((Number) value).doubleValue() != ((Number) value).intValue()
                    || ((Number) value).intValue() < 1000 || ((Number) value).intValue() > 5000) throw CardSpec.bad("timeout_ms");
            timeout = ((Number) value).intValue();
        }
        if (!scanning.compareAndSet(false, true)) throw new Api.Failure(409, "scan already running");
        Scan scan = new Scan(LanNet.in(timeout));
        try {
            for (String host : knownHosts.get()) {
                if (!host.matches("[0-9.]{7,15}")) continue; // Names would wait on a lookup.
                try { scan.usual(host, net.lan(host, scan.deadline)); }
                catch (IOException | Api.Failure elsewhere) { /* Not a camera on this network. */ }
            }
            net.ask(Arrays.asList(
                    new LanNet.Question("239.255.255.250", 3702, wsDiscoveryProbe(UUID.randomUUID().toString()).getBytes(StandardCharsets.UTF_8)),
                    new LanNet.Question("224.0.0.251", 5353, Service.query(SERVICES))), scan.deadline, scan::reply);
            scan.pool.shutdown();
            scan.pool.awaitTermination(250, TimeUnit.MILLISECONDS); // Every check ends at the same deadline.
            return scan.finish();
        } catch (IOException offline) {
            throw new Api.Failure(503, "no local network");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new Api.Failure(503, "scan stopped");
        } finally {
            synchronized (scan) { scan.over = true; }
            scan.pool.shutdownNow();
            scanning.set(false);
        }
    }

    static String wsDiscoveryProbe(String id) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><e:Envelope xmlns:e=\"http://www.w3.org/2003/05/soap-envelope\""
                + " xmlns:w=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\""
                + " xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\""
                + " xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\"><e:Header><w:MessageID>uuid:" + id + "</w:MessageID>"
                + "<w:To e:mustUnderstand=\"true\">urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To>"
                + "<w:Action e:mustUnderstand=\"true\">http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header>"
                + "<e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body></e:Envelope>";
    }

    /** One WS-Discovery answer as a device row, or null when it names no address on this network. */
    static Map<String, Object> onvifDevice(String xml) {
        Xml match;
        try { match = Xml.parse(xml).first("ProbeMatch"); }
        catch (IllegalArgumentException malformed) { return null; }
        if (match == null) return null;
        for (String address : match.textOf("XAddrs").trim().split("\\s+")) {
            URI url = address.length() > 512 ? null : httpUrl(address);
            if (url == null || !literalLan(url.getHost())) continue;
            String name = "", model = "", maker = "";
            for (String scope : match.textOf("Scopes").trim().split("\\s+")) {
                String part = after(scope, "/name/"), hardware = after(scope, "/hardware/");
                String vendor = after(scope, "/manufacturer/");
                if (vendor.isEmpty()) vendor = after(scope, "/mfr/");
                if (name.isEmpty()) name = part;
                if (model.isEmpty()) model = hardware;
                if (maker.isEmpty()) maker = vendor;
            }
            // Many cameras call themselves "Maker Model" and say the model again.
            if (maker.isEmpty() && !model.isEmpty() && name.length() > model.length() && name.endsWith(model))
                maker = name.substring(0, name.length() - model.length()).trim();
            boolean tls = "https".equalsIgnoreCase(url.getScheme());
            return Json.fields("kind", "onvif", "name", name.isEmpty() ? model.isEmpty() ? "Camera" : model : name,
                    "manufacturer", maker, "model", model, "host", url.getHost(),
                    "port", url.getPort() > 0 ? url.getPort() : tls ? 443 : 80, "xaddr", address, "needs_auth", true);
        }
        return null;
    }

    private static String after(String scope, String marker) {
        int at = scope.startsWith("onvif://www.onvif.org/") ? scope.indexOf(marker) : -1;
        return at < 0 ? "" : cameraName(decode(scope.substring(at + marker.length())), "");
    }

    private static boolean literalLan(String host) {
        if (host == null || !host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        byte[] ip = new byte[4];
        String[] parts = host.split("\\.");
        for (int i = 0; i < 4; i++) {
            if (Integer.parseInt(parts[i]) > 255) return false;
            ip[i] = (byte) Integer.parseInt(parts[i]);
        }
        try { return LanNet.isPrivate(InetAddress.getByAddress(ip)); }
        catch (IOException impossible) { return false; }
    }

    /** A DNS-SD service instance. port is 0 when the answer left it out. */
    static final class Service {
        final String name;
        final int port;

        Service(String name, int port) {
            this.name = name;
            this.port = port;
        }

        /** One question per type, asking for an answer straight back to this socket. */
        static byte[] query(String... types) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] head = {0, 0, 0, 0, 0, (byte) types.length, 0, 0, 0, 0, 0, 0};
            out.write(head, 0, head.length);
            for (String type : types) {
                for (String label : type.split("\\.")) {
                    byte[] bytes = label.getBytes(StandardCharsets.UTF_8);
                    out.write(bytes.length);
                    out.write(bytes, 0, bytes.length);
                }
                byte[] tail = {0, 0, 12, (byte) 0x80, 1}; // PTR, class IN, unicast reply welcome.
                out.write(tail, 0, tail.length);
            }
            return out.toByteArray();
        }

        static List<Service> parse(byte[] data) {
            Map<String, Integer> found = new LinkedHashMap<>();
            try {
                if (data.length < 12 || (data[2] & 0x80) == 0) return Collections.emptyList();
                int[] at = {12};
                int questions = word(data, 4), records = Math.min(256, word(data, 6) + word(data, 8) + word(data, 10));
                for (int i = 0; i < questions; i++) {
                    name(data, at);
                    at[0] += 4;
                }
                for (int i = 0; i < records && at[0] < data.length; i++) {
                    String owner = name(data, at);
                    int type = word(data, at[0]), length = word(data, at[0] + 8), body = at[0] + 10;
                    if (type == 12) found.putIfAbsent(name(data, new int[] {body}), 0);
                    if (type == 33) found.put(owner, word(data, body + 4));
                    at[0] = body + length;
                }
            } catch (ArrayIndexOutOfBoundsException | IllegalArgumentException truncated) { /* Keep what was whole. */ }
            List<Service> services = new ArrayList<>();
            found.forEach((name, port) -> services.add(new Service(name, port)));
            return services;
        }

        private static int word(byte[] data, int at) { return (data[at] & 255) << 8 | data[at + 1] & 255; }

        /** at: moved past the name as it stands in the packet, however far its pointers lead. */
        private static String name(byte[] data, int[] at) {
            StringBuilder name = new StringBuilder();
            int i = at[0], jumps = 0;
            boolean jumped = false;
            while (true) {
                int length = data[i] & 255;
                if (length >= 0xc0) {
                    if (++jumps > 16) throw new IllegalArgumentException("pointer loop");
                    if (!jumped) at[0] = i + 2;
                    jumped = true;
                    i = word(data, i) & 0x3fff;
                } else if (length == 0) {
                    if (!jumped) at[0] = i + 1;
                    return name.toString();
                } else {
                    if (i + 1 + length > data.length) throw new IllegalArgumentException("short name");
                    if (name.length() > 0) name.append('.');
                    name.append(new String(data, i + 1, length, StandardCharsets.UTF_8));
                    if (name.length() > 512) throw new IllegalArgumentException("long name");
                    i += 1 + length;
                }
            }
        }
    }

    // ---- Text ----

    /** Null unless it is a plain http or https address with a host and no credentials. */
    private static URI httpUrl(String value) {
        try {
            URI url = URI.create(value.trim());
            boolean http = "http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme());
            return http && url.getHost() != null && url.getRawUserInfo() == null && url.getRawFragment() == null
                    && url.getPort() != 0 && url.getPort() <= 65535 ? url : null;
        } catch (IllegalArgumentException malformed) { return null; }
    }

    private static String path(URI url) {
        URI ascii = URI.create(url.toASCIIString());
        String path = ascii.getRawPath() == null || ascii.getRawPath().isEmpty() ? "/" : ascii.getRawPath();
        return ascii.getRawQuery() == null ? path : path + "?" + ascii.getRawQuery();
    }

    /** A label a phone can save as it is: front_porch becomes Front Porch. */
    static String cameraName(String raw, String fallback) {
        StringBuilder name = new StringBuilder();
        boolean plain = raw.equals(raw.toLowerCase(Locale.ROOT)), start = true;
        for (char c : raw.replace("://", " ").toCharArray()) {
            if (Character.isISOControl(c) || c == '@' || c == '_' || Character.isWhitespace(c)) c = ' ';
            if (c == ' ' && start) continue;
            name.append(plain && start ? Character.toUpperCase(c) : c);
            start = c == ' ';
        }
        String cut = SpokenCards.cut(name.toString().trim(), 48).trim();
        return cut.isEmpty() ? fallback : cut;
    }

    static String encode(String text) {
        StringBuilder out = new StringBuilder();
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 255);
            if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || "-._~".indexOf(c) >= 0) out.append(c);
            else out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                    .append(Character.toUpperCase(Character.forDigit(c & 15, 16)));
        }
        return out.toString();
    }

    private static String encodePath(String path) {
        StringBuilder out = new StringBuilder();
        for (String part : path.split("/")) if (!part.isEmpty()) out.append(out.length() == 0 ? "" : "/").append(encode(part));
        return out.toString();
    }

    private static String decode(String text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < bytes.length; i++) {
            int high = i + 2 < bytes.length ? Character.digit(bytes[i + 1], 16) : -1, low = high < 0 ? -1 : Character.digit(bytes[i + 2], 16);
            if (bytes[i] == '%' && low >= 0) {
                out.write(high << 4 | low);
                i += 2;
            } else out.write(bytes[i]);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * Enough XML for SOAP answers from devices nobody vouches for: elements, attributes, text and CDATA, by local
     * name. It has no document types or entities to expand, and it limits depth and size, so there is nothing to abuse.
     */
    static final class Xml {
        private static final int MAX_DEPTH = 48, MAX_NODES = 20_000;

        final String name;
        final Map<String, String> attributes = new LinkedHashMap<>();
        final List<Xml> children = new ArrayList<>();
        private final StringBuilder text = new StringBuilder();

        private Xml(String name) { this.name = name; }

        static Xml parse(String s) {
            Deque<Xml> open = new ArrayDeque<>();
            Xml root = null;
            int i = 0, nodes = 0;
            while (i < s.length()) {
                if (s.charAt(i) != '<') {
                    int end = s.indexOf('<', i);
                    if (end < 0) end = s.length();
                    if (!open.isEmpty()) open.peek().text.append(unescape(s.substring(i, end)));
                    i = end;
                } else if (s.startsWith("<?", i)) {
                    i = past(s, "?>", i);
                } else if (s.startsWith("<!--", i)) {
                    i = past(s, "-->", i + 4);
                } else if (s.startsWith("<![CDATA[", i)) {
                    int end = past(s, "]]>", i);
                    if (!open.isEmpty()) open.peek().text.append(s, i + 9, end - 3);
                    i = end;
                } else if (s.startsWith("<!", i)) {
                    throw new IllegalArgumentException("document type");
                } else if (s.startsWith("</", i)) {
                    int end = past(s, ">", i);
                    if (open.isEmpty() || !open.pop().name.equals(local(s.substring(i + 2, end - 1).trim())))
                        throw new IllegalArgumentException("unbalanced");
                    i = end;
                } else {
                    if (root != null && open.isEmpty()) throw new IllegalArgumentException("two roots");
                    if (++nodes > MAX_NODES || open.size() >= MAX_DEPTH) throw new IllegalArgumentException("too large");
                    int[] at = {i + 1};
                    Xml node = new Xml(local(word(s, at)));
                    if (node.name.isEmpty()) throw new IllegalArgumentException("no name");
                    boolean empty = attributes(s, at, node);
                    if (root == null) root = node;
                    else open.peek().children.add(node);
                    if (!empty) open.push(node);
                    i = at[0];
                }
            }
            if (root == null || !open.isEmpty()) throw new IllegalArgumentException("incomplete");
            return root;
        }

        private static boolean attributes(String s, int[] at, Xml node) {
            while (true) {
                space(s, at);
                if (s.startsWith("/>", at[0])) {
                    at[0] += 2;
                    return true;
                }
                if (s.startsWith(">", at[0])) {
                    at[0]++;
                    return false;
                }
                String name = word(s, at);
                space(s, at);
                if (name.isEmpty() || !s.startsWith("=", at[0])) throw new IllegalArgumentException("attribute");
                at[0]++;
                space(s, at);
                char quote = at[0] < s.length() ? s.charAt(at[0]) : 0;
                if (quote != '"' && quote != '\'') throw new IllegalArgumentException("attribute");
                int end = past(s, String.valueOf(quote), at[0] + 1);
                node.attributes.put(local(name), unescape(s.substring(at[0] + 1, end - 1)));
                at[0] = end;
            }
        }

        private static int past(String s, String mark, int from) {
            int at = s.indexOf(mark, from);
            if (at < 0) throw new IllegalArgumentException("incomplete");
            return at + mark.length();
        }

        private static void space(String s, int[] at) {
            while (at[0] < s.length() && Character.isWhitespace(s.charAt(at[0]))) at[0]++;
        }

        private static String word(String s, int[] at) {
            int start = at[0];
            while (at[0] < s.length() && " \t\r\n=/><\"'".indexOf(s.charAt(at[0])) < 0) at[0]++;
            return s.substring(start, at[0]);
        }

        private static String local(String name) { return name.substring(name.indexOf(':') + 1); }

        private static String unescape(String s) {
            if (s.indexOf('&') < 0) return s;
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                int end = s.charAt(i) == '&' ? s.indexOf(';', i) : -1;
                String entity = end < 0 || end - i > 10 ? null : s.substring(i + 1, end);
                int c = entity == null ? -1 : entity.equals("amp") ? '&' : entity.equals("lt") ? '<' : entity.equals("gt") ? '>'
                        : entity.equals("quot") ? '"' : entity.equals("apos") ? '\'' : -1;
                if (entity != null && c < 0) {
                    if (entity.matches("#[0-9]{1,7}")) c = Integer.parseInt(entity.substring(1));
                    else if (entity.matches("#[xX][0-9a-fA-F]{1,6}")) c = Integer.parseInt(entity.substring(2), 16);
                    if (!Character.isValidCodePoint(c)) c = -1;
                }
                if (c < 0) out.append(s.charAt(i));
                else {
                    out.appendCodePoint(c);
                    i = end;
                }
            }
            return out.toString();
        }

        static String escape(String s) {
            return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
        }

        /** Every element below this one with that local name, in document order. */
        List<Xml> all(String name) {
            List<Xml> found = new ArrayList<>();
            for (Xml child : children) {
                if (child.name.equals(name)) found.add(child);
                found.addAll(child.all(name));
            }
            return found;
        }

        Xml first(String name) {
            for (Xml child : children) {
                if (child.name.equals(name)) return child;
                Xml deeper = child.first(name);
                if (deeper != null) return deeper;
            }
            return null;
        }

        String textOf(String name) {
            Xml node = first(name);
            return node == null ? "" : node.text.toString().trim();
        }

        String allText() {
            StringBuilder all = new StringBuilder(text);
            for (Xml child : children) all.append(' ').append(child.allText());
            return all.toString();
        }
    }
}
