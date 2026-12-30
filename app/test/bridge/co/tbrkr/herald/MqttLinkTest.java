package co.tbrkr.herald;

import android.content.SharedPreferences;
import android.os.Handler;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static co.tbrkr.herald.BridgeHostTest.check;
import static co.tbrkr.herald.BridgeHostTest.eq;

/**
 * The real MqttLink and Paho against a broker on 127.0.0.1. The worker's queue is the virtual-time
 * Handler of app/test/android-stubs: nothing runs, and no tick comes due, until a test says so.
 * A wait here is only for the socket and Paho's own threads. tools/build.sh compiles and runs it.
 */
public final class MqttLinkTest {
    private static final String ID = "0123456789abcdef";

    private MqttLinkTest() {}

    /** QoS 0 and 1, one line per publication ("topic payload"), in the order they arrive. */
    private static final class Broker {
        final List<String> got = new ArrayList<>();
        private final List<Socket> open = new ArrayList<>(), dead = new ArrayList<>();
        volatile int port, connects;
        volatile boolean refuse;
        private ServerSocket server;

        Broker() throws IOException { start(); }

        void start() throws IOException {
            ServerSocket s = new ServerSocket();
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            server = s;
            port = s.getLocalPort();
            daemon(() -> {
                while (true) {
                    Socket c = s.accept();
                    synchronized (open) { open.add(c); }
                    daemon(() -> serve(c));
                }
            });
        }

        void stop() throws IOException {
            server.close();
            synchronized (open) {
                for (Socket c : open) c.close();
                open.clear();
            }
        }

        /** A power cut: the open connections stay as they are, and nothing answers on them again. */
        void vanish() { synchronized (open) { dead.addAll(open); } }

        private interface Io { void run() throws IOException; }

        private static void daemon(Io io) {
            Thread t = new Thread(() -> { try { io.run(); } catch (IOException closed) { /* a peer left */ } }, "test-broker");
            t.setDaemon(true);
            t.start();
        }

        private void serve(Socket c) throws IOException {
            DataInputStream in = new DataInputStream(new BufferedInputStream(c.getInputStream()));
            OutputStream out = c.getOutputStream();
            while (true) {
                int head = in.readUnsignedByte(), size = 0, shift = 0, b;
                do {
                    b = in.readUnsignedByte();
                    size |= (b & 127) << shift;
                    shift += 7;
                } while ((b & 128) != 0);
                byte[] p = new byte[size];
                in.readFully(p);
                synchronized (open) { if (dead.contains(c)) continue; }
                switch (head >> 4) {
                    case 1:
                        // Paho follows a refused MQTT 3.1.1 connect with a 3.1 one: count the attempt once.
                        if (p[2 + ((p[0] & 255) << 8 | p[1] & 255)] == 4) connects++;
                        out.write(new byte[]{0x20, 2, 0, (byte)(refuse ? 5 : 0)});
                        break;
                    case 3:
                        int topic = (p[0] & 255) << 8 | p[1] & 255, at = 2 + topic;
                        if ((head >> 1 & 3) > 0) {
                            out.write(new byte[]{0x40, 2, p[at], p[at + 1]});
                            at += 2;
                        }
                        synchronized (got) {
                            got.add(new String(p, 2, topic, StandardCharsets.UTF_8) + " " + new String(p, at, size - at, StandardCharsets.UTF_8));
                        }
                        break;
                    case 8: out.write(new byte[]{(byte)0x90, 3, p[0], p[1], 1}); break;
                    case 12: out.write(new byte[]{(byte)0xD0, 0}); break;
                    default:
                }
            }
        }

