package android.view;

import java.util.HashMap;
import java.util.Map;

public class InputDevice {
    private static final Map<Integer, InputDevice> DEVICES = new HashMap<>();
    private final String descriptor, name;

    private InputDevice(String descriptor, String name) {
        this.descriptor = descriptor;
        this.name = name;
    }

    public static InputDevice getDevice(int id) {
        synchronized (DEVICES) { return DEVICES.get(id); }
    }

    /** Test hook: a remote with this id. */
    public static void addForTest(int id, String descriptor, String name) {
        synchronized (DEVICES) { DEVICES.put(id, new InputDevice(descriptor, name)); }
    }

    public String getDescriptor() { return descriptor; }

    public String getName() { return name; }
}
