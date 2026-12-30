package co.tbrkr.herald;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Brokered WebRTC sessions by token for /v1/webrtc/<token> (PLAN-20261201-webrtc-via-ha). Pure.
 *
 * <p>Requests name tokens; inside the TV each one becomes a key "<client>~<token>", so tokens from
 * different paired clients never meet, and a client learns nothing about another client's tokens.
 * A key lives while a request or a queued announcement holds it, or a card, monitor or spoken-card
 * reservation can still play it; the card board retires it once neither is true. Each playback
 * attempt gets its own number, so an answer for an older attempt cannot reach the page.
 */
final class WebRtcSessions {
    static final class Session {
        volatile String offer;
        /** An answer already reached the page; a resent copy (lost acknowledgement) is not forwarded again. */
        boolean answered;
        final String key;
        final String token;
        final long attempt;
        final Object owner;
        final Consumer<String> script;
        final boolean muted;
        Session(String key, String token, long attempt, Object owner, Consumer<String> script, boolean muted) {
            this.key = key;
            this.token = token;
            this.attempt = attempt;
            this.owner = owner;
            this.script = script;
            this.muted = muted;
        }
    }

    /** One holder's claim on the keys a request named; release() is idempotent. */
    static final class Claim {
        final List<String> keys;
        /** The receiver run (registry generation) the claim belongs to; a later run ignores it. */
        private final long run;
        private boolean released;
        private Claim(List<String> keys, long run) { this.keys = keys; this.run = run; }

        /** A further hold on the same keys, for a queued announcement that shows its card later. */
        Claim hold() {
            synchronized (known) {
                if (run == generation) for (String key : keys) known.merge(key, 1, Integer::sum);
            }
            return new Claim(keys, run);
        }

        void release() {
            synchronized (known) {
                if (released) return;
                released = true;
                if (run != generation) return; // a request from an earlier receiver run
                for (String key : keys) known.computeIfPresent(key, (k, holds) -> Math.max(0, holds - 1));
            }
        }
    }

    /** Incremented by reset(): each receiver run's board and requests act only on their own run. */
    private static long generation;

    static long generation() {
        synchronized (known) { return generation; }
    }

    static final int MAX_TOKENS = 256;
    private static final java.util.regex.Pattern TOKEN = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{22,64}");
    private static final AtomicLong attempts = new AtomicLong();
    private static final Map<String, Session> sessions = new ConcurrentHashMap<>();
    /** Keys not yet retired, with the number of requests or queued announcements holding each. */
    private static final Map<String, Integer> known = new LinkedHashMap<>();
    private static final Map<Object, String> prefixes = new IdentityHashMap<>();
    private static final Map<String, Object> clients = new HashMap<>();
    /** Prefix numbers are never reused, so a dropped client's keys cannot collide with a new one's. */
    private static long nextPrefix;

    private static String prefix(Object client, boolean create) {
        synchronized (known) {
            String prefix = prefixes.get(client);
            if (prefix == null && create) {
                prefix = Long.toString(++nextPrefix);
                prefixes.put(client, prefix);
                clients.put(prefix, client);
            }
            return prefix;
        }
    }

    private static String token(String key) { return key.substring(key.indexOf('~') + 1); }

    private static Object owner(String key) {
        int at = key.indexOf('~');
        synchronized (known) { return at < 0 ? null : clients.get(key.substring(0, at)); }
    }

    /**
     * Rewrites each webrtc token in a card, monitor or announcement request to the client's key and
     * holds those keys until the caller releases the claim. A token that is not well formed becomes
     * empty, so the spec rejects it with its usual error.
     */
    static Claim claim(Map<String, Object> request, Object client) {
        List<Map<String, Object>> found = new ArrayList<>();
        collect(request, found, 0);
        List<String> keys = new ArrayList<>();
        if (found.isEmpty()) return new Claim(keys, generation());
        // One lock for the prefix and its new keys, so a retirement pass cannot drop the client in between.
        synchronized (known) {
            String prefix = prefix(client, true);
            for (Map<String, Object> webrtc : found) {
                String token = (String) webrtc.get("token");
                if (!TOKEN.matcher(token).matches()) { webrtc.put("token", ""); continue; }
                String key = prefix + "~" + token;
                webrtc.put("token", key);
                if (!keys.contains(key)) keys.add(key);
            }
            int added = 0;
            for (String key : keys) if (!known.containsKey(key)) added++;
            if (known.size() + added > MAX_TOKENS) throw new Api.Failure(429, "too many cameras");
            for (String key : keys) known.merge(key, 1, Integer::sum);
            return new Claim(keys, generation);
        }
    }

    /**
     * Blanks every webrtc token in a request that did not come from a paired API client (MQTT, ntfy),
     * so the spec refuses it: those paths cannot broker a camera and must not name a client's key.
     */
    static Map<String, Object> refuse(Map<String, Object> request) {
        List<Map<String, Object>> found = new ArrayList<>();
        collect(request, found, 0);
        for (Map<String, Object> webrtc : found) webrtc.put("token", "");
        return request;
    }

