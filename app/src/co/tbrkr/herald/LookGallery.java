package co.tbrkr.herald;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.HttpsURLConnection;

/**
 * Reads one shared Look from Herald's theme gallery by its short code, so a phone can stay on the local network.
 * It runs only when a paired phone asks. The request carries the theme code and nothing about the TV or the phone.
 */
final class LookGallery {
    static final int CONNECT_MS = 5000, READ_MS = 8000, TOTAL_MS = 15000, MAX_BYTES = 32768;

    /** Opens the connection for a gallery path. JVM tests point this at a loopback server. */
    interface Opener { HttpURLConnection open(String path) throws IOException; }

    private final Opener opener;

    LookGallery() {
        // The cast fails closed should the base address ever stop being HTTPS.
        this(path -> (HttpsURLConnection) new URL(Entitlements.PRO_BASE_URL + path).openConnection());
    }

    LookGallery(Opener opener) { this.opener = opener; }

    /** The same rules as themeCode() in the website's theme-seeds.mjs, so every place accepts the same typing. */
    static String code(Object value) {
        if (!(value instanceof String) || ((String) value).length() > 64) throw CardSpec.bad("code");
        String s = ((String) value).replaceAll("^[\\s\\x0B\\uFEFF\\p{Z}]+|[\\s\\x0B\\uFEFF\\p{Z}]+$", "")
                .toUpperCase(Locale.ROOT).replaceAll("[ -]", "");
        if (!s.matches("HT[A-HJ-NP-Z2-9]{8}")) throw CardSpec.bad("code");
        return "HT-" + s.substring(2, 6) + "-" + s.substring(6);
    }

    /** Answers {"code": ...} with a Look this TV accepts, in the form POST /v1/companion/looks takes. */
    Map<String, Object> resolve(Map<String, Object> doc) {
        Companion.allow(doc, "code");
        String code = code(doc.get("code"));
        Object design = theme(code).get("design");
        Look look;
        try {
            look = PhoneLooks.parse(Settings.object(design, "design"));
        } catch (Api.Failure | Settings.Invalid other) {
            throw new Api.Failure(400, "not a notification look");
        }
        return Json.fields("ok", true, "code", code,
                "look", Json.fields("v", 1, "kind", "look", "name", look.name, "style", look.style));
    }

    private Map<?, ?> theme(String code) {
        HttpURLConnection connection = null;
        try {
            long end = System.nanoTime() + TOTAL_MS * 1_000_000L;
            connection = opener.open("/v1/themes/" + code);
            connection.setConnectTimeout(CONNECT_MS);
            connection.setReadTimeout(READ_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "application/json");
            // Android's default names the TV's model and build.
            connection.setRequestProperty("User-Agent", "Herald");
            int status = connection.getResponseCode();
            if (status == 404) throw new Api.Failure(404, "theme not found");
            if (status != 200) throw new IOException("gallery status");
            Object theme;
            try (InputStream in = connection.getInputStream()) {
                theme = Json.parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(read(in, end))).toString())
                        .get("theme");
            }
            if (!(theme instanceof Map) || !code.equals(((Map<?, ?>) theme).get("code"))) throw new IOException("gallery reply");
            return (Map<?, ?>) theme;
        } catch (IOException | IllegalArgumentException unavailable) {
            throw new Api.Failure(502, "gallery unavailable");
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static byte[] read(InputStream in, long end) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] part = new byte[4096];
        int n;
        while ((n = in.read(part)) >= 0) {
            if (out.size() + n > MAX_BYTES || System.nanoTime() - end > 0) throw new IOException("gallery reply");
            out.write(part, 0, n);
        }
        return out.toByteArray();
    }
}
