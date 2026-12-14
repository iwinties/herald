package co.tbrkr.herald;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;

import java.util.Map;

/**
 * Light behind the card content. The shapes, timing and still frame also live
 * in Studio's card-light.mjs. All brushes are created once per card. There is
 * no bitmap, filter pass, video sampling, service or permanent frame callback.
 */
final class CardLight implements Runnable {
    private static final float TAU = (float)(2 * Math.PI);
    private final String effect, motion;
    private final float strength, unit;
    private final int main, highlight;
    private final boolean useMain, useHighlight, edited;
    private final Drawable surface;
    private final RectF frame = new RectF();
    private final Path boundary = new Path(), shape = new Path();
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix pixels = new Matrix();
    private final Shader[] brushes;
    private final GlassLight glass;
    private final SurfaceDetails.Placement placement;
    private float radius = -1, opacity;
    private float[] bulbs;
    private boolean showing, pending;
    private long began;

    static CardLight create(Drawable background, Map<String,Object> style, int height, int alpha) {
        Object name = style.get("background_effect");
        return name == null || "none".equals(name) || alpha <= 0 ? null :
                new CardLight(background, style, height, alpha);
    }

    private CardLight(Drawable surface, Map<String,Object> values, int height, int alpha) {
        this.surface = surface;
        effect = (String)values.get("background_effect");
        placement = new SurfaceDetails.Placement(values, "effect");
        edited = placement.edited();
        glass = GlassLight.supports(effect) ? new GlassLight(effect, values, edited) : null;
        motion = (String)values.getOrDefault("effect_motion", "still");
        strength = alpha / 255f * (int)values.getOrDefault("effect_strength", 80) / 100f;
        unit = Math.max(.5f, height / 1080f);
        main = SurfaceDetails.color(values.get("effect_color"), 0);
        highlight = SurfaceDetails.color(values.get("effect_highlight_color"), 0);
        useMain = values.get("effect_color") instanceof String && !"auto".equals(values.get("effect_color"));
        useHighlight = values.get("effect_highlight_color") instanceof String && !"auto".equals(values.get("effect_highlight_color"));
        switch (effect) {
            case "aurora":
                brushes = new Shader[]{glow(ink(0x04e9bd)), glow(gleam(0x9061ff)), glow(ink(0x06bded)),
                        across(fade(ink(0x68fff3),0), fade(ink(0x65ffd5),0xbf), fade(ink(0x77e7ff),0xd5),
                                fade(gleam(0x8583ff),0x85), fade(gleam(0x6e70ff),0))};
                break;
            case "chase":
                brushes = new Shader[]{glow(ink(0xffb134)), glow(gleam(0xff377f))};
                break;
            case "prism":
                brushes = new Shader[]{across(fade(ink(0x7081ff),0), fade(ink(0x8380ff),0x55),
                        fade(gleam(0x61e9ff),0xc3), 0xfaf9f6ff, fade(ink(0x5d63ff),0x50),
                        fade(ink(0xa38aff),0)), glow(gleam(0xf75afd))};
                break;
            case "rain":
                brushes = new Shader[]{glow(gleam(0x86cbff)), glow(ink(0x378fe1)),
                        new LinearGradient(0, 0, 0, 1, fade(gleam(0xb5e6ff),0), gleam(0xc4eeff), Shader.TileMode.CLAMP)};
                break;
            case "bokeh":
                brushes = new Shader[]{glow(ink(0xff8928)), glow(gleam(0xfff9ce)), glow(ink(0xffac20))};
                break;
            case "aurora_glass":
                brushes = new Shader[]{glow(ink(0x48ffd2)), glow(gleam(0xc99aff)),
                        curtain(ink(0x48ffd2)), curtain(gleam(0xc99aff)), thread(0xff031527),
                        thread(ink(0x48ffd2)), thread(gleam(0xc99aff))};
                break;
            case "landscape":
                brushes = new Shader[]{glow(gleam(0xf26b35))};
                break;
            case "orbit":
                brushes = new Shader[]{glow(ink(0x89c9ff)), glow(gleam(0xffd178))};
                break;
            default: brushes = new Shader[0];
        }
    }

    // Auto keeps the original shade of each brush. A specified ink replaces
    // just its family of colors, including fully transparent custom ink.
    private int ink(int rgb) { return useMain ? main : 0xff000000 | rgb; }
    private int gleam(int rgb) { return useHighlight ? highlight : 0xff000000 | rgb; }
    private static int fade(int argb, int alpha) { return Style.scaleAlpha(argb, alpha); }

