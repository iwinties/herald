package co.tbrkr.herald;

import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Map;

/**
 * Plays a whep or HA-brokered webrtc source in the system WebView (PLAN-20261201-webrtc-via-ha).
 * Used by single camera cards and by camera wall cells; release() is safe at any point of start().
 */
final class WebRtcPlayer {
    /** Where the page goes and where its picture size is reported. */
    interface Surface {
        void attach(WebView web);
        void size(int width, int height);
        /** Frames shown so far, reported once a second after the first (PLAN-20261201-video-stall). */
        void frames(long count);
        /** A small copy of a frame taken while frames advanced, for covering a later stall. */
        default void still(android.graphics.Bitmap frame) {}
    }

    private final Context context;
    private final CardSpec spec;
    private final MediaState state;
    private final Backend backend;
    private final Surface surface;
    private final boolean muted;
    private final CameraPerf perf;
    private final long generation;
    private final Handler main = new Handler(Looper.getMainLooper());
    private WebView web;
    private WebRtcSessions.Session session;
    private String whepSession;
    private String whepUrl;
    private String whepAuth = "";
    private boolean released;
    /** A WHEP POST is in flight; a page released meanwhile drains until it answers. */
    private volatile boolean whepPosting;
    private WebView draining;
    private Runnable drainLimit;
    static final long DRAIN_MS = 20000;

    WebRtcPlayer(Context context, CardSpec spec, MediaState state, Backend backend, Surface surface, boolean muted, CameraPerf perf) {
        this.perf = perf;
        this.context = context;
        this.spec = spec;
        this.state = state;
        this.backend = backend;
        this.surface = surface;
        this.muted = muted;
        generation = state.generation;
    }

    /** Runs a page function on the main thread while this page is current. */
    private void deliver(String javascript) {
        main.post(() -> { if (web != null) web.evaluateJavascript(javascript, null); });
    }

