package co.tbrkr.herald;

import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Matcher;

/**
 * Clock typefaces (PLAN-20261201-monitor-buttons T12). A Google Font is fetched once over HTTPS from Google
 * Fonts' own hosts, checked, and kept in the app's files; until it arrives the clock uses the default sans,
 * and its arrival redraws the clock. A failed fetch waits ten minutes before the next try.
 */
final class Fonts {
    /** The running receiver's fonts, for views built outside the overlay (previews fall back to built-ins). */
    static volatile Fonts shared;
    static final long LIMIT = 4L * 1024 * 1024;
    private static final long RETRY_MS = 600_000;
    private final File dir;
    private final Executor workers;
    private final Runnable ready;
    private final Map<String, Typeface> loaded = new HashMap<>();
    private final Map<String, Long> failedAt = new HashMap<>();
    private final Set<String> pending = new HashSet<>();
    private volatile int changes;

    Fonts(File filesDir, Executor workers, Runnable ready) {
        dir = new File(filesDir, "fonts");
        this.workers = workers;
        this.ready = ready;
    }

    /** A font value at a weight (100–900), with the shared fonts when the receiver runs, else built-ins. */
    static Typeface face(String value, int weight) {
        Fonts fonts = shared;
        return fonts != null ? fonts.typeface(value, weight) : weighted(Typeface.create(FontNames.builtinFamily(value),
                Typeface.NORMAL), weight);
    }

    /** Goes up when a download changes which file a font uses. A view built at a lower number may show the wrong one. */
    static int changes() {
        Fonts fonts = shared;
        return fonts != null ? fonts.changes : 0;
    }

    /** The typeface for a font value: built-in, system:<family> or google:<Family>[:<weight>]. */
    synchronized Typeface typeface(String value, int weight) {
        Matcher system = value == null ? null : FontNames.SYSTEM.matcher(value);
        if (system != null && system.matches()) return weighted(Typeface.create(system.group(1), Typeface.NORMAL), weight);
        Matcher google = value == null ? null : FontNames.GOOGLE.matcher(value);
        if (google != null && google.matches()) {
            String family = google.group(1);
            int wanted = google.group(2) == null ? weight : Integer.parseInt(google.group(2));
            Typeface face = google(family, wanted);
            if (face != null) return FontNames.needsSyntheticWeight(true, wanted) ? weighted(face, wanted) : face;
            // A family without that weight falls back to its regular file, drawn at the weight.
            if (wanted != 400 && failedAt.containsKey(FontNames.fileName(family, wanted))) {
                face = google(family, 400);
                if (face != null) return FontNames.needsSyntheticWeight(false, wanted) ? weighted(face, wanted) : face;
            }
        }
        return weighted(Typeface.create(FontNames.builtinFamily(value), Typeface.NORMAL), weight);
    }

    private Typeface google(String family, int weight) {
        String name = FontNames.fileName(family, weight);
        Typeface face = loaded.get(name);
        File file = new File(dir, name);
        if (face == null && file.isFile()) {
            try {
                face = Typeface.createFromFile(file);
                loaded.put(name, face);
            } catch (RuntimeException unreadable) {
                if (!file.delete()) Log.w("Herald", "font " + name + " could not be removed");
            }
        }
        if (face == null) download(family, weight, name);
        return face;
    }

    /** The face at a weight: exact on Android 9+, bold from 600 before. */
    static Typeface weighted(Typeface face, int weight) {
        if (android.os.Build.VERSION.SDK_INT >= 28) return Typeface.create(face, weight, false);
        return Typeface.create(face, weight >= 600 ? Typeface.BOLD : Typeface.NORMAL);
    }

    /** Downloaded Google Fonts, by file name. */
    synchronized List<String> downloaded() {
        List<String> names = new ArrayList<>();
        String[] files = dir.list();
        if (files != null) for (String f : files) if (f.endsWith(".ttf")) names.add(f);
        java.util.Collections.sort(names);
        return names;
    }

    private void download(String family, int weight, String name) {
        Long failed = failedAt.get(name);
        if (pending.contains(name) || failed != null && SystemClock.elapsedRealtime() - failed < RETRY_MS) return;
        pending.add(name);
        try {
            workers.execute(() -> {
                boolean ok = false, changed;
                try {
                    String url = FontNames.ttfUrl(new String(get(FontNames.cssUrl(family, weight), 64 * 1024), StandardCharsets.UTF_8));
                    if (url == null) throw new IOException("no TrueType file for " + family + " " + weight);
                    byte[] data = get(url, LIMIT);
                    if (!FontNames.fontData(data)) throw new IOException("not a font file");
                    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no font folder");
                    File tmp = new File(dir, name + ".tmp");
                    Files.write(tmp.toPath(), data);
                    Files.move(tmp.toPath(), new File(dir, name).toPath(), StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                    ok = true;
                    Log.i("Herald", "font " + family + " " + weight + " downloaded (" + data.length + " bytes)");
                } catch (IOException | RuntimeException failure) {
                    Log.w("Herald", "font " + family + " " + weight + " failed: " + failure.getMessage());
                } finally {
                    synchronized (Fonts.this) {
                        pending.remove(name);
                        boolean firstFailure = !ok && failedAt.put(name, SystemClock.elapsedRealtime()) == null;
                        // A family without this weight uses its regular file from now on.
                        changed = ok || firstFailure && weight != 400;
                        if (changed) changes++;
                    }
                }
                if (changed) ready.run();
            });
        } catch (RejectedExecutionException busy) { pending.remove(name); }
    }

    /** An HTTPS GET from Google Fonts' hosts only, without redirects, within a size limit. */
    private static byte[] get(String address, long limit) throws IOException {
        URL url = new URL(address);
        if (!"https".equals(url.getProtocol())
                || !("fonts.googleapis.com".equals(url.getHost()) || "fonts.gstatic.com".equals(url.getHost())))
            throw new IOException("not a Google Fonts address");
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(15000);
            connection.setInstanceFollowRedirects(false);
            // An Android user agent gets TrueType, which Typeface can load, rather than WOFF2.
            connection.setRequestProperty("User-Agent", "Dalvik/2.1.0 (Herald)");
            if (connection.getResponseCode() != 200) throw new IOException("status " + connection.getResponseCode());
            if (connection.getContentLengthLong() > limit) throw new IOException("too large");
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                for (int n; (n = in.read(buffer)) != -1; ) {
                    if (out.size() + n > limit) throw new IOException("too large");
                    out.write(buffer, 0, n);
                }
                return out.toByteArray();
            }
        } finally { connection.disconnect(); }
    }

}