    private static Shader glow(int argb) {
        return new RadialGradient(0, 0, 1, new int[]{argb, fade(argb,0x70), fade(argb,0)},
                new float[]{0, .46f, 1}, Shader.TileMode.CLAMP);
    }

    private static Shader across(int... colors) {
        return new LinearGradient(0, 0, 1, 0, colors, null, Shader.TileMode.CLAMP);
    }

    boolean paintVisible() { return showing; }

    void visible(boolean next) {
        if (showing == next) return;
        showing = next;
        if (next) {
            began = SystemClock.uptimeMillis();
            if (!"still".equals(motion)) surface.invalidateSelf();
        } else if (pending) {
            surface.unscheduleSelf(this);
            pending = false;
        }
    }

    @Override public void run() {
        // A clipped or removed card gets no further work until it draws again.
        pending = false;
        if (showing) surface.invalidateSelf();
    }

    void draw(Canvas c, RectF rect, float r, int alpha) {
        if (alpha == 0 || rect.isEmpty()) return;
        long now = SystemClock.uptimeMillis();
        int period = SurfaceDetails.period(motion, showing && !"still".equals(motion)
                && ValueAnimator.areAnimatorsEnabled());
        float t = period == 0 ? 0 : ((now - began) % period) / (float)period;
        if (period > 0 && !pending && surface.getCallback() != null) {
            // 20 Hz at most. Static and hidden cards never schedule frames.
            pending = true;
            surface.scheduleSelf(this, now + 50);
        }
        opacity = strength * alpha;
        float w = rect.width(), h = rect.height();
        r = Math.min(r, Math.min(w, h) / 2);
        if (frame.width() != w || frame.height() != h || radius != r) {
            frame.set(0, 0, w, h);
            radius = r;
            boundary.rewind();
            boundary.addRoundRect(frame, r, r, Path.Direction.CW);
            if ("chase".equals(effect)) positionLights();
            if ("aurora".equals(effect)) {
                // Build the path in pixels before the hardware renderer flattens the curves.
                pixels.setScale(w,h);
                brushes[3].setLocalMatrix(pixels);
            } else if ("aurora_glass".equals(effect) && edited) {
                pixels.setScale(w,1);
                for (int i=4; i<=6; i++) brushes[i].setLocalMatrix(pixels);
            }
        }
        int saved = c.save();
        c.translate(rect.left, rect.top);
        c.clipPath(boundary);
        if (edited && !"chase".equals(effect)) {
            float x = SurfaceDetails.pivotX(effect, w), y = SurfaceDetails.pivotY(effect, w, h);
            c.translate(placement.x(w, x), placement.y(h, y));
            c.scale(placement.scale, placement.scale);
            c.translate(-x, -y);
        }
        switch (effect) {
            case "aurora": aurora(c, w, h, t); break;
            case "chase": chase(c, w, h, t); break;
            case "prism": prism(c, w, h, t); break;
            case "rain": rain(c, w, h, t); break;
            case "bokeh": bokeh(c, w, h, t); break;
            case "aurora_glass": auroraGlass(c, w, h, t); break;
            case "landscape": landscape(c, w, h, t); break;
            case "equalizer": equalizer(c, w, h, t); break;
            case "contours": contours(c, w, h, t); break;
            case "orbit": orbit(c, w, h, t); break;
            case "weave": weave(c, w, h, t); break;
            default: if (glass != null) glass.draw(c, w, h, t, opacity);
        }
        c.restoreToCount(saved);
    }

