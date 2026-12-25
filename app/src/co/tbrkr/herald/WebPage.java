package co.tbrkr.herald;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * The box of a web card: its page, or one line saying why there is none. A rebuilt card (new Look, font, stack
 * count or text) takes the box over from the old one, so the page is not loaded again. Rules: WebRules.
 */
final class WebPage extends FrameLayout {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final String url;
    private final boolean autoHeight, interactive;
    private final int screenHeight;
    private final double scale;
    private WebView page;
    private TextView note;
    private String line = WebRules.message("paused", 0, "");
    private Runnable onChange;
    private BooleanSupplier onStop;
    private int height;
    private boolean live, failed, expanded;
    /** What the page said about its background last, and whether the card was told that such a page is on the screen. */
    private boolean seeThrough, clear;
    /** Where the box is or is going; first until a page has settled; leaving while it goes on from here to the next. */
    private volatile String site;
    private volatile boolean first;
    private boolean leaving;
    private String here;
    private long hereSince;
    /** Late enough for a page that moves on from its onload or a refresh of 0 seconds, as sign-in pages do. */
    private final Runnable settled = () -> {
        first = false;
        stay();
    };

    WebPage(Context context, Map<String, Object> web, int screenWidth, int screenHeight) {
        super(context);
        url = (String) web.get("url");
        autoHeight = WebRules.autoHeight(web);
        interactive = Boolean.TRUE.equals(web.get("interactive"));
        scale = WebRules.scale(screenWidth, (int) web.get("zoom"));
        this.screenHeight = screenHeight;
    }

    /**
     * Puts the box in a card, with that card's own text view for the line. Returns the height it needs. changed runs when
     * that height or {@link #clear()} is another one.
     */
    int enter(Map<String, Object> web, TextView line, Runnable changed) {
        if (note != null) removeView(note);
        note = line;
        note.setGravity(Gravity.CENTER);
        int edge = Math.round(screenHeight * .015f);
        note.setPadding(edge, edge, edge, edge);
        addView(note, new LayoutParams(-1, -1));
        say(this.line);
        onChange = changed;
        if (!autoHeight || height == 0) height = WebRules.startHeight((int) web.get("height"), screenHeight);
        return height;
    }

    int height() { return height; }

    boolean failed() { return failed; }

    /** The page is on the screen and says itself that it is see-through. */
    boolean clear() { return clear; }

    boolean live() { return live && page != null && !failed; }

    /**
     * Only a few pages are live at a time, to protect boxes with little memory. All of them run in one browser process, so
     * when it is gone stopped decides: true says that the page is closed and opened from outside, false that it just stopped.
     */
    void live(boolean on, BooleanSupplier stopped) {
        onStop = stopped;
        if (live == on) return;
        live = on;
        if (on) load();
        else {
            close();
            say(WebRules.message("paused", 0, ""));
        }
    }

    /** The height at full width says nothing about the compact card, so measure again after it. */
    void expanded(boolean on) {
        expanded = on;
        if (!on) measureSoon();
    }

    private void say(String text) {
        line = text;
        note.setText(text);
        note.setVisibility(text.isEmpty() ? GONE : VISIBLE);
        // Not INVISIBLE: the page would think nobody looks at it and hold back its first picture.
        if (page != null) page.setAlpha(text.isEmpty() ? 1f : 0f);
        tell();
    }

    private void tell() {
        boolean now = seeThrough && line.isEmpty();
        if (now == clear) return;
        clear = now;
        if (onChange != null) onChange.run();
    }

    private void fail(String result, int status, String address) {
        failed = true;
        say(WebRules.message(result, status, WebRules.host(address)));
        WebView dead = page;
        // The failure comes from inside the page's own callback.
        main.post(() -> { if (page == dead) close(); });
    }

    private void load() {
        site = here = url;
        hereSince = 0;
        first = true;
        failed = leaving = seeThrough = false;
        say(WebRules.message("loading", 0, ""));
        WebView view;
        try { view = new WebView(getContext()); }
        catch (RuntimeException | LinkageError missing) {
            fail("unsupported", 0, url);
            return;
        }
        view.setBackgroundColor(Color.TRANSPARENT);
        view.setFocusable(interactive);
        view.setFocusableInTouchMode(interactive);
        if (!interactive) {
            view.setClickable(false);
            view.setLongClickable(false);
            view.setOnTouchListener((v, ev) -> true);
        }
        view.setVerticalScrollBarEnabled(false);
        view.setHorizontalScrollBarEnabled(false);
        WebSettings ws = view.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setJavaScriptCanOpenWindowsAutomatically(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        ws.setTextZoom(100);
        // In screen pixels, whatever the density. Without the wide viewport the layout follows the scale, also for a page
        // that does not say how wide it wants to be.
        view.setInitialScale((int) Math.round(scale * 100));
        view.setWebViewClient(new Client());
        view.setWebChromeClient(new WebChromeClient() {
            // Unhandled messages go to the system log with the page's full address, which can hold a token.
            @Override public boolean onConsoleMessage(ConsoleMessage message) { return true; }
        });
        // A file is never saved, so a first page that turns out to be one did not load.
        view.setDownloadListener((address, agent, disposition, type, length) -> {
            if (page != view || failed) return;
            if (hereSince == 0) fail("status", 200, address);
            else stay();
        });
        page = view;
        say(line);
        addView(view, 0, new LayoutParams(-1, -1));
        view.onResume();
        view.post(() -> { if (page == view) view.loadUrl(url); });
    }

    /** The next page doesn't come: it was a download, or takes too long. The one that is there goes on. */
    private void stay() {
        leaving = false;
        site = here;
    }

    private final class Client extends WebViewClient {
        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (page != view || failed) return true;
            String target = request.getUrl().toString();
            if (!request.isForMainFrame()) return WebRules.host(target).isEmpty() && !target.startsWith("about:");
            return !follow(target, request.isRedirect());
        }

        /** Forms that post do not ask shouldOverrideUrlLoading. This runs on a worker thread. */
        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            if (!request.isForMainFrame() || !"POST".equals(request.getMethod())) return null;
            String target = request.getUrl().toString();
            boolean blocked = WebRules.navigate(site, target, first) == WebRules.Step.BLOCK;
            main.post(() -> { if (page == view && !failed) follow(target, false); });
            // "No content" keeps the page that is there.
            return !blocked ? null : new WebResourceResponse(null, null, 204, "No Content",
                    java.util.Collections.emptyMap(), new java.io.ByteArrayInputStream(new byte[0]));
        }

