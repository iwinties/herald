package co.tbrkr.herald;

/** Pure GIF header and frame inspector to bound animated GIF decoding (PLAN-20261210-media-gaps). */
final class GifInspector {
    static final int MAX_CANVAS_EDGE = 1920;
    static final int MAX_CANVAS_PIXELS = 2073600;
    static final int MAX_ANIMATED_FRAMES = 120;
    static final int MAX_ANIMATED_EDGE = 720;
    static final int MAX_ANIMATED_PIXELS = 518400;

    static final class Result {
        final boolean isGif;
        final int width, height, frames;

        Result(boolean isGif, int width, int height, int frames) {
            this.isGif = isGif;
            this.width = width;
            this.height = height;
            this.frames = frames;
        }

        boolean animatable() {
            return isGif && frames >= 2 && frames <= MAX_ANIMATED_FRAMES
                    && width > 0 && height > 0
                    && width <= MAX_CANVAS_EDGE && height <= MAX_CANVAS_EDGE
                    && (long) width * height <= MAX_CANVAS_PIXELS;
        }
    }

    private GifInspector() {}

    static Result inspect(byte[] bytes) {
        if (bytes == null || bytes.length < 14 || !hasHeader(bytes)) {
            return new Result(false, 0, 0, 0);
        }
        int width = (bytes[6] & 0xFF) | ((bytes[7] & 0xFF) << 8);
        int height = (bytes[8] & 0xFF) | ((bytes[9] & 0xFF) << 8);
        int pos = 13;
        if ((bytes[10] & 0x80) != 0) {
            pos += 3 * (1 << ((bytes[10] & 0x07) + 1));
        }
        int frames = 0;
        while (pos < bytes.length && frames <= MAX_ANIMATED_FRAMES) {
            int introducer = bytes[pos++] & 0xFF;
            if (introducer == 0x3B) {
                break;
            } else if (introducer == 0x2C) {
                if (pos + 9 > bytes.length) break;
                frames++;
                int packed = bytes[pos + 8] & 0xFF;
                pos += 9;
                if ((packed & 0x80) != 0) {
                    pos += 3 * (1 << ((packed & 0x07) + 1));
                }
                if (pos >= bytes.length) break;
                pos++; // LZW minimum code size
                pos = skipSubBlocks(bytes, pos);
            } else if (introducer == 0x21) {
                if (pos >= bytes.length) break;
                pos++; // extension label
                pos = skipSubBlocks(bytes, pos);
            } else if (introducer == 0x00) {
                continue;
            } else {
                break;
            }
        }
        return new Result(true, width, height, frames);
    }

    static int[] targetSize(int width, int height) {
        if (width <= 0 || height <= 0) return new int[]{1, 1};
        double scale = 1.0;
        int longest = Math.max(width, height);
        if (longest > MAX_ANIMATED_EDGE) {
            scale = Math.min(scale, MAX_ANIMATED_EDGE / (double) longest);
        }
        long px = (long) width * height;
        if (px > MAX_ANIMATED_PIXELS) {
            scale = Math.min(scale, Math.sqrt(MAX_ANIMATED_PIXELS / (double) px));
        }
        int tw = Math.max(1, (int) Math.round(width * scale));
        int th = Math.max(1, (int) Math.round(height * scale));
        while ((long) tw * th > MAX_ANIMATED_PIXELS && (tw > 1 || th > 1)) {
            if (tw >= th) tw--; else th--;
        }
        return new int[]{tw, th};
    }

    private static boolean hasHeader(byte[] b) {
        return b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8'
                && (b[4] == '7' || b[4] == '9') && b[5] == 'a';
    }

    private static int skipSubBlocks(byte[] bytes, int pos) {
        while (pos < bytes.length) {
            int len = bytes[pos++] & 0xFF;
            if (len == 0) return pos;
            if (pos + len > bytes.length) return bytes.length;
            pos += len;
        }
        return pos;
    }
}
