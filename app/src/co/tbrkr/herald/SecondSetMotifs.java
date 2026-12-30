package co.tbrkr.herald;

import java.util.Map;

/**
 * All 15 Second-Collection sculpted Look motif providers for Android TV (pure JVM).
 *
 * <p>Geometry, palettes, live meters, focus states, and Cobalt background recolor match
 * {@code pro-worker/public/look-motif-second.mjs} and {@code tizen/receiver/core/SecondSetMotifs.cs}.
 */
final class SecondSetMotifs {
    private SecondSetMotifs() {}

    private abstract static class Base implements LookMotif.Provider {
        private final int bg, accent, ink, mid, alt;
        private final String arr;

        Base(int bg, int accent, int ink, int mid, int alt, String arr) {
            this.bg = bg; this.accent = accent; this.ink = ink; this.mid = mid; this.alt = alt; this.arr = arr;
        }

        @Override public int defaultBg() { return bg; }
        @Override public int defaultAccent() { return accent; }
        @Override public int defaultInk() { return ink; }
        @Override public int defaultMid() { return mid; }
        @Override public int defaultAlt() { return alt; }
        @Override public String arrangement() { return arr; }
    }

    private static float hash01(int seed) {
        double v = Math.sin(seed * 127.1 + 311.7) * 43758.5453;
        return (float) (v - Math.floor(v));
    }

    private static void addRibbon(LookMotif.DrawList dl, float x, float y, float w, float h, int fill) {
        float notch = Math.min(w * 0.42f, h * 0.24f);
        dl.path(
                new float[]{x, x + w, x + w, x + w / 2f, x},
                new float[]{y, y, y + h, y + h - notch, y + h},
                true, fill, 0, 0f);
    }

    /** Sprint's tab while nothing runs: the accent moved toward the stronger pole. */
    private static int idleTab(LookMotif.SecondPalette p) {
        return LookMotif.mix(p.accent, LookMotif.contrastRatio(p.onA, 0) > LookMotif.contrastRatio(p.onA, 0xFFFFFF) ? 0 : 0xFFFFFF, 0.34f);
    }

    /** Fringe's plate over its two offset color layers. */
    private static void addFringeLayers(LookMotif.DrawList dl, LookMotif.SecondPalette p, float dx, float dy, float r, float minH) {
        float bw = Math.max(20f, dl.width - dx * 2f - 2f), bh = Math.max(minH, dl.height - dy * 2f - 2f);
        dl.rect(1f, 1f + dy * 2f, bw, bh, r, LookMotif.opaque(p.alt), 0, 0f);
        dl.rect(1f + dx * 2f, 1f, bw, bh, r, LookMotif.opaque(p.accent), 0, 0f);
        dl.rect(1f + dx, 1f + dy, bw, bh, r, p.bgArgb, LookMotif.opaque(p.edge), 1f);
    }

    private static void addSlantTab(LookMotif.DrawList dl, float x, float y, float w, float h, int fill) {
        float skew = Math.min(14f, h * 0.3f);
        dl.path(
                new float[]{x + skew, x + w, x + w - skew, x},
                new float[]{y, y, y + h, y + h},
                true, fill, 0, 0f);
    }

    // Same semicircle, center pin and live needle as Studio's arcGauge.
    private static void addGauge(LookMotif.DrawList dl, float cx, float cy, float r, int level, int edge, int fill) {
        float sweep = level * 1.8f;
        double angle = (sweep - 180) * Math.PI / 180;
        float sw = Math.max(2f, r * .17f);
        dl.arc(cx, cy, r, 180, 180, edge, sw);
        if (sweep > 0) dl.arc(cx, cy, r, 180, sweep, fill, sw);
        dl.circle(cx, cy, Math.max(2f, r * .14f), fill, 0, 0);
        dl.segment(cx, cy, cx + (float)Math.cos(angle) * r * .72f,
                cy + (float)Math.sin(angle) * r * .72f, fill, Math.max(1.8f, r * .11f));
    }

    private static void addStampMark(LookMotif.DrawList dl, float x, float y, float size, int bgCol, int barCol) {
        dl.rect(x, y, size, size, 1f, bgCol, 0, 0f);
        float bw = Math.max(1.5f, size * 0.11f);
        float pad = size * 0.17f;
        float gap = (size - pad * 2f - bw * 3f) / 2f;
        for (int j = 0; j < 3; j++) {
            dl.rect(x + pad + j * (bw + gap), y + pad, bw, size - pad * 2f, 0f, barCol, 0, 0f);
        }
    }

    private static void addCornerMarks(LookMotif.DrawList dl, float x, float y, float w, float h, int stroke, float len, float sw) {
        float l = Math.min(len, Math.min(w * 0.28f, h * 0.38f));
        dl.path(new float[]{x + l, x, x}, new float[]{y, y, y + l}, false, 0, stroke, sw);
        dl.path(new float[]{x + w - l, x + w, x + w}, new float[]{y + h, y + h, y + h - l}, false, 0, stroke, sw);
    }

    private static void addStar4(LookMotif.DrawList dl, float cx, float cy, float r, int fill) {
        float inner = r * 0.36f;
        dl.path(
                new float[]{cx, cx + inner, cx + r, cx + inner, cx, cx - inner, cx - r, cx - inner},
                new float[]{cy - r, cy - inner, cy, cy + inner, cy + r, cy + inner, cy, cy - inner},
                true, fill, 0, 0f);
    }

    private static void addWaveGlyph(LookMotif.DrawList dl, float cx, float cy, float span, int stroke, float sw) {
        int steps = 12;
        for (int j = 0; j < 3; j++) {
            float yOff = cy + (j - 1) * (span * 0.24f);
            float[] xs = new float[steps + 1];
            float[] ys = new float[steps + 1];
            for (int i = 0; i <= steps; i++) {
                float t = i / (float) steps;
                xs[i] = cx - span / 2f + span * t;
                ys[i] = yOff - (float) Math.sin(t * Math.PI * 2.0) * (span * 0.16f);
            }
            dl.path(xs, ys, false, 0, stroke, sw);
        }
    }

    private static void addCoveWaves(LookMotif.DrawList dl, float x, float y, float w, float h,
                                     int level, int backCol, int midCol, int frontCol) {
        int[] cols = {backCol, midCol, frontCol};
        float lift = ((Math.max(0, Math.min(100, level)) - 50f) / 100f) * h * 0.28f;
        int steps = 10;
        for (int i = 0; i < 3; i++) {
            float base = y + h * (0.30f + i * 0.22f) - lift;
            float amp = Math.max(2f, h * (0.14f - i * 0.02f));
            float phase = i * 1.4f;
            float[] xs = new float[steps + 3];
            float[] ys = new float[steps + 3];
            for (int k = 0; k <= steps; k++) {
                float t = k / (float) steps;
                xs[k] = x + w * t;
                ys[k] = base + (float) Math.sin(t * Math.PI * 3.0 + phase) * amp;
            }
            xs[steps + 1] = x + w; ys[steps + 1] = y + h;
            xs[steps + 2] = x;     ys[steps + 2] = y + h;
            dl.path(xs, ys, true, cols[i], 0, 0f);
        }
    }

    private static void addTerrazzoSpecks(LookMotif.DrawList dl, float x, float y, float w, float h,
                                          int count, int seedBase, int[] pal) {
        if (w <= 2f || h <= 2f) return;
        for (int i = 0; i < count; i++) {
            int s = seedBase * 97 + i * 13;
            float cx = x + hash01(s) * w;
            float cy = y + hash01(s + 1) * h;
            float sz = 2.6f + hash01(s + 2) * 4.4f;
            float ang = hash01(s + 3) * (float) (Math.PI * 2.0);
            int col = LookMotif.opaque(pal[i % pal.length]);
            float[] xs = new float[4];
            float[] ys = new float[4];
            for (int v = 0; v < 4; v++) {
                float a = ang + (float) (v * Math.PI / 2.0) + (hash01(s + 4 + v) - 0.5f) * 0.5f;
                float r = sz * (0.65f + hash01(s + 9 + v) * 0.55f);
                xs[v] = cx + (float) Math.cos(a) * r;
                ys[v] = cy + (float) Math.sin(a) * r;
            }
            dl.path(xs, ys, true, col, 0, 0f);
        }
    }

