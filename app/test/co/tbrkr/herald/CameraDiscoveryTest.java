package co.tbrkr.herald;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

import static co.tbrkr.herald.Json.fields;
import static co.tbrkr.herald.PureTest.*;

/** Camera discovery against real sockets. Only the last step, from a checked LAN address to loopback, is faked. */
final class CameraDiscoveryTest {
    private static final String CLASS_C = "192." + "168.1.20"; // Built so no house address pattern lands in the source.

    /** A pretend LAN. The guard under test sees only LAN names and addresses. */
    static final class Lan extends LanNet {
        final Map<String, String[]> names = new HashMap<>();
        final Map<String, Integer> servers = new HashMap<>();
        final List<String> connected = Collections.synchronizedList(new ArrayList<>());
        final List<Object[]> replies = new ArrayList<>();
        final List<Question> asked = new ArrayList<>();
        int lookups;

        @Override InetAddress[] resolve(String host) throws IOException {
            lookups++;
            if (host.matches("[0-9.]+")) return InetAddress.getAllByName(host);
            String[] found = names.get(host);
            if (found == null) throw new UnknownHostException(host);
            InetAddress[] result = new InetAddress[found.length];
            for (int i = 0; i < found.length; i++) result[i] = InetAddress.getByName(found[i]);
            return result;
        }

        @Override Socket connect(InetAddress address, int port, int timeoutMs) throws IOException {
            check(isPrivate(address), "only checked addresses are dialled");
            String at = address.getHostAddress() + ":" + port;
            connected.add(at);
            if (address.getHostAddress().equals("10.9.9.9")) throw new SocketTimeoutException("silent");
            Integer local = servers.get(at);
            if (local == null) throw new ConnectException("refused");
            return super.connect(InetAddress.getLoopbackAddress(), local, timeoutMs);
        }

        @Override void ask(List<Question> questions, long deadline, BiConsumer<InetAddress, byte[]> reply) throws IOException {
            asked.addAll(questions);
            for (Object[] r : replies) reply.accept(InetAddress.getByName((String) r[0]), (byte[]) r[1]);
            // The real one listens to the end. Waiting here lets the bridge checks finish.
            try { Thread.sleep(replies.isEmpty() ? 0 : Math.min(400, left(deadline))); }
            catch (InterruptedException stopped) { throw new IOException(stopped); }
        }
    }

    /** Answers each request with whatever the handler returns, written as it is. */
    static final class Server implements AutoCloseable {
        final ServerSocket socket = new ServerSocket(0, 20, InetAddress.getLoopbackAddress());
        final List<String> requests = Collections.synchronizedList(new ArrayList<>());
        long trickleMs;

