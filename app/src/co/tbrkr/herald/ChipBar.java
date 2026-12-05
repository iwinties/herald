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

/**
 * One chip position's row in its own overlay window. On a rebuild, chips that stay slide from where they
 * were, new ones arrive and removed ones leave with their look's transition_in / transition_out, while the
 * window keeps its larger size so nothing is cut (PLAN-20261201-monitor-buttons T10).
 */
final class ChipBar extends LinearLayout {
    private static final String CLOCK = "~clock";
    static final long MOVE_MS = 300, ENTER_MS = 260, LEAVE_MS = 150;
    /** A chip that stays waits this long while removed chips fade, so it never slides beneath one of them. */
    static final long MAKE_ROOM_MS = 110;
    private View clock;
    /** The current children by chip id (the clock and the overflow count included). */
    private final Map<String, View> keyed = new java.util.HashMap<>();
    private int heldWidth, heldHeight;
    private boolean holding;
    private final Runnable release = () -> { holding = false; requestLayout(); };

    ChipBar(Context context) {
        super(context);
        setClipChildren(false);
        setClipToPadding(false);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, heightSpec);
        // During a transition the window keeps the larger of its old and new sizes, anchored at its edge.
        if (holding) setMeasuredDimension(Math.max(getMeasuredWidth(), heldWidth), Math.max(getMeasuredHeight(), heldHeight));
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
        // Where each child is on screen now (mid-transition included), before the rebuild moves it.
        Map<String, int[]> was = new java.util.HashMap<>();
        Map<String, View> previous = new java.util.HashMap<>(keyed);
        boolean shown = isAttachedToWindow() && isLaidOut() && isShown();
        if (shown) {
            for (Map.Entry<String, View> entry : keyed.entrySet()) {
                View child = entry.getValue();
                if (child.getParent() != this) continue;
                int[] at = new int[2];
                child.getLocationOnScreen(at);
                was.put(entry.getKey(), at);
            }
            removeCallbacks(release);
            heldWidth = Math.max(holding ? heldWidth : 0, getWidth());
            heldHeight = Math.max(holding ? heldHeight : 0, getHeight());
            holding = true;
        }
        removeAllViews();
        keyed.clear();
        List<Slot> slots = new ArrayList<>();
        for (Map<String, Object> row : group.visible)
            slots.add(slot(previous, row, settings.chipVisual((String) row.get("look")), images,
                    pulses.start((String) row.get("id")), height));
        if (group.hidden > 0) {
            Map<String, Object> count = Json.fields("id", "~more", "text", "+" + group.hidden, "icon", "none", "color", "#FFFFFF");
            slots.add(slot(previous, count, settings.chipVisual(null), images, -1, height));
        }
        for (Slot slot : slots) keyed.put(slot.id, slot);
        Map<String, Object> chipBase = settings.chipVisual(null);
        String gapStyle = (String) chipBase.get("chip_gap");
        float gapBase = "compact".equals(gapStyle) ? 4f : "roomy".equals(gapStyle) ? 12f : 7f;
        int gap = Math.max(1, Math.round(gapBase * height / 1080f));
        boolean vertical = "column".equals(settings.display().get("chip_layout"));
        setOrientation(vertical ? VERTICAL : HORIZONTAL);
        int inset = Math.round((int)settings.display().get("status_edge_inset") * height / 1080f);
        // The row owns the edge inset. Decorative bounds of neighboring chips may overlap.
        int reserve = inset;
        for (Slot slot : slots) {
            int[] room = ChipLayout.room(slot.naturalWidth, slot.naturalHeight);
            for (int edge : slot.edges) reserve = Math.max(reserve, edge + Math.max(room[0], room[1]));
        }
        setPadding(groupPosition.endsWith("left") ? inset : reserve, groupPosition.startsWith("top") ? inset : reserve,
                groupPosition.endsWith("right") ? inset : reserve, groupPosition.startsWith("bottom") ? inset : reserve);
        int available = width - getPaddingLeft() - getPaddingRight() - (vertical ? 0 : gap * Math.max(0, slots.size() - 1));
        clock = null;
        if (clockSettings != null) {
            Map<String,Object> display = clockSettings;
            ClockText timeView = new ClockText(getContext(), display, height);
            String format = (String)display.get("clock_format");
            boolean seconds = Boolean.TRUE.equals(display.get("clock_seconds"));
            java.util.Locale locale = getResources().getConfiguration().getLocales().get(0);
            String shortTime = android.text.format.DateFormat.getBestDateTimePattern(locale, seconds ? "hms" : "hm");
            String longTime = android.text.format.DateFormat.getBestDateTimePattern(locale, seconds ? "Hms" : "Hm");
            timeView.setFormat12Hour("24h".equals(format) ? longTime : shortTime);
            timeView.setFormat24Hour("12h".equals(format) ? shortTime : longTime);
            android.graphics.Typeface clockFace = Fonts.face((String) display.get("clock_font"),
                    FontNames.weightValue(display.get("clock_weight")));
            timeView.setTypeface(clockFace);
            timeView.setSingleLine();
            int clockColor = Color.parseColor((String)display.get("clock_color"));
            timeView.setTextColor(clockColor);
            String size = (String)display.get("clock_size");
            float clockPx = height * ("huge".equals(size) ? .10f : "xlarge".equals(size) ? .07f
                    : "large".equals(size) ? .04f : "medium".equals(size) ? .03f : .022f);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_PX, clockPx);
            timeView.measure(0,0);
            // Reserve the widest digit for each digit position, and space for the longer day period.
            float digit = 0;
            for (int i = 0; i < 10; i++) digit = Math.max(digit, timeView.getPaint().measureText(String.valueOf(i)));
            float extra = (seconds ? 3 : 2) * digit;
            if (!"24h".equals(format)) {
                String[] periods = new java.text.DateFormatSymbols(locale).getAmPmStrings();
                extra += Math.abs(timeView.getPaint().measureText(periods[0]) - timeView.getPaint().measureText(periods[1]));
            }
            boolean right = ((String)display.get("clock_placement")).endsWith("right");
            int clockGravity = (right ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL;
            timeView.setGravity(clockGravity);
            String dateMode = (String) display.getOrDefault("clock_date", "none");
            boolean showDate = "short".equals(dateMode) || "full".equals(dateMode);
            boolean pill = Boolean.TRUE.equals(display.get("clock_pill"));
            View clockView = timeView;
            if (showDate || pill) {
                LinearLayout box = new LinearLayout(getContext());
                box.setOrientation(VERTICAL);
                box.setGravity(right ? Gravity.END : Gravity.START);
                box.addView(timeView, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
                if (showDate) {
                    timeView.setIncludeFontPadding(false);
                    ClockText dateView = new ClockText(getContext(), display, height);
                    dateView.setIncludeFontPadding(false);
                    String pattern = android.text.format.DateFormat.getBestDateTimePattern(locale,
                            "full".equals(dateMode) ? "EEEE MMMM d" : "EEE MMM d");
                    dateView.setFormat12Hour(pattern);
                    dateView.setFormat24Hour(pattern);
                    dateView.setTypeface(clockFace);
                    dateView.setSingleLine();
                    dateView.setTextColor(clockColor);
                    dateView.setAlpha(.85f);
                    dateView.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(10f, clockPx * .52f));
                    dateView.setGravity(clockGravity);
                    LayoutParams dateLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                    dateLp.topMargin = Math.max(1, Math.round(clockPx * .06f));
                    box.addView(dateView, dateLp);
                }
                if (pill) {
                    GradientDrawable bgShape = new GradientDrawable();
                    int pillAlpha = Math.round(255 * (int) chipBase.get("opacity") / 100f);
                    bgShape.setColor((Color.parseColor((String) chipBase.get("background")) & 0xffffff) | (pillAlpha << 24));
                    String pillBorder = (String) chipBase.get("border");
                    if (!"none".equals(pillBorder)) {
                        float bf = "thin".equals(pillBorder) ? .001f : "medium".equals(pillBorder) ? .002f : .0035f;
                        bgShape.setStroke(Math.max(1, Math.round(bf * height)),
                                Color.parseColor((String) chipBase.get("border_color")));
                    }
                    String corner = (String) chipBase.get("corner");
                    float radius = "none".equals(corner) ? 0f : "small".equals(corner) ? .012f * height
                            : "medium".equals(corner) ? .02f * height : "large".equals(corner) ? .03f * height : height / 2f;
                    bgShape.setCornerRadius(radius);
                    box.setBackground(bgShape);
                    int px = Math.max(4, Math.round(clockPx * .55f));
                    int py = Math.max(2, Math.round(clockPx * .22f));
                    box.setPadding(px, py, px, py);
                }
                clockView = box;
            }
            clockView.measure(0, 0);
            int reserved = Math.min(vertical ? available : available / 2, clockView.getMeasuredWidth() + (int)Math.ceil(extra));
            if (!vertical) available -= reserved + gap;
            timeView.setMaxWidth(reserved);
            clockView.setLayoutParams(new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
            clock = clockView;
            if (!right || vertical) addView(clock);
        }
        // Short labels leave their unused share to longer neighbors.
        if (vertical) {
            for (Slot slot : slots) slot.fit(available);
        } else {
            List<Slot> shortestFirst = new ArrayList<>(slots);
            shortestFirst.sort(Comparator.comparingInt(s -> s.naturalWidth));
            int remaining = slots.size();
            for (Slot slot : shortestFirst) {
                slot.fit(available / remaining--);
                available -= slot.getMeasuredWidth();
            }
        }
        setGravity((groupPosition.endsWith("left") ? Gravity.LEFT : groupPosition.endsWith("right") ? Gravity.RIGHT
                : Gravity.CENTER_HORIZONTAL) | (vertical ? Gravity.TOP : Gravity.CENTER_VERTICAL));
        for (Slot slot : slots) {
            LayoutParams lp = new LayoutParams(slot.getMeasuredWidth(), slot.getMeasuredHeight());
            if (getChildCount() > 0) {
                if (vertical) lp.topMargin = gap;
                else lp.leftMargin = gap;
            }
            addView(slot, lp);
        }
        if (clock != null && clock.getParent() == null) {
            LayoutParams lp = (LayoutParams)clock.getLayoutParams();
            if (!slots.isEmpty()) {
                if (vertical) lp.topMargin = gap;
                else lp.leftMargin = gap;
            }
            addView(clock, lp);
        }
        if (clock != null) keyed.put(CLOCK, clock);
        transition(previous, was, groupPosition.startsWith("bottom"), shown);
    }

