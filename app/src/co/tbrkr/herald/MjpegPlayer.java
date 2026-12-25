package co.tbrkr.herald;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.ImageView;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-video-decoder player for MJPEG streams (multipart/x-mixed-replace) and snapshot-polling
 * camera URLs (PLAN-20261207-camera-reliability). One thread always drains a stream and a second one
 * decodes its newest frame, so a slow decoder shows fewer frames, not older ones. Applies backpressure
 * (never decodes or queues a new bitmap while one is waiting to paint on the main thread), caps decode
 * dimensions and frame rate per target size, and strips Basic Auth credentials on cross-origin redirects.
 */
final class MjpegPlayer {
    interface Surface {
        void attach(ImageView view);
        void size(int width, int height);
        void frames(long count);
        default void still(Bitmap frame) {}
    }

    interface ProbeCallback {
        void onResult(MjpegParser.Kind kind, HttpURLConnection openConnection, String contentType);
    }

    static final long SNAPSHOT_POLL_MS = 1000;
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 10000;
    private static final int STILL_INTERVAL_MS = 5000;
    private static final int MAX_STILL_FAILURES = 3;
    private static final int MAX_REDIRECTS = 3;

    private final Context context;
    private final String id;
    private final String rawUrl;
    private final Map<String, String> headers;
    private final boolean snapshotOnly;
    private final int maxDecodeDim;
    private final long minFrameMs;
    private final MediaState state;
    private final long generation;
    private final Surface surface;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicLong frameCount = new AtomicLong();
    private final NewestFrame newest = new NewestFrame();
    private ImageView imageView;
    private volatile boolean stopped;
    private volatile HttpURLConnection active;
    private Thread worker;
    private Runnable frameTick;
    private boolean firstReported;
    private int lastW, lastH;
    private long lastDecodeMs;
    private long lastStillMs;

    MjpegPlayer(Context context, String id, String url, boolean snapshotOnly,
            int maxDecodeDim, long minFrameMs, MediaState state, Surface surface) {
        this(context, id, url, Collections.emptyMap(), snapshotOnly, maxDecodeDim, minFrameMs, state, surface);
    }

    MjpegPlayer(Context context, String id, String url, Map<String, String> headers, boolean snapshotOnly,
            int maxDecodeDim, long minFrameMs, MediaState state, Surface surface) {
        this.context = context;
        this.id = id;
        this.rawUrl = url;
        this.headers = headers == null ? Collections.emptyMap() : headers;
        this.snapshotOnly = snapshotOnly;
        this.maxDecodeDim = Math.max(240, maxDecodeDim);
        this.minFrameMs = Math.max(0, minFrameMs);
        this.state = state;
        this.generation = state.generation;
        this.surface = surface;
    }

