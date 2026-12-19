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

    static void registerAll() {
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
                float w = dl.width, h = dl.height, sideW = Math.max(64f, Math.min(108f, w * 0.18f));
                float gap = Math.max(7f, w * 0.015f), r = Math.min(18f, h * 0.08f);
                dl.rect(0f, 0f, sideW, h, r, LookMotif.opaque(p.accent), 0, 0f);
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
                dl.circle(br + 18f, br + 16f, br, LookMotif.opaque(p.paper), LookMotif.opaque(LookMotif.mix(p.paper, 0xffffff, 0.42f)), 2f);
                addStar4(dl, br + 16f, br + 18f, br * .52f, LookMotif.opaque(p.primary));
                addStar4(dl, br * 1.47f + 18f, br * .54f + 16f, br * .21f, LookMotif.opaque(p.primary));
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
                float innerTop = dl.headerRuleY > 0 ? Math.min(d, 14f) : d;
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
                dl.oval(rx + 26f, ry + 24f, rx, ry, LookMotif.opaque(p.accent), LookMotif.opaque(p.primary), 1.8f);
                dl.oval(rx + 26f, ry + 24f, rx - 4f, ry - 4f, 0, LookMotif.opaque(LookMotif.mix(p.accent, p.onA, 0.55f)), 1.1f);
                addStar4(dl, rx + 26f, ry + 24f, rx * .55f, LookMotif.opaque(p.onA));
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
                if (lvl.idle || lvl.level <= 0) dl.rect(w - tabW, 8f, tabW - 12f, h - 16f, 4f, LookMotif.opaque(LookMotif.mix(p.accent, LookMotif.contrastRatio(p.onA, 0) > LookMotif.contrastRatio(p.onA, 0xFFFFFF) ? 0 : 0xFFFFFF, 0.34f)), 0, 0f);
                else addSlantTab(dl, w - tabW - 10f, 8f, tabW, h - 16f, LookMotif.opaque(p.accent));
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                dl.rect(1f, 1f, dl.width - 2f, dl.height - 2f, 10f, p.bgArgb, LookMotif.opaque(p.edge), 1.6f);
            }
            @Override public void buildTile(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, int idx, boolean focused, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, tabW = Math.max(76f, w * 0.34f);
                dl.rect(0f, 0f, w, h, 4f, LookMotif.opaque(focused ? p.accent : p.mid), 0, 0f);
                if (lvl.idle || lvl.level <= 0) dl.rect(w - tabW, 6f, tabW - 6f, h - 12f, 4f, LookMotif.opaque(focused ? p.bg : LookMotif.mix(p.accent, LookMotif.contrastRatio(p.onA, 0) > LookMotif.contrastRatio(p.onA, 0xFFFFFF) ? 0 : 0xFFFFFF, 0.34f)), 0, 0f);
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
                float w = dl.width, h = dl.height, cell = Math.max(10f, Math.min(16f, w * 0.028f));
                dl.rect(1.5f, 1.5f, w - 3f, h - 3f, 12f, p.bgArgb, LookMotif.opaque(p.ink), 2.8f);
                addHalftoneDots(dl, w - cell * 10f - 8f, 12f, 10, 7, cell, LookMotif.opaque(p.accent));
                dl.rect(20f, 18f, Math.min(140f, w * 0.28f), 26f, 3f, LookMotif.opaque(p.accent), 0, 0f);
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
                float w = dl.width, h = dl.height, dx = 4f, dy = 2f, r = 20f;
                float bw = Math.max(20f, w - dx * 2f - 2f), bh = Math.max(20f, h - dy * 2f - 2f);
                dl.rect(1f, 1f + dy * 2f, bw, bh, r, LookMotif.opaque(p.alt), 0, 0f);
                dl.rect(1f + dx * 2f, 1f, bw, bh, r, LookMotif.opaque(p.accent), 0, 0f);
                dl.rect(1f + dx, 1f + dy, bw, bh, r, p.bgArgb, LookMotif.opaque(p.edge), 1f);
            }
            @Override public void buildChip(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s, LookMotif.LiveLevel lvl) {
                float w = dl.width, h = dl.height, dx = 3.5f, dy = 1.8f, r = Math.min(18f, h * 0.35f);
                float bw = Math.max(20f, w - dx * 2f - 2f), bh = Math.max(16f, h - dy * 2f - 2f);
                dl.rect(1f, 1f + dy * 2f, bw, bh, r, LookMotif.opaque(p.alt), 0, 0f);
                dl.rect(1f + dx * 2f, 1f, bw, bh, r, LookMotif.opaque(p.accent), 0, 0f);
                dl.rect(1f + dx, 1f + dy, bw, bh, r, p.bgArgb, LookMotif.opaque(p.edge), 1f);
            }
            @Override public void buildDock(LookMotif.DrawList dl, LookMotif.SecondPalette p, Map<String, Object> s) {
                float w = dl.width, h = dl.height, dx = 4f, dy = 2f, r = 24f;
                float bw = Math.max(20f, w - dx * 2f - 2f), bh = Math.max(20f, h - dy * 2f - 2f);
                dl.rect(1f, 1f + dy * 2f, bw, bh, r, LookMotif.opaque(p.alt), 0, 0f);
                dl.rect(1f + dx * 2f, 1f, bw, bh, r, LookMotif.opaque(p.accent), 0, 0f);
                dl.rect(1f + dx, 1f + dy, bw, bh, r, p.bgArgb, LookMotif.opaque(p.edge), 1f);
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
