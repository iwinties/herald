package android.os;

public final class Process {
    private static volatile int uid = 10_000;

    private Process() {}

    public static int myUid() { return uid; }

    /** Test hook: the app whose code runs next. */
    public static void setMyUidForTest(int value) { uid = value; }
}
