package co.tbrkr.herald;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Typeface;
import android.view.Gravity;
import android.util.TypedValue;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Map;

/** A content-sized overlay with ink, pointer, optional stepping meter slider, and shadow inside its own window. */
final class ChipTooltip extends FrameLayout {
    private final LinearLayout face;
    private final DropShadow shadow;
    private final int tip, color, heightPx, foreground, normalBorderColor, borderStrokePx;
    private final boolean lightBg;
    private final String corner;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final GradientDrawable fill = new GradientDrawable();
    private final Path triangle = new Path();
    private final TextView actionView;
    private final LinearLayout meterRow;
    private final MeterBar meterBar;
    private final TextView valueView;
    private final TextView altHintView;
    private String baseLabel, stepHintText;
    private Map<?, ?> meterSpec;
    private int currentAccentRgb;
    private boolean confirming, adjusting;
    private int anchor;
    private float radius;
    private boolean above;
    private int side;
    final boolean dim;
    final boolean hasMeter;

    private int ink(String hex) {
        int rgb = Color.parseColor(hex);
        return dim ? Color.argb(Color.alpha(rgb), Math.round(Color.red(rgb) * .72f), Math.round(Color.green(rgb) * .72f),
                Math.round(Color.blue(rgb) * .72f)) : rgb;
    }

    ChipTooltip(Context context, Map<String, Object> style, String label, int h, boolean dim) {
        this(context, style, label, h, dim, null, null, null, null);
    }

    ChipTooltip(Context context, Map<String, Object> style, String label, int h, boolean dim,
            String stepArrows, String stepHint) {
        this(context, style, label, h, dim, stepArrows, stepHint, null, null);
    }

    ChipTooltip(Context context, Map<String, Object> style, String label, int h, boolean dim,
            String stepArrows, String stepHint, Map<?, ?> meter, String fallbackColorHex) {
        this(context, style, label, h, dim, stepArrows, stepHint, meter, fallbackColorHex, true);
    }

    ChipTooltip(Context context, Map<String, Object> style, String label, int h, boolean dim,
            String stepArrows, String stepHint, Map<?, ?> meter, String fallbackColorHex, boolean showOk) {
        this(context, style, label, h, dim, stepArrows, stepHint, meter, fallbackColorHex, showOk, null, null);
    }

    ChipTooltip(Context context, Map<String, Object> style, String label, int h, boolean dim,
            String stepArrows, String stepHint, Map<?, ?> meter, String fallbackColorHex, boolean showOk,
            String altArrows, String altHint) {
        super(context);
        this.dim = dim;
        this.baseLabel = label;
        this.stepHintText = stepHint;
        this.meterSpec = meter;
        this.hasMeter = meter != null;
        heightPx = h;
        tip = Math.max(3, Math.round(.006f * h));
        shadow = new DropShadow((String) style.get("chip_tooltip_shadow"), h);
        corner = (String) style.get("chip_tooltip_corner");
        int bgRgb = ink((String) style.get("chip_tooltip_background")) & 0xffffff;
        lightBg = SurfaceStyle.isLight(bgRgb);
        int opacity = (int) style.get("chip_tooltip_opacity");
        color = bgRgb | Math.round(255 * opacity / 100f) << 24;
        setPadding(shadow.reach + tip, shadow.reach + tip, shadow.reach + tip, shadow.reach + shadow.offset + tip);

        face = new LinearLayout(context);
        face.setOrientation(hasMeter ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        face.setGravity(hasMeter ? Gravity.START : Gravity.CENTER_VERTICAL);
        face.setBaselineAligned(false);

        foreground = ink((String) style.get("chip_tooltip_text_color"));
        String size = (String) style.get("chip_tooltip_size");
        float textSize = h * ("small".equals(size) ? .020f : "medium".equals(size) ? .025f : .028f);
        Typeface typeface = Fonts.face((String) style.get("chip_tooltip_font"),
                FontNames.weightValue(style.get("chip_tooltip_font_weight")));

        LinearLayout topRow = hasMeter ? new LinearLayout(context) : face;
        if (hasMeter) {
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);
            topRow.setBaselineAligned(false);
        }

        actionView = new TextView(context);
        actionView.setIncludeFontPadding(false);
        actionView.setSingleLine(true);
        actionView.setText(label);
        actionView.setTextColor(foreground);
        actionView.setTypeface(typeface);
        actionView.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize);
        topRow.addView(actionView, new LinearLayout.LayoutParams(-2, -2, 1f));

