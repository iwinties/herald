package co.tbrkr.herald;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

final class ChipBar extends LinearLayout {
    private android.widget.TextClock clock;

    ChipBar(Context context) {
        super(context);
        setClipChildren(false);
        setClipToPadding(false);
    }

    private static final class ClockText extends android.widget.TextClock {
        private final float strokeWidth;
        private final float blur;
        private final float offset;

        ClockText(Context context, Map<String,Object> display, int height) {
            super(context);
            float scale = height / 1080f;
            String stroke = (String)display.get("clock_stroke");
            String shadow = (String)display.get("clock_shadow");
            strokeWidth = scale * ("thin".equals(stroke) ? 2 : "thick".equals(stroke) ? 4 : 0);
            blur = "none".equals(shadow) ? 0 : "strong".equals(shadow) ? 5 * scale : 2;
            offset = "strong".equals(shadow) ? 2 * scale : 1;
            int pad = (int)Math.ceil(Math.max(strokeWidth / 2, blur));
            setPadding(pad, pad, pad, pad);
            setShadowLayer(blur, 0, offset, Color.BLACK);
        }

        @Override protected void onDraw(Canvas canvas) {
            android.text.Layout layout = getLayout();
            if (strokeWidth > 0 && layout != null) {
                android.text.TextPaint pen = getPaint();
                int save = canvas.save();
                canvas.translate(getCompoundPaddingLeft(), getTotalPaddingTop());
                pen.clearShadowLayer();
                pen.setColor(Color.BLACK);
                pen.setStyle(Paint.Style.STROKE);
                pen.setStrokeWidth(strokeWidth);
                pen.setStrokeJoin(Paint.Join.ROUND);
                layout.draw(canvas);
                canvas.restoreToCount(save);
                pen.setStyle(Paint.Style.FILL);
                pen.setColor(getCurrentTextColor());
                pen.setShadowLayer(blur, 0, offset, Color.BLACK);
            }
            super.onDraw(canvas);
        }
    }

    void render(ChipLayout.Group group, Settings settings, ImageStore images, ChipPulse pulses,
            int height, int width, Map<String,Object> clockSettings) {
        render(group, settings, images, pulses, height, width, clockSettings, "top_left");
    }

