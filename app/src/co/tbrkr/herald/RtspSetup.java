package co.tbrkr.herald;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import javax.net.SocketFactory;

/**
 * Repairs the RTSP stream description Media3 reads (PLAN-20261209-camera-icons-and-rtsp-setup T04).
 * Media3 1.11.1 refuses H.264/H.265 tracks whose SDP leaves out the parameter sets (sprop) and fails
 * the whole session on a malformed AAC track. This factory's sockets pass output through and read
 * input as RTSP messages until the first SDP response; that SDP is fixed in place, then the socket
 * is a plain pipe. Missing parameter sets come from a short second session (DESCRIBE, SETUP, PLAY)
 * that reads them from the video itself. A complete SDP passes byte-identical with no second session.
 */
final class RtspSetup extends SocketFactory {
    static final int PROBE_MS = 6000;
    /** Cards pause their own timers while a probe runs (PLAN-20261209-rtsp-slow-keyframes), so they can wait longer. */
    static final int CARD_PROBE_MS = 10_000;
    static final int PROBE_BYTES = 8 << 20;
    static final int HEADER_BYTES = 16384;
    static final int SDP_BYTES = 65536;
    static final int LINE_BYTES = 4096;
    static final int LINGER_MS = 3000;
    static final int TEARDOWN_MS = 500;
    /** Found setups stay until the app restarts or forget() drops them after a playback failure. */
    static final int CACHE_SIZE = 32;

