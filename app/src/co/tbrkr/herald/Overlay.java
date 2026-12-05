package co.tbrkr.herald;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Window ownership and bitmap delivery are confined to the main looper. */
final class Overlay implements CardBoard.Display {
    private final HeraldService service;
    private final Settings settings;
    private final ImageStore images;
    private final ChipBoard chips;
    final CardBoard cards;
    private final WindowManager wm;
    private final AmbientDisplay ambient;
    private float passiveAlpha = 1f;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64));
    private final File spool;
    private volatile boolean closed;
    private final Map<String, Window> windows = new HashMap<>();
    private final Map<String, Window> retiring = new HashMap<>();
    private final Map<CardSpec, File> stills = new HashMap<>();
    private final Map<String, ChipBar> bars = new HashMap<>();
    private final ChipPulse pulses = new ChipPulse();
    private int chipRevision = -1;
    /** Clock, chip and card typefaces; a Google Font arriving redraws the chip rows and clock (T12). */
    final Fonts fonts;
    private java.util.Locale chipLocale;
    private final Point chipSize = new Point();
    private Map<String, ChipLayout.Group> groups = new HashMap<>();
    private List<Map<String, Object>> previousChips;
    private boolean previousClock;
    /** Each chip row's width: the screen, or up to a card in the row's band (PLAN-20261201-monitor-buttons T11). */
    private Map<String, Integer> chipWidths = new HashMap<>();
    private HudClose hudClose;

    private Map<String,Object> selectedChip;
    private int selectedIndex, armedChipKey;
    /** LEFT or RIGHT when the chips were entered sideways from a monitor's buttons, else 0. */
    private int chipEntryKey;
    private ChipSpec armedChip;
    private View chipOwner;
    private ChipTooltip tooltip;
    private Map<String,Object> tipRow;
    private long tipSettledAt;
    private final Runnable refreshTip = this::render;
    private final Map<String,Integer> chipOffsets = new HashMap<>();

    private void hideTip() {
        main.removeCallbacks(refreshTip);
        remove(tooltip);
        tooltip = null;
        tipRow = null;
    }

    private void leaveChips() {
        armedChip = null;
        armedChipKey = 0;
        chipEntryKey = 0;
        if (chipOwner instanceof HudClose) ((HudClose)chipOwner).chipSelected(false);
        chipOwner = null;
        if (selectedChip != null) {
            selectedChip = null;
            chipOffsets.clear();
            chipRevision = -1;
            for (ChipBar bar : bars.values()) bar.highlight(null);
            changed();
        }
        hideTip();
    }

    private boolean chipKey(View owner, KeyEvent event, boolean entry) {
        int key = event.getKeyCode();
        if (key == KeyEvent.KEYCODE_BACK || !cards.hudOpen() || service.pairingVisible()
                || coversStatus(windows.values()) || coversStatus(retiring.values())) return false;
        boolean direction = key >= KeyPolicy.UP && key <= KeyPolicy.RIGHT;
        boolean ok = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                || key == KeyEvent.KEYCODE_NUMPAD_ENTER;
        if (!direction && !ok) return false;
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        List<Map<String,Object>> actions = ChipLayout.actions(groups);
        if (selectedChip == null) {
            if (!entry || !direction || !down || event.getRepeatCount() != 0 || actions.isEmpty()) return false;
            int[] at = new int[2];
            owner.getLocationOnScreen(at);
            int cx = at[0] + owner.getWidth()/2, cy = at[1] + owner.getHeight()/2;
            boolean sideways = owner instanceof Window && (key == KeyPolicy.LEFT || key == KeyPolicy.RIGHT);
            if (sideways) {
                // Leave a monitor sideways from its selected button, toward chips on that side only.
                CardView view = ((Window)owner).view;
                android.graphics.Rect from = view.buttonBounds(view.selected());
                if (from == null) return false;
                cx = from.centerX();
                cy = from.centerY();
            }
            int[][] centers = new int[actions.size()][];
            for (int i = 0; i < actions.size(); i++) {
                Map<String,Object> item = actions.get(i);
                ChipBar bar = bars.get(ChipLayout.positionOf(groups,item));
                if (bar == null || !bar.isShown()) continue;
                View target = bar.face((String)item.get("id"));
                if (target == null) target = bar;
                target.getLocationOnScreen(at);
                centers[i] = new int[]{at[0]+target.getWidth()/2,at[1]+target.getHeight()/2};
            }
            selectedIndex = ChipLayout.nearest(key, owner instanceof HudClose || sideways, cx, cy, centers);
            // Nothing on that side of the monitor: wrap around to the chip at the far side.
            if (selectedIndex < 0 && sideways) selectedIndex = ChipLayout.wrap(key, cy, centers);
            if (selectedIndex < 0) return false;
            if (owner instanceof HudClose) ((HudClose)owner).chipSelected(true);
            chipOwner = owner;
            chipEntryKey = sideways ? key : 0;
        } else {
            if (chipOwner != owner || actions.isEmpty()) { leaveChips(); return true; }
            if (ok) {
                if (down) {
                    armedChip = event.getRepeatCount() == 0 ? chips.capture(selectedChip) : null;
                    armedChipKey = key;
                } else if (event.getAction() == KeyEvent.ACTION_UP) {
                    ChipSpec press = armedChip;
                    armedChip = null;
                    if (!event.isCanceled() && armedChipKey == key && press != null
                            && event.getEventTime()-event.getDownTime() < android.view.ViewConfiguration.getLongPressTimeout()) {
                        try { chips.press(press, service.events()); }
                        catch (Api.Failure failure) {
                            android.widget.Toast.makeText(service, "Could not save chip action", android.widget.Toast.LENGTH_SHORT).show();
                        }
                        changed();
                    }
                }
                return true;
            }
            if (!down) return true;
            armedChip = null;
            if (key == KeyPolicy.UP) { leaveChips(); return true; }
            int index = ChipLayout.survivor(actions,selectedChip,selectedIndex);
            int moved = ChipLayout.move(groups,actions,index,key);
            if (ChipLayout.returns(chipEntryKey, key, index, moved)) {
                ((Window)chipOwner).view.selectEdge(key);
                leaveChips();
                return true;
            }
            selectedIndex = moved;
        }
        Map<String,Object> next = actions.get(selectedIndex);
        if (next == selectedChip) return true;
        selectedChip = next;
        hideTip();
        ChipLayout.Group group = groups.get(ChipLayout.positionOf(groups,next));
        if (!group.visible.contains(next)) chipRevision = -1;
        changed();
        return true;
    }

    private void syncTooltip(Point size, boolean dim) {
        if (selectedChip == null) { hideTip(); return; }
        ChipBar bar = bars.get(ChipLayout.positionOf(groups,selectedChip));
        View anchor = bar == null ? null : bar.face((String)selectedChip.get("id"));
        if (anchor == null || !anchor.isShown() || !anchor.isLaidOut() || SystemClock.uptimeMillis() < tipSettledAt) {
            hideTip();
            main.postDelayed(refreshTip, Math.max(40,tipSettledAt-SystemClock.uptimeMillis()));
            return;
        }
        if (tipRow != selectedChip || tooltip == null || tooltip.dim != dim) {
            hideTip();
            Map<String,Object> style = settings.chipVisual((String)selectedChip.get("look"));
            style.putAll(Settings.object(selectedChip.getOrDefault("style",Json.fields()),"style"));
            String label = (String)((Map<?,?>)selectedChip.get("button")).get("label");
            tooltip = new ChipTooltip(service,style,label,size.y,dim);
            tipRow = selectedChip;
        }
        tooltip.measure(View.MeasureSpec.makeMeasureSpec(size.x,View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(size.y,View.MeasureSpec.AT_MOST));
        int[] at = new int[2];
        anchor.getLocationOnScreen(at);
        int width = tooltip.getMeasuredWidth(), height = tooltip.getMeasuredHeight();
        int center = at[0]+anchor.getWidth()/2;
        int x = ChipLayout.tooltipX(center,width,size.x);
        int upper = at[1]-height+tooltip.gap(true);
        boolean above = upper >= 0;
        int y = above ? upper : at[1]+anchor.getHeight()-tooltip.gap(false);
        tooltip.aim(center-x,above);
        WindowManager.LayoutParams layout = params(width,height,"top_left",size);
        layout.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
        layout.alpha = 1f;
        layout.x = x;
        layout.y = Math.max(0,Math.min(size.y-height,y));
        if (tooltip.getParent() == null) wm.addView(tooltip,layout);
        else {
            WindowManager.LayoutParams old = (WindowManager.LayoutParams)tooltip.getLayoutParams();
            if (old.copyFrom(layout) != 0) wm.updateViewLayout(tooltip,old);
        }
    }

    static final long HUD_CLOSE_HINT_MS = 4000;

    /** Holds the remote while the HUD is open: Back (or OK while shown) closes it. With display.hud_close_visibility
     *  "briefly" the hint fades after {@link #HUD_CLOSE_HINT_MS}; "never" keeps it hidden while holding Back/chip focus. */
    private final class HudClose extends android.widget.Button {
        private BackRegistration back;
        private String mode;
        private final Runnable fade = () -> animate().alpha(0f).setDuration(300);
        HudClose(String mode, Map<String, Object> style, int screenHeight) {
            super(service);
            setAllCaps(false);
            setText("Close HUD  ·  Back");
            setFocusableInTouchMode(true);
            setOnClickListener(view -> cards.setHud(false));
            applyLook(style, screenHeight);
            this.mode = mode;
            reveal();
        }

        private void applyLook(Map<String, Object> style, int h) {
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            int opacity = (int) style.get("opacity");
            int fill = (android.graphics.Color.parseColor((String) style.get("background")) & 0xffffff)
                    | (Math.round(255 * Math.max(opacity, 70) / 100f) << 24);
            bg.setColor(fill);
            String border = (String) style.get("border");
            int stroke = "none".equals(border) ? Math.max(1, Math.round(.001f * h))
                    : Math.max(1, Math.round(h * ("thin".equals(border) ? .001f : "medium".equals(border) ? .002f : .0035f)));
            bg.setStroke(stroke, android.graphics.Color.parseColor((String) style.get("border_color")));
            String corner = (String) style.get("corner");
            float radius = "none".equals(corner) ? 0f : "small".equals(corner) ? .012f * h
                    : "medium".equals(corner) ? .02f * h : "large".equals(corner) ? .03f * h : h / 2f;
            bg.setCornerRadius(radius);
            setBackground(bg);
            setTextColor(android.graphics.Color.parseColor((String) style.get("text_color")));
            setTypeface(Fonts.face((String) style.get("font"), FontNames.weightValue(style.get("font_weight"))));
            float textPx = Math.max(12f, h * .020f);
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textPx);
            int px = Math.max(10, Math.round(textPx * 1.1f));
            int py = Math.max(6, Math.round(textPx * .45f));
            setPadding(px, py, px, py);
            setMinHeight(0);
            setMinimumHeight(0);
        }

        private boolean selectingChip;
        void chipSelected(boolean selected) {
            selectingChip = selected;
            if (Build.VERSION.SDK_INT >= 26) setDefaultFocusHighlightEnabled(!selected);
            refreshDrawableState();
        }

        @Override protected int[] onCreateDrawableState(int extraSpace) {
            int[] states = super.onCreateDrawableState(extraSpace);
            if (!selectingChip) return states;
            // The button still owns the window's keys while its chip owns the visual focus.
            int[] idle = states.clone();
            for (int i = 0; i < idle.length; i++) {
                if (idle[i] == android.R.attr.state_focused) idle[i] = -android.R.attr.state_focused;
            }
            return idle;
        }

        /** Renders call this often: only a changed setting shows the hint again. */
        void mode(String mode) {
            if (this.mode.equals(mode)) return;
            this.mode = mode;
            reveal();
        }

        private void reveal() {
            removeCallbacks(fade);
            animate().cancel();
            if ("never".equals(mode)) {
                setAlpha(0f);
                return;
            }
            setAlpha(1f);
            if ("briefly".equals(mode)) postDelayed(fade, HUD_CLOSE_HINT_MS);
        }

        @Override public void onWindowFocusChanged(boolean focused) {
            super.onWindowFocusChanged(focused);
            if (Build.VERSION.SDK_INT >= 33 && focused && back == null && findOnBackInvokedDispatcher() != null)
                back = new BackRegistration(findOnBackInvokedDispatcher(), () -> cards.setHud(false));
            if (!focused) { releaseBack(); if (chipOwner == this) leaveChips(); }
        }

        private void releaseBack() {
            if (back != null) { back.clear(); back = null; }
        }

        @Override protected void onDetachedFromWindow() {
            releaseBack();
            removeCallbacks(fade);
            super.onDetachedFromWindow();
        }

        @Override public boolean dispatchKeyEvent(KeyEvent event) {
            if (chipKey(this,event,true)) return true;
            int code = event.getKeyCode();
            if (code != KeyEvent.KEYCODE_BACK) {
                if ("never".equals(mode)) {
                    if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                            || code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_SPACE) return true;
                    return super.dispatchKeyEvent(event);
                }
                if (!"briefly".equals(mode)) return super.dispatchKeyEvent(event);
                // A faded hint never acts: the first key only shows it again.
                boolean hidden = getAlpha() < 1f;
                if (event.getAction() == KeyEvent.ACTION_DOWN) reveal();
                return hidden || super.dispatchKeyEvent(event);
            }
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) cards.setHud(false);
            return true;
        }
    }

    private void syncHudClose(boolean needed, String visibility, Point size) {
        if (!needed) { remove(hudClose); hudClose = null; return; }
        if (hudClose != null) { hudClose.mode(visibility); return; }
        hudClose = new HudClose(visibility, settings.chipVisual(null), size.y);
        WindowManager.LayoutParams p = params(-2, -2, "bottom_center", size);
        p.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
        p.alpha = 1f;
        try { wm.addView(hudClose, p); hudClose.requestFocus(); }
        catch (RuntimeException denied) { remove(hudClose); hudClose = null; cards.setHud(false); }
    }

    private final Runnable redraw = this::render;

    /** Keep API 33 callback types out of classes loaded on older systems. */
    private static final class BackRegistration {
        final OnBackInvokedDispatcher dispatcher;
        final OnBackInvokedCallback callback;

        BackRegistration(OnBackInvokedDispatcher dispatcher, Runnable action) {
            this.dispatcher = dispatcher;
            callback = action::run;
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback);
        }

        void clear() { dispatcher.unregisterOnBackInvokedCallback(callback); }
    }

    @android.annotation.TargetApi(33)
    private static void setTouchBounds(View view, int left, int top, int width, int height) {
        android.view.AttachedSurfaceControl surface = view.getRootSurfaceControl();
        if (surface != null) surface.setTouchableRegion(new android.graphics.Region(left,top,left+width,top+height));
    }

    private final class Window extends FrameLayout {
        final long position;
        CameraPerf.Window perf;

        CameraPerf.Tile tile(int page, int slot, int source, CardSpec spec, String mode) {
            if (perf == null) return null;
            String transport = spec.video.containsKey("webrtc") ? "broker" :
                    spec.video.containsKey("whep") ? "whep" : "url";
            return new CameraPerf.Tile(perf, page, slot, source, transport, mode);
        }

        CardView view;
        VideoCard video;
        java.util.List<WallCell> wall;
        /** Wall cell stills by source position (page * max + cell) for the window's current monitor. */
        final Map<Integer, WallGrid.Still> wallStills = new java.util.HashMap<>();
        /** Token for this window's snapshot expiry callbacks, removed with the stills they reference. */
        final Object stillToken = new Object();
        MonitorPreload preload;
        int streamIndex, queuedKey;
        boolean browsing, isMonitor;
        WindowManager.LayoutParams layout, nextLayout;
        boolean loading, pictured, owner;
        CardMotion.Frame nextFrame, target, presented;
        ValueAnimator animator;
        int screenW, screenH;
        String slot;
        boolean resizeSurface;
        Map<String,Object> appearance;

        void cancelMotion() {
            if (animator != null) {
                animator.removeAllListeners();
                animator.removeAllUpdateListeners();
                animator.cancel();
                animator = null;
            }
            cancelPending();
            endMorph();
            if (arriving) arrived();
            view.attentionGlow(0);
        }

        void play(int duration, android.animation.TimeInterpolator curve,
                java.util.function.Consumer<Float> frame, Runnable end) {
            if (!ValueAnimator.areAnimatorsEnabled() || duration == 0) {
                frame.accept(1f); end.run(); return;
            }
            ValueAnimator run = ValueAnimator.ofFloat(0,1);
            animator = run;
            run.setDuration(duration);
            run.setInterpolator(curve);
            run.addUpdateListener(a -> frame.accept((float)a.getAnimatedValue()));
            run.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator a) {
                    if (animator != run) return;
                    animator = null;
                    end.run();
                }
            });
            frame.accept(0f);
            run.start();
        }

        void drawFrame(CardMotion.Frame frame) { drawFrame(frame, frame); }

        /** Lays the card out at frame inside a window covering cover (the same frame outside a motion). */
        void drawFrame(CardMotion.Frame frame, CardMotion.Frame cover) {
            presented = frame;
            int[] edge = view.insets;
            int left = Math.round(frame.x), top = Math.round(frame.y);
            int width = Math.max(1,Math.round(frame.width)), height = Math.max(1,Math.round(frame.height));
            int coverLeft = left, coverTop = top, coverRight = left + width, coverBottom = top + height;
            if (cover != frame) {
                coverLeft = Math.round(cover.x);
                coverTop = Math.round(cover.y);
                coverRight = Math.round(cover.x + cover.width);
                coverBottom = Math.round(cover.y + cover.height);
            }
            // Clip at the TV edges while the window itself follows the visible card.
            int x = Math.max(0,Math.min(screenW-1,coverLeft-edge[0]));
            int y = Math.max(0,Math.min(screenH-1,coverTop-edge[1]));
            WindowManager.LayoutParams next = new WindowManager.LayoutParams();
            next.copyFrom(nextLayout);
            if ((next.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0)
                next.alpha = Math.min(next.alpha, passiveAlpha);
            if (resizeSurface) { x = 0; y = 0; }
            next.x = x; next.y = y;
            next.width = Math.max(1,Math.min(screenW,coverRight+edge[2])-x);
            next.height = Math.max(1,Math.min(screenH,coverBottom+edge[3])-y);
            if (resizeSurface) { next.width = screenW; next.height = screenH; }
            next.windowAnimations = 0;
            positionChild(view,left-x,top-y,width,height);
            positionChild(view.decoration,left-x-edge[0],top-y-edge[1],width+edge[0]+edge[2],height+edge[1]+edge[3]);
            view.presentation(frame.full);
            setAlpha(frame.opacity);
            if (layout == null) {
                wm.addView(this,next);
                layout = next;
            } else if (layout.copyFrom(next) != 0) wm.updateViewLayout(this,layout);
            if (Build.VERSION.SDK_INT >= 33 && (view.spec.video != null || view.spec.wall != null))
                setTouchBounds(this, left-x,top-y,width,height);

        }

        /** The layout a motion transforms from; null outside a motion (PLAN-20261201-monitor-buttons T13). */
        private CardMotion.Frame morphBase;
        /** A camera card's expand or minimize, drawn over its compact layout by CardView.morphCamera (T14). */
        private boolean cameraMorph;

        /**
         * Starts a motion from one frame to another: the card is laid out once at its target in a window covering
         * both, and every frame after that is a transform of the drawn layers, so a TV does no layout or window
         * update per frame (each took over 100 ms with two camera pages on an onn 4K Pro).
         */
        void startMorph(CardMotion.Frame from, CardMotion.Frame to) { startMorph(from, to, to); }

        /** As above, laid out at base (the target, or the current frame for a card that is leaving). */
        void startMorph(CardMotion.Frame from, CardMotion.Frame to, CardMotion.Frame base) {
            float x0 = Math.min(from.x, to.x), y0 = Math.min(from.y, to.y);
            float x1 = Math.max(from.x + from.width, to.x + to.width), y1 = Math.max(from.y + from.height, to.y + to.height);
            resizeSurface = false;
            endMorph();
            drawFrame(base, new CardMotion.Frame(x0, y0, x1 - x0, y1 - y0, base.opacity, base.full));
            morphBase = base;
            cameraMorph = view.cameraCard && base.full == 0 && from.full != to.full;
            morph(from);
        }

        void morph(CardMotion.Frame current) {
            CardMotion.Frame base = morphBase;
            if (base == null) { drawFrame(current); return; }
            presented = current;
            int[] e = view.insets;
            float dx = current.x - base.x, dy = current.y - base.y;
            transform(view, current.width / Math.max(1f, base.width), current.height / Math.max(1f, base.height), dx, dy);
            transform(view.decoration, (current.width + e[0] + e[2]) / Math.max(1f, base.width + e[0] + e[2]),
                    (current.height + e[1] + e[3]) / Math.max(1f, base.height + e[1] + e[3]), dx, dy);
            if (cameraMorph) view.morphCamera(current.full, current.width / Math.max(1f, base.width),
                    current.height / Math.max(1f, base.height));
            setAlpha(current.opacity);
        }

        /** The motion waiting for its first drawn frame, if any. */
        private Runnable pendingStart;
        /** Work held until the card's arrival motion ends (its camera players), so it does not stall that motion. */
        private final List<Runnable> whenArrived = new ArrayList<>();
        private boolean arriving;

        void whenArrived(Runnable work) {
            if (arriving) whenArrived.add(work); else work.run();
        }

        private void arrived() {
            arriving = false;
            List<Runnable> work = new ArrayList<>(whenArrived);
            whenArrived.clear();
            for (Runnable r : work) r.run();
        }

        /**
         * Starts a motion's clock on the frame after the window draws its new layout, so the heavy layout (camera
         * pages at a new size) happens before the motion rather than eating its 250–300 ms; at most 600 ms later.
         */
        void afterLayout(Runnable start) {
            cancelPending();
            Runnable[] once = new Runnable[1];
            once[0] = () -> {
                if (pendingStart != once[0]) return;
                pendingStart = null;
                main.removeCallbacks(once[0]);
                start.run();
            };
            pendingStart = once[0];
            getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    getViewTreeObserver().removeOnPreDrawListener(this);
                    if (pendingStart == once[0]) postOnAnimation(once[0]);
                    return true;
                }
            });
            main.postDelayed(once[0], 600);
            invalidate();
        }

        void cancelPending() {
            if (pendingStart == null) return;
            main.removeCallbacks(pendingStart);
            removeCallbacks(pendingStart);
            pendingStart = null;
        }

        void endMorph() {
            if (morphBase == null) return;
            morphBase = null;
            transform(view, 1, 1, 0, 0);
            transform(view.decoration, 1, 1, 0, 0);
            if (cameraMorph) {
                cameraMorph = false;
                view.endCameraMorph();
            }
        }

        private void transform(View v, float sx, float sy, float tx, float ty) {
            v.setPivotX(0);
            v.setPivotY(0);
            v.setScaleX(sx);
            v.setScaleY(sy);
            v.setTranslationX(tx);
            v.setTranslationY(ty);
        }

        void attention() {
            String kind = (String)appearance.get("attention_animation");
            if ("none".equals(kind) || !ValueAnimator.areAnimatorsEnabled()) return;
            CardMotion.Frame rest = target;
            int duration = "double_pulse".equals(kind) ? 740 : "glow".equals(kind) ? 650 : "nudge".equals(kind) ? 360 : 450;
            if (!"glow".equals(kind)) {
                startMorph("nudge".equals(kind) ? rest.transformed(rest.width*.006f,0,1,1) : rest.transformed(0,0,1.025f,1), rest);
                morph(rest);
            }
            play(duration,new android.view.animation.LinearInterpolator(), t -> {
                float wave = (float)Math.pow(Math.sin(Math.PI*t*("double_pulse".equals(kind) ? 2 : 1)),2);
                if ("glow".equals(kind)) view.attentionGlow(wave);
                else if ("nudge".equals(kind)) morph(rest.transformed(rest.width*.006f*wave,0,1,1));
                else morph(rest.transformed(0,0,1+.025f*wave,1));
            }, () -> { view.attentionGlow(0); endMorph(); drawFrame(rest); });
        }

        void present(CardMotion.Frame next, boolean fresh) {
            if (!fresh && next.sameGeometry(target)) {
                // A redraw during a motion leaves its geometry alone; the motion ends at this frame.
                if (morphBase == null) drawFrame(presented);
                return;
            }
            CardMotion.Frame previous = presented;
            boolean resize = target != null && next.full != target.full;
            boolean continuing = previous != null && previous.full != next.full;
            target = next;
            cancelMotion();
            resizeSurface = false;
            if (fresh) {
                String kind = (String)appearance.get("transition_in");
                CardMotion.Frame start = CardMotion.edge(next,kind,true,view.placement.startsWith("bottom"));
                Runnable go = () -> play("none".equals(kind) ? 0 : 250,new android.view.animation.DecelerateInterpolator(),
                        t -> morph(start.toward(next,t)), () -> { endMorph(); drawFrame(next); arrived(); attention(); });
                if (!"none".equals(kind) && ValueAnimator.areAnimatorsEnabled()) {
                    arriving = true;
                    startMorph(start, next);
                    afterLayout(go);
                } else go.run();
            } else if (resize || continuing) {
                String kind = (String)appearance.get(next.full == 1 ? "transition_expand" : "transition_minimize");
                CardMotion.Frame from = previous != null ? previous : next;
                // One layout, then transforms; the window covers both frames, so the video keeps one surface. A camera
                // card stays laid out compact in both directions and draws the fullscreen fraction by transforms
                // (T14), so neither end of the motion changes what is on screen.
                CardMotion.Frame base = view.cameraCard && next.full != 0 && from.full == 0 ? from : next;
                Runnable go = () -> play("none".equals(kind) ? 0 : 300,new android.view.animation.AccelerateDecelerateInterpolator(),
                        t -> {
                            android.os.Trace.beginSection(t == 0 ? "Herald resize start" : t == 1 ? "Herald resize end" : "Herald resize frame");
                            try { morph(CardMotion.resize(from,next,kind,t)); }
                            finally { android.os.Trace.endSection(); }
                        }, () -> {
                            endMorph();
                            resizeSurface = false;
                            drawFrame(next);
                            if (next.full == 0) changed();
                        });
                if (!"none".equals(kind) && ValueAnimator.areAnimatorsEnabled()) {
                    startMorph(from, next, base);
                    afterLayout(go);
                } else go.run();
            } else drawFrame(next);
        }
        BackRegistration back;
        CardSpec backSpec, armed;
        int armedKey;

        Window(Context context, long position) {
            super(context);
            this.position = position;
            setFocusableInTouchMode(true);
        }

        void syncBack() {
            if (Build.VERSION.SDK_INT < 33) return;
            if (back != null && (view == null || backSpec != view.spec)) {
                back.clear();
                back = null;
            }
            if (owner && hasWindowFocus() && isAttachedToWindow()) {
                if (back == null && findOnBackInvokedDispatcher() != null) {
                    CardSpec spec = backSpec = view.spec;
                    back = new BackRegistration(findOnBackInvokedDispatcher(), () -> {
                        if (owner && hasWindowFocus()) cards.back(spec, SystemClock.uptimeMillis());
                    });
                }
            } else if (back != null) {
                back.clear();
                back = null;
            }
        }

        @Override public void onWindowFocusChanged(boolean focus) {
            super.onWindowFocusChanged(focus);
            if (!focus) { armed = null; if (chipOwner == this) leaveChips(); }
            syncBack();
        }

        @Override public boolean dispatchKeyEvent(KeyEvent event) {
            int key = event.getKeyCode();
            if (!KeyPolicy.isCardKey(key)) return false;
            if (!owner || !hasWindowFocus() || cards.focusOwner() != view.spec) return true;
            if (chipKey(this,event,!browsing && isMonitor && key == KeyPolicy.DOWN)) { armed = null; return true; }
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    armed = view.spec;
                    armedKey = key;
                }
                boolean horizontal = key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT;
                if (horizontal || key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (horizontal && browsing && view.isSwitching()) {
                        queuedKey = key;
                        return true;
                    }
                    if (cards.monitorDirection(view.spec, key)) return true;
                    if ((!horizontal || !view.move(key == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1))
                            && !navigate(this, key, horizontal) && horizontal && isMonitor && !browsing
                            && chipKey(this, event, true)) armed = null;
                }
            } else if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                if (key == KeyEvent.KEYCODE_BACK && Build.VERSION.SDK_INT < 33) {
                    cards.back(view.spec, SystemClock.uptimeMillis());
                } else if (armed == view.spec && armedKey == key &&
                        (key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_DPAD_CENTER
                                || key == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                    cards.press(view.spec, view.selected());
                }
                armed = null;
            }
            return true;
        }

        void advanceQueued() {
            int next = queuedKey;
            queuedKey = 0;
            if (next != 0 && owner && browsing && cards.focusOwner() == view.spec)
                cards.monitorDirection(view.spec,next);
        }

        void release() {
            whenArrived.clear();
            arriving = false;
            if (preload != null) {
                preload.close();
                preload = null;
            }
            queuedKey = 0;
            owner = false;
            armed = null;
            syncBack();
            if (video != null) {
                video.close();
                video = null;
            }
            if (wall != null) {
                for (WallCell c : wall) c.close();
                wall = null;
            }
            main.removeCallbacksAndMessages(stillToken);
            wallStills.clear();
        }
    }

    private boolean navigate(Window origin, int key, boolean horizontal) {
        if (origin.view.coversStatus() || "fullscreen".equals(origin.view.placement)) return false;
        android.graphics.Rect from = origin.view.buttonBounds(origin.view.selected());
        if (from == null) return false;
        Window best = null;
        int index = -1;
        double distance = Double.POSITIVE_INFINITY;
        for (Window other : windows.values()) {
            if (other == origin || other.view == null || !other.isShown()
                    || !"auto".equals(other.view.spec.style.fields.get("focus"))) continue;
            for (int i=0; i<other.view.spec.buttons.size(); i++) {
                android.graphics.Rect to = other.view.buttonBounds(i);
                if (to == null) continue;
                boolean aligned = horizontal ? from.top < to.bottom && to.top < from.bottom
                        : from.left < to.right && to.left < from.right;
                double score = KeyPolicy.focusDistance(to.centerX()-from.centerX(),
                        to.centerY()-from.centerY(), aligned, key);
                if (score < distance) { distance = score; best = other; index = i; }
            }
        }
        if (best == null || !cards.transferFocus(origin.view.spec, best.view.spec)) return false;
        best.view.selectButton(index);
        return true;
    }

    Overlay(HeraldService service, Settings settings, EventLog events, ChipBoard chips, ImageStore images) {
        this.service = service;
        this.settings = settings;
        this.chips = chips;
        this.images = images;
        fonts = new Fonts(service.getFilesDir(), workers, () -> main.post(() -> {
            chipRevision = -1;
            changed();
        }));
        Fonts.shared = fonts;
        wm = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);
        ambient = new AmbientDisplay(service, wm);
        cards = new CardBoard(settings, events, service, this, System::currentTimeMillis);
        spool = new File(service.getCacheDir(), "card-stills");
        spool.mkdirs();
        File[] old = spool.listFiles();
        if (old != null) for (File file : old) file.delete();
        main.post(tick);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (closed) return;
            cards.tick();
            render();
            main.postDelayed(this, 500);
        }
    };

    @Override public void changed() {
        main.removeCallbacks(redraw);
        if (!closed) main.post(redraw);
    }

    static Bitmap decode(byte[] bytes) { return decode(bytes, 1280); }

    /** Longest edge of a wall cell's snapshot: a page keeps up to 16 of them, so about 26 MiB at most. */
    static final int WALL_STILL_EDGE = 640;

    static Bitmap decodeStill(byte[] bytes) { return decode(bytes, WALL_STILL_EDGE); }

    static Bitmap decode(byte[] bytes, int edge) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        o.inSampleSize = ImageStore.sampleSize(o.outWidth, o.outHeight);
        // Decode no larger than needed, so a small target does not pass through a full-size bitmap.
        while (Math.max(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= edge) o.inSampleSize *= 2;
        o.inJustDecodeBounds = false;
        Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
        if (bmp == null) return null;
        int longest = Math.max(bmp.getWidth(), bmp.getHeight());
        if (longest <= edge) return bmp;
        float scale = (float) edge / longest;
        Bitmap small = Bitmap.createScaledBitmap(bmp, Math.max(1,Math.round(bmp.getWidth()*scale)),
                Math.max(1,Math.round(bmp.getHeight()*scale)), true);
        bmp.recycle();
        return small;
    }

    static boolean decodes(byte[] data) {
        Bitmap bitmap = decode(data);
        if (bitmap == null) return false;
        bitmap.recycle();
        return true;
    }

    private byte[] fetch(String url, long end) throws IOException {
        long available = end - SystemClock.elapsedRealtime();
        if (available <= 0) throw new IOException();
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout((int) available);
            connection.setReadTimeout((int) available);
            connection.setInstanceFollowRedirects(false);
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300 || connection.getContentLengthLong() > ImageStore.LIMIT)
                throw new IOException();
            try (InputStream stream = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                while (true) {
                    long remaining = end - SystemClock.elapsedRealtime();
                    if (remaining <= 0) throw new IOException();
                    connection.setReadTimeout((int) remaining);
                    int n = stream.read(buf);
                    if (SystemClock.elapsedRealtime() > end) throw new IOException();
                    if (n == -1) return out.toByteArray();
                    if (out.size() + n > ImageStore.LIMIT) throw new IOException();
                    out.write(buf, 0, n);
                }
            }
        } finally { connection.disconnect(); }
    }

    @Override public void loadImage(CardSpec spec) {
        if (spec.previewTimestamp != 0 && !CardSpec.freshPreview(spec.previewTimestamp, System.currentTimeMillis()/1000)) return;
        // Include time waiting for a worker or DNS in the URL deadline. A late result is discarded.
        long deadline = SystemClock.elapsedRealtime() + 5000;
        java.util.concurrent.atomic.AtomicBoolean timedOut = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable timeout = () -> {
            timedOut.set(true);
            if (!closed) cards.media(spec, "failed");
        };
        boolean remote = spec.image.containsKey("url");
        if (remote) main.postDelayed(timeout, 5000);
        try {
            workers.execute(() -> {
                if (!cards.owns(spec) || closed || timedOut.get()) {
                    main.removeCallbacks(timeout);
                    return;
                }
                File file = null;
                try {
                    ImageStore.Picture<Bitmap> still = images.load(spec, url -> {
                        byte[] body = fetch(url, deadline);
                        main.removeCallbacks(timeout);
                        return body;
                    }, Overlay::decode);
                    if (timedOut.get()) return;
                    Bitmap bitmap = still.bitmap;
                    file = File.createTempFile("still-", ".img", spool);
                    Files.write(file.toPath(), still.bytes);
                    File saved = file;
                    main.post(() -> {
                        if (closed || timedOut.get() || !cards.owns(spec)) { saved.delete(); return; }
                        stills.put(spec, saved);
                        Window w = windows.get(spec.id);
                        if (w != null && w.view.spec == spec && service.screenOn()) picture(w, bitmap);
                        changed();
                    });
                } catch (IOException | RuntimeException failure) {
                    if (file != null) file.delete();
                    main.removeCallbacks(timeout);
                    main.post(() -> { if (!closed && !timedOut.get()) cards.media(spec, "failed"); });
                }
            });
        } catch (RejectedExecutionException busy) {
            main.removeCallbacks(timeout);
            cards.media(spec, "failed");
        }
    }

    private void picture(Window w, Bitmap bitmap) {
        w.view.picture(bitmap);
        w.pictured = true;
    }

    private void restore(Window w) {
        CardSpec spec = w.view.spec;
        File file = stills.get(spec);
        if (file == null || w.loading || w.pictured) return;
        w.loading = true;
        try {
            workers.execute(() -> {
                Bitmap result = null;
                try { result = decode(Files.readAllBytes(file.toPath())); }
                catch (IOException | RuntimeException ignored) { }
                Bitmap bitmap = result;
                main.post(() -> {
                    if (closed || !service.screenOn() || !cards.owns(spec) || windows.get(spec.id) != w || w.view.spec != spec) return;
                    if (bitmap == null) cards.media(spec, "failed");
                    else { picture(w, bitmap); changed(); }
                });
            });
        } catch (RejectedExecutionException busy) { w.loading = false; }
    }

    private static int gravity(String placement) {
        int horizontal = placement.endsWith("left") ? Gravity.LEFT : placement.endsWith("right") ? Gravity.RIGHT : Gravity.CENTER_HORIZONTAL;
        int vertical = placement.startsWith("top") ? Gravity.TOP : placement.startsWith("bottom") ? Gravity.BOTTOM : Gravity.CENTER_VERTICAL;
        return vertical | horizontal;
    }

    private WindowManager.LayoutParams params(int width, int height, String placement, Point size) {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(width, height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT);
        p.alpha = passiveAlpha;
        p.gravity = gravity(placement);
        if (placement.endsWith("left") || placement.endsWith("right")) p.x = Math.round(.03f * size.x);
        if (placement.startsWith("top") || placement.startsWith("bottom")) p.y = Math.round(.03f * size.y);
        return p;
    }

    private final Runnable chipDeadline = this::render;
    private long scheduledChipDeadline;

    private void scheduleChipDeadline(List<Map<String,Object>> rows) {
        long now = System.currentTimeMillis();
        long next = 0;
        for (Map<String,Object> row : rows) {
            Number seconds = (Number)row.get("outside_until");
            if (seconds == null) continue;
            long at = seconds.longValue() * 1000L;
            if (at > now && (next == 0 || at < next)) next = at;
        }
        if (next == scheduledChipDeadline) return;
        main.removeCallbacks(chipDeadline);
        scheduledChipDeadline = next;
        if (next != 0) main.postDelayed(chipDeadline, next - now);
    }

    private void render() {
        if (closed) return;
        synchronized (cards) {
            if (!service.screenOn() || !service.overlayAllowed()) clearRetiring();
            boolean enabled = service.screenOn() && service.overlayAllowed();
            List<CardBoard.Entry> visible = enabled ? cards.showing() : new ArrayList<>();
            Map<String,Object> display = settings.display();
            List<Map<String,Object>> chipRows;
            try { chipRows = chips.rows(); }
            catch (Api.Failure unavailable) { chipRows = java.util.Collections.emptyList(); }
            scheduleChipDeadline(chipRows);
            boolean attachedCard = visible.stream().anyMatch(e -> e.attached);
            chipRows = cards.visibleChips(chipRows, (String)display.get("chip_visibility"), attachedCard);
            boolean clock = Boolean.TRUE.equals(display.get("clock_enabled"))
                    && cards.showIndicator((String)display.get("clock_visibility"), attachedCard);
            ambient.prepare(display, visible, enabled, !chipRows.isEmpty() || clock || !retiring.isEmpty()
                    || !windows.isEmpty(), service.pairingVisible());
            java.util.Set<String> positions = new java.util.HashSet<>(bars.keySet());
            for (Map<String,Object> chip : chipRows) positions.add((String)(chip.get("position") == null
                    ? display.get("chip_placement") : chip.get("position")));
            if (clock) positions.add((String)display.get("clock_placement"));
            // A replaced window can still be fading out beside the new window with the same ID.
            int passiveLayers = retiring.size() + positions.size();
            for (CardBoard.Entry entry : visible) if (entry.spec.video == null) passiveLayers++;
            for (Map.Entry<String,Window> old : windows.entrySet()) {
                boolean reused = false;
                for (CardBoard.Entry entry : visible) {
                    if (old.getKey().equals(entry.spec.id) && old.getValue().position == entry.position) {
                        reused = true;
                        break;
                    }
                }
                if (!reused) passiveLayers++;
            }
            passiveAlpha = ambient.passiveAlpha(passiveLayers);
            windows.entrySet().removeIf(pair -> {
                for (CardBoard.Entry e : visible) if (pair.getKey().equals(e.spec.id) && pair.getValue().position == e.position) return false;
                retire(pair.getValue());
                return true;
            });
            stills.entrySet().removeIf(pair -> {
                if (cards.owns(pair.getKey())) return false;
                pair.getValue().delete();
                return true;
            });
            Point size = new Point();
            wm.getDefaultDisplay().getRealSize(size);
            visible.sort(CardBoard.STACK_ORDER);
            Map<String, List<Window>> stacks = new HashMap<>();
            int gap = Math.round(size.y * .015f);
            CardSpec focus = cards.focusOwner();
            boolean paused = cards.pauseToUseButtons();
            for (CardBoard.Entry e : visible) {
                Window w = windows.computeIfAbsent(e.spec.id, id -> new Window(service, e.position));
                if (w.view == null || w.view.spec != e.spec) {
                    w.perf = (e.spec.video != null || e.spec.wall != null)
                            && android.util.Log.isLoggable(CameraPerf.TAG, android.util.Log.DEBUG)
                            ? new CameraPerf.Window(android.os.SystemClock::elapsedRealtime,
                                    line -> android.util.Log.d(CameraPerf.TAG, line)) : null;
                    boolean switching = w.preload != null && w.preload.monitor == e.monitor;
                    CardView previous = switching ? w.view : null;
                    if (!switching) {
                        if (w.view != null) w.cancelMotion();
                        w.release();
                        if (e.monitor != null) w.preload = new MonitorPreload(service,e.monitor);
                    } else {
                        if (ValueAnimator.areAnimatorsEnabled() && !"none".equals(e.appearance.fields.get("transition_stream")))
                            previous.freezeVideo();
                        w.preload.select(e.streamIndex,e.streamDirection);
                        if (w.video != null) {
                            if (e.monitor.wantsWarm(e.streamIndex,e.streamDirection,w.streamIndex))
                                w.preload.keep(w.streamIndex,w.video.park());
                            else w.video.close();
                            w.video = null;
                        }
                        if (w.wall != null) {
                            keepWallFrames(w, e.monitor);
                            for (WallCell c : w.wall) c.close();
                            w.wall = null;
                        }
                    }
                    if (!switching && e.monitor != null && e.monitor.wall()) fetchWallSnapshots(w, e.monitor);
                    if (!switching && w.preload != null) w.preload.select(e.streamIndex,e.streamDirection);
                    w.streamIndex = e.streamIndex;
                    w.removeAllViews();
                    String categoryName = e.spec.category;
                    if ("category".equals(e.appearance.fields.get("label"))) {
                        for (Map<String, Object> row : settings.categories()) {
                            if (e.spec.category.equals(row.get("id"))) categoryName = (String) row.get("name");
                        }
                    }
                    // A same-ID replacement (a client switching a monitor's mode) keeps the selected button.
                    String keptButton = w.view != null && w.view.spec.id.equals(e.spec.id) ? w.view.selectedButtonId() : null;
                    w.view = new CardView(service, e, size.x, size.y, categoryName, images, () -> cards.media(e.spec, "shown"));
                    if (keptButton != null) w.view.selectButtonId(keptButton);
                    w.view.onGeometryChanged = this::changed;
                    w.addView(w.view.decoration);
                    w.addView(w.view);
                    if (previous != null) w.view.switchFrom(previous,e.streamDirection,w::advanceQueued);
                    w.loading = w.pictured = false;
                }
                w.appearance = e.appearance.fields;
                w.view.setExpanded(e.expanded, size.x);
                w.owner = e.spec == focus;
                w.isMonitor = e.monitor != null;
                w.browsing = e.monitor != null && !e.controls;
                w.view.buttonFocus(w.owner && selectedChip == null, paused, w.browsing);
                w.syncBack();
                boolean full = "fullscreen".equals(w.view.placement);
                boolean wrap = !full && "pill".equals(w.view.layout)
                        && !"full".equals(e.appearance.fields.get("size"));
                w.view.measure(View.MeasureSpec.makeMeasureSpec(w.view.width,
                                wrap ? View.MeasureSpec.AT_MOST : View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(size.y, full ? View.MeasureSpec.EXACTLY : View.MeasureSpec.AT_MOST));
                stacks.computeIfAbsent(w.view.placement, key -> new ArrayList<>()).add(w);
            }
            for (List<Window> stack : stacks.values()) position(stack, size, gap);
            for (CardBoard.Entry e : visible) {
                Window w = windows.get(e.spec.id);
                try {
                    boolean fresh = w.layout == null;
                    w.present(w.nextFrame,fresh);
                    if (w.perf != null) w.perf.attach();
                    if (fresh) cards.attached(e.spec, System.currentTimeMillis());
                    if (e.spec.video != null && w.video == null) {
                        MonitorPreload pool = w.preload;
                        VideoCard card = new VideoCard(w.view, cards, service,
                                () -> { if (pool != null) pool.ready(); }, this::shedStandbys,
                                w.tile(e.streamIndex, 0, e.streamIndex, e.spec, e.monitor == null ? "card" : "rotate"));
                        w.video = card;
                        int index = e.streamIndex;
                        w.whenArrived(() -> { if (w.video == card) card.start(pool == null ? null : pool.take(index)); });
                    }
                    if (e.spec.wall != null && w.wall == null) {
                        CardSpec page = e.spec;
                        WallCell.Report report = new WallCell.Report(() -> cards.videoMedia(page, "playing", false),
                                failure -> cards.videoMedia(page, "failed", false, failure), page.wall.size());
                        w.wall = new ArrayList<>();
                        for (int i = 0; i < page.wall.size(); i++) {
                            if (e.monitor != null && w.view.wallGrid != null)
                                w.view.wallGrid.still(i, w.wallStills.get(e.streamIndex * e.monitor.max + i));
                            WallCell c = new WallCell(w.view, i, page.wall.get(i), service, report,
                                    w.tile(e.streamIndex, i, e.streamIndex * (e.monitor == null ? page.wall.size() : e.monitor.max) + i,
                                            page.wall.get(i), "wall"));
                            w.wall.add(c);
                        }
                        List<WallCell> cells = w.wall;
                        w.whenArrived(() -> { if (w.wall == cells) for (WallCell c : cells) c.start(); });
                    }
                    restore(w);
                } catch (RuntimeException denied) {
                    w.cancelMotion();
                    w.release();
                    remove(w);
                    windows.remove(e.spec.id);
                    cards.failed(e.spec);
                }
            }
            renderChips(size, chipRows, clock);
            syncHudClose(enabled && cards.hudOpen() && cards.focusOwner() == null && !service.pairingVisible(),
                    (String) display.get("hud_close_visibility"), size);
            MonitorShortcut.refresh();
        }
    }

    /** Saves the leaving wall page's live frames: they cover its closing players and return with the page. */
    private static void keepWallFrames(Window w, MonitorSpec monitor) {
        if (w.view == null || w.view.wallGrid == null || monitor == null) return;
        long now = System.currentTimeMillis() / 1000;
        // Expired snapshots never show again; drop them instead of holding their bitmaps.
        w.wallStills.values().removeIf(still -> !still.usable(now));
        for (int i = 0; i < w.wall.size(); i++) {
            WallGrid.Still frame = w.view.wallGrid.capture(i, now);
            if (frame == null) continue;
            w.wallStills.put(w.streamIndex * monitor.max + i, frame);
            w.view.wallGrid.freeze(i, frame);
        }
    }

    /** Fetches every wall source's timestamped snapshot once, while the short-lived signed URLs still work. */
    private void fetchWallSnapshots(Window w, MonitorSpec monitor) {
        main.removeCallbacksAndMessages(w.stillToken);
        w.wallStills.clear();
        long deadline = SystemClock.elapsedRealtime() + 5000;
        for (int page = 0; page < monitor.streams.size(); page++) {
            List<CardSpec> cells = monitor.streams.get(page).wall;
            for (int i = 0; cells != null && i < cells.size(); i++) {
                CardSpec cell = cells.get(i);
                if (cell.image == null || !CardSpec.freshPreview(cell.previewTimestamp, System.currentTimeMillis() / 1000))
                    continue;
                int key = page * monitor.max + i, index = page, slot = i;
                try {
                    workers.execute(() -> {
                        Bitmap bitmap;
                        try { bitmap = images.load(cell, url -> fetch(url, deadline), Overlay::decodeStill).bitmap; }
                        catch (IOException | RuntimeException failed) { return; }
                        WallGrid.Still still = new WallGrid.Still(bitmap, cell.previewTimestamp, true);
                        main.post(() -> {
                            if (closed || w.preload == null || w.preload.monitor != monitor) return;
                            WallGrid.Still kept = w.wallStills.get(key);
                            if (kept == null || kept.seconds < still.seconds) {
                                w.wallStills.put(key, still);
                                // A wall that stays on one page never prunes on a turn; drop it at expiry.
                                long expires = (still.seconds + CardSpec.PREVIEW_AGE_SECONDS + 1) * 1000
                                        - System.currentTimeMillis();
                                main.postAtTime(() -> w.wallStills.remove(key, still), w.stillToken,
                                        SystemClock.uptimeMillis() + Math.max(0, expires));
                            }
                            if (w.streamIndex == index && w.view != null && w.view.wallGrid != null)
                                w.view.wallGrid.still(slot, still);
                        });
                    });
                } catch (RejectedExecutionException busy) { return; }
            }
        }
    }

    private boolean shedStandbys() {
        boolean released = false;
        for (Window window : windows.values())
            if (window.preload != null) released |= window.preload.shed();
        return released;
    }

    private void position(List<Window> stack, Point size, int gap) {
        int count = stack.size();
        int[][] sizes = new int[count][2], edges = new int[count][], origins = new int[count][2];
        boolean[] fullWidth = new boolean[count];
        int[] margins = new int[count];
        for (int i = 0; i < count; i++) {
            CardView card = stack.get(i).view;
            sizes[i][0] = card.getMeasuredWidth();
            sizes[i][1] = card.getMeasuredHeight();
            fullWidth[i] = sizes[i][0] == size.x;
            edges[i] = card.insets;
            margins[i] = (int)stack.get(i).appearance.get("edge_margin");
        }
        int[][] rects = CardFrame.place(stack.get(0).view.placement, size.x, size.y, sizes,
                fullWidth, gap, edges, origins, margins);
        for (int i = 0; i < count; i++) {
            Window w = stack.get(i);
            int[] r = rects[i], edge = edges[i];
            int x = origins[i][0] - r[0], y = origins[i][1] - r[1];
            int width = sizes[i][0], height = sizes[i][1];
            w.screenW = size.x; w.screenH = size.y;
            w.slot = w.view.placement + ":" + i;
            w.nextFrame = new CardMotion.Frame(origins[i][0],origins[i][1],width,height,1,
                    "fullscreen".equals(w.view.placement) ? 1 : 0);
            WindowManager.LayoutParams p = params(r[2] - r[0], r[3] - r[1], "top_left", size);
            // Herald animates the content. A second WindowManager move on compact handoff
            // briefly draws the finished video at the old fullscreen window origin.
            if (Build.VERSION.SDK_INT >= 34) p.setCanPlayMoveAnimation(false);
            p.x = r[0];
            p.y = r[1];
            if (w.view.spec.video != null || w.view.spec.wall != null) {
                // Android caps click-through overlay opacity. Target this window for pointer
                // events inside its bounds and let the app underneath receive outside touches.
                p.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                p.alpha = 1f;
                p.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
            }
            if (w.owner) p.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            // Service-owned windows need a hardware renderer to composite the video texture.
            p.flags |= WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
            w.nextLayout = p;
        }
    }

    private static void positionChild(View view, int x, int y, int width, int height) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
        if (lp.leftMargin == x && lp.topMargin == y && lp.width == width && lp.height == height) return;
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.leftMargin = x;
        lp.topMargin = y;
        lp.width = width;
        lp.height = height;
        view.setLayoutParams(lp);
    }

    private void retire(Window w) {
        w.cancelMotion();
        String kind = (String)w.appearance.get("transition_out");
        if (closed || !service.screenOn() || !service.overlayAllowed() || w.presented == null
                || "none".equals(kind) || !ValueAnimator.areAnimatorsEnabled()) {
            w.release();
            remove(w);
            return;
        }
        if (w.video != null) w.view.freezeVideo();
        w.release();
        Window old = retiring.put(w.slot,w);
        if (old != null) { old.cancelMotion(); remove(old); }
        w.nextLayout.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        if ((w.view.spec.video != null || w.view.spec.wall != null)) w.nextLayout.alpha = Math.min(w.nextLayout.alpha, .8f);
        CardMotion.Frame from = w.presented;
        CardMotion.Frame to = CardMotion.edge(from,kind,false,w.view.placement.startsWith("bottom"));
        if (ValueAnimator.areAnimatorsEnabled()) w.startMorph(from, to, from);
        w.play(180,new android.view.animation.AccelerateInterpolator(),t -> w.morph(from.toward(to,t)), () -> {
            w.endMorph();
            retiring.remove(w.slot,w);
            remove(w);
            if (w.view.coversStatus()) changed();
        });
    }

    private void clearRetiring() {
        for (Window w : retiring.values()) { w.cancelMotion(); remove(w); }
        retiring.clear();
    }

    private boolean coversStatus(Iterable<Window> candidates) {
        for (Window w : candidates) if (w.view != null && w.view.coversStatus()) return true;
        return false;
    }

    private void renderChips(Point size, List<Map<String,Object>> rows, boolean clock) {
        try {
            Map<String,Object> config = settings.display();
            String clockPosition = clock ? (String)config.get("clock_placement") : null;
            if (!service.screenOn() || !service.overlayAllowed() || (rows.isEmpty() && clockPosition == null)) {
                clearBars();
                return;
            }
            int revision = settings.revision();
            java.util.Locale locale = service.getResources().getConfiguration().getLocales().get(0);
            Map<String, Integer> widths = chipWidths(size);
            boolean rebuild = clock != previousClock || !rows.equals(previousChips) || revision != chipRevision
                    || !size.equals(chipSize) || !locale.equals(chipLocale) || !widths.equals(chipWidths);
            chipWidths = widths;
            boolean fullscreenCamera = coversStatus(windows.values()) || coversStatus(retiring.values());
            if (selectedChip != null && (fullscreenCamera || !cards.hudOpen() || service.pairingVisible()
                    || chipOwner == null || !chipOwner.hasWindowFocus())) { leaveChips(); rebuild = true; }
            if (rebuild) {
                int maxChips = (int) config.get("chip_max_visible");
                Map<String,ChipLayout.Group> updated = ChipLayout.groups(rows, (String) config.get("chip_placement"), maxChips);
                if (selectedChip != null) {
                    List<Map<String,Object>> actions = ChipLayout.actions(updated);
                    int at = ChipLayout.survivor(actions,selectedChip,selectedIndex);
                    if (!ChipLayout.keepsPress(actions, at, selectedChip)) armedChip = null;
                    if (at < 0) leaveChips();
                    else {
                        selectedIndex = at;
                        selectedChip = actions.get(at);
                        String position = ChipLayout.positionOf(updated,selectedChip);
                        ChipLayout.Group group = updated.get(position);
                        group.reveal((String)selectedChip.get("id"),chipOffsets.getOrDefault(position,0), maxChips);
                        chipOffsets.put(position,group.offset);
                        tipSettledAt = SystemClock.uptimeMillis()+ChipBar.MOVE_MS+ChipBar.ENTER_MS+120;
                        hideTip();
                    }
                }
                groups = updated;
                if (clockPosition != null) groups.computeIfAbsent(clockPosition, k -> new ChipLayout.Group());
                pulses.update(groups, SystemClock.uptimeMillis());
                bars.entrySet().removeIf(entry -> {
                    if (groups.containsKey(entry.getKey())) return false;
                    remove(entry.getValue());
                    return true;
                });
                previousClock = clock;
                previousChips = rows;
                chipRevision = revision;
                chipLocale = locale;
                chipSize.set(size.x, size.y);
            }
            for (Map.Entry<String, ChipLayout.Group> entry : groups.entrySet()) {
                String position = entry.getKey();
                ChipBar bar = bars.computeIfAbsent(position, key -> new ChipBar(service));
                bar.setVisibility(fullscreenCamera ? View.INVISIBLE : View.VISIBLE);
                if (rebuild) bar.render(entry.getValue(), settings, images, pulses, size.y, widths.get(position),
                        position.equals(clockPosition) ? config : null, position);
                // Full width: the row's window never resizes during a chip transition, so nothing is cut at its edge
                // while chips move, and a chip change needs no window relayout (the chips align inside it).
                WindowManager.LayoutParams p = params(-1, -2, position, size);
                // Chip transitions redraw the row every frame; software rendering stutters on a TV box.
                p.flags |= WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
                p.x = p.y = 0;
                if (Boolean.TRUE.equals(config.get("pixel_shift"))) {
                    long phase = SystemClock.elapsedRealtime() / 120000;
                    p.x = (int)(phase % 3) * 2;
                    p.y = (int)(phase / 3 % 3) * 2;
                }
                if (bar.getParent() == null) wm.addView(bar, p);
                else {
                    WindowManager.LayoutParams old = (WindowManager.LayoutParams) bar.getLayoutParams();
                    if (old.copyFrom(p) != 0) wm.updateViewLayout(bar, old);
                }
                if (position.equals(clockPosition)) {
                    List<android.graphics.Rect> bounds = new ArrayList<>();
                    for (Window w : windows.values()) {
                        CardMotion.Frame f = w.presented;
                        if (f != null) bounds.add(new android.graphics.Rect((int)f.x,(int)f.y,
                                (int)Math.ceil(f.x+f.width),(int)Math.ceil(f.y+f.height)));
                    }
                    bar.avoidCards(bounds);
                }
                bar.highlight(selectedChip == null ? null : (String)selectedChip.get("id"));
                bar.setAlpha(CardBoard.night(config, System.currentTimeMillis()) ? .6f : 1f);
            }
            syncTooltip(size,CardBoard.night(config,System.currentTimeMillis()));
        } catch (RuntimeException unavailable) { clearBars(); }
    }

    /** A corner row ends a little short of the nearest card in its band, so no chip runs or slides under the card. */
    private Map<String, Integer> chipWidths(Point size) {
        Map<String, Integer> widths = new HashMap<>();
        int band = Math.round(.1f * size.y), gap = Math.round(.01f * size.x);
        for (String position : ChipSpec.POSITIONS.split(" ")) {
            boolean top = position.startsWith("top"), left = position.endsWith("left"), right = position.endsWith("right");
            int width = size.x;
            for (Window w : windows.values()) {
                CardMotion.Frame f = w.nextFrame;
                if (f == null || f.full > 0 || !(left || right)) continue;
                if (top ? f.y >= band : f.y + f.height <= size.y - band) continue;
                if (left && f.x > .2f * size.x) width = Math.min(width, Math.round(f.x) - gap);
                if (right && f.x + f.width < .8f * size.x) width = Math.min(width, size.x - Math.round(f.x + f.width) - gap);
            }
            widths.put(position, Math.max(1, width));
        }
        return widths;
    }

    private void clearBars() {
        leaveChips();
        for (ChipBar bar : bars.values()) remove(bar);
        bars.clear();
        groups.clear();
        pulses.update(groups, SystemClock.uptimeMillis());
        previousChips = null;
    }

    private void remove(View v) {
        if (v != null && v.getParent() != null) {
            try { wm.removeViewImmediate(v); } catch (IllegalArgumentException alreadyRemoved) { }
        }
    }

    void close() {
        closed = true;
        remove(hudClose);
        hudClose = null;
        main.removeCallbacks(tick);
        main.removeCallbacks(chipDeadline);
        main.removeCallbacks(redraw);
        workers.shutdownNow();
        ambient.close();
        clearRetiring();
        for (Window w : windows.values()) {
            w.cancelMotion();
            w.release();
            remove(w);
        }
        windows.clear();
        for (File still : stills.values()) still.delete();
        stills.clear();
        clearBars();
    }
}
