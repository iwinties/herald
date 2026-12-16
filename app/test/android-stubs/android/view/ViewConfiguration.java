package android.view;

/** Android's defaults since API 31. */
public class ViewConfiguration {
    public static int getLongPressTimeout() { return 400; }

    public static int getDoubleTapTimeout() { return 300; }

    public static int getKeyRepeatTimeout() { return 400; }

    public static int getKeyRepeatDelay() { return 50; }
}