    private static float wave(float t) { return (float)Math.sin(TAU * t); }
    private void brush(int index, float amount) {
        p.setShader(brushes[index]);
        p.setStyle(Paint.Style.FILL);
        p.setAlpha(Math.round(opacity * amount));
    }
    private void color(int argb, float amount) {
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Style.scaleAlpha(argb, Math.round(opacity * amount)));
    }

    private void pool(Canvas c, int ink, float x, float y, float rx, float ry, float amount) {
        int saved = c.save();
        c.translate(x, y);
        c.scale(rx, ry);
        brush(ink, amount);
        c.drawCircle(0, 0, 1, p);
        c.restoreToCount(saved);
    }

    private void aurora(Canvas c, float w, float h, float t) {
        float a = wave(t), b = wave(t + .25f);
        pool(c, 0, w*(.27f + .18f*a), h*1.08f, .67f*w, .88f*h, .58f);
        pool(c, 1, w*(.85f + .14f*b), h*.02f, .55f*w, .92f*h, .68f);
        pool(c, 2, .9f*w, h*(.69f + .22f*a), .52f*w, .42f*h, .36f);
        for (int i = 0; i < 4; i++) {
            float u = wave(t + i*.065f), v = wave(t + .25f + i*.065f);
            float y = .78f + i*.068f, crest = .23f + .16f*u;
            shape.rewind();
            shape.moveTo(-.08f, y);
            shape.cubicTo(.25f, 1.18f + .15f*v, .49f + .1f*u, .83f, .72f, crest);
            shape.cubicTo(.84f, -.04f + .15f*v, .9f, .36f + .26f*u, 1.1f, -.2f + i*.12f);
            shape.lineTo(1.1f, -.14f + i*.12f);
            shape.cubicTo(.87f, .50f + .26f*u, .85f, .02f + .15f*v, .72f, crest+.055f);
            shape.cubicTo(.49f + .1f*u, 1.04f, .23f, 1.11f + .15f*v, -.08f, y);
            shape.transform(pixels);
            brush(3, .33f - i*.052f);
            c.drawPath(shape,p);
        }
    }

    private void positionLights() {
        RectF rail = new RectF(frame);
        float margin = Math.min(9*unit, Math.min(frame.width(), frame.height()) / 4);
        rail.inset(margin, margin);
        float edge = Math.max(0, radius - margin);
        shape.rewind();
        shape.addRoundRect(rail, edge, edge, Path.Direction.CW);
        PathMeasure measure = new PathMeasure(shape,false);
        float length = measure.getLength();
        int n = 4 * Math.max(4, Math.min(48, Math.round(length / (80*unit))));
        bulbs = new float[2*n];
        float[] xy = new float[2];
        for (int i = 0; i < n; i++) {
            measure.getPosTan(length * (i+.5f) / n, xy, null);
            bulbs[2*i] = xy[0];
            bulbs[2*i+1] = xy[1];
        }
    }
    private void chase(Canvas c, float w, float h, float t) {
        // Move the glow independently so all four sides of the rail stay lit.
        float center = placement.x(w, SurfaceDetails.pivotX(effect, w));
        float drift = Math.min(.28f*w, Math.min(center, w-center));
        pool(c, 1, center + drift*wave(t), placement.y(h, 0), .67f*w, .66f*h, .26f);
        float bulb = unit * placement.scale;
        int n = bulbs.length / 2;
        for (int i=0; i<n; i++) {
            float x = bulbs[2*i], y = bulbs[2*i+1];
            float k = Math.max(0, wave(4f*i/n - 2*t + .25f));
            k *= k;
            if (k > .05f) pool(c, 0, x, y, 16*bulb, 16*bulb, k*.76f);
            color(ink(0xffcf7d), .48f + k*.52f);
            c.drawCircle(x,y,bulb*(1.65f+k*1.4f),p);
            if (k > .3f) {
                color(0xfffffce5, k);
                c.drawCircle(x,y,bulb*1.9f,p);
            }
        }
    }

    private void shard(Canvas c, int rgb, float amount, float x,float y,float x2,float y2,float x3,float y3, boolean tip) {
        color(rgb, amount);
        shape.rewind();
        shape.moveTo(x,y);
        shape.lineTo(x2,y2);
        // Finish exposed facets in a point beyond the original frame.
        if (edited && tip) shape.lineTo(x+.8f*(x2+x3-2*x),y+.8f*(y2+y3-2*y));
        shape.lineTo(x3,y3);
        shape.close();
        c.drawPath(shape,p);
    }
    private void prism(Canvas c, float w, float h, float t) {
        pool(c, 1, w, .7f*h, .6f*w, .9f*h, .34f);
        c.scale(w,h);
        float a = wave(t), b = wave(t+.25f), x = .8f + a*.05f, y = .43f + b*.13f;
        shard(c,gleam(0x8fd5ff),.28f, x,y, .43f,0, .92f,0, true);
        shard(c,ink(0x6135ff),.57f, x,y, .92f,0, 1,0, true);
        shard(c,0xfffefbff,.47f, x,y, 1,0, 1,.24f, true);
        shard(c,gleam(0x72fcff),.34f, x,y, 1,.24f, 1,1, true);
        shard(c,ink(0x1a0f4b),.55f, x,y, 1,1, .46f,1, true);
        shard(c,ink(0x99aeff),.18f, .12f,1, .39f,.68f, x,y, false);
        shard(c,gleam(0xbc7fff),.32f, 0,.65f, .23f,1, edited ? -.12f : 0,edited ? 1.21f : 1, false);
        shard(c,ink(0x6f8aff),.27f, edited ? -.09f : 0,edited ? -.23f : 0, .14f,0, 0,.65f, false);
        c.translate(.72f + a*.39f,0);
        c.skew(-.35f,0);
        c.scale(.25f,1);
        brush(0,.24f);
        c.drawRect(0,edited ? -3 : 0,1,edited ? 4 : 1,p);
    }

    private void rain(Canvas c, float w, float h, float t) {
        pool(c,0,.85f*w,0,.54f*w,.72f*h,.38f);
        pool(c,1,.1f*w,h,.52f*w,.59f*h,.22f);
        for (int i=0; i<46; i++) {
            float speed = 1 + i%3, at = (t*speed + i*.618034f)%1;
            float y = (1.34f*at - .32f)*h;
            float x = ((i*37)%47)/46f*w + (.5f*h - y)*.23f;
            float width = (.75f + .4f*speed)*unit, len = (.09f+.063f*speed)*h;
            int saved = c.save();
            c.translate(x,y);
            c.skew(-.23f,0);
            c.scale(width,len);
            brush(2,.09f+.083f*speed);
            c.drawRect(-.5f,0,.5f,1,p);
            c.restoreToCount(saved);
            color(gleam(0xe2faff),.12f*speed);
            c.drawCircle(x-.23f*len,y+len,width*.64f,p);
        }
    }

    private void bokeh(Canvas c,float w,float h,float t) {
        pool(c,0,w,.06f*h,w*.56f,h*1.2f,.56f);
        pool(c,1,w*.61f,h,w*.58f,h*.8f,.52f);
        for (int i=0; i<19; i++) {
            float a = wave(t + .17f*i), b = wave(t+.25f+.17f*i);
            float x = (.03f + (i*7%19)/19f + a*.056f)*w;
            float y = ((i*13%19)/18f + b*.15f)*h;
            float r = (.05f + (i%5)*.043f + .009f*a)*Math.min(h,w);
            int rgb = i%3==0 ? ink(0xff812f) : gleam(0xfffdea);
            pool(c, i%3==0 ? 2 : 1, x,y,r*1.48f,r*1.48f,.49f);
            color(rgb, .06f + .05f*(b+1));
            c.drawCircle(x,y,r,p);
            if (i%3!=0) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(1.2f*unit);
                p.setColor(Style.scaleAlpha(rgb,Math.round(opacity*.63f)));
                c.drawCircle(x,y,r,p);
            }
        }
    }

    // A dark fold and a bright fold share a translucent background. The TV
    // composites it over the current program. No screen pixels enter Herald.
    private static Shader curtain(int argb) {
        return new LinearGradient(0, 0, 0, 1, new int[]{fade(argb, 0), fade(argb, 40),
                fade(argb, 164), argb, fade(argb, 0)}, new float[]{0, .38f, .72f, .86f, 1},
                Shader.TileMode.CLAMP);
    }

    // Fade each thread at both ends instead of leaving a square cutoff on a moved light.
    private static Shader thread(int rgb) {
        return new LinearGradient(0, 0, 1.2f, 0, new int[]{fade(rgb,0), rgb, rgb, fade(rgb,0)},
                new float[]{0, .12f, 1/1.2f, 1}, Shader.TileMode.CLAMP);
    }

    private void auroraGlass(Canvas c, float w, float h, float t) {
        float drift = wave(t), swell = wave(t + .25f);
        pool(c, 0, w*(.72f+.12f*drift), h*.52f, .42f*w, .64f*h, .36f);
        pool(c, 1, w*(.92f+.08f*swell), h*.21f, .28f*w, .64f*h, .46f);
        int n = Math.min(112, Math.max(28, Math.round(w/(6*unit))));
        float pitch = w/n;
        int end = edited ? (int)Math.ceil(1.2*n) : n;
        for (int band=0; band<2; band++) {
            shape.rewind();
            for (int i=0; i<=end; i++) {
                float u = i/(float)n;
                float x = u*w;
                float lift = wave(1.55f*u+t+band*.35f) * (.07f+.10f*u)
                        + .048f*wave(3.17f*u-t+band*.11f);
                float y = h*(1.12f - .94f*u + lift + band*.15f);
                if (i==0) shape.moveTo(x,y); else shape.lineTo(x,y);
                float ripple = wave(17*u+t+band*.07f);
                float length = h*(.54f+.14f*ripple+.085f*wave(23*u-2*t));
                float weight = Math.max(0, Math.min(u, 6-5*u))*(.70f+.14f*wave(3*u-t)+.15f*ripple);
                int mark = c.save();
                c.translate(x, y-length*.86f);
                c.scale(pitch, length);
                brush(band+2, weight);
                c.drawRect(-.57f, 0, .57f, 1, p);
                c.restoreToCount(mark);
            }
            if (edited) brush(4, .26f);
            else color(0xff031527, .26f);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(5*unit);
            c.drawPath(shape,p);
            if (edited) brush(band+5, .65f);
            else color(band==0 ? ink(0x48ffd2) : gleam(0xc99aff), .65f);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.6f*unit);
            c.drawPath(shape,p);
        }
    }

    private void landscape(Canvas c, float w, float h, float t) {
        float a = wave(t), b = wave(t+.25f);
        float x = w*(.83f+a*.019f), y = h*(.285f+b*.04f);
        float r = Math.min(Math.min(w,h)*.153f, w*.077f);
        pool(c,0,x,y,r*2.25f,r*2.25f,.33f);
        color(gleam(0xf26b35),.92f);
        c.drawCircle(x,y,r,p);
        for (int i=0; i<3; i++) {
            float dx = a*w*.014f*(i+1);
            float right = h*(.26f+i*.21f+.025f*b);
            shape.rewind();
            // Continue the hills past all edges, even at the 40% minimum.
            if (edited) {
                shape.moveTo(-3*w,(.54f+.16f*i)*h);
                shape.cubicTo(-1.55f*w,(1.33f+.12f*i)*h,-.52f*w,(.13f+.33f*i)*h,-.04f*w,(.79f+.11f*i)*h);
            } else shape.moveTo(-.04f*w,(.79f+.11f*i)*h);
            shape.cubicTo(.2f*w,1.12f*h,.36f*w+dx,(.52f+i*.23f)*h,.55f*w+dx,(.69f+.11f*i)*h);
            shape.cubicTo(.76f*w+dx,(.86f-i*.05f)*h,(.72f+.09f*i)*w+dx,right-.16f*h,1.08f*w,right);
            if (edited) {
                shape.cubicTo((1.44f-.09f*i)*w-dx,right+.16f*h,1.56f*w,(1.2f+.05f*i)*h,4*w,(.35f+.21f*i)*h);
                shape.lineTo(4*w,4*h);
                shape.lineTo(-3*w,4*h);
            } else {
                shape.lineTo(1.08f*w,1.08f*h);
                shape.lineTo(-.04f*w,1.08f*h);
            }
            shape.close();
            color(ink(0x126568),.19f+.19f*i);
            c.drawPath(shape,p);
        }
    }

    private void equalizer(Canvas c, float w, float h, float t) {
        int n = Math.min(72,Math.max(18,Math.round(w/(14*unit))));
        float step = w/n;
        int primary = ink(0xbaff47), accent = gleam(0xb589ff);
        for (int i=0; i<n; i++) {
            float u = (float)i/n;
            float level = .5f+.25f*wave(2*t+u*4)+.16f*wave(3*t-u*7)+.09f*wave(t+u*13);
            float amount = Math.max(0,(u-.55f)/.45f);
            float x = (i+.15f)*step, band = step*.7f;
            float pitch = h*(.12f+.86f*amount)/15;
            int bars = (int)Math.ceil(2+5*amount+(12-5*amount)*level);
            color(i%5<2 ? accent : primary,.2f+.26f*amount);
            for (int j=0; j<bars; j++) {
                float y = h-(j+1)*pitch;
                c.drawRect(x,y,x+band,y+pitch*.72f,p);
            }
            color(i%5<2 ? primary : accent,.41f+.46f*amount);
            float y = h-(bars+1.7f)*pitch;
            c.drawRect(x,y,x+band,y+Math.max(1.4f*unit,.44f*pitch),p);
        }
    }

    private void contours(Canvas c, float w, float h, float t) {
        float size = Math.min(w,h), a = wave(t), b = wave(t+.25f);
        for (int end=0; end<2; end++) {
            float x = w*(end==1 ? -.06f : .97f)+size*.048f*a;
            float y = h*(end==1 ? 1.27f : .04f)+size*.04f*b;
            for (int i=0; i<17; i++) {
                float r = (.07f+.056f*i)*Math.min(h,w*.51f);
                float k = wave(t+i*.047f)*.1f;
                shape.rewind();
                shape.moveTo(x-r,y-.22f*r);
                shape.cubicTo(x-1.03f*r,y-.91f*r,x-.53f*r,y-r,x+.17f*r,y-r);
                shape.cubicTo(x+.95f*r,y-r,x+r,y+.46f*r,x+.39f*r,y+.68f*r);
                shape.cubicTo(x-.08f*r,y+.86f*r,x-(.28f+k)*r,y+.28f*r,x-.54f*r,y+.63f*r);
                shape.cubicTo(x-(.88f+k)*r,y+r,x-1.31f*r,y+.42f*r,x-r,y-.22f*r);
                shape.close();
                boolean index = i%5==0;
                color(index ? gleam(0xae5419) : ink(0x127157),(index ? .52f : .39f)*(1-.044f*i));
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(unit*(index ? 2.5f : 1.55f));
                c.drawPath(shape,p);
            }
        }
    }

    private void orbit(Canvas c, float w, float h, float t) {
        int primary = ink(0x89c9ff), accent = gleam(0xffd178);
        float x = w*.835f, y = h*.335f, r = Math.min(h*.112f,w*.058f);
        for (int i=0; i<38; i++) {
            float pulse = .5f+.5f*wave(t+i*.36f);
            color(i%4==0 ? accent : primary,.18f+pulse*.48f);
            c.drawCircle((i*23%39+.5f)*w/39,(i*13%41+.5f)*h/41,unit*(.8f+pulse),p);
        }
        pool(c,0,x,y,3.5f*r,3.5f*r,.48f);
        c.translate(x,y);
        c.rotate((float)Math.toDegrees(-.48f+.085f*wave(t)));
        color(primary,.8f);
        c.drawCircle(0,0,r,p);
        color(0xff07142c,.7f);
        c.drawCircle(r*.26f,r*.045f,r*.9f,p);
        for (int i=0; i<3; i++) {
            float rx = r*(1.98f+i*1.5f), ry = r*(.48f+i*.88f);
            float phase = t*(i==1 ? -1 : 1)+.16f+.29f*i;
            color(i==0 ? accent : primary,i==0 ? .86f : .43f);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth((i==0 ? 2.5f : 1.4f)*unit);
            c.drawOval(-rx,-ry,rx,ry,p);
            float sx = rx*wave(phase+.25f), sy = ry*wave(phase);
            pool(c,1,sx,sy,r*.68f,r*.68f,.64f);
            color(accent,.96f);
            c.drawCircle(sx,sy,r*(i==1 ? .21f : .14f),p);
        }
    }

    private void weave(Canvas c, float w, float h, float t) {
        float step = Math.min(h*.18f,w*.061f), band = .64f*step, gap = band/2;
        c.translate(w*.973f+wave(t)*step*.34f,h*.20f+wave(t+.25f)*step*.28f);
        c.rotate((float)Math.toDegrees(-.57f));
        for (int axis=0; axis<2; axis++) {
            if (axis==1) c.rotate(90);
            int thread = axis==1 ? gleam(0xffd8ab) : ink(0xfc885e);
            for (int i=-2; i<=2; i++) {
                float y = i*step-gap;
                float amount = .38f+.13f*wave(t+.17f*i+axis*.5f);
                for (int j=-3; j<=3; j++) {
                    if (Math.abs(j)<=2 && (i+j+axis)%2!=0) continue;
                    float x = (j-1)*step+(j>-3 ? gap : 0);
                    float end = (j+1)*step-(j<3 ? gap : 0);
                    color(0xff140919,.35f);
                    c.drawRect(x,y+.09f*step,end,y+.09f*step+band,p);
                    color(thread,amount);
                    c.drawRect(x,y,end,y+band,p);
                    color(thread,.46f);
                    c.drawRect(x,y+band*.06f,end,y+band*.115f,p);
                    c.drawRect(x,y+band*.81f,end,y+band*.865f,p);
                }
            }
        }
    }
}
