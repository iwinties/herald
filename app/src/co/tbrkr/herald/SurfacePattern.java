package co.tbrkr.herald;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;

import java.util.Map;

/** Background-only paint. A small repeating tile or radial shader, never a screen-sized bitmap. */
final class SurfacePattern extends GradientDrawable {
    private Ink ink;
    private CardLight light;
    private RectF bounds;
    private MotifCanvas motifCanvas;
    private Map<String, Object> motifStyle;
    private String motifSurface; // null | "card" | "chip" | "tile"
    private String motifAccentHex;
    private int motifSlot;
    private boolean motifFocused;
    private LookMotif.LiveLevel motifLevel = LookMotif.LiveLevel.idleDefault();
    private LookMotif.MotionPose motifPartPose;
    private TilePicture picture;
    private boolean pictureOff;
    private Graph graph;
    private int strokeWidth, strokeColor;
    private Paint borderPaint;

    /** A picture that takes the place of every fill. Corners and border stay the tile's own. */
    void setPicture(TilePicture value) {
        picture = value;
        if (value != null && bounds == null) bounds = new RectF();
        invalidateSelf();
    }

    void setPictureOff(boolean off) {
        if (pictureOff == off) return;
        pictureOff = off;
        if (picture != null) invalidateSelf();
    }

    /** A graph above the fill or picture and below the tile's text. */
    void setGraph(java.util.List<?> points, float lineWidth) {
        graph = new Graph(points, lineWidth, graph == null ? 0xffffffff : graph.ink);
        if (bounds == null) bounds = new RectF();
        invalidateSelf();
    }

    void setGraphInk(int argb) {
        if (graph == null || graph.ink == argb) return;
        graph.ink = argb;
        invalidateSelf();
    }

    @Override public void setStroke(int width, int color) {
        strokeWidth = width;
        strokeColor = color;
        super.setStroke(width, color);
    }

    void setMotifPartPose(LookMotif.MotionPose pose) {
        if (motifPartPose == pose) return;
        motifPartPose = pose;
        invalidateSelf();
    }

    void lightVisible(boolean visible) {
        if (light != null) light.visible(visible);
    }

    void configureCard(Map<String,Object> style, int height, int accent, int background, int alpha) {
        lightVisible(false);
        if (LookMotif.isActive(style)) {
            motifStyle = style;
            motifSurface = "card";
            motifAccentHex = LookMotif.rgbHex(accent & 0xffffff);
            motifLevel = LookMotif.LiveLevel.idleDefault();
            if (motifCanvas == null) motifCanvas = new MotifCanvas();
            light = null;
            ink = null;
            invalidateSelf();
            return;
        }
        motifSurface = null;
        motifStyle = null;
        light = CardLight.create(this, style, height, alpha);
        if (light != null && bounds == null) bounds = new RectF();
        configure(style, height, accent, background, alpha);
    }

    void configureMotifChip(Map<String, Object> style, String accentHex, LookMotif.LiveLevel level) {
        motifStyle = style;
        motifSurface = "chip";
        motifAccentHex = accentHex;
        motifLevel = level != null ? level : LookMotif.LiveLevel.idleDefault();
        if (motifCanvas == null) motifCanvas = new MotifCanvas();
        light = null;
        ink = null;
        invalidateSelf();
    }

    void configureMotifTile(Map<String, Object> style, String accentHex, int slotIdx, boolean focused, LookMotif.LiveLevel level) {
        motifStyle = style;
        motifSurface = "tile";
        motifAccentHex = accentHex;
        motifSlot = slotIdx;
        motifFocused = focused;
        motifLevel = level != null ? level : LookMotif.LiveLevel.idleDefault();
        if (motifCanvas == null) motifCanvas = new MotifCanvas();
        light = null;
        ink = null;
        invalidateSelf();
    }

    void clearMotif() {
        motifSurface = null;
        motifStyle = null;
        motifPartPose = null;
    }

