package co.tbrkr.herald;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Built-in Herald Anywhere pass-signing public keys and server-to-key policy.
 * Pure Java with no Android dependencies.
 */
final class AwayKeys {
    static final String PROD_HOST = "anywhere.tbrkr.co";
    static final String STAGING_HOST = "anywhere-staging.tbrkr.co";

    static final String PROD_KEY_1_SPKI =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE6blUsdrQb93RN1E4Mt7s0b4qtZEr+wjmbH5IyPSauZHEff4ND+pcVTsrHCbntkifUUdtaBYxwHcE/hGsvt8c9A==";
    static final String PROD_KEY_2_SPKI =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEDlhMAflSys4KOywxEMrOEI/qWYrG8Qf9MpMXPHFnvOJHGPvoLs2P4R4stZrA/st/raQcbJvnsY/2x7UDo6SHJQ==";
    static final String STAGING_KEY_1_SPKI =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEaippMgV9nSmgSIancBkOYKA8zcF+1aXTz9lDvHZ8QCNEqUY9FdxO3cFioWj4ZaM4mZ5JOtxDKIrsParHkV5uTA==";

    private static final List<PublicKey> PROD_KEYS = Collections.unmodifiableList(
            List.of(parsePublicKey(PROD_KEY_1_SPKI), parsePublicKey(PROD_KEY_2_SPKI)));
    private static final List<PublicKey> STAGING_KEYS = Collections.unmodifiableList(
            List.of(parsePublicKey(STAGING_KEY_1_SPKI)));

    /** Trust policy for one server address: expected env and allowed signing keys. */
    static final class Trust {
        static final Trust DENY = new Trust(null, List.of(), true);
        static final Trust FORM_ONLY = new Trust(null, List.of(), false);

        final String expectedEnv;
        final List<PublicKey> keys;
        final boolean denied;

        private Trust(String expectedEnv, List<PublicKey> keys, boolean denied) {
            this.expectedEnv = expectedEnv;
            this.keys = keys;
            this.denied = denied;
        }

        static Trust requiring(String expectedEnv, List<PublicKey> keys) {
            if (expectedEnv == null || keys == null || keys.isEmpty()) return DENY;
            return new Trust(expectedEnv, Collections.unmodifiableList(new ArrayList<>(keys)), false);
        }
    }

    private AwayKeys() {}

    static ECPublicKey parsePublicKey(String spkiBase64) {
        try {
            byte[] der = Base64.getDecoder().decode(spkiBase64);
            PublicKey key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der));
            if (!(key instanceof ECPublicKey)) throw new IllegalArgumentException("not EC key");
            ECPublicKey ec = (ECPublicKey) key;
            if (ec.getParams().getCurve().getField().getFieldSize() != 256) {
                throw new IllegalArgumentException("not P-256 key");
            }
            return ec;
        } catch (GeneralSecurityException | IllegalArgumentException bad) {
            throw new IllegalStateException("bad built-in Away key", bad);
        }
    }

    /**
     * Returns the expected pass env and list of signing keys for a relay server URL.
     * Production and staging hosts are matched strictly after URL parsing (lowercased,
     * trailing DNS dots stripped) so case or port variations cannot bypass verification.
     * Other hosts (stub relay, self-hosted) have no built-in key and check form only.
     */
    static Trust forServer(String serverUrl) {
        if (serverUrl == null || serverUrl.isEmpty()) return Trust.DENY;
        final URI uri;
        try {
            uri = URI.create(serverUrl);
        } catch (IllegalArgumentException bad) {
            return Trust.DENY;
        }
        String host = uri.getHost();
        if (host == null || host.isEmpty()) return Trust.DENY;
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        host = host.toLowerCase(Locale.ROOT);
        if (PROD_HOST.equals(host)) return Trust.requiring("prod", PROD_KEYS);
        if (STAGING_HOST.equals(host)) return Trust.requiring("test", STAGING_KEYS);
        return Trust.FORM_ONLY;
    }

    /**
     * Validates a pass's form, env, and ECDSA P-256 SHA-256 DER signature against the server policy.
     * Never throws on malformed input or broken DER: returns null when invalid.
     */
    static AwaySeal.PassClaims verifyPass(String rawPass, Trust trust) {
        if (trust == null || trust.denied) return null;
        AwaySeal.PassClaims claims = AwaySeal.parsePass(rawPass);
        if (claims == null) return null;
        if (trust.keys.isEmpty()) return claims;
        if (trust.expectedEnv == null || !trust.expectedEnv.equals(claims.env)) return null;
        int secondDot = rawPass.indexOf('.', 6);
        if (secondDot <= 6) return null;
        final byte[] signed = rawPass.substring(0, secondDot).getBytes(StandardCharsets.US_ASCII);
        final byte[] derSig;
        try {
            derSig = AwaySeal.fromBase64Url(rawPass.substring(secondDot + 1));
        } catch (IllegalArgumentException bad) {
            return null;
        }
        for (PublicKey key : trust.keys) {
            try {
                Signature sig = Signature.getInstance("SHA256withECDSA");
                sig.initVerify(key);
                sig.update(signed);
                if (sig.verify(derSig)) return claims;
            } catch (GeneralSecurityException | RuntimeException ignored) {
                // Broken DER or non-matching key: treat as invalid.
            }
        }
        return null;
    }
}
