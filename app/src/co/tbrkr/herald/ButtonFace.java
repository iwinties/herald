package co.tbrkr.herald;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

/** Pro faces, drawn inside the original action hit area. Also used by floating icons. */
final class ButtonFace extends Drawable {
    private final String finish;
    private final int fill, text, contrast, line, ring, border, edge;
    private final float radius;
    private final boolean selected, strong;
    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path outline = new Path(), facet = new Path();
    private final RectF box = new RectF();
    private LinearGradient shine;
    private int alpha = 255;

    ButtonFace(String finish, int fill, int text, float radius, int line, int focusLine,
            String focusRing, boolean selected, int border, Integer edge) {
        this.finish = finish;
        this.fill = fill;
        this.text = text;
        this.radius = radius;
        this.line = line;
        this.selected = selected;
        this.border = selected ? 0 : border;
        this.edge = edge == null ? 0 : edge;
        boolean ownRing = selected && edge != null;
        strong = ownRing || !"normal".equals(focusRing);
        int width = "normal".equals(focusRing) ? line : focusLine;
        ring = selected ? (ownRing ? Math.max(width, border) : width) : 0;
        contrast = ownRing ? edge : Color.luminance(fill) > .179f ? Color.BLACK : Color.WHITE;
        pen.setStrokeJoin(Paint.Join.ROUND);
    }

    @Override protected void onBoundsChange(Rect bounds) {
        outline.rewind();
        facet.rewind();
        if (bounds.isEmpty()) return;
        float w = bounds.width(), h = bounds.height();
        float r = Math.min(radius, Math.min(w,h)/2);
        box.set(0,0,w,h);
        if ("cut".equals(finish)) {
            float k = Math.min(Math.min(w,h)*.32f, (r == 0 ? 6 : 8)*line);
            float s = k*.27f;
            outline.moveTo(k,0); outline.lineTo(w-s,0);
            outline.lineTo(w,s); outline.lineTo(w,h-k);
            outline.lineTo(w-k,h); outline.lineTo(s,h);
            outline.lineTo(0,h-s); outline.lineTo(0,k);
            outline.close();
            facet.moveTo(0,0); facet.lineTo(2*k,0); facet.lineTo(0,2*k); facet.close();
            facet.moveTo(w,h); facet.lineTo(w-2*k,h); facet.lineTo(w,h-2*k); facet.close();
            shine = new LinearGradient(0,0,w,h,0x44ffffff,0x43000000,Shader.TileMode.CLAMP);
        } else if ("ticket".equals(finish)) {
            float d = Math.min(2.6f*line, Math.min(h,w)*.135f), y = h/2;
            r = Math.min(r, .23f*h);
            outline.moveTo(r,0);
            outline.lineTo(w-r,0); outline.quadTo(w,0,w,r);
            outline.lineTo(w,y-d);
            outline.cubicTo(w-1.33f*d,y-d,w-1.33f*d,y+d,w,y+d);
            outline.lineTo(w,h-r); outline.quadTo(w,h,w-r,h);
            outline.lineTo(r,h); outline.quadTo(0,h,0,h-r);
            outline.lineTo(0,y+d);
            outline.cubicTo(1.33f*d,y+d,1.33f*d,y-d,0,y-d);
            outline.lineTo(0,r); outline.quadTo(0,0,r,0);
            outline.close();
        } else {
            outline.addRoundRect(box,r,r,Path.Direction.CW);
            if ("glass".equals(finish)) {
                shine = new LinearGradient(0,0,0,h,
                        new int[]{0xb0ffffff,0x55ffffff,0x30ffffff,0x0c040917,0x25070921,0x65ffffff},
                        new float[]{0,.19f,.46f,.47f,.83f,1},Shader.TileMode.CLAMP);
            } else if ("keycap".equals(finish)) {
                shine = new LinearGradient(0,0,0,h,
                        new int[]{0x88ffffff,0x20ffffff,0x00000000,0x17000000,0x99000000,0x55000000},
                        new float[]{0,.12f,.52f,.84f,.85f,1}, Shader.TileMode.CLAMP);
            }
        }
    }

    private void ink(int source, float factor) {
        pen.setShader(null);
        pen.setStyle(Paint.Style.FILL);
        pen.setColor(Style.scaleAlpha(source, Math.round(alpha * factor)));
    }

    // Clip a centered stroke against its own outline, leaving the same visual
    // weight around the recessed ticket notches, cut corners and rounded faces.
    private void edge(Canvas c, int rgb, float amount, float width) {
        ink(rgb,amount);
        pen.setStyle(Paint.Style.STROKE);
        pen.setStrokeWidth(2 * width);
        c.drawPath(outline,pen);
    }

    @Override public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        if (alpha == 0 || bounds.isEmpty()) return;
        float opacity = Color.alpha(fill)/255f;
        if (opacity == 0 && !selected && border == 0) return;
        int saved = canvas.save();
        canvas.translate(bounds.left,bounds.top);
        canvas.clipPath(outline);
        ink(fill,1);
        canvas.drawRect(box,pen);
        float w = box.width(), h = box.height();
        if (shine != null) {
            pen.setShader(shine);
            pen.setAlpha(Math.round(alpha * opacity));
            canvas.drawRect(box,pen);
        }
        switch (finish) {
            case "glass":
                edge(canvas,Color.WHITE,.67f*opacity,ring+line*.62f);
                ink(Color.WHITE, .36f*opacity);
                canvas.drawRoundRect(.22f*w,ring+line,.78f*w,ring+line*1.55f,line,line,pen);
                break;
            case "neon":
                // The path does not need a software shadow or a blurred bitmap.
                // Feather from the emitter toward the label, including on a TV GPU.
                int tube = selected ? Color.WHITE : text;
                for (int i=9; i>0; i--)
                    edge(canvas,tube,(10-i)*.011f*opacity,ring+line*(1.55f+.39f*i));
                edge(canvas,tube,.98f*opacity,ring+line*1.44f);
                edge(canvas,fill,1,ring+line*.72f);
                break;
            case "cut":
                ink(text,.20f*opacity);
                canvas.drawPath(facet,pen);
                edge(canvas,text,.67f*opacity,ring+line*.54f);
                break;
            case "keycap":
                edge(canvas,Color.BLACK,.48f*opacity,ring+line*.54f);
                edge(canvas,Color.WHITE,.46f*opacity,ring+line*.28f);
                break;
            case "ticket":
                edge(canvas,text,.40f*opacity,ring+line*.50f);
                ink(text,.56f*opacity);
                pen.setStrokeWidth(Math.max(1,line*.45f));
                float y = ring+line*1.55f;
                for (float x = line*3.5f; x < w-line*4; x += line*2.4f) {
                    float end = Math.min(w-line*3.5f,x+line*1.24f);
                    canvas.drawLine(x,y,end,y,pen);
                    canvas.drawLine(x,h-y,end,h-y,pen);
                }
                break;
        }
        if (border > 0) edge(canvas, edge, 1, border);
        if (selected) {
            if (strong) edge(canvas, SurfaceStyle.focusBackingColor(contrast), 1, ring + Math.max(2,ring/3));
            edge(canvas,contrast,strong ? 1 : .85f,ring);
        }
        canvas.restoreToCount(saved);
    }

    @Override public void setAlpha(int alpha) { this.alpha = alpha; invalidateSelf(); }
    @Override public int getAlpha() { return alpha; }
    @Override public void setColorFilter(ColorFilter filter) { pen.setColorFilter(filter); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
