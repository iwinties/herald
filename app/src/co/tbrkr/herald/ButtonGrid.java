package co.tbrkr.herald;

/** Logical button order is independent of screen direction. Four uses 2+2, five 3+2 and six 3+3. */
final class ButtonGrid {
    static final int MAX = 6;

    private ButtonGrid() {}

    static boolean compactIcons(String visibility, String corner, java.util.List<java.util.Map<String, Object>> buttons) {
        return ("on_focus".equals(visibility) || "floating".equals(visibility)) && !"bar".equals(corner)
                && !buttons.isEmpty() && buttons.stream()
                .allMatch(button -> button.containsKey("icon") && !button.containsKey("label"));
    }

    /** Only swap the built-in fullscreen pair. User-chosen icons keep their meaning. */
    static String icon(String name, String action, boolean expanded) {
        return expanded && "expand".equals(action) && "mdi:fullscreen".equals(name)
                ? "mdi:fullscreen-exit" : name;
    }

    static int columns(int count) { return count == 4 ? 2 : Math.min(count, 3); }

    /** -1 means the arrow belongs to the surrounding card, monitor or HUD. */
    static int next(int count, int selected, int key, boolean rtl) {
        if (selected < 0 || selected >= count) return -1;
        int split = columns(count);
        boolean top = selected < split;
        int start = top ? 0 : split;
        int end = top ? split : count;
        if (key == KeyPolicy.LEFT || key == KeyPolicy.RIGHT) {
            int next = selected + ((key == KeyPolicy.RIGHT) != rtl ? 1 : -1);
            return next >= start && next < end ? next : -1;
        }
        if (count == split || key != (top ? KeyPolicy.DOWN : KeyPolicy.UP)) return -1;
        int other = top ? count - split : split;
        // Project the button center onto the opposite row, including a shorter last row.
        return (top ? split : 0) + ((selected - start) * 2 + 1) * other / (2 * (end - start));
    }

    static int edge(int count, int selected, int key, boolean rtl) {
        int split = columns(count);
        boolean top = selected < split;
        return (key == KeyPolicy.RIGHT) != rtl ? (top ? 0 : split) : (top ? split : count) - 1;
    }
}
