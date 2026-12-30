package co.tbrkr.herald;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Herald Anywhere envelope cryptography, payload parsing, card-ending rules, and pass/ticket rules.
 * Pure Java with no Android dependencies so JVM tests verify every fixture vector directly.
 */
final class AwaySeal {
    static final int WINDOW = 64;
    static final int MOST = 1000;
    static final int WAITING = 20;
    static final int PLAIN_LIMIT = 2048;
    static final int MAX_BODY_DEPTH = 8;
    static final long DAY = 24L * 3600L;
    static final long MAX_SAFE_INT = (1L << 53) - 1;
    static final int BLOCK = 256;
    static final int NONCE_LEN = 12;
    private static final int TAG_LEN = 16;
    private static final int TAG_BITS = 128;
    private static final String HEX = "0123456789abcdef";

    static final List<String> STATES = List.of(
            "waiting", "shown", "answered", "dismissed", "timed_out", "taken_back", "refused", "expired");
    private static final Set<String> CARD_FIELDS = Set.of(
            "title", "message", "buttons", "duration", "look", "category");
    private static final Set<String> AGAIN = Set.of(
            "expired", "screen_off", "wait_expired", "no_safe_slot", "too many cards");
    private static final SecureRandom RANDOM = new SecureRandom();

    private AwaySeal() {}

    static final class UpMessage {
        final String id;
        final long seq;
        final long exp;
        final String method;
        final String path;
        final Map<String, Object> body;
        final String cancelId;
        final long cancelSeq;

        private UpMessage(String id, long seq, long exp, String method, String path, Map<String, Object> body,
                          String cancelId, long cancelSeq) {
            this.id = id;
            this.seq = seq;
            this.exp = exp;
            this.method = method;
            this.path = path;
            this.body = body;
            this.cancelId = cancelId;
            this.cancelSeq = cancelSeq;
        }

        boolean isCancel() { return cancelId != null; }
    }

    static final class DownAnswer {
        final long seq;
        final String ref;
        final String state;
        final String reply;
        final String reason;
        final String tv;

        DownAnswer(long seq, String ref, String state, String reply, String reason, String tv) {
            this.seq = seq;
            this.ref = ref;
            this.state = state;
            this.reply = reply;
            this.reason = reason;
            this.tv = tv;
        }
    }

    static final class Ending {
        final String state;
        final String reason;

        Ending(String state, String reason) {
            this.state = state;
            this.reason = reason;
        }
    }

    static final class Plan {
        final String sub;
        final long iat;
        final long end;

        Plan(String sub, long iat, long end) {
            this.sub = sub;
            this.iat = iat;
            this.end = end;
        }
    }

    static final class PassClaims {
        final String env;
        final String sub;
        final String plan;
        final long paid;
        final long iat;
        final long exp;

        PassClaims(String env, String sub, String plan, long paid, long iat, long exp) {
            this.env = env;
            this.sub = sub;
            this.plan = plan;
            this.paid = paid;
            this.iat = iat;
            this.exp = exp;
        }

        Plan toPlan() { return new Plan(sub, iat, exp); }
    }

    // ---- Base64url and hashes