    @SuppressWarnings("unchecked")
    private static void collect(Object value, List<Map<String, Object>> found, int depth) {
        if (depth > 8) return;
        if (value instanceof Map) {
            Map<String, Object> map = (Map<String, Object>) value;
            Object webrtc = map.get("webrtc");
            if (webrtc instanceof Map && ((Map<?, ?>) webrtc).get("token") instanceof String)
                found.add((Map<String, Object>) webrtc);
            for (Object child : map.values()) collect(child, found, depth + 1);
        } else if (value instanceof List) {
            for (Object child : (List<?>) value) collect(child, found, depth + 1);
        }
    }

    /** Opens a new playback attempt for a key, or returns null when no paired client sent it. */
    static Session register(String key, Consumer<String> script) {
        return register(key, script, false);
    }

    static Session register(String key, Consumer<String> script, boolean muted) {
        Object owner = owner(key);
        synchronized (known) {
            if (owner == null || !known.containsKey(key)) return null;
        }
        Session session = new Session(key, token(key), attempts.incrementAndGet(), owner, script, muted);
        sessions.put(key, session);
        return session;
    }

    static void remove(Session session) {
        synchronized (known) {
            sessions.remove(session.key, session);
            forgetUnusedClients();
        }
    }

    /** A new receiver run starts with no keys, sessions or clients: nothing from a previous board survives. */
    static void reset() {
        synchronized (known) {
            generation++;
            known.clear();
            sessions.clear();
            prefixes.clear();
            clients.clear();
        }
    }

    /**
     * The client's live tokens, each with the attempt whose offer is ready or null, for reconciling
     * after an event gap.
     */
    static Map<String, Object> list(Object client) {
        Map<String, Object> tokens = new LinkedHashMap<>();
        String prefix = prefix(client, false);
        if (prefix == null) return tokens;
        synchronized (known) {
            for (String key : known.keySet()) {
                if (!key.startsWith(prefix + "~")) continue;
                Session session = sessions.get(key);
                tokens.put(token(key), session != null && session.offer != null ? (Object) session.attempt : null);
            }
        }
        return tokens;
    }

    /** Forgets every unheld key no card can play; returns their tokens grouped by owner for video.retired. */
    static Map<Object, List<String>> retire(Set<String> live) { return retire(live, generation()); }

    /** Retires for one receiver run's board; a board from an earlier run retires nothing. */
    static Map<Object, List<String>> retire(Set<String> live, long run) {
        Map<Object, List<String>> byOwner = new LinkedHashMap<>();
        synchronized (known) {
            if (run != generation) return byOwner;
            for (Iterator<Map.Entry<String, Integer>> it = known.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Integer> entry = it.next();
                if (entry.getValue() > 0 || live.contains(entry.getKey())) continue;
                it.remove();
                Object owner = owner(entry.getKey());
                if (owner != null) byOwner.computeIfAbsent(owner, o -> new ArrayList<>()).add(token(entry.getKey()));
            }
            forgetUnusedClients();
        }
        return byOwner;
    }

    /** A client with no keys and no open session left is forgotten; it gets a new prefix if it returns. */
    private static void forgetUnusedClients() {
        for (Iterator<Map.Entry<String, Object>> it = clients.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Object> client = it.next();
            String start = client.getKey() + "~";
            boolean used = false;
            for (String key : known.keySet()) if (key.startsWith(start)) { used = true; break; }
            if (!used) for (String key : sessions.keySet()) if (key.startsWith(start)) { used = true; break; }
            if (used) continue;
            prefixes.remove(client.getValue());
            it.remove();
        }
    }

    /** True when a WHEP session address is http(s) on the same scheme, host and port as the WHEP URL. */
    static boolean sameOrigin(String location, String whep) {
        if (location == null || whep == null) return false;
        try {
            java.net.URI a = new java.net.URI(splitUrlCredentials(location)[0]);
            java.net.URI b = new java.net.URI(splitUrlCredentials(whep)[0]);
            String scheme = a.getScheme();
            return scheme != null && (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                    && scheme.equalsIgnoreCase(b.getScheme()) && a.getHost() != null
                    && a.getHost().equalsIgnoreCase(b.getHost()) && port(a) == port(b);
        } catch (java.net.URISyntaxException bad) {
            return false;
        }
    }

    /**
     * Splits embedded user:pass credentials off an http(s) URL so WebView fetch() and base URLs
     * never carry credentials directly (fetch() throws TypeError on URLs with userinfo).
     * Returns [cleanUrl, decodedCredentialsOrNull].
     */
    static String[] splitUrlCredentials(String url) {
        if (url == null) return new String[]{null, null};
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) return new String[]{url, null};
        int start = schemeEnd + 3;
        int end = url.length();
        for (int i = start; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') { end = i; break; }
        }
        int at = url.lastIndexOf('@', end - 1);
        if (at < start) return new String[]{url, null};
        String raw = url.substring(start, at);
        String decoded;
        try {
            decoded = java.net.URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8");
        } catch (java.io.UnsupportedEncodingException | IllegalArgumentException bad) {
            decoded = raw;
        }
        return new String[]{url.substring(0, start) + url.substring(at + 1), decoded};
    }

