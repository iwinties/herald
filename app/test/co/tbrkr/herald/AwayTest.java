package co.tbrkr.herald;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

import static co.tbrkr.herald.PureTest.*;

/** JVM tests for Herald Anywhere: AwaySeal, AwaySocket, board integration, AwayInbox and AwayLink. */
public final class AwayTest {
    public static void main(String[] args) throws Exception {
        testRoot = Files.createTempDirectory("herald-away-fixtures").toFile();
        try {
            run();
        } finally {
            deleteTree(testRoot);
        }
    }

    static void run() throws Exception {
        awaySealVectors();
        awayPassAndTicket();
        awaySocket();
        awayBoardRules();
        awayInboxFixtureWindows();
        awayInboxLifecycle();
        awayDormantAndRoutes();
        awayLinkRelayAndConcurrency();
        awayServerDesignC1ToC6();
        awayReviewFixes();
    }

    // ---- Shared fixture checks for AwaySeal

    @SuppressWarnings("unchecked")
    static Map<String, Object> loadFixture() throws IOException {
        File dir = new File(System.getProperty("herald.fixtures", "tests/fixtures"));
        return Json.parse(Files.readString(new File(dir, "away_envelope_r1.json").toPath()));
    }

    @SuppressWarnings("unchecked")
    private static void awaySealVectors() throws IOException {
        Map<String, Object> doc = loadFixture();
        Map<String, Object> limits = (Map<String, Object>) doc.get("limits");
        eq(((Number) limits.get("window")).intValue(), AwaySeal.WINDOW, "window limit");
        eq(((Number) limits.get("most")).intValue(), AwaySeal.MOST, "most limit");
        eq(((Number) limits.get("waiting")).intValue(), AwaySeal.WAITING, "waiting limit");
        eq(((Number) limits.get("plain")).intValue(), AwaySeal.PLAIN_LIMIT, "plain limit");

        Map<String, Object> link = (Map<String, Object>) doc.get("link");
        String kText = (String) link.get("k");
        byte[] key = AwaySeal.fromBase64Url(kText);
        String boxId = (String) link.get("box_id");
        String linkId = (String) link.get("link");
        eq((String) link.get("hash"), AwaySeal.hashOf(kText), "hash over raw bytes");

        List<Integer> padded = new ArrayList<>();
        for (int n : new int[]{0, 255, 256, 511, 512}) {
            padded.add(AwaySeal.pad("x".repeat(n)).length);
        }
        eq(List.of(256, 256, 512, 512, 768), padded, "256-byte padding steps");

        for (String dir : List.of("up", "down")) {
            List<Map<String, Object>> vectors = (List<Map<String, Object>>) doc.get(dir);
            for (Map<String, Object> v : vectors) {
                String name = dir + ": " + v.get("name");
                String json = (String) v.get("json");
                String sealed = (String) v.get("sealed");
                byte[] nonce = AwaySeal.fromBase64Url((String) v.get("nonce"));
                eq(sealed, AwaySeal.seal(key, boxId, linkId, dir, json, nonce), name + " seal");
                eq(json, AwaySeal.open(key, boxId, linkId, dir, sealed), name + " open");
                if ("up".equals(dir)) {
                    AwaySeal.UpMessage msg = AwaySeal.parseUp(json);
                    check(msg != null, name + " parses");
                    eq((String) v.get("id"), msg.id, name + " id");
                    if (!msg.isCancel()) check(AwaySeal.allowed(msg.method, msg.path, msg.body), name + " allowed");
                } else {
                    AwaySeal.DownAnswer ans = AwaySeal.parseDown(json);
                    check(ans != null, name + " parses");
                    eq((String) v.get("id"), ans.ref, name + " ref");
                }
            }
        }
        // Random nonce sealing round-trips and produces distinct ciphertexts.
        String sample = "{\"seq\":1,\"ref\":\"01010101010101010101010101010101\",\"state\":\"waiting\",\"reply\":null,\"reason\":null,\"tv\":\"Den\"}";
        String firstSeal = AwaySeal.seal(key, boxId, linkId, "down", sample);
        String secondSeal = AwaySeal.seal(key, boxId, linkId, "down", sample);
        check(!firstSeal.equals(secondSeal), "random nonce each seal");
        eq(sample, AwaySeal.open(key, boxId, linkId, "down", firstSeal), "random seal opens");

        // Refuse vectors (seal, form, id_mismatch, and expired/replayed preview).
        List<Map<String, Object>> refuses = (List<Map<String, Object>>) doc.get("refuse");
        for (Map<String, Object> v : refuses) {
            String name = "refuse: " + v.get("name");
            String dir = (String) v.get("dir");
            String id = (String) v.get("id");
            String sealed = (String) v.get("sealed");
            String expect = (String) v.get("expect");
            String why = (String) v.get("why");
            String opened = null;
            try {
                opened = AwaySeal.open(key, boxId, linkId, dir, sealed);
            } catch (IllegalArgumentException bad) {
                eq("bad", expect, name + " seal fail expected bad");
                eq("seal", why, name + " seal fail why");
                continue;
            }
            if ("down".equals(dir)) {
                AwaySeal.DownAnswer ans = AwaySeal.parseDown(opened);
                check(ans == null, name + " down form rejected");
                eq("form", why, name + " down why");
                continue;
            }
            AwaySeal.UpMessage msg = AwaySeal.parseUp(opened);
            if (msg == null) {
                eq("bad", expect, name + " form fail expected bad");
                eq("form", why, name + " form fail why");
                continue;
            }
            if (!msg.id.equals(id)) {
                eq("bad", expect, name + " id mismatch expected bad");
                eq("id_mismatch", why, name + " id mismatch why");
                continue;
            }
            // Vectors that pass seal + form + id_mismatch test window replay or expiry.
            if ("bad".equals(expect)) {
                eq("replayed", why, name + " only replay remains");
                List<Map<String, Object>> before = (List<Map<String, Object>>) v.get("before");
                long top = 0;
                boolean seen = false;
                for (Map<String, Object> b : before) {
                    long s = ((Number) b.get("seq")).longValue();
                    if (s > top) top = s;
                    if (s == msg.seq) seen = true;
                }
                check(seen || msg.seq <= top - AwaySeal.WINDOW, name + " rejected by window");
            } else {
                eq("expired", expect, name + " expired");
                long now = ((Number) v.get("now")).longValue();
                check(msg.exp <= now, name + " exp <= now");
            }
        }

        // Asks vectors
        for (Map<String, Object> v : (List<Map<String, Object>>) doc.get("asks")) {
            Map<String, Object> req = (Map<String, Object>) v.get("req");
            eq(v.get("allowed"), AwaySeal.allowed((String) req.get("method"), (String) req.get("path"),
                    (Map<String, Object>) req.get("body")), "asks: " + v.get("name"));
        }

        // Ends vectors
        for (Map<String, Object> v : (List<Map<String, Object>>) doc.get("ends")) {
            String reason = (String) v.get("reason");
            boolean shown = Boolean.TRUE.equals(v.get("shown"));
            AwaySeal.Ending got = AwaySeal.ending(reason, shown);
            eq(v.get("state"), got.state, "ends state: " + reason + " shown=" + shown);
            eq(v.get("says"), got.reason, "ends reason: " + reason + " shown=" + shown);
        }

        // States vectors
        for (Map<String, Object> v : (List<Map<String, Object>>) doc.get("states")) {
            String state = (String) v.get("state");
            eq(v.get("final"), AwaySeal.isFinal(state), "states final: " + state);
            eq(v.get("push"), AwaySeal.pushes(state), "states push: " + state);
        }

        // Passes vectors
        for (Map<String, Object> v : (List<Map<String, Object>>) doc.get("passes")) {
            Map<String, Object> storedMap = (Map<String, Object>) v.get("stored");
            Map<String, Object> nextMap = (Map<String, Object>) v.get("next");
            AwaySeal.Plan stored = storedMap == null ? null : new AwaySeal.Plan(
                    (String) storedMap.get("sub"), ((Number) storedMap.get("iat")).longValue(),
                    ((Number) storedMap.get("end")).longValue());
            AwaySeal.Plan next = new AwaySeal.Plan(
                    (String) nextMap.get("sub"), ((Number) nextMap.get("iat")).longValue(),
                    ((Number) nextMap.get("end")).longValue());
            long now = ((Number) v.get("now")).longValue();
            eq(v.get("takes"), AwaySeal.passCounts(stored, next, now), "passes: " + v.get("name"));
        }

        // stringifyDown keeps UTF-8 compact and caps tv & reason at 100 chars without splitting surrogates.
        String emojiName = "Küche 📺 " + "🍕".repeat(60);
        String longReason = "r".repeat(130);
        String downJson = AwaySeal.stringifyDown(9, "01010101010101010101010101010101", "refused", null, longReason, emojiName);
        AwaySeal.DownAnswer parsedDown = AwaySeal.parseDown(downJson);
        check(parsedDown != null, "stringifyDown round-trips");
        eq(100, parsedDown.reason.length(), "reason capped at 100");
        check(parsedDown.tv.length() <= 100 && !Character.isHighSurrogate(parsedDown.tv.charAt(parsedDown.tv.length() - 1)),
                "tv capped cleanly without lone surrogate");
        check(downJson.contains("Küche 📺"), "raw UTF-8 emitted");

        pass("away seal: every fixture vector (limits, hash, padding, up, down, refuse, asks, ends, states, passes) matches");
    }

    static String makeTestPass(String env, String sub, String plan, long paid, long iat, long exp) {
        String payload = Json.stringify(Json.fields("v", 1, "env", env, "sub", sub, "plan", plan,
                "paid", paid, "iat", iat, "exp", exp));
        byte[] fakeSig = new byte[64];
        Arrays.fill(fakeSig, (byte) 0x30);
        return "HRAP1." + AwaySeal.toBase64Url(payload.getBytes(StandardCharsets.UTF_8)) + "."
                + AwaySeal.toBase64Url(fakeSig);
    }

    static String makeTestTicket() {
        byte[] body = new byte[48];
        Arrays.fill(body, (byte) 0x5a);
        return "HRAH1." + AwaySeal.toBase64Url(body);
    }

    private static void awayPassAndTicket() {
        String sub = "0123456789abcdef0123456789abcdef";
        String good = makeTestPass("prod", sub, "monthly", 1776000000L, 1773000000L, 1776259200L);
        AwaySeal.PassClaims claims = AwaySeal.parsePass(good);
        check(claims != null, "valid pass parses");
        eq("prod", claims.env, "pass env");
        eq(sub, claims.sub, "pass sub");
        eq("monthly", claims.plan, "pass plan");
        eq(1776000000L, claims.paid, "pass paid");
        eq(1773000000L, claims.iat, "pass iat");
        eq(1776259200L, claims.exp, "pass exp");

        check(AwaySeal.parsePass("HRAP1." + AwaySeal.toBase64Url("{\"v\":2}".getBytes(StandardCharsets.UTF_8)) + ".AAAAAAAAAAAA") == null, "wrong version");
        check(AwaySeal.parsePass("OTHER.abc.def") == null, "wrong prefix");
        check(AwaySeal.parsePass(makeTestPass("staging", sub, "monthly", 100, 50, 200)) == null, "bad env");
        check(AwaySeal.parsePass(makeTestPass("prod", "UPPER000000000000000000000000000", "monthly", 100, 50, 200)) == null, "uppercase sub");
        check(AwaySeal.parsePass(makeTestPass("prod", sub, "weekly", 100, 50, 200)) == null, "bad plan");
        // C1: exp is compared only with iat (exp > iat); yearly passes have exp long before paid.
        AwaySeal.PassClaims yearly = AwaySeal.parsePass(makeTestPass("prod", sub, "yearly", 1773000000L + 365L * 86400L,
                1773000000L, 1773000000L + 35L * 86400L));
        check(yearly != null && yearly.exp < yearly.paid && yearly.exp > yearly.iat, "C1: yearly pass with exp < paid accepted");
        check(AwaySeal.parsePass(makeTestPass("prod", sub, "monthly", 200, 100, 100)) == null, "C1: exp == iat refused");
        check(AwaySeal.parsePass(makeTestPass("prod", sub, "monthly", 200, 100, 99)) == null, "C1: exp < iat refused");
        check(AwaySeal.parsePass(good + "=") == null, "padded base64 rejected");

        check(AwaySeal.validTicket(makeTestTicket()), "valid ticket");
        check(!AwaySeal.validTicket("HRAH1.short"), "too-short ticket");
        check(!AwaySeal.validTicket("HRAP1." + AwaySeal.toBase64Url(new byte[32])), "wrong ticket prefix");
        check(!AwaySeal.validTicket("HRAH1." + AwaySeal.toBase64Url(new byte[32]) + "="), "padded ticket");
        pass("away pass and ticket: structure and claims validated strictly");
    }

    // ---- AwaySocket tests