    private static void addHalftoneDots(LookMotif.DrawList dl, float x, float y, int cols, int rows, float cell, int color) {
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                float d = (float) Math.hypot(cols - 1 - c, r) / Math.max(1f, (float) Math.hypot(cols, rows));
                float rad = Math.max(0f, (1f - d * 1.15f) * cell * 0.36f);
                if (rad >= 0.7f) {
                    dl.circle(x + c * cell + cell * 0.5f, y + r * cell + cell * 0.5f, rad, color, 0, 0f);
                }
            }
        }
    }

    // Draw both the small card print and full-size controls in local coordinates.
    private static final class Pen {
        private final LookMotif.DrawList dl;
        private final float x, y, scale;
        Pen(LookMotif.DrawList dl, float x, float y, float scale) {
            this.dl = dl;
            this.x = x;
            this.y = y;
            this.scale = scale;
        }
        void box(int c, float l, float t, float w, float h, float r) {
            dl.rect(x + l * scale, y + t * scale, w * scale, h * scale, r * scale, c, 0, 0);
        }
        void dot(int c, float u, float v, float r) { dl.circle(x + u * scale, y + v * scale, r * scale, c, 0, 0); }
        void ring(int c, float u, float v, float r, float sw) {
            dl.circle(x + u * scale, y + v * scale, r * scale, 0, c, sw * scale);
        }
        void line(int c, float u, float v, float l, float t, float sw) {
            dl.segment(x + u * scale, y + v * scale, x + l * scale, y + t * scale, c, sw * scale);
        }
        void poly(int c, float... xy) {
            int n = xy.length / 2;
            float[] xs = new float[n], ys = new float[n];
            for (int i = 0; i < n; i++) {
                xs[i] = x + xy[i * 2] * scale;
                ys[i] = y + xy[i * 2 + 1] * scale;
            }
            dl.path(xs, ys, true, c, 0, 0);
        }
        void star(int c, float u, float v, float r) {
            float q = r * .29f;
            poly(
                c, u - r, v, u - q, v - q, u, v - r, u + q, v - q, u + r, v, u + q, v + q, u, v + r, u - q, v + q);
        }
        void bar(int c, float u, float v, float width, int level) {
            if (level >= 0) {
                line(c, u, v, u + width, v, 1);
                dot(c, u + width * level / 100f, v, 4);
            }
        }
    }

    private static final class Illustrated extends Base {
        private final int radius;
        Illustrated(int bg, int accent, int ink, int mid, int alt, String arr, int radius) {
            super(bg, accent, ink, mid, alt, arr);
            this.radius = radius;
        }

        @Override
        public void buildCard(
            LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
            float w = dl.width, h = dl.height;
            dl.rect(0, 0, w, h, radius, p.bgArgb, 0, 0);
            float size = Math.min(106f, Math.min(w * .29f, h - 20));
            if (size <= 0) return;
            Pen g = new Pen(dl, w - size - Math.min(16, w * .04f), Math.min(16, (h - size) / 2), size / 100f);
            int a = LookMotif.opaque(p.accent), t = LookMotif.opaque(p.alt), k = LookMotif.opaque(p.ink);
            int m = LookMotif.opaque(p.mid), b = LookMotif.opaque(p.bg);
            // Motifs drawn on a 100-unit artboard. The card reserves the whole illustration lane.
            switch (p.motif) {
                case "monument":
                    g.dot(m, 50, 48, 44);
                    for (int i = 0; i < 9; i++) g.line(a, 50, 51, 10 + i * 10, 16 + Math.abs(i - 4) * 6, 1);
                    g.box(t, 17, 51, 66, 36, 0);
                    g.box(b, 25, 39, 50, 48, 0);
                    g.box(a, 34, 28, 32, 59, 0);
                    g.box(a, 40, 19, 20, 20, 0);
                    g.line(a, 50, 5, 50, 20, 3);
                    for (int i = 42; i <= 58; i += 8) g.line(b, i, 37, i, 87, 3);
                    g.line(a, 10, 88, 90, 88, 3);
                    g.line(t, 4, 95, 96, 95, 2);
                    break;
                case "matcha":
                    g.dot(m, 49, 51, 44);
                    g.dot(t, 24, 25, 14);
                    g.poly(a, 46, 57, 45, 39, 51, 23, 66, 11, 91, 6, 89, 24, 80, 40, 67, 49);
                    g.poly(t, 49, 78, 59, 62, 72, 55, 96, 54, 88, 70, 74, 80, 57, 82);
                    g.poly(a, 42, 78, 28, 74, 14, 64, 5, 43, 22, 42, 37, 49, 44, 64);
                    g.line(a, 41, 95, 49, 53, 4);
                    g.line(b, 49, 53, 77, 21, 2);
                    g.line(b, 42, 75, 18, 54, 2);
                    g.line(b, 50, 77, 82, 62, 2);
                    break;
                case "signal_box":
                    g.box(m, 2, 12, 96, 76, 9);
                    for (int i = 0; i < 11; i++) {
                        int barHeight = 8 + Math.abs((i * 17) % 42 - 21) * 3;
                        g.box(i % 3 == 1 ? t : a, 8 + i * 8, 50 - barHeight / 2, 4, barHeight, 2);
                    }
                    g.line(t, 8, 94, 38, 94, 3);
                    g.dot(a, 88, 6, 3);
                    break;
                case "postcard":
                    g.box(t, 18, 4, 76, 90, 2);
                    for (int i = 10; i < 94; i += 10) {
                        g.dot(b, 18, i, 3);
                        g.dot(b, 94, i, 3);
                    }
                    g.box(b, 25, 11, 62, 76, 0);
                    g.box(m, 29, 15, 54, 68, 0);
                    g.dot(a, 65, 34, 12);
                    g.poly(t, 29, 68, 29, 56, 46, 35, 63, 54, 76, 46, 83, 53, 83, 68);
                    g.poly(a, 29, 83, 29, 69, 60, 56, 83, 68, 83, 83);
                    g.ring(k, 24, 70, 19, 2);
                    for (int i = 0; i < 3; i++) g.line(k, 3, 69 + i * 6, 58, 57 + i * 6, 2);
                    break;
                case "deep_sea":
                    g.dot(m, 49, 50, 44);
                    g.ring(t, 49, 50, 43, 2);
                    g.box(a, 10, 38, 69, 35, 18);
                    g.poly(t, 76, 53, 95, 40, 95, 71, 76, 58);
                    g.box(t, 31, 29, 24, 10, 4);
                    g.line(a, 42, 29, 42, 18, 4);
                    g.line(a, 42, 18, 51, 18, 4);
                    for (int i = 26; i < 65; i += 18) g.dot(b, i, 55, 6);
                    g.ring(a, 72, 26, 5, 2);
                    g.dot(t, 83, 13, 4);
                    g.line(a, 29, 81, 57, 81, 2);
                    break;
                case "lilac_press":
                    g.poly(t, 6, 24, 63, 4, 87, 74, 30, 94);
                    g.poly(a, 22, 9, 92, 20, 80, 96, 10, 85);
                    g.box(m, 25, 16, 55, 69, 1);
                    g.poly(b, 62, 16, 80, 34, 62, 34);
                    g.box(a, 33, 26, 18, 18, 0);
                    for (int i = 0; i < 4; i++) g.line(a, 34, 52 + i * 8, i == 3 ? 52 : 71, 52 + i * 8, 2);
                    g.dot(t, 76, 77, 14);
                    g.ring(b, 76, 77, 9, 2);
                    break;
                case "speedway":
                    g.poly(t, 24, 13, 99, 13, 74, 73, 0, 73);
                    for (int i = 0; i < 4; i++) {
                        for (int j = 0; j < 5; j++) {
                            int x = 24 + 15 * j - 6 * i, y = 13 + 15 * i;
                            if ((i + j) % 2 == 0) g.poly(b, x, y, x + 15, y, x + 9, y + 15, x - 6, y + 15);
                        }
                    }
                    g.poly(a, 0, 80, 73, 80, 69, 89, 0, 89);
                    g.poly(a, 78, 80, 95, 80, 91, 89, 74, 89);
                    break;
                case "rosewater":
                    g.dot(m, 50, 50, 46);
                    for (int i = 0; i < 8; i++) {
                        float x = 50 + 25 * (float) Math.cos(i * Math.PI / 4),
                              y = 50 + 25 * (float) Math.sin(i * Math.PI / 4);
                        g.dot(i % 2 == 0 ? a : t, x, y, 18);
                    }
                    g.dot(b, 50, 50, 17);
                    g.dot(a, 50, 50, 11);
                    g.dot(t, 50, 50, 5);
                    break;
                case "nocturne":
                    g.dot(m, 48, 52, 45);
                    g.dot(t, 45, 51, 33);
                    g.dot(m, 58, 39, 30);
                    g.star(a, 67, 48, 15);
                    g.star(t, 30, 13, 8);
                    g.star(a, 83, 73, 8);
                    g.dot(a, 49, 31, 3);
                    g.dot(t, 85, 18, 3);
                    break;
                case "ink_wash":
                    g.dot(t, 68, 28, 19);
                    g.poly(m, 0, 71, 28, 31, 41, 43, 54, 21, 93, 69);
                    g.poly(a, 3, 74, 35, 42, 51, 65, 67, 47, 100, 75);
                    g.poly(b, 27, 55, 35, 42, 43, 54, 33, 51);
                    g.line(a, 7, 80, 82, 80, 2);
                    g.line(k, 28, 86, 92, 86, 2);
                    g.line(a, 13, 92, 46, 92, 2);
                    break;
            }
            if (h >= 188 && w >= 260) {
                Pen trim = new Pen(dl, 0, 0, 1);
                // Edge details stay outside the padded copy and actions.
                switch (p.motif) {
                    case "monument":
                        trim.line(t, 9, 10, 9, h - 10, 2);
                        trim.line(a, 14, 19, 14, h - 19, 1);
                        trim.line(t, 9, 10, 54, 10, 2);
                        trim.line(t, 9, h - 10, 54, h - 10, 2);
                        break;
                    case "signal_box":
                        for (int i = 0; i < 5; i++) trim.box(i < 3 ? a : t, 19 + i * 10, h - 10, 6, 4, 1);
                        break;
                    case "postcard":
                        for (int i = 18; i < w - 33; i += 36) {
                            trim.poly(a, i, h - 5, i + 6, h - 11, i + 17, h - 11, i + 11, h - 5);
                            trim.poly(t, i + 17, h - 5, i + 23, h - 11, i + 34, h - 11, i + 28, h - 5);
                        }
                        break;
                    case "deep_sea":
                        trim.ring(t, w - 23, h - 49, 5, 2);
                        trim.dot(a, w - 39, h - 31, 3);
                        trim.ring(t, w - 51, h - 20, 3, 1);
                        break;
                    case "lilac_press":
                        trim.box(a, 0, 20, 7, 30, 0);
                        trim.box(t, 0, 53, 7, 30, 0);
                        trim.box(m, 0, 86, 7, 30, 0);
                        break;
                    case "speedway":
                        trim.poly(a, 0, h - 16, 126, h - 16, 118, h - 6, 0, h - 6);
                        trim.poly(t, 132, h - 16, 155, h - 16, 147, h - 6, 124, h - 6);
                        break;
                    case "nocturne":
                        trim.line(m, w - 110, h - 23, w - 62, h - 44, 2);
                        trim.line(m, w - 62, h - 44, w - 32, h - 25, 2);
                        trim.star(t, w - 110, h - 23, 5);
                        trim.star(a, w - 62, h - 44, 8);
                        trim.dot(t, w - 32, h - 25, 3);
                        break;
                }
            }
        }

        @Override
        public void buildChip(
            LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
            buildDock(dl, p, s);
            if (lvl.hasLevel)
                new Pen(dl, 0, 0, 1).bar(LookMotif.opaque(p.primary), 22, dl.height - 8, dl.width - 44, lvl.level);
        }

        @Override
        public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
            dl.rect(0, 0, dl.width, dl.height, radius, p.bgArgb, 0, 0);
        }

        @Override
        public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx,
            boolean focused, LookMotif.LiveLevel lvl) {
            Pen g = new Pen(dl, 0, 0, 1);
            int f = LookMotif.opaque(focused ? p.accent : p.mid),
                d = LookMotif.opaque(focused ? p.onA : p.selected);
            int a = LookMotif.opaque(p.accent), b = LookMotif.opaque(p.bg);
            boolean odd = idx % 2 != 0;
            int lv = lvl.hasMeter ? lvl.level : -1;
            int state = lvl.hasLevel ? lvl.level : -1;
            switch (p.motif) {
                case "monument":
                    g.box(f, 5, 5, 166, 150, 0);
                    g.box(f, 0, 0, 176, 7, 1);
                    g.box(f, 0, 154, 176, 6, 1);
                    g.line(d, 12, 12, 12, 148, 2);
                    g.line(d, 164, 12, 164, 148, 2);
                    g.line(d, 46, 102, 130, 102, 2);
                    g.bar(d, 46, 102, 84, lv);
                    break;
                case "matcha":
                    g.box(f, 0, 0, 182, 137, 54);
                    g.box(f, odd ? 0 : 90, 0, 92, 68, 0);
                    g.box(f, odd ? 90 : 0, 69, 92, 68, 0);
                    g.line(d, 26, 111, 156, 111, 2);
                    g.line(d, odd ? 141 : 41, 111, odd ? 156 : 26, 100, 2);
                    g.bar(d, 26, 111, 130, lv);
                    break;
                case "signal_box":
                    g.box(f, 0, 0, 378, 73, 9);
                    g.line(d, 61, 15, 61, 58, 2);
                    for (int i = 0; i < 10; i++) {
                        int height = i * 10 < state ? 10 + i * 3 : 3;
                        g.box(d, 193 + i * 8, 55 - height, 5, height, 1);
                    }
                    break;
                case "postcard":
                    g.box(f, 0, 0, 374, 86, 7);
                    g.dot(b, 252, 0, 9);
                    g.dot(b, 252, 86, 9);
                    for (int i = 15; i < 77; i += 10) g.line(d, 252, i, 252, i + 4, 2);
                    g.ring(d, 42, 43, 27, 2);
                    g.bar(d, 84, 69, 146, lv);
                    break;
                case "deep_sea":
                    g.dot(f, 86, 86, 85);
                    g.ring(d, 86, 86, 78, 2);
                    for (int i = 0; i < 21; i++) {
                        float x = (float) Math.cos((i - 18) * Math.PI / 16),
                              y = (float) Math.sin((i - 18) * Math.PI / 16);
                        g.line(d, 86 + x * 62, 86 + y * 62, 86 + x * 70, 86 + y * 70, i * 5 <= state ? 5 : 1);
                    }
                    break;
                case "lilac_press":
                    g.box(d, 5, 44, 175, 96, 7);
                    g.poly(f, 0, 42, 0, 7, 7, 0, 122, 0, 139, 39, 176, 39, 176, 136, 0, 136);
                    g.line(d, 14, 52, 161, 52, 2);
                    g.bar(d, 14, 52, 147, lv);
                    break;
                case "speedway":
                    g.poly(f, 26, 0, 378, 0, 352, 75, 0, 75);
                    for (int i = 0; i < 4; i++) {
                        for (int j = 0; j < 3; j++) {
                            int x = 39 + j * 12 - i * 4, y = 13 + i * 12;
                            if ((i + j) % 2 == 0) g.poly(d, x, y, x + 12, y, x + 8, y + 12, x - 4, y + 12);
                        }
                    }
                    g.bar(d, 85, 62, 207, lv);
                    break;
                case "rosewater":
                    g.box(f, 0, 0, 178, 154, 71);
                    g.box(f, odd ? 0 : 83, idx % 4 < 2 ? 64 : 0, 95, 90, 0);
                    g.star(d, odd ? 130 : 48, 42, 10);
                    g.bar(d, 51, 138, 76, lv);
                    break;
                case "nocturne":
                    g.line(a, 42, 0, 42, 86, 2);
                    g.dot(f, 42, 43, 35);
                    g.ring(d, 42, 43, 30, 2);
                    g.box(f, 87, 4, 281, 78, 39);
                    g.star(d, 325, 36, 12);
                    g.star(d, 298, 52, 6);
                    g.bar(d, 122, 72, 152, lv);
                    break;
                case "ink_wash":
                    int shift = odd ? 0 : 24;
                    g.poly(f, shift + 8, 4, shift + 345, 0, shift + 336, 10, shift + 350, 9, shift + 344, 63,
                        shift + 350, 72, shift + 5, 76, shift + 11, 69, shift, 68);
                    g.line(f, shift + 18, 81, shift + 304, 77, 2);
                    g.bar(d, shift + 81, 63, 178, lv);
                    break;
            }
        }
    }

    static void registerAll() {
        LookMotif.register(
            "monument", new Illustrated(0x121A26, 0xFFD680, 0xF0F4FC, 0x28364B, 0xBF8B48, "grid", 6));
        LookMotif.register(
            "matcha", new Illustrated(0xEEF5DF, 0x285D42, 0x173622, 0xD8E9C1, 0x85A44B, "grid", 32));
        LookMotif.register(
            "signal_box", new Illustrated(0x161B20, 0xFF9270, 0xFFF6ED, 0x303841, 0xFFD371, "column", 12));
        LookMotif.register(
            "postcard", new Illustrated(0xFFF0DD, 0xA13425, 0x492729, 0xF2D6B6, 0x438E96, "column", 15));
        LookMotif.register(
            "deep_sea", new Illustrated(0x071F31, 0x71E3DD, 0xDBFAFC, 0x10445B, 0x289DAF, "grid", 32));
        LookMotif.register(
            "lilac_press", new Illustrated(0xF2EDFF, 0x5631A2, 0x372652, 0xDCD0FA, 0xBD5688, "grid", 12));
        LookMotif.register(
            "speedway", new Illustrated(0x1B1926, 0xBEF359, 0xF8F5FF, 0x353146, 0xF4F2FE, "column", 8));
        LookMotif.register(
            "rosewater", new Illustrated(0xFFF0F1, 0x932F58, 0x4B213C, 0xFBD5DC, 0xE3818B, "grid", 34));
        LookMotif.register(
            "nocturne", new Illustrated(0x1E1733, 0xD7BCFF, 0xF5ECFF, 0x403164, 0xFFDB98, "column", 24));
        LookMotif.register(
            "ink_wash", new Illustrated(0xEAF1F5, 0x164969, 0x182B38, 0xCCDFE8, 0xD35143, "column", 13));

        // 16. Thread
        LookMotif.register("thread", new Base(0x151B21, 0x8AE1CF, 0xF6F8FC, 0x293337, 0x9EACBC, "column") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height;
                dl.rect(1f, 1f, w - 2f, h - 2f, 16f, p.bgArgb, LookMotif.opaque(p.edge), 1.4f);
                float wy = h - 11f, pad = Math.max(18f, w * 0.055f), span = Math.max(20f, w - pad * 2f);
                dl.segment(pad, wy, pad + span, wy, LookMotif.opaque(p.quiet), 1.8f);
                dl.circle(pad + (span * lvl.level) / 100f, wy, 5.2f, LookMotif.opaque(p.primary), 0, 0f);
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height;
                dl.rect(1f, 1f, w - 2f, h - 2f, h * 0.36f, p.bgArgb, LookMotif.opaque(p.edge), 1.2f);
                float x0 = Math.max(36f, w * 0.22f), span = Math.max(20f, w - x0 - 16f), y = h - Math.max(10f, h * 0.17f);
                float fillW = (span * lvl.level) / 100f;
                dl.rect(x0, y - 1.2f, span, 2.4f, 1.2f, LookMotif.opaque(p.quiet), 0, 0f);
                if (fillW > 0f) dl.rect(x0, y - 1.2f, fillW, 2.4f, 1.2f, LookMotif.opaque(p.accent), 0, 0f);
                dl.circle(x0 + fillW, y, 4.0f, LookMotif.opaque(p.accent), 0, 0f);
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                float w = dl.width, h = dl.height, railX = Math.max(20f, w * 0.075f);
                dl.rect(1f, 1f, w - 2f, h - 2f, 20f, p.bgArgb, LookMotif.opaque(p.edge), 1.4f);
                dl.segment(railX, 24f, railX, Math.max(28f, h - 24f), LookMotif.opaque(p.quiet), 1.5f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, cx = Math.max(12f, Math.min(20f, w * 0.065f)), cy = h * 0.5f;
                dl.circle(cx, cy, focused ? 7.5f : 4.5f,
                        LookMotif.opaque(focused ? p.accent : p.bg),
                        LookMotif.opaque(focused ? p.primary : p.quiet), 2.4f);
                if (focused && lvl.hasLevel) {
                    float trackW = Math.max(20f, w - cx - 36f);
                    dl.rect(cx + 22f, h - 8f, trackW, 3f, 1.5f, LookMotif.opaque(p.edge), 0, 0f);
                    dl.rect(cx + 22f, h - 8f, Math.max(2f, (trackW * lvl.level) / 100f), 3f, 1.5f, LookMotif.opaque(p.accent), 0, 0f);
                }
                dl.segment(cx + 22f, h - 1f, w - 8f, h - 1f, LookMotif.opaque(p.edge), 1f);
            }
        });

        // 17. Sidecar
        LookMotif.register("sidecar", new Base(0xF6FCFF, 0x047394, 0x092B43, 0xDCEFF6, 0x59C6C8, "column") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, sideW = LookMotif.sidecarWidth(w);
                float gap = Math.max(7f, w * 0.015f), r = Math.min(18f, h * 0.08f);
                dl.rect(0f, 0f, sideW, h, r, LookMotif.opaque(p.accent), 0, 0f);
                if ("none".equals(s.get("icon"))) {
                    for (int i = -1; i <= 1; i++) dl.circle(sideW * (.5f + .16f * i), h / 2, sideW * .045f,
                            LookMotif.opaque(p.bg), 0, 0);
                }
                dl.rect(sideW + gap, 0f, w - sideW - gap, h, r, p.bgArgb, LookMotif.opaque(p.edge), 1.4f);
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, side = Math.max(40f, Math.min(h, w * 0.28f)), gap = 6f, r = Math.min(14f, h * 0.2f);
                dl.rect(0f, 0f, side, h, r, LookMotif.opaque(p.accent), 0, 0f);
                dl.rect(side + gap, 0f, Math.max(20f, w - side - gap), h, r, p.bgArgb, LookMotif.opaque(p.accent), 2.2f);
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                dl.rect(1f, 1f, dl.width - 2f, Math.min(61f, dl.height), 12f, p.bgArgb, LookMotif.opaque(p.edge), 1.2f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, side = Math.min(h, w * 0.24f), gap = 6f, r = Math.min(13f, h * 0.22f);
                dl.rect(0f, 0f, side, h, r, LookMotif.opaque(focused ? p.accent : p.mid), 0, 0f);
                dl.rect(side + gap, 1f, Math.max(20f, w - side - gap - 1f), h - 2f, r, p.bgArgb,
                        LookMotif.opaque(focused ? p.accent : p.edge), focused ? 2.6f : 1.1f);
            }
        });

        // 18. Proof
        LookMotif.register("proof", new Base(0xF4F4ED, 0x20221F, 0x212220, 0xDADBD4, 0x797E75, "column") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, st = Math.max(18f, Math.min(28f, h * 0.12f));
                dl.rect(1.5f, 1.5f, w - 3f, h - 3f, 2f, p.bgArgb, LookMotif.opaque(p.ink), 3f);
                addStampMark(dl, 20f, 18f, st, LookMotif.opaque(p.accent), LookMotif.opaque(p.onA));
                dl.segment(20f, 26f + st, w - 20f, 26f + st, LookMotif.opaque(p.ink), 1.8f);
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, valW = Math.max(66f, w * 0.36f);
                dl.rect(1.5f, 1.5f, w - 3f, h - 3f, 0f, p.bgArgb, LookMotif.opaque(p.ink), 2.8f);
                dl.segment(w - valW, 10f, w - valW, h - 10f, LookMotif.opaque(p.ink), 1.6f);
                dl.rect(w - valW + 5f, 10f, valW - 15f, h - 20f, 2f, LookMotif.opaque(LookMotif.mix(p.bg, p.ink, 0.085f)), 0, 0f);
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                float st = 22f;
                dl.rect(1.5f, 1.5f, dl.width - 3f, dl.height - 3f, 2f, p.bgArgb, LookMotif.opaque(p.ink), 2.8f);
                addStampMark(dl, dl.width - st - 18f, 14f, st, LookMotif.opaque(p.accent), LookMotif.opaque(p.onA));
                if (dl.headerRuleY > 0) dl.segment(16f, dl.headerRuleY, dl.width - 16f, dl.headerRuleY, LookMotif.opaque(p.ink), 1.8f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, divX = Math.max(36f, Math.min(48f, w * 0.16f));
                int col = LookMotif.opaque(focused ? p.onA : p.ink);
                dl.rect(0f, 0f, w, h, 0f, focused ? LookMotif.opaque(p.accent) : p.bgArgb, 0, 0f);
                dl.number(idx + 1, divX * 0.5f, h * 0.5f, Math.min(divX * .55f, Math.max(12f, h * .28f)), col);
                dl.segment(divX, h * 0.2f, divX, h * 0.8f, col, 1.3f);
                dl.segment(6f, h - 1f, w - 6f, h - 1f, LookMotif.opaque(p.ink), 1.5f);
            }
        });

        // 19. Lowlight
        LookMotif.register("lowlight", new Base(0x211319, 0xFFAB87, 0xFFE5D6, 0x392329, 0xED734D, "column") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, r = Math.max(22f, Math.min(36f, h * 0.16f));
                dl.rect(1f, 1f, w - 2f, h - 2f, 20f, p.bgArgb, LookMotif.opaque(p.edge), 1.4f);
                addGauge(dl, w - r - 28f, r + 26f, r, lvl.level, LookMotif.opaque(p.edge), LookMotif.opaque(p.primary));
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, r = Math.max(15f, Math.min(24f, h * 0.34f));
                dl.rect(1f, 1f, w - 2f, h - 2f, 20f, p.bgArgb, LookMotif.opaque(p.edge), 1.4f);
                addGauge(dl, r + 16f, h * 0.64f, r, lvl.level, LookMotif.opaque(p.edge), LookMotif.opaque(p.primary));
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                dl.rect(1f, 1f, dl.width - 2f, dl.height - 2f, 22f, p.bgArgb, LookMotif.opaque(p.edge), 1.4f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height;
                if (focused) {
                    dl.rect(0f, 0f, w, h, 5f, LookMotif.opaque(p.mid), 0, 0f);
                    addCornerMarks(dl, 2f, 2f, w - 4f, h - 4f, LookMotif.opaque(p.accent), 15f, 3.0f);
                }
                if (lvl.hasMeter) {
                    float r = Math.min(18f, h * 0.32f);
                    addGauge(dl, 28f, h * 0.66f, r, lvl.level, LookMotif.opaque(p.edge), LookMotif.opaque(focused ? p.selected : p.primary));
                }
            }
        });

        // 20. Bookmark
        LookMotif.register("bookmark", new Base(0x132849, 0xF2DB91, 0xFFF8E8, 0x203657, 0xB7CDEB, "column") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, rw = Math.max(42f, Math.min(62f, w * 0.11f)), rh = Math.max(66f, Math.min(98f, h * 0.42f));
                dl.rect(1f, 1f, w - 2f, h - 2f, 7f, p.bgArgb, LookMotif.opaque(p.quiet), 1.8f);
                addRibbon(dl, w - rw - 24f, 1f, rw, rh, LookMotif.opaque(p.accent));
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, rw = Math.max(32f, Math.min(44f, h * 0.58f)), rh = Math.max(44f, h * 0.78f);
                dl.rect(1f, 1f, w - 2f, h - 2f, 6f, p.bgArgb, LookMotif.opaque(p.quiet), 1.5f);
                addRibbon(dl, 14f, 1f, rw, rh, LookMotif.opaque(p.accent));
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                dl.rect(1f, 1f, dl.width - 2f, dl.height - 2f, 8f, p.bgArgb, LookMotif.opaque(p.quiet), 1.6f);
                if (dl.headerRuleY > 0) dl.segment(18f, dl.headerRuleY, dl.width - 18f, dl.headerRuleY, LookMotif.opaque(p.quiet), 1.5f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, rw = Math.min(40f, h * 0.7f);
                if (focused) {
                    dl.rect(0f, 0f, w, h, 5f, LookMotif.opaque(p.mid), 0, 0f);
                    addRibbon(dl, 10f, 0f, rw, h * 0.88f, LookMotif.opaque(p.accent));
                }
                dl.segment(0f, h - 1f, w, h - 1f, LookMotif.opaque(p.edge), 1.1f);
            }
        });

        // 21. Selvedge
        LookMotif.register("selvedge", new Base(0x293953, 0xFFB680, 0xFFF8E8, 0x394C6E, 0x90AACE, "grid") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, ps = Math.max(40f, Math.min(58f, h * 0.25f));
                dl.gradRect(1f, 1f, w - 2f, h - 2f, 18f,
                        new int[]{LookMotif.argbByte(LookMotif.mix(p.bg, p.ink, 0.08f), p.alpha), p.bgArgb, LookMotif.argbByte(p.deep, p.alpha)},
                        new float[]{0f, 0.55f, 1f}, LookMotif.opaque(p.quiet), 1.8f);
                dl.dashedRect(9f, 9f, w - 18f, h - 18f, 12f, LookMotif.opaque(LookMotif.mix(p.bg, p.ink, 0.5f)), 1.4f, 6f, 5f);
                dl.rect(22f, 23f, ps, ps, 10f, LookMotif.opaque(p.deep), 0, 0f);
                dl.rect(22f, 20f, ps, ps, 10f, LookMotif.opaque(p.accent), 0, 0f);
                dl.dashedRect(26f, 24f, ps - 8f, ps - 8f, 6f, LookMotif.opaque(LookMotif.mix(p.accent, p.onA, 0.55f)), 1.2f, 5f, 4f);
                dl.segment(22f + ps * .33f, 20f + ps * .33f, 22f + ps * .67f, 20f + ps * .67f, LookMotif.opaque(p.onA), 2.6f);
                dl.segment(22f + ps * .33f, 20f + ps * .67f, 22f + ps * .67f, 20f + ps * .33f, LookMotif.opaque(p.onA), 2.6f);
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, ps = Math.max(28f, h * 0.56f), py = (h - ps) / 2f;
                dl.rect(1f, 1f, w - 2f, h - 2f, 16f, p.bgArgb, LookMotif.opaque(p.quiet), 1.6f);
                dl.dashedRect(7f, 7f, w - 14f, h - 14f, 10f, LookMotif.opaque(LookMotif.mix(p.bg, p.ink, 0.48f)), 1.2f, 5f, 4f);
                dl.rect(14f, py + 2f, ps, ps, 8f, LookMotif.opaque(p.deep), 0, 0f);
                dl.rect(14f, py, ps, ps, 8f, LookMotif.opaque(p.accent), 0, 0f);
                dl.dashedRect(17f, py + 3f, ps - 6f, ps - 6f, 5f, LookMotif.opaque(LookMotif.mix(p.accent, p.onA, 0.55f)), 1.0f, 4f, 3f);
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                float w = dl.width, h = dl.height;
                dl.gradRect(1f, 1f, w - 2f, h - 2f, 18f,
                        new int[]{LookMotif.argbByte(LookMotif.mix(p.bg, p.ink, 0.08f), p.alpha), p.bgArgb, LookMotif.argbByte(p.deep, p.alpha)},
                        new float[]{0f, 0.55f, 1f}, LookMotif.opaque(p.quiet), 1.8f);
                dl.dashedRect(9f, 9f, w - 18f, h - 18f, 12f, LookMotif.opaque(LookMotif.mix(p.bg, p.ink, 0.48f)), 1.4f, 6f, 5f);
                dl.circle(w - 48f, 28f, 5.5f, LookMotif.opaque(p.primary), LookMotif.opaque(p.deep), 1.8f);
                dl.circle(w - 50f, 26f, 1.8f, LookMotif.opaque(p.paper), 0, 0f);
                dl.circle(w - 28f, 28f, 5.5f, LookMotif.opaque(p.primary), LookMotif.opaque(p.deep), 1.8f);
                dl.circle(w - 30f, 26f, 1.8f, LookMotif.opaque(p.paper), 0, 0f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height;
                int col = focused ? p.accent : p.mid;
                int seamCol = LookMotif.mix(col, focused ? p.onA : p.onM, 0.55f);
                dl.rect(0f, 3f, w, h - 3f, 10f, LookMotif.opaque(p.deep), 0, 0f);
                dl.rect(0f, 0f, w, h - 3f, 10f, LookMotif.opaque(col), 0, 0f);
                dl.dashedRect(5f, 5f, w - 10f, h - 13f, 6f, LookMotif.opaque(seamCol), 1.2f, 5f, 4f);
            }
        });

        // 22. Mist
        LookMotif.register("mist", new Base(0xE9E7FB, 0x51418E, 0x25204D, 0xF4F3FD, 0xFEB8A4, "grid") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, r = Math.min(38f, h * 0.2f), br = Math.max(18f, Math.min(24f, h * 0.12f));
                dl.gradRect(1f, 1f, w - 2f, h - 2f, r,
                        new int[]{
                                LookMotif.argbByte(LookMotif.mix(p.bg, p.alt, 0.69f), p.alpha),
                                LookMotif.argbByte(LookMotif.mix(p.bg, p.alt, 0.19f), p.alpha),
                                p.bgArgb,
                                LookMotif.argbByte(LookMotif.mix(p.bg, p.accent, 0.23f), p.alpha)
                        },
                        new float[]{0f, 0.33f, 0.67f, 1f}, LookMotif.opaque(p.paper), 2.2f);
                dl.circle(w - br - 18f, br + 16f, br, LookMotif.opaque(p.paper), LookMotif.opaque(LookMotif.mix(p.paper, 0xffffff, 0.42f)), 2f);
                addStar4(dl, w - br - 16f, br + 18f, br * .52f, LookMotif.opaque(p.primary));
                addStar4(dl, w - br * 1.47f - 18f, br * .54f + 16f, br * .21f, LookMotif.opaque(p.primary));
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height;
                dl.gradRect(1f, 1f, w - 2f, h - 2f, h / 2f,
                        new int[]{LookMotif.argbByte(LookMotif.mix(p.bg, p.alt, 0.65f), p.alpha), p.bgArgb, LookMotif.argbByte(LookMotif.mix(p.bg, p.accent, 0.22f), p.alpha)},
                        new float[]{0f, 0.60f, 1f}, LookMotif.opaque(p.paper), 1.8f);
                dl.circle(h * 0.5f, h * 0.5f, h * 0.34f, LookMotif.opaque(p.paper), LookMotif.opaque(LookMotif.mix(p.paper, 0xffffff, 0.42f)), 1.6f);
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                dl.gradRect(1f, 1f, dl.width - 2f, dl.height - 2f, 36f,
                        new int[]{LookMotif.argbByte(LookMotif.mix(p.bg, p.alt, 0.65f), p.alpha), p.bgArgb, LookMotif.argbByte(LookMotif.mix(p.bg, p.accent, 0.23f), p.alpha)},
                        new float[]{0f, 0.55f, 1f}, LookMotif.opaque(p.paper), 2.2f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height;
                int col = focused ? p.accent : p.paper;
                int well = focused ? LookMotif.mix(p.accent, p.onA, 0.16f) : LookMotif.mix(p.paper, p.bg, 0.8f);
                int ink = focused ? p.onA : LookMotif.legible(p.paper, p.ink, 4.5);
                dl.rect(0f, 0f, w, h, Math.min(30f, h * 0.26f), LookMotif.opaque(col), 0, 0f);
                dl.circle(42f, 45f, 27f, LookMotif.opaque(well), 0, 0f);
                if (lvl.hasLevel) {
                    float trackW = Math.max(20f, w - 36f);
                    dl.rect(18f, h - 14f, trackW, 4f, 2f, LookMotif.opaque(LookMotif.mix(col, ink, 0.18f)), 0, 0f);
                    dl.rect(18f, h - 14f, Math.max(2f, (trackW * lvl.level) / 100f), 4f, 2f, LookMotif.opaque(ink), 0, 0f);
                }
            }
        });

        // 23. Terrazzo
        LookMotif.register("terrazzo", new Base(0xF9F0D8, 0x135753, 0x173E3B, 0xDED9BD, 0xDF7856, "grid") {
            private int[] pal(LookMotif.SecondPalette p) {
                return new int[]{p.accent, p.alt, LookMotif.mix(p.accent, p.ink, 0.43f), LookMotif.mix(p.alt, 0xfffacd, 0.47f), LookMotif.mix(p.bg, p.accent, 0.36f)};
            }
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, d = Math.max(14f, Math.min(22f, h * 0.095f));
                int stone = LookMotif.argbByte(LookMotif.mix(p.bg, p.alt, 0.18f), p.alpha);
                int[] cp = pal(p);
                dl.rect(1f, 1f, w - 2f, h - 2f, 18f, stone, LookMotif.opaque(p.edge), 1.8f);
                addTerrazzoSpecks(dl, 10f, 3f, w - 20f, d, Math.round(w / 14f), 1, cp);
                addTerrazzoSpecks(dl, 10f, h - 3f - d, w - 20f, d, Math.round(w / 13f), 2, cp);
                addTerrazzoSpecks(dl, 3f, d, d, h - 2f * d, Math.round(h / 16f), 3, cp);
                addTerrazzoSpecks(dl, w - 3f - d, d, d, h - 2f * d, Math.round(h / 16f), 4, cp);
                dl.rect(d, d, w - 2f * d, h - 2f * d, 10f, p.bgArgb, 0, 0f);
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, d = Math.max(9f, Math.min(14f, h * 0.17f));
                int stone = LookMotif.argbByte(LookMotif.mix(p.bg, p.alt, 0.18f), p.alpha);
                int[] cp = pal(p);
                dl.rect(1f, 1f, w - 2f, h - 2f, 14f, stone, LookMotif.opaque(p.edge), 1.5f);
                addTerrazzoSpecks(dl, 6f, 2f, w - 12f, d, Math.round(w / 14f), 1, cp);
                addTerrazzoSpecks(dl, 6f, h - 2f - d, w - 12f, d, Math.round(w / 14f), 2, cp);
                dl.rect(d, d, w - 2f * d, h - 2f * d, 8f, p.bgArgb, 0, 0f);
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                float w = dl.width, h = dl.height, d = Math.max(14f, Math.min(20f, Math.min(w, h) * 0.06f));
                float innerTop = dl.headerRuleY > 0 ? 14f : d;
                int stone = LookMotif.argbByte(LookMotif.mix(p.bg, p.alt, 0.18f), p.alpha);
                int[] cp = pal(p);
                dl.rect(1f, 1f, w - 2f, h - 2f, 18f, stone, LookMotif.opaque(p.edge), 1.8f);
                addTerrazzoSpecks(dl, 10f, 3f, w - 20f, Math.max(6f, innerTop - 3f), Math.round(w / 13f), 1, cp);
                addTerrazzoSpecks(dl, 10f, h - 3f - d, w - 20f, d, Math.round(w / 13f), 2, cp);
                addTerrazzoSpecks(dl, 3f, innerTop, d, h - innerTop - d, Math.round(h / 14f), 3, cp);
                addTerrazzoSpecks(dl, w - 3f - d, innerTop, d, h - innerTop - d, Math.round(h / 14f), 4, cp);
                dl.rect(d, innerTop, w - 2f * d, h - innerTop - d, 10f, p.bgArgb, 0, 0f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                dl.rect(1f, 1f, dl.width - 2f, dl.height - 2f, 12f,
                        focused ? LookMotif.opaque(p.accent) : p.bgArgb,
                        LookMotif.opaque(focused ? p.accent : p.quiet), 1.8f);
            }
        });

        // 24. Reserve
        LookMotif.register("reserve", new Base(0x351F32, 0xF2D3A4, 0xFFF1DC, 0x543149, 0xBA8A84, "column") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, ry = Math.max(22f, Math.min(32f, h * 0.14f)), rx = ry * 0.8f, sy = h - 11f;
                dl.rect(1.5f, 1.5f, w - 3f, h - 3f, 24f, p.bgArgb, LookMotif.opaque(p.primary), 1.6f);
                dl.oval(w - rx - 26f, ry + 24f, rx, ry, LookMotif.opaque(p.accent), LookMotif.opaque(p.primary), 1.8f);
                dl.oval(w - rx - 26f, ry + 24f, rx - 4f, ry - 4f, 0, LookMotif.opaque(LookMotif.mix(p.accent, p.onA, 0.55f)), 1.1f);
                addStar4(dl, w - rx - 26f, ry + 24f, rx * .55f, LookMotif.opaque(p.onA));
                dl.segment(24f, sy, w / 2f - 12f, sy, LookMotif.opaque(p.quiet), 1.2f);
                addStar4(dl, w / 2f, sy, 6f, LookMotif.opaque(p.primary));
                dl.segment(w / 2f + 12f, sy, w - 24f, sy, LookMotif.opaque(p.quiet), 1.2f);
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, ry = Math.max(14f, h * 0.36f), rx = ry * 0.82f;
                dl.rect(1.5f, 1.5f, w - 3f, h - 3f, h / 2f, p.bgArgb, LookMotif.opaque(p.primary), 1.6f);
                dl.oval(rx + 14f, h / 2f, rx, ry, LookMotif.opaque(p.accent), LookMotif.opaque(p.primary), 1.5f);
                dl.oval(rx + 14f, h / 2f, rx - 3.2f, ry - 3.2f, 0, LookMotif.opaque(LookMotif.mix(p.accent, p.onA, 0.55f)), 1.0f);
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                float w = dl.width, h = dl.height;
                dl.rect(1.5f, 1.5f, w - 3f, h - 3f, 22f, p.bgArgb, LookMotif.opaque(p.primary), 1.6f);
                if (dl.headerRuleY > 0) {
                    dl.segment(24f, dl.headerRuleY, w / 2f - 12f, dl.headerRuleY, LookMotif.opaque(p.quiet), 1.2f);
                    addStar4(dl, w / 2f, dl.headerRuleY, 6f, LookMotif.opaque(p.primary));
                    dl.segment(w / 2f + 12f, dl.headerRuleY, w - 24f, dl.headerRuleY, LookMotif.opaque(p.quiet), 1.2f);
                }
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, ry = Math.min(22f, h * 0.4f), rx = ry * 0.82f;
                dl.oval(rx + 10f, h / 2f, rx, ry, LookMotif.opaque(focused ? p.accent : p.bg), LookMotif.opaque(p.primary), 1.7f);
                dl.oval(rx + 10f, h / 2f, rx - 3.2f, ry - 3.2f, 0,
                        LookMotif.opaque(focused ? LookMotif.mix(p.accent, p.onA, 0.55f) : p.primary), 1.0f);
                dl.segment(rx * 2f + 24f, h - 1f, w - 8f, h - 1f, LookMotif.opaque(p.quiet), 1.1f);
            }
        });

        // 25. Cove
        LookMotif.register("cove", new Base(0x083E59, 0x79EEE2, 0xF1FCFC, 0x105371, 0x55AED5, "grid") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height;
                dl.rect(1f, 1f, w - 2f, h - 2f, 26f, p.bgArgb, LookMotif.opaque(p.edge), 1.6f);
                addWaveGlyph(dl, 44f, 38f, 28f, LookMotif.opaque(p.primary), 2.8f);
                dl.circle(w - 58f, 38f, 10f, LookMotif.opaque(p.primary), 0, 0f);
                addWaveGlyph(dl, w - 58f, 62f, 34f, LookMotif.opaque(p.primary), 3.0f);
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height;
                dl.rect(1f, 1f, w - 2f, h - 2f, 20f, p.bgArgb, LookMotif.opaque(p.edge), 1.5f);
                if (lvl.idle || lvl.level <= 0) dl.segment(14f, h - 9f, w - 14f, h - 9f, LookMotif.opaque(p.edge), 2f);
                else addCoveWaves(dl, 14f, h - 22f, w - 28f, 19f, lvl.level,
                        LookMotif.opaque(LookMotif.mix(p.bg, p.alt, 0.67f)),
                        LookMotif.opaque(LookMotif.mix(p.alt, p.accent, 0.55f)),
                        LookMotif.opaque(p.accent));
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                dl.rect(1f, 1f, dl.width - 2f, dl.height - 2f, 30f, p.bgArgb, LookMotif.opaque(p.edge), 1.6f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, wh = Math.max(24f, h * 0.26f);
                dl.rect(1.5f, 1.5f, w - 3f, h - 3f, 22f,
                        LookMotif.opaque(focused ? LookMotif.mix(p.bg, p.accent, 0.14f) : p.mid),
                        LookMotif.opaque(focused ? p.primary : p.edge), focused ? 3.2f : 1.5f);
                if (lvl.idle || lvl.level <= 0) dl.segment(12f, h - 10f, w - 12f, h - 10f, LookMotif.opaque(p.edge), 2f);
                else addCoveWaves(dl, 12f, h - wh - 6f, w - 24f, wh, lvl.level,
                        LookMotif.opaque(LookMotif.mix(p.bg, p.alt, 0.67f)),
                        LookMotif.opaque(LookMotif.mix(p.alt, p.accent, 0.55f)),
                        LookMotif.opaque(p.accent));
            }
        });

        // 26. Sprint
        LookMotif.register("sprint", new Base(0x18191C, 0xFF7447, 0xFAF7EB, 0x2F3035, 0xB4BBC9, "column") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height;
                dl.rect(1f, 1f, w - 2f, h - 2f, 9f, p.bgArgb, LookMotif.opaque(p.quiet), 1.8f);
                addSlantTab(dl, 20f, 18f, Math.min(160f, w * 0.32f), 26f, LookMotif.opaque(p.accent));
                addSlantTab(dl, w - 102f, 18f, 76f, 44f, LookMotif.opaque(p.accent));
                addSlantTab(dl, w - 114f, 18f, 18f, 44f, LookMotif.opaque(p.accent));
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, tabW = Math.max(70f, w * 0.38f);
                dl.rect(1f, 1f, w - 2f, h - 2f, 8f, p.bgArgb, LookMotif.opaque(p.edge), 1.8f);
                if (lvl.idle || lvl.level <= 0) dl.rect(w - tabW, 8f, tabW - 12f, h - 16f, 4f, LookMotif.opaque(idleTab(p)), 0, 0f);
                else addSlantTab(dl, w - tabW - 10f, 8f, tabW, h - 16f, LookMotif.opaque(p.accent));
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                dl.rect(1f, 1f, dl.width - 2f, dl.height - 2f, 10f, p.bgArgb, LookMotif.opaque(p.edge), 1.6f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, tabW = Math.max(76f, w * 0.34f);
                dl.rect(0f, 0f, w, h, 4f, LookMotif.opaque(focused ? p.accent : p.mid), 0, 0f);
                if (lvl.idle || lvl.level <= 0) dl.rect(w - tabW, 6f, tabW - 6f, h - 12f, 4f, LookMotif.opaque(focused ? p.bg : idleTab(p)), 0, 0f);
                else addSlantTab(dl, w - tabW - 6f, 6f, tabW, h - 12f, LookMotif.opaque(focused ? p.bg : p.accent));
                if (focused && lvl.hasLevel && lvl.level > 0) {
                    float trackW = Math.max(20f, w - tabW - 70f);
                    dl.rect(52f, h - 10f, trackW, 3.5f, 1.75f, LookMotif.opaque(LookMotif.mix(p.onA, p.accent, 0.42f)), 0, 0f);
                    dl.rect(52f, h - 10f, Math.max(2f, (trackW * lvl.level) / 100f), 3.5f, 1.75f, LookMotif.opaque(p.onA), 0, 0f);
                }
            }
        });

        // 27. Cobalt (supports independent #163BBF -> #B73520 vermilion background recolor!)
        LookMotif.register("cobalt", new Base(0x163BBF, 0xF6F6EC, 0xF3F8FF, 0x264BC9, 0xB6C9FF, "grid") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                // The live glyph and its disc are measured together by CardView.
                dl.rect(1f, 1f, dl.width - 2f, dl.height - 2f, 26f, p.bgArgb, LookMotif.opaque(p.edge), 1.8f);
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, r = h * 0.34f;
                dl.rect(1f, 1f, w - 2f, h - 2f, h / 2f, p.bgArgb, LookMotif.opaque(p.edge), 1.6f);
                dl.circle(r + 14f, h / 2f, r, LookMotif.opaque(p.accent), 0, 0f);
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                dl.rect(1f, 1f, dl.width - 2f, dl.height - 2f, 28f, p.bgArgb, LookMotif.opaque(p.edge), 1.8f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height;
                dl.rect(1.5f, 1.5f, w - 3f, h - 3f, 22f,
                        focused ? LookMotif.opaque(p.accent) : p.bgArgb,
                        LookMotif.opaque(focused ? p.accent : LookMotif.mix(p.ink, p.bg, 0.58f)), 2.2f);
                dl.circle(44f, 43f, 27f, LookMotif.opaque(focused ? p.bg : p.mid), 0, 0f);
            }
        });

        // 28. Halftone
        LookMotif.register("halftone", new Base(0xFFE15F, 0x222127, 0x222127, 0xFFE15F, 0xE26D45, "column") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, cell = Math.max(10f, Math.min(13f, w * 0.022f));
                dl.rect(1.5f, 1.5f, w - 3f, h - 3f, 12f, p.bgArgb, LookMotif.opaque(p.ink), 2.8f);
                addHalftoneDots(dl, w - cell * 10f - 8f, 12f, 10, 7, cell, LookMotif.opaque(p.accent));
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, cell = Math.max(8f, Math.min(11f, h * 0.14f));
                dl.rect(1.5f, 1.5f, w - 3f, h - 3f, 10f, p.bgArgb, LookMotif.opaque(p.ink), 2.6f);
                addHalftoneDots(dl, w - cell * 5f - 8f, 10f, 5, 5, cell, LookMotif.opaque(p.accent));
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                float w = dl.width, h = dl.height, cell = Math.max(10f, Math.min(14f, w * 0.028f));
                dl.rect(1.5f, 1.5f, w - 3f, h - 3f, 14f, p.bgArgb, LookMotif.opaque(p.ink), 2.8f);
                addHalftoneDots(dl, w - cell * 8f - 8f, 10f, 8, 6, cell, LookMotif.opaque(p.accent));
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height;
                dl.rect(1.2f, 1.2f, w - 2.4f, h - 2.4f, 7f,
                        focused ? LookMotif.opaque(p.accent) : p.bgArgb,
                        focused ? 0 : LookMotif.opaque(p.ink), focused ? 0f : 2.2f);
                if (focused) addHalftoneDots(dl, w - 34f, 8f, 3, 4, 9f, LookMotif.opaque(p.onA));
            }
        });

        // 29. Fringe
        LookMotif.register("fringe", new Base(0x181829, 0x91F3FF, 0xFFFAFF, 0x292945, 0xFF73AB, "column") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                addFringeLayers(dl, p, 4f, 2f, 20f, 20f);
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                addFringeLayers(dl, p, 3.5f, 1.8f, Math.min(18f, dl.height * 0.35f), 16f);
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                addFringeLayers(dl, p, 4f, 2f, 24f, 20f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height;
                if (!focused) {
                    dl.rect(3f, 2f, w - 6f, h - 4f, 12f, LookMotif.opaque(p.mid), 0, 0f);
                    return;
                }
                float bw = Math.max(20f, w - 8f), bh = Math.max(16f, h - 6f);
                dl.rect(0f, 5f, bw, bh, 12f, LookMotif.opaque(p.alt), 0, 0f);
                dl.rect(8f, 1f, bw, bh, 12f, LookMotif.opaque(p.accent), 0, 0f);
                dl.rect(4f, 3f, bw, bh, 12f, LookMotif.opaque(p.ink), LookMotif.opaque(p.edge), 1f);
            }
        });

        // 30. Satsuma
        LookMotif.register("satsuma", new Base(0xFFF1DF, 0xB43516, 0x351A12, 0xF6DBBD, 0xFFAF34, "grid") {
            @Override public void buildCard(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, rr = Math.min(24f, h * 0.12f);
                // CardView owns the measured title band and icon well.
                dl.rect(1f, 1f, w - 2f, h - 2f, rr, p.bgArgb, p.bgArgb, 1f);
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, r = Math.min(18f, h * 0.25f), capW = Math.max(46f, Math.min(68f, h * 0.9f));
                dl.rect(1f, 1f, w - 2f, h - 2f, r, p.bgArgb, p.bgArgb, 1.5f);
                dl.rect(1f, 1f, capW, h - 2f, r, LookMotif.opaque(p.accent), 0, 0f);
                dl.rect(capW - r, 1f, r, h - 2f, 0f, LookMotif.opaque(p.accent), 0, 0f);
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                float w = dl.width, h = dl.height, rr = 22f;
                float hdrH = dl.headerRuleY > 0 ? Math.max(42f, Math.min(72f, dl.headerRuleY)) : Math.max(42f, Math.min(62f, h * 0.17f));
                dl.rect(1f, 1f, w - 2f, h - 2f, rr, p.bgArgb, p.bgArgb, 1.5f);
                dl.rect(1f, 1f, w - 2f, hdrH, rr, LookMotif.opaque(p.accent), 0, 0f);
                dl.rect(1f, hdrH - rr, w - 2f, rr, 0f, LookMotif.opaque(p.accent), 0, 0f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height;
                dl.rect(0f, 0f, w, h, 15f, LookMotif.opaque(focused ? p.accent : p.mid), 0, 0f);
                if (focused) {
                    dl.path(new float[]{w - 22f, w - 14f, w - 22f}, new float[]{h - 28f, h - 21f, h - 14f},
                            false, 0, LookMotif.opaque(p.onA), 2.4f);
                }
            }
        });
    }
}
