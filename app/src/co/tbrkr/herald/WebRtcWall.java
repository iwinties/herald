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
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Hosts a single shared WebView for an all-WebRTC / all-WHEP camera wall page
 * (PLAN-20261207-camera-reliability). Replaces up to 9 Chromium WebViews with one page while
 * keeping per-cell HA tokens, WHEP Basic Auth/DELETE cleanup, stall/retry loops, and native
 * WallGrid labels/stills intact.
 */
final class WebRtcWall {
    interface SlotCallbacks {
        void size(int width, int height);
        void frames(long count);
        void still(android.graphics.Bitmap frame);
    }

    private final Context context;
    private final Backend backend;
    private final String baseUrl;
    private List<double[]> rects;
    private final boolean crop;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SlotState[] slots;
    private WallGrid hostGrid;
    private WebView web;
    private boolean pageReady;
    private boolean released;
    private boolean dead;
    private WebView draining;
    private Runnable drainLimit;

    private static final class SlotState {
        final int index;
        long gen;
        CardSpec spec;
        MediaState state;
        CameraPerf perf;
        SlotCallbacks callbacks;
        WebRtcSessions.Session session;
        String whepUrl;
        String whepAuth = "";
        String whepSession;
        volatile boolean whepPosting;
        String pendingStart;
        boolean active;
        SlotState(int index) { this.index = index; }
    }

    WebRtcWall(Context context, Backend backend, String baseUrl, List<double[]> rects, boolean crop) {
        this.context = context;
        this.backend = backend;
        this.baseUrl = baseUrl;
        this.rects = rects;
        this.crop = crop;
        this.slots = new SlotState[rects.size()];
        for (int i = 0; i < slots.length; i++) slots[i] = new SlotState(i);
    }

    boolean isDead() { return dead || released; }