    private static byte[] frame(int first, int second, byte[]... parts) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(first);
        all.write(second);
        for (byte[] part : parts) all.write(part);
        return all.toByteArray();
    }

    private static byte[] join(byte[]... parts) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (byte[] part : parts) all.write(part);
        return all.toByteArray();
    }

    private static List<Map.Entry<Integer, byte[]>> written(byte[] bytes) throws IOException {
        List<Map.Entry<Integer, byte[]>> frames = new ArrayList<>();
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        while (in.available() > 0) {
            int first = in.readUnsignedByte(), second = in.readUnsignedByte();
            check((first & 0xf0) == 0x80 && (second & 0x80) != 0, "a whole masked frame");
            long size = second & 0x7f;
            if (size == 126) { size = in.readUnsignedShort(); check(size > 125, "shortest form"); }
            else if (size == 127) { size = in.readLong(); check(size > 65535, "shortest form"); }
            byte[] mask = new byte[4], body = new byte[(int) size];
            in.readFully(mask);
            in.readFully(body);
            for (int i = 0; i < body.length; i++) body[i] ^= mask[i % 4];
            frames.add(Map.entry(first & 15, body));
        }
        return frames;
    }

    private static AwaySocket lineOf(ByteArrayOutputStream sent, AtomicInteger closed, byte[]... frames) throws IOException {
        return new AwaySocket(new ByteArrayInputStream(join(frames)), sent, closed::incrementAndGet);
    }

    private static void breaks(int code, String what, byte[]... frames) throws IOException {
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        AtomicInteger closed = new AtomicInteger();
        try {
            String got = lineOf(sent, closed, frames).read();
            throw new AssertionError(what + " was taken as " + got);
        } catch (EOFException cut) {
            throw new AssertionError(what + " was read past", cut);
        } catch (IOException refused) {
            List<Map.Entry<Integer, byte[]>> out = written(sent.toByteArray());
            eq(8, out.get(out.size() - 1).getKey(), what + ": close frame");
            eq(code, new BigInteger(1, out.get(out.size() - 1).getValue()).intValue(), what + ": close code");
            eq(1, closed.get(), what + ": socket closed");
        }
    }

    private static void awaySocket() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        byte[] hi = "hé".getBytes(StandardCharsets.UTF_8);
        byte[] mid = "m".repeat(126).getBytes(StandardCharsets.UTF_8);
        byte[] big = "b".repeat(65536).getBytes(StandardCharsets.UTF_8);
        AwaySocket line = lineOf(sent, closed,
                frame(0x81, 3, hi),
                frame(0x81, 125, "s".repeat(125).getBytes(StandardCharsets.UTF_8)),
                frame(0x81, 126, new byte[]{0, 126}, mid),
                frame(0x81, 127, new byte[]{0, 0, 0, 0, 0, 1, 0, 0}, big),
                frame(0x81, 0));
        eq("hé", line.read(), "short text");
        eq(125, line.read().length(), "longest short form");
        eq("m".repeat(126), line.read(), "two-byte length");
        eq("b".repeat(65536), line.read(), "eight-byte length");
        eq("", line.read(), "empty text");
        eq(0, sent.size(), "reading alone sends nothing");
        for (String text : List.of("", "hé", "s".repeat(125), "m".repeat(126), "w".repeat(65535), "b".repeat(65536))) {
            line.send(text);
        }
        List<Map.Entry<Integer, byte[]>> out = written(sent.toByteArray());
        eq(6, out.size(), "one frame each");
        int at = 0;
        for (String text : List.of("", "hé", "s".repeat(125), "m".repeat(126), "w".repeat(65535), "b".repeat(65536))) {
            eq(1, out.get(at).getKey(), "text frame");
            eq(text, new String(out.get(at++).getValue(), StandardCharsets.UTF_8), "masked and back");
        }
        ByteArrayOutputStream twice = new ByteArrayOutputStream();
        AwaySocket masks = lineOf(twice, closed);
        masks.send("same");
        masks.send("same");
        check(!Arrays.equals(Arrays.copyOfRange(twice.toByteArray(), 2, 6),
                Arrays.copyOfRange(twice.toByteArray(), 12, 16)), "a new mask each time");
        illegal(() -> {
            try { masks.send("b".repeat(65537)); } catch (IOException e) { throw new AssertionError(e); }
        }, "too long to send");

        sent.reset();
        byte[] beat = {1, 2, 3, (byte) 200};
        line = lineOf(sent, closed, frame(0x01, 1, new byte[]{hi[0]}), frame(0x89, 4, beat),
                frame(0x00, 1, new byte[]{hi[1]}), frame(0x8a, 0), frame(0x80, 1, new byte[]{hi[2]}),
                frame(0x81, 1, "x".getBytes(StandardCharsets.UTF_8)));
        eq("hé", line.read(), "text in three parts with ping/pong in between");
        eq("x", line.read(), "next text starts afresh");
        out = written(sent.toByteArray());
        eq(1, out.size(), "one pong");
        eq(10, out.get(0).getKey(), "pong opcode");
        check(Arrays.equals(beat, out.get(0).getValue()), "pong payload echoed");

        for (Object[] end : new Object[][]{{new byte[0], 1005, 0}, {new byte[]{0x0f, (byte) 0xa1, 'b', 'y', 'e'}, 4001, 2}}) {
            sent.reset();
            closed.set(0);
            byte[] body = (byte[]) end[0];
            line = lineOf(sent, closed, frame(0x88, body.length, body), frame(0x81, 0));
            eq(0, line.closeCode(), "open");
            eq(null, line.read(), "closed by server");
            eq(end[1], line.closeCode(), "close code");
            out = written(sent.toByteArray());
            eq(8, out.get(0).getKey(), "close frame reply");
            check(Arrays.equals(Arrays.copyOf(body, (int) end[2]), out.get(0).getValue()), "same code echoed");
            eq(1, closed.get(), "socket closed");
        }
        sent.reset();
        closed.set(0);
        lineOf(sent, closed).close();
        out = written(sent.toByteArray());
        check(out.size() == 1 && out.get(0).getKey() == 8 && Arrays.equals(new byte[]{3, (byte) 232}, out.get(0).getValue()),
                "close sends 1000");
        eq(1, closed.get(), "close closes socket");
        try { lineOf(sent, closed, new byte[]{(byte) 0x81}).read(); throw new AssertionError("half frame"); }
        catch (EOFException expected) { }

        breaks(1002, "masked server frame", frame(0x81, 0x81, new byte[5]));
        breaks(1002, "extension bit", frame(0xc1, 0));
        breaks(1002, "non-minimal 126 length", frame(0x81, 126, new byte[]{0, 125}, new byte[125]));
        breaks(1002, "non-minimal 127 length", frame(0x81, 127, new byte[]{0, 0, 0, 0, 0, 0, 0, 1}, new byte[1]));
        breaks(1009, "negative length", frame(0x81, 127, new byte[]{-1, 0, 0, 0, 0, 0, 0, 1}));
        breaks(1009, "length beyond int", frame(0x81, 127, new byte[]{0, 0, 0, 1, 0, 0, 0, 1}, new byte[1]));
        breaks(1009, "one byte too many", frame(0x81, 127, new byte[]{0, 0, 0, 0, 0, 1, 0, 1}));
        breaks(1009, "too many in parts", frame(0x01, 127, new byte[]{0, 0, 0, 0, 0, 1, 0, 0}, big), frame(0x80, 1, new byte[1]));
        breaks(1002, "fragmented ping", frame(0x09, 0));
        breaks(1002, "long ping", frame(0x89, 126, new byte[]{0, 126}, mid));
        breaks(1002, "one-byte close", frame(0x88, 1, new byte[1]));
        breaks(1002, "text inside text", frame(0x01, 1, new byte[]{'a'}), frame(0x81, 1, new byte[]{'b'}));
        breaks(1002, "orphan continuation", frame(0x80, 1, new byte[]{'a'}));
        breaks(1003, "binary frame", frame(0x82, 1, new byte[1]));
        breaks(1002, "unknown opcode", frame(0x83, 0));
        breaks(1007, "invalid utf-8", frame(0x81, 2, new byte[]{(byte) 0xc3, 'a'}));

        // Silence sends ping; second silence fails.
        List<Object> script = new ArrayList<>(List.of("", frame(0x8a, 0), "", frame(0x81, 1, new byte[]{'a'}), "", ""));
        InputStream quiet = new InputStream() {
            private byte[] now = new byte[0];
            private int next;
            @Override public int read(byte[] into, int from, int most) throws IOException {
                if (next == now.length) {
                    Object step = script.remove(0);
                    if (step instanceof String) throw new SocketTimeoutException();
                    now = (byte[]) step;
                    next = 0;
                }
                int n = Math.min(most, now.length - next);
                System.arraycopy(now, next, into, from, n);
                next += n;
                return n;
            }
            @Override public int read() { throw new AssertionError("read one by one"); }
        };
        sent.reset();
        line = new AwaySocket(quiet, sent, () -> { });
        eq("a", line.read(), "two silences with pong between");
        try { line.read(); throw new AssertionError("dead line kept"); }
        catch (SocketTimeoutException dead) { eq("no answer to a ping", dead.getMessage(), "why"); }
        eq(List.of(9, 9, 9), written(sent.toByteArray()).stream().map(Map.Entry::getKey).collect(Collectors.toList()), "pings sent");
        eq(0, script.size(), "all script steps consumed");

        eq("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", AwaySocket.accepts("dGhlIHNhbXBsZSBub25jZQ=="), "RFC 6455 accept example");
        char[] password = "herald-test".toCharArray();
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(new File(System.getProperty("herald.camera.fixture")).toPath())) {
            store.load(in, password);
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, password);
        SSLContext serving = SSLContext.getInstance("TLS"), trusting = SSLContext.getInstance("TLS");
        serving.init(keys.getKeyManagers(), null, null);
        KeyStore anchors = KeyStore.getInstance("PKCS12");
        anchors.load(null, null);
        anchors.setCertificateEntry("test", store.getCertificate("test"));
        TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init(anchors);
        trusting.init(null, managers.getTrustManagers(), null);
        SSLSocketFactory trusted = trusting.getSocketFactory();

        BlockingQueue<String> asked = new LinkedBlockingQueue<>();
        String good = "HTTP/1.1 101 Switching Protocols\r\nupgrade: WebSocket\r\nConnection: keep-alive, Upgrade\r\nSec-WebSocket-Accept: KEY\r\n\r\n";
        Map<String, String> answers = new LinkedHashMap<>();
        answers.put("/v1/socket", good);
        answers.put("/refused", "HTTP/1.1 503 Busy\r\nRetry-After: 45\r\nUpgrade: websocket\r\n\r\n");
        answers.put("/ratelimited", "HTTP/1.1 429 Slow\r\n\r\n");
        answers.put("/key", good.replace("KEY", AwaySocket.accepts("of another line")));
        answers.put("/upgrade", good.replace("WebSocket\r", "h2c\r"));
        answers.put("/connection", good.replace("keep-alive, Upgrade", "keep-alive"));
        answers.put("/extension", good.replace("\r\n\r\n", "\r\nSec-WebSocket-Extensions: permessage-deflate\r\n\r\n"));
        answers.put("/endless", good.replace("\r\n\r\n", "\r\nx: " + "y".repeat(20000) + "\r\n\r\n"));
        answers.put("/other", "SSH-2.0-OpenSSH\r\n\r\n");
        String auth = "Herald boxid.tag boxkey123";
        try (SSLServerSocket server = (SSLServerSocket) serving.getServerSocketFactory().createServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread serve = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket peer = server.accept()) {
                        peer.setSoTimeout(5000);
                        java.io.BufferedReader in = new java.io.BufferedReader(
                                new java.io.InputStreamReader(peer.getInputStream(), StandardCharsets.ISO_8859_1));
                        StringBuilder head = new StringBuilder();
                        for (String row; !(row = in.readLine()).isEmpty(); ) head.append(row).append('\n');
                        asked.add(head.toString());
                        String key = head.toString().replaceAll("(?s).*Sec-WebSocket-Key: (\\S+)\n.*", "$1");
                        peer.getOutputStream().write(join(answers.get(head.toString().split(" ")[1])
                                .replace("KEY", AwaySocket.accepts(key))
                                .getBytes(StandardCharsets.ISO_8859_1), frame(0x81, 2, new byte[]{'h', 'i'})));
                        peer.getOutputStream().flush();
                        in.read();
                    } catch (IOException | RuntimeException ignored) { }
                }
            });
            serve.setDaemon(true);
            serve.start();
            String base = "wss://127.0.0.1:" + server.getLocalPort();
            try (AwaySocket open = AwaySocket.open(base + "/v1/socket", auth, 60, trusted)) {
                eq("hi", open.read(), "text right behind 101");
            }
            String request = asked.poll(5, TimeUnit.SECONDS);
            check(request.startsWith("GET /v1/socket HTTP/1.1\nHost: 127.0.0.1:" + server.getLocalPort() + "\n"), "request line");
            for (String row : List.of("Upgrade: websocket", "Connection: Upgrade", "Sec-WebSocket-Version: 13",
                    "Authorization: " + auth)) {
                check(request.contains("\n" + row + "\n"), row);
            }
            eq(16, Base64.getDecoder().decode(request.replaceAll("(?s).*Sec-WebSocket-Key: (\\S+)\n.*", "$1")).length, "key length");
            for (String path : answers.keySet()) {
                if (path.equals("/v1/socket")) continue;
                try {
                    AwaySocket.open(base + path, auth, 60, trusted).close();
                    throw new AssertionError(path + " was accepted");
                } catch (AwaySocket.Refused refused) {
                    if (path.equals("/refused")) {
                        eq(503, refused.status, "503 status");
                        eq(45, refused.retryAfter, "Retry-After parsed");
                    } else if (path.equals("/ratelimited")) {
                        eq(429, refused.status, "429 status");
                        eq(-1, refused.retryAfter, "absent Retry-After is -1");
                    } else {
                        throw new AssertionError("unexpected refusal for " + path);
                    }
                } catch (IOException wrong) {
                    check(!path.equals("/refused") && !path.equals("/ratelimited"), "expected Refused for " + path);
                }
            }
            asked.clear();
            for (Object[] bad : new Object[][]{{base, SSLSocketFactory.getDefault()}, {base.replace("127.0.0.1", "localhost"), trusted}}) {
                try {
                    AwaySocket.open(bad[0] + "/v1/socket", auth, 60, (SSLSocketFactory) bad[1]).close();
                    throw new AssertionError("untrusted cert accepted");
                } catch (SSLException expected) { }
            }
            eq(0, asked.size(), "no request left before TLS cert check");
        }

        // openPlain works on 127.0.0.1 and rejects public hosts and hostnames.
        try (ServerSocket plain = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread servePlain = new Thread(() -> {
                try (Socket peer = plain.accept()) {
                    peer.setSoTimeout(5000);
                    java.io.BufferedReader in = new java.io.BufferedReader(
                            new java.io.InputStreamReader(peer.getInputStream(), StandardCharsets.ISO_8859_1));
                    StringBuilder head = new StringBuilder();
                    for (String row; !(row = in.readLine()).isEmpty(); ) head.append(row).append('\n');
                    String key = head.toString().replaceAll("(?s).*Sec-WebSocket-Key: (\\S+)\n.*", "$1");
                    peer.getOutputStream().write(join(good.replace("KEY", AwaySocket.accepts(key))
                            .getBytes(StandardCharsets.ISO_8859_1), frame(0x81, 2, new byte[]{'o', 'k'})));
                    peer.getOutputStream().flush();
                    in.read();
                } catch (IOException ignored) { }
            });
            servePlain.setDaemon(true);
            servePlain.start();
            try (AwaySocket open = AwaySocket.openPlain("ws://127.0.0.1:" + plain.getLocalPort() + "/v1/socket", auth, 60)) {
                eq("ok", open.read(), "openPlain works on loopback IP");
            }
        }
        for (String[] bad : new String[][]{
                {"ws://127.0.0.1/", auth}, {"https://127.0.0.1/", auth}, {"wss:///x", auth},
                {"wss://127.0.0.1/", ""}, {"wss://127.0.0.1/", " leading"}, {"wss://127.0.0.1/", "a\r\nb"}}) {
            illegal(() -> {
                try { AwaySocket.open(bad[0], bad[1], 60, trusted); } catch (IOException e) { throw new AssertionError(e); }
            }, "open rejects " + bad[0] + " / " + bad[1]);
        }
        for (String badUrl : List.of("wss://127.0.0.1/", "ws://example.com/", "ws://localhost/", "ws://8.8.8.8/")) {
            illegal(() -> {
                try { AwaySocket.openPlain(badUrl, auth, 60); } catch (IOException e) { throw new AssertionError(e); }
            }, "openPlain rejects " + badUrl);
        }
        pass("away socket: frames, pings, TLS handshake, Retry-After, and local-only openPlain verified");
    }

    // ---- CardSpec and CardBoard rules for away cards

    private static void awayBoardRules() throws Exception {
        // 1. Alarm category: fromAway turns sticky duration 0 into 120s and disables wake; local alarm stays sticky.
        Fake f = new Fake();
        f.now = 1_700_000_000_000L; // epoch ms (1_700_000_000s)
        f.settings.put(at("display", Json.fields("max_visible", 2)));

        CardSpec localAlarm = new CardSpec(Json.fields("id", "local-alarm", "category", "alarm", "message", "Smoke", "wake", true), f.settings);
        check(localAlarm.sticky(), "local alarm stays sticky");
        check(localAlarm.wake, "local alarm keeps wake");
        eq(0L, localAlarm.showBefore, "local card has showBefore 0");

        long exp = f.now / 1000L + 3600;
        CardSpec awayAlarm = new CardSpec(Json.fields("id", "away-alarm", "category", "alarm", "message", "Smoke", "wake", true), f.settings, true)
                .fromAway(exp);
        check(!awayAlarm.sticky(), "away alarm is not sticky");
        eq(120, awayAlarm.style.fields.get("duration"), "away alarm gets 120s duration");
        check(!awayAlarm.wake, "away card never sets wake");
        eq(exp, awayAlarm.showBefore, "away card carries showBefore");

        List<String> events = new ArrayList<>();
        java.util.Set<String> activeIds = new java.util.HashSet<>(List.of("away-alarm", "away-exp", "away-edge", "away-b", "away-hold"));
        f.cards.setAway(new CardBoard.Away() {
            @Override public boolean active(String cardId) { return activeIds.contains(cardId); }
            @Override public void shown(String cardId) { events.add("shown:" + cardId); }
            @Override public void ended(String cardId, String reason, String button) {
                events.add("ended:" + cardId + ":" + reason + (button == null ? "" : ":" + button));
            }
        });

        // Away alarm ends after 120s once attached, and screen off produces screen_off (not waiting).
        f.cards.post(awayAlarm);
        check(f.cards.mayPresent(awayAlarm), "away alarm may present before exp");
        f.cards.attached(awayAlarm, f.now);
        eq(List.of("shown:away-alarm"), events, "away alarm shown recorded once");
        f.cards.attached(awayAlarm, f.now);
        eq(List.of("shown:away-alarm"), events, "second attach does not duplicate shown");
        f.now += 119_000L;
        f.cards.tick();
        check(f.cards.hasActiveCard("away-alarm"), "still active at 119s");
        f.now += 1_000L;
        f.cards.tick();
        check(!f.cards.hasActiveCard("away-alarm"), "ended at 120s");
        eq("ended:away-alarm:expired", events.get(events.size() - 1), "away alarm timed out after 120s");

        // Away alarm up when screen goes dark -> timed_out with screen_off, does NOT return on screen-on.
        events.clear();
        CardSpec awayAlarm2 = new CardSpec(Json.fields("id", "away-alarm", "category", "alarm", "message", "Smoke 2"), f.settings, true)
                .fromAway(f.now / 1000L + 3600);
        f.cards.post(awayAlarm2);
        f.cards.attached(awayAlarm2, f.now);
        f.screen = false;
        f.cards.screen(false);
        check(!f.cards.hasActiveCard("away-alarm"), "away alarm dropped on screen off");
        eq("ended:away-alarm:screen_off", events.get(events.size() - 1), "away alarm reports screen_off");
        f.screen = true;
        f.cards.screen(true);
        check(f.cards.showing().stream().noneMatch(e -> "away-alarm".equals(e.spec.id)), "away alarm does not return");

        // Local alarm up when screen goes dark -> waits and returns on screen-on (unchanged behavior).
        f.cards.post(localAlarm);
        f.cards.attached(localAlarm, f.now);
        f.screen = false;
        f.cards.screen(false);
        check(f.cards.hasActiveCard("local-alarm"), "local alarm waits across screen off");
        f.screen = true;
        f.cards.screen(true);
        check(f.cards.showing().stream().anyMatch(e -> "local-alarm".equals(e.spec.id)), "local alarm returns on screen on");
        f.cards.delete("local-alarm");

        // 2. mayPresent catches expiry that occurred after last tick and before draw.
        events.clear();
        long soon = f.now / 1000L + 10;
        CardSpec expiring = new CardSpec(Json.fields("id", "away-exp", "message", "Late"), f.settings, true).fromAway(soon);
        f.cards.post(expiring);
        f.now = soon * 1000L; // no tick() in between!
        check(!f.cards.mayPresent(expiring), "mayPresent rejects card at exp");
        eq(List.of("ended:away-exp:message_expired"), events, "message_expired reported, never shown");

        // 3. Inactive inbox entry (cancelled / link gone) rejected by mayPresent.
        events.clear();
        CardSpec gone = new CardSpec(Json.fields("id", "away-gone", "message", "Gone"), f.settings, true)
                .fromAway(f.now / 1000L + 60);
        f.cards.post(gone);
        check(!f.cards.mayPresent(gone), "mayPresent rejects card absent from inbox");
        eq(List.of("ended:away-gone:owner_removed"), events, "owner_removed reported, never shown");

        // 4. Expiry or hold ending BETWEEN mayPresent (yes) and attached -> still shown once, never re-expired.
        events.clear();
        long edgeExp = f.now / 1000L + 5;
        CardSpec edge = new CardSpec(Json.fields("id", "away-edge", "message", "Just in time"), f.settings, true).fromAway(edgeExp);
        f.cards.post(edge);
        check(f.cards.mayPresent(edge), "mayPresent yes before exp");
        f.now = (edgeExp + 10) * 1000L; // passes exp between mayPresent and attached
        f.cards.attached(edge, f.now);
        eq(List.of("shown:away-edge"), events, "attached after mayPresent still marks shown");
        check(f.cards.mayPresent(edge), "already attached stays presentable past exp");
        f.cards.tick();
        check(f.cards.hasActiveCard("away-edge"), "attached away card does not expire on showBefore");
        f.cards.delete("away-edge");

        // 5. Cinema hold expiring between mayPresent and attached: away card still attaches; local card is skipped.
        events.clear();
        f.settings.put(at("display", Json.fields("max_visible", 2)));
        ViewingPolicy vp = new ViewingPolicy(null, Entitlements.memory(true), f.settings::hasCategory,
                () -> f.now, () -> 12 * 60, f.events);
        vp.put(Json.fields("selection", "cinema", "revision", vp.state("").get("revision")));
        f.cards.installViewing(vp, f.auth);
        vp.nativeState("org.example.player", "playing");
        CardSpec localHeld = new CardSpec(Json.fields("id", "local-hold", "category", "reminder", "message", "L", "delivery", "next_available", "wait_s", 10), f.settings);
        CardSpec awayHeld = new CardSpec(Json.fields("id", "away-hold", "category", "general", "message", "A", "delivery", "next_available", "wait_s", 10), f.settings, true)
                .fromAway(f.now / 1000L + 3600);
        f.cards.post(localHeld);
        f.cards.post(awayHeld);
        vp.nativeState("org.example.player", "paused");
        f.cards.tick();
        check(f.cards.mayPresent(awayHeld), "away held card ready when paused");
        // Advance clock past wait (10s) between mayPresent and attached:
        f.now += 15_000L;
        f.cards.attached(awayHeld, f.now);
        eq(List.of("shown:away-hold"), events, "away card attaches even if hold expired after mayPresent");
        f.cards.attached(localHeld, f.now);
        check(!f.cards.hasActiveCard("local-hold"), "local card still checks expiredHold in attached");
        f.cards.delete("away-hold");
        vp.put(Json.fields("selection", "normal", "revision", vp.state("").get("revision")));
        f.cards.tick();

        // 6. Multi-card pass: 2 slots, card A (window fails), away card B (system/replace), queued card C (system/replace, waits for pause).
        events.clear();
        f.settings.put(at("display", Json.fields("max_visible", 2)));
        CardSpec a = new CardSpec(Json.fields("id", "card-a", "category", "general", "message", "A"), f.settings);
        CardSpec b = new CardSpec(Json.fields("id", "away-b", "category", "system", "message", "B"), f.settings, true)
                .fromAway(f.now / 1000L + 3600);
        vp.put(Json.fields("selection", "cinema", "revision", vp.state("").get("revision")));
        vp.nativeState("org.example.player", "playing");
        CardSpec c = new CardSpec(Json.fields("id", "card-c", "category", "system", "message", "C", "delivery", "on_pause", "wait_s", 60), f.settings);
        f.cards.post(c); // queued waiting for pause
        vp.put(Json.fields("selection", "normal", "revision", vp.state("").get("revision")));
        f.cards.post(a);
        f.cards.post(b);
        List<CardBoard.Entry> vis = f.cards.showing();
        eq(2, vis.size(), "A and B fill both slots");
        CardBoard.Entry entryA = vis.stream().filter(x -> x.spec == a).findFirst().orElseThrow();
        CardBoard.Entry entryB = vis.stream().filter(x -> x.spec == b).findFirst().orElseThrow();
        vp.nativeState("org.example.player", "paused"); // C is now ready to promote when a slot opens!
        check(f.cards.comesUp(entryA, a), "A comes up initially");
        check(f.cards.comesUp(entryB, b), "B comes up initially");
        f.cards.failed(a); // frees a slot -> promotes C -> C replaces B (same category, stacking=replace)!
        check(!f.cards.comesUp(entryB, b), "comesUp says no for B after failed(A) promoted C");
        eq(List.of("ended:away-b:replaced"), events, "B ended with replaced and was never shown");
        f.cards.delete("card-c");

        // 7. dropAway(id, false) drops unattached card, keeps attached card; dropAway(id, true) drops attached too.
        events.clear();
        activeIds.add("away-drop");
        CardSpec d1 = new CardSpec(Json.fields("id", "away-drop", "message", "Drop1"), f.settings, true)
                .fromAway(f.now / 1000L + 3600);
        f.cards.post(d1);
        f.cards.dropAway("away-drop", false);
        check(!f.cards.hasActiveCard("away-drop"), "unattached away card dropped");
        CardSpec d2 = new CardSpec(Json.fields("id", "away-drop", "message", "Drop2"), f.settings, true)
                .fromAway(f.now / 1000L + 3600);
        f.cards.post(d2);
        f.cards.attached(d2, f.now);
        f.cards.dropAway("away-drop", false);
        check(f.cards.hasActiveCard("away-drop"), "attached away card kept by dropAway(false)");
        f.cards.dropAway("away-drop", true);
        check(!f.cards.hasActiveCard("away-drop"), "attached away card dropped by dropAway(true)");

        pass("away board: fromAway, mayPresent, comesUp, attached, cinema hold, alarm, and screen_off rules verified");
    }

    // ---- In-memory Store helper for AwayInbox tests

    static final class MemStore implements AwayInbox.Store {
        String data;
        boolean failSave;
        int saves;

        @Override public String load() { return data; }
        @Override public void save(String json) throws IOException {
            if (failSave) throw new IOException("disk full");
            data = json;
            saves++;
        }
    }

    // ---- Every `window` sequence in away_envelope_r1.json against AwayInbox

    @SuppressWarnings("unchecked")
    private static void awayInboxFixtureWindows() throws Exception {
        Map<String, Object> doc = loadFixture();
        Map<String, Object> linkDoc = (Map<String, Object>) doc.get("link");
        String keyB64 = (String) linkDoc.get("k");
        String boxId = (String) linkDoc.get("box_id");
        String linkId = (String) linkDoc.get("link");
        String secretHash = (String) linkDoc.get("hash");

        List<Map<String, Object>> windows = (List<Map<String, Object>>) doc.get("window");
        int count = 0;
        for (Map<String, Object> seqDoc : windows) {
            String seqName = (String) seqDoc.get("name");
            long[] now = {((Number) seqDoc.get("now")).longValue()};
            long defaultExp = ((Number) seqDoc.get("exp")).longValue();
            Fake f = new Fake();
            MemStore store = new MemStore();
            AwayInbox[] holder = {new AwayInbox(f.cards, null, store, () -> now[0], () -> false, () -> "Living room", false)};
            holder[0].addTestLink(linkId, "owner1", keyB64, secretHash, boxId);

            List<Map<String, Object>> steps = (List<Map<String, Object>>) seqDoc.get("steps");
            for (int i = 0; i < steps.size(); i++) {
                Map<String, Object> s = steps.get(i);
                String op = (String) s.get("op");
                String label = seqName + " step " + (i + 1) + " " + op;
                long stepExp = s.containsKey("exp") ? ((Number) s.get("exp")).longValue() : defaultExp;
                if ("clock".equals(op)) {
                    now[0] = ((Number) s.get("now")).longValue();
                    if (!Boolean.TRUE.equals(s.get("silent"))) holder[0].testTime();
                } else if ("restart".equals(op)) {
                    store.data = holder[0].saveJsonForTest();
                    holder[0] = new AwayInbox(f.cards, null, store, () -> now[0], () -> false, () -> "Living room", false);
                    holder[0].start();
                } else if ("up".equals(op)) {
                    boolean[] tried = {false};
                    boolean hasPut = s.containsKey("put");
                    Object putVal = hasPut ? s.get("put") : Boolean.TRUE;
                    boolean got = holder[0].testPuts(linkId, (String) s.get("id"), () -> {
                        tried[0] = true;
                        return putVal;
                    });
                    boolean want = Boolean.TRUE.equals(s.get("expect"));
                    eq(want, got, label);
                    eq(want || hasPut, tried[0], label + " tried");
                } else if ("ends".equals(op)) {
                    holder[0].testEnds(linkId, (String) s.get("id"), (String) s.get("reason"), (String) s.get("button"));
                } else if ("plan_ends".equals(op)) {
                    holder[0].testPlanEnds();
                } else if ("got".equals(op)) {
                    Number onlySeq = (Number) s.get("seq");
                    for (AwayInbox.OutAnswer ans : holder[0].pendingAnswers(linkId)) {
                        if (onlySeq == null || ans.seq == onlySeq.longValue()) holder[0].onGot(linkId, ans.seq);
                    }
                } else if ("answers".equals(op)) {
                    List<List<Object>> actual = new ArrayList<>();
                    for (AwayInbox.OutAnswer ans : holder[0].pendingAnswers(linkId)) {
                        actual.add(List.of(ans.ref, (double) ans.seq, ans.state));
                    }
                    eq(s.get("expect"), actual, label);
                } else if ("state".equals(op)) {
                    AwayInbox.Entry e = holder[0].entrySnapshot(linkId, (String) s.get("id"));
                    if (s.get("state") == null) {
                        check(e == null, label + " expected forgotten");
                    } else {
                        check(e != null, label + " expected present");
                        eq(s.get("state"), e.state, label + " state");
                        eq(s.get("reply"), e.reply, label + " reply");
                        eq(s.get("reason"), e.reason, label + " reason");
                    }
                } else if ("messages".equals(op)) {
                    long from = ((Number) s.get("from")).longValue();
                    long to = ((Number) s.get("to")).longValue();
                    long stepBy = from <= to ? 1 : -1;
                    for (long seq = from; seq != to + stepBy; seq += stepBy) {
                        String id = "m" + seq;
                        runWindowTakes(holder[0], linkId, "message", id, seq, stepExp, null,
                                (String) s.get("refused"), (String) s.get("expect"), (String) s.get("why"),
                                (String) s.get("reply"), (String) s.get("reason"),
                                s.containsKey("also") ? ((Number) s.get("also")).intValue() : 0, label + " seq=" + seq);
                        if (Boolean.TRUE.equals(s.get("up"))) holder[0].testPuts(linkId, id, () -> Boolean.TRUE);
                        if (s.get("ends") instanceof String) holder[0].testEnds(linkId, id, (String) s.get("ends"), null);
                    }
                } else {
                    Map<String, Object> target = (Map<String, Object>) s.get("target");
                    runWindowTakes(holder[0], linkId, op, (String) s.get("id"),
                            s.containsKey("seq") ? ((Number) s.get("seq")).longValue() : 0,
                            stepExp, target, (String) s.get("refused"), (String) s.get("expect"),
                            (String) s.get("why"), (String) s.get("reply"), (String) s.get("reason"),
                            s.containsKey("also") ? ((Number) s.get("also")).intValue() : 0, label);
                }
            }
            count++;
        }
        check(count >= 25, "all fixture window sequences executed (" + count + ")");
        pass("away inbox: all " + count + " fixture window sequences match reference");
    }

    private static void runWindowTakes(AwayInbox inbox, String linkId, String op, String id, long seq, long exp,
                                       Map<String, Object> target, String refused, String expect, String why,
                                       String reply, String reason, int also, String label) {
        long before = inbox.linkSeq(linkId);
        String about = target != null ? (String) target.get("id") : id;
        AwayInbox.Ack ack = "cancel".equals(op)
                ? inbox.testCancel(linkId, id, exp, (String) target.get("id"), ((Number) target.get("seq")).longValue())
                : inbox.testMessage(linkId, id, seq, exp, refused, null);
        eq(id, ack.id, label + " ack id");
        eq("bad".equals(expect), ack.bad, label + " ack bad");
        eq(why, ack.why, label + " ack why");
        if ("bad".equals(expect) || "known".equals(expect)) {
            eq(before, inbox.linkSeq(linkId), label + " no new answer");
            return;
        }
        AwayInbox.Entry e = inbox.entrySnapshot(linkId, about);
        check(e != null, label + " entry stored");
        eq(expect, e.state, label + " state");
        eq(reply, e.reply, label + " reply");
        eq(reason, e.reason, label + " reason");
        List<AwayInbox.OutAnswer> answers = inbox.pendingAnswers(linkId);
        AwayInbox.OutAnswer last = answers.get(answers.size() - 1);
        eq(before + also + 1, last.seq, label + " answer seq");
        eq(about, last.ref, label + " answer ref");
        eq(expect, last.state, label + " answer state");
        eq(AwaySeal.pushes(expect), last.push, label + " answer push");
    }

    // ---- AwayInbox lifecycle, persistence-before-send, concurrency, and board integration tests

    @SuppressWarnings("unchecked")
    private static void awayInboxLifecycle() throws Exception {
        String boxId = "QEFCQ0RFRkdISUpLTE1OTw";
        String link1 = "YGFiY2RlZmc", link2 = "YGFiY2RlZmg", link3 = "YGFiY2RlZmk";
        byte[] key1 = new byte[32];
        for (int i = 0; i < 32; i++) key1[i] = (byte) i;
        String key1B64 = AwaySeal.toBase64Url(key1);
        String key2B64 = AwaySeal.randomBase64Url(32);
        byte[] key2 = AwaySeal.fromBase64Url(key2B64);
        String key3B64 = AwaySeal.randomBase64Url(32);
        byte[] key3 = AwaySeal.fromBase64Url(key3B64);

        // 1. Save failure blocks ALL sends (including ack for known id); once save succeeds, ack + out go out,
        // and reconnect sends the exact same sealed bytes without re-sealing.
        {
            Fake f = new Fake();
            f.now = 1_798_500_000_000L;
            MemStore store = new MemStore();
            List<Map<String, Object>> sent = new ArrayList<>();
            AwayInbox inbox = new AwayInbox(f.cards, null, store, () -> f.now / 1000L, () -> f.screen, () -> "Living room", false);
            inbox.setSender(frame -> { sent.add(Json.parse(frame)); return true; });
            inbox.addTestLink(link1, "owner1", key1B64, AwaySeal.hashOf(key1B64), boxId);
            inbox.drain();
            inbox.onConnected();
            sent.clear();

            String msgId = "01010101010101010101010101010101";
            String msgJson = Json.stringify(Json.fields("id", msgId, "seq", 1, "exp", 1798514400L,
                    "req", Json.fields("method", "POST", "path", "/v1/companion/cards",
                            "body", Json.fields("message", "Hello"))));
            String sealed = AwaySeal.seal(key1, boxId, link1, "up", msgJson);

            store.failSave = true;
            f.screen = false;
            inbox.onMsg(link1, msgId, sealed);
            inbox.drain();
            eq(0, sent.size(), "save failure sends nothing");
            // Same message arrives again while first save still has not succeeded -> STILL no ack!
            inbox.onMsg(link1, msgId, sealed);
            inbox.drain();
            eq(0, sent.size(), "known id gets no ack while first save has not succeeded");

            store.failSave = false;
            inbox.drain();
            check(sent.stream().anyMatch(m -> "ack".equals(m.get("t")) && msgId.equals(m.get("id")) && !Boolean.TRUE.equals(m.get("bad"))),
                    "ack sent after save succeeds");
            Map<String, Object> firstOut = sent.stream().filter(m -> "out".equals(m.get("t"))).findFirst().orElseThrow();
            String firstSealed = (String) firstOut.get("sealed");
            AwaySeal.DownAnswer ans = AwaySeal.parseDown(AwaySeal.open(key1, boxId, link1, "down", firstSealed));
            eq("waiting", ans.state, "first answer is waiting");
            eq("Living room", ans.tv, "tv name included");

            // Reconnect resends the EXACT SAME sealed bytes (no re-seal).
            sent.clear();
            inbox.onDisconnected();
            inbox.onConnected();
            inbox.drain();
            Map<String, Object> retryOut = sent.stream().filter(m -> "out".equals(m.get("t"))).findFirst().orElseThrow();
            eq(firstSealed, retryOut.get("sealed"), "reconnect sends identical stored sealed bytes");

            // Bad seal produces ack with bad:true and NO out frame.
            sent.clear();
            inbox.onGot(link1, 1);
            inbox.drain();
            sent.clear();
            inbox.onMsg(link1, "02020202020202020202020202020201", "not-valid-base64-seal");
            inbox.drain();
            eq(1, sent.size(), "only one frame for bad seal");
            eq("ack", sent.get(0).get("t"), "ack frame");
            eq(true, sent.get(0).get("bad"), "bad:true");

            // Disallowed fields (camera, image_key, other path) -> refused with not_allowed_from_away.
            sent.clear();
            String camId = "03030303030303030303030303030301";
            String camJson = Json.stringify(Json.fields("id", camId, "seq", 2, "exp", 1798514400L,
                    "req", Json.fields("method", "POST", "path", "/v1/companion/cards",
                            "body", Json.fields("camera", "front_door"))));
            inbox.onMsg(link1, camId, AwaySeal.seal(key1, boxId, link1, "up", camJson));
            inbox.drain();
            Map<String, Object> camOut = sent.stream().filter(m -> "out".equals(m.get("t")) && camId.equals(m.get("ref"))).findFirst().orElseThrow();
            AwaySeal.DownAnswer camAns = AwaySeal.parseDown(AwaySeal.open(key1, boxId, link1, "down", (String) camOut.get("sealed")));
            eq("refused", camAns.state, "camera refused from away");
            eq("not_allowed_from_away", camAns.reason, "reason is not_allowed_from_away");
        }

        // 2. Multi-phone waiting limit of 20 across all phones, and 20 expired waiting cards do NOT refuse the 21st.
        {
            Fake f = new Fake();
            f.now = 1_798_500_000_000L;
            f.screen = false;
            MemStore store = new MemStore();
            List<Map<String, Object>> sent = new ArrayList<>();
            AwayInbox inbox = new AwayInbox(f.cards, null, store, () -> f.now / 1000L, () -> f.screen, () -> "Den", false);
            inbox.setSender(frame -> { sent.add(Json.parse(frame)); return true; });
            inbox.addTestLink(link1, "p1", key1B64, AwaySeal.hashOf(key1B64), boxId);
            inbox.addTestLink(link2, "p2", key2B64, AwaySeal.hashOf(key2B64), boxId);
            inbox.addTestLink(link3, "p3", key3B64, AwaySeal.hashOf(key3B64), boxId);
            inbox.drain();
            inbox.onConnected();

            for (int i = 1; i <= 10; i++) {
                String id1 = String.format("%032x", i);
                String id2 = String.format("%032x", 100 + i);
                inbox.testMessage(link1, id1, i, 1798500100L, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "a")));
                inbox.testMessage(link2, id2, i, 1798500100L, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "b")));
            }
            // 21st card on phone 3 is refused with too_many_waiting.
            String id21 = String.format("%032x", 201);
            inbox.testMessage(link3, id21, 1, 1798500200L, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "c")));
            eq("refused", inbox.entrySnapshot(link3, id21).state, "21st waiting card refused");
            eq("too_many_waiting", inbox.entrySnapshot(link3, id21).reason, "reason too_many_waiting");

            // Advance clock past exp of all 20 waiting cards WITHOUT ticking: 22nd card expires them and is accepted!
            f.now = 1_798_500_100_000L;
            String id22 = String.format("%032x", 202);
            inbox.testMessage(link3, id22, 2, 1798500300L, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "d")));
            eq("waiting", inbox.entrySnapshot(link3, id22).state, "20 expired cards do not refuse new one");
            eq("expired", inbox.entrySnapshot(link1, String.format("%032x", 1)).state, "old waiting card expired");

            // Waiting card while screen stays dark expires on first tick after exp and sends expired while dark.
            sent.clear();
            inbox.drain();
            sent.clear();
            f.now = 1_798_500_300_000L;
            inbox.tick();
            inbox.drain();
            eq("expired", inbox.entrySnapshot(link3, id22).state, "expired on tick while dark");
            check(sent.stream().anyMatch(m -> "out".equals(m.get("t")) && id22.equals(m.get("ref")) && Boolean.TRUE.equals(m.get("push"))),
                    "phone told expired while screen stays dark");
        }

        // 3. Plan & ended frames about an older pass change nothing and re-send TV's own pass; newer takes effect.
        {
            Fake f = new Fake();
            f.now = 1_798_500_000_000L;
            MemStore store = new MemStore();
            List<Map<String, Object>> sent = new ArrayList<>();
            AwayInbox inbox = new AwayInbox(f.cards, null, store, () -> f.now / 1000L, () -> true, () -> "Den", false);
            inbox.setSender(frame -> { sent.add(Json.parse(frame)); return true; });
            String subA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", subB = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
            String passA2 = makeTestPass("prod", subA, "monthly", 1798600000L, 200, 1798700000L);
            inbox.acceptPass(passA2, makeTestTicket());
            inbox.setEnabled(true);
            inbox.setBox(boxId + "." + AwaySeal.randomBase64Url(16), 1798600000L);
            inbox.onConnected();
            inbox.drain();
            // Server sends `plan` for same sub with OLDER iat (100 < 200): changes nothing, TV re-sends its own pass!
            sent.clear();
            inbox.onServerPlan(subA, 100, 1798650000L);
            inbox.drain();
            eq(200L, inbox.currentPlan().iat, "older plan frame did not overwrite iat");
            eq(1798700000L, inbox.currentPlan().end, "older plan frame did not overwrite end");
            check(sent.stream().anyMatch(m -> "pass".equals(m.get("t")) && passA2.equals(m.get("pass"))), "TV resent its own pass after older plan");

            // Server sends `ended` for older iat (100 < 200): changes nothing, TV re-sends its own pass!
            sent.clear();
            inbox.onServerEnded(subA, 100);
            inbox.drain();
            eq("on", inbox.state(), "older ended frame leaves state on");
            check(sent.stream().anyMatch(m -> "pass".equals(m.get("t")) && passA2.equals(m.get("pass"))), "TV resent its own pass after older ended");

            // Another plan ending sooner is NOT taken by acceptPass.
            String passBSoon = makeTestPass("prod", subB, "monthly", 1798600000L, 500, 1798650000L);
            try {
                inbox.acceptPass(passBSoon, makeTestTicket());
                throw new AssertionError("shorter other plan was taken");
            } catch (Api.Failure refused) {
                eq(409, refused.status, "409 for shorter other plan");
                eq("not_taken", refused.getMessage(), "not_taken");
            }

            // Server sends `ended` for current sub/iat -> waiting card becomes refused/plan_ended, shown card stays.
            inbox.addTestLink(link1, "p1", key1B64, AwaySeal.hashOf(key1B64), boxId);
            String wId = "11111111111111111111111111111111", sId = "22222222222222222222222222222222";
            inbox.testMessage(link1, wId, 1, 1798514400L, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "w")));
            inbox.testMessage(link1, sId, 2, 1798514400L, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "s")));
            inbox.testPuts(link1, sId, () -> true);
            inbox.onServerEnded(subA, 200);
            eq("ended", inbox.state(), "matching ended sets state ended");
            eq("refused", inbox.entrySnapshot(link1, wId).state, "waiting card refused on plan end");
            eq("plan_ended", inbox.entrySnapshot(link1, wId).reason, "reason plan_ended");
            eq("shown", inbox.entrySnapshot(link1, sId).state, "shown card stays on plan end");
        }

        // 4. onLeft deletes key, drops waiting cards, queues unlink; second onLeft only queues unlink.
        // Startup reconciliation ends links whose phones were removed while stopped; corrupt store resets cleanly.
        {
            Fake f = new Fake();
            f.now = 1_798_500_000_000L;
            String tok1 = f.issue("Phone 1"), tok2 = f.issue("Phone 2");
            Auth.Client c1 = f.auth.authorize("Bearer " + tok1);
            Auth.Client c2 = f.auth.authorize("Bearer " + tok2);
            MemStore store = new MemStore();
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, store, () -> f.now / 1000L, () -> true, () -> "Den", false);
            f.cards.setAway(inbox);
            inbox.addTestLink(link1, c1.opaqueId(), key1B64, AwaySeal.hashOf(key1B64), boxId);
            inbox.addTestLink(link2, c2.opaqueId(), key2B64, AwaySeal.hashOf(key2B64), boxId);
            String m1 = "31111111111111111111111111111111";
            inbox.testMessage(link1, m1, 1, 1798514400L, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "hi")));
            CardSpec spec1 = new CardSpec(Json.fields("id", c1.scopedId("card", m1), "message", "hi"), f.settings, true).fromAway(1798514400L);
            f.cards.post(spec1);
            check(f.cards.hasActiveCard(spec1.id), "waiting card on board");

            inbox.onLeft(link1);
            check(!inbox.hasLinkForOwner(c1.opaqueId()), "left deleted link1");
            check(!f.cards.hasActiveCard(spec1.id), "left dropped waiting card from board");
            eq(List.of(link1), inbox.pendingUnlinks(), "unlink queued once");
            inbox.onLeft(link1);
            eq(List.of(link1), inbox.pendingUnlinks(), "B5: second left deduplicates unlink without error");
            inbox.onUnlinked(link1);
            eq(List.of(), inbox.pendingUnlinks(), "unlinked clears queued unlinks for link1");

            // Save store, remove c2 while Herald is stopped, restart -> link2 ended at startup & unlink queued!
            store.data = inbox.saveJsonForTest();
            f.auth.remove(c2);
            AwayInbox restarted = new AwayInbox(f.cards, f.auth, store, () -> f.now / 1000L, () -> true, () -> "Den", false);
            restarted.start();
            check(!restarted.hasLinkForOwner(c2.opaqueId()), "startup removed link of deleted phone");
            eq(List.of(link2), restarted.pendingUnlinks(), "startup queued unlink for deleted phone");

            // Corrupt store resets cleanly without crashing.
            store.data = "{corrupt-json!!!";
            AwayInbox recovered = new AwayInbox(f.cards, f.auth, store, () -> f.now / 1000L, () -> true, () -> "Den", false);
            recovered.start();
            eq("off", recovered.state(), "corrupt store resets to off");
            eq(0, recovered.linkCount(), "corrupt store has no links");
        }

        // 5. Real CardBoard integration: Cinema mode >300s across dark screen, DND refusal, too many cards,
        // failed window after mayPresent, held behind others past exp, and concurrency between mayPresent & attached!
        {
            Fake f = new Fake();
            f.now = 1_798_500_000_000L;
            MemStore store = new MemStore();
            AwayInbox inbox = new AwayInbox(f.cards, null, store, () -> f.now / 1000L, () -> f.screen, () -> "Den", false);
            f.cards.setAway(inbox);
            inbox.setRunner((client, method, path, body, showBefore) -> {
                try {
                    CardSpec spec = new CardSpec(body, f.settings, true).fromAway(showBefore);
                    f.cards.post(spec);
                    return null;
                } catch (Api.Failure err) {
                    return err.getMessage();
                }
            });
            inbox.addTestLink(link1, "p1", key1B64, AwaySeal.hashOf(key1B64), boxId);
            inbox.drain();

            // 5a. DND refuses while screen is on -> refused/dnd, never shown.
            f.settings.put(at("display", Json.fields("dnd", true)));
            String dndId = "41111111111111111111111111111111";
            inbox.testMessage(link1, dndId, 1, 1798514400L, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "DND")));
            inbox.drain();
            eq("refused", inbox.entrySnapshot(link1, dndId).state, "DND refused");
            eq("dnd", inbox.entrySnapshot(link1, dndId).reason, "reason dnd");
            f.settings.put(at("display", Json.fields("dnd", false)));

            // 5b. Cinema mode holding >300s including across a dark screen -> stays waiting and shows on pause before exp!
            ViewingPolicy vp = new ViewingPolicy(null, Entitlements.memory(true), f.settings::hasCategory,
                    () -> f.now, () -> 12 * 60, f.events);
            vp.put(Json.fields("selection", "cinema", "revision", vp.state("").get("revision")));
            f.cards.installViewing(vp, f.auth);
            vp.nativeState("org.example.player", "playing");
            String cinId = "42222222222222222222222222222222";
            inbox.testMessage(link1, cinId, 2, 1798514400L, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Movie")));
            inbox.drain();
            eq("waiting", inbox.entrySnapshot(link1, cinId).state, "cinema holds card as waiting");
            // Advance 350s (past board's 300s hold) AND turn screen dark & back on while film plays:
            f.now += 200_000L;
            f.screen = false;
            f.cards.screen(false);
            f.now += 150_000L; // 350s total > 300s wait_expired!
            f.cards.tick();
            eq("waiting", inbox.entrySnapshot(link1, cinId).state, "wait_expired leaves away card waiting");
            f.screen = true;
            f.cards.screen(true);
            vp.nativeState("org.example.player", "paused");
            inbox.onScreenOn();
            inbox.drain();
            CardSpec cinSpec = f.cards.showing().stream().filter(e -> cinId.equals(e.spec.id)).findFirst().orElseThrow().spec;
            check(f.cards.mayPresent(cinSpec), "cinema card may present once film paused");
            f.cards.attached(cinSpec, f.now);
            eq("shown", inbox.entrySnapshot(link1, cinId).state, "cinema card shown when film paused before exp");
            f.cards.delete(cinId);
            vp.put(Json.fields("selection", "normal", "revision", vp.state("").get("revision")));
            f.cards.tick();

            // 5c. Window fails after mayPresent said yes -> refused with failed, never shown.
            String failId = "43333333333333333333333333333333";
            inbox.testMessage(link1, failId, 3, 1798514400L, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Fail")));
            inbox.drain();
            CardSpec failSpec = f.cards.showing().stream().filter(e -> failId.equals(e.spec.id)).findFirst().orElseThrow().spec;
            check(f.cards.mayPresent(failSpec), "mayPresent yes");
            f.cards.failed(failSpec);
            eq("refused", inbox.entrySnapshot(link1, failId).state, "failed window -> refused");
            eq("failed", inbox.entrySnapshot(link1, failId).reason, "reason failed");

            // 5d. Card held behind others past exp -> expired, never comes up.
            f.settings.put(at("display", Json.fields("max_visible", 1)));
            CardSpec blocker = new CardSpec(Json.fields("id", "block", "category", "alarm", "message", "Block"), f.settings);
            f.cards.post(blocker);
            f.cards.attached(blocker, f.now);
            String behindId = "44444444444444444444444444444444";
            long behindExp = f.now / 1000L + 30;
            inbox.testMessage(link1, behindId, 4, behindExp, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Behind")));
            inbox.drain();
            eq("waiting", inbox.entrySnapshot(link1, behindId).state, "queued behind blocker stays waiting");
            f.now = behindExp * 1000L;
            f.cards.tick();
            eq("expired", inbox.entrySnapshot(link1, behindId).state, "held behind blocker past exp -> expired");
            check(!f.cards.hasActiveCard(behindId), "dropped from board");

            // 5e. Queued card when screen goes dark stays waiting and shows on next screen-on.
            String qId = "45555555555555555555555555555555";
            inbox.testMessage(link1, qId, 5, f.now / 1000L + 3600, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Queued")));
            inbox.drain();
            eq("waiting", inbox.entrySnapshot(link1, qId).state, "queued card is waiting");
            f.screen = false;
            f.cards.screen(false);
            eq("waiting", inbox.entrySnapshot(link1, qId).state, "queued card stays waiting on screen off");
            f.cards.delete("block");
            f.screen = true;
            f.cards.screen(true);
            inbox.onScreenOn();
            inbox.drain();
            CardSpec qSpec = f.cards.showing().stream().filter(e -> qId.equals(e.spec.id)).findFirst().orElseThrow().spec;
            f.cards.attached(qSpec, f.now);
            eq("shown", inbox.entrySnapshot(link1, qId).state, "queued card shown on next screen-on");
            f.cards.delete(qId);

            // 5f. `too many cards` from CardRunner leaves card waiting.
            inbox.setRunner((client, method, path, body, showBefore) -> "too many cards");
            String tmcId = "46666666666666666666666666666666";
            inbox.testMessage(link1, tmcId, 6, f.now / 1000L + 3600, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Full")));
            inbox.drain();
            eq("waiting", inbox.entrySnapshot(link1, tmcId).state, "too many cards leaves card waiting");

            // 5g. Concurrency: message, cancel, and tick from other threads while holding board monitor between
            // mayPresent and attached take effect AFTER attached, so the card is shown and never expired!
            inbox.setRunner((client, method, path, body, showBefore) -> {
                CardSpec spec = new CardSpec(body, f.settings, true).fromAway(showBefore);
                f.cards.post(spec);
                return null;
            });
            String raceId = "47777777777777777777777777777777";
            long raceExp = f.now / 1000L + 10;
            inbox.testMessage(link1, raceId, 7, raceExp, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Race")));
            inbox.drain();
            CardSpec raceSpec = f.cards.showing().stream().filter(e -> raceId.equals(e.spec.id)).findFirst().orElseThrow().spec;
            String cancelJson = Json.stringify(Json.fields("id", "48888888888888888888888888888888", "exp", raceExp + 3600,
                    "cancel", Json.fields("id", raceId, "seq", 7)));
            String cancelSealed = AwaySeal.seal(key1, boxId, link1, "up", cancelJson);
            String otherJson = Json.stringify(Json.fields("id", "49999999999999999999999999999999", "seq", 8, "exp", raceExp + 3600,
                    "req", Json.fields("method", "POST", "path", "/v1/companion/cards", "body", Json.fields("message", "Other"))));
            String otherSealed = AwaySeal.seal(key1, boxId, link1, "up", otherJson);
            CountDownLatch threadsStarted = new CountDownLatch(3);
            CountDownLatch threadsDone = new CountDownLatch(3);
            String[] stateDuringRender = {null};
            synchronized (f.cards) {
                check(f.cards.mayPresent(raceSpec), "mayPresent yes before race");
                f.now = (raceExp + 5) * 1000L; // clock passes exp!
                Thread t1 = new Thread(() -> { threadsStarted.countDown(); inbox.onMsg(link1, "48888888888888888888888888888888", cancelSealed); threadsDone.countDown(); });
                Thread t2 = new Thread(() -> { threadsStarted.countDown(); inbox.onMsg(link1, "49999999999999999999999999999999", otherSealed); threadsDone.countDown(); });
                Thread t3 = new Thread(() -> { threadsStarted.countDown(); inbox.tick(); threadsDone.countDown(); });
                t1.start(); t2.start(); t3.start();
                check(threadsStarted.await(5, TimeUnit.SECONDS), "concurrent threads started");
                Thread.sleep(30); // let them all block on synchronized (f.cards)
                f.cards.attached(raceSpec, f.now);
                stateDuringRender[0] = inbox.entrySnapshot(link1, raceId).state;
            }
            check(threadsDone.await(5, TimeUnit.SECONDS), "concurrent threads completed after board unlock");
            eq("shown", stateDuringRender[0], "card became shown before blocked tick/cancel/message could run");
            // After unlock, cancel ran cleanly and took back the shown card (never expired!).
            eq("taken_back", inbox.entrySnapshot(link1, raceId).state, "cancel took effect after shown");
        }

        // good-test: concurrent saves serialize and never overlap on the store (caught by E35 away.json.tmp rename race)
        {
            Fake f = new Fake();
            AtomicBoolean inSave = new AtomicBoolean();
            AtomicBoolean overlap = new AtomicBoolean();
            CountDownLatch enter2 = new CountDownLatch(1);
            CountDownLatch release2 = new CountDownLatch(1);
            AtomicBoolean armed = new AtomicBoolean(false);
            AwayInbox.Store raceStore = new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) throws IOException {
                    if (!inSave.compareAndSet(false, true)) {
                        overlap.set(true);
                        throw new IOException("concurrent save overlap");
                    }
                    try {
                        if (armed.compareAndSet(true, false)) {
                            enter2.countDown();
                            try { release2.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        }
                    } finally {
                        inSave.set(false);
                    }
                }
            };
            AwayInbox raceInbox = new AwayInbox(f.cards, f.auth, raceStore, () -> 1798500000L, () -> true, () -> "TV", false);
            raceInbox.acceptPass(makeTestPass("test", "0123456789abcdef0123456789abcdef", "monthly",
                    1798600000L, 1798499900L, 1798600000L), makeTestTicket());
            raceInbox.setEnabled(true);
            String raceBox = raceInbox.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]);
            raceInbox.setBox(raceBox, 1798600000L);
            raceInbox.onConnected();
            armed.set(true);
            String ownerTok = pairPhone(f, "RacePhone", "sender");
            String ownerId = f.auth.authorize("Bearer " + ownerTok).opaqueId();
            AwayInbox.PreparedLink prep = raceInbox.prepareNewLink(ownerId);
            Throwable[] err = new Throwable[1];
            Thread tSetBox = new Thread(() -> raceInbox.setBox(raceBox, 1798700000L));
            Thread tCommit = new Thread(() -> {
                try { raceInbox.commitNewLink(ownerId, prep); }
                catch (Throwable t) { err[0] = t; }
            });
            tSetBox.start();
            check(enter2.await(5, TimeUnit.SECONDS), "first save entered store");
            tCommit.start();
            Thread.sleep(40);
            release2.countDown();
            tSetBox.join(5000);
            tCommit.join(5000);
            check(!overlap.get(), "concurrent saves must never overlap in store.save");
            eq(null, err[0], "commitNewLink must succeed without 500 when another save is in flight");
        }

        pass("away inbox: save-before-send, multi-phone waiting, plan/ended, left, startup reconcile, cinema, and concurrency verified");
    }

    // ---- Dormant guarantees, Companion routes, Auth removal paths, and local-vs-away rules

    private static String pairPhone(Fake f, String name, String role) throws IOException {
        ok(f.request("POST", "/v1/pair/start", "", Json.stringify(Json.fields("client", name, "role", role))));
        Map<String, Object> finish = ok(f.request("POST", "/v1/pair/finish", "",
                Json.stringify(Json.fields("client", name, "role", role, "code", f.displayed))));
        return (String) finish.get("token");
    }

    @SuppressWarnings("unchecked")
    private static void awayDormantAndRoutes() throws Exception {
        // 1. Dormant out of the box: zero new threads, zero sockets, zero file on disk, away_v1 is off.
        {
            Fake f = new Fake();
            File awayFile = new File(testRoot, "dormant-away.json");
            check(!awayFile.exists(), "file absent before start");
            AwayInbox.Store fileStore = new AwayInbox.Store() {
                @Override public String load() throws IOException {
                    return awayFile.exists() ? Files.readString(awayFile.toPath()) : null;
                }
                @Override public void save(String json) throws IOException {
                    Files.writeString(awayFile.toPath(), json);
                }
            };
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, fileStore, () -> f.now / 1000L, () -> f.screen, f.settings::name, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> f.now / 1000L, null);
            inbox.setSender(link);
            inbox.setRunner(f.api.companion::handleAway);
            f.cards.setAway(inbox);
            f.auth.setOnRemoved(inbox::onClientRemoved);
            f.api.attachAway(inbox, link);
            inbox.start();
            link.start();
            try {
                check(!awayFile.exists(), "dormant: no away.json file created");
                check(!inbox.workerRunning(), "dormant: no inbox worker thread");
                check(!link.running(), "dormant: no link thread");
                check(!inbox.visible(), "dormant: settings row and privacy sentence hidden");
                for (Thread t : Thread.getAllStackTraces().keySet()) {
                    check(!t.getName().startsWith("herald-away-"), "dormant: no herald-away-* thread exists (" + t.getName() + ")");
                }
                String sender = pairPhone(f, "Phone A", "sender");
                Map<String, Object> comp = ok(f.request("GET", "/v1/companion", bearer(sender), ""));
                Map<String, Object> awayV1 = (Map<String, Object>) comp.get("away_v1");
                eq(Json.fields("state", "off", "reason", null, "paid_through", null), awayV1, "dormant GET /v1/companion away_v1");
                Map<String, Object> defaultSettings = ok(f.request("GET", "/v1/settings", bearer(pairPhone(f, "Mgr", "manager")), ""));
                check(!defaultSettings.containsKey("away"), "dormant GET /v1/settings omits away group when server is default");
                eq("https://anywhere.tbrkr.co", ((Map<?, ?>) f.settings.away()).get("server"), "default relay server");
                // away.server rejects non-TLS public URLs and paths, accepts https and loopback http.
                for (String badSrv : List.of("http://anywhere.tbrkr.co", "https://anywhere.tbrkr.co/v1", "https://anywhere.tbrkr.co/")) {
                    try { AwayLink.canonicalServer(badSrv); throw new AssertionError("accepted " + badSrv); }
                    catch (Settings.Invalid expected) { eq("away.server", expected.field, "invalid field"); }
                }
                eq("http://127.0.0.1:8080", AwayLink.canonicalServer("http://127.0.0.1:8080"), "allow loopback http");
            } finally {
                link.close();
                inbox.close();
            }
        }

        // 2. Routes, roles, local camera/image_key still work while away refuses them, Sender owner & GET card scoping,
        // Free reply limit, and all 3 Auth removal paths + waiting cards suppressed offline.
        {
            Fake f = new Fake();
            f.now = 1_798_500_000_000L;
            String manager = pairPhone(f, "Manager", "manager");
            String house = pairPhone(f, "House", "household");
            String sender = pairPhone(f, "Sender", "sender");
            String sender2 = pairPhone(f, "Sender 2", "sender");
            Auth.Client mgrClient = f.auth.authorize("Bearer " + manager);
            Auth.Client houseClient = f.auth.authorize("Bearer " + house);
            Auth.Client senderClient = f.auth.authorize("Bearer " + sender);
            Auth.Client sender2Client = f.auth.authorize("Bearer " + sender2);

            MemStore store = new MemStore();
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, store, () -> f.now / 1000L, () -> f.screen, f.settings::name, false);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> f.now / 1000L, null);
            inbox.setSender(frame -> false); // socket closed the whole time
            inbox.setRunner(f.api.companion::handleAway);
            f.cards.setAway(inbox);
            f.auth.setOnRemoved(inbox::onClientRemoved);
            f.api.attachAway(inbox, link);

            // Role checks on POST /v1/companion/away
            eq(403, f.request("POST", "/v1/companion/away", bearer(sender), Json.stringify(Json.fields("enabled", true))).code, "sender 403");
            eq(403, f.request("POST", "/v1/companion/away", bearer(house), Json.stringify(Json.fields("enabled", true))).code, "household 403");
            eq(409, f.request("POST", "/v1/companion/away", bearer(manager), Json.stringify(Json.fields("enabled", true))).code, "no_pass 409");
            eq(409, f.request("POST", "/v1/companion/away/link", bearer(sender), "{}").code, "link while off -> 409");
            eq(200, f.request("DELETE", "/v1/companion/away/link", bearer(sender), "").code, "DELETE link when none -> 200");

            // Any paired phone can submit a pass; turning on succeeds; shorter other pass rejected.
            String sub1 = "11111111111111111111111111111111";
            String pass1 = makeTestPass("prod", sub1, "monthly", 1798600000L, 100, 1798700000L);
            Map<String, Object> passRes = ok(f.request("POST", "/v1/companion/away/pass", bearer(sender),
                    Json.stringify(Json.fields("pass", pass1, "ticket", makeTestTicket()))));
            eq(1798600000L, ((Number) passRes.get("paid_through")).longValue(), "pass accepted by any phone");
            check(inbox.visible(), "visible once pass stored");
            String shorterOther = makeTestPass("prod", "22222222222222222222222222222222", "monthly", 1798550000L, 200, 1798650000L);
            Reply shorterRep = f.request("POST", "/v1/companion/away/pass", bearer(manager),
                    Json.stringify(Json.fields("pass", shorterOther, "ticket", makeTestTicket())));
            eq(409, shorterRep.code, "shorter other plan rejected offline");
            eq("not_taken", Json.parse(shorterRep.body).get("error"), "not_taken error");

            Map<String, Object> onRes = ok(f.request("POST", "/v1/companion/away", bearer(manager),
                    Json.stringify(Json.fields("enabled", true))));
            eq("on", onRes.get("state"), "manager turned on");
            // Link call without connection gives 503 no_connection.
            Reply noConn = f.request("POST", "/v1/companion/away/link", bearer(sender), "{}");
            eq(503, noConn.code, "link without connection -> 503");
            eq("no_connection", Json.parse(noConn.body).get("error"), "no_connection");

            // Set up test links directly for Manager, Household, Sender, Sender2.
            String boxId = inbox.boxSnapshot().boxId;
            String kMgr = AwaySeal.randomBase64Url(32), kHouse = AwaySeal.randomBase64Url(32),
                    kSender = AwaySeal.randomBase64Url(32), kSender2 = AwaySeal.randomBase64Url(32);
            inbox.addTestLink("linkmgr0000", mgrClient.opaqueId(), kMgr, AwaySeal.hashOf(kMgr), boxId);
            inbox.addTestLink("linkhou0000", houseClient.opaqueId(), kHouse, AwaySeal.hashOf(kHouse), boxId);
            inbox.addTestLink("linksnd0000", senderClient.opaqueId(), kSender, AwaySeal.hashOf(kSender), boxId);
            inbox.addTestLink("linksnd0004", sender2Client.opaqueId(), kSender2, AwaySeal.hashOf(kSender2), boxId);
            inbox.drain();

            // Register a local camera and photo: LOCAL routes STILL WORK while AWAY refuses both for Manager & Household!
            f.cameraProfiles().put("front", Json.fields("name", "Front Door", "mjpeg", "http://127.0.0.1/cam.mjpg"));
            Map<String, Object> localCam = ok(f.request("POST", "/v1/companion/cards", bearer(manager),
                    Json.stringify(Json.fields("id", "localcam1", "camera", "front"))));
            eq("showing", localCam.get("state"), "local camera card works");
            f.cards.delete(mgrClient.scopedId("card", "localcam1"));
            // Local image_key card works too.
            byte[] tinyPng = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");
            String imgKey = f.api.phoneImages.put(houseClient, tinyPng);
            Map<String, Object> localImg = ok(f.request("POST", "/v1/companion/cards", bearer(house),
                    Json.stringify(Json.fields("id", "localimg1", "message", "Photo", "image_key", imgKey))));
            eq("showing", localImg.get("state"), "local image_key card works");
            f.cards.delete(houseClient.scopedId("card", "localimg1"));

            // Manager & Household away cards with camera or image_key -> refused with not_allowed_from_away!
            for (Object[] c : new Object[][]{
                    {"linkmgr0000", kMgr, "a1111111111111111111111111111111", 1, Json.fields("camera", "front")},
                    {"linkmgr0000", kMgr, "a2222222222222222222222222222222", 2, Json.fields("message", "P", "image_key", imgKey)},
                    {"linkhou0000", kHouse, "a3333333333333333333333333333333", 1, Json.fields("camera", "front")},
                    {"linkhou0000", kHouse, "a4444444444444444444444444444444", 2, Json.fields("message", "P", "image_key", imgKey)}}) {
                String lid = (String) c[0], kb = (String) c[1], mid = (String) c[2];
                int seq = (int) c[3];
                String payload = Json.stringify(Json.fields("id", mid, "seq", seq, "exp", 1798514400L,
                        "req", Json.fields("method", "POST", "path", "/v1/companion/cards", "body", c[4])));
                inbox.onMsg(lid, mid, AwaySeal.seal(AwaySeal.fromBase64Url(kb), boxId, lid, "up", payload));
                inbox.drain();
                eq("refused", inbox.entrySnapshot(lid, mid).state, lid + " disallowed refused");
                eq("not_allowed_from_away", inbox.entrySnapshot(lid, mid).reason, lid + " not_allowed_from_away");
            }

            // Sender's text card from away: created with Sender's owner id, scoped id on board, GET /v1/companion/cards/<id>
            // finds it for Sender and gives 404 for Sender2!
            String sndMsgId = "b1111111111111111111111111111111";
            String sndPayload = Json.stringify(Json.fields("id", sndMsgId, "seq", 1, "exp", 1798514400L,
                    "req", Json.fields("method", "POST", "path", "/v1/companion/cards",
                            "body", Json.fields("title", "Dinner", "message", "Ready",
                                    "buttons", List.of(Json.fields("id", "yes", "label", "Yes"))))));
            inbox.onMsg("linksnd0000", sndMsgId, AwaySeal.seal(AwaySeal.fromBase64Url(kSender), boxId, "linksnd0000", "up", sndPayload));
            inbox.drain();
            String expectedBoardId = senderClient.scopedId("card", sndMsgId);
            CardBoard.Entry onBoard = f.cards.showing().stream().filter(e -> expectedBoardId.equals(e.spec.id)).findFirst().orElseThrow();
            eq(senderClient.opaqueId(), onBoard.spec.owner, "sender owner id set on away card");
            Map<String, Object> senderLookup = ok(f.request("GET", "/v1/companion/cards/" + sndMsgId, bearer(sender), ""));
            eq(sndMsgId, senderLookup.get("id"), "sender finds own away card at home");
            eq(404, f.request("GET", "/v1/companion/cards/" + sndMsgId, bearer(sender2), "").code, "other phone gets 404");
            f.cards.attached(onBoard.spec, f.now);
            eq("shown", inbox.entrySnapshot("linksnd0000", sndMsgId).state, "sender card shown");
            f.cards.delete(expectedBoardId);

            // Too many replies from away on Free TV -> refused with error reason, shows nothing!
            f.settings.setEntitlements(Entitlements.memory(false));
            String manyBtnId = "b2222222222222222222222222222222";
            List<Map<String, Object>> fiveBtns = List.of(
                    Json.fields("id", "b1", "label", "1"), Json.fields("id", "b2", "label", "2"),
                    Json.fields("id", "b3", "label", "3"), Json.fields("id", "b4", "label", "4"),
                    Json.fields("id", "b5", "label", "5"));
            String btnPayload = Json.stringify(Json.fields("id", manyBtnId, "seq", 2, "exp", 1798514400L,
                    "req", Json.fields("method", "POST", "path", "/v1/companion/cards",
                            "body", Json.fields("message", "Pick", "buttons", fiveBtns))));
            inbox.onMsg("linksnd0000", manyBtnId, AwaySeal.seal(AwaySeal.fromBase64Url(kSender), boxId, "linksnd0000", "up", btnPayload));
            inbox.drain();
            eq("refused", inbox.entrySnapshot("linksnd0000", manyBtnId).state, "too many buttons refused");
            check(inbox.entrySnapshot("linksnd0000", manyBtnId).reason != null
                    && !inbox.entrySnapshot("linksnd0000", manyBtnId).reason.isEmpty(), "reason populated");
            check(!f.cards.hasActiveCard(senderClient.scopedId("card", manyBtnId)), "nothing shown for refused buttons");

            // All 3 Auth removal paths delete key, drop waiting cards, queue unlink, and waiting cards don't show on screen-on!
            f.screen = false;
            f.cards.screen(false);
            // Put one waiting card on each of sender, sender2, house while screen is dark.
            inbox.testMessage("linksnd0000", "c1111111111111111111111111111111", 3, 1798514400L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "S1")));
            inbox.testMessage("linksnd0004", "c2222222222222222222222222222222", 1, 1798514400L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "S2")));
            inbox.testMessage("linkhou0000", "c3333333333333333333333333333333", 3, 1798514400L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "H1")));
            inbox.testMessage("linkmgr0000", "c4444444444444444444444444444444", 3, 1798514400L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "M1")));
            inbox.drain();

            // Path A: Auth.remove directly (TV Settings removal)
            f.auth.remove(senderClient);
            inbox.drain();
            check(!inbox.hasLinkForOwner(senderClient.opaqueId()), "Auth.remove deleted link");
            check(inbox.pendingUnlinks().contains("linksnd0000"), "Auth.remove queued unlink");

            // Path B: self-removal via DELETE /v1/clients/self
            ok(f.request("DELETE", "/v1/clients/self", bearer(sender2), ""));
            inbox.drain();
            check(!inbox.hasLinkForOwner(sender2Client.opaqueId()), "self-removal deleted link");
            check(inbox.pendingUnlinks().contains("linksnd0004"), "self-removal queued unlink");

            // Path C: Manager removal via DELETE /v1/companion/clients/<id> (Auth.removeById)
            ok(f.request("DELETE", "/v1/companion/clients/" + houseClient.opaqueId(), bearer(manager), ""));
            inbox.drain();
            check(!inbox.hasLinkForOwner(houseClient.opaqueId()), "removeById deleted link");
            check(inbox.pendingUnlinks().contains("linkhou0000"), "removeById queued unlink");

            // Path D: DELETE /v1/companion/away/link (phone leaves while offline)
            ok(f.request("DELETE", "/v1/companion/away/link", bearer(manager), ""));
            inbox.drain();
            check(!inbox.hasLinkForOwner(mgrClient.opaqueId()), "DELETE link deleted key");
            check(inbox.pendingUnlinks().contains("linkmgr0000"), "DELETE link queued unlink");

            // Turn screen on: NONE of those 4 waiting cards may appear!
            f.screen = true;
            f.cards.screen(true);
            inbox.onScreenOn();
            inbox.drain();
            eq(0, f.cards.showing().size(), "no waiting card shown after remove/leave with socket closed");

            // Also test: waiting card not shown after turning service off, and after plan ends on clock (socket closed).
            String m2 = pairPhone(f, "Mgr2", "manager");
            Auth.Client m2c = f.auth.authorize("Bearer " + m2);
            f.screen = false;
            f.cards.screen(false);
            inbox.addTestLink("linkoff0000", m2c.opaqueId(), AwaySeal.randomBase64Url(32), AwaySeal.hashOf(kMgr), boxId);
            inbox.testMessage("linkoff0000", "d1111111111111111111111111111111", 1, 1798514400L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Off")));
            inbox.drain();
            ok(f.request("POST", "/v1/companion/away", bearer(m2), Json.stringify(Json.fields("enabled", false))));
            f.screen = true;
            f.cards.screen(true);
            inbox.onScreenOn();
            inbox.drain();
            eq(0, f.cards.showing().size(), "waiting card not shown after service turned off");

            // Re-enable, queue waiting card while dark, advance clock past plan.end -> refused/plan_ended, not shown!
            ok(f.request("POST", "/v1/companion/away", bearer(m2), Json.stringify(Json.fields("enabled", true))));
            f.screen = false;
            f.cards.screen(false);
            inbox.addTestLink("linkend0000", m2c.opaqueId(), AwaySeal.randomBase64Url(32), AwaySeal.hashOf(kMgr), inbox.boxSnapshot().boxId);
            inbox.testMessage("linkend0000", "d2222222222222222222222222222222", 1, 1798800000L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Ended")));
            inbox.drain();
            f.now = 1_798_700_000_000L; // plan.end reached!
            inbox.tick();
            inbox.drain();
            eq("ended", inbox.state(), "plan ended on clock");
            eq("refused", inbox.entrySnapshot("linkend0000", "d2222222222222222222222222222222").state, "waiting card refused on clock plan end");
            eq("plan_ended", inbox.entrySnapshot("linkend0000", "d2222222222222222222222222222222").reason, "plan_ended");
            f.screen = true;
            f.cards.screen(true);
            inbox.onScreenOn();
            inbox.drain();
            eq(0, f.cards.showing().size(), "waiting card not shown after plan ended");

            // Settings & secrets never leak away keys/pass/ticket/box_key.
            String settingsDump = f.request("GET", "/v1/settings", bearer(m2), "").body;
            String secretsDump = f.request("GET", "/v1/companion/secrets", bearer(m2), "").body;
            check(!settingsDump.contains("HRAP1.") && !settingsDump.contains("HRAH1."), "no pass/ticket in settings");
            check(!secretsDump.contains("HRAP1.") && !secretsDump.contains("HRAH1."), "no pass/ticket in secrets");
            link.close();
            inbox.close();
        }

        pass("away routes: dormant check, roles, local camera/photo intact, owner scoping, removal paths, and offline guards verified");
    }

    // ---- End-to-end AwayLink against real loopback relay: create, socket, 404 recreate, link timeout,
    // 8-link concurrent replacement serialization, and Auth.remove deadlock check.

    @SuppressWarnings("unchecked")
    private static void awayLinkRelayAndConcurrency() throws Exception {
        // Minimal RFC 6455 + HTTP loopback test relay.
        BlockingQueue<Map<String, Object>> received = new LinkedBlockingQueue<>();
        BlockingQueue<String> createBodies = new LinkedBlockingQueue<>();
        AtomicInteger creates = new AtomicInteger();
        AtomicInteger socketConnects = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean dropLinked = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean holdUnlinked = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean failNextSocket404 = new java.util.concurrent.atomic.AtomicBoolean();
        BlockingQueue<String> heldUnlinks = new LinkedBlockingQueue<>();
        List<OutputStream> wsOuts = java.util.Collections.synchronizedList(new ArrayList<>());

        try (ServerSocket srv = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            Thread accept = new Thread(() -> {
                while (!srv.isClosed()) {
                    try {
                        Socket s = srv.accept();
                        Thread h = new Thread(() -> handleTestRelayPeer(s, creates, socketConnects, createBodies,
                                received, dropLinked, holdUnlinked, failNextSocket404, heldUnlinks, wsOuts));
                        h.setDaemon(true);
                        h.start();
                    } catch (IOException stopped) { return; }
                }
            }, "test-away-relay");
            accept.setDaemon(true);
            accept.start();

            Fake f = new Fake();
            f.now = 1_798_500_000_000L;
            String relayUrl = "http://127.0.0.1:" + srv.getLocalPort();
            f.settings.put(at("away", Json.fields("server", relayUrl)));
            MemStore store = new MemStore();
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, store, () -> f.now / 1000L, () -> f.screen, f.settings::name, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, (SSLSocketFactory) SSLSocketFactory.getDefault(),
                    () -> f.now / 1000L, null, 60, 800L);
            inbox.setSender(link);
            inbox.setRunner(f.api.companion::handleAway);
            f.cards.setAway(inbox);
            f.auth.setOnRemoved(inbox::onClientRemoved);
            f.api.attachAway(inbox, link);
            try {
                // Pair 9 phones (Manager + 8 others) so we can fill 8 links and test 9th + 2 concurrent replacements.
                List<String> tokens = new ArrayList<>();
                tokens.add(pairPhone(f, "Phone 0", "manager"));
                for (int i = 1; i <= 8; i++) tokens.add(pairPhone(f, "Phone " + i, "sender"));

                String sub = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
                ok(f.request("POST", "/v1/companion/away/pass", bearer(tokens.get(0)),
                        Json.stringify(Json.fields("pass", makeTestPass("prod", sub, "monthly", 1798600000L, 100, 1798700000L),
                                "ticket", makeTestTicket()))));
                ok(f.request("POST", "/v1/companion/away", bearer(tokens.get(0)),
                        Json.stringify(Json.fields("enabled", true))));

                // Wait for create + socket connect.
                long deadline = System.currentTimeMillis() + 5000;
                while (socketConnects.get() < 1 && System.currentTimeMillis() < deadline) Thread.sleep(20);
                check(creates.get() >= 1 && socketConnects.get() >= 1, "created box and opened WebSocket");

                // Link 8 phones (0..7).
                List<String> linkIds = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    Map<String, Object> lr = ok(f.request("POST", "/v1/companion/away/link", bearer(tokens.get(i)), "{}"));
                    eq(relayUrl, lr.get("relay"), "relay url returned");
                    check(lr.get("box") instanceof String && lr.get("link") instanceof String
                            && lr.get("secret") instanceof String && lr.get("key") instanceof String, "link credentials returned");
                    linkIds.add((String) lr.get("link"));
                }
                // 9th phone gets 429 too_many_phones!
                Reply ninth = f.request("POST", "/v1/companion/away/link", bearer(tokens.get(8)), "{}");
                eq(429, ninth.code, "9th phone -> 429");
                eq("too_many_phones", Json.parse(ninth.body).get("error"), "too_many_phones");

                // Link replacement where `linked` is lost -> 503 no_connection, old link still works, unlink sent for new link!
                received.clear();
                dropLinked.set(true);
                Reply lostLinked = f.request("POST", "/v1/companion/away/link", bearer(tokens.get(0)), "{}");
                dropLinked.set(false);
                eq(503, lostLinked.code, "lost linked -> 503");
                eq("no_connection", Json.parse(lostLinked.body).get("error"), "no_connection");
                inbox.waitIdle(2000);
                // Old link for Phone 0 is STILL active; new aborted link got an unlink frame!
                check(inbox.hasLinkForOwner(f.auth.authorize("Bearer " + tokens.get(0)).opaqueId()), "old link preserved on 503");
                List<Map<String, Object>> afterTimeout = new ArrayList<>();
                received.drainTo(afterTimeout);
                String abortedNewLink = (String) afterTimeout.stream().filter(m -> "link".equals(m.get("t"))).findFirst().orElseThrow().get("link");
                check(!abortedNewLink.equals(linkIds.get(0)), "new link id distinct from old");
                check(afterTimeout.stream().anyMatch(m -> "unlink".equals(m.get("t")) && abortedNewLink.equals(m.get("link"))),
                        "unlink sent for aborted new link");

                // With 8 links, 2 phones ask for a new link AT THE SAME TIME while server holds `unlinked` of the first!
                // The TV must NEVER send a second replacement `link` before the `unlinked` of the first arrives!
                received.clear();
                heldUnlinks.clear();
                holdUnlinked.set(true);
                java.util.concurrent.CompletableFuture<Reply> rep0 = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try { return f.request("POST", "/v1/companion/away/link", bearer(tokens.get(0)), "{}"); }
                    catch (IOException e) { throw new RuntimeException(e); }
                });
                java.util.concurrent.CompletableFuture<Reply> rep1 = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try { return f.request("POST", "/v1/companion/away/link", bearer(tokens.get(1)), "{}"); }
                    catch (IOException e) { throw new RuntimeException(e); }
                });
                // Wait until the first replacement's unlink has arrived at the relay (and is being held!).
                String firstUnlinked = heldUnlinks.poll(5, TimeUnit.SECONDS);
                check(firstUnlinked != null, "first replacement sent unlink for old link");
                Thread.sleep(150); // give second caller plenty of time if it were buggy and sent a second `replaces`!
                List<Map<String, Object>> duringHold = new ArrayList<>();
                received.drainTo(duringHold);
                long replacesSentWhileHeld = duringHold.stream().filter(m -> "link".equals(m.get("t")) && m.get("replaces") != null).count();
                eq(1L, replacesSentWhileHeld, "no second replacement sent before unlinked of first");
                // Now release `unlinked` for the first replacement -> second replacement proceeds and succeeds!
                holdUnlinked.set(false);
                synchronized (wsOuts) {
                    OutputStream out = wsOuts.get(wsOuts.size() - 1);
                    writeServerWsText(out, Json.stringify(Json.fields("t", "unlinked", "link", firstUnlinked)));
                }
                Reply r0 = rep0.get(5, TimeUnit.SECONDS);
                Reply r1 = rep1.get(5, TimeUnit.SECONDS);
                eq(200, r0.code, "first replacement succeeded");
                eq(200, r1.code, "second replacement succeeded after unlinked of first");
                // Ensure the second replacement's unlink is also flushed and confirmed.
                inbox.waitIdle(2000);
                eq(8, inbox.linkCount(), "still 8 links after both replacements");

                // Waiting card dropped when phone gets a new key (and does not show on screen-on).
                f.screen = false;
                f.cards.screen(false);
                Auth.Client p2Client = f.auth.authorize("Bearer " + tokens.get(2));
                String p2Link = linkIds.get(2);
                inbox.testMessage(p2Link, "e1111111111111111111111111111111", 1, 1798514400L, null,
                        new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "OldKey")));
                inbox.waitIdle(2000);
                ok(f.request("POST", "/v1/companion/away/link", bearer(tokens.get(2)), "{}"));
                f.screen = true;
                f.cards.screen(true);
                inbox.onScreenOn();
                inbox.waitIdle(2000);
                eq(0, f.cards.showing().size(), "waiting card from old key not shown after new key");

                // Deadlock check (M10): Auth.remove MUST return while synchronized (f.cards) is STILL held!
                Auth.Client p3Client = f.auth.authorize("Bearer " + tokens.get(3));
                CountDownLatch boardHeld = new CountDownLatch(1);
                CountDownLatch removeDone = new CountDownLatch(1);
                AtomicBoolean boardStillHeld = new AtomicBoolean(true);
                Thread holder = new Thread(() -> {
                    synchronized (f.cards) {
                        boardHeld.countDown();
                        try { removeDone.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                        boardStillHeld.set(false);
                    }
                });
                holder.start();
                check(boardHeld.await(3, TimeUnit.SECONDS), "board lock acquired");
                f.auth.remove(p3Client); // MUST return immediately while board lock is STILL held!
                check(boardStillHeld.get(), "M10: Auth.remove returned while board was still held");
                removeDone.countDown();
                holder.join(3000);
                inbox.waitIdle(2000);
                check(!inbox.hasLinkForOwner(p3Client.opaqueId()), "removed phone link cleaned up after board unlocked");

                // retry {after: 0} + 404 on reconnect triggers immediate box recreate with same box_id, box_key, and links!
                int createsBefore = creates.get();
                createBodies.clear();
                failNextSocket404.set(true);
                synchronized (wsOuts) {
                    if (!wsOuts.isEmpty()) {
                        writeServerWsText(wsOuts.get(wsOuts.size() - 1), Json.stringify(Json.fields("t", "retry", "after", 0)));
                    }
                }
                String recreated = createBodies.poll(5, TimeUnit.SECONDS);
                check(recreated != null && creates.get() > createsBefore, "404 triggered box recreate");
                Map<String, Object> recreatedDoc = Json.parse(recreated);
                eq(inbox.boxSnapshot().boxId, recreatedDoc.get("box_id"), "recreate keeps same box_id");
                eq(AwaySeal.hashOf(inbox.boxSnapshot().boxKey), recreatedDoc.get("box_key_hash"), "recreate keeps same box_key");
                eq(7, ((List<?>) recreatedDoc.get("links")).size(), "recreate includes all remaining links");
            } finally {
                link.close();
                inbox.close();
            }
        }
        pass("away link: box create, 404 recreate, 429 cap, 503 timeout, 8-link serialized replacements, and deadlock-free removal verified");
    }

    private static void handleTestRelayPeer(Socket s, AtomicInteger creates, AtomicInteger socketConnects,
                                            BlockingQueue<String> createBodies, BlockingQueue<Map<String, Object>> received,
                                            java.util.concurrent.atomic.AtomicBoolean dropLinked,
                                            java.util.concurrent.atomic.AtomicBoolean holdUnlinked,
                                            java.util.concurrent.atomic.AtomicBoolean failNextSocket404,
                                            BlockingQueue<String> heldUnlinks, List<OutputStream> wsOuts) {
        try (Socket peer = s) {
            peer.setSoTimeout(15000);
            BufferedInputStream in = new BufferedInputStream(peer.getInputStream());
            OutputStream out = peer.getOutputStream();
            StringBuilder head = new StringBuilder();
            String first = readTestLine(in);
            if (first == null) return;
            head.append(first).append('\n');
            Map<String, String> headers = new HashMap<>();
            for (String line; !(line = readTestLine(in)).isEmpty(); ) {
                head.append(line).append('\n');
                int c = line.indexOf(':');
                if (c > 0) headers.put(line.substring(0, c).trim().toLowerCase(java.util.Locale.ROOT), line.substring(c + 1).trim());
            }
            if (first.startsWith("POST /v1/box/create ")) {
                int len = Integer.parseInt(headers.getOrDefault("content-length", "0"));
                byte[] body = in.readNBytes(len);
                String bodyStr = new String(body, StandardCharsets.UTF_8);
                Map<String, Object> doc = Json.parse(bodyStr);
                creates.incrementAndGet();
                createBodies.add(bodyStr);
                String resp = Json.stringify(Json.fields("ok", true, "box", doc.get("box_id") + "." + AwaySeal.toBase64Url(new byte[16]),
                        "paid_through", 1798600000L));
                byte[] rb = resp.getBytes(StandardCharsets.UTF_8);
                out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + rb.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(rb);
                out.flush();
                return;
            }
            if (first.startsWith("GET /v1/socket ")) {
                if (failNextSocket404.compareAndSet(true, false)) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    return;
                }
                String key = headers.get("sec-websocket-key");
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                        + AwaySocket.accepts(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                wsOuts.add(out);
                socketConnects.incrementAndGet();
                DataInputStream din = new DataInputStream(in);
                while (true) {
                    int b0 = din.read();
                    if (b0 < 0) return;
                    int b1 = din.readUnsignedByte();
                    int op = b0 & 0x0f;
                    long sz = b1 & 0x7f;
                    if (sz == 126) sz = din.readUnsignedShort();
                    else if (sz == 127) sz = din.readLong();
                    byte[] mask = new byte[4];
                    din.readFully(mask);
                    byte[] payload = new byte[(int) sz];
                    din.readFully(payload);
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                    if (op == 8) return;
                    if (op == 9) { writeServerWsFrame(out, 0x8a, payload); continue; }
                    if (op != 1) continue;
                    Map<String, Object> f = Json.parse(new String(payload, StandardCharsets.UTF_8));
                    received.add(f);
                    String t = (String) f.get("t");
                    if ("link".equals(t)) {
                        if (!dropLinked.get()) {
                            writeServerWsText(out, Json.stringify(Json.fields("t", "linked", "link", f.get("link"))));
                        }
                    } else if ("unlink".equals(t)) {
                        String lid = (String) f.get("link");
                        if (holdUnlinked.get()) {
                            heldUnlinks.add(lid);
                        } else {
                            writeServerWsText(out, Json.stringify(Json.fields("t", "unlinked", "link", lid)));
                        }
                    } else if ("off".equals(t)) {
                        writeServerWsText(out, Json.stringify(Json.fields("t", "off_done")));
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) { }
    }

    private static String readTestLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int b; (b = in.read()) != '\n'; ) {
            if (b < 0) return sb.length() == 0 ? null : sb.toString();
            sb.append((char) b);
        }
        int n = sb.length();
        return n > 0 && sb.charAt(n - 1) == '\r' ? sb.substring(0, n - 1) : sb.toString();
    }

    private static void writeServerWsText(OutputStream out, String text) throws IOException {
        writeServerWsFrame(out, 0x81, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeServerWsFrame(OutputStream out, int first, byte[] body) throws IOException {
        synchronized (out) {
            out.write(first);
            if (body.length < 126) out.write(body.length);
            else { out.write(126); out.write((body.length >> 8) & 255); out.write(body.length & 255); }
            out.write(body);
            out.flush();
        }
    }

    // ---- Server design rules C1-C6

    private static KeyPair genP256() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        return gen.generateKeyPair();
    }

    private static String signTestPass(PrivateKey key, String env, String sub, String plan, long paid, long iat, long exp) throws Exception {
        String payload = Json.stringify(Json.fields("v", 1, "env", env, "sub", sub, "plan", plan,
                "paid", paid, "iat", iat, "exp", exp));
        String body = "HRAP1." + AwaySeal.toBase64Url(payload.getBytes(StandardCharsets.UTF_8));
        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(key);
        sig.update(body.getBytes(StandardCharsets.US_ASCII));
        return body + "." + AwaySeal.toBase64Url(sig.sign());
    }

    private static void waitCondition(java.util.function.BooleanSupplier pred, long timeoutMs, String msg) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (pred.getAsBoolean()) return;
            Thread.sleep(20);
        }
        check(pred.getAsBoolean(), msg);
    }

    /** Flexible local relay for C3, C4, C5, and C6 tests (plain loopback HTTP + WS). */
    private static final class ScenarioRelay implements AutoCloseable {
        final ServerSocket ss;
        final String url;
        final AtomicInteger createCount = new AtomicInteger();
        final AtomicInteger socketCount = new AtomicInteger();
        final AtomicInteger activeSockets = new AtomicInteger();
        final AtomicInteger offCount = new AtomicInteger();
        final BlockingQueue<Map<String, Object>> creates = new LinkedBlockingQueue<>();
        final BlockingQueue<Map<String, Object>> frames = new LinkedBlockingQueue<>();
        final AtomicBoolean failCreateIo = new AtomicBoolean();
        final AtomicInteger failCreateStatus = new AtomicInteger();
        final AtomicReference<String> overrideBoxResponse = new AtomicReference<>();
        final AtomicBoolean badChunkCreate = new AtomicBoolean();
        final AtomicBoolean socket404 = new AtomicBoolean();
        final AtomicBoolean closeImmediatelyAfterUpgrade = new AtomicBoolean();
        final AtomicBoolean holdLinked = new AtomicBoolean();
        final AtomicBoolean holdOffDone = new AtomicBoolean();
        final AtomicReference<List<Map<String, Object>>> onConnectFrames = new AtomicReference<>(List.of());
        final List<OutputStream> wsOuts = java.util.Collections.synchronizedList(new ArrayList<>());
        final List<Socket> openPeers = java.util.Collections.synchronizedList(new ArrayList<>());
        final List<String> frameOrder = java.util.Collections.synchronizedList(new ArrayList<>());
        volatile long createPaidThrough = 0;
        private volatile boolean stopped;
        private final Thread acceptThread;

        ScenarioRelay() throws IOException {
            ss = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
            url = "http://127.0.0.1:" + ss.getLocalPort();
            acceptThread = new Thread(() -> {
                while (!stopped) {
                    try {
                        Socket s = ss.accept();
                        openPeers.add(s);
                        Thread t = new Thread(() -> handle(s), "test-scenario-relay");
                        t.setDaemon(true);
                        t.start();
                    } catch (IOException done) {
                        return;
                    }
                }
            }, "test-scenario-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }

        void sendToLatest(Map<String, Object> frame) throws IOException {
            synchronized (wsOuts) {
                if (!wsOuts.isEmpty()) writeServerWsText(wsOuts.get(wsOuts.size() - 1), Json.stringify(frame));
            }
        }

        void closeAllPeers() {
            synchronized (openPeers) {
                for (Socket s : openPeers) { try { s.close(); } catch (IOException ignored) {} }
            }
        }

        private void handle(Socket s) {
            boolean countedSocket = false;
            try (Socket peer = s) {
                peer.setSoTimeout(15000);
                BufferedInputStream in = new BufferedInputStream(peer.getInputStream());
                OutputStream out = peer.getOutputStream();
                String first = readTestLine(in);
                if (first == null) return;
                Map<String, String> headers = new HashMap<>();
                for (String line; !(line = readTestLine(in)).isEmpty(); ) {
                    int c = line.indexOf(':');
                    if (c > 0) headers.put(line.substring(0, c).trim().toLowerCase(java.util.Locale.ROOT), line.substring(c + 1).trim());
                }
                if (first.startsWith("POST /v1/box/create ")) {
                    int len = Integer.parseInt(headers.getOrDefault("content-length", "0"));
                    String bodyStr = new String(in.readNBytes(len), StandardCharsets.UTF_8);
                    Map<String, Object> doc = Json.parse(bodyStr);
                    createCount.incrementAndGet();
                    creates.add(doc);
                    if (failCreateIo.get()) return; // drop connection without answering
                    int st = failCreateStatus.get();
                    if (st > 0) {
                        byte[] rb = Json.stringify(Json.fields("ok", false, "error", "try_again")).getBytes(StandardCharsets.UTF_8);
                        out.write(("HTTP/1.1 " + st + " Err\r\nContent-Length: " + rb.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.write(rb);
                        out.flush();
                        return;
                    }
                    if (badChunkCreate.get()) {
                        out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\nZZZZ\r\n".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        return;
                    }
                    long pt = createPaidThrough > 0 ? createPaidThrough : 1798600000L;
                    String boxVal = overrideBoxResponse.get();
                    if (boxVal == null) boxVal = doc.get("box_id") + "." + AwaySeal.toBase64Url(new byte[16]);
                    String resp = Json.stringify(Json.fields("ok", true, "box", boxVal,
                            "paid_through", pt));
                    byte[] rb = resp.getBytes(StandardCharsets.UTF_8);
                    out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + rb.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(rb);
                    out.flush();
                    return;
                }
                if (first.startsWith("GET /v1/socket ")) {
                    if (socket404.get()) {
                        socketCount.incrementAndGet();
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        return;
                    }
                    String key = headers.get("sec-websocket-key");
                    out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                            + AwaySocket.accepts(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    wsOuts.add(out);
                    activeSockets.incrementAndGet();
                    countedSocket = true;
                    socketCount.incrementAndGet();
                    if (closeImmediatelyAfterUpgrade.get()) {
                        writeServerWsFrame(out, 0x88, new byte[]{(byte) (4002 >> 8), (byte) 4002});
                        return;
                    }
                    for (Map<String, Object> f : onConnectFrames.get()) {
                        writeServerWsText(out, Json.stringify(f));
                    }
                    DataInputStream din = new DataInputStream(in);
                    while (true) {
                        int b0 = din.read();
                        if (b0 < 0) return;
                        int b1 = din.readUnsignedByte();
                        int op = b0 & 0x0f;
                        long sz = b1 & 0x7f;
                        if (sz == 126) sz = din.readUnsignedShort();
                        else if (sz == 127) sz = din.readLong();
                        byte[] mask = new byte[4];
                        din.readFully(mask);
                        byte[] payload = new byte[(int) sz];
                        din.readFully(payload);
                        for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                        if (op == 8) return;
                        if (op == 9) { writeServerWsFrame(out, 0x8a, payload); continue; }
                        if (op != 1) continue;
                        Map<String, Object> f = Json.parse(new String(payload, StandardCharsets.UTF_8));
                        frames.add(f);
                        String t = (String) f.get("t");
                        frameOrder.add(t + ":" + f.get("link"));
                        if ("link".equals(t)) {
                            if (!holdLinked.get()) {
                                writeServerWsText(out, Json.stringify(Json.fields("t", "linked", "link", f.get("link"))));
                            }
                        } else if ("unlink".equals(t)) {
                            writeServerWsText(out, Json.stringify(Json.fields("t", "unlinked", "link", f.get("link"))));
                        } else if ("off".equals(t)) {
                            offCount.incrementAndGet();
                            if (!holdOffDone.get()) {
                                writeServerWsText(out, Json.stringify(Json.fields("t", "off_done")));
                            }
                        }
                    }
                }
            } catch (IOException | RuntimeException ignored) {
            } finally {
                if (countedSocket) activeSockets.decrementAndGet();
            }
        }

        @Override public void close() throws IOException {
            stopped = true;
            closeAllPeers();
            ss.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static void awayServerDesignC1ToC6() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";

        // ---- C2: Built-in SPKI constants parse as P-256 keys, host matching, signature & env verification,
        // startup drop of invalid pass, and away.server change ends active state.
        {
            ECPublicKey p1 = AwayKeys.parsePublicKey(AwayKeys.PROD_KEY_1_SPKI);
            ECPublicKey p2 = AwayKeys.parsePublicKey(AwayKeys.PROD_KEY_2_SPKI);
            ECPublicKey s1 = AwayKeys.parsePublicKey(AwayKeys.STAGING_KEY_1_SPKI);
            eq(256, p1.getParams().getCurve().getField().getFieldSize(), "C2: prod key 1 is P-256");
            eq(256, p2.getParams().getCurve().getField().getFieldSize(), "C2: prod key 2 is P-256");
            eq(256, s1.getParams().getCurve().getField().getFieldSize(), "C2: staging key 1 is P-256");

            AwayKeys.Trust prodTrust = AwayKeys.forServer("https://anywhere.tbrkr.co");
            eq("prod", prodTrust.expectedEnv, "C2: prod host expects prod env");
            eq(2, prodTrust.keys.size(), "C2: prod host carries 2 keys");
            AwayKeys.Trust stagingTrust = AwayKeys.forServer("https://anywhere-staging.tbrkr.co");
            eq("test", stagingTrust.expectedEnv, "C2: staging host expects test env");
            eq(1, stagingTrust.keys.size(), "C2: staging host carries 1 key");

            // Look-alike hosts and case/port/trailing-dot variations.
            for (String alias : List.of("https://ANYWHERE.TBRKR.CO", "https://anywhere.tbrkr.co:443", "https://anywhere.tbrkr.co.")) {
                AwayKeys.Trust t = AwayKeys.forServer(alias);
                eq("prod", t.expectedEnv, "C2: prod alias enforces prod env: " + alias);
                eq(2, t.keys.size(), "C2: prod alias enforces prod keys: " + alias);
            }
            AwayKeys.Trust stageUpper = AwayKeys.forServer("https://ANYWHERE-STAGING.TBRKR.CO");
            eq("test", stageUpper.expectedEnv, "C2: uppercase staging enforces test env");
            eq(1, stageUpper.keys.size(), "C2: uppercase staging enforces staging key");
            for (String other : List.of("https://anywhere.tbrkr.co.example", "https://not-anywhere.tbrkr.co", "http://127.0.0.1:8080")) {
                AwayKeys.Trust t = AwayKeys.forServer(other);
                check(!t.denied && t.keys.isEmpty() && t.expectedEnv == null, "C2: other host is form-only: " + other);
            }
            check(AwayKeys.forServer("").denied && AwayKeys.forServer("not a url").denied, "C2: malformed URL denied");

            // Test with real generated P-256 key pairs handed in.
            KeyPair kp1 = genP256();
            KeyPair kp2 = genP256();
            KeyPair wrongKp = genP256();
            long now = 1798500000L;
            long exp1 = now + 35L * 86400L;
            long paid1 = now + 365L * 86400L; // C1: yearly plan has exp < paid!
            String passKey1 = signTestPass(kp1.getPrivate(), "prod", sub, "yearly", paid1, now - 60, exp1);
            String passKey2 = signTestPass(kp2.getPrivate(), "prod", sub, "yearly", paid1 + 86400L, now - 30, exp1 + 86400L);
            String passWrongKey = signTestPass(wrongKp.getPrivate(), "prod", sub, "yearly", paid1 + 172800L, now - 10, exp1 + 172800L);
            String passWrongEnv = signTestPass(kp1.getPrivate(), "test", sub, "yearly", paid1 + 172800L, now - 10, exp1 + 172800L);

            // Tamper one character in the payload of passKey1.
            int dot2 = passKey1.indexOf('.', 6);
            char flipped = passKey1.charAt(10) == 'A' ? 'B' : 'A';
            String passTampered = passKey1.substring(0, 10) + flipped + passKey1.substring(11);
            // Broken DER signature (not valid ASN.1 sequence).
            String passBrokenDer = passKey1.substring(0, dot2 + 1) + AwaySeal.toBase64Url(new byte[]{0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09});

            Fake f = new Fake();
            f.now = now * 1000L;
            String[] saved = {null};
            AwayInbox.Store memStore = new AwayInbox.Store() {
                @Override public String load() { return saved[0]; }
                @Override public void save(String json) { saved[0] = json; }
            };
            AwayKeys.Trust testProdTrust = AwayKeys.Trust.requiring("prod", List.of(kp1.getPublic(), kp2.getPublic()));
            java.util.function.Function<String, AwayKeys.Trust> lookup = url -> {
                AwayKeys.Trust base = AwayKeys.forServer(url);
                if ("prod".equals(base.expectedEnv)) return testProdTrust;
                return base;
            };
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, memStore, () -> f.now / 1000L, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), lookup, false);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> f.now / 1000L, null);
            inbox.setSender(link);
            f.api.attachAway(inbox, link);
            String mgr = pairPhone(f, "MgrC2", "manager");

            // Unsigned / test pass on production host with real keys -> 400!
            check(AwayKeys.verifyPass(makeTestPass("test", sub, "monthly", paid1, now - 60, exp1), AwayKeys.forServer("https://anywhere.tbrkr.co")) == null,
                    "C2: test pass on production host refused");
            check(AwayKeys.verifyPass(makeTestPass("prod", sub, "monthly", paid1, now - 60, exp1), AwayKeys.forServer("https://ANYWHERE.TBRKR.CO")) == null,
                    "C2: unsigned prod pass on uppercase production host refused");

            // Wrong key, wrong env, tampered payload, broken DER -> all HTTP 400, nothing stored!
            eq(400, f.request("POST", "/v1/companion/away/pass", bearer(mgr),
                    Json.stringify(Json.fields("pass", passWrongKey, "ticket", makeTestTicket()))).code, "C2: wrong key -> 400");
            eq(400, f.request("POST", "/v1/companion/away/pass", bearer(mgr),
                    Json.stringify(Json.fields("pass", passWrongEnv, "ticket", makeTestTicket()))).code, "C2: right key wrong env -> 400");
            eq(400, f.request("POST", "/v1/companion/away/pass", bearer(mgr),
                    Json.stringify(Json.fields("pass", passTampered, "ticket", makeTestTicket()))).code, "C2: tampered payload -> 400");
            eq(400, f.request("POST", "/v1/companion/away/pass", bearer(mgr),
                    Json.stringify(Json.fields("pass", passBrokenDer, "ticket", makeTestTicket()))).code, "C2: broken DER -> 400 without throwing");
            check(saved[0] == null, "C2: refused passes wrote nothing");

            // Right key (key 1) with yearly exp < paid -> 200!
            Map<String, Object> ok1 = ok(f.request("POST", "/v1/companion/away/pass", bearer(mgr),
                    Json.stringify(Json.fields("pass", passKey1, "ticket", makeTestTicket()))));
            eq(paid1, ((Number) ok1.get("paid_through")).longValue(), "C1+C2: key 1 yearly pass accepted with paid_through=paid");

            // Wrong key cannot replace stored valid pass!
            eq(400, f.request("POST", "/v1/companion/away/pass", bearer(mgr),
                    Json.stringify(Json.fields("pass", passWrongKey, "ticket", makeTestTicket()))).code, "C2: wrong key does not replace stored pass");
            eq(paid1, ((Number) ((Map<?, ?>) ok(f.request("GET", "/v1/companion", bearer(mgr), "")).get("away_v1")).get("paid_through")).longValue(),
                    "C2: stored pass unchanged after 400");

            // Second key of the list (key 2) -> 200!
            Map<String, Object> ok2 = ok(f.request("POST", "/v1/companion/away/pass", bearer(mgr),
                    Json.stringify(Json.fields("pass", passKey2, "ticket", makeTestTicket()))));
            eq(paid1 + 86400L, ((Number) ok2.get("paid_through")).longValue(), "C2: second key of list accepted");

            // Startup re-verification: reload the same stored pass using real production keys (which don't match kp2) -> dropped!
            AwayInbox reloaded = new AwayInbox(f.cards, f.auth, memStore, () -> f.now / 1000L, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            reloaded.start();
            check(reloaded.boxSnapshot().pass == null, "C2: startup drops stored pass invalid for settings server");
            eq("off", reloaded.state(), "C2: startup resets state when stored pass is invalid");

            // Changing away.server in settings ends what was there as turning the service off does!
            try (ScenarioRelay relayA = new ScenarioRelay()) {
                Fake fs = new Fake();
                fs.now = now * 1000L;
                fs.settings.put(Json.fields("away", Json.fields("server", relayA.url)));
                String[] st = {null};
                AwayInbox.Store sStore = new AwayInbox.Store() {
                    @Override public String load() { return st[0]; }
                    @Override public void save(String json) { st[0] = json; }
                };
                AwayInbox sInbox = new AwayInbox(fs.cards, fs.auth, sStore, () -> fs.now / 1000L, () -> true,
                        fs.settings::name, () -> AwayLink.serverFrom(fs.settings.away()), AwayKeys::forServer, true);
                AwayLink sLink = new AwayLink(sInbox, fs.settings::away, () -> fs.now / 1000L, null);
                sInbox.setSender(sLink);
                sInbox.start();
                sLink.start();
                try {
                    sInbox.acceptPass(makeTestPass("prod", sub, "monthly", paid1, now - 60, exp1), makeTestTicket());
                    sInbox.setEnabled(true);
                    waitCondition(() -> relayA.socketCount.get() >= 1, 5000, "C2 server change: connected to relayA");
                    String mgrS = pairPhone(fs, "MgrS", "manager");
                    sLink.requestLink(fs.auth.authorize("Bearer " + mgrS).opaqueId());
                    eq(1, sInbox.linkCount(), "C2 server change: link exists before server switch");
                    // Now switch away.server to a different server!
                    fs.settings.put(Json.fields("away", Json.fields("server", "https://anywhere.tbrkr.co")));
                    sLink.onSettingsChanged();
                    waitCondition(() -> relayA.offCount.get() >= 1 && !sInbox.boxSnapshot().pendingOff, 5000,
                            "C2 server change: sent off to old server and finished");
                    eq("off", sInbox.state(), "C2 server change: state is off");
                    eq(0, sInbox.linkCount(), "C2 server change: links cleared");
                    check(sInbox.boxSnapshot().pass == null && sInbox.currentPlan() == null, "C2 server change: pass and plan cleared");
                } finally {
                    sLink.close();
                    sInbox.close();
                }
            }
        }

        // ---- C4: paid_through is ONLY the paid date (pass.paid, create.paid_through, plan.paid), NEVER plan.through!
        {
            Fake f = new Fake();
            long now = 1798500000L;
            long exp35 = now + 35L * 86400L;
            long paid365 = now + 365L * 86400L;
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, () -> true, () -> "TV", false);
            inbox.acceptPass(makeTestPass("prod", sub, "yearly", paid365, now - 60, exp35), makeTestTicket());
            eq(paid365, ((Number) inbox.companionSummary().get("paid_through")).longValue(), "C4: initial paid_through from pass.paid");
            eq(exp35, inbox.currentPlan().end, "C4: plan.end from pass.exp");

            // Server sends plan frame with through only (no paid) -> paid_through MUST stay paid365, not exp35!
            inbox.onServerPlan(sub, now - 60, exp35 + 1000L, 0L);
            eq(exp35 + 1000L, inbox.currentPlan().end, "C4: through updates plan.end");
            eq(paid365, ((Number) inbox.companionSummary().get("paid_through")).longValue(), "C4: through never overwrites paid_through");

            // Server sends plan frame with newer iat, through = +70d, paid = +730d -> plan.end=+70d, paid_through=+730d!
            long exp70 = now + 70L * 86400L;
            long paid730 = now + 730L * 86400L;
            inbox.onServerPlan(sub, now, exp70, paid730);
            eq(exp70, inbox.currentPlan().end, "C4: renewed plan.end uses through");
            eq(paid730, ((Number) inbox.companionSummary().get("paid_through")).longValue(), "C4: renewed paid_through uses plan.paid");

            // create paid_through updates paid_through!
            inbox.setEnabled(true);
            long paidCreate = now + 400L * 86400L;
            inbox.setBox(inbox.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), paidCreate);
            eq(paidCreate, ((Number) inbox.companionSummary().get("paid_through")).longValue(), "C4: create paid_through sets paidThrough");

            // plan == null branch: onServerPlan without paid leaves paid_through null (never sets it to through!).
            AwayInbox freshInbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, () -> true, () -> "TV", false);
            freshInbox.onServerPlan(sub, now - 60, exp35, 0L);
            eq(exp35, freshInbox.currentPlan().end, "C4: plan==null sets plan.end from through");
            eq(null, freshInbox.companionSummary().get("paid_through"), "C4: plan==null without paid leaves paid_through null");
        }

        // ---- C3: Daily check while plan is ended: 24h -> exactly 1 connect -> ended -> close -> 24h -> plan -> stays open & on!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            AtomicLong clockSec = new AtomicLong(1798500000L);
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            String[] saved = {null};
            AwayInbox.Store memStore = new AwayInbox.Store() {
                @Override public String load() { return saved[0]; }
                @Override public void save(String json) { saved[0] = json; }
            };
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, memStore, clockSec::get, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, clockSec::get, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                long t0 = clockSec.get();
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", t0 + 30L * 86400L, t0 - 60, t0 + 30L * 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.socketCount.get() == 1 && relay.activeSockets.get() == 1, 5000, "C3: initial connect");

                // Server sends ended -> TV closes line, state is ended.
                relay.onConnectFrames.set(List.of(Json.fields("t", "ended", "sub", sub, "iat", t0 - 60)));
                relay.sendToLatest(Json.fields("t", "ended", "sub", sub, "iat", t0 - 60));
                waitCondition(() -> "ended".equals(inbox.state()) && relay.activeSockets.get() == 0, 5000, "C3: closed on ended");
                eq(1, relay.socketCount.get(), "C3: still 1 connect after ended");

                // 23h59m59s later: tick must NOT reconnect.
                clockSec.set(t0 + 86399L);
                inbox.tick();
                Thread.sleep(150);
                eq(1, relay.socketCount.get(), "C3: no connect before 24h");

                // Exactly 24h later: tick triggers EXACTLY ONE connect, reads ended, closes!
                clockSec.set(t0 + 86400L);
                inbox.tick();
                waitCondition(() -> relay.socketCount.get() == 2 && relay.activeSockets.get() == 0, 5000, "C3: 1st daily check connected, read ended, closed");
                Thread.sleep(150);
                eq(2, relay.socketCount.get(), "C3: exactly one connect at 24h (did not spin)");
                eq("ended", inbox.state(), "C3: still ended after ended reply");

                // 23h59m59s after first daily check: still no connect.
                clockSec.set(t0 + 86400L + 86399L);
                inbox.tick();
                Thread.sleep(150);
                eq(2, relay.socketCount.get(), "C3: no connect before second 24h");

                // Second 24h later: server replies with plan {sub, iat, through, paid} -> stays open & on!
                long t2 = t0 + 2L * 86400L;
                long newThrough = t2 + 35L * 86400L;
                long newPaid = t2 + 365L * 86400L;
                relay.onConnectFrames.set(List.of(Json.fields("t", "plan", "sub", sub, "iat", t2,
                        "through", newThrough, "paid", newPaid)));
                clockSec.set(t2);
                inbox.tick();
                waitCondition(() -> relay.socketCount.get() == 3 && "on".equals(inbox.state()), 5000, "C3: 2nd daily check got plan and returned to on");
                Thread.sleep(150);
                eq(1, relay.activeSockets.get(), "C3: line stays open after plan frame");
                eq(newPaid, ((Number) inbox.companionSummary().get("paid_through")).longValue(), "C3+C4: plan frame updated paid_through from paid");
                eq(newThrough, inbox.currentPlan().end, "C3+C4: plan frame updated plan.end from through");

                // Handing over a new pass while ended opens immediately without waiting 24h!
                relay.onConnectFrames.set(List.of(Json.fields("t", "plan", "sub", sub, "iat", t2 + 10,
                        "through", t2 + 40L * 86400L, "paid", newPaid)));
                relay.sendToLatest(Json.fields("t", "ended", "sub", sub, "iat", t2));
                waitCondition(() -> "ended".equals(inbox.state()) && relay.activeSockets.get() == 0, 5000, "C3: ended again");
                inbox.acceptPass(makeTestPass("prod", sub, "yearly", newPaid, t2 + 10, t2 + 40L * 86400L), makeTestTicket());
                waitCondition(() -> relay.socketCount.get() == 4 && "on".equals(inbox.state()), 5000, "C3: new pass opens line immediately");
            } finally {
                link.close();
                inbox.close();
            }
        }

        // ---- C5: Stored pass exp behind clock -> never calls create, shows ended, keeps box_id/box_key/links;
        // next pass from phone calls create with the SAME box_id, box_key_hash, and links!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            AtomicLong clockSec = new AtomicLong(1798500000L);
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            String[] saved = {null};
            AwayInbox.Store memStore = new AwayInbox.Store() {
                @Override public String load() { return saved[0]; }
                @Override public void save(String json) { saved[0] = json; }
            };
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, memStore, clockSec::get, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, clockSec::get, null);
            inbox.setSender(link);
            f.api.attachAway(inbox, link);
            inbox.start();
            link.start();
            String savedBoxId;
            String savedBoxKeyHash;
            String savedLinkId;
            try {
                long t0 = clockSec.get();
                // Initial connect: server sends a renewed plan frame extending plan.end beyond the stored pass's exp.
                inbox.acceptPass(makeTestPass("prod", sub, "yearly", t0 + 365L * 86400L, t0 - 60, t0 + 35L * 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.socketCount.get() == 1 && relay.activeSockets.get() == 1, 5000, "C5: initial connect");
                inbox.onServerPlan(sub, t0 - 60, t0 + 120L * 86400L, t0 + 365L * 86400L);
                String phoneTok = pairPhone(f, "PhoneC5", "sender");
                Map<String, Object> linkRes = ok(f.request("POST", "/v1/companion/away/link", bearer(phoneTok), "{}"));
                savedLinkId = (String) linkRes.get("link");
                savedBoxId = inbox.boxSnapshot().boxId;
                savedBoxKeyHash = AwaySeal.hashOf(inbox.boxSnapshot().boxKey);
                inbox.waitIdle(2000);
            } finally {
                link.close();
                inbox.close();
            }

            // Simulate 40 days later: stored pass exp (+35d) has passed even though plan.end (+120d) has not,
            // and the socket answers 404 (box gone). TV must NOT call create with the expired pass!
            clockSec.addAndGet(40L * 86400L);
            relay.socket404.set(true);
            int createsBefore = relay.createCount.get();
            relay.creates.clear();

            AwayInbox inbox2 = new AwayInbox(f.cards, f.auth, memStore, clockSec::get, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link2 = new AwayLink(inbox2, f.settings::away, clockSec::get, null);
            inbox2.setSender(link2);
            f.api.attachAway(inbox2, link2);
            inbox2.start();
            link2.start();
            try {
                // Socket gets 404 -> box becomes null with expired stored pass -> must NOT call create and must show ended!
                waitCondition(() -> "ended".equals(inbox2.state()) && inbox2.boxSnapshot().box == null, 5000,
                        "C5: 404 with expired stored pass transitions to ended");
                Thread.sleep(200);
                eq(createsBefore, relay.createCount.get(), "C5: expired stored pass must NOT call create");
                eq("ended", inbox2.state(), "C5: reports ended (not unavailable) when stored pass is expired");
                eq(savedBoxId, inbox2.boxSnapshot().boxId, "C5: keeps box_id");
                eq(savedBoxKeyHash, AwaySeal.hashOf(inbox2.boxSnapshot().boxKey), "C5: keeps box_key");
                eq(1, inbox2.boxSnapshot().links.size(), "C5: keeps links");

                // Phone sends a fresh pass -> calls create with the EXACT SAME box_id, box_key_hash, and links!
                relay.socket404.set(false);
                long now2 = clockSec.get();
                String mgr = pairPhone(f, "MgrC5", "manager");
                ok(f.request("POST", "/v1/companion/away/pass", bearer(mgr),
                        Json.stringify(Json.fields("pass", makeTestPass("prod", sub, "yearly", now2 + 365L * 86400L, now2 - 10, now2 + 35L * 86400L),
                                "ticket", makeTestTicket()))));
                Map<String, Object> recreated = relay.creates.poll(5, TimeUnit.SECONDS);
                check(recreated != null, "C5: new pass triggered create");
                eq(savedBoxId, recreated.get("box_id"), "C5: create reused same box_id");
                eq(savedBoxKeyHash, recreated.get("box_key_hash"), "C5: create reused same box_key_hash");
                List<Map<String, Object>> sentLinks = (List<Map<String, Object>>) recreated.get("links");
                eq(1, sentLinks.size(), "C5: create included kept link");
                eq(savedLinkId, sentLinks.get(0).get("link"), "C5: create kept exact link id");
            } finally {
                link2.close();
                inbox2.close();
            }
        }

        // ---- C6: All four orders + restart of Herald in EACH!
        // Order 1: Turned off while create has no answer (+ restart) -> repeats create with same box_id/key, then off -> off_done!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            String[] saved = {null};
            AwayInbox.Store memStore = new AwayInbox.Store() {
                @Override public String load() { return saved[0]; }
                @Override public void save(String json) { saved[0] = json; }
            };
            relay.failCreateIo.set(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, memStore, () -> now, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> now, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            String firstBoxId;
            String firstKeyHash;
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                Map<String, Object> firstCreate = relay.creates.poll(5, TimeUnit.SECONDS);
                check(firstCreate != null, "C6-1: first create arrived (and lost answer)");
                firstBoxId = (String) firstCreate.get("box_id");
                firstKeyHash = (String) firstCreate.get("box_key_hash");
                // Turn off while create has no answer!
                inbox.setEnabled(false);
                AwayInbox.BoxSnapshot snap = inbox.boxSnapshot();
                check(snap.pendingOff && snap.createStarted, "C6-1: pendingOff and createStarted persisted");
                eq(firstBoxId, snap.boxId, "C6-1: boxId kept after turning off with unanswered create");
            } finally {
                link.close();
                inbox.close();
            }

            // Restart Herald in this state; now let create succeed!
            relay.creates.clear();
            relay.failCreateIo.set(false);
            AwayInbox inboxR = new AwayInbox(f.cards, f.auth, memStore, () -> now, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink linkR = new AwayLink(inboxR, f.settings::away, () -> now, null);
            inboxR.setSender(linkR);
            inboxR.start();
            linkR.start();
            try {
                Map<String, Object> retryCreate = relay.creates.poll(5, TimeUnit.SECONDS);
                check(retryCreate != null, "C6-1: repeated create after restart");
                eq(firstBoxId, retryCreate.get("box_id"), "C6-1: repeated create used same box_id");
                eq(firstKeyHash, retryCreate.get("box_key_hash"), "C6-1: repeated create used same box_key_hash");
                waitCondition(() -> relay.offCount.get() >= 1 && !inboxR.boxSnapshot().pendingOff && inboxR.boxSnapshot().boxId == null,
                        5000, "C6-1: sent off, got off_done, cleared box_id");
            } finally {
                linkR.close();
                inboxR.close();
            }
        }

        // Order 2: Turned on again while off waits (+ restart) -> finishes old off FIRST, then makes NEW box_id!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            String[] saved = {null};
            AwayInbox.Store memStore = new AwayInbox.Store() {
                @Override public String load() { return saved[0]; }
                @Override public void save(String json) { saved[0] = json; }
            };
            relay.holdOffDone.set(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, memStore, () -> now, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> now, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            String oldBoxId;
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                Map<String, Object> firstCreate = relay.creates.poll(5, TimeUnit.SECONDS);
                check(firstCreate != null, "C6-2: initial create");
                oldBoxId = (String) firstCreate.get("box_id");
                waitCondition(() -> relay.socketCount.get() == 1, 5000, "C6-2: initial socket");
                // Turn off -> off sent, held (no off_done yet).
                inbox.setEnabled(false);
                waitCondition(() -> relay.offCount.get() == 1, 5000, "C6-2: off sent and waiting");
                // Turn back ON while off waits!
                inbox.setEnabled(true);
                check(inbox.boxSnapshot().pendingOff, "C6-2: pendingOff stays true while off waits");
                eq(oldBoxId, inbox.boxSnapshot().boxId, "C6-2: keeps old box_id until off_done");
                eq(1, relay.createCount.get(), "C6-2: no new create before off_done");
            } finally {
                link.close();
                inbox.close();
            }

            // Restart Herald while enabled=true && pendingOff=true; still holds off_done, then releases it!
            relay.creates.clear();
            AwayInbox inboxR = new AwayInbox(f.cards, f.auth, memStore, () -> now, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink linkR = new AwayLink(inboxR, f.settings::away, () -> now, null);
            inboxR.setSender(linkR);
            inboxR.start();
            linkR.start();
            try {
                waitCondition(() -> relay.offCount.get() >= 2, 5000, "C6-2: after restart, sent off for old box first");
                eq(1, relay.createCount.get(), "C6-2: still zero new creates before old off_done");
                // Now answer off_done -> TV creates a BRAND NEW box_id!
                relay.holdOffDone.set(false);
                relay.sendToLatest(Json.fields("t", "off_done"));
                Map<String, Object> secondCreate = relay.creates.poll(5, TimeUnit.SECONDS);
                check(secondCreate != null, "C6-2: new create arrived after off_done");
                String newBoxId = (String) secondCreate.get("box_id");
                check(!oldBoxId.equals(newBoxId), "C6-2: new box_id differs from old box_id");
                waitCondition(() -> !inboxR.boxSnapshot().pendingOff && "on".equals(inboxR.state()) && relay.activeSockets.get() == 1,
                        5000, "C6-2: new box connected and on");
            } finally {
                linkR.close();
                inboxR.close();
            }
        }

        // Order 3: 404 on socket while off waits (+ restart) -> off is done, ZERO create calls follow!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            String[] saved = {null};
            AwayInbox.Store memStore = new AwayInbox.Store() {
                @Override public String load() { return saved[0]; }
                @Override public void save(String json) { saved[0] = json; }
            };
            relay.holdOffDone.set(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, memStore, () -> now, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> now, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.socketCount.get() == 1, 5000, "C6-3: initial socket");
                inbox.setEnabled(false);
                waitCondition(() -> relay.offCount.get() == 1, 5000, "C6-3: off waiting");
            } finally {
                link.close();
                inbox.close();
            }

            // Restart with socket returning 404!
            int createsBefore = relay.createCount.get();
            relay.socket404.set(true);
            AwayInbox inboxR = new AwayInbox(f.cards, f.auth, memStore, () -> now, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink linkR = new AwayLink(inboxR, f.settings::away, () -> now, null);
            inboxR.setSender(linkR);
            inboxR.start();
            linkR.start();
            try {
                waitCondition(() -> !inboxR.boxSnapshot().pendingOff && inboxR.boxSnapshot().boxId == null && !linkR.running(),
                        5000, "C6-3: 404 on socket finished off and stopped link");
                Thread.sleep(150);
                eq(createsBefore, relay.createCount.get(), "C6-3: no create follows 404 while off waits");
            } finally {
                linkR.close();
                inboxR.close();
            }
        }

        // Order 4: 404 on socket while enabled=true && pendingOff=true (+ restart) -> old off done, creates NEW box_id!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            String[] saved = {null};
            AwayInbox.Store memStore = new AwayInbox.Store() {
                @Override public String load() { return saved[0]; }
                @Override public void save(String json) { saved[0] = json; }
            };
            relay.holdOffDone.set(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, memStore, () -> now, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> now, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            String oldBoxId;
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                Map<String, Object> first = relay.creates.poll(5, TimeUnit.SECONDS);
                oldBoxId = (String) first.get("box_id");
                waitCondition(() -> relay.socketCount.get() == 1, 5000, "C6-4: initial socket");
                inbox.setEnabled(false);
                waitCondition(() -> relay.offCount.get() == 1, 5000, "C6-4: off waiting");
                inbox.setEnabled(true);
            } finally {
                link.close();
                inbox.close();
            }

            // Restart: first socket (for old box) returns 404 -> finishes old off -> creates NEW box_id!
            relay.creates.clear();
            relay.socket404.set(true);
            AwayInbox inboxR = new AwayInbox(f.cards, f.auth, memStore, () -> now, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink linkR = new AwayLink(inboxR, f.settings::away, () -> now, null);
            inboxR.setSender(linkR);
            inboxR.start();
            linkR.start();
            try {
                Map<String, Object> newCreate = relay.creates.poll(5, TimeUnit.SECONDS);
                check(newCreate != null, "C6-4: 404 finished old off and created new box");
                check(!oldBoxId.equals(newCreate.get("box_id")), "C6-4: created fresh box_id after 404 on old box");
                relay.socket404.set(false);
                waitCondition(() -> relay.activeSockets.get() == 1 && "on".equals(inboxR.state()), 5000, "C6-4: connected on new box");
            } finally {
                linkR.close();
                inboxR.close();
            }
        }

        pass("away server design C1-C6: pass exp/ECDSA/keys/server-change, daily ended check, paid_through, expired-pass create guard, and C6 off/create/restart orders verified");
    }

    // ---- Independent review findings: A1, B1-B13, C-later, M07, M15

    @SuppressWarnings("unchecked")
    private static void awayReviewFixes() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        String validTag = AwaySeal.toBase64Url(new byte[16]);

        // A1: Settings.put with real persistSettings -> awayLink.onSettingsChanged() MUST NOT deadlock with synchronized (board)
        // when dormant OR when active!
        for (boolean activeCase : new boolean[]{false, true}) {
            Fake f = new Fake();
            AwayLink[] linkRef = new AwayLink[1];
            Settings wiredSettings = new Settings("TV", null, json -> {
                if (linkRef[0] != null) linkRef[0].onSettingsChanged();
            }, f.events);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> f.now / 1000L, () -> true, wiredSettings::name,
                    () -> AwayLink.serverFrom(wiredSettings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, wiredSettings::away, () -> f.now / 1000L, null);
            linkRef[0] = link;
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                if (activeCase) {
                    wiredSettings.put(Json.fields("away", Json.fields("server", "http://127.0.0.1:1")));
                    inbox.waitIdle(2000);
                    inbox.acceptPass(makeTestPass("prod", sub, "monthly", f.now / 1000L + 86400L,
                            f.now / 1000L - 60, f.now / 1000L + 86400L), makeTestTicket());
                    inbox.setEnabled(true);
                }
                CountDownLatch boardLocked = new CountDownLatch(1);
                CountDownLatch putEntered = new CountDownLatch(1);
                CountDownLatch releaseBoard = new CountDownLatch(1);
                AtomicBoolean putDoneWhileBoardHeld = new AtomicBoolean(false);
                Throwable[] err = new Throwable[1];
                Thread renderThread = new Thread(() -> {
                    synchronized (f.cards) {
                        boardLocked.countDown();
                        try { putEntered.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        // Simulate Overlay.render() reading Settings while holding CardBoard!
                        wiredSettings.name();
                        try { releaseBoard.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    }
                }, "test-a1-render");
                Thread settingsThread = new Thread(() -> {
                    try {
                        check(boardLocked.await(2, TimeUnit.SECONDS), "A1: board locked");
                        putEntered.countDown();
                        wiredSettings.put(Json.fields("device", Json.fields("name", "Living Room")));
                        putDoneWhileBoardHeld.set(true);
                    } catch (Throwable t) {
                        err[0] = t;
                    }
                }, "test-a1-settings-put");
                renderThread.start();
                settingsThread.start();
                settingsThread.join(2000);
                ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
                long[] deadlocked = tmx.findDeadlockedThreads();
                releaseBoard.countDown();
                renderThread.join(2000);
                eq(null, deadlocked, "A1: zero deadlocked threads (active=" + activeCase + ")");
                eq(null, err[0], "A1: settings.put had no error (active=" + activeCase + ")");
                check(putDoneWhileBoardHeld.get(), "A1: settings.put returned cleanly while CardBoard was held (active=" + activeCase + ")");
                if (!activeCase) {
                    check(!inbox.workerRunning() && !link.running(), "A1: dormant settings.put started no threads");
                }
            } finally {
                link.close();
                inbox.close();
            }
        }

        // B1: board and linkGate must NEVER deadlock when clock ends plan while two phones call requestLink.
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            AtomicLong clockSec = new AtomicLong(1798500000L);
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            relay.holdLinked.set(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, clockSec::get, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, null, clockSec::get, null, 30, 800L);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                long t0 = clockSec.get();
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", t0 + 100L, t0 - 60, t0 + 100L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.activeSockets.get() == 1, 5000, "B1: connected");
                String p1 = f.auth.authorize("Bearer " + pairPhone(f, "B1-1", "sender")).opaqueId();
                String p2 = f.auth.authorize("Bearer " + pairPhone(f, "B1-2", "sender")).opaqueId();
                Thread t1 = new Thread(() -> { try { link.requestLink(p1); } catch (Api.Failure ignored) {} }, "test-b1-p1");
                Thread t2 = new Thread(() -> { try { link.requestLink(p2); } catch (Api.Failure ignored) {} }, "test-b1-p2");
                t1.start();
                waitCondition(() -> relay.frames.stream().anyMatch(m -> "link".equals(m.get("t"))), 3000, "B1: p1 link sent");
                t2.start();
                Thread.sleep(60);
                // Advance clock past plan.end while p1 holds linkOpInFlight and p2 waits on linkGate!
                clockSec.set(t0 + 200L);
                inbox.tick();
                t1.join(3000);
                t2.join(3000);
                eq(null, ManagementFactory.getThreadMXBean().findDeadlockedThreads(), "B1: no deadlock between board and linkGate");
                check(!t1.isAlive() && !t2.isAlive(), "B1: both requestLink threads completed cleanly");
            } finally {
                link.close();
                inbox.close();
            }
        }

        // B2: Bad box (newline / wrong len), null link on unlinked/linked, bad chunked hex, and corrupt/partial away.json!
        {
            check(!AwaySeal.validBox("abcdef", "abcdef.bad\r\n"), "B2: newline box refused");
            check(!AwaySeal.validBox("abcdef", "abcdef.short"), "B2: short box tag refused");
            check(!AwaySeal.validBox("abcdef", "other." + validTag), "B2: foreign box_id prefix refused");
            check(AwaySeal.validBox("abcdef", "abcdef." + validTag), "B2: exact 22-char base64url box accepted");

            // Corrupt and partially-corrupt away.json files must never crash start().
            Fake f = new Fake();
            AtomicBoolean putAsideCalled = new AtomicBoolean();
            AwayInbox corruptInbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return "{not valid json!!!"; }
                @Override public void save(String json) {}
                @Override public void putAside() { putAsideCalled.set(true); }
            }, () -> 1798500000L, () -> true, () -> "TV", false);
            corruptInbox.start();
            check(putAsideCalled.get(), "B2: unreadable/corrupt away.json put aside");
            eq("off", corruptInbox.state(), "B2: corrupt store starts empty");

            // Partially broken away.json: bad box with newline + bad control + bad link id dropped; valid plan kept!
            String goodLink = AwaySeal.randomBase64Url(8);
            String goodKey = AwaySeal.randomBase64Url(32);
            String partialJson = Json.stringify(Json.fields(
                    "v", 1,
                    "enabled", true,
                    "box_id", "box1234567890123456789",
                    "box_key", AwaySeal.randomBase64Url(32),
                    "box", "box1234567890123456789.bad\r\nline",
                    "plan", Json.fields("sub", sub, "iat", 1798499900L, "end", 1798600000L),
                    "paid_through", 1798600000L,
                    "controls", List.of(
                            Json.fields("t", "unlink", "link", "not-11"),
                            Json.fields("t", "unlink", "link", goodLink)),
                    "links", List.of(
                            Json.fields("id", "bad", "owner", "o1", "key", goodKey, "secret_hash", "h", "top", 0, "seq", 0, "entries", List.of()))));
            String[] savedPartial = {partialJson};
            AwayInbox partialInbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return savedPartial[0]; }
                @Override public void save(String json) { savedPartial[0] = json; }
            }, () -> 1798500000L, () -> true, () -> "TV", false);
            partialInbox.start();
            eq(null, partialInbox.boxSnapshot().box, "B2: invalid box with newline dropped on load");
            eq(List.of(goodLink), partialInbox.pendingUnlinks(), "B2: valid unlink kept while invalid control dropped");
            eq(0, partialInbox.linkCount(), "B2: invalid link id dropped on load");
            check(partialInbox.currentPlan() != null, "B2: valid plan preserved on partial load");
        }
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            relay.badChunkCreate.set(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> now, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.createCount.get() >= 1, 5000, "B2: bad chunk create hit");
                check(link.running(), "B2: link thread survived bad chunked hex size");
                // Now return a box with a newline -> must be rejected and NOT stored!
                relay.badChunkCreate.set(false);
                relay.overrideBoxResponse.set("evil.bad\r\nheader");
                // Force wake after bad box by sending valid box on next round? Test setBox directly + verify link survives null unlinked!
                inbox.setBox("evil.bad\r\nheader", now + 86400L);
                eq(null, inbox.boxSnapshot().box, "B2: setBox refuses box with newline");
                relay.overrideBoxResponse.set(null);
                // Re-enable cleanly against valid relay to test {"t":"unlinked"} without link field!
            } finally {
                link.close();
                inbox.close();
            }
        }
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> now, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.activeSockets.get() == 1, 5000, "B2-ws: connected");
                inbox.onLeft(AwaySeal.randomBase64Url(8));
                inbox.onUnlinked(null);
                inbox.onLinked(null);
                relay.sendToLatest(Json.fields("t", "unlinked")); // missing link!
                relay.sendToLatest(Json.fields("t", "linked"));   // missing link!
                Thread.sleep(150);
                check(link.running() && relay.activeSockets.get() == 1, "B2: link thread survived unlinked/linked without link field");
            } finally {
                link.close();
                inbox.close();
            }
        }
        // B2-worker: RuntimeException inside inbox workerLoop is logged (class name only) and worker keeps running!
        {
            Fake f = new Fake();
            long now = 1798500000L;
            List<String> logs = java.util.Collections.synchronizedList(new ArrayList<>());
            AtomicInteger calls = new AtomicInteger();
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, () -> true, () -> "TV", () -> "http://127.0.0.1", AwayKeys::forServer, logs::add, true);
            inbox.setRunner((client, method, path, body, exp) -> {
                if (calls.incrementAndGet() == 1) throw new IllegalStateException("boom");
                return null;
            });
            inbox.start();
            try {
                String tok = pairPhone(f, "B2-worker-phone", "sender");
                Auth.Client cli = f.auth.authorize("Bearer " + tok);
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                String lid = AwaySeal.randomBase64Url(8);
                inbox.addTestLink(lid, cli.opaqueId(), AwaySeal.randomBase64Url(32), "sh", inbox.boxSnapshot().boxId);
                inbox.testMessage(lid, "b2000000000000000000000000000001", 1, now + 3600L, null,
                        new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "First")));
                inbox.onScreenOn();
                waitCondition(() -> logs.stream().anyMatch(s -> s.contains("IllegalStateException")), 3000,
                        "B2-worker: RuntimeException logged by class name");
                inbox.testMessage(lid, "b2000000000000000000000000000002", 2, now + 3600L, null,
                        new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Second")));
                inbox.onScreenOn();
                waitCondition(() -> calls.get() >= 2, 3000, "B2-worker: worker thread stayed alive after RuntimeException");
            } finally {
                inbox.close();
            }
        }

        // B3: Socket 404 after create 200 backs off after the 2nd consecutive 404 (no tight create storm!).
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            relay.socket404.set(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> now, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.socketCount.get() >= 2, 5000, "B3: first two 404s occurred");
                Thread.sleep(600);
                check(relay.createCount.get() <= 3, "B3: repeated 404 backed off instead of storming create (saw " + relay.createCount.get() + ")");
                eq("unavailable", inbox.state(), "B3: state unavailable while backing off on repeated 404");
            } finally {
                link.close();
                inbox.close();
            }
        }

        // B4: Server accepts upgrade and closes immediately -> attempt does NOT reset to 0 (2nd backoff > 5s!).
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            relay.closeImmediatelyAfterUpgrade.set(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> now, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.socketCount.get() == 1, 5000, "B4: 1st connect");
                long t1 = System.currentTimeMillis();
                waitCondition(() -> relay.socketCount.get() == 2, 9000, "B4: 2nd connect after ~5s backoff");
                long t2 = System.currentTimeMillis();
                // 3rd connect must wait ~10s (attempt=1), NOT ~5s (attempt=0)! Wait 7s and verify STILL 2!
                Thread.sleep(7000);
                eq(2, relay.socketCount.get(), "B4: backoff increased instead of resetting on immediate close (gap1=" + (t2 - t1) + "ms)");
            } finally {
                link.close();
                inbox.close();
            }
        }

        // B5: left ignores non-11-char base64url, deduplicates per link, and caps pending unlinks at 32.
        {
            Fake f = new Fake();
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> 1798500000L, () -> true, () -> "TV", false);
            for (String junk : List.of("", "short", "waytoolonglinkid", "bad+chars/=", "has space!!")) {
                inbox.onLeft(junk);
            }
            eq(0, inbox.pendingUnlinks().size(), "B5: non-11-char base64url left frames ignored");
            String dupLink = AwaySeal.randomBase64Url(8);
            for (int i = 0; i < 10; i++) inbox.onLeft(dupLink);
            eq(List.of(dupLink), inbox.pendingUnlinks(), "B5: duplicate left queued once");
            for (int i = 0; i < 50; i++) inbox.onLeft(AwaySeal.randomBase64Url(8));
            eq(32, inbox.pendingUnlinks().size(), "B5: pending unlinks capped at 32");
        }

        // B6: Clock passes plan.end with nothing pending -> open WebSocket line closes immediately!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            AtomicLong clockSec = new AtomicLong(1798500000L);
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, clockSec::get, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, clockSec::get, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                long t0 = clockSec.get();
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", t0 + 300L, t0 - 60, t0 + 300L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.activeSockets.get() == 1, 5000, "B6: connected");
                // Send plan frame so pendingPass is cleared and nothing is pending.
                relay.sendToLatest(Json.fields("t", "plan", "sub", sub, "iat", t0 - 60, "through", t0 + 300L, "paid", t0 + 300L));
                waitCondition(() -> !inbox.hasPendingWork(), 3000, "B6: pending pass cleared");
                // Advance clock past plan.end -> tick() must close the open line!
                clockSec.set(t0 + 400L);
                inbox.tick();
                waitCondition(() -> "ended".equals(inbox.state()) && relay.activeSockets.get() == 0, 5000,
                        "B6: open line closed when plan ended on TV clock");
            } finally {
                link.close();
                inbox.close();
            }
        }

        // B7: retry/retry-after capped at 24h, sets state unavailable, and survives spurious wake-ups!
        {
            eq(86_400_000L, AwayLink.capRetryMs(999_999_999L), "B7: retry capped at 24h");
            eq(86400, AwaySocket.parseRetryAfter("999999999999"), "B7: Retry-After header capped at 24h");
        }
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> now, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.socketCount.get() == 1 && relay.activeSockets.get() == 1, 5000, "B7: connected");
                relay.sendToLatest(Json.fields("t", "retry", "after", 2));
                waitCondition(() -> relay.activeSockets.get() == 0 && "unavailable".equals(inbox.state()), 5000,
                        "B7: retry frame closed socket and set state unavailable");
                // Fire 5 spurious wake-ups (settings changes, wakeLink, renewed pass) inside the 2s window -> ZERO reconnects!
                for (int i = 0; i < 5; i++) {
                    link.onSettingsChanged();
                    link.wakeLink();
                    Thread.sleep(100);
                }
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 30, now + 86400L), makeTestTicket());
                Thread.sleep(200);
                eq(1, relay.socketCount.get(), "B7: spurious wake-ups did not break retry deadline");
                // After the 2s deadline passes, reconnect happens cleanly!
                waitCondition(() -> relay.socketCount.get() == 2, 5000, "B7: reconnected after retry deadline");
            } finally {
                link.close();
                inbox.close();
            }
        }

        // B8 & B9: Stalled peer that stops reading -> closeImmediate() and close() return immediately without blocking!
        try (ServerSocket stalledServer = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            Socket[] peerRef = new Socket[1];
            CountDownLatch upgraded = new CountDownLatch(1);
            Thread srv = new Thread(() -> {
                try {
                    Socket p = stalledServer.accept();
                    peerRef[0] = p;
                    p.setReceiveBufferSize(4096);
                    BufferedInputStream in = new BufferedInputStream(p.getInputStream());
                    OutputStream out = p.getOutputStream();
                    String key = "";
                    for (String line; !(line = readTestLine(in)).isEmpty(); ) {
                        if (line.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) {
                            key = line.substring(line.indexOf(':') + 1).trim();
                        }
                    }
                    out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                            + AwaySocket.accepts(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    upgraded.countDown();
                    // Deliberately STOP reading forever so client's TCP send buffer fills and blocks write()!
                    Thread.sleep(10_000);
                } catch (Exception ignored) {}
            }, "test-b8-stalled");
            srv.setDaemon(true);
            srv.start();

            AwaySocket sock = AwaySocket.openPlain("ws://127.0.0.1:" + stalledServer.getLocalPort() + "/v1/socket",
                    "Herald box key", 30);
            check(upgraded.await(3, TimeUnit.SECONDS), "B8: upgraded");
            String bigMsg = "x".repeat(60_000);
            CountDownLatch writerBlocked = new CountDownLatch(1);
            Thread writer = new Thread(() -> {
                try {
                    for (int i = 0; i < 400; i++) {
                        if (i == 2) writerBlocked.countDown();
                        sock.send(bigMsg);
                    }
                } catch (IOException ignored) {}
            }, "test-b8-writer");
            writer.setDaemon(true);
            writer.start();
            check(writerBlocked.await(3, TimeUnit.SECONDS), "B8: writer sending");
            Thread.sleep(150); // let kernel buffer fill so writer blocks inside writeLock!
            long startMs = System.currentTimeMillis();
            sock.closeImmediate();
            long elapsedMs = System.currentTimeMillis() - startMs;
            check(elapsedMs < 500, "B8/B9: closeImmediate returned immediately despite stalled writer (" + elapsedMs + "ms)");
            writer.join(2000);
            check(!writer.isAlive(), "B8: closeImmediate unblocked stalled writer");
            if (peerRef[0] != null) try { peerRef[0].close(); } catch (IOException ignored) {}
        }

        // B10 & B11: link persisted on disk with held-back crash-recovery unlink (sent on restart),
        // AND after lost linked, next link NEVER overtakes unlink of lost one!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            String[] saved = {null};
            AwayInbox.Store memStore = new AwayInbox.Store() {
                @Override public String load() { return saved[0]; }
                @Override public void save(String json) { saved[0] = json; }
            };
            relay.holdLinked.set(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, memStore, () -> now, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, null, () -> now, null, 30, 500L);
            inbox.setSender(link);
            inbox.start();
            link.start();
            String orphanedLinkId;
            String[] midFlightJson = {null};
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.activeSockets.get() == 1, 5000, "B10: connected");
                String p1 = f.auth.authorize("Bearer " + pairPhone(f, "B10-1", "sender")).opaqueId();
                Thread req = new Thread(() -> { try { link.requestLink(p1); } catch (Api.Failure ignored) {} });
                req.start();
                waitCondition(() -> relay.frames.stream().anyMatch(m -> "link".equals(m.get("t"))), 3000, "B10: link frame sent");
                // Snapshot away.json while link is still in flight (before abort/timeout)!
                midFlightJson[0] = saved[0];
                check(midFlightJson[0] != null && midFlightJson[0].contains("\"hold\":true"), "B10: held-back crash-recovery unlink persisted on disk");
                Map<String, Object> firstLinkFrame = relay.frames.stream().filter(m -> "link".equals(m.get("t"))).findFirst().get();
                orphanedLinkId = (String) firstLinkFrame.get("link");
                req.interrupt();
                req.join(2000);
            } finally {
                link.close();
                inbox.close();
            }
            // Simulate hard crash at mid-flight (restore disk snapshot taken before abortNewLink ran)!
            saved[0] = midFlightJson[0];

            // Restart Herald from mid-flight store -> held-back unlink becomes active and is sent to server!
            relay.frames.clear();
            relay.holdLinked.set(false);
            AwayInbox inboxR = new AwayInbox(f.cards, f.auth, memStore, () -> now, () -> true,
                    f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink linkR = new AwayLink(inboxR, f.settings::away, null, () -> now, null, 30, 350L);
            inboxR.setSender(linkR);
            inboxR.start();
            linkR.start();
            try {
                waitCondition(() -> relay.frames.stream().anyMatch(m -> "unlink".equals(m.get("t")) && orphanedLinkId.equals(m.get("link"))),
                        5000, "B10: restart sent crash-recovery unlink for orphaned link");
                check(relay.frames.stream().noneMatch(m -> "link".equals(m.get("t")) && orphanedLinkId.equals(m.get("link"))),
                        "B10: restart did not re-send dropped link frame");

                // B11: 10 lost links in a row -> next link NEVER overtakes unlink of the previous lost link!
                String p2 = f.auth.authorize("Bearer " + pairPhone(f, "B11-phone", "sender")).opaqueId();
                relay.frameOrder.clear();
                relay.holdLinked.set(true);
                for (int i = 0; i < 10; i++) {
                    try { linkR.requestLink(p2); throw new AssertionError("B11: expected 503"); }
                    catch (Api.Failure expected) { eq(503, expected.status, "B11: lost linked -> 503"); }
                }
                relay.holdLinked.set(false);
                Map<String, Object> okLink = linkR.requestLink(p2);
                check(okLink.get("link") instanceof String, "B11: final link succeeded after 10 lost ones");
                List<String> order = new ArrayList<>(relay.frameOrder);
                // Every lost link must be followed IMMEDIATELY by its own unlink BEFORE the next link!
                for (int i = 0; i < order.size(); i++) {
                    String item = order.get(i);
                    if (item.startsWith("link:") && i + 1 < order.size() && order.get(i + 1).startsWith("link:")) {
                        throw new AssertionError("B11: next link overtook unlink of lost link: " + order);
                    }
                }
                check(order.stream().filter(s -> s.startsWith("unlink:")).count() >= 10, "B11: all 10 lost links unlinked before next link");
            } finally {
                linkR.close();
                inboxR.close();
            }
        }

        // B12: Card held by CardBoard when plan ends on TV clock gets refused with plan_ended (NOT owner_removed!).
        {
            Fake f = new Fake();
            AtomicLong clockSec = new AtomicLong(1798500000L);
            f.now = clockSec.get() * 1000L;
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, clockSec::get, () -> true, () -> "TV", false);
            inbox.setRunner(f.api.companion::handleAway);
            f.cards.setAway(inbox);
            String tok = pairPhone(f, "B12-phone", "sender");
            Auth.Client cli = f.auth.authorize("Bearer " + tok);
            long t0 = clockSec.get();
            inbox.acceptPass(makeTestPass("prod", sub, "monthly", t0 + 100L, t0 - 60, t0 + 100L), makeTestTicket());
            inbox.setEnabled(true);
            String linkId = AwaySeal.randomBase64Url(8);
            inbox.addTestLink(linkId, cli.opaqueId(), AwaySeal.randomBase64Url(32), "sh", inbox.boxSnapshot().boxId);
            // Put card on board held (behind fullscreen local card or not yet attached).
            f.post("blocker", "title", "Full", "style", Json.fields("duration", 0, "placement", "fullscreen"));
            String msgId = "b1200000000000000000000000000001";
            inbox.testMessage(linkId, msgId, 1, t0 + 3600L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Held")));
            inbox.drain(); // dispatches to CardBoard (queued/held behind fullscreen card!)
            // Advance clock past plan.end and run CardBoard.tick() BEFORE inbox.tick()!
            clockSec.set(t0 + 200L);
            f.now = clockSec.get() * 1000L;
            f.cards.tick();
            AwayInbox.Entry snap = inbox.entrySnapshot(linkId, msgId);
            eq("refused", snap.state, "B12: held card ended as refused");
            eq("plan_ended", snap.reason, "B12: held card reports plan_ended, NOT owner_removed");
        }

        // B13: Lost wake-up / rapid off-then-on never strands the link loop asleep or exited while enabled=true!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> now, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                // B13 deterministic check: wakeLink() fired between snapshot and sleepUntilWake(DAY_MS, ep) never sleeps!
                long epBefore = link.wakeEpochForTest();
                link.wakeLink();
                long b13Start = System.currentTimeMillis();
                link.sleepUntilWake(86_400_000L, epBefore);
                check(System.currentTimeMillis() - b13Start < 200, "B13: sleepUntilWake returned immediately when wakeEpoch already moved");

                // Plan ended -> loop wants to sleep for up to a day, then a renewed pass arrives immediately!
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.activeSockets.get() == 1, 5000, "B13: initial connect");
                for (int round = 0; round < 5; round++) {
                    int before = relay.socketCount.get();
                    inbox.setEnabled(false);
                    // Re-enable immediately while runLoop is exiting / sending off_done / winding down!
                    inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 50 + round, now + 86400L), makeTestTicket());
                    inbox.setEnabled(true);
                    waitCondition(() -> relay.socketCount.get() > before && relay.activeSockets.get() == 1, 5000,
                            "B13: rapid off/on round " + round + " reconnected without losing wake");
                }
            } finally {
                link.close();
                inbox.close();
            }
        }

        // C-later checks: settings omits away on default & rejects away.enabled, onGot drops sealedOut,
        // identical plan frame causes 0 saves, requestLink caps concurrency (1/phone, 2 total), failed save rolls back!
        {
            Fake f = new Fake();
            String mgr = pairPhone(f, "MgrCLater", "manager");
            Map<String, Object> def = ok(f.request("GET", "/v1/settings", bearer(mgr), ""));
            check(!def.containsKey("away"), "C-later: default settings document has no away group");
            eq(400, f.request("PUT", "/v1/settings", bearer(mgr), Json.stringify(Json.fields("away", Json.fields("enabled", true)))).code,
                    "C-later: away.enabled rejected by settings PUT");
            Map<String, Object> custom = ok(f.request("PUT", "/v1/settings", bearer(mgr),
                    Json.stringify(Json.fields("away", Json.fields("server", "https://anywhere-staging.tbrkr.co")))));
            eq("https://anywhere-staging.tbrkr.co", ((Map<?, ?>) custom.get("away")).get("server"), "C-later: non-default server appears");
            Map<String, Object> backToDef = ok(f.request("PUT", "/v1/settings", bearer(mgr),
                    Json.stringify(Json.fields("away", Json.fields("server", AwayLink.DEFAULT_SERVER)))));
            check(!backToDef.containsKey("away"), "C-later: setting default server hides away group again");

            // onGot clears sealedOut; identical plan frame causes 0 extra saves; failed save rolls back memory!
            AtomicInteger saveCount = new AtomicInteger();
            AtomicBoolean failSaves = new AtomicBoolean();
            String[] disk = {null};
            AwayInbox.Store countedStore = new AwayInbox.Store() {
                @Override public String load() { return disk[0]; }
                @Override public void save(String json) throws IOException {
                    if (failSaves.get()) throw new IOException("disk full");
                    saveCount.incrementAndGet();
                    disk[0] = json;
                }
            };
            long now = 1798500000L;
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, countedStore, () -> now, () -> true, () -> "TV", false);
            String lid = AwaySeal.randomBase64Url(8);
            inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
            inbox.setEnabled(true);
            inbox.onServerPlan(sub, now - 60, now + 86400L, now + 86400L);
            inbox.drain();
            int savesAfterPlan = saveCount.get();
            // Repeat identical plan frame 5 times -> ZERO extra saves!
            for (int i = 0; i < 5; i++) {
                inbox.onServerPlan(sub, now - 60, now + 86400L, now + 86400L);
                inbox.drain();
            }
            eq(savesAfterPlan, saveCount.get(), "C-later: identical plan frames cause 0 extra disk saves");

            // onGot drops sealedOut!
            inbox.addTestLink(lid, "owner-got", AwaySeal.randomBase64Url(32), "sh", inbox.boxSnapshot().boxId);
            String mid = "c4000000000000000000000000000001";
            inbox.testMessage(lid, mid, 1, now + 3600L, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "hi")));
            check(inbox.entrySnapshot(lid, mid).sealedOut != null, "C-later: sealedOut present before got");
            inbox.onGot(lid, inbox.entrySnapshot(lid, mid).at);
            eq(null, inbox.entrySnapshot(lid, mid).sealedOut, "C-later: sealedOut cleared on got");

            // Failed save rolls back memory on acceptPass and setEnabled!
            failSaves.set(true);
            try {
                inbox.setEnabled(false);
                throw new AssertionError("C-later: expected 500 on failed save");
            } catch (Api.Failure expected) {
                eq(500, expected.status, "C-later: setEnabled(false) save failure -> 500");
            }
            eq("on", inbox.state(), "C-later: setEnabled(false) rolled back in memory on save failure");
            eq(1, inbox.linkCount(), "C-later: links preserved after setEnabled(false) rollback");

            long origPaid = ((Number) inbox.companionSummary().get("paid_through")).longValue();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 200000L, now - 10, now + 200000L), makeTestTicket());
                throw new AssertionError("C-later: expected 500 on failed save");
            } catch (Api.Failure expected) {
                eq(500, expected.status, "C-later: acceptPass save failure -> 500");
            }
            eq(origPaid, ((Number) inbox.companionSummary().get("paid_through")).longValue(),
                    "C-later: acceptPass rolled back in memory on save failure");
        }

        // C-later concurrency cap on requestLink: max 1 per phone, max 2 across all phones!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            relay.holdLinked.set(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, null, () -> now, null, 30, 1000L);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.activeSockets.get() == 1, 5000, "C-later-cap: connected");
                String o1 = f.auth.authorize("Bearer " + pairPhone(f, "Cap1", "sender")).opaqueId();
                String o2 = f.auth.authorize("Bearer " + pairPhone(f, "Cap2", "sender")).opaqueId();
                String o3 = f.auth.authorize("Bearer " + pairPhone(f, "Cap3", "sender")).opaqueId();
                Thread t1 = new Thread(() -> { try { link.requestLink(o1); } catch (Api.Failure ignored) {} });
                t1.start();
                waitCondition(() -> relay.frames.stream().anyMatch(m -> "link".equals(m.get("t"))), 3000, "C-later-cap: o1 in flight");
                // Same phone o1 second concurrent call -> immediate 503!
                long s1 = System.currentTimeMillis();
                try { link.requestLink(o1); throw new AssertionError("expected 503"); }
                catch (Api.Failure expected) { eq(503, expected.status, "C-later-cap: 2nd call from same phone -> immediate 503"); }
                check(System.currentTimeMillis() - s1 < 200, "C-later-cap: same-phone 503 was immediate");
                // Distinct phone o2 takes slot 2 (blocks waiting), then distinct phone o3 gets immediate 503!
                Thread t2 = new Thread(() -> { try { link.requestLink(o2); } catch (Api.Failure ignored) {} });
                t2.start();
                Thread.sleep(60);
                long s3 = System.currentTimeMillis();
                try { link.requestLink(o3); throw new AssertionError("expected 503"); }
                catch (Api.Failure expected) { eq(503, expected.status, "C-later-cap: 3rd waiting phone -> immediate 503"); }
                check(System.currentTimeMillis() - s3 < 200, "C-later-cap: 3rd-phone 503 was immediate");
                t1.join(3000);
                t2.join(3000);
            } finally {
                link.close();
                inbox.close();
            }
        }

        // M07 & M15: phone re-checked before dispatch (even if hook missed) AND zero dispatch when screen is off!
        {
            Fake f = new Fake();
            long now = 1798500000L;
            AtomicBoolean screen = new AtomicBoolean(false);
            AtomicInteger dispatchCalls = new AtomicInteger();
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, screen::get, () -> "TV", false);
            inbox.setRunner((client, method, path, body, exp) -> {
                dispatchCalls.incrementAndGet();
                return null;
            });
            // Deliberately do NOT wire f.auth.setOnRemoved (simulating phone removed before hook ran!).
            String tok = pairPhone(f, "M07-phone", "sender");
            Auth.Client cli = f.auth.authorize("Bearer " + tok);
            inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
            inbox.setEnabled(true);
            String lid = AwaySeal.randomBase64Url(8);
            inbox.addTestLink(lid, cli.opaqueId(), AwaySeal.randomBase64Url(32), "sh", inbox.boxSnapshot().boxId);
            String mid = "a7000000000000000000000000000001";
            inbox.testMessage(lid, mid, 1, now + 3600L, null, new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Test")));
            // M15: screen is OFF -> drain() must NOT call runner.dispatch!
            inbox.drain();
            eq(0, dispatchCalls.get(), "M15: screen off never dispatches waiting card to runner");
            // M07: remove phone WITHOUT hook running, turn screen ON -> drain() re-checks Auth and drops link with 0 runner calls!
            f.auth.remove(cli);
            screen.set(true);
            inbox.onScreenOn();
            inbox.drain();
            eq(0, dispatchCalls.get(), "M07: removed phone re-checked before dispatch (0 runner calls)");
            check(!inbox.hasLinkForOwner(cli.opaqueId()), "M07: removed phone link ended on offer check");
        }

        pass("away review fixes: A1, B1-B13, settings/storage/concurrency/rollback, and M07/M10/M15 verified");
    }
}
