package co.tbrkr.herald;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.util.Log;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Probes MediaCodecList once per process on a background thread so debug decoder metrics never
 * enumerate vendor codecs on the main thread (avoids MediaTek Android 8 deadlocks while Live TV
 * holds a hardware decoder). All lookups are lock-free and never block the main thread.
 */
final class DecoderPolicy {
    private static final ConcurrentHashMap<String, Integer> hwByName = new ConcurrentHashMap<>();
    private static boolean started;

    private DecoderPolicy() {}

    static void prime() {
        synchronized (DecoderPolicy.class) {
            if (started) return;
            started = true;
        }
        Thread probe = new Thread(() -> {
            try {
                MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos();
                for (MediaCodecInfo info : infos) {
                    if (info.isEncoder()) continue;
                    String name = info.getName();
                    if (name == null) continue;
                    if (Build.VERSION.SDK_INT >= 29) {
                        if (info.isHardwareAccelerated()) hwByName.put(name, 1);
                        else if (info.isSoftwareOnly()) hwByName.put(name, 0);
                    } else if (MediaState.softwareDecoder(name, false)) {
                        hwByName.put(name, 0);
                    }
                }
            } catch (RuntimeException | LinkageError unavailable) {
                Log.w("Herald", "codec probe failed: " + unavailable.getMessage());
            }
        }, "herald-decoder-probe");
        probe.setDaemon(true);
        probe.start();
    }

    /** Non-blocking hardware-acceleration flag (1 = hardware, 0 = software, null = unknown). */
    static Integer isHardware(String name) {
        if (name == null) return null;
        Integer cached = hwByName.get(name);
        if (cached != null) return cached;
        return MediaState.softwareDecoder(name, false) ? 0 : null;
    }
}
