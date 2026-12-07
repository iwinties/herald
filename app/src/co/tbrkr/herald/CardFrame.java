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
            String title, String message, String from, boolean hasMetrics, boolean hasButtons) {
        return hasWeb
                && (messageOnly || !"category".equals(labelMode))
                && (title == null || title.trim().isEmpty())
                && (message == null || message.trim().isEmpty())
                && (from == null || from.trim().isEmpty())
                && !hasMetrics && !hasButtons;
    }

    static boolean shouldAttachCopyOnToggle(boolean headerHidden, boolean expanded, boolean sideImage) {
        if (expanded) return !headerHidden;
        return sideImage || !headerHidden;
    }

    private static int clamp(int value, int limit) { return Math.max(0, Math.min(value, limit)); }
}
