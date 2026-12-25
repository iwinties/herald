package co.tbrkr.herald;

/**
 * Hands camera pictures from the thread that reads the socket to the thread that decodes them and keeps only
 * the newest. Reading and decoding on one thread left every picture a slow decoder missed queued in the socket
 * and the server, so the view fell seconds behind live. Pure.
 */
final class NewestFrame {
    private byte[] waiting;
    private boolean decoding, painting, closed;

    /**
     * Reader: replaces the waiting picture and never waits for the decoder. While a decoded picture still waits
     * for the main thread both are dropped, because the first one after the paint is newer.
     */
    synchronized void offer(byte[] frame) {
        if (closed) return;
        waiting = painting && !decoding ? null : frame;
        notifyAll();
    }

    /** Decoder: done with the last picture; waits for the next, held back while one is still to paint. Null ends it. */
    synchronized byte[] take() throws InterruptedException {
        decoding = false;
        notifyAll();
        while (!closed && (waiting == null || painting)) wait();
        byte[] frame = waiting;
        waiting = null;
        decoding = frame != null;
        return frame;
    }

    /** True while a decoded picture waits for the main thread. */
    synchronized void painting(boolean now) {
        painting = now;
        notifyAll();
    }

    /** Reader: waits until the decoder has finished every picture it was offered, or the player ended. */
    synchronized void drain() {
        try {
            while (!closed && (decoding || waiting != null)) wait();
        } catch (InterruptedException released) {
            Thread.currentThread().interrupt();
        }
    }

    /** Ends the decoder and drops the waiting picture; later ones are ignored. */
    synchronized void close() {
        closed = true;
        waiting = null;
        notifyAll();
    }
}
