package co.tbrkr.herald;

import android.content.Context;
import android.net.wifi.WifiManager;
import java.io.IOException;
import java.net.InetAddress;
import java.util.List;
import java.util.function.BiConsumer;

/** Wi-Fi drops multicast answers to save power unless something asks for them, so a scan asks while it listens. */
final class CameraNet extends LanNet {
    private final Context context;

    CameraNet(Context context) { this.context = context.getApplicationContext(); }

    @Override void ask(List<Question> questions, long deadline, BiConsumer<InetAddress, byte[]> reply) throws IOException {
        WifiManager wifi = context.getSystemService(WifiManager.class);
        WifiManager.MulticastLock lock = wifi == null ? null : wifi.createMulticastLock("herald-cameras");
        if (lock != null) lock.acquire();
        try { super.ask(questions, deadline, reply); }
        finally { if (lock != null && lock.isHeld()) lock.release(); }
    }
}
