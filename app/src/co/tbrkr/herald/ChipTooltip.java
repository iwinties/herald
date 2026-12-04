package co.tbrkr.herald;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Typeface;
import android.view.Gravity;
import android.util.TypedValue;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Map;

/** A content-sized overlay with ink, pointer and shadow inside its own window. */
final class ChipTooltip extends FrameLayout {
    private final LinearLayout face;
    private final DropShadow shadow;
    private final int tip, color, heightPx;
    private final String corner;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final GradientDrawable fill = new GradientDrawable();
    private final Path triangle = new Path();
    private int anchor;
    private float radius;
    private boolean above;
    final boolean dim;

    private int ink(String hex) {
        int rgb = Color.parseColor(hex);
        return dim ? Color.rgb(Math.round(Color.red(rgb)*.72f),Math.round(Color.green(rgb)*.72f),
                Math.round(Color.blue(rgb)*.72f)) : rgb;
    }

    ChipTooltip(Context context, Map<String,Object> style, String label, int h, boolean dim) {
        super(context);
        this.dim = dim;
        heightPx = h;
        tip = Math.max(3, Math.round(.006f * h));
        shadow = new DropShadow((String)style.get("chip_tooltip_shadow"), h);
        corner = (String)style.get("chip_tooltip_corner");
        int opacity = (int)style.get("chip_tooltip_opacity");
        color = ink((String)style.get("chip_tooltip_background")) & 0xffffff
                | Math.round(255 * opacity / 100f) << 24;
        setPadding(shadow.reach, shadow.reach + tip, shadow.reach, shadow.reach + shadow.offset + tip);
        face = new LinearLayout(context);
        face.setGravity(Gravity.CENTER_VERTICAL);
        face.setBaselineAligned(false);
        int foreground = ink((String)style.get("chip_tooltip_text_color"));
        String size = (String)style.get("chip_tooltip_size");
        float textSize = h * ("small".equals(size) ? .020f : "medium".equals(size) ? .025f : .028f);
        Typeface typeface = Fonts.face((String)style.get("chip_tooltip_font"), FontNames.weightValue(style.get("chip_tooltip_font_weight")));
        TextView action = new TextView(context);
        action.setIncludeFontPadding(false);
        action.setText(label);
        action.setTextColor(foreground);
        action.setTypeface(typeface);
        action.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize);
        face.addView(action, new LinearLayout.LayoutParams(-2, -2, 1f));

        int keyX = Math.max(3, Math.round(textSize * .28f));
        int keyY = Math.max(2, Math.round(textSize * .11f));
        KeyCap ok = new KeyCap(context, "OK", typeface, textSize * .74f, (foreground & 0xffffff) | 0xd0000000, keyX, keyY);
        GradientDrawable outline = new GradientDrawable();
        outline.setColor(Color.TRANSPARENT);
        outline.setStroke(Math.max(1, Math.round(h * .001f)), (foreground & 0xffffff) | 0x73000000);
        outline.setCornerRadius(Math.max(2f, textSize * .22f));
        ok.setBackground(outline);
        LinearLayout.LayoutParams keyParams = new LinearLayout.LayoutParams(-2, -2);
        keyParams.setMarginStart(Math.round(textSize * .46f));
        face.addView(ok, keyParams);

        String pad = (String)style.get("chip_tooltip_padding");
        int px = Math.max(2, Math.round(h * ("compact".equals(pad) ? .007f : "normal".equals(pad) ? .013f : .018f)));
        int py = Math.max(2, Math.round(px * .55f));
        face.setPadding(px, py, px, py);
        fill.setColor(color);
        String border = (String)style.get("chip_tooltip_border");
        if (!"none".equals(border)) fill.setStroke(Math.max(1, Math.round(h * ("thin".equals(border) ? .001f
                : "medium".equals(border) ? .002f : .0035f))), ink((String)style.get("chip_tooltip_border_color")));
        face.setBackground(fill);
        addView(face, new FrameLayout.LayoutParams(-2,-2));
        setContentDescription(label + ", OK");
    }

    /**
     * The OK hint, centered horizontally on its glyph bounds. Before Android 15 a TextView sizes by advance
     * widths, which clipped the K's arm and set the letters right of center on Android 14 TVs. The baseline
     * stays where a TextView without font padding puts it.
     */
    private static final class KeyCap extends View {
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        private final Rect bounds = new Rect();
        private final String text;
        private final int width, height, baseline;

        KeyCap(Context context, String text, Typeface typeface, float size, int color, int padX, int padY) {
            super(context);
            this.text = text;
            ink.setTypeface(typeface);
            ink.setTextSize(size);
            ink.setColor(color);
            ink.getTextBounds(text, 0, text.length(), bounds);
            Paint.FontMetricsInt metrics = ink.getFontMetricsInt();
            width = Math.max((int)Math.ceil(ink.measureText(text)), bounds.width()) + 2 * padX;
            height = metrics.descent - metrics.ascent + 2 * padY;
            baseline = padY - metrics.ascent;
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            setMeasuredDimension(resolveSize(width, widthSpec), resolveSize(height, heightSpec));
        }

        @Override protected void onDraw(Canvas canvas) {
            canvas.drawText(text, ChipLayout.inkX(getWidth(), bounds.left, bounds.right),
                    baseline + (getHeight() - height) / 2, ink);
        }
    }

    int gap(boolean above) { return (above ? getPaddingBottom() : getPaddingTop()) - tip; }

    void aim(int x, boolean above) {
        if (anchor != x || this.above != above) {
            anchor = x;
            this.above = above;
            invalidate();
        }
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed,l,t,r,b);
        radius = "pill".equals(corner) ? face.getHeight()/2f : heightPx * ("small".equals(corner) ? .012f
                : "medium".equals(corner) ? .02f : "large".equals(corner) ? .03f : 0f);
        fill.setCornerRadius(radius);
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        shadow.draw(canvas, face.getLeft(), face.getTop(), face.getWidth(), face.getHeight(), radius);
        int x = Math.max(face.getLeft()+tip, Math.min(anchor, face.getRight()-tip));
        int y = above ? face.getBottom() : face.getTop();
        triangle.reset();
        triangle.moveTo(x-tip, y);
        triangle.lineTo(x, y + (above ? tip : -tip));
        triangle.lineTo(x+tip, y);
        triangle.close();
        paint.setColor(color);
        canvas.drawPath(triangle,paint);
        super.dispatchDraw(canvas);
    }
}
