package co.tbrkr.herald;

import android.content.Context;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.view.ViewGroup;
import android.widget.ImageView;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static co.tbrkr.herald.PureTest.check;
import static co.tbrkr.herald.PureTest.eq;
import static co.tbrkr.herald.PureTest.pass;

/**
 * The real MjpegPlayer against a scripted camera on loopback, on the Android test doubles in
 * app/test/android-stubs. The test decides when a decode ends and when the main thread runs, so every check is
 * about order, not speed. A connection the player closes, or a new one it opens, tells how far it has read.
 * tools/build.sh compiles and runs it; nothing here is packaged.
 */
public final class MjpegPlayerTest {
    private static final int GARBAGE = -1;

    private MjpegPlayerTest() {}

    public static void main(String[] args) throws Exception {
        try {
            slowDecoderShowsTheNewestFrame();
            onePictureWaitsToPaint();
            frameRateCapDropsInsteadOfDelaying();
            badFramesAreSkipped();
            lastFrameComesBeforeTheFailure();
            hungDecoderStalls();
            releaseEndsEverything();
            snapshotsNeedNoDecoderThread();
        } finally {
            BitmapFactory.onDecode = null;
        }
        // Handler threads and sockets are daemons or closed; nothing to wait for.
        System.exit(0);
    }

    /** The camera's side of one connection. */
    private static final class Link {
        final Socket socket;
        final BufferedReader in;
        final OutputStream out;

        Link(Socket socket, String contentType) throws IOException {
            this.socket = socket;
            socket.setSoTimeout(10_000);
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            for (String line; (line = in.readLine()) != null && !line.isEmpty(); ) {}
            out = socket.getOutputStream();
            if (contentType != null) {
                out.write(("HTTP/1.0 200 OK\r\nContent-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            }
        }

        static byte[] jpeg(int frame) {
            if (frame == GARBAGE) return "not a picture".getBytes(StandardCharsets.ISO_8859_1);
            return new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) (frame >> 8), (byte) frame, (byte) 0xFF, (byte) 0xD9};
        }

        Link send(int... frames) throws IOException {
            for (int frame : frames) {
                byte[] jpeg = jpeg(frame);
                out.write(("--b\r\nContent-Length: " + jpeg.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(jpeg);
                out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
            }
            return this;
        }

        /** Ends the stream and waits until the player has read all of it and closed its side. */
        void end(String what) throws IOException {
            socket.shutdownOutput();
            closed(what);
        }

        void closed(String what) throws IOException {
            try {
                while (in.read() >= 0) {}
            } catch (java.net.SocketTimeoutException open) {
                throw new AssertionError(what);
            } catch (IOException reset) {
                // Closed as well.
            }
            socket.close();
        }
    }

    /** One player with its camera, screen and MediaState. */
    private static final class Rig implements AutoCloseable {
        final ServerSocket camera = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
        final String url = "http://127.0.0.1:" + camera.getLocalPort() + "/";
        final String id;
        final List<Integer> decoded = Collections.synchronizedList(new ArrayList<>());
        final List<String> receipts = new ArrayList<>();
        final List<Integer> stills = new ArrayList<>();
        final ViewGroup screen = new ViewGroup();
        final MediaState state;
        final MjpegPlayer player;
        ImageView view;
        long reported;
        /** The decode of this frame blocks until gate opens. */
        volatile int hold;
        volatile CountDownLatch gate = new CountDownLatch(1);

        Rig(String id, boolean snapshots, long minFrameMs) throws IOException {
            this.id = id;
            Handler.resetForTest();
            camera.setSoTimeout(10_000);
            BitmapFactory.onDecode = frame -> {
                decoded.add(frame);
                if (frame == 666) throw new IllegalArgumentException("scripted decoder error");
                // Like a native decode, this one cannot be interrupted.
                while (frame == hold && gate.getCount() > 0) {
                    try { gate.await(); } catch (InterruptedException released) { continue; }
                }
            };
            PureTest.Fake tv = new PureTest.Fake();
            state = new MediaState(PureTest.videoSpec(tv, Json.fields("mjpeg", url)), tv, new MediaState.Output() {
                @Override public void releasePlayer() { player().release(); }
                @Override public void show(boolean playing, String caption) {}
                @Override public void receipt(String what, boolean afterFirstFrame, String failure, String fallback) {
                    receipts.add(what + (afterFirstFrame ? " after a frame" : ""));
                }
            });
            player = new MjpegPlayer(new Context(), id, url, snapshots, 1280, minFrameMs, state, new MjpegPlayer.Surface() {
                @Override public void attach(ImageView v) { view = v; screen.addView(v); }
                @Override public void size(int width, int height) {}
                @Override public void frames(long count) { reported = count; }
                @Override public void still(android.graphics.Bitmap frame) { stills.add(frame.frame); }
            });
        }

        private MjpegPlayer player() { return player; }

        Link accept() throws IOException { return new Link(camera.accept(), "multipart/x-mixed-replace; boundary=b"); }

        List<String> threads() {
            List<String> alive = new ArrayList<>();
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                if (t.isAlive() && (t.getName().equals("herald-mjpeg-" + id) || t.getName().equals("herald-mjpeg-decode-" + id))) alive.add(t.getName());
            }
            return alive;
        }

        /** The decoder, if this player has one, waits for a frame or the main thread. */
        boolean idle() {
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                if (t.getName().equals("herald-mjpeg-decode-" + id) && t.getState() != Thread.State.WAITING) return false;
            }
            return true;
        }

        @Override public void close() throws Exception {
            gate.countDown();
            player.release();
            camera.close();
            until(() -> threads().isEmpty(), id + ": threads outlive the player");
        }
    }

