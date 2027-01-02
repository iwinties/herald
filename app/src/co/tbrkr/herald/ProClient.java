package co.tbrkr.herald;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Zero-dependency HTTPS client for Herald Pro activation (QR phone and Google Play) and explicit
 * About -> Update Herald -> Check for update lookups ({@code herald.tbrkr.co}).
 *
 * <p>Called only when the user explicitly asks for an activation code (Activate by phone on the
 * Herald Pro page, on a reminder or after picking a locked item) or clicks About -> Update Herald
 * -> Check for update, and by {@link PlayActivation} to exchange a Google Play purchase for a signed
 * license. Normal Herald operation makes zero other calls to this service.
 */
final class ProClient {
    static final int MAX_QR_URL_BYTES = 106;

    static final class HttpStatusException extends IOException {
        final int statusCode;

        HttpStatusException(int statusCode) {
            super("server returned HTTP " + statusCode);
            this.statusCode = statusCode;
        }
    }

    static final class StartResult {
        final String code;
        final String pollToken;
        final String url;
        final int expiresIn;
        final String price; // as the website shows it, such as "$5.99", or null if absent
        // The same code on a page that leads with Supporter Edition. Both null when it is not sold.
        final String supporterUrl, supporterPrice;

        StartResult(String code, String pollToken, String url, int expiresIn, String price,
                    String supporterUrl, String supporterPrice) {
            this.code = code;
            this.pollToken = pollToken;
            this.url = url;
            this.expiresIn = expiresIn;
            this.price = price;
            this.supporterUrl = supporterUrl;
            this.supporterPrice = supporterPrice;
        }
    }

    static final class PollResult {
        final String status; // "pending", "approved", "expired"
        final String token;  // non-null when status == "approved"
        final int expiresIn; // remaining seconds reported by server, or -1 if absent

        PollResult(String status, String token, int expiresIn) {
            this.status = status;
            this.token = token;
            this.expiresIn = expiresIn;
        }
    }

    static final class LatestRelease {
        final String version;
        final String releaseUrl;
        final String apkUrl;

        LatestRelease(String version, String releaseUrl, String apkUrl) {
            this.version = version;
            this.releaseUrl = releaseUrl;
            this.apkUrl = apkUrl;
        }
    }

    static LatestRelease fetchLatestRelease(String edition) throws IOException {
        Map<String, Object> res = request("GET", Entitlements.PRO_BASE_URL + "/v1/latest", null, null, 16384, false);
        return parseLatestRelease(res, edition);
    }

    static LatestRelease parseLatestRelease(Map<String, Object> res, String edition) throws IOException {
        Object verObj = res.get("version");
        Object relObj = res.get("release_url");
        String apkField = "remote_shortcut".equals(edition) ? "remote_shortcut_apk_url" : "standard_apk_url";
        Object apkObj = res.get(apkField);
        if (!(verObj instanceof String) || !(relObj instanceof String) || !(apkObj instanceof String)) {
            throw new IOException("Unexpected release response");
        }
        String ver = ((String) verObj).trim();
        String rel = ((String) relObj).trim();
        String apk = ((String) apkObj).trim();
        if (!ver.matches("\\d{1,4}\\.\\d{1,4}\\.\\d{1,4}")
                || !rel.startsWith("https://github.com/iwinties/herald/releases/")
                || !apk.startsWith("https://github.com/iwinties/herald/releases/")) {
            throw new IOException("Unexpected release response");
        }
        return new LatestRelease(ver, rel, apk);
    }

    /** Where a code request started. The website keeps a daily total per word (docs/PRIVACY.md). */
    static final String SCREEN_PRO_PAGE = "pro_page", SCREEN_REMINDER = "reminder", SCREEN_LIMIT = "limit";

    static String startBody(String deviceId, String platform, String screen) {
        return Json.stringify(Json.fields("device_id", deviceId == null ? "" : deviceId, "platform", platform,
                "screen", screen));
    }

    /**
     * {@code platform} is one of the names {@link UsageReporter#detectPlatform} returns,
     * {@code screen} one of the three SCREEN words.
     */
    static StartResult startDevice(String deviceId, String platform, String screen) throws IOException {
        Map<String, Object> res = request("POST", Entitlements.PRO_BASE_URL + "/v1/device/start",
                startBody(deviceId, platform, screen), null);
        return parseStartResult(res);
    }

