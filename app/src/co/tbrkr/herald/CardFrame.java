package co.tbrkr.herald;

/** All rectangles are in display pixels, with exclusive right and bottom edges. */
final class CardFrame {
    /** Keep the entire source frame inside the compact look's width and media height budget. */
    static int[] cameraSize(int limitWidth, int screenHeight, float aspect) {
        int limitHeight = Math.max(1, screenHeight / 2);
        int width = Math.max(1, Math.min(limitWidth, Math.round(limitHeight * aspect)));
        return new int[]{width, Math.max(1, Math.min(limitHeight, Math.round(width / aspect)))};
    }

    static int[] insets(int spread, int offset, int glow) {
        int side = Math.max(spread, glow);
        return new int[]{side, Math.max(spread - offset, glow), side, Math.max(spread + offset, glow)};
    }

    /**
     * How a nine-patch with corners of `border` and one flat pixel between them covers `length` pixels on one axis:
     * {from, to, at, end} for the start, the flat run and the end. Without room for whole corners they are cut in the
     * middle, so a corner is never scaled.
     */
    static int[][] patches(int border, int length) {
        int start = Math.min(border, length / 2), end = Math.min(border, length - start), size = 2 * border + 1;
        return new int[][]{{0, start, 0, start}, {border, border + 1, start, length - end}, {size - end, size, length - end, length}};
    }

    static int[][] place(String placement, int screenW, int screenH, int[][] contentSizes,
            boolean[] fullWidth, int gap, int[][] insets) {
        return place(placement, screenW, screenH, contentSizes, fullWidth, gap, insets,
                new int[contentSizes.length][2]);
    }

    // The renderer also needs the original content origin to clip the layers without shifting them.
    static int[][] place(String placement, int screenW, int screenH, int[][] contentSizes,
            boolean[] fullWidth, int gap, int[][] insets, int[][] origins) {
        int[] margins = new int[contentSizes.length];
        java.util.Arrays.fill(margins,3);
        return place(placement,screenW,screenH,contentSizes,fullWidth,gap,insets,origins,margins);
    }

    static int[][] place(String placement, int screenW, int screenH, int[][] contentSizes,
            boolean[] fullWidth, int gap, int[][] insets, int[][] origins, int[] margins) {
        int count = contentSizes.length;
        int total = Math.max(0, count - 1) * gap;
        for (int[] size : contentSizes) total += size[1];
        boolean top = placement.startsWith("top");
        boolean bottom = placement.startsWith("bottom");
        int cursor = top ? 0 : bottom ? screenH
                : Math.round((screenH - total) / 2f);
        int[][] windows = new int[count][4];
        for (int i = 0; i < count; i++) {
            int w = fullWidth[i] ? screenW : contentSizes[i][0];
            int h = contentSizes[i][1];
            int marginX = w == screenW ? 0 : Math.round(margins[i] * screenW / 100f);
            int marginY = Math.round(margins[i] * screenH / 100f);
            if (top) cursor = Math.max(cursor,marginY);
            if (bottom) cursor = Math.min(cursor,screenH-marginY);
            int x = placement.endsWith("left") ? marginX : placement.endsWith("right")
                    ? screenW - marginX - w : Math.round((screenW - w) / 2f);
            // An exact width can leave less room than the margins ask for. The card stays whole.
            x = Math.max(0, Math.min(x, screenW - w));
            int y = bottom ? cursor - h : cursor;
            if (h == screenH) y = 0;
            origins[i][0] = x;
            origins[i][1] = y;
            int[] edge = insets[i];
            int[] rect = windows[i];
            rect[0] = clamp(x - edge[0], screenW);
            rect[1] = clamp(y - edge[1], screenH);
            rect[2] = clamp(x + w + edge[2], screenW);
            rect[3] = clamp(y + h + edge[3], screenH);
            cursor = bottom ? y - gap : y + h + gap;
        }
        return windows;
    }

    static boolean shouldHideWebHeader(boolean hasWeb, boolean messageOnly, Object labelMode,
            String title, String message, String from, boolean hasMetrics) {
        return hasWeb
                && (messageOnly || !"category".equals(labelMode))
                && (title == null || title.trim().isEmpty())
                && (message == null || message.trim().isEmpty())
                && (from == null || from.trim().isEmpty())
                && !hasMetrics;
    }

    static boolean shouldAttachCopyOnToggle(boolean headerHidden, boolean expanded, boolean sideImage) {
        if (expanded) return !headerHidden;
        return sideImage || !headerHidden;
    }

    static int wallColumns(int n) { return n <= 1 ? 1 : n <= 4 ? 2 : 3; }

    static int wallRows(int n) { return (n + wallColumns(n) - 1) / wallColumns(n); }

    /** Largest 16:9 tile [w, h] that fits one wall grid slot inside (width, height). */
    static int[] wallBox(int n, int width, int height) {
        int count = Math.max(1, n), cols = wallColumns(count), rows = wallRows(count);
        int gap = Math.round(Math.min(width, height) * .01f);
        int slotW = Math.max(1, (width - gap * (cols - 1)) / cols);
        int slotH = Math.max(1, (height - gap * (rows - 1)) / rows);
        int w = Math.min(slotW, slotH * 16 / 9);
        return new int[]{w, w * 9 / 16};
    }

    /** Each cell's [x, y, w, h]: the largest 16:9 tile, centered in its grid slot. */
    static int[][] wallCells(int n, int width, int height) {
        int count = Math.max(1, n), cols = wallColumns(count), rows = wallRows(count);
        int gap = Math.round(Math.min(width, height) * .01f);
        int[] box = wallBox(count, width, height);
        int slotW = (width - gap * (cols - 1)) / cols, slotH = (height - gap * (rows - 1)) / rows;
        int[][] cells = new int[count][];
        for (int i = 0; i < count; i++)
            cells[i] = new int[]{i % cols * (slotW + gap) + (slotW - box[0]) / 2,
                    i / cols * (slotH + gap) + (slotH - box[1]) / 2, box[0], box[1]};
        return cells;
    }

    /** Uniform scale so a wallW x wallH WebView covers (gridW, gridH) with zero aspect distortion. */
    static float wallSharedScale(int gridW, int gridH, int wallW, int wallH) {
        return Math.max(gridW / (float) Math.max(1, wallW), gridH / (float) Math.max(1, wallH));
    }

    /**
     * Normalized [left, top, width, height] (0..1) inside the uniformly-scaled wallW x wallH WebView
     * landing each tile squarely on its laid-out native WallGrid cell for any (gridW, gridH) aspect.
     */
    static java.util.List<double[]> wallSharedTileFractions(int n, int gridW, int gridH, int wallW, int wallH) {
        int count = Math.max(1, n);
        float scale = wallSharedScale(gridW, gridH, wallW, wallH);
        double scaledW = Math.max(1.0, scale * wallW);
        double scaledH = Math.max(1.0, scale * wallH);
        java.util.List<double[]> out = new java.util.ArrayList<>(count);
        for (int[] cell : wallCells(count, gridW, gridH))
            out.add(new double[]{cell[0] / scaledW, cell[1] / scaledH, cell[2] / scaledW, cell[3] / scaledH});
        return out;
    }

    private static int clamp(int value, int limit) { return Math.max(0, Math.min(value, limit)); }
}
