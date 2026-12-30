package co.tbrkr.herald;

import java.util.List;

/**
 * Geometry and opacity of click-through windows. Since Android 12 a touch passes through only while the windows
 * one app holds over that point combine to at most maxOpacity (0.80 unless the device changes it), as
 * 1 - product(1 - alpha). Windows count together only where they share a pixel.
 *
 * <p>Rectangles are {left, top, right, bottom} in display pixels with exclusive right and bottom edges.
 */
final class PassiveOverlay {
    /** The screen edge glow reaches this far in, unless a card sits closer to that edge. */
    static final float GLOW_BAND = .055f;
    /** A card closer to the edge than this doesn't thin the glow. It shares its opacity with it instead. */
    static final float GLOW_BAND_MIN = .02f;

    // TV-only systems can advertise a touchscreen as well (including the Android 16
    // TV image). Ordinary touch devices with optional Leanback support still pass
    // pointers through. A bounded TV card never needs to take D-pad focus.
    static boolean tvCard(int sdk, boolean television, boolean tvOnly, boolean touchscreen,
                          String layout, String placement, int opacity) {
        return sdk >= 31 && television && (tvOnly || !touchscreen) && opacity > 0 && !"fullscreen".equals(placement)
                && ("card".equals(layout) || "pill".equals(layout) || "strip".equals(layout));
    }

    static double combined(double... alphas) {
        double clear = 1d;
        for (double alpha : alphas) clear *= 1d - alpha;
        return 1d - clear;
    }

    /**
     * Opacity for each of this many equal windows over a base of the given combined opacity.
     * With no base a window gets the whole ceiling: the exact value WindowManager would clamp it to, so nothing is
     * clamped or logged. That holds while a leaving card crosses another for 180 ms too. Dimming every replaced
     * card would be visible, and only a tap in that moment is lost.
     */
    static float alpha(float maxOpacity, double base, int layers) {
        if (base <= 0d) return maxOpacity;
        return (float) Math.max(0d, 1d - Math.pow((1d - maxOpacity) / Math.max(.001, 1d - base),
                1d / Math.max(1, layers)) - .001);
    }

    static boolean overlap(int[] a, int[] b) {
        return a[0] < b[2] && b[0] < a[2] && a[1] < b[3] && b[1] < a[3];
    }

    /** The most windows over any one pixel of all.get(index), itself included. */
    static int layers(List<int[]> all, int index) {
        int[] own = all.get(index);
        int most = 1;
        // The deepest overlap always starts at some window's left edge and some window's top edge.
        for (int[] column : all) for (int[] row : all) {
            int x = Math.max(own[0], column[0]), y = Math.max(own[1], row[1]);
            if (x >= own[2] || y >= own[3]) continue;
            int here = 0;
            for (int[] r : all) if (x >= r[0] && x < r[2] && y >= r[1] && y < r[3]) here++;
            most = Math.max(most, here);
        }
        return most;
    }

    /**
     * Depth of the edge glow on each side {left, top, right, bottom}, 0 where the mode has none.
     * It gets thinner to stay clear of a card at its normal edge margin.
     */
    static int[] glowDepths(String mode, int screenW, int screenH, List<int[]> faces) {
        boolean frame = "frame".equals(mode), top = frame || "top".equals(mode), sides = frame || "edges".equals(mode);
        int band = Math.max(1, Math.round(GLOW_BAND * screenH)), least = Math.round(GLOW_BAND_MIN * screenH);
        int[] depths = {sides ? band : 0, top ? band : 0, sides ? band : 0, frame ? band : 0};
        for (int[] face : faces) {
            int[] room = {face[0], face[1], screenW - face[2], screenH - face[3]};
            for (int side = 0; side < 4; side++)
                if (room[side] >= least) depths[side] = Math.min(depths[side], room[side]);
        }
        return depths;
    }

    /** The glow's windows {left, top, right, bottom}: they never overlap and leave the middle open. Null for no side. */
    static int[][] glowStrips(int[] depths, int screenW, int screenH) {
        int l = depths[0], t = depths[1], r = depths[2], b = depths[3];
        return new int[][]{
                l == 0 ? null : new int[]{0, t, l, screenH - b},
                t == 0 ? null : new int[]{0, 0, screenW, t},
                r == 0 ? null : new int[]{screenW - r, t, screenW, screenH - b},
                b == 0 ? null : new int[]{0, screenH - b, screenW, screenH}};
    }

    private PassiveOverlay() {}
}
