package android.media;

import java.util.ArrayList;
import java.util.List;

public class AudioManager {
    public static final int ADJUST_LOWER = -1;
    public static final int ADJUST_RAISE = 1;
    public static final int USE_DEFAULT_STREAM_TYPE = Integer.MIN_VALUE;
    public static final int FLAG_SHOW_UI = 1;

    /** Test hook: recorded volume step directions. */
    public final List<Integer> adjustments = new ArrayList<>();

    public void adjustSuggestedStreamVolume(int direction, int suggestedStreamType, int flags) {
        adjustments.add(direction);
    }
}