    /** Probes an http(s) URL off the main thread; hands open connection to callback on MJPEG/IMAGE. */
    static HttpURLConnection[] probeAsync(String url, ProbeCallback callback) {
        HttpURLConnection[] holder = new HttpURLConnection[1];
        Handler main = new Handler(Looper.getMainLooper());
        Thread t = new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = openFollowingSafeRedirects(url, Collections.emptyMap(), 5000, 5000, c -> holder[0] = c);
                int code = conn.getResponseCode();
                if (code >= 200 && code < 300) {
                    String ct = conn.getContentType();
                    MjpegParser.Kind kind = MjpegParser.kindOf(ct);
                    if (kind == MjpegParser.Kind.MJPEG || kind == MjpegParser.Kind.IMAGE) {
                        HttpURLConnection keep = conn;
                        conn = null;
                        main.post(() -> callback.onResult(kind, keep, ct));
                        return;
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // Fall back to ExoPlayer, which will surface its standard error if unreachable.
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (RuntimeException ignored) {}
                }
            }
            main.post(() -> callback.onResult(MjpegParser.Kind.VIDEO, null, null));
        }, "herald-http-probe");
        t.setDaemon(true);
        t.start();
        return holder;
    }

    static void cancelProbe(HttpURLConnection[] holder) {
        if (holder == null) return;
        HttpURLConnection c = holder[0];
        holder[0] = null;
        if (c != null) {
            Thread close = new Thread(() -> {
                try { c.disconnect(); } catch (RuntimeException ignored) {}
            }, "herald-probe-close");
            close.setDaemon(true);
            close.start();
        }
    }

    void start(HttpURLConnection existing, String existingContentType) {
        ImageView view = new ImageView(context);
        imageView = view;
        surface.attach(view);
        frameTick = new Runnable() {
            @Override public void run() {
                if (stopped || !state.owns(generation)) return;
                long c = frameCount.get();
                if (c > 0) surface.frames(c);
                main.postDelayed(this, 1000);
            }
        };
        active = existing; // release() closes it even when the worker never gets to run
        worker = new Thread(() -> {
            try { runLoop(existing, existingContentType); }
            finally { newest.close(); }
        }, "herald-mjpeg-" + id);
        worker.setDaemon(true);
        worker.start();
    }

    void release() {
        if (stopped) return;
        stopped = true;
        if (frameTick != null) main.removeCallbacks(frameTick);
        HttpURLConnection c = active;
        active = null;
        if (c != null) {
            Thread close = new Thread(() -> {
                try { c.disconnect(); } catch (RuntimeException ignored) {}
            }, "herald-mjpeg-close");
            close.setDaemon(true);
            close.start();
        }
        Thread t = worker;
        worker = null;
        if (t != null) t.interrupt();
        newest.close();
        ImageView v = imageView;
        imageView = null;
        if (v != null && v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
    }

    private void runLoop(HttpURLConnection first, String firstContentType) {
        if (snapshotOnly) {
            pollSnapshots(first);
            return;
        }
        HttpURLConnection conn = first;
        String contentType = firstContentType;
        byte[] buf = new byte[32768];
        Throwable lastError = null;
        boolean httpStatusError = false;
        boolean ended = false;
        Thread decoder = null;
        for (int attempt = 0; attempt < 2 && !stopped; attempt++) {
            try {
                if (conn == null) {
                    conn = openFollowingSafeRedirects(rawUrl, headers, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, this::opening);
                    int code = conn.getResponseCode();
                    if (code < 200 || code >= 300) {
                        httpStatusError = true;
                        throw new IOException("Response code: " + code);
                    }
                    contentType = conn.getContentType();
                }
                active = conn;
                MjpegParser.Kind kind = MjpegParser.kindOf(contentType);
                if (kind == MjpegParser.Kind.IMAGE) {
                    pollSnapshots(conn);
                    return;
                }
                MjpegParser parser = new MjpegParser(MjpegParser.extractBoundary(contentType));
                try (InputStream in = conn.getInputStream()) {
                    for (int n; !stopped && (n = in.read(buf)) > 0; ) {
                        List<byte[]> frames = parser.feed(buf, n);
                        if (!frames.isEmpty()) {
                            attempt = 0;
                            newest.offer(frames.get(frames.size() - 1));
                            if (decoder == null) {
                                decoder = new Thread(this::decodeLoop, "herald-mjpeg-decode-" + id);
                                decoder.setDaemon(true);
                                decoder.start();
                            }
                        }
                    }
                }
                ended = true;
                lastError = null;
            } catch (IOException | RuntimeException err) {
                lastError = err;
                ended = false;
                if (!stopped) Log.w("Herald", "mjpeg " + id + ": " + err.getMessage());
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (RuntimeException ignored) {}
                }
                if (active == conn) active = null;
                conn = null;
                contentType = null;
                newest.drain(); // the last frame comes before a reconnect or a failure
            }
        }
        if (!stopped) failOnMain(lastError, httpStatusError, ended);
    }

    /** Lets release() close a connection that is being opened. A player released before that never connects. */
    private void opening(HttpURLConnection conn) {
        active = conn;
        if (stopped) throw new IllegalStateException("released");
    }

    private void decodeLoop() {
        try {
            for (byte[] frame; (frame = newest.take()) != null; ) {
                try {
                    presentBytes(frame, false);
                } catch (RuntimeException | OutOfMemoryError unreadable) { // The next picture may be smaller or find room.
                    if (!stopped) Log.w("Herald", "mjpeg " + id + ": " + unreadable.getMessage());
                }
            }
        } catch (InterruptedException released) {
            // The player ended.
        }
    }

    private void pollSnapshots(HttpURLConnection first) {
        HttpURLConnection conn = first;
        int consecutiveFailures = 0;
        Throwable lastError = null;
        boolean httpStatusError = false;
        boolean decodeEmpty = false;
        while (!stopped) {
            long started = SystemClock.elapsedRealtime();
            try {
                if (conn == null) {
                    conn = openFollowingSafeRedirects(rawUrl, headers, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, this::opening);
                    int code = conn.getResponseCode();
                    if (code < 200 || code >= 300) {
                        httpStatusError = true;
                        throw new IOException("Response code: " + code);
                    }
                }
                active = conn;
                byte[] bytes = readAll(conn.getInputStream(), MjpegParser.MAX_FRAME_BYTES);
                if (bytes != null && bytes.length > 0 && presentBytes(bytes, true)) {
                    consecutiveFailures = 0;
                    httpStatusError = false;
                    decodeEmpty = false;
                } else {
                    consecutiveFailures++;
                    decodeEmpty = true;
                    lastError = null;
                }
            } catch (IOException | RuntimeException err) {
                consecutiveFailures++;
                decodeEmpty = false;
                lastError = err;
                if (!stopped) Log.w("Herald", "snapshot " + id + ": " + err.getMessage());
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (RuntimeException ignored) {}
                }
                if (active == conn) active = null;
                conn = null;
            }
            if (consecutiveFailures >= MAX_STILL_FAILURES) {
                if (!stopped) failOnMain(lastError, httpStatusError, decodeEmpty);
                return;
            }
            long wait = Math.max(50, SNAPSHOT_POLL_MS - (SystemClock.elapsedRealtime() - started));
            try { Thread.sleep(wait); }
            catch (InterruptedException interrupted) { break; }
        }
    }

    private boolean presentBytes(byte[] bytes, boolean forceDecode) {
        long now = SystemClock.elapsedRealtime();
        // Under the fps cap a frame is dropped, not kept for later: the next one is newer.
        if (!forceDecode && lastDecodeMs > 0 && minFrameMs > 0 && now - lastDecodeMs < minFrameMs) return true;
        Bitmap bmp = decodeCapped(bytes, maxDecodeDim);
        if (bmp == null) return false;
        lastDecodeMs = now;
        long count = frameCount.incrementAndGet();
        Bitmap thumb = null;
        if (now - lastStillMs >= STILL_INTERVAL_MS) {
            lastStillMs = now;
            thumb = scaleThumb(bmp, 480);
        }
        Bitmap stillFrame = thumb;
        newest.painting(true);
        main.post(() -> {
            newest.painting(false);
            if (stopped || !state.owns(generation) || imageView == null) return;
            imageView.setImageBitmap(bmp);
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (w > 0 && h > 0 && (w != lastW || h != lastH)) {
                lastW = w;
                lastH = h;
                surface.size(w, h);
            }
            if (!firstReported) {
                firstReported = true;
                state.firstFrame(generation);
                surface.frames(count);
                main.postDelayed(frameTick, 1000);
            }
            if (stillFrame != null) surface.still(stillFrame);
        });
        return true;
    }

    private void failOnMain(Throwable err, boolean httpStatusError, boolean noPictureOrEnded) {
        main.post(() -> {
            if (stopped || !state.owns(generation)) return;
            PlaybackFailure why;
            if (noPictureOrEnded && err == null) {
                why = firstReported ? PlaybackFailure.UNKNOWN : PlaybackFailure.NO_PICTURE;
            } else if (err == null) {
                why = PlaybackFailure.UNKNOWN;
            } else {
                int code = httpStatusError ? PlaybackFailure.IO_BAD_HTTP_STATUS
                        : PlaybackFailure.IO_NETWORK_CONNECTION_FAILED;
                why = PlaybackFailure.of(code, err, rawUrl);
            }
            state.failed(generation, why);
        });
    }

    /**
     * Opens an HTTP(S) connection following at most MAX_REDIRECTS redirects explicitly and stripping
     * Authorization whenever a redirect crosses scheme/host/port.
     */
    private static HttpURLConnection openFollowingSafeRedirects(String rawUrl, Map<String, String> headers,
            int connectMs, int readMs, java.util.function.Consumer<HttpURLConnection> onOpen) throws IOException {
        String[] split = WebRtcSessions.splitUrlCredentials(rawUrl);
        String currentUrl = split[0] == null ? rawUrl : split[0];
        String originUrl = currentUrl;
        String auth = WebRtcSessions.basicAuth(split[1]);
        for (int hops = 0; hops <= MAX_REDIRECTS; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(currentUrl).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setUseCaches(false);
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setRequestProperty("Accept", "multipart/x-mixed-replace, image/jpeg, image/*;q=0.9, */*;q=0.5");
            RequestHeaders.applyForOrigin(currentUrl, originUrl, auth, headers, conn::setRequestProperty);
            if (onOpen != null) onOpen.accept(conn);
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty() || hops == MAX_REDIRECTS) {
                    throw new IOException("Response code: " + code);
                }
                URL next = new URL(new URL(currentUrl), loc);
                String nextScheme = next.getProtocol();
                if (!("http".equalsIgnoreCase(nextScheme) || "https".equalsIgnoreCase(nextScheme))) {
                    throw new IOException("Unsupported redirect scheme");
                }
                currentUrl = next.toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    private static byte[] readAll(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int total = 0;
        for (int n; (n = in.read(buf)) > 0; ) {
            total += n;
            if (total > maxBytes) return null;
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static Bitmap decodeCapped(byte[] bytes, int maxDim) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        int maxSide = Math.max(bounds.outWidth, bounds.outHeight);
        while (maxSide / (sample * 2) >= maxDim) sample *= 2;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
    }

    private static Bitmap scaleThumb(Bitmap src, int maxWidth) {
        int w = src.getWidth(), h = src.getHeight();
        if (w <= 0 || h <= 0) return null;
        if (w <= maxWidth) return src.copy(Bitmap.Config.ARGB_8888, false);
        int targetH = Math.max(1, Math.round(maxWidth * (float) h / w));
        return Bitmap.createScaledBitmap(src, maxWidth, targetH, true);
    }
}
