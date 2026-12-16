package android.os;

/** One main looper; test threads are never looper threads. */
public final class Looper {
    private static final Looper MAIN = new Looper();

    private Looper() {}

    public static Looper getMainLooper() { return MAIN; }

    public static Looper myLooper() { return null; }
}