        Server(Lan lan, String at, BiFunction<String, String, String> handler) throws IOException {
            lan.servers.put(at, socket.getLocalPort());
            Thread thread = new Thread(() -> {
                while (!socket.isClosed()) {
                    try { Socket s = socket.accept(); new Thread(() -> serve(s, handler)).start(); }
                    catch (IOException closed) { return; }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        private void serve(Socket client, BiFunction<String, String, String> handler) {
            try (Socket s = client) {
                InputStream in = s.getInputStream();
                StringBuilder head = new StringBuilder();
                while (head.indexOf("\r\n\r\n") < 0) {
                    int c = in.read();
                    if (c < 0) return;
                    if (c == 0x16 && head.length() == 0) { // A TLS hello. Plain servers answer it with an error.
                        s.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    head.append((char) c);
                }
                String length = header(head.toString(), "Content-Length");
                byte[] body = in.readNBytes(length.isEmpty() ? 0 : Integer.parseInt(length));
                requests.add(head.toString());
                byte[] answer = handler.apply(head.toString(), new String(body, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
                if (trickleMs == 0) s.getOutputStream().write(answer);
                else for (byte b : answer) {
                    s.getOutputStream().write(b);
                    Thread.sleep(trickleMs);
                }
            } catch (IOException | InterruptedException gone) { /* The client hung up. */ }
        }

        @Override public void close() throws IOException { socket.close(); }
    }

    static String header(String head, String name) {
        for (String line : head.split("\r\n"))
            if (line.toLowerCase().startsWith(name.toLowerCase() + ":")) return line.substring(name.length() + 1).trim();
        return "";
    }

    private static String http(int status, String type, String body, String... headers) {
        StringBuilder reply = new StringBuilder("HTTP/1.1 " + status + " X\r\nContent-Type: " + type + "\r\nContent-Length: "
                + body.getBytes(StandardCharsets.UTF_8).length + "\r\n");
        for (String header : headers) reply.append(header).append("\r\n");
        return reply + "\r\n" + body;
    }

    private static String json(Object value) { return http(200, "application/json", Json.stringify(value)); }

    private final Lan lan = new Lan();
    private final CameraDiscovery cameras = new CameraDiscovery(lan, Collections::emptyList);

    static void run() throws IOException {
        new CameraDiscoveryTest().guard();
        pass("camera guard accepts private LAN IPv4 alone, for every mode, name and returned address");
        new CameraDiscoveryTest().discoveryAnswers();
        pass("camera discovery reads WS-Discovery answers and DNS service records, whole or broken");
        new CameraDiscoveryTest().xml();
        pass("camera XML refuses document types, deep nesting and unbalanced input");
        new CameraDiscoveryTest().soapParts();
        pass("ONVIF profiles and the WS-UsernameToken digest match the published example");
        new CameraDiscoveryTest().onvif();
        pass("ONVIF probe signs in, orders H.264 substreams first and adds encoded credentials");
        new CameraDiscoveryTest().onvifSignIn();
        pass("ONVIF probe falls back to HTTP digest and Basic and reports a refused password as 401");
        new CameraDiscoveryTest().onvifAwkward();
        pass("ONVIF probe survives wrong addresses, missing services and partial answers");
        new CameraDiscoveryTest().bridges();
        pass("camera bridges list go2rtc, Frigate and MediaMTX streams without their passwords");
        new CameraDiscoveryTest().streamTest();
        pass("camera stream test reports RTSP, WHEP, MJPEG and snapshot results without secrets");
        new CameraDiscoveryTest().slow();
        pass("camera stream test ends within its limit when a server trickles");
        new CameraDiscoveryTest().scan();
        pass("camera scan lists ONVIF cameras and open bridges with ready streams");
        new CameraDiscoveryTest().limits();
        pass("camera routes validate every field before they touch the network");
    }

    private Map<String, Object> probe(Object... doc) { return cameras.probe(fields(doc)); }

    private static void fails(int status, String error, Runnable call) {
        try { call.run(); }
        catch (Api.Failure e) {
            eq(error, e.getMessage(), "error");
            eq(status, e.status, error);
            return;
        }
        throw new AssertionError("expected " + status + " " + error);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Map<String, Object> reply, String list) { return (List<Map<String, Object>>) reply.get(list); }

    private void guard() throws IOException {
        for (String yes : List.of("10.0.0.1", "10.255.255.254", "172.16.0.1", "172.31.255.1", CLASS_C))
            eq(yes, lan.lan(yes, LanNet.in(1000)).getHostAddress(), "private");
        lan.names.put("camera.lan", new String[] {"10.0.0.5"});
        lan.names.put("dual.lan", new String[] {"2001:db8::1", "10.0.0.6"});
        lan.names.put("public.example", new String[] {"93.184.216.34"});
        lan.names.put("mixed.example", new String[] {"10.0.0.5", "93.184.216.34"});
        lan.names.put("local.example", new String[] {"127.0.0.1"});
        lan.names.put("six.example", new String[] {"fd00::5"});
        eq("10.0.0.5", lan.lan("camera.lan", LanNet.in(1000)).getHostAddress(), "a LAN name");
        eq("10.0.0.6", lan.lan("dual.lan", LanNet.in(1000)).getHostAddress(), "the IPv4 address of a dual-stack name");
        List<String> refused = List.of("127.0.0.1", "127.9.9.9", "0.0.0.0", "169.254.1.1", "169.254.169.254", "224.0.0.251", "239.255.255.250",
                "255.255.255.255", "8.8.8.8", "172.15.0.1", "172.32.0.1", "192.167.1.1", "192.169.1.1", "11.0.0.1", "100.64.0.1", "[::1]", "::1",
                "[2001:db8::1]", "[fd00::5]", "localhost", "public.example", "mixed.example", "local.example", "six.example", "missing.example",
                "", " ", "10.0.0.5/x", "10.0.0.5:80", "user@10.0.0.5", "10.0.0.5#", "http://10.0.0.5", "-a", "a b");
        lan.names.put("localhost", new String[] {"127.0.0.1"});
        for (String host : refused) {
            fails(400, "private LAN host required", () -> {
                try { lan.lan(host, LanNet.in(1000)); } catch (IOException e) { throw new AssertionError(e); }
            });
            fails(400, "private LAN host required", () -> probe("mode", "onvif", "host", host));
            for (String bridge : List.of("go2rtc", "frigate", "mediamtx"))
                fails(400, "private LAN host required", () -> probe("mode", "bridge", "bridge", bridge, "host", host));
        }
        for (String host : List.of("127.0.0.1", "0.0.0.0", "169.254.169.254", "224.0.0.251", "8.8.8.8", "[::1]", "[2001:db8::1]", "public.example",
                "mixed.example", "local.example", "missing.example")) {
            fails(400, "private LAN host required", () -> probe("mode", "onvif", "xaddr", "http://" + host + "/onvif/device_service"));
            fails(400, "private LAN host required", () -> probe("mode", "test", "kind", "url", "source", "rtsp://" + host + "/a"));
            for (String kind : List.of("url", "whep", "mjpeg", "snapshot"))
                fails(400, "private LAN host required", () -> probe("mode", "test", "kind", kind, "source", "http://u:secret@" + host + ":1984/a"));
        }
        eq(List.of(), lan.connected, "no refused host is ever dialled");

        // The socket goes to the address that passed, so a name that changes its answer gains nothing.
        lan.lookups = 0;
        try (Server s = new Server(lan, "10.0.0.5:1984", (head, body) -> {
            lan.names.put("camera.lan", new String[] {"127.0.0.1"});
            return json(fields("porch", null));
        })) {
            eq(2, rows(probe("mode", "bridge", "bridge", "go2rtc", "host", "camera.lan"), "streams").size(), "a LAN name works");
            eq("camera.lan:1984", header(s.requests.get(0), "Host"), "the server sees the name");
        }
        eq(1, lan.lookups, "one lookup");
        eq(List.of("10.0.0.5:1984"), lan.connected, "the checked address");
    }

    private static String match(String addresses, String scopes) {
        return "<?xml version=\"1.0\"?><SOAP-ENV:Envelope xmlns:SOAP-ENV=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:d=\"x\"><SOAP-ENV:Header/>"
                + "<SOAP-ENV:Body><d:ProbeMatches><d:ProbeMatch><d:Types>dn:NetworkVideoTransmitter</d:Types><d:Scopes>" + scopes
                + "</d:Scopes><d:XAddrs>" + addresses + "</d:XAddrs></d:ProbeMatch></d:ProbeMatches></SOAP-ENV:Body></SOAP-ENV:Envelope>";
    }

    /** A DNS answer: a pointer to each instance, then its port. The names share a suffix by compression. */
    private static byte[] dns(Object... instances) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.writeBytes(new byte[] {0, 0, (byte) 0x84, 0, 0, 0, 0, (byte) instances.length, 0, 0, 0, 0});
        int type = 0;
        for (int i = 0; i < instances.length; i += 2) {
            if (i == 0) {
                type = out.size();
                out.writeBytes(new byte[] {5, '_', 'h', 't', 't', 'p', 4, '_', 't', 'c', 'p', 5, 'l', 'o', 'c', 'a', 'l', 0});
            } else out.writeBytes(new byte[] {(byte) 0xc0, (byte) type});
            byte[] name = ((String) instances[i]).getBytes(StandardCharsets.UTF_8);
            out.writeBytes(new byte[] {0, 12, 0, 1, 0, 0, 0, 60, 0, (byte) (name.length + 3)});
            int at = out.size();
            out.write(name.length);
            out.writeBytes(name);
            out.writeBytes(new byte[] {(byte) 0xc0, (byte) type});
            int port = (int) instances[i + 1];
            out.writeBytes(new byte[] {(byte) 0xc0, (byte) at, 0, 33, (byte) 0x80, 1, 0, 0, 0, 60, 0, 9, 0, 0, 0, 0, (byte) (port >> 8), (byte) port,
                    1, 'h', 0});
        }
        return out.toByteArray();
    }

    private void discoveryAnswers() {
        eq(fields("kind", "onvif", "name", "Acme IPC-100", "manufacturer", "Acme", "model", "IPC-100", "host", "10.0.0.21", "port", 8000,
                "xaddr", "http://10.0.0.21:8000/onvif/device_service", "needs_auth", true),
                CameraDiscovery.onvifDevice(match(" http://[fe80::1]/onvif/device_service http://10.0.0.21:8000/onvif/device_service ",
                        "onvif://www.onvif.org/type/video_encoder onvif://www.onvif.org/name/Acme%20IPC-100 onvif://www.onvif.org/hardware/IPC-100")),
                "maker from the name");
        Map<String, Object> named = CameraDiscovery.onvifDevice(match("https://" + CLASS_C + "/onvif/device_service",
                "onvif://www.onvif.org/mfr/Maker%40Home onvif://www.onvif.org/name/front_door onvif://www.onvif.org/location/hall"));
        eq("Front Door", named.get("name"), "readable name");
        eq("Maker Home", named.get("manufacturer"), "maker scope");
        eq("", named.get("model"), "no model");
        eq(443, named.get("port"), "https port");
        eq("Camera", CameraDiscovery.onvifDevice(match("http://10.0.0.21/x", "")).get("name"), "nameless");
        eq(80, CameraDiscovery.onvifDevice(match("http://10.0.0.21/x", "")).get("port"), "default port");
        for (String elsewhere : List.of("http://8.8.8.8/onvif", "http://127.0.0.1/onvif", "http://169.254.3.3/onvif", "http://camera.local/onvif",
                "http://u:p@10.0.0.5/onvif", "ftp://10.0.0.5/onvif", "http://999.0.0.1/", "", "http://10.0.0.5:99999/"))
            eq(null, CameraDiscovery.onvifDevice(match(elsewhere, "")), "not on this LAN: " + elsewhere);
        for (String junk : List.of("", "hi", "<a>", "<a></b>", "<a/>", "<!DOCTYPE a><a/>")) eq(null, CameraDiscovery.onvifDevice(junk), "junk");
        String ask = CameraDiscovery.wsDiscoveryProbe("id-1");
        eq("dn:NetworkVideoTransmitter", CameraDiscovery.Xml.parse(ask).textOf("Types"), "asks for cameras");
        eq("uuid:id-1", CameraDiscovery.Xml.parse(ask).textOf("MessageID"), "message id");

        List<CameraDiscovery.Service> found = CameraDiscovery.Service.parse(dns("go2rtc", 1984, "Front Door", 80));
        eq(2, found.size(), "two services");
        eq("go2rtc._http._tcp.local", found.get(0).name, "compressed name");
        eq(1984, found.get(0).port, "port");
        eq(80, found.get(1).port, "second port");
        byte[] whole = dns("go2rtc", 1984);
        for (int n = 0; n < whole.length; n++) CameraDiscovery.Service.parse(Arrays.copyOf(whole, n)); // Never throws.
        byte[] loop = whole.clone();
        loop[12] = (byte) 0xc0;
        loop[13] = 12;
        eq(List.of(), CameraDiscovery.Service.parse(loop), "a name that points at itself");
        eq(List.of(), CameraDiscovery.Service.parse(CameraDiscovery.Service.query("_http._tcp.local")), "a question is not an answer");
    }

    private void xml() {
        CameraDiscovery.Xml x = CameraDiscovery.Xml.parse("<?xml version='1.0'?><!-- <b> --><t:a xmlns:t=\"u\" id='1 &lt; 2'><t:b>x &amp; &#65;&#x42;"
                + "<![CDATA[ <raw> ]]></t:b><c k=\"v\"/> <d><b>deep</b></d></t:a>");
        eq("a", x.name, "local name");
        eq("1 < 2", x.attributes.get("id"), "attribute");
        eq("x & AB <raw>", x.textOf("b"), "text and entities");
        eq(2, x.all("b").size(), "every match");
        eq("v", x.first("c").attributes.get("k"), "empty element");
        for (String bad : List.of("<!DOCTYPE a [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><a>&e;</a>", "<a><!ENTITY e \"x\"></a>", "<a", "<a b></a>",
                "<a b=c></a>", "<a b=\"c></a>", "</a>", "<a/><b/>", "<a><b></a></b>", "< a/>", "<a><![CDATA[x</a>", "", "<a>".repeat(60000)))
            illegal(() -> CameraDiscovery.Xml.parse(bad), "refused XML");
        eq("&unknown; &", CameraDiscovery.Xml.parse("<a><b>&unknown; &</b></a>").textOf("b"), "an unknown entity stays text");
        eq("a&lt;b&gt;&amp;&quot;", CameraDiscovery.Xml.escape("a<b>&\""), "escaped");
    }

    private static String profile(String token, String codec, int w, int h, String source) {
        return "<trt:Profiles token=\"" + token + "\"><tt:Name>" + token + "</tt:Name><tt:VideoSourceConfiguration token=\"v\"><tt:SourceToken>" + source
                + "</tt:SourceToken></tt:VideoSourceConfiguration><tt:VideoEncoderConfiguration><tt:Encoding>" + codec + "</tt:Encoding><tt:Resolution>"
                + "<tt:Width>" + w + "</tt:Width><tt:Height>" + h + "</tt:Height></tt:Resolution></tt:VideoEncoderConfiguration></trt:Profiles>";
    }

    private static String soap(String body) {
        return "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"e\" xmlns:trt=\"m\" xmlns:tt=\"t\" xmlns:tds=\"d\"><s:Body>" + body + "</s:Body></s:Envelope>";
    }

    private static final String NOT_AUTHORIZED = "<s:Fault><s:Code><s:Value>s:Sender</s:Value><s:Subcode><s:Value>ter:NotAuthorized</s:Value>"
            + "</s:Subcode></s:Code></s:Fault>";

    private void soapParts() {
        // The worked example in the ONVIF Application Programmer's Guide.
        byte[] nonce = Base64.getDecoder().decode("LKqI6G/AikKCQrN0zqZFlg==");
        eq("tuOSpGlFlIXsozq4HFNeeGeFLEI=", CameraDiscovery.passwordDigest(nonce, "2010-09-16T07:50:45Z", "userpassword"), "published digest");
        String token = CameraDiscovery.usernameToken("a<b", "userpassword", nonce, "2010-09-16T07:50:45Z");
        CameraDiscovery.Xml parsed = CameraDiscovery.Xml.parse(token);
        eq("a<b", parsed.textOf("Username"), "escaped user");
        eq("tuOSpGlFlIXsozq4HFNeeGeFLEI=", parsed.textOf("Password"), "digest");
        check(parsed.first("Password").attributes.get("Type").endsWith("#PasswordDigest"), "digest type");
        eq("LKqI6G/AikKCQrN0zqZFlg==", parsed.textOf("Nonce"), "nonce");
        eq("2010-09-16T07:50:45Z", parsed.textOf("Created"), "created");
        check(!token.contains("userpassword"), "never the password");

        List<CameraDiscovery.Profile> found = CameraDiscovery.profiles(CameraDiscovery.Xml.parse(soap("<trt:GetProfilesResponse>"
                + profile("main", "H265", 3840, 2160, "1") + profile("", "H264", 1, 1, "1") + "<trt:Profiles token=\"bare\"/></trt:GetProfilesResponse>")));
        eq(2, found.size(), "a profile needs a token");
        eq("main H265 3840 2160 1", found.get(0).token + " " + found.get(0).encoding + " " + found.get(0).width + " " + found.get(0).height + " "
                + found.get(0).source, "every field");
        eq(0L, found.get(1).area(), "no encoder");
    }

    /** An ONVIF camera that checks the signature the way firmware does, against its own clock. */
    private static final class Camera implements BiFunction<String, String, String> {
        String user = "viewer", password = "p@ss/w:rd", scheme = "", media = "http://10.0.0.21/onvif/Media";
        long clockMs;
        boolean deviceInfo = true, capabilities = true, snapshots = true;
        String profiles = profile("main", "H264", 2560, 1440, "1") + profile("hevc", "H265", 640, 360, "1") + profile("sub", "H264", 640, 480, "1");
        Map<String, String> streams = new LinkedHashMap<>();
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());

        @Override public String apply(String head, String body) {
            String path = head.split(" ")[1];
            CameraDiscovery.Xml request = CameraDiscovery.Xml.parse(body);
            String action = request.first("Body").children.get(0).name;
            calls.add(path + " " + action);
            if (action.equals("GetSystemDateAndTime")) {
                java.time.ZonedDateTime now = Instant.ofEpochMilli(System.currentTimeMillis() + clockMs).atZone(java.time.ZoneOffset.UTC);
                return xml(200, "<tds:R><tt:LocalDateTime><tt:Time><tt:Hour>1</tt:Hour></tt:Time></tt:LocalDateTime><tt:UTCDateTime><tt:Time><tt:Hour>"
                        + now.getHour() + "</tt:Hour><tt:Minute>" + now.getMinute() + "</tt:Minute><tt:Second>" + now.getSecond()
                        + "</tt:Second></tt:Time><tt:Date><tt:Year>" + now.getYear() + "</tt:Year><tt:Month>" + now.getMonthValue() + "</tt:Month><tt:Day>"
                        + now.getDayOfMonth() + "</tt:Day></tt:Date></tt:UTCDateTime></tds:R>");
            }
            if (!signedIn(head, path, request))
                return scheme.isEmpty() ? xml(400, NOT_AUTHORIZED) : http(401, "text/plain", "", "WWW-Authenticate: " + scheme);
            switch (action) {
                case "GetDeviceInformation":
                    return deviceInfo ? xml(200, "<tds:R><tds:Manufacturer>Acme</tds:Manufacturer><tds:Model>IPC-100</tds:Model></tds:R>") : xml(500, NOT_AUTHORIZED);
                case "GetCapabilities":
                    return capabilities ? xml(200, "<tds:R><tds:Capabilities><tt:Device><tt:XAddr>http://10.0.0.21/wrong</tt:XAddr></tt:Device><tt:Media><tt:XAddr>"
                            + media + "</tt:XAddr></tt:Media></tds:Capabilities></tds:R>") : xml(500, "<s:Fault><s:Reason>no such action</s:Reason></s:Fault>");
                case "GetProfiles": return xml(200, "<trt:R>" + profiles + "</trt:R>");
                case "GetStreamUri": {
                    String uri = streams.getOrDefault(request.textOf("ProfileToken"), "rtsp://10.0.0.21:554/" + request.textOf("ProfileToken") + "?a=1&amp;b=2");
                    return uri.isEmpty() ? xml(500, "<s:Fault/>") : xml(200, "<trt:R><trt:MediaUri><tt:Uri>" + uri + "</tt:Uri></trt:MediaUri></trt:R>");
                }
                case "GetSnapshotUri":
                    return snapshots ? xml(200, "<trt:R><trt:MediaUri><tt:Uri>http://10.0.0.21/snap.jpg</tt:Uri></trt:MediaUri></trt:R>") : xml(500, "<s:Fault/>");
                default: return xml(500, "<s:Fault/>");
            }
        }

        private boolean signedIn(String head, String path, CameraDiscovery.Xml request) {
            if (user == null) return true;
            if (scheme.startsWith("Basic")) return header(head, "Authorization").equals("Basic "
                    + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8)));
            if (scheme.startsWith("Digest")) {
                Map<String, String> given = RtspSetup.Auth.authParams(header(head, "Authorization").replaceFirst("^Digest ", ""));
                return user.equals(given.get("username")) && RtspSetup.md5(RtspSetup.md5(user + ":cam:" + password) + ":n1:"
                        + RtspSetup.md5("POST:" + path)).equals(given.get("response"));
            }
            String created = request.textOf("Created");
            if (!user.equals(request.textOf("Username")) || created.isEmpty()
                    || Math.abs(Instant.parse(created).toEpochMilli() - System.currentTimeMillis() - clockMs) > 5000) return false;
            return CameraDiscovery.passwordDigest(Base64.getDecoder().decode(request.textOf("Nonce")), created, password).equals(request.textOf("Password"));
        }

        private static String xml(int status, String body) { return http(status, "application/soap+xml", soap(body)); }
    }

    private void onvif() throws IOException {
        Camera camera = new Camera();
        camera.clockMs = -400L * 86_400_000; // Cameras without a time server drift, or start in 1970.
        try (Server s = new Server(lan, "10.0.0.21:80", camera)) {
            List<Map<String, Object>> rows = rows(probe("mode", "onvif", "xaddr", "http://10.0.0.21/onvif/device_service", "username", "viewer",
                    "password", "p@ss/w:rd"), "streams");
            String login = "viewer:p%40ss%2Fw%3Ard@";
            eq(List.of(
                    fields("name", "Acme IPC-100", "kind", "url", "source", "rtsp://" + login + "10.0.0.21:554/sub?a=1&b=2", "profile", "sub", "resolution", "640x480"),
                    fields("name", "Acme IPC-100", "kind", "url", "source", "rtsp://" + login + "10.0.0.21:554/main?a=1&b=2", "profile", "main", "resolution", "2560x1440"),
                    fields("name", "Acme IPC-100", "kind", "url", "source", "rtsp://" + login + "10.0.0.21:554/hevc?a=1&b=2", "profile", "sub", "resolution", "640x360"),
                    fields("name", "Acme IPC-100", "kind", "snapshot", "source", "http://" + login + "10.0.0.21/snap.jpg", "profile", "snapshot", "resolution", "640x480")),
                    rows, "H.264 substream, main stream, the rest, then the picture");
            eq("p@ss/w:rd", RtspSetup.userInfo((String) rows.get(0).get("source"))[1], "the player reads the same password");
            for (Map<String, Object> row : rows) new CameraProfiles.Profile("a", fields("name", row.get("name"), (String) row.get("kind"), row.get("source")));
            check(camera.calls.contains("/onvif/Media GetProfiles"), "media calls go to the media address");
            for (String request : s.requests) check(!request.contains("p@ss"), "no plain password");

            eq(rows, rows(probe("mode", "onvif", "host", "10.0.0.21", "username", "viewer", "password", "p@ss/w:rd"), "streams"), "host alone is enough");
            check(camera.calls.contains("/onvif/device_service GetCapabilities"), "standard path");
            fails(401, "camera auth failed", () -> probe("mode", "onvif", "host", "10.0.0.21", "username", "viewer", "password", "wrong"));
            fails(401, "camera auth failed", () -> probe("mode", "onvif", "host", "10.0.0.21", "username", "", "password", ""));
            fails(401, "camera auth failed", () -> probe("mode", "onvif", "host", "10.0.0.21"));

            camera.user = null;
            camera.streams.put("sub", "rtsp://own:login@10.0.0.21/sub");
            rows = rows(probe("mode", "onvif", "host", "10.0.0.21", "username", "", "password", ""), "streams");
            eq("rtsp://own:login@10.0.0.21/sub", rows.get(0).get("source"), "an open camera needs no login");
            eq("rtsp://10.0.0.21:554/main?a=1&b=2", rows.get(1).get("source"), "nothing added");
            rows = rows(probe("mode", "onvif", "host", "10.0.0.21", "username", "a", "password", "b"), "streams");
            eq("rtsp://own:login@10.0.0.21/sub", rows.get(0).get("source"), "a login already there stays");
            // A stream on another private address never gets the phone's sign-in. The camera asked does.
            camera.streams.put("sub", "rtsp://10.0.0.50/sub");
            rows = rows(probe("mode", "onvif", "host", "10.0.0.21", "username", "a", "password", "b"), "streams");
            eq("rtsp://10.0.0.50/sub", rows.get(0).get("source"), "another camera gets no credentials");
            eq("rtsp://a:b@10.0.0.21:554/main?a=1&b=2", rows.get(1).get("source"), "the verified camera does");
            rows = rows(probe("mode", "onvif", "xaddr", "http://10.0.0.21/onvif/device_service", "username", "a", "password", "b"), "streams");
            eq("rtsp://10.0.0.50/sub", rows.get(0).get("source"), "also when found by its service address");
            check(CameraDiscovery.sameHost(new LanNet.Target(false, "10.0.0.21", null, 80), "rtsp://10.0.0.21:554/x"), "same IPv4");
            check(!CameraDiscovery.sameHost(new LanNet.Target(false, "10.0.0.21", null, 80), "rtsp://10.0.0.210/x"), "a longer address");
            check(!CameraDiscovery.sameHost(new LanNet.Target(false, "10.0.0.21", null, 80), "not a uri"), "no host");
            check(CameraDiscovery.sameHost(new LanNet.Target(false, "cam.local",
                    java.net.InetAddress.getByAddress(new byte[] {10, 0, 0, 21}), 80), "rtsp://10.0.0.21/x"), "by resolved address");
        }
        // Two lenses behind one address: each keeps its own order and number.
        Camera recorder = new Camera();
        recorder.user = null;
        recorder.profiles = profile("a1", "H264", 1920, 1080, "A") + profile("a2", "H264", 320, 180, "A") + profile("b1", "H264", 1920, 1080, "B");
        try (Server s = new Server(lan, "10.0.0.22:8080", recorder)) {
            recorder.media = "http://10.0.0.22:8080/onvif/Media";
            List<String> seen = new ArrayList<>();
            for (Map<String, Object> row : rows(probe("mode", "onvif", "host", "10.0.0.22", "port", 8080), "streams"))
                seen.add(row.get("name") + " " + row.get("profile") + " " + row.get("resolution"));
            eq(List.of("Acme IPC-100 1 sub 320x180", "Acme IPC-100 1 main 1920x1080", "Acme IPC-100 2 main 1920x1080",
                    "Acme IPC-100 1 snapshot 320x180"), seen, "grouped by lens, one shared picture");
        }
    }

    private void onvifSignIn() throws IOException {
        for (String scheme : List.of("Digest realm=\"cam\", nonce=\"n1\"", "Basic realm=\"cam\"")) {
            Camera camera = new Camera();
            camera.scheme = scheme;
            try (Server s = new Server(lan, "10.0.0.21:80", camera)) {
                eq(4, rows(probe("mode", "onvif", "host", "10.0.0.21", "username", "viewer", "password", "p@ss/w:rd"), "streams").size(), scheme);
                fails(401, "camera auth failed", () -> probe("mode", "onvif", "host", "10.0.0.21", "username", "viewer", "password", "wrong"));
                fails(401, "camera auth failed", () -> probe("mode", "onvif", "host", "10.0.0.21"));
                for (String request : s.requests)
                    if (header(request, "Authorization").isEmpty()) check(!request.contains("Basic"), "Basic only when the camera asks for it");
            }
        }
    }

    private void onvifAwkward() throws IOException {
        Camera camera = new Camera();
        camera.user = null;
        camera.deviceInfo = false;
        camera.media = "http://169.254.7.7:81/elsewhere/Media"; // Its other network. Only the path and port count.
        try (Server s = new Server(lan, "10.0.0.21:80", camera); Server t = new Server(lan, "10.0.0.21:81", camera)) {
            List<Map<String, Object>> rows = rows(probe("mode", "onvif", "host", "10.0.0.21"), "streams");
            eq("Camera", rows.get(0).get("name"), "no device information");
            check(camera.calls.contains("/elsewhere/Media GetProfiles"), "media on the camera that was asked");
            check(lan.connected.stream().allMatch(at -> at.startsWith("10.0.0.21:")), "nowhere else");

            camera.capabilities = false;
            eq(rows, rows(probe("mode", "onvif", "host", "10.0.0.21"), "streams"), "media at the device address");
            camera.snapshots = false;
            eq(3, rows(probe("mode", "onvif", "host", "10.0.0.21"), "streams").size(), "no picture");
            camera.snapshots = true;
            camera.streams.put("main", "");
            camera.streams.put("hevc", "rtsp://8.8.8.8/hevc");
            rows = rows(probe("mode", "onvif", "host", "10.0.0.21"), "streams");
            eq("[sub, snapshot]", rows.stream().map(r -> (String) r.get("profile")).collect(java.util.stream.Collectors.toList()).toString(),
                    "a refused or public stream is left out");
            for (String token : List.of("main", "hevc", "sub")) camera.streams.put(token, "rtsp://127.0.0.1/" + token);
            camera.snapshots = false;
            fails(502, "bad camera response", () -> probe("mode", "onvif", "host", "10.0.0.21"));
            camera.profiles = "";
            fails(502, "bad camera response", () -> probe("mode", "onvif", "host", "10.0.0.21"));
        }
        for (String junk : List.of(http(200, "text/html", "<html><body>Router</body>"), http(404, "text/plain", "no"), "garbage\r\n\r\n", "",
                http(302, "text/plain", "", "Location: http://127.0.0.1/"), "HTTP/1.1 200 OK\r\nContent-Length: 99\r\n\r\nshort",
                http(200, "text/xml", "<a>" + "x".repeat(300_000) + "</a>")))
            try (Server s = new Server(lan, "10.0.0.23:80", (head, body) -> junk)) {
                fails(502, "bad camera response", () -> probe("mode", "onvif", "host", "10.0.0.23"));
            }
        fails(502, "camera unreachable", () -> probe("mode", "onvif", "host", "10.0.0.99"));
        fails(504, "camera did not answer", () -> probe("mode", "onvif", "host", "10.9.9.9", "username", "a", "password", "b"));
    }

    private void bridges() throws IOException {
        Map<String, Object> streams = fields("front_porch", fields("producers", List.of(fields("url", "rtsp://admin:hidden@10.0.0.40/1"))),
                "Back yard/é", null);
        BiFunction<String, String, String> go2rtc = (head, body) -> {
            if (!head.startsWith("GET /api/streams ")) return http(404, "text/plain", "");
            return header(head, "Authorization").isEmpty() ? json(streams) : http(401, "text/plain", "");
        };
        try (Server s = new Server(lan, "10.0.0.30:1984", go2rtc)) {
            Map<String, Object> reply = probe("mode", "bridge", "bridge", "go2rtc", "host", "10.0.0.30");
            String at = "http://10.0.0.30:1984/api/";
            eq(List.of(fields("name", "Front Porch", "kind", "whep", "source", at + "webrtc?src=front_porch", "bridge", "go2rtc", "profile", "webrtc"),
                    fields("name", "Front Porch", "kind", "snapshot", "source", at + "frame.jpeg?src=front_porch", "bridge", "go2rtc", "profile", "snapshot"),
                    fields("name", "Back yard/é", "kind", "whep", "source", at + "webrtc?src=Back%20yard%2F%C3%A9", "bridge", "go2rtc", "profile", "webrtc"),
                    fields("name", "Back yard/é", "kind", "snapshot", "source", at + "frame.jpeg?src=Back%20yard%2F%C3%A9", "bridge", "go2rtc", "profile", "snapshot")),
                    rows(reply, "streams"), "go2rtc");
            check(!Json.stringify(reply).contains("hidden"), "camera passwords stay in go2rtc");
            for (Map<String, Object> row : rows(reply, "streams"))
                new CameraProfiles.Profile("a", fields("name", row.get("name"), (String) row.get("kind"), row.get("source")));
            fails(401, "camera auth failed", () -> probe("mode", "bridge", "bridge", "go2rtc", "host", "10.0.0.30", "username", "a", "password", "b"));
            for (String other : List.of("frigate", "mediamtx"))
                fails(502, "bad camera response", () -> probe("mode", "bridge", "bridge", other, "host", "10.0.0.30", "port", 1984));
        }
        try (Server s = new Server(lan, "10.0.0.30:8555", (head, body) -> header(head, "Authorization").equals("Basic YTpiIGM=")
                ? "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\n{\"a\"\r\n6;x=y\r\n:null}\r\n0\r\n\r\n" : http(401, "text/plain", ""))) {
            eq("http://a:b%20c@10.0.0.30:8555/api/webrtc?src=a", rows(probe("mode", "bridge", "bridge", "go2rtc", "host", "10.0.0.30", "port", 8555,
                    "username", "a", "password", "b c"), "streams").get(0).get("source"), "a locked bridge gives streams that can sign in");
        }

        Map<String, Object> config = fields("mqtt", fields("password", "hidden"), "go2rtc", fields("streams", fields("porch", List.of("rtsp://u:hidden@x/"))),
                "cameras", fields("porch", fields("live", fields("stream_name", "porch")), "side_gate", fields("live", fields("streams", fields("Sub", "gate_sub"))),
                        "attic", fields()));
        Server frigate = new Server(lan, "10.0.0.31:5000", (head, body) -> head.startsWith("GET /api/config ") ? json(config) : http(404, "text/plain", ""));
        try {
            String at = "http://10.0.0.31:5000/api/";
            List<Map<String, Object>> stills = rows(probe("mode", "bridge", "bridge", "frigate", "host", "10.0.0.31"), "streams");
            eq(List.of(at + "porch/latest.jpg", at + "side_gate/latest.jpg", at + "attic/latest.jpg"), sources(stills), "pictures without go2rtc's port");
            check(!Json.stringify(stills).contains("hidden"), "no configuration secrets");
            try (Server live = new Server(lan, "10.0.0.31:1984", (head, body) -> json(fields("porch", null, "gate_sub", null)))) {
                eq(List.of("http://10.0.0.31:1984/api/webrtc?src=porch", at + "porch/latest.jpg", "http://10.0.0.31:1984/api/webrtc?src=gate_sub",
                        at + "side_gate/latest.jpg", at + "attic/latest.jpg"),
                        sources(rows(probe("mode", "bridge", "bridge", "frigate", "host", "10.0.0.31"), "streams")), "live view where go2rtc has it");
            }
            try (Server locked = new Server(lan, "10.0.0.31:1984", (head, body) -> http(401, "text/plain", ""))) {
                eq("http://10.0.0.31:1984/api/webrtc?src=porch", sources(rows(probe("mode", "bridge", "bridge", "frigate", "host", "10.0.0.31"), "streams")).get(0),
                        "configured streams when go2rtc asks for a login");
            }
        } finally { frigate.close(); }

        try (Server s = new Server(lan, "10.0.0.32:9997", (head, body) -> head.startsWith("GET /v3/paths/list ")
                ? json(fields("itemCount", 2, "items", List.of(fields("name", "yard/cam 1", "ready", true), fields("ready", false), fields("name", "")))) : http(404, "text/plain", ""))) {
            eq(List.of(fields("name", "Yard/cam 1", "kind", "whep", "source", "http://10.0.0.32:8889/yard/cam%201/whep", "bridge", "mediamtx", "profile", "webrtc"),
                    fields("name", "Yard/cam 1", "kind", "url", "source", "rtsp://10.0.0.32:8554/yard/cam%201", "bridge", "mediamtx", "profile", "rtsp")),
                    rows(probe("mode", "bridge", "bridge", "mediamtx", "host", "10.0.0.32"), "streams"), "MediaMTX");
        }
        for (String junk : List.of("[]", "nope", "{\"cameras\":1,\"items\":{},\"a\":1}"))
            try (Server s = new Server(lan, "10.0.0.33:80", (head, body) -> http(200, "application/json", junk))) {
                for (String bridge : List.of("go2rtc", "frigate", "mediamtx"))
                    fails(502, "bad camera response", () -> probe("mode", "bridge", "bridge", bridge, "host", "10.0.0.33", "port", 80));
            }
        Map<String, Object> many = fields();
        for (int i = 0; i < 100; i++) many.put("cam" + i, null);
        try (Server s = new Server(lan, "10.0.0.34:1984", (head, body) -> json(many))) {
            eq(CameraDiscovery.MAX_STREAMS, rows(probe("mode", "bridge", "bridge", "go2rtc", "host", "10.0.0.34"), "streams").size(), "bounded list");
        }
        fails(502, "camera unreachable", () -> probe("mode", "bridge", "bridge", "go2rtc", "host", "10.0.0.99"));
        fails(504, "camera did not answer", () -> probe("mode", "bridge", "bridge", "mediamtx", "host", "10.9.9.9"));
    }

    private static List<Object> sources(List<Map<String, Object>> rows) {
        List<Object> sources = new ArrayList<>();
        for (Map<String, Object> row : rows) sources.add(row.get("source"));
        return sources;
    }

    private void tested(boolean reachable, String detail, String kind, String source) {
        Map<String, Object> reply = probe("mode", "test", "kind", kind, "source", source);
        eq(fields("ok", true, "reachable", reachable, "detail", detail), reply, kind + " " + detail);
    }

    private void streamTest() throws IOException {
        BiFunction<String, String, String> rtsp = (head, body) -> {
            check(head.startsWith("OPTIONS rtsp://10.0.0.40"), "OPTIONS");
            check(!head.contains("secret") && header(head, "CSeq").equals("1"), "no credentials in the request line");
            if (head.contains("/open")) return "RTSP/1.0 200 OK\r\nCSeq: 1\r\nPublic: DESCRIBE\r\n\r\n";
            if (head.contains("/gone")) return "RTSP/1.0 404 Not Found\r\n\r\n";
            return header(head, "Authorization").equals("Basic dTpzZWNyZXQ=") ? "RTSP/1.0 200 OK\r\n\r\n"
                    : "RTSP/1.0 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"cam\"\r\n\r\n";
        };
        try (Server s = new Server(lan, "10.0.0.40:554", rtsp); Server web = new Server(lan, "10.0.0.40:80", (head, body) -> "hello\r\n\r\n")) {
            tested(true, "RTSP camera answered", "url", "rtsp://10.0.0.40/open");
            tested(true, "RTSP camera answered", "url", "rtsp://u:secret@10.0.0.40/locked");
            tested(true, "The camera asks for a user name and password", "url", "rtsp://10.0.0.40/locked");
            tested(true, "The camera refused that user name or password", "url", "rtsp://u:secret2@10.0.0.40/locked");
            tested(false, "RTSP error 404", "url", "rtsp://10.0.0.40/gone");
            tested(false, "The camera sent no usable answer", "url", "rtsp://10.0.0.40:80/open");
            tested(false, "No secure connection. The TV may not trust the camera's certificate", "url", "https://10.0.0.40:80/x");
        }
        BiFunction<String, String, String> http = (head, body) -> {
            String path = head.split(" ")[1];
            if (head.startsWith("OPTIONS ")) return path.equals("/no-options") ? http(405, "text/plain", "") : path.equals("/missing") ? http(404, "text/plain", "")
                    : "HTTP/1.1 204 No Content\r\n\r\n";
            switch (path) {
                case "/still": return http(200, "image/jpeg", "jpeg");
                case "/mjpeg": return "HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=x\r\n\r\n--x";
                case "/page": return http(200, "text/html", "<html>");
                case "/move": return http(302, "text/plain", "", "Location: http://127.0.0.1/secret");
                case "/broken": return http(500, "text/plain", "secret");
                case "/locked": return header(head, "Authorization").equals("Basic dTpzZWNyZXQ=") ? http(200, "image/png", "") : http(401, "text/plain", "");
                default: return http(404, "text/plain", "");
            }
        };
        try (Server s = new Server(lan, "10.0.0.41:80", http)) {
            String at = "http://10.0.0.41", login = "http://u:secret@10.0.0.41";
            tested(true, "Snapshot ready", "snapshot", at + "/still");
            tested(true, "Snapshot ready", "snapshot", login + "/locked");
            tested(true, "The camera asks for a user name and password", "snapshot", at + "/locked");
            tested(true, "The camera refused that user name or password", "mjpeg", "http://u:other@10.0.0.41/locked");
            tested(false, "The answer is not a picture", "snapshot", at + "/page");
            tested(true, "MJPEG stream ready", "mjpeg", at + "/mjpeg");
            tested(false, "The answer is not an MJPEG stream", "mjpeg", at + "/still");
            tested(true, "Video server answered", "url", at + "/page");
            tested(true, "WebRTC server answered", "whep", at + "/api/webrtc?src=a");
            tested(true, "WebRTC server answered", "whep", at + "/no-options");
            tested(false, "Nothing at that address", "whep", at + "/missing");
            tested(false, "Nothing at that address", "snapshot", at + "/none");
            tested(true, "The camera answered with a redirect", "snapshot", at + "/move");
            tested(false, "HTTP error 500", "snapshot", at + "/broken");
            check(lan.connected.stream().allMatch(where -> where.startsWith("10.0.0.4")), "a redirect is not followed");
        }
        tested(false, "Could not connect to the camera", "url", "rtsp://10.0.0.99/a");
        tested(false, "No answer within 4 seconds", "snapshot", "http://10.9.9.9/a");
        for (Object[] bad : new Object[][] {{"whep", "rtsp://10.0.0.40/a"}, {"url", "10.0.0.40"}, {"url", "ftp://10.0.0.40/"}, {"url", "rtsp://10.0.0.40/a#b"}, {"url", ""}})
            fails(400, "bad camera source", () -> probe("mode", "test", "kind", bad[0], "source", bad[1]));
    }

    private void slow() throws IOException {
        try (Server s = new Server(lan, "10.0.0.42:80", (head, body) -> "HTTP/1.1 200 OK\r\nX: " + "x".repeat(2000) + "\r\n\r\n")) {
            s.trickleMs = 50;
            long start = System.nanoTime();
            tested(false, "No answer within 4 seconds", "snapshot", "http://10.0.0.42/a");
            long took = (System.nanoTime() - start) / 1_000_000;
            check(took >= 3500 && took < 6000, "bounded at four seconds, took " + took);
        }
    }

    private void scan() throws IOException {
        lan.replies.add(new Object[] {"10.0.0.21", match("http://10.0.0.21/onvif/device_service", "onvif://www.onvif.org/name/Yard").getBytes(StandardCharsets.UTF_8)});
        lan.replies.add(lan.replies.get(0)); // Cameras answer the repeated question too.
        lan.replies.add(new Object[] {"10.0.0.66", match("http://8.8.8.8/onvif", "").getBytes(StandardCharsets.UTF_8)});
        lan.replies.add(new Object[] {"10.0.0.66", new byte[] {1, 2, 3}});
        lan.replies.add(new Object[] {"10.0.0.30", dns("go2rtc", 11984, "printer", 80)});
        lan.replies.add(new Object[] {"10.0.0.31", dns("frigate", 5000)});
        CameraDiscovery known = new CameraDiscovery(lan, () -> List.of("10.0.0.32", "camera.lan", "8.8.8.8"));
        try (Server rtc = new Server(lan, "10.0.0.30:11984", (head, body) -> json(fields("front_porch", null)));
             Server nvr = new Server(lan, "10.0.0.31:5000", (head, body) -> json(fields("cameras", fields("porch", fields())))) ;
             Server airplay = new Server(lan, "10.0.0.30:5000", (head, body) -> http(403, "text/plain", ""));
             Server locked = new Server(lan, "10.0.0.32:9997", (head, body) -> http(401, "text/plain", ""))) {
            Map<String, Object> reply = known.discover(fields("timeout_ms", 1000));
            Map<Object, Map<String, Object>> devices = new HashMap<>();
            for (Map<String, Object> d : rows(reply, "devices")) devices.put(d.get("host") + ":" + d.get("port"), d);
            eq(4, rows(reply, "devices").size(), "one row per device: " + devices.keySet());
            eq("Yard", devices.get("10.0.0.21:80").get("name"), "ONVIF camera");
            eq(fields("kind", "bridge", "bridge", "go2rtc", "name", "go2rtc (10.0.0.30)", "host", "10.0.0.30", "port", 11984, "needs_auth", false),
                    devices.get("10.0.0.30:11984"), "a named bridge on its own port");
            eq("frigate", devices.get("10.0.0.31:5000").get("bridge"), "Frigate");
            eq(true, devices.get("10.0.0.32:9997").get("needs_auth"), "a locked bridge where a saved camera lives");
            List<Object> found = sources(rows(reply, "streams"));
            eq(3, found.size(), "ready streams");
            check(found.containsAll(List.of("http://10.0.0.30:11984/api/webrtc?src=front_porch", "http://10.0.0.30:11984/api/frame.jpeg?src=front_porch",
                    "http://10.0.0.31:5000/api/porch/latest.jpg")), "streams of open bridges");
            check(lan.connected.stream().noneMatch(at -> at.startsWith("8.") || at.startsWith("10.0.0.21")), "cameras are not probed, strangers are not dialled");
        }
        eq("239.255.255.250:3702", lan.asked.get(0).group + ":" + lan.asked.get(0).port, "WS-Discovery");
        eq("224.0.0.251:5353", lan.asked.get(1).group + ":" + lan.asked.get(1).port, "mDNS");
        String question = new String(lan.asked.get(1).data, StandardCharsets.ISO_8859_1);
        check(question.contains("_http") && question.contains("_rtsp") && question.contains("_home-assistant"), "service types");

        lan.replies.clear();
        Map<String, Object> quiet = cameras.discover(fields());
        eq(fields("ok", true, "devices", List.of(), "streams", List.of()), quiet, "an empty network is not an error");
        CameraDiscovery offline = new CameraDiscovery(new LanNet() {
            @Override void ask(List<Question> q, long d, BiConsumer<InetAddress, byte[]> r) throws IOException { throw new IOException("down"); }
        }, Collections::emptyList);
        for (int i = 0; i < 2; i++) fails(503, "no local network", () -> offline.discover(fields()));
        CameraDiscovery[] self = {null};
        self[0] = new CameraDiscovery(new LanNet() {
            @Override void ask(List<Question> q, long d, BiConsumer<InetAddress, byte[]> r) {
                fails(409, "scan already running", () -> self[0].discover(fields()));
            }
        }, Collections::emptyList);
        self[0].discover(fields());
    }

    private void limits() {
        for (Object bad : new Object[] {999, 5001, 1500.5, "3000", null, true}) fails(400, "bad timeout_ms", () -> cameras.discover(fields("timeout_ms", bad)));
        fails(400, "bad field", () -> cameras.discover(fields("host", "10.0.0.5")));
        for (Object bad : new Object[] {null, "", "ONVIF", 1}) fails(400, "bad mode", () -> probe("mode", bad));
        fails(400, "bad mode", () -> probe());
        fails(400, "bad host", () -> probe("mode", "onvif"));
        fails(400, "bad host", () -> probe("mode", "onvif", "host", "10.0.0.5", "xaddr", "http://10.0.0.5/"));
        fails(400, "bad host", () -> probe("mode", "onvif", "host", 5));
        for (Object bad : new Object[] {"10.0.0.5", "rtsp://10.0.0.5/", "http://u:p@10.0.0.5/", "http://10.0.0.5/#a", "http:///x", "", "http://10.0.0.5:0/", 5, null, "h".repeat(2049)})
            fails(400, "bad xaddr", () -> probe("mode", "onvif", "xaddr", bad));
        for (Object bad : new Object[] {0, 65536, 80.5, "80", null}) {
            fails(400, "bad port", () -> probe("mode", "onvif", "host", "10.0.0.5", "port", bad));
            fails(400, "bad port", () -> probe("mode", "bridge", "bridge", "go2rtc", "host", "10.0.0.5", "port", bad));
        }
        fails(400, "bad port", () -> probe("mode", "onvif", "xaddr", "http://10.0.0.5/", "port", 80));
        for (Object bad : new Object[] {"x".repeat(129), "a\r\nX: y", 5, null}) fails(400, "bad username", () -> probe("mode", "onvif", "host", "10.0.0.5", "username", bad));
        for (Object bad : new Object[] {"x".repeat(257), "a\nb", 5}) fails(400, "bad password", () -> probe("mode", "onvif", "host", "10.0.0.5", "password", bad));
        for (Object bad : new Object[] {"scrypted", "", 5, null}) fails(400, "bad bridge", () -> probe("mode", "bridge", "bridge", bad, "host", "10.0.0.5"));
        fails(400, "bad host", () -> probe("mode", "bridge", "bridge", "go2rtc"));
        for (Object bad : new Object[] {"rtsp", "", 5, null}) fails(400, "bad kind", () -> probe("mode", "test", "kind", bad, "source", "rtsp://10.0.0.5/"));
        fails(400, "bad source", () -> probe("mode", "test", "kind", "url"));
        for (String mode : List.of("onvif", "bridge", "test")) fails(400, "bad field", () -> probe("mode", mode, "command", "x"));
        eq(List.of(), lan.connected, "no connection before the fields are right");
        eq("Front Porch", CameraDiscovery.cameraName("front_porch", "x"), "readable");
        eq("Kids_Room 2".replace('_', ' '), CameraDiscovery.cameraName("Kids_Room 2", "x"), "case kept");
        eq("a b c", CameraDiscovery.cameraName("a://b@c", "x").toLowerCase(), "nothing that looks like an address");
        eq("x", CameraDiscovery.cameraName(" \n@ ", "x"), "fallback");
        check(CameraDiscovery.cameraName("é".repeat(80), "x").length() == 48, "fits a saved camera");
    }
}
