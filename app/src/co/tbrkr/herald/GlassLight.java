package co.tbrkr.herald;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.text.Layout;
import android.widget.TextView;

import java.util.Map;

/** The same normalized geometry as glass-light.mjs. CardLight owns clipping and the clock. */
final class GlassLight {
    private static final int WHITE = 0xffffffff, DARK = 0xff03152d;
    private static final Shader.TileMode CLAMP = Shader.TileMode.CLAMP;
    private final String effect;
    private final float fit;
    private final boolean moved;
    private final int ink, shine;
    private final Shader fill, edge, pool;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF oval = new RectF();
    private float opacity;

    static boolean supports(Object name) {
        return "ripples".equals(name) || "fluted".equals(name) || "bloom".equals(name)
                || "liquid".equals(name) || "layers".equals(name);
    }

    // A fine stroke matches Studio's layered text shadow at bright intersections.
    // Reuse the measured layout so wrapping, downloaded fonts and RTL text stay aligned.
    static TextView caption(Context context, int background) {
        return new TextView(context) {
            @Override protected void onDraw(Canvas canvas) {
                Layout layout = getLayout();
                if (layout != null) {
                    Paint p = layout.getPaint();
                    int color = p.getColor();
                    float width = p.getStrokeWidth();
                    Paint.Style style = p.getStyle();
                    int saved = canvas.save();
                    try {
                        canvas.translate(getCompoundPaddingLeft(), getTotalPaddingTop());
                        p.setStyle(Paint.Style.STROKE);
                        p.setStrokeWidth(getTextSize() * .065f);
                        p.setColor(0xff000000 | background);
                        layout.draw(canvas);
                    } finally {
                        p.setColor(color);
                        p.setStrokeWidth(width);
                        p.setStyle(style);
                        canvas.restoreToCount(saved);
                    }
                }
                super.onDraw(canvas);
            }
        };
    }

    GlassLight(String effect, Map<String,Object> values, boolean moved) {
        this.effect = effect;
        // Leave room for the full motion at 100%. Enlarged artwork can bleed to the edge.
        fit = "bloom".equals(effect) ? .80f : "liquid".equals(effect) ? .86f : "layers".equals(effect) ? .94f : 1;
        this.moved = moved;
        Object main = values.get("effect_color"), highlight = values.get("effect_highlight_color");
        switch (effect) {
            case "ripples":
                ink = SurfaceDetails.color(main, 0xff34d7ff);
                shine = SurfaceDetails.color(highlight, 0xffbbfaff);
                fill = line(-95,-28,95,28, alpha(ink,0x33),shine,alpha(ink,0x66),WHITE,alpha(ink,0x33));
                edge = line(-110,30,110,-30, shine,alpha(ink,0x66),WHITE,ink,shine);
                break;
            case "fluted":
                ink = SurfaceDetails.color(main, 0xffb26927);
                shine = SurfaceDetails.color(highlight, 0xffffdd91);
                fill = line(0,0,100,0, alpha(DARK,0x8c),alpha(ink,0xb8),alpha(ink,0x32),
                        alpha(shine,0x48),alpha(WHITE,0xa0),alpha(shine,0xcf),alpha(ink,0xac));
                edge = line(0,0,100,0, alpha(shine,0),shine,WHITE,alpha(WHITE,0x44),alpha(shine,0));
                break;
            case "bloom":
                ink = SurfaceDetails.color(main, 0xffff62ad);
                shine = SurfaceDetails.color(highlight, 0xffffc7a1);
                fill = line(-42,0,34,-91, alpha(ink,0x44),alpha(shine,0xa8),alpha(ink,0x45),ink,shine);
                edge = line(20,0,-14,-93, alpha(shine,0),ink,WHITE,shine);
                break;
            case "liquid":
                ink = SurfaceDetails.color(main, 0xff1969d9);
                shine = SurfaceDetails.color(highlight, 0xff35e5ce);
                fill = new RadialGradient(-15,-13,96, new int[]{alpha(WHITE,0x10),alpha(shine,0x3a),
                        alpha(ink,0x57),ink,shine,WHITE}, null, CLAMP);
                edge = line(-57,-50,52,54, WHITE,shine,ink,WHITE,shine);
                break;
            case "layers":
                ink = SurfaceDetails.color(main, 0xff1ce8b2);
                shine = SurfaceDetails.color(highlight, 0xffbcf780);
                fill = line(-90,-14,85,32, ink,alpha(shine,0xbb),alpha(ink,0x44),alpha(ink,0xbf),shine);
                edge = line(-90,0,85,0, shine,WHITE,ink,shine,WHITE);
                break;
            default: throw new AssertionError(effect);
        }
        pool = "fluted".equals(effect) ? null : new RadialGradient(0,0,122,
                new int[]{ink, alpha(ink,0x88), alpha(ink,0)}, null, CLAMP);
    }

