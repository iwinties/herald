package co.tbrkr.herald;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Map;

/**
 * Offline ECDSA P-256 (SHA256withECDSA) license token verifier.
 *
 * <p>Token format: {@code HRLD1.<base64url(payloadJson)>.<base64url(derSignature)>}.
 * Signed payload bytes are the UTF-8 encoding of {@code "HRLD1." + payloadB64}.
 * Uses Android / JDK built-in JCA (API 26+) with zero external libraries and zero network calls.
 */
final class LicenseToken {
    static final String PREFIX = "HRLD1";
    static final int MAX_LENGTH = 1024;
    /** Embedded SPKI DER ECDSA P-256 public key for Herald Pro household licenses. */
    static final String PUBLIC_KEY_B64 =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEDAgu/EAef/gm11YMyorYBAPWqeLzyWVpQp+Na7n813mppKSiOgVOlgsOgriOieqKdTgvSIZe5DK1sYwVzsxzWA==";

    /**
     * 2027-01-01T00:00:00Z, the cutoff set before the public 0.9 launch. Every household token signed before it
     * (one-time Pro and Supporter alike) includes Companion Pro, checked offline and forever. A token signed later
     * includes it only with a signed {@code "companion": true} claim. Never move this: tokens are already issued.
     */
    static final long COMPANION_GRANDFATHER_CUTOFF = 1798761600L;

    private static final byte[] DEFAULT_PUBLIC_KEY = Base64.getDecoder().decode(PUBLIC_KEY_B64);

    static final class Claim {
        final String id;
        final String tier;
        final long issuedAt;
        final Long expiresAt;
        /** The signed claim only. Use {@link #hasCompanionPro()} to decide. */
        final boolean companion;
        final String rawToken;

        Claim(String id, String tier, long issuedAt, Long expiresAt, boolean companion, String rawToken) {
            this.id = id;
            this.tier = tier;
            this.issuedAt = issuedAt;
            this.expiresAt = expiresAt;
            this.companion = companion;
            this.rawToken = rawToken;
        }

        boolean isActive(long nowSeconds) {
            return expiresAt == null || nowSeconds < expiresAt;
        }

        /** Whether this license covers the phone app's Pro features as well as the TV and Home Assistant. */
        boolean hasCompanionPro() {
            return companion || issuedAt < COMPANION_GRANDFATHER_CUTOFF;
        }
    }

    static Claim verify(String rawToken) {
        return verify(rawToken, DEFAULT_PUBLIC_KEY, System.currentTimeMillis() / 1000L);
    }

    static Claim verify(String rawToken, byte[] spkiPublicKey, long nowSeconds) {
        if (rawToken == null) return null;
        String token = rawToken.trim();
        if (token.isEmpty() || token.length() > MAX_LENGTH) return null;
        int firstDot = token.indexOf('.');
        int secondDot = firstDot < 0 ? -1 : token.indexOf('.', firstDot + 1);
        if (firstDot <= 0 || secondDot <= firstDot + 1 || token.indexOf('.', secondDot + 1) >= 0) return null;
        if (!PREFIX.equals(token.substring(0, firstDot))) return null;
        String payloadB64 = token.substring(firstDot + 1, secondDot);
        String sigB64 = token.substring(secondDot + 1);
        if (!isCanonicalBase64Url(payloadB64) || !isCanonicalBase64Url(sigB64)) return null;

        byte[] payloadBytes;
        byte[] sigBytes;
        try {
            Base64.Decoder urlDec = Base64.getUrlDecoder();
            payloadBytes = urlDec.decode(payloadB64);
            sigBytes = urlDec.decode(sigB64);
        } catch (IllegalArgumentException badBase64) {
            return null;
        }
        if (payloadBytes.length == 0 || sigBytes.length < 8 || sigBytes.length > 128) return null;

        if (!verifySignature((PREFIX + "." + payloadB64).getBytes(StandardCharsets.UTF_8), sigBytes, spkiPublicKey)) {
            return null;
        }

        Map<String, Object> claims;
        try {
            claims = Json.parse(new String(payloadBytes, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException badJson) {
            return null;
        }
        Object version = claims.get("v");
        if (!(version instanceof Number) || ((Number) version).intValue() != 1) return null;
        Object tier = claims.get("tier");
        if (!"pro".equals(tier)) return null;
        Object id = claims.get("id");
        if (!(id instanceof String) || ((String) id).trim().isEmpty() || ((String) id).length() > 80) return null;
        Object iat = claims.get("iat");
        if (!(iat instanceof Number)) return null;
        // Offline Android TVs can boot without NTP sync, so do not reject iat > nowSeconds;
        // enforce a positive issuance timestamp and strict exclusive expiry (nowSeconds < exp).
        long issuedAt = ((Number) iat).longValue();
        if (issuedAt <= 0) return null;
        Long expiresAt = null;
        if (claims.containsKey("exp") && claims.get("exp") != null) {
            Object exp = claims.get("exp");
            if (!(exp instanceof Number)) return null;
            expiresAt = ((Number) exp).longValue();
            if (nowSeconds >= expiresAt) return null;
        }
        Object companion = claims.get("companion");
        if (companion != null && !(companion instanceof Boolean)) return null;
        return new Claim(((String) id).trim(), "pro", issuedAt, expiresAt, Boolean.TRUE.equals(companion), token);
    }

    private static boolean isCanonicalBase64Url(String s) {
        if (s.isEmpty() || (s.length() & 3) == 1) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    private static boolean verifySignature(byte[] signedData, byte[] derSignature, byte[] spkiPublicKey) {
        try {
            PublicKey pub = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spkiPublicKey));
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initVerify(pub);
            sig.update(signedData);
            return sig.verify(derSignature);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private LicenseToken() {}
}