    private static String rectJson(List<double[]> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            double[] r = list.get(i);
            sb.append('[').append(r[0]).append(',').append(r[1]).append(',')
                    .append(r[2]).append(',').append(r[3]);
            if (r.length == 7) sb.append(',').append(r[4]).append(',').append(r[5]).append(',').append(r[6]);
            sb.append(']');
        }
        return sb.append(']').toString();
    }

    /** Updates tile CSS coordinates whenever WallGrid lays out at a new aspect (e.g. compact vs fullscreen). */
    void updateLayout(List<double[]> nextRects) {
        if (released || dead || nextRects == null || nextRects.size() != slots.length) return;
        rects = nextRects;
        if (pageReady && web != null) deliver("layoutWall(" + rectJson(nextRects) + ")");
    }

    void attachTo(WallGrid grid) throws IOException {
        hostGrid = grid;
        String html;
        try (InputStream in = context.getResources().openRawResource(R.raw.webrtc)) {
            html = WebRtcPlayer.read(in);
        }
        WebView page = new WebView(context);
        web = page;
        WebSettings settings = page.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        page.setBackgroundColor(Color.BLACK);
        page.addJavascriptInterface(new Bridge(), "heraldWall");
        page.setWebChromeClient(new android.webkit.WebChromeClient() {
            @Override public android.graphics.Bitmap getDefaultVideoPoster() {
                return android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888);
            }
        });
        page.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) {
                if (web != page || released) return;
                pageReady = true;
                page.evaluateJavascript("initWall(" + rectJson(rects) + "," + crop + ")", null);
                for (SlotState s : slots) {
                    if (s.active && s.pendingStart != null) {
                        if (s.perf != null) s.perf.stage("page");
                        String call = s.pendingStart;
                        s.pendingStart = null;
                        page.evaluateJavascript(call, null);
                    }
                }
            }
            @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail detail) {
                if (web == page) {
                    Log.w("Herald", "webrtc wall WebView renderer died");
                    dead = true;
                    pageReady = false;
                    web = null;
                    // Detach and destroy the dead WebView as required by Android before cells fall back.
                    if (hostGrid != null) hostGrid.detachSharedWebView(page);
                    main.post(() -> {
                        try { page.destroy(); } catch (RuntimeException ignored) {}
                    });
                    for (SlotState s : slots) {
                        if (s.active && s.state != null && s.state.owns(s.gen)) {
                            if (s.perf != null) s.perf.stage("failure");
                            s.state.failed(s.gen, PlaybackFailure.web("renderer died", s.whepUrl));
                        }
                    }
                }
                return true;
            }
        });
        grid.attachSharedWebView(page, this::updateLayout);
        page.loadDataWithBaseURL(baseUrl, html, "text/html", "utf-8", null);
    }

    @SuppressWarnings("unchecked")
    void startSlot(int index, CardSpec spec, MediaState state, CameraPerf perf, SlotCallbacks callbacks) throws IOException {
        if (released || dead || web == null) throw new IOException("shared wall unavailable");
        stopSlot(index);
        SlotState s = slots[index];
        s.active = true;
        s.spec = spec;
        s.state = state;
        s.gen = state.generation;
        s.perf = perf;
        s.callbacks = callbacks;
        s.whepSession = null;
        s.whepPosting = false;
        Map<String, Object> video = spec.video;
        Map<String, Object> brokered = (Map<String, Object>) video.get("webrtc");
        String targetUrl = "";
        s.whepUrl = null;
        s.whepAuth = "";
        if (brokered != null) {
            long gen = s.gen;
            s.session = WebRtcSessions.register((String) brokered.get("token"),
                    js -> deliver(WebRtcSessions.routeSlot(index, gen, js)), true);
            if (s.session == null) {
                s.active = false;
                throw new IOException("no paired client sent this camera");
            }
            if (perf != null) perf.bind(s.session.token, s.session.attempt);
        } else {
            String[] split = WebRtcSessions.splitUrlCredentials((String) video.get("whep"));
            targetUrl = split[0] == null ? "" : split[0];
            s.whepUrl = targetUrl;
            s.whepAuth = WebRtcSessions.basicAuth(split[1]);
        }
        if (perf != null && perf.attempt() != null) {
            perf.attempt().engine("webview");
            perf.attempt().surfacePath("WebView");
            perf.attempt().transport(brokered != null ? "webrtc" : "whep");
        }
        String call = "startSlot(" + index + "," + s.gen + "," + Json.stringify(brokered != null ? "webrtc" : "whep")
                + "," + Json.stringify(targetUrl)
                + "," + Json.stringify(brokered == null ? new ArrayList<>() : brokered.getOrDefault("ice_servers", new ArrayList<>()))
                + "," + Json.stringify(brokered == null ? "" : brokered.getOrDefault("data_channel", ""))
                + ",true," + (perf != null && perf.wantsSamples()) + "," + Json.stringify(s.whepAuth) + ")";
        if (pageReady) {
            if (perf != null) perf.stage("page");
            deliver(call);
        } else {
            s.pendingStart = call;
        }
    }

    void stopSlot(int index) {
        SlotState s = slots[index];
        s.active = false;
        s.pendingStart = null;
        s.perf = null;
        s.state = null;
        s.callbacks = null;
        if (web != null && pageReady) deliver("stopSlot(" + index + ")");
        if (s.session != null) {
            WebRtcSessions.remove(s.session);
            backend.events().add("video.closed", Json.fields("id", s.spec.id, "token", s.session.token,
                    "attempt", s.session.attempt), s.session.owner);
            s.session = null;
        }
        if (s.whepSession != null) {
            WebRtcPlayer.endWhep(s.whepSession, s.whepAuth);
            s.whepSession = null;
        }
    }

    void release() {
        if (released) return;
        released = true;
        boolean anyPosting = false;
        for (int i = 0; i < slots.length; i++) {
            if (slots[i].whepPosting) anyPosting = true;
            stopSlot(i);
        }
        WebView page = web;
        web = null;
        if (hostGrid != null && page != null) hostGrid.detachSharedWebView(page);
        hostGrid = null;
        if (page != null) {
            if (page.getParent() instanceof ViewGroup) ((ViewGroup) page.getParent()).removeView(page);
            if (anyPosting) {
                draining = page;
                page.evaluateJavascript("stop()", null);
                drainLimit = () -> drained(page);
                main.postDelayed(drainLimit, WebRtcPlayer.DRAIN_MS);
            } else {
                page.destroy();
            }
        }
    }

    private void drained(WebView page) {
        if (draining != page) return;
        draining = null;
        if (drainLimit != null) main.removeCallbacks(drainLimit);
        drainLimit = null;
        page.destroy();
    }

    private void checkDrain() {
        WebView page = draining;
        if (page == null) return;
        for (SlotState s : slots) if (s.whepPosting) return;
        drained(page);
    }

    private void deliver(String js) {
        main.post(() -> { if (web != null && !released) web.evaluateJavascript(js, null); });
    }

    private SlotState liveSlot(int slot, long gen) {
        if (slot < 0 || slot >= slots.length) return null;
        SlotState s = slots[slot];
        return s.active && s.gen == gen && s.state != null && s.state.owns(gen) ? s : null;
    }

    private final class Bridge {
        @JavascriptInterface public void perfStage(int slot, long gen, String stage) {
            if (stage == null || stage.length() > 24) return;
            main.post(() -> {
                SlotState s = liveSlot(slot, gen);
                if (s != null && s.perf != null && s.perf.wantsSamples()) s.perf.stage(stage);
            });
        }
        @JavascriptInterface public void perfSample(int slot, long gen, String data) {
            if (data == null || data.length() > 1024) return;
            main.post(() -> {
                SlotState s = liveSlot(slot, gen);
                if (s == null || s.perf == null || !s.perf.wantsSamples()) return;
                try { s.perf.sample(Json.parse(data)); }
                catch (IllegalArgumentException invalid) { /* Discard malformed diagnostics. */ }
            });
        }
        @JavascriptInterface public void firstFrame(int slot, long gen) {
            main.post(() -> {
                SlotState s = liveSlot(slot, gen);
                if (s != null) {
                    if (s.perf != null) s.perf.firstFrame();
                    s.state.firstFrame(gen);
                }
            });
        }
        @JavascriptInterface public void failed(int slot, long gen, String reason) {
            main.post(() -> {
                SlotState s = liveSlot(slot, gen);
                if (s == null) return;
                Log.w("Herald", "webrtc wall[" + slot + "] " + s.spec.id + " failed: " + reason);
                if (s.perf != null) s.perf.stage("failure");
                s.state.failed(gen, PlaybackFailure.web(reason, s.whepUrl));
            });
        }
        @JavascriptInterface public void offer(int slot, long gen, String sdp) {
            main.post(() -> {
                SlotState s = liveSlot(slot, gen);
                if (s == null || s.session == null) return;
                s.session.offer = sdp;
                backend.events().add("video.offer", Json.fields("id", s.spec.id, "token", s.session.token,
                        "attempt", s.session.attempt), s.session.owner);
            });
        }
        @JavascriptInterface public void posting(int slot, long gen) {
            if (slot >= 0 && slot < slots.length) slots[slot].whepPosting = true;
        }
        @JavascriptInterface public void session(int slot, long gen, String location) {
            main.post(() -> {
                if (slot < 0 || slot >= slots.length) return;
                SlotState s = slots[slot];
                s.whepPosting = false;
                checkDrain();
                if (location == null || location.isEmpty()) return;
                if (!WebRtcSessions.sameOrigin(location, s.whepUrl)) {
                    Log.w("Herald", "webrtc wall[" + slot + "] ignores a WHEP session on another server");
                    return;
                }
                if (!released && s.active && s.gen == gen) s.whepSession = location;
                else WebRtcPlayer.endWhep(location, s.whepAuth);
            });
        }
        @JavascriptInterface public void frames(int slot, long gen, long count) {
            main.post(() -> {
                SlotState s = liveSlot(slot, gen);
                if (s != null && s.callbacks != null) s.callbacks.frames(count);
            });
        }
        @JavascriptInterface public void still(int slot, long gen, String dataUrl) {
            String prefix = "data:image/jpeg;base64,";
            if (dataUrl == null || !dataUrl.startsWith(prefix) || dataUrl.length() > 512 * 1024) return;
            byte[] bytes;
            try { bytes = android.util.Base64.decode(dataUrl.substring(prefix.length()), android.util.Base64.DEFAULT); }
            catch (IllegalArgumentException malformed) { return; }
            android.graphics.Bitmap frame = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (frame != null) main.post(() -> {
                SlotState s = liveSlot(slot, gen);
                if (s != null && s.callbacks != null) s.callbacks.still(frame);
            });
        }
        @JavascriptInterface public void size(int slot, long gen, int width, int height) {
            main.post(() -> {
                SlotState s = liveSlot(slot, gen);
                if (s != null) {
                    if (s.perf != null && s.perf.attempt() != null) s.perf.attempt().size(width, height);
                    if (s.callbacks != null) s.callbacks.size(width, height);
                }
            });
        }
        @JavascriptInterface public void log(int slot, long gen, String text) {
            Log.i("Herald", "webrtc wall[" + slot + "] " + text);
        }
    }
}