    private static int alpha(int color, int a) { return Style.scaleAlpha(color, a); }
    private static Shader line(int x, int y, int x2, int y2, int... colors) {
        return new LinearGradient(x, y, x2, y2, colors, null, CLAMP);
    }
    private static float wave(float t) { return (float)Math.sin(2 * Math.PI * t); }

    // Cache paths, brushes and gradients. The scaled canvas sets the geometry for each frame.
    private Paint brush(Shader shader, int color, float amount, float width) {
        paint.setShader(shader);
        paint.setColor(alpha(color, Math.round(opacity * amount)));
        paint.setStyle(width > 0 ? Paint.Style.STROKE : Paint.Style.FILL);
        if (width > 0) paint.setStrokeWidth(width);
        return paint;
    }
    private Paint solid(int color, float amount) { return brush(null, color, amount, 0); }
    private Paint wash(Shader shader, float amount) { return brush(shader, WHITE, amount, 0); }
    private Paint rim(Shader shader, float amount, float width) { return brush(shader, WHITE, amount, width); }
    private Paint stroke(int color, float amount, float width) { return brush(null, color, amount, width); }

    void draw(Canvas c, float w, float h, float t, float opacity) {
        this.opacity = opacity;
        float a = wave(t), b = wave(t + .25f);
        if ("fluted".equals(effect)) {
            fluted(c, w, h, a, b);
            return;
        }
        float unit = Math.min(w * .00124f, h * .00442f) * fit;
        int saved = c.save();
        c.translate(w * .86f, Math.min(h * .5f, w * .108f));
        c.scale(unit, unit);
        c.drawCircle(0, 0, 122, wash(pool, .31f));
        switch (effect) {
            case "ripples": ripples(c, t, b); break;
            case "bloom": bloom(c, t, a, b); break;
            case "liquid": liquid(c, t, a, b); break;
            case "layers": layers(c, t, a, b); break;
        }
        c.restoreToCount(saved);
    }

    private void fluted(Canvas c, float w, float h, float a, float b) {
        float pitch = w * .037f;
        // Finish the reflection on the far side when it is pulled away from the edge.
        for (int i = moved ? -9 : 0; i < 20; i++) {
            float x = w - (i + 1) * pitch;
            float k = Math.min(1, ((x + pitch) / w - .59f) / .34f);
            if (k <= 0) break;
            if (i < 0) k *= (10 + i) / 10f;
            float y = 36 + 28 * a + (x / w - .82f) * (160 + 65 * b);
            int saved = c.save();
            c.translate(x, 0);
            c.scale(pitch / 100, h / 100);
            c.drawRect(0, -250, 100, 350, wash(fill, .82f * k));
            c.drawRect(78, -250, 81.5f, 350, solid(WHITE, .58f * k));
            c.drawRect(2, -250, 6, 350, solid(ink, .74f * k));
            path.rewind();
            path.moveTo(0, y + 18);
            path.cubicTo(9, y - 18, 78, y + 10, 100, y - 30);
            path.lineTo(100, y - 14);
            path.cubicTo(65, y + 26, 20, y - 2, 0, y + 32);
            path.close();
            c.drawPath(path, wash(edge, .87f * k));
            c.drawRect(6, y + 37, 85, y + 38.4f, solid(shine, .27f * k));
            c.restoreToCount(saved);
        }
    }

    private void ripples(Canvas c, float t, float b) {
        c.rotate((float)Math.toDegrees(-.13));
        for (int i = 0; i < 5; i++) {
            float life = (t + (i + .26f) / 5) % 1;
            float r = 5 + 149 * life, y = 6 + life * 4;
            float amount = Math.min(1, life * 12) * (1 - life * life);
            oval.set(-r, y - r * .5f, r, y + r * .5f);
            oval.offset(0, 3);
            c.drawOval(oval, stroke(DARK, amount * .62f, 7));
            oval.offset(0, -3);
            c.drawOval(oval, rim(fill, amount * .69f, 5.3f));
            oval.offset(0, -1.8f);
            c.drawOval(oval, rim(edge, amount, 1.8f));
            oval.offset(0, 1.8f);
            c.drawArc(oval, (float)Math.toDegrees(.63 + .35 * b),
                    (float)Math.toDegrees(.93 + .02 * b), false, stroke(WHITE, amount * .81f, 2.2f));
        }
        float drop = (5 * t + .26f) % 1, rise = 4 * drop * (1 - drop);
        c.drawCircle(0, 6 - 28 * rise, 6 * rise, solid(shine, .9f));
        c.drawCircle(-1.7f * rise, 6 - 30 * rise, 2 * rise, solid(WHITE, .95f));
    }

