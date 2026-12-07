package co.tbrkr.herald;

import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;

/** A cached alpha mask so software and hardware overlay canvases use the same blur. */
final class DropShadow {
    final int reach, offset;
    private final boolean strong;
    private final Paint blit = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint glowBlit = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect src = new Rect(), dst = new Rect();
    private Bitmap mask, glowMask;
    private float lastRadius, lastGlowRadius;
    private int lastGlowSpread;

    DropShadow(String style, int screenHeight) {
        strong = "strong".equals(style);
        reach = Math.round(screenHeight * (strong ? .040f : "soft".equals(style) ? .024f : 0f));
        offset = reach == 0 ? 0 : Math.round(screenHeight * (strong ? .011f : .006f));
    }

    void draw(Canvas canvas, int left, int top, int width, int height, float radius) {
        if (reach == 0 || width <= 0 || height <= 0) return;
        prepare(width,height,radius);
        canvas.drawBitmap(mask, left - reach, top - reach + offset, blit);
    }

    /** Cached soft Gaussian outer glow blitted purely by GPU texture draw on every frame. */
    void drawGlow(Canvas canvas, int left, int top, int width, int height, float radius, int spread, int argb) {
        if (spread <= 0 || width <= 0 || height <= 0 || (argb >>> 24) == 0) return;
        prepareGlow(width, height, radius, spread);
        glowBlit.setColor(argb);
        canvas.drawBitmap(glowMask, left - spread, top - spread, glowBlit);
    }

    /** Stretch only the flat runs of a small blur mask while the video card changes size. */
    void drawMoving(Canvas canvas, int left, int top, int width, int height, float radius) {
        if (reach == 0 || width <= 0 || height <= 0) return;
        int cap = 2*reach + (int)Math.ceil(radius);
        int source = 2*cap + 1;
        prepare(source,source,radius);
        int border = cap+reach;
        int outerWidth = width+2*reach, outerHeight = height+2*reach;
        int bx = Math.min(border,outerWidth/2), by = Math.min(border,outerHeight/2);
        int[] cuts = {0,border,border+1,mask.getWidth()};
        int[] xs = {0,bx,outerWidth-bx,outerWidth}, ys = {0,by,outerHeight-by,outerHeight};
        int x = left-reach, y = top-reach+offset;
        for (int row=0; row<3; row++) for (int col=0; col<3; col++) {
            if (row == 1 && col == 1) continue;
            src.set(cuts[col], cuts[row], cuts[col + 1], cuts[row + 1]);
            dst.set(x + xs[col], y + ys[row], x + xs[col + 1], y + ys[row + 1]);
            canvas.drawBitmap(mask, src, dst, blit);
        }
    }

    private void prepareGlow(int width, int height, float radius, int spread) {
        int w = width + 2 * spread, h = height + 2 * spread;
        if (glowMask == null || glowMask.getWidth() != w || glowMask.getHeight() != h
                || lastGlowRadius != radius || lastGlowSpread != spread) {
            glowMask = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8);
            glowMask.setDensity(Bitmap.DENSITY_NONE);
            Canvas buffer = new Canvas(glowMask);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(Color.WHITE);
            paint.setMaskFilter(new BlurMaskFilter(Math.max(1f, spread * .68f), BlurMaskFilter.Blur.NORMAL));
            buffer.drawRoundRect(spread, spread, spread + width, spread + height, radius, radius, paint);
            paint.setMaskFilter(null);
            paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
            buffer.drawRoundRect(spread, spread, spread + width, spread + height, radius, radius, paint);
            lastGlowRadius = radius;
            lastGlowSpread = spread;
        }
    }

    private void prepare(int width, int height, float radius) {
        int w = width + 2 * reach, h = height + 2 * reach;
        if (mask == null || mask.getWidth() != w || mask.getHeight() != h || lastRadius != radius) {
            mask = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8);
            mask.setDensity(Bitmap.DENSITY_NONE);
            Canvas buffer = new Canvas(mask);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            // A broad lower shadow gives depth. A tighter contact shadow grounds the edge.
            paint.setColor(strong ? 0x68000000 : 0x48000000);
            paint.setMaskFilter(new BlurMaskFilter(reach * .52f, BlurMaskFilter.Blur.NORMAL));
            buffer.drawRoundRect(reach, reach, reach + width, reach + height, radius, radius, paint);
            int faceTop = reach - offset;
            float contactTop = faceTop + offset * .30f;
            paint.setColor(strong ? 0x46000000 : 0x34000000);
            paint.setMaskFilter(new BlurMaskFilter(reach * .17f, BlurMaskFilter.Blur.NORMAL));
            buffer.drawRoundRect(reach, contactTop, reach + width, contactTop + height, radius, radius, paint);
            // Translucent surfaces must still show the scene at their configured opacity.
            paint.setMaskFilter(null);
            paint.setColor(Color.BLACK);
            paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
            buffer.drawRoundRect(reach, faceTop, reach + width, faceTop + height, radius, radius, paint);
            lastRadius = radius;
        }
    }
}
