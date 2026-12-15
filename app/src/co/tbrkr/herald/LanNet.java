package co.tbrkr.herald;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Connections to cameras on the TV's own network and nowhere else. A name is resolved once, the address is checked,
 * and the socket opens to that checked address, so a second lookup cannot lead somewhere else. Redirects are never
 * followed. No message from here carries a URL or a credential. Pure Java: no Android classes.
 */
class LanNet {
    private static final int MAX_HEAD = 16 * 1024;
    private static final int MAX_DATAGRAM = 64 * 1024;

    /** A checked destination. host is what the caller named, and address is where the socket goes. */
    static final class Target {
        final boolean tls;
        final String host;
        final InetAddress address;
        final int port;

        Target(boolean tls, String host, InetAddress address, int port) {
            this.tls = tls;
            this.host = host;
            this.address = address;
            this.port = port;
        }

        Target withPort(int other) { return new Target(false, host, address, other); }
        String authority() { return host + (port == (tls ? 443 : 80) ? "" : ":" + port); }
        String origin() { return (tls ? "https://" : "http://") + authority(); }
    }

    /** The other end answered with something other than the protocol it should speak. */
    static final class BadReply extends IOException {
        BadReply() { super("bad reply"); }
    }

    static final class Reply {
        final int status;
        final Map<String, List<String>> headers;
        final byte[] body;

        Reply(int status, Map<String, List<String>> headers, byte[] body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        List<String> headers(String name) { return headers.getOrDefault(name.toLowerCase(Locale.ROOT), Collections.emptyList()); }
        String header(String name) { return headers(name).isEmpty() ? "" : headers(name).get(0); }
        String text() { return new String(body, StandardCharsets.UTF_8); }
        boolean ok() { return status >= 200 && status < 300; }
    }

    // ---- What a test replaces ----

    InetAddress[] resolve(String host) throws IOException { return InetAddress.getAllByName(host); }

