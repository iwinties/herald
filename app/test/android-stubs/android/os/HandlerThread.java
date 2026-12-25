package android.os;

/** Never runs: its Handlers share the one virtual-time queue, which a test drains on its own thread. */
public class HandlerThread {
    public HandlerThread(String name) {}

    public void start() {}

    public Looper getLooper() { return Looper.getMainLooper(); }

    public boolean quit() { return true; }
}