    static StartResult parseStartResult(Map<String, Object> res) throws IOException {
        Object codeObj = res.get("code");
        Object pollObj = res.get("poll_token");
        Object urlObj = res.get("url");
        Object expObj = res.get("expires_in");
        if (!(codeObj instanceof String) || !(pollObj instanceof String) || !(urlObj instanceof String)) {
            throw new IOException("unexpected activation response");
        }
        String code = ((String) codeObj).trim();
        String pollToken = ((String) pollObj).trim();
        String url = ((String) urlObj).trim();
        if (!code.matches("[A-Z0-9]{4}-[A-Z0-9]{4}")) {
            throw new IOException("invalid activation code");
        }
        if (pollToken.length() < 16 || pollToken.length() > 128) {
            throw new IOException("invalid poll credential");
        }
        if (!validUrl(url)) throw new IOException("invalid activation URL");
        int expires = expObj instanceof Number ? ((Number) expObj).intValue() : 600;
        expires = Math.max(60, Math.min(1800, expires));
        Object supporterUrl = res.get("supporter_url");
        String supporterPrice = price(res.get("supporter_price"));
        boolean supporter = supporterPrice != null && supporterUrl instanceof String && validUrl((String) supporterUrl);
        return new StartResult(code, pollToken, url, expires, price(res.get("price")),
                supporter ? (String) supporterUrl : null, supporter ? supporterPrice : null);
    }

    private static boolean validUrl(String url) {
        return url.startsWith(Entitlements.PRO_BASE_URL + "/")
                && url.getBytes(StandardCharsets.UTF_8).length <= MAX_QR_URL_BYTES;
    }

    private static String price(Object value) {
        return value instanceof String && ((String) value).matches("\\$\\d{1,3}\\.\\d{2}") ? (String) value : null;
    }

    static PollResult pollDevice(String code, String pollToken) throws IOException {
        String q = URLEncoder.encode(code, "UTF-8");
        Map<String, Object> res = request(
                "GET",
                Entitlements.PRO_BASE_URL + "/v1/device/poll?code=" + q,
                null,
                pollToken,
                32768,
                true);
        return parsePollResult(res);
    }

    static PollResult parsePollResult(Map<String, Object> res) {
        Object st = res.get("status");
        if ("approved".equals(st) && res.get("token") instanceof String) {
            return new PollResult("approved", (String) res.get("token"), -1);
        }
        if ("expired".equals(st)) {
            return new PollResult("expired", null, 0);
        }
        int expiresIn = -1;
        if (res.get("expires_in") instanceof Number) {
            expiresIn = Math.max(0, Math.min(1800, ((Number) res.get("expires_in")).intValue()));
        }
        return new PollResult("pending", null, expiresIn);
    }

    static void ackDevice(String code, String pollToken) throws IOException {
        String body = Json.stringify(Json.fields("code", code));
        request("POST", Entitlements.PRO_BASE_URL + "/v1/device/ack", body, pollToken);
    }

    static PlayVerify.Result playVerify(String packageName, String productId, String purchaseToken) {
        try {
            String body = PlayVerify.requestBody(packageName, productId, purchaseToken);
            Map<String, Object> res = request(
                    "POST",
                    Entitlements.PRO_BASE_URL + "/v1/play/verify",
                    body,
                    null,
                    16384,
                    false);
            return PlayVerify.fromResponse(res);
        } catch (HttpStatusException e) {
            return PlayVerify.fromStatus(e.statusCode);
        } catch (IOException | RuntimeException e) {
            return PlayVerify.fromStatus(0);
        }
    }

    private static Map<String, Object> request(
            String method, String urlString, String jsonBody, String bearerToken) throws IOException {
        return request(method, urlString, jsonBody, bearerToken, 32768, false);
    }

    private static Map<String, Object> request(
            String method, String urlString, String jsonBody, String bearerToken,
            int maxBytes, boolean allowExpired404) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlString).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        conn.setRequestMethod(method);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "Herald-Pro-Client");
        if (bearerToken != null && !bearerToken.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
        }
        try {
            if (jsonBody != null) {
                byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(bytes);
                }
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String raw = readAll(stream, maxBytes);
            if (allowExpired404 && (code == 410 || code == 404)) {
                return Json.fields("status", "expired");
            }
            if (code >= 300) {
                throw new HttpStatusException(code);
            }
            try {
                return Json.parse(raw);
            } catch (IllegalArgumentException badJson) {
                throw new IOException("invalid JSON response");
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String readAll(InputStream in, int maxBytes) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[2048];
        int n;
        int total = 0;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > maxBytes) throw new IOException("response too large");
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private ProClient() {}
}