    void configure(Map<String,Object> style, int height, int accent, int background, int alpha) {
        ink = Ink.make(style, height, accent, background, alpha);
        invalidateSelf();
    }

    private boolean stateFill;

    // Switching GradientDrawable from a gradient to setColor can leave the
    // old shader attached on Android TV. Replace both stops, suppressing the
    // resting decoration only for focus fills (resting "on" chips keep patterns/stripes).
    void setChipStateFill(int argb) {
        setChipStateFill(argb, true);
    }

    void setChipStateFill(int argb, boolean suppressDetails) {
        stateFill = suppressDetails;
        setGradientType(LINEAR_GRADIENT);
        setColors(new int[]{argb, argb});
        invalidateSelf();
    }

    void restoreChipDetails() { stateFill = false; }

    @Override public void draw(Canvas canvas) {
        if (picture != null && !getBounds().isEmpty()) drawPicture(canvas);
        else drawSurface(canvas);
        if (graph != null && !getBounds().isEmpty()) {
            bounds.set(getBounds());
            bounds.inset(strokeWidth, strokeWidth);
            graph.draw(canvas, getBounds(), bounds, Math.max(0f, getCornerRadius() - strokeWidth), getAlpha());
        }
    }

    private void drawPicture(Canvas canvas) {
        bounds.set(getBounds());
        // GradientDrawable puts its fill and border on this same rectangle.
        bounds.inset(strokeWidth / 2f, strokeWidth / 2f);
        float radius = Math.min(getCornerRadius(), Math.min(bounds.width(), bounds.height()) / 2f);
        picture.drawBackground(canvas, bounds, radius, pictureOff, getAlpha());
        if (strokeWidth <= 0) return;
        if (borderPaint == null) {
            borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            borderPaint.setStyle(Paint.Style.STROKE);
        }
        borderPaint.setStrokeWidth(strokeWidth);
        borderPaint.setColor(Style.scaleAlpha(strokeColor, getAlpha()));
        canvas.drawRoundRect(bounds, radius, radius, borderPaint);
    }

    private void drawSurface(Canvas canvas) {
        if (motifSurface != null && motifStyle != null && motifCanvas != null) {
            android.graphics.Rect b = getBounds();
            if (b.isEmpty()) return;
            boolean hud = !"card".equals(motifSurface);
            LookMotif.MotifPalette pal = LookMotif.MotifPalette.resolve(motifStyle, motifAccentHex, hud);
            LookMotif.DrawList dl = "card".equals(motifSurface)
                    ? LookMotif.buildCard(pal, motifStyle, b.width(), b.height(), motifLevel)
                    : "tile".equals(motifSurface)
                            ? LookMotif.buildTile(pal, motifStyle, b.width(), b.height(), motifSlot, motifFocused, motifLevel)
                            : LookMotif.buildChip(pal, motifStyle, b.width(), b.height(), motifLevel);
            motifCanvas.draw(canvas, dl, b.left, b.top, b.width(), b.height(), getAlpha(), motifPartPose);
            return;
        }
        super.draw(canvas);
        if (stateFill || getBounds().isEmpty()) return;
        if (ink != null) {
            ink.bounds.set(getBounds());
            ink.draw(canvas, ink.bounds, getCornerRadius(), getAlpha());
        }
        if (light != null && light.paintVisible()) {
            bounds.set(getBounds());
            light.draw(canvas, bounds, getCornerRadius(), getAlpha());
        }
    }

    /** The line of a tile's graph and the area below it. The paths are kept until the points or the size change. */
    private static final class Graph {
        private final java.util.List<?> points;
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG), area = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path lines = new Path(), areas = new Path(), clip = new Path();
        private int ink, width = -1, height = -1;

        Graph(java.util.List<?> points, float lineWidth, int ink) {
            this.points = points;
            this.ink = ink;
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(lineWidth);
            line.setStrokeCap(Paint.Cap.ROUND);
            line.setStrokeJoin(Paint.Join.ROUND);
        }

