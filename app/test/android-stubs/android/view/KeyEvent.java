package android.view;

public class KeyEvent {
    public static final int KEYCODE_UNKNOWN = 0;
    public static final int KEYCODE_BACK = 4;
    public static final int KEYCODE_DPAD_CENTER = 23;
    public static final int KEYCODE_VOLUME_UP = 24;
    public static final int KEYCODE_VOLUME_DOWN = 25;
    public static final int KEYCODE_VOLUME_MUTE = 164;
    public static final int KEYCODE_PROG_RED = 183;
    public static final int ACTION_DOWN = 0;
    public static final int ACTION_UP = 1;
    public static final int FLAG_CANCELED = 0x20;

    private final long downTime, eventTime;
    private final int action, code, repeat, deviceId, flags;

    public KeyEvent(long downTime, long eventTime, int action, int code, int repeat, int metaState, int deviceId,
            int scancode) {
        this(downTime, eventTime, action, code, repeat, metaState, deviceId, scancode, 0);
    }

    public KeyEvent(long downTime, long eventTime, int action, int code, int repeat, int metaState, int deviceId,
            int scancode, int flags) {
        this.downTime = downTime;
        this.eventTime = eventTime;
        this.action = action;
        this.code = code;
        this.repeat = repeat;
        this.deviceId = deviceId;
        this.flags = flags;
    }

    public static String keyCodeToString(int keyCode) {
        switch (keyCode) {
            case KEYCODE_BACK: return "KEYCODE_BACK";
            case KEYCODE_DPAD_CENTER: return "KEYCODE_DPAD_CENTER";
            case KEYCODE_PROG_RED: return "KEYCODE_PROG_RED";
            default: return Integer.toString(keyCode);
        }
    }

    public final int getKeyCode() { return code; }

    public final int getAction() { return action; }

    public final int getRepeatCount() { return repeat; }

    public final int getDeviceId() { return deviceId; }

    public final InputDevice getDevice() { return InputDevice.getDevice(deviceId); }

    public final long getDownTime() { return downTime; }

    public final long getEventTime() { return eventTime; }

    public final boolean isCanceled() { return (flags & FLAG_CANCELED) != 0; }
}