    /** Reads the bundled page without InputStream.readAllBytes, which needs API 33. */
    static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) != -1; ) out.write(buffer, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    void start() throws IOException {
        Map<String, Object> video = spec.video;
        Map<String, Object> brokered = (Map<String, Object>) video.get("webrtc");
        String baseUrl = "http://herald.invalid/";
        String targetUrl = "";
        if (brokered != null) {
            session = WebRtcSessions.register((String) brokered.get("token"), this::deliver, muted);
            if (session == null) throw new IOException("no paired client sent this camera");
            if (perf != null) perf.bind(session.token, session.attempt);
        } else {
            String[] split = WebRtcSessions.splitUrlCredentials((String) video.get("whep"));
            targetUrl = split[0] == null ? "" : split[0];
            whepUrl = targetUrl;
            whepAuth = WebRtcSessions.basicAuth(split[1]);
            baseUrl = WebRtcSessions.originOf(targetUrl);
        }
        String html;
        try (InputStream in = context.getResources().openRawResource(R.raw.webrtc)) { html = read(in); }
        String call = "start(" + Json.stringify(brokered != null ? "webrtc" : "whep")
                + "," + Json.stringify(targetUrl)
                + "," + Json.stringify(brokered == null ? new ArrayList<>() : brokered.getOrDefault("ice_servers", new ArrayList<>()))
                + "," + Json.stringify(brokered == null ? "" : brokered.getOrDefault("data_channel", ""))
                + "," + muted + "," + (perf != null && perf.wantsSamples()) + "," + Json.stringify(whepAuth) + ")";
        WebView page = playerPage(context);
        web = page;
        page.addJavascriptInterface(new Bridge(), "herald");
        page.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) {
                if (web == page) {
                    if (perf != null) perf.stage("page");
                    page.evaluateJavascript(call, null);
                }
            }
            @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail detail) {
                if (web == page) {
                    Log.w("Herald", "webrtc " + spec.id + " WebView renderer died");
                    if (!released && state.owns(generation)) {
                        if (perf != null) perf.stage("failure");
                        state.failed(generation, PlaybackFailure.web("renderer died"));
                    }
                }
                return true;
            }
        });
        surface.attach(page);
        page.loadDataWithBaseURL(baseUrl, html, "text/html", "utf-8", null);
    }

    /** A black WebView with the settings the single player and the shared wall need. */
    static WebView playerPage(Context context) {
        WebView page = new WebView(context);
        WebSettings settings = page.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        page.setBackgroundColor(Color.BLACK);
        // WebView's default poster is a large gray play symbol, shown while a feed connects or after it stops.
        page.setWebChromeClient(new android.webkit.WebChromeClient() {
            @Override public android.graphics.Bitmap getDefaultVideoPoster() {
                return android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888);
            }
        });
        return page;
    }

    /** The page's JPEG data URL as a bitmap, or null when it is too large or unreadable. */
    static android.graphics.Bitmap decodeStill(String dataUrl) {
        String prefix = "data:image/jpeg;base64,";
        if (dataUrl == null || !dataUrl.startsWith(prefix) || dataUrl.length() > 512 * 1024) return null;
        byte[] bytes;
        try { bytes = android.util.Base64.decode(dataUrl.substring(prefix.length()), android.util.Base64.DEFAULT); }
        catch (IllegalArgumentException malformed) { return null; }
        return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
    }

    void release() {
        if (released) return;
        released = true;
        WebView page = web;
        web = null;
        if (page != null) {
            if (page.getParent() instanceof ViewGroup) ((ViewGroup) page.getParent()).removeView(page);
            if (whepPosting) {
                // The server may already have created a session; keep the silent page until the POST
                // answers with its Location (deleted in session()), or give up after DRAIN_MS.
                draining = page;
                page.evaluateJavascript("stop()", null);
                drainLimit = () -> drained(page);
                main.postDelayed(drainLimit, DRAIN_MS);
            } else page.destroy();
        }
        if (session != null) {
            WebRtcSessions.remove(session);
            backend.events().add("video.closed", Json.fields("id", spec.id, "token", session.token,
                    "attempt", session.attempt), session.owner);
            session = null;
        }
        if (whepSession != null) endWhep(whepSession, whepAuth);
        whepSession = null;
    }

    private void drained(WebView page) {
        if (draining != page) return;
        draining = null;
        // Answered early: drop the limit callback too, so it does not hold the page until its deadline.
        if (drainLimit != null) main.removeCallbacks(drainLimit);
        drainLimit = null;
        page.destroy();
    }

    /** Ends a WHEP session explicitly instead of waiting for the server to notice the closed connection. */
    static void endWhep(String location, String authHeader) {
        Thread delete = new Thread(() -> {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(location).openConnection();
                connection.setInstanceFollowRedirects(false); // A redirect could point anywhere.
                connection.setRequestMethod("DELETE");
                if (authHeader != null && !authHeader.isEmpty())
                    connection.setRequestProperty("Authorization", authHeader);
                connection.setConnectTimeout(3000);
                connection.setReadTimeout(3000);
                connection.getResponseCode();
            } catch (IOException | RuntimeException ignored) {
                // The server reclaims the session when its connection times out.
            } finally {
                if (connection != null) connection.disconnect();
            }
        }, "herald-whep-delete");
        delete.setDaemon(true);
        delete.start();
    }

    private final class Bridge {
        @JavascriptInterface public void perfStage(String stage) {
            if (perf == null || !perf.wantsSamples() || stage == null || stage.length() > 24) return;
            main.post(() -> { if (!released && state.owns(generation) && perf.wantsSamples()) perf.stage(stage); });
        }
        @JavascriptInterface public void perfSample(String data) {
            if (perf == null || !perf.wantsSamples() || data == null || data.length() > 1024) return;
            main.post(() -> {
                if (released || !state.owns(generation) || !perf.wantsSamples()) return;
                try { perf.sample(Json.parse(data)); }
                catch (IllegalArgumentException invalid) { /* Discard malformed diagnostics. */ }
            });
        }
        @JavascriptInterface public void firstFrame() {
            main.post(() -> {
                if (state.owns(generation)) {
                    if (perf != null) perf.firstFrame();
                    state.firstFrame(generation);
                }
            });
        }
        @JavascriptInterface public void failed(String reason) {
            Log.w("Herald", "webrtc " + spec.id + " failed: " + reason);
            main.post(() -> { if (!released && state.owns(generation)) {
                if (perf != null) perf.stage("failure");
                state.failed(generation, PlaybackFailure.web(reason));
            } });
        }
        @JavascriptInterface public void offer(String sdp) {
            main.post(() -> {
                if (web == null || session == null) return;
                session.offer = sdp;
                backend.events().add("video.offer", Json.fields("id", spec.id, "token", session.token,
                        "attempt", session.attempt), session.owner);
            });
        }
        @JavascriptInterface public void posting() {
            // Set on the bridge thread before the page's fetch starts, so a release already queued sees it.
            whepPosting = true;
        }
        @JavascriptInterface public void session(String location) {
            main.post(() -> {
                whepPosting = false;
                WebView page = draining;
                if (page != null) drained(page);
                if (location == null || location.isEmpty()) return;
                // Only the configured WHEP server's own sessions are deleted; the server chose this address.
                if (!WebRtcSessions.sameOrigin(location, whepUrl)) {
                    Log.w("Herald", "webrtc " + spec.id + " ignores a WHEP session on another server");
                    return;
                }
                if (!released) whepSession = location;
                else endWhep(location, whepAuth);
            });
        }
        @JavascriptInterface public void audible() {
            main.post(() -> state.audioAdvancing(generation));
        }
        @JavascriptInterface public void frames(long count) {
            main.post(() -> { if (state.owns(generation)) surface.frames(count); });
        }
        @JavascriptInterface public void still(String dataUrl) {
            android.graphics.Bitmap frame = decodeStill(dataUrl);
            if (frame != null) main.post(() -> { if (state.owns(generation)) surface.still(frame); });
        }
        @JavascriptInterface public void size(int width, int height) {
            main.post(() -> {
                if (state.owns(generation)) {
                    if (perf != null && perf.attempt() != null) perf.attempt().size(width, height);
                    surface.size(width, height);
                }
            });
        }
        @JavascriptInterface public void log(String text) { Log.i("Herald", "webrtc " + spec.id + " " + text); }
    }
}