        void draw(Canvas canvas, android.graphics.Rect tile, RectF inside, float radius, int alpha) {
            if (width != tile.width() || height != tile.height()) {
                width = tile.width();
                height = tile.height();
                lines.rewind();
                areas.rewind();
                for (float[] run : TileMedia.runs(points, width, height)) {
                    lines.moveTo(run[0], run[1]);
                    areas.moveTo(run[0], height);
                    areas.lineTo(run[0], run[1]);
                    // A single point still needs a segment, or there is nothing to put the round ends on.
                    if (run.length == 2) lines.lineTo(run[0] + .01f, run[1]);
                    for (int i = 2; i < run.length; i += 2) {
                        lines.lineTo(run[i], run[i + 1]);
                        areas.lineTo(run[i], run[i + 1]);
                    }
                    areas.lineTo(run[run.length - 2], height);
                    areas.close();
                }
            }
            int save = canvas.save();
            clip.rewind();
            clip.addRoundRect(inside, radius, radius, Path.Direction.CW);
            canvas.clipPath(clip);
            canvas.translate(tile.left, tile.top);
            int opaque = Style.scaleAlpha(ink, alpha);
            area.setColor(Style.scaleAlpha(opaque, TileMedia.FILL_ALPHA));
            line.setColor(Style.scaleAlpha(opaque, TileMedia.LINE_ALPHA));
            canvas.drawPath(areas, area);
            canvas.drawPath(lines, line);
            canvas.restoreToCount(save);
        }
    }

    static final class Ink {
        private final SurfaceDetails d;
        private final Paint pattern = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stripe = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();
        private final RectF bounds = new RectF();
        private final Matrix origin = new Matrix();
        private float pixelsPerUnit = 1;

        static Ink make(Map<String,Object> style, int height, int accent, int background, int alpha) {
            return alpha > 0 && SurfaceDetails.enabled(style)
                    ? new Ink(new SurfaceDetails(style, height, accent, background, alpha)) : null;
        }

        private Ink(SurfaceDetails detail) {
            d = detail;
            if ("none".equals(d.pattern)) return;
            if (d.single && !"custom".equals(d.pattern)) return;
            if ("rings".equals(d.pattern)) {
                float edge = (float) d.line / d.step;
                pattern.setShader(new RadialGradient(0, 0, d.step,
                        new int[]{d.patternColor, d.patternColor, d.patternColor & 0xffffff, d.patternColor & 0xffffff},
                        new float[]{0f, edge * .7f, edge * 1.3f, 1f}, Shader.TileMode.REPEAT));
                return;
            }
            // The shader matrix handles magnification. Never allocate a scaled bitmap.
            boolean custom = "custom".equals(d.pattern);
            int size = custom && d.placement.scale > 1 ? 24 : d.step;
            Bitmap tile = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            pixelsPerUnit = (float)d.step / size;
            Canvas c = new Canvas(tile);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(d.patternColor);
            if (custom) {
                int[] colors = new int[4];
                for (int level = 1; level <= 3; level++) colors[level] = Style.scaleAlpha(d.patternColor, level*85);
                int[] pixels = new int[size * size];
                for (int y = 0; y < size; y++)
                    for (int x = 0; x < size; x++)
                        pixels[y*size + x] = colors[d.inkAt((2*x+1)*12/size, (2*y+1)*12/size)];
                tile.setPixels(pixels, 0, size, 0, 0, size, size);
            } else if ("dots".equals(d.pattern)) {
                c.drawCircle(d.step / 2f, d.step / 2f, d.dotRadius, p);
            } else if ("grid".equals(d.pattern)) {
                c.drawRect(0, 0, d.step, d.line, p);
                c.drawRect(0, 0, d.line, d.step, p);
            } else {
                p.setStrokeWidth(d.line);
                // Continue through both corners so the diagonal has no seams.
                for (int i = 0; i <= 2; i++)
                    c.drawLine(-d.step, (i+1)*d.step, 2*d.step, (i-2)*d.step, p);
            }
            BitmapShader shader = new BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
            if (custom && d.placement.scale > 1) {
                // Preserve the 24 x 24 mask cells, as in Studio's crisp-edged SVG.
                pattern.setFilterBitmap(false);
                if (android.os.Build.VERSION.SDK_INT >= 33)
                    shader.setFilterMode(BitmapShader.FILTER_MODE_NEAREST);
            }
            pattern.setShader(shader);
        }

        void draw(Canvas canvas, RectF r, float radius, int alpha) {
            if (alpha == 0 || r.isEmpty()) return;
            int save = canvas.save();
            clip.rewind();
            clip.addRoundRect(r, radius, radius, Path.Direction.CW);
            canvas.clipPath(clip);
            if (d.single && pattern.getShader() == null && !"none".equals(d.pattern)) {
                stamp(canvas, r, alpha);
            } else if (pattern.getShader() != null) {
                SurfaceDetails.Placement pos = d.placement;
                boolean rings = !d.single && "rings".equals(d.pattern);
                float period = d.step * pos.scale, inset = rings ? 0 : period / 2;
                float autoX = rings ? r.width() * .92f : d.single ? r.width() / 2 : inset;
                float autoY = rings ? r.height() * .08f : d.single ? r.height() / 2 : inset;
                float x = r.left + pos.x(r.width(), autoX) - inset;
                float y = r.top + pos.y(r.height(), autoY) - inset;
                float zoom = pixelsPerUnit * pos.scale;
                origin.setScale(zoom, zoom);
                origin.postTranslate(x, y);
                pattern.getShader().setLocalMatrix(origin);
                pattern.setAlpha(alpha);
                if (d.single) {
                    canvas.save();
                    canvas.clipRect(x, y, x + period, y + period);
                }
                canvas.drawRect(r, pattern);
                if (d.single) canvas.restore();
            }
            if (!"none".equals(d.stripe)) {
                stripe.setColor(Style.scaleAlpha(d.stripeColor, alpha));
                line(canvas, r, 0);
                if (d.twice) line(canvas, r, d.stripeWidth * 2);
            }
            canvas.restoreToCount(save);
        }

        // Render one built-in shape as a path at the final scale, even at 600%.
        private void stamp(Canvas c, RectF r, int alpha) {
            SurfaceDetails.Placement pos = d.placement;
            c.save();
            c.translate(r.left + pos.x(r.width(), r.width() / 2), r.top + pos.y(r.height(), r.height() / 2));
            c.scale(pos.scale, pos.scale);
            float size = d.step;
            c.translate(-size / 2, -size / 2);
            c.clipRect(0, 0, size, size);
            Paint p = pattern;
            p.setColor(Style.scaleAlpha(d.patternColor, alpha));
            float center = size * .5f, edge = d.line * .5f;
            p.setStrokeWidth(d.line);
            p.setStyle(Paint.Style.STROKE);
            switch (d.pattern) {
                case "dots":
                    p.setStyle(Paint.Style.FILL);
                    c.drawCircle(center, center, size * .25f, p);
                    break;
                case "rings": c.drawCircle(center, center, center - edge, p); break;
                case "grid": c.drawRect(edge, edge, size - edge, size - edge, p); break;
                default: c.drawLine(0, size, size, 0, p);
            }
            c.restore();
        }

        private void line(Canvas canvas, RectF r, int inset) {
            int end = inset + d.stripeWidth;
            switch (d.stripe) {
                case "top": canvas.drawRect(r.left, r.top + inset, r.right, r.top + end, stripe); break;
                case "bottom": canvas.drawRect(r.left, r.bottom - end, r.right, r.bottom - inset, stripe); break;
                case "left": canvas.drawRect(r.left + inset, r.top, r.left + end, r.bottom, stripe); break;
                case "right": canvas.drawRect(r.right - end, r.top, r.right - inset, r.bottom, stripe); break;
            }
        }
    }
}