    /** After the rebuilt row is laid out: slide kept children from their old spots, bring new chips in, let removed ones leave. */
    private void transition(Map<String, View> previous, Map<String, int[]> was, boolean bottom, boolean shown) {
        List<Slot> leaving = new ArrayList<>();
        for (Map.Entry<String, View> entry : previous.entrySet()) {
            if (shown && !keyed.containsKey(entry.getKey()) && was.containsKey(entry.getKey())
                    && entry.getValue() instanceof Slot) leaving.add((Slot) entry.getValue());
        }
        for (Slot ghost : leaving) getOverlay().add(ghost);
        getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                getViewTreeObserver().removeOnPreDrawListener(this);
                int[] origin = new int[2];
                getLocationOnScreen(origin);
                // A reused chip may be mid-transition: settle it where its new layout puts it, then measure.
                Map<String, int[]> now = new java.util.HashMap<>();
                for (Map.Entry<String, View> entry : keyed.entrySet()) {
                    View child = entry.getValue();
                    child.animate().cancel();
                    child.setVisibility(VISIBLE);
                    child.setTranslationX(0);
                    child.setTranslationY(0);
                    child.setScaleX(1);
                    child.setScaleY(1);
                    child.setAlpha(1);
                    int[] at = new int[2];
                    child.getLocationOnScreen(at);
                    now.put(entry.getKey(), at);
                }
                for (Map.Entry<String, View> entry : keyed.entrySet()) {
                    View child = entry.getValue();
                    int[] old = was.get(entry.getKey()), at = now.get(entry.getKey());
                    if (old != null) {
                        if (old[0] == at[0] && old[1] == at[1]) continue;
                        child.setTranslationX(old[0] - at[0]);
                        child.setTranslationY(old[1] - at[1]);
                        child.animate().translationX(0).translationY(0).setDuration(MOVE_MS)
                                .setStartDelay(leaving.isEmpty() ? 0 : MAKE_ROOM_MS)
                                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
                    } else if (child instanceof Slot) {
                        float[] m = CardMotion.chip(((Slot) child).in, true, bottom);
                        boolean occupied = false;
                        for (Map.Entry<String,int[]> earlier : was.entrySet()) {
                            View sibling = previous.get(earlier.getKey());
                            if (sibling == null || entry.getKey().equals(earlier.getKey())) continue;
                            int x = earlier.getValue()[0];
                            if (x < at[0] + child.getWidth() && x + sibling.getWidth() > at[0]) occupied = true;
                        }
                        if (m == null && !occupied) continue;
                        if (m == null) m = new float[]{0,0,1,0};
                        if (occupied) child.setVisibility(INVISIBLE);
                        child.setTranslationX(m[0] * child.getWidth());
                        child.setTranslationY(m[1] * child.getHeight());
                        child.setScaleX(m[2]);
                        child.setScaleY(m[2]);
                        if (m[3] > 0) child.setAlpha(0);
                        child.animate().translationX(0).translationY(0).scaleX(1).scaleY(1).alpha(1)
                                .setStartDelay(occupied ? MOVE_MS + (leaving.isEmpty() ? 0 : MAKE_ROOM_MS) : 0)
                                .withStartAction(() -> child.setVisibility(VISIBLE)).setDuration(ENTER_MS)
                                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
                    }
                }
                for (Slot ghost : leaving) {
                    int[] old = was.get(ghost.id);
                    // An overlay child keeps its last bounds in this row; the row itself may have moved.
                    float x = old[0] - origin[0] - ghost.getLeft(), y = old[1] - origin[1] - ghost.getTop();
                    float[] m = CardMotion.chip(ghost.out, false, bottom);
                    if (m == null) {
                        getOverlay().remove(ghost);
                        continue;
                    }
                    ghost.setTranslationX(x);
                    ghost.setTranslationY(y);
                    ghost.animate().translationX(x + m[0] * ghost.getWidth()).translationY(y + m[1] * ghost.getHeight())
                            .scaleX(m[2]).scaleY(m[2]).alpha(0).setDuration(LEAVE_MS)
                            .setInterpolator(new android.view.animation.DecelerateInterpolator())
                            .withEndAction(() -> getOverlay().remove(ghost)).start();
                }
                if (holding) postDelayed(release, MAKE_ROOM_MS + Math.max(MOVE_MS, ENTER_MS) + 60);
                return true;
            }
        });
    }

    /** The chip's existing view when nothing it shows changed (no new text layout, shadow mask or upload), else a new one. */
    private Slot slot(Map<String, View> previous, Map<String, Object> row, Map<String, Object> visual, ImageStore images,
            long started, int height) {
        View old = previous.get(String.valueOf(row.get("id")));
        if (old instanceof Slot && ((Slot) old).shows(row, visual, started, height)) return (Slot) old;
        return new Slot(getContext(), row, visual, images, started, height);
    }

    View face(String id) { return keyed.get(id); }

    void highlight(String selected) {
        for (View v : keyed.values()) if (v instanceof Slot) {
            Slot slot = (Slot)v;
            slot.focus(slot.id.equals(selected));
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
        final String id, in, out;
        /** What this view shows, to reuse it on a rebuild that changes nothing about it. */
        private final Map<String, Object> row, visual;
        private final int screenHeight;
        /** Unconstrained content size; fit() narrows the content, so later rebuilds start from these. */
        final int naturalWidth, naturalHeight;
        final LinearLayout content;
        private TextView label;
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
            this.row = new java.util.HashMap<>(row);
            this.visual = new java.util.HashMap<>(style);
            this.screenHeight = h;
            Map<String,Object> overrides = Settings.object(row.getOrDefault("style", Json.fields()), "style");
            style.putAll(overrides);
            id = String.valueOf(row.get("id"));
            in = (String) style.get("transition_in");
            out = (String) style.get("transition_out");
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

            String chipSize = (String) style.get("chip_size");
            float sizeFactor = "small".equals(chipSize) ? .017f : "large".equals(chipSize) ? .028f : .022f;
            int size = Math.max(1, Math.round(sizeFactor * h));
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
            String chipPad = (String) style.get("chip_padding");
            float padScale = "compact".equals(chipPad) ? .6f : "roomy".equals(chipPad) ? 1.4f : 1f;
            int horizontalPadding = Math.max(1, Math.round((circle ? size / 3f : 3f * size / 4f) * padScale));
            int verticalPadding = Math.max(1, Math.round((size / 3f) * padScale));
            content.setPadding(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding);
            String icon = (String) row.get("icon");
            View glyph = IconViews.styled(context, icon, size, tint, style.get("icon_color"), images);
            if (glyph != null) content.addView(glyph, size, size);
            String text = (String) row.get("text");
            if (!text.isEmpty()) {
                label = new TextView(context);
                label.setSingleLine(true);
                label.setEllipsize(TextUtils.TruncateAt.END);
                label.setTextSize(TypedValue.COMPLEX_UNIT_PX, size);
                label.setTextColor(overrides.containsKey("text_color") ? Color.parseColor((String)overrides.get("text_color")) : tint);
                label.setTypeface(Fonts.face((String) style.get("font"), FontNames.weightValue(style.get("font_weight"))));
                label.setText(text);
                LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
                        LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                if (glyph != null) labelParams.setMarginStart(size / 3);
                content.addView(label, labelParams);
            }
            content.measure(0, 0);
            naturalWidth = content.getMeasuredWidth();
            naturalHeight = content.getMeasuredHeight();
            addView(content);
        }

        private boolean focused;
        private void focus(boolean value) {
            if (focused == value) return;
            focused = value;
            Map<String,Object> resolved = new java.util.HashMap<>(visual);
            Map<String,Object> overrides = Settings.object(row.getOrDefault("style", Json.fields()), "style");
            resolved.putAll(overrides);
            int normalFill = Color.parseColor((String)resolved.get("background")) & 0xffffff
                    | Math.round(2.55f * (int)resolved.get("opacity")) << 24;
            shape.setColor(value ? Color.parseColor((String)resolved.get("chip_focus_background")) : normalFill);
            String border = (String)resolved.get("border");
            int stroke = "none".equals(border) ? 0 : Math.max(1,Math.round(screenHeight * ("thin".equals(border)
                    ? .001f : "medium".equals(border) ? .002f : .0035f)));
            shape.setStroke(value ? Math.max(stroke,Math.max(1,Math.round(.0018f*screenHeight))) : stroke,
                    Color.parseColor((String)resolved.get(value ? "chip_focus_border_color" : "border_color")));
            if (label != null) label.setTextColor(Color.parseColor((String)(value ? resolved.get("chip_focus_text_color")
                    : overrides.getOrDefault("text_color",row.get("color")))));
            setSelected(value);
            setContentDescription(value ? row.get("text") + ", " + ((Map<?,?>)row.get("button")).get("label") + ", OK" : null);
        }

        boolean shows(Map<String, Object> row, Map<String, Object> style, long started, int h) {
            return this.started == started && screenHeight == h && this.row.equals(row) && visual.equals(style);
        }

        void fit(int available) {
            int width = Math.min(naturalWidth, Math.max(1, available));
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