    private void bloom(Canvas c, float t, float a, float b) {
        c.rotate((float)Math.toDegrees(.25 * a - .22));
        for (int i = 0; i < 8; i++) {
            float u = wave(t + i / 8f);
            int saved = c.save();
            c.rotate(i * 45 + (float)Math.toDegrees(.17 * u));
            c.scale(.85f + .17f * a, .86f + .12f * u + .105f * b);
            path.rewind();
            path.moveTo(0, 6);
            path.cubicTo(-17, -15, -56, -65, -13, -97);
            path.cubicTo(12, -116, 62, -72, 0, 6);
            path.close();
            c.drawPath(path, wash(fill, .6f + .15f * u));
            c.drawPath(path, rim(edge, .88f, 1.6f));
            path.rewind();
            path.moveTo(-1, -3);
            path.cubicTo(-6, -39, -41, -73, -8, -96);
            c.drawPath(path, stroke(shine, .56f, 1.5f));
            c.restoreToCount(saved);
        }
        c.drawCircle(0, 0, 7 + 2 * a, solid(shine, .95f));
        c.drawCircle(-1.9f, -2, 2.9f, solid(WHITE, .9f));
    }

    private void liquid(Canvas c, float t, float a, float b) {
        c.rotate((float)Math.toDegrees(-.62 + .48 * b));
        c.scale(1 + .105f * a, .83f - .12f * a);
        path.rewind();
        for (int i = 0; i < 64; i++) {
            float q = i / 64f;
            float r = 75 + 12 * wave(3 * q - t) + 7 * wave(2 * q + t) + 5 * wave(4 * q + t);
            float x = r * wave(q + .25f), y = r * wave(q);
            if (i == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
        }
        path.close();
        c.drawPath(path, wash(fill, .91f));
        c.drawPath(path, rim(edge, .98f, 2.6f));
        path.rewind();
        path.moveTo(-46, -21);
        path.cubicTo(-29, -53 + 8 * a, 15, -54, 35, -34);
        path.cubicTo(-4, -45, -28, -27, -46, -21);
        c.drawPath(path, solid(WHITE, .89f));
        path.rewind();
        path.moveTo(-14, 42);
        path.cubicTo(9, 54, 47, 42 + 9 * b, 52, 8);
        c.drawPath(path, stroke(shine, .92f, 4));
        c.drawCircle(83 + 4 * a, 49 - 8 * b, 12 - 3 * a, solid(ink, .74f));
        c.drawCircle(80 + 4 * a, 45 - 8 * b, 4, solid(WHITE, .95f));
    }

    private void slab(float y) {
        path.rewind();
        path.moveTo(-8, y - 35);
        path.quadTo(0, y - 38, 8, y - 35);
        path.lineTo(87, y - 5);
        path.quadTo(99, y, 87, y + 5);
        path.lineTo(8, y + 35);
        path.quadTo(0, y + 38, -8, y + 35);
        path.lineTo(-87, y + 5);
        path.quadTo(-99, y, -87, y - 5);
        path.close();
    }

    private void layers(Canvas c, float t, float a, float b) {
        c.rotate((float)Math.toDegrees(-.07 + .08 * b));
        for (int i = 3; i >= 0; i--) {
            float v = wave(t - i * .07f);
            int saved = c.save();
            c.translate(5 * v, (i - 1.5f) * (21 + 7 * a));
            slab(6);
            c.drawPath(path, solid(DARK, .63f));
            c.drawPath(path, stroke(ink, .82f, 2));
            slab(0);
            c.drawPath(path, wash(fill, .59f + .18f * v));
            c.drawPath(path, rim(edge, .95f, 1.8f));
            path.rewind();
            path.moveTo(-79, 6);
            path.lineTo(-7, 33);
            path.quadTo(0, 36, 7, 33);
            path.lineTo(77, 7);
            c.drawPath(path, stroke(WHITE, .43f + .24f * b, 1.5f));
            c.restoreToCount(saved);
        }
    }
}