        int keyX = Math.max(3, Math.round(textSize * .28f));
        int keyY = Math.max(2, Math.round(textSize * .11f));
        if (showOk) {
            KeyCap ok = new KeyCap(context, "OK", typeface, textSize * .74f,
                    Style.scaleAlpha((foreground & 0xffffff) | 0xd0000000, foreground >>> 24), keyX, keyY);
            GradientDrawable outline = new GradientDrawable();
            outline.setColor(Color.TRANSPARENT);
            outline.setStroke(Math.max(1, Math.round(h * .001f)), Style.scaleAlpha((foreground & 0xffffff) | 0x73000000, foreground >>> 24));
            outline.setCornerRadius(Math.max(2f, textSize * .22f));
            ok.setBackground(outline);
            LinearLayout.LayoutParams keyParams = new LinearLayout.LayoutParams(-2, -2);
            keyParams.setMarginStart(Math.round(textSize * .46f));
            topRow.addView(ok, keyParams);
        }

        if (stepArrows != null && !stepArrows.isEmpty()) {
            KeyCap stepCap = new KeyCap(context, stepArrows, typeface, textSize * .74f,
                    Style.scaleAlpha((foreground & 0xffffff) | 0xd0000000, foreground >>> 24), keyX, keyY);
            GradientDrawable stepOutline = new GradientDrawable();
            stepOutline.setColor(Color.TRANSPARENT);
            stepOutline.setStroke(Math.max(1, Math.round(h * .001f)), Style.scaleAlpha((foreground & 0xffffff) | 0x73000000, foreground >>> 24));
            stepOutline.setCornerRadius(Math.max(2f, textSize * .22f));
            stepCap.setBackground(stepOutline);
            LinearLayout.LayoutParams stepParams = new LinearLayout.LayoutParams(-2, -2);
            stepParams.setMarginStart(Math.round(textSize * (showOk ? .34f : .46f)));
            topRow.addView(stepCap, stepParams);
            if (!hasMeter && stepHint != null && !stepHint.isEmpty()) {
                TextView hint = new TextView(context);
                hint.setIncludeFontPadding(false);
                hint.setText(stepHint);
                hint.setTextColor(Style.scaleAlpha((foreground & 0xffffff) | 0xc8000000, foreground >>> 24));
                hint.setTypeface(typeface);
                hint.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize * .85f);
                LinearLayout.LayoutParams hintParams = new LinearLayout.LayoutParams(-2, -2);
                hintParams.setMarginStart(Math.round(textSize * .26f));
                topRow.addView(hint, hintParams);
            }
        }

        if (altArrows != null && !altArrows.isEmpty()) {
            KeyCap altCap = new KeyCap(context, altArrows, typeface, textSize * .74f,
                    Style.scaleAlpha((foreground & 0xffffff) | 0xd0000000, foreground >>> 24), keyX, keyY);
            GradientDrawable altOutline = new GradientDrawable();
            altOutline.setColor(Color.TRANSPARENT);
            altOutline.setStroke(Math.max(1, Math.round(h * .001f)), Style.scaleAlpha((foreground & 0xffffff) | 0x73000000, foreground >>> 24));
            altOutline.setCornerRadius(Math.max(2f, textSize * .22f));
            altCap.setBackground(altOutline);
            LinearLayout.LayoutParams altParams = new LinearLayout.LayoutParams(-2, -2);
            altParams.setMarginStart(Math.round(textSize * .46f));
            topRow.addView(altCap, altParams);
            altHintView = new TextView(context);
            altHintView.setIncludeFontPadding(false);
            altHintView.setSingleLine(true);
            altHintView.setTextColor(Style.scaleAlpha((foreground & 0xffffff) | 0xc8000000, foreground >>> 24));
            altHintView.setTypeface(typeface);
            altHintView.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize * .85f);
            LinearLayout.LayoutParams altHintParams = new LinearLayout.LayoutParams(-2, -2);
            altHintParams.setMarginStart(Math.round(textSize * .26f));
            topRow.addView(altHintView, altHintParams);
            setAltHint(altHint);
        } else {
            altHintView = null;
        }

        currentAccentRgb = resolveMeterAccent(meter, fallbackColorHex, foreground);
        if (hasMeter) {
            face.addView(topRow, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            meterRow = new LinearLayout(context);
            meterRow.setOrientation(LinearLayout.HORIZONTAL);
            meterRow.setGravity(Gravity.CENTER_VERTICAL);
            meterRow.setBaselineAligned(false);

            if (stepHint != null && !stepHint.isEmpty()) {
                TextView hint = new TextView(context);
                hint.setIncludeFontPadding(false);
                hint.setSingleLine(true);
                hint.setText(stepHint);
                hint.setTextColor(Style.scaleAlpha((foreground & 0xffffff) | 0xb8000000, foreground >>> 24));
                hint.setTypeface(typeface);
                hint.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize * .80f);
                LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(-2, -2);
                hintLp.setMarginEnd(Math.round(textSize * .42f));
                meterRow.addView(hint, hintLp);
            }

            int accentRgb = currentAccentRgb;
            String mStyle = meter.get("style") instanceof String ? (String) meter.get("style") : "bar";
            double val = meter.get("value") instanceof Number ? ((Number) meter.get("value")).doubleValue() : 0d;
            double min = meter.get("min") instanceof Number ? ((Number) meter.get("min")).doubleValue() : 0d;
            double max = meter.get("max") instanceof Number ? ((Number) meter.get("max")).doubleValue() : 100d;
            double step = meter.get("step") instanceof Number ? ((Number) meter.get("step")).doubleValue() : 10d;
            String unit = meter.get("unit") instanceof String ? (String) meter.get("unit") : "";
            int stepCount = (int) Math.round((max - min) / Math.max(0.01d, step));
            int trackBg = lightBg ? 0x26000000 : 0x33FFFFFF;
            int thumbRing = lightBg ? 0xFFFFFFFF : 0xFF101520;

            meterBar = new MeterBar(context, mStyle, stepCount, accentRgb, trackBg, thumbRing, h);
            meterBar.setFraction(ChipSpec.meterFraction(meter, val), false);
            int barW = Math.max(120, Math.round(h * .148f));
            int barH = Math.max(14, Math.round(textSize * .92f));
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(barW, barH);
            meterRow.addView(meterBar, barLp);

            valueView = new TextView(context);
            valueView.setIncludeFontPadding(false);
            valueView.setSingleLine(true);
            valueView.setFontFeatureSettings("tnum");
            valueView.setTypeface(Typeface.create(typeface, Typeface.BOLD));
            valueView.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize * .86f);
            valueView.setTextColor(accentRgb);
            valueView.setGravity(Gravity.END);
            String formattedVal = ChipSpec.formatMeterValue(val, unit);
            valueView.setText(formattedVal);
            float maxValPx = 0f;
            for (String sample : new String[]{
                    formattedVal,
                    ChipSpec.formatMeterValue(max, unit),
                    ChipSpec.formatMeterValue(min, unit),
                    ChipSpec.formatMeterValue(ChipSpec.stepMeterValue(meter, min, true), unit),
                    ChipSpec.formatMeterValue(ChipSpec.stepMeterValue(meter, max, false), unit)}) {
                maxValPx = Math.max(maxValPx, valueView.getPaint().measureText(sample));
            }
            int valW = (int) Math.ceil(maxValPx) + Math.round(textSize * .16f);
            LinearLayout.LayoutParams valLp = new LinearLayout.LayoutParams(valW, -2);
            valLp.setMarginStart(Math.round(textSize * .40f));
            meterRow.addView(valueView, valLp);

            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rowLp.topMargin = Math.max(4, Math.round(textSize * .42f));
            face.addView(meterRow, rowLp);
        } else {
            meterRow = null;
            meterBar = null;
            valueView = null;
        }

        String pad = (String) style.get("chip_tooltip_padding");
        int px = Math.max(2, Math.round(h * ("compact".equals(pad) ? .007f : "normal".equals(pad) ? .013f : .018f)));
        int py = Math.max(2, Math.round(px * (hasMeter ? .64f : .55f)));
        face.setPadding(px, py, px, py);
        fill.setColor(color);
        String border = (String) style.get("chip_tooltip_border");
        if (!"none".equals(border)) {
            borderStrokePx = Math.max(1, Math.round(h * ("thin".equals(border) ? .001f
                    : "medium".equals(border) ? .002f : .0035f)));
            normalBorderColor = ink((String) style.get("chip_tooltip_border_color"));
            fill.setStroke(borderStrokePx, normalBorderColor);
        } else {
            borderStrokePx = 0;
            normalBorderColor = Color.TRANSPARENT;
        }
        face.setBackground(fill);
        addView(face, new FrameLayout.LayoutParams(-2, -2));
        setContentDescription(label + ", OK" + (stepHint != null ? ", " + stepHint : "") + (altHint != null ? ", " + altHint : ""));
    }

    /** Changes the second action's hint in place, such as the HVAC mode while you browse. */
    void setAltHint(String hint) {
        if (altHintView == null) return;
        String next = hint == null ? "" : hint;
        if (next.contentEquals(altHintView.getText())) return;
        altHintView.setText(next);
        altHintView.setVisibility(next.isEmpty() ? GONE : VISIBLE);
    }

    private int resolveMeterAccent(Map<?, ?> meter, String fallbackColorHex, int defaultInk) {
        String hex = meter != null && meter.get("color") instanceof String
                ? (String) meter.get("color") : fallbackColorHex;
        int argb = Style.validColor(hex) ? ink(hex) : defaultInk;
        int rgb = argb & 0xffffff;
        if (lightBg && SurfaceStyle.luminance(rgb) >= 165) rgb = SurfaceStyle.mixRgb(rgb, 0x000000, .35f);
        else if (!lightBg && SurfaceStyle.luminance(rgb) < 70) rgb = SurfaceStyle.mixRgb(rgb, 0xFFFFFF, .35f);
        return SurfaceStyle.withAlpha(rgb, argb >>> 24); // ARGB: keeps the meter colour's alpha
    }

    void updateInPlace(String label, Map<?, ?> nextMeter, String fallbackColorHex, boolean animate) {
        baseLabel = label;
        if (nextMeter != null) meterSpec = nextMeter;
        if (!confirming && !adjusting) actionView.setText(label);
        if (meterBar != null && valueView != null && meterSpec != null) {
            double val = meterSpec.get("value") instanceof Number ? ((Number) meterSpec.get("value")).doubleValue() : 0d;
            String unit = meterSpec.get("unit") instanceof String ? (String) meterSpec.get("unit") : "";
            int accentRgb = resolveMeterAccent(meterSpec, fallbackColorHex, foreground);
            currentAccentRgb = accentRgb;
            meterBar.setAccent(accentRgb);
            meterBar.setFraction(ChipSpec.meterFraction(meterSpec, val), animate);
            valueView.setTextColor(accentRgb);
            valueView.setText(ChipSpec.formatMeterValue(val, unit));
        }
    }

    void setAdjusting(boolean active) {
        if (adjusting == active) return;
        adjusting = active;
        if (active && !confirming) {
            int accent = SurfaceStyle.adjustingAccent(currentAccentRgb, lightBg);
            String label = stepHintText != null && !stepHintText.isEmpty()
                    ? stepHintText + " · Finish" : "Finish adjusting";
            actionView.setText(label);
            actionView.setTextColor(accent);
            fill.setStroke(Math.max(borderStrokePx, Math.max(2, Math.round(heightPx * .0020f))), accent);
        } else if (!confirming) {
            actionView.setText(baseLabel);
            actionView.setTextColor(foreground);
            fill.setStroke(borderStrokePx, normalBorderColor);
        }
        invalidate();
    }

    void animateMeterValue(double value, String unit) {
        if (meterBar == null || valueView == null || meterSpec == null) return;
        meterBar.setFraction(ChipSpec.meterFraction(meterSpec, value), true);
        valueView.setText(ChipSpec.formatMeterValue(value, unit));
    }

    void setConfirming(boolean active, String prompt) {
        if (confirming == active && (!active || (prompt != null && prompt.contentEquals(actionView.getText())))) return;
        confirming = active;
        if (active) {
            int warnRgb = lightBg ? 0xB91C1C : 0xFFB74D;
            actionView.setText(prompt != null && !prompt.isEmpty() ? prompt : "Press OK again to confirm");
            actionView.setTextColor(0xff000000 | warnRgb);
            fill.setStroke(Math.max(borderStrokePx, Math.max(2, Math.round(heightPx * .0018f))), 0xff000000 | warnRgb);
            if (meterRow != null) meterRow.setAlpha(.45f);
        } else {
            actionView.setText(baseLabel);
            actionView.setTextColor(foreground);
            fill.setStroke(borderStrokePx, normalBorderColor);
            if (meterRow != null) meterRow.setAlpha(1f);
        }
        invalidate();
    }

    /** Hardware-friendly pure-Canvas slider / tick / segmented progress bar inside the stepping tooltip. */
    private static final class MeterBar extends View {
        private final String style;
        private final int steps, trackColor, thumbRingColor, heightPx;
        private int accentRgb;
        private float fraction;
        private ValueAnimator anim;
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        MeterBar(Context context, String style, int steps, int accentRgb, int trackColor, int thumbRingColor, int h) {
            super(context);
            this.style = style == null ? "bar" : style;
            this.steps = Math.max(2, steps);
            this.accentRgb = accentRgb;
            this.trackColor = trackColor;
            this.thumbRingColor = thumbRingColor;
            this.heightPx = h;
        }

        void setAccent(int rgb) {
            if (accentRgb != rgb) { accentRgb = rgb; invalidate(); }
        }

        void setFraction(float target, boolean animate) {
            float clamped = Math.max(0f, Math.min(1f, target));
            if (anim != null) { anim.cancel(); anim = null; }
            if (!animate || !ValueAnimator.areAnimatorsEnabled() || Math.abs(clamped - fraction) < 0.002f) {
                fraction = clamped;
                invalidate();
                return;
            }
            anim = ValueAnimator.ofFloat(fraction, clamped);
            anim.setDuration(90);
            anim.setInterpolator(new DecelerateInterpolator());
            anim.addUpdateListener(a -> { fraction = (float) a.getAnimatedValue(); invalidate(); });
            anim.start();
        }

        @Override protected void onDetachedFromWindow() {
            if (anim != null) { anim.cancel(); anim = null; }
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            if ("segmented".equals(style)) {
                int count = Math.max(4, Math.min(12, steps));
                float gap = Math.max(2f, w * .022f);
                float segW = (w - gap * (count - 1)) / count;
                float barH = Math.max(4f, h * .44f);
                float top = (h - barH) / 2f;
                float r = Math.min(barH / 2f, segW * .35f);
                int lit = Math.round(fraction * count);
                if (fraction > 0f && lit == 0) lit = 1;
                trackPaint.setColor(trackColor);
                fillPaint.setColor(accentRgb);
                for (int i = 0; i < count; i++) {
                    float left = i * (segW + gap);
                    rect.set(left, top, left + segW, top + barH);
                    canvas.drawRoundRect(rect, r, r, i < lit ? fillPaint : trackPaint);
                }
                return;
            }
            float thumbR = Math.max(4f, Math.min(h * .36f, heightPx * .0065f));
            float trackH = Math.max(3f, h * .28f);
            float cy = h / 2f;
            float left = thumbR, right = w - thumbR;
            float span = Math.max(1f, right - left);
            float fillEnd = left + span * fraction;

            trackPaint.setColor(trackColor);
            rect.set(left, cy - trackH / 2f, right, cy + trackH / 2f);
            canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, trackPaint);

            if (fraction > 0f) {
                fillPaint.setColor(accentRgb);
                rect.set(left, cy - trackH / 2f, Math.max(left + trackH, fillEnd), cy + trackH / 2f);
                canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, fillPaint);
            }

            if ("ticks".equals(style) && steps >= 2 && steps <= 12) {
                tickPaint.setColor((trackColor & 0x00ffffff) | 0x78000000);
                tickPaint.setStrokeWidth(Math.max(1f, heightPx * .0014f));
                float tickHalf = trackH * .95f;
                for (int i = 1; i < steps; i++) {
                    float tx = left + span * i / (float) steps;
                    canvas.drawLine(tx, cy - tickHalf, tx, cy + tickHalf, tickPaint);
                }
            }

            // Soft halo + crisp thumb dot.
            thumbPaint.setColor(Style.scaleAlpha(SurfaceStyle.withAlpha(accentRgb, 72), accentRgb >>> 24));
            canvas.drawCircle(fillEnd, cy, thumbR * 1.45f, thumbPaint);
            thumbPaint.setColor(thumbRingColor);
            canvas.drawCircle(fillEnd, cy, thumbR, thumbPaint);
            thumbPaint.setColor(accentRgb);
            canvas.drawCircle(fillEnd, cy, thumbR * .68f, thumbPaint);
        }
    }

    /**
     * The OK / directional hint, centered horizontally on its glyph bounds.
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
            width = Math.max((int) Math.ceil(ink.measureText(text)), bounds.width()) + 2 * padX;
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

    int sideGap(boolean toRight) { return (toRight ? getPaddingLeft() : getPaddingRight()) - tip; }

    void aim(int x, boolean above) {
        if (side != 0 || anchor != x || this.above != above) {
            side = 0;
            anchor = x;
            this.above = above;
            invalidate();
        }
    }

    void aimSide(int y, boolean toRight) {
        int nextSide = toRight ? 1 : -1;
        if (side != nextSide || anchor != y) {
            side = nextSide;
            anchor = y;
            invalidate();
        }
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        radius = "pill".equals(corner) ? (hasMeter ? Math.min(face.getHeight() / 2f, heightPx * .022f) : face.getHeight() / 2f)
                : heightPx * ("small".equals(corner) ? .012f
                        : "medium".equals(corner) ? .02f : "large".equals(corner) ? .03f : 0f);
        fill.setCornerRadius(radius);
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        shadow.draw(canvas, face.getLeft(), face.getTop(), face.getWidth(), face.getHeight(), radius);
        triangle.reset();
        if (side == 0) {
            int x = Math.max(face.getLeft() + tip, Math.min(anchor, face.getRight() - tip));
            int y = above ? face.getBottom() : face.getTop();
            triangle.moveTo(x - tip, y);
            triangle.lineTo(x, y + (above ? tip : -tip));
            triangle.lineTo(x + tip, y);
        } else {
            int x = side > 0 ? face.getLeft() : face.getRight();
            int y = Math.max(face.getTop() + tip, Math.min(anchor, face.getBottom() - tip));
            triangle.moveTo(x, y - tip);
            triangle.lineTo(x + (side > 0 ? -tip : tip), y);
            triangle.lineTo(x, y + tip);
        }
        triangle.close();
        paint.setColor(color);
        canvas.drawPath(triangle, paint);
        super.dispatchDraw(canvas);
    }
}