    static byte[] fromBase64Url(String text) {
        if (text == null) throw new IllegalArgumentException("base64url");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) throw new IllegalArgumentException("base64url");
        }
        final byte[] raw;
        try {
            raw = Base64.getUrlDecoder().decode(text);
        } catch (IllegalArgumentException bad) {
            throw new IllegalArgumentException("base64url", bad);
        }
        if (!toBase64Url(raw).equals(text)) throw new IllegalArgumentException("base64url");
        return raw;
    }

    static String toBase64Url(byte[] raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    static String hashOf(String b64url) {
        return toBase64Url(sha256(fromBase64Url(b64url)));
    }

    static byte[] sha256(byte[] raw) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(raw);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static String randomBase64Url(int bytes) {
        byte[] raw = new byte[bytes];
        RANDOM.nextBytes(raw);
        return toBase64Url(raw);
    }

    // ---- Padding and AES-256-GCM envelope

    static byte[] pad(String json) {
        byte[] text = json.getBytes(StandardCharsets.UTF_8);
        int blocks = (text.length + 1 + BLOCK - 1) / BLOCK;
        byte[] out = new byte[blocks * BLOCK];
        System.arraycopy(text, 0, out, 0, text.length);
        out[text.length] = (byte) 0x80;
        return out;
    }

    static String unpad(byte[] plain) {
        if (plain == null || plain.length == 0 || plain.length % BLOCK != 0) {
            throw new IllegalArgumentException("padding");
        }
        int i = plain.length - 1;
        while (i >= 0 && plain[i] == 0) i--;
        if (i < plain.length - BLOCK || plain[i] != (byte) 0x80) {
            throw new IllegalArgumentException("padding");
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(plain, 0, i)).toString();
        } catch (CharacterCodingException bad) {
            throw new IllegalArgumentException("utf8", bad);
        }
    }

    private static byte[] workingKey(byte[] key, String dir) throws GeneralSecurityException {
        if (key == null || key.length != 32) throw new IllegalArgumentException("key");
        final String label;
        if ("up".equals(dir)) label = "herald-away-v1 phone->tv";
        else if ("down".equals(dir)) label = "herald-away-v1 tv->phone";
        else throw new IllegalArgumentException("dir");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(label.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] boundData(String boxId, String link, String dir) {
        if (boxId == null || link == null) throw new IllegalArgumentException("bound");
        return ("herald-away-v1|" + dir + "|" + boxId + "|" + link).getBytes(StandardCharsets.UTF_8);
    }

    static String seal(byte[] key, String boxId, String link, String dir, String json) {
        byte[] nonce = new byte[NONCE_LEN];
        RANDOM.nextBytes(nonce);
        return seal(key, boxId, link, dir, json, nonce);
    }

    static String seal(byte[] key, String boxId, String link, String dir, String json, byte[] nonce) {
        if (nonce == null || nonce.length != NONCE_LEN) throw new IllegalArgumentException("nonce");
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(workingKey(key, dir), "AES"),
                    new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(boundData(boxId, link, dir));
            byte[] cipherAndTag = cipher.doFinal(pad(json));
            byte[] all = new byte[NONCE_LEN + cipherAndTag.length];
            System.arraycopy(nonce, 0, all, 0, NONCE_LEN);
            System.arraycopy(cipherAndTag, 0, all, NONCE_LEN, cipherAndTag.length);
            return toBase64Url(all);
        } catch (GeneralSecurityException failed) {
            throw new IllegalArgumentException("seal", failed);
        }
    }

    static String open(byte[] key, String boxId, String link, String dir, String sealed) {
        byte[] all = fromBase64Url(sealed);
        if (all.length < NONCE_LEN + BLOCK + TAG_LEN) throw new IllegalArgumentException("too short");
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(workingKey(key, dir), "AES"),
                    new GCMParameterSpec(TAG_BITS, all, 0, NONCE_LEN));
            cipher.updateAAD(boundData(boxId, link, dir));
            byte[] plain = cipher.doFinal(all, NONCE_LEN, all.length - NONCE_LEN);
            return unpad(plain);
        } catch (GeneralSecurityException failed) {
            throw new IllegalArgumentException("seal", failed);
        }
    }

    // ---- Payload validation and serialization

    static boolean isId(Object value) {
        if (!(value instanceof String)) return false;
        String s = (String) value;
        if (s.length() != 32) return false;
        for (int i = 0; i < 32; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    static long positiveSafeInt(Object value) {
        if (!(value instanceof Number)) return -1;
        double d = ((Number) value).doubleValue();
        if (!Double.isFinite(d) || d < 1.0 || d > (double) MAX_SAFE_INT || Math.floor(d) != d) return -1;
        return (long) d;
    }

    private static boolean hasExactKeys(Map<String, Object> map, String... keys) {
        if (map == null || map.size() != keys.length) return false;
        for (String key : keys) {
            if (!map.containsKey(key)) return false;
        }
        return true;
    }

    private static Map<String, Object> parseObject(String json) {
        try {
            return Json.parse(json);
        } catch (IllegalArgumentException bad) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    static UpMessage parseUp(String json) {
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length > PLAIN_LIMIT) return null;
        Map<String, Object> m = parseObject(json);
        if (m == null) return null;
        if (hasExactKeys(m, "id", "exp", "cancel")) {
            if (!isId(m.get("id"))) return null;
            long exp = positiveSafeInt(m.get("exp"));
            if (exp < 0) return null;
            Object cObj = m.get("cancel");
            if (!(cObj instanceof Map)) return null;
            Map<String, Object> cancel = (Map<String, Object>) cObj;
            if (!hasExactKeys(cancel, "id", "seq") || !isId(cancel.get("id"))) return null;
            long cSeq = positiveSafeInt(cancel.get("seq"));
            if (cSeq < 0) return null;
            return new UpMessage((String) m.get("id"), 0, exp, null, null, null, (String) cancel.get("id"), cSeq);
        }
        if (hasExactKeys(m, "id", "seq", "exp", "req")) {
            if (!isId(m.get("id"))) return null;
            long seq = positiveSafeInt(m.get("seq"));
            long exp = positiveSafeInt(m.get("exp"));
            if (seq < 0 || exp < 0) return null;
            Object rObj = m.get("req");
            if (!(rObj instanceof Map)) return null;
            Map<String, Object> req = (Map<String, Object>) rObj;
            if (!hasExactKeys(req, "method", "path", "body")) return null;
            Object method = req.get("method");
            Object path = req.get("path");
            Object body = req.get("body");
            if (!(method instanceof String) || !(path instanceof String) || !(body instanceof Map)) return null;
            return new UpMessage((String) m.get("id"), seq, exp, (String) method, (String) path,
                    (Map<String, Object>) body, null, 0);
        }
        return null;
    }

    static DownAnswer parseDown(String json) {
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length > PLAIN_LIMIT) return null;
        Map<String, Object> a = parseObject(json);
        if (a == null || !hasExactKeys(a, "seq", "ref", "state", "reply", "reason", "tv")) return null;
        long seq = positiveSafeInt(a.get("seq"));
        if (seq < 0 || !isId(a.get("ref"))) return null;
        Object stateObj = a.get("state");
        if (!(stateObj instanceof String) || !STATES.contains(stateObj)) return null;
        String state = (String) stateObj;
        Object reply = a.get("reply");
        if ("answered".equals(state) ? !(reply instanceof String) : reply != null) return null;
        Object reason = a.get("reason");
        if (reason != null && !(reason instanceof String)) return null;
        Object tv = a.get("tv");
        if (!(tv instanceof String)) return null;
        return new DownAnswer(seq, (String) a.get("ref"), state, (String) reply, (String) reason, (String) tv);
    }

    static String stringifyDown(long seq, String ref, String state, String reply, String reason, String tv) {
        StringBuilder out = new StringBuilder(128);
        out.append("{\"seq\":").append(seq)
                .append(",\"ref\":").append(quoteUtf8(ref))
                .append(",\"state\":").append(quoteUtf8(state))
                .append(",\"reply\":").append(reply == null ? "null" : quoteUtf8(reply))
                .append(",\"reason\":").append(reason == null ? "null" : quoteUtf8(truncate100(reason)))
                .append(",\"tv\":").append(quoteUtf8(truncate100(tv == null ? "" : tv)))
                .append('}');
        return out.toString();
    }

    static String truncate100(String text) {
        if (text == null || text.length() <= 100) return text;
        int end = 100;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end);
    }

    /** Replaces any unpaired UTF-16 surrogate with U+FFFD so UTF-8 encoding is lossless and uniform. */
    static String wholeText(String s) {
        if (s == null) return null;
        StringBuilder b = null;
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(s.charAt(i + 1))) {
                i++;
                continue;
            }
            if (!Character.isSurrogate(c)) continue;
            if (b == null) b = new StringBuilder(s);
            b.setCharAt(i, '\uFFFD');
        }
        return b == null ? s : b.toString();
    }

    private static String quoteUtf8(String s) {
        s = wholeText(s);
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\b': b.append("\\b"); break;
                case '\f': b.append("\\f"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        b.append("\\u00").append(HEX.charAt((c >> 4) & 15)).append(HEX.charAt(c & 15));
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.append('"').toString();
    }

    // ---- Policy rules

    /** True when value has at most [levels] nested JSON objects/lists (counting a container itself as 1). */
    static boolean notDeeperThan(Object value, int levels) {
        if (value instanceof Map) {
            if (levels <= 0) return false;
            for (Object v : ((Map<?, ?>) value).values()) {
                if (!notDeeperThan(v, levels - 1)) return false;
            }
            return true;
        }
        if (value instanceof List) {
            if (levels <= 0) return false;
            for (Object v : (List<?>) value) {
                if (!notDeeperThan(v, levels - 1)) return false;
            }
            return true;
        }
        return true;
    }

    static boolean allowed(String method, String path, Map<String, Object> body) {
        return "POST".equals(method) && "/v1/companion/cards".equals(path)
                && body != null && CARD_FIELDS.containsAll(body.keySet())
                && notDeeperThan(body, MAX_BODY_DEPTH);
    }

    static boolean isFinal(String state) {
        return state != null && STATES.indexOf(state) > 1;
    }

    static boolean pushes(String state) {
        return isFinal(state) && !"dismissed".equals(state);
    }

    static Ending ending(String reason, boolean shown) {
        if ("button".equals(reason)) return new Ending("answered", null);
        if (!shown && AGAIN.contains(reason)) return new Ending("waiting", null);
        if (!shown) {
            return "message_expired".equals(reason)
                    ? new Ending("expired", null)
                    : new Ending("refused", reason);
        }
        if ("dismissed".equals(reason)) return new Ending("dismissed", null);
        if ("expired".equals(reason) || "capped".equals(reason)) return new Ending("timed_out", null);
        if ("screen_off".equals(reason) || "restart".equals(reason)) return new Ending("timed_out", reason);
        return new Ending("dismissed", reason);
    }

    // ---- Pass and ticket validation

    static final int MAX_PASS_CHARS = 1024;
    static final int MAX_TICKET_CHARS = 4096;
    static final int MAX_PASS_BODY_BYTES = 8192;
    static final int MAX_PASS_FRAME_BYTES = 8192;

    static boolean passCounts(Plan stored, Plan next, long now) {
        if (next == null || next.end <= now) return false;
        if (stored == null) return true;
        if (stored.sub.equals(next.sub)) return next.iat > stored.iat;
        return next.end > stored.end;
    }

    static boolean passFrameFits(String rawPass, String rawTicket) {
        if (rawPass == null || rawTicket == null) return false;
        if (rawPass.length() > MAX_PASS_CHARS || rawTicket.length() > MAX_TICKET_CHARS) return false;
        String frame = Json.stringify(Json.fields("t", "pass", "pass", rawPass, "ticket", rawTicket));
        return frame.getBytes(StandardCharsets.UTF_8).length <= MAX_PASS_FRAME_BYTES;
    }

    static PassClaims parsePass(String raw) {
        if (raw == null || !raw.startsWith("HRAP1.") || raw.length() > MAX_PASS_CHARS) return null;
        int second = raw.indexOf('.', 6);
        if (second <= 6 || raw.indexOf('.', second + 1) >= 0) return null;
        String payloadPart = raw.substring(6, second);
        String sigPart = raw.substring(second + 1);
        final byte[] payloadBytes;
        final byte[] sigBytes;
        try {
            payloadBytes = fromBase64Url(payloadPart);
            sigBytes = fromBase64Url(sigPart);
        } catch (IllegalArgumentException bad) {
            return null;
        }
        if (payloadBytes.length == 0 || sigBytes.length < 8 || sigBytes.length > 128) return null;
        final String json;
        try {
            json = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(payloadBytes)).toString();
        } catch (CharacterCodingException bad) {
            return null;
        }
        Map<String, Object> m = parseObject(json);
        if (m == null) return null;
        if (positiveSafeInt(m.get("v")) != 1) return null;
        Object env = m.get("env");
        if (!"prod".equals(env) && !"test".equals(env)) return null;
        if (!isId(m.get("sub"))) return null;
        Object plan = m.get("plan");
        if (!"monthly".equals(plan) && !"yearly".equals(plan)) return null;
        long paid = positiveSafeInt(m.get("paid"));
        long iat = positiveSafeInt(m.get("iat"));
        long exp = positiveSafeInt(m.get("exp"));
        if (paid < 0 || iat < 0 || exp < 0 || exp <= iat) return null;
        return new PassClaims((String) env, (String) m.get("sub"), (String) plan, paid, iat, exp);
    }

    static boolean validTicket(String raw) {
        if (raw == null || !raw.startsWith("HRAH1.") || raw.length() > MAX_TICKET_CHARS) return false;
        String body = raw.substring(6);
        if (body.isEmpty() || body.indexOf('.') >= 0) return false;
        try {
            byte[] decoded = fromBase64Url(body);
            return decoded.length >= NONCE_LEN + TAG_LEN;
        } catch (IllegalArgumentException bad) {
            return false;
        }
    }

    /** True when linkId is strictly 11 canonical base64url chars (8 raw bytes). */
    static boolean validLinkId(String linkId) {
        if (linkId == null || linkId.length() != 11) return false;
        try {
            return fromBase64Url(linkId).length == 8;
        } catch (IllegalArgumentException bad) {
            return false;
        }
    }

    /** True when box is strictly `<ownBoxId>.<22 canonical base64url chars>` (16-byte tag). */
    static boolean validBox(String ownBoxId, String box) {
        if (ownBoxId == null || ownBoxId.isEmpty() || box == null) return false;
        if (box.length() != ownBoxId.length() + 1 + 22) return false;
        if (!box.startsWith(ownBoxId) || box.charAt(ownBoxId.length()) != '.') return false;
        String tag = box.substring(ownBoxId.length() + 1);
        try {
            return fromBase64Url(tag).length == 16;
        } catch (IllegalArgumentException bad) {
            return false;
        }
    }
}
