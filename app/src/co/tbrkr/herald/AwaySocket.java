package co.tbrkr.herald;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * One WebSocket line (RFC 6455) to the Herald Anywhere relay: text both ways, no extensions.
 * Pure Java with no Android dependencies so JVM tests cover every frame and handshake rule.
 * One thread reads; any network-capable thread may send and close.
 */
final class AwaySocket implements Closeable {
    static final int MOST = 64 * 1024;
    static final long DEFAULT_WRITE_TIMEOUT_MS = 30_000L;
    private static final int HEAD = 16 * 1024, CONNECT_MS = 10_000, ANSWER_MS = 15_000;
    private static final int MORE = 0, TEXT = 1, CLOSE = 8, PING = 9, PONG = 10;
    private static final List<Cidr> LOOPBACK = List.of(Cidr.parse("127.0.0.0/8"), Cidr.parse("::1/128"));

    /** The server answered, but not with a WebSocket upgrade. */
    static final class Refused extends IOException {
        final int status;
        final int retryAfter;

        Refused(int status, int retryAfter) {
            super("http " + status);
            this.status = status;
            this.retryAfter = retryAfter;
        }
    }

    private final SecureRandom random = new SecureRandom();
    private final ReentrantLock writeLock = new ReentrantLock();
    private final DataInputStream in;
    private final OutputStream out;
    private final Closeable socket;
    private final int pingSeconds;
    private final long writeTimeoutMs;
    private final long frameTimeoutMs;
    private boolean asked;
    private volatile boolean closed;
    private volatile int closeCode;
    private volatile long writeStartedNanos;
    private volatile long replyDeadlineNanos;

    /** A line that is open already. [socket] is what closes it. */
    AwaySocket(InputStream in, OutputStream out, Closeable socket) {
        this(in, out, socket, 0, DEFAULT_WRITE_TIMEOUT_MS, ANSWER_MS);
    }

    private AwaySocket(InputStream in, OutputStream out, Closeable socket, int pingSeconds, long writeTimeoutMs, long frameTimeoutMs) {
        this.in = new DataInputStream(new BufferedInputStream(in));
        this.out = out;
        this.socket = socket;
        this.pingSeconds = Math.max(0, pingSeconds);
        this.writeTimeoutMs = Math.max(100L, writeTimeoutMs);
        this.frameTimeoutMs = Math.max(100L, frameTimeoutMs);
    }

    /**
     * Opens a TLS WebSocket line. The certificate must be trusted by [factory] for this host.
     * After [pingSeconds] without a word from the server read() pings it, and after as long again
     * without an answer it gives the line up.
     */
    static AwaySocket open(String url, String authorization, int pingSeconds, SSLSocketFactory factory) throws IOException {
        return open(url, authorization, pingSeconds, DEFAULT_WRITE_TIMEOUT_MS, factory);
    }

    static AwaySocket open(String url, String authorization, int pingSeconds, long writeTimeoutMs, SSLSocketFactory factory) throws IOException {
        return open(url, authorization, pingSeconds, writeTimeoutMs, ANSWER_MS, factory);
    }