    void render(ChipLayout.Group group, Settings settings, ImageStore images, ChipPulse pulses,
            int height, int width, Map<String,Object> clockSettings, String groupPosition) {
        removeAllViews();
        List<Slot> slots = new ArrayList<>();
        for (Map<String, Object> row : group.visible) {
            slots.add(new Slot(getContext(), row, settings.chipVisual((String) row.get("look")),
                    images, pulses.start((String) row.get("id")), height));
        }
        if (group.hidden > 0) {
            Map<String, Object> count = Json.fields("text", "+" + group.hidden, "icon", "none", "color", "#FFFFFF");
            slots.add(new Slot(getContext(), count, settings.chipVisual(null), images, -1, height));
        }
        int gap = Math.max(1, Math.round(7f * height / 1080));
        int inset = Math.round((int)settings.display().get("status_edge_inset") * height / 1080f);
        // The row owns the edge inset. Decorative bounds of neighboring chips may overlap.
        int reserve = inset;
        for (Slot slot : slots) {
            int[] room = ChipLayout.room(slot.content.getMeasuredWidth(), slot.content.getMeasuredHeight());
            for (int edge : slot.edges) reserve = Math.max(reserve, edge + Math.max(room[0], room[1]));
        }
        setPadding(groupPosition.endsWith("left") ? inset : reserve, groupPosition.startsWith("top") ? inset : reserve,
                groupPosition.endsWith("right") ? inset : reserve, groupPosition.startsWith("bottom") ? inset : reserve);
        int available = width - getPaddingLeft() - getPaddingRight() - gap * Math.max(0, slots.size() - 1);
        clock = null;
        if (clockSettings != null) {
            Map<String,Object> display = clockSettings;
            clock = new ClockText(getContext(), display, height);
            String format = (String)display.get("clock_format");
            java.util.Locale locale = getResources().getConfiguration().getLocales().get(0);
            String shortTime = android.text.format.DateFormat.getBestDateTimePattern(locale, "hm");
            String longTime = android.text.format.DateFormat.getBestDateTimePattern(locale, "Hm");
            clock.setFormat12Hour("24h".equals(format) ? longTime : shortTime);
            clock.setFormat24Hour("12h".equals(format) ? shortTime : longTime);
            String font = (String)display.get("clock_font");
            String family = "serif".equals(font) ? "serif" : "mono".equals(font) ? "monospace"
                    : "condensed".equals(font) ? "sans-serif-condensed" : "sans-serif";
            clock.setTypeface(android.graphics.Typeface.create(family, "bold".equals(display.get("clock_weight"))
                    ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL));
            clock.setSingleLine();
            clock.setTextColor(Color.parseColor((String)display.get("clock_color")));
            String size = (String)display.get("clock_size");
            clock.setTextSize(TypedValue.COMPLEX_UNIT_PX, height *
                    ("large".equals(size) ? .04f : "medium".equals(size) ? .03f : .022f));

            clock.measure(0,0);
            // Reserve the widest digit for each digit position, and space for the longer day period.
            float digit = 0;
            for (int i = 0; i < 10; i++) digit = Math.max(digit, clock.getPaint().measureText(String.valueOf(i)));
            float extra = 2 * digit;
            if (!"24h".equals(format)) {
                String[] periods = new java.text.DateFormatSymbols(locale).getAmPmStrings();
                extra += Math.abs(clock.getPaint().measureText(periods[0]) - clock.getPaint().measureText(periods[1]));
            }
            int reserved = Math.min(available / 2, clock.getMeasuredWidth() + (int)Math.ceil(extra));
            available -= reserved + gap;
            boolean right = ((String)display.get("clock_placement")).endsWith("right");
            clock.setGravity((right ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL);
            clock.setMaxWidth(reserved);
            clock.setLayoutParams(new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
            if (!right) addView(clock);
        }
        // Short labels leave their unused share to longer neighbors.
        List<Slot> shortestFirst = new ArrayList<>(slots);
        shortestFirst.sort(Comparator.comparingInt(s -> s.content.getMeasuredWidth()));
        int remaining = slots.size();
        for (Slot slot : shortestFirst) {
            slot.fit(available / remaining--);
            available -= slot.getMeasuredWidth();
        }
        setGravity(Gravity.CENTER_VERTICAL);
        for (Slot slot : slots) {
            LayoutParams lp = new LayoutParams(slot.getMeasuredWidth(), slot.getMeasuredHeight());
            if (getChildCount() > 0) lp.leftMargin = gap;
            addView(slot, lp);
        }
        if (clock != null && clock.getParent() == null) {
            LayoutParams lp = (LayoutParams)clock.getLayoutParams();
            if (!slots.isEmpty()) lp.leftMargin = gap;
            addView(clock, lp);
        }
    }

    void avoidCards(List<android.graphics.Rect> bounds) {
        if (clock == null || !clock.isLaidOut()) return;
        int[] location = new int[2];
        clock.getLocationOnScreen(location);
        android.graphics.Rect rect = new android.graphics.Rect(location[0], location[1],
                location[0] + clock.getWidth(), location[1] + clock.getHeight());
        boolean covered = false;
        for (android.graphics.Rect card : bounds) if (android.graphics.Rect.intersects(card, rect)) covered = true;
        clock.setVisibility(covered ? INVISIBLE : VISIBLE);
    }

    private static final class Slot extends FrameLayout {
        final LinearLayout content;
        final DropShadow shadow;
        final int glow, glowColor;
        final int[] edges;
        final boolean steadyGlow;
        final float fixedRadius;
        final boolean circle;
        final long started;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final GradientDrawable shape = new GradientDrawable();

        Slot(Context context, Map<String, Object> row, Map<String, Object> style, ImageStore images,
                long started, int h) {
            super(context);
            this.started = started;
            Map<String,Object> overrides = Settings.object(row.getOrDefault("style", Json.fields()), "style");
            style.putAll(overrides);
            String color = (String) row.get("color");
            int tint = Color.parseColor(color);
            String resolvedGlow = ChipLayout.glowColor(style, color);
            steadyGlow = resolvedGlow != null;
            glowColor = (Color.parseColor(steadyGlow ? resolvedGlow : color) & 0xffffff) | 0x59000000;
            glow = Math.round(.006f * h);
            shadow = new DropShadow((String) style.get("shadow"), h);
            edges = CardFrame.insets(shadow.reach, shadow.offset, steadyGlow || started >= 0 ? glow : 0);
            String chipShape = (String)style.get("chip_shape");
            circle = "circle".equals(chipShape) && "".equals(row.get("text"));
            fixedRadius = "rectangle".equals(chipShape) ? 0
                    : "rounded".equals(chipShape) || "auto".equals(chipShape) && "none".equals(style.get("corner"))
                            ? .012f * h : -1;

            int size = Math.max(1, Math.round(.022f * h));
            content = new LinearLayout(context);
            content.setGravity(Gravity.CENTER_VERTICAL);
            int alpha = Math.round(255 * (int) style.get("opacity") / 100f);
            shape.setColor((Color.parseColor((String) style.get("background")) & 0xffffff) | alpha << 24);
            String border = (String) style.get("border");
            if (!"none".equals(border)) {
                float factor = "thin".equals(border) ? .001f : "medium".equals(border) ? .002f : .0035f;
                shape.setStroke(Math.max(1, Math.round(factor * h)), Color.parseColor((String) style.get("border_color")));
            }
            content.setBackground(shape);
            int horizontalPadding = circle ? size / 3 : 3 * size / 4;
            int verticalPadding = size / 3;
            content.setPadding(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding);
            String icon = (String) row.get("icon");
            View glyph = IconViews.styled(context, icon, size, tint, style.get("icon_color"), images);
            if (glyph != null) content.addView(glyph, size, size);
            String text = (String) row.get("text");
            if (!text.isEmpty()) {
                TextView label = new TextView(context);
                label.setSingleLine(true);
                label.setEllipsize(TextUtils.TruncateAt.END);
                label.setTextSize(TypedValue.COMPLEX_UNIT_PX, size);
                label.setTextColor(overrides.containsKey("text_color") ? Color.parseColor((String)overrides.get("text_color")) : tint);
                label.setText(text);
                LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
                        LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                if (glyph != null) labelParams.setMarginStart(size / 3);
                content.addView(label, labelParams);
            }
            content.measure(0, 0);
            addView(content);
        }

        void fit(int available) {
            int width = Math.min(content.getMeasuredWidth(), Math.max(1, available));
            content.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    circle ? MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY) : 0);
            int height = content.getMeasuredHeight();
            setClipChildren(false);
            shape.setCornerRadius(fixedRadius >= 0 ? fixedRadius : height / 2f);
            content.setLayoutParams(new FrameLayout.LayoutParams(width, height));
            measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
        }

        @Override protected void dispatchDraw(Canvas canvas) {
            long elapsed = SystemClock.uptimeMillis() - started;
            boolean pulse = started >= 0 && elapsed < 1500;
            float scale = pulse ? 1f + .08f * (1f - Math.abs(elapsed % 500 - 250) / 250f) : 1f;
            float dx = content.getWidth() * (scale - 1) / 2, dy = content.getHeight() * (scale - 1) / 2;
            float left = content.getLeft() - dx, right = content.getRight() + dx;
            float top = content.getTop() - dy, bottom = content.getBottom() + dy;
            float radius = fixedRadius >= 0 ? fixedRadius * scale : (bottom - top) / 2;
            int shadowSave = canvas.save();
            canvas.scale(scale, scale, (left+right)/2, (top+bottom)/2);
            shadow.draw(canvas, content.getLeft(), content.getTop(), content.getWidth(), content.getHeight(),
                    fixedRadius >= 0 ? fixedRadius : content.getHeight() / 2f);
            canvas.restoreToCount(shadowSave);
            if (steadyGlow || pulse) {
                paint.setColor(glowColor);
                canvas.drawRoundRect(left-glow, top-glow, right+glow, bottom+glow, radius+glow, radius+glow, paint);
            }
            int save = canvas.save();
            canvas.scale(scale, scale, (left+right)/2, (top+bottom)/2);
            super.dispatchDraw(canvas);
            canvas.restoreToCount(save);
            if (pulse) postInvalidateOnAnimation();
        }
    }
}
