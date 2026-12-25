package co.tbrkr.herald;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

/** A tile's picture, cropped to fill its box. It stands in the icon's place or, darkened for the text, behind the tile. */
final class TilePicture extends Drawable {
    private final Bitmap bitmap;
    private final String shape;
    private Bitmap sized;
    private BitmapShader shader;
    private final Matrix crop = new Matrix();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint scrim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private int halvings;
    private float scrimTop = Float.NaN, scrimBottom = Float.NaN;
    private boolean scrimOff;

    TilePicture(Bitmap bitmap, String shape) {
        this.bitmap = bitmap;
        this.shape = shape;
    }

    /**
     * The bitmap halved until it is less than twice as large as its box. A shader reads four pixels for each one it draws
     * and ignores mipmaps, so a large picture in a small box would look jagged.
     */
    private void size(float width, float height) {
        int wanted = 0;
        float more = Math.min(bitmap.getWidth() / width, bitmap.getHeight() / height);
        for (; more >= 2f; more /= 2f) wanted++;
        if (shader != null && wanted == halvings) return;
        halvings = wanted;
        sized = bitmap;
        for (; wanted > 0; wanted--) {
            Bitmap larger = sized;
            sized = Bitmap.createScaledBitmap(larger, Math.max(1, larger.getWidth() / 2), Math.max(1, larger.getHeight() / 2), true);
            if (larger != bitmap) larger.recycle();
        }
        shader = new BitmapShader(sized, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        paint.setShader(shader);
    }

    /** In the icon's place: a square of this side around a point, on a canvas that is itself scaled. */
    void drawIcon(Canvas canvas, float centerX, float centerY, int side, float scale) {
        box.set(centerX - side / 2f, centerY - side / 2f, centerX + side / 2f, centerY + side / 2f);
        fill(canvas, box, TileMedia.radius(shape, side), 255, scale);
    }

    /** Behind the tile's text, with the shade that keeps white text readable. */
    void drawBackground(Canvas canvas, RectF tile, float radius, boolean off, int alpha) {
        fill(canvas, tile, radius, alpha, 1f);
        if (scrimTop != tile.top || scrimBottom != tile.bottom || scrimOff != off) {
            int more = off ? TileMedia.SCRIM_OFF : 0;
            scrim.setShader(new LinearGradient(0, tile.top, 0, tile.bottom, (TileMedia.SCRIM_TOP + more) << 24,
                    (TileMedia.SCRIM_BOTTOM + more) << 24, Shader.TileMode.CLAMP));
            scrimTop = tile.top;
            scrimBottom = tile.bottom;
            scrimOff = off;
        }
        scrim.setAlpha(alpha);
        canvas.drawRoundRect(tile, radius, radius, scrim);
    }

    private void fill(Canvas canvas, RectF to, float radius, int alpha, float canvasScale) {
        if (to.isEmpty() || !(canvasScale > 0f)) return;
        size(to.width() * canvasScale, to.height() * canvasScale);
        float scale = Math.max(to.width() / sized.getWidth(), to.height() / sized.getHeight());
        crop.setScale(scale, scale);
        crop.postTranslate(to.centerX() - sized.getWidth() * scale / 2f, to.centerY() - sized.getHeight() * scale / 2f);
        shader.setLocalMatrix(crop);
        paint.setAlpha(alpha);
        canvas.drawRoundRect(to, radius, radius, paint);
    }

    @Override public void draw(Canvas canvas) {
        android.graphics.Rect at = getBounds();
        if (!at.isEmpty()) drawIcon(canvas, at.exactCenterX(), at.exactCenterY(), Math.min(at.width(), at.height()), 1f);
    }

    @Override public void setAlpha(int alpha) {}
    @Override public void setColorFilter(ColorFilter filter) {}
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
