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
import java.io.RandomAccessFile;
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
import java.util.Random;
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
        awaySecondCheckFixes();
        awayThirdCheckFixes();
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

            // good-test: after the plan's end the closed line sleeps for up to a day, so the saved answer of the card
            // that stayed on the screen must wake it. Samsung's scene A10 found the button's answer stuck on the TV.
            inbox.onDisconnected();
            inbox.setBox(inbox.boxSnapshot().boxId + "." + AwaySeal.randomBase64Url(16), 1798600000L);
            check(inbox.boxSnapshot().box != null, "the TV has its box");
            AtomicInteger wakes = new AtomicInteger();
            inbox.setSender(new AwayInbox.Sender() {
                @Override public boolean send(String frame) { return false; }
                @Override public void wakeLink() { wakes.incrementAndGet(); }
            });
            inbox.drain();
            int wakesBefore = wakes.get();
            synchronized (f.cards) { inbox.ended(inbox.entrySnapshot(link1, sId).cardId, "button", "ok"); }
            inbox.drain();
            eq("answered", inbox.entrySnapshot(link1, sId).state, "button after plan end is an answer");
            check(wakes.get() > wakesBefore, "answer after plan end wakes the sleeping line");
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

            // Role checks on POST /v1/companion/away: Manager ONLY (Sender, Household, AND Admin get 403!)
            String admin = f.issue("HA Admin");
            eq(403, f.request("POST", "/v1/companion/away", bearer(sender), Json.stringify(Json.fields("enabled", true))).code, "sender 403");
            eq(403, f.request("POST", "/v1/companion/away", bearer(house), Json.stringify(Json.fields("enabled", true))).code, "household 403");
            eq(403, f.request("POST", "/v1/companion/away", bearer(admin), Json.stringify(Json.fields("enabled", true))).code, "admin 403 on enable");
            eq(403, f.request("POST", "/v1/companion/away", bearer(admin), Json.stringify(Json.fields("enabled", false))).code, "admin 403 on disable");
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
            // While on, Admin/Household/Sender still get 403 on disable; TV's own row (inbox.setEnabled(false)) still works.
            eq(403, f.request("POST", "/v1/companion/away", bearer(admin), Json.stringify(Json.fields("enabled", false))).code, "admin 403 on disable while on");
            eq(403, f.request("POST", "/v1/companion/away", bearer(house), Json.stringify(Json.fields("enabled", false))).code, "household 403 on disable while on");
            eq(403, f.request("POST", "/v1/companion/away", bearer(sender), Json.stringify(Json.fields("enabled", false))).code, "sender 403 on disable while on");
            eq("on", inbox.state(), "non-manager disable attempts kept service on");
            // TV's own Settings row calls inbox.setEnabled(false) directly -> turns off cleanly, then Manager re-enables.
            eq("off", inbox.setEnabled(false).get("state"), "TV row turns off directly");
            eq("on", ok(f.request("POST", "/v1/companion/away", bearer(manager),
                    Json.stringify(Json.fields("enabled", true)))).get("state"), "manager re-enabled");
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

                // retry {after: 1} + 404 on reconnect triggers immediate box recreate with same box_id, box_key, and links!
                int createsBefore = creates.get();
                createBodies.clear();
                failNextSocket404.set(true);
                synchronized (wsOuts) {
                    if (!wsOuts.isEmpty()) {
                        writeServerWsText(wsOuts.get(wsOuts.size() - 1), Json.stringify(Json.fields("t", "retry", "after", 1)));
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
        final AtomicBoolean socket401 = new AtomicBoolean();
        final AtomicBoolean closeImmediatelyAfterUpgrade = new AtomicBoolean();
        final AtomicBoolean holdLinked = new AtomicBoolean();
        final AtomicBoolean holdOffDone = new AtomicBoolean();
        final AtomicBoolean stallFirstSocket = new AtomicBoolean();
        final AtomicReference<List<Map<String, Object>>> onConnectFrames = new AtomicReference<>(List.of());
        final List<Map<String, Object>> waitingMsgs = java.util.Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger connectDelivered = new AtomicInteger();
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
                    if (socket401.get()) {
                        out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        return;
                    }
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
                    int sockNum = socketCount.incrementAndGet();
                    if (closeImmediatelyAfterUpgrade.get()) {
                        writeServerWsFrame(out, 0x88, new byte[]{(byte) (4002 >> 8), (byte) 4002});
                        return;
                    }
                    for (Map<String, Object> f : onConnectFrames.get()) {
                        writeServerWsText(out, Json.stringify(f));
                    }
                    List<Map<String, Object>> toDeliver;
                    synchronized (waitingMsgs) { toDeliver = new ArrayList<>(waitingMsgs); }
                    for (Map<String, Object> f : toDeliver) {
                        writeServerWsText(out, Json.stringify(f));
                    }
                    connectDelivered.incrementAndGet();
                    if (stallFirstSocket.get() && sockNum == 1) {
                        peer.setReceiveBufferSize(4096);
                        while (!stopped && !peer.isClosed()) {
                            try { Thread.sleep(50); } catch (InterruptedException e) { break; }
                        }
                        return;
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
                        if ("ack".equals(t)) {
                            Object ackId = f.get("id");
                            if (ackId != null) {
                                synchronized (waitingMsgs) {
                                    waitingMsgs.removeIf(wm -> ackId.equals(wm.get("id")));
                                }
                            }
                        } else if ("link".equals(t)) {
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
                // A1: hold CardBoard strictly across Settings.put and read putDoneWhileBoardHeld BEFORE releasing!
                CountDownLatch boardLocked = new CountDownLatch(1);
                CountDownLatch releaseBoard = new CountDownLatch(1);
                AtomicBoolean putDoneWhileBoardHeld = new AtomicBoolean(false);
                Throwable[] err = new Throwable[1];
                Thread holderThread = new Thread(() -> {
                    synchronized (f.cards) {
                        boardLocked.countDown();
                        try { releaseBoard.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    }
                }, "test-a1-holder");
                Thread settingsThread = new Thread(() -> {
                    try {
                        check(boardLocked.await(2, TimeUnit.SECONDS), "A1: board locked");
                        wiredSettings.put(Json.fields("device", Json.fields("name", "Living Room")));
                        putDoneWhileBoardHeld.set(true);
                    } catch (Throwable t) {
                        err[0] = t;
                    }
                }, "test-a1-settings-put");
                holderThread.start();
                settingsThread.start();
                settingsThread.join(1500);
                // Read BOTH deadlock status and completion flag STRICTLY BEFORE releasing CardBoard!
                boolean doneWhileHeld = putDoneWhileBoardHeld.get();
                ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
                long[] deadlocked = tmx.findDeadlockedThreads();
                releaseBoard.countDown();
                holderThread.join(2000);
                settingsThread.join(2000);
                eq(null, deadlocked, "A1: zero deadlocked threads (active=" + activeCase + ")");
                eq(null, err[0], "A1: settings.put had no error (active=" + activeCase + ")");
                check(doneWhileHeld, "A1: settings.put returned cleanly while CardBoard was held (active=" + activeCase + ")");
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
            String gotOwner = f.auth.authorize("Bearer " + pairPhone(f, "OwnerGot", "sender")).opaqueId();
            inbox.addTestLink(lid, gotOwner, AwaySeal.randomBase64Url(32), "sh", inbox.boxSnapshot().boxId);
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

    @SuppressWarnings("unchecked")
    private static void awaySecondCheckFixes() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";

        // 1. Dormant trust store check: production 4-arg AwayLink constructor must NOT resolve SSLSocketFactory while dormant!
        {
            Fake f = new Fake();
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> 1798500000L, () -> true, () -> "TV", false);
            AwayLink link = new AwayLink(inbox, f.settings::away, () -> 1798500000L, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            for (int i = 0; i < 10; i++) {
                link.onSettingsChanged();
                link.wakeLink();
                inbox.tick();
            }
            check(!link.hasTlsFactoryLoadedForTest(), "Dormant AwayLink never loads SSLSocketFactory/trust store");
            link.close();
            inbox.close();
        }

        // 2. Clock at 1970 (0 and 86400): start & tick with stored active plan, link, and 3 waiting cards
        // must keep state "on", end no plan, drop no link or card, show card once clock is set, and take new passes!
        {
            Fake f = new Fake();
            long realNow = 1798500000L;
            AtomicLong clockSec = new AtomicLong(realNow);
            f.now = realNow * 1000L;
            String[] disk = {null};
            AwayInbox.Store mem = new AwayInbox.Store() {
                @Override public String load() { return disk[0]; }
                @Override public void save(String json) { disk[0] = json; }
            };
            String tok = pairPhone(f, "Clock1970", "sender");
            Auth.Client cli = f.auth.authorize("Bearer " + tok);
            AwayInbox setup = new AwayInbox(f.cards, f.auth, mem, clockSec::get, () -> false, () -> "TV", false);
            setup.acceptPass(makeTestPass("prod", sub, "monthly", realNow + 86400L, realNow - 60, realNow + 86400L), makeTestTicket());
            setup.setEnabled(true);
            String lid = AwaySeal.randomBase64Url(8);
            setup.addTestLink(lid, cli.opaqueId(), AwaySeal.randomBase64Url(32), "sh", setup.boxSnapshot().boxId);
            for (int i = 1; i <= 3; i++) {
                String mid = String.format("1970000000000000000000000000000%d", i);
                setup.testMessage(lid, mid, i, realNow + 3600L, null,
                        new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Card " + i)));
            }
            setup.drain();
            check(disk[0] != null, "1970 setup saved");

            // Boot at epoch 0 and tick at 0 and 86400 (day 1 of 1970)!
            clockSec.set(0L);
            f.now = 0L;
            AtomicBoolean screen = new AtomicBoolean(false);
            AwayInbox at1970 = new AwayInbox(f.cards, f.auth, mem, clockSec::get, screen::get, () -> "TV", false);
            at1970.setRunner(f.api.companion::handleAway);
            f.cards.setAway(at1970);
            at1970.start();
            at1970.tick();
            eq("on", at1970.state(), "1970 (t=0): state stays on");
            eq(1, at1970.linkCount(), "1970 (t=0): link preserved");
            for (int i = 1; i <= 3; i++) {
                eq("waiting", at1970.entrySnapshot(lid, String.format("1970000000000000000000000000000%d", i)).state,
                        "1970 (t=0): waiting card " + i + " untouched");
            }
            clockSec.set(86_400L);
            f.now = 86_400_000L;
            at1970.tick();
            eq("on", at1970.state(), "1970 (t=86400): state stays on");
            // Accepting a new pass at 1970 works too.
            long pt = at1970.acceptPass(makeTestPass("prod", sub, "monthly", realNow + 172800L, realNow - 30, realNow + 172800L), makeTestTicket());
            eq(realNow + 172800L, pt, "1970: new pass accepted");
            // Once real clock & screen-on arrive, waiting card comes up!
            clockSec.set(realNow + 10L);
            f.now = clockSec.get() * 1000L;
            screen.set(true);
            at1970.onScreenOn();
            at1970.drain();
            check(f.cards.showing().size() >= 1, "1970 -> real clock: waiting card came up");
        }

        // 3. B9: AwaySocket.closeImmediate() and close() catch RuntimeException (e.g. NetworkOnMainThreadException from SSLSocket.close).
        {
            java.io.Closeable throwingSock = () -> { throw new RuntimeException("NetworkOnMainThreadException-sim"); };
            AwaySocket s1 = new AwaySocket(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), throwingSock);
            s1.closeImmediate(); // must NOT throw!
            s1.close();          // must NOT throw!
        }

        // 4. D1 (part A): Clock jumps 12 years ahead -> plan ends -> clock comes back before plan.end -> plan is ON again without a new pass!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long realNow = 1798500000L;
            AtomicLong clockSec = new AtomicLong(realNow);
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
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", realNow + 86400L, realNow - 60, realNow + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.activeSockets.get() == 1, 5000, "D1-A: initial connect");
                relay.sendToLatest(Json.fields("t", "plan", "sub", sub, "iat", realNow - 60, "through", realNow + 86400L, "paid", realNow + 86400L));
                waitCondition(() -> !inbox.hasPendingWork(), 3000, "D1-A: plan accepted");
                // Jump clock 12 years ahead -> plan ends and socket closes.
                clockSec.set(realNow + 12L * 365L * 86400L);
                inbox.tick();
                waitCondition(() -> "ended".equals(inbox.state()) && relay.activeSockets.get() == 0, 5000, "D1-A: ended on far-ahead clock");
                int connectsBefore = relay.socketCount.get();
                // Clock comes back to real time (before plan.end) -> NO new pass; tick() restores "on" and reconnects!
                clockSec.set(realNow + 60L);
                inbox.tick();
                eq("on", inbox.state(), "D1-A: clock back before plan.end restored state to on without new pass");
                waitCondition(() -> relay.socketCount.get() > connectsBefore && relay.activeSockets.get() == 1, 5000,
                        "D1-A: reconnected automatically when clock came back before plan.end");

                // D1 (part B): Server explicitly sends `ended` while clock is 12 years ahead (nextDailyCheckSec is 12 years out),
                // then clock returns to normal -> dailyCheckDue() MUST count as due immediately (not wait 4,625 days)!
                clockSec.set(realNow + 12L * 365L * 86400L);
                relay.sendToLatest(Json.fields("t", "ended", "sub", sub, "iat", realNow - 60));
                waitCondition(() -> "ended".equals(inbox.state()) && relay.activeSockets.get() == 0, 5000, "D1-B: server ended while clock ahead");
                int beforeDaily = relay.socketCount.get();
                // Clock returns to normal (even past plan.end, or before): nextDailyCheckSec is >1 day away -> due NOW!
                clockSec.set(realNow + 120L);
                check(inbox.dailyCheckDue(clockSec.get()), "D1-B: nextDailyCheckSec > 1 day away counts as due immediately");
                relay.onConnectFrames.set(List.of(Json.fields("t", "plan", "sub", sub, "iat", realNow - 60,
                        "through", realNow + 86400L, "paid", realNow + 86400L)));
                inbox.tick();
                waitCondition(() -> relay.socketCount.get() > beforeDaily && "on".equals(inbox.state()), 5000,
                        "D1-B: daily check ran immediately after far-future nextDailyCheckSec and recovered plan");
            } finally {
                link.close();
                inbox.close();
            }
        }

        // 5. D2: `retry` without `after`, or with 0 / negative / non-number -> normal backoff (NEVER tight zero loop!).
        for (Map<String, Object> badRetry : List.of(
                Json.fields("t", "retry"),
                Json.fields("t", "retry", "after", 0),
                Json.fields("t", "retry", "after", -10),
                Json.fields("t", "retry", "after", "soon"))) {
            try (ScenarioRelay relay = new ScenarioRelay()) {
                Fake f = new Fake();
                long now = 1798500000L;
                f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
                relay.onConnectFrames.set(List.of(badRetry));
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
                    waitCondition(() -> relay.socketCount.get() >= 1 && relay.activeSockets.get() == 0
                            && link.lastRetrySleepMsForTest() >= 5_000L, 5000,
                            "D2: connected, closed, and entered >=5s backoff on " + badRetry);
                    eq("unavailable", inbox.state(), "D2: state unavailable on " + badRetry);
                    eq(1, relay.socketCount.get(), "D2: backed off (no fast loop) on " + badRetry);
                } finally {
                    link.close();
                    inbox.close();
                }
            }
        }

        // 6. D3: Failed save during concurrent card display & concurrent Auth.remove NEVER shows a card twice
        // and NEVER brings back a removed phone's link!
        {
            Fake f = new Fake();
            long now = 1798500000L;
            f.now = now * 1000L;
            CountDownLatch saveEntered = new CountDownLatch(1);
            CountDownLatch allowSaveFail = new CountDownLatch(1);
            AtomicBoolean blockAndFailNextSave = new AtomicBoolean();
            String[] disk = {null};
            AwayInbox.Store trapStore = new AwayInbox.Store() {
                @Override public String load() { return disk[0]; }
                @Override public void save(String json) throws IOException {
                    if (blockAndFailNextSave.compareAndSet(true, false)) {
                        saveEntered.countDown();
                        try { allowSaveFail.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        throw new IOException("disk full during concurrent activity");
                    }
                    disk[0] = json;
                }
            };
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, trapStore, () -> now, () -> true, () -> "TV", false);
            f.cards.setAway(inbox);
            f.auth.setOnRemoved(inbox::onClientRemoved);
            AtomicInteger dispatchCount = new AtomicInteger();
            inbox.setRunner((client, method, path, body, exp) -> {
                dispatchCount.incrementAndGet();
                return f.api.companion.handleAway(client, method, path, body, exp);
            });
            String tokKeep = pairPhone(f, "D3-keep", "sender");
            String tokDrop = pairPhone(f, "D3-drop", "sender");
            Auth.Client cliKeep = f.auth.authorize("Bearer " + tokKeep);
            Auth.Client cliDrop = f.auth.authorize("Bearer " + tokDrop);
            inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
            inbox.setEnabled(true);
            String lidKeep = AwaySeal.randomBase64Url(8);
            String lidDrop = AwaySeal.randomBase64Url(8);
            inbox.addTestLink(lidKeep, cliKeep.opaqueId(), AwaySeal.randomBase64Url(32), "sh1", inbox.boxSnapshot().boxId);
            inbox.addTestLink(lidDrop, cliDrop.opaqueId(), AwaySeal.randomBase64Url(32), "sh2", inbox.boxSnapshot().boxId);
            String mid = "d3000000000000000000000000000001";
            inbox.testMessage(lidKeep, mid, 1, now + 3600L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Once only")));
            // Put card onto board (waiting for attach).
            inbox.drain();
            eq(1, dispatchCount.get(), "D3: card dispatched once");
            String cardId = cliKeep.scopedId("card", mid);

            // Start acceptPass on another thread so it hangs inside store.save!
            blockAndFailNextSave.set(true);
            AtomicInteger passStatus = new AtomicInteger();
            Thread passThread = new Thread(() -> {
                try {
                    inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 172800L, now - 10, now + 172800L), makeTestTicket());
                } catch (Api.Failure expected) {
                    passStatus.set(expected.status);
                }
            }, "test-d3-pass");
            passThread.start();
            check(saveEntered.await(3, TimeUnit.SECONDS), "D3: acceptPass blocked in store.save");

            // While acceptPass's save is hanging:
            // (a) card comes up and ends (timed_out) on CardBoard!
            // (b) cliDrop is removed in Auth!
            synchronized (f.cards) {
                inbox.shown(cardId);
                inbox.ended(cardId, "expired", null);
            }
            f.auth.remove(cliDrop);
            // Release the hanging save to fail with IOException!
            allowSaveFail.countDown();
            passThread.join(3000);
            eq(500, passStatus.get(), "D3: failing acceptPass returned 500");
            // Verify pass rolled back, BUT card stayed timed_out (never reverted to waiting / never shown twice!)
            // AND removed phone's link stayed GONE with unlink queued!
            eq(now + 86400L, ((Number) inbox.companionSummary().get("paid_through")).longValue(), "D3: pass paid_through rolled back");
            eq("timed_out", inbox.entrySnapshot(lidKeep, mid).state, "D3: concurrent timed_out card NOT reverted to waiting");
            check(!inbox.hasLinkForOwner(cliDrop.opaqueId()), "D3: removed phone's link NOT brought back after rollback");
            check(inbox.pendingUnlinks().contains(lidDrop), "D3: removed phone's unlink stays queued");
            // Drain again with screen on: card MUST NOT be dispatched a second time!
            inbox.onScreenOn();
            inbox.drain();
            eq(1, dispatchCount.get(), "D3: card never shown a second time");

            // Also verify setEnabled(false) failing save while a phone is removed in Auth keeps removed phone GONE!
            String tokDrop2 = pairPhone(f, "D3-drop2", "sender");
            Auth.Client cliDrop2 = f.auth.authorize("Bearer " + tokDrop2);
            String lidDrop2 = AwaySeal.randomBase64Url(8);
            inbox.addTestLink(lidDrop2, cliDrop2.opaqueId(), AwaySeal.randomBase64Url(32), "sh3", inbox.boxSnapshot().boxId);
            CountDownLatch offEntered = new CountDownLatch(1);
            CountDownLatch allowOffFail = new CountDownLatch(1);
            AwayInbox inboxOff = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) throws IOException {
                    if (blockAndFailNextSave.compareAndSet(true, false)) {
                        offEntered.countDown();
                        try { allowOffFail.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        throw new IOException("disk full on off");
                    }
                }
            }, () -> now, () -> true, () -> "TV", false);
            inboxOff.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
            inboxOff.setEnabled(true);
            inboxOff.addTestLink(lidDrop2, cliDrop2.opaqueId(), AwaySeal.randomBase64Url(32), "sh3", inboxOff.boxSnapshot().boxId);
            blockAndFailNextSave.set(true);
            AtomicInteger offStatus = new AtomicInteger();
            Thread offThread = new Thread(() -> {
                try { inboxOff.setEnabled(false); }
                catch (Api.Failure expected) { offStatus.set(expected.status); }
            }, "test-d3-off");
            offThread.start();
            check(offEntered.await(3, TimeUnit.SECONDS), "D3-off: setEnabled(false) blocked in store.save");
            f.auth.remove(cliDrop2);
            allowOffFail.countDown();
            offThread.join(3000);
            eq(500, offStatus.get(), "D3-off: failing setEnabled(false) returned 500");
            eq("on", inboxOff.state(), "D3-off: service stayed on after failed off save");
            check(!inboxOff.hasLinkForOwner(cliDrop2.opaqueId()), "D3-off: Auth removal honored after failed off save");
            check(inboxOff.pendingUnlinks().contains(lidDrop2), "D3-off: removed phone unlink queued after failed off save");
        }

        // 7. D4: `linked` arrived, then `commitNewLink` save fails (and disk stays full) -> 500 to phone AND
        // TV sends `unlink` on the SAME live socket in the SAME run (without restarting Herald)!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            AtomicBoolean failCommitAndAfter = new AtomicBoolean(false);
            AtomicInteger linkPhaseSaves = new AtomicInteger();
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) throws IOException {
                    // Fail commitNewLink's save (2nd save after arming) AND every save after (disk stays full!).
                    if (failCommitAndAfter.get() && linkPhaseSaves.incrementAndGet() >= 2) {
                        throw new IOException("disk full on commitNewLink");
                    }
                }
            }, () -> now, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, null, () -> now, null, 30, 3000L);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.activeSockets.get() == 1, 5000, "D4: connected");
                relay.sendToLatest(Json.fields("t", "plan", "sub", sub, "iat", now - 60, "through", now + 86400L, "paid", now + 86400L));
                waitCondition(() -> !inbox.hasPendingWork(), 3000, "D4: plan saved");
                inbox.waitIdle(2000);
                String owner = f.auth.authorize("Bearer " + pairPhone(f, "D4-phone", "sender")).opaqueId();
                relay.frames.clear();
                failCommitAndAfter.set(true);
                try {
                    link.requestLink(owner);
                    throw new AssertionError("D4: expected 500 when commitNewLink save fails");
                } catch (Api.Failure expected) {
                    eq(500, expected.status, "D4: commitNewLink save failure returns 500");
                }
                eq(0, inbox.linkCount(), "D4: TV has 0 stored links after commitNewLink failure");
                String sentLinkId = (String) relay.frames.stream()
                        .filter(m -> "link".equals(m.get("t"))).findFirst().orElseThrow().get("link");
                // Must send `unlink` for sentLinkId on the SAME live run (even while disk remains full)!
                waitCondition(() -> relay.frames.stream()
                        .anyMatch(m -> "unlink".equals(m.get("t")) && sentLinkId.equals(m.get("link"))),
                        5000, "D4: TV sent unlink for unsaved link in the same run");
            } finally {
                link.close();
                inbox.close();
            }
        }

        // 8. D5: Server stops reading -> turning off breaks stalled line and delivers `off` on a new line!
        // Part A: `off` written to silent stalled socket #1 -> hard-closed after writeTimeoutMs + `off` on socket #2.
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            relay.stallFirstSocket.set(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, null, () -> now, null, 30, 3000L, 500L);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.socketCount.get() == 1 && relay.activeSockets.get() == 1, 5000, "D5-A: connected to stalled socket 1");
                // Turn off while socket #1 stops reading: must hard-close socket #1 within writeTimeoutMs, open socket #2,
                // send `off`, receive `off_done`, and finish cleanly!
                inbox.setEnabled(false);
                waitCondition(() -> relay.offCount.get() >= 1 && !inbox.boxSnapshot().pendingOff && "off".equals(inbox.state()),
                        12_000, "D5-A: turning off broke stalled socket 1 and delivered off on socket 2");
                check(relay.socketCount.get() >= 2, "D5-A: off was delivered on a fresh socket (" + relay.socketCount.get() + ")");
            } finally {
                link.close();
                inbox.close();
            }
        }
        // Part B: Writer ALREADY blocked inside writeLock on stalled socket #1 (with full 30s timeout!) ->
        // setEnabled(false) breaks stalled socket IMMEDIATELY via isWriteBusy(), unblocking writer and sending off on socket #2!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long now = 1798500000L;
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            relay.stallFirstSocket.set(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, null, () -> now, null, 30, 3000L, 30_000L);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.socketCount.get() == 1 && relay.activeSockets.get() == 1, 5000, "D5-B: connected to stalled socket 1");
                String bigFrame = "{\"t\":\"pad\",\"d\":\"" + "x".repeat(50_000) + "\"}";
                CountDownLatch startedWriting = new CountDownLatch(1);
                Thread blockedWriter = new Thread(() -> {
                    startedWriting.countDown();
                    for (int i = 0; i < 400; i++) {
                        if (!link.send(bigFrame)) break;
                    }
                }, "test-d5-writer");
                blockedWriter.setDaemon(true);
                blockedWriter.start();
                check(startedWriting.await(2, TimeUnit.SECONDS), "D5-B: writer started");
                waitCondition(() -> link.activeWriteAgeMsForTest() >= 250L, 5000,
                        "D5-B: writer genuinely stalled >=250ms inside writeLock");
                long offStart = System.currentTimeMillis();
                inbox.setEnabled(false);
                blockedWriter.join(2000);
                check(!blockedWriter.isAlive(), "D5-B: setEnabled(false) immediately unblocked stalled writer ("
                        + (System.currentTimeMillis() - offStart) + "ms)");
                waitCondition(() -> relay.offCount.get() >= 1 && !inbox.boxSnapshot().pendingOff && "off".equals(inbox.state()),
                        12_000, "D5-B: off delivered on socket 2 after breaking stalled writer");
            } finally {
                link.close();
                inbox.close();
            }
        }

        // 9. Later #1: Turned off before `create` answered + pass expired since -> finishes `off` cleanly instead of looping 401!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            long t0 = 1798500000L;
            AtomicLong clockSec = new AtomicLong(t0);
            f.settings.put(Json.fields("away", Json.fields("server", relay.url)));
            relay.failCreateStatus.set(503);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, clockSec::get, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, clockSec::get, null);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", t0 + 100L, t0 - 60, t0 + 100L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.createCount.get() >= 1, 5000, "Later1: create attempted");
                inbox.setEnabled(false);
                check(inbox.boxSnapshot().pendingOff, "Later1: pendingOff set before create answered");
                // Pass expires -> wake link -> must mark off done without hitting create again!
                int createsBefore = relay.createCount.get();
                clockSec.set(t0 + 200L);
                link.wakeLink();
                waitCondition(() -> !inbox.boxSnapshot().pendingOff, 5000, "Later1: expired-pass pendingOff finished cleanly");
                eq(createsBefore, relay.createCount.get(), "Later1: no endless create calls after pass expired");
            } finally {
                link.close();
                inbox.close();
            }
        }

        // 10. Addition 2: Pass (<= 1,024 chars), ticket (<= 4,096 chars), route body (<= 8,192 bytes),
        // frame fit (<= 8,192 bytes), and store-load drop of oversized pairs without failing start!
        {
            long now = 1798500000L;
            String basePayload = Json.stringify(Json.fields(
                    "v", 1, "env", "prod", "sub", sub, "plan", "monthly",
                    "paid", now + 86400L, "iat", now - 60, "exp", now + 86400L));
            byte[] sig64 = new byte[64];
            for (int i = 0; i < 64; i++) sig64[i] = (byte) (0x30 + (i % 16));
            String sigPart = AwaySeal.toBase64Url(sig64); // 86 chars
            // 6 ("HRAP1.") + payloadB64 + 1 (".") + 86 (sig) = 93 + payloadB64.
            // 698 raw bytes -> 931 b64url chars -> total 1024; 699 raw bytes -> 932 b64url chars -> total 1025!
            String payload698 = basePayload + " ".repeat(698 - basePayload.length());
            String payload699 = basePayload + " ".repeat(699 - basePayload.length());
            String pass1024 = "HRAP1." + AwaySeal.toBase64Url(payload698.getBytes(StandardCharsets.UTF_8)) + "." + sigPart;
            String pass1025 = "HRAP1." + AwaySeal.toBase64Url(payload699.getBytes(StandardCharsets.UTF_8)) + "." + sigPart;
            eq(1024, pass1024.length(), "size test: pass1024 exact length");
            eq(1025, pass1025.length(), "size test: pass1025 exact length");

            // 6 ("HRAH1.") + 4090 (3067 bytes) = 4096; 6 + 4091 (3068 bytes) = 4097!
            String ticket4096 = "HRAH1." + AwaySeal.toBase64Url(new byte[3067]);
            String ticket4097 = "HRAH1." + AwaySeal.toBase64Url(new byte[3068]);
            eq(4096, ticket4096.length(), "size test: ticket4096 exact length");
            eq(4097, ticket4097.length(), "size test: ticket4097 exact length");

            check(AwaySeal.parsePass(pass1024) != null, "size: pass at 1024 chars accepted");
            eq(null, AwaySeal.parsePass(pass1025), "size: pass at 1025 chars rejected");
            check(AwaySeal.validTicket(ticket4096), "size: ticket at 4096 chars accepted");
            check(!AwaySeal.validTicket(ticket4097), "size: ticket at 4097 chars rejected");

            // Route tests at each exact limit and 1 over (on fresh inbox so "nothing stored" is strictly verified!).
            // One over pass (1025) -> 400 and nothing stored.
            {
                Fake f = new Fake();
                f.now = now * 1000L;
                f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
                MemStore st = new MemStore();
                AwayInbox inbox = new AwayInbox(f.cards, f.auth, st, () -> now, () -> true, f.settings::name,
                        () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
                f.api.attachAway(inbox, null);
                String tok = pairPhone(f, "SizePhone", "sender");
                eq(400, f.request("POST", "/v1/companion/away/pass", bearer(tok),
                        Json.stringify(Json.fields("pass", pass1025, "ticket", ticket4096))).code,
                        "size route: 1025-char pass -> 400");
                eq(null, st.data, "size route: 1025-char pass stored nothing");

                // One over ticket (4097) -> 400 and nothing stored.
                eq(400, f.request("POST", "/v1/companion/away/pass", bearer(tok),
                        Json.stringify(Json.fields("pass", pass1024, "ticket", ticket4097))).code,
                        "size route: 4097-char ticket -> 400");
                eq(null, st.data, "size route: 4097-char ticket stored nothing");

                // One over body (8193 bytes) with valid short pass+ticket -> 400 and nothing stored.
                String smallBody = Json.stringify(Json.fields("pass", pass1024, "ticket", ticket4096));
                String body8193 = smallBody + " ".repeat(8193 - smallBody.getBytes(StandardCharsets.UTF_8).length);
                eq(8193, body8193.getBytes(StandardCharsets.UTF_8).length, "size test: body8193 exact byte length");
                eq(400, f.request("POST", "/v1/companion/away/pass", bearer(tok), body8193).code,
                        "size route: 8193-byte body -> 400");
                eq(null, st.data, "size route: 8193-byte body stored nothing");

                // Exact limits (1024-char pass + 4096-char ticket padded to exact 8192-byte body) -> 200 and stored!
                String body8192 = smallBody + " ".repeat(8192 - smallBody.getBytes(StandardCharsets.UTF_8).length);
                eq(8192, body8192.getBytes(StandardCharsets.UTF_8).length, "size test: body8192 exact byte length");
                Map<String, Object> okRes = ok(f.request("POST", "/v1/companion/away/pass", bearer(tok), body8192));
                eq(now + 86400L, ((Number) okRes.get("paid_through")).longValue(), "size route: 1024/4096/8192 accepted");
                check(st.data != null, "size route: valid pair stored");
                // Frame fit invariant: serialized pass WS frame <= 8192 bytes!
                String wsFrame = Json.stringify(Json.fields("t", "pass", "pass", pass1024, "ticket", ticket4096));
                check(wsFrame.getBytes(StandardCharsets.UTF_8).length <= 8192, "size: pass WS frame <= 8192 bytes");
            }

            // Store load: oversized pass (1025) or oversized ticket (4097) drops the pair cleanly, never fails start!
            {
                Fake f = new Fake();
                String boxId = AwaySeal.randomBase64Url(16);
                String boxFull = boxId + "." + AwaySeal.toBase64Url(new byte[16]);
                for (Object[] badPair : new Object[][]{
                        {"oversized pass", pass1025, ticket4096},
                        {"oversized ticket", pass1024, ticket4097},
                }) {
                    String label = (String) badPair[0];
                    String storedJson = Json.stringify(Json.fields(
                            "v", 1, "enabled", true,
                            "box_id", boxId, "box_key", AwaySeal.randomBase64Url(32), "box", boxFull,
                            "plan", Json.fields("sub", sub, "iat", now - 60, "end", now + 86400L),
                            "paid_through", now + 86400L,
                            "pass", badPair[1], "ticket", badPair[2],
                            "off_pass", badPair[1], "off_ticket", badPair[2],
                            "pending_pass", true, "pending_off", false,
                            "controls", List.of(), "links", List.of()));
                    String[] diskRef = {storedJson};
                    AwayInbox loaded = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                        @Override public String load() { return diskRef[0]; }
                        @Override public void save(String json) { diskRef[0] = json; }
                    }, () -> now, () -> true, () -> "TV", false);
                    loaded.start(); // must NOT fail!
                    eq(null, loaded.boxSnapshot().pass, "size store (" + label + "): pass dropped");
                    eq(null, loaded.boxSnapshot().ticket, "size store (" + label + "): ticket dropped");
                    eq(null, loaded.boxSnapshot().offPass, "size store (" + label + "): offPass dropped");
                    eq(null, loaded.boxSnapshot().offTicket, "size store (" + label + "): offTicket dropped");
                    eq(boxFull, loaded.boxSnapshot().box, "size store (" + label + "): box preserved");
                    check(loaded.currentPlan() != null, "size store (" + label + "): plan preserved");
                    check(!loaded.hasPendingWork(), "size store (" + label + "): pendingPass cleared when pair dropped");
                }
                // Exact-limit pair (1024 + 4096) survives store load intact!
                String goodStoredJson = Json.stringify(Json.fields(
                        "v", 1, "enabled", true,
                        "box_id", boxId, "box_key", AwaySeal.randomBase64Url(32), "box", boxFull,
                        "plan", Json.fields("sub", sub, "iat", now - 60, "end", now + 86400L),
                        "paid_through", now + 86400L,
                        "pass", pass1024, "ticket", ticket4096,
                        "pending_pass", false, "pending_off", false,
                        "controls", List.of(), "links", List.of()));
                AwayInbox loadedGood = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                    @Override public String load() { return goodStoredJson; }
                    @Override public void save(String json) {}
                }, () -> now, () -> true, () -> "TV", false);
                loadedGood.start();
                eq(pass1024, loadedGood.boxSnapshot().pass, "size store: exact 1024-char pass preserved");
                eq(ticket4096, loadedGood.boxSnapshot().ticket, "size store: exact 4096-char ticket preserved");
            }
        }

        pass("away second check fixes: D1-D5, B9, 1970 clock, dormant TLS, deterministic A1, and expired-off verified");
    }

    /** Controlled store for third-check concurrency/failure tests: arms one save to pause until released. */
    private static final class TrapStore implements AwayInbox.Store {
        volatile String disk;
        final AtomicBoolean arm = new AtomicBoolean();
        volatile boolean fail = true;
        volatile boolean failAll;
        volatile CountDownLatch entered = new CountDownLatch(1);
        volatile CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger saves = new AtomicInteger();

        @Override public String load() { return disk; }

        @Override public void save(String json) throws IOException {
            if (arm.compareAndSet(true, false)) {
                entered.countDown();
                try { release.await(8, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                if (fail) throw new IOException("disk full");
            } else if (failAll) {
                throw new IOException("disk full");
            }
            saves.incrementAndGet();
            disk = json;
        }

        void armNext(boolean shouldFail) {
            fail = shouldFail;
            entered = new CountDownLatch(1);
            release = new CountDownLatch(1);
            arm.set(true);
        }
    }

    private static Thread startBgStatus(Runnable r, AtomicInteger statusOut) {
        Thread t = new Thread(() -> {
            try { r.run(); statusOut.set(200); }
            catch (Api.Failure e) { statusOut.set(e.status); }
        }, "test-away-bg");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static AwayInbox makeOnlineInbox(Fake f, AwayInbox.Store store, AtomicLong clockSec, boolean screen) {
        AwayInbox i = new AwayInbox(f.cards, f.auth, store, clockSec::get, () -> screen, () -> "TV",
                () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
        f.cards.setAway(i);
        f.auth.setOnRemoved(i::onClientRemoved);
        i.setRunner(f.api.companion::handleAway);
        long now = clockSec.get();
        String sub = "0123456789abcdef0123456789abcdef";
        i.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
        i.setEnabled(true);
        i.setBox(i.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), now + 86400L);
        i.onConnected();
        i.onServerPlan(sub, now - 60, now + 86400L, now + 86400L);
        i.drain();
        return i;
    }

    // good-test: E1 — caught setEnabled(false) marking concurrent server-change and plan updates as saved.
    private static void awayThirdCheckE1() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;

        // E1-a: away.server changes while setEnabled(false) is saving -> disk must match memory (pass/plan cleared).
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            st.armNext(false);
            AtomicInteger offCode = new AtomicInteger();
            Thread offThread = startBgStatus(() -> inbox.setEnabled(false), offCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "E1-a: off entered save");
            AtomicInteger chCode = new AtomicInteger();
            Thread srvThread = startBgStatus(() -> inbox.onServerChangedIfDifferent("http://127.0.0.2:1"), chCode);
            waitCondition(() -> inbox.currentPlan() == null, 3000, "E1-a: server change cleared plan in memory");
            st.release.countDown();
            offThread.join(3000);
            srvThread.join(3000);
            inbox.drain();
            eq(200, offCode.get(), "E1-a: off succeeded");
            eq(inbox.saveJsonForTest(), st.disk, "E1-a: disk equals memory after concurrent server change");
            Map<String, Object> onDisk = Json.parse(st.disk);
            eq(null, onDisk.get("pass"), "E1-a: pass cleared on disk");
            eq(null, onDisk.get("plan"), "E1-a: plan cleared on disk");
            // Restart on new server: old pass must NOT exist or allow enabling.
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.2:1")));
            AwayInbox restarted = new AwayInbox(f.cards, f.auth, st, clk::get, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            restarted.start();
            restarted.onOffDone();
            try {
                restarted.setEnabled(true);
                throw new AssertionError("E1-a: expected 409 no_pass after restart");
            } catch (Api.Failure expected) {
                eq(409, expected.status, "E1-a: restart refuses old pass");
            }
        }

        // E1-b: server `plan` frame arrives while setEnabled(false) is saving -> disk must match memory (+30 days).
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            st.armNext(false);
            AtomicInteger offCode = new AtomicInteger();
            Thread offThread = startBgStatus(() -> inbox.setEnabled(false), offCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "E1-b: off entered save");
            inbox.onServerPlan(sub, now + 5, now + 30L * 86400L, now + 30L * 86400L);
            st.release.countDown();
            offThread.join(3000);
            eq(200, offCode.get(), "E1-b: off succeeded");
            eq(inbox.saveJsonForTest(), st.disk, "E1-b: off re-saved concurrent plan frame immediately (before drain)");
            inbox.drain();
            eq(inbox.saveJsonForTest(), st.disk, "E1-b: disk equals memory after concurrent plan frame");
            Map<?, ?> diskPlan = (Map<?, ?>) Json.parse(st.disk).get("plan");
            eq(now + 30L * 86400L, ((Number) diskPlan.get("end")).longValue(), "E1-b: disk has +30d plan");
        }
    }

    // good-test: E2 — caught persistIfDirty() marking controls added during save as persisted, sending unsaved unlink.
    private static void awayThirdCheckE2() throws Exception {
        long now = 1798500000L;
        Fake f = new Fake();
        f.now = now * 1000L;
        f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
        TrapStore st = new TrapStore();
        AtomicLong clk = new AtomicLong(now);
        List<String> sent = java.util.Collections.synchronizedList(new ArrayList<>());
        AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
        inbox.setSender(j -> { sent.add(j); return true; });
        Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "E2-phone", "sender"));
        inbox.commitNewLink(cli.opaqueId(), inbox.prepareNewLink(cli.opaqueId()));
        inbox.drain();
        String lid = (String) inbox.boxSnapshot().links.get(0).get("link");
        inbox.testMessage(lid, "e2000000000000000000000000000001", 1, now + 3600L, null,
                new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "x")));
        sent.clear();

        // Pause drain's save of the message; meanwhile phone leaves with DELETE; then disk goes full!
        st.armNext(false);
        AtomicInteger drainCode = new AtomicInteger();
        Thread drainThread = startBgStatus(inbox::drain, drainCode);
        check(st.entered.await(3, TimeUnit.SECONDS), "E2: drain entered save");
        AtomicInteger delCode = new AtomicInteger();
        Thread delThread = startBgStatus(() -> inbox.deleteLinkForOwner(cli.opaqueId()), delCode);
        waitCondition(() -> !inbox.hasLinkForOwner(cli.opaqueId()), 3000, "E2: delete removed link in memory");
        st.failAll = true;
        st.release.countDown();
        drainThread.join(3000);
        delThread.join(3000);
        inbox.drain();
        check(sent.stream().noneMatch(s -> s.contains("\"unlink\"") && s.contains(lid)),
                "E2: unsaved unlink added during another save must NEVER be sent");
        check(st.disk.contains("\"id\":\"" + lid + "\""), "E2: disk still has link (unlink not saved)");
        check(!st.disk.contains("\"unlink\""), "E2: disk has no unlink");

        // Also verify unsaved unlink added during commitOrUndoLocked (acceptPass) and commitNewLink is never marked persisted!
        {
            st.failAll = false;
            inbox.drain();
            String sub = "0123456789abcdef0123456789abcdef";
            Auth.Client cli3 = f.auth.authorize("Bearer " + pairPhone(f, "E2-pass", "sender"));
            inbox.commitNewLink(cli3.opaqueId(), inbox.prepareNewLink(cli3.opaqueId()));
            inbox.drain();
            String lid3 = inbox.boxSnapshot().links.stream()
                    .map(m -> (String) m.get("link"))
                    .filter(id -> !id.equals(lid))
                    .findFirst().orElseThrow();
            sent.clear();
            st.armNext(false);
            AtomicInteger passCode = new AtomicInteger();
            Thread pt = startBgStatus(() -> inbox.acceptPass(
                    makeTestPass("prod", sub, "monthly", now + 2L * 86400L, now - 10, now + 2L * 86400L),
                    makeTestTicket()), passCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "E2-pass: acceptPass entered save");
            AtomicInteger d3Code = new AtomicInteger();
            Thread d3 = startBgStatus(() -> inbox.deleteLinkForOwner(cli3.opaqueId()), d3Code);
            waitCondition(() -> !inbox.hasLinkForOwner(cli3.opaqueId()), 3000, "E2-pass: delete removed link");
            st.failAll = true;
            st.release.countDown();
            pt.join(3000);
            d3.join(3000);
            inbox.drain();
            check(sent.stream().noneMatch(s -> s.contains("\"unlink\"") && s.contains(lid3)),
                    "E2-pass: unsaved unlink added during acceptPass save must NEVER be sent");
        }

        // Also verify a held-back unlink (hold=true) is never sent while a link is in flight!
        st.failAll = false;
        inbox.drain();
        sent.clear();
        Auth.Client cli2 = f.auth.authorize("Bearer " + pairPhone(f, "E2-held", "sender"));
        AwayInbox.PreparedLink prep = inbox.prepareAndQueueLink(cli2.opaqueId());
        inbox.drain();
        check(sent.stream().anyMatch(s -> s.contains("\"t\":\"link\"") && s.contains(prep.linkId)), "E2: link frame sent");
        check(sent.stream().noneMatch(s -> s.contains("\"t\":\"unlink\"") && s.contains(prep.linkId)),
                "E2: held-back unlink is NEVER sent while link is in flight");
    }

    // good-test: E3 — caught 5s poll timeout breaking mid-frame reads; also verifies 15s cap and immediate close/off stop.
    private static void awayThirdCheckE3() throws Exception {
        // E3-a: Split frame across pause > pollTimeoutMs (poll=200ms with writeTimeoutMs=400ms, pause=600ms) -> succeeds!
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            CountDownLatch done = new CountDownLatch(1);
            Thread srv = new Thread(() -> {
                try (Socket p = ss.accept()) {
                    BufferedInputStream in = new BufferedInputStream(p.getInputStream());
                    String key = "";
                    for (String h; !(h = readTestLine(in)).isEmpty(); ) {
                        if (h.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) {
                            key = h.substring(h.indexOf(':') + 1).trim();
                        }
                    }
                    OutputStream out = p.getOutputStream();
                    out.write(("HTTP/1.1 101 x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                            + AwaySocket.accepts(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    byte[] payload = "{\"t\":\"hello\"}".getBytes(StandardCharsets.UTF_8);
                    // Send header + first 4 bytes, pause 600ms (3x poll=200ms), then send the rest.
                    out.write(0x81);
                    out.write(payload.length);
                    out.write(payload, 0, 4);
                    out.flush();
                    Thread.sleep(600);
                    out.write(payload, 4, payload.length - 4);
                    out.flush();
                    done.await(10, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            }, "test-e3-split");
            srv.setDaemon(true);
            srv.start();
            try (AwaySocket s = AwaySocket.openPlain("ws://127.0.0.1:" + ss.getLocalPort() + "/v1/socket",
                    "Herald box key", 60, 400L)) {
                eq("{\"t\":\"hello\"}", s.read(), "E3-a: split frame across >pollMs pause read cleanly");
            } finally {
                done.countDown();
            }
        }

        // E3-c: Mid-frame silence past injected frameTimeoutMs (500ms, poll=200ms) -> times out!
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            CountDownLatch done = new CountDownLatch(1);
            Thread srv = new Thread(() -> {
                try (Socket p = ss.accept()) {
                    BufferedInputStream in = new BufferedInputStream(p.getInputStream());
                    String key = "";
                    for (String h; !(h = readTestLine(in)).isEmpty(); ) {
                        if (h.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) {
                            key = h.substring(h.indexOf(':') + 1).trim();
                        }
                    }
                    OutputStream out = p.getOutputStream();
                    out.write(("HTTP/1.1 101 x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                            + AwaySocket.accepts(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    byte[] payload = "{\"t\":\"stalled\"}".getBytes(StandardCharsets.UTF_8);
                    out.write(0x81);
                    out.write(payload.length);
                    out.write(payload, 0, 2);
                    out.flush();
                    done.await(10, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            }, "test-e3-cap");
            srv.setDaemon(true);
            srv.start();
            try (AwaySocket s = AwaySocket.openPlain("ws://127.0.0.1:" + ss.getLocalPort() + "/v1/socket",
                    "Herald box key", 60, 400L, 500L)) {
                long t0 = System.currentTimeMillis();
                try {
                    s.read();
                    throw new AssertionError("E3-c: expected SocketTimeoutException after frameTimeoutMs");
                } catch (SocketTimeoutException expected) {
                    long elapsed = System.currentTimeMillis() - t0;
                    check(elapsed >= 450 && elapsed < 2500, "E3-c: timed out at frameTimeoutMs (" + elapsed + "ms)");
                }
            } finally {
                done.countDown();
            }
        }

        // E3-b: Close and "off" (expectReplyWithin) MUST end a paused mid-frame read immediately (without waiting 15s)!
        for (boolean useOffDeadline : new boolean[]{false, true}) {
            try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
                CountDownLatch partialSent = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(1);
                Thread srv = new Thread(() -> {
                    try (Socket p = ss.accept()) {
                        BufferedInputStream in = new BufferedInputStream(p.getInputStream());
                        String key = "";
                        for (String h; !(h = readTestLine(in)).isEmpty(); ) {
                            if (h.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) {
                                key = h.substring(h.indexOf(':') + 1).trim();
                            }
                        }
                        OutputStream out = p.getOutputStream();
                        out.write(("HTTP/1.1 101 x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                                + AwaySocket.accepts(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        byte[] payload = "{\"t\":\"partial\"}".getBytes(StandardCharsets.UTF_8);
                        out.write(0x81);
                        out.write(payload.length);
                        out.write(payload, 0, 2);
                        out.flush();
                        partialSent.countDown();
                        done.await(10, TimeUnit.SECONDS);
                    } catch (Exception ignored) {}
                }, "test-e3-abort");
                srv.setDaemon(true);
                srv.start();
                try (AwaySocket s = AwaySocket.openPlain("ws://127.0.0.1:" + ss.getLocalPort() + "/v1/socket",
                        "Herald box key", 60, 400L)) {
                    AtomicReference<IOException> readErr = new AtomicReference<>();
                    Thread reader = new Thread(() -> {
                        try { s.read(); } catch (IOException e) { readErr.set(e); }
                    }, "test-e3-reader");
                    reader.setDaemon(true);
                    reader.start();
                    check(partialSent.await(3, TimeUnit.SECONDS), "E3-b: partial frame sent");
                    long startMs = System.currentTimeMillis();
                    if (useOffDeadline) {
                        s.expectReplyWithin(250L);
                    } else {
                        s.closeImmediate();
                    }
                    reader.join(2500);
                    long elapsed = System.currentTimeMillis() - startMs;
                    check(!reader.isAlive() && readErr.get() != null,
                            "E3-b (" + (useOffDeadline ? "off" : "close") + "): mid-frame read ended promptly (" + elapsed + "ms)");
                    check(elapsed < 1500, "E3-b: ended far before 15s frame timeout (" + elapsed + "ms)");
                } finally {
                    done.countDown();
                }
            }
        }
    }

    // good-test: E4 — caught PING/PONG blocking indefinitely on writeLock when server stops reading; also verifies
    // hanging write breaks while service stays ON (section 6).
    private static void awayThirdCheckE4() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;
        for (boolean sendPing : new boolean[]{false, true}) {
            try (ScenarioRelay relay = new ScenarioRelay()) {
                Fake f = new Fake();
                f.settings.put(at("away", Json.fields("server", relay.url)));
                relay.stallFirstSocket.set(true);
                AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                    @Override public String load() { return null; }
                    @Override public void save(String json) {}
                }, () -> now, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
                AwayLink link = new AwayLink(inbox, f.settings::away, null, () -> now, null, 60, 3000L, 600L);
                inbox.setSender(link);
                inbox.start();
                link.start();
                try {
                    inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                    inbox.setEnabled(true);
                    waitCondition(() -> relay.socketCount.get() == 1 && relay.activeSockets.get() == 1, 5000, "E4: connected");
                    String big = "{\"t\":\"pad\",\"d\":\"" + "x".repeat(50_000) + "\"}";
                    Thread writer = new Thread(() -> {
                        for (int k = 0; k < 400; k++) if (!link.send(big)) break;
                    }, "test-e4-writer");
                    writer.setDaemon(true);
                    writer.start();
                    // Wait until the write is genuinely blocked on the stalled socket (event wait, not fixed sleep!).
                    waitCondition(() -> link.activeWriteAgeMsForTest() >= 100L, 5000, "E4: writer blocked");
                    if (sendPing) {
                        synchronized (relay.wsOuts) {
                            writeServerWsFrame(relay.wsOuts.get(0), 0x89, new byte[0]);
                        }
                    }
                    // Service stays ON (we do NOT call setEnabled(false)): writeTimeoutMs (600ms) must free BOTH reader and writer!
                    long t0 = System.currentTimeMillis();
                    writer.join(4000);
                    long elapsed = System.currentTimeMillis() - t0;
                    check(!writer.isAlive(), "E4 (ping=" + sendPing + "): hanging write freed while service on (" + elapsed + "ms)");
                } finally {
                    link.close();
                    inbox.close();
                }
            }
        }
    }

    // good-test: E5 — caught all 6 concurrent-save undo rows (renewal, connect/unavailable, ended, off_done,
    // relink button answer, relink DELETE/left) losing server/phone updates when saves fail or succeed.
    private static void awayThirdCheckE5() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;

        // Row 1 (renewalLost): server `plan` renewal arrives during failing acceptPass -> renewal survives in memory & disk!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            st.armNext(true);
            AtomicInteger passCode = new AtomicInteger();
            Thread t = startBgStatus(() -> inbox.acceptPass(
                    makeTestPass("prod", sub, "monthly", now + 2L * 86400L, now - 10, now + 2L * 86400L),
                    makeTestTicket()), passCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "E5-1: acceptPass entered save");
            inbox.onServerPlan(sub, now + 5, now + 30L * 86400L, now + 30L * 86400L);
            st.release.countDown();
            t.join(3000);
            inbox.drain();
            eq(500, passCode.get(), "E5-1: acceptPass failed 500");
            eq(now + 30L * 86400L, inbox.currentPlan().end, "E5-1: +30d server renewal survived in memory");
            eq(inbox.saveJsonForTest(), st.disk, "E5-1: memory equals disk");
            clk.set(now + 86400L + 1);
            inbox.tick();
            eq("on", inbox.state(), "E5-1: still on after +1 day");
        }

        // Row 2 (unavailableStays): onConnected() arrives during failing acceptPass -> stays "on", NOT "unavailable"!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            inbox.onDisconnected();
            inbox.setUnavailable("no_connection");
            st.armNext(true);
            AtomicInteger passCode = new AtomicInteger();
            Thread t = startBgStatus(() -> inbox.acceptPass(
                    makeTestPass("prod", sub, "monthly", now + 2L * 86400L, now - 10, now + 2L * 86400L),
                    makeTestTicket()), passCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "E5-2: acceptPass entered save");
            inbox.onConnected();
            st.release.countDown();
            t.join(3000);
            inbox.drain();
            eq(500, passCode.get(), "E5-2: acceptPass failed 500");
            eq("on", inbox.state(), "E5-2: connected line stays on (not reverted to unavailable)");
            String owner = f.auth.authorize("Bearer " + pairPhone(f, "E5-2-p", "sender")).opaqueId();
            check(inbox.prepareNewLink(owner) != null, "E5-2: phone can join on connected line");
        }

        // Row 3 (endedLost): onServerEnded arrives during failing setEnabled(true) -> stays ended in memory & disk!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            st.armNext(true);
            AtomicInteger onCode = new AtomicInteger();
            Thread t = startBgStatus(() -> inbox.setEnabled(true), onCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "E5-3: setEnabled(true) entered save");
            inbox.onServerEnded(sub, now - 60);
            st.release.countDown();
            t.join(3000);
            inbox.drain();
            eq(500, onCode.get(), "E5-3: setEnabled(true) failed 500");
            eq("ended", inbox.state(), "E5-3: server ended survived in memory");
            eq(Boolean.TRUE, Json.parse(st.disk).get("plan_ended"), "E5-3: server ended persisted on disk");
            eq(inbox.saveJsonForTest(), st.disk, "E5-3: memory equals disk");
        }

        // Row 4 (offDoneThenOnFails): onOffDone arrives during failing setEnabled(true) -> deleted box stays null!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            inbox.setEnabled(false);
            st.armNext(true);
            AtomicInteger onCode = new AtomicInteger();
            Thread t = startBgStatus(() -> inbox.setEnabled(true), onCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "E5-4: setEnabled(true) entered save");
            Thread offDoneThread = new Thread(inbox::onOffDone, "test-e5-offdone");
            offDoneThread.setDaemon(true);
            offDoneThread.start();
            waitCondition(() -> inbox.boxSnapshot().box == null, 3000, "E5-4: onOffDone cleared box");
            st.release.countDown();
            t.join(3000);
            offDoneThread.join(3000);
            inbox.drain();
            eq(500, onCode.get(), "E5-4: setEnabled(true) failed 500");
            eq(null, inbox.boxSnapshot().box, "E5-4: deleted box NOT resurrected in memory");
            eq(null, Json.parse(st.disk).get("box"), "E5-4: deleted box NOT resurrected on disk");
            eq(inbox.saveJsonForTest(), st.disk, "E5-4: memory equals disk");
        }

        // Row 5 (relinkAnswerLost): button pressed on old link's shown card during failing relink commit -> answer preserved!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "E5-5-p", "sender"));
            inbox.commitNewLink(cli.opaqueId(), inbox.prepareNewLink(cli.opaqueId()));
            inbox.drain();
            String lid = (String) inbox.boxSnapshot().links.get(0).get("link");
            String mid = "e5000000000000000000000000000005";
            inbox.testMessage(lid, mid, 1, now + 3600L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards",
                            Json.fields("message", "Dinner?", "buttons", List.of(Json.fields("id", "yes", "label", "Yes")))));
            inbox.drain();
            CardBoard.Entry shown = f.cards.showing().get(0);
            f.cards.attached(shown.spec, f.now);
            inbox.drain();
            eq("shown", inbox.entrySnapshot(lid, mid).state, "E5-5: card shown before relink");

            AwayInbox.PreparedLink prep = inbox.prepareNewLink(cli.opaqueId());
            st.armNext(true);
            AtomicInteger commitCode = new AtomicInteger();
            Thread t = startBgStatus(() -> inbox.commitNewLink(cli.opaqueId(), prep), commitCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "E5-5: commitNewLink entered save");
            synchronized (f.cards) { inbox.ended(shown.spec.id, "button", "yes"); }
            st.release.countDown();
            t.join(3000);
            inbox.abortNewLink(prep.linkId);
            inbox.drain();
            eq(500, commitCode.get(), "E5-5: commitNewLink failed 500");
            eq("answered", inbox.entrySnapshot(lid, mid).state, "E5-5: pressed answer survived failing relink");
            eq("yes", inbox.entrySnapshot(lid, mid).reply, "E5-5: button reply survived failing relink");
            eq(inbox.saveJsonForTest(), st.disk, "E5-5: memory equals disk");
            AwayInbox restarted = new AwayInbox(f.cards, f.auth, st, clk::get, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            restarted.start();
            eq("answered", restarted.entrySnapshot(lid, mid).state, "E5-5: answer survived restart");
            eq("yes", restarted.entrySnapshot(lid, mid).reply, "E5-5: reply survived restart");
        }

        // Row 6a (deleteDuringRelink) & Row 6b (leftDuringRelink): DELETE or server `left` during failing relink -> old link stays gone!
        for (boolean isLeft : new boolean[]{false, true}) {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "E5-6-p", "sender"));
            inbox.commitNewLink(cli.opaqueId(), inbox.prepareNewLink(cli.opaqueId()));
            inbox.drain();
            String lid = (String) inbox.boxSnapshot().links.get(0).get("link");
            AwayInbox.PreparedLink prep = inbox.prepareNewLink(cli.opaqueId());
            st.armNext(true);
            AtomicInteger commitCode = new AtomicInteger();
            Thread t = startBgStatus(() -> inbox.commitNewLink(cli.opaqueId(), prep), commitCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "E5-6: commitNewLink entered save");
            Thread delThread = null;
            if (isLeft) {
                inbox.onLeft(lid);
            } else {
                AtomicInteger delCode = new AtomicInteger();
                delThread = startBgStatus(() -> inbox.deleteLinkForOwner(cli.opaqueId()), delCode);
                waitCondition(() -> !inbox.hasLinkForOwner(cli.opaqueId()), 3000, "E5-6: DELETE removed link");
            }
            st.release.countDown();
            t.join(3000);
            if (delThread != null) delThread.join(3000);
            inbox.abortNewLink(prep.linkId);
            inbox.drain();
            eq(500, commitCode.get(), "E5-6 (" + (isLeft ? "left" : "DELETE") + "): commit failed 500");
            check(!inbox.hasLinkForOwner(cli.opaqueId()), "E5-6 (" + (isLeft ? "left" : "DELETE") + "): old link stays gone");
            check(inbox.pendingUnlinks().contains(lid), "E5-6 (" + (isLeft ? "left" : "DELETE") + "): old unlink queued");
            eq(inbox.saveJsonForTest(), st.disk, "E5-6: memory equals disk");
            AwayInbox restarted = new AwayInbox(f.cards, f.auth, st, clk::get, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            restarted.start();
            check(!restarted.hasLinkForOwner(cli.opaqueId()), "E5-6: old link stays gone after restart");
        }

        // Also: succeeding commitNewLink and succeeding acceptPass with concurrent `plan` renewal keep renewal on disk!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "E5-ok-p", "sender"));
            AwayInbox.PreparedLink prep = inbox.prepareNewLink(cli.opaqueId());
            st.armNext(false);
            AtomicInteger commitCode = new AtomicInteger();
            Thread t = startBgStatus(() -> inbox.commitNewLink(cli.opaqueId(), prep), commitCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "E5-ok: commit entered save");
            inbox.onServerPlan(sub, now + 9, now + 30L * 86400L, now + 30L * 86400L);
            st.release.countDown();
            t.join(3000);
            eq(200, commitCode.get(), "E5-ok: commit succeeded");
            eq(now + 30L * 86400L, inbox.currentPlan().end, "E5-ok: concurrent plan renewal kept");
            eq(inbox.saveJsonForTest(), st.disk, "E5-ok: disk equals memory immediately after concurrent renewal");

            // Same check for succeeding acceptPass (commitOrUndoLocked): concurrent plan renewal stays on disk.
            st.armNext(false);
            AtomicInteger passCode = new AtomicInteger();
            Thread pt = startBgStatus(() -> inbox.acceptPass(
                    makeTestPass("prod", sub, "monthly", now + 35L * 86400L, now + 15, now + 35L * 86400L),
                    makeTestTicket()), passCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "E5-ok-pass: acceptPass entered save");
            inbox.onServerPlan(sub, now + 20, now + 60L * 86400L, now + 60L * 86400L);
            st.release.countDown();
            pt.join(3000);
            eq(200, passCode.get(), "E5-ok-pass: acceptPass succeeded");
            eq(now + 60L * 86400L, inbox.currentPlan().end, "E5-ok-pass: concurrent +60d plan kept");
            eq(inbox.saveJsonForTest(), st.disk, "E5-ok-pass: disk equals memory after concurrent renewal");
        }
    }

    // good-test: E6 — caught HeraldService away.json load reading unbounded multi-MB files before checking length.
    private static void awayThirdCheckE6() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;

        // Build a valid saved-state JSON string to pad to exact 8 MB and 8 MB + 1 bytes.
        Fake baseFake = new Fake();
        baseFake.now = now * 1000L;
        baseFake.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
        TrapStore seedStore = new TrapStore();
        AwayInbox seed = makeOnlineInbox(baseFake, seedStore, new AtomicLong(now), true);
        String validJson = seed.saveJsonForTest();
        byte[] validBytes = validJson.getBytes(StandardCharsets.UTF_8);
        int limit = (int) AwayInbox.MAX_STORE_BYTES;
        eq(8 * 1024 * 1024, limit, "E6: MAX_STORE_BYTES is 8 MB");

        // E6-a: Valid away.json at 8 MB + 1 bytes -> put aside to away.json.corrupt, starts clean "off".
        File dirOver = new File(PureTest.testRoot, "e6-over-" + System.nanoTime());
        check(dirOver.mkdirs(), "E6-a: mkdirs");
        File overFile = new File(dirOver, "away.json");
        try {
            byte[] overBytes = new byte[limit + 1];
            System.arraycopy(validBytes, 0, overBytes, 0, validBytes.length);
            Arrays.fill(overBytes, validBytes.length, overBytes.length, (byte) ' ');
            Files.write(overFile.toPath(), overBytes);
            List<String> logs = new ArrayList<>();
            Fake f = new Fake();
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, AwayInbox.fileStore(dirOver, logs::add),
                    () -> now, () -> true, () -> "TV", () -> AwayLink.serverFrom(f.settings.away()),
                    AwayKeys::forServer, logs::add, false);
            inbox.start();
            eq("off", inbox.state(), "E6-a: 8 MB + 1 file starts off");
            check(!inbox.visible(), "E6-a: 8 MB + 1 file not visible");
            check(!overFile.exists(), "E6-a: away.json removed/renamed");
            File aside = new File(dirOver, "away.json.corrupt");
            check(aside.exists() && aside.length() == limit + 1, "E6-a: oversized file moved to away.json.corrupt");
        } finally {
            new File(dirOver, "away.json").delete();
            new File(dirOver, "away.json.corrupt").delete();
            dirOver.delete();
        }

        // E6-b: Valid away.json at EXACTLY 8 MB -> loads cleanly as "on".
        File dirExact = new File(PureTest.testRoot, "e6-exact-" + System.nanoTime());
        check(dirExact.mkdirs(), "E6-b: mkdirs");
        File exactFile = new File(dirExact, "away.json");
        try {
            byte[] exactBytes = new byte[limit];
            System.arraycopy(validBytes, 0, exactBytes, 0, validBytes.length);
            Arrays.fill(exactBytes, validBytes.length, exactBytes.length, (byte) ' ');
            Files.write(exactFile.toPath(), exactBytes);
            Fake f = new Fake();
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, AwayInbox.fileStore(dirExact, msg -> {}),
                    () -> now, () -> true, () -> "TV", () -> AwayLink.serverFrom(f.settings.away()),
                    AwayKeys::forServer, false);
            inbox.start();
            eq("on", inbox.state(), "E6-b: exact 8 MB valid file loads cleanly");
            check(exactFile.exists(), "E6-b: exact 8 MB file kept");
            check(!new File(dirExact, "away.json.corrupt").exists(), "E6-b: no corrupt file created");
        } finally {
            exactFile.delete();
            dirExact.delete();
        }

        // E6-c: Huge 3 GB sparse file -> rejected by length() BEFORE reading (Files.readAllBytes would OOM!).
        File dirHuge = new File(PureTest.testRoot, "e6-huge-" + System.nanoTime());
        check(dirHuge.mkdirs(), "E6-c: mkdirs");
        File hugeFile = new File(dirHuge, "away.json");
        try {
            try (RandomAccessFile raf = new RandomAccessFile(hugeFile, "rw")) {
                raf.setLength(3L * 1024L * 1024L * 1024L);
            }
            Fake f = new Fake();
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, AwayInbox.fileStore(dirHuge, msg -> {}),
                    () -> now, () -> true, () -> "TV", () -> AwayLink.serverFrom(f.settings.away()),
                    AwayKeys::forServer, false);
            inbox.start();
            eq("off", inbox.state(), "E6-c: 3 GB sparse file rejected by length before reading");
            check(!hugeFile.exists(), "E6-c: sparse away.json put aside");
            check(new File(dirHuge, "away.json.corrupt").exists(), "E6-c: sparse file moved to away.json.corrupt");
        } finally {
            new File(dirHuge, "away.json").delete();
            new File(dirHuge, "away.json.corrupt").delete();
            dirHuge.delete();
        }

        // E6-d: Directory named away.json -> put aside cleanly; normal fileStore save+load roundtrip works.
        File dirIrreg = new File(PureTest.testRoot, "e6-dir-" + System.nanoTime());
        check(dirIrreg.mkdirs(), "E6-d: mkdirs");
        File fakeDir = new File(dirIrreg, "away.json");
        check(fakeDir.mkdirs(), "E6-d: create away.json directory");
        try {
            AwayInbox.Store fs = AwayInbox.fileStore(dirIrreg, msg -> {});
            eq(null, fs.load(), "E6-d: directory at away.json returns null and is put aside");
            check(!fakeDir.exists(), "E6-d: directory moved aside");
            fs.save(validJson);
            eq(validJson, fs.load(), "E6-d: fileStore save+load roundtrip exact");
            // Hard write guard: fileStore.save refuses > 8 MB without touching the existing valid away.json.
            String over8Mb = validJson + " ".repeat(limit + 1 - validBytes.length);
            boolean refused = false;
            try { fs.save(over8Mb); } catch (IOException expected) { refused = true; }
            check(refused, "E6-d: fileStore.save refuses > 8 MB text");
            eq(validJson, fs.load(), "E6-d: existing valid away.json untouched after > 8 MB write refusal");
        } finally {
            new File(dirIrreg, "away.json").delete();
            new File(dirIrreg, "away.json.corrupt").delete();
            dirIrreg.delete();
        }
    }

    // good-test: E6 write limits — store stops taking new msgs/links from 6 MB on, refuses writes > 8 MB,
    // keeps every link across restart, and resumes taking msgs once confirmed answers free space.
    private static void store_never_outgrows_its_reader() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;
        eq(6L * 1024L * 1024L, AwayInbox.SOFT_STORE_BYTES, "E6-write: soft limit is 6 MB");
        eq(8L * 1024L * 1024L, AwayInbox.MAX_STORE_BYTES, "E6-write: hard limit is 8 MB");

        File dir = new File(PureTest.testRoot, "e6-grow-" + System.nanoTime());
        check(dir.mkdirs(), "E6-grow: mkdirs");
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", relay.url)));
            AwayInbox.Store fileStore = AwayInbox.fileStore(dir, msg -> {});
            AtomicLong clk = new AtomicLong(now);
            AtomicBoolean screenFlag = new AtomicBoolean(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, fileStore, clk::get, screenFlag::get, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            f.cards.setAway(inbox);
            f.auth.setOnRemoved(inbox::onClientRemoved);
            inbox.setRunner(f.api.companion::handleAway);
            List<String> sent = java.util.Collections.synchronizedList(new ArrayList<>());
            inbox.setSender(j -> { sent.add(j); return true; });
            inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
            inbox.setEnabled(true);
            String boxId = inbox.boxSnapshot().boxId;
            inbox.setBox(boxId + "." + AwaySeal.toBase64Url(new byte[16]), now + 86400L);
            inbox.onConnected();
            inbox.onServerPlan(sub, now - 60, now + 86400L, now + 86400L);

            // Pair 5 phones: link 4 of them, keep phone5 unlinked to test new-link refusal at >= 6 MB.
            List<Auth.Client> linkedPhones = new ArrayList<>();
            List<String> linkIds = new ArrayList<>();
            List<byte[]> linkKeys = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Auth.Client c = f.auth.authorize("Bearer " + pairPhone(f, "Grow-" + i, "sender"));
                linkedPhones.add(c);
                AwayInbox.PreparedLink p = inbox.prepareNewLink(c.opaqueId());
                inbox.commitNewLink(c.opaqueId(), p);
                linkIds.add(p.linkId);
                linkKeys.add(AwaySeal.fromBase64Url(p.keyB64));
            }
            Auth.Client phone5 = f.auth.authorize("Bearer " + pairPhone(f, "Grow-5", "sender"));

            // Create 1 shown card on link 0 so we verify "ending" still works at >= 6 MB.
            String shownId = "a0000000000000000000000000000001";
            inbox.testMessage(linkIds.get(0), shownId, 1, now + 3600L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards",
                            Json.fields("message", "Keep me", "buttons", List.of(Json.fields("id", "ok", "label", "OK")))));
            inbox.drain();
            CardBoard.Entry shownEntry = f.cards.showing().get(0);
            f.cards.attached(shownEntry.spec, f.now);
            screenFlag.set(false);

            // Fill 4 links with unconfirmed answers (reply + sealed_out) to ~5.93 MB (just under 6 MB).
            String bigReply = "r".repeat(1200);
            int seqPerLink = 2;
            List<long[]> unconfirmedSeqs = new ArrayList<>(); // [linkIdx, atSeq]
            File awayFile = new File(dir, "away.json");
            while (awayFile.length() < AwayInbox.SOFT_STORE_BYTES - 18_000L) {
                long rem = AwayInbox.SOFT_STORE_BYTES - awayFile.length();
                int batchSize = rem > 500_000L ? 40 : (rem > 100_000L ? 5 : 1);
                for (int batch = 0; batch < batchSize && seqPerLink < 950; batch++) {
                    for (int li = 0; li < 4; li++) {
                        String mid = String.format("b%x%030x", li, seqPerLink);
                        inbox.testMessage(linkIds.get(li), mid, seqPerLink, now + 3600L, null,
                                new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "x")));
                        inbox.testEnds(linkIds.get(li), mid, "button", bigReply);
                        unconfirmedSeqs.add(new long[]{li, inbox.entrySnapshot(linkIds.get(li), mid).at});
                    }
                    seqPerLink++;
                }
                inbox.drain();
            }
            check(awayFile.length() < AwayInbox.SOFT_STORE_BYTES,
                    "E6-grow: pre-fill stayed below 6 MB (" + awayFile.length() + ")");

            // Step across 6 MB using real sealed onMsg frames (within PLAIN_LIMIT=2048 and WAITING=20)!
            int msgStep = 0;
            String msgText = "m".repeat(1500);
            while (awayFile.length() < AwayInbox.SOFT_STORE_BYTES && msgStep < 20) {
                String mid = String.format("c0%030x", seqPerLink);
                String upJson = Json.stringify(Json.fields("id", mid, "seq", seqPerLink, "exp", now + 3600L,
                        "req", Json.fields("method", "POST", "path", "/v1/companion/cards",
                                "body", Json.fields("message", msgText))));
                String sealed = AwaySeal.seal(linkKeys.get(0), boxId, linkIds.get(0), "up", upJson);
                AwayInbox.Ack ack = inbox.onMsg(linkIds.get(0), mid, sealed);
                check(ack != null && !ack.bad, "E6-grow: msg below 6 MB was taken cleanly (step " + msgStep + ")");
                inbox.drain();
                seqPerLink++;
                msgStep++;
            }
            check(awayFile.length() >= AwayInbox.SOFT_STORE_BYTES && awayFile.length() <= AwayInbox.MAX_STORE_BYTES,
                    "E6-grow: away.json crossed 6 MB and stayed <= 8 MB (" + awayFile.length() + ")");

            // At >= 6 MB: (1) new msg is NOT taken (no ack); (2) new link is refused with 500; (3) ending still works!
            sent.clear();
            String refusedId = String.format("d0%030x", seqPerLink);
            String refusedUp = Json.stringify(Json.fields("id", refusedId, "seq", seqPerLink, "exp", now + 3600L,
                    "req", Json.fields("method", "POST", "path", "/v1/companion/cards",
                            "body", Json.fields("message", "after limit"))));
            String refusedSealed = AwaySeal.seal(linkKeys.get(0), boxId, linkIds.get(0), "up", refusedUp);
            eq(null, inbox.onMsg(linkIds.get(0), refusedId, refusedSealed), "E6-grow: new msg at >= 6 MB returns null");
            inbox.drain();
            check(sent.stream().noneMatch(s -> s.contains(refusedId)), "E6-grow: no ack sent for refused msg");
            eq(null, inbox.entrySnapshot(linkIds.get(0), refusedId), "E6-grow: refused msg not stored");

            try {
                inbox.prepareAndQueueLink(phone5.opaqueId());
                throw new AssertionError("E6-grow: expected 500 for new link at >= 6 MB");
            } catch (Api.Failure expected) {
                eq(500, expected.status, "E6-grow: new link refused with 500 like failed save");
            }

            // Ending a shown card still works at >= 6 MB!
            synchronized (f.cards) { inbox.ended(shownEntry.spec.id, "button", "ok"); }
            inbox.drain();
            eq("answered", inbox.entrySnapshot(linkIds.get(0), shownId).state, "E6-grow: ending card works at >= 6 MB");
            check(awayFile.length() <= AwayInbox.MAX_STORE_BYTES, "E6-grow: file still <= 8 MB after ending");

            // Verify removing a link and turning "off" ALSO go on at >= 6 MB (on cloned copies so dir keeps all 4 links!).
            String snap6Mb = Files.readString(awayFile.toPath(), StandardCharsets.UTF_8);
            for (boolean doOff : new boolean[]{false, true}) {
                TrapStore cloneStore = new TrapStore();
                cloneStore.disk = snap6Mb;
                AwayInbox clone = new AwayInbox(f.cards, f.auth, cloneStore, clk::get, () -> false, () -> "TV",
                        () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
                clone.start();
                if (doOff) {
                    clone.setEnabled(false);
                    eq("off", clone.state(), "E6-grow: off succeeds at >= 6 MB");
                    check(cloneStore.disk.length() < 10_000, "E6-grow: off shrank stored JSON");
                } else {
                    clone.deleteLinkForOwner(linkedPhones.get(3).opaqueId());
                    clone.drain();
                    eq(3, clone.linkCount(), "E6-grow: removing link succeeds at >= 6 MB");
                    check(cloneStore.disk.length() < snap6Mb.length(), "E6-grow: removing link shrank stored JSON");
                }
            }

            // Hard > 8 MB write refusal in AwayInbox: store.save must NOT be called and counts as failed save!
            {
                TrapStore hardStore = new TrapStore();
                hardStore.disk = snap6Mb;
                AwayInbox hardInbox = new AwayInbox(f.cards, f.auth, hardStore, clk::get, () -> false, () -> "TV",
                        () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
                hardInbox.start();
                // Add 3 waiting cards of 1 MB each via testMessage so serialized JSON is ~9 MB (> 8 MB), then drain!
                String hugeCard = "z".repeat(1_000_000);
                for (int k = 0; k < 3; k++) {
                    hardInbox.testMessage(linkIds.get(0), String.format("e0%030x", 960 + k), 960 + k, now + 3600L, null,
                            new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", hugeCard)));
                }
                check(hardInbox.saveJsonForTest().length() > AwayInbox.MAX_STORE_BYTES,
                        "E6-grow: test snapshot actually > 8 MB (" + hardInbox.saveJsonForTest().length() + ")");
                int savesBefore = hardStore.saves.get();
                hardInbox.drain();
                eq(savesBefore, hardStore.saves.get(), "E6-grow: > 8 MB snapshot NOT written to store");
                eq(snap6Mb, hardStore.disk, "E6-grow: disk untouched when snapshot exceeds 8 MB");
            }

            // RESTART from the real fileStore on disk: every link must still be there!
            // Stand-in server behaves like the real server: delivers waitingMsgs ONLY on each new WebSocket
            // connection (never re-sends on the same line) and drops a waiting message only once acked (F1).
            Map<String, Object> waitingMsg = Json.fields("t", "msg", "link", linkIds.get(0), "id", refusedId, "sealed", refusedSealed);
            relay.waitingMsgs.add(waitingMsg);
            AwayInbox restarted = new AwayInbox(f.cards, f.auth, fileStore, clk::get, () -> false, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            restarted.setRunner(f.api.companion::handleAway);
            AwayLink link = new AwayLink(restarted, f.settings::away, null, clk::get, null, 30, 3000L);
            restarted.setSender(link);
            restarted.start();
            link.start();
            try {
                eq("on", restarted.state(), "E6-grow: restarted cleanly as on");
                eq(4, restarted.linkCount(), "E6-grow: all 4 links survived restart");
                for (Auth.Client c : linkedPhones) {
                    check(restarted.hasLinkForOwner(c.opaqueId()), "E6-grow: link survived restart for " + c.name);
                }
                check(awayFile.exists() && !new File(dir, "away.json.corrupt").exists(),
                        "E6-grow: away.json kept intact (not put aside)");

                // Connection #1 delivers waitingMsg while store is >= 6 MB -> TV drops it (no ack), keeps line up.
                waitCondition(() -> relay.connectDelivered.get() >= 1 && relay.activeSockets.get() == 1, 5000,
                        "E6-grow: restarted TV connected to relay and received initial waiting msg");
                // Confirm a small batch first so file shrinks below 6 MB but stays >= 5 MB (1 MB hysteresis):
                // TV must NOT bounce the line yet!
                int smallBatch = Math.min(250, unconfirmedSeqs.size() / 4);
                for (int i = 0; i < smallBatch; i++) {
                    long[] pair = unconfirmedSeqs.get(i);
                    relay.sendToLatest(Json.fields("t", "got", "link", linkIds.get((int) pair[0]), "seq", pair[1]));
                }
                waitCondition(() -> awayFile.length() < AwayInbox.SOFT_STORE_BYTES, 10_000,
                        "E6-grow: small batch shrank away.json below 6 MB");
                check(awayFile.length() >= AwayInbox.SOFT_STORE_BYTES - 1024L * 1024L,
                        "E6-grow: after small batch away.json still >= 5 MB (" + awayFile.length() + ")");
                eq(1, relay.socketCount.get(), "E6-grow: line did NOT bounce before 1 MB below soft limit");
                check(relay.frames.stream().noneMatch(m -> "ack".equals(m.get("t")) && refusedId.equals(m.get("id"))),
                        "E6-grow: no ack sent for msg that arrived while >= 6 MB");

                // Confirm remaining answers -> away.json drops well below 5 MB -> TV closes line #1 ONCE,
                // reconnects on line #2, server delivers waitingMsg ONLY on the new line, and TV takes & acks it!
                for (int i = smallBatch; i < unconfirmedSeqs.size(); i++) {
                    long[] pair = unconfirmedSeqs.get(i);
                    relay.sendToLatest(Json.fields("t", "got", "link", linkIds.get((int) pair[0]), "seq", pair[1]));
                }
                waitCondition(() -> awayFile.length() < AwayInbox.SOFT_STORE_BYTES - 1024L * 1024L, 10_000,
                        "E6-grow: confirmed answers shrank away.json > 1 MB below 6 MB");
                waitCondition(() -> relay.socketCount.get() >= 2
                                && relay.frames.stream().anyMatch(m -> "ack".equals(m.get("t"))
                                        && refusedId.equals(m.get("id")) && !Boolean.TRUE.equals(m.get("bad"))),
                        15_000, "E6-grow: TV reconnected once and took waiting msg delivered on the new line");
                eq(2, relay.socketCount.get(), "E6-grow: reconnected exactly once (no reconnect loop)");
                check(relay.waitingMsgs.isEmpty(), "E6-grow: real-behavior server cleared waiting msg after ack");
                check(restarted.entrySnapshot(linkIds.get(0), refusedId) != null,
                        "E6-grow: new message stored after reconnect");
                // New link also works again!
                check(restarted.prepareAndQueueLink(phone5.opaqueId()) != null,
                        "E6-grow: new link allowed again after answers confirmed");
            } finally {
                link.close();
                restarted.close();
            }
        } finally {
            new File(dir, "away.json").delete();
            new File(dir, "away.json.corrupt").delete();
            dir.delete();
        }
    }

    private static void awayThirdCheckSection6() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;

        // S6-1, S6-2, S6-3: Compare ENTIRE stored JSON before vs after failed save on every mutator
        // (first pass, first on, newer pass, first link save, first link commit, relink save, relink commit, off)
        // AND Auth removal during failing relink commit!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, st, clk::get, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            f.cards.setAway(inbox);
            f.auth.setOnRemoved(inbox::onClientRemoved);

            java.util.function.BiConsumer<String, Runnable> assertFullRollback = (name, op) -> {
                String beforeMem = inbox.saveJsonForTest();
                String beforeDisk = st.disk;
                st.failAll = true;
                int got = 0;
                try { op.run(); } catch (Api.Failure e) { got = e.status; }
                st.failAll = false;
                eq(500, got, "S6-rollback (" + name + "): expected 500");
                eq(beforeMem, inbox.saveJsonForTest(), "S6-rollback (" + name + "): entire memory JSON identical to before");
                eq(beforeDisk, st.disk, "S6-rollback (" + name + "): disk untouched");
            };

            assertFullRollback.accept("first pass", () -> inbox.acceptPass(
                    makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket()));
            inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
            inbox.drain();

            assertFullRollback.accept("first on", () -> inbox.setEnabled(true));
            inbox.setEnabled(true);
            inbox.setBox(inbox.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), now + 86400L);
            inbox.onConnected();
            inbox.onServerPlan(sub, now - 60, now + 86400L, now + 86400L);
            inbox.drain();

            assertFullRollback.accept("newer pass", () -> inbox.acceptPass(
                    makeTestPass("prod", sub, "monthly", now + 2L * 86400L, now - 10, now + 2L * 86400L), makeTestTicket()));

            Auth.Client c = f.auth.authorize("Bearer " + pairPhone(f, "S6-relink", "sender"));
            assertFullRollback.accept("first link prepare", () -> inbox.prepareNewLink(c.opaqueId()));
            AwayInbox.PreparedLink p1 = inbox.prepareNewLink(c.opaqueId());
            assertFullRollback.accept("first link commit", () -> inbox.commitNewLink(c.opaqueId(), p1));
            inbox.abortNewLink(p1.linkId);
            inbox.commitNewLink(c.opaqueId(), inbox.prepareNewLink(c.opaqueId()));
            inbox.drain();
            String oldLid = (String) inbox.boxSnapshot().links.get(0).get("link");

            // Phone joins AGAIN: both prepare failure and commit failure keep entire memory JSON identical (old link kept!).
            assertFullRollback.accept("relink prepare", () -> inbox.prepareNewLink(c.opaqueId()));
            AwayInbox.PreparedLink p2 = inbox.prepareNewLink(c.opaqueId());
            assertFullRollback.accept("relink commit", () -> inbox.commitNewLink(c.opaqueId(), p2));
            eq(1, inbox.linkCount(), "S6-relink: old link still present after failed relink commit");
            eq(oldLid, inbox.boxSnapshot().links.get(0).get("link"), "S6-relink: exact old link id preserved");
            inbox.abortNewLink(p2.linkId);
            inbox.drain();
            assertFullRollback.accept("off", () -> inbox.setEnabled(false));

            // Auth removal during failing relink commit: removed phone must NOT get old link back!
            AwayInbox.PreparedLink p3 = inbox.prepareNewLink(c.opaqueId());
            st.armNext(true);
            AtomicInteger rc = new AtomicInteger();
            Thread t = startBgStatus(() -> inbox.commitNewLink(c.opaqueId(), p3), rc);
            check(st.entered.await(3, TimeUnit.SECONDS), "S6-relink-auth: commit entered save");
            f.auth.remove(c);
            st.release.countDown();
            t.join(3000);
            inbox.abortNewLink(p3.linkId);
            inbox.drain();
            eq(500, rc.get(), "S6-relink-auth: commit failed 500");
            check(!inbox.hasLinkForOwner(c.opaqueId()), "S6-relink-auth: removed phone did NOT get old link back");
            check(inbox.pendingUnlinks().contains(oldLid), "S6-relink-auth: old link unlink queued");
            eq(inbox.saveJsonForTest(), st.disk, "S6-relink-auth: memory equals disk");
        }

        // S6-7: Real openPlain ping on a silent server (verifies PING fires after ~1s, PONG keeps line alive,
        // and no PONG after next PING throws SocketTimeoutException!).
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            AtomicInteger pingsSeen = new AtomicInteger();
            AtomicBoolean replyNextPing = new AtomicBoolean(true);
            CountDownLatch gotFirstPing = new CountDownLatch(1);
            Thread srv = new Thread(() -> {
                try (Socket p = ss.accept()) {
                    BufferedInputStream in = new BufferedInputStream(p.getInputStream());
                    String key = "";
                    for (String h; !(h = readTestLine(in)).isEmpty(); ) {
                        if (h.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) {
                            key = h.substring(h.indexOf(':') + 1).trim();
                        }
                    }
                    OutputStream out = p.getOutputStream();
                    out.write(("HTTP/1.1 101 x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                            + AwaySocket.accepts(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    DataInputStream din = new DataInputStream(in);
                    while (true) {
                        int b0 = din.read();
                        if (b0 < 0) return;
                        int b1 = din.readUnsignedByte();
                        int op = b0 & 0x0f;
                        int len = b1 & 0x7f;
                        byte[] mask = new byte[4];
                        din.readFully(mask);
                        byte[] body = new byte[len];
                        din.readFully(body);
                        for (int i = 0; i < len; i++) body[i] ^= mask[i & 3];
                        if (op == 9) {
                            pingsSeen.incrementAndGet();
                            gotFirstPing.countDown();
                            if (replyNextPing.getAndSet(false)) {
                                writeServerWsFrame(out, 0x8a, body);
                                writeServerWsText(out, "{\"t\":\"after_pong\"}");
                            }
                        } else if (op == 8) {
                            return;
                        }
                    }
                } catch (Exception ignored) {}
            }, "test-s6-ping");
            srv.setDaemon(true);
            srv.start();
            // Use writeTimeoutMs=400ms so pollTimeoutMs=200ms (5x shorter than pingSeconds=1s!):
            // catches never-pinging, pinging every poll interval, AND unanswered-ping timeout!
            try (AwaySocket s = AwaySocket.openPlain("ws://127.0.0.1:" + ss.getLocalPort() + "/v1/socket",
                    "Herald box key", 1, 400L)) {
                long t0 = System.currentTimeMillis();
                String msg = s.read();
                long elapsed1 = System.currentTimeMillis() - t0;
                eq("{\"t\":\"after_pong\"}", msg, "S6-ping: line stayed alive after PONG and read text");
                check(gotFirstPing.await(1, TimeUnit.SECONDS) && pingsSeen.get() == 1, "S6-ping: openPlain sent real PING");
                check(elapsed1 >= 800, "S6-ping: waited ~1s ping interval, not 200ms poll interval (" + elapsed1 + "ms)");
                // Second read: server stays silent on 2nd PING -> must throw SocketTimeoutException!
                try {
                    s.read();
                    throw new AssertionError("S6-ping: expected SocketTimeoutException on unanswered PING");
                } catch (SocketTimeoutException expected) {
                    check(pingsSeen.get() >= 2, "S6-ping: sent 2nd PING before timing out");
                }
            }
        }

        // S6-7b: openPlain does NOT wait on a busy writer when it is time to PING (aborts at ~1s ping interval, not 30s!).
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            CountDownLatch done = new CountDownLatch(1);
            Thread srv = new Thread(() -> {
                try (Socket p = ss.accept()) {
                    BufferedInputStream in = new BufferedInputStream(p.getInputStream());
                    String key = "";
                    for (String h; !(h = readTestLine(in)).isEmpty(); ) {
                        if (h.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) {
                            key = h.substring(h.indexOf(':') + 1).trim();
                        }
                    }
                    OutputStream out = p.getOutputStream();
                    out.write(("HTTP/1.1 101 x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                            + AwaySocket.accepts(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    // Never read again: fill TCP send buffer so writer blocks inside writeLock!
                    done.await(15, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            }, "test-s6-ping-busy");
            srv.setDaemon(true);
            srv.start();
            try (AwaySocket s = AwaySocket.openPlain("ws://127.0.0.1:" + ss.getLocalPort() + "/v1/socket",
                    "Herald box key", 1, 30_000L)) {
                String big = "{\"t\":\"pad\",\"d\":\"" + "x".repeat(50_000) + "\"}";
                Thread writer = new Thread(() -> {
                    for (int k = 0; k < 400; k++) {
                        try { s.send(big); } catch (IOException stop) { break; }
                    }
                }, "test-s6-busy-writer");
                writer.setDaemon(true);
                writer.start();
                waitCondition(() -> s.writeAgeMs() >= 100L, 5000, "S6-ping-busy: writer blocked inside writeLock");
                long t0 = System.currentTimeMillis();
                try {
                    s.read();
                    throw new AssertionError("S6-ping-busy: expected SocketTimeoutException when ping hits busy writer");
                } catch (SocketTimeoutException expected) {
                    long elapsed = System.currentTimeMillis() - t0;
                    check(elapsed < 4000, "S6-ping-busy: aborted at ping interval without waiting 30s (" + elapsed + "ms)");
                }
                writer.join(2000);
                check(!writer.isAlive(), "S6-ping-busy: stalled writer freed when ping closed socket");
            } finally {
                done.countDown();
            }
        }

        // S6-8: `server_ended` survives restart even while clock is still before plan.end!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            inbox.onServerEnded(sub, now - 60);
            inbox.drain();
            eq("ended", inbox.state(), "S6-server_ended: ended before restart");
            check(Boolean.TRUE.equals(Json.parse(st.disk).get("server_ended")), "S6-server_ended: persisted on disk");
            AwayInbox restarted = new AwayInbox(f.cards, f.auth, st, clk::get, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            restarted.start();
            restarted.tick();
            eq("ended", restarted.state(), "S6-server_ended: stays ended after restart even while clock < plan.end");
        }

        // S6-9: Two ticks without a box and with an expired pass (even while plan.end > now after server plan
        // + 404 recreate) MUST NOT flip planEnded back or write to disk!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, st, clk::get, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            // Yearly pass where pass.exp (now + 100) < server plan.end (now + 86400); box created then 404-cleared!
            inbox.acceptPass(makeTestPass("prod", sub, "yearly", now + 86400L, now - 60, now + 100L), makeTestTicket());
            inbox.setEnabled(true);
            inbox.setBox(inbox.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), now + 86400L);
            inbox.onServerPlan(sub, now - 60, now + 86400L, now + 86400L);
            inbox.drain();
            // Advance clock past pass.exp (now + 150) while still before plan.end (now + 86400), and drop box (404)!
            clk.set(now + 150L);
            inbox.clearBoxForRecreate();
            inbox.drain();
            eq("ended", inbox.state(), "S6-nobox-expired: ended when pass expired without box");
            eq(Boolean.TRUE, Json.parse(st.disk).get("plan_ended"), "S6-nobox-expired: plan_ended true before ticks");
            int savesAfterEnded = st.saves.get();
            inbox.tick();
            inbox.drain();
            inbox.tick();
            inbox.drain();
            eq("ended", inbox.state(), "S6-nobox-expired: stays ended after 2 ticks");
            eq(Boolean.TRUE, Json.parse(st.disk).get("plan_ended"), "S6-nobox-expired: plan_ended stayed true");
            eq(savesAfterEnded, st.saves.get(), "S6-nobox-expired: 0 disk writes across 2 ticks");
        }

        // S6-4: Randomized concurrent slow/failing-save stress (40 rounds): at rest memory == disk & 0 ghost links!
        {
            Random master = new Random(20261229L);
            for (int round = 0; round < 40; round++) {
                Random rnd = new Random(master.nextLong());
                Fake f = new Fake();
                f.now = now * 1000L;
                f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
                AtomicBoolean calm = new AtomicBoolean(true);
                AtomicReference<String> disk = new AtomicReference<>();
                AwayInbox.Store chaos = new AwayInbox.Store() {
                    final Random q = new Random(rnd.nextLong());
                    @Override public String load() { return disk.get(); }
                    @Override public synchronized void save(String j) throws IOException {
                        if (!calm.get()) {
                            try { Thread.sleep(q.nextInt(3)); } catch (InterruptedException ignored) {}
                            if (q.nextInt(3) == 0) throw new IOException("full");
                        }
                        disk.set(j);
                    }
                };
                AtomicLong clk = new AtomicLong(now);
                AwayInbox inbox = makeOnlineInbox(f, chaos, clk, true);
                List<Auth.Client> cs = new ArrayList<>();
                for (int k = 0; k < 2; k++) {
                    Auth.Client c = f.auth.authorize("Bearer " + pairPhone(f, "R" + k, "sender"));
                    cs.add(c);
                    inbox.commitNewLink(c.opaqueId(), inbox.prepareNewLink(c.opaqueId()));
                }
                inbox.drain();
                calm.set(false);
                AtomicLong iat = new AtomicLong(now - 50);
                Runnable[] ops = {
                    () -> inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L + iat.get() - now + 100, iat.incrementAndGet(), now + 86400L + iat.get() - now + 100), makeTestTicket()),
                    () -> { inbox.setEnabled(true); if (inbox.boxSnapshot().boxId != null) inbox.setBox(inbox.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), null); },
                    () -> inbox.setEnabled(false),
                    () -> { if (inbox.boxSnapshot().pendingOff) inbox.onOffDone(); },
                    () -> { Auth.Client c = cs.get(0); AwayInbox.PreparedLink pr = inbox.prepareNewLink(c.opaqueId()); try { inbox.commitNewLink(c.opaqueId(), pr); } catch (Api.Failure e) { inbox.abortNewLink(pr.linkId); throw e; } },
                    () -> { try { f.auth.remove(cs.get(0)); } catch (RuntimeException ignored) {} },
                    () -> inbox.onServerPlan(sub, iat.incrementAndGet(), now + 2L * 86400L, now + 86400L),
                    () -> inbox.onServerEnded(sub, iat.get()),
                    () -> { List<Map<String, Object>> ls = inbox.boxSnapshot().links; if (!ls.isEmpty()) inbox.onLeft((String) ls.get(0).get("link")); },
                    () -> { inbox.tick(); inbox.drain(); }
                };
                Thread[] ts = new Thread[4];
                for (int k = 0; k < ts.length; k++) {
                    long seed = rnd.nextLong();
                    ts[k] = new Thread(() -> {
                        Random q = new Random(seed);
                        for (int x = 0; x < 6; x++) {
                            try { ops[q.nextInt(ops.length)].run(); } catch (Api.Failure ignored) {}
                        }
                    });
                    ts[k].start();
                }
                for (Thread t : ts) {
                    t.join(10_000);
                    check(!t.isAlive(), "S6-stress: thread hung in round " + round);
                }
                calm.set(true);
                inbox.drain();
                inbox.drain();
                eq(inbox.saveJsonForTest(), disk.get(), "S6-stress round " + round + ": memory equals disk at rest");
                for (Auth.Client c : cs) {
                    if (!f.auth.localClients().contains(c)) {
                        check(!inbox.hasLinkForOwner(c.opaqueId()), "S6-stress round " + round + ": no ghost link for removed phone");
                    }
                }
            }
        }
    }

    // good-test: F1 — caught refused msg never arriving without a new line, cancel of known card dropped at 6 MB,
    // and relink of an already-linked phone refused at 6 MB.
    private static void awayFourthCheckF1() throws Exception {
        long now = 1798500000L;
        Fake f = new Fake();
        f.now = now * 1000L;
        f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
        TrapStore st = new TrapStore();
        AtomicLong clk = new AtomicLong(now);
        AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
        List<String> sent = java.util.Collections.synchronizedList(new ArrayList<>());
        inbox.setSender(j -> { sent.add(j); return true; });
        String boxId = inbox.boxSnapshot().boxId;

        List<Auth.Client> phones = new ArrayList<>();
        List<String> linkIds = new ArrayList<>();
        List<byte[]> keys = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Auth.Client c = f.auth.authorize("Bearer " + pairPhone(f, "F1-" + i, "sender"));
            phones.add(c);
            AwayInbox.PreparedLink p = inbox.prepareAndQueueLink(c.opaqueId());
            inbox.onLinked(p.linkId);
            inbox.commitNewLink(c.opaqueId(), p);
            linkIds.add(p.linkId);
            keys.add(AwaySeal.fromBase64Url(p.keyB64));
        }
        Auth.Client unlinkedPhone = f.auth.authorize("Bearer " + pairPhone(f, "F1-new", "sender"));
        inbox.drain();

        // Put one live shown card on link 0 so we verify cancel of a known card works at >= 6 MB.
        String cardId = "f1000000000000000000000000000001";
        String upCard = Json.stringify(Json.fields("id", cardId, "seq", 1, "exp", now + 3600L,
                "req", Json.fields("method", "POST", "path", "/v1/companion/cards",
                        "body", Json.fields("message", "Cancel me at 6 MB"))));
        inbox.onMsg(linkIds.get(0), cardId, AwaySeal.seal(keys.get(0), boxId, linkIds.get(0), "up", upCard));
        inbox.drain();
        CardBoard.Entry shown = f.cards.showing().get(0);
        f.cards.attached(shown.spec, f.now);
        inbox.drain();
        eq("shown", inbox.entrySnapshot(linkIds.get(0), cardId).state, "F1: card shown before filling");

        // Fill across 6 MB with unconfirmed answers.
        String bigReply = "r".repeat(1600);
        long seq = 2;
        while (st.disk.length() < AwayInbox.SOFT_STORE_BYTES) {
            for (int b = 0; b < 40; b++, seq++) {
                for (int li = 0; li < 4; li++) {
                    String mid = String.format("f1%x%029x", li, seq);
                    inbox.testMessage(linkIds.get(li), mid, seq, now + 3600L, null,
                            new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "x")));
                    inbox.testEnds(linkIds.get(li), mid, "button", bigReply);
                }
            }
            inbox.drain();
        }

        // 1. Cancel for a KNOWN card MUST be taken at >= 6 MB (acked, taken_back, dropped from CardBoard)!
        String cancelId = "f1c00000000000000000000000000001";
        String cancelUp = Json.stringify(Json.fields("id", cancelId, "exp", now + 3600L,
                "cancel", Json.fields("id", cardId, "seq", 1)));
        AwayInbox.Ack cancelAck = inbox.onMsg(linkIds.get(0), cancelId,
                AwaySeal.seal(keys.get(0), boxId, linkIds.get(0), "up", cancelUp));
        check(cancelAck != null && !cancelAck.bad, "F1: cancel of known card taken at >= 6 MB");
        eq("taken_back", inbox.entrySnapshot(linkIds.get(0), cardId).state, "F1: known card taken_back at >= 6 MB");
        check(!f.cards.hasActiveCard(shown.spec.id), "F1: cancelled card removed from CardBoard at >= 6 MB");

        // 2. Cancel for an UNKNOWN card at >= 6 MB is NOT taken (returns null, adds no entry)!
        String unkCancelId = "f1c00000000000000000000000000002";
        String unkTargetId = "f1990000000000000000000000000002";
        String unkCancelUp = Json.stringify(Json.fields("id", unkCancelId, "exp", now + 3600L,
                "cancel", Json.fields("id", unkTargetId, "seq", seq + 1)));
        eq(null, inbox.onMsg(linkIds.get(0), unkCancelId,
                AwaySeal.seal(keys.get(0), boxId, linkIds.get(0), "up", unkCancelUp)),
                "F1: cancel of unknown card refused at >= 6 MB");

        // 3. New phone without a link is refused 500 at >= 6 MB; phone that ALREADY has a link MAY join again (freeing space)!
        try {
            inbox.prepareAndQueueLink(unlinkedPhone.opaqueId());
            throw new AssertionError("F1: unlinked phone should fail 500 at >= 6 MB");
        } catch (Api.Failure expected) {
            eq(500, expected.status, "F1: unlinked phone refused 500 at >= 6 MB");
        }
        int sizeBeforeRelink = st.disk.length();
        AwayInbox.PreparedLink relink = inbox.prepareAndQueueLink(phones.get(0).opaqueId());
        inbox.onLinked(relink.linkId);
        inbox.commitNewLink(phones.get(0).opaqueId(), relink);
        eq(inbox.saveJsonForTest(), st.disk, "F1: relink at >= 6 MB succeeded and disk == memory");
        check(st.disk.length() < sizeBeforeRelink - 1_000_000, "F1: relink freed old link's space");
    }

    // good-test: F2 — caught hanging write never breaking when a stalled server keeps talking (next() and rest()).
    private static void awayFourthCheckF2() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;

        // F2-a: Server never reads and sends a small frame every 80ms -> next() still enforces writeTimeoutMs (600ms)!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            f.settings.put(at("away", Json.fields("server", relay.url)));
            relay.stallFirstSocket.set(true);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, new AwayInbox.Store() {
                @Override public String load() { return null; }
                @Override public void save(String json) {}
            }, () -> now, () -> true, f.settings::name, () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, null, () -> now, null, 60, 3000L, 600L);
            inbox.setSender(link);
            inbox.start();
            link.start();
            AtomicBoolean stopTalk = new AtomicBoolean();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.socketCount.get() == 1 && relay.activeSockets.get() == 1, 5000, "F2-a: connected");
                String big = "{\"t\":\"pad\",\"d\":\"" + "x".repeat(50_000) + "\"}";
                Thread writer = new Thread(() -> {
                    for (int k = 0; k < 400; k++) if (!link.send(big)) break;
                }, "test-f2a-writer");
                writer.setDaemon(true);
                writer.start();
                waitCondition(() -> link.activeWriteAgeMsForTest() >= 100L, 5000, "F2-a: writer blocked");
                Thread talker = new Thread(() -> {
                    while (!stopTalk.get()) {
                        try {
                            synchronized (relay.wsOuts) { writeServerWsText(relay.wsOuts.get(0), "{\"t\":\"hello\"}"); }
                            Thread.sleep(80);
                        } catch (Exception stop) { return; }
                    }
                }, "test-f2a-talker");
                talker.setDaemon(true);
                talker.start();
                long t0 = System.currentTimeMillis();
                writer.join(3500);
                long elapsed = System.currentTimeMillis() - t0;
                check(!writer.isAlive(), "F2-a: talking stalled server freed writer within writeTimeoutMs (" + elapsed + "ms)");
            } finally {
                stopTalk.set(true);
                link.close();
                inbox.close();
            }
        }

        // F2-b: Server never reads and trickles 1 byte every 50ms inside one frame -> rest() still enforces writeTimeoutMs (600ms)!
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            AtomicBoolean stopTrickle = new AtomicBoolean();
            Thread srv = new Thread(() -> {
                try (Socket p = ss.accept()) {
                    p.setReceiveBufferSize(4096);
                    BufferedInputStream in = new BufferedInputStream(p.getInputStream());
                    String key = "";
                    for (String h; !(h = readTestLine(in)).isEmpty(); ) {
                        if (h.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) {
                            key = h.substring(h.indexOf(':') + 1).trim();
                        }
                    }
                    OutputStream out = p.getOutputStream();
                    out.write(("HTTP/1.1 101 x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                            + AwaySocket.accepts(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    // Send a 4000-byte TEXT frame header, then trickle 1 byte every 50ms (never silent for pollMs!).
                    out.write(0x81);
                    out.write(126);
                    out.write((4000 >> 8) & 0xff);
                    out.write(4000 & 0xff);
                    out.flush();
                    for (int i = 0; i < 4000 && !stopTrickle.get(); i++) {
                        out.write('a');
                        out.flush();
                        Thread.sleep(50);
                    }
                } catch (Exception ignored) {}
            }, "test-f2b-trickle");
            srv.setDaemon(true);
            srv.start();
            try (AwaySocket s = AwaySocket.openPlain("ws://127.0.0.1:" + ss.getLocalPort() + "/v1/socket",
                    "Herald box key", 60, 600L)) {
                String big = "{\"t\":\"pad\",\"d\":\"" + "x".repeat(50_000) + "\"}";
                Thread writer = new Thread(() -> {
                    for (int k = 0; k < 400; k++) {
                        try { s.send(big); } catch (IOException stop) { break; }
                    }
                }, "test-f2b-writer");
                writer.setDaemon(true);
                writer.start();
                waitCondition(() -> s.writeAgeMs() >= 100L, 5000, "F2-b: writer blocked");
                long t0 = System.currentTimeMillis();
                try {
                    s.read();
                    throw new AssertionError("F2-b: expected SocketTimeoutException during trickling rest()");
                } catch (SocketTimeoutException expected) {
                    long elapsed = System.currentTimeMillis() - t0;
                    check(elapsed < 3500, "F2-b: trickling rest() caught write stall promptly (" + elapsed + "ms)");
                }
                writer.join(2000);
                check(!writer.isAlive(), "F2-b: stalled writer freed by rest() write-stall check");
            } finally {
                stopTrickle.set(true);
            }
        }
    }

    // good-test: F3 — caught markCreateStarted returning true and creating a box on the server after setEnabled(true) failed to save.
    private static void awayFourthCheckF3() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;

        // F3-a: Direct concurrency: setEnabled(true) fails save while markCreateStarted ran -> returns false, boxId cleared, memory == disk!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, st, () -> now, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
            inbox.drain();
            st.armNext(true);
            AtomicInteger onCode = new AtomicInteger();
            Thread onThread = startBgStatus(() -> inbox.setEnabled(true), onCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "F3-a: setEnabled(true) entered save");
            AtomicBoolean createAllowed = new AtomicBoolean(true);
            Thread mkThread = new Thread(() -> createAllowed.set(inbox.markCreateStarted("http://127.0.0.1:1")), "test-f3a-mk");
            mkThread.setDaemon(true);
            mkThread.start();
            waitCondition(() -> inbox.boxSnapshot().createStarted, 3000, "F3-a: markCreateStarted set createStarted");
            st.release.countDown();
            onThread.join(3000);
            mkThread.join(3000);
            eq(500, onCode.get(), "F3-a: setEnabled(true) failed 500");
            check(!createAllowed.get(), "F3-a: markCreateStarted returned false after failed on");
            AwayInbox.BoxSnapshot snap = inbox.boxSnapshot();
            eq("off", inbox.state(), "F3-a: TV state is off");
            eq(null, snap.boxId, "F3-a: boxId dropped");
            eq(null, snap.boxKey, "F3-a: boxKey dropped");
            check(!snap.createStarted && !snap.pendingOff, "F3-a: createStarted and pendingOff false");
            eq(inbox.saveJsonForTest(), st.disk, "F3-a: disk equals memory");
        }

        // F3-b: With real AwayLink + ScenarioRelay -> 0 boxes created on the server when first "on" fails to save!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", relay.url)));
            TrapStore st = new TrapStore();
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, st, () -> now, () -> true, f.settings::name,
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, null, () -> now, null, 30, 3000L);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.waitIdle(3000);
                st.armNext(true);
                AtomicInteger onCode = new AtomicInteger();
                Thread onThread = startBgStatus(() -> inbox.setEnabled(true), onCode);
                check(st.entered.await(3, TimeUnit.SECONDS), "F3-b: setEnabled(true) entered save");
                link.wakeLink();
                waitCondition(() -> inbox.boxSnapshot().createStarted, 3000, "F3-b: link thread entered markCreateStarted");
                st.release.countDown();
                onThread.join(3000);
                waitCondition(() -> !link.running() && inbox.boxSnapshot().boxId == null, 5000,
                        "F3-b: link thread exited cleanly with boxId dropped");
                eq(500, onCode.get(), "F3-b: on failed 500");
                eq(0, relay.createCount.get(), "F3-b: 0 boxes created on the server");
                eq("off", inbox.state(), "F3-b: TV stays off");
                check(!st.disk.contains("\"box\":\""), "F3-b: no box on disk");
            } finally {
                link.close();
                inbox.close();
            }
        }
    }

    private static void awayFourthCheckSection6() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;

        // 1. Right after a join that works, and again after the second one (before anything else is saved):
        // memory equals disk, old link's unlink is on disk, and new link's held unlink is gone.
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "F4-join", "sender"));

            AwayInbox.PreparedLink p1 = inbox.prepareAndQueueLink(cli.opaqueId());
            eq(inbox.saveJsonForTest(), st.disk, "F4-S6-1: memory equals disk after 1st prepare");
            inbox.onLinked(p1.linkId);
            inbox.commitNewLink(cli.opaqueId(), p1);
            eq(inbox.saveJsonForTest(), st.disk, "F4-S6-1: memory equals disk right after 1st commit (no drain)");
            check(!st.disk.contains("\"hold\":true"), "F4-S6-1: held unlink cleared on disk after 1st commit");

            AwayInbox.PreparedLink p2 = inbox.prepareAndQueueLink(cli.opaqueId());
            eq(inbox.saveJsonForTest(), st.disk, "F4-S6-1: memory equals disk after 2nd prepare");
            inbox.onLinked(p2.linkId);
            inbox.commitNewLink(cli.opaqueId(), p2);
            eq(inbox.saveJsonForTest(), st.disk, "F4-S6-1: memory equals disk right after 2nd commit (no drain)");
            check(st.disk.contains("\"t\":\"unlink\",\"link\":\"" + p1.linkId + "\""),
                    "F4-S6-1: old link's unlink is on disk right after 2nd commit");
            check(!st.disk.contains("\"hold\":true"), "F4-S6-1: new link's held unlink cleared on disk after 2nd commit");
        }

        // 2. Phone removed (Auth.remove) during a 1st or 2nd join whose save WORKS, and `left` for new link during save.
        for (int mode = 0; mode < 3; mode++) {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "F4-rm-" + mode, "sender"));
            String oldId = null;
            if (mode == 1) {
                AwayInbox.PreparedLink o = inbox.prepareAndQueueLink(cli.opaqueId());
                inbox.onLinked(o.linkId);
                inbox.commitNewLink(cli.opaqueId(), o);
                inbox.drain();
                oldId = o.linkId;
            }
            AwayInbox.PreparedLink p = inbox.prepareAndQueueLink(cli.opaqueId());
            inbox.onLinked(p.linkId);
            st.armNext(false); // save SUCCEEDS!
            AtomicInteger commitCode = new AtomicInteger();
            Thread t = startBgStatus(() -> inbox.commitNewLink(cli.opaqueId(), p), commitCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "F4-S6-2 (mode " + mode + "): commit entered save");
            if (mode == 2) {
                inbox.onLeft(p.linkId);
            } else {
                f.auth.remove(cli);
            }
            st.release.countDown();
            t.join(3000);
            inbox.abortNewLink(p.linkId);
            inbox.drain();
            eq(409, commitCode.get(), "F4-S6-2 (mode " + mode + "): commit rejected 409 off");
            eq(0, inbox.linkCount(), "F4-S6-2 (mode " + mode + "): 0 links remain");
            check(inbox.pendingUnlinks().contains(p.linkId), "F4-S6-2 (mode " + mode + "): new link unlink queued");
            if (oldId != null) {
                check(inbox.pendingUnlinks().contains(oldId), "F4-S6-2 (mode 1): old link unlink also queued");
            }
            eq(inbox.saveJsonForTest(), st.disk, "F4-S6-2 (mode " + mode + "): memory equals disk");
        }

        // 3. Join again and then a full disk: old link's saved `unlink` STILL goes out!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            List<String> sent = java.util.Collections.synchronizedList(new ArrayList<>());
            inbox.setSender(j -> { sent.add(j); return true; });
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "F4-full", "sender"));
            AwayInbox.PreparedLink o = inbox.prepareAndQueueLink(cli.opaqueId());
            inbox.onLinked(o.linkId);
            inbox.commitNewLink(cli.opaqueId(), o);
            inbox.drain();
            AwayInbox.PreparedLink p = inbox.prepareAndQueueLink(cli.opaqueId());
            inbox.onLinked(p.linkId);
            inbox.commitNewLink(cli.opaqueId(), p);
            // Now disk goes full and state becomes dirty (concurrent plan renewal) before drain sends controls!
            st.failAll = true;
            inbox.onServerPlan(sub, now + 5, now + 9L * 86400L, now + 9L * 86400L);
            sent.clear();
            inbox.drain();
            check(sent.stream().anyMatch(s -> s.contains("\"unlink\"") && s.contains(o.linkId)),
                    "F4-S6-3: old link's saved unlink still goes out when disk is full");
        }

        // 4a. `ended` arrives during a failing `acceptPass` -> stays ended in memory & disk!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            st.armNext(true);
            AtomicInteger passCode = new AtomicInteger();
            Thread t = startBgStatus(() -> inbox.acceptPass(
                    makeTestPass("prod", sub, "monthly", now + 2L * 86400L, now - 10, now + 2L * 86400L),
                    makeTestTicket()), passCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "F4-S6-4a: acceptPass entered save");
            inbox.onServerEnded(sub, now);
            st.release.countDown();
            t.join(3000);
            inbox.drain();
            eq(500, passCode.get(), "F4-S6-4a: acceptPass failed 500");
            eq("ended", inbox.state(), "F4-S6-4a: server ended survived failing acceptPass");
            eq(Boolean.TRUE, Json.parse(st.disk).get("plan_ended"), "F4-S6-4a: plan_ended on disk");
            eq(Boolean.TRUE, Json.parse(st.disk).get("server_ended"), "F4-S6-4a: server_ended on disk");
            eq(inbox.saveJsonForTest(), st.disk, "F4-S6-4a: memory equals disk");
        }

        // 4b. Line comes back (`onConnected`) during a failing `setEnabled(true)` -> stays "on", NOT "unavailable"!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            inbox.onDisconnected();
            inbox.setUnavailable("no_connection");
            st.armNext(true);
            AtomicInteger onCode = new AtomicInteger();
            Thread t = startBgStatus(() -> inbox.setEnabled(true), onCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "F4-S6-4b: setEnabled(true) entered save");
            inbox.onConnected();
            st.release.countDown();
            t.join(3000);
            eq(500, onCode.get(), "F4-S6-4b: setEnabled(true) failed 500");
            eq("on", inbox.state(), "F4-S6-4b: connected line stayed on (not reverted to unavailable)");
        }

        // 5. "off", "on", join, and a new message after crossing 6 MB -> off re-opens the store limit!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, false);
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "F4-off-6m", "sender"));
            Auth.Client cli2 = f.auth.authorize("Bearer " + pairPhone(f, "F4-off-new", "sender"));
            AwayInbox.PreparedLink p = inbox.prepareAndQueueLink(cli.opaqueId());
            inbox.onLinked(p.linkId);
            inbox.commitNewLink(cli.opaqueId(), p);
            inbox.drain();
            String big = "r".repeat(8000);
            long seq = 1;
            while (st.disk.length() < AwayInbox.SOFT_STORE_BYTES) {
                for (int b = 0; b < 40; b++, seq++) {
                    String id = String.format("e6%030x", seq);
                    inbox.testMessage(p.linkId, id, seq, now + 3600L, null,
                            new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "x")));
                    inbox.testEnds(p.linkId, id, "button", big);
                }
                inbox.drain();
            }
            check(st.disk.length() >= AwayInbox.SOFT_STORE_BYTES, "F4-S6-5: store >= 6 MB");
            inbox.setEnabled(false);
            inbox.drain();
            check(st.disk.length() < 10_000, "F4-S6-5: off shrank store below 10 KB");
            inbox.onOffDone();
            inbox.setEnabled(true);
            String newBoxId = inbox.boxSnapshot().boxId;
            inbox.setBox(newBoxId + "." + AwaySeal.toBase64Url(new byte[16]), now + 86400L);
            inbox.onConnected();
            inbox.onServerPlan(sub, now - 60, now + 86400L, now + 86400L);
            inbox.drain();
            // Brand-new phone joins AND sends a message -> both work cleanly!
            AwayInbox.PreparedLink q = inbox.prepareAndQueueLink(cli2.opaqueId());
            inbox.onLinked(q.linkId);
            inbox.commitNewLink(cli2.opaqueId(), q);
            inbox.drain();
            String mid = "e6000000000000000000000000000077";
            String up = Json.stringify(Json.fields("id", mid, "seq", 1, "exp", now + 3600L,
                    "req", Json.fields("method", "POST", "path", "/v1/companion/cards",
                            "body", Json.fields("message", "fresh after off"))));
            AwayInbox.Ack ack = inbox.onMsg(q.linkId, mid,
                    AwaySeal.seal(AwaySeal.fromBase64Url(q.keyB64), newBoxId, q.linkId, "up", up));
            check(ack != null && !ack.bad, "F4-S6-5: message taken after off -> on -> join");
        }

        // 6. Frame timeout limit (15 s default, mid-frame pause > poll, and injected short frame timeout) on the REAL TLS line!
        {
            char[] password = "herald-test".toCharArray();
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(new File(System.getProperty("herald.camera.fixture")).toPath())) {
                ks.load(in, password);
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, password);
            SSLContext serving = SSLContext.getInstance("TLS");
            SSLContext trusting = SSLContext.getInstance("TLS");
            serving.init(kmf.getKeyManagers(), null, null);
            KeyStore anchors = KeyStore.getInstance("PKCS12");
            anchors.load(null, null);
            anchors.setCertificateEntry("test", ks.getCertificate("test"));
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(anchors);
            trusting.init(null, tmf.getTrustManagers(), null);
            SSLSocketFactory trusted = trusting.getSocketFactory();

            // 6a: Real 5-arg TLS open uses 15 s frameTimeoutMs AND reads a split frame across a 600ms (>200ms poll) pause!
            try (SSLServerSocket ss = (SSLServerSocket) serving.getServerSocketFactory()
                    .createServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
                CountDownLatch done = new CountDownLatch(1);
                Thread srv = new Thread(() -> {
                    try (Socket p = ss.accept()) {
                        BufferedInputStream in = new BufferedInputStream(p.getInputStream());
                        String key = "";
                        for (String h; !(h = readTestLine(in)).isEmpty(); ) {
                            if (h.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) {
                                key = h.substring(h.indexOf(':') + 1).trim();
                            }
                        }
                        OutputStream out = p.getOutputStream();
                        out.write(("HTTP/1.1 101 x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                                + AwaySocket.accepts(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        byte[] payload = "{\"t\":\"tls_split\"}".getBytes(StandardCharsets.UTF_8);
                        out.write(0x81);
                        out.write(payload.length);
                        out.write(payload, 0, 4);
                        out.flush();
                        Thread.sleep(600);
                        out.write(payload, 4, payload.length - 4);
                        out.flush();
                        done.await(10, TimeUnit.SECONDS);
                    } catch (Exception ignored) {}
                }, "test-f4-tls-split");
                srv.setDaemon(true);
                srv.start();
                try (AwaySocket s = AwaySocket.open("wss://127.0.0.1:" + ss.getLocalPort() + "/v1/socket",
                        "Herald box key", 60, 400L, trusted)) {
                    eq(15_000L, s.frameTimeoutMsForTest(), "F4-S6-6a: TLS open defaults frame timeout to 15 s");
                    eq("{\"t\":\"tls_split\"}", s.read(), "F4-S6-6a: TLS split frame across >poll pause read cleanly");
                } finally {
                    done.countDown();
                }
            }

            // 6b: TLS mid-frame silence past injected 500ms frameTimeoutMs (poll=200ms) throws SocketTimeoutException!
            try (SSLServerSocket ss = (SSLServerSocket) serving.getServerSocketFactory()
                    .createServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
                CountDownLatch done = new CountDownLatch(1);
                Thread srv = new Thread(() -> {
                    try (Socket p = ss.accept()) {
                        BufferedInputStream in = new BufferedInputStream(p.getInputStream());
                        String key = "";
                        for (String h; !(h = readTestLine(in)).isEmpty(); ) {
                            if (h.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) {
                                key = h.substring(h.indexOf(':') + 1).trim();
                            }
                        }
                        OutputStream out = p.getOutputStream();
                        out.write(("HTTP/1.1 101 x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                                + AwaySocket.accepts(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        byte[] payload = "{\"t\":\"tls_hang\"}".getBytes(StandardCharsets.UTF_8);
                        out.write(0x81);
                        out.write(payload.length);
                        out.write(payload, 0, 2);
                        out.flush();
                        done.await(10, TimeUnit.SECONDS);
                    } catch (Exception ignored) {}
                }, "test-f4-tls-cap");
                srv.setDaemon(true);
                srv.start();
                try (AwaySocket s = AwaySocket.open("wss://127.0.0.1:" + ss.getLocalPort() + "/v1/socket",
                        "Herald box key", 60, 400L, 500L, trusted)) {
                    long t0 = System.currentTimeMillis();
                    try {
                        s.read();
                        throw new AssertionError("F4-S6-6b: expected SocketTimeoutException on TLS mid-frame silence");
                    } catch (SocketTimeoutException expected) {
                        long elapsed = System.currentTimeMillis() - t0;
                        check(elapsed >= 450 && elapsed < 2500, "F4-S6-6b: TLS timed out at frameTimeoutMs (" + elapsed + "ms)");
                    }
                } finally {
                    done.countDown();
                }
            }
        }
    }

    // good-test: K7 — caught 401 hourly retry sleep ignoring a newly accepted pass (create 401 and socket 401).
    private static void awayAuditK7_newPassEnds401HourWait() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;

        // K7-a: POST /v1/box/create returns 401 -> enters 1-hour sleep -> new pass wakes it IMMEDIATELY and connects!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            f.settings.put(at("away", Json.fields("server", relay.url)));
            relay.failCreateStatus.set(401);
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
                waitCondition(() -> relay.createCount.get() == 1 && link.lastRetrySleepMsForTest() >= 3_600_000L,
                        5000, "K7-a: create 401 entered 1-hour sleep");
                // User pays and hands over a fresh pass -> relay now accepts create -> MUST connect at once!
                relay.failCreateStatus.set(0);
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 30L * 86400L, now - 10, now + 30L * 86400L), makeTestTicket());
                waitCondition(() -> relay.socketCount.get() >= 1 && relay.activeSockets.get() == 1 && "on".equals(inbox.state()),
                        4000, "K7-a: new pass immediately ended 401 hourly wait and connected");
            } finally {
                link.close();
                inbox.close();
            }
        }

        // K7-b: GET /v1/socket returns 401 -> enters 1-hour sleep -> new pass wakes it IMMEDIATELY and connects!
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            f.settings.put(at("away", Json.fields("server", relay.url)));
            relay.socket401.set(true);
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
                waitCondition(() -> relay.createCount.get() == 1 && link.lastRetrySleepMsForTest() >= 3_600_000L,
                        5000, "K7-b: socket 401 entered 1-hour sleep");
                relay.socket401.set(false);
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 30L * 86400L, now - 10, now + 30L * 86400L), makeTestTicket());
                waitCondition(() -> relay.socketCount.get() >= 1 && relay.activeSockets.get() == 1 && "on".equals(inbox.state()),
                        4000, "K7-b: new pass immediately ended socket 401 hourly wait and connected");
            } finally {
                link.close();
                inbox.close();
            }
        }
    }

    // K2 proof: burst of 40 answers where the line breaks midway -> unsent answers stay unsent and all 40 go out on reconnect.
    private static void awayAuditK2_burst40LineBreaksMidway() throws Exception {
        long now = 1798500000L;
        Fake f = new Fake();
        f.now = now * 1000L;
        f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
        TrapStore st = new TrapStore();
        AtomicLong clk = new AtomicLong(now);
        AwayInbox inbox = makeOnlineInbox(f, st, clk, false);
        Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "K2-phone", "sender"));
        AwayInbox.PreparedLink p = inbox.prepareAndQueueLink(cli.opaqueId());
        inbox.onLinked(p.linkId);
        inbox.commitNewLink(cli.opaqueId(), p);
        inbox.drain();

        // Queue 40 unconfirmed answers while offline (sender returns false), then connect and break at frame #15!
        inbox.onDisconnected();
        for (int i = 1; i <= 40; i++) {
            String mid = String.format("a2%030x", i);
            inbox.testMessage(p.linkId, mid, i, now + 3600L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "m" + i)));
            inbox.testEnds(p.linkId, mid, "button", "ok");
        }
        inbox.drain();

        List<String> sentFirst = new ArrayList<>();
        inbox.setSender(j -> {
            if (sentFirst.size() >= 15) return false; // line breaks mid-burst!
            sentFirst.add(j);
            return true;
        });
        inbox.onConnected();
        inbox.drain();
        eq(15, sentFirst.size(), "K2: exactly 15 frames taken before line broke");

        // On the same generation (if sender recovers without disconnect), the remaining 25 are STILL unsent!
        List<String> sentRest = new ArrayList<>();
        inbox.setSender(j -> { sentRest.add(j); return true; });
        inbox.drain();
        eq(25, sentRest.size(), "K2: remaining 25 answers were NOT marked sent when line broke at #15");

        // And on reconnect (new socketGen), all 40 unconfirmed answers go out cleanly!
        List<String> sentReconnect = new ArrayList<>();
        inbox.setSender(j -> { sentReconnect.add(j); return true; });
        inbox.onDisconnected();
        inbox.onConnected();
        inbox.drain();
        long outCount = sentReconnect.stream().filter(s -> s.contains("\"t\":\"out\"")).count();
        eq(40L, outCount, "K2: all 40 unconfirmed answers sent on reconnect");
    }

    // good-test: K3 — caught save failure AFTER file replacement leaving memory and disk permanently apart.
    private static void awayAuditK3_failureAfterFileReplaced() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;

        // Custom store that writes the replacement JSON to disk AND THEN throws IOException once!
        class PostReplaceFailStore implements AwayInbox.Store {
            volatile String disk;
            final AtomicBoolean failAfterWrite = new AtomicBoolean();
            @Override public String load() { return disk; }
            @Override public synchronized void save(String json) throws IOException {
                disk = json; // file WAS replaced on disk!
                if (failAfterWrite.compareAndSet(true, false)) {
                    throw new IOException("dir fsync failed after rename");
                }
            }
        }

        // K3-1: First pass fails AFTER replacing disk -> memory rolled back, drain repairs disk, restart has no pass!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            PostReplaceFailStore st = new PostReplaceFailStore();
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, st, () -> now, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            st.failAfterWrite.set(true);
            int code = 0;
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
            } catch (Api.Failure e) { code = e.status; }
            eq(500, code, "K3-first-pass: returned 500");
            inbox.drain();
            eq(inbox.saveJsonForTest(), st.disk, "K3-first-pass: memory == disk after drain");
            AwayInbox restarted = new AwayInbox(f.cards, f.auth, st, () -> now, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            restarted.start();
            eq(null, restarted.currentPlan(), "K3-first-pass: failed pass not kept after restart");
        }

        // K3-2: Off, On, newer pass, and commitNewLink each fail AFTER replacing disk -> drain repairs disk to match memory!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            PostReplaceFailStore st = new PostReplaceFailStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, st, clk::get, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
            inbox.drain();

            // Failing "on" after disk replaced with enabled:true -> drain restores disk to enabled:false!
            st.failAfterWrite.set(true);
            int onCode = 0;
            try { inbox.setEnabled(true); } catch (Api.Failure e) { onCode = e.status; }
            eq(500, onCode, "K3-on: returned 500");
            eq("off", inbox.state(), "K3-on: memory is off");
            inbox.drain();
            eq(inbox.saveJsonForTest(), st.disk, "K3-on: disk repaired to match memory (off)");
            eq(Boolean.FALSE, Json.parse(st.disk).get("enabled"), "K3-on: disk has enabled=false");

            // Now turn on cleanly and link a phone.
            inbox.setEnabled(true);
            inbox.setBox(inbox.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), now + 86400L);
            inbox.onConnected();
            inbox.onServerPlan(sub, now - 60, now + 86400L, now + 86400L);
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "K3-p", "sender"));
            AwayInbox.PreparedLink p1 = inbox.prepareAndQueueLink(cli.opaqueId());
            inbox.onLinked(p1.linkId);
            inbox.commitNewLink(cli.opaqueId(), p1);
            inbox.drain();

            // Failing "off" after disk replaced with enabled:false, links:[] -> drain restores disk to on + link!
            st.failAfterWrite.set(true);
            int offCode = 0;
            try { inbox.setEnabled(false); } catch (Api.Failure e) { offCode = e.status; }
            eq(500, offCode, "K3-off: returned 500");
            eq("on", inbox.state(), "K3-off: memory stayed on");
            inbox.drain();
            eq(inbox.saveJsonForTest(), st.disk, "K3-off: disk repaired to match memory (on + link)");
            eq(Boolean.TRUE, Json.parse(st.disk).get("enabled"), "K3-off: disk has enabled=true");
            check(st.disk.contains(p1.linkId), "K3-off: disk still has phone link");

            // Failing commitNewLink after disk replaced with p2 -> drain restores disk to p1!
            AwayInbox.PreparedLink p2 = inbox.prepareAndQueueLink(cli.opaqueId());
            inbox.onLinked(p2.linkId);
            st.failAfterWrite.set(true);
            int joinCode = 0;
            try { inbox.commitNewLink(cli.opaqueId(), p2); } catch (Api.Failure e) { joinCode = e.status; }
            eq(500, joinCode, "K3-commitNewLink: returned 500");
            inbox.drain();
            eq(inbox.saveJsonForTest(), st.disk, "K3-commitNewLink: disk repaired to match memory (old link)");
            check(st.disk.contains("\"id\":\"" + p1.linkId + "\""), "K3-commitNewLink: disk restored old link");
        }
    }

    // K5/K6 proof: tick, plan end, and cancel before vs after attach never corrupt answers or lose buttons.
    private static void awayAuditK5K6_tickPlanEndCancelAroundShow() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;
        for (int scenario = 0; scenario < 6; scenario++) {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            String boxId = inbox.boxSnapshot().boxId;
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "K56-" + scenario, "sender"));
            AwayInbox.PreparedLink p = inbox.prepareAndQueueLink(cli.opaqueId());
            inbox.onLinked(p.linkId);
            inbox.commitNewLink(cli.opaqueId(), p);
            inbox.drain();

            String mid = String.format("56%030x", scenario + 1);
            inbox.testMessage(p.linkId, mid, 1, now + 100L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards",
                            Json.fields("message", "Hello", "buttons", List.of(Json.fields("id", "yes", "label", "Yes")))));
            inbox.drain();
            CardBoard.Entry entry = f.cards.showing().get(0);
            CardSpec spec = entry.spec;

            if (scenario < 3) {
                // Pre-attach: event fires BEFORE Overlay's synchronized(board) mayPresent -> attached.
                if (scenario == 0) {
                    clk.set(now + 200L);
                    f.now = clk.get() * 1000L;
                    inbox.tick();
                    check(!f.cards.mayPresent(spec), "K6 pre-attach tick: mayPresent false");
                    eq("expired", inbox.entrySnapshot(p.linkId, mid).state, "K6 pre-attach tick: state expired");
                } else if (scenario == 1) {
                    inbox.onServerEnded(sub, now);
                    check(!f.cards.mayPresent(spec), "K6 pre-attach planEnd: mayPresent false");
                    eq("refused", inbox.entrySnapshot(p.linkId, mid).state, "K6 pre-attach planEnd: state refused");
                    eq("plan_ended", inbox.entrySnapshot(p.linkId, mid).reason, "K6 pre-attach planEnd: reason plan_ended");
                } else {
                    String cid = "56c00000000000000000000000000001";
                    String cUp = Json.stringify(Json.fields("id", cid, "exp", now + 3600L,
                            "cancel", Json.fields("id", mid, "seq", 1)));
                    inbox.onMsg(p.linkId, cid, AwaySeal.seal(AwaySeal.fromBase64Url(p.keyB64), boxId, p.linkId, "up", cUp));
                    check(!f.cards.mayPresent(spec), "K6 pre-attach cancel: mayPresent false");
                    eq("taken_back", inbox.entrySnapshot(p.linkId, mid).state, "K6 pre-attach cancel: state taken_back");
                }
            } else {
                // Atomic render: synchronized(board) runs mayPresent + attached together.
                synchronized (f.cards) {
                    check(f.cards.mayPresent(spec), "K6 post-attach: mayPresent true");
                    f.cards.attached(spec, f.now);
                }
                eq("shown", inbox.entrySnapshot(p.linkId, mid).state, "K6 post-attach: state shown");
                if (scenario == 3) {
                    clk.set(now + 200L);
                    f.now = clk.get() * 1000L;
                    inbox.tick();
                    check(f.cards.hasActiveCard(spec.id), "K6 post-attach tick: shown card stays up");
                    synchronized (f.cards) { inbox.ended(spec.id, "button", "yes"); }
                    eq("answered", inbox.entrySnapshot(p.linkId, mid).state, "K6 post-attach tick: button answer preserved");
                    eq("yes", inbox.entrySnapshot(p.linkId, mid).reply, "K6 post-attach tick: button reply yes");
                } else if (scenario == 4) {
                    inbox.onServerEnded(sub, now);
                    check(f.cards.hasActiveCard(spec.id), "K6 post-attach planEnd: shown card stays up");
                    synchronized (f.cards) { inbox.ended(spec.id, "button", "yes"); }
                    eq("answered", inbox.entrySnapshot(p.linkId, mid).state, "K6 post-attach planEnd: button answer preserved");
                    eq("yes", inbox.entrySnapshot(p.linkId, mid).reply, "K6 post-attach planEnd: button reply yes");
                } else {
                    String cid = "56c00000000000000000000000000002";
                    String cUp = Json.stringify(Json.fields("id", cid, "exp", now + 3600L,
                            "cancel", Json.fields("id", mid, "seq", 1)));
                    inbox.onMsg(p.linkId, cid, AwaySeal.seal(AwaySeal.fromBase64Url(p.keyB64), boxId, p.linkId, "up", cUp));
                    check(!f.cards.hasActiveCard(spec.id), "K6 post-attach cancel: shown card removed from board");
                    eq("taken_back", inbox.entrySnapshot(p.linkId, mid).state, "K6 post-attach cancel: state taken_back");
                }
            }
        }
    }

    // good-test: M1 — caught Off while a phone join is waiting leaving an orphan unlink / stuck pendingReplacementUnlink after off_done.
    private static void awayAuditM1_offDuringWaitingJoin() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", relay.url)));
            relay.holdLinked.set(true); // phone join stays waiting for server `linked`!
            TrapStore st = new TrapStore();
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, st, () -> now, () -> true, f.settings::name,
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, null, () -> now, null, 30, 5000L);
            inbox.setSender(link);
            inbox.start();
            link.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                waitCondition(() -> relay.socketCount.get() == 1 && relay.activeSockets.get() == 1, 5000, "M1: connected");
                String owner = f.auth.authorize("Bearer " + pairPhone(f, "M1-phone", "sender")).opaqueId();
                AtomicInteger joinCode = new AtomicInteger();
                Thread joinThread = startBgStatus(() -> link.requestLink(owner), joinCode);
                // Wait until the TV sent `link` to the server and requestLink is actively waiting for `linked`.
                waitCondition(() -> relay.frames.stream().anyMatch(m -> "link".equals(m.get("t"))),
                        5000, "M1: join sent link frame and is waiting");
                // Owner turns Anywhere OFF while join is waiting!
                inbox.setEnabled(false);
                joinThread.join(4000);
                check(!joinThread.isAlive() && joinCode.get() != 200, "M1: waiting join failed promptly on Off (" + joinCode.get() + ")");
                waitCondition(() -> relay.offCount.get() >= 1 && !inbox.boxSnapshot().pendingOff
                                && inbox.boxSnapshot().box == null && !link.running(),
                        5000, "M1: off_done finished and link exited");
                inbox.waitIdle(3000);
                eq("off", inbox.state(), "M1: memory says off");
                eq(Boolean.FALSE, Json.parse(st.disk).get("enabled"), "M1: disk says off (not overwritten with on)");
                eq(Boolean.FALSE, Json.parse(st.disk).get("pending_off"), "M1: disk pending_off is false");
                eq(List.of(), inbox.pendingUnlinks(), "M1: no orphan unlink left after Off");
                check(!inbox.isReplacementUnlinkPending(), "M1: pendingReplacementUnlink cleared after Off");
                eq(inbox.saveJsonForTest(), st.disk, "M1: memory == disk after Off during waiting join");

                // Restart stays off, and turning on again on a fresh box lets the phone join immediately!
                AwayInbox restarted = new AwayInbox(f.cards, f.auth, st, () -> now, () -> true, f.settings::name,
                        () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
                AwayLink link2 = new AwayLink(restarted, f.settings::away, null, () -> now, null, 30, 5000L);
                restarted.setSender(link2);
                restarted.start();
                link2.start();
                try {
                    eq("off", restarted.state(), "M1: restart stays off");
                    check(!link2.running(), "M1: restart does not connect");
                    relay.holdLinked.set(false);
                    restarted.setEnabled(true);
                    waitCondition(() -> relay.socketCount.get() >= 2 && relay.activeSockets.get() == 1, 5000, "M1: re-enabled on new box");
                    Map<String, Object> joined = link2.requestLink(owner);
                    eq(Boolean.TRUE, joined.get("ok"), "M1: phone joins cleanly after Off -> restart -> On");
                } finally {
                    link2.close();
                    restarted.close();
                }
            } finally {
                link.close();
                inbox.close();
            }
        }
    }

    // good-test: M9 — caught shown card staying up on CardBoard after phone joins again, is removed, or Off.
    private static void awayAuditM9_relinkDropsShownCard() throws Exception {
        long now = 1798500000L;
        for (int mode = 0; mode < 3; mode++) { // 0=relink, 1=Auth.remove, 2=Off
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "M9-" + mode, "sender"));
            AwayInbox.PreparedLink p1 = inbox.prepareAndQueueLink(cli.opaqueId());
            inbox.onLinked(p1.linkId);
            inbox.commitNewLink(cli.opaqueId(), p1);
            inbox.drain();

            String mid = String.format("a9%030x", mode + 1);
            inbox.testMessage(p1.linkId, mid, 1, now + 3600L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Private shown card")));
            inbox.drain();
            CardBoard.Entry shown = f.cards.showing().get(0);
            f.cards.attached(shown.spec, f.now);
            inbox.drain();
            check(f.cards.hasActiveCard(shown.spec.id), "M9 (mode " + mode + "): card shown on board");

            if (mode == 0) {
                AwayInbox.PreparedLink p2 = inbox.prepareAndQueueLink(cli.opaqueId());
                inbox.onLinked(p2.linkId);
                inbox.commitNewLink(cli.opaqueId(), p2);
                check(!f.cards.hasActiveCard(shown.spec.id), "M9 (relink): old shown card ended immediately when phone joined again");
            } else if (mode == 1) {
                f.auth.remove(cli);
                inbox.drain();
                check(!f.cards.hasActiveCard(shown.spec.id), "M9 (Auth.remove): shown card ended when phone removed");
            } else {
                inbox.setEnabled(false);
                check(!f.cards.hasActiveCard(shown.spec.id), "M9 (Off): shown card ended when Anywhere turned off");
            }
        }
    }

    // K1 proof: 100,000 empty continuation frames stay O(1) memory and decode cleanly; >MOST still rejected 1009.
    private static void awayAuditK1_endlessEmptyContinuations() throws Exception {
        ByteArrayOutputStream wire = new ByteArrayOutputStream(200_020);
        // Start TEXT (FIN=0, op=1, len=1, 'a')
        wire.write(0x01);
        wire.write(0x01);
        wire.write('a');
        // 100,000 empty continuation frames (FIN=0, op=0, len=0)
        for (int i = 0; i < 100_000; i++) {
            wire.write(0x00);
            wire.write(0x00);
        }
        // Final continuation frame (FIN=1, op=0, len=1, 'b')
        wire.write(0x80);
        wire.write(0x01);
        wire.write('b');
        AwaySocket sock = new AwaySocket(new ByteArrayInputStream(wire.toByteArray()), new ByteArrayOutputStream(), () -> {});
        eq("ab", sock.read(), "K1: 100,000 empty continuation frames read cleanly in O(1) memory");

        // Oversized payload after empty continuation frames is still rejected with 1009 too long.
        ByteArrayOutputStream bigWire = new ByteArrayOutputStream(70_000);
        bigWire.write(0x01); bigWire.write(0x02); bigWire.write('a'); bigWire.write('b');
        for (int i = 0; i < 100; i++) { bigWire.write(0x00); bigWire.write(0x00); }
        int over = 65_535;
        bigWire.write(0x80); bigWire.write(126); bigWire.write((over >> 8) & 0xff); bigWire.write(over & 0xff);
        bigWire.write(new byte[over]);
        AwaySocket sock2 = new AwaySocket(new ByteArrayInputStream(bigWire.toByteArray()), new ByteArrayOutputStream(), () -> {});
        try {
            sock2.read();
            throw new AssertionError("K1: expected too long IOException");
        } catch (IOException expected) {
            eq("too long", expected.getMessage(), "K1: >MOST after empty continuations still refused");
        }
    }

    // good-test: Part 3 #8 — caught a transient +400 day wall-clock jump expiring/refusing waiting cards.
    private static void awayAuditClockJump400DaysKeepsWaitingCards() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long realNow = 1798500000L;
        Fake f = new Fake();
        f.now = realNow * 1000L;
        f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
        TrapStore st = new TrapStore();
        AtomicLong wallSec = new AtomicLong(realNow);
        AtomicLong monoSec = new AtomicLong(1_000L);
        AtomicBoolean screenFlag = new AtomicBoolean(false);
        AwayInbox inbox = new AwayInbox(f.cards, f.auth, st, wallSec::get, monoSec::get, screenFlag::get,
                () -> "TV", () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, null, false);
        f.cards.setAway(inbox);
        f.auth.setOnRemoved(inbox::onClientRemoved);
        inbox.setRunner(f.api.companion::handleAway);
        inbox.acceptPass(makeTestPass("prod", sub, "monthly", realNow + 30L * 86400L, realNow - 60, realNow + 30L * 86400L), makeTestTicket());
        inbox.setEnabled(true);
        inbox.setBox(inbox.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), realNow + 30L * 86400L);
        inbox.onConnected();
        inbox.onServerPlan(sub, realNow - 60, realNow + 30L * 86400L, realNow + 30L * 86400L);
        Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "Clock400", "sender"));
        AwayInbox.PreparedLink p = inbox.prepareAndQueueLink(cli.opaqueId());
        inbox.onLinked(p.linkId);
        inbox.commitNewLink(cli.opaqueId(), p);
        inbox.drain();

        // Card 1 waits while screen is dark; Card 2 is posted to CardBoard (unattached) when screen is on.
        String midDark = "40000000000000000000000000000001";
        inbox.testMessage(p.linkId, midDark, 1, realNow + 3600L, null,
                new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Dark waiting card")));
        inbox.drain();
        eq("waiting", inbox.entrySnapshot(p.linkId, midDark).state, "Clock400: dark card waiting");

        // Wall clock jumps +400 days ahead for one tick while monotonic clock moves only 60 s!
        wallSec.set(realNow + 400L * 86400L);
        f.now = wallSec.get() * 1000L;
        monoSec.addAndGet(60L);
        inbox.tick();
        inbox.drain();
        // Wall clock returns to real time (realNow + 70 s): waiting card and plan MUST both survive!
        wallSec.set(realNow + 70L);
        f.now = wallSec.get() * 1000L;
        monoSec.addAndGet(10L);
        inbox.tick();
        inbox.drain();
        eq("on", inbox.state(), "Clock400: plan stayed on across transient +400d wall jump");
        eq("waiting", inbox.entrySnapshot(p.linkId, midDark).state, "Clock400: waiting card NOT lost during +400d wall jump");

        // Screen turns on: waiting card is offered and passes mayPresent even if another brief +400d glitch happens pre-attach!
        screenFlag.set(true);
        inbox.onScreenOn();
        inbox.drain();
        eq(1, f.cards.showing().size(), "Clock400: waiting card came onto CardBoard");
        CardSpec spec = f.cards.showing().get(0).spec;
        wallSec.set(realNow + 400L * 86400L);
        f.now = wallSec.get() * 1000L;
        monoSec.addAndGet(5L);
        f.cards.tick();
        check(f.cards.mayPresent(spec), "Clock400: CardBoard.expiredHold did not drop card on transient +400d wall jump");
        wallSec.set(realNow + 75L);
        f.now = wallSec.get() * 1000L;
        f.cards.attached(spec, f.now);
        eq("shown", inbox.entrySnapshot(p.linkId, midDark).state, "Clock400: surviving card shown cleanly");

        // Verify genuine monotonic expiry STILL expires an unshown waiting card after 1 real hour!
        screenFlag.set(false);
        String midExpire = "40000000000000000000000000000002";
        inbox.testMessage(p.linkId, midExpire, 2, realNow + 3675L, null,
                new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Actually expires")));
        inbox.drain();
        wallSec.set(realNow + 3676L);
        monoSec.addAndGet(3601L);
        inbox.tick();
        eq("expired", inbox.entrySnapshot(p.linkId, midExpire).state, "Clock400: genuine 1h elapsed still expires waiting card");
    }

    // good-test: a message that came while the clock was ten hours slow stayed up to ten hours past its end.
    /**
     * A TV whose clock is hours slow when a message arrives must still drop it at its real end once the clock
     * is right again. A clock that is days ahead for one moment must not.
     */
    private static void awaySlowClockThenRightClockEndsOnTime() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long realNow = 1798500000L;
        long slow = 10L * 3600L;
        Fake f = new Fake();
        f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
        AtomicLong wallSec = new AtomicLong(realNow - slow);
        AtomicLong monoSec = new AtomicLong(1_000L);
        f.now = wallSec.get() * 1000L;
        AwayInbox inbox = new AwayInbox(f.cards, f.auth, new TrapStore(), wallSec::get, monoSec::get, () -> false,
                () -> "TV", () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, null, false);
        f.cards.setAway(inbox);
        inbox.setRunner(f.api.companion::handleAway);
        long end = realNow + 30L * 86400L;
        inbox.acceptPass(makeTestPass("prod", sub, "monthly", end, realNow - slow - 60, end), makeTestTicket());
        inbox.setEnabled(true);
        inbox.setBox(inbox.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), end);
        inbox.onConnected();
        inbox.onServerPlan(sub, realNow - slow - 60, end, end);
        Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "SlowClock", "sender"));
        AwayInbox.PreparedLink p = inbox.prepareAndQueueLink(cli.opaqueId());
        inbox.onLinked(p.linkId);
        inbox.commitNewLink(cli.opaqueId(), p);
        inbox.drain();
        String id = "40000000000000000000000000000011";
        inbox.testMessage(p.linkId, id, 1, realNow + 4L * 3600L, null,
                new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Four hours")));
        inbox.drain();
        monoSec.addAndGet(60L);
        wallSec.set(realNow + 60L);
        inbox.tick();
        eq("waiting", inbox.entrySnapshot(p.linkId, id).state, "SlowClock: still in time after the clock was set right");
        wallSec.set(realNow + 60L + 3L * 86400L);
        inbox.tick();
        wallSec.set(realNow + 60L);
        eq("waiting", inbox.entrySnapshot(p.linkId, id).state, "SlowClock: three days ahead for a moment is not the end");
        monoSec.addAndGet(4L * 3600L);
        wallSec.set(realNow + 60L + 4L * 3600L);
        inbox.tick();
        eq("expired", inbox.entrySnapshot(p.linkId, id).state, "SlowClock: ends at its real end, not ten hours later");
    }

    // good-test: Samsung No. 5 — caught expired waiting card being offered at 1970 boot before clock is sane.
    private static void awaySamsungNo5_wrongClockAtStartNoOfferUntilSane() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long realNow = 1798500000L;

        // Setup persisted state with active plan (+10d), one soon-expiring card (+1h), and one longer card (+3d).
        Fake setupFake = new Fake();
        setupFake.now = realNow * 1000L;
        setupFake.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
        TrapStore st = new TrapStore();
        AtomicLong clk = new AtomicLong(realNow);
        AwayInbox setup = new AwayInbox(setupFake.cards, setupFake.auth, st, clk::get, () -> false, () -> "TV",
                () -> AwayLink.serverFrom(setupFake.settings.away()), AwayKeys::forServer, false);
        setupFake.cards.setAway(setup);
        setup.setRunner(setupFake.api.companion::handleAway);
        setup.acceptPass(makeTestPass("prod", sub, "monthly", realNow + 10L * 86400L, realNow - 60, realNow + 10L * 86400L), makeTestTicket());
        setup.setEnabled(true);
        setup.setBox(setup.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), realNow + 10L * 86400L);
        setup.onConnected();
        setup.onServerPlan(sub, realNow - 60, realNow + 10L * 86400L, realNow + 10L * 86400L);
        String phoneTok = pairPhone(setupFake, "No5-phone", "sender");
        Auth.Client cli = setupFake.auth.authorize("Bearer " + phoneTok);
        AwayInbox.PreparedLink p = setup.prepareAndQueueLink(cli.opaqueId());
        setup.onLinked(p.linkId);
        setup.commitNewLink(cli.opaqueId(), p);
        String mExpired = "50000000000000000000000000000001";
        String mFresh = "50000000000000000000000000000002";
        setup.testMessage(p.linkId, mExpired, 1, realNow + 3600L, null,
                new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Expired 2 days ago")));
        setup.testMessage(p.linkId, mFresh, 2, realNow + 3L * 86400L, null,
                new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Still valid")));
        setup.drain();
        String savedDisk = st.disk;

        // Part A: Power cut for 2 days; TV boots with screen ON and clock at 1970 -> nothing offered, nothing expires,
        // no plan ends; once NTP sets realNow + 2d, normal start order runs BEFORE first offer (mExpired expires, mFresh shows).
        {
            TrapStore stA = new TrapStore();
            stA.disk = savedDisk;
            AtomicLong wallA = new AtomicLong(0L);
            AtomicLong monoA = new AtomicLong(10L);
            setupFake.now = 0L;
            setupFake.screen = true;
            AwayInbox bootA = new AwayInbox(setupFake.cards, setupFake.auth, stA, wallA::get, monoA::get, () -> true,
                    () -> "TV", () -> AwayLink.serverFrom(setupFake.settings.away()), AwayKeys::forServer, null, false);
            setupFake.cards.setAway(bootA);
            bootA.setRunner(setupFake.api.companion::handleAway);
            bootA.start();
            bootA.onScreenOn();
            bootA.tick();
            bootA.drain();
            eq(0, setupFake.cards.showing().size(), "No.5-A: nothing offered while clock is 1970");
            eq("on", bootA.state(), "No.5-A: plan does not end at 1970");
            eq("waiting", bootA.entrySnapshot(p.linkId, mExpired).state, "No.5-A: mExpired untouched at 1970");
            eq("waiting", bootA.entrySnapshot(p.linkId, mFresh).state, "No.5-A: mFresh untouched at 1970");

            // NTP sets clock to 2 days later -> drain() runs deferred startup BEFORE offering!
            wallA.set(realNow + 2L * 86400L);
            setupFake.now = wallA.get() * 1000L;
            monoA.addAndGet(30L);
            bootA.drain();
            eq("expired", bootA.entrySnapshot(p.linkId, mExpired).state, "No.5-A: mExpired expired before first offer");
            eq(1, setupFake.cards.showing().size(), "No.5-A: only mFresh offered once clock is sane");
            eq(cli.scopedId("card", mFresh), setupFake.cards.showing().get(0).spec.id, "No.5-A: offered card is mFresh, not mExpired");
            eq(bootA.saveJsonForTest(), stA.disk, "No.5-A: memory == disk after clock becomes sane");
            setupFake.cards.delete(cli.scopedId("card", mFresh));
        }

        // Part B: Same boot at 1970 (86400L), then NTP sets clock past plan.end (+12d) -> deferred startup ends plan, 0 offered!
        {
            TrapStore stB = new TrapStore();
            stB.disk = savedDisk;
            AtomicLong wallB = new AtomicLong(86_400L);
            AtomicLong monoB = new AtomicLong(10L);
            setupFake.now = wallB.get() * 1000L;
            setupFake.screen = true;
            AwayInbox bootB = new AwayInbox(setupFake.cards, setupFake.auth, stB, wallB::get, monoB::get, () -> true,
                    () -> "TV", () -> AwayLink.serverFrom(setupFake.settings.away()), AwayKeys::forServer, null, false);
            setupFake.cards.setAway(bootB);
            bootB.setRunner(setupFake.api.companion::handleAway);
            bootB.start();
            bootB.drain();
            eq(0, setupFake.cards.showing().size(), "No.5-B: nothing offered at 1970+1d");
            eq("on", bootB.state(), "No.5-B: plan stays on before sane clock");

            wallB.set(realNow + 12L * 86400L);
            setupFake.now = wallB.get() * 1000L;
            monoB.addAndGet(30L);
            bootB.drain();
            eq("ended", bootB.state(), "No.5-B: plan ends once clock is sane and past plan.end");
            eq("expired", bootB.entrySnapshot(p.linkId, mExpired).state, "No.5-B: mExpired expired");
            eq("expired", bootB.entrySnapshot(p.linkId, mFresh).state, "No.5-B: mFresh expired");
            eq(0, setupFake.cards.showing().size(), "No.5-B: 0 cards offered after plan ended");
            eq(bootB.saveJsonForTest(), stB.disk, "No.5-B: memory == disk");
        }

        // Part C: box == null (404-cleared) while server plan.end is still +30d ahead, but pass.exp (+1h) is in the past
        // once clock is sane -> stays "on" at 1970, and deferred startup ends plan + refuses waiting card before offering!
        {
            Fake fC = new Fake();
            fC.now = realNow * 1000L;
            fC.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore stC = new TrapStore();
            AtomicLong wallC = new AtomicLong(realNow);
            AwayInbox sC = new AwayInbox(fC.cards, fC.auth, stC, wallC::get, () -> false, () -> "TV",
                    () -> AwayLink.serverFrom(fC.settings.away()), AwayKeys::forServer, false);
            sC.acceptPass(makeTestPass("prod", sub, "yearly", realNow + 30L * 86400L, realNow - 60, realNow + 3600L), makeTestTicket());
            sC.setEnabled(true);
            sC.setBox(sC.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), realNow + 30L * 86400L);
            sC.onConnected();
            sC.onServerPlan(sub, realNow - 60, realNow + 30L * 86400L, realNow + 30L * 86400L);
            Auth.Client cliC = fC.auth.authorize("Bearer " + pairPhone(fC, "No5-C", "sender"));
            AwayInbox.PreparedLink pC = sC.prepareAndQueueLink(cliC.opaqueId());
            sC.onLinked(pC.linkId);
            sC.commitNewLink(cliC.opaqueId(), pC);
            String mC = "50000000000000000000000000000003";
            sC.testMessage(pC.linkId, mC, 1, realNow + 5L * 86400L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Must be refused by deferred startup")));
            sC.clearBoxForRecreate();
            sC.drain();

            wallC.set(0L);
            fC.now = 0L;
            AwayInbox bootC = new AwayInbox(fC.cards, fC.auth, stC, wallC::get, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(fC.settings.away()), AwayKeys::forServer, false);
            fC.cards.setAway(bootC);
            bootC.setRunner(fC.api.companion::handleAway);
            bootC.start();
            bootC.tick();
            bootC.drain();
            eq("on", bootC.state(), "No.5-C: no-box pass does not end at 1970");
            eq(0, fC.cards.showing().size(), "No.5-C: card not offered at 1970");
            wallC.set(realNow + 2L * 86400L);
            fC.now = wallC.get() * 1000L;
            bootC.drain();
            eq("ended", bootC.state(), "No.5-C: no-box expired pass ends once clock becomes sane");
            eq(Boolean.TRUE, Json.parse(stC.disk).get("plan_ended"), "No.5-C: plan_ended saved on disk");
            eq("refused", bootC.entrySnapshot(pC.linkId, mC).state, "No.5-C: waiting card refused before first offer");
            eq("plan_ended", bootC.entrySnapshot(pC.linkId, mC).reason, "No.5-C: refused reason plan_ended");
            eq(0, fC.cards.showing().size(), "No.5-C: card never offered after deferred startup ended plan");
        }
    }

    // good-test: Samsung No. 6 — caught button press right before close() being lost and turned into timed_out/restart.
    private static void awaySamsungNo6_buttonPressJustBeforeCloseIsSaved() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;

        // 6a: Async worker thread busy inside a save when user presses "yes", followed IMMEDIATELY by close().
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, st, () -> now, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            f.cards.setAway(inbox);
            inbox.setRunner(f.api.companion::handleAway);
            inbox.start();
            try {
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                inbox.setBox(inbox.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), now + 86400L);
                inbox.onConnected();
                inbox.onServerPlan(sub, now - 60, now + 86400L, now + 86400L);
                Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "No6a", "sender"));
                AwayInbox.PreparedLink p = inbox.prepareAndQueueLink(cli.opaqueId());
                inbox.onLinked(p.linkId);
                inbox.commitNewLink(cli.opaqueId(), p);
                inbox.waitIdle(3000);

                String mid = "60000000000000000000000000000001";
                inbox.testMessage(p.linkId, mid, 1, now + 3600L, null,
                        new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Answer me",
                                "buttons", List.of(Json.fields("id", "yes", "label", "Yes")))));
                inbox.flushControls();
                waitCondition(() -> !f.cards.showing().isEmpty(), 3000, "No.6a: card came onto board");
                CardSpec spec = f.cards.showing().get(0).spec;

                // Pause the worker inside the `shown` save, then press "yes" and immediately close()!
                st.armNext(false);
                f.cards.attached(spec, f.now);
                check(st.entered.await(3, TimeUnit.SECONDS), "No.6a: worker entered shown save");
                f.cards.press(spec, 0);
                eq("answered", inbox.entrySnapshot(p.linkId, mid).state, "No.6a: button press recorded in memory");
                st.release.countDown();
                inbox.close();

                // Restart from disk: MUST be "answered"/"yes", NOT "timed_out"/"restart"!
                AwayInbox restarted = new AwayInbox(f.cards, f.auth, st, () -> now, () -> true, () -> "TV",
                        () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
                restarted.start();
                AwayInbox.Entry after = restarted.entrySnapshot(p.linkId, mid);
                eq("answered", after.state, "No.6a: button press survived close() + restart");
                eq("yes", after.reply, "No.6a: reply button id preserved");
            } finally {
                inbox.close();
            }
        }

        // 6b: Non-worker close() also flushes a button press made right before close(), while dormant close() writes 0 times.
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore dormantStore = new TrapStore();
            AwayInbox dormant = new AwayInbox(f.cards, f.auth, dormantStore, () -> now, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            dormant.start();
            dormant.close();
            eq(0, dormantStore.saves.get(), "No.6b: dormant close writes nothing");
            eq(null, dormantStore.disk, "No.6b: dormant close leaves no file");

            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, true);
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "No6b", "sender"));
            AwayInbox.PreparedLink p = inbox.prepareAndQueueLink(cli.opaqueId());
            inbox.onLinked(p.linkId);
            inbox.commitNewLink(cli.opaqueId(), p);
            String mid = "60000000000000000000000000000002";
            inbox.testMessage(p.linkId, mid, 1, now + 3600L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Sync close",
                            "buttons", List.of(Json.fields("id", "ok", "label", "OK")))));
            inbox.drain();
            CardSpec spec = f.cards.showing().get(0).spec;
            f.cards.attached(spec, f.now);
            inbox.drain();
            f.cards.press(spec, 0);
            // Close directly WITHOUT drain()!
            inbox.close();
            AwayInbox restarted = new AwayInbox(f.cards, f.auth, st, () -> now, () -> true, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            restarted.start();
            eq("answered", restarted.entrySnapshot(p.linkId, mid).state, "No.6b: sync close saved button press");
            eq("ok", restarted.entrySnapshot(p.linkId, mid).reply, "No.6b: sync close preserved reply");
        }
    }

    // good-test: Samsung No. 7 — caught a >8-level nested card body breaking every subsequent save on Android.
    private static void awaySamsungNo7_deeplyNestedCardBodyRefused() throws Exception {
        long now = 1798500000L;
        Fake f = new Fake();
        f.now = now * 1000L;
        f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
        TrapStore st = new TrapStore();
        AtomicLong clk = new AtomicLong(now);
        AwayInbox inbox = makeOnlineInbox(f, st, clk, false);
        String boxId = inbox.boxSnapshot().boxId;
        Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "No7-phone", "sender"));
        AwayInbox.PreparedLink p = inbox.prepareAndQueueLink(cli.opaqueId());
        inbox.onLinked(p.linkId);
        inbox.commitNewLink(cli.opaqueId(), p);
        inbox.drain();
        byte[] key = AwaySeal.fromBase64Url(p.keyB64);

        // Helper: builds a card body with total container depth = `levels` (counting body itself as level 1).
        java.util.function.IntFunction<String> nestedBodyJson = levels -> {
            StringBuilder sb = new StringBuilder("{\"title\":");
            for (int i = 1; i < levels; i++) sb.append('[');
            sb.append("\"x\"");
            for (int i = 1; i < levels; i++) sb.append(']');
            return sb.append('}').toString();
        };

        // 1. Depth 8 (body + 7 nested lists = 8 levels): allowed, stored, saves & restarts cleanly!
        String id8 = "70000000000000000000000000000008";
        String up8 = "{\"id\":\"" + id8 + "\",\"seq\":1,\"exp\":" + (now + 3600L)
                + ",\"req\":{\"method\":\"POST\",\"path\":\"/v1/companion/cards\",\"body\":" + nestedBodyJson.apply(8) + "}}";
        AwayInbox.Ack ack8 = inbox.onMsg(p.linkId, id8, AwaySeal.seal(key, boxId, p.linkId, "up", up8));
        check(ack8 != null && !ack8.bad, "No.7 (depth 8): accepted");
        inbox.drain();
        eq("waiting", inbox.entrySnapshot(p.linkId, id8).state, "No.7 (depth 8): waiting");
        eq(inbox.saveJsonForTest(), st.disk, "No.7 (depth 8): saved cleanly");

        // 2. Depth 9 (body + 8 nested lists = 9 levels): refused with not_allowed_from_away, stored WITHOUT body!
        String id9 = "70000000000000000000000000000009";
        String up9 = "{\"id\":\"" + id9 + "\",\"seq\":2,\"exp\":" + (now + 3600L)
                + ",\"req\":{\"method\":\"POST\",\"path\":\"/v1/companion/cards\",\"body\":" + nestedBodyJson.apply(9) + "}}";
        AwayInbox.Ack ack9 = inbox.onMsg(p.linkId, id9, AwaySeal.seal(key, boxId, p.linkId, "up", up9));
        check(ack9 != null && !ack9.bad, "No.7 (depth 9): non-bad ack");
        inbox.drain();
        AwayInbox.Entry e9 = inbox.entrySnapshot(p.linkId, id9);
        eq("refused", e9.state, "No.7 (depth 9): refused");
        eq("not_allowed_from_away", e9.reason, "No.7 (depth 9): reason not_allowed_from_away");
        eq(null, e9.req, "No.7 (depth 9): stored without body");
        eq(inbox.saveJsonForTest(), st.disk, "No.7 (depth 9): saved cleanly");

        // 3. Depth 12 (the Android Json.stringify depth-16 killer!): refused with not_allowed_from_away, saves & restarts cleanly!
        String id12 = "70000000000000000000000000000012";
        String up12 = "{\"id\":\"" + id12 + "\",\"seq\":3,\"exp\":" + (now + 3600L)
                + ",\"req\":{\"method\":\"POST\",\"path\":\"/v1/companion/cards\",\"body\":" + nestedBodyJson.apply(12) + "}}";
        AwayInbox.Ack ack12 = inbox.onMsg(p.linkId, id12, AwaySeal.seal(key, boxId, p.linkId, "up", up12));
        check(ack12 != null && !ack12.bad, "No.7 (depth 12): non-bad ack");
        inbox.drain();
        AwayInbox.Entry e12 = inbox.entrySnapshot(p.linkId, id12);
        eq("refused", e12.state, "No.7 (depth 12): refused");
        eq("not_allowed_from_away", e12.reason, "No.7 (depth 12): reason not_allowed_from_away");
        eq(null, e12.req, "No.7 (depth 12): stored without body");
        eq(inbox.saveJsonForTest(), st.disk, "No.7 (depth 12): save did NOT fail");

        // 4. Depth 20 (exceeds Json.parse 16-level limit): bad ack, nothing stored.
        String id20 = "70000000000000000000000000000020";
        String up20 = "{\"id\":\"" + id20 + "\",\"seq\":4,\"exp\":" + (now + 3600L)
                + ",\"req\":{\"method\":\"POST\",\"path\":\"/v1/companion/cards\",\"body\":" + nestedBodyJson.apply(20) + "}}";
        AwayInbox.Ack ack20 = inbox.onMsg(p.linkId, id20, AwaySeal.seal(key, boxId, p.linkId, "up", up20));
        check(ack20 != null && ack20.bad, "No.7 (depth 20): bad ack from parse limit");
        eq(null, inbox.entrySnapshot(p.linkId, id20), "No.7 (depth 20): not stored");

        // 5. Subsequent normal card + restart from disk still work cleanly!
        String idOk = "70000000000000000000000000000099";
        String upOk = Json.stringify(Json.fields("id", idOk, "seq", 5, "exp", now + 3600L,
                "req", Json.fields("method", "POST", "path", "/v1/companion/cards",
                        "body", Json.fields("message", "Normal card still works"))));
        AwayInbox.Ack ackOk = inbox.onMsg(p.linkId, idOk, AwaySeal.seal(key, boxId, p.linkId, "up", upOk));
        check(ackOk != null && !ackOk.bad, "No.7: normal card after deep card accepted");
        inbox.drain();
        eq(inbox.saveJsonForTest(), st.disk, "No.7: memory == disk after normal card");

        AwayInbox restarted = new AwayInbox(f.cards, f.auth, st, clk::get, () -> false, () -> "TV",
                () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
        restarted.start();
        eq("on", restarted.state(), "No.7: restarted cleanly as on");
        eq(1, restarted.linkCount(), "No.7: link preserved after restart");
        eq("refused", restarted.entrySnapshot(p.linkId, id12).state, "No.7: refused entry survived restart");
        eq("waiting", restarted.entrySnapshot(p.linkId, idOk).state, "No.7: normal waiting card survived restart");
    }

    // good-test: Samsung No. 8 — lone UTF-16 surrogates never break save/seal on Android; caught quoteUtf8 turning them into '?' instead of U+FFFD.
    private static void awaySamsungNo8_loneSurrogateTextAndTvName() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;
        File dir = Files.createTempDirectory("herald-away-no8-").toFile();
        try {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            AwayInbox.Store fileStore = AwayInbox.fileStore(dir, null);
            AtomicReference<String> tvName = new AtomicReference<>("Living \uD83D Room");
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, fileStore, () -> now, () -> true, tvName::get,
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            f.cards.setAway(inbox);
            inbox.setRunner(f.api.companion::handleAway);
            inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
            inbox.setEnabled(true);
            String boxId = inbox.boxSnapshot().boxId;
            inbox.setBox(boxId + "." + AwaySeal.toBase64Url(new byte[16]), now + 86400L);
            inbox.onConnected();
            inbox.onServerPlan(sub, now - 60, now + 86400L, now + 86400L);
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "No8-phone", "sender"));
            AwayInbox.PreparedLink p = inbox.prepareAndQueueLink(cli.opaqueId());
            inbox.onLinked(p.linkId);
            inbox.commitNewLink(cli.opaqueId(), p);
            inbox.drain();
            byte[] key = AwaySeal.fromBase64Url(p.keyB64);

            // Card with lone high surrogate (\uD83D) and lone low surrogate (\uDE00) in title/message, plus valid emoji.
            String mid = "80000000000000000000000000000001";
            String upRaw = "{\"id\":\"" + mid + "\",\"seq\":1,\"exp\":" + (now + 3600L)
                    + ",\"req\":{\"method\":\"POST\",\"path\":\"/v1/companion/cards\",\"body\":"
                    + "{\"title\":\"Cut \\ud83d half\",\"message\":\"Tail \\ude00 and ok \uD83D\uDE00\","
                    + "\"buttons\":[{\"id\":\"yes\",\"label\":\"Go \\ud83d\"}]}}}";
            AwayInbox.Ack ack = inbox.onMsg(p.linkId, mid, AwaySeal.seal(key, boxId, p.linkId, "up", upRaw));
            check(ack != null && !ack.bad, "No.8: lone-surrogate card accepted");
            inbox.drain();
            check(new File(dir, "away.json").exists(), "No.8: fileStore saved cleanly");
            eq(1, f.cards.showing().size(), "No.8: lone-surrogate card came onto board");
            CardSpec spec = f.cards.showing().get(0).spec;
            f.cards.attached(spec, f.now);
            f.cards.press(spec, 0);
            inbox.drain();

            // Open the sealed answer: MUST decrypt with strict UTF-8 and replace lone surrogate in TV name with U+FFFD!
            AwayInbox.Entry e = inbox.entrySnapshot(p.linkId, mid);
            eq("answered", e.state, "No.8: answered state saved");
            eq("yes", e.reply, "No.8: reply preserved");
            String opened = AwaySeal.open(key, boxId, p.linkId, "down", e.sealedOut);
            AwaySeal.DownAnswer ans = AwaySeal.parseDown(opened);
            check(ans != null, "No.8: sealed answer parses cleanly");
            eq("Living \uFFFD Room", ans.tv, "No.8: lone high surrogate in TV name became U+FFFD, not '?'");

            // Also verify lone low surrogate and valid full emoji in TV name!
            tvName.set("\uDE00 TV \uD83D\uDE00");
            String mid2 = "80000000000000000000000000000002";
            String up2 = Json.stringify(Json.fields("id", mid2, "seq", 2, "exp", now + 3600L,
                    "req", Json.fields("method", "POST", "path", "/v1/companion/cards",
                            "body", Json.fields("message", "Second"))));
            inbox.onMsg(p.linkId, mid2, AwaySeal.seal(key, boxId, p.linkId, "up", up2));
            inbox.drain();
            String opened2 = AwaySeal.open(key, boxId, p.linkId, "down", inbox.entrySnapshot(p.linkId, mid2).sealedOut);
            AwaySeal.DownAnswer ans2 = AwaySeal.parseDown(opened2);
            check(ans2 != null, "No.8: second sealed answer parses cleanly");
            eq("\uFFFD TV \uD83D\uDE00", ans2.tv, "No.8: lone low surrogate became U+FFFD while full emoji stayed intact");

            // Restart from real fileStore on disk: everything reloads cleanly!
            AwayInbox restarted = new AwayInbox(f.cards, f.auth, fileStore, () -> now, () -> false, tvName::get,
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            restarted.start();
            eq("on", restarted.state(), "No.8: restarted cleanly from disk");
            eq("answered", restarted.entrySnapshot(p.linkId, mid).state, "No.8: answered entry survived restart");
        } finally {
            new File(dir, "away.json").delete();
            new File(dir, "away.json.corrupt").delete();
            dir.delete();
        }
    }

    // Samsung No. 14 proof: a pass arriving while Off is being finished survives onOffDone and restart.
    private static void awaySamsungNo14_passDuringOffSurvivesRestart() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;

        // 14a: acceptPass arrives while onOffDone() is mid-save (overlapping on saveLock) -> pass survives restart!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, false);
            inbox.setEnabled(false);
            check(inbox.boxSnapshot().pendingOff, "No.14a: pendingOff set");

            st.armNext(false);
            Thread offDone = new Thread(inbox::onOffDone, "test-no14a-offdone");
            offDone.setDaemon(true);
            offDone.start();
            check(st.entered.await(3, TimeUnit.SECONDS), "No.14a: onOffDone entered save");

            long newPaid = now + 45L * 86400L;
            String newPass = makeTestPass("prod", sub, "monthly", newPaid, now + 10, newPaid);
            AtomicInteger passCode = new AtomicInteger();
            Thread passThread = startBgStatus(() -> inbox.acceptPass(newPass, makeTestTicket()), passCode);
            st.release.countDown();
            offDone.join(3000);
            passThread.join(3000);
            eq(200, passCode.get(), "No.14a: acceptPass returned 200");
            inbox.drain();

            AwayInbox restarted = new AwayInbox(f.cards, f.auth, st, clk::get, () -> false, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            restarted.start();
            check(restarted.currentPlan() != null && restarted.currentPlan().end == newPaid,
                    "No.14a: newer pass survived onOffDone + restart");
            eq("on", restarted.setEnabled(true).get("state"), "No.14a: can turn back on after restart");
        }

        // 14b: onOffDone() runs while acceptPass() is mid-save -> resaves cleanly, pass and !pendingOff survive restart!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = makeOnlineInbox(f, st, clk, false);
            inbox.setEnabled(false);
            check(inbox.boxSnapshot().pendingOff, "No.14b: pendingOff set");

            st.armNext(false);
            long newPaid = now + 60L * 86400L;
            String newPass = makeTestPass("prod", sub, "monthly", newPaid, now + 20, newPaid);
            AtomicInteger passCode = new AtomicInteger();
            Thread passThread = startBgStatus(() -> inbox.acceptPass(newPass, makeTestTicket()), passCode);
            check(st.entered.await(3, TimeUnit.SECONDS), "No.14b: acceptPass entered save");

            Thread offDone = new Thread(inbox::onOffDone, "test-no14b-offdone");
            offDone.setDaemon(true);
            offDone.start();
            waitCondition(() -> !inbox.boxSnapshot().pendingOff, 3000, "No.14b: onOffDone cleared pendingOff under board");
            st.release.countDown();
            passThread.join(3000);
            offDone.join(3000);
            eq(200, passCode.get(), "No.14b: acceptPass returned 200");
            inbox.drain();

            AwayInbox restarted = new AwayInbox(f.cards, f.auth, st, clk::get, () -> false, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            restarted.start();
            check(!restarted.boxSnapshot().pendingOff, "No.14b: pendingOff false after restart");
            check(restarted.currentPlan() != null && restarted.currentPlan().end == newPaid,
                    "No.14b: newer pass survived overlapping onOffDone + restart");
            eq("on", restarted.setEnabled(true).get("state"), "No.14b: can turn back on after restart");
        }

        // 14c: Server-change pendingOff clears pass for old server, new pass arrives for new server, then onOffDone finishes -> survives restart!
        {
            Fake f = new Fake();
            f.now = now * 1000L;
            AtomicReference<String> srv = new AtomicReference<>("http://127.0.0.1:1");
            TrapStore st = new TrapStore();
            AtomicLong clk = new AtomicLong(now);
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, st, clk::get, () -> false, () -> "TV",
                    srv::get, AwayKeys::forServer, false);
            inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
            inbox.setEnabled(true);
            inbox.setBox(inbox.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), now + 86400L);
            inbox.drain();

            srv.set("http://127.0.0.1:2");
            check(inbox.onServerChangedIfDifferent("http://127.0.0.1:2"), "No.14c: server change started pendingOff");
            check(inbox.boxSnapshot().pendingOff, "No.14c: pendingOff active for old box");
            long paidB = now + 90L * 86400L;
            inbox.acceptPass(makeTestPass("prod", sub, "monthly", paidB, now + 30, paidB), makeTestTicket());
            inbox.onOffDone();
            inbox.drain();

            AwayInbox restarted = new AwayInbox(f.cards, f.auth, st, clk::get, () -> false, () -> "TV",
                    srv::get, AwayKeys::forServer, false);
            restarted.start();
            check(!restarted.boxSnapshot().pendingOff, "No.14c: pendingOff cleared on restart");
            check(restarted.currentPlan() != null && restarted.currentPlan().end == paidB,
                    "No.14c: pass for new server survived server-change onOffDone + restart");
            eq("on", restarted.setEnabled(true).get("state"), "No.14c: turns on cleanly for new server");
        }
    }

    // ---- Four questions from LG (42d60037): tests for unreadable store, blocked away cards, monotonic 10 s reveal, and Off sweep

    private static final class VirtualBoardScreen {
        final Fake f;
        final AwayInbox inbox;
        final String linkId;
        final AtomicLong wallSec;
        final AtomicLong monoSec;
        final Map<String, Long> firstShownMs = new LinkedHashMap<>();
        java.util.function.Predicate<CardBoard.Entry> noSafePlace = e -> false;
        /** Cards the drawing does not reach. */
        java.util.function.Predicate<CardBoard.Entry> undrawn = e -> false;
        boolean pairingOpen;
        long t0Ms;
        long nextSeq = 1;
        long lastMinute;

        VirtualBoardScreen(String stacking, boolean gamingSafeArea, long startWallSec, long startMonoSec) throws Exception {
            f = new Fake();
            wallSec = new AtomicLong(startWallSec);
            monoSec = new AtomicLong(startMonoSec);
            f.now = startWallSec * 1000L;
            f.screen = true;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            TrapStore st = new TrapStore();
            inbox = new AwayInbox(f.cards, f.auth, st, wallSec::get, monoSec::get, () -> f.screen,
                    () -> "TV", () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, null, false);
            f.cards.setAway(inbox);
            f.auth.setOnRemoved(inbox::onClientRemoved);
            inbox.setRunner(f.api.companion::handleAway);
            String sub = "0123456789abcdef0123456789abcdef";
            inbox.acceptPass(makeTestPass("prod", sub, "monthly", startWallSec + 30L * 86400L,
                    startWallSec - 60, startWallSec + 30L * 86400L), makeTestTicket());
            inbox.setEnabled(true);
            inbox.setBox(inbox.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), startWallSec + 30L * 86400L);
            inbox.onConnected();
            inbox.onServerPlan(sub, startWallSec - 60, startWallSec + 30L * 86400L, startWallSec + 30L * 86400L);
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "LG4-phone", "sender"));
            AwayInbox.PreparedLink p = inbox.prepareAndQueueLink(cli.opaqueId());
            inbox.onLinked(p.linkId);
            inbox.commitNewLink(cli.opaqueId(), p);
            linkId = p.linkId;
            inbox.drain();
            if (stacking != null) {
                f.settings.put(at("categories", List.of(Json.fields("id", "general", "style", Json.fields("stacking", stacking)))));
            }
            if (gamingSafeArea) {
                f.cards.viewing().put(Json.fields("revision", f.cards.viewing().state("").get("revision"), "selection", "gaming"));
            }
            f.cards.tick();
            t0Ms = f.now;
        }

        void postAway(String msgId, long expSec, Object... bodyFields) {
            inbox.testMessage(linkId, msgId, nextSeq++, expSec, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields(bodyFields)));
            inbox.drain();
        }

        static boolean isGlow(CardBoard.Entry e) {
            return "edge_glow".equals(e.appearance.fields.get("layout"));
        }

        /** Also a card with a frame of light around the screen, as an alarm has: EdgeGlowOverlay draws only one of them. */
        static boolean glows(CardBoard.Entry e) {
            Map<String, Object> look = e.appearance.fields;
            return !"none".equals(SurfaceStyle.edgeGlowMode((String) look.get("layout"), (String) look.get("edge_glow")));
        }

        void draw() {
            if (!f.overlay || !f.screen) return;
            CardBoard.Entry winningGlow = null;
            List<CardBoard.Entry> visible = f.cards.showing();
            for (CardBoard.Entry e : visible) {
                if (glows(e) && (winningGlow == null || e.spec.rank() > winningGlow.spec.rank()
                        || (e.spec.rank() == winningGlow.spec.rank() && e.order > winningGlow.order))) {
                    winningGlow = e;
                }
            }
            for (CardBoard.Entry e : visible) {
                if (noSafePlace.test(e) && f.cards.needsSafePlacement(e)) {
                    f.cards.noSafeSlot(e.spec);
                }
            }
            for (CardBoard.Entry e : visible) {
                if (!f.cards.mayPresent(e.spec) || !f.cards.comesUp(e, e.spec) || undrawn.test(e)) continue;
                if (isGlow(e) && e.spec.showBefore > 0 && (pairingOpen || e != winningGlow)) continue;
                f.cards.attached(e.spec, f.now);
                firstShownMs.putIfAbsent(e.spec.message, f.now - t0Ms);
            }
        }

        void stepHalfSecond() {
            f.now += 500;
            wallSec.set(f.now / 1000L);
            if (((f.now - t0Ms) % 1000L) == 0) monoSec.incrementAndGet();
            f.cards.tick();
            draw();
            long min = (f.now - t0Ms) / 60_000L;
            if (min != lastMinute) {
                lastMinute = min;
                inbox.tick();
            }
            inbox.drain();
            draw();
        }

        void runSeconds(long seconds) {
            for (long n = 0; n < seconds * 2; n++) stepHalfSecond();
        }

        /** Posts a home card and returns seconds until it attaches, or -1 if not shown within maxSec. */
        double showHomeWithin(long maxSec, Object... fields) {
            long startMs = f.now;
            f.card(fields);
            draw();
            String msg = (String) Json.fields(fields).get("message");
            for (long n = 0; n <= maxSec * 2; n++) {
                if (firstShownMs.containsKey(msg)) return (t0Ms + firstShownMs.get(msg) - startMs) / 1000.0;
                stepHalfSecond();
            }
            return -1.0;
        }
    }

    // ---- Two questions from Samsung (132d11b4): a card from away that nobody has seen takes neither the remote nor a place

    /** What keeps the away card off the screen. "gap" is the moment between its arrival and the next drawing. */
    private static VirtualBoardScreen unseenScene(String why, int maxVisible) throws Exception {
        VirtualBoardScreen tv = new VirtualBoardScreen("queue", why.equals("no place"), 1798500000L, 1_000L);
        tv.f.settings.put(at("display", Json.fields("max_visible", maxVisible, "clock_enabled", true)));
        if (why.equals("pairing")) tv.pairingOpen = tv.f.pairingShown = true;
        if (why.equals("glow")) tv.f.card("message", "ALARM", "id", "alarm", "category", "alarm",
                "style", Json.fields("duration", 0, "sticky_cap", 0), "priority", "high");
        if (why.equals("no place")) tv.noSafePlace = e -> e.spec.message.startsWith("AWAY");
        tv.draw();
        return tv;
    }

    private static void doorCard(VirtualBoardScreen tv) {
        tv.f.card("message", "DOOR", "id", "door", "category", "doorbell", "style", Json.fields("duration", 0, "sticky_cap", 0),
                "buttons", List.of(Json.fields("id", "open", "label", "Open", "action", "event")));
        tv.draw();
    }

    private static void awayWithButton(VirtualBoardScreen tv, String id, boolean glow) {
        List<Object> yes = List.of(Json.fields("id", "yes", "label", "Yes"));
        if (glow) tv.postAway(id, 1798500000L + 86400L, "message", "AWAY", "category", "general", "buttons", yes, "look", "ambient-glow");
        else tv.postAway(id, 1798500000L + 86400L, "message", "AWAY", "category", "general", "buttons", yes);
    }

    private static String remote(VirtualBoardScreen tv) {
        CardSpec owner = tv.f.cards.focusOwner();
        return owner == null ? "nobody" : owner.message;
    }

    private static boolean onScreen(VirtualBoardScreen tv, String message) {
        return tv.f.cards.showing().stream().anyMatch(e -> e.attached && message.equals(e.spec.message));
    }

    private static void awayUnseenCardNeverTakesTheRemote() throws Exception {
        for (String why : List.of("gap", "pairing", "glow")) {
            VirtualBoardScreen tv = unseenScene(why, 3);
            doorCard(tv);
            String id = "e1000000000000000000000000000001";
            awayWithButton(tv, id, !why.equals("gap"));
            eq("DOOR", remote(tv), why + ": the card on the screen keeps the remote when an unseen card arrives");
            if (why.equals("gap")) {
                tv.draw();
                eq("AWAY", remote(tv), "gap: the away card gets the remote once it is on the screen");
                continue;
            }
            for (int n = 0; n < 260; n++) {
                tv.stepHalfSecond();
                eq("DOOR", remote(tv), why + ": the remote stays with DOOR, half second " + n);
            }
            CardSpec door = tv.f.cards.focusOwner();
            tv.f.cards.press(door, 0);
            tv.inbox.drain();
            check(!onScreen(tv, "DOOR"), why + ": OK pressed the card on the screen");
            eq("waiting", tv.inbox.entrySnapshot(tv.linkId, id).state, why + ": OK did not answer the unseen card");
        }
        // Its glow is on the screen, but its button is not.
        VirtualBoardScreen tv = unseenScene("nothing", 3);
        doorCard(tv);
        awayWithButton(tv, "e1000000000000000000000000000002", true);
        tv.draw();
        check(onScreen(tv, "AWAY"), "the away glow is up");
        eq("DOOR", remote(tv), "an away glow has no button on the screen, so it leaves the remote alone");
        pass("away: a card nobody has seen never takes the remote");
    }

    private static void awayUnseenCardLeavesTheHudOpen() throws Exception {
        VirtualBoardScreen tv = unseenScene("glow", 3);
        tv.f.cards.setHud(true);
        awayWithButton(tv, "e2000000000000000000000000000001", true);
        tv.runSeconds(3);
        check(tv.f.cards.hudOpen(), "an unseen away card leaves the HUD open");

        tv = unseenScene("gap", 3);
        tv.f.cards.setHud(true);
        awayWithButton(tv, "e2000000000000000000000000000002", false);
        check(tv.f.cards.hudOpen(), "the HUD stays until the away card is on the screen");
        tv.draw();
        check(!tv.f.cards.hudOpen(), "then the HUD pauses at once, as for a card from home");
        pass("away: a card nobody has seen leaves the HUD open");
    }

    private static void awayUnseenCardTakesNoCardOffTheScreen() throws Exception {
        for (String why : List.of("pairing", "glow", "no place")) for (int max : new int[]{1, 2, 3}) {
            if (why.equals("glow") && max == 1) continue; // DOOR has already taken the place of the other glow.
            VirtualBoardScreen tv = unseenScene(why, max);
            doorCard(tv);
            for (int n = tv.f.cards.showing().size(); n < max; n++) {
                tv.f.card("message", "HOME" + n, "id", "home" + n, "category", n == 1 ? "media" : "reminder",
                        "style", Json.fields("duration", 0, "sticky_cap", 0));
                tv.draw();
            }
            eq(max, tv.f.cards.showing().size(), why + " " + max + ": the screen is full");
            String id = "e3000000000000000000000000000001";
            awayWithButton(tv, id, !why.equals("no place"));
            for (int n = 0; n < 260; n++) {
                check(onScreen(tv, "DOOR"), why + ", max_visible " + max + ": DOOR stays, half second " + n);
                tv.stepHalfSecond();
            }
            eq(max, tv.f.cards.showing().size(), why + " " + max + ": every card from home is still there");
            eq("waiting", tv.inbox.entrySnapshot(tv.linkId, id).state, why + " " + max + ": the away card still waits");
            tv.pairingOpen = tv.f.pairingShown = false;
            tv.noSafePlace = e -> false;
            for (CardBoard.Entry e : tv.f.cards.showing()) tv.f.cards.delete(e.spec.id);
            for (int n = 0; n < 130 && !tv.firstShownMs.containsKey("AWAY"); n++) tv.stepHalfSecond();
            check(tv.firstShownMs.containsKey("AWAY"), why + " " + max + ": the away card shows within about a minute once it can");
        }
        pass("away: a card nobody has seen takes no card off the screen");
    }

    private static void awayUnseenCardHoldsNoCardBack() throws Exception {
        for (String why : List.of("pairing", "glow")) {
            VirtualBoardScreen tv = unseenScene(why, 3);
            for (int n = 1; n <= 20; n++) awayWithButton(tv, String.format("e4%030x", n), true);
            for (int n = 0; n < 12; n++) {
                eq(0.0, tv.showHomeWithin(300, "message", "HOME" + n, "id", "home" + n, "category", "general"),
                        why + ": card " + n + " from home shows at once beside 20 unseen away cards of its category");
                tv.f.cards.delete("home" + n);
                tv.runSeconds(13);
            }
        }
        pass("away: a card nobody has seen holds no card back");
    }

    private static String apiStatus(Runnable r) {
        try {
            r.run();
            return "200";
        } catch (Api.Failure e) {
            return e.status + " " + e.getMessage();
        }
    }

    private static void chmod(File path, String perms) throws IOException {
        Files.setPosixFilePermissions(path.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString(perms));
    }

    // good-test: LG-Q1 — caught unreadable away.json / unreadable directory being treated as off or renamed to .corrupt.
    private static void awayLgQ1_unreadableStoreStaysUnavailableAndRecovers() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;
        String msgId = "a1000000000000000000000000000001";

        // Subcases 1a (file chmod 000) and 1b (folder chmod 000) with the real fileStore:
        for (int mode = 0; mode < 2; mode++) {
            File dir = Files.createTempDirectory("herald-away-lgq1-" + mode + "-").toFile();
            try {
                Fake f = new Fake();
                f.now = now * 1000L;
                f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
                AwayInbox seed = new AwayInbox(f.cards, f.auth, AwayInbox.fileStore(dir, null), () -> now, () -> false,
                        () -> "TV", () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
                seed.start();
                seed.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                seed.setEnabled(true);
                String origBox = seed.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]);
                seed.setBox(origBox, now + 86400L);
                seed.onConnected();
                seed.onServerPlan(sub, now - 60, now + 86400L, now + 86400L);
                Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "LGQ1-" + mode, "sender"));
                AwayInbox.PreparedLink p = seed.prepareAndQueueLink(cli.opaqueId());
                seed.onLinked(p.linkId);
                seed.commitNewLink(cli.opaqueId(), p);
                seed.testMessage(p.linkId, msgId, 1, now + 3600L, null,
                        new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Dinner")));
                seed.drain();
                seed.close();
                String originalDisk = Files.readString(new File(dir, "away.json").toPath());

                if (mode == 0) chmod(new File(dir, "away.json"), "---------");
                else chmod(dir, "---------");

                AwayInbox inbox = new AwayInbox(f.cards, f.auth, AwayInbox.fileStore(dir, null), () -> now, () -> false,
                        () -> "TV", () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
                inbox.start();
                Map<String, Object> summary = inbox.companionSummary();
                eq("unavailable", summary.get("state"), "LG-Q1(" + mode + "): state unavailable, never off");
                eq("service_off", summary.get("reason"), "LG-Q1(" + mode + "): reason service_off");
                eq("500 away store failed", apiStatus(() -> inbox.acceptPass(
                        makeTestPass("prod", sub, "monthly", now + 90000L, now - 10, now + 90000L), makeTestTicket())),
                        "LG-Q1(" + mode + "): pass answers 500 away store failed");
                eq("500 away store failed", apiStatus(() -> inbox.setEnabled(true)), "LG-Q1(" + mode + "): on answers 500");
                eq("500 away store failed", apiStatus(() -> inbox.prepareAndQueueLink(cli.opaqueId())), "LG-Q1(" + mode + "): join answers 500");
                eq("500 away store failed", apiStatus(() -> inbox.deleteLinkForOwner(cli.opaqueId())), "LG-Q1(" + mode + "): leave answers 500");
                eq("500 away store failed", apiStatus(() -> inbox.setEnabled(false)), "LG-Q1(" + mode + "): off answers 500");
                eq("unavailable", inbox.companionSummary().get("state"), "LG-Q1(" + mode + "): still unavailable after rejected calls");

                // Restore permissions: verify nothing was written or renamed, then minute tick recovers everything!
                if (mode == 0) chmod(new File(dir, "away.json"), "rw-------");
                else chmod(dir, "rwx------");
                check(new File(dir, "away.json").exists(), "LG-Q1(" + mode + "): away.json not renamed away");
                check(!new File(dir, "away.json.corrupt").exists(), "LG-Q1(" + mode + "): no .corrupt created");
                eq(originalDisk, Files.readString(new File(dir, "away.json").toPath()), "LG-Q1(" + mode + "): away.json untouched");

                inbox.tick();
                inbox.drain();
                eq("on", inbox.companionSummary().get("state"), "LG-Q1(" + mode + "): recovered to on after minute tick");
                check(inbox.hasLinkForOwner(cli.opaqueId()), "LG-Q1(" + mode + "): link recovered");
                eq(origBox, inbox.boxSnapshot().box, "LG-Q1(" + mode + "): box recovered");
                check(inbox.entrySnapshot(p.linkId, msgId) != null, "LG-Q1(" + mode + "): waiting message recovered");
                inbox.close();
            } finally {
                try { chmod(dir, "rwx------"); } catch (IOException ignored) {}
                File[] list = dir.listFiles();
                if (list != null) {
                    for (File child : list) {
                        try { chmod(child, "rw-------"); } catch (IOException ignored) {}
                        child.delete();
                    }
                }
                dir.delete();
            }
        }

        // Subcase 1c: Real async worker + real AwayLink + ScenarioRelay — first reads throw IOException,
        // then read succeeds on next minute tick and the link comes up WITHOUT a restart!
        File dir = Files.createTempDirectory("herald-away-lgq1-live-").toFile();
        try (ScenarioRelay relay = new ScenarioRelay()) {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", relay.url)));
            AwayInbox seed = new AwayInbox(f.cards, f.auth, AwayInbox.fileStore(dir, null), () -> now, () -> false,
                    () -> "TV", () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            seed.start();
            seed.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
            seed.setEnabled(true);
            seed.setBox(seed.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), now + 86400L);
            seed.onConnected();
            seed.onServerPlan(sub, now - 60, now + 86400L, now + 86400L);
            Auth.Client cli = f.auth.authorize("Bearer " + pairPhone(f, "LGQ1-live", "sender"));
            AwayInbox.PreparedLink p = seed.prepareAndQueueLink(cli.opaqueId());
            seed.onLinked(p.linkId);
            seed.commitNewLink(cli.opaqueId(), p);
            seed.testMessage(p.linkId, msgId, 1, now + 3600L, null,
                    new AwayInbox.Req("POST", "/v1/companion/cards", Json.fields("message", "Live recover")));
            seed.drain();
            seed.close();

            AwayInbox.Store backing = AwayInbox.fileStore(dir, null);
            AtomicBoolean broken = new AtomicBoolean(true);
            AtomicInteger loads = new AtomicInteger();
            AtomicInteger saves = new AtomicInteger();
            AtomicInteger putAsides = new AtomicInteger();
            AwayInbox.Store flaky = new AwayInbox.Store() {
                @Override public String load() throws IOException {
                    loads.incrementAndGet();
                    if (broken.get()) throw new IOException("EIO");
                    return backing.load();
                }
                @Override public void save(String json) throws IOException {
                    saves.incrementAndGet();
                    backing.save(json);
                }
                @Override public void putAside() {
                    putAsides.incrementAndGet();
                    backing.putAside();
                }
            };

            AwayInbox inbox = new AwayInbox(f.cards, f.auth, flaky, () -> now, () -> false, () -> "TV",
                    () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, true);
            AwayLink link = new AwayLink(inbox, f.settings::away, null, () -> now, null, 30, 5000L);
            inbox.setSender(link);
            f.auth.setOnRemoved(inbox::onClientRemoved);
            inbox.start();
            link.start();
            try {
                eq("unavailable", inbox.companionSummary().get("state"), "LG-Q1-live: unavailable on failed start read");
                eq("service_off", inbox.companionSummary().get("reason"), "LG-Q1-live: reason service_off");
                eq("500 away store failed", apiStatus(() -> link.requestLink(cli.opaqueId())), "LG-Q1-live: requestLink -> 500");

                // Two minute ticks while still unreadable: retries load, writes nothing, never puts aside or reports off.
                inbox.tick();
                waitCondition(() -> loads.get() >= 2, 3000, "LG-Q1-live: tick 1 retried load");
                inbox.tick();
                waitCondition(() -> loads.get() >= 3, 3000, "LG-Q1-live: tick 2 retried load");
                eq(0, saves.get(), "LG-Q1-live: 0 writes while unreadable");
                eq(0, putAsides.get(), "LG-Q1-live: never put aside on read error");
                eq("unavailable", inbox.companionSummary().get("state"), "LG-Q1-live: never reported off");

                // Read works again -> next minute tick restores state AND brings live socket up without a restart!
                broken.set(false);
                inbox.tick();
                waitCondition(() -> relay.socketCount.get() >= 1 && relay.activeSockets.get() == 1
                                && "on".equals(inbox.state()) && inbox.hasLinkForOwner(cli.opaqueId())
                                && inbox.entrySnapshot(p.linkId, msgId) != null,
                        8000, "LG-Q1-live: link came up and restored box, link, and waiting message without restart");
            } finally {
                link.close();
                inbox.close();
            }
        } finally {
            deleteTree(dir);
        }
    }

    // LG-Q1b regression guard: a file read whole that is invalid JSON is still put aside to away.json.corrupt.
    private static void awayLgQ1b_corruptStoreStillPutAside() throws Exception {
        long now = 1798500000L;
        File dir = Files.createTempDirectory("herald-away-lgq1b-").toFile();
        try {
            Files.writeString(new File(dir, "away.json").toPath(), "{broken");
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            AwayInbox inbox = new AwayInbox(f.cards, f.auth, AwayInbox.fileStore(dir, null), () -> now, () -> false,
                    () -> "TV", () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            inbox.start();
            eq("off", inbox.companionSummary().get("state"), "LG-Q1b: corrupt JSON starts clean as off");
            check(!new File(dir, "away.json").exists(), "LG-Q1b: broken away.json moved aside");
            check(new File(dir, "away.json.corrupt").exists(), "LG-Q1b: away.json.corrupt created");
            eq("{broken", Files.readString(new File(dir, "away.json.corrupt").toPath()), "LG-Q1b: corrupt bytes preserved aside");
            inbox.close();
        } finally {
            deleteTree(dir);
        }
    }

    // good-test: LG-Q2c — caught glow-held away card blocking a queueing home card for hours instead of <= 10 s.
    private static void awayLgQ2c_glowHeldAwayCardYieldsWithin10sAndShowsLater() throws Exception {
        long now = 1798500000L;
        String awayId = "c2000000000000000000000000000001";
        VirtualBoardScreen tv = new VirtualBoardScreen("queue", false, now, 1_000L);
        // Stronger sticky home glow holds the single edge-glow slot.
        tv.f.card("message", "ALARM", "id", "alarm", "category", "alarm", "look", "ambient-glow",
                "style", Json.fields("duration", 0, "sticky_cap", 0), "priority", "high");
        tv.draw();
        tv.postAway(awayId, now + 86400L, "message", "AWAY", "category", "general", "look", "ambient-glow");
        tv.runSeconds(2);
        eq("waiting", tv.inbox.entrySnapshot(tv.linkId, awayId).state, "LG-Q2c: away glow kept off screen stays waiting");

        // Home card in the same queueing category MUST show within 10 s at the latest!
        double waitedSec = tv.showHomeWithin(30, "message", "DOOR", "id", "door", "category", "general");
        check(waitedSec >= 0.0 && waitedSec <= 10.0,
                "LG-Q2c: home card in queueing category showed within 10 s (got " + waitedSec + " s)");
        eq("waiting", tv.inbox.entrySnapshot(tv.linkId, awayId).state, "LG-Q2c: yielded away card remains waiting in inbox");

        // Once the stronger glow and home card leave, the away card is offered again and shows!
        tv.f.cards.delete("door");
        tv.f.cards.delete("alarm");
        for (int s = 0; s < 140 && !tv.firstShownMs.containsKey("AWAY"); s++) tv.stepHalfSecond();
        check(tv.firstShownMs.containsKey("AWAY"), "LG-Q2c: away glow showed once room opened");
        eq("shown", tv.inbox.entrySnapshot(tv.linkId, awayId).state, "LG-Q2c: away card transitioned to shown");
    }

    // good-test: LG-Q2d — caught unshown away card with no safe slot cutting short home cards in a replace category.
    private static void awayLgQ2d_safeAreaReplaceCategoryNeverCutsHomeCardShort() throws Exception {
        long now = 1798500000L;
        String awayId = "d2000000000000000000000000000001";
        VirtualBoardScreen tv = new VirtualBoardScreen("replace", true, now, 1_000L);
        tv.noSafePlace = e -> "AWAY".equals(e.spec.message);
        tv.postAway(awayId, now + 86400L, "message", "AWAY", "category", "general");
        tv.runSeconds(3);

        int cutShort = 0;
        Random rnd = new Random(5);
        for (int n = 0; n < 25; n++) {
            String msg = "DOOR" + n;
            double d = tv.showHomeWithin(30, "message", msg, "id", "door" + n,
                    "category", "general", "style", Json.fields("duration", 10));
            check(d >= 0.0 && d <= 1.0, "LG-Q2d: home card " + n + " showed promptly (" + d + " s)");
            int halfTicksSeen = 0;
            for (int k = 0; k < 18; k++) { // 9 s of its 10 s duration
                tv.stepHalfSecond();
                if (tv.f.cards.showing().stream().anyMatch(e -> msg.equals(e.spec.message))) halfTicksSeen++;
            }
            if (halfTicksSeen < 18) cutShort++;
            tv.runSeconds(1 + rnd.nextInt(15));
        }
        eq(0, cutShort, "LG-Q2d: 0 of 25 home cards cut short by unshown away card in replace category");
        eq("waiting", tv.inbox.entrySnapshot(tv.linkId, awayId).state, "LG-Q2d: away card stayed waiting");

        // Once safe-area room appears, the away card is offered again and shows!
        tv.noSafePlace = e -> false;
        for (int s = 0; s < 140 && !tv.firstShownMs.containsKey("AWAY"); s++) tv.stepHalfSecond();
        check(tv.firstShownMs.containsKey("AWAY"), "LG-Q2d: away card showed once safe-area room opened");
        eq("shown", tv.inbox.entrySnapshot(tv.linkId, awayId).state, "LG-Q2d: away card shown");
    }

    // good-test: LG-Q2e — caught 20 away cards without safe slots starving home cards in a queueing category.
    private static void awayLgQ2e_twentyAwayCardsInQueueingCategoryHomeShowsWithin10s() throws Exception {
        long now = 1798500000L;
        VirtualBoardScreen tv = new VirtualBoardScreen("queue", true, now, 1_000L);
        tv.noSafePlace = e -> e.spec.showBefore > 0;
        for (int n = 1; n <= 20; n++) {
            tv.postAway(String.format("e2%030x", n), now + 86400L, "message", "AWAY" + n, "category", "general");
        }
        tv.runSeconds(5);

        double worstSec = 0.0;
        for (int n = 0; n < 10; n++) {
            double d = tv.showHomeWithin(30, "message", "DOOR" + n, "id", "door" + n, "category", "general");
            check(d >= 0.0 && d <= 10.0, "LG-Q2e: home card " + n + " showed within 10 s (got " + d + " s)");
            worstSec = Math.max(worstSec, d);
            tv.f.cards.delete("door" + n);
            tv.runSeconds(13);
        }
        check(worstSec <= 10.0, "LG-Q2e: worst wait with 20 unplaceable away cards <= 10 s (" + worstSec + " s)");
    }

    // good-test: LG-Q2f — verifies 10 s unshown-away reveal hold runs on monotonic clock (wall clock jump neither ends it early nor delays it).
    private static void awayLgQ2f_reveal10sUsesMonotonicClockNotWallClock() throws Exception {
        long realNow = 1798500000L;
        String awayId = "f2000000000000000000000000000001";
        VirtualBoardScreen tv = new VirtualBoardScreen("queue", false, realNow, 1_000L);
        tv.undrawn = e -> "AWAY".equals(e.spec.message);
        tv.postAway(awayId, realNow + 86400L, "message", "AWAY", "category", "general");
        tv.draw();
        tv.f.card("message", "DOOR", "id", "door", "category", "general");
        tv.draw();
        check(tv.f.cards.showing().stream().anyMatch(e -> "AWAY".equals(e.spec.message)), "LG-Q2f: away card initially holds slot");
        check(!tv.firstShownMs.containsKey("DOOR"), "LG-Q2f: home card initially queued behind away card");

        // Wall clock jumps +400 days ahead while monotonic clock advances only 9 s -> MUST NOT end the 10 s hold early!
        tv.wallSec.set(realNow + 400L * 86400L);
        tv.f.now = tv.wallSec.get() * 1000L;
        tv.monoSec.set(1_009L);
        tv.f.cards.tick();
        tv.draw();
        check(tv.f.cards.showing().stream().anyMatch(e -> "AWAY".equals(e.spec.message)),
                "LG-Q2f: +400d wall jump at mono +9 s did NOT end 10 s hold early");
        check(!tv.firstShownMs.containsKey("DOOR"), "LG-Q2f: home card still queued at mono +9 s");

        // Wall clock jumps backward (-1 hour before start!) while monotonic clock reaches +10 s -> MUST end right at 10 s!
        tv.wallSec.set(realNow - 3600L);
        tv.f.now = tv.wallSec.get() * 1000L;
        tv.monoSec.set(1_010L);
        tv.f.cards.tick();
        tv.draw();
        check(tv.f.cards.showing().stream().noneMatch(e -> "AWAY".equals(e.spec.message)),
                "LG-Q2f: backward wall clock did NOT delay 10 s monotonic release");
        check(tv.firstShownMs.containsKey("DOOR"), "LG-Q2f: home card promoted and shown right at mono +10 s");
        eq("waiting", tv.inbox.entrySnapshot(tv.linkId, awayId).state, "LG-Q2f: away card returned to waiting");
    }

    // good-test: LG-Q4g — caught away.json.corrupt and away-*.tmp staying on disk after Off and after a start in state "off".
    private static void awayLgQ4g_offAndStartOffSweepCorruptAndTmpFiles() throws Exception {
        String sub = "0123456789abcdef0123456789abcdef";
        long now = 1798500000L;

        // g1: Off (both without a box and with a box on server) sweeps away.json.corrupt and away-*.tmp, leaving other files untouched.
        for (int withBox = 0; withBox < 2; withBox++) {
            File dir = Files.createTempDirectory("herald-away-lgq4-off-" + withBox + "-").toFile();
            try {
                Fake f = new Fake();
                f.now = now * 1000L;
                f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
                AwayInbox inbox = new AwayInbox(f.cards, f.auth, AwayInbox.fileStore(dir, null), () -> now, () -> false,
                        () -> "TV", () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
                inbox.start();
                inbox.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
                inbox.setEnabled(true);
                if (withBox == 1) {
                    inbox.setBox(inbox.boxSnapshot().boxId + "." + AwaySeal.toBase64Url(new byte[16]), now + 86400L);
                }
                inbox.drain();

                Files.writeString(new File(dir, "away.json.corrupt").toPath(), "{\"box_key\":\"secret\",\"text\":\"Dinner\"}");
                Files.writeString(new File(dir, "away-12345.tmp").toPath(), "{\"box_key\":\"cut off\"}");
                Files.writeString(new File(dir, "settings.json").toPath(), "{\"keep\":true}");
                Files.writeString(new File(dir, "away.txt").toPath(), "unrelated");

                inbox.setEnabled(false);
                inbox.drain();
                if (withBox == 1) {
                    inbox.onOffDone();
                    inbox.drain();
                }
                check(!new File(dir, "away.json.corrupt").exists(), "LG-Q4g(" + withBox + "): away.json.corrupt deleted on Off");
                check(!new File(dir, "away-12345.tmp").exists(), "LG-Q4g(" + withBox + "): away-*.tmp deleted on Off");
                check(new File(dir, "away.json").exists(), "LG-Q4g(" + withBox + "): away.json kept (holds pass)");
                eq("{\"keep\":true}", Files.readString(new File(dir, "settings.json").toPath()), "LG-Q4g(" + withBox + "): settings.json untouched");
                eq("unrelated", Files.readString(new File(dir, "away.txt").toPath()), "LG-Q4g(" + withBox + "): away.txt untouched");
                inbox.close();
            } finally {
                deleteTree(dir);
            }
        }

        // g2: Start in state "off" (e.g. power cut right after Off) sweeps away.json.corrupt and away-*.tmp, leaving other files untouched.
        File dir = Files.createTempDirectory("herald-away-lgq4-startoff-").toFile();
        try {
            Fake f = new Fake();
            f.now = now * 1000L;
            f.settings.put(at("away", Json.fields("server", "http://127.0.0.1:1")));
            AwayInbox seed = new AwayInbox(f.cards, f.auth, AwayInbox.fileStore(dir, null), () -> now, () -> false,
                    () -> "TV", () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            seed.start();
            seed.acceptPass(makeTestPass("prod", sub, "monthly", now + 86400L, now - 60, now + 86400L), makeTestTicket());
            seed.setEnabled(false);
            seed.drain();
            seed.close();

            Files.writeString(new File(dir, "away.json.corrupt").toPath(), "old keys");
            Files.writeString(new File(dir, "away-999.tmp").toPath(), "half write");
            Files.writeString(new File(dir, "settings.json").toPath(), "{\"ok\":1}");
            Files.writeString(new File(dir, "away.txt").toPath(), "not ours");

            AwayInbox restarted = new AwayInbox(f.cards, f.auth, AwayInbox.fileStore(dir, null), () -> now, () -> false,
                    () -> "TV", () -> AwayLink.serverFrom(f.settings.away()), AwayKeys::forServer, false);
            restarted.start();
            eq("off", restarted.state(), "LG-Q4g-start: restarted in off state");
            check(!new File(dir, "away.json.corrupt").exists(), "LG-Q4g-start: away.json.corrupt swept on start in off");
            check(!new File(dir, "away-999.tmp").exists(), "LG-Q4g-start: away-*.tmp swept on start in off");
            check(new File(dir, "away.json").exists(), "LG-Q4g-start: away.json preserved");
            eq("{\"ok\":1}", Files.readString(new File(dir, "settings.json").toPath()), "LG-Q4g-start: settings.json untouched");
            eq("not ours", Files.readString(new File(dir, "away.txt").toPath()), "LG-Q4g-start: away.txt untouched");
            restarted.close();
        } finally {
            deleteTree(dir);
        }
    }

    private static void awayThirdCheckFixes() throws Exception {
        awayThirdCheckE1();
        awayThirdCheckE2();
        awayThirdCheckE3();
        awayThirdCheckE4();
        awayThirdCheckE5();
        awayThirdCheckE6();
        store_never_outgrows_its_reader();
        awayThirdCheckSection6();
        awayFourthCheckF1();
        awayFourthCheckF2();
        awayFourthCheckF3();
        awayFourthCheckSection6();
        awayAuditK7_newPassEnds401HourWait();
        awayAuditK2_burst40LineBreaksMidway();
        awayAuditK3_failureAfterFileReplaced();
        awayAuditK5K6_tickPlanEndCancelAroundShow();
        awayAuditM1_offDuringWaitingJoin();
        awayAuditM9_relinkDropsShownCard();
        awayAuditClockJump400DaysKeepsWaitingCards();
        awaySlowClockThenRightClockEndsOnTime();
        awayAuditK1_endlessEmptyContinuations();
        awaySamsungNo5_wrongClockAtStartNoOfferUntilSane();
        awaySamsungNo6_buttonPressJustBeforeCloseIsSaved();
        awaySamsungNo7_deeplyNestedCardBodyRefused();
        awaySamsungNo8_loneSurrogateTextAndTvName();
        awaySamsungNo14_passDuringOffSurvivesRestart();
        awayLgQ1_unreadableStoreStaysUnavailableAndRecovers();
        awayLgQ1b_corruptStoreStillPutAside();
        awayLgQ2c_glowHeldAwayCardYieldsWithin10sAndShowsLater();
        awayUnseenCardNeverTakesTheRemote();
        awayUnseenCardLeavesTheHudOpen();
        awayUnseenCardTakesNoCardOffTheScreen();
        awayUnseenCardHoldsNoCardBack();
        awayLgQ2d_safeAreaReplaceCategoryNeverCutsHomeCardShort();
        awayLgQ2e_twentyAwayCardsInQueueingCategoryHomeShowsWithin10s();
        awayLgQ2f_reveal10sUsesMonotonicClockNotWallClock();
        awayLgQ4g_offAndStartOffSweepCorruptAndTmpFiles();
        pass("away third, fourth, LG-audit, Samsung-audit, and LG-Q1/Q2/Q4 checks verified");
    }
}