    /** Same-origin base URL ("scheme://host[:port]/") for a WHEP endpoint, never containing credentials. */
    static String originOf(String url) {
        if (url == null) return "http://herald.invalid/";
        try {
            java.net.URI u = new java.net.URI(splitUrlCredentials(url)[0]);
            String scheme = u.getScheme();
            String host = u.getHost();
            if (scheme == null || host == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")))
                return "http://herald.invalid/";
            String authority = u.getPort() >= 0 ? host + ":" + u.getPort() : host;
            return scheme.toLowerCase(java.util.Locale.ROOT) + "://" + authority + "/";
        } catch (java.net.URISyntaxException bad) {
            return "http://herald.invalid/";
        }
    }

    /** Encodes decoded "user:pass" credentials as an HTTP Basic Authorization header value, or "" when null. */
    static String basicAuth(String credentials) {
        if (credentials == null) return "";
        return "Basic " + java.util.Base64.getEncoder()
                .encodeToString(credentials.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * Returns the base URL for a single shared WebView wall when every cell (>= 2) is WebRTC/WHEP
     * and all WHEP cells share at most one origin; returns null when cells must use separate players.
     */
    static String sharedWallOrigin(List<CardSpec> cells) {
        if (cells == null || cells.size() < 2) return null;
        String whepOrigin = null;
        for (CardSpec cell : cells) {
            if (!CardSpec.web(cell)) return null;
            Object whep = cell.video.get("whep");
            if (whep instanceof String) {
                String origin = originOf((String) whep);
                if (whepOrigin == null) whepOrigin = origin;
                else if (!whepOrigin.equals(origin)) return null;
            }
        }
        return whepOrigin != null ? whepOrigin : "http://herald.invalid/";
    }

    /** Rewrites a single-camera session script call (answer/candidate/remoteError) to target one wall slot. */
    static String routeSlot(int slot, long gen, String call) {
        if (call == null) return "";
        String prefix = "(" + slot + "," + gen + ",";
        if (call.startsWith("answer(")) return "answerSlot" + prefix + call.substring("answer(".length());
        if (call.startsWith("candidate(")) return "candidateSlot" + prefix + call.substring("candidate(".length());
        if (call.startsWith("remoteError(")) return "remoteErrorSlot" + prefix + call.substring("remoteError(".length());
        return call;
    }

    private static int port(java.net.URI uri) {
        if (uri.getPort() >= 0) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /** Keys a test or a diagnostic can check without reaching into the maps. */
    static Collection<String> keys() {
        synchronized (known) { return new ArrayList<>(known.keySet()); }
    }

    private static Session owned(String token, Object client) {
        String prefix = prefix(client, false);
        Session session = prefix == null ? null : sessions.get(prefix + "~" + token);
        if (session == null || session.owner != client) throw new Api.Failure(404, "unknown token");
        return session;
    }

    static Map<String, Object> offer(String token, Object client) {
        Session session = owned(token, client);
        if (session.offer == null) throw new Api.Failure(409, "try later");
        return Json.fields("ok", true, "sdp", session.offer, "attempt", session.attempt, "muted", session.muted);
    }

    static Map<String, Object> post(String token, Object client, Map<String, Object> body) {
        Session session = owned(token, client);
        Object attempt = body.get("attempt");
        if (!(attempt instanceof Number) || ((Number) attempt).doubleValue() != ((Number) attempt).longValue())
            throw new Api.Failure(400, "bad webrtc");
        if (((Number) attempt).longValue() != session.attempt) throw new Api.Failure(409, "stale attempt");
        Map<String, Object> message = new LinkedHashMap<>(body);
        message.remove("attempt");
        if (message.size() == 1 && message.get("answer") instanceof String) {
            synchronized (session) {
                if (session.answered) return Json.fields("ok", true);
                session.answered = true;
            }
            session.script.accept("answer(" + Json.stringify(message.get("answer")) + ")");
        } else if (message.get("candidate") instanceof String && message.keySet().stream()
                .allMatch(k -> k.equals("candidate") || k.equals("sdpMid") || k.equals("sdpMLineIndex")))
            session.script.accept("candidate(" + Json.stringify(message) + ")");
        else if (message.size() == 1 && message.get("error") instanceof String)
            session.script.accept("remoteError(" + Json.stringify(message.get("error")) + ")");
        else throw new Api.Failure(400, "bad webrtc");
        return Json.fields("ok", true);
    }
}
