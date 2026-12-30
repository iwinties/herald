package co.tbrkr.herald;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;

/** Pairing, credential lookups and their durable writes are serialized on this instance. */
final class Auth {
    static final int LIFETIME = 120;
    private static final int MAX_CLIENTS = 16;
    private static final int MAX_INVITES = 4;
    private static final int MAX_CONSUMED_NONCES = 16;
    private static final int MIN_BOOTSTRAP_TTL = 30;
    private static final int MAX_BOOTSTRAP_TTL = 600;
    private static final int DEFAULT_INVITE_TTL = 300;
    private static final long LOCKOUT_MS = 60000L;
    // A save replaces the whole preferences file. last_used is exact in memory and up to an hour old in storage.
    private static final long SAVE_USED_S = 3600L;
    private final Backend backend;
    private final EventLog events;
    private final SecureRandom random;
    private final LongSupplier clock;
    private final List<Client> clients = new ArrayList<>();
    private final List<String> consumedBootstrapNonces = new ArrayList<>();
    private final List<Invite> invites = new ArrayList<>();
    private volatile java.util.function.Consumer<String> onRemoved;

    void setOnRemoved(java.util.function.Consumer<String> listener) { this.onRemoved = listener; }
    private String code, boundName;
    private Role boundRole;
    private byte[] bootstrapHash;
    private String bootstrapNonce, bootstrapClient;
    private long bootstrapDeadlineMs;
    private boolean bootstrapExpired, inviteExpired;

    enum Role {
        ADMIN("admin", "Full access"), SENDER("sender", "Sender · Messages and speech"),
        HOUSEHOLD("household", "Household · Messages, speech, cameras and Look review"),
        MANAGER("manager", "Manager · Full TV settings, cameras, Looks and integrations");

        final String key, label;
        Role(String key, String label) { this.key = key; this.label = label; }

        boolean canManage() { return this == ADMIN || this == MANAGER; }

        // Existing Home Assistant and script clients omit role. Never coerce untrusted input to admin.
        static Role requested(Map<?,?> doc) {
            if (!doc.containsKey("role")) return ADMIN;
            if (SENDER.key.equals(doc.get("role"))) return SENDER;
            if (HOUSEHOLD.key.equals(doc.get("role"))) return HOUSEHOLD;
            if (MANAGER.key.equals(doc.get("role"))) return MANAGER;
            throw new Api.Failure(400, "bad role");
        }

        static Role parseExplicit(Object raw) {
            if (ADMIN.key.equals(raw)) return ADMIN;
            if (SENDER.key.equals(raw)) return SENDER;
            if (HOUSEHOLD.key.equals(raw)) return HOUSEHOLD;
            if (MANAGER.key.equals(raw)) return MANAGER;
            throw new Api.Failure(400, "bad role");
        }
    }

    static final class RedemptionResult {
        final String token;
        final Role role;
        final String method;

        RedemptionResult(String token, Role role, String method) {
            this.token = token;
            this.role = role;
            this.method = method;
        }
    }

    private static final class Invite {
        final String id;
        final byte[] hash;
        final Role role;
        final String boundClient;
        final String createdBy;
        final long expiresMs;

        Invite(String id, byte[] hash, Role role, String boundClient, String createdBy, long expiresMs) {
            this.id = id;
            this.hash = hash;
            this.role = role;
            this.boundClient = boundClient;
            this.createdBy = createdBy;
            this.expiresMs = expiresMs;
        }
    }
    private long expires, lockedUntil;
    private boolean expired, closed, unsaved;
    private int wrong;
    private String pairedName;
    private long confirmationUntil;

    static final class Client {
        private final byte[] hash;
        final String name;
        final Role role;
        final long created;
        private long lastUsed, savedUsed;

        Client(byte[] hash, String name, long created, long lastUsed, Role role) {
            this.role = role;
            this.hash = hash;
            this.name = name;
            this.created = created;
            this.lastUsed = savedUsed = lastUsed;
        }

        Map<String, Object> fields() {
            Map<String,Object> fields = Json.fields("client", name, "created", created, "last_used", lastUsed);
            if (role != Role.ADMIN) fields.put("role", role.key);
            return fields;
        }