        /** Sends one QoS 0 message to every open connection. */
        void send(String topic, String payload) throws IOException {
            byte[] name = topic.getBytes(StandardCharsets.UTF_8), body = payload.getBytes(StandardCharsets.UTF_8);
            int size = 2 + name.length + body.length;
            ByteArrayOutputStream packet = new ByteArrayOutputStream();
            packet.write(0x30);
            for (; size > 127; size >>= 7) packet.write(size & 127 | 128);
            packet.write(size);
            packet.write(name.length >> 8);
            packet.write(name.length);
            packet.write(name);
            packet.write(body);
            synchronized (open) { for (Socket c : open) c.getOutputStream().write(packet.toByteArray()); }
        }

        boolean has(String line) { synchronized (got) { return got.contains(line); } }

        /** Payloads on a topic so far. */
        List<Map<String, Object>> on(String topic) {
            List<Map<String, Object>> rows = new ArrayList<>();
            synchronized (got) { for (String line : got) if (line.startsWith(topic + " ")) rows.add(Json.parse(line.substring(topic.length() + 1))); }
            return rows;
        }
    }

    private static final class Prefs implements SharedPreferences {
        private final Map<String, String> stored = new HashMap<>();

        public boolean getBoolean(String key, boolean fallback) { return fallback; }

        public int getInt(String key, int fallback) { return fallback; }

        public String getString(String key, String fallback) { return stored.getOrDefault(key, fallback); }

        public Editor edit() {
            return new Editor() {
                public Editor putBoolean(String key, boolean value) { return this; }

                public Editor putInt(String key, int value) { return this; }

                public Editor putString(String key, String value) {
                    stored.put(key, value);
                    return this;
                }

                public Editor remove(String key) {
                    stored.remove(key);
                    return this;
                }

                public void apply() {}

                public boolean commit() { return true; }
            };
        }
    }

    private static final class Tv {
        final Broker broker = new Broker();
        final HeraldService service = HeraldService.startForTest();
        final EventLog events = service.events();
        final MqttLink link;

        Tv(boolean enabled, boolean refuse) throws IOException {
            Handler.resetForTest();
            broker.refuse = refuse;
            link = new MqttLink(service, new Prefs(), events, ID, config(enabled, "herald"));
            Handler.runDue();
        }

        Map<String, Object> config(boolean enabled, String base) {
            return Json.fields("enabled", enabled, "host", "127.0.0.1", "port", (double)broker.port, "tls", false, "username", "", "password", "",
                    "base_topic", base, "commands", true, "discovery", false, "discovery_prefix", "homeassistant");
        }

        static Tv connected() throws Exception {
            Tv tv = new Tv(true, false);
            tv.reconnected();
            return tv;
        }

        void reconnected() throws Exception { settle(() -> link.status().equals("connected"), "connected"); }

        void press(String card) { events.add("card.button", Json.fields("id", card, "button", "open")); }

        void close() throws IOException {
            link.close();
            Handler.runDue();
            Handler.resetForTest();
            broker.stop();
            HeraldService.stopForTest();
        }
    }

    /** Runs what is due, with the clock still, until the socket side has caught up. */
    private static void settle(BooleanSupplier done, String what) throws InterruptedException {
        long end = System.nanoTime() + 8_000_000_000L;
        while (true) {
            Handler.runDue();
            if (done.getAsBoolean()) return;
            if (System.nanoTime() > end) throw new AssertionError("never " + what);
            Thread.sleep(2);
        }
    }

    private static String root(String base) { return base + "/" + ID + "/"; }

    private static List<Object> cards(Broker broker, String base) {
        List<Object> ids = new ArrayList<>();
        for (Map<String, Object> row : broker.on(root(base) + "button")) ids.add(row.get("card"));
        return ids;
    }

    private static void run() throws Exception {
        leavesAtOnce();
        burst();
        retryKept();
        outage();
        deadConnection();
        commands();
        settingsChange();
        offAndClosed();
    }

