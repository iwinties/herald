package co.tbrkr.herald;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.os.Looper;
import android.util.Log;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Probes MediaCodecList once per process on a background thread so debug decoder metrics never
 * enumerate vendor codecs on the main thread (avoids MediaTek Android 8 deadlocks while Live TV
 * holds a hardware decoder). All lookups are lock-free and never block the main thread.
 */
final class DecoderPolicy {
    private static final String[] MIME_TYPES = {
            "video/avc", "video/hevc", "video/x-vnd.on2.vp8", "video/x-vnd.on2.vp9", "video/av01"
    };
    private static final String[] CODEC_KEYS = {"h264", "h265", "vp8", "vp9", "av1"};

    private static final ConcurrentHashMap<String, Integer> hwByName = new ConcurrentHashMap<>();
    private static final CountDownLatch probed = new CountDownLatch(1);
    private static volatile Map<String, Object> summary = Collections.singletonMap("probed", false);
    private static volatile boolean probeSucceeded;
    private static boolean started;

    private DecoderPolicy() {}

    static void prime() {
        synchronized (DecoderPolicy.class) {
            if (started) return;
            started = true;
        }
        Thread probe = new Thread(() -> {
            try {
                boolean[] present = new boolean[CODEC_KEYS.length];
                boolean[] hasHw = new boolean[CODEC_KEYS.length];
                boolean[] hasSw = new boolean[CODEC_KEYS.length];
                MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos();
                for (MediaCodecInfo info : infos) {
                    if (info.isEncoder()) continue;
                    String name = info.getName();
                    if (name == null) continue;
                    Integer hw = null;
                    if (Build.VERSION.SDK_INT >= 29) {
                        if (info.isHardwareAccelerated()) hw = 1;
                        else if (info.isSoftwareOnly()) hw = 0;
                    } else if (MediaState.softwareDecoder(name, false)) {
                        hw = 0;
                    }
                    if (hw != null) hwByName.put(name, hw);
                    String[] types = info.getSupportedTypes();
                    if (types == null) continue;
                    for (String type : types) {
                        if (type == null) continue;
                        int idx = codecIndex(type);
                        if (idx < 0) continue;
                        present[idx] = true;
                        if (hw != null) {
                            if (hw == 1) hasHw[idx] = true;
                            else if (hw == 0) hasSw[idx] = true;
                        }
                    }
                }
                Map<String, Object> next = new LinkedHashMap<>();
                next.put("probed", true);
                for (int i = 0; i < CODEC_KEYS.length; i++) {
                    String key = CODEC_KEYS[i];
                    next.put(key, present[i]);
                    if (Build.VERSION.SDK_INT >= 29) {
                        next.put(key + "_hw", hasHw[i]);
                        next.put(key + "_sw", hasSw[i]);
                    } else {
                        // On API 26-28 vendor hardware acceleration is not positively identifiable: omit _hw.
                        if (hasSw[i]) next.put(key + "_sw", true);
                        else if (!present[i]) next.put(key + "_sw", false);
                    }
                }
                summary = Collections.unmodifiableMap(next);
                probeSucceeded = true;
            } catch (RuntimeException | LinkageError unavailable) {
                Log.w("Herald", "codec probe failed: " + unavailable.getMessage());
            } finally {
                probed.countDown();
            }
        }, "herald-decoder-probe");
        probe.setDaemon(true);
        probe.start();
    }

    private static int codecIndex(String mime) {
        String lower = mime.toLowerCase(Locale.ROOT);
        for (int i = 0; i < MIME_TYPES.length; i++) {
            if (MIME_TYPES[i].equals(lower)) return i;
        }
        return -1;
    }

    /** Non-blocking hardware-acceleration flag (1 = hardware, 0 = software, null = unknown). */
    static Integer isHardware(String name) {
        if (name == null) return null;
        Integer cached = hwByName.get(name);
        if (cached != null) return cached;
        return MediaState.softwareDecoder(name, false) ? 0 : null;
    }

    /** Lock-free snapshot of probed per-codec HW/SW capability flags for herald_diag_v1. */
    static Map<String, Object> codecSummary() {
        return new LinkedHashMap<>(summary);
    }

    /** Off-main-thread wait for background MediaCodecList enumeration to finish and succeed. */
    static boolean awaitProbed(long timeoutMs) {
        prime();
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return probed.getCount() == 0 && probeSucceeded;
        }
        try {
            return probed.await(Math.max(0L, timeoutMs), TimeUnit.MILLISECONDS) && probeSucceeded;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static boolean probeFinished() {
        return probed.getCount() == 0;
    }
}
