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
    /** Not a style field: whether focus fills the chip with chip_focus_background or only rings it. */
    private static final String FOCUS_FILL = "@focus_fill";
    static final long MOVE_MS = 280, ENTER_MS = 260, LEAVE_MS = 160;
    /** Brief lead so a leaving chip fades before neighbors close the gap, and a shifting row opens space as a new chip glides in. */
    static final long MAKE_ROOM_MS = 35, ENTER_OVERLAP_MS = 45;
    private static final android.view.animation.Interpolator FLUID =
            new android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f);
    private static final android.view.animation.Interpolator EXIT_CURVE =
            new android.view.animation.PathInterpolator(0.4f, 0f, 1f, 1f);
    private View clock;
    private View dockHeader;
    private MotifHeroView motifHero;
    private String selectedSlotId;
    /** The current children by chip id (the clock and the overflow count included). */
    private final Map<String, View> keyed = new java.util.HashMap<>();
    private final List<Slot> activeGhosts = new ArrayList<>();
    private int heldWidth, heldHeight, naturalSpan, dockScreenHeight, lastBarWidth, lastHiddenCount;
    int outsetX, outsetY;
    private boolean holding, verticalBar, gridBar, exiting, entering, truncated, barHasQuickControl;
    private boolean lastDockShowClock, lastHasClock;
    private Map<String, Object> lastClockSig;
    private String lastLocaleTag;
    private int lastFontChanges;
    private float targetAlpha = 1f;
    private String barLayoutMode = "row";
    private boolean barEvenRows;
    private boolean lookPanelActive;
    private String lookPanelLayout = "row";
    private int lastGapPx;
    private String dockMode = "none";
    private String dockColorHex, dockTransition, lastDockTitle;
    private Integer dockOpacityPct;
    private boolean dockThemedLook;
    private Map<String, Object> dockLookStyle;
    private SurfacePattern.Ink dockInk;
    private String lastGroupPosition = "top_left";
    private final List<String> lastSlotIds = new ArrayList<>();
    private final Paint dockFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dockStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final android.graphics.RectF dockRect = new android.graphics.RectF();
    private final Runnable release = () -> { holding = false; requestLayout(); };
    private final Runnable countdownTick = new Runnable() {
        @Override public void run() {
            if (!isAttachedToWindow()) return;
            long now = System.currentTimeMillis() / 1000L;
            boolean any = false;
            boolean resized = false;
            for (View v : keyed.values()) {
                if (v instanceof Slot) {
                    Slot s = (Slot) v;
                    if (s.hasCountdown()) {
                        any = true;
                        resized |= s.tickCountdown(now);
                    }
                }
            }
            if (resized) requestLayout();
            if (any) postDelayed(this, 1000L - (System.currentTimeMillis() % 1000L));
        }
    };

    private void syncCountdownTicker() {
        removeCallbacks(countdownTick);
        if (!isAttachedToWindow()) return;
        for (View v : keyed.values()) {
            if (v instanceof Slot && ((Slot) v).hasCountdown()) {
                postDelayed(countdownTick, 1000L - (System.currentTimeMillis() % 1000L));
                return;
            }
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        syncCountdownTicker();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(countdownTick);
        if (motifHero != null) motifHero.cancelHeroAnim();
        for (View v : keyed.values()) {
            if (v instanceof Slot) ((Slot) v).cancelMotifAnimations();
        }
        clearGhosts();
        super.onDetachedFromWindow();
    }

    boolean isVertical() { return verticalBar; }
    boolean isGrid() { return gridBar; }
    boolean hasQuickControl() { return barHasQuickControl; }
    boolean hasDockHeader() { return dockHeader != null; }
    boolean isEntering() { return entering; }
    void setTargetAlpha(float alpha) { targetAlpha = alpha; }
    String layoutMode() { return barLayoutMode; }
    Map<String, Object> panelStyle() { return dockLookStyle; }

    ChipBar(Context context) {
        super(context);
        setClipChildren(false);
        setClipToPadding(false);
        setWillNotDraw(false);
        dockStrokePaint.setStyle(Paint.Style.STROKE);
    }

    private void accumulateDockBounds(android.view.ViewGroup group, float ox, float oy, float[] bounds) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != VISIBLE) continue;
            if (child instanceof Slot) {
                Slot s = (Slot) child;
                float l = ox + child.getLeft() + s.content.getLeft();
                float t = oy + child.getTop() + s.content.getTop();
                float r = l + s.content.getWidth();
                float b = t + s.content.getHeight();
                bounds[0] = Math.min(bounds[0], l);
                bounds[1] = Math.min(bounds[1], t);
                bounds[2] = Math.max(bounds[2], r);
                bounds[3] = Math.max(bounds[3], b);
            } else if (child == dockHeader || child == motifHero) {
                float l = ox + child.getLeft();
                float t = oy + child.getTop();
                float r = l + child.getWidth();
                float b = t + child.getHeight();
                bounds[0] = Math.min(bounds[0], l);
                bounds[1] = Math.min(bounds[1], t);
                bounds[2] = Math.max(bounds[2], r);
                bounds[3] = Math.max(bounds[3], b);
            } else if (child instanceof android.view.ViewGroup) {
                accumulateDockBounds((android.view.ViewGroup) child, ox + child.getLeft(), oy + child.getTop(), bounds);
            }
        }
    }

    int[] contentBoundsOnScreen() {
        int[] box = contentBounds();
        if (box == null) return null;
        int[] origin = new int[2];
        getLocationOnScreen(origin);
        return new int[]{origin[0] + box[0], origin[1] + box[1], origin[0] + box[2], origin[1] + box[3]};
    }

    private int[] contentBounds() {
        float[] bounds = new float[]{Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
        accumulateDockBounds(this, 0f, 0f, bounds);
        if (bounds[0] >= bounds[2] || bounds[1] >= bounds[3]) return null;
        float pad = "none".equals(dockMode) ? 0f : Math.max(6f, dockScreenHeight * .010f);
        return new int[]{Math.round(bounds[0] - pad), Math.round(bounds[1] - pad),
                Math.round(bounds[2] + pad), Math.round(bounds[3] + pad)};
    }

    /** The row's chips and clock inside its window {left, top, right, bottom}, laid out now if a layout is due; null when empty. */
    int[] contentBox(int windowWidth, android.graphics.Point screen) {
        if (isLayoutRequested() || getWidth() == 0) {
            measure(windowWidth == LayoutParams.WRAP_CONTENT ? MeasureSpec.makeMeasureSpec(screen.x, MeasureSpec.AT_MOST)
                            : MeasureSpec.makeMeasureSpec(windowWidth > 0 ? windowWidth : screen.x, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(screen.y, MeasureSpec.AT_MOST));
            layout(0, 0, getMeasuredWidth(), getMeasuredHeight());
        }
        int[] box = contentBounds();
        if (clock != null && clock.getParent() != null && clock.getVisibility() == VISIBLE && clock.getWidth() > 0) {
            android.graphics.Rect at = layoutBounds(clock);
            if (box != null) at.union(box[0], box[1], box[2], box[3]);
            box = new int[]{at.left, at.top, at.right, at.bottom};
        }
        // Attaching clears isLaidOut, which the focus tooltip waits for, so the window still needs its own full layout.
        if (!isAttachedToWindow()) forceLayout(this);
        return box;
    }

    private static void forceLayout(View view) {
        view.forceLayout();
        if (!(view instanceof android.view.ViewGroup)) return;
        android.view.ViewGroup group = (android.view.ViewGroup) view;
        for (int i = 0; i < group.getChildCount(); i++) forceLayout(group.getChildAt(i));
    }

    private android.graphics.Rect layoutBounds(View child) {
        android.graphics.Rect at = new android.graphics.Rect(0, 0, child.getWidth(), child.getHeight());
        offsetDescendantRectToMyCoords(child, at);
        return at;
    }

    /** A chip's place on the screen once its row has settled, so a press during a motion still goes by the layout. */
    android.graphics.Rect faceBounds(String id) {
        View face = face(id);
        if (face == null || face.getWidth() == 0 || !isShown()) return null;
        android.graphics.Rect at = layoutBounds(face);
        int[] origin = new int[2];
        getLocationOnScreen(origin);
        at.offset(origin[0] - Math.round(getTranslationX()), origin[1] - Math.round(getTranslationY()));
        return at;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if ("none".equals(dockMode) || dockScreenHeight <= 0) return;
        float[] bounds = new float[]{Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
        accumulateDockBounds(this, 0f, 0f, bounds);
        if (bounds[0] >= bounds[2] || bounds[1] >= bounds[3]) return;
        float pad = Math.max(8f, dockScreenHeight * (barHasQuickControl ? .015f : .010f));
        if (lookPanelActive && "louver".equals(LookMotif.motifOf(dockLookStyle))) {
            bounds[1] -= 19f * dockScreenHeight / 1080f;
            bounds[3] += 14f * dockScreenHeight / 1080f;
        }
        String lookCorner = dockThemedLook && dockLookStyle != null ? (String) dockLookStyle.get("corner") : null;
        String lookChipShape = dockThemedLook && dockLookStyle != null ? (String) dockLookStyle.get("chip_shape") : null;
        float radius = (dockThemedLook && ("none".equals(lookCorner) || "rectangle".equals(lookChipShape)))
                ? Math.max(2f, dockScreenHeight * .004f)
                : (dockThemedLook && "small".equals(lookCorner))
                        ? Math.max(8f, dockScreenHeight * .011f)
                        : Math.max(12f, dockScreenHeight * (barHasQuickControl ? .022f : .018f));
        dockRect.set(
                Math.max(1f, bounds[0] - pad),
                Math.max(1f, bounds[1] - pad),
                Math.min(getWidth() - 1f, bounds[2] + pad),
                Math.min(getHeight() - 1f, bounds[3] + pad));
        boolean panel = "panel".equals(dockMode);
        int baseRgb = resolvedDockRgb();
        int opPct = dockOpacityPct != null ? dockOpacityPct : (barHasQuickControl ? 95 : (panel ? 89 : 65));
        // A dock colour with alpha sets the panel's opacity itself; chip_dock_opacities stays for #RRGGBB.
        int fillAlpha = dockColorHex != null && dockColorHex.length() == 9 ? Style.alpha(dockColorHex)
                : Math.round(255 * opPct / 100f);
        if (dockLookStyle != null && LookMotif.isActive(dockLookStyle)) {
            if (motifCanvas == null) motifCanvas = new MotifCanvas();
            String accHex = dockLookStyle.get("icon_color") instanceof String && Style.validColor(dockLookStyle.get("icon_color"))
                    ? (String) dockLookStyle.get("icon_color") : "#4FC3F7";
            LookMotif.MotifPalette pal = LookMotif.MotifPalette.resolve(dockLookStyle, accHex, true);
            // The paper rule belongs below the measured row, even for a larger clock font.
            float ruleY = dockHeader == null ? 0 : dockHeader.getBottom() - dockRect.top
                    + Math.max(2f, dockScreenHeight * .004f);
            LookMotif.DrawList dl = LookMotif.buildDock(pal, dockLookStyle, dockRect.width(), dockRect.height(), ruleY);
            motifCanvas.draw(canvas, dl, dockRect.left, dockRect.top, dockRect.width(), dockRect.height(), 255);
            return;
        }
        dockFillPaint.setColor(SurfaceStyle.withAlpha(baseRgb, fillAlpha));
        dockStrokePaint.setColor(SurfaceStyle.dockStrokeColor(baseRgb, dockMode, barHasQuickControl, dockThemedLook, dockLookStyle));
        dockStrokePaint.setStrokeWidth(Math.max(1f, dockScreenHeight * .0012f));
        canvas.drawRoundRect(dockRect, radius, radius, dockFillPaint);
        if (dockInk != null && fillAlpha > 0) dockInk.draw(canvas, dockRect, radius, fillAlpha);
        if (fillAlpha > 0) canvas.drawRoundRect(dockRect, radius, radius, dockStrokePaint);
    }

    private MotifCanvas motifCanvas;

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
        // Where each child's visual pill sits on screen now (mid-transition included), before the rebuild moves it.
        cancelExit();
        boolean shown = isAttachedToWindow() && isLaidOut() && isShown();
        String nextLayoutMode = settings.chipLayout(groupPosition);
        String nextDockMode = settings.chipDock(groupPosition);
        String nextDockColor = settings.chipDockColor(groupPosition);
        Integer nextDockOpacity = settings.chipDockOpacity(groupPosition);
        String tvChipLook = (String) settings.display().get("chip_look");
        String firstExplicitLook = group.panelLook();
        boolean nextAnyQuickControl = false;
        for (Map<String, Object> row : group.visible) {
            if ("quick_control".equals(row.get("variant"))) nextAnyQuickControl = true;
        }
        boolean nextDockThemed = SurfaceStyle.usesLookTheme(firstExplicitLook, tvChipLook);
        Map<String, Object> nextDockLookStyle = LookMotif.applyStyleSync(settings.chipVisual(firstExplicitLook, group.panelOptions()));
        LookMotif.ControlsNav nextNav = LookMotif.resolveNav(nextLayoutMode, nextDockLookStyle);
        String resolvedLayout = nextNav.optedIn ? nextNav.arrangement : nextLayoutMode;
        boolean compass = "radial".equals(resolvedLayout);
        boolean nextIsGrid = "grid".equals(resolvedLayout) || compass;
        int panelColumns = compass ? 3 : nextNav.optedIn ? Math.max(1, Math.min(2, group.visible.size()))
                : ChipLayout.gridColumns(groupPosition, group);
        boolean nextVertical = "column".equals(resolvedLayout) || nextIsGrid;
        String nextDockTitle = !"none".equals(nextDockMode) ? settings.chipDockTitle(groupPosition) : null;
        boolean nextDockShowClock = !"none".equals(nextDockMode) && settings.chipDockClock(groupPosition);
        boolean nextEvenRows = settings.chipGridEven(groupPosition);
        String nextCfgTrans = settings.chipDockTransition(groupPosition);
        String nextDockTransition = nextCfgTrans != null ? nextCfgTrans : (nextAnyQuickControl && !"none".equals(nextDockMode) ? "slide" : "none");
        String nextLocaleTag = getResources().getConfiguration().getLocales().get(0).toLanguageTag();
        Map<String, Object> nextClockSig = clockSignature(clockSettings, nextDockShowClock ? settings.display() : null);
        int nextResolvedDockBg = SurfaceStyle.dockRgb(nextDockColor, nextDockMode, nextAnyQuickControl, nextDockThemed, nextDockLookStyle);

        int nextFontChanges = Fonts.changes();

        // Fast zero-teardown path: when bar structure and chip order are unchanged, update modified tiles in place
        // so WindowManager never relays out, anchor.isLaidOut() stays true, and stepping/toggling never flashes.
        if (shown && !holding && activeGhosts.isEmpty()
                && groupPosition.equals(lastGroupPosition)
                && nextLayoutMode.equals(barLayoutMode)
                && nextEvenRows == barEvenRows
                && nextDockMode.equals(dockMode)
                && java.util.Objects.equals(nextDockColor, dockColorHex)
                && java.util.Objects.equals(nextDockOpacity, dockOpacityPct)
                && java.util.Objects.equals(nextDockTransition, dockTransition)
                && nextDockThemed == dockThemedLook
                && java.util.Objects.equals(nextDockTitle, lastDockTitle)
                && nextDockShowClock == lastDockShowClock
                && (clockSettings != null) == lastHasClock
                && java.util.Objects.equals(nextClockSig, lastClockSig)
                && java.util.Objects.equals(nextLocaleTag, lastLocaleTag)
                && nextFontChanges == lastFontChanges
                && height == dockScreenHeight
                && width == lastBarWidth
                && group.hidden == lastHiddenCount
                && group.visible.size() == lastSlotIds.size()
                && java.util.Objects.equals(nextDockLookStyle, dockLookStyle)) {
            boolean allMatch = true;
            List<Map<String, Object>> visuals = new ArrayList<>(group.visible.size());
            List<Boolean> rowThemes = new ArrayList<>(group.visible.size());
            for (int i = 0; i < group.visible.size(); i++) {
                Map<String, Object> row = group.visible.get(i);
                String cid = String.valueOf(row.get("id"));
                if (!cid.equals(lastSlotIds.get(i))) { allMatch = false; break; }
                View existing = keyed.get(cid);
                if (!(existing instanceof Slot)) { allMatch = false; break; }
                String rowLook = row.get("look") instanceof String && !((String) row.get("look")).isEmpty()
                        ? (String) row.get("look") : null;
                boolean rowThemed = SurfaceStyle.usesLookTheme(rowLook, tvChipLook);
                Map<String, Object> rowVisual = LookMotif.applyStyleSync(rowVisual(settings, rowLook, row));
                if (!((Slot) existing).canUpdateInPlace(row, rowVisual, pulses.start(cid), height, !nextVertical, rowThemed, nextResolvedDockBg)) {
                    allMatch = false;
                    break;
                }
                visuals.add(rowVisual);
                rowThemes.add(rowThemed);
            }
            if (allMatch) {
                for (int i = 0; i < group.visible.size(); i++) {
                    Map<String, Object> row = group.visible.get(i);
                    Slot existing = (Slot) keyed.get(String.valueOf(row.get("id")));
                    existing.applyInPlace(row, visuals.get(i), nextResolvedDockBg);
                }
                syncCountdownTicker();
                syncMotifHeroFromKeyed(true);
                return;
            }
        }

        Map<String, int[]> was = new java.util.HashMap<>();
        Map<String, View> previous = new java.util.HashMap<>(keyed);
        String prevPanelMotif = dockLookStyle != null ? LookMotif.motifOf(dockLookStyle) : null;
        String prevHeroSlotId = motifHero != null ? motifHero.activeSlotId : null;
        int prevHeroSlotIndex = motifHero != null ? motifHero.slotIndex : -1;
        int prevHeroLevel = motifHero != null ? motifHero.level.level : -1;
        String prevHeroValue = motifHero != null ? motifHero.activeValue : null;
        Map<String, String> prevDeparturesValues = new java.util.HashMap<>();
        if (motifHero != null) motifHero.cancelHeroAnim();
        for (View v : previous.values()) {
            if (v instanceof Slot) {
                Slot ps = (Slot) v;
                if (shown && "departures".equals(LookMotif.motifOf(ps.visual))) {
                    prevDeparturesValues.put(ps.id, ps.faceValueString());
                }
                ps.cancelMotifAnimations();
            }
        }
        if (shown) {
            for (Map.Entry<String, View> entry : keyed.entrySet()) {
                View child = entry.getValue();
                if (child.getParent() == null) continue;
                int[] at = new int[2];
                faceOf(child).getLocationOnScreen(at);
                was.put(entry.getKey(), at);
            }
            removeCallbacks(release);
            heldWidth = Math.max(holding ? heldWidth : 0, getWidth());
            heldHeight = Math.max(holding ? heldHeight : 0, getHeight());
            holding = true;
        }
        clearGhosts();
        for (View v : previous.values()) {
            if (v.getParent() instanceof android.view.ViewGroup && v.getParent() != this) {
                ((android.view.ViewGroup) v.getParent()).removeView(v);
            }
        }
        removeAllViews();
        keyed.clear();
        lastSlotIds.clear();
        dockHeader = null;
        motifHero = null;
        lastGroupPosition = groupPosition;
        barLayoutMode = nextLayoutMode;
        barEvenRows = nextEvenRows;
        boolean isGrid = nextIsGrid;
        boolean vertical = nextVertical;
        verticalBar = vertical;
        gridBar = isGrid;
        dockMode = nextDockMode;
        dockColorHex = nextDockColor;
        dockOpacityPct = nextDockOpacity;
        dockScreenHeight = height;
        lastBarWidth = width;
        lastHiddenCount = group.hidden;
        lastDockTitle = nextDockTitle;
        lastDockShowClock = nextDockShowClock;
        lastHasClock = clockSettings != null;
        lastClockSig = nextClockSig;
        lastLocaleTag = nextLocaleTag;
        lastFontChanges = nextFontChanges;
        dockThemedLook = nextDockThemed;
        dockLookStyle = nextDockLookStyle;
        barHasQuickControl = nextAnyQuickControl;
        int resolvedDockBg = nextResolvedDockBg;
        dockInk = dockThemedLook ? SurfacePattern.Ink.make(dockLookStyle, height, 0xff4fc3f7, resolvedDockBg, 255) : null;
        List<Slot> slots = new ArrayList<>();
        for (int i = 0; i < group.visible.size(); i++) {
            Map<String, Object> row = group.visible.get(i);
            lastSlotIds.add(String.valueOf(row.get("id")));
            String rowLook = row.get("look") instanceof String && !((String) row.get("look")).isEmpty()
                    ? (String) row.get("look") : null;
            boolean rowThemed = SurfaceStyle.usesLookTheme(rowLook, tvChipLook);
            slots.add(slot(previous, row, rowVisual(settings, rowLook, row), images,
                    pulses.start((String) row.get("id")), height, !vertical, rowThemed, resolvedDockBg, i));
        }
        if (group.hidden > 0 && !nextNav.optedIn) {
            boolean allVisIcons = !group.visible.isEmpty();
            boolean allVisQb = !group.visible.isEmpty();
            for (Map<String, Object> row : group.visible) {
                if (!"icon".equals(row.get("variant"))) allVisIcons = false;
                if (!"quick_control".equals(row.get("variant"))) allVisQb = false;
            }
            Map<String, Object> count = Json.fields("id", "~more", "text", "+" + group.hidden, "icon", "none", "color", "#FFFFFF");
            if (allVisIcons) count.put("variant", "icon");
            else if (allVisQb) { count.put("variant", "quick_control"); count.put("tile_size", "compact"); }
            slots.add(slot(previous, count, settings.chipVisual(firstExplicitLook), images, -1, height, !vertical,
                    dockThemedLook, resolvedDockBg, slots.size()));
        }
        boolean hasQuickControl = false;
        boolean lookPanel = nextNav.optedIn && LookMotif.isActive(nextDockLookStyle) && !slots.isEmpty();
        for (Slot slot : slots) if (!slot.isQuickControl) lookPanel = false;
        lookPanelActive = lookPanel;
        lookPanelLayout = resolvedLayout;
        for (Slot slot : slots) {
            slot.setFaceLayout(lookPanel ? resolvedLayout : null, groupPosition.endsWith("left"));
            String slotMotif = LookMotif.motifOf(slot.visual);
            if ("departures".equals(slotMotif)) {
                String prevVal = prevDeparturesValues.get(slot.id);
                slot.seedDeparturesValue(prevVal, shown && prevVal != null);
            } else {
                slot.seedMotifBaseline();
            }
            keyed.put(slot.id, slot);
            if (slot.isQuickControl) hasQuickControl = true;
        }
        barHasQuickControl = hasQuickControl;
        String cfgTrans = settings.chipDockTransition(groupPosition);
        dockTransition = cfgTrans != null ? cfgTrans : (hasQuickControl && !"none".equals(dockMode) ? "slide" : "none");
        syncCountdownTicker();
        Map<String, Object> chipBase = settings.chipVisual(null);
        String gapStyle = (String) chipBase.get("chip_gap");
        float gapBase = "compact".equals(gapStyle) ? 4f : "roomy".equals(gapStyle) ? 12f : (hasQuickControl ? 8f : 7f);
        int[] panelMetrics = lookPanel
                ? LookMotif.panelMetrics(LookMotif.motifOf(nextDockLookStyle), resolvedLayout, false) : null;
        int gap = lookPanel ? Math.round(panelMetrics[2] * height / 1080f)
                : Math.max(1, Math.round(gapBase * height / 1080f));
        lastGapPx = gap;
        String dockTitle = !"none".equals(dockMode) ? settings.chipDockTitle(groupPosition) : null;
        boolean dockShowClock = !"none".equals(dockMode) && settings.chipDockClock(groupPosition);
        boolean hasMotifHero = hasQuickControl && dockLookStyle != null && LookMotif.isActive(dockLookStyle)
                && LookMotif.hasHero(LookMotif.motifOf(dockLookStyle)) && !slots.isEmpty();
        String panelArt = lookPanel ? LookMotif.motifOf(nextDockLookStyle) : "none";
        boolean hasDockHeader = (dockTitle != null || dockShowClock) && !slots.isEmpty()
                && !"louver".equals(panelArt) && !"aperture".equals(panelArt) && !"whisper".equals(panelArt);
        setOrientation((vertical || hasDockHeader || hasMotifHero) ? VERTICAL : HORIZONTAL);
        int inset = Math.round((int)settings.display().get("status_edge_inset") * height / 1080f);
        int available = Math.max(1, width - 2 * inset - (vertical ? 0 : gap * Math.max(0, slots.size() - 1)));
        clock = null;
        int clockReserved = 0;
        boolean clockRight = false;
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
            boolean system24h = android.text.format.DateFormat.is24HourFormat(getContext());
            String activeTimePattern = ChipLayout.clockPattern(format, system24h, shortTime, longTime);
            java.util.Calendar nowCal = java.util.Calendar.getInstance();
            // On API 26-28 TextClock leaves text empty until attached; seed it so measure() reserves full width.
            timeView.setText(android.text.format.DateFormat.format(activeTimePattern, nowCal));
            timeView.measure(0,0);
            // Reserve the widest digit for each digit position, and space for the longer day period.
            float digit = 0;
            for (int i = 0; i < 10; i++) digit = Math.max(digit, timeView.getPaint().measureText(String.valueOf(i)));
            float extra = (seconds ? 3 : 2) * digit;
            if (!"24h".equals(format)) {
                String[] periods = new java.text.DateFormatSymbols(locale).getAmPmStrings();
                extra += Math.abs(timeView.getPaint().measureText(periods[0]) - timeView.getPaint().measureText(periods[1]));
            }
            clockRight = ((String)display.get("clock_placement")).endsWith("right");
            int clockGravity = (clockRight ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL;
            timeView.setGravity(clockGravity);
            String dateMode = (String) display.getOrDefault("clock_date", "none");
            boolean showDate = "short".equals(dateMode) || "full".equals(dateMode);
            boolean pill = Boolean.TRUE.equals(display.get("clock_pill"));
            View clockView = timeView;
            if (showDate || pill) {
                LinearLayout box = new LinearLayout(getContext());
                box.setOrientation(VERTICAL);
                box.setGravity(clockRight ? Gravity.END : Gravity.START);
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
                    dateView.setText(android.text.format.DateFormat.format(pattern, nowCal));
                    LayoutParams dateLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                    dateLp.topMargin = Math.max(1, Math.round(clockPx * .06f));
                    box.addView(dateView, dateLp);
                }
                if (pill) {
                    SurfacePattern bgShape = new SurfacePattern();
                    int pillBase = Color.parseColor((String) chipBase.get("background")) & 0xffffff;
                    int pillOp = (int) chipBase.get("opacity");
                    int[] pillFills = SurfaceStyle.fillColors(pillBase, pillOp, SurfaceStyle.over(pillBase, clockColor, clockColor >>> 24),
                            (String) chipBase.get("surface"), (String) chipBase.get("blur"), false);
                    CardView.applyFill(bgShape, SurfaceStyle.withStops(pillFills, chipBase.get("gradient_stops")), (String) chipBase.get("surface"), clockPx * 4f, clockPx * 2f);
                    bgShape.configure(chipBase, height, clockColor, pillBase, Math.round(255 * pillOp / 100f));
                    String pillBorder = (String) chipBase.get("border");
                    if (!"none".equals(pillBorder)) {
                        float bf = "thin".equals(pillBorder) ? .001f : "medium".equals(pillBorder) ? .002f : .0035f;
                        bgShape.setStroke(Math.max(1, Math.round(bf * height)),
                                Color.parseColor((String) chipBase.get("border_color")));
                    } else if (!"none".equals(chipBase.get("blur"))) {
                        int rim = SurfaceStyle.frostRim(pillBase, pillOp, (String) chipBase.get("blur"));
                        if (rim != 0) bgShape.setStroke(1, rim);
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
            clockReserved = Math.min(vertical ? available : available / 2, clockView.getMeasuredWidth() + (int)Math.ceil(extra));
            if (!vertical) available = Math.max(1, available - clockReserved - gap);
            timeView.setMaxWidth(clockReserved);
            clockView.setLayoutParams(new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
            clock = clockView;
        }
        // Track unconstrained horizontal span so width updates that do not truncate any chip never restart motion.
        int naturalSum = 2 * inset + (clock != null ? clockReserved + (slots.isEmpty() ? 0 : gap) : 0);
        for (int i = 0; i < slots.size(); i++) {
            naturalSum += slots.get(i).naturalWidth + (i > 0 ? gap : 0);
        }
        naturalSpan = naturalSum;
        // Short labels leave their unused share to longer neighbors.
        truncated = false;
        boolean staggered = false;
        if (lookPanel) {
            String panelMotif = LookMotif.motifOf(nextDockLookStyle);
            int count = compass ? 3 : isGrid ? panelColumns : vertical ? 1 : slots.size();
            int designWidth = panelMetrics[0];
            int cell = Math.min(Math.round(designWidth * height / 1080f),
                    Math.max(1, (available - gap * (count - 1)) / count));
            for (Slot slot : slots) {
                boolean sel = selectedSlotId != null && selectedSlotId.equals(slot.id);
                int line = sel ? LookMotif.panelMetrics(panelMotif, resolvedLayout, true)[1] : panelMetrics[1];
                slot.fitExact(cell, Math.round(line * height / 1080f));
            }
        } else if (isGrid) {
            int cols = panelColumns;
            boolean allIcons = !slots.isEmpty();
            boolean hasSquare = false;
            boolean allQuickControl = !slots.isEmpty();
            for (Slot slot : slots) {
                if (!slot.isIcon) allIcons = false;
                if (slot.isSquare) hasSquare = true;
                if (!slot.isQuickControl) allQuickControl = false;
            }
            int cellAvail = Math.max(1, (available - gap * Math.max(0, cols - 1)) / Math.max(1, cols));
            int cellCap = allIcons ? cellAvail
                    : allQuickControl ? Math.min(cellAvail, Math.round(height * .222f))
                    : Math.min(cellAvail, Math.round(height * (hasSquare ? .20f : .24f)));
            int minCellW = allIcons ? 0
                    : allQuickControl ? Math.min(cellCap, Math.round(height * .192f))
                    : Math.min(cellCap, Math.round(height * (hasSquare ? .150f : .185f)));
            int uniformW = minCellW;
            for (Slot slot : slots) {
                if (allIcons || !slot.isIcon) uniformW = Math.max(uniformW, Math.min(cellCap, slot.naturalWidth));
            }
            for (Slot slot : slots) {
                if (!allIcons && slot.isIcon) slot.fit(cellCap);
                else slot.fitExact(Math.max(1, uniformW), slot.quickControlMinHeight());
                if (slot.fittedWidth < slot.naturalWidth) truncated = true;
            }
            staggered = allQuickControl && cols == 2 && slots.size() > 1 && !nextNav.optedIn && !nextEvenRows;
            // The tiles of a row are as high as its highest one, unless each column runs on by itself.
            for (int first = 0; first < slots.size() && !allIcons && !staggered; first += cols) {
                List<Slot> inRow = slots.subList(first, Math.min(slots.size(), first + cols));
                int rowH = 0;
                for (Slot slot : inRow) if (!slot.isIcon) rowH = Math.max(rowH, slot.pillHeight());
                for (Slot slot : inRow) if (!slot.isIcon && slot.pillHeight() < rowH) slot.fitExact(Math.max(1, uniformW), rowH);
            }
        } else if (vertical) {
            int tileCap = Math.min(available, Math.round(height * (hasQuickControl ? .26f : .34f)));
            int minTileW = Math.min(tileCap, Math.round(height * (hasQuickControl ? .21f : .23f)));
            int uniformTileW = minTileW;
            for (Slot slot : slots) {
                if (slot.isTile || slot.isSquare || slot.isQuickControl) uniformTileW = Math.max(uniformTileW, Math.min(tileCap, slot.naturalWidth));
            }
            for (Slot slot : slots) {
                if (slot.isTile || slot.isSquare || slot.isQuickControl) slot.fitExact(uniformTileW, slot.quickControlMinHeight());
                else slot.fit(available);
                if (slot.fittedWidth < slot.naturalWidth) truncated = true;
            }
        } else {
            boolean allQuickControl = !slots.isEmpty();
            boolean allSquare = !slots.isEmpty();
            for (Slot slot : slots) {
                if (!slot.isQuickControl) allQuickControl = false;
                if (!slot.isSquare) allSquare = false;
            }
            if (allQuickControl) {
                int cellW = Math.min(Math.round(height * .136f), Math.max(1, available / Math.max(1, slots.size())));
                int minH = Math.round(height * .138f);
                for (Slot slot : slots) {
                    slot.fitExact(Math.max(1, cellW), minH);
                    if (slot.fittedWidth < slot.naturalWidth) truncated = true;
                }
                int maxH = minH;
                for (Slot slot : slots) maxH = Math.max(maxH, slot.pillHeight());
                for (Slot slot : slots) if (slot.pillHeight() < maxH) slot.fitExact(Math.max(1, cellW), maxH);
            } else if (allSquare) {
                int cellCap = Math.min(Math.round(height * .172f), Math.max(1, available / Math.max(1, slots.size())));
                int minCellW = Math.min(cellCap, Math.round(height * .145f));
                int uniformW = minCellW;
                for (Slot slot : slots) uniformW = Math.max(uniformW, Math.min(cellCap, slot.naturalWidth));
                int minH = Math.round(height * .128f);
                for (Slot slot : slots) {
                    slot.fitExact(Math.max(1, uniformW), minH);
                    if (slot.fittedWidth < slot.naturalWidth) truncated = true;
                }
                int maxH = minH;
                for (Slot slot : slots) maxH = Math.max(maxH, slot.pillHeight());
                for (Slot slot : slots) if (slot.pillHeight() < maxH) slot.fitExact(Math.max(1, uniformW), maxH);
            } else {
                List<Slot> shortestFirst = new ArrayList<>(slots);
                shortestFirst.sort(Comparator.comparingInt(s -> s.naturalWidth));
                int remaining = slots.size();
                for (Slot slot : shortestFirst) {
                    slot.fit(available / remaining--);
                    if (slot.fittedWidth < slot.naturalWidth) truncated = true;
                    available -= slot.pillWidth();
                }
            }
        }
        List<View> ordered = new ArrayList<>();
        if (clock != null && (!clockRight || vertical)) ordered.add(clock);
        ordered.addAll(slots);
        if (clock != null && clockRight && !vertical) ordered.add(clock);
        int firstPadL = ordered.isEmpty() ? 0 : padLeftOf(ordered.get(0));
        int lastPadR = ordered.isEmpty() ? 0 : padRightOf(ordered.get(ordered.size() - 1));
        int maxPadL = 0, maxPadR = 0, maxPadT = 0, maxPadB = 0, maxItemH = 0;
        for (View v : ordered) {
            maxPadL = Math.max(maxPadL, padLeftOf(v));
            maxPadR = Math.max(maxPadR, padRightOf(v));
            maxPadT = Math.max(maxPadT, padTopOf(v));
            maxPadB = Math.max(maxPadB, padBottomOf(v));
            maxItemH = Math.max(maxItemH, v instanceof Slot ? ((Slot) v).pillHeight() : v.getMeasuredHeight());
        }
        int firstPadT = ordered.isEmpty() ? 0 : padTopOf(ordered.get(0));
        int lastPadB = ordered.isEmpty() ? 0 : padBottomOf(ordered.get(ordered.size() - 1));
        int slideRoom = Math.round(maxItemH * .5f);
        // Reserve a constant shadow + pulse overhang so pills stay pinned at `inset` and the window
        // never needs to shift when a pulsing chip arrives or leaves.
        int stableL = 0, stableR = 0, stableT = 0, stableB = 0;
        if (!slots.isEmpty()) {
            DropShadow baseShadow = new DropShadow((String) chipBase.get("shadow"), height);
            int[] baseEdges = CardFrame.insets(baseShadow.reach, baseShadow.offset, Math.round(.006f * height));
            int pulseX = Math.round(height * .014f), pulseY = Math.round(height * .004f);
            stableL = baseEdges[0] + pulseX;
            stableR = baseEdges[2] + pulseX;
            stableT = baseEdges[1] + pulseY;
            stableB = baseEdges[3] + pulseY;
        }
        boolean leftEdge = groupPosition.endsWith("left"), rightEdge = groupPosition.endsWith("right");
        boolean topEdge = groupPosition.startsWith("top");
        int[] compassMargins = (compass && lookPanel)
                ? ChipLayout.compassMargins(height, maxPadL, maxPadT, maxPadR, maxPadB) : null;
        int edgePadL = compassMargins != null ? compassMargins[0] : (vertical ? maxPadL : firstPadL);
        int edgePadR = compassMargins != null ? compassMargins[2] : (vertical ? maxPadR : lastPadR);
        int edgePadT = (hasDockHeader || (hasMotifHero && !compass))
                ? 0 : (compassMargins != null ? compassMargins[1] : (vertical ? firstPadT : maxPadT));
        int edgePadB = compassMargins != null ? compassMargins[3]
                : (vertical ? (isGrid ? maxPadB : lastPadB) : maxPadB);
        int dockPad = "none".equals(dockMode) ? 0
                : Math.max(9, (int) Math.ceil(height * (hasQuickControl ? .015f : .010f)) + 1);
        boolean louverDock = lookPanel && "louver".equals(LookMotif.motifOf(dockLookStyle));
        int dockPadT = dockPad + (louverDock ? Math.round(19f * height / 1080f) : 0);
        int dockPadB = dockPad + (louverDock ? Math.round(14f * height / 1080f) : 0);
        int[] barInsets = ChipLayout.barInsets(inset, leftEdge, rightEdge, topEdge,
                stableL, stableT, stableR, stableB,
                edgePadL, edgePadT, edgePadR, edgePadB,
                dockPad, dockPadT, dockPad, dockPadB, slideRoom);
        outsetX = barInsets[0];
        outsetY = barInsets[1];
        setPadding(barInsets[2], barInsets[3], barInsets[4], barInsets[5]);
        int hGravity = leftEdge ? Gravity.LEFT : rightEdge ? Gravity.RIGHT : Gravity.CENTER_HORIZONTAL;
        setGravity(hGravity | (vertical || topEdge ? Gravity.TOP : Gravity.BOTTOM));
        View prev = null;
        int contentSpanW = 0;
        if (compass && !slots.isEmpty()) {
            int cellW = 1;
            for (Slot slot : slots) {
                cellW = Math.max(cellW, lookPanel ? slot.pillWidth() : slot.getMeasuredWidth());
            }
            contentSpanW = cellW * 3 + gap * 2;
        } else if (isGrid) {
            int cols = panelColumns;
            int rowW = 0;
            for (int i = 0; i < Math.min(cols, slots.size()); i++) {
                rowW += slots.get(i).pillWidth() + (i > 0 ? gap : 0);
            }
            contentSpanW = rowW;
        } else if (vertical) {
            for (Slot s : slots) contentSpanW = Math.max(contentSpanW, s.pillWidth());
        } else {
            for (int i = 0; i < ordered.size(); i++) {
                View item = ordered.get(i);
                int iw = item instanceof Slot ? ((Slot) item).pillWidth() : item.getMeasuredWidth();
                contentSpanW += iw + (i > 0 ? gap : 0);
            }
        }
        if (hasDockHeader) {
            dockHeader = buildDockHeader(dockTitle, dockShowClock, settings.display(), height, Math.max(contentSpanW, Math.round(height * .18f)));
            LayoutParams hlp = new LayoutParams(Math.max(contentSpanW, dockHeader.getMeasuredWidth()), LayoutParams.WRAP_CONTENT);
            hlp.leftMargin = edgePadL;
            hlp.rightMargin = edgePadR;
            hlp.bottomMargin = headerGap(height);
            // The first row starts with the room its shadow and pulse need, which is not part of the gap.
            if (!compass && !hasMotifHero) hlp.bottomMargin -= vertical ? firstPadT : maxPadT;
            addView(dockHeader, hlp);
            prev = dockHeader;
        }
        if (hasMotifHero && !compass) {
            String heroMotif = LookMotif.motifOf(dockLookStyle);
            boolean showCap = LookMotif.heroShowsCaption(heroMotif);
            int heroW = Math.max(contentSpanW, Math.round(height * .24f));
            int artH = showCap
                    ? Math.max(54, Math.min(heroW / 2, Math.round(height * 150f / 1080)))
                    : Math.max(42, Math.round(height * 56f / 1080f));
            int capBand = Math.max(26, Math.round(height / 30f));
            int barBand = "extra_life".equals(heroMotif) ? Math.max(18, Math.round(height * 22f / 1080f)) : 0;
            int heroH = showCap && !"form_club".equals(heroMotif) ? artH + capBand + barBand : artH;
            motifHero = new MotifHeroView(getContext(), dockLookStyle, heroW, artH, artH, showCap, barBand);
            if (shown && heroMotif.equals(prevPanelMotif) && prevHeroSlotId != null) {
                motifHero.seedState(prevHeroSlotId, prevHeroSlotIndex, prevHeroLevel, prevHeroValue);
            }
            syncMotifHero(slots, false);
            LayoutParams ml = new LayoutParams(heroW, heroH);
            ml.leftMargin = edgePadL;
            ml.rightMargin = edgePadR;
            ml.bottomMargin = Math.max(4, Math.round(height * .007f));
            addView(motifHero, ml);
            prev = motifHero;
        }
        if (isGrid) {
            int cols = panelColumns;
            if (clock != null) {
                LayoutParams clp = (LayoutParams) clock.getLayoutParams();
                addView(clock, clp);
                prev = clock;
            }
            if (compass && !slots.isEmpty()) {
                // Geometry follows the same N/E/S/W order as LookMotif.stepNav.
                FrameLayout pad = new FrameLayout(getContext());
                pad.setClipChildren(false);
                int cellW = 1, cellH = 1;
                for (Slot slot : slots) {
                    cellW = Math.max(cellW, lookPanel ? slot.pillWidth() : slot.getMeasuredWidth());
                    cellH = Math.max(cellH, lookPanel ? slot.pillHeight() : slot.getMeasuredHeight());
                }
                for (int i = 0; i < slots.size(); i++) {
                    int point = ChipLayout.compassSlot(slots.size(), i);
                    Slot slot = slots.get(i);
                    FrameLayout.LayoutParams cell = new FrameLayout.LayoutParams(slot.getMeasuredWidth(), slot.getMeasuredHeight());
                    cell.gravity = Gravity.LEFT | Gravity.TOP;
                    cell.leftMargin = (point == 1 ? 2 : point == 3 ? 0 : 1) * (cellW + gap) + (cellW - (lookPanel ? slot.pillWidth() : cell.width)) / 2;
                    cell.topMargin = (point == 0 ? 0 : point == 2 ? 2 : 1) * (cellH + gap) + (cellH - (lookPanel ? slot.pillHeight() : cell.height)) / 2;
                    // Measured slots include transparent room for focus and shadow.
                    // Position the visible face, keeping overhang out of the pitch.
                    if (lookPanel) {
                        cell.leftMargin -= slot.padL;
                        cell.topMargin -= slot.padT;
                    }
                    pad.addView(slot, cell);
                }
                int padW = cellW * 3 + gap * 2;
                int padH = cellH * 3 + gap * 2;
                if (hasMotifHero) {
                    int centerY = cellH;
                    motifHero = new MotifHeroView(getContext(), dockLookStyle, cellW + 2 * gap, cellH + 2 * gap, padH - centerY, true);
                    if (shown && LookMotif.motifOf(dockLookStyle).equals(prevPanelMotif) && prevHeroSlotId != null) {
                        motifHero.seedState(prevHeroSlotId, prevHeroSlotIndex, prevHeroLevel, prevHeroValue);
                    }
                    syncMotifHero(slots, false);
                    padH += Math.max(26, Math.round(height / 30f));
                    FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(padW, padH - centerY);
                    lp.topMargin = centerY;
                    pad.addView(motifHero, lp);
                }
                LayoutParams compassBox = new LayoutParams(padW, padH);
                if (compassMargins != null) {
                    compassBox.leftMargin = compassMargins[0];
                    compassBox.topMargin = compassMargins[1];
                    compassBox.rightMargin = compassMargins[2];
                    compassBox.bottomMargin = compassMargins[3];
                }
                addView(pad, compassBox);
                prev = pad;
            } else if (staggered) {
                LinearLayout colsRow = new LinearLayout(getContext());
                colsRow.setOrientation(HORIZONTAL);
                colsRow.setClipChildren(false);
                colsRow.setClipToPadding(false);
                LinearLayout[] columns = new LinearLayout[2];
                for (int c = 0; c < 2; c++) {
                    columns[c] = new LinearLayout(getContext());
                    columns[c].setOrientation(VERTICAL);
                    columns[c].setClipChildren(false);
                    columns[c].setClipToPadding(false);
                }
                int col0MaxPadL = 0, col0MaxPadR = 0, col1MaxPadL = 0, col1MaxPadR = 0;
                for (int i = 0; i < slots.size(); i++) {
                    Slot s = slots.get(i);
                    if (i % 2 == 0) {
                        col0MaxPadL = Math.max(col0MaxPadL, s.padL);
                        col0MaxPadR = Math.max(col0MaxPadR, s.padR);
                    } else {
                        col1MaxPadL = Math.max(col1MaxPadL, s.padL);
                        col1MaxPadR = Math.max(col1MaxPadR, s.padR);
                    }
                }
                Slot[] prevInCol = new Slot[2];
                for (int i = 0; i < slots.size(); i++) {
                    int c = i % 2;
                    Slot s = slots.get(i);
                    LayoutParams clp = new LayoutParams(s.getMeasuredWidth(), s.getMeasuredHeight());
                    if (c == 0) clp.leftMargin = col0MaxPadL - s.padL;
                    else clp.leftMargin = col1MaxPadL - s.padL;
                    if (prevInCol[c] != null) clp.topMargin = gap - prevInCol[c].padB - s.padT;
                    columns[c].addView(s, clp);
                    prevInCol[c] = s;
                }
                LayoutParams c0lp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                if (leftEdge) c0lp.leftMargin = maxPadL - col0MaxPadL;
                colsRow.addView(columns[0], c0lp);
                LayoutParams c1lp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                c1lp.leftMargin = gap - col0MaxPadR - col1MaxPadL;
                if (rightEdge) c1lp.rightMargin = maxPadR - col1MaxPadR;
                colsRow.addView(columns[1], c1lp);
                LayoutParams rlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                if (prev != null && prev != dockHeader) rlp.topMargin = gap;
                addView(colsRow, rlp);
                prev = colsRow;
            } else {
                int prevRowPadB = 0;
                for (int r = 0; r < slots.size(); r += cols) {
                    int end = Math.min(slots.size(), r + cols);
                    LinearLayout rowBox = new LinearLayout(getContext());
                    rowBox.setOrientation(HORIZONTAL);
                    rowBox.setClipChildren(false);
                    rowBox.setClipToPadding(false);
                    int rowPadT = 0, rowPadB = 0, rowMaxH = 0;
                    for (int i = r; i < end; i++) {
                        Slot s = slots.get(i);
                        rowPadT = Math.max(rowPadT, s.padT);
                        rowPadB = Math.max(rowPadB, s.padB);
                        rowMaxH = Math.max(rowMaxH, s.pillHeight());
                    }
                    Slot prevCell = null;
                    for (int i = r; i < end; i++) {
                        Slot s = slots.get(i);
                        LayoutParams clp = new LayoutParams(s.getMeasuredWidth(), s.getMeasuredHeight());
                        if (prevCell != null) clp.leftMargin = gap - prevCell.padR - s.padL;
                        else if (leftEdge) clp.leftMargin = maxPadL - s.padL;
                        if (i == end - 1 && rightEdge) clp.rightMargin = maxPadR - s.padR;
                        // A last row with fewer tiles starts at the left, like the rows above it.
                        if (i == end - 1 && r > 0 && !leftEdge) clp.rightMargin += (r + cols - end) * (slots.get(0).pillWidth() + gap);
                        clp.topMargin = (rowPadT - s.padT) + Math.max(0, (rowMaxH - s.pillHeight()) / 2);
                        rowBox.addView(s, clp);
                        prevCell = s;
                    }
                    LayoutParams rlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                    if (prev != null && prev != dockHeader) {
                        rlp.topMargin = (prev == clock) ? gap : (gap - prevRowPadB - rowPadT);
                    }
                    addView(rowBox, rlp);
                    prev = rowBox;
                    prevRowPadB = rowPadB;
                }
            }
        } else if (!vertical && (hasDockHeader || hasMotifHero)) {
            LinearLayout hRow = new LinearLayout(getContext());
            hRow.setOrientation(HORIZONTAL);
            hRow.setClipChildren(false);
            hRow.setClipToPadding(false);
            View hPrev = null;
            for (View item : ordered) {
                LayoutParams lp = item instanceof Slot
                        ? new LayoutParams(item.getMeasuredWidth(), item.getMeasuredHeight())
                        : (LayoutParams) item.getLayoutParams();
                int itemH = item instanceof Slot ? ((Slot) item).pillHeight() : item.getMeasuredHeight();
                int centerOffset = Math.max(0, (maxItemH - itemH) / 2);
                if (topEdge) lp.topMargin = (maxPadT - padTopOf(item)) + centerOffset;
                else lp.bottomMargin = (maxPadB - padBottomOf(item)) + centerOffset;
                if (hPrev != null) lp.leftMargin = gap - padRightOf(hPrev) - padLeftOf(item);
                hRow.addView(item, lp);
                hPrev = item;
            }
            addView(hRow, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        } else {
            for (View item : ordered) {
                LayoutParams lp = item instanceof Slot
                        ? new LayoutParams(item.getMeasuredWidth(), item.getMeasuredHeight())
                        : (LayoutParams) item.getLayoutParams();
                if (vertical) {
                    if (leftEdge) lp.leftMargin = maxPadL - padLeftOf(item);
                    else if (rightEdge) lp.rightMargin = maxPadR - padRightOf(item);
                    if (prev != null && prev != dockHeader) lp.topMargin = gap - padBottomOf(prev) - padTopOf(item);
                } else {
                    int itemH = item instanceof Slot ? ((Slot) item).pillHeight() : item.getMeasuredHeight();
                    int centerOffset = Math.max(0, (maxItemH - itemH) / 2);
                    if (topEdge) lp.topMargin = (maxPadT - padTopOf(item)) + centerOffset;
                    else lp.bottomMargin = (maxPadB - padBottomOf(item)) + centerOffset;
                    if (prev != null) lp.leftMargin = gap - padRightOf(prev) - padLeftOf(item);
                }
                addView(item, lp);
                prev = item;
            }
        }
        if (clock != null) keyed.put(CLOCK, clock);
        transition(previous, was, groupPosition.startsWith("bottom"), vertical, shown);
    }

    private static Map<String, Object> clockSignature(Map<String, Object> clockSettings, Map<String, Object> dockClockDisplay) {
        Map<String, Object> src = clockSettings != null ? clockSettings : dockClockDisplay;
        if (src == null) return null;
        Map<String, Object> sig = new java.util.LinkedHashMap<>();
        for (String k : new String[]{"clock_format", "clock_font", "clock_weight", "clock_size", "clock_stroke",
                "clock_shadow", "clock_pill", "clock_date", "clock_seconds", "clock_color", "status_edge_inset"}) {
            sig.put(k, src.get(k));
        }
        return sig;
    }

    private int resolvedDockRgb() {
        return SurfaceStyle.dockRgb(dockColorHex, dockMode, barHasQuickControl, dockThemedLook, dockLookStyle);
    }

    private final class StickerHeader extends LinearLayout {
        private final MotifCanvas painter = new MotifCanvas();
        private final LookMotif.MotifPalette palette;
        StickerHeader(LookMotif.MotifPalette p) {
            super(ChipBar.this.getContext());
            palette = p;
            setWillNotDraw(false);
            setRotation(-2f);
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            View space = getChildAt(1);
            float x = (space.getLeft() + space.getRight()) / 2f;
            painter.draw(canvas, LookMotif.cutoutHeader(palette, getWidth(), getHeight(), x),
                    0, 0, getWidth(), getHeight(), 255);
        }
    }

    /** The room between the panel's title and the first tile. A sculpted Look draws a rule there. */
    private int headerGap(int height) {
        return Math.max(4, Math.round(height * (LookMotif.isActive(dockLookStyle) ? .015f : .010f)));
    }

    private LinearLayout buildDockHeader(String title, boolean showClock, Map<String, Object> display, int height, int minWidth) {
        String motif = dockThemedLook && LookMotif.isActive(dockLookStyle) ? LookMotif.motifOf(dockLookStyle) : "";
        boolean sticker = "cutout".equals(motif);
        LinearLayout row = sticker
                ? new StickerHeader(LookMotif.MotifPalette.resolve(dockLookStyle, "#4FC3F7", true))
                : new LinearLayout(getContext());
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int hPad = Math.max(4, Math.round(height * .005f)) + (sticker ? 8 : 0);
        int vPad = Math.max(2, Math.round(height * .003f)) + (sticker ? 6 : 0);
        int topExtra = "terrazzo".equals(motif) ? Math.max(4, Math.round(height * .005f)) : 0;
        row.setPadding(hPad + LookMotif.headerInset(motif, minWidth, false), vPad + topExtra,
                hPad + LookMotif.headerInset(motif, minWidth, true), vPad);
        float textPx = Math.max(13f, height * .021f);
        int dockBg = resolvedDockRgb();
        int ink = SurfaceStyle.dockHeaderInk(dockBg, dockThemedLook, dockLookStyle);
        // Floating controls have no shared plate behind the title or clock.
        if ("whisper".equals(motif)) {
            row.setBackgroundColor(LookMotif.opaque(LookMotif.MotifPalette.resolve(dockLookStyle, "#4FC3F7", true).bg));
        }
        android.graphics.Typeface headerTf = (dockThemedLook && dockLookStyle != null && dockLookStyle.get("font") instanceof String)
                ? Fonts.face((String) dockLookStyle.get("font"), FontNames.weightValue("semibold"))
                : android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL);
        if (title != null && !title.isEmpty()) {
            TextView tv = new TextView(getContext());
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setIncludeFontPadding(false);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx);
            tv.setTextColor(ink);
            tv.setTypeface(headerTf);
            tv.setText(title);
            row.addView(tv, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        } else {
            row.addView(new View(getContext()), new LayoutParams(0, 1, 1f));
        }
        if (sticker) row.addView(new View(getContext()), new LayoutParams(48, 1));
        if (showClock) {
            android.widget.TextClock tc = new android.widget.TextClock(getContext());
            String format = display != null && display.get("clock_format") instanceof String
                    ? (String) display.get("clock_format") : "system";
            java.util.Locale locale = getResources().getConfiguration().getLocales().get(0);
            String shortTime = android.text.format.DateFormat.getBestDateTimePattern(locale, "hm");
            String longTime = android.text.format.DateFormat.getBestDateTimePattern(locale, "Hm");
            tc.setFormat12Hour("24h".equals(format) ? longTime : shortTime);
            tc.setFormat24Hour("12h".equals(format) ? shortTime : longTime);
            tc.setSingleLine(true);
            tc.setIncludeFontPadding(false);
            tc.setFontFeatureSettings("tnum");
            tc.setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx);
            tc.setTextColor(ink);
            if (dockThemedLook) tc.setTypeface(headerTf);
            String activeDockPattern = ChipLayout.clockPattern(format,
                    android.text.format.DateFormat.is24HourFormat(getContext()), shortTime, longTime);
            tc.setText(android.text.format.DateFormat.format(activeDockPattern, java.util.Calendar.getInstance()));
            LayoutParams clp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            clp.setMarginStart(Math.max(12, Math.round(height * .014f)));
            row.addView(tc, clp);
        }
        row.measure(MeasureSpec.makeMeasureSpec(minWidth, MeasureSpec.AT_MOST), 0);
        return row;
    }

    boolean fitsWidth(int newWidth) {
        return verticalBar || (!truncated && naturalSpan <= newWidth);
    }

    void exit(boolean bottom, Runnable done) {
        if (exiting) return;
        exiting = true;
        entering = false;
        removeCallbacks(release);
        holding = false;
        if (motifHero != null) motifHero.cancelHeroAnim();
        for (View v : keyed.values()) {
            if (v instanceof Slot) ((Slot) v).cancelMotifAnimations();
        }
        if (!android.animation.ValueAnimator.areAnimatorsEnabled() || !isAttachedToWindow() || "none".equals(dockTransition)) {
            done.run();
            return;
        }
        animate().cancel();
        if ("slide".equals(dockTransition)) {
            float dx = 0f, dy = 0f;
            if (lastGroupPosition.endsWith("right")) dx = Math.max(48f, getWidth() * .9f);
            else if (lastGroupPosition.endsWith("left")) dx = -Math.max(48f, getWidth() * .9f);
            else dy = (bottom ? 1f : -1f) * Math.max(48f, getHeight() * .9f);
            animate().alpha(0f).translationX(dx).translationY(dy).setDuration(280)
                    .setInterpolator(EXIT_CURVE)
                    .withEndAction(() -> {
                        if (exiting) done.run();
                    }).start();
            return;
        }
        if ("fade".equals(dockTransition)) {
            animate().alpha(0f).setDuration(220)
                    .setInterpolator(EXIT_CURVE)
                    .withEndAction(() -> {
                        if (exiting) done.run();
                    }).start();
            return;
        }
        float dy = (bottom ? 1f : -1f) * Math.max(8f, Math.round(getHeight() * .16f));
        animate().alpha(0f).translationY(dy).setDuration(LEAVE_MS)
                .setInterpolator(EXIT_CURVE)
                .withEndAction(() -> {
                    if (exiting) done.run();
                }).start();
    }

    void cancelExit() {
        if (!exiting) return;
        exiting = false;
        entering = false;
        animate().cancel();
        setTranslationX(0f);
        setTranslationY(0f);
        setAlpha(targetAlpha);
    }

    private void clearGhosts() {
        for (Slot ghost : activeGhosts) {
            ghost.cancelMotifAnimations();
            ghost.animate().cancel();
            getOverlay().remove(ghost);
        }
        activeGhosts.clear();
    }

    private static View faceOf(View v) { return v instanceof Slot ? ((Slot) v).content : v; }
    private static int padLeftOf(View v) { return v instanceof Slot ? ((Slot) v).padL : 0; }
    private static int padRightOf(View v) { return v instanceof Slot ? ((Slot) v).padR : 0; }
    private static int padTopOf(View v) { return v instanceof Slot ? ((Slot) v).padT : 0; }
    private static int padBottomOf(View v) { return v instanceof Slot ? ((Slot) v).padB : 0; }

    /** After the rebuilt row is laid out: slide kept children, glide new chips in simultaneously, and tuck removed ones out. */
    private void transition(Map<String, View> previous, Map<String, int[]> was, boolean bottom, boolean vertical, boolean shown) {
        List<Slot> leaving = new ArrayList<>();
        for (Map.Entry<String, View> entry : previous.entrySet()) {
            if (shown && !keyed.containsKey(entry.getKey()) && was.containsKey(entry.getKey())
                    && entry.getValue() instanceof Slot) leaving.add((Slot) entry.getValue());
        }
        getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                getViewTreeObserver().removeOnPreDrawListener(this);
                boolean animate = android.animation.ValueAnimator.areAnimatorsEnabled();
                int[] origin = new int[2];
                getLocationOnScreen(origin);
                // A reused chip may be mid-transition: settle it where its new layout puts it, then measure its pill face.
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
                    faceOf(child).getLocationOnScreen(at);
                    now.put(entry.getKey(), at);
                }
                if (!animate) {
                    if (holding) { holding = false; requestLayout(); }
                    return true;
                }
                // Whole-panel edge slide/fade entry for Quick Controls-style drawers on first appear.
                if (!shown && ("slide".equals(dockTransition) || "fade".equals(dockTransition))) {
                    animate().cancel();
                    entering = true;
                    if ("slide".equals(dockTransition)) {
                        float dx = 0f, dy = 0f;
                        if (lastGroupPosition.endsWith("right")) dx = Math.max(48f, getWidth() * .9f);
                        else if (lastGroupPosition.endsWith("left")) dx = -Math.max(48f, getWidth() * .9f);
                        else dy = (bottom ? 1f : -1f) * Math.max(48f, getHeight() * .9f);
                        setTranslationX(dx);
                        setTranslationY(dy);
                    }
                    setAlpha(0f);
                    animate().translationX(0f).translationY(0f).alpha(targetAlpha)
                            .setDuration("slide".equals(dockTransition) ? 350 : 260)
                            .setInterpolator(FLUID)
                            .withEndAction(() -> entering = false).start();
                    if (holding) { holding = false; requestLayout(); }
                    return true;
                }
                long leaveLead = leaving.isEmpty() ? 0 : MAKE_ROOM_MS;
                for (Map.Entry<String, View> entry : keyed.entrySet()) {
                    View child = entry.getValue();
                    int[] old = was.get(entry.getKey()), at = now.get(entry.getKey());
                    if (old != null) {
                        if (old[0] == at[0] && old[1] == at[1]) continue;
                        child.setTranslationX(old[0] - at[0]);
                        child.setTranslationY(old[1] - at[1]);
                        child.animate().translationX(0).translationY(0).setDuration(MOVE_MS)
                                .setStartDelay(leaveLead)
                                .setInterpolator(FLUID).start();
                    } else if (child instanceof Slot) {
                        Slot slot = (Slot) child;
                        float[] m = CardMotion.chip(slot.in, true, bottom);
                        int pw = slot.pillWidth(), ph = slot.pillHeight();
                        boolean occupied = false;
                        for (Map.Entry<String, int[]> earlier : was.entrySet()) {
                            View sibling = previous.get(earlier.getKey());
                            if (sibling == null || entry.getKey().equals(earlier.getKey())) continue;
                            View sFace = faceOf(sibling);
                            int sx = earlier.getValue()[0], sy = earlier.getValue()[1];
                            boolean overlap = gridBar
                                    ? (sx < at[0] + pw && sx + sFace.getWidth() > at[0]
                                            && sy < at[1] + ph && sy + sFace.getHeight() > at[1])
                                    : (vertical
                                            ? sy < at[1] + ph && sy + sFace.getHeight() > at[1]
                                            : sx < at[0] + pw && sx + sFace.getWidth() > at[0]);
                            if (overlap) { occupied = true; break; }
                        }
                        if (m == null && !occupied) continue;
                        if (m == null) m = new float[]{0, 0, .94f, 1};
                        float startScale = m[2] == 1f ? .94f : m[2];
                        child.setPivotX(slot.padL + pw / 2f);
                        child.setPivotY(slot.padT + ph / 2f);
                        child.setTranslationX(m[0] * pw * .7f);
                        child.setTranslationY(m[1] * ph * .7f);
                        child.setScaleX(startScale);
                        child.setScaleY(startScale);
                        if (m[3] > 0) child.setAlpha(0f);
                        // Overlap with shifting neighbors instead of leaving an empty gap for the full MOVE_MS.
                        long delay = occupied ? leaveLead + ENTER_OVERLAP_MS : 0;
                        child.animate().translationX(0).translationY(0).scaleX(1).scaleY(1).alpha(1)
                                .setStartDelay(delay).setDuration(ENTER_MS)
                                .setInterpolator(FLUID).start();
                    } else if (!shown && child == clock) {
                        float dy = (bottom ? 1f : -1f) * Math.max(6f, child.getHeight() * .22f);
                        child.setTranslationY(dy);
                        child.setAlpha(0f);
                        child.animate().translationY(0).alpha(1).setDuration(ENTER_MS)
                                .setInterpolator(FLUID).start();
                    }
                }
                for (Slot ghost : leaving) {
                    int[] old = was.get(ghost.id);
                    float[] m = CardMotion.chip(ghost.out, false, bottom);
                    if (m == null) continue;
                    // Position before adding to the overlay so the ghost never flashes at stale coordinates.
                    float x = old[0] - origin[0] - ghost.getLeft() - ghost.padL;
                    float y = old[1] - origin[1] - ghost.getTop() - ghost.padT;
                    ghost.animate().cancel();
                    ghost.setPivotX(ghost.padL + ghost.pillWidth() / 2f);
                    ghost.setPivotY(ghost.padT + ghost.pillHeight() / 2f);
                    ghost.setTranslationX(x);
                    ghost.setTranslationY(y);
                    ghost.setScaleX(1f);
                    ghost.setScaleY(1f);
                    ghost.setAlpha(1f);
                    getOverlay().add(ghost);
                    activeGhosts.add(ghost);
                    float endScale = m[2] == 1f ? .94f : m[2];
                    ghost.animate()
                            .translationX(x + m[0] * ghost.pillWidth() * .6f)
                            .translationY(y + m[1] * ghost.pillHeight() * .6f)
                            .scaleX(endScale).scaleY(endScale).alpha(0f).setDuration(LEAVE_MS)
                            .setInterpolator(EXIT_CURVE)
                            .withEndAction(() -> {
                                activeGhosts.remove(ghost);
                                getOverlay().remove(ghost);
                            }).start();
                }
                if (holding) postDelayed(release, leaveLead + ENTER_OVERLAP_MS + Math.max(MOVE_MS, ENTER_MS) + 60);
                return true;
            }
        });
    }

    private void syncMotifHero(List<Slot> slots, boolean allowAnimate) {
        if (motifHero == null || slots == null || slots.isEmpty()) return;
        Slot active = slots.get(0);
        if (selectedSlotId != null) {
            for (Slot s : slots) {
                if (selectedSlotId.equals(s.id)) { active = s; break; }
            }
        }
        motifHero.update(active, slots.size(), allowAnimate);
    }

    private void syncMotifHeroFromKeyed(boolean allowAnimate) {
        if (motifHero == null) return;
        Slot active = null;
        if (selectedSlotId != null && keyed.get(selectedSlotId) instanceof Slot) {
            active = (Slot) keyed.get(selectedSlotId);
        } else {
            for (String sid : lastSlotIds) {
                if (keyed.get(sid) instanceof Slot) { active = (Slot) keyed.get(sid); break; }
            }
        }
        if (active != null) motifHero.update(active, Math.max(1, lastSlotIds.size()), allowAnimate);
    }

    private final class MotifHeroView extends View {
        private final Map<String, Object> style;
        private final String motif;
        private final boolean showCaption;
        private final MotifCanvas canvasHelper = new MotifCanvas();
        private LookMotif.LiveLevel level = LookMotif.LiveLevel.idleDefault();
        private String accentHex = "#4FC3F7";
        private int slotIndex = 0;
        private int totalSlots = 4;
        private String activeSlotId;
        private String activeValue = "";
        private boolean hasInitialized;
        private android.animation.ValueAnimator heroAnim;
        private LookMotif.MotionPose currentPose;

        private final int artWidth, artHeight, captionTop, barBand;
        private final android.text.TextPaint captionPaint = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private String caption = "", center = "", activeIconGlyph = "";
        private android.graphics.Typeface activeIconFace;

        MotifHeroView(Context context, Map<String, Object> style, int w, int h, int captionY, boolean showCaption) {
            this(context, style, w, h, captionY, showCaption, 0);
        }

        MotifHeroView(Context context, Map<String, Object> style, int w, int h, int captionY,
                      boolean showCaption, int barBand) {
            super(context);
            this.style = style;
            this.motif = LookMotif.motifOf(style);
            this.showCaption = showCaption;
            artWidth = w;
            artHeight = h;
            captionTop = captionY;
            this.barBand = Math.max(0, barBand);
            captionPaint.setTextAlign(Paint.Align.CENTER);
            iconPaint.setTextAlign(Paint.Align.CENTER);
        }

        void seedState(String prevId, int prevIdx, int prevLvl, String prevVal) {
            activeSlotId = prevId;
            slotIndex = Math.max(0, prevIdx);
            level = new LookMotif.LiveLevel(prevLvl >= 0 ? prevLvl : 50, prevLvl >= 0, prevLvl < 0);
            activeValue = prevVal == null ? "" : prevVal;
            hasInitialized = true;
        }

        void cancelHeroAnim() {
            if (heroAnim != null) {
                heroAnim.removeAllListeners();
                heroAnim.removeAllUpdateListeners();
                heroAnim.cancel();
                heroAnim = null;
            }
            currentPose = null;
        }

        @Override protected void onDetachedFromWindow() {
            cancelHeroAnim();
            super.onDetachedFromWindow();
        }

        void update(Slot active, int total, boolean allowAnimate) {
            boolean wasInit = hasInitialized;
            String prevId = activeSlotId;
            int prevIdx = slotIndex;
            int prevLvl = level.level;
            String prevVal = activeValue;
            float curVisualNeedleDeg = LookMotif.vuNeedleAngleDeg(prevLvl)
                    + (currentPose != null && "needle".equals(currentPose.part) ? currentPose.rotationDeg : 0f);
            float curVisualSpriteX = LookMotif.extraLifeSpriteX(artWidth, prevIdx, Math.min(4, totalSlots))
                    + (currentPose != null && "sprite".equals(currentPose.part) ? currentPose.tx : 0f);

            slotIndex = Math.max(0, active.slotIndex);
            totalSlots = Math.max(1, total);
            level = active.currentMotifLevel();
            accentHex = active.currentMotifAccent();
            activeSlotId = active.id;
            CharSequence value = active.faceValue();
            activeValue = value == null ? "" : value.toString();
            hasInitialized = true;

            if (active.iconView instanceof TextView) {
                TextView glyph = (TextView) active.iconView;
                activeIconGlyph = glyph.getText() == null ? "" : glyph.getText().toString();
                activeIconFace = glyph.getTypeface();
            } else {
                activeIconGlyph = "";
                activeIconFace = null;
            }

            if (showCaption) {
                captionPaint.setTypeface(active.faceFont());
                String valStr = TextUtils.isEmpty(value) ? "" : value.toString();
                caption = ChipSpec.stripRedundantValueSuffix(active.rawText, valStr);
                center = valStr;
                setContentDescription(caption + (center.isEmpty() ? "" : ", " + center));
            } else {
                caption = "";
                center = "";
                setContentDescription(null);
            }

            boolean focusMoved = wasInit && (!java.util.Objects.equals(prevId, activeSlotId) || prevIdx != slotIndex);
            boolean levelDiff = wasInit && prevLvl != level.level;
            boolean valueDiff = wasInit && !java.util.Objects.equals(prevVal, activeValue);
            boolean reduced = !android.animation.ValueAnimator.areAnimatorsEnabled();

            if (!allowAnimate || !isAttachedToWindow() || !LookMotif.resolveMotion(style, reduced)) {
                cancelHeroAnim();
                invalidate();
                return;
            }
            if (!focusMoved && !levelDiff && !valueDiff) {
                invalidate();
                return;
            }

            float nextNeedleDeg = LookMotif.vuNeedleAngleDeg(level.level);
            float needleDelta = curVisualNeedleDeg - nextNeedleDeg;
            boolean stereoMoved = "stereo".equals(motif) && levelDiff && Math.abs(needleDelta) > 0.05f;
            int durMs = LookMotif.heroMotionDurationMs(style, reduced, focusMoved,
                    "stereo".equals(motif) ? stereoMoved : levelDiff, valueDiff);
            if (durMs <= 0) {
                if ("stereo".equals(motif) && Math.abs(needleDelta) <= 0.05f) {
                    // Keep steady at current target.
                } else if (!focusMoved && ("extra_life".equals(motif) || "form_club".equals(motif))) {
                    // Focus-only hero animations stay untouched on level/toggle changes.
                }
                invalidate();
                return;
            }

            cancelHeroAnim();
            final float paramA;
            final float paramB;
            final int targetLevel = level.level;
            if ("stereo".equals(motif)) {
                paramA = needleDelta;
                paramB = 0f;
            } else if ("aperture".equals(motif)) {
                paramA = targetLevel < prevLvl ? 13f : -13f;
                paramB = 0f;
            } else if ("extra_life".equals(motif)) {
                float nextSpriteX = LookMotif.extraLifeSpriteX(artWidth, slotIndex, Math.min(4, totalSlots));
                paramA = curVisualSpriteX - nextSpriteX;
                paramB = 13f * dockScreenHeight / 1080f;
            } else {
                paramA = 0f;
                paramB = 0f;
            }

            android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(durMs);
            anim.setInterpolator(new android.view.animation.LinearInterpolator());
            anim.addUpdateListener(a -> {
                float rawT = (float) a.getAnimatedValue();
                currentPose = LookMotif.evaluateHeroMotion(motif, rawT, paramA, paramB);
                invalidate();
            });
            anim.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator animation) {
                    if (heroAnim == animation) {
                        heroAnim = null;
                        currentPose = null;
                        invalidate();
                    }
                }
            });
            heroAnim = anim;
            currentPose = LookMotif.evaluateHeroMotion(motif, 0f, paramA, paramB);
            anim.start();
            invalidate();
        }

        private void line(Canvas canvas, String text, int color, int mid, int maxWidth, float px) {
            if (text.isEmpty() || maxWidth <= 0) return;
            captionPaint.setTextAlign(Paint.Align.CENTER);
            captionPaint.setColor(LookMotif.opaque(color));
            captionPaint.setTextSize(px);
            float width = captionPaint.measureText(text);
            if (width > maxWidth) captionPaint.setTextSize(Math.max(px * .7f, px * maxWidth / width));
            String shown = TextUtils.ellipsize(text, captionPaint, maxWidth, TextUtils.TruncateAt.END).toString();
            canvas.drawText(shown, getWidth() / 2f, mid - (captionPaint.ascent() + captionPaint.descent()) / 2f, captionPaint);
        }

        private void splitLine(Canvas canvas, String leftText, int leftCol, String rightText, int rightCol,
                               int mid, int w, float px) {
            int padX = Math.max(12, Math.round(w * .045f));
            int avail = w - padX * 2;
            if (avail <= 0) return;
            float rightUsed = 0f;
            if (!rightText.isEmpty()) {
                int rightMax = Math.max(24, Math.round(avail * .44f));
                captionPaint.setTextAlign(Paint.Align.RIGHT);
                captionPaint.setColor(LookMotif.opaque(rightCol));
                captionPaint.setTextSize(px);
                float rw = captionPaint.measureText(rightText);
                if (rw > rightMax) captionPaint.setTextSize(Math.max(px * .7f, px * rightMax / rw));
                String shownR = TextUtils.ellipsize(rightText, captionPaint, rightMax, TextUtils.TruncateAt.END).toString();
                rightUsed = captionPaint.measureText(shownR) + Math.max(10f, px * .6f);
                canvas.drawText(shownR, w - padX, mid - (captionPaint.ascent() + captionPaint.descent()) / 2f, captionPaint);
            }
            if (!leftText.isEmpty()) {
                int leftMax = Math.max(16, Math.round(avail - rightUsed));
                captionPaint.setTextAlign(Paint.Align.LEFT);
                captionPaint.setColor(LookMotif.opaque(leftCol));
                captionPaint.setTextSize(px);
                float lw = captionPaint.measureText(leftText);
                if (lw > leftMax) captionPaint.setTextSize(Math.max(px * .7f, px * leftMax / lw));
                String shownL = TextUtils.ellipsize(leftText, captionPaint, leftMax, TextUtils.TruncateAt.END).toString();
                canvas.drawText(shownL, padX, mid - (captionPaint.ascent() + captionPaint.descent()) / 2f, captionPaint);
            }
            captionPaint.setTextAlign(Paint.Align.CENTER);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            LookMotif.MotifPalette pal = LookMotif.MotifPalette.resolve(style, accentHex, true);
            int page = slotIndex / 4;
            int pageCount = Math.max(1, (totalSlots + 3) / 4);
            LookMotif.DrawList dl = LookMotif.buildHero(pal, style, artWidth, artHeight, slotIndex,
                    level, page, pageCount, Math.min(4, totalSlots));
            float artLeft = (w - artWidth) / 2f;
            canvasHelper.draw(canvas, dl, artLeft, 0f, artWidth, artHeight, 255, currentPose);
            if ("form_club".equals(pal.motif)) {
                if (!activeIconGlyph.isEmpty() && activeIconFace != null) {
                    int sIdx = Math.abs(slotIndex) % 4;
                    float cx = artLeft + Math.min(artHeight * 0.58f, artWidth * 0.28f);
                    float cy = artHeight * 0.5f;
                    float r = Math.min(artWidth, artHeight) * 0.36f;
                    int glyphCol = LookMotif.opaque(LookMotif.legible(pal.formColors[sIdx], pal.ink, 3.0));
                    int gSave = canvas.save();
                    if (currentPose != null && "hero".equals(currentPose.part) && !currentPose.isIdentity()) {
                        if (currentPose.tx != 0f || currentPose.ty != 0f) canvas.translate(currentPose.tx, currentPose.ty);
                        if (currentPose.rotationDeg != 0f) canvas.rotate(currentPose.rotationDeg, cx, cy);
                        if (currentPose.scaleX != 1f || currentPose.scaleY != 1f) {
                            canvas.scale(currentPose.scaleX, currentPose.scaleY, cx, cy);
                        }
                        glyphCol = Style.scaleAlpha(glyphCol, Math.round(255 * currentPose.alpha));
                    }
                    iconPaint.setTypeface(activeIconFace);
                    iconPaint.setColor(glyphCol);
                    iconPaint.setTextSize(Math.max(18f, r * 1.05f));
                    canvas.drawText(activeIconGlyph, cx, cy - (iconPaint.ascent() + iconPaint.descent()) * 0.5f, iconPaint);
                    canvas.restoreToCount(gSave);
                }
                if (!showCaption) return;
                int save = canvas.save();
                canvas.translate(w * .2f, 0);
                int span = Math.round(w * .54f);
                line(canvas, caption, pal.bg, center.isEmpty() ? h / 2 : h * 35 / 100, span, h * .19f);
                line(canvas, center, pal.bg, h * 67 / 100, span, h * .29f);
                canvas.restoreToCount(save);
                return;
            }
            if (!showCaption) return;
            int capSize = h - captionTop - barBand;
            if (capSize <= 0) return;
            if ("stereo".equals(pal.motif) || "extra_life".equals(pal.motif)) {
                int valCol = "stereo".equals(pal.motif) ? pal.primary : pal.secondary;
                splitLine(canvas, caption, pal.ink, center, valCol, captionTop + capSize / 2, w, capSize * .69f);
                if ("extra_life".equals(pal.motif) && barBand > 0) {
                    int padX = Math.max(12, Math.round(w * .045f));
                    float barW = Math.max(40f, w - padX * 2f);
                    float barH = Math.max(8f, barBand * 0.58f);
                    float barTop = captionTop + capSize + (barBand - barH) * 0.45f;
                    LookMotif.DrawList barDl = LookMotif.buildExtraLifePowerBar(pal, barW, barH, level);
                    canvasHelper.draw(canvas, barDl, padX, barTop, barW, barH, 255, null);
                }
                return;
            }
            boolean iris = "aperture".equals(pal.motif);
            line(canvas, caption, iris ? pal.primary : pal.ink, captionTop + capSize / 2, w - 12, capSize * .69f);
            line(canvas, center, pal.ink, artHeight / 2, (int)(Math.min(artWidth, artHeight) * .46f), capSize * .69f);
        }
    }

    private static Map<String, Object> rowVisual(Settings settings, String look, Map<String, Object> row) {
        Map<String, Object> style = Settings.object(row.getOrDefault("style", Json.fields()), "style");
        Map<String, Object> visual = settings.chipVisual(look, style);
        visual.put(FOCUS_FILL, settings.chipFocusFill(look, style));
        return visual;
    }

    /** The chip's existing view when nothing it shows changed (no new text layout, shadow mask or upload), else a new one. */
    private Slot slot(Map<String, View> previous, Map<String, Object> row, Map<String, Object> visual, ImageStore images,
            long started, int height, boolean horizontalBar, boolean themedLook, int dockBgRgb, int slotIndex) {
        View old = previous.get(String.valueOf(row.get("id")));
        if (old instanceof Slot && ((Slot) old).shows(row, visual, started, height, horizontalBar, themedLook, dockBgRgb, slotIndex)) return (Slot) old;
        int prevFill = (old instanceof Slot && ((Slot) old).isQuickControl) ? ((Slot) old).qbFillColor : 0;
        return new Slot(getContext(), row, visual, images, started, height, horizontalBar, prevFill, themedLook, dockBgRgb, slotIndex);
    }

    /** Include only measured content. Most bar windows span the full TV width. */
    boolean reserveFaces(List<int[]> occupied) {
        boolean ready = isAttachedToWindow() && isLaidOut() && !isLayoutRequested();
        if (!ready) return false;
        List<View> targets = new ArrayList<>(keyed.values());
        if (clock != null) targets.add(clock);
        for (View face : targets) {
            if (!face.isShown() || face.getWidth() <= 0 || face.getHeight() <= 0) continue;
            int[] at = new int[2];
            face.getLocationOnScreen(at);
            occupied.add(new int[]{at[0], at[1], face.getWidth(), face.getHeight()});
        }
        return true;
    }

    View face(String id) {
        View v = keyed.get(id);
        return v instanceof Slot ? ((Slot) v).content : v;
    }

    void highlight(String selected) {
        String prevSelected = selectedSlotId;
        selectedSlotId = selected;
        boolean barReady = isAttachedToWindow() && isLaidOut();
        boolean focusChanged = !java.util.Objects.equals(prevSelected, selected);
        String panelMotif = dockLookStyle != null ? LookMotif.motifOf(dockLookStyle) : "none";
        boolean isLouverPanel = lookPanelActive && "column".equals(lookPanelLayout) && "louver".equals(panelMotif);
        if (isLouverPanel && !lastSlotIds.isEmpty()) {
            List<Slot> louverSlots = new ArrayList<>(lastSlotIds.size());
            int priorIdx = -1, nextIdx = -1;
            boolean anyFocusMismatch = false;
            for (int i = 0; i < lastSlotIds.size(); i++) {
                String sid = lastSlotIds.get(i);
                View v = keyed.get(sid);
                if (!(v instanceof Slot)) continue;
                Slot s = (Slot) v;
                int idx = louverSlots.size();
                if (s.focused) priorIdx = idx;
                boolean nowFocused = sid.equals(selected);
                if (nowFocused) nextIdx = idx;
                if (s.focused != nowFocused) anyFocusMismatch = true;
                louverSlots.add(s);
            }
            if (anyFocusMismatch) {
                int count = louverSlots.size();
                float[] curTops = new float[count];
                float[] curHeights = new float[count];
                float[] targetHeights = new float[count];
                float runningY = 0f;
                int openH = Math.round(LookMotif.LOUVER_OPEN_H * dockScreenHeight / 1080f);
                int closedH = Math.round(LookMotif.LOUVER_CLOSED_H * dockScreenHeight / 1080f);
                for (int i = 0; i < count; i++) {
                    Slot s = louverSlots.get(i);
                    float layoutH = s.pillHeight();
                    curHeights[i] = s.louverVisualHeight > 0 ? s.louverVisualHeight : layoutH;
                    curTops[i] = runningY + s.louverVisualOffsetY;
                    runningY += layoutH + lastGapPx;
                    targetHeights[i] = (i == nextIdx) ? openH : closedH;
                }
                for (int i = 0; i < count; i++) {
                    Slot s = louverSlots.get(i);
                    boolean nowFocused = i == nextIdx;
                    s.focus(nowFocused, false);
                    int targetH = Math.round(targetHeights[i]);
                    if (s.pillHeight() != targetH) {
                        s.fitExact(s.pillWidth(), targetH);
                        android.view.ViewGroup.LayoutParams lp = s.getLayoutParams();
                        if (lp != null) {
                            lp.width = s.getMeasuredWidth();
                            lp.height = s.getMeasuredHeight();
                            s.setLayoutParams(lp);
                        }
                    }
                }
                int durMs = barReady && nextIdx >= 0 && priorIdx != nextIdx
                        ? LookMotif.louverMotionDurationMs(dockLookStyle,
                                !android.animation.ValueAnimator.areAnimatorsEnabled(), true)
                        : 0;
                if (durMs > 0) {
                    LookMotif.LouverSlatTransition[] plan =
                            LookMotif.planLouverTransition(curTops, curHeights, targetHeights, lastGapPx);
                    for (int i = 0; i < count; i++) {
                        louverSlots.get(i).startLouverTransition(plan[i], durMs);
                    }
                } else {
                    for (int i = 0; i < count; i++) {
                        louverSlots.get(i).clearLouverTransition();
                    }
                }
                requestLayout();
            }
            syncMotifHeroFromKeyed(barReady && focusChanged);
            return;
        }
        for (View v : keyed.values()) if (v instanceof Slot) {
            Slot slot = (Slot) v;
            boolean nowFocused = slot.id.equals(selected);
            boolean shouldAnimateFocus = barReady && focusChanged && nowFocused && !slot.focused;
            slot.focus(nowFocused, shouldAnimateFocus);
        }
        syncMotifHeroFromKeyed(barReady && focusChanged);
    }

    void setOptimisticMeter(String id, float fraction, String formattedValue) {
        View child = keyed.get(id);
        if (child instanceof Slot) {
            ((Slot) child).setOptimisticMeter(fraction, formattedValue);
            syncMotifHeroFromKeyed(true);
        }
    }

    void restoreOptimisticMeter(String id) {
        if (id == null) return;
        View child = keyed.get(id);
        if (child instanceof Slot) {
            ((Slot) child).restoreMeter();
            syncMotifHeroFromKeyed(true);
        }
    }

    void setOptimisticToggle(String id, boolean nextOn) {
        View child = keyed.get(id);
        if (child instanceof Slot) {
            ((Slot) child).setOptimisticToggle(nextOn);
            syncMotifHeroFromKeyed(true);
        }
    }

    void restoreOptimisticToggle(String id) {
        if (id == null) return;
        View child = keyed.get(id);
        if (child instanceof Slot) {
            ((Slot) child).restoreOptimisticToggle();
            syncMotifHeroFromKeyed(true);
        }
    }

    Boolean optimisticToggleOn(String id) {
        View child = keyed.get(id);
        if (child instanceof Slot) return ((Slot) child).optimisticToggleOn();
        return null;
    }

    /** Crisp GPU-accelerated tactile scale bounce + bouncy icon pop when a user presses OK on a HUD chip/control. */
    void animatePress(String id) {
        View child = keyed.get(id);
        if (!(child instanceof Slot) || !android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        Slot slot = (Slot) child;
        // Sculpted Looks drive their own per-Look motion (or Odeon stillness) on focus/value change.
        if (LookMotif.isActive(slot.visual)) return;
        slot.animate().cancel();
        slot.setLayerType(LAYER_TYPE_HARDWARE, null);
        slot.setPivotX(slot.padL + slot.pillWidth() / 2f);
        slot.setPivotY(slot.padT + slot.pillHeight() / 2f);
        slot.animate().scaleX(0.94f).scaleY(0.94f).setDuration(55)
                .withEndAction(() -> slot.animate().scaleX(1f).scaleY(1f).setDuration(90)
                        .setInterpolator(FLUID)
                        .withEndAction(() -> slot.setLayerType(LAYER_TYPE_NONE, null)).start())
                .start();
        if (slot.iconView != null) {
            View iv = slot.iconView;
            iv.animate().cancel();
            iv.animate().scaleX(1.22f).scaleY(1.22f).setDuration(85)
                    .setInterpolator(new android.view.animation.OvershootInterpolator(2.0f))
                    .withEndAction(() -> iv.animate().scaleX(1f).scaleY(1f).setDuration(120)
                            .setInterpolator(FLUID).start())
                    .start();
        }
    }

    private static int blendArgb(int from, int to, float t) {
        float clamped = Math.max(0f, Math.min(1f, t));
        int a = Math.round(Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * clamped);
        int r = Math.round(Color.red(from) + (Color.red(to) - Color.red(from)) * clamped);
        int g = Math.round(Color.green(from) + (Color.green(to) - Color.green(from)) * clamped);
        int b = Math.round(Color.blue(from) + (Color.blue(to) - Color.blue(from)) * clamped);
        return Color.argb(a, r, g, b);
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

    private static final class ToggleBadge extends View {
        private boolean active;
        private float progress;
        private int accentRgb, trackOffColor, thumbColor;
        private android.animation.ValueAnimator slideAnim;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF rect = new android.graphics.RectF();

        ToggleBadge(Context context, boolean active, int accentRgb, int trackOffColor, int thumbColor) {
            super(context);
            this.active = active;
            this.progress = active ? 1f : 0f;
            this.accentRgb = accentRgb;
            this.trackOffColor = trackOffColor;
            this.thumbColor = thumbColor;
        }

        void setColors(int trackOff, int thumb) {
            trackOffColor = trackOff;
            thumbColor = thumb;
            invalidate();
        }

        void setActive(boolean nextActive, int nextAccentRgb, boolean animate) {
            boolean stateChanged = active != nextActive;
            active = nextActive;
            accentRgb = nextAccentRgb;
            float target = nextActive ? 1f : 0f;
            if (slideAnim != null) { slideAnim.cancel(); slideAnim = null; }
            if (!stateChanged || !animate || !android.animation.ValueAnimator.areAnimatorsEnabled()) {
                progress = target;
                invalidate();
                return;
            }
            slideAnim = android.animation.ValueAnimator.ofFloat(progress, target);
            slideAnim.setDuration(110);
            slideAnim.setInterpolator(FLUID);
            slideAnim.addUpdateListener(a -> { progress = (float) a.getAnimatedValue(); invalidate(); });
            slideAnim.start();
        }

        @Override protected void onDetachedFromWindow() {
            if (slideAnim != null) { slideAnim.cancel(); slideAnim = null; }
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float r = h / 2f;
            rect.set(0, 0, w, h);
            paint.setColor(blendArgb(trackOffColor, accentRgb, progress)); // accentRgb carries the chip colour's alpha
            canvas.drawRoundRect(rect, r, r, paint);
            float pad = Math.max(2f, h * .14f);
            float thumbR = (h - 2f * pad) / 2f;
            float startX = pad + thumbR;
            float endX = w - pad - thumbR;
            float cx = startX + (endX - startX) * progress;
            paint.setColor(thumbColor);
            canvas.drawCircle(cx, h / 2f, thumbR, paint);
        }
    }

    private static final class ChevronBadge extends View {
        private int color;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        ChevronBadge(Context context, int color) {
            super(context);
            this.color = color;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        void setColor(int c) { color = c; invalidate(); }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            paint.setColor(color);
            paint.setStrokeWidth(Math.max(1.8f, h * .14f));
            float x1 = w * .32f, x2 = w * .72f, y1 = h * .24f, ym = h * .5f, y2 = h * .76f;
            canvas.drawLine(x1, y1, x2, ym, paint);
            canvas.drawLine(x2, ym, x1, y2, paint);
        }
    }

    private static final class StatusDotBadge extends View {
        private boolean lit;
        private int dotRgb;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        StatusDotBadge(Context context, boolean lit, int dotRgb) {
            super(context);
            this.lit = lit;
            this.dotRgb = dotRgb;
        }

        void setState(boolean nextLit, int nextRgb) {
            if (lit == nextLit && dotRgb == nextRgb) return;
            lit = nextLit;
            dotRgb = nextRgb;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float r = Math.min(w, h) * .36f;
            if (lit) {
                paint.setColor(Style.scaleAlpha(SurfaceStyle.withAlpha(dotRgb, 64), dotRgb >>> 24));
                canvas.drawCircle(w / 2f, h / 2f, r * 1.38f, paint);
            }
            paint.setColor(Style.scaleAlpha(SurfaceStyle.withAlpha(dotRgb, lit ? 245 : 175), dotRgb >>> 24));
            canvas.drawCircle(w / 2f, h / 2f, r, paint);
        }
    }

    private static final class Slot extends FrameLayout {
        final String id, in, out;
        final boolean isTile, isCompact, isSquare, isIcon, isQuickControl, isCardTile, horizontalBar;
        /** What this view shows, to reuse it on a rebuild that changes nothing about it. */
        private final Map<String, Object> row, visual;
        private final Typography type;
        private final android.graphics.Typeface textFace;
        private final int fontChanges = Fonts.changes();
        private final int screenHeight;
        /** Unconstrained content size; fit() narrows the content, so later rebuilds start from these. */
        final int naturalWidth, naturalHeight;
        final LinearLayout content;
        private View iconView;
        /** The row's picture, or null without one the TV can read. The icon stays for the panel's artwork. */
        private final TilePicture picture;
        /** The picture is the tile's background. Otherwise it stands in the icon's place, in pictureView. */
        private final boolean pictureFills, sculpted;
        private final ImageStore images;
        private final String pictureKey;
        private final long pictureRevision;
        private View pictureView;
        /** The icon's own size, and the room the tile's height counts for the picture. */
        private int iconSize, pictureRoom, restPaddingBottom;
        private final boolean hasGraph;
        private int iconInk;
        private TextView label, sublabelView, levelBadge, badgeView;
        private GradientDrawable badgePillBg, iconBadgeBg;
        private ToggleBadge toggleBadge;
        private ChevronBadge chevronBadge;
        private StatusDotBadge statusDotBadge;
        private final String countdownFormat, variant, indicator, tileSize;
        private final boolean qbCompactRow, tallLayout, levelInCorner;
        private String rawText, chipState, iconAnimation, badgeText, currentIcon, onColorHex;
        private final Long countdownUntil;
        private final int dockBgRgb, slotIndex;
        private int tintRgb, qbFillColor, qbInkColor, qbFocusRingColor, currentQbFillColor, currentQbInkColor;
        private final boolean hasMeter, explicitOpacity, themedLook;
        private int lastOnTintRgb, optimisticTintRgb;
        private int meterAccentRgb;
        /** Alpha of the chip colour and of the meter colour (255 for #RRGGBB). */
        private int tintAlpha = 255, meterAlpha = 255;
        private float serverMeterFraction, optimisticTargetFraction;
        private String serverLevelText;
        private float meterFraction;
        private boolean optimisticDirty, optimisticToggle, optimisticToggleFromMeter;
        private String optimisticToggleState, optimisticValueText;
        private android.animation.ValueAnimator iconAnim, fillAnim, meterAnim;
        private android.animation.ValueAnimator motifAnim, statusPulseAnim, louverAnim, splitFlapAnim;
        private LookMotif.MotionPose activeTilePose;
        private float statusPulseScale = 1f;
        private float louverVisualOffsetY, louverVisualHeight;
        private String lastSplitFlapValue;
        private boolean[] splitFlapChanged;
        private long splitFlapElapsedMs = -1L;
        private float stereoChipVisualNeedleDeg = Float.NaN;
        private final Paint flapPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final DropShadow shadow;
        final int glow, glowRgb, glowColorAlpha;
        final int[] edges;
        final int padL, padR, padT, padB;
        final boolean steadyGlow;
        final float fixedRadius;
        final boolean circle;
        final long started;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint meterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final android.graphics.RectF meterRect = new android.graphics.RectF();
        final SurfacePattern shape = new SurfacePattern();
        private final String surfaceMode;
        private String activeFocusRing = "strong";
        private int focusBorderArgb = 0xFFC7EAFF;
        private int fittedWidth, fittedHeight, maxPillWidth;
        private String faceLayout;
        private boolean railLeft;
        private MotifCanvas faceCanvas;
        private LookMotif.Face face;
        private LookMotif.DrawList artwork;
        private final android.text.TextPaint facePaint = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);

        Slot(Context context, Map<String, Object> row, Map<String, Object> style, ImageStore images,
                long started, int h, boolean horizontalBar, int prevQbFillColor, boolean themedLook, int dockBgRgb, int slotIndex) {
            super(context);
            style = LookMotif.applyStyleSync(style);
            this.started = started;
            this.row = new java.util.HashMap<>(row);
            this.visual = new java.util.HashMap<>(style);
            this.screenHeight = h;
            this.horizontalBar = horizontalBar;
            this.themedLook = themedLook;
            this.dockBgRgb = dockBgRgb;
            this.slotIndex = slotIndex;
            Map<String,Object> overrides = Settings.object(row.getOrDefault("style", Json.fields()), "style");
            explicitOpacity = overrides.containsKey("opacity");
            activeFocusRing = SurfaceStyle.hudFocusRing(style.get("focus_ring"));
            if (style.get("chip_focus_border_color") instanceof String) {
                focusBorderArgb = Color.parseColor((String) style.get("chip_focus_border_color"));
            }
            id = String.valueOf(row.get("id"));
            in = (String) style.get("transition_in");
            out = (String) style.get("transition_out");
            variant = row.get("variant") instanceof String ? (String) row.get("variant") : "chip";
            isTile = "tile".equals(variant);
            isCompact = "compact".equals(variant);
            isSquare = "square".equals(variant);
            isIcon = "icon".equals(variant);
            isQuickControl = "quick_control".equals(variant);
            isCardTile = isTile || isSquare || isIcon || isQuickControl;
            indicator = row.get("indicator") instanceof String ? (String) row.get("indicator") : "none";
            iconAnimation = row.get("icon_animation") instanceof String ? (String) row.get("icon_animation") : "none";
            badgeText = row.get("badge") instanceof String ? (String) row.get("badge") : null;
            tileSize = row.get("tile_size") instanceof String ? (String) row.get("tile_size") : "auto";
            levelInCorner = isSquare && "level".equals(indicator) && row.get("meter") instanceof Map && TextUtils.isEmpty(badgeText);
            String color = (String) row.get("color");
            int tint = Color.parseColor(color);
            tintRgb = tint & 0xffffff;
            tintAlpha = tint >>> 24;
            Object rawState = row.get("state");
            chipState = rawState instanceof String ? (String) rawState : null;
            if ("on".equals(chipState) || tintRgb != 0x94A3B8) lastOnTintRgb = tintRgb;
            onColorHex = row.get("on_color") instanceof String ? (String) row.get("on_color") : null;
            if (isQuickControl) {
                boolean lit = "on".equals(ChipSpec.fillState(row, chipState));
                boolean overflowTile = "~more".equals(id);
                boolean passiveOff = chipState == null && ("status".equals(row.get("kind")) || overflowTile);
                boolean unavailable = chipState == null && row.get("button") == null && !passiveOff;
                int[] qbColors = SurfaceStyle.quickControlTileColors(lit, unavailable, onColorHex, tintRgb, tintAlpha, themedLook, style);
                qbFillColor = qbColors[0];
                qbInkColor = qbColors[1];
                currentQbFillColor = qbFillColor;
                currentQbInkColor = qbInkColor;
                qbFocusRingColor = SurfaceStyle.quickControlFocusRing(qbFillColor, dockBgRgb, themedLook, style);
            } else {
                qbFillColor = 0;
                qbInkColor = 0;
                currentQbFillColor = 0;
                currentQbInkColor = 0;
                qbFocusRingColor = 0;
            }
            Map<?, ?> meter = row.get("meter") instanceof Map ? (Map<?, ?>) row.get("meter") : null;
            hasMeter = meter != null;
            if (hasMeter) {
                double mVal = meter.get("value") instanceof Number ? ((Number) meter.get("value")).doubleValue() : 0d;
                String mUnit = meter.get("unit") instanceof String ? (String) meter.get("unit") : "";
                meterFraction = ChipSpec.meterFraction(meter, mVal);
                serverMeterFraction = meterFraction;
                serverLevelText = ChipSpec.levelText(chipState,
                        row.get("sublabel") instanceof String ? (String) row.get("sublabel") : null, mVal, mUnit);
                String mCol = meter.get("color") instanceof String ? (String) meter.get("color") : color;
                boolean ownMeterColor = Style.validColor(mCol);
                meterAccentRgb = ownMeterColor ? (Color.parseColor(mCol) & 0xffffff) : tintRgb;
                meterAlpha = ownMeterColor ? Style.alpha(mCol) : tintAlpha;
            } else {
                serverMeterFraction = 0f;
                serverLevelText = null;
                meterAccentRgb = tintRgb;
                meterAlpha = tintAlpha;
            }
            String resolvedGlow = ChipLayout.glowColor(style, color);
            steadyGlow = resolvedGlow != null;
            int glowArgb = Color.parseColor(steadyGlow ? resolvedGlow : color);
            glowRgb = glowArgb & 0xffffff;
            glowColorAlpha = glowArgb >>> 24;
            glow = Math.round(.006f * h);
            shadow = new DropShadow((String) style.get("shadow"), h);
            edges = CardFrame.insets(shadow.reach, shadow.offset, steadyGlow || started >= 0 ? glow : 0);
            String chipShape = (String) style.get("chip_shape");
            circle = "circle".equals(chipShape) && (isIcon
                    || (!isCardTile && "".equals(row.get("text")) && !(row.get("countdown_until") instanceof Number)));
            if (isQuickControl && !overrides.containsKey("chip_shape")) {
                fixedRadius = SurfaceStyle.cardTileCornerRadius(chipShape, (String) style.get("corner"), h, true, themedLook);
            } else if (isCardTile && !circle && !overrides.containsKey("chip_shape")) {
                fixedRadius = SurfaceStyle.cardTileCornerRadius(chipShape, (String) style.get("corner"), h, false, true);
            } else {
                fixedRadius = "rectangle".equals(chipShape) ? 0
                        : "rounded".equals(chipShape) || "auto".equals(chipShape) && "none".equals(style.get("corner"))
                                ? .012f * h : -1;
            }

            int size = Typography.chipSize(style, h, isCompact);
            qbCompactRow = isQuickControl && !horizontalBar && TextUtils.isEmpty(badgeText)
                    && ("compact".equals(tileSize) || ("auto".equals(tileSize) && !hasMeter));
            tallLayout = isQuickControl && !qbCompactRow && ("tall".equals(tileSize) || (badgeText != null && !badgeText.isEmpty()));
            Map<?, ?> wantedPicture = row.get("picture") instanceof Map ? (Map<?, ?>) row.get("picture") : null;
            this.images = images;
            pictureKey = wantedPicture == null ? null : (String) wantedPicture.get("key");
            pictureRevision = pictureKey == null || images == null ? 0 : images.revision(pictureKey);
            picture = IconViews.picture(images, wantedPicture);
            sculpted = isQuickControl && LookMotif.isActive(style)
                    && (!overrides.containsKey("background") || LookMotif.sharesPanelPalette(row, overrides));
            pictureFills = picture != null && "background".equals(
                    TileMedia.mode(variant, qbCompactRow, sculpted, (String) wantedPicture.get("fit")));
            hasGraph = row.get("graph") instanceof Map && TileMedia.showsGraph(variant, qbCompactRow, sculpted, hasMeter);
            if (pictureFills) shape.setPicture(picture);
            shape.setPictureOff("off".equals(ChipSpec.fillState(row, chipState)));
            if (hasGraph) shape.setGraph((List<?>) ((Map<?, ?>) row.get("graph")).get("points"), TileMedia.lineWidth(h));
            content = new LinearLayout(context);
            content.setOrientation((isSquare || (isQuickControl && !qbCompactRow)) ? VERTICAL : HORIZONTAL);
            content.setGravity(isIcon ? Gravity.CENTER
                    : isQuickControl ? (qbCompactRow ? Gravity.CENTER_VERTICAL : Gravity.CENTER_HORIZONTAL)
                    : (isSquare ? Gravity.START : Gravity.CENTER_VERTICAL));
            surfaceMode = (String) style.get("surface");
            configureSurface(style, tint);
            applyRestingSurface(style, h);
            syncMotifSurface(style, chipState);
            if (isQuickControl && prevQbFillColor != 0 && prevQbFillColor != qbFillColor
                    && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                currentQbFillColor = prevQbFillColor;
                shape.setColor(prevQbFillColor);
                fillAnim = android.animation.ValueAnimator.ofFloat(0f, 1f);
                fillAnim.setDuration(110);
                fillAnim.setInterpolator(FLUID);
                fillAnim.addUpdateListener(a -> {
                    currentQbFillColor = blendArgb(prevQbFillColor, qbFillColor, (float) a.getAnimatedValue());
                    shape.setColor(currentQbFillColor);
                    invalidate();
                });
                fillAnim.start();
            }
            content.setBackground(shape);
            if ("off".equals(chipState) && !isQuickControl) content.setAlpha(isCardTile ? .86f : .78f);
            String chipPad = (String) style.get("chip_padding");
            float padScale = "compact".equals(chipPad) ? .6f : "roomy".equals(chipPad) ? 1.4f : 1f;
            if (isCompact) padScale *= .68f;
            int horizontalPadding = isIcon
                    ? Math.max(6, Math.round(size * .52f * padScale))
                    : isQuickControl
                            ? Math.max(10, Math.round(size * (qbCompactRow ? .56f : .48f) * padScale))
                            : isSquare
                                    ? Math.max(8, Math.round(size * .55f * padScale))
                                    : isTile
                                            ? Math.max(8, Math.round(size * .58f * padScale))
                                            : Math.max(1, Math.round((circle ? size / 3f : 3f * size / 4f) * padScale));
            int verticalPadding = isIcon
                    ? horizontalPadding
                    : isQuickControl
                            ? Math.max(7, Math.round(size * (qbCompactRow ? .38f : .42f) * padScale))
                            : isSquare
                                    ? Math.max(7, Math.round(size * .46f * padScale))
                                    : isTile
                                            ? Math.max(6, Math.round(size * .42f * padScale))
                                            : Math.max(1, Math.round((size / 3f) * padScale));
            content.setPadding(horizontalPadding, verticalPadding, horizontalPadding,
                    verticalPadding + (!circle && isCardTile && hasMeter
                            ? Math.max(isQuickControl ? 8 : 5, Math.round(h * (isQuickControl ? .0075f : .005f))) : 0));

            restPaddingBottom = content.getPaddingBottom();

            String icon = (String) row.get("icon");
            currentIcon = icon;
            int chipBaseRgb = Color.parseColor((String) style.get("background")) & 0xffffff;
            int chipOpacity = effectiveRestingOpacity(style);
            int lookTextRgb = Color.parseColor((String) style.get("text_color")) & 0xffffff;
            int lookTextAlpha = Style.alpha((String) style.get("text_color"));
            boolean lightSurface = !pictureFills && SurfaceStyle.isLight(chipBaseRgb);
            int resolvedIconTint = pictureFills ? Color.WHITE : isQuickControl ? qbInkColor
                    : (ink(SurfaceStyle.chipIconColor(chipBaseRgb, chipOpacity, tintRgb, lookTextRgb), tintRgb, lookTextRgb, lookTextAlpha));
            int resolvedLabelColor = pictureFills ? Color.WHITE : isQuickControl ? qbInkColor
                    : overrides.containsKey("text_color")
                            ? Color.parseColor((String) overrides.get("text_color"))
                            : isCardTile
                                    ? (SurfaceStyle.withAlpha(SurfaceStyle.cardTileTextColor(chipBaseRgb, lookTextRgb), lookTextAlpha))
                                    : (ink(SurfaceStyle.chipTextColor(chipBaseRgb, chipOpacity, tintRgb, lookTextRgb), tintRgb, lookTextRgb, lookTextAlpha));
            int iconPx = isIcon ? Math.max(1, Math.round(size * 1.24f))
                    : isQuickControl ? Math.max(1, Math.round(size * (qbCompactRow ? 1.04f : 1.22f)))
                    : isSquare ? Math.max(1, Math.round(size * .96f))
                    : isTile ? Math.max(1, Math.round(size * 1.02f)) : size;
            Object iconOverride = isQuickControl || pictureFills ? null : style.get("icon_color");
            if ("chip".equals(variant) && iconOverride instanceof String && Style.validColor((String) iconOverride)) {
                int requested = Color.parseColor((String) iconOverride);
                int shown = SurfaceStyle.over(chipBaseRgb, requested, requested >>> 24);
                resolvedIconTint = LookMotif.contrastRatio(chipBaseRgb, shown) >= 4.5 ? requested
                        : SurfaceStyle.stateInk(chipBaseRgb, resolvedLabelColor);
                iconOverride = null;
            }
            View glyph = IconViews.styled(context, icon, iconPx, resolvedIconTint, iconOverride, images);
            this.iconView = glyph;
            setIconInk(Style.validColor(iconOverride) ? Color.parseColor((String) iconOverride) : resolvedIconTint);
            iconSize = iconPx;
            if (picture != null && !pictureFills) {
                pictureView = new View(context);
                pictureView.setBackground(picture);
                // The picture may be larger than the icon the padding was made for.
                content.setClipToPadding(false);
                glyph = pictureView;
            }
            String text = (String) row.get("text");
            rawText = text == null ? "" : text;
            Object cd = row.get("countdown_until");
            countdownUntil = cd instanceof Number ? ((Number) cd).longValue() : null;
            countdownFormat = row.get("countdown_format") instanceof String ? (String) row.get("countdown_format") : "auto";
            String renderedText = ChipSpec.displayText(rawText, countdownUntil, countdownFormat,
                    System.currentTimeMillis() / 1000L);
            type = new Typography(style, "chip", false);
            textFace = Fonts.face(type.font, type.weight);
            android.graphics.Typeface emphasized = type.custom && (type.fixedWeight || type.weight >= 700) ? textFace
                    : android.graphics.Typeface.create(textFace, android.graphics.Typeface.BOLD);
            float textSize = type.size(size);
            String line = isCardTile ? stateText()[0] : null;
            if (isIcon) {
                if (glyph != null) {
                    content.addView(glyph, iconPx, iconPx);
                } else if (!renderedText.isEmpty()) {
                    label = new TextView(context);
                    label.setIncludeFontPadding(type.custom);
                    label.setSingleLine(true);
                    label.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize * .85f);
                    label.setTextColor(resolvedLabelColor);
                    label.setTypeface(emphasized);
                    label.setEllipsize(TextUtils.TruncateAt.END);
                    label.setText(Typography.initials(renderedText));
                    content.addView(label, new LinearLayout.LayoutParams(-2, -2));
                }
            } else if (isQuickControl) {
                if (qbCompactRow) {
                    if (glyph != null) content.addView(glyph, iconPx, iconPx);
                    if (!renderedText.isEmpty()) {
                        label = new TextView(context);
                        label.setIncludeFontPadding(type.custom);
                        label.setSingleLine(true);
                        label.setEllipsize(TextUtils.TruncateAt.END);
                        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize * .86f);
                        label.setTextColor(resolvedLabelColor);
                        label.setTypeface(type.custom ? textFace : android.graphics.Typeface.create(textFace, android.graphics.Typeface.NORMAL));
                        label.setText(renderedText);
                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
                        if (glyph != null) lp.setMarginStart(Math.round(size * .42f));
                        content.addView(label, lp);
                    }
                    if (!TextUtils.isEmpty(line)) {
                        addStateLine(line, Math.max(10f, textSize * .70f), sublabelInk(resolvedLabelColor, 0xcc), emphasized);
                        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                        slp.setMarginStart(Math.round(size * .28f));
                        content.addView(sublabelView, slp);
                    }
                } else {
                    if (badgeText != null && !badgeText.isEmpty()) {
                        LinearLayout badgeRow = new LinearLayout(context);
                        badgeRow.setOrientation(HORIZONTAL);
                        badgeRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                        addBadge(context, badgeRow, resolvedLabelColor, !pictureFills && SurfaceStyle.isLight(qbFillColor & 0xffffff),
                                size, textSize, 0);
                        content.addView(badgeRow, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
                    }
                    content.addView(new View(context), new LinearLayout.LayoutParams(1, 0, 1f));
                    if (glyph != null) {
                        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(iconPx, iconPx);
                        glp.gravity = Gravity.CENTER_HORIZONTAL;
                        content.addView(glyph, glp);
                    }
                    if (!renderedText.isEmpty()) {
                        label = new TextView(context);
                        label.setIncludeFontPadding(type.custom);
                        label.setSingleLine(true);
                        label.setEllipsize(TextUtils.TruncateAt.END);
                        label.setGravity(Gravity.CENTER_HORIZONTAL);
                        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize * .80f);
                        label.setTextColor(resolvedLabelColor);
                        label.setTypeface(textFace);
                        label.setText(renderedText);
                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
                        lp.topMargin = hasGraph ? 1 : Math.max(4, Math.round(size * .26f));
                        content.addView(label, lp);
                    }
                    if (!TextUtils.isEmpty(line)) {
                        addStateLine(line, Math.max(10f, textSize * (tallLayout ? .68f : .74f)), sublabelInk(resolvedLabelColor, 0xd8),
                                tallLayout ? textFace : emphasized);
                        sublabelView.setGravity(Gravity.CENTER_HORIZONTAL);
                        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
                        slp.topMargin = hasGraph ? 1 : Math.max(3, Math.round(size * .20f));
                        content.addView(sublabelView, slp);
                    }
                    content.addView(new View(context), new LinearLayout.LayoutParams(1, 0, 1f));
                }
            } else if (isSquare) {
                LinearLayout topRow = new LinearLayout(context);
                topRow.setOrientation(HORIZONTAL);
                topRow.setGravity(Gravity.CENTER_VERTICAL);
                if (pictureView != null) {
                    pictureRoom = Math.max(iconPx + 8, Math.round(size * 1.48f));
                    topRow.addView(pictureView, new LinearLayout.LayoutParams(pictureRoom, pictureRoom));
                } else if (glyph != null) {
                    int badgeSize = Math.max(iconPx + 8, Math.round(size * 1.48f));
                    FrameLayout badge = new FrameLayout(context);
                    iconBadgeBg = new GradientDrawable();
                    iconBadgeBg.setColor(iconPlate(chipState, tintRgb, lightSurface));
                    iconBadgeBg.setCornerRadius(badgeSize * .28f);
                    badge.setBackground(iconBadgeBg);
                    badge.addView(glyph, new FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER));
                    topRow.addView(badge, new LinearLayout.LayoutParams(badgeSize, badgeSize));
                }
                View spacer = new View(context);
                topRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
                addBadge(context, topRow, resolvedLabelColor, lightSurface, size, textSize, Math.round(size * .24f));
                addIndicatorView(context, topRow, indicator, chipState, tintRgb, lightSurface, resolvedLabelColor,
                        resolvedIconTint, hasMeter, meter, emphasized, size, textSize, Math.round(size * .24f));
                content.addView(topRow, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
                View vSpacer = new View(context);
                content.addView(vSpacer, new LinearLayout.LayoutParams(1, 0, 1f));

                if (!renderedText.isEmpty()) {
                    label = new TextView(context);
                    label.setIncludeFontPadding(type.custom);
                    label.setSingleLine(true);
                    label.setEllipsize(TextUtils.TruncateAt.END);
                    label.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize * .88f);
                    label.setTextColor(resolvedLabelColor);
                    label.setTypeface(emphasized);
                    label.setText(renderedText);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
                    lp.topMargin = hasGraph ? 2 : Math.max(5, Math.round(size * .34f));
                    content.addView(label, lp);
                }
                if (!TextUtils.isEmpty(line)) {
                    addStateLine(line, Math.max(10f, textSize * .70f), sublabelInk(resolvedLabelColor, 0xb8), textFace);
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
                    slp.topMargin = Math.max(1, Math.round(size * .10f));
                    content.addView(sublabelView, slp);
                }
            } else if (isTile) {
                if (pictureView != null) {
                    pictureRoom = Math.max(iconPx + 8, Math.round(size * 1.62f));
                    content.addView(pictureView, new LinearLayout.LayoutParams(pictureRoom, pictureRoom));
                } else if (glyph != null) {
                    int badgeSize = Math.max(iconPx + 8, Math.round(size * 1.62f));
                    FrameLayout badge = new FrameLayout(context);
                    iconBadgeBg = new GradientDrawable();
                    iconBadgeBg.setColor(iconPlate(chipState, tintRgb, lightSurface));
                    iconBadgeBg.setCornerRadius(badgeSize * .28f);
                    badge.setBackground(iconBadgeBg);
                    FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER);
                    badge.addView(glyph, glp);
                    content.addView(badge, new LinearLayout.LayoutParams(badgeSize, badgeSize));
                }
                LinearLayout textCol = new LinearLayout(context);
                textCol.setOrientation(VERTICAL);
                textCol.setGravity(Gravity.CENTER_VERTICAL);
                if (!renderedText.isEmpty()) {
                    label = new TextView(context);
                    label.setIncludeFontPadding(type.custom);
                    label.setSingleLine(true);
                    label.setEllipsize(TextUtils.TruncateAt.END);
                    label.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize * .94f);
                    label.setTextColor(resolvedLabelColor);
                    label.setTypeface(emphasized);
                    if (countdownUntil != null) label.setFontFeatureSettings("tnum");
                    label.setText(renderedText);
                    textCol.addView(label, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
                }
                if (!TextUtils.isEmpty(line)) {
                    addStateLine(line, Math.max(10f, textSize * .74f), sublabelInk(resolvedLabelColor, 0xb8), textFace);
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                    slp.topMargin = Math.max(1, Math.round(size * .10f));
                    textCol.addView(sublabelView, slp);
                }
                LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
                if (glyph != null) colLp.setMarginStart(Math.round(size * .46f));
                content.addView(textCol, colLp);
                addBadge(context, content, resolvedLabelColor, lightSurface, size, textSize, Math.round(size * .46f));
                addIndicatorView(context, content, indicator, chipState, tintRgb, lightSurface, resolvedLabelColor,
                        resolvedIconTint, hasMeter, meter, emphasized, size, textSize, Math.round(size * .46f));
            } else {
                if (glyph != null) content.addView(glyph, size, size);
                if (!renderedText.isEmpty()) {
                    label = new TextView(context);
                    label.setSingleLine(true);
                    label.setEllipsize(TextUtils.TruncateAt.END);
                    label.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize);
                    label.setTextColor(resolvedLabelColor);
                    label.setTypeface(textFace);
                    if (countdownUntil != null) label.setFontFeatureSettings("tnum");
                    label.setText(renderedText);
                    LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
                            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                    if (glyph != null) labelParams.setMarginStart(size / 3);
                    content.addView(label, labelParams);
                }
            }
            if (pictureView != null && pictureRoom == 0) pictureRoom = iconPx;
            content.measure(0, 0);
            int measuredH = content.getMeasuredHeight();
            if (pictureView != null && !isCardTile) {
                // A chip grows sideways for its picture. Every other tile keeps its size.
                sizePicture(measuredH);
                content.measure(0, 0);
            }
            int measuredW = content.getMeasuredWidth();
            if (isMotifStatus()) {
                float factor = "small".equals(style.get("chip_size")) ? .86f : "large".equals(style.get("chip_size")) ? 1.18f : 1f;
                naturalWidth = Math.round(288 * factor * h / 1080f);
                naturalHeight = Math.round(84 * factor * h / 1080f);
            } else if (isIcon) {
                int sq = Math.max(measuredW, measuredH);
                naturalWidth = sq;
                naturalHeight = sq;
            } else if (isSquare) {
                int textW = 0;
                if (label != null) {
                    label.measure(0, 0);
                    textW = Math.max(textW, label.getMeasuredWidth());
                }
                if (sublabelView != null) {
                    sublabelView.measure(0, 0);
                    textW = Math.max(textW, sublabelView.getMeasuredWidth());
                }
                naturalWidth = ChipLayout.squareNaturalWidth(
                        measuredW, content.getPaddingLeft() + content.getPaddingRight(), textW, screenHeight);
                naturalHeight = Math.max(measuredH, ChipLayout.slotMinHeight(true, false, null, false, false, screenHeight));
            } else if (isTile) {
                int textW = 0;
                if (label != null) {
                    label.measure(0, 0);
                    textW = Math.max(textW, label.getMeasuredWidth());
                }
                if (sublabelView != null) {
                    sublabelView.measure(0, 0);
                    textW = Math.max(textW, sublabelView.getMeasuredWidth());
                }
                naturalWidth = ChipLayout.tileNaturalWidth(
                        measuredW, content.getPaddingLeft() + content.getPaddingRight(), textW, size, screenHeight);
                naturalHeight = measuredH;
            } else {
                naturalWidth = measuredW;
                naturalHeight = measuredH;
            }
            int[] pulseRoom = started >= 0 ? ChipLayout.room(naturalWidth, naturalHeight) : new int[]{0, 0};
            int pulseExtra = started >= 0 ? Math.max(2, Math.round(shadow.reach * .06f)) : 0;
            padL = edges[0] + pulseRoom[0] + pulseExtra;
            padR = edges[2] + pulseRoom[0] + pulseExtra;
            padT = edges[1] + pulseRoom[1] + pulseExtra;
            padB = edges[3] + pulseRoom[1] + pulseExtra;
            setPadding(padL, padT, padR, padB);
            setClipChildren(false);
            setClipToPadding(false);
            addView(content);
        }

        /** The pill with a tile's second value, such as a room's temperature, or with Pro. */
        private void addBadge(Context context, LinearLayout target, int ink, boolean lightFill, int size, float textSize, int margin) {
            if (TextUtils.isEmpty(badgeText)) return;
            badgeView = new TextView(context);
            badgeView.setIncludeFontPadding(type.custom);
            badgeView.setSingleLine(true);
            badgeView.setFontFeatureSettings("tnum");
            badgeView.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(10f, textSize * .62f));
            badgeView.setTextColor(ink);
            badgeView.setTypeface(textFace);
            badgeView.setText(badgeText);
            badgePillBg = new GradientDrawable();
            badgePillBg.setColor(lightFill ? 0x24000000 : 0x28FFFFFF);
            badgePillBg.setCornerRadius(Math.max(4f, size * .26f));
            badgeView.setBackground(badgePillBg);
            int bx = Math.max(5, Math.round(size * .26f));
            int by = Math.max(2, Math.round(size * .12f));
            badgeView.setPadding(bx, by, bx, by);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            lp.setMarginStart(margin);
            target.addView(badgeView, lp);
        }

        private void addStateLine(String line, float px, int ink, android.graphics.Typeface face) {
            sublabelView = new TextView(getContext());
            sublabelView.setIncludeFontPadding(type.custom);
            sublabelView.setSingleLine(true);
            sublabelView.setEllipsize(TextUtils.TruncateAt.END);
            sublabelView.setFontFeatureSettings("tnum");
            sublabelView.setTextSize(TypedValue.COMPLEX_UNIT_PX, px);
            sublabelView.setTextColor(ink);
            sublabelView.setTypeface(face);
            sublabelView.setText(line);
        }

        /** The line under the name and the value apart from it, with a change that waits for Home Assistant already in both. */
        private String[] stateText() {
            String state = chipState;
            String sub = row.get("sublabel") instanceof String ? (String) row.get("sublabel") : null;
            String level = hasMeter ? serverLevelText : null;
            boolean plain = ChipSpec.plainState(sub, level);
            if (optimisticDirty && optimisticValueText != null) {
                state = "on";
                level = optimisticValueText;
                if (plain || sub.startsWith("Closed")) sub = level;
            } else if (optimisticToggle && plain) {
                state = optimisticToggleState;
                sub = "off".equals(state) ? "Off" : level != null && !"Off".equals(level) ? level
                        : "mdi:fan".equals(optimisticPairIcon(currentIcon, true)) ? "Running" : "On";
                if (hasMeter) level = sub;
            }
            // A wide tile always keeps the value at its end, so its line is the state alone.
            return isTile ? new String[]{sub, level} : ChipSpec.stateText(state, sub, level, levelInCorner);
        }

        private void showState() {
            String[] text = stateText();
            if (sublabelView != null && text[0] != null && !text[0].contentEquals(sublabelView.getText())) sublabelView.setText(text[0]);
            if (levelBadge != null) showLevel(text[1]);
        }

        private void showLevel(String level) {
            levelBadge.setText(level);
            levelBadge.setVisibility(level == null ? GONE : VISIBLE);
        }

        private void addIndicatorView(Context context, LinearLayout target, String indicator, String chipState,
                int tintRgb, boolean lightSurface, int resolvedLabelColor, int resolvedIconTint,
                boolean hasMeter, Map<?, ?> meter, android.graphics.Typeface emphasized, int size, float textSize, int indMargin) {
            if ("toggle".equals(indicator)) {
                boolean on = "on".equals(chipState);
                int offTrack = lightSurface ? 0x2A000000 : 0x33FFFFFF;
                toggleBadge = new ToggleBadge(context, on, SurfaceStyle.withAlpha(tintRgb, tintAlpha), offTrack, 0xFFFFFFFF);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                        Math.max(24, Math.round(size * 1.48f)), Math.max(14, Math.round(size * .84f)));
                tlp.setMarginStart(indMargin);
                target.addView(toggleBadge, tlp);
            } else if ("action".equals(indicator)) {
                chevronBadge = new ChevronBadge(context, Style.scaleAlpha((resolvedLabelColor & 0xffffff) | 0x99000000, resolvedLabelColor >>> 24));
                int chevH = Math.max(12, Math.round(size * .74f));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(Math.round(chevH * .7f), chevH);
                clp.setMarginStart(indMargin);
                target.addView(chevronBadge, clp);
            } else if ("lock".equals(indicator)) {
                statusDotBadge = new StatusDotBadge(context, "on".equals(chipState), SurfaceStyle.withAlpha(tintRgb, tintAlpha));
                int dotSz = Math.max(12, Math.round(size * .70f));
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dotSz, dotSz);
                dlp.setMarginStart(indMargin);
                target.addView(statusDotBadge, dlp);
            } else if ("level".equals(indicator) && hasMeter && (isTile || levelInCorner)) {
                levelBadge = new TextView(context);
                levelBadge.setIncludeFontPadding(false);
                levelBadge.setSingleLine(true);
                levelBadge.setFontFeatureSettings("tnum");
                levelBadge.setTypeface(emphasized);
                levelBadge.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(11f, textSize * .80f));
                levelBadge.setTextColor("off".equals(chipState)
                        ? (Style.scaleAlpha((resolvedLabelColor & 0xffffff) | 0x80000000, resolvedLabelColor >>> 24))
                        : resolvedIconTint);
                showLevel(stateText()[1]);
                LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                llp.setMarginStart(indMargin);
                target.addView(levelBadge, llp);
            }
        }

        /** A picked chip ink RGB with the alpha of the colour it came from: the Look text colour or the chip colour. */
        private int ink(int rgb, int tintUsed, int lookTextRgb, int lookTextAlpha) {
            return SurfaceStyle.withAlpha(rgb, rgb == lookTextRgb && rgb != tintUsed ? lookTextAlpha : tintAlpha);
        }

        private int effectiveRestingOpacity(Map<String, Object> resolved) {
            int raw = (int) resolved.get("opacity");
            return (isCardTile && !explicitOpacity) ? Math.max(raw, 88) : raw;
        }

        private void setIconInk(int argb) {
            iconInk = argb;
            shape.setGraphInk(argb);
        }

        private int sublabelInk(int ink, int alpha) {
            return Style.scaleAlpha((ink & 0xffffff) | ((pictureFills ? TileMedia.SUBLABEL_ALPHA : alpha) << 24), ink >>> 24);
        }

        /** Sizes the picture in the icon's place for a tile this high, or for measuring that height when it is 0. */
        private void sizePicture(int height) {
            float room = hasGraph && !isTile ? height * TileMedia.GRAPH_TOP : height;
            int side = height > 0 ? TileMedia.side(variant, qbCompactRow, sculpted, iconSize, room) : pictureRoom;
            android.view.ViewGroup.LayoutParams at = pictureView.getLayoutParams();
            if (at == null || at.width == side && at.height == side) return;
            at.width = side;
            at.height = side;
            pictureView.setLayoutParams(at);
        }

        /** Moves the text of a square or control tile above its graph, as far as this much spare height allows. */
        private void liftText(int spare) {
            if (isTile) return;
            int over = Math.round(fittedHeight * (1f - TileMedia.GRAPH_TOP)) - restPaddingBottom;
            content.setPadding(content.getPaddingLeft(), content.getPaddingTop(), content.getPaddingRight(),
                    restPaddingBottom + Math.max(0, Math.min(spare, over)));
        }

        private void applyQuickControlInk(int inkColor) {
            currentQbInkColor = inkColor;
            if (pictureFills) inkColor = Color.WHITE;
            if (label != null) label.setTextColor(inkColor);
            if (sublabelView != null) sublabelView.setTextColor(sublabelInk(inkColor, qbCompactRow ? 0xcc : 0xd8));
            if (levelBadge != null) levelBadge.setTextColor(inkColor);
            if (badgeView != null) badgeView.setTextColor(inkColor);
            applyIconTint(inkColor);
        }

        private void applyIconTint(int tint) {
            setIconInk(tint);
            tintIcon(tint);
        }

        private void tintIcon(int tint) {
            if (iconView instanceof TextView) ((TextView) iconView).setTextColor(tint);
            else if (iconView instanceof android.widget.ImageView) ((android.widget.ImageView) iconView).setColorFilter(tint);
            else if (iconView instanceof Icons) ((Icons) iconView).setTint(tint);
        }

        private void animateQuickControlColors(int targetFill, int targetInk, boolean animate) {
            if (fillAnim != null) { fillAnim.cancel(); fillAnim = null; }
            int startFill = currentQbFillColor != 0 ? currentQbFillColor : qbFillColor;
            int startInk = currentQbInkColor != 0 ? currentQbInkColor : qbInkColor;
            qbFillColor = targetFill;
            qbInkColor = targetInk;
            if (badgePillBg != null) {
                boolean lightFill = !pictureFills && SurfaceStyle.isLight(targetFill & 0xffffff);
                badgePillBg.setColor(lightFill ? 0x24000000 : 0x28FFFFFF);
            }
            if (!animate || !android.animation.ValueAnimator.areAnimatorsEnabled()
                    || (startFill == targetFill && startInk == targetInk)) {
                currentQbFillColor = targetFill;
                shape.setColor(targetFill);
                applyQuickControlInk(targetInk);
                invalidate();
                return;
            }
            fillAnim = android.animation.ValueAnimator.ofFloat(0f, 1f);
            fillAnim.setDuration(110);
            fillAnim.setInterpolator(FLUID);
            fillAnim.addUpdateListener(a -> {
                float t = (float) a.getAnimatedValue();
                currentQbFillColor = blendArgb(startFill, targetFill, t);
                shape.setColor(currentQbFillColor);
                applyQuickControlInk(blendArgb(startInk, targetInk, t));
                invalidate();
            });
            fillAnim.start();
        }

        private void animateMeterFraction(float target, boolean animate) {
            float clamped = Math.max(0f, Math.min(1f, target));
            if (meterAnim != null) { meterAnim.cancel(); meterAnim = null; }
            if (!animate || !android.animation.ValueAnimator.areAnimatorsEnabled()
                    || Math.abs(clamped - meterFraction) < 0.002f) {
                meterFraction = clamped;
                invalidate();
                return;
            }
            meterAnim = android.animation.ValueAnimator.ofFloat(meterFraction, clamped);
            meterAnim.setDuration(90);
            meterAnim.setInterpolator(FLUID);
            meterAnim.addUpdateListener(a -> { meterFraction = (float) a.getAnimatedValue(); invalidate(); });
            meterAnim.start();
        }

        void setOptimisticMeter(float fraction, String formattedValue) {
            int prevLevel = currentMotifLevel().level;
            String prevVal = faceValueString();
            optimisticDirty = true;
            optimisticTargetFraction = Math.max(0f, Math.min(1f, fraction));
            optimisticValueText = formattedValue;
            if ("off".equals(chipState) && fraction > 0f && !optimisticToggle) {
                optimisticToggleFromMeter = true;
                setOptimisticToggleInternal(true, false);
                optimisticValueText = formattedValue;
            }
            animateMeterFraction(optimisticTargetFraction, true);
            syncMotifSurface(visual, optimisticToggle ? optimisticToggleState : chipState);
            showState();
            onValueOrLevelChanged(prevLevel, currentMotifLevel().level, prevVal, faceValueString());
        }

        void restoreMeter() {
            if (!optimisticDirty) return;
            int prevLevel = currentMotifLevel().level;
            String prevVal = faceValueString();
            optimisticDirty = false;
            optimisticValueText = null;
            if (optimisticToggleFromMeter) {
                optimisticToggleFromMeter = false;
                restoreOptimisticToggleInternal(false);
            }
            animateMeterFraction(serverMeterFraction, true);
            syncMotifSurface(visual, optimisticToggle ? optimisticToggleState : chipState);
            showState();
            onValueOrLevelChanged(prevLevel, currentMotifLevel().level, prevVal, faceValueString());
        }

        Boolean optimisticToggleOn() {
            return optimisticToggle ? "on".equals(optimisticToggleState) : null;
        }

        private static String optimisticPairIcon(String icon, boolean nextOn) {
            if (icon == null) return null;
            if ("mdi:lightbulb-outline".equals(icon) || "mdi:lightbulb".equals(icon)) {
                return nextOn ? "mdi:lightbulb" : "mdi:lightbulb-outline";
            }
            if ("mdi:toggle-switch-off-outline".equals(icon) || "mdi:toggle-switch".equals(icon)) {
                return nextOn ? "mdi:toggle-switch" : "mdi:toggle-switch-off-outline";
            }
            if ("mdi:fan-off".equals(icon) || "mdi:fan".equals(icon)) {
                return nextOn ? "mdi:fan" : "mdi:fan-off";
            }
            return icon;
        }

        void setOptimisticToggle(boolean nextOn) {
            setOptimisticToggleInternal(nextOn, true);
        }

        private void setOptimisticToggleInternal(boolean nextOn, boolean notifyMotion) {
            int prevLevel = currentMotifLevel().level;
            String prevVal = faceValueString();
            String nextState = nextOn ? "on" : "off";
            if (!optimisticDirty) optimisticToggleFromMeter = false;
            optimisticToggle = true;
            optimisticToggleState = nextState;
            optimisticTintRgb = nextOn
                    ? (lastOnTintRgb != 0 ? lastOnTintRgb : (currentIcon != null && currentIcon.contains("light") ? 0xFFB74D : 0x4FC3F7))
                    : 0x94A3B8;
            String optIcon = optimisticPairIcon(currentIcon, nextOn);
            if (optIcon != null && Mdi.known(optIcon) && iconView instanceof TextView) {
                ((TextView) iconView).setText(Mdi.glyph(optIcon));
            }
            applyVisualState(nextState, optimisticTintRgb, onColorHex, true);
            showState();
            if (hasMeter) {
                optimisticValueText = !nextOn ? "Off"
                        : (serverLevelText != null && !"Off".equals(serverLevelText) ? serverLevelText : "On");
            } else {
                String baseSub = row.get("sublabel") instanceof String ? (String) row.get("sublabel") : null;
                if (baseSub == null || baseSub.isEmpty() || "On".equalsIgnoreCase(baseSub)
                        || "Off".equalsIgnoreCase(baseSub) || "Running".equalsIgnoreCase(baseSub)) {
                    optimisticValueText = nextOn ? ("mdi:fan".equals(optIcon) ? "Running" : "On") : "Off";
                } else {
                    optimisticValueText = null;
                }
            }
            if (notifyMotion) {
                onValueOrLevelChanged(prevLevel, currentMotifLevel().level, prevVal, faceValueString());
            }
        }

        void restoreOptimisticToggle() {
            restoreOptimisticToggleInternal(true);
        }

        private void restoreOptimisticToggleInternal(boolean notifyMotion) {
            if (!optimisticToggle) return;
            int prevLevel = currentMotifLevel().level;
            String prevVal = faceValueString();
            optimisticToggle = false;
            optimisticToggleState = null;
            if (!optimisticDirty) optimisticValueText = null;
            if (currentIcon != null && Mdi.known(currentIcon) && iconView instanceof TextView) {
                ((TextView) iconView).setText(Mdi.glyph(currentIcon));
            }
            applyVisualState(chipState, tintRgb, onColorHex, true);
            showState();
            if (notifyMotion) {
                onValueOrLevelChanged(prevLevel, currentMotifLevel().level, prevVal, faceValueString());
            }
        }

        private void applyVisualState(String displayedState, int displayedTintRgb, String displayedOnColor, boolean animate) {
            Map<String, Object> resolved = visual;
            Map<String, Object> overrides = Settings.object(row.getOrDefault("style", Json.fields()), "style");
            shape.setPictureOff("off".equals(ChipSpec.fillState(row, displayedState)));
            String focusRing = SurfaceStyle.hudFocusRing(resolved.get("focus_ring"));
            activeFocusRing = focusRing;
            if (resolved.get("chip_focus_border_color") instanceof String) {
                focusBorderArgb = Color.parseColor((String) resolved.get("chip_focus_border_color"));
            }
            if (isQuickControl) {
                boolean lit = "on".equals(ChipSpec.fillState(row, displayedState));
                boolean overflowTile = "~more".equals(id);
                boolean passiveOff = displayedState == null && ("status".equals(row.get("kind")) || overflowTile);
                boolean unavailable = displayedState == null && row.get("button") == null && !passiveOff;
                int[] qbColors = SurfaceStyle.quickControlTileColors(lit, unavailable, displayedOnColor, displayedTintRgb, tintAlpha, themedLook, resolved);
                qbFocusRingColor = SurfaceStyle.quickControlFocusRing(qbColors[0], dockBgRgb, themedLook, resolved);
                animateQuickControlColors(qbColors[0], qbColors[1], animate);
                if (focused) {
                    shape.setStroke(SurfaceStyle.focusStrokePx(focusRing, screenHeight, Math.max(3, Math.round(.0036f * screenHeight))), qbFocusRingColor);
                }
                syncMotifSurface(resolved, displayedState);
                return;
            }
            int chipBaseRgb = Color.parseColor((String) resolved.get("background")) & 0xffffff;
            int chipOpacity = effectiveRestingOpacity(resolved);
            int lookTextRgb = Color.parseColor((String) resolved.get("text_color")) & 0xffffff;
            int lookTextAlpha = Style.alpha((String) resolved.get("text_color"));
            boolean lightSurface = !pictureFills && SurfaceStyle.isLight(chipBaseRgb);
            boolean fills = focused && focusFills();
            if (!fills) {
                String savedState = chipState;
                int savedTint = tintRgb;
                chipState = displayedState;
                tintRgb = displayedTintRgb;
                applyRestingSurface(resolved, screenHeight);
                chipState = savedState;
                tintRgb = savedTint;
                content.setAlpha(!focused && "off".equals(displayedState) ? (isCardTile ? .86f : .78f) : 1f);
                if (focused) strokeFocus(resolved, focusRing);
            }
            if (toggleBadge != null) {
                toggleBadge.setActive("on".equals(displayedState), SurfaceStyle.withAlpha(displayedTintRgb, tintAlpha), animate);
            }
            if (statusDotBadge != null) {
                statusDotBadge.setState("on".equals(displayedState), SurfaceStyle.withAlpha(displayedTintRgb, tintAlpha));
            }
            if (iconBadgeBg != null) {
                iconBadgeBg.setColor(iconPlate(displayedState, displayedTintRgb, lightSurface));
            }
            if (!overrides.containsKey("icon_color") && resolved.get("icon_color") == null) {
                int resolvedIconTint = pictureFills ? Color.WHITE
                        : ink(SurfaceStyle.chipIconColor(chipBaseRgb, chipOpacity, displayedTintRgb, lookTextRgb), displayedTintRgb, lookTextRgb, lookTextAlpha);
                if (fills) {
                    // The focus fill sets the ink of a symbol and a graph; this one is for when the focus leaves.
                    restingIconInk = resolvedIconTint;
                    restingGraphInk = resolvedIconTint;
                    if (!(iconView instanceof TextView)) tintIcon(resolvedIconTint);
                } else applyIconTint(resolvedIconTint);
            }
            if (levelBadge != null && !fills) {
                int restLabelColor = pictureFills ? Color.WHITE : overrides.containsKey("text_color")
                        ? Color.parseColor((String) overrides.get("text_color"))
                        : isCardTile
                                ? (SurfaceStyle.withAlpha(SurfaceStyle.cardTileTextColor(chipBaseRgb, lookTextRgb), lookTextAlpha))
                                : (ink(SurfaceStyle.chipTextColor(chipBaseRgb, chipOpacity, displayedTintRgb, lookTextRgb), displayedTintRgb, lookTextRgb, lookTextAlpha));
                int iconTint = pictureFills ? Color.WHITE
                        : ink(SurfaceStyle.chipIconColor(chipBaseRgb, chipOpacity, displayedTintRgb, lookTextRgb), displayedTintRgb, lookTextRgb, lookTextAlpha);
                levelBadge.setTextColor("off".equals(displayedState) ? (Style.scaleAlpha((restLabelColor & 0xffffff) | 0x80000000, restLabelColor >>> 24)) : iconTint);
            }
            syncMotifSurface(resolved, displayedState);
            invalidate();
        }

        // The style map can be identical while a downloaded face has replaced the fallback. A sculpted Look needs two files.
        private boolean fontCurrent() {
            return !type.watchFont() || fontChanges == Fonts.changes();
        }

        boolean canUpdateInPlace(Map<String, Object> nextRow, Map<String, Object> nextVisual, long nextStarted,
                int h, boolean nextHorizontalBar, boolean nextThemedLook, int nextDockBgRgb) {
            if (screenHeight != h || horizontalBar != nextHorizontalBar || themedLook != nextThemedLook
                    || dockBgRgb != nextDockBgRgb) return false;
            if (started != nextStarted) return false;
            if (!visual.equals(nextVisual) || !fontCurrent()) return false;
            Object oldStyle = row.get("style");
            Object newStyle = nextRow.get("style");
            if (!java.util.Objects.equals(oldStyle, newStyle)) return false;
            String nextVariant = nextRow.get("variant") instanceof String ? (String) nextRow.get("variant") : "chip";
            if (!variant.equals(nextVariant)) return false;
            String nextIndicator = nextRow.get("indicator") instanceof String ? (String) nextRow.get("indicator") : "none";
            if (!indicator.equals(nextIndicator)) return false;
            String nextTileSize = nextRow.get("tile_size") instanceof String ? (String) nextRow.get("tile_size") : "auto";
            if (!tileSize.equals(nextTileSize)) return false;
            String nextBadge = nextRow.get("badge") instanceof String ? (String) nextRow.get("badge") : null;
            if ((badgeText != null && !badgeText.isEmpty()) != (nextBadge != null && !nextBadge.isEmpty())) return false;
            if (!java.util.Objects.equals(row.get("picture"), nextRow.get("picture")) || !pictureCurrent()) return false;
            if (row.get("graph") instanceof Map != nextRow.get("graph") instanceof Map) return false;
            boolean nextHasMeter = nextRow.get("meter") instanceof Map;
            if (hasMeter != nextHasMeter) return false;
            Object nextCd = nextRow.get("countdown_until");
            Long nextCountdown = nextCd instanceof Number ? ((Number) nextCd).longValue() : null;
            if (!java.util.Objects.equals(countdownUntil, nextCountdown)) return false;
            String curCdFmt = countdownFormat != null ? countdownFormat : "auto";
            String nextCdFmt = nextRow.get("countdown_format") instanceof String ? (String) nextRow.get("countdown_format") : "auto";
            if (!curCdFmt.equals(nextCdFmt)) return false;
            String nextIcon = nextRow.get("icon") instanceof String ? (String) nextRow.get("icon") : null;
            if (!java.util.Objects.equals(currentIcon, nextIcon)) {
                if (!(Mdi.known(currentIcon) && Mdi.known(nextIcon) && iconView instanceof TextView)) return false;
            }
            String nextText = nextRow.get("text") instanceof String ? (String) nextRow.get("text") : "";
            if (!isCardTile && !rawText.equals(nextText)) return false;
            if (isCardTile && !isIcon && (label == null) != nextText.isEmpty()) return false;
            String nextSub = nextRow.get("sublabel") instanceof String ? (String) nextRow.get("sublabel") : null;
            boolean nextHasSub = nextSub != null && !nextSub.isEmpty();
            if (isCardTile && !isIcon && (sublabelView != null) != (nextHasSub || hasMeter && !isTile)) return false;
            return true;
        }

        void applyInPlace(Map<String, Object> nextRow, Map<String, Object> nextVisual, int nextDockBgRgb) {
            if (!optimisticDirty && !optimisticToggle && this.row.equals(nextRow) && this.visual.equals(nextVisual)) return;
            int prevLevel = currentMotifLevel().level;
            String prevVal = faceValueString();
            if (hasGraph && !row.get("graph").equals(nextRow.get("graph"))) {
                shape.setGraph((List<?>) ((Map<?, ?>) nextRow.get("graph")).get("points"), TileMedia.lineWidth(screenHeight));
            }
            this.row.clear();
            this.row.putAll(nextRow);
            String color = (String) nextRow.get("color");
            int nextTint = Color.parseColor(color);
            tintRgb = nextTint & 0xffffff;
            tintAlpha = nextTint >>> 24;
            configureSurface(nextVisual, nextTint);
            Object rawState = nextRow.get("state");
            String nextServerState = rawState instanceof String ? (String) rawState : null;
            if ("on".equals(nextServerState) || tintRgb != 0x94A3B8) lastOnTintRgb = tintRgb;
            onColorHex = nextRow.get("on_color") instanceof String ? (String) nextRow.get("on_color") : null;
            badgeText = nextRow.get("badge") instanceof String ? (String) nextRow.get("badge") : null;
            if (badgeView != null && badgeText != null) badgeView.setText(badgeText);

            // Reconcile optimistic toggle: clear once server confirms, or keep showing optimistic state while in flight.
            if (optimisticToggle) {
                if (java.util.Objects.equals(nextServerState, optimisticToggleState)) {
                    optimisticToggle = false;
                    optimisticToggleFromMeter = false;
                    optimisticToggleState = null;
                    if (!optimisticDirty) optimisticValueText = null;
                }
            }
            chipState = nextServerState;
            String displayedState = optimisticToggle ? optimisticToggleState : chipState;
            int displayedTintRgb = optimisticToggle ? optimisticTintRgb : tintRgb;

            String nextIcon = nextRow.get("icon") instanceof String ? (String) nextRow.get("icon") : null;
            currentIcon = nextIcon;
            String displayedIcon = optimisticToggle ? optimisticPairIcon(nextIcon, "on".equals(optimisticToggleState)) : nextIcon;
            if (displayedIcon != null && Mdi.known(displayedIcon) && iconView instanceof TextView) {
                ((TextView) iconView).setText(Mdi.glyph(displayedIcon));
            }
            String nextText = nextRow.get("text") instanceof String ? (String) nextRow.get("text") : "";
            rawText = nextText;
            if (label != null) {
                String rendered = ChipSpec.displayText(rawText, countdownUntil, countdownFormat, System.currentTimeMillis() / 1000L);
                if (isIcon) rendered = Typography.initials(rendered);
                if (!rendered.contentEquals(label.getText())) label.setText(rendered);
            }
            String sub = nextRow.get("sublabel") instanceof String ? (String) nextRow.get("sublabel") : null;
            if (hasMeter) {
                Map<?, ?> meter = (Map<?, ?>) nextRow.get("meter");
                double mVal = meter.get("value") instanceof Number ? ((Number) meter.get("value")).doubleValue() : 0d;
                String mUnit = meter.get("unit") instanceof String ? (String) meter.get("unit") : "";
                float nextFrac = ChipSpec.meterFraction(meter, mVal);
                serverMeterFraction = nextFrac;
                serverLevelText = ChipSpec.levelText(chipState, sub, mVal, mUnit);
                String mCol = meter.get("color") instanceof String ? (String) meter.get("color") : color;
                boolean ownMeterColor = Style.validColor(mCol);
                meterAccentRgb = ownMeterColor ? (Color.parseColor(mCol) & 0xffffff) : tintRgb;
                meterAlpha = ownMeterColor ? Style.alpha(mCol) : tintAlpha;
                if (optimisticDirty) {
                    if (Math.abs(nextFrac - optimisticTargetFraction) <= 0.025f) {
                        optimisticDirty = false;
                        optimisticToggleFromMeter = false;
                        if (!optimisticToggle) optimisticValueText = null;
                        animateMeterFraction(serverMeterFraction, true);
                        syncMotifSurface(visual, displayedState);
                    }
                } else {
                    if (!optimisticToggle) optimisticValueText = null;
                    animateMeterFraction(serverMeterFraction, true);
                    syncMotifSurface(visual, displayedState);
                }
            } else if (!optimisticToggle) {
                optimisticValueText = null;
            }

            showState();
            applyVisualState(displayedState, displayedTintRgb, onColorHex, true);
            onValueOrLevelChanged(prevLevel, currentMotifLevel().level, prevVal, faceValueString());

            String nextAnim = nextRow.get("icon_animation") instanceof String ? (String) nextRow.get("icon_animation") : "none";
            if (!nextAnim.equals(iconAnimation)) {
                iconAnimation = nextAnim;
                if (isAttachedToWindow()) startIconAnim();
            }
            if (focused && nextRow.get("button") instanceof Map) {
                setContentDescription(nextRow.get("text") + ", " + ((Map<?,?>) nextRow.get("button")).get("label") + ", OK");
            }
        }

        boolean hasCountdown() { return countdownUntil != null && label != null; }

        boolean tickCountdown(long nowEpochSec) {
            if (countdownUntil == null || label == null) return false;
            String next = ChipSpec.displayText(rawText, countdownUntil, countdownFormat, nowEpochSec);
            if (isIcon) next = Typography.initials(next);
            if (next.contentEquals(label.getText())) return false;
            label.setText(next);
            if (isCardTile) return false;
            content.measure(0, 0);
            int rawW = content.getMeasuredWidth();
            int w = maxPillWidth > 0 ? Math.min(rawW, maxPillWidth) : rawW;
            content.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), 0);
            int h = pictureView != null ? fittedHeight : content.getMeasuredHeight();
            if (w != fittedWidth || h != fittedHeight) {
                fittedWidth = w;
                fittedHeight = h;
                shape.setCornerRadius(fixedRadius >= 0 ? fixedRadius : h / 2f);
                if ("radial".equals(surfaceMode)) shape.setGradientRadius(Math.max(1f, Math.max(w, h) * .95f));
                content.setLayoutParams(new FrameLayout.LayoutParams(w, h));
                android.view.ViewGroup.LayoutParams lp = getLayoutParams();
                if (lp != null) {
                    lp.width = w + padL + padR;
                    lp.height = h + padT + padB;
                    setLayoutParams(lp);
                }
                setPivotX(padL + w / 2f);
                setPivotY(padT + h / 2f);
                return true;
            }
            return false;
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            startIconAnim();
        }

        @Override protected void onDetachedFromWindow() {
            stopIconAnim();
            cancelMotifAnimations();
            if (fillAnim != null) { fillAnim.cancel(); fillAnim = null; }
            if (meterAnim != null) { meterAnim.cancel(); meterAnim = null; }
            super.onDetachedFromWindow();
        }

        private void startIconAnim() {
            stopIconAnim();
            if (iconView == null || pictureView != null || "none".equals(iconAnimation) || !android.animation.ValueAnimator.areAnimatorsEnabled()) return;
            if ("spin".equals(iconAnimation)) {
                float speed = hasMeter ? Math.max(0.15f, meterFraction) : 0.55f;
                long revMs = Math.max(500L, Math.round(1800f - 1150f * speed));
                android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, 360f);
                anim.setDuration(revMs);
                anim.setRepeatCount(android.animation.ValueAnimator.INFINITE);
                anim.setInterpolator(new android.view.animation.LinearInterpolator());
                anim.addUpdateListener(a -> iconView.setRotation((float) a.getAnimatedValue()));
                anim.setCurrentPlayTime(SystemClock.uptimeMillis() % revMs);
                anim.start();
                iconAnim = anim;
            } else if ("pulse".equals(iconAnimation)) {
                long halfMs = 1400L;
                android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, 1f);
                anim.setDuration(halfMs);
                anim.setRepeatCount(android.animation.ValueAnimator.INFINITE);
                anim.setRepeatMode(android.animation.ValueAnimator.REVERSE);
                anim.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
                anim.addUpdateListener(a -> {
                    float t = (float) a.getAnimatedValue();
                    float s = 1f + .09f * t;
                    iconView.setScaleX(s);
                    iconView.setScaleY(s);
                    iconView.setAlpha(1f - .20f * t);
                });
                anim.setCurrentPlayTime(SystemClock.uptimeMillis() % (halfMs * 2L));
                anim.start();
                iconAnim = anim;
            }
        }

        private void stopIconAnim() {
            if (iconAnim != null) {
                iconAnim.cancel();
                iconAnim = null;
            }
            if (iconView != null) {
                iconView.setRotation(0f);
                iconView.setScaleX(1f);
                iconView.setScaleY(1f);
                iconView.setAlpha(1f);
            }
        }

        int quickControlMinHeight() {
            return ChipLayout.slotMinHeight(
                    isSquare, isQuickControl, tileSize, badgeText != null && !badgeText.isEmpty(), hasMeter, screenHeight);
        }

        private LookMotif.LiveLevel motifLevelForState(String displayedState) {
            displayedState = ChipSpec.fillState(row, displayedState);
            if ("off".equals(displayedState)) {
                return new LookMotif.LiveLevel(0, true, false, hasMeter);
            }
            if (hasMeter) {
                float frac = optimisticDirty ? optimisticTargetFraction : serverMeterFraction;
                return new LookMotif.LiveLevel(Math.round(frac * 100f), true, false);
            }
            return LookMotif.LiveLevel.fromMeterOrState(null, null, null, displayedState);
        }

        LookMotif.LiveLevel currentMotifLevel() {
            return motifLevelForState(optimisticToggle ? optimisticToggleState : chipState);
        }

        String currentMotifAccent() {
            if (onColorHex != null && Style.validColor(onColorHex)) return onColorHex;
            return LookMotif.rgbHex(tintRgb);
        }

        void cancelMotifAnimations() {
            cancelTileAnim();
            cancelStatusPulse();
            clearLouverTransition();
            cancelSplitFlapAnim();
        }

        private void cancelTileAnim() {
            if (motifAnim != null) {
                motifAnim.removeAllListeners();
                motifAnim.removeAllUpdateListeners();
                motifAnim.cancel();
                motifAnim = null;
            }
            activeTilePose = null;
            stereoChipVisualNeedleDeg = Float.NaN;
            shape.setMotifPartPose(null);
        }

        private void cancelStatusPulse() {
            if (statusPulseAnim != null) {
                statusPulseAnim.removeAllListeners();
                statusPulseAnim.removeAllUpdateListeners();
                statusPulseAnim.cancel();
                statusPulseAnim = null;
            }
            statusPulseScale = 1f;
        }

        private void cancelSplitFlapAnim() {
            if (splitFlapAnim != null) {
                splitFlapAnim.removeAllListeners();
                splitFlapAnim.removeAllUpdateListeners();
                splitFlapAnim.cancel();
                splitFlapAnim = null;
            }
            splitFlapChanged = null;
            splitFlapElapsedMs = -1L;
        }

        void clearLouverTransition() {
            if (louverAnim != null) {
                louverAnim.removeAllListeners();
                louverAnim.removeAllUpdateListeners();
                louverAnim.cancel();
                louverAnim = null;
            }
            louverVisualOffsetY = 0f;
            louverVisualHeight = 0f;
            invalidate();
        }

        void startLouverTransition(LookMotif.LouverSlatTransition tr, int durMs) {
            clearLouverTransition();
            if (tr == null || durMs <= 0 || !tr.needsAnimation()) return;
            android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(durMs);
            anim.setInterpolator(new android.view.animation.LinearInterpolator());
            anim.addUpdateListener(a -> {
                float rawT = (float) a.getAnimatedValue();
                louverVisualOffsetY = tr.offsetYAt(rawT);
                louverVisualHeight = tr.heightAt(rawT);
                invalidate();
                if (getParent() instanceof View) ((View) getParent()).invalidate();
            });
            anim.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator animation) {
                    if (louverAnim == animation) {
                        louverAnim = null;
                        louverVisualOffsetY = 0f;
                        louverVisualHeight = 0f;
                        invalidate();
                        if (getParent() instanceof View) ((View) getParent()).invalidate();
                    }
                }
            });
            louverAnim = anim;
            louverVisualOffsetY = tr.offsetYAt(0f);
            louverVisualHeight = tr.heightAt(0f);
            anim.start();
            invalidate();
        }

        void seedMotifBaseline() {
            lastSplitFlapValue = faceValueString();
            splitFlapChanged = null;
            splitFlapElapsedMs = -1L;
        }

        void seedDeparturesValue(String prevVal, boolean animateIfChanged) {
            String cur = faceValueString();
            lastSplitFlapValue = cur;
            splitFlapChanged = null;
            splitFlapElapsedMs = -1L;
            if (animateIfChanged && prevVal != null && !prevVal.equalsIgnoreCase(cur)) {
                startSplitFlap(prevVal, cur);
            }
        }

        private void startSplitFlap(String prevVal, String nextVal) {
            cancelSplitFlapAnim();
            lastSplitFlapValue = nextVal;
            boolean reduced = !android.animation.ValueAnimator.areAnimatorsEnabled();
            if (!LookMotif.resolveMotion(visual, reduced)) return;
            boolean[] diff = LookMotif.splitFlapDiffRightAligned(prevVal, nextVal);
            int totalMs = LookMotif.splitFlapTotalDurationMs(diff);
            if (totalMs <= 0) return;
            splitFlapChanged = diff;
            splitFlapElapsedMs = 0L;
            android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, (float) totalMs);
            anim.setDuration(totalMs);
            anim.setInterpolator(new android.view.animation.LinearInterpolator());
            anim.addUpdateListener(a -> {
                splitFlapElapsedMs = Math.round((float) a.getAnimatedValue());
                invalidate();
            });
            anim.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator animation) {
                    if (splitFlapAnim == animation) {
                        splitFlapAnim = null;
                        splitFlapChanged = null;
                        splitFlapElapsedMs = -1L;
                        invalidate();
                    }
                }
            });
            splitFlapAnim = anim;
            anim.start();
            invalidate();
        }

        private void startTileMotion(boolean focusMoved, boolean valueChanged) {
            if (!isAttachedToWindow() || !isLaidOut() || !LookMotif.isActive(visual)) return;
            boolean reduced = !android.animation.ValueAnimator.areAnimatorsEnabled();
            int durMs = LookMotif.tileMotionDurationMs(visual, reduced, focusMoved, valueChanged);
            if (durMs <= 0) return;
            cancelTileAnim();
            final String motif = LookMotif.motifOf(visual);
            final int idx = slotIndex;
            android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(durMs);
            anim.setInterpolator(new android.view.animation.LinearInterpolator());
            anim.addUpdateListener(a -> {
                float rawT = (float) a.getAnimatedValue();
                activeTilePose = LookMotif.evaluateTileMotion(motif, idx, rawT);
                shape.setMotifPartPose(activeTilePose.part != null ? activeTilePose : null);
                invalidate();
                if (getParent() instanceof View) ((View) getParent()).invalidate();
            });
            anim.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator animation) {
                    if (motifAnim == animation) {
                        motifAnim = null;
                        activeTilePose = null;
                        shape.setMotifPartPose(null);
                        invalidate();
                        if (getParent() instanceof View) ((View) getParent()).invalidate();
                    }
                }
            });
            motifAnim = anim;
            activeTilePose = LookMotif.evaluateTileMotion(motif, idx, 0f);
            shape.setMotifPartPose(activeTilePose.part != null ? activeTilePose : null);
            anim.start();
            invalidate();
        }

        private void startStatusPulse(int durMs) {
            cancelStatusPulse();
            android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(durMs);
            anim.setInterpolator(new android.view.animation.LinearInterpolator());
            anim.addUpdateListener(a -> {
                statusPulseScale = LookMotif.evaluateStatusChipPulseScale((float) a.getAnimatedValue());
                invalidate();
                if (getParent() instanceof View) ((View) getParent()).invalidate();
            });
            anim.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator animation) {
                    if (statusPulseAnim == animation) {
                        statusPulseAnim = null;
                        statusPulseScale = 1f;
                        invalidate();
                        if (getParent() instanceof View) ((View) getParent()).invalidate();
                    }
                }
            });
            statusPulseAnim = anim;
            statusPulseScale = LookMotif.evaluateStatusChipPulseScale(0f);
            anim.start();
            invalidate();
        }

        private void startStatusChipPartMotion(String motif, int durMs, int prevLevel, int nextLevel) {
            final float startNeedle = Float.isNaN(stereoChipVisualNeedleDeg)
                    ? LookMotif.vuNeedleAngleDeg(prevLevel) : stereoChipVisualNeedleDeg;
            final float targetNeedle = LookMotif.vuNeedleAngleDeg(nextLevel);
            final float paramA;
            if ("stereo".equals(motif)) {
                float delta = startNeedle - targetNeedle;
                if (Math.abs(delta) <= 0.05f) return;
                paramA = delta;
            } else if ("aperture".equals(motif)) {
                paramA = nextLevel < prevLevel ? 13f : -13f;
            } else {
                paramA = 0f;
            }
            cancelTileAnim();
            android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(durMs);
            anim.setInterpolator(new android.view.animation.LinearInterpolator());
            anim.addUpdateListener(a -> {
                float rawT = (float) a.getAnimatedValue();
                activeTilePose = LookMotif.evaluateHeroMotion(motif, rawT, paramA, 0f);
                if ("stereo".equals(motif)) {
                    stereoChipVisualNeedleDeg = targetNeedle + activeTilePose.rotationDeg;
                }
                shape.setMotifPartPose(activeTilePose.part != null ? activeTilePose : null);
                invalidate();
            });
            anim.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator animation) {
                    if (motifAnim == animation) {
                        motifAnim = null;
                        activeTilePose = null;
                        stereoChipVisualNeedleDeg = Float.NaN;
                        shape.setMotifPartPose(null);
                        invalidate();
                    }
                }
            });
            motifAnim = anim;
            activeTilePose = LookMotif.evaluateHeroMotion(motif, 0f, paramA, 0f);
            if ("stereo".equals(motif)) stereoChipVisualNeedleDeg = startNeedle;
            shape.setMotifPartPose(activeTilePose.part != null ? activeTilePose : null);
            anim.start();
            invalidate();
        }

        private void onValueOrLevelChanged(int prevLevel, int nextLevel, String prevVal, String nextVal) {
            boolean levelChanged = prevLevel != nextLevel;
            boolean valueChanged = !java.util.Objects.equals(prevVal, nextVal);
            if (!levelChanged && !valueChanged) return;
            if (!isAttachedToWindow() || !isLaidOut() || !LookMotif.isActive(visual)) return;
            boolean reduced = !android.animation.ValueAnimator.areAnimatorsEnabled();
            String motif = LookMotif.motifOf(visual);
            if ("departures".equals(motif) && valueChanged) {
                startSplitFlap(prevVal, nextVal);
            }
            if ("status".equals(faceLayout) || (!isQuickControl && row.get("button") == null)) {
                int pulseMs = LookMotif.statusChipPulseDurationMs(visual, reduced);
                if (pulseMs > 0) startStatusPulse(pulseMs);
                int partMs = LookMotif.statusChipPartDurationMs(visual, reduced, levelChanged, valueChanged);
                if (partMs > 0) startStatusChipPartMotion(motif, partMs, prevLevel, nextLevel);
                return;
            }
            if (isQuickControl && focused) {
                startTileMotion(false, true);
            }
        }

        private void syncMotifSurface(Map<String, Object> resolved, String displayedState) {
            Map<String, Object> overrides = Settings.object(row.getOrDefault("style", Json.fields()), "style");
            artwork = null;
            // Only the matching face reserves room for the illustration. A compact
            // action, badge or per-chip override keeps its normal label and shape.
            boolean illustrated = isQuickControl || (!focused && isMotifStatus()
                    && !overrides.containsKey("text_color") && !overrides.containsKey("icon_color")
                    && TextUtils.isEmpty(badgeText));
            if (illustrated && LookMotif.isActive(resolved)
                    && (!overrides.containsKey("background") || LookMotif.sharesPanelPalette(row, overrides))) {
                LookMotif.LiveLevel lv = motifLevelForState(displayedState);
                String accHex = currentMotifAccent();
                if (isQuickControl) shape.configureMotifTile(resolved, accHex, slotIndex, focused, lv);
                else shape.configureMotifChip(resolved, accHex, lv);
            } else {
                shape.clearMotif();
            }
        }

        private void configureSurface(Map<String,Object> resolved, int accent) {
            int base = Color.parseColor((String) resolved.get("background"));
            int opacity = isQuickControl ? 100 : effectiveRestingOpacity(resolved);
            shape.configure(resolved, screenHeight, accent, base, Math.round(255 * opacity / 100f));
        }

        private void applyRestingSurface(Map<String, Object> resolved, int h) {
            if (isQuickControl) {
                shape.setColor(qbFillColor);
                shape.setStroke(0, Color.TRANSPARENT);
                return;
            }
            int chipBaseRgb = Color.parseColor((String) resolved.get("background")) & 0xffffff;
            int chipOpacity = effectiveRestingOpacity(resolved);
            if ("on".equals(chipState)) {
                boolean light = SurfaceStyle.isLight(chipBaseRgb);
                int activeRgb = SurfaceStyle.mixRgb(chipBaseRgb, SurfaceStyle.over(chipBaseRgb, tintRgb, tintAlpha), isCardTile ? (light ? 0.14f : 0.20f) : (light ? 0.18f : 0.28f));
                int activeAlpha = Math.round(255 * Math.min(100, Math.max(chipOpacity, isCardTile ? 92 : 82)) / 100f);
                shape.setChipStateFill(SurfaceStyle.withAlpha(activeRgb, activeAlpha), false);
                int strokeRgb = light ? SurfaceStyle.mixRgb(tintRgb, 0x000000, .28f) : tintRgb;
                shape.setStroke(Math.max(1, Math.round(.0016f * h)), Style.scaleAlpha(SurfaceStyle.withAlpha(strokeRgb, isCardTile ? 190 : 215), tintAlpha));
                return;
            }
            int[] chipFills = SurfaceStyle.fillColors(chipBaseRgb, chipOpacity, SurfaceStyle.over(chipBaseRgb, tintRgb, tintAlpha),
                    (String) resolved.get("surface"), (String) resolved.get("blur"), false);
            shape.restoreChipDetails();
            CardView.applyFill(shape, SurfaceStyle.withStops(chipFills, resolved.get("gradient_stops")), (String) resolved.get("surface"),
                    fittedWidth > 0 ? fittedWidth : h * .18f, fittedHeight > 0 ? fittedHeight : h * .04f);
            String border = (String) resolved.get("border");
            if (!"none".equals(border)) {
                float factor = "thin".equals(border) ? .001f : "medium".equals(border) ? .002f : .0035f;
                shape.setStroke(Math.max(1, Math.round(factor * h)), Color.parseColor((String) resolved.get("border_color")));
            } else if (isCardTile) {
                boolean light = SurfaceStyle.isLight(chipBaseRgb);
                shape.setStroke(1, light ? 0x24000000 : 0x24FFFFFF);
            } else if (!"none".equals(resolved.get("blur"))) {
                int rim = SurfaceStyle.frostRim(chipBaseRgb, chipOpacity, (String) resolved.get("blur"));
                shape.setStroke(rim != 0 ? 1 : 0, rim);
            } else {
                shape.setStroke(0, Color.TRANSPARENT);
            }
        }

        private boolean focused;
        /** The plate behind a tile's icon. On a picture it is as neutral as the icon. */
        private int iconPlate(String state, int tint, boolean light) {
            if (pictureFills) return 0x22FFFFFF;
            boolean lit = "on".equals(state) || (state == null && !"status".equals(row.get("kind")));
            return lit ? Style.scaleAlpha(SurfaceStyle.withAlpha(tint, light ? 44 : 58), tintAlpha)
                    : SurfaceStyle.withAlpha(light ? 0x000000 : 0xFFFFFF, light ? 18 : 22);
        }

        private boolean focusFills() { return !pictureFills && Boolean.TRUE.equals(visual.get(FOCUS_FILL)); }

        private void strokeFocus(Map<String, Object> resolved, String focusRing) {
            String border = (String)resolved.get("border");
            int stroke = "none".equals(border) ? 0 : Math.max(1,Math.round(screenHeight * ("thin".equals(border)
                    ? .001f : "medium".equals(border) ? .002f : .0035f)));
            int base = Math.max(stroke, Math.max(2, Math.round(.0022f * screenHeight)));
            shape.setStroke(SurfaceStyle.focusStrokePx(focusRing, screenHeight, base), focusBorderArgb);
        }

        private int restingIconInk, restingGraphInk;
        private void focus(boolean value) { focus(value, false); }
        private void focus(boolean value, boolean animateFocus) {
            if (focused == value) return;
            focused = value;
            artwork = null;
            if (!value) cancelTileAnim();
            Map<String,Object> resolved = visual;
            Map<String,Object> overrides = Settings.object(row.getOrDefault("style", Json.fields()), "style");
            String focusRing = SurfaceStyle.hudFocusRing(resolved.get("focus_ring"));
            activeFocusRing = focusRing;
            if (resolved.get("chip_focus_border_color") instanceof String) {
                focusBorderArgb = Color.parseColor((String) resolved.get("chip_focus_border_color"));
            }
            if (isQuickControl) {
                if (fillAnim == null || !fillAnim.isRunning()) shape.setColor(qbFillColor);
                if (value) {
                    shape.setStroke(SurfaceStyle.focusStrokePx(focusRing, screenHeight, Math.max(3, Math.round(.0036f * screenHeight))), qbFocusRingColor);
                } else {
                    shape.setStroke(0, Color.TRANSPARENT);
                }
                content.setAlpha(1f);
                syncMotifSurface(resolved, optimisticToggle ? optimisticToggleState : chipState);
                setSelected(value);
                setContentDescription(value && row.get("button") instanceof Map
                        ? row.get("text") + ", " + ((Map<?,?>)row.get("button")).get("label") + ", OK" : null);
                if (value && animateFocus) startTileMotion(true, false);
                invalidate();
                return;
            }
            int focusFill = Color.parseColor((String) resolved.get("chip_focus_background"));
            int focusTextColor = SurfaceStyle.stateInk(focusFill, Color.parseColor((String) resolved.get("chip_focus_text_color")));
            int chipBaseRgb = Color.parseColor((String) resolved.get("background")) & 0xffffff;
            int chipOpacity = effectiveRestingOpacity(resolved);
            int lookTextRgb = Color.parseColor((String) resolved.get("text_color")) & 0xffffff;
            int lookTextAlpha = Style.alpha((String) resolved.get("text_color"));
            boolean fills = value && focusFills();
            if (fills) shape.setChipStateFill(focusFill);
            else applyRestingSurface(resolved, screenHeight);
            if (value) strokeFocus(resolved, focusRing);
            content.setAlpha(!value && "off".equals(chipState) ? (isCardTile ? .86f : .78f) : 1f);
            int restLabelColor = pictureFills ? Color.WHITE : overrides.containsKey("text_color")
                    ? Color.parseColor((String) overrides.get("text_color"))
                    : isCardTile
                            ? (SurfaceStyle.withAlpha(SurfaceStyle.cardTileTextColor(chipBaseRgb, lookTextRgb), lookTextAlpha))
                            : (ink(SurfaceStyle.chipTextColor(chipBaseRgb, chipOpacity, tintRgb, lookTextRgb), tintRgb, lookTextRgb, lookTextAlpha));
            if (focusFills() && iconView instanceof TextView) {
                TextView symbol = (TextView) iconView;
                if (value) restingIconInk = symbol.getCurrentTextColor();
                symbol.setTextColor(value ? focusTextColor : restingIconInk);
            }
            if (hasGraph && focusFills()) {
                if (value) restingGraphInk = iconInk;
                setIconInk(value ? focusTextColor : restingGraphInk);
            }
            int shownText = fills ? focusTextColor : restLabelColor;
            if (label != null) label.setTextColor(shownText);
            if (sublabelView != null) sublabelView.setTextColor(fills ? shownText : sublabelInk(shownText, 0xb8));
            if (badgeView != null) {
                badgeView.setTextColor(shownText);
                boolean light = !pictureFills && SurfaceStyle.isLight(fills ? focusFill & 0xffffff : chipBaseRgb);
                badgePillBg.setColor(light ? 0x24000000 : 0x28FFFFFF);
            }
            if (chevronBadge != null) chevronBadge.setColor(Style.scaleAlpha((shownText & 0xffffff) | 0x99000000, shownText >>> 24));
            if (toggleBadge != null) {
                int bg = fills ? (Color.parseColor((String) resolved.get("chip_focus_background")) & 0xffffff) : chipBaseRgb;
                boolean bgLight = !pictureFills && SurfaceStyle.isLight(bg);
                toggleBadge.setColors(bgLight ? 0x2E000000 : 0x33FFFFFF, 0xFFFFFFFF);
            }
            if (levelBadge != null) {
                if (fills) {
                    levelBadge.setTextColor(focusTextColor);
                } else {
                    int iconTint = pictureFills ? Color.WHITE
                            : ink(SurfaceStyle.chipIconColor(chipBaseRgb, chipOpacity, tintRgb, lookTextRgb), tintRgb, lookTextRgb, lookTextAlpha);
                    levelBadge.setTextColor("off".equals(chipState) ? (Style.scaleAlpha((restLabelColor & 0xffffff) | 0x80000000, restLabelColor >>> 24)) : iconTint);
                }
            }
            syncMotifSurface(resolved, optimisticToggle ? optimisticToggleState : chipState);
            setSelected(value);
            setContentDescription(value ? row.get("text") + ", " + ((Map<?,?>)row.get("button")).get("label") + ", OK" : null);
            if (value && animateFocus) startTileMotion(true, false);
            invalidate();
        }

        boolean shows(Map<String, Object> row, Map<String, Object> style, long started, int h,
                boolean horizontalBar, boolean themedLook, int dockBgRgb, int slotIndex) {
            return !optimisticDirty && !optimisticToggle && this.started == started && screenHeight == h
                    && this.horizontalBar == horizontalBar && this.themedLook == themedLook
                    && this.dockBgRgb == dockBgRgb && this.slotIndex == slotIndex && this.row.equals(row) && visual.equals(style) && fontCurrent()
                    && pictureCurrent();
        }

        /** False once the TV got another image under the picture's key. */
        private boolean pictureCurrent() {
            return pictureKey == null || images == null || images.revision(pictureKey) == pictureRevision;
        }

        int pillWidth() { return fittedWidth > 0 ? fittedWidth : naturalWidth; }
        int pillHeight() { return fittedHeight > 0 ? fittedHeight : naturalHeight; }

        void fit(int available) {
            maxPillWidth = Math.max(1, available);
            fitWidth(Math.min(naturalWidth, maxPillWidth),
                    isSquare ? ChipLayout.slotMinHeight(true, false, null, false, false, screenHeight) : 0);
        }

        void fitExact(int targetWidth) {
            fitExact(targetWidth, 0);
        }

        void fitExact(int targetWidth, int minHeight) {
            maxPillWidth = Math.max(1, targetWidth);
            fitWidth(maxPillWidth, minHeight);
        }

        private void fitWidth(int widthPx, int minHeight) {
            fittedWidth = Math.max(1, widthPx);
            boolean squareFace = circle || isIcon;
            if (pictureView != null) sizePicture(0);
            if (hasGraph) liftText(0);
            // A long state in a compact row gets half of it, or more beside a short name.
            if (qbCompactRow && sublabelView != null) {
                int inner = fittedWidth - content.getPaddingLeft() - content.getPaddingRight(), others = 0;
                for (int i = 0; i < content.getChildCount(); i++) {
                    View part = content.getChildAt(i);
                    LinearLayout.LayoutParams at = (LinearLayout.LayoutParams) part.getLayoutParams();
                    others += at.getMarginStart() + (part == sublabelView ? 0
                            : part == label ? (int) Math.ceil(label.getPaint().measureText(label.getText().toString())) : at.width);
                }
                sublabelView.setMaxWidth(Math.max(1, Math.max(inner / 2, inner - others)));
            }
            if ("status".equals(faceLayout)) minHeight = Math.min(naturalHeight, Math.round(fittedWidth * 84f / 288f));
            content.measure(MeasureSpec.makeMeasureSpec(fittedWidth, MeasureSpec.EXACTLY),
                    squareFace ? MeasureSpec.makeMeasureSpec(fittedWidth, MeasureSpec.EXACTLY) : 0);
            int needed = content.getMeasuredHeight();
            fittedHeight = faceLayout != null && minHeight > 0 ? minHeight
                    : squareFace ? fittedWidth : Math.max(minHeight, content.getMeasuredHeight());
            if (!squareFace && fittedHeight > content.getMeasuredHeight()) {
                content.measure(MeasureSpec.makeMeasureSpec(fittedWidth, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(fittedHeight, MeasureSpec.EXACTLY));
            }
            if (pictureView != null) sizePicture(fittedHeight);
            if (hasGraph) liftText(fittedHeight - needed);
            setClipChildren(false);
            setClipToPadding(false);
            shape.setCornerRadius(fixedRadius >= 0 ? fixedRadius : fittedHeight / 2f);
            if ("radial".equals(surfaceMode)) shape.setGradientRadius(Math.max(1f, Math.max(fittedWidth, fittedHeight) * .95f));
            content.setLayoutParams(new FrameLayout.LayoutParams(fittedWidth, fittedHeight));
            measure(MeasureSpec.makeMeasureSpec(fittedWidth + padL + padR, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(fittedHeight + padT + padB, MeasureSpec.EXACTLY));
            setPivotX(padL + fittedWidth / 2f);
            setPivotY(padT + fittedHeight / 2f);
        }

        private boolean isMotifStatus() {
            return "chip".equals(variant) && row.get("button") == null && LookMotif.isActive(visual)
                    && !Settings.object(row.getOrDefault("style", Json.fields()), "style").containsKey("background");
        }

        private void setFaceLayout(String layout, boolean left) {
            railLeft = left && isQuickControl && "whisper".equals(LookMotif.motifOf(visual));
            Map<String, Object> own = Settings.object(row.getOrDefault("style", Json.fields()), "style");
            boolean plain = LookMotif.isActive(visual) && (LookMotif.sharesPanelPalette(row, own)
                    || (!own.containsKey("background") && !own.containsKey("text_color") && !own.containsKey("icon_color")))
                    && (iconView == null || iconView instanceof TextView || pictureView != null) && TextUtils.isEmpty(badgeText);
            faceLayout = plain ? (isMotifStatus() ? "status" : isQuickControl ? layout : null) : null;
            if (faceLayout != null && faceCanvas == null) faceCanvas = new MotifCanvas();
            artwork = null;
        }

        /** The font of a sculpted Look: bold unless the Look or the chip sets a weight, as in Design Studio and on the other TVs. */
        private android.graphics.Typeface faceFont() {
            return type.fixedWeight || type.weight != 400 ? textFace : Fonts.face(type.font, 700);
        }

        private void faceText(Canvas canvas, CharSequence text, android.graphics.Typeface font,
                int color, int x, int end, int mid, int size, Paint.Align align) {
            if (TextUtils.isEmpty(text) || end <= x) return;
            facePaint.setTypeface(font);
            facePaint.setTextAlign(align);
            facePaint.setColor(color);
            facePaint.setTextSize(size);
            float width = facePaint.measureText(text.toString());
            if (width > end - x) facePaint.setTextSize(Math.max(size * .72f, size * (end - x) / width));
            String shown = TextUtils.ellipsize(text, facePaint, end - x, TextUtils.TruncateAt.END).toString();
            float start = align == Paint.Align.CENTER ? (x + end) * .5f : align == Paint.Align.RIGHT ? end : x;
            canvas.drawText(shown, start, mid - (facePaint.ascent() + facePaint.descent()) * .5f, facePaint);
        }

        private CharSequence faceValue() {
            if (optimisticValueText != null) return optimisticValueText;
            CharSequence value = row.get("sublabel") instanceof String ? (String) row.get("sublabel") : null;
            String state = optimisticToggle ? optimisticToggleState : chipState;
            if (hasMeter) {
                if ("off".equals(state)) return "Off";
                value = serverLevelText;
            } else if (optimisticToggle) {
                if (sublabelView != null) value = sublabelView.getText();
                else if (state != null) {
                    String optIcon = optimisticPairIcon(currentIcon, "on".equals(state));
                    value = "on".equals(state) ? ("mdi:fan".equals(optIcon) ? "Running" : "On") : "Off";
                }
            } else if (TextUtils.isEmpty(value) && state != null) {
                value = "on".equals(state) ? "On" : "Off";
            }
            return value;
        }

        String faceValueString() {
            CharSequence v = faceValue();
            return v == null ? "" : v.toString();
        }

        private void drawDeparturesCells(Canvas canvas, LookMotif.Face b, LookMotif.MotifPalette pal,
                String[] cells, boolean status) {
            int n = cells.length;
            if (n == 0) return;
            float gap = 2f;
            float avail = Math.max(12f, b.right - b.vx);
            float cw = Math.min(status ? 24f : 30f, (avail - gap * Math.max(0, n - 1)) / n);
            float ch = status ? 38f : 46f;
            float top = b.vy - ch * 0.5f;
            float totalW = n * cw + (n - 1) * gap;
            float startX = b.right - totalW;
            int cellBg = LookMotif.opaque(LookMotif.mixRgb(pal.surface, pal.ink, 0.09));
            int hingeCol = LookMotif.opaque(pal.bg);
            float textSz = Math.max(11f, Math.min(status ? 22f : b.valueSize, cw * 0.92f));
            facePaint.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE,
                    android.graphics.Typeface.BOLD));
            facePaint.setTextAlign(Paint.Align.CENTER);
            facePaint.setTextSize(textSz);
            float baseOffset = -(facePaint.ascent() + facePaint.descent()) * 0.5f;
            for (int i = 0; i < n; i++) {
                boolean isChanged = splitFlapElapsedMs >= 0L && splitFlapChanged != null
                        && i < splitFlapChanged.length && splitFlapChanged[i];
                LookMotif.SplitFlapFrame frame = LookMotif.evaluateSplitFlapCell(splitFlapElapsedMs, n - i, isChanged);
                String chStr = cells[i];
                float left = startX + i * (cw + gap);
                float cx = left + cw * 0.5f;
                float cy = top + ch * 0.5f;
                int cs = canvas.save();
                if (Math.abs(frame.scaleY - 1f) > 1e-3f) {
                    canvas.scale(1f, frame.scaleY, cx, cy);
                }
                int alpha = Math.max(0, Math.min(255, Math.round(frame.alpha * 255f)));
                flapPaint.setStyle(Paint.Style.FILL);
                flapPaint.setColor(Style.scaleAlpha(cellBg, alpha));
                canvas.drawRoundRect(left, top, left + cw, top + ch, 4f, 4f, flapPaint);
                flapPaint.setColor(Style.scaleAlpha(hingeCol, alpha));
                canvas.drawRect(left, cy - 1f, left + cw, cy + 1f, flapPaint);
                flapPaint.setStyle(Paint.Style.STROKE);
                flapPaint.setStrokeWidth(1.5f);
                canvas.drawRoundRect(left + 0.75f, top + 0.75f, left + cw - 0.75f, top + ch - 0.75f, 4f, 4f, flapPaint);
                flapPaint.setStyle(Paint.Style.FILL);
                if (!chStr.isEmpty()) {
                    facePaint.setColor(Style.scaleAlpha(b.value, alpha));
                    canvas.drawText(chStr, cx, cy + baseOffset, facePaint);
                }
                canvas.restoreToCount(cs);
            }
        }

        private void drawFace(Canvas canvas, int drawH) {
            boolean status = "status".equals(faceLayout);
            String motif = LookMotif.motifOf(visual);
            String accent = currentMotifAccent();
            LookMotif.MotifPalette pal = null;
            if (artwork == null) {
                pal = LookMotif.MotifPalette.resolve(visual, accent, true);
                face = status ? LookMotif.statusFace(visual, accent)
                        : LookMotif.controlFace(visual, accent, slotIndex, focused, hasMeter, faceLayout);
                if (railLeft) {
                    face.ix = 43; face.x = 157; face.vx = 283; face.end = 278; face.right = 348;
                }
                LookMotif.LiveLevel level = currentMotifLevel();
                artwork = status ? LookMotif.buildChip(pal, visual, face.w, face.h, level)
                        : LookMotif.buildTile(pal, visual, face.w, face.h, slotIndex, focused, level);
            }
            LookMotif.Face b = face;
            int cw = Math.max(1, content.getWidth());
            int ch = Math.max(1, drawH);
            boolean louverAnimating = !status && "louver".equals(motif) && louverVisualHeight > 0.5f;
            LookMotif.MotionPose partPose = (activeTilePose != null && activeTilePose.part != null) ? activeTilePose : null;
            int save = canvas.save();
            canvas.translate(content.getLeft(), content.getTop());
            if (louverAnimating) {
                float uScale = cw / (float) b.w;
                float curDesignH = Math.max(24f, ch / Math.max(0.01f, uScale));
                canvas.scale(uScale, uScale);
                canvas.clipRect(0f, 0f, b.w, curDesignH);
                if (pal == null) pal = LookMotif.MotifPalette.resolve(visual, accent, true);
                LookMotif.DrawList dynamicLouver = LookMotif.buildTile(
                        pal, visual, b.w, curDesignH, slotIndex, focused, currentMotifLevel());
                faceCanvas.draw(canvas, dynamicLouver, 0, 0, b.w, curDesignH, 255, partPose);
            } else {
                canvas.scale(cw / (float) b.w, ch / (float) b.h);
                if (railLeft) canvas.scale(-1f, 1f, b.w / 2f, 0);
                faceCanvas.draw(canvas, artwork, 0, 0, b.w, b.h, 255, partPose);
                if (railLeft) canvas.scale(-1f, 1f, b.w / 2f, 0);
            }
            CharSequence name = label != null ? label.getText() : rawText;
            CharSequence value = faceValue();
            android.graphics.Typeface font = faceFont();
            boolean symbol = (pictureView != null || iconView instanceof TextView) && b.ix > 0;
            if (symbol && pictureView != null) {
                picture.drawIcon(canvas, b.ix, b.iy, TileMedia.side(variant, false, true, b.glyphSize, b.h), cw / (float) b.w);
            } else if (symbol) {
                TextView glyph = (TextView) iconView;
                faceText(canvas, glyph.getText(), glyph.getTypeface(), b.icon, b.ix - 23, b.ix + 23,
                        b.iy, b.glyphSize, Paint.Align.CENTER);
            }
            boolean whisperOpening = !status && "whisper".equals(motif) && partPose != null && "rail".equals(partPose.part);
            int textSave = whisperOpening ? canvas.save() : -1;
            if (whisperOpening) {
                float revealLeft = b.w * (1f - Math.max(0.05f, Math.min(1f, partPose.scaleX)));
                if (railLeft) canvas.clipRect(b.h * .92f, 0f, b.w - revealLeft, b.h);
                else canvas.clipRect(revealLeft, 0f, b.w - b.h * .92f, b.h);
            }
            boolean showValue = b.showValue && !TextUtils.isEmpty(value);
            if (showValue && name != null) {
                name = ChipSpec.stripRedundantValueSuffix(name.toString(), value.toString());
            }
            if (b.showName) faceText(canvas, name, font, b.ink, b.x, !showValue && status ? b.right : b.end,
                    b.y, b.size, b.centered ? Paint.Align.CENTER : Paint.Align.LEFT);
            else if (!symbol) faceText(canvas, name, font, b.icon, b.ix - 30, b.ix + 30, b.iy, 16, Paint.Align.CENTER);
            if (showValue) {
                String[] flapCells = "departures".equals(motif) ? LookMotif.splitFlapValueCells(value.toString()) : null;
                if (flapCells != null) {
                    if (pal == null) pal = LookMotif.MotifPalette.resolve(visual, accent, true);
                    drawDeparturesCells(canvas, b, pal, flapCells, status);
                } else {
                    faceText(canvas, value, font, b.value, b.vx, b.right, b.vy, b.valueSize,
                            b.centered ? Paint.Align.CENTER : Paint.Align.RIGHT);
                }
            }
            if (textSave >= 0) canvas.restoreToCount(textSave);
            if (status && hasMeter && !b.inlineMeter) {
                float top = Math.min(68, b.y + 20);
                facePaint.setColor(Style.scaleAlpha(b.ink, 54));
                canvas.drawRoundRect(b.x, top, b.right, top + 4, 2, 2, facePaint);
                facePaint.setColor(b.value);
                canvas.drawRoundRect(b.x, top, b.x + (b.right - b.x) * meterFraction, top + 4, 2, 2, facePaint);
            }
            canvas.restoreToCount(save);
        }

        /** The slider's value as a bar along the tile's bottom edge, in the style its meter asks for. */
        private void drawLevel(Canvas canvas, float left, float top, float right, float bottom) {
            Map<?, ?> meter = (Map<?, ?>) row.get("meter");
            int ink = pictureFills ? Color.WHITE
                    : isQuickControl && !Style.validColor(meter.get("color")) ? currentQbInkColor != 0 ? currentQbInkColor : qbInkColor
                    : SurfaceStyle.withAlpha(meterAccentRgb, meterAlpha);
            int fill = currentQbFillColor != 0 ? currentQbFillColor : qbFillColor;
            boolean light = isQuickControl && !pictureFills && SurfaceStyle.isLight(fill & 0xffffff);
            int track = isQuickControl ? light ? 0x33003543 : 0x38FFFFFF : 0x28FFFFFF;
            meterPaint.setStyle(Paint.Style.FILL);
            for (float[] part : ChipLayout.levelParts((String) meter.get("style"), meterFraction, ChipSpec.meterSteps(meter),
                    right - left, bottom - top)) {
                meterPaint.setColor(part[5] == ChipLayout.LEVEL_TRACK ? track
                        : part[5] == ChipLayout.LEVEL_FILL ? ink : Style.scaleAlpha(ink, 136));
                meterRect.set(left + part[0], top + part[1], left + part[0] + part[2], top + part[1] + part[3]);
                canvas.drawRoundRect(meterRect, part[4], part[4], meterPaint);
            }
        }

        @Override protected void dispatchDraw(Canvas canvas) {
            long elapsed = SystemClock.uptimeMillis() - started;
            boolean pulse = started >= 0 && elapsed < 1500;
            double s = pulse ? Math.sin(Math.PI * (elapsed % 500L) / 500.0) : 0.0;
            float wave = (float) (s * s);
            float focusZoom = focused ? SurfaceStyle.focusScale(activeFocusRing, true) : 1f;
            float scale = (1f + .055f * wave) * focusZoom * statusPulseScale;
            boolean louverActive = louverVisualHeight > 0.5f;
            int drawW = content.getWidth();
            int drawH = louverActive ? Math.max(1, Math.round(louverVisualHeight)) : content.getHeight();
            float louverOffsetY = louverActive ? louverVisualOffsetY : 0f;
            float cx = content.getLeft() + drawW / 2f;
            float cy = content.getTop() + drawH / 2f;
            boolean inLookPanel = faceLayout != null && !"status".equals(faceLayout);
            LookMotif.MotionPose restPose = inLookPanel
                    ? LookMotif.restingTilePose(LookMotif.motifOf(visual), slotIndex, focused, true)
                    : LookMotif.MotionPose.IDENTITY;
            LookMotif.MotionPose wholePose = (activeTilePose != null && activeTilePose.part == null) ? activeTilePose : null;
            float designScale = (face != null && face.w > 0 && drawW > 0) ? (drawW / (float) face.w) : (screenHeight / 1080f);
            int motionSave = (wholePose != null && wholePose.alpha < 0.999f)
                    ? canvas.saveLayerAlpha(null, Math.max(0, Math.min(255, Math.round(wholePose.alpha * 255f))))
                    : canvas.save();
            if (Math.abs(louverOffsetY) > 0.01f) {
                canvas.translate(0f, louverOffsetY);
            }
            if (!restPose.isIdentity()) {
                canvas.translate(restPose.tx * designScale, restPose.ty * designScale);
                if (Math.abs(restPose.rotationDeg) > 1e-3f) canvas.rotate(restPose.rotationDeg, cx, cy);
            }
            if (wholePose != null && !wholePose.isIdentity()) {
                float ox = content.getLeft() + drawW * wholePose.originX;
                float oy = content.getTop() + drawH * wholePose.originY;
                canvas.translate(wholePose.tx * designScale, wholePose.ty * designScale);
                if (Math.abs(wholePose.rotationDeg) > 1e-3f) canvas.rotate(wholePose.rotationDeg, ox, oy);
                if (Math.abs(wholePose.scaleX - 1f) > 1e-4f || Math.abs(wholePose.scaleY - 1f) > 1e-4f) {
                    canvas.scale(wholePose.scaleX, wholePose.scaleY, ox, oy);
                }
            }
            float dx = drawW * (scale - 1f) / 2f, dy = drawH * (scale - 1f) / 2f;
            float left = content.getLeft() - dx, right = content.getLeft() + drawW + dx;
            float top = content.getTop() - dy, bottom = content.getTop() + drawH + dy;
            float radius = fixedRadius >= 0 ? fixedRadius * scale : (bottom - top) / 2f;
            // A rectangular shadow would expose the transparent area around floating controls.
            if (faceLayout == null || !isQuickControl) {
                int shadowSave = canvas.save();
                canvas.scale(scale, scale, cx, cy);
                shadow.draw(canvas, content.getLeft(), content.getTop(), drawW, drawH,
                        fixedRadius >= 0 ? fixedRadius : drawH / 2f);
                canvas.restoreToCount(shadowSave);
            }
            if (steadyGlow || pulse) {
                int glowAlpha = steadyGlow ? Math.round(0x59 + 0x26 * wave) : Math.round(0x66 * wave);
                if (glowAlpha > 0) {
                    paint.setColor(Style.scaleAlpha(glowRgb | (glowAlpha << 24), glowColorAlpha));
                    canvas.drawRoundRect(left - glow, top - glow, right + glow, bottom + glow,
                            radius + glow, radius + glow, paint);
                }
            }
            // A Look that draws the panel shows the selection in its artwork.
            if (focused && !inLookPanel) {
                paint.setStyle(Paint.Style.STROKE);
                int backing = SurfaceStyle.focusBackingColor(isQuickControl ? qbFocusRingColor : focusBorderArgb);
                float rimW = Math.max(2f, screenHeight * ("large".equals(activeFocusRing) ? .0030f : .0020f));
                paint.setStrokeWidth(rimW);
                paint.setColor(backing);
                canvas.drawRoundRect(left - rimW / 2f, top - rimW / 2f, right + rimW / 2f, bottom + rimW / 2f,
                        radius + rimW / 2f, radius + rimW / 2f, paint);
                paint.setStyle(Paint.Style.FILL);
            }
            int save = canvas.save();
            canvas.scale(scale, scale, cx, cy);
            if (faceLayout != null) drawFace(canvas, drawH);
            else super.dispatchDraw(canvas);
            String displayedState = optimisticToggle ? optimisticToggleState : chipState;
            if (faceLayout == null && hasMeter && !"off".equals(displayedState) && (isCardTile || "level".equals(indicator)) && content.getWidth() > 16) {
                float barH = Math.max(3f, screenHeight * (circle ? .0028f : .0046f));
                if (circle) {
                    float ringInset = Math.max(5f, screenHeight * .0048f);
                    float leftR = content.getLeft() + ringInset;
                    float topR = content.getTop() + ringInset;
                    float rightR = content.getRight() - ringInset;
                    float bottomR = content.getBottom() - ringInset;
                    if (rightR > leftR + barH && bottomR > topR + barH) {
                        meterPaint.setStyle(Paint.Style.STROKE);
                        meterPaint.setStrokeWidth(barH);
                        meterPaint.setStrokeCap(Paint.Cap.ROUND);
                        meterRect.set(leftR, topR, rightR, bottomR);
                        meterPaint.setColor(0x28FFFFFF);
                        canvas.drawArc(meterRect, 0f, 360f, false, meterPaint);
                        if (meterFraction > 0f) {
                            meterPaint.setColor(SurfaceStyle.withAlpha(meterAccentRgb, meterAlpha));
                            canvas.drawArc(meterRect, -90f, Math.max(8f, 360f * meterFraction), false, meterPaint);
                        }
                        meterPaint.setStyle(Paint.Style.FILL);
                    }
                } else {
                    float insetX = isIcon ? Math.max(6f, content.getWidth() * .20f)
                            : isQuickControl ? Math.max(12f, (fixedRadius > 0 ? fixedRadius * 1.15f : 14f))
                            : isCardTile ? Math.max(8f, (fixedRadius > 0 ? fixedRadius * .65f : 10f)) : content.getHeight() * .38f;
                    float bx1 = content.getLeft() + insetX;
                    float bx2 = content.getRight() - insetX;
                    float by2 = content.getBottom() - (isQuickControl ? Math.max(6f, screenHeight * .0058f) : Math.max(3f, screenHeight * .0032f));
                    if (bx2 > bx1 + barH) drawLevel(canvas, bx1, by2 - barH, bx2, by2);
                }
            }
            canvas.restoreToCount(save);
            canvas.restoreToCount(motionSave);
            if (pulse) postInvalidateOnAnimation();
        }
    }
}