    static AwaySocket open(String url, String authorization, int pingSeconds, long writeTimeoutMs, long frameTimeoutMs, SSLSocketFactory factory) throws IOException {
        URI at = URI.create(url);
        if (!"wss".equalsIgnoreCase(at.getScheme()) || at.getHost() == null) {
            throw new IllegalArgumentException("not a wss address");
        }
        checkAuthorization(authorization);
        if (pingSeconds <= 0) throw new IllegalArgumentException("ping");
        String host = stripBrackets(at.getHost());
        int port = at.getPort() < 0 ? 443 : at.getPort();
        Socket raw = connect(host, port);
        try {
            SSLSocket tls = (SSLSocket) factory.createSocket(raw, host, port, true);
            SSLParameters rules = tls.getSSLParameters();
            rules.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(rules);
            tls.setSoTimeout(ANSWER_MS);
            tls.startHandshake();
            AwaySocket line = new AwaySocket(tls.getInputStream(), tls.getOutputStream(), tls, pingSeconds, writeTimeoutMs, frameTimeoutMs);
            String path = at.getRawPath() == null || at.getRawPath().isEmpty() ? "/" : at.getRawPath();
            line.shakeHands(at.getHost() + (port == 443 ? "" : ":" + port),
                    path + (at.getRawQuery() == null ? "" : "?" + at.getRawQuery()), authorization);
            tls.setSoTimeout(pollTimeoutMs(pingSeconds, writeTimeoutMs));
            return line;
        } catch (IOException | RuntimeException failure) {
            try { raw.close(); } catch (IOException | RuntimeException ignored) { }
            throw failure;
        }
    }

    /**
     * Opens a plaintext WebSocket line strictly to a private or loopback IP literal (local relay
     * testing). Public hosts and DNS names are always rejected.
     */
    static AwaySocket openPlain(String url, String authorization, int pingSeconds) throws IOException {
        return openPlain(url, authorization, pingSeconds, DEFAULT_WRITE_TIMEOUT_MS);
    }

    static AwaySocket openPlain(String url, String authorization, int pingSeconds, long writeTimeoutMs) throws IOException {
        return openPlain(url, authorization, pingSeconds, writeTimeoutMs, ANSWER_MS);
    }

    static AwaySocket openPlain(String url, String authorization, int pingSeconds, long writeTimeoutMs, long frameTimeoutMs) throws IOException {
        URI at = URI.create(url);
        if (!"ws".equalsIgnoreCase(at.getScheme()) || at.getHost() == null || !isLocalLiteral(at.getHost())) {
            throw new IllegalArgumentException("not a local ws address");
        }
        checkAuthorization(authorization);
        if (pingSeconds <= 0) throw new IllegalArgumentException("ping");
        String host = stripBrackets(at.getHost());
        int port = at.getPort() < 0 ? 80 : at.getPort();
        Socket raw = connect(host, port);
        try {
            raw.setSoTimeout(ANSWER_MS);
            AwaySocket line = new AwaySocket(raw.getInputStream(), raw.getOutputStream(), raw, pingSeconds, writeTimeoutMs, frameTimeoutMs);
            String path = at.getRawPath() == null || at.getRawPath().isEmpty() ? "/" : at.getRawPath();
            line.shakeHands(at.getHost() + (port == 80 ? "" : ":" + port),
                    path + (at.getRawQuery() == null ? "" : "?" + at.getRawQuery()), authorization);
            raw.setSoTimeout(pollTimeoutMs(pingSeconds, writeTimeoutMs));
            return line;
        } catch (IOException | RuntimeException failure) {
            try { raw.close(); } catch (IOException | RuntimeException ignored) { }
            throw failure;
        }
    }

    private static int pollTimeoutMs(int pingSeconds, long writeTimeoutMs) {
        long pingMs = Math.max(100L, pingSeconds * 1000L);
        long halfWrite = Math.max(100L, Math.min(5_000L, writeTimeoutMs / 2));
        return (int) Math.min(pingMs, halfWrite);
    }

    static boolean isLocalLiteral(String rawHost) {
        if (rawHost == null || rawHost.isEmpty()) return false;
        String literal = stripBrackets(rawHost.toLowerCase(Locale.ROOT));
        for (Cidr range : LOOPBACK) {
            if (range.matches(literal)) return true;
        }
        String bracketed = literal.contains(":") ? "[" + literal + "]" : literal;
        return Ntfy.serverAllowed("http://" + bracketed);
    }