    Socket connect(InetAddress address, int port, int timeoutMs) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(address, port), timeoutMs);
            return socket;
        } catch (IOException | RuntimeException failure) {
            socket.close();
            throw failure;
        }
    }

    /** One multicast question: which group and port, and the bytes to ask with. */
    static final class Question {
        final String group;
        final int port;
        final byte[] data;

        Question(String group, int port, byte[] data) {
            this.group = group;
            this.port = port;
            this.data = data;
        }
    }

    /** Asks on every local network this TV is on and hands over each private sender's reply until the deadline. */
    void ask(List<Question> questions, long deadline, BiConsumer<InetAddress, byte[]> reply) throws IOException {
        try (MulticastSocket socket = new MulticastSocket(0)) {
            socket.setTimeToLive(1);
            if (!send(socket, questions)) throw new IOException("no local network");
            long again = System.nanoTime() + 500_000_000L; // One repeat: a lost datagram looks like no camera.
            byte[] buffer = new byte[MAX_DATAGRAM];
            while (true) {
                long wait = (Math.min(deadline, again) - System.nanoTime()) / 1_000_000;
                if (wait <= 0) {
                    if (deadline - System.nanoTime() <= 0) break;
                    send(socket, questions);
                    again = Long.MAX_VALUE;
                    continue;
                }
                socket.setSoTimeout((int) wait);
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try { socket.receive(packet); }
                catch (SocketTimeoutException quiet) { continue; }
                if (isPrivate(packet.getAddress())) reply.accept(packet.getAddress(), Arrays.copyOf(buffer, packet.getLength()));
            }
        }
    }

    private static boolean send(MulticastSocket socket, List<Question> questions) throws IOException {
        boolean sent = false;
        for (NetworkInterface link : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            try {
                if (!link.isUp() || link.isLoopback() || !link.supportsMulticast()) continue;
                boolean local = false;
                for (InterfaceAddress address : link.getInterfaceAddresses()) local |= isPrivate(address.getAddress());
                if (!local) continue;
                socket.setNetworkInterface(link);
                for (Question q : questions) {
                    socket.send(new DatagramPacket(q.data, q.data.length, InetAddress.getByName(q.group), q.port));
                    sent = true;
                }
            } catch (IOException down) { /* Another interface may still work. */ }
        }
        return sent;
    }

    // ---- The guard ----

    /** 10/8, 172.16/12 and 192.168/16. Loopback, link-local, multicast, public and every IPv6 address are out. */
    static boolean isPrivate(InetAddress address) {
        if (!(address instanceof Inet4Address)) return false;
        byte[] ip = address.getAddress();
        int a = ip[0] & 255, b = ip[1] & 255;
        return a == 10 || a == 172 && b >= 16 && b <= 31 || a == 192 && b == 168;
    }

    static Api.Failure notLan() { return new Api.Failure(400, "private LAN host required"); }

    /** Every IPv4 address behind the name has to be private. One public answer refuses them all. */
    InetAddress lan(String host, long deadline) throws IOException {
        if (host == null || !host.matches("[A-Za-z0-9]([A-Za-z0-9._-]{0,252})")) throw notLan();
        InetAddress[] found;
        FutureTask<InetAddress[]> lookup = new FutureTask<>(() -> resolve(host));
        Thread thread = new Thread(lookup, "herald-lan-lookup"); // A lookup has no timeout of its own.
        thread.setDaemon(true);
        thread.start();
        try { found = lookup.get(left(deadline), TimeUnit.MILLISECONDS); }
        catch (ExecutionException unknown) { throw notLan(); }
        catch (TimeoutException slow) { throw new SocketTimeoutException("lookup"); }
        catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException("stopped");
        }
        InetAddress first = null;
        for (InetAddress address : found) {
            if (!(address instanceof Inet4Address)) continue;
            if (!isPrivate(address)) throw notLan();
            if (first == null) first = address;
        }
        if (first == null) throw notLan();
        return first;
    }

    /** url: already parsed, with a host. fallback: the port when the URL has none. */
    Target target(URI url, boolean tls, int fallback, long deadline) throws IOException {
        return new Target(tls, url.getHost(), lan(url.getHost(), deadline), url.getPort() < 0 ? fallback : url.getPort());
    }

    // ---- Bounded requests ----

    static long in(long ms) { return System.nanoTime() + ms * 1_000_000; }
    static long sooner(long a, long b) { return a - b < 0 ? a : b; }

    static int left(long deadline) throws SocketTimeoutException {
        long ms = (deadline - System.nanoTime()) / 1_000_000;
        if (ms <= 0) throw new SocketTimeoutException("deadline");
        return (int) Math.min(ms, 60_000);
    }

    /** The time limit covers the whole exchange, so a trickle of bytes cannot hold a request open. */
    private static final class Timed {
        private final Socket socket;
        private final InputStream in;
        private final long deadline;

        Timed(Socket socket, long deadline) throws IOException {
            this.socket = socket;
            this.deadline = deadline;
            in = socket.getInputStream();
        }

        int read() throws IOException {
            socket.setSoTimeout(left(deadline));
            return in.read();
        }

        int read(byte[] into, int length) throws IOException {
            socket.setSoTimeout(left(deadline));
            return in.read(into, 0, Math.min(into.length, length));
        }

        void send(byte[] data) throws IOException {
            socket.setSoTimeout(left(deadline));
            socket.getOutputStream().write(data);
            socket.getOutputStream().flush();
        }

        String line(int[] budget) throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            while (true) {
                int c = read();
                if (c < 0) throw new BadReply();
                if (--budget[0] < 0) throw new BadReply();
                if (c == '\n') break;
                if (c != '\r') line.write(c);
            }
            return line.toString("ISO-8859-1");
        }
    }

    private Socket open(Target target, long deadline) throws IOException {
        Socket raw = connect(target.address, target.port, left(deadline));
        if (!target.tls) return raw;
        try {
            SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                    .createSocket(raw, target.host, target.port, true);
            SSLParameters check = tls.getSSLParameters();
            check.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(check);
            tls.setSoTimeout(left(deadline));
            tls.startHandshake();
            return tls;
        } catch (IOException | RuntimeException failure) {
            raw.close();
            throw failure;
        }
    }

    private static Map<String, String> strings(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) map.put(pairs[i], pairs[i + 1]);
        return map;
    }

    private static byte[] head(String first, Map<String, String> headers) {
        StringBuilder head = new StringBuilder(first).append("\r\n");
        for (Map.Entry<String, String> header : headers.entrySet())
            head.append(header.getKey()).append(": ").append(header.getValue()).append("\r\n");
        return head.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static Reply head(Timed wire, String protocol) throws IOException {
        int[] budget = {MAX_HEAD};
        String[] status = wire.line(budget).split(" ", 3);
        if (status.length < 2 || !status[0].startsWith(protocol) || !status[1].matches("[1-5][0-9]{2}"))
            throw new BadReply();
        Map<String, List<String>> headers = new HashMap<>();
        for (String line; !(line = wire.line(budget)).isEmpty();) {
            int colon = line.indexOf(':');
            if (colon > 0) headers.computeIfAbsent(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                    .add(line.substring(colon + 1).trim());
        }
        return new Reply(Integer.parseInt(status[1]), headers, new byte[0]);
    }

    /** limit: the largest body to accept, or 0 to stop after the headers. path: from the first slash. */
    Reply http(Target target, String method, String path, Map<String, String> headers, byte[] body, int limit, long deadline)
            throws IOException {
        Map<String, String> all = strings("Host", target.authority(), "User-Agent", "Herald", "Accept", "*/*", "Connection", "close");
        all.putAll(headers);
        if (body != null) all.put("Content-Length", String.valueOf(body.length));
        try (Socket socket = open(target, deadline)) {
            Timed wire = new Timed(socket, deadline);
            wire.send(head(method + " " + path + " HTTP/1.1", all));
            if (body != null) wire.send(body);
            Reply reply;
            do reply = head(wire, "HTTP/"); while (reply.status < 200);
            if (limit == 0 || method.equals("HEAD") || reply.status == 204 || reply.status == 304) return reply;
            return new Reply(reply.status, reply.headers, body(wire, reply, limit));
        }
    }

    private static byte[] body(Timed wire, Reply reply, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (reply.header("Transfer-Encoding").toLowerCase(Locale.ROOT).contains("chunked")) {
            while (true) {
                String size = wire.line(new int[] {256}).split(";", 2)[0].trim();
                if (!size.matches("[0-9a-fA-F]{1,7}")) throw new BadReply();
                int length = Integer.parseInt(size, 16);
                if (length == 0) return out.toByteArray();
                copy(wire, out, length, limit, true);
                wire.line(new int[] {256});
            }
        }
        String length = reply.header("Content-Length");
        if (length.matches("[0-9]{1,9}")) copy(wire, out, Integer.parseInt(length), limit, true);
        else copy(wire, out, Integer.MAX_VALUE, limit, false);
        return out.toByteArray();
    }

    private static void copy(Timed wire, ByteArrayOutputStream out, int length, int limit, boolean exact) throws IOException {
        byte[] buffer = new byte[8192];
        while (length > 0) {
            int n = wire.read(buffer, length);
            if (n < 0) {
                if (exact) throw new BadReply();
                return;
            }
            if (out.size() + n > limit) throw new BadReply();
            out.write(buffer, 0, n);
            length -= n;
        }
    }

    /** One RTSP OPTIONS. uri must not carry credentials. authorization may be null. */
    Reply rtspOptions(Target target, String uri, String authorization, long deadline) throws IOException {
        Map<String, String> headers = strings("CSeq", "1");
        if (authorization != null) headers.put("Authorization", authorization);
        try (Socket socket = open(target, deadline)) {
            Timed wire = new Timed(socket, deadline);
            wire.send(head("OPTIONS " + uri + " RTSP/1.0", headers));
            return head(wire, "RTSP/");
        }
    }
}