    private static void leavesAtOnce() throws Exception {
        Tv tv = Tv.connected();
        tv.press("door");
        eq(List.of(), cards(tv.broker, "herald"), "adding an event never publishes on the caller's thread");
        settle(() -> cards(tv.broker, "herald").size() == 1, "sent before the next tick");
        Map<String, Object> event = tv.broker.on(root("herald") + "event").get(0);
        eq("card.button", event.get("type"), "the event itself");
        eq(Json.fields("event_type", "button", "card", "door", "button", "open"), tv.broker.on(root("herald") + "button").get(0), "the button payload");
        tv.close();
        System.out.println("PASS mqtt link: a button press reaches the broker without waiting for the 500 ms tick");
    }

    private static void burst() throws Exception {
        Tv tv = Tv.connected();
        eq(1, Handler.queuedForTest(), "one tick waits");
        List<Object> want = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            tv.press("card" + i);
            want.add("card" + i);
        }
        eq(2, Handler.queuedForTest(), "200 events wait for one flush");
        settle(() -> cards(tv.broker, "herald").size() >= 200, "all sent");
        for (int i = 0; i < 20; i++) {
            tv.press("late" + i);
            want.add("late" + i);
            Handler.runDue();
        }
        eq(1, Handler.queuedForTest(), "a flush leaves no tick of its own behind");
        Handler.advance(5_000);
        eq(1, Handler.queuedForTest(), "still one tick");
        tv.press("last");
        want.add("last");
        settle(() -> cards(tv.broker, "herald").size() >= want.size(), "the last one sent");
        eq(want, cards(tv.broker, "herald"), "each press once, in order");
        double seq = 0;
        for (Map<String, Object> event : tv.broker.on(root("herald") + "event")) {
            eq(++seq, ((Number)event.get("seq")).doubleValue(), "each event once, in order");
        }
        tv.close();
        System.out.println("PASS mqtt link: a burst takes one flush, keeps its order, repeats nothing and leaves one tick");
    }

    private static void retryKept() throws Exception {
        Tv tv = new Tv(true, true);
        eq("error", tv.link.status(), "refused");
        for (int i = 0; i < 49; i++) {
            for (int n = 0; n < 20; n++) tv.press("busy");
            check(Handler.queuedForTest() <= 2, "no backlog without a broker");
            Handler.advance(100);
        }
        eq(1, tv.broker.connects, "events never shorten the 5 s retry");
        tv.broker.refuse = false;
        Handler.advance(600);
        eq(2, tv.broker.connects, "one retry after 5 s");
        tv.reconnected();
        eq(List.of(), cards(tv.broker, "herald"), "presses from before the connection stay unsent");
        tv.press("fresh");
        settle(() -> cards(tv.broker, "herald").equals(List.of("fresh")), "sent after the retry");
        tv.close();
        System.out.println("PASS mqtt link: events during a refused connection keep the 5 s retry and are not queued");
    }

    private static void outage() throws Exception {
        Tv tv = Tv.connected();
        tv.press("before");
        settle(() -> cards(tv.broker, "herald").size() == 1, "sent");
        tv.broker.stop();
        settle(() -> tv.link.status().equals("connecting"), "noticed the lost connection");
        for (int i = 0; i < 300; i++) tv.press("down");
        eq(2, Handler.queuedForTest(), "300 events without a broker wait for one flush");
        Handler.runDue();
        tv.broker.start();
        tv.reconnected(); // Paho's own reconnect, about a second.
        tv.press("after1");
        tv.press("after2");
        settle(() -> cards(tv.broker, "herald").size() >= 3, "sent after the reconnect");
        Handler.advance(3_000);
        eq(List.of("before", "after1", "after2"), cards(tv.broker, "herald"), "nothing repeated, reordered or replayed from the outage");
        tv.close();
        System.out.println("PASS mqtt link: a lost connection neither repeats events nor replays the ones from the outage");
    }

    private static void deadConnection() throws Exception {
        Tv tv = Tv.connected();
        Handler.advance(6_000);
        tv.press("quiet");
        settle(() -> cards(tv.broker, "herald").equals(List.of("quiet")), "sent after a quiet time");
        Handler.advance(6_000);
        eq(1, tv.broker.connects, "a broker that answers keeps its connection");

        tv.broker.vanish();
        tv.press("waited");
        long start = System.nanoTime();
        Handler.runDue();
        long ms = (System.nanoTime() - start) / 1_000_000;
        check(ms < 6_000, "noticed after " + ms + " ms");
        tv.press("without a connection");
        Handler.advance(500);
        eq(2, tv.broker.connects, "a new connection at once");
        tv.reconnected();
        settle(() -> cards(tv.broker, "herald").size() >= 2, "sent on the new connection");

        Handler.advance(6_000);
        tv.broker.vanish();
        tv.press("too late");
        Handler.runDue();
        tv.broker.refuse = true;
        Handler.advance(30_000);
        tv.broker.refuse = false;
        Handler.advance(5_500);
        tv.reconnected();
        tv.press("fresh");
        settle(() -> cards(tv.broker, "herald").size() >= 3, "sent after the long outage");
        eq(List.of("quiet", "waited", "fresh"), cards(tv.broker, "herald"), "each press once, and none that waited over 30 s");
        tv.close();
        System.out.println("PASS mqtt link: a press on a dead connection goes out once on the next one, unless that takes over 30 s");
    }

    // good-test: waiting for the result to leave held Paho's own thread until the connection was given up.
    private static void commands() throws Exception {
        Tv tv = Tv.connected();
        String result = root("herald") + "result";
        long start = System.nanoTime();
        for (int i = 1; i <= 3; i++) {
            int answers = i;
            tv.broker.send(root("herald") + "cmd/clear", "{}");
            settle(() -> tv.broker.on(result).size() == answers, "answered command " + i);
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        check(ms < 3_000, "three answers took " + ms + " ms");
        tv.press("after");
        settle(() -> cards(tv.broker, "herald").equals(List.of("after")), "sent after the commands");
        eq(1, tv.broker.connects, "a command keeps the connection");
        tv.close();
        System.out.println("PASS mqtt link: a command is answered at once and keeps the connection");
    }

    private static void settingsChange() throws Exception {
        Tv tv = Tv.connected();
        tv.link.configure(tv.config(true, "other"));
        tv.press("between");
        Handler.runDue();
        Handler.advance(500);
        tv.reconnected();
        settle(() -> tv.broker.connects == 2, "a new session");
        tv.press("new");
        settle(() -> cards(tv.broker, "other").size() == 1, "sent to the new topic");
        eq(List.of("new"), cards(tv.broker, "other"), "the new session starts at the present");
        eq(List.of(), cards(tv.broker, "herald"), "nothing goes to a session with old settings");
        eq(1, Handler.queuedForTest(), "one tick after the change");
        tv.close();
        System.out.println("PASS mqtt link: after a settings change no event goes to the replaced session");
    }

    private static void offAndClosed() throws Exception {
        Tv off = new Tv(false, false);
        off.press("unused");
        eq(1, Handler.queuedForTest(), "MQTT off: an event wakes nothing");
        eq(0, off.broker.connects, "MQTT off");
        off.close();

        Tv tv = Tv.connected();
        tv.link.close();
        int waiting = Handler.queuedForTest();
        tv.press("late");
        eq(waiting, Handler.queuedForTest(), "a closed link hears no more events");
        Handler.runDue();
        settle(() -> tv.broker.has(root("herald") + "availability offline"), "offline");
        Handler.advance(2_000);
        eq(List.of(), cards(tv.broker, "herald"), "nothing sent after close");
        eq(0, Handler.queuedForTest(), "no tick after close");
        tv.close();
        System.out.println("PASS mqtt link: nothing is woken while MQTT is off or after the link closed");
    }

    public static void main(String[] args) {
        int status = 0;
        try { run(); }
        catch (Throwable failed) {
            failed.printStackTrace();
            status = 1;
        }
        System.exit(status); // After a failure Paho's threads would keep the JVM alive.
    }
}