    private static String stripBrackets(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    private static void checkAuthorization(String authorization) {
        if (authorization == null || !authorization.matches("[!-~]([ -~]{0,4094}[!-~])?")) {
            throw new IllegalArgumentException("not an authorization");
        }
    }

    /** A host may have an address that does not work from here, often the IPv6 one. */
    private static Socket connect(String host, int port) throws IOException {
        IOException last = null;
        for (InetAddress address : InetAddress.getAllByName(host)) {
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(address, port), CONNECT_MS);
                return socket;
            } catch (IOException failure) {
                last = failure;
                try { socket.close(); } catch (IOException ignored) { }
            }
        }
        throw last;
    }

    void shakeHands(String host, String path, String authorization) throws IOException {
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);
        write(("GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + key + "\r\nAuthorization: " + authorization
                + "\r\nUser-Agent: Herald\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        int[] left = {HEAD};
        String[] status = line(left).split(" ", 3);
        if (status.length < 2 || !status[0].startsWith("HTTP/1.") || !status[1].matches("[1-5][0-9]{2}")) {
            throw new IOException("not http");
        }
        Map<String, String> head = new HashMap<>();
        for (String row; !(row = line(left)).isEmpty(); ) {
            int colon = row.indexOf(':');
            if (colon > 0) {
                head.merge(row.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        row.substring(colon + 1).trim(), (a, b) -> a + "," + b);
            }
        }
        if (!status[1].equals("101")) {
            throw new Refused(Integer.parseInt(status[1]), parseRetryAfter(head.get("retry-after")));
        }
        if (!"websocket".equalsIgnoreCase(head.get("upgrade"))
                || !accepts(key).equals(head.get("sec-websocket-accept"))
                || !head.getOrDefault("connection", "").toLowerCase(Locale.ROOT).matches("(.*,)?\\s*upgrade\\s*(,.*)?")
                || head.containsKey("sec-websocket-extensions")
                || head.containsKey("sec-websocket-protocol")) {
            throw new IOException("not a websocket");
        }
    }

    static int parseRetryAfter(String raw) {
        if (raw == null) return -1;
        String trimmed = raw.trim();
        if (!trimmed.matches("[0-9]+")) return -1;
        if (trimmed.length() > 9) return 86400;
        return Math.min(86400, Integer.parseInt(trimmed));
    }

    static String accepts(String key) {
        try {
            byte[] text = (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII);
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(text));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private String line(int[] left) throws IOException {
        StringBuilder text = new StringBuilder();
        for (int b; (b = in.readUnsignedByte()) != '\n'; ) {
            if (--left[0] < 0) throw new IOException("answer too long");
            text.append((char) b);
        }
        int end = text.length();
        return end > 0 && text.charAt(end - 1) == '\r' ? text.substring(0, end - 1) : text.toString();
    }

    /** The next text, or null once the server has closed the line. Throws when the line is broken or silent. */
    String read() throws IOException {
        ByteArrayOutputStream text = null;
        while (true) {
            int first = next(), second = rest(1)[0] & 255;
            int kind = first & 0x0f;
            boolean last = (first & 0x80) != 0, control = kind >= CLOSE;
            if ((first & 0x70) != 0 || (second & 0x80) != 0) throw broken(1002, "frame");
            long size = second & 0x7f;
            if (size == 126) {
                size = ByteBuffer.wrap(rest(2)).getShort() & 0xffff;
                if (size < 126) throw broken(1002, "length");
            } else if (size == 127) {
                size = ByteBuffer.wrap(rest(8)).getLong();
                if (size >= 0 && size < 65536) throw broken(1002, "length");
            }
            if (control && (!last || size > 125)) throw broken(1002, "control frame");
            if (size < 0 || size + (text == null ? 0 : text.size()) > MOST) throw broken(1009, "too long");
            byte[] body = rest((int) size);
            switch (kind) {
                case PING: frame(PONG, body); continue;
                case PONG: continue;
                case CLOSE:
                    replyDeadlineNanos = 0L;
                    if (body.length == 1) throw broken(1002, "close frame");
                    closeCode = body.length == 0 ? 1005 : (body[0] & 255) << 8 | body[1] & 255;
                    try {
                        frame(CLOSE, body.length == 0 ? body : new byte[]{body[0], body[1]});
                    } catch (IOException gone) { /* It has left already. */ }
                    socket.close();
                    return null;
                case TEXT:
                    if (text != null) throw broken(1002, "text in a text");
                    text = new ByteArrayOutputStream();
                    break;
                case MORE:
                    if (text == null) throw broken(1002, "nothing to go on with");
                    break;
                default:
                    throw broken(kind == 2 ? 1003 : 1002, "kind " + kind);
            }
            text.write(body);
            if (!last) continue;
            replyDeadlineNanos = 0L;
            try {
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(text.toByteArray())).toString();
            } catch (CharacterCodingException bad) {
                throw broken(1007, "not utf-8");
            }
        }
    }

    /** What the server closed the line with. 0 before that, 1005 when it gave none. */
    int closeCode() { return closeCode; }

    void send(String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        if (body.length > MOST) throw new IllegalArgumentException("too long");
        frame(TEXT, body);
    }

    /** Test-only accessor for verifying TLS/plain frameTimeoutMs configuration without a 15 s sleep. */
    long frameTimeoutMsForTest() { return frameTimeoutMs; }

    /** Elapsed milliseconds of an in-progress write, or 0 if no write is currently executing. */
    long writeAgeMs() {
        long s = writeStartedNanos;
        return s == 0L ? 0L : Math.max(0L, (System.nanoTime() - s) / 1_000_000L);
    }

    /** D5: sets a bounded deadline for the peer to reply (e.g. after sending `off`), cleared on next frame. */
    void expectReplyWithin(long ms) {
        if (ms <= 0) return;
        long deadline = System.nanoTime() + Math.max(100L, ms) * 1_000_000L;
        if (replyDeadlineNanos == 0L || deadline < replyDeadlineNanos) {
            replyDeadlineNanos = deadline;
        }
    }

    /**
     * Closes the underlying TCP socket immediately without sending a CLOSE frame or waiting for an
     * active writer. Safe from onDestroy, the main thread (catches NetworkOnMainThreadException from
     * SSLSocket.close on older Android), or when the peer has stopped reading.
     */
    void closeImmediate() {
        closed = true;
        try { socket.close(); } catch (IOException | RuntimeException ignored) { }
    }

    @Override public void close() {
        closed = true;
        if (writeLock.tryLock()) {
            try {
                writeStartedNanos = System.nanoTime();
                writeLocked(buildFrame(CLOSE, new byte[]{1000 >> 8, (byte) 1000}));
            } catch (IOException | RuntimeException gone) { /* Nobody left or main thread. */ }
            finally {
                writeStartedNanos = 0L;
                writeLock.unlock();
            }
        }
        try { socket.close(); } catch (IOException | RuntimeException ignored) { }
    }

    /** F2: enforces writeTimeoutMs even when the peer keeps sending frames or trickling bytes. */
    private void checkWriteStall() throws SocketTimeoutException {
        long wStart = writeStartedNanos;
        if (wStart != 0L && (System.nanoTime() - wStart) >= writeTimeoutMs * 1_000_000L) {
            closeImmediate();
            throw new SocketTimeoutException("write stalled");
        }
    }

    /**
     * E3: reads the remainder of a frame after its first byte. The short poll timeout wakes the
     * reader to enforce close, write-stall, and reply ("off") deadlines immediately, while a
     * mid-frame network pause may last up to frameTimeoutMs (15 s) without a byte.
     */
    private byte[] rest(int size) throws IOException {
        byte[] body = new byte[size];
        long sinceNanos = System.nanoTime();
        for (int at = 0; at < size; ) {
            if (closed) throw new EOFException("closed");
            checkWriteStall();
            try {
                int got = in.read(body, at, size - at);
                if (got < 0) throw new EOFException("line ended");
                at += got;
                sinceNanos = System.nanoTime();
            } catch (SocketTimeoutException pause) {
                if (closed) throw new EOFException("closed");
                checkWriteStall();
                long nowNanos = System.nanoTime();
                long rDeadline = replyDeadlineNanos;
                if (rDeadline != 0L && nowNanos >= rDeadline) {
                    closeImmediate();
                    throw new SocketTimeoutException("reply timeout");
                }
                if (nowNanos - sinceNanos >= frameTimeoutMs * 1_000_000L) {
                    closeImmediate();
                    throw pause;
                }
            }
        }
        return body;
    }

    /** The first byte of a frame. Only here may the line be silent, so a time-out never falls into a frame. */
    private int next() throws IOException {
        long lastActivityNanos = System.nanoTime();
        while (true) {
            if (closed) throw new EOFException("closed");
            checkWriteStall();
            try {
                int b = in.read();
                if (b < 0) throw new EOFException("line ended");
                asked = false;
                return b;
            } catch (SocketTimeoutException silent) {
                if (closed) throw new EOFException("closed");
                checkWriteStall();
                long nowNanos = System.nanoTime();
                // D5: hard-close when an expected reply (e.g. off_done) did not arrive in time.
                long rDeadline = replyDeadlineNanos;
                if (rDeadline != 0L && nowNanos >= rDeadline) {
                    closeImmediate();
                    throw new SocketTimeoutException("reply timeout");
                }
                long pingNanos = pingSeconds * 1_000_000_000L;
                if (pingSeconds > 0 && (nowNanos - lastActivityNanos) < pingNanos) {
                    continue;
                }
                if (asked) throw new SocketTimeoutException("no answer to a ping");
                if (!writeLock.tryLock()) {
                    // D5: never hang the reader on a stalled writer while attempting to ping.
                    closeImmediate();
                    throw new SocketTimeoutException("write stalled");
                }
                asked = true;
                try {
                    writeStartedNanos = System.nanoTime();
                    writeLocked(buildFrame(PING, new byte[0]));
                    lastActivityNanos = System.nanoTime();
                } finally {
                    writeStartedNanos = 0L;
                    writeLock.unlock();
                }
            }
        }
    }

    private IOException broken(int code, String what) {
        try { frame(CLOSE, new byte[]{(byte) (code >> 8), (byte) code}); } catch (IOException | RuntimeException gone) { /* Broken. */ }
        try { socket.close(); } catch (IOException | RuntimeException ignored) { }
        return new IOException(what);
    }

    private void frame(int kind, byte[] body) throws IOException {
        write(buildFrame(kind, body));
    }

    private byte[] buildFrame(int kind, byte[] body) {
        ByteArrayOutputStream frame = new ByteArrayOutputStream(body.length + 14);
        frame.write(0x80 | kind);
        if (body.length < 126) frame.write(0x80 | body.length);
        else {
            boolean wide = body.length > 65535;
            frame.write(0x80 | (wide ? 127 : 126));
            for (int shift = wide ? 56 : 8; shift >= 0; shift -= 8) {
                frame.write((int) ((long) body.length >>> shift));
            }
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        frame.write(mask, 0, 4);
        for (int i = 0; i < body.length; i++) frame.write(body[i] ^ mask[i & 3]);
        return frame.toByteArray();
    }

    private void write(byte[] bytes) throws IOException {
        boolean mine = false;
        try {
            mine = writeLock.tryLock(writeTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        }
        if (!mine) {
            closeImmediate();
            throw new SocketTimeoutException("write stalled");
        }
        writeStartedNanos = System.nanoTime();
        try {
            writeLocked(bytes);
        } finally {
            writeStartedNanos = 0L;
            writeLock.unlock();
        }
    }

    private void writeLocked(byte[] bytes) throws IOException {
        out.write(bytes);
        out.flush();
    }
}