        private boolean follow(String target, boolean redirect) {
            WebRules.Step step = WebRules.navigate(site, target, first);
            if (step == WebRules.Step.BLOCK) {
                // A page that tries to open an app while it loads is still a page.
                if (first && (redirect || !WebRules.host(target).isEmpty())) fail("moved", 0, target);
                return false;
            }
            if (step == WebRules.Step.MOVE) site = target;
            leaving = true;
            main.removeCallbacks(settled);
            // The next one may never come, so the ten seconds of the page that is there go on.
            if (hereSince != 0) main.postDelayed(settled, Math.max(0, hereSince + 10_000 - SystemClock.uptimeMillis()));
            return true;
        }

        @Override public void doUpdateVisitedHistory(WebView view, String address, boolean isReload) {
            if (page != view) return;
            // A page can change its own address at will, so only another site starts the ten seconds again.
            if (hereSince == 0 || WebRules.navigate(here, address, false) != WebRules.Step.STAY) {
                hereSince = SystemClock.uptimeMillis();
                main.removeCallbacks(settled);
                main.postDelayed(settled, 10_000);
            }
            leaving = false;
            if (!WebRules.host(address).isEmpty()) site = address;
            here = site;
        }

        @Override public void onPageCommitVisible(WebView view, String address) { shown(view); }

        @Override public void onPageFinished(WebView view, String address) {
            if (!shown(view)) return;
            // A page that sends the visitor on finishes too; the one it leads to is the first page.
            if (!leaving) main.postDelayed(settled, 500);
        }

        private boolean shown(WebView view) {
            if (page != view || failed) return false;
            say("");
            measureSoon();
            return true;
        }

        @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (page != view || failed || !request.isForMainFrame()) return;
            String target = request.getUrl().toString();
            // The browser itself refuses a redirect to something like file://.
            fail(WebRules.host(target).isEmpty() ? "moved" : "unreachable", 0, target);
        }

        @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
            if (page == view && !failed && request.isForMainFrame())
                fail("status", response.getStatusCode(), request.getUrl().toString());
        }

        @Override public void onReceivedSslError(WebView view, SslErrorHandler handler, android.net.http.SslError error) {
            handler.cancel();
            // Also called for images and frames; those on the page's own site cannot fail before the page does.
            if (page == view && !failed && WebRules.navigate(site, error.getUrl(), false) == WebRules.Step.STAY)
                fail("certificate", 0, error.getUrl());
        }

        @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            if (page == view && (onStop == null || !onStop.getAsBoolean())) fail("crashed", 0, site);
            return true;
        }
    }

    private void measureSoon() {
        main.removeCallbacks(measure);
        if (page != null) for (int ms : WebRules.MEASURE_AT_MS) main.postDelayed(measure, ms);
    }

    private final Runnable measure = this::measure;

    private void measure() {
        WebView view = page;
        if (view == null || expanded || !line.isEmpty()) return;
        view.evaluateJavascript(WebRules.SEE_THROUGH_SCRIPT, raw -> {
            if (page != view || !line.isEmpty()) return;
            seeThrough = "1".equals(raw);
            tell();
        });
        if (!autoHeight) return;
        view.evaluateJavascript(WebRules.HEIGHT_SCRIPT, raw -> {
            if (page != view || expanded || raw == null) return;
            double css;
            try { css = Double.parseDouble(raw.replace("\"", "").trim()); }
            catch (NumberFormatException none) { return; }
            float shown = view.getScale();
            int next = WebRules.measuredHeight(css, shown > 0 ? shown : scale, screenHeight, height);
            if (next == height) return;
            height = next;
            onChange.run();
        });
    }

    /** Leaves a picture of the page for the card's exit and ends the page. */
    void freeze() {
        if (page != null && line.isEmpty()) {
            try {
                int w = page.getWidth(), h = page.getHeight();
                if (w > 0 && h > 0) {
                    int bw = Math.min(960, w), bh = Math.max(1, Math.round(bw * (float) h / w));
                    Bitmap picture = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(picture);
                    canvas.scale((float) bw / w, (float) bw / w);
                    page.draw(canvas);
                    setBackground(new BitmapDrawable(getResources(), picture));
                }
            } catch (RuntimeException | OutOfMemoryError ignored) { }
        }
        close();
    }

    void close() {
        main.removeCallbacksAndMessages(null);
        WebView old = page;
        if (old == null) return;
        page = null;
        try {
            old.stopLoading();
            old.loadUrl("about:blank");
            removeView(old);
            old.destroy();
        } catch (RuntimeException ignored) { }
    }
}
