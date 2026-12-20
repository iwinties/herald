package co.tbrkr.herald;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Pixel geometry after text scaling and wrapping. Rectangles are x,y,width,height.
 * Only the caller can decide which windows may yield. Inputs are never mutated.
 */
final class SafePlacement {
    private final int left, top, right, bottom, gx, gy;
    private final List<int[]> blocked = new ArrayList<>();

    @SuppressWarnings("unchecked")
    SafePlacement(int width, int height, int[] insets, Map<String,Object> preset, List<int[]> occupied) {
        gx = (width + 99) / 100;
        gy = (height + 99) / 100;
        left = insets[0] + gx;
        top = insets[1] + gy;
        right = width - insets[2] - gx;
        int band = preset == null ? 0 : number(preset, "safe_bottom");
        bottom = Math.min(height - insets[3], height * (100 - band) / 100) - gy;
        if (preset != null) for (Map<String,Object> z : (List<Map<String,Object>>)preset.get("zones")) {
            int x = number(z, "x"), y = number(z, "y");
            int l = width * x / 100, t = height * y / 100;
            blocked.add(new int[]{l, t, (width * (x + number(z, "w")) + 99) / 100 - l,
                    (height * (y + number(z, "h")) + 99) / 100 - t});
        }
        blocked.addAll(occupied);
    }

    private static int number(Map<String,Object> row, String key) { return ((Number)row.get(key)).intValue(); }

    private boolean fits(int x, int y, int w, int h) {
        if (w <= 0 || h <= 0 || x < left || y < top || x > right - w || y > bottom - h) return false;
        for (int[] r : blocked) {
            if (r[2] <= 0 || r[3] <= 0) continue;
            if (x < r[0] + r[2] + gx && x + w + gx > r[0] &&
                    y < r[1] + r[3] + gy && y + h + gy > r[1]) return false;
        }
        return true;
    }

    /** Preferred, horizontal, vertical, diagonal, one remeasure. A fifth value flags compact. */
    int[] place(String corner, int[] size, int[] compact, int[] fixed, boolean urgent) {
        if (fixed != null && fits(fixed[0], fixed[1], size[0], size[1]))
            return new int[]{fixed[0], fixed[1], size[0], size[1], 0};
        boolean west = corner.endsWith("left"), north = !corner.startsWith("bottom");
        for (int pass = 0; pass <= (compact == null ? 0 : 1); pass++) {
            int[] measured = pass == 0 ? size : compact;
            int w = measured[0], h = measured[1];
            if (w <= 0 || h <= 0 || w > right - left || h > bottom - top) continue;
            for (int i = 0; i < 4; i++) {
                int x = west == ((i & 1) == 0) ? left : right - w;
                int y = north == ((i & 2) == 0) ? top : bottom - h;
                if (fits(x, y, w, h)) return new int[]{x, y, w, h, pass};
            }
            if (!urgent || pass == 0 && compact != null) continue;
            // A clear lane can start on a viewport edge or just beyond a reserved rectangle.
            List<Integer> xs = new ArrayList<>(), ys = new ArrayList<>();
            xs.add(west ? left : right - w);
            ys.add(north ? top : bottom - h);
            for (int[] r : blocked) {
                xs.add(west ? r[0] + r[2] + gx : r[0] - gx - w);
                ys.add(north ? r[1] + r[3] + gy : r[1] - gy - h);
            }
            for (int y : ys) for (int x : xs)
                if (fits(x, y, w, h)) return new int[]{x, y, w, h, pass};
        }
        return null;
    }
}