    /** Waits without running the main thread. */
    private static void until(BooleanSupplier done, String what) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > end) throw new AssertionError(what);
            Thread.sleep(1);
        }
    }

    /** Waits while the main thread runs what is due. */
    private static void onMain(BooleanSupplier done, String what) throws InterruptedException {
        until(() -> { Handler.runDue(); return done.getAsBoolean(); }, what);
    }

    private static void slowDecoderShowsTheNewestFrame() throws Exception {
        try (Rig r = new Rig("slow", false, 0)) {
            r.hold = 1;
            r.player.start(null, null);
            Link link = r.accept().send(1);
            until(() -> r.decoded.contains(1), "first frame decodes");
            for (int frame = 2; frame <= 40; frame++) link.send(frame);
            link.end("frames queue in the socket while one decodes");
            r.gate.countDown();
            onMain(() -> r.view.painted.size() == 2, "the picture after a slow decode");
            eq(List.of(1, 40), r.view.painted, "a slow decoder goes on with the newest frame, not the oldest waiting one");
            // The player reconnects once the last frame is decoded, not before.
            r.accept();
            eq(List.of(1, 40), r.decoded, "decoded before the reconnect");
        }
        pass("MJPEG keeps reading while a frame decodes and goes on with the newest one");
    }

    private static void onePictureWaitsToPaint() throws Exception {
        try (Rig r = new Rig("paint", false, 0)) {
            r.player.start(null, null);
            Link link = r.accept().send(1);
            until(() -> Handler.queuedForTest() == 1, "first picture waits for the main thread");
            until(() -> r.idle(), "nothing decodes any more");
            link.send(2, 3).end("a busy main thread stops the reader");
            Link next = r.accept();
            eq(List.of(1), r.decoded, "no decode while a picture waits to paint");
            eq(1, Handler.queuedForTest(), "one picture queued on the main thread");
            onMain(() -> r.view.painted.size() == 1, "the picture that waited");
            next.send(4);
            onMain(() -> r.view.painted.size() == 2, "the picture after a busy main thread");
            eq(List.of(1, 4), r.view.painted, "the first frame after the paint, not one from before it");
        }
        pass("MJPEG decodes nothing while a picture waits for the main thread");
    }

    private static void frameRateCapDropsInsteadOfDelaying() throws Exception {
        try (Rig r = new Rig("cap", false, 100)) {
            r.player.start(null, null);
            r.accept().send(1).end("read");
            // Each new connection says the last frame of the one before was decoded or dropped.
            Link second = r.accept();
            Handler.advance(99);
            second.send(2).end("read");
            Link third = r.accept();
            Handler.advance(1);
            eq(List.of(1), r.decoded, "a frame under the cap is dropped, not decoded late");
            third.send(3).end("read");
            onMain(() -> r.view.painted.size() == 2, "a picture once the cap allows one");
            eq(List.of(1, 3), r.view.painted, "painted under the frame rate cap");
            eq(List.of(1), r.stills, "one still for the last seen picture");
            Link fourth = r.accept();
            Handler.advance(4900);
            fourth.send(4).end("read");
            onMain(() -> r.view.painted.size() == 3, "third picture");
            eq(List.of(1, 4), r.stills, "the next still after 5 s");
        }
        pass("MJPEG drops frames under the frame rate cap and keeps a still every 5 s");
    }

    private static void badFramesAreSkipped() throws Exception {
        try (Rig r = new Rig("bad", false, 0)) {
            r.player.start(null, null);
            r.accept().send(666).end("read");
            r.accept().send(GARBAGE).end("read");
            r.accept().send(7);
            onMain(() -> r.view.painted.size() == 1, "a good frame after two bad ones");
            eq(List.of(7), r.view.painted, "only the good frame");
            onMain(() -> r.reported == 1, "bad frames are not counted");
            eq(List.of("playing"), r.receipts, "first frame reported once");
        }
        pass("MJPEG skips a frame that cannot be decoded");
    }

    private static void lastFrameComesBeforeTheFailure() throws Exception {
        try (Rig r = new Rig("last", false, 0)) {
            r.hold = 1;
            r.player.start(null, null);
            Link link = r.accept().send(1);
            until(() -> r.decoded.contains(1), "the only frame decodes");
            link.socket.shutdownOutput();
            r.gate.countDown();
            Link refused = new Link(r.camera.accept(), null);
            refused.out.write("HTTP/1.0 503 Busy\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            refused.socket.close();
            onMain(() -> r.receipts.size() == 2, "the failure");
            eq(List.of("playing", "failed after a frame"), r.receipts, "the picture counts before the failure");
            until(() -> r.threads().isEmpty(), "threads end after a failure");
        }
        pass("MJPEG shows the last frame before it reports a lost camera");
    }

    private static void hungDecoderStalls() throws Exception {
        try (Rig r = new Rig("hung", false, 0)) {
            r.hold = 2;
            r.player.start(null, null);
            Link link = r.accept().send(1);
            onMain(() -> r.reported == 1, "first frame reported");
            link.send(2);
            until(() -> r.decoded.contains(2), "second decode hangs");
            StallWatch watch = new StallWatch(StallWatch.WEB_SHOW_MS, StallWatch.END_MS);
            List<Integer> changes = new ArrayList<>();
            for (int second = 0; second <= 30; second++) {
                link.send(3 + second);
                int change = watch.sample(second * 1000L, r.reported);
                if (change >= 0) changes.add(change);
                Handler.advance(1000);
            }
            eq(List.of(StallWatch.STALLED, StallWatch.ENDED), changes, "a hung decoder stalls the picture although frames arrive");
        }
        pass("MJPEG frames that only arrive do not count, so a hung decoder is noticed");
    }

    private static void releaseEndsEverything() throws Exception {
        // During a decode, with another frame waiting.
        try (Rig r = new Rig("release-decode", false, 0)) {
            r.hold = 1;
            r.player.start(null, null);
            Link link = r.accept().send(1);
            until(() -> r.decoded.contains(1), "decode started");
            link.send(2);
            r.player.release();
            link.closed("the socket outlives release() during a decode");
            r.gate.countDown();
            until(() -> r.threads().isEmpty(), "a thread outlives release() after its decode");
            Handler.runDue();
            eq(List.of(1), r.decoded, "nothing decodes after release()");
            eq(List.of(), r.view.painted, "nothing paints after release()");
            eq(null, r.view.getParent(), "the picture leaves the screen");
            eq(0, Handler.queuedForTest(), "nothing stays queued on the main thread");
        }
        // Between the end of one connection and the next.
        try (Rig r = new Rig("release-reconnect", false, 0)) {
            r.hold = 1;
            r.player.start(null, null);
            Link link = r.accept().send(1);
            until(() -> r.decoded.contains(1), "decode started");
            link.socket.shutdownOutput();
            r.player.release();
            r.gate.countDown();
            until(() -> r.threads().isEmpty(), "threads outlive release() before a reconnect");
            r.camera.setSoTimeout(1);
            try {
                r.camera.accept();
                throw new AssertionError("a released player reconnected");
            } catch (java.net.SocketTimeoutException none) {
                // Right.
            }
        }
        // While the camera has not answered yet.
        try (Rig r = new Rig("release-connect", false, 0)) {
            r.player.start(null, null);
            Link silent = new Link(r.camera.accept(), null);
            r.player.release();
            silent.closed("the socket outlives release() during a connect");
            until(() -> r.threads().isEmpty(), "the reader outlives release() during a connect");
        }
        // Right after start(), before the reader runs: the probe's open connection still closes.
        for (int i = 0; i < 20; i++) {
            try (Rig r = new Rig("release-start", false, 0)) {
                HttpURLConnection probed = (HttpURLConnection) new URL(r.url).openConnection();
                Thread asks = new Thread(() -> {
                    try { probed.getResponseCode(); } catch (IOException e) { throw new AssertionError(e); }
                });
                asks.start();
                Link link = r.accept();
                asks.join();
                r.player.start(probed, "multipart/x-mixed-replace; boundary=b");
                r.player.release();
                link.closed("the probe's socket outlives release()");
            }
        }
        pass("MJPEG release() ends the threads, the socket and the picture during a decode, a connect and a reconnect");
    }

    private static void snapshotsNeedNoDecoderThread() throws Exception {
        try (Rig r = new Rig("snapshot", true, 1000)) {
            r.player.start(null, null);
            for (int frame = 1; frame <= 2; frame++) {
                Link link = new Link(r.camera.accept(), "image/jpeg");
                link.out.write(Link.jpeg(frame));
                link.end("snapshot read");
            }
            onMain(() -> r.view.painted.size() == 2, "both snapshots");
            eq(List.of(1, 2), r.view.painted, "every snapshot decodes, cap or not");
            check(!r.threads().contains("herald-mjpeg-decode-" + r.id), "snapshots start no decoder thread");
        }
        pass("Snapshot polling decodes every picture on its own thread");
    }
}