    private static final Map<String, Cached> CACHE = new LinkedHashMap<String, Cached>(16, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
            return size() > CACHE_SIZE;
        }
    };

    private final SocketFactory base;
    private final String sessionUrl;
    private final Consumer<String> note;
    private final int probeMs;
    private final Listener listener;

    /** How one SDP response was set up; outcome complete, cleaned, profile, cached, added or failed. */
    static final class Result {
        final String outcome;
        /** The probe's duration for added and for a failed probe, else -1. */
        final long probeMs;
        /** timeout, closed, login or other, for failed only. */
        final String failure;
        final boolean audioDropped;

        Result(String outcome, long probeMs, String failure, boolean audioDropped) {
            this.outcome = outcome;
            this.probeMs = probeMs;
            this.failure = failure;
            this.audioDropped = audioDropped;
        }
    }

    /** Called on the RTSP reader thread: probing() just before a probe (never on a cache hit), finished() once per
     *  repaired SDP response. */
    interface Listener {
        void probing();
        void finished(Result result);
    }

    /** sessionUrl: the URL Media3 opens (user info supplies the probe's login); note gets one line per repaired response. */
    RtspSetup(SocketFactory base, String sessionUrl, Consumer<String> note) {
        this(base, sessionUrl, note, PROBE_MS, null);
    }

    /** probeMs bounds one probe (DESCRIBE, SETUP, PLAY and the wait for the parameter sets); listener may be null. */
    RtspSetup(SocketFactory base, String sessionUrl, Consumer<String> note, int probeMs, Listener listener) {
        this.base = base;
        this.sessionUrl = sessionUrl;
        this.note = note;
        this.probeMs = probeMs;
        this.listener = listener;
    }

    @Override public Socket createSocket() throws IOException {
        return base.createSocket();
    }

    @Override public Socket createSocket(String host, int port) throws IOException {
        return new Wrapped(base.createSocket(host, port), host, port);
    }

    @Override public Socket createSocket(InetAddress host, int port) throws IOException {
        return new Wrapped(base.createSocket(host, port), host.getHostAddress(), port);
    }

    @Override public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException {
        return base.createSocket(host, port, local, localPort);
    }

    @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) throws IOException {
        return base.createSocket(host, port, local, localPort);
    }

    static void clearCache() {
        synchronized (CACHE) { CACHE.clear(); }
    }

    /** Drops every setup stored for this session URL, so the next view probes again. */
    static void forget(String sessionUrl) {
        if (sessionUrl == null) return;
        synchronized (CACHE) { CACHE.values().removeIf(c -> sessionUrl.equals(c.sessionUrl)); }
    }

    /** A probe failure as a fixed word for status and diagnostics. */
    static String failureOf(Throwable failure) {
        if (failure instanceof ProbeFailure) {
            String why = failure.getMessage();
            if ("timeout".equals(why) || "closed".equals(why)) return why;
            if ("401".equals(why)) return "login";
        }
        return "other";
    }

    private static final class Cached {
        final byte[][] sets;
        final String sessionUrl;
        Cached(byte[][] sets, String sessionUrl) { this.sets = sets; this.sessionUrl = sessionUrl; }
    }

    /** What fix() did, for Result. */
    private static final class Tally {
        boolean audioDropped, cleaned, profile, cached, added, failed;
        long probeMs = -1;
        String failure;

        Result result() {
            String outcome = failed ? "failed" : added ? "added" : cached ? "cached" : profile ? "profile"
                    : cleaned ? "cleaned" : "complete";
            return new Result(outcome, added || failed ? probeMs : -1, failed ? failure : null, audioDropped);
        }
    }

    /** A socket that repairs the first SDP response it reads; every other call goes to the real socket. */
    final class Wrapped extends Socket {
        final Socket socket;
        final String host;
        final int port;
        private final Repairing in;
        private final Sniffing out;
        volatile Probe probe;
        volatile String describeUri;
        /** Set first in close(), so a probe published just after close() read probe still sees it. */
        volatile boolean closed;

        Wrapped(Socket socket, String host, int port) throws IOException {
            this.socket = socket;
            this.host = host;
            this.port = port;
            this.in = new Repairing(this);
            this.out = new Sniffing(this);
        }

        @Override public InputStream getInputStream() { return in; }
        @Override public OutputStream getOutputStream() { return out; }

        @Override public synchronized void close() throws IOException {
            closed = true;
            Probe p = probe;
            if (p != null) p.abort();
            socket.close();
        }

        @Override public void connect(SocketAddress endpoint) throws IOException { socket.connect(endpoint); }
        @Override public void connect(SocketAddress endpoint, int timeout) throws IOException { socket.connect(endpoint, timeout); }
        @Override public void bind(SocketAddress bindpoint) throws IOException { socket.bind(bindpoint); }
        @Override public InetAddress getInetAddress() { return socket.getInetAddress(); }
        @Override public InetAddress getLocalAddress() { return socket.getLocalAddress(); }
        @Override public int getPort() { return socket.getPort(); }
        @Override public int getLocalPort() { return socket.getLocalPort(); }
        @Override public SocketAddress getRemoteSocketAddress() { return socket.getRemoteSocketAddress(); }
        @Override public SocketAddress getLocalSocketAddress() { return socket.getLocalSocketAddress(); }
        @Override public void setTcpNoDelay(boolean on) throws SocketException { socket.setTcpNoDelay(on); }
        @Override public boolean getTcpNoDelay() throws SocketException { return socket.getTcpNoDelay(); }
        @Override public void setSoLinger(boolean on, int linger) throws SocketException { socket.setSoLinger(on, linger); }
        @Override public int getSoLinger() throws SocketException { return socket.getSoLinger(); }
        @Override public void sendUrgentData(int data) throws IOException { socket.sendUrgentData(data); }
        @Override public void setOOBInline(boolean on) throws SocketException { socket.setOOBInline(on); }
        @Override public boolean getOOBInline() throws SocketException { return socket.getOOBInline(); }
        @Override public synchronized void setSoTimeout(int timeout) throws SocketException { socket.setSoTimeout(timeout); }
        @Override public synchronized int getSoTimeout() throws SocketException { return socket.getSoTimeout(); }
        @Override public synchronized void setSendBufferSize(int size) throws SocketException { socket.setSendBufferSize(size); }
        @Override public synchronized int getSendBufferSize() throws SocketException { return socket.getSendBufferSize(); }
        @Override public synchronized void setReceiveBufferSize(int size) throws SocketException { socket.setReceiveBufferSize(size); }
        @Override public synchronized int getReceiveBufferSize() throws SocketException { return socket.getReceiveBufferSize(); }
        @Override public void setKeepAlive(boolean on) throws SocketException { socket.setKeepAlive(on); }
        @Override public boolean getKeepAlive() throws SocketException { return socket.getKeepAlive(); }
        @Override public void setTrafficClass(int tc) throws SocketException { socket.setTrafficClass(tc); }
        @Override public int getTrafficClass() throws SocketException { return socket.getTrafficClass(); }
        @Override public void setReuseAddress(boolean on) throws SocketException { socket.setReuseAddress(on); }
        @Override public boolean getReuseAddress() throws SocketException { return socket.getReuseAddress(); }
        @Override public void shutdownInput() throws IOException { socket.shutdownInput(); }
        @Override public void shutdownOutput() throws IOException { socket.shutdownOutput(); }
        @Override public boolean isConnected() { return socket.isConnected(); }
        @Override public boolean isBound() { return socket.isBound(); }
        @Override public boolean isClosed() { return socket.isClosed(); }
        @Override public boolean isInputShutdown() { return socket.isInputShutdown(); }
        @Override public boolean isOutputShutdown() { return socket.isOutputShutdown(); }
        @Override public String toString() { return "RtspSetup[" + socket + "]"; }

        /** The probe's request URI: Media3's own DESCRIBE target (redirects, query), else the session URL. */
        String requestUri() {
            String uri = describeUri;
            return withoutUserInfo(uri != null ? uri : sessionUrl);
        }
    }

    /** Output passes through unchanged; it records Media3's DESCRIBE target and ends a lingering probe before SETUP. */
    private final class Sniffing extends FilterOutputStream {
        private final Wrapped owner;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private boolean lineOpen = true;

        Sniffing(Wrapped owner) throws IOException {
            super(owner.socket.getOutputStream());
            this.owner = owner;
        }

        @Override public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            if (line.size() == 0 && lineOpen && startsWith(b, off, len, "SETUP ")) {
                Probe lingering = owner.probe;
                if (lingering != null) lingering.finish();
            }
            for (int i = off; i < off + len; i++) {
                if (b[i] == '\n') {
                    if (lineOpen) seen(line.toString(StandardCharsets.ISO_8859_1.name()).trim());
                    line.reset();
                    lineOpen = true;
                } else if (lineOpen) {
                    if (line.size() >= LINE_BYTES) {
                        lineOpen = false;
                        line.reset();
                    } else line.write(b[i]);
                }
            }
            out.write(b, off, len);
        }

        private void seen(String requestLine) {
            if (!requestLine.startsWith("DESCRIBE ")) return;
            String[] parts = requestLine.split(" ");
            if (parts.length >= 2) owner.describeUri = parts[1];
        }
    }

    private static boolean startsWith(byte[] b, int off, int len, String prefix) {
        if (len < prefix.length()) return false;
        for (int i = 0; i < prefix.length(); i++) if (b[off + i] != prefix.charAt(i)) return false;
        return true;
    }

    /** Input: whole RTSP messages until the first SDP response or interleaved frame, then a plain pipe. */
    private final class Repairing extends InputStream {
        private final Wrapped owner;
        private final InputStream base;
        private byte[] pending = new byte[0];
        private int position;
        private boolean pipe;

        Repairing(Wrapped owner) throws IOException {
            this.owner = owner;
            this.base = owner.socket.getInputStream();
        }

        @Override public int read() throws IOException {
            if (!fill()) return -1;
            return pending[position++] & 0xff;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (position < pending.length) {
                int n = Math.min(len, pending.length - position);
                System.arraycopy(pending, position, b, off, n);
                position += n;
                return n;
            }
            if (pipe) return base.read(b, off, len);
            if (!fill()) return -1;
            return read(b, off, len);
        }

        @Override public int available() throws IOException {
            if (position < pending.length) return pending.length - position;
            return pipe ? base.available() : 0;
        }

        @Override public void close() throws IOException { owner.close(); }

        /** True when bytes are pending; in pipe mode reads go straight to the socket. */
        private boolean fill() throws IOException {
            if (position < pending.length) return true;
            if (pipe) {
                int b = base.read();
                if (b < 0) return false;
                pending = new byte[] {(byte) b};
                position = 0;
                return true;
            }
            int first = base.read();
            if (first < 0) return false;
            ByteArrayOutputStream message = new ByteArrayOutputStream();
            message.write(first);
            if (first == '$') {
                passThrough(message);
                return true;
            }
            int end = readHeaders(base, message, HEADER_BYTES);
            if (end < 0) {
                passThrough(message);
                return true;
            }
            String headers = new String(message.toByteArray(), StandardCharsets.ISO_8859_1);
            int length = contentLength(headers);
            if (length > SDP_BYTES) {
                passThrough(message);
                return true;
            }
            byte[] body = new byte[Math.max(0, length)];
            int got = readFully(base, body);
            message.write(body, 0, got);
            if (got < body.length) {
                passThrough(message);
                return true;
            }
            String status = headers.substring(0, Math.max(0, headers.indexOf('\n'))).trim();
            String type = header(headers, "Content-Type");
            if (status.startsWith("RTSP/1.0 200") && type != null
                    && type.toLowerCase(Locale.ROOT).startsWith("application/sdp") && length > 0) {
                pipe = true;
                pending = repaired(owner, headers, new String(body, StandardCharsets.ISO_8859_1));
            } else pending = message.toByteArray();
            position = 0;
            return true;
        }

        private void passThrough(ByteArrayOutputStream message) {
            pipe = true;
            pending = message.toByteArray();
            position = 0;
        }
    }

    /** The response with its SDP repaired and Content-Length rewritten; other header bytes are kept. */
    byte[] repaired(Wrapped owner, String headers, String sdp) {
        List<String> notes = new ArrayList<>();
        Tally tally = new Tally();
        String fixed;
        try {
            fixed = fix(sdp, owner, notes, tally);
        } catch (RuntimeException failure) {
            notes.add("repair failed (" + failure.getClass().getSimpleName() + ")");
            fixed = sdp;
            tally = new Tally();
            tally.failed = true;
            tally.failure = "other";
        }
        if (note != null) note.accept("rtsp setup: " + (notes.isEmpty() ? "complete" : String.join("; ", notes)));
        if (listener != null) {
            try {
                listener.finished(tally.result());
            } catch (RuntimeException ignored) {
                // A listener error never changes the response Media3 reads.
            }
        }
        boolean changed = false;
        for (String n : notes) changed |= !n.startsWith("probe failed") && !n.startsWith("repair failed");
        // Sdp.text() writes one line ending; an unchanged description goes out exactly as it came.
        if (!changed || fixed.equals(sdp)) return (headers + sdp).getBytes(StandardCharsets.ISO_8859_1);
        byte[] body = fixed.getBytes(StandardCharsets.ISO_8859_1);
        return (withContentLength(headers, body.length) + fixed).getBytes(StandardCharsets.ISO_8859_1);
    }

    private String fix(String text, Wrapped owner, List<String> notes, Tally tally) {
        Sdp sdp = new Sdp(text);
        if (sdp.dropBadAudio()) {
            notes.add("audio dropped");
            tally.audioDropped = true;
        }
        Sdp.Media video = sdp.video();
        if (video != null) {
            Need need = video.clean(notes);
            tally.cleaned = notes.contains("sprop cleaned");
            if (need == Need.PROFILE) {
                byte[] sps = Base64.getDecoder().decode(video.fmtp().get("sprop-parameter-sets").split(",")[0]);
                LinkedHashMap<String, String> change = new LinkedHashMap<>();
                change.put("profile-level-id", profileLevel(sps));
                video.set(change);
                notes.add("profile added");
                tally.profile = true;
            } else if (need == Need.SETS) {
                String key = owner.host + ":" + owner.port + " " + pathAndQuery(owner.requestUri()) + " "
                        + video.control() + " " + video.codec;
                byte[][] sets = cached(key);
                if (sets != null) {
                    video.repair(sets);
                    notes.add("sets cached");
                    tally.cached = true;
                } else {
                    long start = System.nanoTime();
                    Probe probe = new Probe(owner, video);
                    owner.probe = probe;
                    try {
                        // Wrapped.close() ends owner.probe; one that closed just before the line above ends here.
                        if (owner.closed || owner.isClosed()) throw new ProbeFailure("closed");
                        if (listener != null) {
                            try {
                                listener.probing();
                            } catch (RuntimeException ignored) {
                                // The probe runs whatever the listener does.
                            }
                        }
                        sets = probe.run();
                        store(key, sets, sessionUrl);
                        video.repair(sets);
                        tally.probeMs = (System.nanoTime() - start) / 1_000_000;
                        tally.added = true;
                        notes.add("sets added (" + tally.probeMs + " ms)");
                    } catch (IOException | RuntimeException failure) {
                        probe.abort();
                        tally.probeMs = (System.nanoTime() - start) / 1_000_000;
                        tally.failed = true;
                        tally.failure = failureOf(failure);
                        String why = failure.getMessage();
                        notes.add("probe failed (" + (failure instanceof ProbeFailure && why != null ? why
                                : failure.getClass().getSimpleName()) + ")");
                    }
                }
            }
        }
        return sdp.text();
    }

    static byte[][] cached(String key) {
        synchronized (CACHE) {
            Cached hit = CACHE.get(key);
            return hit == null ? null : hit.sets;
        }
    }

    private static void store(String key, byte[][] sets, String sessionUrl) {
        synchronized (CACHE) { CACHE.put(key, new Cached(sets, sessionUrl)); }
    }

    enum Need { NOTHING, PROFILE, SETS }

    /** An SDP split into session lines and media sections, keeping its own line ending. */
    static final class Sdp {
        final String eol;
        final List<String> session = new ArrayList<>();
        final List<Media> media = new ArrayList<>();
        final boolean trailing;

        Sdp(String text) {
            eol = text.contains("\r\n") ? "\r\n" : "\n";
            trailing = text.endsWith("\n");
            String[] lines = text.split("\r?\n", -1);
            int count = trailing ? lines.length - 1 : lines.length;
            Media current = null;
            for (int i = 0; i < count; i++) {
                String line = lines[i];
                if (line.startsWith("m=")) {
                    current = new Media(line);
                    media.add(current);
                } else if (current != null) current.lines.add(line);
                else session.add(line);
            }
            for (Media m : media) m.resolve();
        }

        String text() {
            StringBuilder out = new StringBuilder();
            List<String> all = new ArrayList<>(session);
            for (Media m : media) {
                all.add(m.line);
                all.addAll(m.lines);
            }
            for (int i = 0; i < all.size(); i++) {
                out.append(all.get(i));
                if (i < all.size() - 1 || trailing) out.append(eol);
            }
            return out.toString();
        }

        /** The session-level a=control, or '*' (the aggregate URI is the base). */
        String sessionControl() {
            for (String l : session) if (l.startsWith("a=control:")) return l.substring("a=control:".length()).trim();
            return "*";
        }

        Media video() {
            for (Media m : media) if (m.line.startsWith("m=video ") && m.codec != null) return m;
            return null;
        }

        /** Drops AAC audio sections Media3 1.11.1 would refuse (RtspMediaTrack.generatePayloadFormat). */
        boolean dropBadAudio() {
            return media.removeIf(m -> m.line.startsWith("m=audio ") && m.badAac());
        }

        static final class Media {
            final String line;
            final List<String> lines = new ArrayList<>();
            final String pt;
            String encoding;
            String codec;

            Media(String line) {
                this.line = line;
                String[] parts = line.trim().split("\\s+");
                pt = parts.length > 3 ? parts[3] : "";
            }

            String rtpmap() {
                for (String l : lines) {
                    if (l.startsWith("a=rtpmap:" + pt + " ")) {
                        String value = l.substring(("a=rtpmap:" + pt + " ").length()).trim();
                        int slash = value.indexOf('/');
                        return (slash < 0 ? value : value.substring(0, slash)).toUpperCase(Locale.ROOT);
                    }
                }
                return null;
            }

            void resolve() {
                encoding = rtpmap();
                if (line.startsWith("m=video ") && ("H264".equals(encoding) || "H265".equals(encoding))) codec = encoding;
            }

            int fmtpIndex() {
                for (int i = 0; i < lines.size(); i++) {
                    String l = lines.get(i);
                    if (l.equals("a=fmtp:" + pt) || l.startsWith("a=fmtp:" + pt + " ")) return i;
                }
                return -1;
            }

            /** fmtp parameters in order; keys lower-case, values split at the first '='. */
            LinkedHashMap<String, String> fmtp() { return fmtp(true); }

            /** fmtp parameters with keys lower-cased or as written (Media3 looks keys up case-sensitively). */
            LinkedHashMap<String, String> fmtp(boolean lower) {
                int i = fmtpIndex();
                LinkedHashMap<String, String> params = new LinkedHashMap<>();
                if (i < 0) return params;
                String value = lines.get(i).substring(("a=fmtp:" + pt).length()).trim();
                for (String part : value.split(";")) {
                    part = part.trim();
                    if (part.isEmpty()) continue;
                    int eq = part.indexOf('=');
                    String key = (eq < 0 ? part : part.substring(0, eq)).trim();
                    params.put(lower ? key.toLowerCase(Locale.ROOT) : key, eq < 0 ? "" : part.substring(eq + 1).trim());
                }
                return params;
            }

            boolean hasFmtp() { return fmtpIndex() >= 0; }

            String control() {
                for (String l : lines) if (l.startsWith("a=control:")) return l.substring("a=control:".length()).trim();
                return "*";
            }

            boolean badAac() {
                String enc = rtpmap();
                if (!"MPEG4-GENERIC".equals(enc) && !"MP4A-LATM".equals(enc)) return false;
                // Keys as written: Media3 reads profile-level-id, mode, cpresent and config case-sensitively.
                Map<String, String> params = fmtp(false);
                if (params.isEmpty()) return true;
                if ("MPEG4-GENERIC".equals(enc)) {
                    String level = params.get("profile-level-id");
                    String mode = params.get("mode");
                    return level == null || level.isEmpty() || mode == null
                            || !(mode.equalsIgnoreCase("AAC-hbr") || mode.equalsIgnoreCase("AAC-lbr"));
                }
                String config = params.get("config");
                return !"0".equals(params.get("cpresent")) || config == null || config.isEmpty()
                        || config.length() % 2 != 0 || !config.matches("[0-9A-Fa-f]+");
            }

            /** Cleans sprop values that hold Annex-B start codes or extra parts; returns what is still missing. */
            Need clean(List<String> notes) {
                Map<String, String> params = fmtp();
                if ("H264".equals(codec)) {
                    String sprop = params.get("sprop-parameter-sets");
                    if (sprop == null || sprop.isEmpty()) return Need.SETS;
                    List<byte[]> nals = nals(sprop.split(","));
                    byte[] sps = first(nals, 7, false);
                    byte[] pps = first(nals, 8, false);
                    if (sps == null || pps == null) return Need.SETS;
                    String clean = b64(sps) + "," + b64(pps);
                    if (!clean.equals(sprop)) {
                        LinkedHashMap<String, String> change = new LinkedHashMap<>();
                        change.put("sprop-parameter-sets", clean);
                        set(change);
                        notes.add("sprop cleaned");
                    }
                    String level = params.get("profile-level-id");
                    return level == null || level.isEmpty() ? Need.PROFILE : Need.NOTHING;
                }
                String[] keys = {"sprop-vps", "sprop-sps", "sprop-pps"};
                int[] types = {32, 33, 34};
                LinkedHashMap<String, String> change = new LinkedHashMap<>();
                for (int k = 0; k < 3; k++) {
                    String value = params.get(keys[k]);
                    if (value == null || value.isEmpty()) return Need.SETS;
                    byte[] nal = first(nals(value.split(",")), types[k], true);
                    if (nal == null) return Need.SETS;
                    if (!b64(nal).equals(value)) change.put(keys[k], b64(nal));
                }
                if (!change.isEmpty()) {
                    set(change);
                    notes.add("sprop cleaned");
                }
                return Need.NOTHING;
            }

            /** Adds harvested sets: {sps, pps} for H.264 (plus profile-level-id when absent), {vps, sps, pps} for H.265. */
            void repair(byte[][] sets) {
                LinkedHashMap<String, String> change = new LinkedHashMap<>();
                if ("H264".equals(codec)) {
                    String level = fmtp().get("profile-level-id");
                    if (!hasFmtp()) change.put("packetization-mode", "1");
                    if (level == null || level.isEmpty()) change.put("profile-level-id", profileLevel(sets[0]));
                    change.put("sprop-parameter-sets", b64(sets[0]) + "," + b64(sets[1]));
                } else {
                    change.put("sprop-vps", b64(sets[0]));
                    change.put("sprop-sps", b64(sets[1]));
                    change.put("sprop-pps", b64(sets[2]));
                }
                set(change);
            }

            /** Replaces or appends fmtp parameters; inserts an fmtp line after the rtpmap line when there is none. */
            void set(LinkedHashMap<String, String> change) {
                int i = fmtpIndex();
                if (i < 0) {
                    StringBuilder value = new StringBuilder();
                    for (Map.Entry<String, String> e : change.entrySet()) {
                        if (value.length() > 0) value.append(';');
                        value.append(e.getKey()).append('=').append(e.getValue());
                    }
                    int at = lines.size();
                    for (int j = 0; j < lines.size(); j++) if (lines.get(j).startsWith("a=rtpmap:" + pt + " ")) at = j + 1;
                    lines.add(at, "a=fmtp:" + pt + " " + value);
                    return;
                }
                String head = "a=fmtp:" + pt;
                String value = lines.get(i).substring(head.length()).trim();
                List<String> parts = new ArrayList<>();
                LinkedHashMap<String, String> left = new LinkedHashMap<>(change);
                for (String part : value.split(";")) {
                    String trimmed = part.trim();
                    if (trimmed.isEmpty()) continue;
                    int eq = trimmed.indexOf('=');
                    String key = (eq < 0 ? trimmed : trimmed.substring(0, eq)).trim().toLowerCase(Locale.ROOT);
                    if (left.containsKey(key)) parts.add(key + "=" + left.remove(key));
                    else parts.add(trimmed);
                }
                for (Map.Entry<String, String> e : left.entrySet()) parts.add(e.getKey() + "=" + e.getValue());
                lines.set(i, head + " " + String.join(";", parts));
            }
        }
    }

    static String b64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    /** NAL units from base64 sprop parts, split again at any Annex-B start code inside a part. */
    static List<byte[]> nals(String[] parts) {
        List<byte[]> out = new ArrayList<>();
        for (String part : parts) {
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(part.trim());
            } catch (IllegalArgumentException bad) {
                continue;
            }
            out.addAll(splitAnnexB(bytes));
        }
        return out;
    }

    static List<byte[]> splitAnnexB(byte[] bytes) {
        List<byte[]> out = new ArrayList<>();
        int start = 0;
        int i = 0;
        while (i + 2 < bytes.length) {
            if (bytes[i] == 0 && bytes[i + 1] == 0 && bytes[i + 2] == 1) {
                int end = i;
                if (end > start && bytes[end - 1] == 0) end--;
                if (end > start) out.add(java.util.Arrays.copyOfRange(bytes, start, end));
                i += 3;
                start = i;
            } else i++;
        }
        if (start < bytes.length) out.add(java.util.Arrays.copyOfRange(bytes, start, bytes.length));
        return out;
    }

    static byte[] first(List<byte[]> nals, int type, boolean h265) {
        for (byte[] nal : nals) if (nal.length > 0 && nalType(nal[0], h265) == type) return nal;
        return null;
    }

    static int nalType(byte header, boolean h265) {
        return h265 ? (header >> 1) & 0x3F : header & 0x1F;
    }

    /** profile-level-id: the three bytes after the SPS NAL header, as lower-case hex. */
    static String profileLevel(byte[] sps) {
        if (sps.length < 4) throw new IllegalArgumentException("short sps");
        return String.format(Locale.ROOT, "%02x%02x%02x", sps[1] & 0xff, sps[2] & 0xff, sps[3] & 0xff);
    }

    /** Pure helper for tests: what a video SDP still needs. */
    static Need needs(String sdp) {
        Sdp parsed = new Sdp(sdp);
        Sdp.Media video = parsed.video();
        return video == null ? Need.NOTHING : video.clean(new ArrayList<>());
    }

    /** Pure helper for tests: the SDP with harvested sets added to its first H.264/H.265 video section. */
    static String repair(String sdp, byte[][] sets) {
        Sdp parsed = new Sdp(sdp);
        Sdp.Media video = parsed.video();
        if (video != null) video.repair(sets);
        return parsed.text();
    }

    /** Pure helper for tests: the SDP after audio and sprop clean-up, without any probe. */
    static String clean(String sdp) {
        Sdp parsed = new Sdp(sdp);
        parsed.dropBadAudio();
        Sdp.Media video = parsed.video();
        if (video != null) video.clean(new ArrayList<>());
        return parsed.text();
    }

    /** True once text holds a whole RTSP reply header block with CSeq cseq (interleaved frames around it). */
    static boolean replied(CharSequence text, int cseq) {
        String s = text.toString();
        for (int at = s.indexOf("RTSP/1.0 "); at >= 0; at = s.indexOf("RTSP/1.0 ", at + 1)) {
            int crlf = s.indexOf("\r\n\r\n", at), lf = s.indexOf("\n\n", at);
            int end = crlf < 0 ? lf : lf < 0 ? crlf : Math.min(crlf, lf);
            if (end < 0) return false;
            String value = header(s.substring(at, end), "CSeq");
            if (value != null && value.equals(String.valueOf(cseq))) return true;
        }
        return false;
    }

    static final class ProbeFailure extends IOException {
        private static final long serialVersionUID = 1L;
        ProbeFailure(String why) { super(why); }
    }

    /** A short second session that reads the parameter sets from the video itself. */
    final class Probe {
        private final Wrapped owner;
        private final Sdp.Media video;
        private final boolean h265;
        private final long deadline;
        private volatile Socket socket;
        private volatile boolean aborted;
        private volatile Thread linger;
        private InputStream in;
        private OutputStream out;
        private long read;
        private int cseq;
        private String session;
        private Auth auth;

        Probe(Wrapped owner, Sdp.Media video) {
            this.owner = owner;
            this.video = video;
            this.h265 = "H265".equals(video.codec);
            this.deadline = System.nanoTime() + RtspSetup.this.probeMs * 1_000_000L;
        }

        byte[][] run() throws IOException {
            String uri = owner.requestUri();
            socket = base.createSocket(owner.host, owner.port);
            if (aborted) {
                abort();
                throw new ProbeFailure("closed");
            }
            in = new Bounded(socket);
            out = socket.getOutputStream();
            Response described = request("DESCRIBE", uri, "Accept: application/sdp\r\n");
            Sdp sdp = new Sdp(new String(described.body, StandardCharsets.ISO_8859_1));
            Sdp.Media track = sdp.video();
            if (track == null) throw new ProbeFailure("no video");
            String base = described.header("Content-Base");
            if (base == null) base = described.header("Content-Location");
            if (base == null) base = uri;
            Response setup = request("SETUP", control(base, track.control()),
                    "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n");
            String id = setup.header("Session");
            if (id == null) throw new ProbeFailure("no session");
            session = id.split(";")[0].trim();
            int channel = channel(setup.header("Transport"));
            String aggregate = control(base, sdp.sessionControl());
            request("PLAY", aggregate, "Range: npt=0.000-\r\n");
            byte[][] sets = harvest(channel, track.pt);
            lingerThenTeardown(aggregate);
            return sets;
        }

        private byte[][] harvest(int channel, String pt) throws IOException {
            int[] types = h265 ? new int[] {32, 33, 34} : new int[] {7, 8};
            byte[][] found = new byte[types.length][];
            ByteArrayOutputStream fragment = null;
            int fragmentType = -1;
            while (true) {
                int b = in.read();
                if (b < 0) throw new ProbeFailure("closed");
                if (b != '$') {
                    if (b == 'R') skipMessage();
                    continue;
                }
                int ch = in.read();
                int length = (in.read() << 8) | in.read();
                if (ch < 0 || length < 0) throw new ProbeFailure("closed");
                byte[] packet = new byte[length];
                if (readFully(in, packet) < length) throw new ProbeFailure("closed");
                if (ch != channel) continue;
                byte[] payload = rtpPayload(packet, pt);
                if (payload == null || payload.length == 0) continue;
                List<byte[]> nals = new ArrayList<>();
                int type = nalType(payload[0], h265);
                if (!h265 && type == 24) nals.addAll(aggregate(payload, 1));
                else if (h265 && type == 48) nals.addAll(aggregate(payload, 2));
                else if ((!h265 && type == 28 && payload.length > 2) || (h265 && type == 49 && payload.length > 3)) {
                    // FU-A (H.264) / FU (H.265): only parameter-set fragments are reassembled.
                    int fu = h265 ? payload[2] & 0xff : payload[1] & 0xff;
                    int inner = h265 ? fu & 0x3F : fu & 0x1F;
                    int skip = h265 ? 3 : 2;
                    boolean wanted = h265 ? inner >= 32 && inner <= 34 : inner == 7 || inner == 8;
                    if ((fu & 0x80) != 0) {
                        fragment = wanted ? new ByteArrayOutputStream() : null;
                        fragmentType = inner;
                        if (fragment != null && h265) {
                            fragment.write((payload[0] & 0x81) | (inner << 1));
                            fragment.write(payload[1]);
                        } else if (fragment != null) fragment.write((payload[0] & 0xE0) | inner);
                    }
                    if (fragment != null && fragmentType == inner) {
                        fragment.write(payload, skip, payload.length - skip);
                        if ((fu & 0x40) != 0) {
                            nals.add(fragment.toByteArray());
                            fragment = null;
                        }
                    }
                } else nals.add(payload);
                for (byte[] nal : nals) {
                    if (nal.length == 0) continue;
                    int t = nalType(nal[0], h265);
                    for (int k = 0; k < types.length; k++) if (t == types[k] && found[k] == null) found[k] = nal;
                }
                boolean complete = true;
                for (byte[] f : found) complete &= f != null;
                if (complete) return found;
            }
        }

        private void skipMessage() throws IOException {
            ByteArrayOutputStream message = new ByteArrayOutputStream();
            message.write('R');
            if (readHeaders(in, message, HEADER_BYTES) < 0) throw new ProbeFailure("headers");
            int length = contentLength(new String(message.toByteArray(), StandardCharsets.ISO_8859_1));
            if (length > SDP_BYTES) throw new ProbeFailure("body");
            if (length > 0 && readFully(in, new byte[length]) < length) throw new ProbeFailure("closed");
        }

        private Response request(String method, String uri, String extra) throws IOException {
            Response response = send(method, uri, extra);
            if (response.status == 401) {
                // The first challenge, or a fresh nonce mid-session (stale=true): answered once per request.
                Auth next = Auth.from(response.headers("WWW-Authenticate"), userInfo(sessionUrl));
                if (next == null) throw new ProbeFailure("401");
                auth = next;
                response = send(method, uri, extra);
            }
            if (response.status != 200) throw new ProbeFailure(String.valueOf(response.status));
            return response;
        }

        private Response send(String method, String uri, String extra) throws IOException {
            StringBuilder message = new StringBuilder();
            message.append(method).append(' ').append(uri).append(" RTSP/1.0\r\n")
                    .append("CSeq: ").append(++cseq).append("\r\n")
                    .append("User-Agent: Herald\r\n");
            if (session != null) message.append("Session: ").append(session).append("\r\n");
            if (auth != null) message.append("Authorization: ").append(auth.header(method, uri)).append("\r\n");
            message.append(extra).append("\r\n");
            out.write(message.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            while (true) {
                int first = in.read();
                if (first < 0) throw new ProbeFailure("closed");
                if (first == '$') {
                    in.read();
                    int length = (in.read() << 8) | in.read();
                    if (length < 0 || readFully(in, new byte[length]) < length) throw new ProbeFailure("closed");
                    continue;
                }
                ByteArrayOutputStream head = new ByteArrayOutputStream();
                head.write(first);
                if (readHeaders(in, head, HEADER_BYTES) < 0) throw new ProbeFailure("headers");
                String headers = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
                int length = contentLength(headers);
                if (length > SDP_BYTES) throw new ProbeFailure("body");
                byte[] body = new byte[Math.max(0, length)];
                if (readFully(in, body) < body.length) throw new ProbeFailure("closed");
                if (!headers.startsWith("RTSP/")) continue;
                // A reply to some other request (a server keep-alive, a stray reply) is not ours.
                String replyCseq = RtspSetup.header(headers, "CSeq");
                if (replyCseq != null && !replyCseq.trim().equals(String.valueOf(cseq))) continue;
                return new Response(headers, body);
            }
        }

        /** Keeps the probe session up for a moment (a go2rtc source stays connected), then TEARDOWN. */
        private void lingerThenTeardown(String uri) {
            Thread thread = new Thread(() -> {
                long end = System.nanoTime() + LINGER_MS * 1_000_000L;
                byte[] sink = new byte[8192];
                try {
                    Socket s = socket;
                    while (!aborted && System.nanoTime() < end && s != null) {
                        s.setSoTimeout((int) Math.max(1, Math.min(250, (end - System.nanoTime()) / 1_000_000L)));
                        try {
                            if (s.getInputStream().read(sink) < 0) break;
                        } catch (java.net.SocketTimeoutException quiet) {
                            // keep waiting until the linger ends
                        }
                    }
                } catch (IOException ignored) {
                    // the teardown below still runs
                }
                teardown(uri);
            }, "herald-rtsp-probe");
            thread.setDaemon(true);
            linger = thread;
            thread.start();
        }

        /** Ends a lingering probe now (Media3 is about to SETUP its own session). */
        void finish() {
            aborted = true;
            Thread thread = linger;
            if (thread != null) {
                try {
                    thread.join(LINGER_MS + TEARDOWN_MS + 500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            } else abort();
            if (owner.probe == this) owner.probe = null;
        }

        private synchronized void teardown(String uri) {
            Socket s = socket;
            if (s == null) return;
            try {
                s.setSoTimeout(TEARDOWN_MS);
                StringBuilder message = new StringBuilder("TEARDOWN ").append(uri).append(" RTSP/1.0\r\n")
                        .append("CSeq: ").append(++cseq).append("\r\nUser-Agent: Herald\r\n");
                if (session != null) message.append("Session: ").append(session).append("\r\n");
                if (auth != null) message.append("Authorization: ").append(auth.header("TEARDOWN", uri)).append("\r\n");
                message.append("\r\n");
                int sent = cseq;
                s.getOutputStream().write(message.toString().getBytes(StandardCharsets.ISO_8859_1));
                s.getOutputStream().flush();
                // Until the reply (the camera has freed its session), the deadline, or close. Many servers keep
                // the connection open after TEARDOWN, and Media3's SETUP waits on this.
                long end = System.nanoTime() + TEARDOWN_MS * 1_000_000L;
                byte[] sink = new byte[4096];
                StringBuilder seen = new StringBuilder();
                while (true) {
                    long left = (end - System.nanoTime()) / 1_000_000L;
                    if (left <= 0) break;
                    s.setSoTimeout((int) Math.max(1, left));
                    int n = s.getInputStream().read(sink);
                    if (n < 0) break;
                    seen.append(new String(sink, 0, n, StandardCharsets.ISO_8859_1));
                    if (replied(seen, sent)) break;
                    if (seen.length() > 16384) seen.delete(0, seen.length() - 1024);
                }
            } catch (IOException ignored) {
                // best effort
            } finally {
                close(s);
            }
        }

        /** Closes the probe at once (card released, failure, or deadline). */
        void abort() {
            aborted = true;
            Socket s = socket;
            if (s != null) close(s);
        }

        private void close(Socket s) {
            try {
                s.close();
            } catch (IOException ignored) {
                // already closed
            }
            socket = null;
            if (owner.probe == this) owner.probe = null;
        }

        /** Socket input with the probe's deadline and byte cap. */
        private final class Bounded extends InputStream {
            private final Socket s;
            private final InputStream raw;

            Bounded(Socket s) throws IOException {
                this.s = s;
                this.raw = new java.io.BufferedInputStream(s.getInputStream(), 8192);
            }

            private void arm() throws IOException {
                if (aborted) throw new ProbeFailure("closed");
                long left = (deadline - System.nanoTime()) / 1_000_000L;
                if (left <= 0) throw new ProbeFailure("timeout");
                if (read > PROBE_BYTES) throw new ProbeFailure("cap");
                if (raw.available() == 0) s.setSoTimeout((int) Math.max(1, left));
            }

            @Override public int read() throws IOException {
                arm();
                int b;
                try {
                    b = raw.read();
                } catch (java.net.SocketTimeoutException late) {
                    throw new ProbeFailure("timeout");
                }
                if (b >= 0) read++;
                return b;
            }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                arm();
                int n;
                try {
                    n = raw.read(b, off, len);
                } catch (java.net.SocketTimeoutException late) {
                    throw new ProbeFailure("timeout");
                }
                if (n > 0) read += n;
                return n;
            }
        }
    }

    /** The RTP payload of a packet with payload type pt, or null (12-byte header, CSRCs, extension, padding). */
    static byte[] rtpPayload(byte[] packet, String pt) {
        if (packet.length < 12 || (packet[0] & 0xC0) != 0x80) return null;
        if (!String.valueOf(packet[1] & 0x7F).equals(pt)) return null;
        int offset = 12 + 4 * (packet[0] & 0x0F);
        if ((packet[0] & 0x10) != 0) {
            if (packet.length < offset + 4) return null;
            offset += 4 + 4 * (((packet[offset + 2] & 0xff) << 8) | (packet[offset + 3] & 0xff));
        }
        int end = packet.length;
        if ((packet[0] & 0x20) != 0) end -= packet[packet.length - 1] & 0xff;
        if (offset > end) return null;
        return java.util.Arrays.copyOfRange(packet, offset, end);
    }

    /** NAL units of a STAP-A (skip 1) or H.265 AP (skip 2): repeated [2-byte size][NAL]. */
    static List<byte[]> aggregate(byte[] payload, int skip) {
        List<byte[]> out = new ArrayList<>();
        int i = skip;
        while (i + 2 <= payload.length) {
            int size = ((payload[i] & 0xff) << 8) | (payload[i + 1] & 0xff);
            i += 2;
            if (size == 0 || i + size > payload.length) break;
            out.add(java.util.Arrays.copyOfRange(payload, i, i + size));
            i += size;
        }
        return out;
    }

    static int channel(String transport) {
        if (transport != null) {
            for (String part : transport.split(";")) {
                part = part.trim();
                if (part.toLowerCase(Locale.ROOT).startsWith("interleaved=")) {
                    try {
                        return Integer.parseInt(part.substring("interleaved=".length()).split("-")[0].trim());
                    } catch (NumberFormatException bad) {
                        return 0;
                    }
                }
            }
        }
        return 0;
    }

    /** Track URI like Media3's extractTrackUri: absolute control as is, '*' the base, else appended to the path before any query. */
    static String control(String base, String control) {
        if (control == null || control.isEmpty() || control.equals("*")) return base;
        String lower = control.toLowerCase(Locale.ROOT);
        if (lower.startsWith("rtsp://") || lower.startsWith("rtsps://")) return control;
        int q = base.indexOf('?');
        String path = q < 0 ? base : base.substring(0, q);
        String query = q < 0 ? "" : base.substring(q);
        return path + (path.endsWith("/") ? "" : "/") + control + query;
    }

    static String withoutUserInfo(String url) {
        int scheme = url.indexOf("://");
        if (scheme < 0) return url;
        int start = scheme + 3;
        int slash = url.indexOf('/', start);
        int authorityEnd = slash < 0 ? url.length() : slash;
        int at = url.lastIndexOf('@', authorityEnd - 1);
        return at >= start ? url.substring(0, start) + url.substring(at + 1) : url;
    }

    static String pathAndQuery(String url) {
        int scheme = url.indexOf("://");
        int slash = scheme < 0 ? -1 : url.indexOf('/', scheme + 3);
        return slash < 0 ? "/" : url.substring(slash);
    }

    /** {user, password} from the URL's user info, percent-decoded, or null. */
    static String[] userInfo(String url) {
        try {
            String raw = URI.create(url).getRawUserInfo();
            if (raw == null) return null;
            int colon = raw.indexOf(':');
            String user = percentDecode(colon < 0 ? raw : raw.substring(0, colon));
            String pass = colon < 0 ? "" : percentDecode(raw.substring(colon + 1));
            return new String[] {user, pass};
        } catch (IllegalArgumentException bad) {
            return null;
        }
    }

    static String percentDecode(String s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                try {
                    out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                    i += 2;
                    continue;
                } catch (NumberFormatException bad) {
                    // keep the '%'
                }
            }
            byte[] bytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            out.write(bytes, 0, bytes.length);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Basic or Digest (MD5) authorization for the probe's requests; Digest when both are offered. */
    static final class Auth {
        final boolean digest;
        final String user;
        final String pass;
        final Map<String, String> params;
        private int count;
        private final String cnonce;

        private Auth(boolean digest, String user, String pass, Map<String, String> params) {
            this.digest = digest;
            this.user = user;
            this.pass = pass;
            this.params = params;
            byte[] random = new byte[8];
            new SecureRandom().nextBytes(random);
            this.cnonce = hex(random);
        }

        static Auth from(List<String> challenges, String[] credentials) {
            if (credentials == null) return null;
            Auth basic = null;
            for (String challenge : challenges) {
                String c = challenge.trim();
                if (c.regionMatches(true, 0, "Digest ", 0, 7)) {
                    Map<String, String> params = authParams(c.substring(7));
                    String algorithm = params.get("algorithm");
                    if (params.get("nonce") == null || (algorithm != null && !algorithm.equalsIgnoreCase("MD5"))) continue;
                    return new Auth(true, credentials[0], credentials[1], params);
                }
                if (c.regionMatches(true, 0, "Basic", 0, 5)) basic = new Auth(false, credentials[0], credentials[1], Collections.emptyMap());
            }
            return basic;
        }

        String header(String method, String uri) {
            if (!digest) {
                return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
            }
            String realm = params.getOrDefault("realm", "");
            String nonce = params.get("nonce");
            String ha1 = md5(user + ":" + realm + ":" + pass);
            String ha2 = md5(method + ":" + uri);
            String qop = params.get("qop");
            boolean auth = qop != null && java.util.Arrays.stream(qop.split(",")).anyMatch(q -> q.trim().equals("auth"));
            StringBuilder h = new StringBuilder("Digest username=\"").append(user).append("\", realm=\"").append(realm)
                    .append("\", nonce=\"").append(nonce).append("\", uri=\"").append(uri).append('"');
            if (auth) {
                String nc = String.format(Locale.ROOT, "%08x", ++count);
                h.append(", response=\"").append(md5(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":auth:" + ha2))
                        .append("\", qop=auth, nc=").append(nc).append(", cnonce=\"").append(cnonce).append('"');
            } else h.append(", response=\"").append(md5(ha1 + ":" + nonce + ":" + ha2)).append('"');
            if (params.containsKey("opaque")) h.append(", opaque=\"").append(params.get("opaque")).append('"');
            if (params.containsKey("algorithm")) h.append(", algorithm=").append(params.get("algorithm"));
            return h.toString();
        }

        static Map<String, String> authParams(String s) {
            Map<String, String> out = new LinkedHashMap<>();
            int i = 0;
            while (i < s.length()) {
                while (i < s.length() && (s.charAt(i) == ',' || s.charAt(i) == ' ')) i++;
                int eq = s.indexOf('=', i);
                if (eq < 0) break;
                String key = s.substring(i, eq).trim().toLowerCase(Locale.ROOT);
                i = eq + 1;
                String value;
                if (i < s.length() && s.charAt(i) == '"') {
                    int close = s.indexOf('"', i + 1);
                    if (close < 0) close = s.length();
                    value = s.substring(i + 1, close);
                    i = close + 1;
                } else {
                    int comma = s.indexOf(',', i);
                    if (comma < 0) comma = s.length();
                    value = s.substring(i, comma).trim();
                    i = comma;
                }
                out.put(key, value);
            }
            return out;
        }
    }

    static String md5(String s) {
        try {
            return hex(MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return out.toString();
    }

    private static final class Response {
        final String headers;
        final byte[] body;
        final int status;

        Response(String headers, byte[] body) {
            this.headers = headers;
            this.body = body;
            String[] first = headers.split("\r?\n", 2)[0].split(" ");
            int code;
            try {
                code = Integer.parseInt(first.length > 1 ? first[1] : "");
            } catch (NumberFormatException bad) {
                code = 0;
            }
            this.status = code;
        }

        String header(String name) { return RtspSetup.header(headers, name); }

        List<String> headers(String name) {
            List<String> out = new ArrayList<>();
            for (String line : headers.split("\r?\n")) {
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) out.add(line.substring(colon + 1).trim());
            }
            return out;
        }
    }

    /** Reads header bytes through the blank line; returns the total size, or -1 on EOF or cap. */
    static int readHeaders(InputStream in, ByteArrayOutputStream into, int cap) throws IOException {
        int newlines = 0;
        while (into.size() < cap) {
            int b = in.read();
            if (b < 0) return -1;
            into.write(b);
            if (b == '\n') {
                if (++newlines == 2) return into.size();
            } else if (b != '\r') newlines = 0;
        }
        return -1;
    }

    static int readFully(InputStream in, byte[] into) throws IOException {
        int got = 0;
        while (got < into.length) {
            int n = in.read(into, got, into.length - got);
            if (n < 0) break;
            got += n;
        }
        return got;
    }

    static String header(String headers, String name) {
        for (String line : headers.split("\r?\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) return line.substring(colon + 1).trim();
        }
        return null;
    }

    static int contentLength(String headers) {
        String value = header(headers, "Content-Length");
        if (value == null) return 0;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException bad) {
            return 0;
        }
    }

    /** The headers with Content-Length's digits replaced; every other byte stays the same. */
    static String withContentLength(String headers, int length) {
        String[] lines = headers.split("(?<=\n)");
        StringBuilder out = new StringBuilder();
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                String eol = line.endsWith("\r\n") ? "\r\n" : line.endsWith("\n") ? "\n" : "";
                out.append(line, 0, colon + 1).append(' ').append(length).append(eol);
            } else out.append(line);
        }
        return out.toString();
    }
}
