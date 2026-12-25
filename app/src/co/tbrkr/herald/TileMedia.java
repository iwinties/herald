package co.tbrkr.herald;

import java.util.ArrayList;
import java.util.List;

/**
 * Geometry of tile pictures and graphs. tizen/receiver/core/TileMedia.cs and pro-worker/public/tile-media.mjs hold the
 * same rules; tests/fixtures/tile_media_r1.json checks all three.
 */
final class TileMedia {
    static final int SCRIM_TOP = 0x66, SCRIM_BOTTOM = 0xB3, SCRIM_OFF = 0x1A;
    static final int LINE_ALPHA = 0x99, FILL_ALPHA = 0x26, SUBLABEL_ALPHA = 0xCC;
    /** Where the highest point of a graph lies in its tile. The text of a square or control tile ends there. */
    static final float GRAPH_TOP = 0.70f;

    private TileMedia() {}

    private static boolean full(String variant, boolean compact, boolean sculpted) {
        return !compact && !sculpted
                && ("square".equals(variant) || "tile".equals(variant) || "quick_control".equals(variant));
    }

    /** Where the picture goes. Small tiles and Looks that draw their own tile keep it in the icon's place. */
    static String mode(String variant, boolean compact, boolean sculpted, String fit) {
        return "background".equals(fit) && full(variant, compact, sculpted) ? "background" : "icon";
    }

    /** Side of a picture shown in place of the icon. */
    static int side(String variant, boolean compact, boolean sculpted, double icon, double height) {
        boolean full = full(variant, compact, sculpted), control = "quick_control".equals(variant);
        double grow = full ? 1.6 : 1.25;
        // A control stacks its name and value below the picture, so it has the least room.
        double most = full && control ? 0.32 : !compact && (control || "square".equals(variant)) ? 0.42 : 0.72;
        return (int) Math.max(1, Math.min(Math.floor(icon * grow + 0.5), Math.floor(height * most)));
    }

    static float radius(String shape, int side) {
        return "square".equals(shape) ? 0f : "rounded".equals(shape) ? side * 0.28f : side / 2f;
    }

    static boolean showsGraph(String variant, boolean compact, boolean sculpted, boolean meter) {
        return !meter && full(variant, compact, sculpted);
    }

    /** The graph as separate lines of x0, y0, x1, y1 and so on. A gap in the points starts a new line. */
    static List<float[]> runs(List<?> points, float width, float height) {
        List<float[]> runs = new ArrayList<>();
        int count = points.size();
        for (int start = 0; start < count; start++) {
            if (points.get(start) == null) continue;
            int end = start;
            while (end < count && points.get(end) != null) end++;
            float[] run = new float[(end - start) * 2];
            for (int i = start; i < end; i++) {
                run[(i - start) * 2] = i * width / (count - 1);
                run[(i - start) * 2 + 1] = height * (0.92f - ((Number) points.get(i)).floatValue() / 1000f * (0.92f - GRAPH_TOP));
            }
            runs.add(run);
            start = end;
        }
        return runs;
    }

    static float lineWidth(float screenHeight) { return Math.max(2f, screenHeight * 0.0022f); }
}