        // A client never supplies an internal card ID. Scope operations to this pairing,
        // including after a receiver restart, without exposing the stored credential digest.
        String scopedId(String kind, String key) {
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                digest.update(hash);
                byte[] bytes = digest.digest((kind + "/" + key).getBytes(StandardCharsets.UTF_8));
                return "phone_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            } catch (NoSuchAlgorithmException e) {
                throw new AssertionError(e);
            }
        }

        // Stable opaque ID for Manager client listing and revocation without exposing token hashes.
        String opaqueId() {
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                digest.update("client_id/".getBytes(StandardCharsets.UTF_8));
                byte[] bytes = digest.digest(hash);
                StringBuilder hex = new StringBuilder(16);
                for (int i = 0; i < 8; i++) {
                    hex.append(Character.forDigit((bytes[i] & 255) >>> 4, 16))
                            .append(Character.forDigit(bytes[i] & 15, 16));
                }
                return hex.toString();
            } catch (NoSuchAlgorithmException e) {
                throw new AssertionError(e);
            }
        }
    }

    Auth(Backend backend, EventLog events, LongSupplier clock, SecureRandom random) {
        this.backend = backend;
        this.events = events;
        this.clock = clock;
        this.random = random;
    }

    static Auth fromJson(String json, Backend backend, EventLog events, LongSupplier clock, SecureRandom random) {
        Auth auth = new Auth(backend, events, clock, random);
        if (json == null) return auth;
        Map<String, Object> saved = Json.parse(json);
        auth.lockedUntil = ((Number) saved.get("locked_until")).longValue();
        auth.restore((List<?>) saved.get("clients"), false);
        if (saved.containsKey("companions")) {
            // A broken phone section must neither promote its tokens nor lock out legacy clients.
            int legacy = auth.clients.size();
            try {
                auth.restore((List<?>) saved.get("companions"), true);
            } catch (IllegalArgumentException | ClassCastException | NullPointerException | Api.Failure invalid) {
                auth.clients.subList(legacy, auth.clients.size()).clear();
            }
        }
        Object rawNonces = saved.get("consumed_bootstrap_nonces");
        if (rawNonces instanceof List<?>) {
            for (Object item : (List<?>) rawNonces) {
                if (item instanceof String && ((String) item).matches("[0-9a-f]{32}")) {
                    auth.recordConsumedNonce((String) item);
                }
            }
        }
        return auth;
    }

    private void restore(List<?> rows, boolean phone) {
        for (Object item : rows) {
            Map<?, ?> row = (Map<?, ?>) item;
            Role role = Role.requested(row);
            if (phone != (role != Role.ADMIN)) throw new IllegalArgumentException("invalid credential role");
            String hex = (String) row.get("hash");
            if (!hex.matches("[0-9a-f]{64}") || clients.size() == 16)
                throw new IllegalArgumentException("invalid credential store");
            byte[] hash = new byte[32];
            for (int i = 0; i < 32; i++) hash[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
            clients.add(new Client(hash, clientName(row.get("client")),
                    ((Number) row.get("created")).longValue(), ((Number) row.get("last_used")).longValue(), role));
        }
    }

    synchronized String toJson() {
        List<Object> rows = new ArrayList<>(), phones = new ArrayList<>();
        for (Client client : clients) {
            Map<String, Object> row = client.fields();
            StringBuilder hex = new StringBuilder(64);
            for (byte b : client.hash) {
                hex.append(Character.forDigit((b & 255) >>> 4, 16)).append(Character.forDigit(b & 15, 16));
            }
            row.put("hash", hex.toString());
            (client.role == Role.ADMIN ? rows : phones).add(row);
        }
        // Pre-0.9 builds read "clients" as all-powerful. They must never see a phone credential.
        Map<String,Object> saved = Json.fields("clients", rows, "locked_until", lockedUntil);
        if (!phones.isEmpty()) saved.put("companions", phones);
        if (!consumedBootstrapNonces.isEmpty()) {
            saved.put("consumed_bootstrap_nonces", new ArrayList<>(consumedBootstrapNonces));
        }
        return Json.stringify(saved);
    }

    private static String clientName(Object input) {
        String name = input instanceof String ? ((String) input).trim() : "";
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 64) throw new Api.Failure(400, "bad client");
        return name;
    }

    synchronized void startNetwork(Object client) {
        startNetwork(client, Role.ADMIN);
    }

    synchronized void startNetwork(Object client, Role role) {
        start(clientName(client), role);
    }

    synchronized String startTv() {
        start(null, Role.ADMIN);
        return code; // Only for the settings activity in this process.
    }

    private void start(String name, Role role) {
        checkOpen();
        expire();
        if (!backend.pairingAllowed()) throw new Api.Failure(403, "pairing disabled");
        checkCapacity();
        // A code started on the TV comes first, so a client can finish pairing without the overlay (Fire TV).
        if (code != null) throw new Api.Failure(409, "pairing in progress");
        if (name != null && !backend.screenOn()) throw new Api.Failure(409, "screen off");
        if (name != null && !backend.overlayAllowed()) throw new Api.Failure(409, "overlay not allowed");
        if (clock.getAsLong() < lockedUntil) throw new Api.Failure(429, "try later");
        String next = String.format(Locale.ROOT, "%06d", random.nextInt(1000000));
        if (name != null && !backend.showPairingCode(name, next, LIFETIME, role))
            throw new Api.Failure(409, "overlay not allowed");
        pairedName = null;
        code = next;
        boundName = name;
        boundRole = role;
        expires = clock.getAsLong() + LIFETIME * 1000L;
        expired = false;
    }

    synchronized String finish(Object client, Object submitted) {
        return finish(client, submitted, Role.ADMIN);
    }

    synchronized String finish(Object client, Object submitted, Role role) {
        checkOpen();
        String name = clientName(client);
        expire();
        if (expired) {
            expired = false;
            throw new Api.Failure(410, "pairing expired");
        }
        if (code == null) throw new Api.Failure(404, "no pairing");
        checkCapacity();
        if (boundRole != role || !code.equals(submitted) || boundName != null && !boundName.equals(name)) {
            if (++wrong >= 5) cancel();
            throw new Api.Failure(403, "wrong code");
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        long seconds = clock.getAsLong() / 1000;
        Client entry = new Client(hash(token, role), name, seconds, seconds, role);
        clients.add(entry);
        try {
            persist();
        } catch (RuntimeException e) {
            clients.remove(entry);
            throw e;
        }
        clear();
        wrong = 0;
        events.add("client.paired", Json.fields("client", name));
        pairedName = name;
        confirmationUntil = clock.getAsLong() + 5000;
        backend.showPaired(name);
        return token;
    }

    synchronized boolean armBootstrap(String hashHex, String nonceHex, int ttlSeconds, String boundClient) {
        if (closed || !clients.isEmpty()) return false;
        if (hashHex == null || !hashHex.matches("[0-9a-f]{64}")) return false;
        if (nonceHex == null || !nonceHex.matches("[0-9a-f]{32}")) return false;
        if (ttlSeconds < MIN_BOOTSTRAP_TTL || ttlSeconds > MAX_BOOTSTRAP_TTL) return false;
        String trimmedClient = null;
        if (boundClient != null) {
            trimmedClient = boundClient.trim();
            if (trimmedClient.isEmpty() || trimmedClient.codePointCount(0, trimmedClient.length()) > 64) return false;
        }
        if (consumedBootstrapNonces.contains(nonceHex)) {
            clearBootstrap();
            bootstrapExpired = true;
            return false;
        }
        bootstrapHash = parseHex32(hashHex);
        bootstrapNonce = nonceHex;
        bootstrapClient = trimmedClient;
        bootstrapDeadlineMs = clock.getAsLong() + ttlSeconds * 1000L;
        bootstrapExpired = false;
        return true;
    }

    synchronized Map<String, Object> createInvite(Client requester, Object roleObj, Object clientObj, Object ttlObj) {
        checkOpen();
        if (requester == null || !requester.role.canManage()) throw new Api.Failure(403, "access denied");
        Role role = Role.parseExplicit(roleObj);
        if (requester.role == Role.MANAGER && role == Role.ADMIN) throw new Api.Failure(403, "access denied");
        String bound = clientObj == null ? null : clientName(clientObj);
        int ttl = parseInviteTtl(ttlObj);
        if (!backend.pairingAllowed()) throw new Api.Failure(403, "pairing disabled");
        long now = clock.getAsLong();
        if (now < lockedUntil) throw new Api.Failure(429, "try later");
        checkCapacity();
        purgeExpiredInvites(now);
        if (invites.size() >= MAX_INVITES) throw new Api.Failure(409, "too many invites");

        String secret, inviteId;
        byte[] inviteHash;
        do {
            byte[] raw = new byte[32];
            random.nextBytes(raw);
            secret = "hi_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
            inviteHash = sha256("invite\0" + secret);
            inviteId = inviteOpaqueId(inviteHash);
        } while (hasInviteId(inviteId));

        invites.add(new Invite(inviteId, inviteHash, role, bound, requester.name, now + ttl * 1000L));
        events.add("client.invite_created", Json.fields("id", inviteId, "role", role.key, "by", requester.name, "expires_in", ttl));

        String certSha256 = backend.certSha256();
        if (certSha256 == null) certSha256 = "";
        String fingerprint = certSha256.length() >= 16 ? TlsIdentity.grouped(certSha256) : "";
        Map<String, Object> response = Json.fields(
                "ok", true,
                "id", inviteId,
                "invite", secret,
                "role", role.key,
                "expires_in", ttl,
                "cert_sha256", certSha256,
                "fingerprint", fingerprint);
        if (bound != null) response.put("client", bound);
        return response;
    }

    synchronized List<Map<String, Object>> listInvites() {
        checkOpen();
        long now = clock.getAsLong();
        purgeExpiredInvites(now);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Invite invite : invites) {
            long remainingMs = Math.max(0L, invite.expiresMs - now);
            int expiresIn = (int) ((remainingMs + 999L) / 1000L);
            Map<String, Object> row = Json.fields(
                    "id", invite.id,
                    "role", invite.role.key,
                    "created_by", invite.createdBy,
                    "expires_in", expiresIn);
            if (invite.boundClient != null) row.put("client", invite.boundClient);
            rows.add(row);
        }
        return rows;
    }

    synchronized int revokeAllInvites() {
        checkOpen();
        purgeExpiredInvites(clock.getAsLong());
        int revoked = invites.size();
        invites.clear();
        inviteExpired = false;
        return revoked;
    }

    synchronized boolean revokeInvite(String id) {
        checkOpen();
        purgeExpiredInvites(clock.getAsLong());
        if (id == null || !id.matches("[0-9a-f]{8}")) return false;
        for (int i = 0; i < invites.size(); i++) {
            if (invites.get(i).id.equals(id)) {
                invites.remove(i);
                return true;
            }
        }
        return false;
    }

    synchronized RedemptionResult redeemRemoteSecret(Object clientObj, Object secretObj, Object roleObj) {
        checkOpen();
        String name = clientName(clientObj);
        if (!(secretObj instanceof String) || !((String) secretObj).matches("h[bi]_[A-Za-z0-9_-]{43}")) {
            throw new Api.Failure(400, "bad secret");
        }
        String secret = (String) secretObj;
        Role requestedRole = roleObj == null ? null : Role.parseExplicit(roleObj);
        if (!backend.pairingAllowed()) throw new Api.Failure(403, "pairing disabled");
        long now = clock.getAsLong();
        if (now < lockedUntil) throw new Api.Failure(429, "try later");
        checkCapacity();

        if (secret.startsWith("hb_")) {
            if (!clients.isEmpty()) throw new Api.Failure(409, "already paired");
            expireBootstrap(now);
            if (bootstrapHash == null) {
                if (bootstrapExpired) {
                    bootstrapExpired = false;
                    throw new Api.Failure(410, "pairing expired");
                }
                throw new Api.Failure(404, "no pairing");
            }
            byte[] submittedHash = sha256("bootstrap\0" + secret);
            boolean hashMatch = MessageDigest.isEqual(bootstrapHash, submittedHash);
            if (!hashMatch || (requestedRole != null && requestedRole != Role.ADMIN)
                    || (bootstrapClient != null && !bootstrapClient.equals(name))) {
                if (++wrong >= 5) triggerLockout();
                throw new Api.Failure(403, "wrong secret");
            }

            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            long seconds = now / 1000;
            Client entry = new Client(hash(token, Role.ADMIN), name, seconds, seconds, Role.ADMIN);

            List<String> prevNonces = new ArrayList<>(consumedBootstrapNonces);
            byte[] prevHash = bootstrapHash;
            String prevNonce = bootstrapNonce;
            String prevClient = bootstrapClient;
            long prevDeadline = bootstrapDeadlineMs;

            clients.add(entry);
            recordConsumedNonce(bootstrapNonce);
            clearBootstrap();
            bootstrapExpired = false;
            try {
                persist();
            } catch (RuntimeException e) {
                clients.remove(entry);
                consumedBootstrapNonces.clear();
                consumedBootstrapNonces.addAll(prevNonces);
                bootstrapHash = prevHash;
                bootstrapNonce = prevNonce;
                bootstrapClient = prevClient;
                bootstrapDeadlineMs = prevDeadline;
                throw e;
            }
            wrong = 0;
            events.add("client.paired", Json.fields("client", name, "method", "bootstrap"));
            pairedName = name;
            confirmationUntil = now + 5000;
            backend.showPaired(name);
            return new RedemptionResult(token, Role.ADMIN, "bootstrap");
        }

        purgeExpiredInvites(now);
        if (invites.isEmpty()) {
            if (inviteExpired) {
                inviteExpired = false;
                throw new Api.Failure(410, "pairing expired");
            }
            throw new Api.Failure(404, "no pairing");
        }

        byte[] submittedHash = sha256("invite\0" + secret);
        Invite matched = null;
        int matchedIndex = -1;
        for (int i = 0; i < invites.size(); i++) {
            Invite invite = invites.get(i);
            if (MessageDigest.isEqual(invite.hash, submittedHash)) {
                matched = invite;
                matchedIndex = i;
            }
        }
        if (matched == null || (requestedRole != null && requestedRole != matched.role)
                || (matched.boundClient != null && !matched.boundClient.equals(name))) {
            if (++wrong >= 5) triggerLockout();
            throw new Api.Failure(403, "wrong secret");
        }

        invites.remove(matchedIndex);
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        long seconds = now / 1000;
        Client entry = new Client(hash(token, matched.role), name, seconds, seconds, matched.role);
        clients.add(entry);
        try {
            persist();
        } catch (RuntimeException e) {
            clients.remove(entry);
            invites.add(matchedIndex, matched);
            throw e;
        }
        wrong = 0;
        events.add("client.paired", Json.fields("client", name, "method", "invite", "role", matched.role.key));
        pairedName = name;
        confirmationUntil = now + 5000;
        backend.showPaired(name);
        return new RedemptionResult(token, matched.role, "invite");
    }

    private static int parseInviteTtl(Object ttlObj) {
        if (ttlObj == null) return DEFAULT_INVITE_TTL;
        if (!(ttlObj instanceof Number)) throw new Api.Failure(400, "bad request");
        double d = ((Number) ttlObj).doubleValue();
        if (!Double.isFinite(d) || d != Math.floor(d) || d < MIN_BOOTSTRAP_TTL || d > MAX_BOOTSTRAP_TTL) {
            throw new Api.Failure(400, "bad request");
        }
        return (int) d;
    }

    private void recordConsumedNonce(String nonce) {
        if (consumedBootstrapNonces.contains(nonce)) return;
        consumedBootstrapNonces.add(nonce);
        while (consumedBootstrapNonces.size() > MAX_CONSUMED_NONCES) {
            consumedBootstrapNonces.remove(0);
        }
    }

    private void clearBootstrap() {
        bootstrapHash = null;
        bootstrapNonce = null;
        bootstrapClient = null;
        bootstrapDeadlineMs = 0L;
    }

    private void expireBootstrap(long now) {
        if (bootstrapHash != null && (consumedBootstrapNonces.contains(bootstrapNonce) || now >= bootstrapDeadlineMs)) {
            clearBootstrap();
            bootstrapExpired = true;
        }
    }

    private boolean purgeExpiredInvites(long now) {
        boolean purged = false;
        for (int i = invites.size() - 1; i >= 0; i--) {
            if (now >= invites.get(i).expiresMs) {
                invites.remove(i);
                purged = true;
            }
        }
        if (purged) inviteExpired = true;
        return purged;
    }

    private boolean hasInviteId(String id) {
        for (Invite invite : invites) {
            if (invite.id.equals(id)) return true;
        }
        return false;
    }

    private static byte[] sha256(String input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static String inviteOpaqueId(byte[] inviteHash) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update("invite_id/".getBytes(StandardCharsets.UTF_8));
            byte[] bytes = digest.digest(inviteHash);
            StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                hex.append(Character.forDigit((bytes[i] & 255) >>> 4, 16))
                        .append(Character.forDigit(bytes[i] & 15, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static byte[] parseHex32(String hex) {
        byte[] bytes = new byte[32];
        for (int i = 0; i < 32; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return bytes;
    }

    private void triggerLockout() {
        clear();
        invites.clear();
        inviteExpired = false;
        wrong = 0;
        lockedUntil = clock.getAsLong() + LOCKOUT_MS;
        persist();
    }

    /** Pairing, revocation and lockout: in storage before the caller gets an answer, or it fails. */
    private void persist() {
        // The preferences keep a change in memory when its write fails. The next request saves what is true again.
        unsaved = true;
        backend.persistAuth(toJson());
        unsaved = false;
    }

    private void checkCapacity() {
        if (clients.size() >= MAX_CLIENTS) throw new Api.Failure(409, "too many clients");
    }

    private void checkOpen() {
        if (closed) throw new Api.Failure(503, "service stopped");
    }

    private void clear() {
        if (boundName != null) backend.hidePairingCode();
        code = boundName = null;
        boundRole = null;
    }

    synchronized void expire() {
        long now = clock.getAsLong();
        if (code != null && now >= expires) {
            clear();
            expired = true;
        }
        expireBootstrap(now);
        purgeExpiredInvites(now);
    }

    // Local settings UI only. Never include a code in the public client/status projections.
    synchronized String tvCode() {
        expire();
        return boundName == null ? code : null;
    }

    synchronized String pairedName() {
        return clock.getAsLong() < confirmationUntil ? pairedName : null;
    }

    synchronized boolean mayPublish(String id) {
        if (!closed) for (Client client : clients)
            if (client.role.canManage() && client.opaqueId().equals(id)) return true;
        return false;
    }

    synchronized List<Client> localClients() { return new ArrayList<>(clients); }
    synchronized boolean active(Client client) { return !closed && clients.contains(client); }

    synchronized void cancel() {
        expire();
        if (code == null) return;
        triggerLockout();
    }

    synchronized void close() {
        closed = true;
        clear();
        clearBootstrap();
        bootstrapExpired = false;
        invites.clear();
        inviteExpired = false;
    }

    private static byte[] hash(String token, Role role) {
        if (role != Role.ADMIN) token = role.key + "\0" + token;
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    synchronized Client authorize(String header) {
        checkOpen();
        if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            // Bind the role in the digest, including during storage migration.
            byte[][] hashes = new byte[Role.values().length][];
            String token = header.substring(7);
            for (Client entry : clients) {
                int index = entry.role.ordinal();
                if (hashes[index] == null) hashes[index] = hash(token, entry.role);
                if (MessageDigest.isEqual(entry.hash, hashes[index])) {
                    long now = clock.getAsLong() / 1000;
                    if (now > entry.lastUsed) entry.lastUsed = now;
                    if (unsaved || entry.lastUsed - entry.savedUsed >= SAVE_USED_S) {
                        backend.persistAuthLater(toJson());
                        for (Client each : clients) each.savedUsed = each.lastUsed;
                        unsaved = false;
                    }
                    return entry;
                }
            }
        }
        throw new Api.Failure(401, "unauthorized");
    }

    synchronized List<Map<String, Object>> clients() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Client entry : clients) result.add(entry.fields());
        return result;
    }

    synchronized List<Map<String, Object>> managedClients(Client requester) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Client entry : clients) {
            result.add(Json.fields(
                    "id", entry.opaqueId(),
                    "client", entry.name,
                    "role", entry.role.key,
                    "created", entry.created,
                    "last_used", entry.lastUsed,
                    "self", entry == requester));
        }
        return result;
    }

    synchronized boolean removeById(String opaqueId) {
        checkOpen();
        for (Client entry : clients) {
            if (entry.opaqueId().equals(opaqueId)) {
                remove(entry);
                return true;
            }
        }
        return false;
    }

    synchronized void remove(Client entry) {
        checkOpen();
        int index = clients.indexOf(entry);
        if (index < 0) return;
        clients.remove(index);
        try {
            persist();
        } catch (RuntimeException e) {
            clients.add(index, entry);
            throw e;
        }
        if (clients.isEmpty()) {
            invites.clear();
            inviteExpired = false;
        }
        events.add("client.removed", Json.fields("client", entry.name));
        java.util.function.Consumer<String> removed = onRemoved;
        if (removed != null) removed.accept(entry.opaqueId());
    }
}
